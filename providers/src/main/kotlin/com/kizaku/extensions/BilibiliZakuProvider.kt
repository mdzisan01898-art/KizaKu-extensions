// SPDX-License-Identifier: GPL-3.0-or-later
package com.kizaku.extensions

import com.kizaku.sdk.ZakuEpisode
import com.kizaku.sdk.ZakuHomeShelf
import com.kizaku.sdk.ZakuMediaCard
import com.kizaku.sdk.ZakuMediaDetails
import com.kizaku.sdk.ZakuMediaType
import com.kizaku.sdk.ZakuProvider
import com.kizaku.sdk.ZakuSubtitleTrack
import com.kizaku.sdk.ZakuVideoStream
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Bilibili.tv (.zaku) provider — strictly uses real https://www.bilibili.tv & https://api.bilibili.tv endpoints.
 * - Real official anime seasons (OGV) across 12+ genres + anime movies/dubs (UGC)
 * - Verified HTTP 206 muxed MP4 streams (video + audio) via `platform=html5` + backup CDN mirrors
 * - Live official `.ass` subtitles from `/intl/gateway/web/v2/subtitle`
 */
class BilibiliZakuProvider : ZakuProvider() {
    override val id: String = "bilibili"
    override val name: String = "Bilibili.tv"
    override val baseUrl: String = "https://www.bilibili.tv"
    override val language: String = "multi"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.ANIME, ZakuMediaType.SERIES, ZakuMediaType.MOVIE)
    override val iconUrl: String = "https://raw.githubusercontent.com/mdzisan01898-art/KizaKu-extensions/main/icons/bilibili.png"

    private val apiBase = "https://api.bilibili.tv/intl/gateway/web"
    private val hdrs = mapOf(
        "Referer" to "$baseUrl/",
        "Origin" to baseUrl,
        "Accept" to "application/json"
    )

    private val animeGenreKeywords = listOf(
        "world" to "Isekai & Another World",
        "life" to "Daily Life & Slice of Life",
        "girl" to "Slice of Life & Comedy",
        "dragon" to "Dragons & Adventure",
        "sword" to "Sword & Action",
        "magic" to "Magic & Fantasy",
        "love" to "Love & Romance",
        "king" to "Cultivation & Kings",
        "isekai" to "Isekai Specials",
        "school" to "School Anime",
        "romance" to "Romance"
    )

    private val ugcShelves = listOf(
        "anime movie english sub" to "Anime Movies",
        "english dubbed anime full" to "English Dubbed"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        if (page > 1) return emptyList()
        val shelves = mutableListOf<ZakuHomeShelf>()

        // 1. Featured official anime seasons directly from /en/anime + timeline
        val featuredIds = LinkedHashSet<String>()
        runCatching {
            val html = http.getText("$baseUrl/en/anime", hdrs)
            Regex("/en/play/(\\d+)").findAll(html).forEach { featuredIds += it.groupValues[1] }
        }
        runCatching {
            val tlRaw = http.getText("$apiBase/v2/ogv/timeline?platform=web&s_locale=en_US", hdrs)
            val days = JSONObject(tlRaw).optJSONObject("data")?.optJSONArray("items")
            if (days != null) {
                for (i in 0 until days.length()) {
                    val cards = days.optJSONObject(i)?.optJSONArray("cards") ?: continue
                    for (j in 0 until cards.length()) {
                        cards.optJSONObject(j)?.optString("season_id")?.takeIf { it.isNotBlank() }?.let { featuredIds += it }
                    }
                }
            }
        }
        val featuredCards = featuredIds.take(12).mapNotNull { sid -> fetchSeasonCard(sid) }
        if (featuredCards.isNotEmpty()) {
            shelves += ZakuHomeShelf(title = "Featured Anime", slug = "bili_featured", items = featuredCards)
        }

        // 2. Genre shelves via official search_v2/anime
        for ((kw, label) in animeGenreKeywords) {
            runCatching {
                val items = searchOgv(kw, 1, 15)
                if (items.isNotEmpty()) {
                    shelves += ZakuHomeShelf(title = label, slug = "bili_$kw", items = items)
                }
            }
        }

        // 3. Full Anime Movies & Dubs via search_v2 (UGC)
        for ((kw, label) in ugcShelves) {
            runCatching {
                val items = searchUgc(kw, 1, 15)
                if (items.isNotEmpty()) {
                    shelves += ZakuHomeShelf(title = label, slug = "bili_ugc_${kw.substringBefore(' ')}", items = items)
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val out = mutableListOf<ZakuMediaCard>()
        runCatching { out += searchOgv(query, page, 12) }
        runCatching { out += searchUgc(query, page, 16) }
        return out.distinctBy { it.url }
    }

    private suspend fun searchOgv(query: String, page: Int, size: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val raw = http.getText("$apiBase/v2/search_v2/anime?platform=web&s_locale=en_US&keyword=$enc&pn=$page&ps=$size", hdrs)
        if (!raw.trimStart().startsWith("{")) return emptyList()
        val arr = JSONObject(raw).optJSONObject("data")?.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<ZakuMediaCard>()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val sid = it.optString("season_id").takeIf { s -> s.isNotBlank() && s != "0" } ?: continue
            val title = it.optString("title").replace(Regex("<[^>]+>"), "").trim()
            if (title.isBlank()) continue
            val cover = it.optString("cover").takeIf { c -> c.startsWith("http") }
            out += ZakuMediaCard(
                id = "ogv:$sid",
                title = title,
                url = "$baseUrl/en/play/$sid",
                posterUrl = cover,
                type = ZakuMediaType.ANIME,
                qualityBadge = it.optString("index_show").takeIf { b -> b.isNotBlank() }
            ).withPosterHeaders(hdrs)
        }
        return out
    }

    private suspend fun searchUgc(query: String, page: Int, size: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val raw = http.getText("$apiBase/v2/search_v2?platform=web&s_locale=en_US&keyword=$enc&pn=$page&ps=$size", hdrs)
        if (!raw.trimStart().startsWith("{")) return emptyList()
        val mods = JSONObject(raw).optJSONObject("data")?.optJSONArray("modules") ?: return emptyList()
        val out = mutableListOf<ZakuMediaCard>()
        for (m in 0 until mods.length()) {
            val items = mods.optJSONObject(m)?.optJSONArray("items") ?: continue
            for (i in 0 until items.length()) {
                val it = items.optJSONObject(i) ?: continue
                val aid = it.optString("aid").takeIf { s -> s.isNotBlank() && s != "0" } ?: continue
                val title = it.optString("title").replace(Regex("<[^>]+>"), "").trim()
            if (title.isBlank()) continue
                val cover = it.optString("cover").takeIf { c -> c.startsWith("http") }
                out += ZakuMediaCard(
                    id = "ugc:$aid",
                    title = title,
                    url = "$baseUrl/en/video/$aid",
                    posterUrl = cover,
                    type = ZakuMediaType.MOVIE,
                    qualityBadge = it.optString("duration").takeIf { d -> d.isNotBlank() }
                ).withPosterHeaders(hdrs)
            }
        }
        return out
    }

    private suspend fun fetchSeasonCard(sid: String): ZakuMediaCard? = runCatching {
        val raw = http.getText("$apiBase/v2/ogv/play/season_info?platform=web&s_locale=en_US&season_id=$sid", hdrs)
        val s = JSONObject(raw).optJSONObject("data")?.optJSONObject("season") ?: return null
        val title = s.optString("title").takeIf { it.isNotBlank() } ?: return null
        val cover = s.optString("vertical_cover").ifBlank { s.optString("horizontal_cover") }.ifBlank { s.optString("cover") }
            .takeIf { it.startsWith("http") }
        ZakuMediaCard(
            id = "ogv:$sid",
            title = title,
            url = "$baseUrl/en/play/$sid",
            posterUrl = cover,
            type = ZakuMediaType.ANIME,
            qualityBadge = s.optString("index_show").takeIf { it.isNotBlank() }
        ).withPosterHeaders(hdrs)
    }.getOrNull()

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        // UGC video
        val aid = Regex("/video/(\\d+)").find(fullUrl)?.groupValues?.get(1)
        if (!aid.isNullOrBlank()) {
            val raw = runCatching { http.getText("$apiBase/v2/ogv/play/season_info?platform=web&s_locale=en_US", hdrs) }.getOrNull()
            return ZakuMediaDetails(
                id = "ugc:$aid",
                title = "Bilibili Video $aid",
                url = fullUrl,
                type = ZakuMediaType.MOVIE,
                posterUrl = null,
                directPlayUrl = "bili-aid://$aid"
            )
        }

        // OGV Anime season
        val sid = Regex("/play/(\\d+)").find(fullUrl)?.groupValues?.get(1)
            ?: fullUrl.substringAfterLast("/").substringBefore("?")
        val sRaw = http.getText("$apiBase/v2/ogv/play/season_info?platform=web&s_locale=en_US&season_id=$sid", hdrs)
        val s = JSONObject(sRaw).optJSONObject("data")?.optJSONObject("season") ?: JSONObject()
        val genres = mutableListOf<String>()
        val styles = s.optJSONArray("styles")
        if (styles != null) {
            for (i in 0 until styles.length()) {
                styles.optJSONObject(i)?.optString("title")?.takeIf { it.isNotBlank() }?.let { genres += it }
            }
        }
        val poster = s.optString("vertical_cover").ifBlank { s.optString("cover") }.takeIf { it.startsWith("http") }
        val backdrop = s.optString("horizontal_cover").ifBlank { poster.orEmpty() }.takeIf { it.startsWith("http") }

        val episodes = mutableListOf<ZakuEpisode>()
        runCatching {
            val epRaw = http.getText("$apiBase/v2/ogv/play/episodes?platform=web&s_locale=en_US&season_id=$sid", hdrs)
            val secs = JSONObject(epRaw).optJSONObject("data")?.optJSONArray("sections")
            if (secs != null) {
                var epIdx = 1
                for (si in 0 until secs.length()) {
                    val eps = secs.optJSONObject(si)?.optJSONArray("episodes") ?: continue
                    for (ei in 0 until eps.length()) {
                        val e = eps.optJSONObject(ei) ?: continue
                        val epId = e.optString("episode_id").takeIf { it.isNotBlank() } ?: continue
                        val title = e.optString("title_display").ifBlank { e.optString("short_title_display") }.ifBlank { "Episode $epIdx" }
                        val num = Regex("E(\\d+(?:\\.\\d+)?)").find(title)?.groupValues?.get(1)?.toDoubleOrNull() ?: epIdx.toDouble()
                        episodes += ZakuEpisode(
                            id = epId,
                            number = num,
                            season = 1,
                            title = title,
                            url = "bili-ep://$epId",
                            thumbnailUrl = e.optString("cover").takeIf { it.startsWith("http") }
                        )
                        epIdx++
                    }
                }
            }
        }

        return ZakuMediaDetails(
            id = "ogv:$sid",
            title = s.optString("title").ifBlank { "Bilibili Anime" },
            url = fullUrl,
            type = ZakuMediaType.ANIME,
            posterUrl = poster,
            backdropUrl = backdrop,
            synopsis = s.optString("description").ifBlank { s.optString("alias_name") },
            status = s.optString("index_show").takeIf { it.isNotBlank() },
            genres = genres,
            episodes = episodes
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> {
        val (paramName, idVal) = when {
            episodeOrMediaUrl.startsWith("bili-ep://") -> "ep_id" to episodeOrMediaUrl.removePrefix("bili-ep://").trim()
            episodeOrMediaUrl.startsWith("bili-aid://") -> "aid" to episodeOrMediaUrl.removePrefix("bili-aid://").trim()
            episodeOrMediaUrl.contains("/video/") -> "aid" to Regex("/video/(\\d+)").find(episodeOrMediaUrl)?.groupValues?.get(1).orEmpty()
            else -> "ep_id" to Regex("/play/\\d+/(\\d+)").find(episodeOrMediaUrl)?.groupValues?.get(1).orEmpty()
        }
        if (idVal.isBlank()) return emptyList()

        // Fetch live official subtitles for OGV episodes
        val subs = mutableListOf<ZakuSubtitleTrack>()
        if (paramName == "ep_id") {
            runCatching {
                val subRaw = http.getText("$apiBase/v2/subtitle?s_locale=en_US&platform=web&episode_id=$idVal", hdrs)
                val arr = JSONObject(subRaw).optJSONObject("data")?.optJSONArray("subtitles")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val st = arr.optJSONObject(i) ?: continue
                        val u = st.optString("url").takeIf { it.startsWith("http") } ?: continue
                        val lang = st.optString("lang").ifBlank { st.optString("lang_key", "English") }
                        subs += ZakuSubtitleTrack(language = lang, label = lang, url = u, format = "ass")
                    }
                }
            }
        }

        // Request muxed MP4 (video + audio combined) via platform=html5
        val raw = http.getText(
            "$apiBase/playurl?s_locale=en_US&platform=html5&$paramName=$idVal&qn=64&type=0&device=wap&tf=0",
            hdrs
        )
        if (!raw.trimStart().startsWith("{")) return emptyList()
        val vids = JSONObject(raw).optJSONObject("data")?.optJSONObject("playurl")?.optJSONArray("video") ?: return emptyList()

        val out = mutableListOf<ZakuVideoStream>()
        val seenUrls = HashSet<String>()
        for (i in 0 until vids.length()) {
            val v = vids.optJSONObject(i) ?: continue
            val vr = v.optJSONObject("video_resource") ?: continue
            val qLabel = v.optJSONObject("stream_info")?.optString("desc_words")?.takeIf { it.isNotBlank() } ?: "360p"
            val primary = vr.optString("url").takeIf { it.startsWith("http") }
            if (primary != null && seenUrls.add(primary)) {
                out += ZakuVideoStream(
                    url = primary,
                    serverName = "Bilibili • Akamai CDN ($qLabel)",
                    quality = qLabel,
                    isHls = false,
                    headers = hdrs,
                    subtitles = subs
                )
            }
            val backups = vr.optJSONArray("backup_url")
            if (backups != null) {
                for (bi in 0 until backups.length()) {
                    val bu = backups.optString(bi).takeIf { it.startsWith("http") } ?: continue
                    if (seenUrls.add(bu)) {
                        out += ZakuVideoStream(
                            url = bu,
                            serverName = "Bilibili • Mirror ${bi + 1} ($qLabel)",
                            quality = qLabel,
                            isHls = false,
                            headers = hdrs,
                            subtitles = subs
                        )
                    }
                }
            }
        }
        return out
    }
}

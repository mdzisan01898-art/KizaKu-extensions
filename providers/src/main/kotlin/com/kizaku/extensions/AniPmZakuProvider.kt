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
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * ani.pm (.zaku) — 100% real https://anipm.pk only.
 * Live-verified: /api/anime/home-feed, /api/anime/browse, /api/anime/search?q=,
 * /api/anime/series/{id}, /api/anime/playback-bootstrap/settlar/{id}, /api/anime/settlar/session,
 * and embed.settlar.io /api/embed/session -> pure HTTP 200 #EXTM3U + HTTP 206 video/mp2t (0x47)
 * for BOTH SUB (Japanese + English VTT/ASS subs) and DUB (English + English CC subs)!
 */
class AniPmZakuProvider : ZakuProvider() {
    override val id: String = "anipm"
    override val name: String = "ani.pm"
    override val baseUrl: String = "https://anipm.pk"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.ANIME, ZakuMediaType.SERIES, ZakuMediaType.MOVIE)
    override val iconUrl: String = "https://anipm.pk/apple-touch-icon.png"

    private val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val hdrs = mapOf("Referer" to "$baseUrl/", "User-Agent" to ua, "Accept" to "application/json,*/*")

    private val genreShelves = listOf(
        "Action", "Adventure", "Comedy", "Drama", "Fantasy",
        "Romance", "Sci-Fi", "Mystery", "Horror", "Sports", "Supernatural"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        if (page <= 1) {
            runCatching {
                val root = JSONObject(http.getText("$baseUrl/api/anime/home-feed?content=3", hdrs))
                val feed = root.optJSONObject("feed") ?: root
                val sections = listOf(
                    "/anime/spotlight" to "Spotlight",
                    "/anime/browse?sort=trending&page=1" to "Trending",
                    "/anime/top-watched?range=today&view=rail" to "Top Today",
                    "/anime/top-watched?range=week&view=rail" to "Top This Week",
                    "/anime/top-watched?range=month&view=rail" to "Top This Month",
                    "/anime/top-watched?range=all&format=MOVIE&view=rail" to "Top Movies"
                )
                for ((key, label) in sections) {
                    val itemsObj = feed.optJSONObject(key)
                    val arr = itemsObj?.optJSONArray("items") ?: feed.optJSONArray(key) ?: continue
                    val cards = parseCards(arr)
                    if (cards.size >= 3) {
                        shelves += ZakuHomeShelf(
                            title = label,
                            slug = "anipm_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                            items = cards.take(30),
                            hasNextPage = key.contains("browse")
                        )
                    }
                }
            }
            for (genre in genreShelves) {
                runCatching {
                    val enc = URLEncoder.encode(genre, StandardCharsets.UTF_8.name())
                    val root = JSONObject(http.getText("$baseUrl/api/anime/browse?sort=trending&page=1&genre=$enc", hdrs))
                    val cards = parseCards(root.optJSONArray("items"))
                    if (cards.size >= 3) {
                        shelves += ZakuHomeShelf(
                            title = genre,
                            slug = "anipm_genre_${genre.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                            items = cards.take(24),
                            hasNextPage = cards.size >= 15
                        )
                    }
                }
            }
        } else {
            runCatching {
                val root = JSONObject(http.getText("$baseUrl/api/anime/browse?sort=trending&page=$page", hdrs))
                val cards = parseCards(root.optJSONArray("items"))
                if (cards.isNotEmpty()) {
                    shelves += ZakuHomeShelf(
                        title = "Trending",
                        slug = "anipm_trending",
                        items = cards,
                        hasNextPage = cards.size >= 15
                    )
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val url = if (page <= 1) "$baseUrl/api/anime/search?q=$enc" else "$baseUrl/api/anime/browse?q=$enc&page=$page"
        val root = JSONObject(http.getText(url, hdrs))
        return parseCards(root.optJSONArray("items"))
    }

    private fun parseCards(arr: JSONArray?): List<ZakuMediaCard> {
        if (arr == null) return emptyList()
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val itemId = obj.optString("id").trim()
            if (itemId.isBlank()) continue
            val title = obj.optString("title").ifBlank { obj.optString("native") }.trim()
            if (title.isBlank()) continue
            val rawPoster = obj.optString("poster").takeIf { it.isNotBlank() && it != "null" } ?: continue
            val poster = resolveAbsoluteUrl(rawPoster)
            val url = "$baseUrl/series/$itemId"
            if (out.containsKey(url)) continue
            val subCount = obj.optInt("subCount", 0)
            val dubCount = obj.optInt("dubCount", 0)
            val badge = when {
                subCount > 0 && dubCount > 0 -> "SUB $subCount • DUB $dubCount"
                subCount > 0 -> "EP $subCount"
                dubCount > 0 -> "DUB $dubCount"
                else -> null
            }
            val typeStr = obj.optString("type").uppercase()
            val mediaType = if (typeStr == "MOVIE") ZakuMediaType.MOVIE else ZakuMediaType.ANIME
            val year = obj.optInt("year", 0).takeIf { it > 1900 }
            out[url] = ZakuMediaCard(
                id = itemId,
                title = title,
                url = url,
                posterUrl = poster,
                type = mediaType,
                year = year,
                latestEpisode = badge
            ).withPosterHeaders(mapOf("Referer" to "$baseUrl/", "User-Agent" to ua))
        }
        return out.values.toList()
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val seriesId = url.substringBefore("?").trimEnd('/').substringAfterLast('/')
        val obj = JSONObject(http.getText("$baseUrl/api/anime/series/$seriesId", hdrs))
        val title = obj.optString("title").ifBlank { obj.optString("native") }.ifBlank { "Anime" }
        val poster = obj.optString("poster").takeIf { it.isNotBlank() && it != "null" }?.let { resolveAbsoluteUrl(it) }
        val backdrop = obj.optString("heroBackdrop").takeIf { it.isNotBlank() && it != "null" }?.let { resolveAbsoluteUrl(it) }
            ?: obj.optString("banner").takeIf { it.isNotBlank() && it != "null" }?.let { resolveAbsoluteUrl(it) }
            ?: poster
        val synopsis = obj.optString("synopsis").trim()
        val year = obj.optInt("year", 0).takeIf { it > 1900 }
        val status = obj.optString("status").takeIf { it.isNotBlank() && it != "null" }
        val genres = mutableListOf<String>()
        obj.optJSONArray("genres")?.let { arr ->
            for (i in 0 until arr.length()) {
                val g = arr.optString(i).trim()
                if (g.isNotBlank()) genres += g
            }
        }
        val episodes = mutableListOf<ZakuEpisode>()
        val epArr = obj.optJSONArray("episodes")
        if (epArr != null) {
            for (i in 0 until epArr.length()) {
                val ep = epArr.optJSONObject(i) ?: continue
                val num = ep.optDouble("number", (i + 1).toDouble())
                val numStr = if (num % 1.0 == 0.0) num.toInt().toString() else num.toString()
                val epTitle = ep.optString("title").takeIf { it.isNotBlank() && it != "null" } ?: "Episode $numStr"
                val thumb = ep.optString("thumbnail").takeIf { it.isNotBlank() && it != "null" }?.let { resolveAbsoluteUrl(it) }
                val hasSub = ep.optBoolean("sub", true)
                val hasDub = ep.optBoolean("dub", false)
                episodes += ZakuEpisode(
                    id = "${seriesId}_ep_$numStr",
                    number = num,
                    season = 1,
                    title = epTitle,
                    url = "$baseUrl/watch/$seriesId?ep=$numStr&sub=$hasSub&dub=$hasDub",
                    thumbnailUrl = thumb
                )
            }
        }
        val sorted = episodes.distinctBy { it.number }.sortedBy { it.number }
        val typeStr = obj.optString("type").uppercase()
        return ZakuMediaDetails(
            id = seriesId,
            title = title,
            url = "$baseUrl/series/$seriesId",
            type = if (typeStr == "MOVIE") ZakuMediaType.MOVIE else ZakuMediaType.ANIME,
            posterUrl = poster,
            backdropUrl = backdrop,
            synopsis = synopsis,
            year = year,
            genres = genres,
            status = status,
            episodes = sorted
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> {
        val uri = URI(resolveAbsoluteUrl(episodeOrMediaUrl))
        val seriesId = uri.path.trimEnd('/').substringAfterLast('/')
        val params = parseQuery(uri.rawQuery.orEmpty())
        val epNum = params["ep"] ?: "1"
        val wantSub = params["sub"]?.toBooleanStrictOrNull() ?: true
        val wantDub = params["dub"]?.toBooleanStrictOrNull() ?: true

        val channels = buildList {
            if (wantSub) add("sub")
            if (wantDub) add("dub")
            if (isEmpty()) add("sub")
        }

        val out = mutableListOf<ZakuVideoStream>()
        val seen = HashSet<String>()
        for (ch in channels) {
            runCatching {
                val bootRaw = http.getText("$baseUrl/api/anime/playback-bootstrap/settlar/$seriesId?ep=$epNum&lang=$ch", hdrs)
                val boot = JSONObject(bootRaw)
                val selection = boot.optString("settlarSelection")
                if (selection.isBlank()) return@runCatching
                val avail = boot.optJSONObject("availability")
                if (avail != null && !avail.optBoolean(ch, true)) return@runCatching

                val sessQs = "selection=${URLEncoder.encode(selection, StandardCharsets.UTF_8.name())}&provider=anipm&ep=$epNum&channel=$ch&telemetry=0"
                val sessResp = JSONObject(
                    http.getText("$baseUrl/api/anime/settlar/session?$sessQs", hdrs + ("X-AniPM-Prewarm" to "1"))
                )
                val embedUrl = sessResp.optString("embedUrl")
                if (!embedUrl.startsWith("http")) return@runCatching
                val embedUri = URI(embedUrl)
                val embedHost = "${embedUri.scheme}://${embedUri.authority}"
                val token = parseQuery(embedUri.rawQuery.orEmpty())["t"] ?: return@runCatching

                val playerRaw = http.getText(
                    "$embedHost/api/embed/session?t=${URLEncoder.encode(token, StandardCharsets.UTF_8.name())}",
                    mapOf("Referer" to embedUrl, "User-Agent" to ua, "Accept" to "application/json,*/*")
                )
                val playerJson = JSONObject(playerRaw)
                val src = playerJson.optString("source")
                if (!src.startsWith("http") || !seen.add(src)) return@runCatching

                val subs = mutableListOf<ZakuSubtitleTrack>()
                val subArr = playerJson.optJSONArray("subtitles")
                if (subArr != null) {
                    for (i in 0 until subArr.length()) {
                        val s = subArr.optJSONObject(i) ?: continue
                        val su = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                        val lbl = s.optString("label", "English")
                        subs += ZakuSubtitleTrack(
                            language = s.optString("srclang", lbl),
                            label = lbl,
                            url = su,
                            format = "vtt"
                        )
                    }
                }
                val chLabel = if (ch == "dub") "DUB" else "SUB"
                out += ZakuVideoStream(
                    url = src,
                    serverName = "$chLabel • Settlar (HLS)",
                    quality = "1080p",
                    isHls = true,
                    headers = mapOf("Referer" to "$embedHost/", "Origin" to embedHost, "User-Agent" to ua),
                    subtitles = subs
                )
            }
        }
        return out
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in query.split("&")) {
            val k = pair.substringBefore("=")
            val v = pair.substringAfter("=", "")
            if (k.isNotBlank()) map[k] = URLDecoder.decode(v, StandardCharsets.UTF_8.name())
        }
        return map
    }
}

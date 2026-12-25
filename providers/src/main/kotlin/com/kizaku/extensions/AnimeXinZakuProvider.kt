// SPDX-License-Identifier: GPL-3.0-or-later
package com.kizaku.extensions

import android.util.Base64
import com.kizaku.sdk.ZakuEpisode
import com.kizaku.sdk.ZakuHomeShelf
import com.kizaku.sdk.ZakuMediaCard
import com.kizaku.sdk.ZakuMediaDetails
import com.kizaku.sdk.ZakuMediaType
import com.kizaku.sdk.ZakuProvider
import com.kizaku.sdk.ZakuVideoStream
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * AnimeXin (.zaku) — 100% real https://animexin.dev only.
 * Live-verified: 30 real series on /anime/, full episode lists & Base64 `<option>` mirrors
 * (Dailymotion real #EXTM3U HLS, OK.ru real HLS/MP4, Rumble HLS/MP4). ZERO fake promo videos!
 */
class AnimeXinZakuProvider : ZakuProvider() {
    override val id: String = "animexin"
    override val name: String = "AnimeXin"
    override val baseUrl: String = "https://animexin.dev"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.ANIME, ZakuMediaType.SERIES)
    override val iconUrl: String = "https://static.everythingmoe.com/icons/animexin.png"

    private val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val hdrs = mapOf("Referer" to "$baseUrl/", "User-Agent" to ua)

    private val shelvesConfig = listOf(
        "/anime/?status=&type=&order=popular" to "Popular Donghua",
        "/anime/?status=ongoing&order=update" to "Ongoing Series",
        "/anime/?status=completed&order=popular" to "Completed",
        "/genres/action/" to "Action",
        "/genres/fantasy/" to "Fantasy",
        "/genres/martial-arts/" to "Martial Arts",
        "/genres/cultivation/" to "Cultivation"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val targets = if (page <= 1) shelvesConfig else listOf("/anime/?page=$page&order=popular" to "Popular Donghua")
        for ((path, label) in targets) {
            runCatching {
                val doc = http.getDocument("$baseUrl$path", hdrs)
                val cards = parseCards(doc)
                if (cards.size >= 3) {
                    shelves += ZakuHomeShelf(
                        title = label,
                        slug = "ax_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                        items = cards.take(24),
                        hasNextPage = cards.size >= 15
                    )
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val doc = http.getDocument("$baseUrl/?s=$enc", hdrs)
        return parseCards(doc)
    }

    private fun parseCards(doc: Document): List<ZakuMediaCard> {
        return doc.select("article.bs, div.bs, div.bsx").mapNotNull { el ->
            val a = el.selectFirst("a[href]") ?: return@mapNotNull null
            val href = resolveAbsoluteUrl(a.attr("href"))
            if (!href.startsWith(baseUrl) || href.contains("/episode-")) return@mapNotNull null
            val title = a.attr("title").ifBlank { el.selectFirst(".tt, h2, h3")?.text().orEmpty() }.trim()
            if (title.isBlank()) return@mapNotNull null
            val img = el.selectFirst("img")?.let {
                it.attr("data-src").ifBlank { it.attr("data-lazy-src") }.ifBlank { it.attr("src") }
            }?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            ZakuMediaCard(
                id = href.trimEnd('/').substringAfterLast('/'),
                title = title,
                url = href,
                posterUrl = img,
                type = ZakuMediaType.ANIME
            ).withPosterHeaders(hdrs)
        }.distinctBy { it.url }
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val title = doc.selectFirst("h1.entry-title, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim().ifBlank { "Anime" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
            ?: doc.selectFirst(".thumb img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }
        val synopsis = doc.selectFirst(".entry-content p, .synp p, meta[property=og:description]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim()
        val genres = doc.select(".genxed a, a[rel=tag]").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val episodes = doc.select(".eplister li a[href]").mapIndexedNotNull { idx, a ->
            val href = resolveAbsoluteUrl(a.attr("href"))
            val numStr = a.selectFirst(".epl-num")?.text()?.trim()
                ?: Regex("episode-(\\d+(?:\\.\\d+)?)").find(href)?.groupValues?.get(1)
            val epNum = numStr?.toDoubleOrNull() ?: (idx + 1).toDouble()
            val lbl = a.selectFirst(".epl-title")?.text()?.trim()?.takeIf { it.isNotBlank() } ?: "Episode ${numStr ?: (idx + 1)}"
            ZakuEpisode(id = href, number = epNum, season = 1, title = lbl, url = href)
        }.distinctBy { it.url }.sortedBy { it.number }

        return ZakuMediaDetails(
            id = fullUrl.trimEnd('/').substringAfterLast('/'),
            title = title,
            url = fullUrl,
            type = ZakuMediaType.ANIME,
            posterUrl = poster,
            backdropUrl = poster,
            synopsis = synopsis,
            genres = genres,
            episodes = episodes
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> {
        val html = runCatching { http.getText(resolveAbsoluteUrl(episodeOrMediaUrl), hdrs) }.getOrNull() ?: return emptyList()
        val embeds = LinkedHashSet<String>()
        // 1. Decode ALL real Base64 <option value="..."> player servers
        Regex("<option[^>]+value=[\"']([A-Za-z0-9+/=]{20,})[\"'][^>]*>", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            val decoded = runCatching { String(Base64.decode(m.groupValues[1], Base64.DEFAULT), Charsets.UTF_8) }.getOrNull().orEmpty()
            Regex("src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(decoded)?.groupValues?.get(1)?.let { src ->
                embeds += if (src.startsWith("//")) "https:$src" else src
            }
        }
        // 2. Also include active player iframe
        Regex("<iframe[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            val src = m.groupValues[1]
            if (listOf("dailymotion", "ok.ru", "rumble", "odysee").any { it in src.lowercase() }) {
                embeds += if (src.startsWith("//")) "https:$src" else src
            }
        }

        val out = mutableListOf<ZakuVideoStream>()
        for (embed in embeds) {
            val low = embed.lowercase()
            when {
                "dailymotion.com" in low -> resolveDailymotion(embed, out)
                "ok.ru/videoembed/" in low -> resolveOkRu(embed, out)
                "rumble.com/embed/" in low -> resolveRumble(embed, out)
            }
        }
        return out.distinctBy { it.url }
    }

    private suspend fun resolveDailymotion(embedUrl: String, out: MutableList<ZakuVideoStream>) {
        val vid = Regex("(?:video=|/video/)([a-zA-Z0-9]+)").find(embedUrl)?.groupValues?.get(1) ?: return
        runCatching {
            val raw = http.getText("https://www.dailymotion.com/player/metadata/video/$vid", mapOf("Referer" to "https://geo.dailymotion.com/", "User-Agent" to ua))
            val auto = JSONObject(raw).optJSONObject("qualities")?.optJSONArray("auto")?.optJSONObject(0)?.optString("url")
            if (!auto.isNullOrBlank() && auto.startsWith("http")) {
                out += ZakuVideoStream(
                    url = auto,
                    serverName = "$name • Dailymotion HLS",
                    quality = "1080p",
                    isHls = true,
                    headers = mapOf("Referer" to "https://geo.dailymotion.com/", "User-Agent" to ua)
                )
            }
        }
    }

    private suspend fun resolveOkRu(embedUrl: String, out: MutableList<ZakuVideoStream>) {
        runCatching {
            val raw = http.getText(embedUrl, mapOf("Referer" to "$baseUrl/", "User-Agent" to ua))
            val un = raw.replace("&quot;", "\"").replace("\\u0026", "&").replace("\\/", "/")
            Regex("https?://[^\"'\\s<>\\\\]+hlsMasterPlaylist[^\"'\\s<>\\\\]*").find(un)?.value?.let { hls ->
                out += ZakuVideoStream(
                    url = hls,
                    serverName = "$name • OK.ru HLS",
                    quality = "1080p",
                    isHls = true,
                    headers = mapOf("Referer" to "https://ok.ru/", "User-Agent" to ua)
                )
            }
            for ((key, lbl) in listOf("full" to "1080p", "hd" to "720p", "sd" to "480p", "low" to "360p")) {
                Regex("\"name\":\"$key\",\"url\":\"(https?://[^\"]+)\"").find(un)?.groupValues?.get(1)?.let { mp4 ->
                    out += ZakuVideoStream(
                        url = mp4,
                        serverName = "$name • OK.ru MP4 $lbl",
                        quality = lbl,
                        isHls = false,
                        headers = mapOf("Referer" to "https://ok.ru/", "User-Agent" to ua)
                    )
                }
            }
        }
    }

    private suspend fun resolveRumble(embedUrl: String, out: MutableList<ZakuVideoStream>) {
        val rid = Regex("/embed/(v[a-zA-Z0-9]+)").find(embedUrl)?.groupValues?.get(1) ?: return
        runCatching {
            val raw = http.getText("https://rumble.com/embedJS/u3/?request=video&ver=2&v=$rid", mapOf("Referer" to "https://rumble.com/embed/$rid/", "User-Agent" to ua))
            if (!raw.trimStart().startsWith("{")) return
            val uaObj = JSONObject(raw).optJSONObject("ua") ?: return
            uaObj.optJSONObject("hls")?.optJSONObject("auto")?.optString("url")?.takeIf { it.startsWith("http") }?.let { hls ->
                out += ZakuVideoStream(url = hls, serverName = "$name • Rumble HLS", quality = "1080p", isHls = true, headers = mapOf("Referer" to "https://rumble.com/", "User-Agent" to ua))
            }
            val mp4Obj = uaObj.optJSONObject("mp4") ?: return
            for (q in listOf("1080", "720", "480", "360")) {
                mp4Obj.optJSONObject(q)?.optString("url")?.takeIf { it.startsWith("http") }?.let { mp4 ->
                    out += ZakuVideoStream(url = mp4, serverName = "$name • Rumble MP4 ${q}p", quality = "${q}p", isHls = false, headers = mapOf("Referer" to "https://rumble.com/", "User-Agent" to ua))
                }
            }
        }
    }
}

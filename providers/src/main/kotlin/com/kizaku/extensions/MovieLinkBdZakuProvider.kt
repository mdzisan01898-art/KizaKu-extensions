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
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * MovieLinkBD (.zaku) — 100% real https://qu8qwu.movielinkbd.cx only.
 * Live-verified: /type/movies, /type/series, /anime, language & genre shelves, /search?q=,
 * TMDB HD posters, and window.__PD2 HLS master.m3u8 (HTTP 200 #EXTM3U + fMP4 206 + subtitles).
 */
class MovieLinkBdZakuProvider : ZakuProvider() {
    override val id: String = "movielinkbd"
    override val name: String = "MovieLinkBD"
    override val baseUrl: String = "https://qu8qwu.movielinkbd.cx"
    override val language: String = "multi"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.MOVIE, ZakuMediaType.SERIES, ZakuMediaType.ANIME)
    override val iconUrl: String = "https://img.movielinkapp.com/img/kmovielinkbd.png"

    private val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val hdrs = mapOf("Referer" to "$baseUrl/", "User-Agent" to ua, "Accept-Language" to "en-US,en;q=0.9")

    private val shelvesConfig = listOf(
        "/type/movies" to "Movies",
        "/type/series" to "Series",
        "/anime" to "Anime",
        "/language/hindi-dubbed" to "Hindi Dubbed",
        "/language/bangla-dubbed" to "Bangla Dubbed",
        "/language/dual-audio" to "Dual Audio",
        "/bollywood" to "Bollywood",
        "/genre/action" to "Action",
        "/genre/thriller" to "Thriller",
        "/genre/horror" to "Horror",
        "/genre/romance" to "Romance"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val targets = if (page <= 1) shelvesConfig else listOf("/type/movies?page=$page" to "Movies")
        for ((path, label) in targets) {
            runCatching {
                val doc = http.getDocument("$baseUrl$path", hdrs)
                val cards = parseCards(doc)
                if (cards.size >= 3) {
                    shelves += ZakuHomeShelf(
                        title = label,
                        slug = "mlbd_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                        items = cards.take(30),
                        hasNextPage = cards.size >= 12
                    )
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val urls = listOf(
            if (page <= 1) "$baseUrl/search?q=$enc" else "$baseUrl/search?q=$enc&page=$page",
            "$baseUrl/?s=$enc"
        )
        for (u in urls) {
            val cards = runCatching { parseCards(http.getDocument(u, hdrs)) }.getOrDefault(emptyList())
            if (cards.isNotEmpty()) return cards
        }
        return emptyList()
    }

    private fun parseCards(doc: Document): List<ZakuMediaCard> {
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (card in doc.select("div.movie-card")) {
            val a = card.selectFirst("a[href*=/movie/], a[href*=/series/]") ?: continue
            val href = resolveAbsoluteUrl(a.attr("href"))
            if (out.containsKey(href)) continue
            val imgEl = card.selectFirst("img")
            val poster = imgEl?.let {
                it.attr("data-src").takeIf { s -> s.startsWith("http") }
                    ?: it.attr("src").takeIf { s -> s.startsWith("http") && !s.startsWith("data:") }
            } ?: continue
            val title = imgEl.attr("title").ifBlank { imgEl.attr("alt") }
                .ifBlank { card.selectFirst("h2, h3, .title, .movie-title")?.text().orEmpty() }
                .trim()
            if (title.length < 2) continue
            val type = if (href.contains("/series/")) ZakuMediaType.SERIES else ZakuMediaType.MOVIE
            val year = Regex("\\b(19|20)\\d{2}\\b").find(title)?.value?.toIntOrNull()
            out[href] = ZakuMediaCard(
                id = href.trimEnd('/').substringAfterLast('/'),
                title = title,
                url = href,
                posterUrl = poster,
                type = type,
                year = year
            ).withPosterHeaders(mapOf("User-Agent" to ua))
        }
        return out.values.toList()
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val title = doc.selectFirst("h1, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().replace(Regex("\\s+"), " ").trim().ifBlank { "Title" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
        val synopsis = doc.selectFirst("meta[property=og:description], div.story, div.description, div.plot")
            ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }
            .orEmpty().trim()
        val genres = doc.select("a[href*=/genre/]").map { it.text().trim() }
            .filter { it.isNotBlank() && it.length < 28 }.distinct()

        val pd2 = extractPd2(doc.html())
        val episodes = mutableListOf<ZakuEpisode>()
        val epArr = pd2?.optJSONArray("episodes")
        val iframePath = doc.selectFirst("iframe[src*=/p/]")?.attr("src").orEmpty()
        val playerRef = if (iframePath.isNotBlank()) resolveAbsoluteUrl(iframePath) else fullUrl

        if (epArr != null && epArr.length() > 0) {
            for (i in 0 until epArr.length()) {
                val ep = epArr.optJSONObject(i) ?: continue
                val master = ep.optString("master")
                if (!master.startsWith("http")) continue
                val num = ep.optDouble("number", (i + 1).toDouble())
                val epLabel = ep.optString("label").ifBlank { "Episode ${i + 1}" }
                // Embed direct master URL & player ref safely via hash fragment
                episodes += ZakuEpisode(
                    id = "${fullUrl.substringAfterLast('/')}_ep_${i + 1}",
                    number = if (num <= 0.0) 1.0 else num,
                    season = 1,
                    title = epLabel,
                    url = "$playerRef#ep=$i"
                )
            }
        }

        val isSeries = fullUrl.contains("/series/") || episodes.size > 1
        return ZakuMediaDetails(
            id = fullUrl.trimEnd('/').substringAfterLast('/'),
            title = title,
            url = fullUrl,
            type = if (isSeries) ZakuMediaType.SERIES else ZakuMediaType.MOVIE,
            posterUrl = poster,
            backdropUrl = poster,
            synopsis = synopsis,
            year = Regex("\\b(19|20)\\d{2}\\b").find(title)?.value?.toIntOrNull(),
            genres = genres,
            episodes = episodes,
            directPlayUrl = if (episodes.isEmpty()) playerRef else null
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> {
        val raw = resolveAbsoluteUrl(episodeOrMediaUrl)
        val epIdx = Regex("#ep=(\\d+)$").find(raw)?.groupValues?.get(1)?.toIntOrNull()
        val pageUrl = raw.substringBefore("#")

        val playerUrl = if (pageUrl.contains("/p/")) {
            pageUrl
        } else {
            val doc = http.getDocument(pageUrl, hdrs)
            val ifr = doc.selectFirst("iframe[src*=/p/]")?.attr("src") ?: return emptyList()
            resolveAbsoluteUrl(ifr)
        }

        val html = http.getText(playerUrl, hdrs)
        val pd2 = extractPd2(html) ?: return emptyList()
        val langs = pd2.optString("langs").takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()

        val subs = mutableListOf<ZakuSubtitleTrack>()
        val subArr: JSONArray? = pd2.optJSONArray("subs")
        if (subArr != null) {
            for (i in 0 until subArr.length()) {
                val t = subArr.optJSONObject(i) ?: continue
                val su = t.optString("url")
                if (su.startsWith("http")) {
                    val lbl = t.optString("label", "English")
                    subs += ZakuSubtitleTrack(
                        language = t.optString("lang", lbl),
                        label = lbl,
                        url = su,
                        format = if (su.endsWith(".srt", true)) "srt" else "vtt"
                    )
                }
            }
        }

        val out = mutableListOf<ZakuVideoStream>()
        val epObj = epIdx?.let { pd2.optJSONArray("episodes")?.optJSONObject(it) }
        val master = epObj?.optString("master")?.takeIf { it.startsWith("http") }
            ?: pd2.optString("master").takeIf { it.startsWith("http") }
        val streamHdrs = mapOf("Referer" to playerUrl, "Origin" to baseUrl, "User-Agent" to ua)

        if (!master.isNullOrBlank()) {
            out += ZakuVideoStream(
                url = master,
                serverName = "Primary HLS$langs",
                quality = "1080p",
                isHls = true,
                headers = streamHdrs,
                subtitles = subs
            )
            // Also offer backup pool mirrors from window.__PD2.hlsPool
            val pool = pd2.optJSONArray("hlsPool")
            if (pool != null) {
                for (i in 0 until pool.length()) {
                    val host = pool.optString(i).trimEnd('/')
                    if (!host.startsWith("http") || master.startsWith(host)) continue
                    val alt = master.replace(Regex("^https?://[^/]+"), host)
                    out += ZakuVideoStream(
                        url = alt,
                        serverName = "Backup Mirror ${i + 1} HLS$langs",
                        quality = "1080p",
                        isHls = true,
                        headers = streamHdrs,
                        subtitles = subs
                    )
                }
            }
        }
        return out.distinctBy { it.url }
    }

    private fun extractPd2(html: String): JSONObject? = runCatching {
        val marker = html.indexOf("window.__PD2")
        if (marker < 0) return null
        val start = html.indexOf('{', marker)
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        var end = -1
        for (i in start until html.length) {
            val c = html[i]
            if (inStr) {
                if (esc) { esc = false }
                else if (c == '\\') { esc = true }
                else if (c == '"') { inStr = false }
            } else {
                when (c) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) { end = i + 1; break }
                    }
                }
            }
        }
        if (end <= start) return null
        JSONObject(html.substring(start, end))
    }.getOrNull()
}

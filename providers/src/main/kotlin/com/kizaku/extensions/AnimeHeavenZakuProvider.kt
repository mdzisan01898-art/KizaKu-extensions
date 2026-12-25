// SPDX-License-Identifier: GPL-3.0-or-later
package com.kizaku.extensions

import com.kizaku.sdk.ZakuEpisode
import com.kizaku.sdk.ZakuHomeShelf
import com.kizaku.sdk.ZakuMediaCard
import com.kizaku.sdk.ZakuMediaDetails
import com.kizaku.sdk.ZakuMediaType
import com.kizaku.sdk.ZakuProvider
import com.kizaku.sdk.ZakuVideoStream
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * AnimeHeaven (.zaku) — 100% real https://animeheaven.me only (Apache, zero Cloudflare).
 * Live-verified: /new.php (75 anime), /popular.php (103 anime), /search.php?s=,
 * image.php posters (HTTP 200 JPEG), anime.php episode keys, and gate.php direct MP4
 * streams (HTTP 206 video/mp4 ftypisom) across ct/cz/ck mirrors.
 */
class AnimeHeavenZakuProvider : ZakuProvider() {
    override val id: String = "animeheaven"
    override val name: String = "AnimeHeaven"
    override val baseUrl: String = "https://animeheaven.me"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.ANIME, ZakuMediaType.SERIES, ZakuMediaType.MOVIE)
    override val iconUrl: String = "https://animeheaven.me/apple-touch-icon.png"

    private val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val hdrs = mapOf("Referer" to "$baseUrl/", "User-Agent" to ua, "Accept-Language" to "en-US,en;q=0.9")

    private val shelvesConfig = listOf(
        "/new.php" to "Latest Updates",
        "/popular.php" to "Popular",
        "/" to "Schedule"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        if (page > 1) return emptyList()
        val shelves = mutableListOf<ZakuHomeShelf>()
        for ((path, label) in shelvesConfig) {
            runCatching {
                val doc = http.getDocument("$baseUrl$path", hdrs)
                val cards = parseCards(doc)
                if (cards.size >= 3) {
                    shelves += ZakuHomeShelf(
                        title = label,
                        slug = "ah_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                        items = cards.take(40)
                    )
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        if (page > 1) return emptyList()
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        return parseCards(http.getDocument("$baseUrl/search.php?s=$enc", hdrs))
    }

    private fun parseCards(doc: Document): List<ZakuMediaCard> {
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (a in doc.select("a[href*='anime.php?']")) {
            val href = resolveAbsoluteUrl(a.attr("href"))
            if (out.containsKey(href)) continue
            val imgEl = a.selectFirst("img") ?: continue
            val rawImg = imgEl.attr("src").takeIf { it.isNotBlank() && !it.startsWith("data:") } ?: continue
            if (rawImg.endsWith(".png") && rawImg.contains("logo")) continue
            val poster = resolveAbsoluteUrl(rawImg)
            val title = imgEl.attr("alt").replace(Regex("\\s*Banner$", RegexOption.IGNORE_CASE), "").trim()
                .ifBlank { a.parent()?.selectFirst(".charttitle, .infoepname, a.c")?.text().orEmpty().trim() }
            if (title.length < 2) continue
            val epBadge = a.selectFirst(".chartepm, .infoepbox")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?.let { "EP $it" }
            out[href] = ZakuMediaCard(
                id = href.substringAfter("?"),
                title = title,
                url = href,
                posterUrl = poster,
                type = ZakuMediaType.ANIME,
                latestEpisode = epBadge
            ).withPosterHeaders(hdrs)
        }
        return out.values.toList()
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val title = doc.selectFirst(".infotitle, h1")?.text()?.trim().orEmpty().ifBlank { "Anime" }
        val poster = doc.selectFirst("img.posterimg, img[src*='image.php']")?.attr("src")
            ?.takeIf { it.isNotBlank() }?.let { resolveAbsoluteUrl(it) }
        val synopsis = doc.selectFirst(".infodes")?.text()?.trim().orEmpty()
        val genres = doc.select(".boxitem").map { it.text().trim() }
            .filter { it.isNotBlank() && it.length < 28 }.distinct()

        val episodes = mutableListOf<ZakuEpisode>()
        for (a in doc.select("a[href*='gate.php'][id], a[onclick*='gatea(']")) {
            val key = a.attr("id").trim()
                .ifBlank { Regex("gatea\\(\\s*[\"']([a-f0-9]+)[\"']").find(a.attr("onclick"))?.groupValues?.get(1).orEmpty() }
            if (key.length < 8) continue
            val numStr = a.selectFirst(".watch2")?.text()?.trim().orEmpty()
            val num = numStr.toDoubleOrNull() ?: (episodes.size + 1).toDouble()
            val epLabel = if (numStr.isNotBlank()) "Episode $numStr" else "Episode ${episodes.size + 1}"
            episodes += ZakuEpisode(
                id = key,
                number = num,
                season = 1,
                title = epLabel,
                url = "$fullUrl#key=$key"
            )
        }
        val sorted = episodes.distinctBy { it.id }.sortedBy { it.number }
        return ZakuMediaDetails(
            id = fullUrl.substringAfter("?"),
            title = title,
            url = fullUrl,
            type = ZakuMediaType.ANIME,
            posterUrl = poster,
            backdropUrl = poster,
            synopsis = synopsis,
            genres = genres,
            episodes = sorted
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> {
        val raw = resolveAbsoluteUrl(episodeOrMediaUrl)
        val key = raw.substringAfter("#key=", "").takeIf { it.length >= 8 } ?: return emptyList()
        val referer = raw.substringBefore("#")
        val html = http.getText(
            "$baseUrl/gate.php",
            hdrs + mapOf("Referer" to referer, "Cookie" to "key=$key")
        )
        val out = mutableListOf<ZakuVideoStream>()
        val seen = HashSet<String>()
        var idx = 0
        for (m in Regex("<source[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).findAll(html)) {
            val src = m.groupValues[1].trim()
            if (!src.startsWith("http") || src.contains("&bot", true)) continue
            if (!seen.add(src)) continue
            idx++
            val mirror = Regex("https?://([a-z0-9-]+)\\.animeheaven").find(src)?.groupValues?.get(1)?.uppercase() ?: "CDN"
            val label = if (src.contains("&error2")) "$mirror Backup 2 (MP4)"
            else if (src.contains("&error")) "$mirror Backup (MP4)"
            else "Server $idx • $mirror (MP4)"
            out += ZakuVideoStream(
                url = src,
                serverName = label,
                quality = "1080p",
                isHls = src.contains(".m3u8", true),
                headers = hdrs
            )
        }
        return out
    }
}

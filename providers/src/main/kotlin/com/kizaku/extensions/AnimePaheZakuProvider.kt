// SPDX-License-Identifier: GPL-3.0-or-later
package com.kizaku.extensions

import android.util.Base64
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
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AnimePahe.ch (.zaku) provider:
 * - Real animepahe.ch logo
 * - Clean HTML parsing (filters out "Text Mode" / blank nav links!)
 * - 14+ rich genre shelves
 * - MegaPlay AES-256-CBC direct HLS decryption + VTT subtitles
 */
class AnimePaheZakuProvider : ZakuProvider() {
    override val id: String = "animepahe"
    override val name: String = "AnimePahe"
    override val baseUrl: String = "https://animepahe.ch"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.ANIME, ZakuMediaType.SERIES, ZakuMediaType.MOVIE)
    override val iconUrl: String = "https://raw.githubusercontent.com/mdzisan01898-art/KizaKu-extensions/main/icons/animepahe.png"

    private val navBlacklist = setOf("text mode", "home", "bookmark", "a-z list", "series", "genres", "schedule")

    private val genreShelves = listOf(
        "action" to "Action Anime",
        "fantasy" to "Fantasy Anime",
        "adventure" to "Adventure",
        "comedy" to "Comedy",
        "drama" to "Drama",
        "isekai" to "Isekai",
        "mystery" to "Mystery",
        "romance" to "Romance",
        "shounen" to "Shounen",
        "seinen" to "Seinen",
        "supernatural" to "Supernatural",
        "psychological" to "Psychological",
        "historical" to "Historical",
        "suspense" to "Suspense"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val mainUrl = if (page <= 1) "$baseUrl/series/" else "$baseUrl/series/page/$page/"
        runCatching {
            val doc = http.getDocument(mainUrl)
            val cards = parseCards(doc)
            if (cards.isNotEmpty()) {
                shelves += ZakuHomeShelf(
                    title = "AnimePahe Series",
                    slug = "animepahe_series",
                    items = cards,
                    hasNextPage = cards.size >= 12
                )
            }
        }
        if (page <= 1) {
            for ((slug, label) in genreShelves.take(10)) {
                runCatching {
                    val doc = http.getDocument("$baseUrl/genres/$slug/")
                    val cards = parseCards(doc)
                    if (cards.size >= 3) {
                        shelves += ZakuHomeShelf(title = label, slug = "animepahe_$slug", items = cards.take(24))
                    }
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val doc = http.getDocument("$baseUrl/?s=$enc")
        return parseCards(doc)
    }

    private fun parseCards(doc: org.jsoup.nodes.Document): List<ZakuMediaCard> {
        val hdrs = mapOf("Referer" to "$baseUrl/")
        return doc.select("article.bs, div.bs, div.bsx, div.utao").mapNotNull { el ->
            val a = el.selectFirst("a[href*=/series/]") ?: el.selectFirst("a[href]") ?: return@mapNotNull null
            val href = resolveAbsoluteUrl(a.attr("href"))
            if (!href.contains("/series/") || href.trimEnd('/').endsWith("/series")) return@mapNotNull null
            val title = a.attr("title").ifBlank { el.selectFirst(".tt, h2, h3, .luf h4")?.text().orEmpty() }.trim()
            if (title.isBlank() || title.lowercase() in navBlacklist) return@mapNotNull null
            val img = el.selectFirst("img")?.let {
                it.attr("data-src").ifBlank { it.attr("data-lazy-src") }.ifBlank { it.attr("src") }
            }?.takeIf { it.isNotBlank() && !it.startsWith("data:") }?.let { resolveAbsoluteUrl(it) }
                ?: return@mapNotNull null
            ZakuMediaCard(
                id = href.trimEnd('/').substringAfterLast('/'),
                title = title,
                url = href,
                posterUrl = img,
                type = ZakuMediaType.ANIME,
                posterHeaders = hdrs
            )
        }.distinctBy { it.url }
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl)
        val title = doc.selectFirst("h1.entry-title, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }?.substringBefore(" – ")?.substringBefore(" | ")?.trim().orEmpty()
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { resolveAbsoluteUrl(it) }
        val synopsis = doc.selectFirst(".entry-content p, .synp p, meta[property=og:description]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim()
        val genres = doc.select(".genxed a, a[rel=tag]").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()

        val epLinks = doc.select(".eplister a[href], a[href*=-episode-]").mapNotNull { a ->
            val href = resolveAbsoluteUrl(a.attr("href"))
            if (!href.contains("episode-", true)) return@mapNotNull null
            val numStr = Regex("episode-(\\d+(?:\\.\\d+)?)").find(href)?.groupValues?.get(1) ?: return@mapNotNull null
            val epNum = numStr.toDoubleOrNull() ?: return@mapNotNull null
            val label = a.selectFirst(".epl-title")?.text()?.takeIf { it.isNotBlank() } ?: "Episode $numStr"
            ZakuEpisode(
                id = href.trimEnd('/').substringAfterLast('/'),
                number = epNum,
                season = 1,
                title = label,
                url = href
            )
        }.distinctBy { it.url }.sortedBy { it.number }

        return ZakuMediaDetails(
            id = fullUrl.trimEnd('/').substringAfterLast('/'),
            title = title.ifBlank { "Anime" },
            url = fullUrl,
            type = ZakuMediaType.ANIME,
            posterUrl = poster,
            backdropUrl = poster,
            synopsis = synopsis,
            genres = genres,
            episodes = epLinks
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> {
        val epUrl = resolveAbsoluteUrl(episodeOrMediaUrl)
        val html = http.getText(epUrl, mapOf("Referer" to "$baseUrl/"))
        val streams = mutableListOf<ZakuVideoStream>()

        val mpUrls = Regex("https?://megaplay\\.[a-z]+/[^\"'\\s<>]+").findAll(html).map { it.value }.distinct().toList()
        for (mp in mpUrls) {
            resolveMegaPlay(mp, epUrl)?.let { streams += it }
        }
        Regex("https?://[^\"'\\s<>\\\\]+\\.(?:m3u8|mp4)(?:\\?[^\"'\\s<>\\\\]*)?", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { it.value.replace("\\/", "/") }
            .distinct()
            .take(4)
            .forEach { direct ->
                streams += ZakuVideoStream(
                    url = direct,
                    serverName = "AnimePahe • Direct",
                    quality = if (direct.contains("1080")) "1080p" else "Auto",
                    isHls = direct.contains(".m3u8", true),
                    headers = mapOf("Referer" to "$baseUrl/")
                )
            }
        return streams.distinctBy { it.url }
    }

    private suspend fun resolveMegaPlay(embedUrl: String, referer: String): ZakuVideoStream? {
        return runCatching {
            val html = http.getText(embedUrl, mapOf("Referer" to referer))
            val dataId = Regex("data-id=\"(\\d+)\"").find(html)?.groupValues?.get(1) ?: return null
            val u = URI(embedUrl)
            val host = "${u.scheme}://${u.authority}"
            val raw = runCatching {
                http.getText(
                    "$host/stream/getSourcesNew?id=$dataId",
                    mapOf("Referer" to embedUrl, "X-Requested-With" to "XMLHttpRequest")
                )
            }.getOrElse {
                http.getText(
                    "$host/stream/getSources?id=$dataId",
                    mapOf("Referer" to embedUrl, "X-Requested-With" to "XMLHttpRequest")
                )
            }
            if (!raw.trimStart().startsWith("{")) return null
            val root = JSONObject(raw)
            val subs = mutableListOf<ZakuSubtitleTrack>()
            val tracks: JSONArray? = root.optJSONArray("tracks")
            if (tracks != null) {
                for (i in 0 until tracks.length()) {
                    val t = tracks.optJSONObject(i) ?: continue
                    val file = t.optString("file")
                    if (file.endsWith(".vtt", true) || file.endsWith(".srt", true)) {
                        val lbl = t.optString("label", "English")
                        subs += ZakuSubtitleTrack(language = lbl, label = lbl, url = file)
                    }
                }
            }
            val enc = root.optString("enc")
            val m3u8 = if (enc.isNotBlank()) decryptMegaPlayEnc(enc) else {
                root.optJSONObject("sources")?.optString("file")?.takeIf { it.startsWith("http") }
            } ?: return null
            ZakuVideoStream(
                url = m3u8,
                serverName = "AnimePahe • MegaPlay HLS",
                quality = "1080p",
                isHls = true,
                headers = mapOf("Referer" to "$host/", "Origin" to host),
                subtitles = subs
            )
        }.getOrNull()
    }

    private fun decryptMegaPlayEnc(enc: String): String? = runCatching {
        val std = enc.trim().replace('-', '+').replace('_', '/')
        val padded = std + "=".repeat((4 - std.length % 4) % 4)
        val ct = Base64.decode(padded, Base64.DEFAULT)
        val key = ByteArray(32).also {
            val k = "i?LMTAx0Q6,:}50U".toByteArray(Charsets.UTF_8)
            System.arraycopy(k, 0, it, 0, minOf(k.size, 32))
        }
        val iv = ByteArray(16).also {
            val v = "W0;27ToaUpl_P%'c".toByteArray(Charsets.UTF_8)
            System.arraycopy(v, 0, it, 0, minOf(v.size, 16))
        }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plain = String(cipher.doFinal(ct), Charsets.UTF_8)
        JSONObject(plain).optString("file").takeIf { it.startsWith("http") }
    }.getOrNull()
}

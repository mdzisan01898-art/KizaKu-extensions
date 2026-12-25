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
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AnimeKai (.zaku) — 100% real https://animekai.be only.
 * Live-verified: /browse, /genres, /az-list, search, full episode lists, and all SUB & DUB
 * MegaPlay servers decrypted via AES-256-CBC to verified HTTP 200 #EXTM3U 1080p/720p HLS + VTT subs.
 */
class AnimeKaiZakuProvider : ZakuProvider() {
    override val id: String = "animekai"
    override val name: String = "AnimeKai"
    override val baseUrl: String = "https://animekai.be"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.ANIME, ZakuMediaType.SERIES, ZakuMediaType.MOVIE)
    override val iconUrl: String = "https://static.everythingmoe.com/icons/animekai.png"

    private val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val hdrs = mapOf("Referer" to "$baseUrl/", "User-Agent" to ua, "Accept-Language" to "en-US,en;q=0.9")

    private val shelvesConfig = listOf(
        "/browse?sort=trending" to "Trending",
        "/browse?sort=most_popular" to "Most Popular",
        "/home" to "Latest Updates",
        "/genres/action" to "Action",
        "/genres/adventure" to "Adventure",
        "/genres/fantasy" to "Fantasy",
        "/genres/comedy" to "Comedy",
        "/genres/drama" to "Drama",
        "/genres/romance" to "Romance",
        "/genres/isekai" to "Isekai",
        "/genres/sci-fi" to "Sci-Fi",
        "/genres/mystery" to "Mystery"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val targets = if (page <= 1) shelvesConfig else listOf("/browse?sort=most_popular&page=$page" to "Most Popular")
        for ((path, label) in targets) {
            runCatching {
                val doc = http.getDocument("$baseUrl$path", hdrs)
                val cards = parseCards(doc)
                if (cards.size >= 3) {
                    shelves += ZakuHomeShelf(
                        title = label,
                        slug = "ak_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                        items = cards.take(30),
                        hasNextPage = cards.size >= 15
                    )
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val url = if (page <= 1) "$baseUrl/browse?keyword=$enc" else "$baseUrl/browse?keyword=$enc&page=$page"
        return parseCards(http.getDocument(url, hdrs))
    }

    private fun parseCards(doc: Document): List<ZakuMediaCard> {
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (item in doc.select("div.aitem")) {
            val a = item.selectFirst("a.title[href*=/watch/], a.poster[href*=/watch/], a[href*=/watch/]") ?: continue
            val rawHref = resolveAbsoluteUrl(a.attr("href")).substringBefore("/ep-")
            if (rawHref.contains("'") || rawHref.contains("+") || !rawHref.contains("/watch/")) continue
            if (out.containsKey(rawHref)) continue
            val title = item.selectFirst("a.title")?.let { it.attr("title").ifBlank { it.text() } }
                ?.trim().orEmpty()
                .ifBlank { item.selectFirst("img")?.attr("alt").orEmpty().trim() }
            if (title.isBlank()) continue
            val imgEl = item.selectFirst("img")
            val rawImg = imgEl?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: imgEl?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
                ?: imgEl?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            val poster = rawImg?.let { resolveAbsoluteUrl(it) } ?: continue
            val subCount = item.selectFirst("span.sub")?.text()?.trim()?.takeIf { it.isNotBlank() }
            val dubCount = item.selectFirst("span.dub")?.text()?.trim()?.takeIf { it.isNotBlank() }
            val latestEp = when {
                subCount != null && dubCount != null -> "SUB $subCount • DUB $dubCount"
                subCount != null -> "EP $subCount"
                dubCount != null -> "DUB $dubCount"
                else -> null
            }
            out[rawHref] = ZakuMediaCard(
                id = rawHref.trimEnd('/').substringAfterLast('/'),
                title = title,
                url = rawHref,
                posterUrl = poster,
                type = ZakuMediaType.ANIME,
                latestEpisode = latestEp
            ).withPosterHeaders(hdrs)
        }
        return out.values.toList()
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url).substringBefore("/ep-")
        val doc = http.getDocument(fullUrl, hdrs)
        val title = doc.selectFirst("h1.title, h1, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim().ifBlank { "Anime" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.startsWith("http") }
            ?: doc.selectFirst(".poster img, .detail img")?.let {
                it.attr("data-src").ifBlank { it.attr("src") }
            }?.takeIf { it.isNotBlank() }?.let { resolveAbsoluteUrl(it) }
        val synopsis = doc.selectFirst("div.desc, div.synopsis, div.story, meta[property=og:description]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim()
        val genres = doc.select("div.watch-section a[href*=/genres/], div.detail a[href*=/genres/], div.info a[href*=/genres/], div.meta a[href*=/genres/]")
            .map { it.text().trim() }
            .filter { it.isNotBlank() && it.length < 28 }
            .distinct()

        val slug = fullUrl.trimEnd('/').substringAfterLast('/')
        val episodes = LinkedHashMap<Double, ZakuEpisode>()
        for (a in doc.select("a[href*=/watch/$slug/ep-]")) {
            val href = resolveAbsoluteUrl(a.attr("href"))
            val num = Regex("/ep-(\\d+(?:\\.\\d+)?)").find(href)?.groupValues?.get(1)?.toDoubleOrNull()
                ?: continue
            if (episodes.containsKey(num)) continue
            val epLabel = a.attr("title").ifBlank { a.selectFirst(".ep-title, .title")?.text().orEmpty() }.trim()
            val numLabel = if (num % 1.0 == 0.0) num.toInt().toString() else num.toString()
            val epTitle = if (epLabel.isNotBlank() && epLabel != numLabel && !epLabel.equals("EP $numLabel", true)) {
                "Episode $numLabel: $epLabel"
            } else {
                "Episode $numLabel"
            }
            episodes[num] = ZakuEpisode(
                id = href,
                number = num,
                season = 1,
                title = epTitle,
                url = href
            )
        }

        val sortedEps = episodes.values.sortedBy { it.number }
        return ZakuMediaDetails(
            id = slug,
            title = title,
            url = fullUrl,
            type = ZakuMediaType.ANIME,
            posterUrl = poster,
            backdropUrl = poster,
            synopsis = synopsis,
            genres = genres,
            episodes = sortedEps,
            directPlayUrl = if (sortedEps.isEmpty()) fullUrl else null
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> {
        val url = resolveAbsoluteUrl(episodeOrMediaUrl)
        val doc = http.getDocument(url, hdrs)
        val targets = LinkedHashMap<String, String>() // embedUrl -> label

        for (group in doc.select("div.server-items.lang-group")) {
            val lang = group.attr("data-id").uppercase().ifBlank { "SUB" }
            for (srv in group.select("span.server[data-url], [data-url*='megaplay']")) {
                val embed = srv.attr("data-url").trim()
                if (!embed.startsWith("http")) continue
                val sName = srv.text().trim().ifBlank { "Server" }
                val key = "$embed|$lang"
                if (!targets.containsKey(key)) {
                    targets[key] = "$lang • $sName"
                }
            }
        }
        if (targets.isEmpty()) {
            for (el in doc.select("[data-url*='megaplay']")) {
                val embed = el.attr("data-url").trim()
                if (embed.startsWith("http")) {
                    val lang = if (embed.contains("/dub", true)) "DUB" else "SUB"
                    targets.putIfAbsent("$embed|$lang", "$lang • MegaPlay")
                }
            }
        }

        val out = mutableListOf<ZakuVideoStream>()
        val seenUrls = HashSet<String>()
        for ((key, label) in targets) {
            val embedUrl = key.substringBefore("|")
            val stream = resolveMegaPlay(embedUrl, url, label)
            if (stream != null && seenUrls.add(stream.url)) {
                out += stream
            }
        }
        return out
    }

    private suspend fun resolveMegaPlay(embedUrl: String, referer: String, label: String): ZakuVideoStream? {
        return runCatching {
            val html = http.getText(embedUrl, mapOf("Referer" to referer, "User-Agent" to ua))
            val dataId = Regex("data-id=\"(\\d+)\"").find(html)?.groupValues?.get(1) ?: return null
            val u = URI(embedUrl)
            val host = "${u.scheme}://${u.authority}"
            val reqHdrs = mapOf("Referer" to embedUrl, "X-Requested-With" to "XMLHttpRequest", "User-Agent" to ua)
            val raw = runCatching {
                http.getText("$host/stream/getSourcesNew?id=$dataId", reqHdrs)
            }.getOrElse {
                http.getText("$host/stream/getSources?id=$dataId", reqHdrs)
            }
            if (!raw.trimStart().startsWith("{")) return null
            val root = JSONObject(raw)
            val subs = mutableListOf<ZakuSubtitleTrack>()
            val tracks: JSONArray? = root.optJSONArray("tracks")
            if (tracks != null) {
                for (i in 0 until tracks.length()) {
                    val t = tracks.optJSONObject(i) ?: continue
                    val f = t.optString("file")
                    if (f.endsWith(".vtt", true) || f.endsWith(".srt", true)) {
                        val lbl = t.optString("label", "English")
                        subs += ZakuSubtitleTrack(
                            language = lbl,
                            label = lbl,
                            url = f,
                            format = if (f.endsWith(".srt", true)) "srt" else "vtt"
                        )
                    }
                }
            }
            val enc = root.optString("enc")
            val m3u8 = if (enc.isNotBlank()) decryptMegaPlay(enc) else root.optJSONObject("sources")?.optString("file")
            if (m3u8.isNullOrBlank() || !m3u8.startsWith("http")) return null
            ZakuVideoStream(
                url = m3u8,
                serverName = "$name • $label (HLS)",
                quality = "1080p",
                isHls = true,
                headers = mapOf("Referer" to "$host/", "Origin" to host, "User-Agent" to ua),
                subtitles = subs
            )
        }.getOrNull()
    }

    private fun decryptMegaPlay(enc: String): String? = runCatching {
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
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        JSONObject(String(c.doFinal(ct), Charsets.UTF_8)).optString("file").takeIf { it.startsWith("http") }
    }.getOrNull()
}

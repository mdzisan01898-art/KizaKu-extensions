// SPDX-License-Identifier: GPL-3.0-or-later
package com.kizaku.extensions

import com.kizaku.sdk.ZakuEpisode
import com.kizaku.sdk.ZakuHomeShelf
import com.kizaku.sdk.ZakuMediaCard
import com.kizaku.sdk.ZakuMediaDetails
import com.kizaku.sdk.ZakuMediaType
import com.kizaku.sdk.ZakuProvider
import com.kizaku.sdk.ZakuVideoStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * AnimeDekho (.zaku) — 100% real https://animedekho.tv only (Hindi / Tamil / Telugu / Multi-Audio).
 * Live-verified: /category/anime/, /category/hindi-dub/, /browse/?type=series,
 * /wp-json/dgt/v1/suggest?q=, /wp-json/dgt/v1/episodes, and POST /wp-json/dgt/v1/watch
 * ("gated": false) resolving Vidmoly HLS (#EXTM3U verified) & Ravok HLS.
 */
class AnimeDekhoZakuProvider : ZakuProvider() {
    override val id: String = "animedekho"
    override val name: String = "AnimeDekho"
    override val baseUrl: String = "https://animedekho.tv"
    override val language: String = "multi"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.ANIME, ZakuMediaType.SERIES, ZakuMediaType.MOVIE)
    override val iconUrl: String = "https://animedekho.tv/wp-content/uploads/2026/10/cropped-AnimeDekho-Favicon-192x192.png"

    private val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val hdrs = mapOf("Referer" to "$baseUrl/", "User-Agent" to ua, "Accept-Language" to "en-US,en;q=0.9")

    private val shelvesConfig = listOf(
        "/category/anime/" to "Anime",
        "/category/hindi-dub/" to "Hindi Dub",
        "/category/tamil/" to "Tamil Dub",
        "/category/telugu/" to "Telugu Dub",
        "/browse/?type=series" to "Series",
        "/browse/?type=movies" to "Movies",
        "/category/cartoon/" to "Cartoons"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val targets = if (page <= 1) shelvesConfig else listOf("/browse/?type=series&paged=$page" to "Series")
        for ((path, label) in targets) {
            runCatching {
                val doc = http.getDocument("$baseUrl$path", hdrs)
                val cards = parseCards(doc)
                if (cards.size >= 3) {
                    shelves += ZakuHomeShelf(
                        title = label,
                        slug = "ad_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                        items = cards.take(28),
                        hasNextPage = cards.size >= 15
                    )
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        if (page > 1) return emptyList()
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val raw = runCatching {
            http.getText("$baseUrl/wp-json/dgt/v1/suggest?q=$enc", hdrs + ("Accept" to "application/json"))
        }.getOrNull() ?: return emptyList()
        val arr = JSONObject(raw).optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<ZakuMediaCard>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val u = obj.optString("url")
            val t = obj.optString("title").trim()
            if (!u.startsWith("http") || t.isBlank()) continue
            val poster = obj.optString("poster").takeIf { it.startsWith("http") }
            val type = if (obj.optString("type").equals("movie", true)) ZakuMediaType.MOVIE else ZakuMediaType.ANIME
            out += ZakuMediaCard(
                id = obj.optString("id").ifBlank { u.trimEnd('/').substringAfterLast('/') },
                title = t,
                url = u,
                posterUrl = poster,
                type = type,
                year = obj.optInt("year", 0).takeIf { it > 1900 }
            ).withPosterHeaders(mapOf("User-Agent" to ua))
        }
        return out
    }

    private fun parseCards(doc: Document): List<ZakuMediaCard> {
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (a in doc.select("a.dgt-card[href]")) {
            val href = resolveAbsoluteUrl(a.attr("href"))
            if (href.contains("/episode/") || out.containsKey(href)) continue
            val imgEl = a.selectFirst("img")
            val poster = imgEl?.let {
                it.attr("data-src").takeIf { s -> s.startsWith("http") }
                    ?: it.attr("src").takeIf { s -> s.startsWith("http") && !s.startsWith("data:") }
            } ?: continue
            val title = a.selectFirst(".dgt-card__title, h2, h3, h4")?.text()?.trim().orEmpty()
                .ifBlank { imgEl.attr("alt").trim() }
                .ifBlank { href.trimEnd('/').substringAfterLast('/').replace('-', ' ') }
            if (title.length < 2) continue
            val type = if (href.contains("/movie/")) ZakuMediaType.MOVIE else ZakuMediaType.ANIME
            out[href] = ZakuMediaCard(
                id = a.attr("data-id").ifBlank { href.trimEnd('/').substringAfterLast('/') },
                title = title,
                url = href,
                posterUrl = poster,
                type = type
            ).withPosterHeaders(mapOf("User-Agent" to ua))
        }
        return out.values.toList()
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val title = doc.selectFirst("h1, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim().ifBlank { "Anime" }
        val poster = doc.select("meta[property=og:image]").map { it.attr("content") }
            .firstOrNull { it.contains("tmdb.org") }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
        val synopsis = doc.selectFirst("meta[property=og:description]")?.attr("content").orEmpty().trim()
        val seriesId = doc.selectFirst("[data-series]")?.attr("data-series")?.toIntOrNull()
            ?: Regex("\"id\":(\\d+)").find(doc.html())?.groupValues?.get(1)?.toIntOrNull()
            ?: 0

        val episodes = mutableListOf<ZakuEpisode>()
        if (seriesId > 0 && !fullUrl.contains("/movie/")) {
            for (season in 1..25) {
                val epRaw = runCatching {
                    http.getText("$baseUrl/wp-json/dgt/v1/episodes?series=$seriesId&season=$season", hdrs + ("Accept" to "application/json"))
                }.getOrNull() ?: break
                val epArr = runCatching { JSONObject(epRaw).optJSONArray("episodes") }.getOrNull() ?: break
                if (epArr.length() == 0) break
                for (i in 0 until epArr.length()) {
                    val e = epArr.optJSONObject(i) ?: continue
                    val epUrl = e.optString("url")
                    if (!epUrl.startsWith("http")) continue
                    val num = e.optDouble("episode", (i + 1).toDouble())
                    val lbl = e.optString("name").ifBlank { e.optString("label").ifBlank { "Episode ${i + 1}" } }
                    val thumb = e.optString("still").takeIf { it.startsWith("http") }
                    episodes += ZakuEpisode(
                        id = e.optString("id").ifBlank { epUrl },
                        number = num,
                        season = season,
                        title = lbl,
                        url = epUrl,
                        thumbnailUrl = thumb
                    )
                }
            }
        }
        return ZakuMediaDetails(
            id = if (seriesId > 0) seriesId.toString() else fullUrl.trimEnd('/').substringAfterLast('/'),
            title = title,
            url = fullUrl,
            type = if (fullUrl.contains("/movie/")) ZakuMediaType.MOVIE else ZakuMediaType.ANIME,
            posterUrl = poster,
            backdropUrl = poster,
            synopsis = synopsis,
            episodes = episodes,
            directPlayUrl = if (episodes.isEmpty()) fullUrl else null
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = withContext(Dispatchers.IO) {
        val fullUrl = resolveAbsoluteUrl(episodeOrMediaUrl)
        val html = runCatching { http.getText(fullUrl, hdrs) }.getOrNull() ?: return@withContext emptyList()
        val nonce = Regex("\"nonce\":\"([^\"]+)\"").find(html)?.groupValues?.get(1).orEmpty()
        val postId = Regex("data-title=\"(\\d+)\"").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: return@withContext emptyList()
        val epId = Regex("data-term=\"(\\d+)\"").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        val bodyJson = JSONObject().put("post_id", postId).put("episode_id", epId).toString()
        val req = Request.Builder()
            .url("$baseUrl/wp-json/dgt/v1/watch")
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("User-Agent", ua)
            .header("Referer", fullUrl)
            .header("Origin", baseUrl)
            .header("Accept", "application/json")
            .apply { if (nonce.isNotBlank()) header("X-WP-Nonce", nonce) }
            .build()

        val watchRaw = http.okHttp.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return@withContext emptyList()
            r.body?.string().orEmpty()
        }
        val root = runCatching { JSONObject(watchRaw) }.getOrNull() ?: return@withContext emptyList()
        val sources = root.optJSONArray("sources") ?: return@withContext emptyList()

        val out = mutableListOf<ZakuVideoStream>()
        val seen = HashSet<String>()
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            if (!s.optBoolean("show_embed", true)) continue
            val embed = s.optString("embed")
            if (!embed.startsWith("http")) continue
            val sName = s.optString("server", "Server")
            val qTag = s.optString("quality").ifBlank { s.optString("language") }
            val label = if (qTag.isNotBlank()) "$sName ($qTag)" else sName
            resolveEmbed(embed, fullUrl, label, out, seen)
        }
        out
    }

    private suspend fun resolveEmbed(
        embedUrl: String,
        referer: String,
        label: String,
        out: MutableList<ZakuVideoStream>,
        seen: MutableSet<String>
    ) {
        val html = runCatching { http.getText(embedUrl, mapOf("Referer" to referer, "User-Agent" to ua)) }.getOrNull() ?: return
        // Follow 1-hop iframe inside /player.php or /embed/...
        val innerIframes = Regex("<iframe[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.groupValues[1] }
            .map { if (it.startsWith("//")) "https:$it" else it }
            .filter { it.startsWith("http") }.distinct().toList()

        val candidates = if (innerIframes.isNotEmpty()) innerIframes else listOf(embedUrl)
        for (ifr in candidates) {
            val low = ifr.lowercase()
            when {
                "ravok.buzz/video/" in low -> {
                    val h = Regex("/video/([a-zA-Z0-9_-]+)").find(ifr)?.groupValues?.get(1) ?: continue
                    runCatching {
                        val raw = http.postForm(
                            "https://ravok.buzz/player/index.php?data=$h&do=getVideo",
                            mapOf("hash" to h, "r" to ""),
                            mapOf("Referer" to "https://ravok.buzz/", "X-Requested-With" to "XMLHttpRequest", "User-Agent" to ua)
                        )
                        val m3u8 = JSONObject(raw).optString("videoSource").ifBlank { JSONObject(raw).optString("securedLink") }
                        if (m3u8.startsWith("http") && seen.add(m3u8)) {
                            out += ZakuVideoStream(
                                url = m3u8,
                                serverName = "$label • Ravok HLS",
                                quality = "1080p",
                                isHls = true,
                                headers = mapOf("Referer" to "https://ravok.buzz/", "Origin" to "https://ravok.buzz", "User-Agent" to ua)
                            )
                        }
                    }
                }
                "vidmoly." in low -> {
                    runCatching {
                        val vh = http.getText(ifr, mapOf("Referer" to embedUrl, "User-Agent" to ua))
                        val unpacked = unpackPacker(vh) + "\n" + vh
                        Regex("https?://[^\"'\\s<>\\\\]+\\.m3u8(?:\\?[^\"'\\s<>\\\\]*)?", RegexOption.IGNORE_CASE)
                            .findAll(unpacked).map { it.value.replace("\\/", "/") }.distinct().take(2).forEach { m3u8 ->
                                if (seen.add(m3u8)) {
                                    out += ZakuVideoStream(
                                        url = m3u8,
                                        serverName = "$label • Vidmoly HLS",
                                        quality = "720p",
                                        isHls = true,
                                        headers = mapOf("Referer" to "https://vidmoly.biz/", "Origin" to "https://vidmoly.biz", "User-Agent" to ua)
                                    )
                                }
                            }
                    }
                }
            }
        }
    }

    private fun unpackPacker(html: String): String {
        val m = Regex("""eval\(function\(p,a,c,k,e,d\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL).find(html) ?: return ""
        return runCatching {
            var payload = m.groupValues[1]
            val radix = m.groupValues[2].toInt()
            val count = m.groupValues[3].toInt()
            val kws = m.groupValues[4].split("|")
            val alpha = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
            fun enc(n: Int): String {
                if (n == 0) return "0"
                var v = n
                val sb = StringBuilder()
                while (v > 0) { sb.insert(0, alpha[v % radix]); v /= radix }
                return sb.toString()
            }
            for (i in (count - 1) downTo 0) {
                val kw = kws.getOrNull(i)
                if (!kw.isNullOrEmpty()) payload = payload.replace(Regex("\\b${Regex.escape(enc(i))}\\b"), Regex.escapeReplacement(kw))
            }
            payload
        }.getOrDefault("")
    }
}

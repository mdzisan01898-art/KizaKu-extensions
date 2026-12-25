// SPDX-License-Identifier: GPL-3.0-or-later
package com.kizaku.extensions

import android.util.Base64
import com.kizaku.sdk.ZakuEpisode
import com.kizaku.sdk.ZakuHomeShelf
import com.kizaku.sdk.ZakuMediaCard
import com.kizaku.sdk.ZakuMediaDetails
import com.kizaku.sdk.ZakuMediaType
import com.kizaku.sdk.ZakuNetworkException
import com.kizaku.sdk.ZakuProvider
import com.kizaku.sdk.ZakuSubtitleTrack
import com.kizaku.sdk.ZakuVideoStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * HiAnime (.zaku) — 100% real https://hianimes.se only (using the site's own built-in API
 * https://anitv.cfd/api from hianimes.se's JS bundle).
 * Live-verified: /home, /anime/popular (1,651+ titles), /anime/trending, /anime?genre=,
 * POST /search, /anime/{slug}, /episode/{epSlug}, and MegaPlay SUB & DUB 1080p HLS + 19 subs.
 */
class HiAnimeZakuProvider : ZakuProvider() {
    override val id: String = "hianime"
    override val name: String = "HiAnime"
    override val baseUrl: String = "https://hianimes.se"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.ANIME, ZakuMediaType.SERIES, ZakuMediaType.MOVIE)
    override val iconUrl: String = "https://static.everythingmoe.com/icons/hianime.png"

    private val apiBases = listOf("https://anitv.cfd/api")
    private val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val hdrs = mapOf(
        "Referer" to "$baseUrl/",
        "Origin" to baseUrl,
        "User-Agent" to ua,
        "Accept" to "application/json,*/*"
    )

    private val genreShelves = listOf(
        "Action", "Adventure", "Comedy", "Drama", "Fantasy",
        "Romance", "Sci-Fi", "Mystery", "Horror", "Sports", "Supernatural"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        if (page <= 1) {
            runCatching {
                val root = JSONObject(apiGet("/home"))
                val homeSections = listOf(
                    "trending" to "Trending",
                    "popular" to "Most Popular",
                    "currentlyAiring" to "Top Airing",
                    "latestAnime" to "Recently Added",
                    "finishedAiring" to "Completed"
                )
                for ((key, label) in homeSections) {
                    val arr = extractAnimeArray(root.opt(key)) ?: continue
                    val cards = parseAnimeArray(arr)
                    if (cards.size >= 3) {
                        shelves += ZakuHomeShelf(
                            title = label,
                            slug = "ha_${key.lowercase()}",
                            items = cards.take(30),
                            hasNextPage = key == "popular" || key == "trending"
                        )
                    }
                }
            }
            for (genre in genreShelves) {
                runCatching {
                    val enc = URLEncoder.encode(genre, StandardCharsets.UTF_8.name())
                    val root = JSONObject(apiGet("/anime?genre=$enc&page=1"))
                    val cards = parseAnimeArray(root.optJSONArray("animes"))
                    if (cards.size >= 3) {
                        shelves += ZakuHomeShelf(
                            title = genre,
                            slug = "ha_genre_${genre.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                            items = cards.take(24),
                            hasNextPage = root.optBoolean("hasNextPage", false)
                        )
                    }
                }
            }
        } else {
            runCatching {
                val root = JSONObject(apiGet("/anime/popular?page=$page&limit=24"))
                val cards = parseAnimeArray(root.optJSONArray("animes"))
                if (cards.isNotEmpty()) {
                    shelves += ZakuHomeShelf(
                        title = "Most Popular",
                        slug = "ha_popular",
                        items = cards,
                        hasNextPage = cards.size >= 20
                    )
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        if (page > 1) return emptyList()
        val payload = JSONObject().put("title", query.trim()).toString()
        val raw = apiPostJson("/search", payload)
        val arr = if (raw.trimStart().startsWith("[")) {
            JSONArray(raw)
        } else {
            JSONObject(raw).optJSONArray("animes") ?: JSONArray()
        }
        return parseAnimeArray(arr)
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val slug = extractDetailsSlug(url)
        val root = JSONObject(apiGet("/anime/${URLEncoder.encode(slug, StandardCharsets.UTF_8.name())}"))
        val anime = root.optJSONObject("anime") ?: root
        val title = anime.optString("English").ifBlank { anime.optString("title") }.ifBlank { anime.optString("Japanese") }.ifBlank { "Anime" }
        val poster = anime.optString("image").takeIf { it.startsWith("http") }
        val backdrop = anime.optString("landScapeImage").takeIf { it.startsWith("http") } ?: poster
        val synopsis = anime.optString("synopsis").trim()
        val status = anime.optString("Status").takeIf { it.isNotBlank() }
        val year = Regex("(19|20)\\d{2}").find(anime.optString("Aired"))?.value?.toIntOrNull()
        val genres = mutableListOf<String>()
        anime.optJSONArray("genres")?.let { arr ->
            for (i in 0 until arr.length()) {
                val g = arr.optString(i).trim()
                if (g.isNotBlank()) genres += g
            }
        }

        val episodes = mutableListOf<ZakuEpisode>()
        val epArr = anime.optJSONArray("episodes")
        if (epArr != null && epArr.length() > 0) {
            for (i in 0 until epArr.length()) {
                val ep = epArr.optJSONObject(i) ?: continue
                val epSlug = ep.optString("slug").ifBlank {
                    ep.optJSONArray("slugs")?.optString(0).orEmpty()
                }
                if (epSlug.isBlank()) continue
                val num = ep.optDouble("episodeNumber", (i + 1).toDouble()).let { if (it.isNaN() || it <= 0.0) (i + 1).toDouble() else it }
                val epTitle = ep.optString("title").ifBlank { "Episode ${if (num % 1.0 == 0.0) num.toInt() else num}" }
                episodes += ZakuEpisode(
                    id = epSlug,
                    number = num,
                    season = 1,
                    title = epTitle,
                    url = "$baseUrl/watch/$epSlug"
                )
            }
        } else {
            val animeId = anime.optString("_id")
            if (animeId.isNotBlank()) {
                runCatching {
                    val pageRoot = JSONObject(apiGet("/episodes/$animeId?start=1&end=500"))
                    val paged = pageRoot.optJSONArray("episodes")
                    if (paged != null) {
                        for (i in 0 until paged.length()) {
                            val ep = paged.optJSONObject(i) ?: continue
                            val epSlug = ep.optString("slug").ifBlank { ep.optJSONArray("slugs")?.optString(0).orEmpty() }
                            if (epSlug.isBlank()) continue
                            val num = ep.optDouble("episodeNumber", (i + 1).toDouble()).let { if (it.isNaN() || it <= 0.0) (i + 1).toDouble() else it }
                            val epTitle = ep.optString("title").ifBlank { "Episode ${if (num % 1.0 == 0.0) num.toInt() else num}" }
                            episodes += ZakuEpisode(
                                id = epSlug,
                                number = num,
                                season = 1,
                                title = epTitle,
                                url = "$baseUrl/watch/$epSlug"
                            )
                        }
                    }
                }
            }
        }

        val sorted = episodes.distinctBy { it.url }.sortedBy { it.number }
        val mediaType = if (anime.optString("Type").equals("Movie", true)) ZakuMediaType.MOVIE else ZakuMediaType.ANIME
        return ZakuMediaDetails(
            id = slug,
            title = title,
            url = "$baseUrl/details/$slug",
            type = mediaType,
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
        val epSlug = episodeOrMediaUrl.trimEnd('/').substringAfterLast('/').substringBefore('?')
        val root = JSONObject(apiGet("/episode/${URLEncoder.encode(epSlug, StandardCharsets.UTF_8.name())}"))
        val ep = root.optJSONObject("episode") ?: return emptyList()
        val linkObj = ep.optJSONObject("link") ?: return emptyList()

        val targets = mutableListOf<Pair<String, String>>() // embedUrl to label
        linkObj.optJSONArray("sub")?.let { arr ->
            for (i in 0 until arr.length()) {
                val u = arr.optString(i)
                if (u.startsWith("http")) targets += u to "SUB • Server ${i + 1}"
            }
        }
        linkObj.optJSONArray("dub")?.let { arr ->
            for (i in 0 until arr.length()) {
                val u = arr.optString(i)
                if (u.startsWith("http")) targets += u to "DUB • Server ${i + 1}"
            }
        }

        val out = mutableListOf<ZakuVideoStream>()
        val seen = HashSet<String>()
        for ((embed, label) in targets) {
            val low = embed.lowercase()
            val s = when {
                "megaplay" in low || "vidtube" in low -> resolveMegaPlay(embed, "$baseUrl/", label)
                "zokoanime." in low -> resolveZokoAnime(embed, "$baseUrl/", label)
                else -> null
            }
            if (s != null && seen.add(s.url)) out += s
        }
        return out
    }

    private suspend fun resolveZokoAnime(embedUrl: String, referer: String, label: String): ZakuVideoStream? {
        return runCatching {
            val html = http.getText(embedUrl, mapOf("Referer" to referer, "User-Agent" to ua))
            val blob = Regex("window\\.__P\\s*=\\s*\"([^\"]+)\"").find(html)?.groupValues?.get(1) ?: return null
            val key = "otaku-embed-v1"
            val rawBytes = Base64.decode(blob, Base64.DEFAULT)
            val xorChars = CharArray(rawBytes.size) { i ->
                ((rawBytes[i].toInt() and 0xFF) xor key[i % key.length].code).toChar()
            }
            val decodedJson = URLDecoder.decode(String(xorChars), StandardCharsets.UTF_8.name())
            val root = JSONObject(decodedJson)
            val src = root.optString("src").ifBlank { root.optString("backup_src") }
            if (!src.startsWith("http")) return null
            val subs = mutableListOf<ZakuSubtitleTrack>()
            val subArr = root.optJSONArray("subtitles")
            if (subArr != null) {
                for (i in 0 until subArr.length()) {
                    val t = subArr.optJSONObject(i) ?: continue
                    val f = t.optString("src")
                    if (f.startsWith("http")) {
                        val lbl = t.optString("label", "English")
                        subs += ZakuSubtitleTrack(
                            language = t.optString("lang", lbl),
                            label = lbl,
                            url = f,
                            format = if (f.endsWith(".srt", true)) "srt" else "vtt"
                        )
                    }
                }
            }
            val u = URI(embedUrl)
            val host = "${u.scheme}://${u.authority}"
            ZakuVideoStream(
                url = src,
                serverName = "$label • Zoko (HLS)",
                quality = "1080p",
                isHls = true,
                headers = mapOf("Referer" to "$host/", "Origin" to host, "User-Agent" to ua),
                subtitles = subs
            )
        }.getOrNull()
    }

    private fun extractAnimeArray(node: Any?): JSONArray? = when (node) {
        is JSONArray -> node
        is JSONObject -> node.optJSONArray("animes") ?: node.optJSONArray("data")
        else -> null
    }

    private fun parseAnimeArray(arr: JSONArray?): List<ZakuMediaCard> {
        if (arr == null) return emptyList()
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (i in 0 until arr.length()) {
            val raw = arr.optJSONObject(i) ?: continue
            val obj = raw.optJSONObject("anime") ?: raw
            val slug = obj.optString("slug").ifBlank {
                obj.optJSONArray("slugs")?.optString(10)?.takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            }.ifBlank {
                obj.optJSONArray("slugs")?.optString(0)?.takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            }
            if (slug.isBlank()) continue
            val url = "$baseUrl/details/$slug"
            if (out.containsKey(url)) continue
            val title = obj.optString("English").ifBlank { obj.optString("title") }.ifBlank { obj.optString("Japanese") }.trim()
            if (title.isBlank()) continue
            val poster = obj.optString("image").takeIf { it.startsWith("http") } ?: continue
            val subCount = obj.optInt("totalSubbed", obj.optInt("totalSub", 0))
            val dubCount = obj.optInt("totalDubbed", obj.optInt("totalDub", 0))
            val badge = when {
                subCount > 0 && dubCount > 0 -> "SUB $subCount • DUB $dubCount"
                subCount > 0 -> "EP $subCount"
                dubCount > 0 -> "DUB $dubCount"
                else -> null
            }
            val type = if (obj.optString("Type").equals("Movie", true)) ZakuMediaType.MOVIE else ZakuMediaType.ANIME
            val year = Regex("(19|20)\\d{2}").find(obj.optString("Aired"))?.value?.toIntOrNull()
            out[url] = ZakuMediaCard(
                id = slug,
                title = title,
                url = url,
                posterUrl = poster,
                type = type,
                year = year,
                latestEpisode = badge
            ).withPosterHeaders(mapOf("User-Agent" to ua))
        }
        return out.values.toList()
    }

    private fun extractDetailsSlug(url: String): String {
        val clean = url.substringBefore('?').trimEnd('/')
        return clean.substringAfter("/details/").substringAfterLast('/')
    }

    private suspend fun apiGet(path: String): String {
        var lastErr: Exception? = null
        for (base in apiBases) {
            try {
                return http.getText("$base$path", hdrs)
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw lastErr ?: ZakuNetworkException(502, "HiAnime API unreachable for $path")
    }

    private suspend fun apiPostJson(path: String, jsonBody: String): String = withContext(Dispatchers.IO) {
        val mediaType = "application/json; charset=utf-8".toMediaType()
        var lastErr: Exception? = null
        for (base in apiBases) {
            try {
                val req = Request.Builder()
                    .url("$base$path")
                    .post(jsonBody.toRequestBody(mediaType))
                    .header("User-Agent", ua)
                    .header("Referer", "$baseUrl/")
                    .header("Origin", baseUrl)
                    .header("Accept", "application/json,*/*")
                    .build()
                http.okHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw ZakuNetworkException(resp.code, "HTTP ${resp.code} for $base$path")
                    }
                    return@withContext resp.body?.string().orEmpty()
                }
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw lastErr ?: ZakuNetworkException(502, "HiAnime API POST failed for $path")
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
                serverName = "$label (HLS)",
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

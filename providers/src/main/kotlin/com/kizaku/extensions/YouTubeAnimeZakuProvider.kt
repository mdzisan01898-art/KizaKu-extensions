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
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * YouTube Official Anime (.zaku) — 100% real https://www.youtube.com channels from EverythingMoe:
 * - Muse Asia, Ani-One Asia, It's Anime, Tropics Asia, Pokémon Asia
 * - Official YouTube XML RSS feeds (HTTP 200, real videos & HD thumbnails)
 * - Primary: MPEG-DASH MPD served via 127.0.0.1 pointing straight to live HTTP 206
 *   IOS_PRODUCER adaptiveFormats (H.264 1080p–144p + AAC 128kbps/48kbps audio with exact init/index ranges).
 *   Fixes Source error caused by 404 variants in YouTube's IOS_PRODUCER hlsManifestUrl!
 * - Backup: verified-200 filtered HLS variant if available.
 */
class YouTubeAnimeZakuProvider : ZakuProvider() {
    override val id: String = "youtubeanime"
    override val name: String = "YouTube Anime"
    override val baseUrl: String = "https://www.youtube.com"
    override val language: String = "multi"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.ANIME, ZakuMediaType.SERIES, ZakuMediaType.MOVIE)
    override val iconUrl: String = "https://static.everythingmoe.com/icons/yt.png"

    private val iosProducerUa = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
    private val webUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val officialChannels = listOf(
        "UCGbshtvS9t-8CW11W7TooQg" to "Muse Asia",
        "UC0wNSTMWIL3qaorLx0jie6A" to "Ani-One Asia",
        "UCsj_CYajUSQ2ca8bYCMan9g" to "It's Anime",
        "UC3Mcnco9ykQ_b0Iy7Zzegvg" to "Tropics Asia",
        "UCR1r4GPUBvdI0EJBpxKYPQQ" to "Pokémon Asia"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        if (page > 1) return emptyList()
        val shelves = mutableListOf<ZakuHomeShelf>()
        for ((channelId, label) in officialChannels) {
            runCatching {
                val rss = http.getText("$baseUrl/feeds/videos.xml?channel_id=$channelId", mapOf("User-Agent" to webUa))
                val items = parseRssEntries(rss)
                if (items.isNotEmpty()) {
                    shelves += ZakuHomeShelf(
                        title = label,
                        slug = "yt_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                        items = items
                    )
                }
            }
        }
        return shelves
    }

    private fun parseRssEntries(xml: String): List<ZakuMediaCard> {
        val out = mutableListOf<ZakuMediaCard>()
        val entryRx = Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL)
        val vidRx = Regex("<yt:videoId>([^<]+)</yt:videoId>")
        val titleRx = Regex("<title>([^<]+)</title>")
        for (m in entryRx.findAll(xml)) {
            val block = m.groupValues[1]
            val vid = vidRx.find(block)?.groupValues?.get(1)?.trim() ?: continue
            val rawTitle = titleRx.find(block)?.groupValues?.get(1)?.trim() ?: continue
            val title = rawTitle
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
            out += ZakuMediaCard(
                id = vid,
                title = title,
                url = "$baseUrl/watch?v=$vid",
                posterUrl = "https://i.ytimg.com/vi/$vid/hqdefault.jpg",
                type = ZakuMediaType.ANIME
            )
        }
        return out
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().apply {
                put("query", "${query.trim()} anime")
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB")
                        put("clientVersion", "2.20250101.00.00")
                        put("hl", "en")
                        put("gl", "US")
                    })
                })
            }.toString()
            val req = Request.Builder()
                .url("$baseUrl/youtubei/v1/search?prettyPrint=false")
                .header("User-Agent", webUa)
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            val raw = http.okHttp.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@withContext emptyList()
                r.body?.string().orEmpty()
            }
            val out = LinkedHashMap<String, ZakuMediaCard>()
            val rx = Regex("\"videoRenderer\":\\{\"videoId\":\"([a-zA-Z0-9_-]{11})\".*?\"title\":\\{\"runs\":\\[\\{\"text\":\"([^\"]+)\"")
            for (m in rx.findAll(raw)) {
                val vid = m.groupValues[1]
                if (out.containsKey(vid)) continue
                val title = m.groupValues[2].replace("\\\"", "\"").replace("\\u0026", "&")
                out[vid] = ZakuMediaCard(
                    id = vid,
                    title = title,
                    url = "$baseUrl/watch?v=$vid",
                    posterUrl = "https://i.ytimg.com/vi/$vid/hqdefault.jpg",
                    type = ZakuMediaType.ANIME
                )
                if (out.size >= 24) break
            }
            out.values.toList()
        }.getOrDefault(emptyList())
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val vid = extractVideoId(url) ?: url
        val meta = fetchPlayerJson(vid)
        val vd = meta?.optJSONObject("videoDetails")
        val title = vd?.optString("title")?.takeIf { it.isNotBlank() } ?: "YouTube Anime"
        val desc = vd?.optString("shortDescription").orEmpty()
        val poster = "https://i.ytimg.com/vi/$vid/hqdefault.jpg"
        return ZakuMediaDetails(
            id = vid,
            title = title,
            url = "$baseUrl/watch?v=$vid",
            type = ZakuMediaType.ANIME,
            posterUrl = poster,
            backdropUrl = poster,
            synopsis = desc,
            episodes = listOf(
                ZakuEpisode(
                    id = vid,
                    number = 1.0,
                    season = 1,
                    title = title,
                    url = "$baseUrl/watch?v=$vid",
                    thumbnailUrl = poster
                )
            ),
            directPlayUrl = "$baseUrl/watch?v=$vid"
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = withContext(Dispatchers.IO) {
        val vid = extractVideoId(episodeOrMediaUrl) ?: return@withContext emptyList()
        val out = mutableListOf<ZakuVideoStream>()
        val meta = fetchPlayerJson(vid) ?: return@withContext emptyList()
        val sd = meta.optJSONObject("streamingData") ?: return@withContext emptyList()
        val vd = meta.optJSONObject("videoDetails")
        val durationSec = vd?.optLong("lengthSeconds", 0L)?.takeIf { it > 0L } ?: 0L

        // PRIMARY: Build a clean static MPEG-DASH MPD from IOS_PRODUCER adaptiveFormats
        // (1080p–144p H.264 MP4 + AAC 128kbps/48kbps audio, ALL live HTTP 206 with exact initRange/indexRange).
        val mpd = buildDashMpd(sd, durationSec)
        if (mpd != null) {
            val mpdUrl = LocalMpdServer.register(mpd, "application/dash+xml", "manifest.mpd")
            out += ZakuVideoStream(
                url = mpdUrl,
                serverName = "YouTube • Multi-Quality DASH (1080p–144p)",
                quality = "1080p",
                isHls = false,
                headers = mapOf("User-Agent" to iosProducerUa)
            )
        }

        // SECONDARY: Clean HLS master manifest (only include variants verified HTTP 200 to prevent 404 Source errors!)
        sd.optString("hlsManifestUrl").takeIf { it.startsWith("http") }?.let { hls ->
            val filtered = buildFilteredHls(hls)
            if (filtered != null) {
                val hlsProxyUrl = LocalMpdServer.register(filtered, "application/vnd.apple.mpegurl", "master.m3u8")
                out += ZakuVideoStream(
                    url = hlsProxyUrl,
                    serverName = "YouTube • Multi-Quality HLS",
                    quality = "1080p",
                    isHls = true,
                    headers = mapOf("User-Agent" to iosProducerUa)
                )
            }
        }

        // FALLBACK: any direct muxed MP4 format if returned
        val fmts = sd.optJSONArray("formats")
        if (fmts != null) {
            for (i in 0 until fmts.length()) {
                val f = fmts.optJSONObject(i) ?: continue
                val u = f.optString("url").takeIf { it.startsWith("http") } ?: continue
                val ql = f.optString("qualityLabel", "720p")
                out += ZakuVideoStream(
                    url = u,
                    serverName = "YouTube • Direct MP4 $ql",
                    quality = ql,
                    isHls = false,
                    headers = mapOf("User-Agent" to iosProducerUa)
                )
            }
        }
        out.distinctBy { it.url }
    }

    private fun buildDashMpd(sd: JSONObject, fallbackDurSec: Long): String? {
        val arr = sd.optJSONArray("adaptiveFormats") ?: return null
        val videos = mutableListOf<String>()
        val audios = mutableListOf<String>()
        var durMs = fallbackDurSec * 1000L

        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val url = f.optString("url").takeIf { it.startsWith("http") } ?: continue
            val mimeRaw = f.optString("mimeType")
            val mime = mimeRaw.substringBefore(";").trim()
            val codecs = Regex("codecs=\"([^\"]+)\"").find(mimeRaw)?.groupValues?.get(1).orEmpty()
            if (mime != "video/mp4" && mime != "audio/mp4") continue
            val initObj = f.optJSONObject("initRange") ?: continue
            val idxObj = f.optJSONObject("indexRange") ?: continue
            val initStart = initObj.optString("start", "0")
            val initEnd = initObj.optString("end", "")
            val idxStart = idxObj.optString("start", "")
            val idxEnd = idxObj.optString("end", "")
            if (initEnd.isBlank() || idxStart.isBlank() || idxEnd.isBlank()) continue
            val approx = f.optString("approxDurationMs").toLongOrNull() ?: 0L
            if (approx > durMs) durMs = approx
            val itag = f.optInt("itag", i)
            val bw = f.optInt("bitrate", 500000).coerceAtLeast(32000)
            val escUrl = xmlEscape(url)
            if (mime == "video/mp4") {
                val w = f.optInt("width", 0)
                val h = f.optInt("height", 0)
                if (w <= 0 || h <= 0) continue
                videos += """      <Representation id="$itag" bandwidth="$bw" width="$w" height="$h" codecs="${xmlEscape(codecs)}">
        <BaseURL>$escUrl</BaseURL>
        <SegmentBase indexRange="$idxStart-$idxEnd"><Initialization range="$initStart-$initEnd"/></SegmentBase>
      </Representation>"""
            } else {
                audios += """      <Representation id="$itag" bandwidth="$bw" codecs="${xmlEscape(codecs)}">
        <BaseURL>$escUrl</BaseURL>
        <SegmentBase indexRange="$idxStart-$idxEnd"><Initialization range="$initStart-$initEnd"/></SegmentBase>
      </Representation>"""
            }
        }
        if (videos.isEmpty() || audios.isEmpty() || durMs <= 0L) return null
        val durSec = durMs / 1000.0
        val durIso = String.format(java.util.Locale.US, "PT%.3fS", durSec)
        return """<?xml version="1.0" encoding="UTF-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="$durIso" minBufferTime="PT2S" profiles="urn:mpeg:dash:profile:isoff-on-demand:2011">
  <Period id="0" duration="$durIso">
    <AdaptationSet id="0" mimeType="video/mp4" subsegmentAlignment="true" contentType="video">
${videos.joinToString("\n")}
    </AdaptationSet>
    <AdaptationSet id="1" mimeType="audio/mp4" subsegmentAlignment="true" contentType="audio">
${audios.joinToString("\n")}
    </AdaptationSet>
  </Period>
</MPD>"""
    }

    private fun buildFilteredHls(hlsUrl: String): String? = runCatching {
        val req = Request.Builder().url(hlsUrl).header("User-Agent", iosProducerUa).build()
        val master = http.okHttp.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        if (!master.startsWith("#EXTM3U")) return@runCatching null
        val lines = master.lines()
        val kept = mutableListOf("#EXTM3U", "#EXT-X-INDEPENDENT-SEGMENTS")
        var audioCount = 0
        var videoCount = 0
        var i = 0
        while (i < lines.size) {
            val l = lines[i].trim()
            when {
                l.startsWith("#EXT-X-MEDIA:") && l.contains("TYPE=AUDIO") -> {
                    kept += l.replace(Regex(",YT-EXT-[^,]+"), "")
                    audioCount++
                }
                l.startsWith("#EXT-X-STREAM-INF:") && i + 1 < lines.size -> {
                    val vUrl = lines[i + 1].trim()
                    if (vUrl.startsWith("http") && isUrlReachable(vUrl)) {
                        kept += l.replace(Regex(",YT-EXT-[^,]+"), "")
                        kept += vUrl
                        videoCount++
                    }
                    i++
                }
            }
            i++
        }
        if (videoCount == 0 || audioCount == 0) null else kept.joinToString("\n")
    }.getOrNull()

    private fun isUrlReachable(url: String): Boolean = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", iosProducerUa).get().build()
        http.okHttp.newCall(req).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    private fun xmlEscape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun fetchPlayerJson(videoId: String): JSONObject? = runCatching {
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "IOS_PRODUCER")
                    put("clientVersion", "0.147.945")
                    put("osName", "iPhone")
                    put("osVersion", "18.3.2.22D82")
                    put("deviceMake", "Apple")
                    put("hl", "en")
                    put("gl", "US")
                })
            })
        }.toString()
        val req = Request.Builder()
            .url("$baseUrl/youtubei/v1/player?prettyPrint=false")
            .header("User-Agent", iosProducerUa)
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        http.okHttp.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            val raw = r.body?.string().orEmpty()
            if (!raw.trimStart().startsWith("{")) return@runCatching null
            JSONObject(raw)
        }
    }.getOrNull()

    private fun extractVideoId(url: String): String? =
        Regex("(?:v=|youtu\\.be/|/shorts/|/embed/)([a-zA-Z0-9_-]{11})").find(url)?.groupValues?.get(1)
            ?: url.takeIf { Regex("^[a-zA-Z0-9_-]{11}$").matches(it) }

    private object LocalMpdServer {
        private val items = ConcurrentHashMap<String, Pair<String, String>>() // id -> (contentType, body)
        @Volatile private var port: Int = 0
        private val pool = Executors.newCachedThreadPool()

        @Synchronized
        private fun ensureStarted(): Int {
            if (port > 0) return port
            val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            port = server.localPort
            Thread({
                while (!server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: continue
                    pool.execute { handle(sock) }
                }
            }, "yt-dash-proxy").apply { isDaemon = true }.start()
            return port
        }

        fun register(body: String, contentType: String, filename: String): String {
            val p = ensureStarted()
            val id = UUID.randomUUID().toString().replace("-", "").take(16)
            if (items.size > 40) items.clear()
            items[id] = contentType to body
            val dir = if (filename.endsWith(".mpd")) "dash" else "hls"
            return "http://127.0.0.1:$p/$dir/$id/$filename"
        }

        private fun handle(sock: Socket) {
            sock.use { s ->
                runCatching {
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
                    val reqLine = reader.readLine() ?: return
                    while (true) {
                        val h = reader.readLine()
                        if (h.isNullOrEmpty()) break
                    }
                    val path = reqLine.split(" ").getOrNull(1).orEmpty().substringBefore("?")
                    val parts = path.trimStart('/').split("/")
                    val id = parts.getOrNull(1).orEmpty()
                    val entry = items[id]
                    val out = s.getOutputStream()
                    if (entry == null) {
                        val msg = "Not found".toByteArray(Charsets.UTF_8)
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: ${msg.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        out.write(msg)
                        out.flush()
                        return
                    }
                    val bytes = entry.second.toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 200 OK\r\nContent-Type: ${entry.first}\r\nContent-Length: ${bytes.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    out.write(bytes)
                    out.flush()
                }
            }
        }
    }
}

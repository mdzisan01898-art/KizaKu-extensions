// SPDX-License-Identifier: GPL-3.0-or-later
package com.kizaku.extensions.engine

import android.util.Base64
import com.kizaku.sdk.ZakuChapter
import com.kizaku.sdk.ZakuEpisode
import com.kizaku.sdk.ZakuHomeShelf
import com.kizaku.sdk.ZakuMangaPage
import com.kizaku.sdk.ZakuMediaCard
import com.kizaku.sdk.ZakuMediaDetails
import com.kizaku.sdk.ZakuMediaType
import com.kizaku.sdk.ZakuNovelContent
import com.kizaku.sdk.ZakuProvider
import com.kizaku.sdk.ZakuSubtitleTrack
import com.kizaku.sdk.ZakuVideoStream
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val BOT_MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

internal fun botResolveImg(imgEl: org.jsoup.nodes.Element?, baseUrl: String): String? {
    if (imgEl == null) return null
    val srcsetBest = imgEl.attr("srcset").split(",").lastOrNull()?.trim()?.substringBefore(" ")
    val raw = listOf(
        imgEl.attr("data-src"),
        imgEl.attr("data-lazy-src"),
        imgEl.attr("data-original"),
        srcsetBest.orEmpty(),
        imgEl.attr("src")
    ).firstOrNull { it.isNotBlank() && !it.startsWith("data:") && !it.contains("blank.", true) }
        ?: return null
    return when {
        raw.startsWith("http://") || raw.startsWith("https://") -> raw
        raw.startsWith("//") -> "https:$raw"
        else -> "${baseUrl.trimEnd('/')}/${raw.trimStart('/')}"
    }
}

internal fun botCleanTitle(raw: String): String =
    raw.replace(Regex("\\s+"), " ").trim().take(120)

/**
 * Shared real-site Manga / Manhwa / Webtoon engine supporting:
 * - WordPress Madara (`wp-manga`)
 * - MangaThemesia / MangaStream (`bsx`, `utao`, `#readerarea`)
 * - Generic SSR manga HTML sites
 */
abstract class GenericMangaZakuEngine(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val language: String,
    override val iconUrl: String?,
    private val flavor: String // "MADARA", "THEMESIA", "GENERIC"
) : ZakuProvider() {

    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.MANGA)
    private val hdrs get() = mapOf("Referer" to "${baseUrl.trimEnd('/')}/", "User-Agent" to BOT_MOBILE_UA)

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val firstList = when (flavor) {
            "MADARA" -> listOf(
                (if (page <= 1) "$baseUrl/manga/?m_orderby=trending" else "$baseUrl/manga/page/$page/?m_orderby=trending") to "Trending",
                "$baseUrl/manga/?m_orderby=latest" to "Latest Updates",
                "$baseUrl/" to "Home"
            )
            "THEMESIA" -> listOf(
                (if (page <= 1) "$baseUrl/manga/?order=popular" else "$baseUrl/manga/?page=$page&order=popular") to "Popular",
                "$baseUrl/manga/?order=update" to "Latest Updates",
                "$baseUrl/" to "Home"
            )
            else -> listOf(
                (if (page <= 1) baseUrl else "$baseUrl?page=$page") to "Featured"
            )
        }
        val seenUrls = HashSet<String>()
        for ((url, label) in if (page <= 1) firstList else firstList.take(1)) {
            runCatching {
                val doc = http.getDocument(url, hdrs)
                val cards = parseCards(doc).filter { seenUrls.add(it.url) }
                if (cards.size >= 3) {
                    shelves += ZakuHomeShelf(
                        title = label,
                        slug = "${id}_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                        items = cards.take(30),
                        hasNextPage = cards.size >= 12
                    )
                }
            }
            if (shelves.size >= 2) break
        }
        // Fallback homepage scrape if flavor path returned empty
        if (shelves.isEmpty()) {
            runCatching {
                val doc = http.getDocument(baseUrl, hdrs)
                val cards = parseCards(doc)
                if (cards.isNotEmpty()) {
                    shelves += ZakuHomeShelf(title = name, slug = "${id}_home", items = cards.take(30))
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val urls = when (flavor) {
            "MADARA" -> listOf("$baseUrl/page/$page/?s=$enc&post_type=wp-manga", "$baseUrl/?s=$enc&post_type=wp-manga")
            "THEMESIA" -> listOf("$baseUrl/page/$page/?s=$enc", "$baseUrl/?s=$enc")
            else -> listOf("$baseUrl/search?q=$enc&page=$page", "$baseUrl/?s=$enc", "$baseUrl/search?keyword=$enc")
        }
        for (u in urls) {
            val cards = runCatching { parseCards(http.getDocument(u, hdrs)) }.getOrDefault(emptyList())
            if (cards.isNotEmpty()) return cards
        }
        return emptyList()
    }

    private fun parseCards(doc: Document): List<ZakuMediaCard> {
        val selectors = listOf(
            "div.page-item-detail", "div.c-tabs-item__content", "div.bs", "div.bsx",
            "div.utao", "article.manga", "div.manga-item", "div.listupd div.bsx",
            "div.grid div.relative", "div.item", "article"
        )
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (sel in selectors) {
            for (el in doc.select(sel)) {
                val a = el.selectFirst("a[href]") ?: continue
                val href = resolveAbsoluteUrl(a.attr("href"))
                if (!href.startsWith("http") || href.contains("#") || href.endsWith(".png") || href.endsWith(".jpg")) continue
                val lowHref = href.lowercase()
                if (listOf("/login", "/register", "/dmca", "/privacy", "/contact", "/discord", "/genre/").any { it in lowHref }) continue
                val img = botResolveImg(el.selectFirst("img"), baseUrl) ?: continue
                val title = botCleanTitle(
                    a.attr("title")
                        .ifBlank { el.selectFirst("h3, h2, h4, .post-title, .tt, .title")?.text().orEmpty() }
                        .ifBlank { el.selectFirst("img")?.attr("alt").orEmpty() }
                )
                if (title.length < 2 || out.containsKey(href)) continue
                out[href] = ZakuMediaCard(
                    id = href.trimEnd('/').substringAfterLast('/'),
                    title = title,
                    url = href,
                    posterUrl = img,
                    type = ZakuMediaType.MANGA
                ).withPosterHeaders(hdrs)
            }
            if (out.size >= 8) break
        }
        if (out.size < 4) {
            for (a in doc.select("a[href*=/manga/], a[href*=/comic/], a[href*=/manhwa/], a[href*=/series/], a[href*=/title/]")) {
                val href = resolveAbsoluteUrl(a.attr("href"))
                if (out.containsKey(href)) continue
                val img = botResolveImg(a.selectFirst("img") ?: a.parent()?.selectFirst("img"), baseUrl) ?: continue
                val title = botCleanTitle(a.attr("title").ifBlank { a.text() }.ifBlank { a.selectFirst("img")?.attr("alt").orEmpty() })
                if (title.length < 2) continue
                out[href] = ZakuMediaCard(
                    id = href.trimEnd('/').substringAfterLast('/'),
                    title = title,
                    url = href,
                    posterUrl = img,
                    type = ZakuMediaType.MANGA
                ).withPosterHeaders(hdrs)
            }
        }
        return out.values.toList()
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val title = botCleanTitle(
            doc.selectFirst("h1.entry-title, div.post-title h1, h1, meta[property=og:title]")?.let {
                if (it.tagName() == "meta") it.attr("content") else it.text()
            }.orEmpty()
        ).ifBlank { "Manga" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
            ?: botResolveImg(doc.selectFirst(".summary_image img, .thumb img, .poster img, img"), baseUrl)
        val synopsis = doc.selectFirst(".summary__content, .entry-content p, .description, div.synp p, meta[property=og:description]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim()
        val genres = doc.select(".genres-content a, .mgen a, a[href*=/genre/], a[rel=tag]")
            .map { it.text().trim() }.filter { it.isNotBlank() && it.length < 28 }.distinct()
        return ZakuMediaDetails(
            id = fullUrl.trimEnd('/').substringAfterLast('/'),
            title = title,
            url = fullUrl,
            type = ZakuMediaType.MANGA,
            posterUrl = poster,
            synopsis = synopsis,
            genres = genres
        )
    }

    override suspend fun loadChapters(url: String): List<ZakuChapter> {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val parsed = extractChaptersFromDoc(doc, fullUrl)
        if (parsed.isNotEmpty()) return parsed
        if (flavor == "MADARA") {
            val ajaxDoc = runCatching {
                val raw = http.postForm("${fullUrl.trimEnd('/')}/ajax/chapters/", emptyMap(), hdrs + ("X-Requested-With" to "XMLHttpRequest"))
                Jsoup.parse(raw, baseUrl)
            }.getOrNull()
            if (ajaxDoc != null) {
                val ajaxCh = extractChaptersFromDoc(ajaxDoc, fullUrl)
                if (ajaxCh.isNotEmpty()) return ajaxCh
            }
        }
        return emptyList()
    }

    private fun extractChaptersFromDoc(doc: Document, fallbackBase: String): List<ZakuChapter> {
        val links = doc.select("li.wp-manga-chapter a[href], #chapterlist a[href], ul.clstyle li a[href], a[href*=/chapter], a[href*=-ch-], a[href*=/read/]")
        return links.mapIndexedNotNull { idx, a ->
            val href = resolveAbsoluteUrl(a.attr("href"))
            if (href == fallbackBase || href.contains("#")) return@mapIndexedNotNull null
            val name = botCleanTitle(a.selectFirst(".chapternum")?.text().orEmpty().ifBlank { a.text() }).ifBlank { "Chapter ${idx + 1}" }
            val num = Regex("(\\d+(?:\\.\\d+)?)").find(name)?.groupValues?.get(1)?.toDoubleOrNull() ?: (idx + 1).toDouble()
            ZakuChapter(id = href, number = num, name = name, url = href)
        }.distinctBy { it.url }
    }

    override suspend fun loadMangaPages(chapterUrl: String): List<ZakuMangaPage> {
        val fullUrl = resolveAbsoluteUrl(chapterUrl)
        val doc = http.getDocument(fullUrl, hdrs)
        val imgs = doc.select(".reading-content img, #readerarea img, .page-break img, .chapter-content img, img.wp-manga-chapter-img, img.js-page")
            .ifEmpty { doc.select("img[data-src], img[data-lazy-src]") }
        return imgs.mapIndexedNotNull { idx, img ->
            val src = botResolveImg(img, baseUrl) ?: return@mapIndexedNotNull null
            val low = src.lowercase()
            if (listOf("logo", "avatar", "banner", "favicon", "discord", "icon", "ads").any { it in low }) return@mapIndexedNotNull null
            ZakuMangaPage(index = idx, imageUrl = src, headers = hdrs)
        }.distinctBy { it.imageUrl }
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = emptyList()
}

/**
 * Shared real-site Video engine for Anime, Donghua, Movies, Series & Drama sites
 * (MangaThemesia Anime, DooPlay, generic SSR video sites).
 */
abstract class GenericVideoZakuEngine(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val language: String,
    override val iconUrl: String?,
    override val supportedTypes: Set<ZakuMediaType>,
    private val flavor: String // "THEMESIA", "DOOPLAY", "GENERIC"
) : ZakuProvider() {

    private val hdrs get() = mapOf("Referer" to "${baseUrl.trimEnd('/')}/", "User-Agent" to BOT_MOBILE_UA)

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val targets = when (flavor) {
            "THEMESIA" -> listOf(
                (if (page <= 1) "$baseUrl/anime/?status=&type=&order=popular" else "$baseUrl/anime/?page=$page&order=popular") to "Popular",
                "$baseUrl/anime/?order=update" to "Latest Episodes",
                baseUrl to "Featured"
            )
            "DOOPLAY" -> listOf(
                (if (page <= 1) "$baseUrl/movies/" else "$baseUrl/movies/page/$page/") to "Movies",
                "$baseUrl/tvshows/" to "Series",
                baseUrl to "Featured"
            )
            else -> listOf((if (page <= 1) baseUrl else "$baseUrl?page=$page") to "Featured")
        }
        val seen = HashSet<String>()
        for ((u, lbl) in if (page <= 1) targets else targets.take(1)) {
            runCatching {
                val cards = parseCards(http.getDocument(u, hdrs)).filter { seen.add(it.url) }
                if (cards.size >= 3) {
                    shelves += ZakuHomeShelf(title = lbl, slug = "${id}_${lbl.lowercase().replace(Regex("[^a-z0-9]+"), "_")}", items = cards.take(30), hasNextPage = cards.size >= 10)
                }
            }
            if (shelves.size >= 2) break
        }
        if (shelves.isEmpty()) {
            runCatching {
                val cards = parseCards(http.getDocument(baseUrl, hdrs))
                if (cards.isNotEmpty()) shelves += ZakuHomeShelf(title = name, slug = "${id}_home", items = cards.take(30))
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        for (u in listOf("$baseUrl/?s=$enc", "$baseUrl/search?keyword=$enc", "$baseUrl/search?q=$enc")) {
            val cards = runCatching { parseCards(http.getDocument(u, hdrs)) }.getOrDefault(emptyList())
            if (cards.isNotEmpty()) return cards
        }
        return emptyList()
    }

    private fun parseCards(doc: Document): List<ZakuMediaCard> {
        val primaryType = supportedTypes.firstOrNull() ?: ZakuMediaType.ANIME
        val out = LinkedHashMap<String, ZakuMediaCard>()
        val selectors = listOf("article.bs", "div.bs", "div.bsx", "article.item", "div.item", "div.flw-item", "article")
        for (sel in selectors) {
            for (el in doc.select(sel)) {
                val a = el.selectFirst("a[href]") ?: continue
                val href = resolveAbsoluteUrl(a.attr("href"))
                if (!href.startsWith("http") || href.contains("#")) continue
                val img = botResolveImg(el.selectFirst("img"), baseUrl) ?: continue
                val title = botCleanTitle(
                    a.attr("title")
                        .ifBlank { el.selectFirst(".tt, .data h3, h2, h3, .film-name")?.text().orEmpty() }
                        .ifBlank { el.selectFirst("img")?.attr("alt").orEmpty() }
                )
                if (title.length < 2 || out.containsKey(href)) continue
                out[href] = ZakuMediaCard(
                    id = href.trimEnd('/').substringAfterLast('/'),
                    title = title,
                    url = href,
                    posterUrl = img,
                    type = primaryType
                ).withPosterHeaders(hdrs)
            }
            if (out.size >= 6) break
        }
        return out.values.toList()
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val title = botCleanTitle(
            doc.selectFirst("h1.entry-title, .data h1, h1, meta[property=og:title]")?.let {
                if (it.tagName() == "meta") it.attr("content") else it.text()
            }.orEmpty()
        ).ifBlank { "Title" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
            ?: botResolveImg(doc.selectFirst(".thumb img, .poster img, img"), baseUrl)
        val synopsis = doc.selectFirst(".entry-content p, .wp-content p, .synp p, meta[property=og:description]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim()
        val genres = doc.select(".genxed a, .sgeneros a, a[href*=/genre/], a[rel=tag]")
            .map { it.text().trim() }.filter { it.isNotBlank() && it.length < 28 }.distinct()

        val eps = doc.select(".eplister a[href], ul.episodios li a[href], a[href*=-episode-], a[href*=/episode/]")
            .mapIndexedNotNull { idx, a ->
                val href = resolveAbsoluteUrl(a.attr("href"))
                val lbl = botCleanTitle(a.selectFirst(".epl-title, .episodiotitle a")?.text().orEmpty().ifBlank { a.text() })
                val num = Regex("(?:ep|episode|e)[\\s._-]*(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)
                    .find("$href $lbl")?.groupValues?.get(1)?.toDoubleOrNull() ?: (idx + 1).toDouble()
                ZakuEpisode(id = href, number = num, season = 1, title = lbl.ifBlank { "Episode ${idx + 1}" }, url = href)
            }.distinctBy { it.url }.sortedBy { it.number }

        return ZakuMediaDetails(
            id = fullUrl.trimEnd('/').substringAfterLast('/'),
            title = title,
            url = fullUrl,
            type = supportedTypes.firstOrNull() ?: ZakuMediaType.ANIME,
            posterUrl = poster,
            backdropUrl = poster,
            synopsis = synopsis,
            genres = genres,
            episodes = eps,
            directPlayUrl = if (eps.isEmpty()) fullUrl else null
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> {
        val url = resolveAbsoluteUrl(episodeOrMediaUrl)
        val html = runCatching { http.getText(url, hdrs) }.getOrNull() ?: return emptyList()
        val streams = mutableListOf<ZakuVideoStream>()
        extractDirectFromHtml(html, url, name, streams)

        // Follow iframes (1 hop) including MegaPlay / VidTube / Ravok
        val iframes = Regex("<iframe[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.groupValues[1] }
            .map { if (it.startsWith("//")) "https:$it" else resolveAbsoluteUrl(it) }
            .filter { it.startsWith("http") && !it.contains("disqus") && !it.contains("facebook") }
            .distinct().take(6).toList()

        for (ifr in iframes) {
            when {
                "megaplay." in ifr || "vidtube." in ifr -> resolveMegaPlay(ifr, url, streams)
                "ravok.buzz/video/" in ifr -> {
                    val h = Regex("/video/([a-zA-Z0-9_-]+)").find(ifr)?.groupValues?.get(1)
                    if (h != null) resolveRavok(h, streams)
                }
                else -> runCatching {
                    val ih = http.getText(ifr, mapOf("Referer" to url, "User-Agent" to BOT_MOBILE_UA))
                    extractDirectFromHtml(ih, ifr, name, streams)
                }
            }
        }
        return streams.distinctBy { it.url }
    }

    private fun extractDirectFromHtml(html: String, referer: String, srv: String, out: MutableList<ZakuVideoStream>) {
        // STRICT: Only extract streams from real packed JS players — NEVER scrape arbitrary
        // promo/ad .mp4 tags embedded in the webpage HTML (fixes fake 02:08 videos!).
        val packed = unpackPacker(html)
        if (packed.isBlank()) return
        Regex("https?://[^\"'\\s<>\\\\]+\\.(?:m3u8|mp4)(?:\\?[^\"'\\s<>\\\\]*)?", RegexOption.IGNORE_CASE)
            .findAll(packed).map { it.value.replace("\\/", "/") }.distinct().take(4).forEach { m ->
                out += ZakuVideoStream(
                    url = m,
                    serverName = "$srv • Direct",
                    quality = if ("1080" in m) "1080p" else if ("720" in m) "720p" else "Auto",
                    isHls = m.contains(".m3u8", true),
                    headers = mapOf("Referer" to referer, "User-Agent" to BOT_MOBILE_UA)
                )
            }
    }

    private suspend fun resolveMegaPlay(embedUrl: String, referer: String, out: MutableList<ZakuVideoStream>) {
        runCatching {
            val html = http.getText(embedUrl, mapOf("Referer" to referer, "User-Agent" to BOT_MOBILE_UA))
            val dataId = Regex("data-id=\"(\\d+)\"").find(html)?.groupValues?.get(1) ?: return
            val u = URI(embedUrl)
            val host = "${u.scheme}://${u.authority}"
            val raw = runCatching {
                http.getText("$host/stream/getSourcesNew?id=$dataId", mapOf("Referer" to embedUrl, "X-Requested-With" to "XMLHttpRequest"))
            }.getOrElse {
                http.getText("$host/stream/getSources?id=$dataId", mapOf("Referer" to embedUrl, "X-Requested-With" to "XMLHttpRequest"))
            }
            if (!raw.trimStart().startsWith("{")) return
            val root = JSONObject(raw)
            val subs = mutableListOf<ZakuSubtitleTrack>()
            val tracks: JSONArray? = root.optJSONArray("tracks")
            if (tracks != null) {
                for (i in 0 until tracks.length()) {
                    val t = tracks.optJSONObject(i) ?: continue
                    val f = t.optString("file")
                    if (f.endsWith(".vtt", true) || f.endsWith(".srt", true)) {
                        val lbl = t.optString("label", "English")
                        subs += ZakuSubtitleTrack(language = lbl, label = lbl, url = f)
                    }
                }
            }
            val enc = root.optString("enc")
            val m3u8 = if (enc.isNotBlank()) decryptMegaPlay(enc) else root.optJSONObject("sources")?.optString("file")
            if (!m3u8.isNullOrBlank() && m3u8.startsWith("http")) {
                out += ZakuVideoStream(
                    url = m3u8,
                    serverName = "$name • MegaPlay HLS",
                    quality = "1080p",
                    isHls = true,
                    headers = mapOf("Referer" to "$host/", "Origin" to host, "User-Agent" to BOT_MOBILE_UA),
                    subtitles = subs
                )
            }
        }
    }

    private suspend fun resolveRavok(hash: String, out: MutableList<ZakuVideoStream>) {
        runCatching {
            val raw = http.postForm("https://ravok.buzz/player/index.php?data=$hash&do=getVideo", mapOf("hash" to hash, "r" to ""), mapOf("Referer" to "https://ravok.buzz/", "X-Requested-With" to "XMLHttpRequest"))
            val obj = JSONObject(raw)
            val m3u8 = obj.optString("videoSource").ifBlank { obj.optString("securedLink") }
            if (m3u8.startsWith("http")) {
                out += ZakuVideoStream(
                    url = m3u8,
                    serverName = "$name • Ravok HLS",
                    quality = "1080p",
                    isHls = true,
                    headers = mapOf("Referer" to "https://ravok.buzz/", "Origin" to "https://ravok.buzz", "User-Agent" to BOT_MOBILE_UA)
                )
            }
        }
    }

    private fun decryptMegaPlay(enc: String): String? = runCatching {
        val std = enc.trim().replace('-', '+').replace('_', '/')
        val padded = std + "=".repeat((4 - std.length % 4) % 4)
        val ct = Base64.decode(padded, Base64.DEFAULT)
        val key = ByteArray(32).also { val k = "i?LMTAx0Q6,:}50U".toByteArray(Charsets.UTF_8); System.arraycopy(k, 0, it, 0, minOf(k.size, 32)) }
        val iv = ByteArray(16).also { val v = "W0;27ToaUpl_P%'c".toByteArray(Charsets.UTF_8); System.arraycopy(v, 0, it, 0, minOf(v.size, 16)) }
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        JSONObject(String(c.doFinal(ct), Charsets.UTF_8)).optString("file").takeIf { it.startsWith("http") }
    }.getOrNull()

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
                var v = n; val sb = StringBuilder()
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

/**
 * Shared real-site Novel / Fiction / LightNovel engine.
 */
abstract class GenericNovelZakuEngine(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val language: String,
    override val iconUrl: String?
) : ZakuProvider() {

    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.NOVEL)
    private val hdrs get() = mapOf("Referer" to "${baseUrl.trimEnd('/')}/", "User-Agent" to BOT_MOBILE_UA)

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val targets = listOf(
            (if (page <= 1) baseUrl else "$baseUrl?page=$page") to "Popular Novels",
            "$baseUrl/most-popular" to "Most Popular",
            "$baseUrl/latest-release" to "Latest Updates"
        )
        val seen = HashSet<String>()
        for ((u, lbl) in if (page <= 1) targets else targets.take(1)) {
            runCatching {
                val cards = parseCards(http.getDocument(u, hdrs)).filter { seen.add(it.url) }
                if (cards.size >= 3) shelves += ZakuHomeShelf(title = lbl, slug = "${id}_${lbl.lowercase().replace(Regex("[^a-z0-9]+"), "_")}", items = cards.take(30))
            }
            if (shelves.size >= 2) break
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        for (u in listOf("$baseUrl/search?keyword=$enc&page=$page", "$baseUrl/?s=$enc", "$baseUrl/search?q=$enc")) {
            val cards = runCatching { parseCards(http.getDocument(u, hdrs)) }.getOrDefault(emptyList())
            if (cards.isNotEmpty()) return cards
        }
        return emptyList()
    }

    private fun parseCards(doc: Document): List<ZakuMediaCard> {
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (el in doc.select("div.li-row, div.novel-item, div.book-item, div.page-item-detail, div.fiction-list-item, div.bsx, article")) {
            val a = el.selectFirst("a[href]") ?: continue
            val href = resolveAbsoluteUrl(a.attr("href"))
            if (!href.startsWith("http") || href.contains("#")) continue
            val img = botResolveImg(el.selectFirst("img"), baseUrl) ?: continue
            val title = botCleanTitle(a.attr("title").ifBlank { el.selectFirst("h3, h2, .tit, .novel-title, .title")?.text().orEmpty() }.ifBlank { el.selectFirst("img")?.attr("alt").orEmpty() })
            if (title.length < 2 || out.containsKey(href)) continue
            out[href] = ZakuMediaCard(id = href.trimEnd('/').substringAfterLast('/'), title = title, url = href, posterUrl = img, type = ZakuMediaType.NOVEL).withPosterHeaders(hdrs)
        }
        return out.values.toList()
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val title = botCleanTitle(doc.selectFirst("h1, meta[property=og:title]")?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }.orEmpty()).ifBlank { "Novel" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") } ?: botResolveImg(doc.selectFirst(".pic img, .novel-cover img, img"), baseUrl)
        val synopsis = doc.selectFirst("div.inner p, div.desc-text, .summary__content, .description, meta[property=og:description]")?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }.orEmpty().trim()
        val genres = doc.select("a[href*=/genre/], a.fiction-tag").map { it.text().trim() }.filter { it.isNotBlank() && it.length < 28 }.distinct()
        return ZakuMediaDetails(id = fullUrl.trimEnd('/').substringAfterLast('/'), title = title, url = fullUrl, type = ZakuMediaType.NOVEL, posterUrl = poster, synopsis = synopsis, genres = genres)
    }

    override suspend fun loadChapters(url: String): List<ZakuChapter> {
        val doc = http.getDocument(resolveAbsoluteUrl(url), hdrs)
        return doc.select("ul.ul-list5 li a[href], #idData li a[href], table#chapters tbody tr a[href], li.wp-manga-chapter a[href], a[href*=chapter]")
            .mapIndexedNotNull { idx, a ->
                val href = resolveAbsoluteUrl(a.attr("href"))
                val name = botCleanTitle(a.attr("title").ifBlank { a.text() }).ifBlank { "Chapter ${idx + 1}" }
                val num = Regex("(\\d+(?:\\.\\d+)?)").find(name)?.groupValues?.get(1)?.toDoubleOrNull() ?: (idx + 1).toDouble()
                ZakuChapter(id = href, number = num, name = name, url = href)
            }.distinctBy { it.url }
    }

    override suspend fun loadNovelContent(chapterUrl: String): ZakuNovelContent {
        val doc = http.getDocument(resolveAbsoluteUrl(chapterUrl), hdrs)
        val title = botCleanTitle(doc.selectFirst("h1, h2, span.chapter")?.text().orEmpty()).ifBlank { "Chapter" }
        val paras = doc.select("div.txt p, #article p, div.chapter-content p, div.chapter-inner p, article p, p")
            .map { it.text().trim() }.filter { it.length >= 10 }
        return ZakuNovelContent(chapterTitle = title, paragraphs = paras)
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = emptyList()
}

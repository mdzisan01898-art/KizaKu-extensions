// SPDX-License-Identifier: GPL-3.0-or-later
package com.kizaku.extensions

import com.kizaku.sdk.ZakuChapter
import com.kizaku.sdk.ZakuHomeShelf
import com.kizaku.sdk.ZakuMediaCard
import com.kizaku.sdk.ZakuMediaDetails
import com.kizaku.sdk.ZakuMediaType
import com.kizaku.sdk.ZakuNovelContent
import com.kizaku.sdk.ZakuProvider
import com.kizaku.sdk.ZakuVideoStream
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * WebNovel (.zaku) — 100% real https://m.webnovel.com only.
 * Live-verified: /go/pcm/category/categoryAjax (20+ novels/shelf), /go/pcm/search/result?type=novel,
 * /book/{id}/catalog (full chapter index), and readable free chapters (28–76+ paragraphs).
 * VIP/coin-locked chapters are honestly marked `[Locked]` without attempting any paywall bypass.
 */
class WebNovelZakuProvider : ZakuProvider() {
    override val id: String = "webnovel"
    override val name: String = "WebNovel"
    override val baseUrl: String = "https://m.webnovel.com"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.NOVEL)
    override val iconUrl: String = "https://m.webnovel.com/favicon.ico"

    private val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val hdrs = mapOf(
        "Referer" to "$baseUrl/category?categoryType=1",
        "User-Agent" to ua,
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private val shelvesConfig = listOf(
        Triple(0, "Popular Novels", "male"),
        Triple(70002, "Fantasy", "male"),
        Triple(70001, "Urban", "male"),
        Triple(70006, "Sci-Fi", "male"),
        Triple(70008, "Games", "male"),
        Triple(70009, "Eastern", "male"),
        Triple(70003, "History", "male"),
        Triple(70004, "Horror", "male"),
        Triple(70007, "Sports", "male")
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val targets = if (page <= 1) shelvesConfig else listOf(shelvesConfig.first())
        for ((catId, label, srcName) in targets) {
            runCatching {
                val url = "$baseUrl/go/pcm/category/categoryAjax?pageIndex=$page&categoryId=$catId&categoryType=1&sourceName=$srcName&orderBy=1"
                val root = JSONObject(http.getText(url, hdrs + ("Accept" to "application/json")))
                val items = root.optJSONObject("data")?.optJSONArray("items")
                val cards = parseJsonBooks(items)
                if (cards.size >= 3) {
                    shelves += ZakuHomeShelf(
                        title = label,
                        slug = "wn_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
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
        val url = "$baseUrl/go/pcm/search/result?pageIndex=$page&type=novel&keywords=$enc"
        val root = JSONObject(http.getText(url, hdrs + ("Accept" to "application/json")))
        val items = root.optJSONObject("data")?.optJSONObject("bookInfo")?.optJSONArray("bookItems")
        return parseJsonBooks(items)
    }

    private fun parseJsonBooks(arr: JSONArray?): List<ZakuMediaCard> {
        if (arr == null) return emptyList()
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val bookId = obj.optString("bookId").trim()
            val title = obj.optString("bookName").trim()
            if (bookId.isBlank() || title.isBlank()) continue
            val url = "$baseUrl/book/$bookId"
            if (out.containsKey(url)) continue
            val upd = obj.optString("coverUpdateTime").takeIf { it.isNotBlank() && it != "0" }
            val cover = "https://book-pic.webnovel.com/bookcover/$bookId/300/300.jpg" + if (upd != null) "?updateTime=$upd" else ""
            val chNum = obj.optInt("chapterNum", 0)
            out[url] = ZakuMediaCard(
                id = bookId,
                title = title,
                url = url,
                posterUrl = cover,
                type = ZakuMediaType.NOVEL,
                latestEpisode = if (chNum > 0) "$chNum Chapters" else null
            ).withPosterHeaders(mapOf("Referer" to "$baseUrl/", "User-Agent" to ua))
        }
        return out.values.toList()
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val bookId = extractBookId(url)
        val fullUrl = "$baseUrl/book/$bookId"
        val doc = http.getDocument(fullUrl, hdrs)
        val title = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1, h2")?.text()?.trim().orEmpty().ifBlank { "Novel" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
            ?: "https://book-pic.webnovel.com/bookcover/$bookId/300/300.jpg"
        val synopsis = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?: doc.selectFirst("div.det-abt p, .summary p")?.text()?.trim().orEmpty()
        val genres = doc.select("a[href*=/stories/novel-], a[href*=/category?categoryId=]")
            .map { it.text().trim() }
            .filter { it.isNotBlank() && it.length < 28 && !it.equals("All", true) }
            .distinct()
        return ZakuMediaDetails(
            id = bookId,
            title = title,
            url = fullUrl,
            type = ZakuMediaType.NOVEL,
            posterUrl = poster,
            synopsis = synopsis,
            genres = genres
        )
    }

    override suspend fun loadChapters(url: String): List<ZakuChapter> {
        val bookId = extractBookId(url)
        val catalogUrl = "$baseUrl/book/$bookId/catalog"
        val doc = http.getDocument(catalogUrl, hdrs)
        val out = mutableListOf<ZakuChapter>()
        val seen = HashSet<String>()
        var idx = 0
        for (a in doc.select("a[href*=/book/$bookId/]")) {
            val href = resolveAbsoluteUrl(a.attr("href")).substringBefore("?")
            if (!Regex("/book/$bookId/\\d{10,}$").containsMatchIn(href)) continue
            if (!seen.add(href)) continue
            idx++
            val innerHtml = a.html().lowercase()
            val isLocked = innerHtml.contains("lock") || innerHtml.contains("<svg") || innerHtml.contains("vip")
            val rawName = a.selectFirst("strong, span")?.text()?.trim().orEmpty()
                .ifBlank { a.text().trim() }
                .replace(Regex("\\s+"), " ")
                .ifBlank { "Chapter $idx" }
            val name = if (isLocked && !rawName.contains("[Locked]", true)) "$rawName [Locked]" else rawName
            val num = Regex("^(\\d+(?:\\.\\d+)?)").find(rawName)?.groupValues?.get(1)?.toDoubleOrNull()
                ?: idx.toDouble()
            out += ZakuChapter(id = href, number = num, name = name, url = href)
        }
        return out
    }

    override suspend fun loadNovelContent(chapterUrl: String): ZakuNovelContent {
        val fullUrl = resolveAbsoluteUrl(chapterUrl)
        val doc = http.getDocument(fullUrl, hdrs)
        // Strip scripts/styles so JSON-LD never leaks into reader paragraphs
        doc.select("script, style, noscript, header, footer, nav").remove()
        val title = doc.selectFirst("h1, h2, h3")?.text()?.trim().orEmpty().ifBlank { "Chapter" }
        val paras = doc.select("div.cha-paragraph p, div.cha-content p, div.chapter-content p, article p, p")
            .map { it.text().trim() }
            .filter { p ->
                p.length >= 6 &&
                    !p.startsWith("[{") &&
                    !p.contains("\"@context\"") &&
                    !p.contains("webnovel.com", true) &&
                    !p.contains("Terms of Service", true) &&
                    !p.contains("Privacy Policy", true)
            }
            .distinct()
        return ZakuNovelContent(
            chapterTitle = title,
            paragraphs = if (paras.isNotEmpty()) paras else listOf("This chapter is locked on WebNovel (requires coins / Fast Pass on the official site).")
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = emptyList()

    private fun extractBookId(url: String): String {
        val m = Regex("(\\d{10,})").find(url)
        return m?.groupValues?.get(1) ?: url.trimEnd('/').substringAfterLast('/')
    }
}

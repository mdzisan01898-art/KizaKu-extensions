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
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * RoyalRoad (.zaku) provider — strictly scrapes https://www.royalroad.com only.
 * Rich genre & ranking shelves, HD cover images, full chapter list & clean reader text.
 */
class RoyalRoadZakuProvider : ZakuProvider() {
    override val id: String = "royalroad"
    override val name: String = "RoyalRoad Novels"
    override val baseUrl: String = "https://www.royalroad.com"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.NOVEL)
    override val iconUrl: String = "https://raw.githubusercontent.com/mdzisan01898-art/KizaKu-extensions/main/icons/novels.png"

    private val hdrs = mapOf(
        "Referer" to "$baseUrl/",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private val shelvesConfig = listOf(
        "/fictions/best-rated" to "Best Rated",
        "/fictions/trending" to "Trending",
        "/fictions/active-popular" to "Popular This Week",
        "/fictions/latest-updates" to "Latest Updates",
        "/fictions/complete" to "Completed",
        "/fictions/search?tagsAdd=fantasy" to "Fantasy",
        "/fictions/search?tagsAdd=litrpg" to "LitRPG",
        "/fictions/search?tagsAdd=action" to "Action",
        "/fictions/search?tagsAdd=adventure" to "Adventure",
        "/fictions/search?tagsAdd=sci_fi" to "Sci-Fi",
        "/fictions/search?tagsAdd=romance" to "Romance",
        "/fictions/search?tagsAdd=mystery" to "Mystery"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val targets = if (page <= 1) shelvesConfig else listOf("/fictions/best-rated" to "Best Rated")
        for ((path, label) in targets) {
            val sep = if ('?' in path) "&" else "?"
            val url = if (page <= 1) "$baseUrl$path" else "$baseUrl$path${sep}page=$page"
            runCatching {
                val doc = http.getDocument(url, hdrs)
                val items = parseCards(doc)
                if (items.isNotEmpty()) {
                    shelves += ZakuHomeShelf(
                        title = label,
                        slug = "rr_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                        items = items,
                        hasNextPage = items.size >= 15
                    )
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val doc = http.getDocument("$baseUrl/fictions/search?title=$enc&page=$page", hdrs)
        return parseCards(doc)
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val title = doc.selectFirst("h1, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim().ifBlank { "Novel" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() && !it.contains("nocover") }?.let { resolveAbsoluteUrl(it) }
            ?: doc.selectFirst("img.thumbnail, .cover-art-container img")?.let {
                it.attr("data-src").ifBlank { it.attr("src") }
            }?.takeIf { it.isNotBlank() }?.let { resolveAbsoluteUrl(it) }
        val synopsis = doc.selectFirst(".description .hidden-content, .description, meta[property=og:description]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim()
        val genres = doc.select("span.tags a.fiction-tag").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val authors = doc.select("h4 a[href*=/profile/]").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        return ZakuMediaDetails(
            id = Regex("/fiction/(\\d+)").find(fullUrl)?.groupValues?.get(1) ?: fullUrl,
            title = title,
            url = fullUrl,
            type = ZakuMediaType.NOVEL,
            posterUrl = poster,
            synopsis = synopsis,
            genres = genres,
            authors = authors
        )
    }

    override suspend fun loadChapters(url: String): List<ZakuChapter> {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        return doc.select("table#chapters tbody tr.chapter-row, table#chapters tbody tr").mapIndexedNotNull { idx, tr ->
            val a = tr.selectFirst("a[href*=/chapter/]") ?: return@mapIndexedNotNull null
            val href = resolveAbsoluteUrl(a.attr("href"))
            val name = a.text().trim().ifBlank { "Chapter ${idx + 1}" }
            val date = tr.selectFirst("time")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ZakuChapter(
                id = Regex("/chapter/(\\d+)").find(href)?.groupValues?.get(1) ?: href,
                number = (idx + 1).toDouble(),
                name = name,
                url = href,
                dateLabel = date
            )
        }.distinctBy { it.url }
    }

    override suspend fun loadNovelContent(chapterUrl: String): ZakuNovelContent {
        val doc = http.getDocument(resolveAbsoluteUrl(chapterUrl), hdrs)
        val title = doc.selectFirst("h1, h2")?.text()?.trim().orEmpty().ifBlank { "Chapter" }
        val paras = doc.select("div.chapter-inner.chapter-content p, div.chapter-content p")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
        return ZakuNovelContent(chapterTitle = title, paragraphs = paras)
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = emptyList()

    private fun parseCards(doc: org.jsoup.nodes.Document): List<ZakuMediaCard> {
        return doc.select("div.fiction-list-item").mapNotNull { row ->
            val a = row.selectFirst("h2.fiction-title a[href*=/fiction/], a[href*=/fiction/]") ?: return@mapNotNull null
            val href = resolveAbsoluteUrl(a.attr("href"))
            val title = a.text().trim().ifBlank { row.selectFirst("h2.fiction-title")?.text().orEmpty().trim() }
            if (title.isBlank()) return@mapNotNull null
            val imgEl = row.selectFirst("img")
            val srcsetBest = imgEl?.attr("srcset")?.split(",")?.lastOrNull()?.trim()?.substringBefore(" ")
            val rawImg = srcsetBest?.takeIf { it.isNotBlank() }
                ?: imgEl?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: imgEl?.attr("src")?.takeIf { it.isNotBlank() }
            val poster = rawImg?.let { resolveAbsoluteUrl(it) }
            ZakuMediaCard(
                id = Regex("/fiction/(\\d+)").find(href)?.groupValues?.get(1) ?: href,
                title = title,
                url = href,
                posterUrl = poster,
                type = ZakuMediaType.NOVEL
            ).withPosterHeaders(hdrs)
        }.distinctBy { it.url }
    }
}

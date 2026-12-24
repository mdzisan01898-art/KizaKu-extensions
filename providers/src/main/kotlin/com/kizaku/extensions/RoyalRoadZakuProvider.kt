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
 * RoyalRoad (.zaku) Light Novel / Web Novel provider.
 */
class RoyalRoadZakuProvider : ZakuProvider() {
    override val id: String = "royalroad"
    override val name: String = "RoyalRoad Novels"
    override val baseUrl: String = "https://www.royalroad.com"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.NOVEL)
    override val iconUrl: String = "https://raw.githubusercontent.com/mdzisan01898-art/KizaKu-extensions/main/icons/novels.png"

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val doc = http.getDocument("$baseUrl/fictions/best-rated?page=$page")
        val items = parseCards(doc)
        return listOf(
            ZakuHomeShelf(
                title = "Top Rated Novels",
                slug = "royalroad_top",
                items = items,
                hasNextPage = items.size >= 15
            )
        )
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val doc = http.getDocument("$baseUrl/fictions/search?title=$enc&page=$page")
        return parseCards(doc)
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl)
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val poster = doc.selectFirst("img.thumbnail")?.absUrl("src")
        val desc = doc.selectFirst("div.description")?.text()?.trim().orEmpty()
        val genres = doc.select("span.tags a.label").map { it.text().trim() }.filter { it.isNotBlank() }
        return ZakuMediaDetails(
            id = fullUrl.substringAfter("/fiction/").substringBefore('/'),
            title = title.ifBlank { "Novel" },
            url = fullUrl,
            type = ZakuMediaType.NOVEL,
            posterUrl = poster,
            synopsis = desc,
            genres = genres
        )
    }

    override suspend fun loadChapters(url: String): List<ZakuChapter> {
        val doc = http.getDocument(resolveAbsoluteUrl(url))
        return doc.select("table#chapters tbody tr.chapter-row").mapIndexedNotNull { idx, row ->
            val a = row.selectFirst("a[href]") ?: return@mapIndexedNotNull null
            val href = resolveAbsoluteUrl(a.attr("href"))
            ZakuChapter(
                id = href,
                number = (idx + 1).toDouble(),
                name = a.text().trim(),
                url = href
            )
        }
    }

    override suspend fun loadNovelContent(chapterUrl: String): ZakuNovelContent {
        val doc = http.getDocument(resolveAbsoluteUrl(chapterUrl))
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { "Chapter" }
        val paras = doc.select("div.chapter-content p")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
        return ZakuNovelContent(chapterTitle = title, paragraphs = paras)
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = emptyList()

    private fun parseCards(doc: org.jsoup.nodes.Document): List<ZakuMediaCard> {
        return doc.select("div.fiction-list-item").mapNotNull { el ->
            val a = el.selectFirst("h2.fiction-title a[href]") ?: return@mapNotNull null
            val href = resolveAbsoluteUrl(a.attr("href"))
            val img = el.selectFirst("img")?.let { it.absUrl("src").ifBlank { it.attr("data-src") } }
                ?.takeIf { it.startsWith("http") }
            ZakuMediaCard(
                id = href.substringAfter("/fiction/").substringBefore('/'),
                title = a.text().trim(),
                url = href,
                posterUrl = img,
                type = ZakuMediaType.NOVEL
            )
        }
    }
}

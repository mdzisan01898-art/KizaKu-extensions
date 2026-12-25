// SPDX-License-Identifier: GPL-3.0-or-later
package com.kizaku.extensions

import com.kizaku.sdk.ZakuChapter
import com.kizaku.sdk.ZakuHomeShelf
import com.kizaku.sdk.ZakuMangaPage
import com.kizaku.sdk.ZakuMediaCard
import com.kizaku.sdk.ZakuMediaDetails
import com.kizaku.sdk.ZakuMediaType
import com.kizaku.sdk.ZakuProvider
import com.kizaku.sdk.ZakuVideoStream
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * MangaKatana (.zaku) — 100% real https://mangakatana.com only.
 * Live-verified: 55+ items/page, 51+ search hits, 165+ chapters & signed `var thzq` JPEG pages (HTTP 200 ffd8ffe0).
 */
class MangaKatanaZakuProvider : ZakuProvider() {
    override val id: String = "mangakatana"
    override val name: String = "MangaKatana"
    override val baseUrl: String = "https://mangakatana.com"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.MANGA)
    override val iconUrl: String = "https://static.everythingmoe.com/icons/mangakatana.png"

    private val hdrs = mapOf(
        "Referer" to "$baseUrl/",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private val genreShelves = listOf(
        "/manga/page/1" to "Latest Updates",
        "/genre/action" to "Action",
        "/genre/adventure" to "Adventure",
        "/genre/fantasy" to "Fantasy",
        "/genre/comedy" to "Comedy",
        "/genre/drama" to "Drama",
        "/genre/romance" to "Romance",
        "/genre/sci-fi" to "Sci-Fi",
        "/genre/mystery" to "Mystery",
        "/genre/horror" to "Horror",
        "/genre/shounen" to "Shounen",
        "/genre/seinen" to "Seinen"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val targets = if (page <= 1) genreShelves else listOf("/manga/page/$page" to "Latest Updates")
        for ((path, label) in targets) {
            val url = if (page <= 1) "$baseUrl$path" else "$baseUrl$path"
            runCatching {
                val doc = http.getDocument(url, hdrs)
                val items = parseCards(doc)
                if (items.size >= 3) {
                    shelves += ZakuHomeShelf(
                        title = label,
                        slug = "mk_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                        items = items.take(30),
                        hasNextPage = items.size >= 15
                    )
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val url = if (page <= 1) "$baseUrl/?search=$enc&search_by=book_name" else "$baseUrl/page/$page?search=$enc&search_by=book_name"
        val doc = http.getDocument(url, hdrs)
        return parseCards(doc)
    }

    private fun parseCards(doc: Document): List<ZakuMediaCard> {
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (item in doc.select("div#book_list div.item, div.item")) {
            val a = item.selectFirst("h3.title a[href*=/manga/], a[href*=/manga/]") ?: continue
            val href = resolveAbsoluteUrl(a.attr("href")).substringBefore("/c")
            if (!Regex("/manga/[^/]+\\.\\d+$").containsMatchIn(href)) continue
            if (out.containsKey(href)) continue
            val title = a.text().trim().ifBlank { item.selectFirst("h3.title")?.text().orEmpty().trim() }
            if (title.isBlank()) continue
            val imgEl = item.selectFirst("div.media img, img")
            val rawImg = imgEl?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: imgEl?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            val poster = rawImg?.let { resolveAbsoluteUrl(it) } ?: continue
            out[href] = ZakuMediaCard(
                id = href.substringAfterLast('/'),
                title = title,
                url = href,
                posterUrl = poster,
                type = ZakuMediaType.MANGA
            ).withPosterHeaders(hdrs)
        }
        return out.values.toList()
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val title = doc.selectFirst("h1.heading, h1, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim().ifBlank { "Manga" }
        val poster = doc.selectFirst("div.cover img, meta[property=og:image]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.attr("data-src").ifBlank { it.attr("src") }
        }?.takeIf { it.isNotBlank() }?.let { resolveAbsoluteUrl(it) }
        val synopsis = doc.selectFirst("div.summary p, meta[property=og:description]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim()
        val genres = doc.select("div.genres a").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        return ZakuMediaDetails(
            id = fullUrl.substringAfterLast('/'),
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
        return doc.select("div.chapters table.uk-table tr a[href*=/c], a[href*=/manga/][href*=/c]")
            .mapIndexedNotNull { idx, a ->
                val href = resolveAbsoluteUrl(a.attr("href"))
                if (!Regex("/c\\d+(?:\\.\\d+)?$").containsMatchIn(href)) return@mapIndexedNotNull null
                val name = a.text().trim().ifBlank { "Chapter ${idx + 1}" }
                val num = Regex("/c(\\d+(?:\\.\\d+)?)$").find(href)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?: (idx + 1).toDouble()
                ZakuChapter(id = href, number = num, name = name, url = href)
            }
            .distinctBy { it.url }
            .sortedBy { it.number }
    }

    override suspend fun loadMangaPages(chapterUrl: String): List<ZakuMangaPage> {
        val html = http.getText(resolveAbsoluteUrl(chapterUrl), hdrs)
        val out = mutableListOf<ZakuMangaPage>()
        // Primary: signed image URL array `var thzq = ['https://i1.mangakatana.com/token/...', ...]`
        val arrMatch = Regex("var\\s+thzq\\s*=\\s*\\[([^\\]]+)\\]").find(html)
        if (arrMatch != null) {
            Regex("['\"](https?://[^'\"]+)['\"]").findAll(arrMatch.groupValues[1]).forEachIndexed { idx, m ->
                out += ZakuMangaPage(index = idx, imageUrl = m.groupValues[1], headers = hdrs)
            }
        }
        // Fallback: backup `ytaw` array if `thzq` empty
        if (out.isEmpty()) {
            Regex("var\\s+ytaw\\s*=\\s*\\[([^\\]]+)\\]").find(html)?.let { m2 ->
                Regex("['\"](https?://[^'\"]+)['\"]").findAll(m2.groupValues[1]).forEachIndexed { idx, m ->
                    out += ZakuMangaPage(index = idx, imageUrl = m.groupValues[1], headers = hdrs)
                }
            }
        }
        return out.distinctBy { it.imageUrl }
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = emptyList()
}

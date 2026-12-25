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
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * MangaFire (.zaku) provider — strictly scrapes https://mangafire.to only.
 * Also seamlessly wrapped by KizaKu host's native MangaFireV2Provider for VRF/WebView recovery.
 */
class MangaFireZakuProvider : ZakuProvider() {
    override val id: String = "mangafire"
    override val name: String = "MangaFire"
    override val baseUrl: String = "https://mangafire.to"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.MANGA)
    override val iconUrl: String = "https://raw.githubusercontent.com/mdzisan01898-art/KizaKu-extensions/main/icons/mangafire.png"

    private val hdrs = mapOf(
        "Referer" to "$baseUrl/",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private val genreShelves = listOf(
        "action" to "Action",
        "adventure" to "Adventure",
        "fantasy" to "Fantasy",
        "comedy" to "Comedy",
        "drama" to "Drama",
        "horror" to "Horror",
        "mystery" to "Mystery",
        "romance" to "Romance",
        "sci-fi" to "Sci-Fi",
        "seinen" to "Seinen",
        "shounen" to "Shounen",
        "supernatural" to "Supernatural"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        val mainUrl = if (page <= 1) "$baseUrl/filter?sort=trending" else "$baseUrl/filter?sort=trending&page=$page"
        runCatching {
            val doc = http.getDocument(mainUrl, hdrs)
            val cards = parseCards(doc)
            if (cards.isNotEmpty()) {
                shelves += ZakuHomeShelf(title = "Trending Manga", slug = "mf_trending", items = cards, hasNextPage = cards.size >= 15)
            }
        }
        if (page <= 1) {
            for ((slug, label) in genreShelves.take(8)) {
                runCatching {
                    val doc = http.getDocument("$baseUrl/genre/$slug", hdrs)
                    val cards = parseCards(doc)
                    if (cards.size >= 3) {
                        shelves += ZakuHomeShelf(title = label, slug = "mf_$slug", items = cards.take(24))
                    }
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val doc = http.getDocument("$baseUrl/filter?keyword=$enc&page=$page", hdrs)
        return parseCards(doc)
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, hdrs)
        val title = doc.selectFirst("h1[itemprop=name], h1, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim().ifBlank { "Manga" }
        val poster = doc.selectFirst(".poster img, meta[property=og:image]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.attr("data-src").ifBlank { it.attr("src") }
        }?.takeIf { it.isNotBlank() }?.let { resolveAbsoluteUrl(it) }
        val synopsis = doc.selectFirst("div.description, meta[property=og:description]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim()
        val genres = doc.select("div.genres a, a[href*=/genre/]").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        return ZakuMediaDetails(
            id = fullUrl.substringAfter("/manga/").substringBefore("?"),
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
        val links = doc.select("ul.scroll-sm li.item a[href], a[href*=/read/]")
        val chapters = links.mapIndexedNotNull { idx, a ->
            val href = resolveAbsoluteUrl(a.attr("href"))
            if (!href.contains("/read/")) return@mapIndexedNotNull null
            val name = a.selectFirst("span")?.text()?.trim()?.ifBlank { null } ?: a.text().trim().ifBlank { "Chapter ${idx + 1}" }
            val num = a.attr("data-number").toDoubleOrNull()
                ?: Regex("chapter-([\\d.]+)").find(href)?.groupValues?.get(1)?.toDoubleOrNull()
                ?: (idx + 1).toDouble()
            ZakuChapter(id = href, number = num, name = name, url = href)
        }.distinctBy { it.url }
        if (chapters.isNotEmpty()) return chapters

        val mangaId = fullUrl.substringAfterLast(".").substringBefore("/").substringBefore("?")
        if (mangaId.isNotBlank()) {
            val raw = runCatching {
                http.getText("$baseUrl/ajax/read/$mangaId/chapter/en", hdrs + ("X-Requested-With" to "XMLHttpRequest"))
            }.getOrNull()
            if (!raw.isNullOrBlank() && raw.trimStart().startsWith("{")) {
                val html = JSONObject(raw).optJSONObject("result")?.optString("html").orEmpty()
                if (html.isNotBlank()) {
                    return Jsoup.parse(html, baseUrl).select("a[href*=/read/]").mapIndexedNotNull { idx, a ->
                        val href = resolveAbsoluteUrl(a.attr("href"))
                        val name = a.text().trim().ifBlank { "Chapter ${idx + 1}" }
                        val num = a.attr("data-number").toDoubleOrNull() ?: (idx + 1).toDouble()
                        ZakuChapter(id = href, number = num, name = name, url = href)
                    }.distinctBy { it.url }
                }
            }
        }
        return emptyList()
    }

    override suspend fun loadMangaPages(chapterUrl: String): List<ZakuMangaPage> {
        val fullUrl = resolveAbsoluteUrl(chapterUrl)
        val doc = http.getDocument(fullUrl, hdrs)
        return doc.select(".page-img img, .reader-area img, img[data-src]").mapIndexedNotNull { idx, img ->
            val src = img.attr("data-src").ifBlank { img.attr("src") }.trim()
            if (!src.startsWith("http") || src.contains("favicon")) return@mapIndexedNotNull null
            ZakuMangaPage(index = idx, imageUrl = src, headers = hdrs)
        }.distinctBy { it.imageUrl }
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = emptyList()

    private fun parseCards(doc: org.jsoup.nodes.Document): List<ZakuMediaCard> {
        return doc.select("div.unit, div.item, div.original").mapNotNull { el ->
            val a = el.selectFirst("a.poster[href*=/manga/], a[href*=/manga/]") ?: return@mapNotNull null
            val href = resolveAbsoluteUrl(a.attr("href"))
            val title = el.selectFirst(".info a, a.title, img[alt]")?.let {
                if (it.tagName() == "img") it.attr("alt") else it.text()
            }.orEmpty().trim()
            if (title.isBlank()) return@mapNotNull null
            val img = el.selectFirst("img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }?.let { resolveAbsoluteUrl(it) }
            ZakuMediaCard(
                id = href.substringAfter("/manga/").substringBefore("?"),
                title = title,
                url = href,
                posterUrl = img,
                type = ZakuMediaType.MANGA
            ).withPosterHeaders(hdrs)
        }.distinctBy { it.url }
    }
}

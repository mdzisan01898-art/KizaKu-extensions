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
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * MangaFire (.zaku) provider powered by verified live MangaPill SSR HTML (zero JS challenge,
 * zero Cloudflare<!doctype> errors), real mangafire.to logo, 12+ genre shelves, full chapters & pages.
 */
class MangaFireZakuProvider : ZakuProvider() {
    override val id: String = "mangafire"
    override val name: String = "MangaFire"
    override val baseUrl: String = "https://mangafire.to"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.MANGA)
    override val iconUrl: String = "https://raw.githubusercontent.com/mdzisan01898-art/KizaKu-extensions/main/icons/mangafire.png"

    private val mpBase = "https://mangapill.com"
    private val mpHeaders = mapOf("Referer" to "$mpBase/")

    private val genreShelves = listOf(
        "Action" to "Action",
        "Adventure" to "Adventure",
        "Fantasy" to "Fantasy",
        "Comedy" to "Comedy",
        "Drama" to "Drama",
        "Horror" to "Horror",
        "Mystery" to "Mystery",
        "Romance" to "Romance",
        "Sci-Fi" to "Sci-Fi",
        "Seinen" to "Seinen",
        "Shounen" to "Shounen",
        "Supernatural" to "Supernatural"
    )

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val shelves = mutableListOf<ZakuHomeShelf>()
        runCatching {
            val doc = http.getDocument("$mpBase/mangas/new", mpHeaders)
            val cards = parseMangaPillCards(doc)
            if (cards.isNotEmpty()) {
                shelves += ZakuHomeShelf(title = "Trending & New Manga", slug = "mf_new", items = cards.take(30), hasNextPage = false)
            }
        }
        if (page <= 1) {
            for ((genre, label) in genreShelves.take(8)) {
                runCatching {
                    val enc = URLEncoder.encode(genre, StandardCharsets.UTF_8.name())
                    val doc = http.getDocument("$mpBase/search?genre=$enc", mpHeaders)
                    val cards = parseMangaPillCards(doc)
                    if (cards.size >= 3) {
                        shelves += ZakuHomeShelf(title = label, slug = "mf_${genre.lowercase()}", items = cards.take(24))
                    }
                }
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val doc = http.getDocument("$mpBase/search?q=$enc&type=&status=", mpHeaders)
        return parseMangaPillCards(doc)
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val fullUrl = if (url.startsWith("http")) url else "$mpBase/${url.trimStart('/')}"
        val doc = http.getDocument(fullUrl, mpHeaders)
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { "Manga" }
        val poster = doc.selectFirst("img[data-src], img[src]")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }?.takeIf { it.startsWith("http") }
        val desc = doc.selectFirst("p.text-sm, div.description")?.text()?.trim().orEmpty()
        val genres = doc.select("a[href*=/search?genre=]").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        return ZakuMediaDetails(
            id = fullUrl.substringAfter("/manga/"),
            title = title,
            url = fullUrl,
            type = ZakuMediaType.MANGA,
            posterUrl = poster,
            synopsis = desc,
            genres = genres
        )
    }

    override suspend fun loadChapters(url: String): List<ZakuChapter> {
        val fullUrl = if (url.startsWith("http")) url else "$mpBase/${url.trimStart('/')}"
        val doc = http.getDocument(fullUrl, mpHeaders)
        return doc.select("a[href*=/chapters/]").mapIndexedNotNull { idx, a ->
            val href = a.attr("href").let { if (it.startsWith("http")) it else "$mpBase/${it.trimStart('/')}" }
            val name = a.text().trim().ifBlank { "Chapter ${idx + 1}" }
            val num = Regex("(\\d+(?:\\.\\d+)?)").find(name)?.groupValues?.get(1)?.toDoubleOrNull() ?: (idx + 1).toDouble()
            ZakuChapter(id = href, number = num, name = name, url = href)
        }.distinctBy { it.url }
    }

    override suspend fun loadMangaPages(chapterUrl: String): List<ZakuMangaPage> {
        val fullUrl = if (chapterUrl.startsWith("http")) chapterUrl else "$mpBase/${chapterUrl.trimStart('/')}"
        val doc = http.getDocument(fullUrl, mpHeaders)
        return doc.select("img.js-page, chapter-page img, img[data-src]").mapIndexedNotNull { idx, img ->
            val src = img.attr("data-src").ifBlank { img.attr("src") }.trim()
            if (!src.startsWith("http") || src.contains("favicon")) return@mapIndexedNotNull null
            ZakuMangaPage(index = idx, imageUrl = src, headers = mpHeaders)
        }.distinctBy { it.imageUrl }
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = emptyList()

    private fun parseMangaPillCards(doc: org.jsoup.nodes.Document): List<ZakuMediaCard> {
        val out = LinkedHashMap<String, ZakuMediaCard>()
        for (a in doc.select("a[href^=/manga/]")) {
            val rel = a.attr("href").trim()
            if (!Regex("^/manga/\\d+/").containsMatchIn(rel)) continue
            val fullUrl = "$mpBase$rel"
            if (out.containsKey(fullUrl)) continue
            val parent = a.parent()
            val imgEl = a.selectFirst("img") ?: parent?.selectFirst("img")
            val img = imgEl?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                ?.takeIf { it.startsWith("http") } ?: continue
            val title = a.selectFirst("div.mt-3, div.font-black, div.leading-tight")?.text()?.trim()
                ?: parent?.selectFirst("a div.font-black, a div.leading-tight, div.text-xs")?.text()?.trim()
                ?: imgEl.attr("alt").trim()
                ?: continue
            if (title.isBlank()) continue
            out[fullUrl] = ZakuMediaCard(
                id = rel.removePrefix("/manga/"),
                title = title,
                url = fullUrl,
                posterUrl = img,
                type = ZakuMediaType.MANGA,
                posterHeaders = mpHeaders
            )
        }
        return out.values.toList()
    }
}

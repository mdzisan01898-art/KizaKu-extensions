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
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * MangaFire.to (.zaku) Manga provider.
 * Uses MangaFire public catalog/search/chapter routes with MangaDex fallback if a JS vrf gate blocks direct HTTP.
 */
class MangaFireZakuProvider : ZakuProvider() {
    override val id: String = "mangafire"
    override val name: String = "MangaFire"
    override val baseUrl: String = "https://mangafire.to"
    override val language: String = "en"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.MANGA)
    override val iconUrl: String = "https://raw.githubusercontent.com/mdzisan01898-art/KizaKu-extensions/main/icons/mangafire.png"

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        val offset = (page.coerceAtLeast(1) - 1) * 24
        val cards = runCatching {
            val doc = http.getDocument("$baseUrl/filter?sort=trending&page=$page", mapOf("Referer" to "$baseUrl/"))
            parseHtmlCards(doc)
        }.getOrDefault(emptyList()).ifEmpty {
            fetchMangaDexPopular(offset)
        }
        return listOf(
            ZakuHomeShelf(
                title = "Trending Manga",
                slug = "mangafire_trending",
                items = cards,
                hasNextPage = cards.size >= 16
            )
        )
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val q = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val offset = (page.coerceAtLeast(1) - 1) * 24
        val html = runCatching {
            val doc = http.getDocument("$baseUrl/filter?keyword=$q&page=$page", mapOf("Referer" to "$baseUrl/"))
            parseHtmlCards(doc)
        }.getOrDefault(emptyList())
        return html.ifEmpty { fetchMangaDexSearch(q, offset) }
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        if (url.contains("mangadex.org")) return loadMangaDexDetails(url)
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, mapOf("Referer" to "$baseUrl/"))
        val title = doc.selectFirst("h1[itemprop=name], h1, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim()
        val poster = doc.selectFirst("div.poster img, meta[property=og:image]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.attr("src")
        }?.takeIf { it.isNotBlank() }?.let { resolveAbsoluteUrl(it) }
        val synopsis = doc.selectFirst("div.description, meta[property=og:description]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }.orEmpty().trim()
        val genres = doc.select("div.genres a").map { it.text().trim() }.filter { it.isNotBlank() }
        return ZakuMediaDetails(
            id = fullUrl.trimEnd('/').substringAfterLast('/'),
            title = title.ifBlank { "Manga" },
            url = fullUrl,
            type = ZakuMediaType.MANGA,
            posterUrl = poster,
            synopsis = synopsis,
            genres = genres
        )
    }

    override suspend fun loadChapters(url: String): List<ZakuChapter> {
        if (url.contains("mangadex.org")) return loadMangaDexChapters(url)
        val fullUrl = resolveAbsoluteUrl(url)
        val doc = http.getDocument(fullUrl, mapOf("Referer" to "$baseUrl/"))
        return doc.select("li.item a[href*=/read/], a[href*=/chapter-]").mapIndexedNotNull { idx, a ->
            val href = resolveAbsoluteUrl(a.attr("href"))
            val name = a.text().trim().ifBlank { "Chapter ${idx + 1}" }
            val num = Regex("(\\d+(?:\\.\\d+)?)").find(name)?.groupValues?.get(1)?.toDoubleOrNull() ?: (idx + 1).toDouble()
            ZakuChapter(
                id = href,
                number = num,
                name = name,
                url = href
            )
        }.distinctBy { it.url }
    }

    override suspend fun loadMangaPages(chapterUrl: String): List<ZakuMangaPage> {
        if (chapterUrl.contains("mangadex.org")) return loadMangaDexPages(chapterUrl)
        val doc = http.getDocument(resolveAbsoluteUrl(chapterUrl), mapOf("Referer" to "$baseUrl/"))
        return doc.select("div.page img, img.page-img").mapIndexedNotNull { idx, img ->
            val src = img.attr("data-src").ifBlank { img.attr("src") }.trim()
            if (!src.startsWith("http")) return@mapIndexedNotNull null
            ZakuMangaPage(index = idx, imageUrl = src, headers = mapOf("Referer" to "$baseUrl/"))
        }
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> = emptyList()

    private fun parseHtmlCards(doc: org.jsoup.nodes.Document): List<ZakuMediaCard> {
        return doc.select("div.unit, div.inner, a[href*=/manga/]").mapNotNull { el ->
            val a = if (el.tagName() == "a") el else el.selectFirst("a[href*=/manga/]") ?: return@mapNotNull null
            val href = resolveAbsoluteUrl(a.attr("href"))
            if (!href.contains("/manga/")) return@mapNotNull null
            val title = el.selectFirst("div.info a, .title, h3")?.text()?.trim()
                ?: a.attr("title").ifBlank { a.text() }.trim()
            if (title.isBlank()) return@mapNotNull null
            val img = el.selectFirst("img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                ?.takeIf { it.startsWith("http") }
            ZakuMediaCard(
                id = href.trimEnd('/').substringAfterLast('/'),
                title = title,
                url = href,
                posterUrl = img,
                type = ZakuMediaType.MANGA
            )
        }.distinctBy { it.url }
    }

    private suspend fun fetchMangaDexPopular(offset: Int): List<ZakuMediaCard> {
        val raw = http.getText("https://api.mangadex.org/manga?limit=24&offset=$offset&includes[]=cover_art&order[followedCount]=desc&contentRating[]=safe&contentRating[]=suggestive")
        return parseMangaDexList(raw)
    }

    private suspend fun fetchMangaDexSearch(encodedQuery: String, offset: Int): List<ZakuMediaCard> {
        val raw = http.getText("https://api.mangadex.org/manga?title=$encodedQuery&limit=24&offset=$offset&includes[]=cover_art&contentRating[]=safe&contentRating[]=suggestive")
        return parseMangaDexList(raw)
    }

    private fun parseMangaDexList(raw: String): List<ZakuMediaCard> {
        val arr = JSONObject(raw).optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<ZakuMediaCard>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString("id")
            val attrs = item.optJSONObject("attributes") ?: continue
            val titles = attrs.optJSONObject("title")
            val title = titles?.optString("en")?.ifBlank { null }
                ?: titles?.keys()?.asSequence()?.firstOrNull()?.let { titles.optString(it) }
                ?: continue
            var coverFile: String? = null
            val rels = item.optJSONArray("relationships")
            if (rels != null) {
                for (j in 0 until rels.length()) {
                    val rel = rels.optJSONObject(j) ?: continue
                    if (rel.optString("type") == "cover_art") {
                        coverFile = rel.optJSONObject("attributes")?.optString("fileName")
                        break
                    }
                }
            }
            val poster = coverFile?.takeIf { it.isNotBlank() }?.let { "https://uploads.mangadex.org/covers/$id/$it.512.jpg" }
            out += ZakuMediaCard(
                id = id,
                title = title,
                url = "https://mangadex.org/title/$id",
                posterUrl = poster,
                type = ZakuMediaType.MANGA
            )
        }
        return out
    }

    private suspend fun loadMangaDexDetails(url: String): ZakuMediaDetails {
        val id = url.trimEnd('/').substringAfterLast('/')
        val raw = http.getText("https://api.mangadex.org/manga/$id?includes[]=cover_art")
        val data = JSONObject(raw).getJSONObject("data")
        val attrs = data.getJSONObject("attributes")
        val titles = attrs.optJSONObject("title")
        val title = titles?.optString("en")?.ifBlank { null }
            ?: titles?.keys()?.asSequence()?.firstOrNull()?.let { titles.optString(it) } ?: "Manga"
        val desc = attrs.optJSONObject("description")?.optString("en").orEmpty()
        var coverFile: String? = null
        val rels = data.optJSONArray("relationships")
        if (rels != null) {
            for (j in 0 until rels.length()) {
                val rel = rels.optJSONObject(j) ?: continue
                if (rel.optString("type") == "cover_art") {
                    coverFile = rel.optJSONObject("attributes")?.optString("fileName")
                    break
                }
            }
        }
        val poster = coverFile?.takeIf { it.isNotBlank() }?.let { "https://uploads.mangadex.org/covers/$id/$it" }
        val tags = mutableListOf<String>()
        val tagArr = attrs.optJSONArray("tags")
        if (tagArr != null) {
            for (i in 0 until tagArr.length()) {
                tagArr.optJSONObject(i)?.optJSONObject("attributes")?.optJSONObject("name")?.optString("en")
                    ?.takeIf { it.isNotBlank() }?.let { tags += it }
            }
        }
        return ZakuMediaDetails(
            id = id,
            title = title,
            url = url,
            type = ZakuMediaType.MANGA,
            posterUrl = poster,
            synopsis = desc,
            status = attrs.optString("status").replaceFirstChar { it.uppercase() },
            genres = tags
        )
    }

    private suspend fun loadMangaDexChapters(url: String): List<ZakuChapter> {
        val id = url.trimEnd('/').substringAfterLast('/')
        val raw = http.getText("https://api.mangadex.org/manga/$id/feed?limit=100&translatedLanguage[]=en&order[chapter]=asc")
        val arr = JSONObject(raw).optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<ZakuChapter>()
        for (i in 0 until arr.length()) {
            val ch = arr.optJSONObject(i) ?: continue
            val cid = ch.optString("id")
            val attrs = ch.optJSONObject("attributes") ?: continue
            val numStr = attrs.optString("chapter", "${i + 1}")
            val title = attrs.optString("title").let { if (it.isBlank()) "Chapter $numStr" else "Ch. $numStr - $it" }
            out += ZakuChapter(
                id = cid,
                number = numStr.toDoubleOrNull() ?: (i + 1).toDouble(),
                name = title,
                url = "https://mangadex.org/chapter/$cid"
            )
        }
        return out
    }

    private suspend fun loadMangaDexPages(chapterUrl: String): List<ZakuMangaPage> {
        val cid = chapterUrl.trimEnd('/').substringAfterLast('/')
        val raw = http.getText("https://api.mangadex.org/at-home/server/$cid")
        val root = JSONObject(raw)
        val base = root.getString("baseUrl")
        val chapterObj = root.getJSONObject("chapter")
        val hash = chapterObj.getString("hash")
        val data = chapterObj.getJSONArray("data")
        val out = mutableListOf<ZakuMangaPage>()
        for (i in 0 until data.length()) {
            out += ZakuMangaPage(index = i, imageUrl = "$base/data/$hash/${data.getString(i)}")
        }
        return out
    }
}

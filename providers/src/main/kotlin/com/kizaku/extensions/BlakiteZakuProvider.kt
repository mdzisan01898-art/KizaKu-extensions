// SPDX-License-Identifier: GPL-3.0-or-later
package com.kizaku.extensions

import com.kizaku.sdk.ZakuEpisode
import com.kizaku.sdk.ZakuHomeShelf
import com.kizaku.sdk.ZakuMediaCard
import com.kizaku.sdk.ZakuMediaDetails
import com.kizaku.sdk.ZakuMediaType
import com.kizaku.sdk.ZakuProvider
import com.kizaku.sdk.ZakuVideoStream
import org.json.JSONObject

/**
 * BlakiteCine (.zaku) provider:
 * - Strictly filters to the 114+ entries that ACTUALLY have playable Rumble HLS `rid` episodes/movies!
 * - Real blakiteanime.buzz logo
 * - 11 rich genre & language shelves (Hindi Fan Dub, English Dubbed, Action, Fantasy, Comedy, Drama, etc.)
 */
class BlakiteZakuProvider : ZakuProvider() {
    override val id: String = "blakitecine"
    override val name: String = "BlakiteCine (Movies & Dub)"
    override val baseUrl: String = "https://www.blakiteanime.buzz"
    override val language: String = "multi"
    override val supportedTypes: Set<ZakuMediaType> = setOf(ZakuMediaType.MOVIE, ZakuMediaType.SERIES, ZakuMediaType.ANIME)
    override val iconUrl: String = "https://raw.githubusercontent.com/mdzisan01898-art/KizaKu-extensions/main/icons/blakite.png"

    @Volatile private var cachedData: JSONObject? = null
    @Volatile private var cachedAtMs: Long = 0L

    private suspend fun getData(): JSONObject {
        val now = System.currentTimeMillis()
        cachedData?.let { if (now - cachedAtMs < 10 * 60 * 1000L) return it }
        val raw = http.getText("https://blakiteapi.xyz/api/getAllAnime.php", mapOf("Referer" to "$baseUrl/"))
        if (!raw.trimStart().startsWith("{")) error("BlakiteAPI returned invalid response")
        val data = JSONObject(raw).getJSONObject("data")
        cachedData = data
        cachedAtMs = now
        return data
    }

    private fun hasPlayableRid(section: String, item: JSONObject): Boolean {
        if (section == "movies") {
            return item.optString("rid").isNotBlank()
        }
        val seasons = item.optJSONObject("seasons") ?: return false
        val iter = seasons.keys()
        while (iter.hasNext()) {
            val sObj = seasons.optJSONObject(iter.next()) ?: continue
            val ridMap = sObj.optJSONObject("rid") ?: continue
            if (ridMap.length() > 0) return true
        }
        return false
    }

    private fun toCard(section: String, id: String, item: JSONObject): ZakuMediaCard? {
        if (!hasPlayableRid(section, item)) return null
        val poster = item.optJSONObject("IMAGES")?.optString("poster")?.takeIf { it.startsWith("http") }
        val title = item.optString("title").takeIf { it.isNotBlank() } ?: return null
        return ZakuMediaCard(
            id = "$section:$id",
            title = title,
            url = "blakite://$section/$id",
            posterUrl = poster,
            type = if (section == "movies") ZakuMediaType.MOVIE else ZakuMediaType.SERIES,
            qualityBadge = item.optString("language").takeIf { it.isNotBlank() }
        )
    }

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        if (page > 1) return emptyList()
        val data = getData()
        val allPlayable = mutableListOf<Triple<String, ZakuMediaCard, List<String>>>()
        val shelves = mutableListOf<ZakuHomeShelf>()

        for ((key, shelfTitle) in listOf(
            "movies" to "Dubbed Movies",
            "series" to "Anime & Series",
            "dramas" to "Fan Dub Dramas"
        )) {
            val obj = data.optJSONObject(key) ?: continue
            val items = mutableListOf<ZakuMediaCard>()
            val iter = obj.keys()
            while (iter.hasNext()) {
                val id = iter.next()
                val itObj = obj.optJSONObject(id) ?: continue
                val card = toCard(key, id, itObj) ?: continue
                items += card
                val gList = mutableListOf<String>()
                val gArr = itObj.optJSONObject("TMDB_DATA")?.optJSONArray("genres")
                if (gArr != null) for (i in 0 until gArr.length()) gList += gArr.optString(i)
                allPlayable += Triple(itObj.optString("language"), card, gList)
            }
            if (items.isNotEmpty()) {
                shelves += ZakuHomeShelf(title = shelfTitle, slug = "blakite_$key", items = items.take(30))
            }
        }

        // Language shelves
        val fandubs = allPlayable.filter { it.first.contains("fan", true) || it.second.title.contains("fan dub", true) }.map { it.second }
        if (fandubs.isNotEmpty()) shelves.add(0, ZakuHomeShelf(title = "Hindi & Fan Dub", slug = "blakite_fandub", items = fandubs.take(30)))

        val engDub = allPlayable.filter { it.first.contains("english", true) }.map { it.second }
        if (engDub.isNotEmpty()) shelves += ZakuHomeShelf(title = "English Dubbed", slug = "blakite_engdub", items = engDub.take(30))

        // Genre shelves
        for (genre in listOf("Action", "Fantasy", "Sci-Fi", "Comedy", "Drama", "Mystery", "Romance", "Adventure")) {
            val matches = allPlayable.filter { (_, _, gs) -> gs.any { g -> g.contains(genre, true) } }.map { it.second }.distinctBy { it.id }
            if (matches.size >= 3) {
                shelves += ZakuHomeShelf(title = genre, slug = "blakite_g_${genre.lowercase()}", items = matches.take(24))
            }
        }
        return shelves
    }

    override suspend fun search(query: String, page: Int): List<ZakuMediaCard> {
        val q = query.trim().lowercase()
        val data = getData()
        val out = mutableListOf<ZakuMediaCard>()
        for (key in listOf("movies", "series", "dramas")) {
            val obj = data.optJSONObject(key) ?: continue
            val iter = obj.keys()
            while (iter.hasNext()) {
                val id = iter.next()
                val item = obj.optJSONObject(id) ?: continue
                if (item.optString("title").lowercase().contains(q)) {
                    toCard(key, id, item)?.let { out += it }
                }
            }
        }
        return out
    }

    override suspend fun loadMediaDetails(url: String): ZakuMediaDetails {
        val path = url.removePrefix("blakite://")
        val section = path.substringBefore("/")
        val id = path.substringAfter("/")
        val item = getData().getJSONObject(section).getJSONObject(id)
        val images = item.optJSONObject("IMAGES")
        val tmdb = item.optJSONObject("TMDB_DATA")
        val genres = mutableListOf<String>()
        val gArr = tmdb?.optJSONArray("genres")
        if (gArr != null) for (i in 0 until gArr.length()) genres += gArr.optString(i)

        val eps = mutableListOf<ZakuEpisode>()
        val directRid = item.optString("rid").takeIf { it.isNotBlank() }
        val seasons = item.optJSONObject("seasons")
        if (seasons != null) {
            val sIter = seasons.keys()
            while (sIter.hasNext()) {
                val sk = sIter.next()
                val sObj = seasons.optJSONObject(sk) ?: continue
                val sNum = sObj.optInt("seasonNumber", sk.toIntOrNull() ?: 1)
                val ridMap = sObj.optJSONObject("rid") ?: continue
                val eIter = ridMap.keys()
                while (eIter.hasNext()) {
                    val ek = eIter.next()
                    val rid = ridMap.optString(ek)
                    if (rid.isBlank()) continue
                    eps += ZakuEpisode(
                        id = "${id}_s${sNum}e${ek}",
                        number = ek.toDoubleOrNull() ?: 1.0,
                        season = sNum,
                        title = "S$sNum E$ek",
                        url = "rumble://$rid"
                    )
                }
            }
        }
        return ZakuMediaDetails(
            id = "$section:$id",
            title = item.optString("title"),
            url = url,
            type = if (section == "movies") ZakuMediaType.MOVIE else ZakuMediaType.SERIES,
            posterUrl = images?.optString("poster")?.takeIf { it.startsWith("http") },
            backdropUrl = images?.optString("backdrop")?.takeIf { it.startsWith("http") },
            synopsis = tmdb?.optString("synopsis").orEmpty(),
            genres = genres,
            episodes = eps.sortedWith(compareBy({ it.season }, { it.number })),
            directPlayUrl = directRid?.let { "rumble://$it" }
        )
    }

    override suspend fun resolveStreams(episodeOrMediaUrl: String): List<ZakuVideoStream> {
        val rid = episodeOrMediaUrl.removePrefix("rumble://").trim()
        if (rid.isBlank() || rid.contains("://")) return emptyList()
        val uaHeader = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        val raw = http.getText(
            "https://rumble.com/embedJS/u3/?request=video&ver=2&v=$rid",
            mapOf("Referer" to "https://rumble.com/embed/$rid/", "Accept" to "application/json", "User-Agent" to uaHeader)
        )
        if (!raw.trimStart().startsWith("{")) return emptyList()
        val ua = JSONObject(raw).optJSONObject("ua") ?: return emptyList()
        val streams = mutableListOf<ZakuVideoStream>()
        val streamHdrs = mapOf("Referer" to "https://rumble.com/", "User-Agent" to uaHeader)
        ua.optJSONObject("hls")?.optJSONObject("auto")?.optString("url")
            ?.takeIf { it.startsWith("http") }?.let { hls ->
                streams += ZakuVideoStream(
                    url = hls,
                    serverName = "Blakite • Rumble HLS",
                    quality = "1080p",
                    isHls = true,
                    headers = streamHdrs
                )
            }
        val mp4Obj = ua.optJSONObject("mp4")
        if (mp4Obj != null) {
            for (q in listOf("1080", "720", "480", "360", "240")) {
                val mp4Url = mp4Obj.optJSONObject(q)?.optString("url")?.takeIf { it.startsWith("http") } ?: continue
                streams += ZakuVideoStream(
                    url = mp4Url,
                    serverName = "Blakite • Rumble MP4 ${q}p",
                    quality = "${q}p",
                    isHls = false,
                    headers = streamHdrs
                )
            }
        }
        return streams.distinctBy { "${it.serverName}|${it.url}" }
    }
}

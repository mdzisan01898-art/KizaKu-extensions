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
 * BlakiteCine (.zaku) provider for Movies, Series, Anime & Fan Dubs via blakiteapi.xyz + Rumble 1080p HLS.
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
        val data = JSONObject(raw).getJSONObject("data")
        cachedData = data
        cachedAtMs = now
        return data
    }

    override suspend fun getHomeShelves(page: Int): List<ZakuHomeShelf> {
        if (page > 1) return emptyList()
        val data = getData()
        return listOf("movies" to "Dubbed Movies", "series" to "Anime & Series", "dramas" to "Fan Dub Dramas").mapNotNull { (key, title) ->
            val obj = data.optJSONObject(key) ?: return@mapNotNull null
            val items = obj.keys().asSequence().take(24).mapNotNull { id ->
                val item = obj.optJSONObject(id) ?: return@mapNotNull null
                val poster = item.optJSONObject("IMAGES")?.optString("poster")?.takeIf { it.startsWith("http") }
                ZakuMediaCard(
                    id = "$key:$id",
                    title = item.optString("title"),
                    url = "blakite://$key/$id",
                    posterUrl = poster,
                    type = if (key == "movies") ZakuMediaType.MOVIE else ZakuMediaType.SERIES,
                    qualityBadge = item.optString("language").takeIf { it.isNotBlank() }
                )
            }.toList()
            if (items.isEmpty()) null else ZakuHomeShelf(title = title, slug = "blakite_$key", items = items)
        }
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
                val title = item.optString("title")
                if (title.lowercase().contains(q)) {
                    val poster = item.optJSONObject("IMAGES")?.optString("poster")?.takeIf { it.startsWith("http") }
                    out += ZakuMediaCard(
                        id = "$key:$id",
                        title = title,
                        url = "blakite://$key/$id",
                        posterUrl = poster,
                        type = if (key == "movies") ZakuMediaType.MOVIE else ZakuMediaType.SERIES,
                        qualityBadge = item.optString("language").takeIf { it.isNotBlank() }
                    )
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
        val raw = http.getText(
            "https://rumble.com/embedJS/u3/?request=video&ver=2&v=$rid",
            mapOf("Referer" to "https://rumble.com/embed/$rid/", "Accept" to "application/json")
        )
        val ua = JSONObject(raw).optJSONObject("ua") ?: return emptyList()
        val streams = mutableListOf<ZakuVideoStream>()
        ua.optJSONObject("hls")?.optJSONObject("auto")?.optString("url")
            ?.takeIf { it.startsWith("http") }?.let { hls ->
                streams += ZakuVideoStream(
                    url = hls,
                    serverName = "Blakite • Rumble HLS",
                    quality = "1080p",
                    isHls = true,
                    headers = mapOf("Referer" to "https://rumble.com/")
                )
            }
        return streams
    }
}

package com.kizaku.sdk

enum class ZakuMediaType {
    MOVIE,
    SERIES,
    ANIME,
    LIVE,
    MANGA,
    NOVEL
}

data class ZakuIconMedia(
    val videoUrl: String? = null,
    val imageUrl: String,
    val loopVideo: Boolean = true,
    val muteByDefault: Boolean = true,
    val preferredShape: String = "squircle",
    val maxDurationSeconds: Int = 15
)

data class ZakuDeveloperProfile(
    val id: String,
    val displayName: String,
    val handle: String,
    val role: String,
    val profileMedia: ZakuIconMedia,
    val github: String? = null
)

data class ZakuMediaCard(
    val id: String,
    val title: String,
    val url: String,
    val posterUrl: String?,
    val type: ZakuMediaType,
    val year: Int? = null,
    val qualityBadge: String? = null,
    val latestEpisode: String? = null
) {
    /** Optional HTTP headers for cover loading, kept outside primary ctor for binary ABI safety. */
    var posterHeaders: Map<String, String> = emptyMap()

    fun withPosterHeaders(headers: Map<String, String>): ZakuMediaCard = apply {
        posterHeaders = headers
    }
}

data class ZakuHomeShelf(
    val title: String,
    val slug: String,
    val items: List<ZakuMediaCard>,
    val hasNextPage: Boolean = false
)

data class ZakuEpisode(
    val id: String,
    val number: Double,
    val season: Int = 1,
    val title: String,
    val url: String,
    val thumbnailUrl: String? = null
)

data class ZakuMediaDetails(
    val id: String,
    val title: String,
    val url: String,
    val type: ZakuMediaType,
    val posterUrl: String?,
    val backdropUrl: String? = null,
    val synopsis: String = "",
    val year: Int? = null,
    val genres: List<String> = emptyList(),
    val status: String? = null,
    val episodes: List<ZakuEpisode> = emptyList(),
    val directPlayUrl: String? = null
)

data class ZakuSubtitleTrack(
    val language: String,
    val label: String,
    val url: String,
    val format: String = "vtt"
)

data class ZakuVideoStream(
    val url: String,
    val serverName: String,
    val quality: String = "Auto",
    val isHls: Boolean = url.contains(".m3u8", ignoreCase = true),
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<ZakuSubtitleTrack> = emptyList()
)

data class ZakuChapter(
    val id: String,
    val number: Double,
    val name: String,
    val url: String,
    val dateUploadMs: Long = 0L
)

data class ZakuMangaPage(
    val index: Int,
    val imageUrl: String,
    val headers: Map<String, String> = emptyMap()
)

data class ZakuNovelContent(
    val chapterTitle: String,
    val paragraphs: List<String>,
    val nextChapterUrl: String? = null,
    val prevChapterUrl: String? = null
)

data class ZakuPluginManifest(
    val id: String,
    val internalName: String,
    val name: String,
    val description: String,
    val version: String,
    val versionCode: Int,
    val apiVersion: Int = 1,
    val baseUrl: String,
    val language: String = "en",
    val categories: List<String>,
    val entryClass: String,
    val developerId: String,
    val iconMedia: ZakuIconMedia
)

package com.applemusic.covermatcher.domain

import kotlinx.serialization.Serializable

/**
 * Apple Music 国家/地区曲库分区。
 */
enum class AppleStorefront(val code: String, val displayName: String) {
    CN("CN", "中国大陆 (CN)"),
    HK("HK", "中国香港 (HK)"),
    TW("TW", "中国台湾 (TW)"),
    JP("JP", "日本 (JP)"),
    US("US", "美国 (US)"),
    GB("GB", "英国 (GB)"),
    ;

    companion object {
        fun fromCode(code: String): AppleStorefront =
            entries.firstOrNull { it.code.equals(code.trim(), ignoreCase = true) } ?: CN
    }
}

/**
 * Apple Music 封面下载质量档位。
 */
enum class ArtworkQuality(
    val dimensionPx: Int,
    val urlToken: String,
    val displayName: String,
) {
    STANDARD_600(600, "600x600bb.jpg", "轻量快速 (600×600)"),
    HD_1200(1200, "1200x1200bb.jpg", "高清标准 (1200×1200)"),
    ULTRA_3000(3000, "3000x3000bb.jpg", "超清原画 (最高 3000×3000)"),
    ;

    companion object {
        fun fromConfigValue(value: String): ArtworkQuality = when (value.trim()) {
            "3000" -> ULTRA_3000
            "600" -> STANDARD_600
            else -> HD_1200
        }
    }
}

/**
 * 匹配可信度等级。
 */
enum class MatchConfidence(val label: String) {
    HIGH("高可信度"),
    MEDIUM("待人工确认"),
    LOW("低可信度"),
    UNMATCHED("未匹配"),
}

/**
 * Apple Music 搜索返回的专辑/单曲封面候选项。
 */
@Serializable
data class MatchCandidate(
    val appleAlbumId: String,
    val appleTrackId: String? = null,
    val appleArtistId: String? = null,
    val albumName: String,
    val trackName: String? = null,
    val artistName: String,
    val artists: List<String> = emptyList(),
    val releaseYear: Int? = null,
    val releaseDate: String? = null,
    val durationMs: Long? = null,
    val trackCount: Int? = null,
    val genre: String? = null,
    val explicitness: String? = null,
    val storefront: String = "CN",
    val rawArtworkUrl: String,
    val estimatedMaxDimension: Int = 3000,
    val queryStrategy: String = "album",
    val sourceApi: String = "Apple Music",
    val mergedStorefronts: List<String> = emptyList(),
    val alternateAlbumNames: List<String> = emptyList(),
    val alternateArtistNames: List<String> = emptyList(),
    val trackTitles: List<String> = emptyList(),
) {
    val previewThumbnailUrl: String
        get() = resolveArtworkUrl(rawArtworkUrl, 300)

    val previewLargeUrl: String
        get() = resolveArtworkUrl(rawArtworkUrl, 1200)

    fun artworkUrlForQuality(quality: ArtworkQuality): String =
        resolveArtworkUrl(rawArtworkUrl, quality.dimensionPx)

    val resolutionLabel: String
        get() = "${estimatedMaxDimension}×${estimatedMaxDimension}"

    companion object {
        private val SIZE_TOKEN_REGEX = Regex("""/(\d+x\d+|\{w\}x\{h\})([a-zA-Z0-9_-]*)\.(jpg|jpeg|png|webp)$""", RegexOption.IGNORE_CASE)

        fun resolveArtworkUrl(templateOrThumbUrl: String, targetDimension: Int): String {
            val safeDim = targetDimension.coerceIn(100, 3000)
            val trimmed = templateOrThumbUrl.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.contains("{w}") && trimmed.contains("{h}")) {
                return trimmed
                    .replace("{w}", safeDim.toString())
                    .replace("{h}", safeDim.toString())
            }
            return if (SIZE_TOKEN_REGEX.containsMatchIn(trimmed)) {
                SIZE_TOKEN_REGEX.replace(trimmed) { match ->
                    val ext = match.groupValues[3].lowercase().let { if (it == "webp") "jpg" else it }
                    "/${safeDim}x${safeDim}bb.$ext"
                }
            } else {
                trimmed
            }
        }
    }
}

/**
 * 候选匹配多维度评分详情（总分 0.0 ~ 100.0）。
 */
@Serializable
data class MatchingScore(
    val totalScore: Double,
    val albumScore: Double?,
    val artistScore: Double,
    val trackScore: Double?,
    val versionScore: Double,
    val confidence: MatchConfidence,
    val hasArtistConflict: Boolean = false,
    val hasAlbumConflict: Boolean = false,
    val hasVersionConflict: Boolean = false,
    val explanation: String = "",
    val rawAlbumScore: Double? = null,
    val trackListScore: Double? = null,
    val yearScore: Double? = null,
    val penalties: List<String> = emptyList(),
    val mergedStorefronts: List<String> = emptyList(),
)

/**
 * 带评分的候选封面结果。
 */
@Serializable
data class ScoredCandidate(
    val candidate: MatchCandidate,
    val score: MatchingScore,
)

/**
 * 单首歌曲的匹配决策结果。
 */
data class TrackMatchDecision(
    val track: LocalTrack,
    val confidence: MatchConfidence,
    val bestCandidate: ScoredCandidate?,
    val candidates: List<ScoredCandidate>,
    val errorMessage: String? = null,
)

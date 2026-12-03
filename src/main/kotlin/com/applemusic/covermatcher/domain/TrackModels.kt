package com.applemusic.covermatcher.domain

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/**
 * 本地曲目领域实体（不可变快照，绝不用于反向修改音频文件）。
 */
data class LocalTrack(
    val spwTrackId: String,
    val title: String,
    val artist: String,
    val artists: List<String> = TextNormalizer.splitArtists(artist),
    val album: String,
    val albumArtist: String = "",
    val albumArtists: List<String> = TextNormalizer.splitArtists(albumArtist),
    val path: String,
    val durationMs: Long = 0L,
    val year: Int = 0,
    val trackNumber: Int = 0,
    val genre: String = "",
    val isFavorite: Boolean = false,
    val readable: Boolean = true,
) {
    val primaryArtist: String
        get() = albumArtists.firstOrNull()
            ?: artists.firstOrNull()
            ?: albumArtist.takeIf(String::isNotBlank)
            ?: artist

    val identity: TrackIdentity by lazy {
        TrackIdentity.fromTrack(this)
    }

    val normalizedPath: String
        get() = normalizePath(path)

    companion object {
        fun normalizePath(rawPath: String): String =
            rawPath.trim().replace('/', '\\').lowercase()
    }
}

/**
 * 不依赖单一文件路径的复合稳定身份标识。
 *
 * 当用户移动音乐文件夹或更换盘符导致文件路径变化时，fingerprintKey 保持不变，
 * 插件可通过该指纹自动恢复单曲与专辑的独立封面映射。
 */
data class TrackIdentity(
    val fingerprintKey: String,
    val albumKey: String?,
    val spwTrackId: String,
    val normalizedPath: String,
) {
    companion object {
        fun fromTrack(track: LocalTrack): TrackIdentity {
            val normTitle = TextNormalizer.compact(track.title)
            val normArtist = TextNormalizer.compact(track.primaryArtist)
            val normAlbum = TextNormalizer.compact(track.album)
            // 按 2 秒粒度分桶时长，容忍不同解码器毫秒级舍入误差
            val durationBucket = if (track.durationMs > 0) (track.durationMs / 2000L).toString() else "0"

            val rawFingerprint = buildString {
                append("t=").append(normTitle)
                append("|a=").append(normArtist)
                append("|b=").append(normAlbum)
                append("|d=").append(durationBucket)
                if (normTitle.isBlank() && normArtist.isBlank()) {
                    // 极端无标签文件才使用文件名兜底
                    val fileName = runCatching { Path.of(track.path).fileName?.toString().orEmpty() }.getOrDefault("")
                    append("|f=").append(fileName.lowercase())
                }
            }
            val fingerprint = "trk_" + sha256Hex(rawFingerprint).take(24)
            val computedAlbumKey = computeAlbumKey(track.album, track.albumArtist.ifBlank { track.primaryArtist })
            return TrackIdentity(
                fingerprintKey = fingerprint,
                albumKey = computedAlbumKey,
                spwTrackId = track.spwTrackId.trim(),
                normalizedPath = track.normalizedPath,
            )
        }

        fun computeAlbumKey(album: String, artistForAlbum: String): String? {
            val normAlbum = TextNormalizer.compact(TextNormalizer.stripEditionNoiseForAlbumKey(album))
            if (normAlbum.isBlank()) return null
            val normArtist = TextNormalizer.compact(TextNormalizer.splitArtists(artistForAlbum).firstOrNull().orEmpty())
            val seed = "alb=$normAlbum|art=$normArtist"
            return "alb_" + sha256Hex(seed).take(24)
        }

        fun sha256Hex(text: String): String =
            HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8)),
            )

        fun fileSha256Hex(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return HexFormat.of().formatHex(digest.digest())
        }
    }
}

/**
 * 封面映射层级枚举：单曲独立覆盖优先级高于专辑默认封面。
 */
enum class CoverScope(val label: String) {
    TRACK_OVERRIDE("单曲独立封面"),
    ALBUM_DEFAULT("专辑默认封面"),
}

/**
 * 物理独立封面图像资产信息。
 */
data class CoverAsset(
    val assetId: String,
    val sha256: String,
    val relativePath: String,
    val thumbnailRelativePath: String?,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val byteSize: Long,
    val sourceUrl: String,
    val appleAlbumId: String?,
    val appleTrackId: String?,
    val albumName: String,
    val artistName: String,
    val releaseYear: Int?,
    val createdAtEpochMs: Long,
)

/**
 * 已生效的封面映射记录（专辑级或单曲级）。
 */
data class ActiveCoverMapping(
    val scope: CoverScope,
    val targetKey: String,
    val titleOrAlbum: String,
    val artistName: String,
    val albumName: String,
    val asset: CoverAsset,
    val absoluteCoverPath: Path,
    val absoluteThumbnailPath: Path?,
    val matchScore: Double,
    val isManualConfirmation: Boolean,
    val updatedAtEpochMs: Long,
    val spwTrackId: String? = null,
    val normalizedPath: String? = null,
)

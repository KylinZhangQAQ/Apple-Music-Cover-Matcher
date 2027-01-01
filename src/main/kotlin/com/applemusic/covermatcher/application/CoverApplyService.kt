package com.applemusic.covermatcher.application

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.ArtworkQuality
import com.applemusic.covermatcher.domain.CoverAsset
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.MatchCandidate
import com.applemusic.covermatcher.domain.TrackIdentity
import com.applemusic.covermatcher.provider.ArtworkDownloader
import com.applemusic.covermatcher.provider.ImageProcessor
import com.applemusic.covermatcher.storage.CoverFileStore
import com.applemusic.covermatcher.storage.CoverMappingRepository
import java.nio.file.Path

/**
 * 独立封面正式提交、替换、恢复与删除编排服务。
 *
 * 严格遵守：所有操作仅读写插件自有目录与 SQLite 索引库，绝不触碰原始音乐文件。
 */
class CoverApplyService(
    private val downloader: ArtworkDownloader,
    private val fileStore: CoverFileStore,
    private val repository: CoverMappingRepository,
    private val logger: PluginLogger? = null,
    private val onMappingMutatedWithTracks: ((reason: String, affectedTrackIds: Set<String>) -> Unit)? = null,
    private val onMappingMutated: () -> Unit = {},
) {

    private fun notifyMutated(reason: String, affectedTrackIds: Set<String>) {
        onMappingMutated()
        onMappingMutatedWithTracks?.invoke(reason, affectedTrackIds)
    }

    /**
     * 下载并应用候选封面到指定作用域（专辑级默认封面 或 单曲级独立覆盖）。
     */
    suspend fun applyCandidate(
        targetTracks: List<LocalTrack>,
        candidate: MatchCandidate,
        scope: CoverScope,
        matchScore: Double,
        isManual: Boolean,
        quality: ArtworkQuality,
    ): CoverAsset {
        require(targetTracks.isNotEmpty()) { "至少需要指定一首目标歌曲" }
        val downloaded = downloader.downloadCandidateArtwork(candidate, quality)
        val validated = downloaded.validated

        // 检查是否已有相同 SHA-256 资产可复用物理图片
        val existingAsset = repository.findExistingAssetBySha256(validated.sha256)
        val primaryTrack = targetTracks.first()
        val computedAlbumKey = primaryTrack.identity.albumKey

        val effectiveScope = if (scope == CoverScope.ALBUM_DEFAULT && computedAlbumKey != null) {
            CoverScope.ALBUM_DEFAULT
        } else {
            CoverScope.TRACK_OVERRIDE
        }

        val savedAsset = when (effectiveScope) {
            CoverScope.ALBUM_DEFAULT -> {
                val albumKey = checkNotNull(computedAlbumKey)
                val stored = fileStore.storeValidatedImage(
                    scope = CoverScope.ALBUM_DEFAULT,
                    ownerKey = albumKey,
                    validated = validated,
                    existingRelativePath = existingAsset?.relativePath,
                )
                repository.saveAlbumMapping(
                    albumKey = albumKey,
                    albumName = primaryTrack.album.ifBlank { candidate.albumName },
                    albumArtist = primaryTrack.albumArtist.ifBlank { primaryTrack.primaryArtist.ifBlank { candidate.artistName } },
                    relatedTracks = targetTracks,
                    storedFiles = stored,
                    sha256 = validated.sha256,
                    mimeType = validated.mimeType,
                    width = validated.width,
                    height = validated.height,
                    byteSize = validated.bytes.size.toLong(),
                    sourceUrl = downloaded.resolvedUrl,
                    appleAlbumId = candidate.appleAlbumId,
                    appleTrackId = candidate.appleTrackId,
                    releaseYear = candidate.releaseYear,
                    matchScore = matchScore,
                    isManual = isManual,
                )
            }
            CoverScope.TRACK_OVERRIDE -> {
                var lastSaved: CoverAsset? = null
                for (track in targetTracks) {
                    val stored = fileStore.storeValidatedImage(
                        scope = CoverScope.TRACK_OVERRIDE,
                        ownerKey = track.identity.fingerprintKey,
                        validated = validated,
                        existingRelativePath = existingAsset?.relativePath ?: lastSaved?.relativePath,
                    )
                    lastSaved = repository.saveTrackOverrideMapping(
                        track = track,
                        storedFiles = stored,
                        sha256 = validated.sha256,
                        mimeType = validated.mimeType,
                        width = validated.width,
                        height = validated.height,
                        byteSize = validated.bytes.size.toLong(),
                        sourceUrl = downloaded.resolvedUrl,
                        appleAlbumId = candidate.appleAlbumId,
                        appleTrackId = candidate.appleTrackId,
                        candidateAlbumName = candidate.albumName,
                        candidateArtistName = candidate.artistName,
                        releaseYear = candidate.releaseYear,
                        matchScore = matchScore,
                        isManual = isManual,
                    )
                }
                checkNotNull(lastSaved)
            }
        }

        logger?.info(
            "CoverApplyService",
            "成功应用独立封面 (${effectiveScope.label}): ${candidate.albumName} - ${candidate.artistName} " +
                "[${validated.width}x${validated.height}, sha256=${validated.sha256.take(12)}]",
        )
        val affectedIds = repository.resolveAffectedTrackIds(
            albumKeys = if (effectiveScope == CoverScope.ALBUM_DEFAULT) listOfNotNull(computedAlbumKey) else emptyList(),
            trackFingerprints = targetTracks.map { it.identity.fingerprintKey },
            explicitTrackIds = targetTracks.map { it.spwTrackId },
        )
        notifyMutated("apply-candidate", affectedIds)
        return savedAsset
    }

    /**
     * 使用本地图片文件替换专辑或单曲独立封面。
     */
    fun applyLocalImageFile(
        targetTrack: LocalTrack,
        localImageFile: Path,
        scope: CoverScope,
    ): CoverAsset {
        val validated = ImageProcessor.validateAndProcess(localImageFile)
        val existingAsset = repository.findExistingAssetBySha256(validated.sha256)
        val albumKey = targetTrack.identity.albumKey
        val effectiveScope = if (scope == CoverScope.ALBUM_DEFAULT && albumKey != null) {
            CoverScope.ALBUM_DEFAULT
        } else {
            CoverScope.TRACK_OVERRIDE
        }

        val asset = when (effectiveScope) {
            CoverScope.ALBUM_DEFAULT -> {
                val nonNullKey = checkNotNull(albumKey)
                val stored = fileStore.storeValidatedImage(
                    scope = CoverScope.ALBUM_DEFAULT,
                    ownerKey = nonNullKey,
                    validated = validated,
                    existingRelativePath = existingAsset?.relativePath,
                )
                repository.saveAlbumMapping(
                    albumKey = nonNullKey,
                    albumName = targetTrack.album,
                    albumArtist = targetTrack.albumArtist.ifBlank { targetTrack.primaryArtist },
                    relatedTracks = listOf(targetTrack),
                    storedFiles = stored,
                    sha256 = validated.sha256,
                    mimeType = validated.mimeType,
                    width = validated.width,
                    height = validated.height,
                    byteSize = validated.bytes.size.toLong(),
                    sourceUrl = "local://${localImageFile.fileName}",
                    appleAlbumId = null,
                    appleTrackId = null,
                    releaseYear = targetTrack.year.takeIf { it > 0 },
                    matchScore = 100.0,
                    isManual = true,
                )
            }
            CoverScope.TRACK_OVERRIDE -> {
                val stored = fileStore.storeValidatedImage(
                    scope = CoverScope.TRACK_OVERRIDE,
                    ownerKey = targetTrack.identity.fingerprintKey,
                    validated = validated,
                    existingRelativePath = existingAsset?.relativePath,
                )
                repository.saveTrackOverrideMapping(
                    track = targetTrack,
                    storedFiles = stored,
                    sha256 = validated.sha256,
                    mimeType = validated.mimeType,
                    width = validated.width,
                    height = validated.height,
                    byteSize = validated.bytes.size.toLong(),
                    sourceUrl = "local://${localImageFile.fileName}",
                    appleAlbumId = null,
                    appleTrackId = null,
                    candidateAlbumName = targetTrack.album,
                    candidateArtistName = targetTrack.primaryArtist,
                    releaseYear = targetTrack.year.takeIf { it > 0 },
                    matchScore = 100.0,
                    isManual = true,
                )
            }
        }
        val affectedIds = repository.resolveAffectedTrackIds(
            albumKeys = if (effectiveScope == CoverScope.ALBUM_DEFAULT) listOfNotNull(albumKey) else emptyList(),
            trackFingerprints = listOf(targetTrack.identity.fingerprintKey),
            explicitTrackIds = listOf(targetTrack.spwTrackId),
        )
        notifyMutated("apply-local-image", affectedIds)
        return asset
    }

    /**
     * 清除单曲级独立覆盖，恢复显示所属专辑默认封面（若无专辑默认封面则回退 SPW 原始封面）。
     * 该操作不记录用户排除状态（用于“恢复专辑默认封面”）。
     */
    fun restoreTrackToAlbumDefault(fingerprintKey: String): Boolean {
        val affectedIds = repository.resolveAffectedTrackIds(trackFingerprints = listOf(fingerprintKey))
        val removed = repository.removeTrackOverride(fingerprintKey, recordExclusion = false)
        if (removed) {
            logger?.info("CoverApplyService", "已移除单曲覆盖 ($fingerprintKey)，恢复默认封面层级")
            notifyMutated("restore-track-default", affectedIds)
        }
        return removed
    }

    /**
     * 用户主动删除单曲封面关联：清除单曲覆盖并持久化记录用户排除状态，
     * 恢复原始专辑封面，且重启插件/播放器后不再自动恢复覆盖。
     */
    fun deleteTrackCoverMapping(fingerprintKey: String, fallbackTrack: LocalTrack? = null): Boolean {
        val affectedIds = repository.resolveAffectedTrackIds(
            trackFingerprints = listOf(fingerprintKey),
            explicitTrackIds = listOfNotNull(fallbackTrack?.spwTrackId),
        )
        val removed = repository.removeTrackOverride(
            fingerprintKey = fingerprintKey,
            recordExclusion = true,
            fallbackTrack = fallbackTrack,
        )
        if (removed) {
            logger?.info("CoverApplyService", "已删除单曲封面关联并持久化排除状态 ($fingerprintKey)")
            notifyMutated("delete-track-cover", affectedIds)
        }
        return removed
    }

    /**
     * 删除某张专辑的独立默认封面映射，并将该专辑下已知曲目持久化标记为用户主动排除，
     * 恢复 SPW 原始封面，重启后不再自动恢复覆盖。
     */
    fun removeAlbumDefaultCover(albumKey: String, relatedTracks: List<LocalTrack> = emptyList()): Boolean {
        val affectedIds = repository.resolveAffectedTrackIds(
            albumKeys = listOf(albumKey),
            trackFingerprints = relatedTracks.map { it.identity.fingerprintKey },
            explicitTrackIds = relatedTracks.map { it.spwTrackId },
        )
        val removed = repository.removeAlbumMapping(
            albumKey = albumKey,
            recordExclusion = true,
            relatedTracks = relatedTracks,
        )
        if (removed) {
            logger?.info("CoverApplyService", "已删除专辑默认封面映射并持久化排除状态 ($albumKey)，恢复宿主原始封面")
            notifyMutated("delete-album-cover", affectedIds)
        }
        return removed
    }

    /**
     * 恢复指定歌曲至宿主原始封面并持久化记录用户主动排除状态。
     */
    fun removeEffectiveCoverForTrack(track: LocalTrack, includeAlbumDefault: Boolean = false): Int {
        val fp = listOf(track.identity.fingerprintKey)
        val ak = if (includeAlbumDefault) listOfNotNull(track.identity.albumKey) else emptyList()
        val affectedIds = repository.resolveAffectedTrackIds(
            albumKeys = ak,
            trackFingerprints = fp,
            explicitTrackIds = listOf(track.spwTrackId),
        )
        val count = repository.batchRemoveMappings(
            trackFingerprintKeys = fp,
            albumKeys = ak,
            recordExclusion = true,
            libraryTracks = listOf(track),
        )
        if (count > 0 || repository.isTrackExcluded(track)) {
            notifyMutated("restore-original-cover", affectedIds)
        }
        return count
    }

    /**
     * 校验歌曲文件前后 SHA-256 是否完全一致的辅助安全断言工具。
     */
    fun computeAudioFileSha256(audioPath: Path): String =
        TrackIdentity.fileSha256Hex(audioPath)
}

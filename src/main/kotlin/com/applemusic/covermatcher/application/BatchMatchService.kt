package com.applemusic.covermatcher.application

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.ActiveCoverMapping
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.storage.CoverMappingRepository
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/**
 * 批量封面应用、批量恢复默认封面、批量删除独立封面与影响范围预估服务。
 *
 * 在真正执行任何批量写入前，提供精确的预计修改歌曲数与专辑数预览。
 */
class BatchMatchService(
    private val applyService: CoverApplyService,
    private val autoMatchService: AutoMatchService,
    private val repository: CoverMappingRepository,
    private val settingsProvider: () -> PluginSettings,
    private val logger: PluginLogger? = null,
    private val onMappingsMutatedWithTracks: ((reason: String, affectedTrackIds: Set<String>) -> Unit)? = null,
    private val onMappingsMutated: () -> Unit = {},
) {

    private fun notifyBatchMutated(reason: String, affectedTrackIds: Set<String>) {
        onMappingsMutated()
        onMappingsMutatedWithTracks?.invoke(reason, affectedTrackIds)
    }
    data class BatchImpactSummary(
        val selectedItemCount: Int,
        val affectedTrackCount: Int,
        val affectedAlbumCount: Int,
    )

    data class BatchExecutionReport(
        val succeededTracks: Int,
        val succeededAlbums: Int,
        val failedCount: Int,
        val errors: List<String>,
    )

    /**
     * 计算当前已勾选自动匹配项在批量应用前的影响范围（预计修改歌曲数与专辑数）。
     */
    fun previewApplyImpact(rows: List<AutoMatchService.MatchRowItem>): BatchImpactSummary {
        val selected = rows.filter { it.selectedForBatch && it.bestCandidate != null }
        val albumKeys = selected.mapNotNull { it.track.identity.albumKey }.toSet()
        val standaloneTracks = selected.count { it.track.identity.albumKey == null }
        return BatchImpactSummary(
            selectedItemCount = selected.size,
            affectedTrackCount = selected.size,
            affectedAlbumCount = albumKeys.size + standaloneTracks,
        )
    }

    /**
     * 计算在封面库管理页批量删除/恢复选定映射的影响范围。
     */
    fun previewDeleteImpact(
        selectedMappings: List<ActiveCoverMapping>,
        allLibraryTracks: List<LocalTrack>,
    ): BatchImpactSummary {
        val selectedAlbumKeys = selectedMappings
            .filter { it.scope == CoverScope.ALBUM_DEFAULT }
            .map { it.targetKey }
            .toSet()
        val selectedTrackFingerprints = selectedMappings
            .filter { it.scope == CoverScope.TRACK_OVERRIDE }
            .map { it.targetKey }
            .toSet()

        val affectedTracksByAlbum = if (selectedAlbumKeys.isEmpty()) {
            0
        } else {
            allLibraryTracks.count { it.identity.albumKey in selectedAlbumKeys }
                .coerceAtLeast(selectedAlbumKeys.size)
        }
        return BatchImpactSummary(
            selectedItemCount = selectedMappings.size,
            affectedTrackCount = affectedTracksByAlbum + selectedTrackFingerprints.size,
            affectedAlbumCount = selectedAlbumKeys.size,
        )
    }

    /**
     * 批量下载并建立已勾选匹配结果的独立封面映射（相同专辑自动合并只下载一次）。
     */
    suspend fun executeBatchApply(rows: List<AutoMatchService.MatchRowItem>): BatchExecutionReport {
        val selected = rows.filter { it.selectedForBatch && it.bestCandidate != null }
        if (selected.isEmpty()) return BatchExecutionReport(0, 0, 0, emptyList())

        val settings = settingsProvider()
        val appliedFingerprints = LinkedHashSet<String>()
        val appliedAlbumKeys = LinkedHashSet<String>()
        val appliedTrackIds = LinkedHashSet<String>()
        var succeededAlbums = 0
        var failed = 0
        val errors = mutableListOf<String>()

        // 按专辑键或独立单曲分组以复用同专辑下载
        val grouped = LinkedHashMap<String, MutableList<AutoMatchService.MatchRowItem>>()
        for (row in selected) {
            val groupKey = row.track.identity.albumKey ?: "single:${row.track.identity.fingerprintKey}"
            grouped.computeIfAbsent(groupKey) { mutableListOf() }.add(row)
        }

        for ((groupKey, groupRows) in grouped) {
            coroutineContext.ensureActive()
            val winner = groupRows.first().bestCandidate ?: continue
            val tracks = groupRows.map { it.track }
            val targetScope = if (groupKey.startsWith("alb_")) CoverScope.ALBUM_DEFAULT else CoverScope.TRACK_OVERRIDE
            try {
                applyService.applyCandidate(
                    targetTracks = tracks,
                    candidate = winner.candidate,
                    scope = targetScope,
                    matchScore = winner.score.totalScore,
                    isManual = true,
                    quality = settings.preferredQuality,
                )
                tracks.forEach {
                    appliedFingerprints += it.identity.fingerprintKey
                    if (it.spwTrackId.isNotBlank()) appliedTrackIds += it.spwTrackId
                }
                if (targetScope == CoverScope.ALBUM_DEFAULT) {
                    succeededAlbums++
                    appliedAlbumKeys += groupKey
                }
            } catch (error: Throwable) {
                coroutineContext.ensureActive()
                failed += tracks.size
                val msg = "${winner.candidate.albumName}: ${error.message ?: "下载失败"}"
                errors += msg
                logger?.warn("BatchMatchService", "批量应用单项失败: $msg", error)
            }
        }

        autoMatchService.markItemsApplied(appliedFingerprints)
        if (appliedFingerprints.isNotEmpty()) {
            val affectedIds = repository.resolveAffectedTrackIds(
                albumKeys = appliedAlbumKeys,
                trackFingerprints = appliedFingerprints,
                explicitTrackIds = appliedTrackIds,
            )
            notifyBatchMutated("batch-apply", affectedIds)
        }
        return BatchExecutionReport(
            succeededTracks = appliedFingerprints.size,
            succeededAlbums = succeededAlbums,
            failedCount = failed,
            errors = errors,
        )
    }

    /**
     * 批量恢复单曲覆盖至所属专辑默认封面。
     */
    fun batchRestoreTracksToAlbumDefault(trackFingerprints: Collection<String>): Int {
        val affectedIds = repository.resolveAffectedTrackIds(trackFingerprints = trackFingerprints)
        val removed = repository.batchRemoveMappings(
            trackFingerprintKeys = trackFingerprints,
            albumKeys = emptyList(),
            recordExclusion = false,
        )
        if (removed > 0) notifyBatchMutated("batch-restore-default", affectedIds)
        return removed
    }

    /**
     * 批量删除选定的专辑默认封面与单曲独立封面映射（恢复 SPW 原始封面并持久化排除状态）。
     */
    fun batchDeleteMappings(
        selectedMappings: List<ActiveCoverMapping>,
        libraryTracks: List<LocalTrack> = emptyList(),
    ): Int {
        val trackKeys = selectedMappings
            .filter { it.scope == CoverScope.TRACK_OVERRIDE }
            .map { it.targetKey }
        val albumKeys = selectedMappings
            .filter { it.scope == CoverScope.ALBUM_DEFAULT }
            .map { it.targetKey }
        val affectedIds = repository.resolveAffectedTrackIds(
            albumKeys = albumKeys,
            trackFingerprints = trackKeys,
            explicitTrackIds = libraryTracks
                .filter { it.identity.fingerprintKey in trackKeys || it.identity.albumKey in albumKeys }
                .map { it.spwTrackId },
        )
        val removed = repository.batchRemoveMappings(
            trackFingerprintKeys = trackKeys,
            albumKeys = albumKeys,
            recordExclusion = true,
            libraryTracks = libraryTracks,
        )
        if (removed > 0) notifyBatchMutated("batch-delete", affectedIds)
        return removed
    }

    /**
     * 对选定的曲目列表重新触发自动匹配（用户主动触发，允许重新匹配已排除歌曲）。
     */
    fun batchRematchTracks(tracks: List<LocalTrack>) {
        if (tracks.isEmpty()) return
        autoMatchService.start(tracks, skipExistingCovers = false, includeUserExcluded = true)
    }
}

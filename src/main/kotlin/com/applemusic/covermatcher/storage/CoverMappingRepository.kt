package com.applemusic.covermatcher.storage

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.ActiveCoverMapping
import com.applemusic.covermatcher.domain.CoverAsset
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.MatchConfidence
import com.applemusic.covermatcher.domain.ScoredCandidate
import com.applemusic.covermatcher.integration.SpwCoverDisplayAdapter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 封面映射仓储。
 *
 * 维护 SQLite 持久化与内存高速索引双层视图，严格实现：
 * 单曲独立封面 (TRACK_OVERRIDE) > 专辑默认封面 (ALBUM_DEFAULT) > SPW 原始封面。
 */
class CoverMappingRepository(
    private val database: CoverDatabase,
    private val fileStore: CoverFileStore,
    private val logger: PluginLogger? = null,
) : SpwCoverDisplayAdapter.CoverPathResolver {

    data class RepositorySnapshot(
        val albumMappings: List<ActiveCoverMapping> = emptyList(),
        val trackMappings: List<ActiveCoverMapping> = emptyList(),
        val trackStatuses: Map<String, CoverDatabase.TrackStatusRow> = emptyMap(),
        val recentHistory: List<CoverDatabase.MatchHistoryRecord> = emptyList(),
        val uniqueAssetCount: Int = 0,
    )

    private val trackOverrideByFingerprint = ConcurrentHashMap<String, ActiveCoverMapping>()
    private val trackOverrideBySpwId = ConcurrentHashMap<String, ActiveCoverMapping>()
    private val trackOverrideByPath = ConcurrentHashMap<String, ActiveCoverMapping>()

    private val albumDefaultByKey = ConcurrentHashMap<String, ActiveCoverMapping>()
    private val albumKeyBySpwId = ConcurrentHashMap<String, String>()
    private val albumKeyByPath = ConcurrentHashMap<String, String>()
    private val fingerprintByPath = ConcurrentHashMap<String, String>()
    private val fingerprintBySpwId = ConcurrentHashMap<String, String>()

    private val mutableSnapshot = MutableStateFlow(RepositorySnapshot())
    val snapshot: StateFlow<RepositorySnapshot> = mutableSnapshot.asStateFlow()

    init {
        reloadIndexFromDatabase()
    }

    /**
     * 高速无锁解析单首曲目的生效独立封面路径（供 SpwCoverDisplayAdapter 在宿主解码线程直接调用）。
     */
    override fun resolve(trackId: String?, songPath: String?): Path? {
        val cleanId = trackId?.trim()?.takeIf(String::isNotBlank)
        val pathVariants = songPath?.takeIf(String::isNotBlank)?.let(::pathVariants).orEmpty()

        // 1. 优先查询单曲级覆盖封面
        val trackOverride = (cleanId?.let { trackOverrideBySpwId[it] })
            ?: pathVariants.firstNotNullOfOrNull { trackOverrideByPath[it] }
            ?: (cleanId?.let { fingerprintBySpwId[it] }?.let { trackOverrideByFingerprint[it] })
            ?: pathVariants.firstNotNullOfOrNull { key ->
                fingerprintByPath[key]?.let { trackOverrideByFingerprint[it] }
            }

        if (trackOverride != null && Files.isRegularFile(trackOverride.absoluteCoverPath)) {
            return trackOverride.absoluteCoverPath
        }

        // 2. 次优查询所属专辑级默认封面
        val albumKey = (cleanId?.let { albumKeyBySpwId[it] })
            ?: pathVariants.firstNotNullOfOrNull { albumKeyByPath[it] }

        if (albumKey != null) {
            val albumDefault = albumDefaultByKey[albumKey]
            if (albumDefault != null && Files.isRegularFile(albumDefault.absoluteCoverPath)) {
                return albumDefault.absoluteCoverPath
            }
        }

        // 3. 均不存在或物理文件缺失时返回 null，宿主回退原始封面
        return null
    }

    /**
     * 生成同一路径的多种索引形式：
     * - 原始/小写/反斜杠形式；
     * - file:/// URI 形式；
     * - 去掉 file: 前缀/首个斜杠的形式；
     * - URL 编码解码后的形式。
     *
     * SPW 的不同封面入口可能传入 raw Windows path、file URI 或 Vri.toString()，
     * 统一在这里归一化，避免 Hook 因路径格式不同而静默未命中。
     */
    fun pathVariants(raw: String): List<String> {
        val variants = LinkedHashSet<String>()

        fun add(value: String?) {
            if (value.isNullOrBlank()) return
            val normalized = value.trim().replace('/', '\\').lowercase()
            if (normalized.isNotBlank()) variants += normalized
        }

        val trimmed = raw.trim()
        add(trimmed)

        if (trimmed.startsWith("file:", ignoreCase = true)) {
            runCatching { Path.of(URI.create(trimmed)).toString() }.getOrNull()?.let(::add)
            add(trimmed.removePrefix("file:").removePrefix("///").removePrefix("//").trimStart('/'))
        }
        if (trimmed.startsWith("/") && trimmed.length > 2 && trimmed[2] == ':') {
            add(trimmed.removePrefix("/"))
        }
        if (trimmed.contains('%')) {
            runCatching { URLDecoder.decode(trimmed, StandardCharsets.UTF_8) }.getOrNull()?.let(::add)
        }

        return variants.toList()
    }

    /**
     * 查询某首本地歌曲当前生效的封面映射记录详情（用于 UI 展示来源、尺寸、层级）。
     */
    fun resolveActiveMappingForTrack(track: LocalTrack): ActiveCoverMapping? {
        val id = track.identity
        trackOverrideByFingerprint[id.fingerprintKey]
            ?.takeIf { Files.isRegularFile(it.absoluteCoverPath) }
            ?.let { return it }

        id.albumKey?.let { key ->
            albumDefaultByKey[key]?.takeIf { Files.isRegularFile(it.absoluteCoverPath) }
        }?.let { return it }

        return null
    }

    fun hasAnyEffectiveCover(track: LocalTrack): Boolean =
        resolveActiveMappingForTrack(track) != null

    /**
     * 同步曲库快照：自动迁移被移动路径或重命名的歌曲映射，无需重新下载封面。
     */
    fun syncLibraryTracks(tracks: List<LocalTrack>) {
        if (tracks.isEmpty()) return
        database.inTransaction { conn ->
            for (track in tracks) {
                database.updateTrackLocationIfMoved(conn, track)
            }
        }
        // 同时将曲库内所有歌曲的路径 -> albumKey 写入内存索引，确保同专辑未单独写库的歌曲也能立即共享专辑默认封面！
        for (track in tracks) {
            val id = track.identity
            if (id.spwTrackId.isNotBlank()) {
                fingerprintBySpwId[id.spwTrackId] = id.fingerprintKey
                id.albumKey?.let { albumKeyBySpwId[id.spwTrackId] = it }
            }
            if (id.normalizedPath.isNotBlank()) {
                for (key in pathVariants(id.normalizedPath)) {
                    fingerprintByPath[key] = id.fingerprintKey
                    id.albumKey?.let { albumKeyByPath[key] = it }
                }
            }
        }
        reloadIndexFromDatabase()
    }

    /**
     * 事务保存专辑级默认封面映射。
     */
    fun saveAlbumMapping(
        albumKey: String,
        albumName: String,
        albumArtist: String,
        relatedTracks: List<LocalTrack>,
        storedFiles: CoverFileStore.StoredFiles,
        sha256: String,
        mimeType: String,
        width: Int,
        height: Int,
        byteSize: Long,
        sourceUrl: String,
        appleAlbumId: String?,
        appleTrackId: String?,
        releaseYear: Int?,
        matchScore: Double,
        isManual: Boolean,
    ): CoverAsset {
        val now = System.currentTimeMillis()
        val orphans = mutableListOf<CoverAsset>()
        val savedAsset = database.inTransaction { conn ->
            val asset = database.upsertAsset(
                conn = conn,
                asset = CoverAsset(
                    assetId = "ast_" + UUID.randomUUID().toString().replace("-", "").take(20),
                    sha256 = sha256,
                    relativePath = storedFiles.coverRelativePath,
                    thumbnailRelativePath = storedFiles.thumbnailRelativePath,
                    mimeType = mimeType,
                    width = width,
                    height = height,
                    byteSize = byteSize,
                    sourceUrl = sourceUrl,
                    appleAlbumId = appleAlbumId,
                    appleTrackId = appleTrackId,
                    albumName = albumName,
                    artistName = albumArtist,
                    releaseYear = releaseYear,
                    createdAtEpochMs = now,
                ),
            )
            database.upsertAlbumMapping(
                conn = conn,
                albumKey = albumKey,
                albumName = albumName,
                albumArtist = albumArtist,
                assetId = asset.assetId,
                matchScore = matchScore,
                isManual = isManual,
                nowMs = now,
            )
            for (track in relatedTracks) {
                database.upsertTrackStatus(
                    conn = conn,
                    track = track,
                    status = MatchConfidence.HIGH,
                    bestScore = matchScore,
                    pendingCandidate = null,
                    nowMs = now,
                )
            }
            database.appendHistory(
                conn = conn,
                trackTitle = relatedTracks.firstOrNull()?.title ?: albumName,
                artistName = albumArtist,
                albumName = albumName,
                scope = CoverScope.ALBUM_DEFAULT,
                appleAlbumId = appleAlbumId.orEmpty(),
                coverRelPath = asset.relativePath,
                thumbRelPath = asset.thumbnailRelativePath,
                score = matchScore,
                isManual = isManual,
                nowMs = now,
            )
            orphans += database.pruneUnreferencedAssets(conn)
            asset
        }
        cleanupOrphanFiles(orphans)
        reloadIndexFromDatabase()
        return savedAsset
    }

    /**
     * 事务保存单曲级独立覆盖封面映射。
     */
    fun saveTrackOverrideMapping(
        track: LocalTrack,
        storedFiles: CoverFileStore.StoredFiles,
        sha256: String,
        mimeType: String,
        width: Int,
        height: Int,
        byteSize: Long,
        sourceUrl: String,
        appleAlbumId: String?,
        appleTrackId: String?,
        candidateAlbumName: String,
        candidateArtistName: String,
        releaseYear: Int?,
        matchScore: Double,
        isManual: Boolean,
    ): CoverAsset {
        val now = System.currentTimeMillis()
        val orphans = mutableListOf<CoverAsset>()
        val savedAsset = database.inTransaction { conn ->
            val asset = database.upsertAsset(
                conn = conn,
                asset = CoverAsset(
                    assetId = "ast_" + UUID.randomUUID().toString().replace("-", "").take(20),
                    sha256 = sha256,
                    relativePath = storedFiles.coverRelativePath,
                    thumbnailRelativePath = storedFiles.thumbnailRelativePath,
                    mimeType = mimeType,
                    width = width,
                    height = height,
                    byteSize = byteSize,
                    sourceUrl = sourceUrl,
                    appleAlbumId = appleAlbumId,
                    appleTrackId = appleTrackId,
                    albumName = candidateAlbumName.ifBlank { track.album },
                    artistName = candidateArtistName.ifBlank { track.primaryArtist },
                    releaseYear = releaseYear,
                    createdAtEpochMs = now,
                ),
            )
            database.upsertTrackMapping(
                conn = conn,
                track = track,
                assetId = asset.assetId,
                matchScore = matchScore,
                isManual = isManual,
                nowMs = now,
            )
            database.upsertTrackStatus(
                conn = conn,
                track = track,
                status = MatchConfidence.HIGH,
                bestScore = matchScore,
                pendingCandidate = null,
                nowMs = now,
            )
            database.appendHistory(
                conn = conn,
                trackTitle = track.title,
                artistName = track.primaryArtist,
                albumName = candidateAlbumName.ifBlank { track.album },
                scope = CoverScope.TRACK_OVERRIDE,
                appleAlbumId = appleAlbumId.orEmpty(),
                coverRelPath = asset.relativePath,
                thumbRelPath = asset.thumbnailRelativePath,
                score = matchScore,
                isManual = isManual,
                nowMs = now,
            )
            orphans += database.pruneUnreferencedAssets(conn)
            asset
        }
        cleanupOrphanFiles(orphans)
        reloadIndexFromDatabase()
        return savedAsset
    }

    /**
     * 记录自动匹配中的“待人工确认 (MEDIUM)”或“未匹配 (UNMATCHED/LOW)”状态，支持任务断点恢复。
     */
    fun recordTrackMatchOutcome(
        track: LocalTrack,
        confidence: MatchConfidence,
        bestScore: Double,
        pendingCandidate: ScoredCandidate?,
    ) {
        database.inTransaction { conn ->
            database.upsertTrackStatus(
                conn = conn,
                track = track,
                status = confidence,
                bestScore = bestScore,
                pendingCandidate = pendingCandidate,
            )
        }
        reloadIndexFromDatabase()
    }

    /**
     * 删除单曲独立覆盖，自动恢复该曲目的专辑默认封面（若无专辑封面则恢复 SPW 原始封面）。
     */
    fun removeTrackOverride(fingerprintKey: String): Boolean {
        val orphans = mutableListOf<CoverAsset>()
        val deleted = database.inTransaction { conn ->
            val ok = database.deleteTrackMapping(conn, fingerprintKey)
            if (ok) orphans += database.pruneUnreferencedAssets(conn)
            ok
        }
        if (deleted) {
            cleanupOrphanFiles(orphans)
            reloadIndexFromDatabase()
        }
        return deleted
    }

    /**
     * 删除专辑默认封面映射。
     */
    fun removeAlbumMapping(albumKey: String): Boolean {
        val orphans = mutableListOf<CoverAsset>()
        val deleted = database.inTransaction { conn ->
            val ok = database.deleteAlbumMapping(conn, albumKey)
            if (ok) orphans += database.pruneUnreferencedAssets(conn)
            ok
        }
        if (deleted) {
            cleanupOrphanFiles(orphans)
            reloadIndexFromDatabase()
        }
        return deleted
    }

    /**
     * 批量删除选定的单曲覆盖与专辑映射。
     */
    fun batchRemoveMappings(
        trackFingerprintKeys: Collection<String>,
        albumKeys: Collection<String>,
    ): Int {
        if (trackFingerprintKeys.isEmpty() && albumKeys.isEmpty()) return 0
        val orphans = mutableListOf<CoverAsset>()
        var count = 0
        database.inTransaction { conn ->
            for (fp in trackFingerprintKeys) {
                if (database.deleteTrackMapping(conn, fp)) count++
            }
            for (ak in albumKeys) {
                if (database.deleteAlbumMapping(conn, ak)) count++
            }
            if (count > 0) orphans += database.pruneUnreferencedAssets(conn)
        }
        if (count > 0) {
            cleanupOrphanFiles(orphans)
            reloadIndexFromDatabase()
        }
        return count
    }

    fun findExistingAssetBySha256(sha256: String): CoverAsset? =
        database.findAssetBySha256(sha256)

    fun cleanUnreferencedFilesOnDisk(): Long {
        val assets = database.loadAllAssets()
        val coverRels = assets.map { it.relativePath }.toSet()
        val thumbRels = assets.mapNotNull { it.thumbnailRelativePath }.toSet()
        return fileStore.cleanTemporaryAndOrphans(coverRels, thumbRels)
    }

    fun clearHistory() {
        database.clearHistory()
        reloadIndexFromDatabase()
    }

    @Synchronized
    fun reloadIndexFromDatabase() {
        val albums = database.loadAllAlbumMappings()
        val tracks = database.loadAllTrackMappings()
        val statuses = database.loadAllTrackStatuses()
        val assets = database.loadAllAssets()
        val history = database.loadRecentHistory(60)

        val activeAlbums = albums.map { row ->
            ActiveCoverMapping(
                scope = CoverScope.ALBUM_DEFAULT,
                targetKey = row.albumKey,
                titleOrAlbum = row.albumName,
                artistName = row.albumArtist,
                albumName = row.albumName,
                asset = row.asset,
                absoluteCoverPath = fileStore.resolveAbsolute(row.asset.relativePath),
                absoluteThumbnailPath = row.asset.thumbnailRelativePath?.let(fileStore::resolveAbsolute),
                matchScore = row.matchScore,
                isManualConfirmation = row.isManual,
                updatedAtEpochMs = row.updatedAtEpochMs,
            )
        }

        val activeTracks = tracks.map { row ->
            ActiveCoverMapping(
                scope = CoverScope.TRACK_OVERRIDE,
                targetKey = row.fingerprintKey,
                titleOrAlbum = row.title,
                artistName = row.artist,
                albumName = row.album,
                asset = row.asset,
                absoluteCoverPath = fileStore.resolveAbsolute(row.asset.relativePath),
                absoluteThumbnailPath = row.asset.thumbnailRelativePath?.let(fileStore::resolveAbsolute),
                matchScore = row.matchScore,
                isManualConfirmation = row.isManual,
                updatedAtEpochMs = row.updatedAtEpochMs,
                spwTrackId = row.spwTrackId,
                normalizedPath = row.normalizedPath,
            )
        }

        albumDefaultByKey.clear()
        activeAlbums.forEach { albumDefaultByKey[it.targetKey] = it }

        trackOverrideByFingerprint.clear()
        trackOverrideBySpwId.clear()
        trackOverrideByPath.clear()
        activeTracks.forEach { mapping ->
            trackOverrideByFingerprint[mapping.targetKey] = mapping
            mapping.spwTrackId?.takeIf(String::isNotBlank)?.let { trackOverrideBySpwId[it] = mapping }
            mapping.normalizedPath?.takeIf(String::isNotBlank)?.let { path ->
                for (key in pathVariants(path)) {
                    trackOverrideByPath[key] = mapping
                }
            }
        }

        statuses.forEach { statusRow ->
            if (statusRow.spwTrackId.isNotBlank()) {
                fingerprintBySpwId[statusRow.spwTrackId] = statusRow.fingerprintKey
                statusRow.albumKey?.let { albumKeyBySpwId[statusRow.spwTrackId] = it }
            }
            if (statusRow.normalizedPath.isNotBlank()) {
                for (key in pathVariants(statusRow.normalizedPath)) {
                    fingerprintByPath[key] = statusRow.fingerprintKey
                    statusRow.albumKey?.let { albumKeyByPath[key] = it }
                }
            }
        }

        mutableSnapshot.value = RepositorySnapshot(
            albumMappings = activeAlbums,
            trackMappings = activeTracks,
            trackStatuses = statuses.associateBy { it.fingerprintKey },
            recentHistory = history,
            uniqueAssetCount = assets.size,
        )
    }

    private fun cleanupOrphanFiles(orphans: List<CoverAsset>) {
        if (orphans.isEmpty()) return
        val remainingRels = database.loadAllAssets().map { it.relativePath }.toSet()
        for (orphan in orphans) {
            if (orphan.relativePath !in remainingRels) {
                fileStore.deletePhysicalAssetIfUnreferenced(orphan.relativePath, orphan.thumbnailRelativePath)
            }
        }
    }
}

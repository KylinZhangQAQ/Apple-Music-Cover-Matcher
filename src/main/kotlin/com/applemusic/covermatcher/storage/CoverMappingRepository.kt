package com.applemusic.covermatcher.storage

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.ActiveCoverMapping
import com.applemusic.covermatcher.domain.CoverAsset
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.MatchConfidence
import com.applemusic.covermatcher.domain.ScoredCandidate
import com.applemusic.covermatcher.domain.TrackIdentity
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
) : SpwCoverDisplayAdapter.CoverPathResolver, SpwCoverDisplayAdapter.FastThumbnailResolver {

    data class RepositorySnapshot(
        val albumMappings: List<ActiveCoverMapping> = emptyList(),
        val trackMappings: List<ActiveCoverMapping> = emptyList(),
        val trackStatuses: Map<String, CoverDatabase.TrackStatusRow> = emptyMap(),
        val excludedTracks: Map<String, CoverDatabase.ExcludedTrackRow> = emptyMap(),
        val recentHistory: List<CoverDatabase.MatchHistoryRecord> = emptyList(),
        val uniqueAssetCount: Int = 0,
    )

    private data class CachedMappingFiles(
        val coverFile: SpwCoverDisplayAdapter.ResolvedCoverFile?,
        val thumbnailFile: SpwCoverDisplayAdapter.ResolvedCoverFile?,
    )

    private val trackOverrideByFingerprint = ConcurrentHashMap<String, ActiveCoverMapping>()
    private val trackOverrideBySpwId = ConcurrentHashMap<String, ActiveCoverMapping>()
    private val trackOverrideByPath = ConcurrentHashMap<String, ActiveCoverMapping>()

    private val albumDefaultByKey = ConcurrentHashMap<String, ActiveCoverMapping>()
    private val albumKeyBySpwId = ConcurrentHashMap<String, String>()
    private val albumKeyByPath = ConcurrentHashMap<String, String>()
    private val fingerprintByPath = ConcurrentHashMap<String, String>()
    private val fingerprintBySpwId = ConcurrentHashMap<String, String>()

    // 用户主动删除/排除的曲目内存索引（与 SQLite user_excluded_tracks 保持同步）
    private val excludedByFingerprint = ConcurrentHashMap<String, CoverDatabase.ExcludedTrackRow>()
    private val excludedBySpwId = ConcurrentHashMap<String, CoverDatabase.ExcludedTrackRow>()
    private val excludedByPath = ConcurrentHashMap<String, CoverDatabase.ExcludedTrackRow>()

    // 预校验的物理文件元信息缓存（避免在 Compose UI 滚动主线程执行 Files.isRegularFile / getLastModifiedTime）
    private val verifiedFilesByMappingKey = ConcurrentHashMap<String, CachedMappingFiles>()
    private val resolvedListPathCache = ConcurrentHashMap<String, java.util.Optional<SpwCoverDisplayAdapter.ResolvedCoverFile>>()

    private val mutableSnapshot = MutableStateFlow(RepositorySnapshot())
    val snapshot: StateFlow<RepositorySnapshot> = mutableSnapshot.asStateFlow()

    init {
        reloadIndexFromDatabase()
    }

    /**
     * 判断曲目是否处于用户主动删除/排除状态。
     */
    fun isTrackExcluded(track: LocalTrack): Boolean =
        findExclusionForTrack(track) != null

    fun excludedAtForTrack(track: LocalTrack): Long? =
        findExclusionForTrack(track)?.excludedAtEpochMs

    private fun findExclusionForTrack(track: LocalTrack): CoverDatabase.ExcludedTrackRow? {
        val id = track.identity
        excludedByFingerprint[id.fingerprintKey]?.let { return it }
        if (id.spwTrackId.isNotBlank()) {
            excludedBySpwId[id.spwTrackId]?.let { return it }
        }
        if (id.normalizedPath.isNotBlank()) {
            for (variant in pathVariants(id.normalizedPath)) {
                excludedByPath[variant]?.let { return it }
            }
        }
        return null
    }

    fun isTrackExcluded(trackId: String?, songPath: String?): Boolean {
        val cleanId = trackId?.trim()?.takeIf(String::isNotBlank)
        if (cleanId != null) {
            if (excludedBySpwId.containsKey(cleanId)) return true
            fingerprintBySpwId[cleanId]?.let { fp ->
                if (excludedByFingerprint.containsKey(fp)) return true
            }
        }
        val variants = songPath?.takeIf(String::isNotBlank)?.let(::pathVariants).orEmpty()
        for (variant in variants) {
            if (excludedByPath.containsKey(variant)) return true
            fingerprintByPath[variant]?.let { fp ->
                if (excludedByFingerprint.containsKey(fp)) return true
            }
        }
        return false
    }

    /**
     * 高速无锁解析单首曲目的生效独立封面路径（供 SpwCoverDisplayAdapter 在宿主解码线程直接调用）。
     */
    override fun resolve(trackId: String?, songPath: String?): Path? {
        val cleanId = trackId?.trim()?.takeIf(String::isNotBlank)
        val pathVariants = songPath?.takeIf(String::isNotBlank)?.let(::pathVariants).orEmpty()

        // 0. 用户主动删除/排除的曲目直接返回 null，强制保持原始封面
        if (isTrackExcludedResolved(cleanId, pathVariants)) {
            return null
        }

        // 1. 优先查询单曲级覆盖封面
        val trackOverride = (cleanId?.let { trackOverrideBySpwId[it] })
            ?: pathVariants.firstNotNullOfOrNull { trackOverrideByPath[it] }
            ?: (cleanId?.let { fingerprintBySpwId[it] }?.let { trackOverrideByFingerprint[it] })
            ?: pathVariants.firstNotNullOfOrNull { key ->
                fingerprintByPath[key]?.let { trackOverrideByFingerprint[it] }
            }

        if (trackOverride != null) {
            resolveVerifiedCoverFile(trackOverride, preferThumbnail = false)?.let { return it.path }
        }

        // 2. 次优查询所属专辑级默认封面
        val albumKey = (cleanId?.let { albumKeyBySpwId[it] })
            ?: pathVariants.firstNotNullOfOrNull { albumKeyByPath[it] }

        if (albumKey != null) {
            val albumDefault = albumDefaultByKey[albumKey]
            if (albumDefault != null) {
                resolveVerifiedCoverFile(albumDefault, preferThumbnail = false)?.let { return it.path }
            }
        }

        // 3. 均不存在或物理文件缺失时返回 null，宿主回退原始封面
        return null
    }

    /**
     * 供统一封面数据访问层（CoverResolver）使用的结构化查询结果。
     */
    sealed interface SharedLookupResult {
        data class Matched(
            val file: SpwCoverDisplayAdapter.ResolvedCoverFile,
            val scope: CoverScope,
            val albumKey: String?,
        ) : SharedLookupResult

        data object UserExcluded : SharedLookupResult

        data object NotFound : SharedLookupResult
    }

    /**
     * 按歌曲唯一 ID / 路径 / 专辑唯一键 / 专辑元数据解析已匹配封面。
     *
     * 优先级严格遵守：
     * 1. 用户主动删除/排除状态（UserExcluded，直接返回，绝不触发搜索或恢复覆盖）；
     * 2. 单曲独立覆盖（TRACK_OVERRIDE）；
     * 3. 专辑默认封面（ALBUM_DEFAULT，优先使用稳定 trackId/path 关联的 albumKey；
     *    仅当按专辑元数据查询时，严格要求专辑名与艺术家同时非空，防止不同艺术家的同名专辑误匹配）；
     * 4. 未命中（NotFound）。
     */
    fun lookupSharedCover(
        trackId: String? = null,
        songPath: String? = null,
        albumKey: String? = null,
        album: String? = null,
        albumArtist: String? = null,
        artist: String? = null,
        preferThumbnail: Boolean = false,
    ): SharedLookupResult {
        val cleanId = trackId?.trim()?.takeIf(String::isNotBlank)
        val pathVariants = songPath?.takeIf(String::isNotBlank)?.let(::pathVariants).orEmpty()

        // 1. 优先检查用户主动删除/排除记录
        if (isTrackExcludedResolved(cleanId, pathVariants)) {
            return SharedLookupResult.UserExcluded
        }

        // 2. 单曲级独立覆盖
        val trackOverride = (cleanId?.let { trackOverrideBySpwId[it] })
            ?: pathVariants.firstNotNullOfOrNull { trackOverrideByPath[it] }
            ?: (cleanId?.let { fingerprintBySpwId[it] }?.let { trackOverrideByFingerprint[it] })
            ?: pathVariants.firstNotNullOfOrNull { key ->
                fingerprintByPath[key]?.let { trackOverrideByFingerprint[it] }
            }

        if (trackOverride != null) {
            resolveVerifiedCoverFile(trackOverride, preferThumbnail = preferThumbnail)?.let { file ->
                return SharedLookupResult.Matched(
                    file = file,
                    scope = CoverScope.TRACK_OVERRIDE,
                    albumKey = cleanId?.let { albumKeyBySpwId[it] }
                        ?: pathVariants.firstNotNullOfOrNull { albumKeyByPath[it] },
                )
            }
        }

        // 3. 专辑级默认封面：优先使用曲目已绑定的稳定 albumKey
        val resolvedAlbumKey = (cleanId?.let { albumKeyBySpwId[it] })
            ?: pathVariants.firstNotNullOfOrNull { albumKeyByPath[it] }
            ?: albumKey?.trim()?.takeIf(String::isNotBlank)
            ?: run {
                val cleanAlbum = album?.trim().orEmpty()
                val cleanArtist = albumArtist?.trim()?.takeIf(String::isNotBlank)
                    ?: artist?.trim().orEmpty()
                // 严格要求专辑名与艺术家均非空，避免不同艺术家的同名专辑串图
                if (cleanAlbum.isNotBlank() && cleanArtist.isNotBlank()) {
                    TrackIdentity.computeAlbumKey(cleanAlbum, cleanArtist)
                } else {
                    null
                }
            }

        if (resolvedAlbumKey != null) {
            val albumDefault = albumDefaultByKey[resolvedAlbumKey]
            if (albumDefault != null) {
                resolveVerifiedCoverFile(albumDefault, preferThumbnail = preferThumbnail)?.let { file ->
                    return SharedLookupResult.Matched(
                        file = file,
                        scope = CoverScope.ALBUM_DEFAULT,
                        albumKey = resolvedAlbumKey,
                    )
                }
            }
        }

        return SharedLookupResult.NotFound
    }

    /**
     * 专供歌曲列表/专辑网格 Compose UI 线程调用的零磁盘 I/O 快速解析入口：
     * - O(1) 命中 resolvedListPathCache，避免滚动重组时重复执行 pathVariants 与 NTFS stat；
     * - preferThumbnail=true 时优先返回预生成的 256x256 轻量缩略图，大幅降低滚动解码耗时与堆内存峰值。
     */
    override fun resolveListThumbnail(
        songPath: String?,
        preferThumbnail: Boolean,
    ): SpwCoverDisplayAdapter.ResolvedCoverFile? {
        if (songPath.isNullOrBlank()) return null
        val cacheKey = (if (preferThumbnail) "T|" else "F|") + songPath
        resolvedListPathCache[cacheKey]?.let { return it.orElse(null) }

        val variants = pathVariants(songPath)
        val resolved: SpwCoverDisplayAdapter.ResolvedCoverFile? = if (isTrackExcludedResolved(null, variants)) {
            null
        } else {
            val trackOverride = variants.firstNotNullOfOrNull { trackOverrideByPath[it] }
                ?: variants.firstNotNullOfOrNull { key ->
                    fingerprintByPath[key]?.let { trackOverrideByFingerprint[it] }
                }
            if (trackOverride != null) {
                resolveVerifiedCoverFile(trackOverride, preferThumbnail = preferThumbnail)
            } else {
                val albumKey = variants.firstNotNullOfOrNull { albumKeyByPath[it] }
                val albumDefault = albumKey?.let { albumDefaultByKey[it] }
                albumDefault?.let { resolveVerifiedCoverFile(it, preferThumbnail = preferThumbnail) }
            }
        }

        if (resolvedListPathCache.size > MAX_LIST_RESOLVE_CACHE) {
            resolvedListPathCache.clear()
        }
        resolvedListPathCache[cacheKey] = java.util.Optional.ofNullable(resolved)
        return resolved
    }

    private fun isTrackExcludedResolved(cleanId: String?, pathVariants: List<String>): Boolean {
        if (excludedByFingerprint.isEmpty()) return false
        if (cleanId != null) {
            if (excludedBySpwId.containsKey(cleanId)) return true
            fingerprintBySpwId[cleanId]?.let { fp ->
                if (excludedByFingerprint.containsKey(fp)) return true
            }
        }
        for (variant in pathVariants) {
            if (excludedByPath.containsKey(variant)) return true
            fingerprintByPath[variant]?.let { fp ->
                if (excludedByFingerprint.containsKey(fp)) return true
            }
        }
        return false
    }

    private fun resolveVerifiedCoverFile(
        mapping: ActiveCoverMapping,
        preferThumbnail: Boolean,
    ): SpwCoverDisplayAdapter.ResolvedCoverFile? {
        val key = "${mapping.scope}:${mapping.targetKey}"
        val cached = verifiedFilesByMappingKey[key]
        if (cached != null) {
            return if (preferThumbnail) {
                cached.thumbnailFile ?: cached.coverFile
            } else {
                cached.coverFile
            }
        }
        // 兜底（仅当映射刚写入且尚未缓存时）
        val fallbackPath = if (preferThumbnail) {
            mapping.absoluteThumbnailPath?.takeIf { Files.isRegularFile(it) }
                ?: mapping.absoluteCoverPath.takeIf { Files.isRegularFile(it) }
        } else {
            mapping.absoluteCoverPath.takeIf { Files.isRegularFile(it) }
        } ?: return null
        return SpwCoverDisplayAdapter.ResolvedCoverFile(
            path = fallbackPath,
            normalizedPath = fallbackPath.toAbsolutePath().normalize().toString(),
            lastModifiedMillis = runCatching { Files.getLastModifiedTime(fallbackPath).toMillis() }.getOrDefault(0L),
        )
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
        if (isTrackExcluded(track)) return null
        val id = track.identity
        trackOverrideByFingerprint[id.fingerprintKey]
            ?.takeIf { resolveVerifiedCoverFile(it, preferThumbnail = false) != null }
            ?.let { return it }

        id.albumKey?.let { key ->
            albumDefaultByKey[key]?.takeIf { resolveVerifiedCoverFile(it, preferThumbnail = false) != null }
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
                database.deleteExcludedTrack(conn, track.identity.fingerprintKey)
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
            database.deleteExcludedTrack(conn, track.identity.fingerprintKey)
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
     * 删除单曲独立覆盖。
     * - recordExclusion = true：视为用户主动删除该曲目封面关联，持久化写入排除列表，
     *   重启后绝不自动恢复，也不回退显示同专辑覆盖，直到用户主动点击「开始匹配未覆盖歌曲」或手动覆盖。
     * - recordExclusion = false：仅移除单曲独立覆盖并回退到所属专辑默认封面（用于「恢复专辑默认封面」）。
     */
    fun removeTrackOverride(
        fingerprintKey: String,
        recordExclusion: Boolean = false,
        fallbackTrack: LocalTrack? = null,
    ): Boolean {
        val now = System.currentTimeMillis()
        val orphans = mutableListOf<CoverAsset>()
        val deleted = database.inTransaction { conn ->
            val exclusionRow = if (recordExclusion) {
                database.findExcludedCandidatesByFingerprint(conn, fingerprintKey, now)
                    ?: fallbackTrack?.toExcludedRow(now)
                    ?: CoverDatabase.ExcludedTrackRow(
                        fingerprintKey = fingerprintKey,
                        spwTrackId = "",
                        normalizedPath = "",
                        albumKey = null,
                        title = "",
                        artist = "",
                        album = "",
                        excludedAtEpochMs = now,
                    )
            } else {
                null
            }
            val ok = database.deleteTrackMapping(conn, fingerprintKey)
            if (exclusionRow != null) {
                database.upsertExcludedTrack(conn, exclusionRow)
                database.clearPendingCandidateByFingerprint(conn, fingerprintKey, now)
            }
            if (ok) orphans += database.pruneUnreferencedAssets(conn)
            ok || exclusionRow != null
        }
        if (deleted) {
            cleanupOrphanFiles(orphans)
            reloadIndexFromDatabase()
        }
        return deleted
    }

    /**
     * 删除专辑默认封面映射，并将该专辑下已知曲目持久化标记为用户主动排除。
     */
    fun removeAlbumMapping(
        albumKey: String,
        recordExclusion: Boolean = true,
        relatedTracks: List<LocalTrack> = emptyList(),
    ): Boolean {
        val now = System.currentTimeMillis()
        val orphans = mutableListOf<CoverAsset>()
        val deleted = database.inTransaction { conn ->
            val ok = database.deleteAlbumMapping(conn, albumKey)
            if (recordExclusion) {
                val rowsByFp = LinkedHashMap<String, CoverDatabase.ExcludedTrackRow>()
                for (row in database.findExcludedCandidatesByAlbumKey(conn, albumKey, now)) {
                    rowsByFp[row.fingerprintKey] = row
                }
                for (track in relatedTracks) {
                    if (track.identity.albumKey == albumKey) {
                        rowsByFp[track.identity.fingerprintKey] = track.toExcludedRow(now)
                    }
                }
                for (row in rowsByFp.values) {
                    database.upsertExcludedTrack(conn, row)
                }
                database.clearPendingCandidatesByAlbumKey(conn, albumKey, now)
            }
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
     * 批量删除选定的单曲覆盖与专辑映射，并可选持久化记录用户排除状态。
     */
    fun batchRemoveMappings(
        trackFingerprintKeys: Collection<String>,
        albumKeys: Collection<String>,
        recordExclusion: Boolean = true,
        libraryTracks: List<LocalTrack> = emptyList(),
    ): Int {
        if (trackFingerprintKeys.isEmpty() && albumKeys.isEmpty()) return 0
        val now = System.currentTimeMillis()
        val orphans = mutableListOf<CoverAsset>()
        val trackByFp = libraryTracks.associateBy { it.identity.fingerprintKey }
        val tracksByAlbum = libraryTracks.groupBy { it.identity.albumKey }
        var count = 0
        database.inTransaction { conn ->
            for (fp in trackFingerprintKeys) {
                val exclusionRow = if (recordExclusion) {
                    database.findExcludedCandidatesByFingerprint(conn, fp, now)
                        ?: trackByFp[fp]?.toExcludedRow(now)
                        ?: CoverDatabase.ExcludedTrackRow(
                            fingerprintKey = fp,
                            spwTrackId = "",
                            normalizedPath = "",
                            albumKey = null,
                            title = "",
                            artist = "",
                            album = "",
                            excludedAtEpochMs = now,
                        )
                } else {
                    null
                }
                if (database.deleteTrackMapping(conn, fp)) count++
                if (exclusionRow != null) {
                    database.upsertExcludedTrack(conn, exclusionRow)
                    database.clearPendingCandidateByFingerprint(conn, fp, now)
                }
            }
            for (ak in albumKeys) {
                if (database.deleteAlbumMapping(conn, ak)) count++
                if (recordExclusion) {
                    val rowsByFp = LinkedHashMap<String, CoverDatabase.ExcludedTrackRow>()
                    for (row in database.findExcludedCandidatesByAlbumKey(conn, ak, now)) {
                        rowsByFp[row.fingerprintKey] = row
                    }
                    tracksByAlbum[ak].orEmpty().forEach { t ->
                        rowsByFp[t.identity.fingerprintKey] = t.toExcludedRow(now)
                    }
                    rowsByFp.values.forEach { database.upsertExcludedTrack(conn, it) }
                    database.clearPendingCandidatesByAlbumKey(conn, ak, now)
                }
            }
            if (count > 0) orphans += database.pruneUnreferencedAssets(conn)
        }
        if (count > 0 || recordExclusion) {
            cleanupOrphanFiles(orphans)
            reloadIndexFromDatabase()
        }
        return count
    }

    /**
     * 显式解除单首曲目的用户排除状态（仅在用户主动重新匹配成功应用时调用）。
     */
    fun clearTrackExclusion(fingerprintKey: String) {
        val removed = database.inTransaction { conn ->
            database.deleteExcludedTrack(conn, fingerprintKey)
        }
        if (removed) {
            reloadIndexFromDatabase()
        }
    }

    private fun LocalTrack.toExcludedRow(nowMs: Long): CoverDatabase.ExcludedTrackRow =
        CoverDatabase.ExcludedTrackRow(
            fingerprintKey = identity.fingerprintKey,
            spwTrackId = identity.spwTrackId,
            normalizedPath = identity.normalizedPath,
            albumKey = identity.albumKey,
            title = title,
            artist = artist,
            album = album,
            excludedAtEpochMs = nowMs,
        )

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
        val excluded = database.loadAllExcludedTracks()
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

        // 预校验全部映射的物理封面与 256px 缩略图元信息，消除列表滚动时的主线程磁盘 I/O
        val nextVerifiedFiles = HashMap<String, CachedMappingFiles>(activeAlbums.size + activeTracks.size)
        fun preverify(mapping: ActiveCoverMapping) {
            val cover = mapping.absoluteCoverPath.takeIf { Files.isRegularFile(it) }?.let { p ->
                SpwCoverDisplayAdapter.ResolvedCoverFile(
                    path = p,
                    normalizedPath = p.toAbsolutePath().normalize().toString(),
                    lastModifiedMillis = runCatching { Files.getLastModifiedTime(p).toMillis() }.getOrDefault(0L),
                )
            }
            val thumb = mapping.absoluteThumbnailPath?.takeIf { Files.isRegularFile(it) }?.let { p ->
                SpwCoverDisplayAdapter.ResolvedCoverFile(
                    path = p,
                    normalizedPath = p.toAbsolutePath().normalize().toString(),
                    lastModifiedMillis = runCatching { Files.getLastModifiedTime(p).toMillis() }.getOrDefault(0L),
                )
            }
            nextVerifiedFiles["${mapping.scope}:${mapping.targetKey}"] = CachedMappingFiles(cover, thumb)
        }
        activeAlbums.forEach(::preverify)
        activeTracks.forEach(::preverify)

        verifiedFilesByMappingKey.clear()
        verifiedFilesByMappingKey.putAll(nextVerifiedFiles)
        resolvedListPathCache.clear()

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

        excludedByFingerprint.clear()
        excludedBySpwId.clear()
        excludedByPath.clear()
        excluded.forEach { row ->
            excludedByFingerprint[row.fingerprintKey] = row
            if (row.spwTrackId.isNotBlank()) {
                excludedBySpwId[row.spwTrackId] = row
            }
            if (row.normalizedPath.isNotBlank()) {
                for (key in pathVariants(row.normalizedPath)) {
                    excludedByPath[key] = row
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
            excludedTracks = excluded.associateBy { it.fingerprintKey },
            recentHistory = history,
            uniqueAssetCount = assets.size,
        )
    }

    /**
     * 根据受影响的专辑键、曲目指纹或显式 trackId，反查所有关联的 SPW trackId 集合，
     * 供统一封面变更通知向第三方兼容桥接精准广播失效范围。
     */
    fun resolveAffectedTrackIds(
        albumKeys: Collection<String> = emptyList(),
        trackFingerprints: Collection<String> = emptyList(),
        explicitTrackIds: Collection<String> = emptyList(),
    ): Set<String> {
        val result = LinkedHashSet<String>()
        explicitTrackIds.forEach { id ->
            val clean = id.trim()
            if (clean.isNotBlank()) result += clean
        }
        val albumSet = albumKeys.asSequence().map(String::trim).filter(String::isNotBlank).toSet()
        if (albumSet.isNotEmpty()) {
            for ((spwId, albumKey) in albumKeyBySpwId) {
                if (albumKey in albumSet && spwId.isNotBlank()) {
                    result += spwId
                }
            }
        }
        val fpSet = trackFingerprints.asSequence().map(String::trim).filter(String::isNotBlank).toSet()
        if (fpSet.isNotEmpty()) {
            for ((spwId, fp) in fingerprintBySpwId) {
                if (fp in fpSet && spwId.isNotBlank()) {
                    result += spwId
                }
            }
            for (fp in fpSet) {
                trackOverrideByFingerprint[fp]?.spwTrackId?.takeIf(String::isNotBlank)?.let { result += it }
                excludedByFingerprint[fp]?.spwTrackId?.takeIf(String::isNotBlank)?.let { result += it }
            }
        }
        return result
    }

    /**
     * 返回当前所有已生效独立封面（单曲覆盖优先于专辑默认）的 SPW trackId -> 映射最新更新时间（epoch ms）。
     * 已排除用户主动删除的曲目。
     */
    fun resolveEffectiveTrackCoverUpdatedAt(): Map<String, Long> {
        val result = LinkedHashMap<String, Long>()
        val allKnownTrackIds = LinkedHashSet<String>()
        allKnownTrackIds.addAll(fingerprintBySpwId.keys)
        allKnownTrackIds.addAll(albumKeyBySpwId.keys)
        allKnownTrackIds.addAll(trackOverrideBySpwId.keys)

        for (spwId in allKnownTrackIds) {
            if (spwId.isBlank()) continue
            if (isTrackExcludedResolved(spwId, emptyList())) continue
            val overrideMapping = trackOverrideBySpwId[spwId]
                ?: fingerprintBySpwId[spwId]?.let { trackOverrideByFingerprint[it] }
            if (overrideMapping != null) {
                result[spwId] = overrideMapping.updatedAtEpochMs
                continue
            }
            val albumKey = albumKeyBySpwId[spwId]
            val albumMapping = albumKey?.let { albumDefaultByKey[it] }
            if (albumMapping != null) {
                result[spwId] = albumMapping.updatedAtEpochMs
            }
        }
        return result
    }

    /**
     * 返回所有被用户主动删除/排除的 SPW trackId 集合。
     */
    fun resolveExcludedTrackIds(): Set<String> {
        val result = LinkedHashSet<String>()
        for (spwId in excludedBySpwId.keys) {
            if (spwId.isNotBlank()) result += spwId
        }
        for ((spwId, fp) in fingerprintBySpwId) {
            if (spwId.isNotBlank() && excludedByFingerprint.containsKey(fp)) {
                result += spwId
            }
        }
        return result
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

    companion object {
        private const val MAX_LIST_RESOLVE_CACHE = 4096
    }
}

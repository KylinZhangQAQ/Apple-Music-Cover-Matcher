package com.applemusic.covermatcher.shared

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.storage.CoverMappingRepository
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * 统一封面查询请求。
 *
 * 支持歌曲唯一 ID（SPW trackId）、音频路径、专辑唯一键及元数据（歌曲名/艺术家/专辑名/来源）维度查询。
 */
data class CoverQuery(
    val trackId: String? = null,
    val songPath: String? = null,
    val albumKey: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val albumArtist: String? = null,
    val source: String = "spw",
    val preferThumbnail: Boolean = false,
) {
    companion object {
        fun byTrackId(trackId: String, source: String = "spw", preferThumbnail: Boolean = false): CoverQuery =
            CoverQuery(trackId = trackId, source = source, preferThumbnail = preferThumbnail)

        fun byAlbum(
            album: String,
            albumArtist: String? = null,
            artist: String? = null,
            albumKey: String? = null,
            source: String = "spw",
            preferThumbnail: Boolean = false,
        ): CoverQuery = CoverQuery(
            albumKey = albumKey,
            album = album,
            albumArtist = albumArtist,
            artist = artist,
            source = source,
            preferThumbnail = preferThumbnail,
        )
    }
}

/**
 * 统一封面解析结果。
 */
sealed interface CoverResolution {
    data class Hit(
        val filePath: Path,
        val normalizedPath: String,
        val lastModifiedMillis: Long,
        val scope: CoverScope,
        val albumKey: String?,
        val revision: Long,
    ) : CoverResolution

    data object UserExcluded : CoverResolution

    data object Miss : CoverResolution
}

/**
 * 统一封面数据访问层（CoverResolver）。
 *
 * 职责：
 * 1. 为本插件与第三方插件提供一致的封面查询入口，严格遵守：
 *    用户主动删除排除 > 单曲独立封面 > 专辑默认封面 > 未命中（回退调用方原始封面）。
 * 2. 直接复用现有独立封面磁盘文件，不额外复制图片文件；提供有界内存字节 LRU 缓存（上限 32 项 / 12 MB），
 *    避免排行榜并发加载同专辑多首歌曲时重复读盘。
 * 3. 在封面应用、删除、批量变更或开关切换时递增 revision、清理内存字节缓存并通知监听者。
 */
class CoverResolver(
    private val repository: CoverMappingRepository,
    private val isOverrideEnabled: () -> Boolean = { true },
    private val logger: PluginLogger? = null,
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
) {
    fun interface ChangeListener {
        fun onCoverDataChanged(revision: Long, reason: String)
    }

    /**
     * 携带受影响曲目 ID 集合的统一封面变更事件，供带私有缓存的第三方兼容桥接精准失效。
     */
    data class CoverChangeEvent(
        val revision: Long,
        val reason: String,
        val affectedTrackIds: Set<String>,
        val isFullInvalidation: Boolean,
    )

    fun interface DetailedChangeListener {
        fun onCoverChanged(event: CoverChangeEvent)
    }

    data class CacheStats(
        val entryCount: Int,
        val totalBytes: Long,
        val revision: Long,
        val diskReadCount: Long,
        val cacheHitCount: Long,
    )

    private data class ByteCacheKey(
        val normalizedPath: String,
        val lastModifiedMillis: Long,
    )

    private val revisionCounter = AtomicLong(1L)
    private val diskReadCounter = AtomicLong(0L)
    private val cacheHitCounter = AtomicLong(0L)
    private val listeners = CopyOnWriteArrayList<ChangeListener>()
    private val detailedListeners = CopyOnWriteArrayList<DetailedChangeListener>()
    private val dispatchLock = Any()

    private val cacheLock = Any()
    private val byteCache = LinkedHashMap<ByteCacheKey, ByteArray>(32, 0.75f, true)
    private var cachedTotalBytes: Long = 0L

    fun currentRevision(): Long = revisionCounter.get()

    fun addChangeListener(listener: ChangeListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeChangeListener(listener: ChangeListener) {
        listeners.remove(listener)
    }

    fun addDetailedChangeListener(listener: DetailedChangeListener) {
        detailedListeners.addIfAbsent(listener)
    }

    fun removeDetailedChangeListener(listener: DetailedChangeListener) {
        detailedListeners.remove(listener)
    }

    /**
     * 解析目标歌曲或专辑是否命中有效 Apple Music 封面。
     */
    fun resolve(query: CoverQuery): CoverResolution {
        if (!isOverrideEnabled()) {
            return CoverResolution.Miss
        }
        return when (
            val lookup = repository.lookupSharedCover(
                trackId = query.trackId,
                songPath = query.songPath,
                albumKey = query.albumKey,
                album = query.album,
                albumArtist = query.albumArtist,
                artist = query.artist,
                preferThumbnail = query.preferThumbnail,
            )
        ) {
            is CoverMappingRepository.SharedLookupResult.UserExcluded -> CoverResolution.UserExcluded
            is CoverMappingRepository.SharedLookupResult.NotFound -> CoverResolution.Miss
            is CoverMappingRepository.SharedLookupResult.Matched -> CoverResolution.Hit(
                filePath = lookup.file.path,
                normalizedPath = lookup.file.normalizedPath,
                lastModifiedMillis = lookup.file.lastModifiedMillis,
                scope = lookup.scope,
                albumKey = lookup.albumKey,
                revision = revisionCounter.get(),
            )
        }
    }

    /**
     * O(1) 尝试从内存字节缓存读取已命中的封面字节；未命中返回 null（不执行磁盘 I/O）。
     */
    fun getCachedBytesIfPresent(hit: CoverResolution.Hit): ByteArray? {
        val key = ByteCacheKey(hit.normalizedPath, hit.lastModifiedMillis)
        synchronized(cacheLock) {
            val cached = byteCache[key]
            if (cached != null) {
                cacheHitCounter.incrementAndGet()
                return cached
            }
        }
        return null
    }

    /**
     * 为已命中的封面读取编码字节（JPEG/PNG），优先命中内存 LRU 字节缓存，避免重复读盘。
     */
    fun resolveBytesForHit(hit: CoverResolution.Hit): ByteArray? {
        getCachedBytesIfPresent(hit)?.let { return it }

        val bytes = runCatching {
            if (!Files.isRegularFile(hit.filePath)) return null
            Files.readAllBytes(hit.filePath)
        }.onFailure { err ->
            logger?.warn(TAG, "读取共享封面文件失败: ${hit.filePath}", err)
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null

        diskReadCounter.incrementAndGet()
        putInCache(ByteCacheKey(hit.normalizedPath, hit.lastModifiedMillis), bytes)
        return bytes
    }

    /**
     * 一步完成查询与封面字节加载；用户排除或未命中时返回 null。
     */
    fun resolveBytes(query: CoverQuery): ByteArray? {
        val resolution = resolve(query) as? CoverResolution.Hit ?: return null
        return resolveBytesForHit(resolution)
    }

    /**
     * 在映射变更、删除封面、重新匹配或切换覆盖开关时调用，确保共享数据与缓存强一致。
     *
     * 多线程下通过 dispatchLock 串行化 revision 递增、字节缓存清空与监听器分发，
     * 保证订阅者按严格单调 revision 顺序接收事件，避免并发乱序覆盖。
     */
    fun invalidateCache(
        reason: String = "mapping-changed",
        affectedTrackIds: Collection<String> = emptySet(),
        isFullInvalidation: Boolean = affectedTrackIds.isEmpty(),
    ): Long {
        val normalizedIds = if (affectedTrackIds.isEmpty()) {
            emptySet()
        } else {
            affectedTrackIds.asSequence()
                .map(String::trim)
                .filter(String::isNotBlank)
                .toSet()
        }
        val effectiveFull = isFullInvalidation || normalizedIds.isEmpty()
        return synchronized(dispatchLock) {
            val nextRev = revisionCounter.incrementAndGet()
            synchronized(cacheLock) {
                byteCache.clear()
                cachedTotalBytes = 0L
            }
            val event = CoverChangeEvent(
                revision = nextRev,
                reason = reason,
                affectedTrackIds = normalizedIds,
                isFullInvalidation = effectiveFull,
            )
            for (listener in listeners) {
                runCatching { listener.onCoverDataChanged(nextRev, reason) }
            }
            for (listener in detailedListeners) {
                runCatching { listener.onCoverChanged(event) }
            }
            nextRev
        }
    }

    fun cacheStats(): CacheStats = synchronized(cacheLock) {
        CacheStats(
            entryCount = byteCache.size,
            totalBytes = cachedTotalBytes,
            revision = revisionCounter.get(),
            diskReadCount = diskReadCounter.get(),
            cacheHitCount = cacheHitCounter.get(),
        )
    }

    private fun putInCache(key: ByteCacheKey, bytes: ByteArray) {
        if (bytes.size.toLong() > maxCacheBytes) return
        synchronized(cacheLock) {
            byteCache.remove(key)?.let { old -> cachedTotalBytes -= old.size }
            byteCache[key] = bytes
            cachedTotalBytes += bytes.size

            val iterator = byteCache.entries.iterator()
            while ((byteCache.size > maxCacheEntries || cachedTotalBytes > maxCacheBytes) && iterator.hasNext()) {
                val eldest = iterator.next()
                cachedTotalBytes -= eldest.value.size
                iterator.remove()
            }
        }
    }

    companion object {
        private const val TAG = "CoverResolver"
        const val DEFAULT_MAX_CACHE_ENTRIES = 32
        const val DEFAULT_MAX_CACHE_BYTES = 12L * 1024L * 1024L
    }
}

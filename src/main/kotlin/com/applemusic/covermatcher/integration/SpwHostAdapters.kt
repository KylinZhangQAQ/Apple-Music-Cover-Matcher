package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.LocalTrack
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.PluginPermissionDeniedException
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * SPW 本地曲库读取适配器（只读隔离封装，严格兼容 SPW 1.19.0+）。
 */
class SpwLibraryAdapter(
    private val logger: PluginLogger,
) {
    private val mutableLibrary = MutableStateFlow<List<LocalTrack>>(emptyList())
    val libraryTracks: StateFlow<List<LocalTrack>> = mutableLibrary.asStateFlow()

    @Volatile
    var lastPermissionError: String? = null
        private set

    fun hasReadPermission(): Boolean =
        runCatching { WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ) }
            .getOrDefault(false)

    /**
     * 读取完整曲库列表（在 IO 线程执行，自动解包权限拒绝异常）。
     */
    fun loadAllLibraryTracks(timeoutSeconds: Long = 15L): Result<List<LocalTrack>> = runCatching {
        if (!hasReadPermission()) {
            lastPermissionError = "尚未授予“曲库读取 (LIBRARY_READ)”权限，请在 SPW 创意工坊模组管理中开启权限。"
            throw PluginPermissionDeniedException("com.applemusic.covermatcher", PluginPermission.LIBRARY_READ)
        }
        val items = try {
            WorkshopApi.library.getAllTracks()
                .toCompletableFuture()
                .get(timeoutSeconds, TimeUnit.SECONDS)
        } catch (ce: CompletionException) {
            throw ce.cause ?: ce
        } catch (ee: ExecutionException) {
            throw ee.cause ?: ee
        }

        val mapped = items
            .filter { it.title.isNotBlank() || it.path.isNotBlank() }
            .map { it.toLocalTrack() }

        lastPermissionError = null
        mutableLibrary.value = mapped
        logger.info("SpwLibraryAdapter", "成功读取本地音乐库，共 ${mapped.size} 首歌曲")
        mapped
    }.onFailure { error ->
        if (error is PluginPermissionDeniedException) {
            lastPermissionError = "曲库读取权限未授予，请在 SPW 模组管理中授权后重试。"
        }
        logger.warn("SpwLibraryAdapter", "读取本地曲库失败: ${error.message}", error)
    }

    /**
     * 按分页游标遍历超大曲库。
     */
    fun loadTracksPaged(pageSize: Int = 500): Result<List<LocalTrack>> = runCatching {
        if (!hasReadPermission()) {
            throw PluginPermissionDeniedException("com.applemusic.covermatcher", PluginPermission.LIBRARY_READ)
        }
        val all = ArrayList<LocalTrack>()
        var cursor: String? = null
        val safePageSize = pageSize.coerceIn(50, 2000)
        while (true) {
            val batch = WorkshopApi.library.getTracks(cursor, safePageSize)
                .toCompletableFuture()
                .get(10, TimeUnit.SECONDS)
            if (batch.isEmpty()) break
            batch.forEach { all += it.toLocalTrack() }
            if (batch.size < safePageSize) break
            cursor = batch.last().id
        }
        mutableLibrary.value = all
        all
    }

    companion object {
        fun MediaItem.toLocalTrack(): LocalTrack = LocalTrack(
            spwTrackId = id,
            title = title.ifBlank { extractFileStem(path) },
            artist = artist,
            album = album,
            albumArtist = albumArtist,
            path = path,
            durationMs = duration,
            year = year,
            trackNumber = number,
            genre = genre,
            isFavorite = isFavorite,
            readable = readable || path.isNotBlank(),
        )

        private fun extractFileStem(path: String): String {
            if (path.isBlank()) return "未知曲目"
            val name = path.substringAfterLast('\\').substringAfterLast('/')
            return name.substringBeforeLast('.', name).ifBlank { name }
        }
    }
}

/**
 * SPW 播放状态与当前歌曲适配器（兼容 SPW 1.19.x 与 1.20.x，避免直接调用高版本新增方法导致 NoSuchMethodError）。
 */
class SpwPlaybackAdapter(
    private val displayAdapter: SpwCoverDisplayAdapter,
    private val logger: PluginLogger,
    private val onNewTrackSettled: (LocalTrack, Long) -> Unit = { _, _ -> },
    private val onTrackMetadataCompleted: (LocalTrack, Long) -> Unit = { _, _ -> },
) : AutoCloseable {

    data class PlaybackSnapshot(
        val currentTrack: LocalTrack? = null,
        val isPlaying: Boolean = false,
        val state: PlaybackExtensionPoint.State = PlaybackExtensionPoint.State.Idle,
        val epoch: Long = 0L,
    )

    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "am-cover-playback-monitor").apply { isDaemon = true }
    }

    private val mutableState = MutableStateFlow(PlaybackSnapshot())
    val state: StateFlow<PlaybackSnapshot> = mutableState.asStateFlow()

    @Volatile
    private var closed = false

    fun start() {
        refreshCurrentTrackFromHost()
        // 轻量后台对账（1.5s），兜底捕获未走歌词回调的虚拟音源或启动初始歌曲
        worker.scheduleWithFixedDelay(
            {
                if (!closed) {
                    runCatching { refreshCurrentTrackFromHost() }
                }
            },
            1500L,
            1500L,
            TimeUnit.MILLISECONDS,
        )
    }

    fun onExtensionTrackLoading(mediaItem: MediaItem) {
        if (closed) return
        val prelimTrack = SpwLibraryAdapter.run { mediaItem.toLocalTrack() }
        publishIfChanged(prelimTrack, rawMediaItem = mediaItem, eventName = "EXTENSION_TRACK_LOADING")
        // 异步补全完整 12 字段 MediaItem（如时长、年份）
        worker.execute {
            if (!closed) runCatching { refreshCurrentTrackFromHost("METADATA_REFRESH") }
        }
    }

    fun onExtensionIsPlayingChanged(isPlaying: Boolean) {
        if (closed) return
        val prev = mutableState.value
        if (prev.isPlaying == isPlaying) return
        mutableState.value = prev.copy(isPlaying = isPlaying)
        logger.debug(
            "CoverPush",
            "[CoverPush] event=IS_PLAYING_CHANGED trackIdentity=${stableTrackIdentity(prev.currentTrack)} " +
                "metadataFingerprint=${metadataFingerprint(prev.currentTrack)} coverIdentity=<unchanged> " +
                "coverSource=PLAYBACK_STATE bitmapIdentity=<reused> pushReason=NONE pushSkipped=true " +
                "skipReason=PLAYBACK_STATE_ONLY isPlaying=$isPlaying playbackState=${prev.state} " +
                "durationChanged=false fingerprintChanged=false updateImageBitmapCalled=false",
        )
    }

    fun onExtensionStateChanged(playbackState: PlaybackExtensionPoint.State) {
        if (closed) return
        val prev = mutableState.value
        if (prev.state == playbackState) return
        mutableState.value = prev.copy(state = playbackState)
        logger.debug(
            "CoverPush",
            "[CoverPush] event=PLAYBACK_STATE_CHANGED trackIdentity=${stableTrackIdentity(prev.currentTrack)} " +
                "metadataFingerprint=${metadataFingerprint(prev.currentTrack)} coverIdentity=<unchanged> " +
                "coverSource=PLAYBACK_STATE bitmapIdentity=<reused> pushReason=NONE pushSkipped=true " +
                "skipReason=PLAYBACK_STATE_ONLY isPlaying=${prev.isPlaying} playbackState=$playbackState " +
                "durationChanged=false fingerprintChanged=false updateImageBitmapCalled=false",
        )
    }

    fun refreshCurrentTrackFromHost(eventName: String = "HOST_POLL"): LocalTrack? {
        if (closed) return null
        if (!runCatching { WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ) }.getOrDefault(false)) {
            return null
        }
        val mediaItem = runCatching { WorkshopApi.playback.getCurrentMediaItem() }.getOrNull()
        val playing = queryHostIsPlayingCompat(mutableState.value.isPlaying)
        val localTrack = mediaItem?.takeIf {
            it.id.isNotBlank() || it.path.isNotBlank() || it.title.isNotBlank()
        }?.let { SpwLibraryAdapter.run { it.toLocalTrack() } }

        publishIfChanged(localTrack, playing, rawMediaItem = mediaItem, eventName = eventName)
        return localTrack
    }

    internal fun publishIfChanged(
        nextTrack: LocalTrack?,
        playing: Boolean = mutableState.value.isPlaying,
        rawMediaItem: MediaItem? = null,
        eventName: String = "TRACK_UPDATE",
    ) {
        val prev = mutableState.value
        val prevTrackIdentity = stableTrackIdentity(prev.currentTrack)
        val nextTrackIdentity = stableTrackIdentity(nextTrack)
        val sameTrack = prevTrackIdentity == nextTrackIdentity
        val mediaForAdapter = rawMediaItem ?: nextTrack?.let {
            MediaItem(
                title = it.title,
                artist = it.artist,
                album = it.album,
                albumArtist = it.albumArtist,
                path = it.path,
                id = it.spwTrackId,
                duration = it.durationMs,
                readable = it.readable,
            )
        }

        if (sameTrack) {
            val prevMetaFp = metadataFingerprint(prev.currentTrack)
            val nextMetaFp = metadataFingerprint(nextTrack)
            val metadataChanged = prevMetaFp != nextMetaFp
            val durationChanged = prev.currentTrack?.durationMs != nextTrack?.durationMs
            val fingerprintChanged = prev.currentTrack?.identity?.fingerprintKey != nextTrack?.identity?.fingerprintKey
            if (prev.isPlaying != playing || prev.currentTrack != nextTrack) {
                mutableState.value = prev.copy(currentTrack = nextTrack, isPlaying = playing)
            }
            if (metadataChanged) {
                displayAdapter.updateCurrentTrackMetadata(mediaForAdapter)
                logger.debug(
                    "CoverPush",
                    "[CoverPush] event=$eventName trackIdentity=$nextTrackIdentity " +
                        "metadataFingerprint=$nextMetaFp coverIdentity=<unchanged> " +
                        "coverSource=PLAYBACK_METADATA bitmapIdentity=<reused> pushReason=NONE pushSkipped=true " +
                        "skipReason=SAME_TRACK_METADATA_ONLY isPlaying=$playing playbackState=${prev.state} " +
                        "durationChanged=$durationChanged fingerprintChanged=$fingerprintChanged " +
                        "updateImageBitmapCalled=false",
                )
                if (nextTrack != null && (durationChanged ||
                        prev.currentTrack?.artist.isNullOrBlank() && nextTrack.artist.isNotBlank() ||
                        prev.currentTrack?.album.isNullOrBlank() && nextTrack.album.isNotBlank())
                ) {
                    onTrackMetadataCompleted(nextTrack, prev.epoch)
                }
            }
            return
        }

        val newEpoch = displayAdapter.onTrackChanged(mediaForAdapter)
        mutableState.value = prev.copy(
            currentTrack = nextTrack,
            isPlaying = playing,
            epoch = newEpoch,
        )
        if (nextTrack != null) {
            logger.debug(
                "SpwPlaybackAdapter",
                "切歌已识别 [epoch=$newEpoch, trackIdentity=$nextTrackIdentity]: ${nextTrack.title} - ${nextTrack.artist}",
            )
            onNewTrackSettled(nextTrack, newEpoch)
        }
    }

    /**
     * 兼容 SPW 1.19.x（尚无 isPlaying 方法）与 SPW 1.20.0+（新增 isPlaying 方法）的安全反射调用。
     */
    private fun queryHostIsPlayingCompat(fallback: Boolean): Boolean = runCatching {
        val playbackInstance = WorkshopApi.playback
        val method = playbackInstance.javaClass.methods.firstOrNull {
            it.name == "isPlaying" && it.parameterCount == 0 && it.returnType == Boolean::class.javaPrimitiveType
        } ?: return@runCatching fallback
        (method.invoke(playbackInstance) as? Boolean) ?: fallback
    }.getOrDefault(fallback)

    override fun close() {
        closed = true
        worker.shutdownNow()
    }

    companion object {
        /**
         * 稳定的歌曲身份标识（与 duration/年份/曲号等元数据完整度彻底解耦）。
         * 优先使用 SPW 曲库唯一 ID，其次使用规范化文件路径，最后使用不含 duration 的标题/艺人/专辑组合。
         */
        fun stableTrackIdentity(track: LocalTrack?): String {
            if (track == null) return "<none>"
            val cleanId = track.spwTrackId.trim()
            if (cleanId.isNotBlank()) return "id:$cleanId"
            val normPath = track.normalizedPath.trim()
            if (normPath.isNotBlank()) return "path:$normPath"
            return "meta:${track.title.trim().lowercase()}|${track.primaryArtist.trim().lowercase()}|${track.album.trim().lowercase()}"
        }

        fun stableTrackIdentity(mediaItem: MediaItem?): String {
            if (mediaItem == null) return "<none>"
            val cleanId = mediaItem.id.trim()
            if (cleanId.isNotBlank()) return "id:$cleanId"
            val normPath = LocalTrack.normalizePath(mediaItem.path)
            if (normPath.isNotBlank()) return "path:$normPath"
            return "meta:${mediaItem.title.trim().lowercase()}|${mediaItem.artist.trim().lowercase()}|${mediaItem.album.trim().lowercase()}"
        }

        /**
         * 歌曲元数据完整度指纹（包含 duration、年份、曲号等），用于观测元数据补全而不触发切歌。
         */
        fun metadataFingerprint(track: LocalTrack?): String {
            if (track == null) return "<none>"
            return "${track.title}|${track.artist}|${track.album}|dur=${track.durationMs}|y=${track.year}|n=${track.trackNumber}"
        }

        fun metadataFingerprint(mediaItem: MediaItem?): String {
            if (mediaItem == null) return "<none>"
            return "${mediaItem.title}|${mediaItem.artist}|${mediaItem.album}|dur=${mediaItem.duration}|y=${mediaItem.year}|n=${mediaItem.number}"
        }
    }
}

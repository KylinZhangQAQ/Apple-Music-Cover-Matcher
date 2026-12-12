@file:OptIn(
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class,
    androidx.compose.runtime.InternalComposeApi::class,
)

package com.applemusic.covermatcher.integration

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier as ComposeModifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.TrackIdentity
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext

/**
 * SPW 主播放界面独立封面显示集成适配器。
 *
 * 核心职责：
 * 1. 通过官方 HookRegistrar 拦截宿主 TagParser 封面解码请求与 Library.getCoverById，优先加载插件独立封面。
 * 2. 当无独立封面映射或插件覆盖关闭时，零侵入回退至宿主原始封面加载逻辑。
 * 3. 通过 playbackEpoch 与路径核验防止快速连续切歌时异步封面串歌。
 * 4. 提供 readOriginalEmbeddedCover 方法（带 ThreadLocal 绕过标识），供插件对比视图读取真实的原始音频内嵌封面。
 * 5. 插件停用时完整释放所有 HookHandle，立即恢复宿主原始封面行为。
 */
class SpwCoverDisplayAdapter(
    private val spwVersion: String,
    private val cacheDir: Path?,
    private val logger: PluginLogger,
    private var resolver: CoverPathResolver,
    amllCompatBridgeOverride: AmllCompatBridge? = null,
) : AutoCloseable {

    private val amllCompatBridge: AmllCompatBridge = amllCompatBridgeOverride ?: AmllCompatBridge(
        logger = logger,
        coverPathResolver = { trackId, songPath ->
            runCatching { resolver.resolve(trackId = trackId, songPath = songPath) }.getOrNull()
        },
    )

    data class ResolvedCoverFile(
        val path: Path,
        val normalizedPath: String,
        val lastModifiedMillis: Long,
    )

    /**
     * 封面资源的稳定内容标识：
     * 即使重新创建 Bitmap 或不同缓存路径指向同一张图片，只要路径+元信息一致或内容 SHA-256 相同，
     * 即判定为同一封面资源，避免无意义重复推送触发封面切换动画。
     */
    data class CoverIdentity(
        val normalizedPath: String,
        val lastModifiedMillis: Long,
        val fileSizeBytes: Long,
        val contentSha256: String,
    ) {
        fun hasSameContent(other: CoverIdentity?): Boolean {
            if (other == null) return false
            if (normalizedPath == other.normalizedPath &&
                lastModifiedMillis == other.lastModifiedMillis &&
                fileSizeBytes == other.fileSizeBytes
            ) {
                return true
            }
            return contentSha256.isNotBlank() && contentSha256 == other.contentSha256
        }

        fun shortLabel(): String {
            val fileName = runCatching { Path.of(normalizedPath).fileName?.toString() }.getOrNull()
                ?: normalizedPath
            return "$fileName|sz=$fileSizeBytes|sha=${contentSha256.take(12)}"
        }
    }

    internal data class PushedCoverState(
        val trackIdentity: String,
        val coverIdentity: CoverIdentity,
        val bitmapIdentity: String,
        val monitorRef: Any,
    )

    fun interface CoverPathResolver {
        /**
         * 查询指定曲目的生效独立封面路径（优先级：单曲独立封面 > 专辑默认封面 > null 回退宿主原始封面）。
         */
        fun resolve(trackId: String?, songPath: String?): Path?
    }

    /**
     * 可选高速列表缩略图解析接口：由 CoverMappingRepository 实现，
     * 在 Compose UI 主线程提供零磁盘 I/O 的 O(1) 内存查询与 256x256 缩略图优先解析。
     */
    interface FastThumbnailResolver {
        fun resolveListThumbnail(songPath: String?, preferThumbnail: Boolean): ResolvedCoverFile?
    }

    private data class BitmapCacheKey(
        val normalizedPath: String,
        val lastModifiedMillis: Long,
        val targetWidth: Int,
        val targetHeight: Int,
    )

    private val installed = AtomicBoolean(false)
    private val overrideEnabled = AtomicBoolean(true)
    private val playbackEpoch = AtomicLong(0L)
    private val handles = mutableListOf<HookHandle>()
    private val hookMissLogBudget = AtomicInteger(0)
    private val byteHitLogBudget = AtomicInteger(0)
    private val listHitLogBudgetByCategory = ConcurrentHashMap<String, AtomicInteger>()
    private val listEntryLogBudgetByCategory = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    @Volatile
    private var hostSupportsMethodHookReturnOverride: Boolean = true

    @Volatile
    private var byteCoverHookCount: Int = 0

    @Volatile
    private var listCoverHookCount: Int = 0

    @Volatile
    private var currentTrack: MediaItem? = null

    private val smtcSyncExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "amcm-smtc-cover-sync").apply { isDaemon = true }
    }

    private val coverPushLock = Any()
    private val coverHashCache = ConcurrentHashMap<String, String>()
    private val failedCoverIdentities = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var lastPushedCover: PushedCoverState? = null

    internal val coverPushExecutionCount = AtomicInteger(0)
    internal val coverPushSkippedCount = AtomicInteger(0)

    internal enum class HostCoverDecisionAction {
        ALLOW_HOST,
        FALLBACK_ALLOW_HOST,
        BLOCK_HOST_ALREADY_PUSHED,
        BLOCK_HOST_AND_PUSH_CACHE,
    }

    internal data class HostCoverDecision(
        val action: HostCoverDecisionAction,
        val reason: String,
        val trackIdentity: String,
        val epoch: Long,
        val coverFile: Path? = null,
        val coverIdentity: CoverIdentity? = null,
    )

    @Volatile
    var compatibilityReport: SpwHostCoverTargets.CompatibilityReport = SpwHostCoverTargets.CompatibilityReport(
        spwVersion = spwVersion,
        tagParserHookReady = false,
        libraryCoverHookReady = false,
        fullScreenCoverHookReady = false,
        playbackMonitorReady = false,
        details = listOf("尚未初始化"),
    )
        private set

    /**
     * 供 Compose 层订阅的版本计数；当应用、替换、删除独立封面或切换覆盖开关时递增。
     */
    var liveCoverRevision by mutableLongStateOf(0L)
        private set

    // 缓存缩放后的 JVM BufferedImage，而非直接缓存 Compose ImageBitmap：
    // SPW 1.20 的 PlaybackService 会将 TagParser.readImage 返回的 ImageBitmap 底层 Skia Bitmap
    // 交给 RefCountedImageBitmap 独占管理，并在切歌/重复刷新时调用 oldOwner.close() -> skiaBitmap.close()。
    // 若直接复用同一个 ImageBitmap，第二次命中缓存后旧 RefCountedImageBitmap.close() 会销毁共享的
    // 原生 Skia Bitmap，导致底部播放器栏（FullScreenCover / CoverContentCollapse）缩略图失效。
    private val bitmapCache = object : LinkedHashMap<BitmapCacheKey, BufferedImage>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<BitmapCacheKey, BufferedImage>?): Boolean =
            size > MAX_BITMAP_CACHE
    }

    // 列表缩略图快速无锁读缓存 + 有界 LRU 淘汰 + 单飞去重 + 并发限流（解决快速拖动歌单卡顿）
    private val listThumbnailFastRead = ConcurrentHashMap<BitmapCacheKey, ImageBitmap>(256)
    private val listThumbnailCache = object : LinkedHashMap<BitmapCacheKey, ImageBitmap>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<BitmapCacheKey, ImageBitmap>?): Boolean {
            if (size > MAX_LIST_THUMBNAIL_CACHE) {
                eldest?.key?.let { listThumbnailFastRead.remove(it) }
                return true
            }
            return false
        }
    }
    private val inFlightListDecodes = ConcurrentHashMap<BitmapCacheKey, CompletableDeferred<ImageBitmap?>>()
    private val listDecodeSemaphore = Semaphore(MAX_CONCURRENT_LIST_DECODES)
    internal val listDecodeExecutionCount = AtomicInteger(0)

    fun updateResolver(next: CoverPathResolver) {
        resolver = next
        invalidateCoverCache()
    }

    fun setOverrideEnabled(enabled: Boolean) {
        if (overrideEnabled.getAndSet(enabled) != enabled) {
            logger.info(TAG, "主播放界面独立封面覆盖开关已更新为: $enabled")
            invalidateCoverCache()
        }
    }

    fun isOverrideEnabled(): Boolean = overrideEnabled.get()

    /**
     * 动态启停 AMLL into SPW 兼容模式（默认关闭，幂等可重复切换）。
     */
    fun setAmllCompatModeEnabled(enabled: Boolean) {
        if (enabled) {
            amllCompatBridge.enable(
                currentTrackId = currentTrack?.id,
                currentTrackPath = currentTrack?.path,
                overrideActive = overrideEnabled.get() && installed.get(),
            )
        } else {
            amllCompatBridge.disable(currentTrackId = currentTrack?.id)
        }
    }

    fun isAmllCompatModeEnabled(): Boolean = amllCompatBridge.isEnabled()

    fun amllCompatStatus(): AmllCompatBridge.StatusSnapshot = amllCompatBridge.currentStatus()

    fun isInstalled(): Boolean = installed.get()

    /**
     * 同一首歌曲的元数据补全通知（例如 duration 从 0 补全为真实时长、年份/曲号补全）。
     * 仅静默更新 currentTrack 快照，绝不递增 playbackEpoch，绝不触发封面重新推送或刷新动画。
     */
    fun updateCurrentTrackMetadata(mediaItem: MediaItem?) {
        if (mediaItem == null) return
        val existing = currentTrack ?: return
        if (SpwPlaybackAdapter.stableTrackIdentity(existing) == SpwPlaybackAdapter.stableTrackIdentity(mediaItem)) {
            currentTrack = mediaItem
        }
    }

    /**
     * 切歌事件通知，递增防串歌纪元令牌，记录最新曲目快照。
     * 若调用方误对同一歌曲身份重复调用，仅静默更新元数据而不触发封面重推。
     */
    fun onTrackChanged(mediaItem: MediaItem?): Long {
        val prevIdentity = SpwPlaybackAdapter.stableTrackIdentity(currentTrack)
        val nextIdentity = SpwPlaybackAdapter.stableTrackIdentity(mediaItem)
        if (currentTrack != null && mediaItem != null && prevIdentity == nextIdentity) {
            currentTrack = mediaItem
            return playbackEpoch.get()
        }
        clearLastPushedCover(closePreviousMonitorRef = true)
        val nextEpoch = playbackEpoch.incrementAndGet()
        currentTrack = mediaItem
        // 注意：切歌不会改变曲库封面映射，不递增 liveCoverRevision，避免触发歌曲列表全部可见项无意义重组
        if (amllCompatBridge.isEnabled() && mediaItem != null) {
            amllCompatBridge.onCoverStateChanged(
                trackId = mediaItem.id,
                songPath = mediaItem.path,
                clearAllCache = false,
                overrideActive = overrideEnabled.get() && installed.get(),
                reason = "track-changed",
            )
        }
        return nextEpoch
    }

    fun currentEpoch(): Long = playbackEpoch.get()

    /**
     * 在异步任务完成时校验目标曲目是否仍为当前播放曲目，防止快速切歌串歌。
     */
    fun isStillCurrentTrack(expectedEpoch: Long, trackId: String?, songPath: String?): Boolean {
        if (playbackEpoch.get() != expectedEpoch) return false
        val active = currentTrack ?: return false
        if (!trackId.isNullOrBlank() && active.id.isNotBlank() && active.id != trackId) return false
        if (!songPath.isNullOrBlank() && active.path.isNotBlank() &&
            normalizePathKey(active.path) != normalizePathKey(songPath)
        ) {
            return false
        }
        return true
    }

    /**
     * 安装宿主封面拦截 Hook。若缺少 CLASS_TRANSFORM 权限或宿主签名不匹配，安全降级并记录详细原因。
     */
    @Synchronized
    fun install(): SpwHostCoverTargets.CompatibilityReport {
        if (installed.get()) return compatibilityReport

        if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) {
            compatibilityReport = SpwHostCoverTargets.CompatibilityReport(
                spwVersion = spwVersion,
                tagParserHookReady = false,
                libraryCoverHookReady = false,
                fullScreenCoverHookReady = false,
                playbackMonitorReady = false,
                details = listOf("未获得 CLASS_TRANSFORM（类变换）权限，主播放界面封面替换未启用。请在 SPW 模组管理中授予权限。"),
            )
            logger.warn(TAG, compatibilityReport.details.first())
            return compatibilityReport
        }

        val targetsCacheFile = cacheDir?.resolve("host-cover-targets.properties")
        val targets = SpwHostCoverTargets.discover(
            spwVersion = spwVersion,
            cacheFile = targetsCacheFile,
            logger = logger,
        )
        hostClassLoader = targets.hostClassLoader
        hostSupportsMethodHookReturnOverride = targets.supportsMethodHookReturnOverride
        val report = targets.toReport()

        try {
            // Hook 1: TagParser.(String, int, int) -> ImageBitmap
            // 同样受 supportsMethodHookReturnOverride 保护：
            // 在 SPW 1.19.3 / 1.20.0 中宿主 WorkshopMethodAdvice.exit 存在 R8 优化缺陷，
            // 若在此调用 call.setResult(decoded)，宿主 PlaybackService 将收到 null，导致
            // PlaybackService.imageBitmapOwner 被置空、Windows SMTC 媒体浮窗封面丢失。
            // 跳过 Hook 1 后，未匹配/已删除曲目原生走宿主解码与 SMTC 同步，已匹配曲目由
            // pushCoverToPlaybackMonitor 统一写入 PlaybackService.imageBitmapOwner + PlaybackMonitor + updateJMTC。
            if (targets.supportsMethodHookReturnOverride) {
                targets.tagParserReadImage?.let { readImageMethod ->
                handles += WorkshopApi.hookRegistrar.hookMethod(
                    className = readImageMethod.declaringClass.name,
                    methodName = readImageMethod.name,
                    parameterTypes = readImageMethod.parameterTypes.map { it.name },
                    // 使用 priority = 35（低于默认 50），确保其他默认优先级插件（如动画封面插件的 after 观察器）
                    // 先进入调用栈并在 after 阶段拿到本插件替换后的 ImageBitmap，同时依然跳过宿主原方法冗余 IO
                    callback = object : MethodHook(priority = 35) {
                        override fun before(call: MethodHookParam) {
                            if (!installed.get() || !overrideEnabled.get() || BYPASS_COVER_HOOK.get() == true) return
                            val songPath = call.args.getOrNull(0) as? String ?: return
                            if (songPath.isBlank()) return
                            val reqWidth = (call.args.getOrNull(1) as? Int) ?: DEFAULT_DECODE_SIZE
                            val reqHeight = (call.args.getOrNull(2) as? Int) ?: DEFAULT_DECODE_SIZE

                            val matchedTrackId = currentTrack
                                ?.takeIf { normalizePathKey(it.path) == normalizePathKey(songPath) }
                                ?.id
                                ?.takeIf(String::isNotBlank)

                            val coverFile = runCatching {
                                resolver.resolve(trackId = matchedTrackId, songPath = songPath)
                            }.onFailure { error ->
                                logger.warn(TAG, "查询独立封面映射异常，回退原始封面: $songPath", error)
                            }.getOrNull() ?: run {
                                logHookMiss("readImage", songPath)
                                return
                            }

                            val decoded = decodeIndependentBitmap(coverFile, reqWidth, reqHeight) ?: run {
                                logHookMiss("readImage-decode", songPath)
                                return
                            }
                            logger.debug(
                                TAG,
                                "readImage 命中: path=$songPath matchedId=${matchedTrackId ?: "<path>"} " +
                                    "resolved=$coverFile size=${decoded.width}x${decoded.height}",
                            )
                            call.setResult(decoded)
                        }
                    },
                )
                }
            }

            // Hook 1b: TagParser.readImageToByteArray(Vri) -> byte[]
            // 仅当宿主 WorkshopMethodAdvice.exit 支持 MethodHook.setResult 返回值写回时才注册；
            // 否则跳过注册，避免 SPW 1.19.3/1.20.0 宿主 R8 缺陷导致 WorkshopApi.library.getCoverById 返回 null，
            // 破坏 SPW-Listen-Stats、SPW-island、salt-artist 等第三方插件的专辑封面加载。
            if (targets.supportsMethodHookReturnOverride) {
                targets.tagParserReadImageBytes.forEach { byteMethod ->
                runCatching {
                    val handle = WorkshopApi.hookRegistrar.hookMethod(
                        className = byteMethod.declaringClass.name,
                        methodName = byteMethod.name,
                        parameterTypes = byteMethod.parameterTypes.map { it.name },
                        callback = object : MethodHook(priority = 35) {
                            override fun before(call: MethodHookParam) {
                                if (!installed.get() || !overrideEnabled.get() || BYPASS_COVER_HOOK.get() == true) return
                                val vri = call.args.getOrNull(0) ?: return
                                val songPath = runCatching { vri.toString() }.getOrNull()
                                    ?.takeIf(String::isNotBlank) ?: return
                                val matchedTrackId = currentTrack
                                    ?.takeIf { normalizePathKey(it.path) == normalizePathKey(songPath) }
                                    ?.id
                                    ?.takeIf(String::isNotBlank)
                                val coverFile = runCatching {
                                    resolver.resolve(trackId = matchedTrackId, songPath = songPath)
                                }.onFailure { error ->
                                    logger.warn(TAG, "查询字节封面映射异常，回退原始封面: $songPath", error)
                                }.getOrNull() ?: run {
                                    logHookMiss(byteMethod.name, songPath)
                                    return
                                }
                                if (!Files.isRegularFile(coverFile)) {
                                    logHookMiss("${byteMethod.name}-missing", songPath)
                                    return
                                }
                                val bytes = if (amllCompatBridge.isEnabled()) {
                                    amllCompatBridge.loadAmllFriendlyCoverBytes(coverFile)
                                        ?: runCatching { Files.readAllBytes(coverFile) }
                                            .onFailure { logger.warn(TAG, "读取独立封面字节失败: $coverFile", it) }
                                            .getOrNull()
                                } else {
                                    runCatching { Files.readAllBytes(coverFile) }
                                        .onFailure { logger.warn(TAG, "读取独立封面字节失败: $coverFile", it) }
                                        .getOrNull()
                                }?.takeIf { it.isNotEmpty() } ?: return
                                if (byteHitLogBudget.getAndIncrement() < 60) {
                                    logger.debug(
                                        TAG,
                                        "${byteMethod.name} 命中: path=$songPath bytes=${bytes.size} " +
                                            "amllCompat=${amllCompatBridge.isEnabled()}",
                                    )
                                }
                                call.setResult(bytes)
                            }
                        },
                    )
                    handles += handle
                    byteCoverHookCount++
                }.onFailure { error ->
                    logger.warn(TAG, "注册字节封面 Hook 失败 (${byteMethod.name})，已跳过", error)
                }
                }
            }

            // Diagnostic Hook: PlaybackMonitorKt.updateImageBitmap(PlaybackMonitor, RefCountedImageBitmap[, String])
            // 兼容 SPW 1.19.x（2 参）与 SPW 1.20+（3 参，新增 sourceId）。
            // 仅在宿主出现竞态 null 封面时抑制覆盖，并记录底栏/主界面位图流状态。
            runCatching {
                val monitorKt = Class.forName(
                    "com.xuncorp.voxzen.service.PlaybackMonitorKt",
                    false,
                    targets.hostClassLoader,
                )
                val updateMethod = findUpdateImageBitmapMethod(monitorKt) ?: return@runCatching
                val handle = WorkshopApi.hookRegistrar.hookMethod(
                    className = updateMethod.declaringClass.name,
                    methodName = updateMethod.name,
                    parameterTypes = updateMethod.parameterTypes.map { it.name },
                    callback = object : MethodHook(priority = 35) {
                        override fun before(call: MethodHookParam) {
                            val bitmap = call.args.getOrNull(1)
                            val sourceId = call.args.getOrNull(2) as? String
                            val isOwnPush = PUSHING_OWN_COVER.get() == true
                            if (isOwnPush) {
                                return
                            }
                            val pushed = lastPushedCover
                            val pushedRef = pushed?.monitorRef
                            // 若宿主回调回显的正是本插件刚刚推送的同一个 RefCountedImageBitmap，直接放行且绝不再触发二次推送
                            if (bitmap != null && pushedRef != null && bitmap === pushedRef) {
                                logger.debug(
                                    "CoverPush",
                                    "[CoverPush] event=HOST_UPDATE_CALLBACK trackIdentity=${pushed.trackIdentity} " +
                                        "metadataFingerprint=${SpwPlaybackAdapter.metadataFingerprint(currentTrack)} " +
                                        "coverIdentity=${pushed.coverIdentity.shortLabel()} coverSource=HOST_ECHO " +
                                        "bitmapIdentity=${pushed.bitmapIdentity} bitmapReused=true pushReason=NONE " +
                                        "pushSkipped=true skipReason=SELF_PUSH_ECHO updateImageBitmapCalled=false",
                                )
                                return
                            }
                            if (bitmap == null && overrideEnabled.get() && currentTrack != null) {
                                val track = currentTrack
                                val coverFile = track?.let { item ->
                                    runCatching {
                                        resolver.resolve(trackId = item.id, songPath = item.path)
                                    }.getOrNull()
                                }
                                if (coverFile != null && isRefAliveForAcquire(pushedRef)) {
                                    // 宿主在启动/刷新竞态中会把已解码结果置为 null；仅当当前已推送位图仍存活时才抑制，
                                    // 防止底栏停留在已关闭/空位图上。
                                    call.setResult(Unit)
                                    if (hookMissLogBudget.getAndIncrement() < 80) {
                                        logger.debug(TAG, "抑制宿主 null 封面，保留插件位图: ${track.title}")
                                    }
                                    return
                                }
                            }
                            // 在 SPW 1.20 原生透传模式下处理宿主原生 PlaybackService.updateImageBitmap 回调：
                            // 1) 若当前曲目命中可用本地 Apple Music 缓存封面且尚未完成对应推送（或旧 monitorRef 已失效），
                            //    立即拦截本次宿主内嵌封面写入（call.setResult(Unit)），避免先闪出宿主原封面再二次刷新，
                            //    并按当前 epoch 异步推送缓存封面（若解码/推送失败则记录失败指纹并回退宿主封面）。
                            // 2) 若本插件已为当前曲目推送相同且存活的 Apple Music 封面，继续拦截迟到覆盖并仅同步 SMTC。
                            // 3) 若无缓存映射、文件缺失/损坏或 sourceId 不匹配，完整放行宿主原生内嵌封面。
                            if (!hostSupportsMethodHookReturnOverride &&
                                installed.get() && overrideEnabled.get()
                            ) {
                                val track = currentTrack
                                val epoch = playbackEpoch.get()
                                val decision = evaluateHostCoverUpdate(
                                    sourceId = sourceId,
                                    activeTrack = track,
                                    epoch = epoch,
                                    pushed = pushed,
                                )
                                when (decision.action) {
                                    HostCoverDecisionAction.ALLOW_HOST -> {
                                        logger.debug(
                                            "CoverPush",
                                            "[CoverPush] event=HOST_COVER_ALLOWED trackIdentity=${decision.trackIdentity} " +
                                                "epoch=${decision.epoch} coverIdentity=<none> reason=${decision.reason} " +
                                                "sourceId=${sourceId ?: "<none>"}",
                                        )
                                    }

                                    HostCoverDecisionAction.FALLBACK_ALLOW_HOST -> {
                                        logger.debug(
                                            "CoverPush",
                                            "[CoverPush] event=CACHE_COVER_FALLBACK trackIdentity=${decision.trackIdentity} " +
                                                "epoch=${decision.epoch} coverIdentity=${decision.coverIdentity?.shortLabel() ?: "<none>"} " +
                                                "reason=${decision.reason} sourceId=${sourceId ?: "<none>"}",
                                        )
                                    }

                                    HostCoverDecisionAction.BLOCK_HOST_ALREADY_PUSHED -> {
                                        call.setResult(Unit)
                                        coverPushSkippedCount.incrementAndGet()
                                        val resolvedIdentity = decision.coverIdentity!!
                                        val coverFile = decision.coverFile!!
                                        logger.debug(
                                            "CoverPush",
                                            "[CoverPush] event=CACHE_COVER_PUSH_SKIPPED trackIdentity=${decision.trackIdentity} " +
                                                "epoch=${decision.epoch} metadataFingerprint=${SpwPlaybackAdapter.metadataFingerprint(track)} " +
                                                "coverIdentity=${resolvedIdentity.shortLabel()} coverSource=HOST_LATE_ORIGINAL " +
                                                "bitmapIdentity=${pushed?.bitmapIdentity ?: "<reused>"} bitmapReused=true " +
                                                "pushReason=SUPPRESS_HOST_OVERWRITE pushSkipped=true " +
                                                "skipReason=${decision.reason} updateImageBitmapCalled=false",
                                        )
                                        scheduleSmtcOwnerRestoreOnly(
                                            coverFile = coverFile,
                                            expectedEpoch = decision.epoch,
                                            expectedTrackId = track?.id,
                                            expectedTrackIdentity = decision.trackIdentity,
                                            expectedCoverIdentity = resolvedIdentity,
                                        )
                                        return
                                    }

                                    HostCoverDecisionAction.BLOCK_HOST_AND_PUSH_CACHE -> {
                                        call.setResult(Unit)
                                        val resolvedIdentity = decision.coverIdentity!!
                                        val coverFile = decision.coverFile!!
                                        logger.debug(
                                            "CoverPush",
                                            "[CoverPush] event=HOST_COVER_BLOCKED_CACHE_HIT trackIdentity=${decision.trackIdentity} " +
                                                "epoch=${decision.epoch} metadataFingerprint=${SpwPlaybackAdapter.metadataFingerprint(track)} " +
                                                "coverIdentity=${resolvedIdentity.shortLabel()} coverSource=APPLE_MUSIC_CACHE " +
                                                "reason=${decision.reason} sourceId=${sourceId ?: "<none>"}",
                                        )
                                        schedulePlaybackCoverAndSmtcSync(
                                            coverFile = coverFile,
                                            expectedEpoch = decision.epoch,
                                            expectedTrackId = track?.id,
                                            expectedTrackIdentity = decision.trackIdentity,
                                            expectedCoverIdentity = resolvedIdentity,
                                            pushReason = decision.reason,
                                        )
                                        return
                                    }
                                }
                            }
                            if (hookMissLogBudget.getAndIncrement() < 80) {
                                val closedFlag = bitmap?.let { ref ->
                                    runCatching {
                                        ref.javaClass.declaredMethods
                                            .firstOrNull { it.name.startsWith("isClosed") && it.parameterCount == 0 }
                                            ?.apply { trySetAccessible() }
                                            ?.invoke(ref)
                                    }.getOrNull()
                                }
                                logger.debug(
                                    TAG,
                                    "PlaybackMonitor.updateImageBitmap(${updateMethod.parameterCount}p): " +
                                        "bitmap=${bitmap?.javaClass?.simpleName ?: "null"} " +
                                        "sourceId=${sourceId ?: "<none>"} closed=$closedFlag",
                                )
                            }
                        }
                    },
                )
                handles += handle
            }.onFailure { error ->
                logger.debug(TAG, "PlaybackMonitor.updateImageBitmap 诊断 Hook 未启用: ${error.message}")
            }

            // Hook 2: WorkshopApi.library.getCoverById(String) -> CompletionStage<ByteArray?>
            // 同样受 supportsMethodHookReturnOverride 保护：若宿主无法写回 MethodHook 返回值，
            // 必须放行原生 getCoverById，确保所有第三方插件能正常读取专辑封面。
            if (targets.supportsMethodHookReturnOverride) {
                targets.libraryGetCoverById?.let { getCoverMethod ->
                handles += WorkshopApi.hookRegistrar.hookMethod(
                    className = getCoverMethod.declaringClass.name,
                    methodName = getCoverMethod.name,
                    parameterTypes = listOf(String::class.java.name),
                    callback = object : MethodHook(priority = 35) {
                        override fun before(call: MethodHookParam) {
                            if (!installed.get() || !overrideEnabled.get() || BYPASS_COVER_HOOK.get() == true) return
                            if (amllCompatBridge.isEnabled()) return
                            val trackId = call.args.getOrNull(0) as? String ?: return
                            if (trackId.isBlank()) return

                            val matchedPath = currentTrack
                                ?.takeIf { it.id == trackId }
                                ?.path
                                ?.takeIf(String::isNotBlank)

                            val coverFile = runCatching {
                                resolver.resolve(trackId = trackId, songPath = matchedPath)
                            }.getOrNull() ?: run {
                                logHookMiss("getCoverById", trackId)
                                return
                            }

                            if (!Files.isRegularFile(coverFile)) return
                            val bytes = runCatching { Files.readAllBytes(coverFile) }
                                .onFailure { logger.warn(TAG, "读取独立封面字节失败: $coverFile", it) }
                                .getOrNull()
                                ?.takeIf { it.isNotEmpty() } ?: return

                            logger.debug(TAG, "getCoverById 命中: trackId=$trackId resolved=$coverFile bytes=${bytes.size}")
                            call.setResult(CompletableFuture.completedFuture<ByteArray?>(bytes))
                        }
                    },
                )
                }
            }

            // Hook 3: 曲库歌曲列表 / 搜索列表 / 歌单列表 / 专辑卡片 / 专辑详情头图 (AudioCoverImage)
            // - TrackItem 调用 AudioCoverImage 时省略了 contentScale（defaultMask=16），SPW WorkshopUiHookTransformer
            //   会在 defaultMask!=0 时跳过 replaceComposable，但会无条件执行 afterComposable；
            //   且 TrackItem 中 AudioCoverImage 位于 Box 内，因此对 TrackItem 注册 afterComposable，
            //   使用完全相同的 48.dp + 4.dp 圆角裁切 modifier 像素级覆盖绘制插件封面，未匹配/解码中零额外绘制。
            // - AlbumCover 与 AlbumContentScreen 显式传参（defaultMask=0），使用 replaceComposable 替换绘制。
            val audioCoverImageMethod = targets.audioCoverImageMethod
            val audioCoverGetVriMethod = targets.audioCoverGetVriMethod
            if (audioCoverImageMethod != null && audioCoverGetVriMethod != null) {
                targets.listCoverCallSites.forEach { site ->
                    runCatching {
                        val isTrackItem = site.role == ROLE_TRACK_ITEM
                        val handle = if (isTrackItem) {
                            WorkshopApi.hookRegistrar.afterComposable(
                                className = site.ownerClass,
                                methodName = site.methodName,
                                inClass = site.callerClass,
                                parameterTypes = null,
                                priority = 35,
                                content = object : ComposableHook() {
                                    @Composable
                                    override fun Content(call: UiHookCall) {
                                        RenderTrackItemCoverOverlay(
                                            call = call,
                                            site = site,
                                            audioCoverGetVriMethod = audioCoverGetVriMethod,
                                        )
                                    }
                                },
                            )
                        } else {
                            WorkshopApi.hookRegistrar.replaceComposable(
                                className = site.ownerClass,
                                methodName = site.methodName,
                                inClass = site.callerClass,
                                parameterTypes = null,
                                priority = 35,
                                content = object : ComposableHook() {
                                    @Composable
                                    override fun Content(call: UiHookCall) {
                                        RenderListOrAlbumCover(
                                            call = call,
                                            site = site,
                                            audioCoverImageMethod = audioCoverImageMethod,
                                            audioCoverGetVriMethod = audioCoverGetVriMethod,
                                        )
                                    }
                                },
                            )
                        }
                        handles += handle
                        listCoverHookCount++
                    }.onFailure { error ->
                        logger.warn(TAG, "注册列表/专辑封面 Hook 失败 (${site.role})，已跳过", error)
                    }
                }
            }

            installed.set(handles.isNotEmpty())
            compatibilityReport = report
            bumpLiveCoverRevisionOnUiThread()
            invalidateHostCompositions()
            if (amllCompatBridge.isEnabled()) {
                amllCompatBridge.onCoverStateChanged(
                    trackId = currentTrack?.id,
                    songPath = currentTrack?.path,
                    clearAllCache = true,
                    overrideActive = overrideEnabled.get(),
                    reason = "adapter-installed",
                )
            }
            logger.info(
                TAG,
                "主播放界面封面集成安装完成 (共注册 ${handles.size} 个 Hook，其中字节封面 Hook $byteCoverHookCount 个，列表/专辑 UI Hook $listCoverHookCount 个): " +
                    report.details.joinToString("; "),
            )
            return compatibilityReport
        } catch (error: Throwable) {
            logger.error(TAG, "安装主界面封面 Hook 失败，正在执行原子回滚", error)
            uninstallHooks()
            compatibilityReport = report.copy(
                tagParserHookReady = false,
                libraryCoverHookReady = false,
                fullScreenCoverHookReady = false,
                details = report.details + "Hook 注册异常已安全回滚: ${error.message}",
            )
            return compatibilityReport
        }
    }

    /**
     * 绕过插件自身的覆盖 Hook，读取音频文件真实的原始内嵌封面字节（用于对比预览与存在性检测）。
     */
    fun readOriginalEmbeddedCover(trackId: String): CompletionStage<ByteArray?> {
        if (trackId.isBlank() || !WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ)) {
            return CompletableFuture.completedFuture(null)
        }
        val cleanId = trackId.trim()
        BYPASS_COVER_HOOK.set(true)
        enterTrackBypass(cleanId)
        return try {
            WorkshopApi.library.getCoverById(cleanId).whenComplete { _, _ ->
                exitTrackBypass(cleanId)
            }
        } catch (t: Throwable) {
            exitTrackBypass(cleanId)
            throw t
        } finally {
            BYPASS_COVER_HOOK.remove()
        }
    }

    /**
     * 当封面映射发生新增、替换或删除时调用，清理位图缓存并通知界面刷新。
     */
    fun invalidateCoverCache() {
        synchronized(bitmapCache) {
            bitmapCache.clear()
        }
        synchronized(listThumbnailCache) {
            listThumbnailCache.clear()
            listThumbnailFastRead.clear()
        }
        clearLastPushedCover(closePreviousMonitorRef = false)
        coverHashCache.clear()
        failedCoverIdentities.clear()
        inFlightListDecodes.clear()
        liveCoverRevision++
        requestHostCoverRefresh(pushReason = "COVER_CACHE_INVALIDATED", forcePush = true)
        amllCompatBridge.onCoverStateChanged(
            trackId = currentTrack?.id,
            songPath = currentTrack?.path,
            clearAllCache = true,
            overrideActive = overrideEnabled.get() && installed.get(),
            reason = "cover-cache-invalidated",
        )
    }

    /**
     * 曲库同步完成后调用，通知已渲染的列表/专辑缩略图组件按最新专辑键重新求值。
     */
    fun notifyLibraryMappingsSynced() {
        liveCoverRevision++
        amllCompatBridge.onCoverStateChanged(
            trackId = currentTrack?.id,
            songPath = currentTrack?.path,
            clearAllCache = false,
            overrideActive = overrideEnabled.get() && installed.get(),
            reason = "library-mappings-synced",
        )
    }

    /**
     * 请求宿主重新解码当前播放封面（切歌稳定、映射变更、启停插件时调用）。
     * 若当前曲目已有独立封面，经 (trackIdentity, coverIdentity) 严格去重后推入 PlaybackMonitor 状态流；
     * 若当前曲目无独立封面或覆盖关闭，则清空已推送状态并回退到宿主原生封面刷新。
     */
    fun requestHostCoverRefresh(
        pushReason: String = "HOST_COVER_REFRESH",
        forcePush: Boolean = false,
    ) {
        if (!overrideEnabled.get()) {
            clearLastPushedCover(closePreviousMonitorRef = true)
            refreshHostCurrentCover()
            return
        }
        val track = currentTrack
        val coverFile = track?.let { item ->
            runCatching { resolver.resolve(trackId = item.id, songPath = item.path) }.getOrNull()
        }
        if (coverFile != null && pushCoverToPlaybackMonitor(coverFile, pushReason = pushReason, forcePush = forcePush)) {
            return
        }
        clearLastPushedCover(closePreviousMonitorRef = true)
        refreshHostCurrentCover()
    }

    internal fun resolveCoverIdentity(coverFile: Path): CoverIdentity? {
        if (!isCacheFileUsable(coverFile)) return null
        val normalized = coverFile.toAbsolutePath().normalize().toString()
        val mtime = runCatching { Files.getLastModifiedTime(coverFile).toMillis() }.getOrDefault(0L)
        val size = runCatching { Files.size(coverFile) }.getOrDefault(0L)
        if (size <= 0L) return null
        val hashKey = "$normalized|$mtime|$size"
        val sha256 = coverHashCache[hashKey] ?: run {
            val computed = runCatching { TrackIdentity.fileSha256Hex(coverFile) }.getOrDefault("")
            if (coverHashCache.size > MAX_COVER_HASH_CACHE) {
                coverHashCache.clear()
            }
            if (computed.isNotBlank()) {
                coverHashCache[hashKey] = computed
            }
            computed
        }
        return CoverIdentity(
            normalizedPath = normalized,
            lastModifiedMillis = mtime,
            fileSizeBytes = size,
            contentSha256 = sha256,
        )
    }

    private fun isCacheFileUsable(coverFile: Path): Boolean =
        runCatching {
            Files.isRegularFile(coverFile) &&
                Files.isReadable(coverFile) &&
                Files.size(coverFile) > 0L
        }.getOrDefault(false)

    private fun coverFailureKey(coverIdentity: CoverIdentity): String =
        "${coverIdentity.normalizedPath}|${coverIdentity.lastModifiedMillis}|${coverIdentity.fileSizeBytes}"

    internal fun markCoverDecodeFailed(coverIdentity: CoverIdentity) {
        if (failedCoverIdentities.size >= MAX_FAILED_COVER_IDENTITIES) {
            failedCoverIdentities.clear()
        }
        failedCoverIdentities.add(coverFailureKey(coverIdentity))
    }

    internal fun evaluateHostCoverUpdate(
        sourceId: String?,
        activeTrack: MediaItem?,
        epoch: Long,
        pushed: PushedCoverState? = lastPushedCover,
    ): HostCoverDecision {
        if (activeTrack == null) {
            return HostCoverDecision(
                action = HostCoverDecisionAction.ALLOW_HOST,
                reason = "NO_ACTIVE_TRACK",
                trackIdentity = "<none>",
                epoch = epoch,
            )
        }
        val trackIdentity = SpwPlaybackAdapter.stableTrackIdentity(activeTrack)
        if (!sourceId.isNullOrBlank() && activeTrack.id.isNotBlank() && sourceId != activeTrack.id) {
            return HostCoverDecision(
                action = HostCoverDecisionAction.ALLOW_HOST,
                reason = "SOURCE_ID_MISMATCH",
                trackIdentity = trackIdentity,
                epoch = epoch,
            )
        }
        val coverFile = runCatching {
            resolver.resolve(trackId = activeTrack.id, songPath = activeTrack.path)
        }.getOrNull() ?: return HostCoverDecision(
            action = HostCoverDecisionAction.ALLOW_HOST,
            reason = "NO_CACHE_MAPPING",
            trackIdentity = trackIdentity,
            epoch = epoch,
        )
        val resolvedIdentity = resolveCoverIdentity(coverFile) ?: return HostCoverDecision(
            action = HostCoverDecisionAction.FALLBACK_ALLOW_HOST,
            reason = "CACHE_FILE_MISSING_OR_UNREADABLE",
            trackIdentity = trackIdentity,
            epoch = epoch,
            coverFile = coverFile,
        )
        if (failedCoverIdentities.contains(coverFailureKey(resolvedIdentity))) {
            return HostCoverDecision(
                action = HostCoverDecisionAction.FALLBACK_ALLOW_HOST,
                reason = "PREVIOUSLY_FAILED_DECODE",
                trackIdentity = trackIdentity,
                epoch = epoch,
                coverFile = coverFile,
                coverIdentity = resolvedIdentity,
            )
        }
        val pushedRef = pushed?.monitorRef
        val alreadyPushedSameAlive = pushed != null &&
            pushed.trackIdentity == trackIdentity &&
            pushed.coverIdentity.hasSameContent(resolvedIdentity) &&
            isRefAliveForAcquire(pushedRef)
        if (alreadyPushedSameAlive) {
            return HostCoverDecision(
                action = HostCoverDecisionAction.BLOCK_HOST_ALREADY_PUSHED,
                reason = "ALREADY_PUSHED_SAME_COVER",
                trackIdentity = trackIdentity,
                epoch = epoch,
                coverFile = coverFile,
                coverIdentity = resolvedIdentity,
            )
        }
        val pushReason = if (pushedRef != null && !isRefAliveForAcquire(pushedRef)) {
            "REBUILD_CLOSED_MONITOR_REF"
        } else {
            "HOST_CALLBACK_FIRST_SYNC"
        }
        return HostCoverDecision(
            action = HostCoverDecisionAction.BLOCK_HOST_AND_PUSH_CACHE,
            reason = pushReason,
            trackIdentity = trackIdentity,
            epoch = epoch,
            coverFile = coverFile,
            coverIdentity = resolvedIdentity,
        )
    }

    internal fun shouldSkipDuplicatePush(
        trackIdentity: String,
        coverIdentity: CoverIdentity,
        forcePush: Boolean,
    ): Boolean {
        if (forcePush) return false
        val prev = lastPushedCover ?: return false
        if (prev.trackIdentity != trackIdentity) return false
        if (!prev.coverIdentity.hasSameContent(coverIdentity)) return false
        // 严格校验 monitorRef 是否仍可用于 acquire()（必须同时满足 !closed && !closeRequested）；
        // 若已被宿主关闭或标记 closeRequested，严禁跳过，必须重建开放位图防止冷启动底栏空白。
        return isRefAliveForAcquire(prev.monitorRef)
    }

    internal fun recordPushedCoverForTest(
        trackIdentity: String,
        coverIdentity: CoverIdentity,
        refToken: Any = Object(),
    ) {
        synchronized(coverPushLock) {
            lastPushedCover = PushedCoverState(
                trackIdentity = trackIdentity,
                coverIdentity = coverIdentity,
                bitmapIdentity = "ref@${Integer.toHexString(System.identityHashCode(refToken))}",
                monitorRef = refToken,
            )
        }
    }

    internal fun isRefAliveForAcquire(ref: Any?): Boolean {
        if (ref == null) return false
        val closedByMethod = runCatching {
            val closedMethod = ref.javaClass.declaredMethods
                .firstOrNull { it.name.startsWith("isClosed") && it.parameterCount == 0 }
                ?.apply { trySetAccessible() }
            (closedMethod?.invoke(ref) as? Boolean) == true
        }.getOrDefault(false)
        if (closedByMethod) return false

        val closeRequested = runCatching {
            val field = ref.javaClass.declaredFields
                .firstOrNull { it.name == "closeRequested" && it.type == Boolean::class.javaPrimitiveType }
                ?.apply { trySetAccessible() }
            field?.getBoolean(ref) == true
        }.getOrDefault(false)
        return !closeRequested
    }

    private fun clearLastPushedCover(closePreviousMonitorRef: Boolean) {
        val oldRef = synchronized(coverPushLock) {
            val prev = lastPushedCover
            lastPushedCover = null
            prev?.monitorRef
        }
        if (closePreviousMonitorRef && oldRef is AutoCloseable) {
            runCatching { oldRef.close() }
        }
    }

    private fun createHostRefCountedBitmap(
        loader: ClassLoader,
        coverFile: Path,
    ): Pair<Any, Class<*>>? {
        val bitmap = decodeIndependentBitmap(coverFile, DEFAULT_DECODE_SIZE, DEFAULT_DECODE_SIZE)
            ?: return null
        val imageBitmapClass = Class.forName("androidx.compose.ui.graphics.ImageBitmap", false, loader)
        val skiaAsset = Class.forName("androidx.compose.ui.graphics.SkiaImageAsset_skikoKt", false, loader)
        val skiaBitmap = skiaAsset.getMethod("asSkiaBitmap", imageBitmapClass).invoke(null, bitmap)
        val refClass = Class.forName("com.xuncorp.voxzen.image.RefCountedImageBitmap", false, loader)
        val ctor = refClass.declaredConstructors.firstOrNull { it.parameterCount == 1 } ?: return null
        ctor.trySetAccessible()
        return ctor.newInstance(skiaBitmap) to refClass
    }

    /**
     * 直接把插件封面推入宿主 PlaybackMonitor 的 imageBitmap SharedFlow，并同步 PlaybackService 与 Windows SMTC。
     *
     * 关键生命周期设计：
     * - 为 PlaybackMonitor（主播放页 + 底部栏）与 PlaybackService.imageBitmapOwner（Windows SMTC）
     *   分别构造独立的 RefCountedImageBitmap（monitorRef 与 serviceRef，均复用内存缩放 BufferedImage，零额外磁盘 I/O）：
     *   即使宿主冷启动晚到的 PlaybackService.updateImageBitmap 关闭了 serviceRef，PlaybackMonitor 持有的 monitorRef
     *   仍保持 100% 开放有效（closed=false, closeRequested=false），彻底杜绝冷启动底栏空白封面；
     * - 内置 (trackIdentity, coverIdentity, monitorRef存活) 强去重，避免同曲同图重复触发切换动画。
     */
    private fun pushCoverToPlaybackMonitor(
        coverFile: Path,
        pushReason: String = "NEW_COVER_RESOURCE",
        forcePush: Boolean = false,
    ): Boolean {
        val loader = hostClassLoader ?: return false
        val track = currentTrack
        val trackIdentity = SpwPlaybackAdapter.stableTrackIdentity(track)
        val metaFp = SpwPlaybackAdapter.metadataFingerprint(track)
        val coverIdentity = resolveCoverIdentity(coverFile) ?: return false

        synchronized(coverPushLock) {
            if (shouldSkipDuplicatePush(trackIdentity, coverIdentity, forcePush)) {
                coverPushSkippedCount.incrementAndGet()
                val prevBitmapId = lastPushedCover?.bitmapIdentity ?: "<reused>"
                logger.debug(
                    "CoverPush",
                    "[CoverPush] event=CACHE_COVER_PUSH_SKIPPED trackIdentity=$trackIdentity epoch=${playbackEpoch.get()} " +
                        "metadataFingerprint=$metaFp coverIdentity=${coverIdentity.shortLabel()} coverSource=APPLE_MUSIC_CACHE " +
                        "bitmapIdentity=$prevBitmapId bitmapReused=true pushReason=$pushReason " +
                        "pushSkipped=true skipReason=SAME_TRACK_AND_SAME_COVER updateImageBitmapCalled=false",
                )
                return true
            }

            return runCatching {
                val (monitorRef, refClass) = createHostRefCountedBitmap(loader, coverFile) ?: return false
                val serviceRef = createHostRefCountedBitmap(loader, coverFile)?.first
                val bitmapIdentity = "ref@${Integer.toHexString(System.identityHashCode(monitorRef))}"
                val monitorClass = Class.forName("com.xuncorp.voxzen.service.PlaybackMonitor", false, loader)
                val monitor = monitorClass.getField("INSTANCE").get(null)
                val monitorKt = Class.forName("com.xuncorp.voxzen.service.PlaybackMonitorKt", false, loader)
                val update = findUpdateImageBitmapMethod(monitorKt) ?: return false
                // 1. 使用独立的 serviceRef 同步宿主 PlaybackService.imageBitmapOwner（供 Windows SMTC 读取），
                //    与 monitorRef 所有权完全隔离，防止宿主晚到 updateImageBitmap 关闭 monitorRef。
                val serviceUpdated = serviceRef != null && syncPlaybackServiceImageBitmapOwner(loader, serviceRef)
                // 2. SPW 1.20+ 在更新 PlaybackMonitor 位图前通知共享缩放缓存刷新底图源
                runCatching {
                    val cacheKt = Class.forName("com.xuncorp.voxzen.image.ScaledImageBitmapCacheKt", false, loader)
                    val sharedCache = cacheKt.getMethod("getSharedScaledImageBitmapCache").invoke(null)
                    if (sharedCache != null) {
                        sharedCache.javaClass.getMethod("onSourceChanged", refClass).invoke(sharedCache, monitorRef)
                    }
                }
                // 3. 推送独立的 monitorRef 到 PlaybackMonitor（主播放页 + 底部播放器栏）
                update.trySetAccessible()
                PUSHING_OWN_COVER.set(true)
                try {
                    if (update.parameterCount == 3) {
                        update.invoke(null, monitor, monitorRef, track?.id)
                    } else {
                        update.invoke(null, monitor, monitorRef)
                    }
                } finally {
                    PUSHING_OWN_COVER.remove()
                }
                val previousMonitorRef = lastPushedCover?.monitorRef
                lastPushedCover = PushedCoverState(
                    trackIdentity = trackIdentity,
                    coverIdentity = coverIdentity,
                    bitmapIdentity = bitmapIdentity,
                    monitorRef = monitorRef,
                )
                // 安全释放上一首/上一版被替换掉的 monitorRef（宿主引用计数归零后自动销毁原生 Skia 内存）
                if (previousMonitorRef != null && previousMonitorRef !== monitorRef && previousMonitorRef is AutoCloseable) {
                    runCatching { previousMonitorRef.close() }
                }
                coverPushExecutionCount.incrementAndGet()
                // 4. 异步触发宿主原生 PlaybackService.updateJMTC(mediaItem) 同步更新 Windows 系统媒体控制界面 (SMTC)
                if (serviceUpdated) {
                    triggerPlaybackServiceJmtcUpdateAsync(
                        loader = loader,
                        expectedEpoch = playbackEpoch.get(),
                        expectedTrackId = track?.id,
                        coverFile = coverFile,
                    )
                }
                logger.debug(
                    "CoverPush",
                    "[CoverPush] event=CACHE_COVER_PUSH trackIdentity=$trackIdentity epoch=${playbackEpoch.get()} " +
                        "metadataFingerprint=$metaFp coverIdentity=${coverIdentity.shortLabel()} coverSource=APPLE_MUSIC_CACHE " +
                        "bitmapIdentity=$bitmapIdentity bitmapReused=false pushReason=$pushReason " +
                        "pushSkipped=false skipReason=NONE serviceSynced=$serviceUpdated updateImageBitmapCalled=true",
                )
                true
            }.onFailure { error ->
                logger.warn(TAG, "直接推送封面到 PlaybackMonitor 失败，回退宿主刷新", error)
            }.getOrDefault(false)
        }
    }

    private fun schedulePlaybackCoverAndSmtcSync(
        coverFile: Path,
        expectedEpoch: Long,
        expectedTrackId: String?,
        expectedTrackIdentity: String,
        expectedCoverIdentity: CoverIdentity,
        pushReason: String,
    ) {
        runCatching {
            smtcSyncExecutor.execute {
                executeScheduledCacheCoverPush(
                    coverFile = coverFile,
                    expectedEpoch = expectedEpoch,
                    expectedTrackId = expectedTrackId,
                    expectedTrackIdentity = expectedTrackIdentity,
                    expectedCoverIdentity = expectedCoverIdentity,
                    pushReason = pushReason,
                    requireInstalled = true,
                )
            }
        }
    }

    internal fun executeScheduledCacheCoverPush(
        coverFile: Path,
        expectedEpoch: Long,
        expectedTrackId: String?,
        expectedTrackIdentity: String,
        expectedCoverIdentity: CoverIdentity,
        pushReason: String,
        requireInstalled: Boolean = false,
        pushAction: () -> Boolean = {
            pushCoverToPlaybackMonitor(coverFile, pushReason = pushReason, forcePush = false)
        },
        fallbackAction: () -> Unit = { refreshHostCurrentCover() },
    ): Boolean {
        if ((requireInstalled && !installed.get()) || !overrideEnabled.get()) return false
        val currentEpoch = playbackEpoch.get()
        if (currentEpoch != expectedEpoch) {
            logger.debug(
                "CoverPush",
                "[CoverPush] event=STALE_EPOCH_IGNORED trackIdentity=$expectedTrackIdentity " +
                    "expectedEpoch=$expectedEpoch currentEpoch=$currentEpoch " +
                    "coverIdentity=${expectedCoverIdentity.shortLabel()} reason=$pushReason",
            )
            return false
        }
        val active = currentTrack
        if (!expectedTrackId.isNullOrBlank() && active != null &&
            active.id.isNotBlank() && active.id != expectedTrackId
        ) {
            logger.debug(
                "CoverPush",
                "[CoverPush] event=STALE_EPOCH_IGNORED trackIdentity=$expectedTrackIdentity " +
                    "expectedEpoch=$expectedEpoch currentEpoch=$currentEpoch " +
                    "coverIdentity=${expectedCoverIdentity.shortLabel()} reason=TRACK_ID_CHANGED",
            )
            return false
        }
        val pushedOk = runCatching { pushAction() }.getOrDefault(false)
        if (!pushedOk && playbackEpoch.get() == expectedEpoch) {
            markCoverDecodeFailed(expectedCoverIdentity)
            logger.debug(
                "CoverPush",
                "[CoverPush] event=CACHE_COVER_FALLBACK trackIdentity=$expectedTrackIdentity " +
                    "epoch=$expectedEpoch coverIdentity=${expectedCoverIdentity.shortLabel()} " +
                    "reason=CACHE_PUSH_FAILED",
            )
            runCatching { fallbackAction() }
        }
        return pushedOk
    }

    /**
     * 仅恢复宿主 PlaybackService.imageBitmapOwner 并同步 Windows SMTC，
     * 绝不再次调用 PlaybackMonitor.updateImageBitmap，从而在阻止底栏重复切歌动画的同时确保 SMTC 显示 Apple Music 封面。
     */
    private fun scheduleSmtcOwnerRestoreOnly(
        coverFile: Path,
        expectedEpoch: Long,
        expectedTrackId: String?,
        expectedTrackIdentity: String,
        expectedCoverIdentity: CoverIdentity,
    ) {
        val loader = hostClassLoader ?: return
        runCatching {
            smtcSyncExecutor.execute {
                if (!installed.get() || !overrideEnabled.get()) return@execute
                val currentEpoch = playbackEpoch.get()
                if (currentEpoch != expectedEpoch) {
                    logger.debug(
                        "CoverPush",
                        "[CoverPush] event=STALE_EPOCH_IGNORED trackIdentity=$expectedTrackIdentity " +
                            "expectedEpoch=$expectedEpoch currentEpoch=$currentEpoch " +
                            "coverIdentity=${expectedCoverIdentity.shortLabel()} reason=SMTC_RESTORE_STALE",
                    )
                    return@execute
                }
                val active = currentTrack
                if (SpwPlaybackAdapter.stableTrackIdentity(active) != expectedTrackIdentity) return@execute
                val pushed = lastPushedCover ?: return@execute
                if (pushed.trackIdentity != expectedTrackIdentity ||
                    !pushed.coverIdentity.hasSameContent(expectedCoverIdentity)
                ) {
                    return@execute
                }
                val (smtcRef, _) = createHostRefCountedBitmap(loader, coverFile) ?: return@execute
                if (syncPlaybackServiceImageBitmapOwner(loader, smtcRef)) {
                    triggerPlaybackServiceJmtcUpdateAsync(
                        loader = loader,
                        expectedEpoch = expectedEpoch,
                        expectedTrackId = expectedTrackId,
                        coverFile = coverFile,
                    )
                }
            }
        }
    }

    /**
     * 在宿主 PlaybackService.imageBitmapOwnerLock 保护下，将新的 RefCountedImageBitmap 写入
     * PlaybackService.imageBitmapOwner，并安全关闭旧 owner（引用计数归零后由宿主自动释放底层 Skia 内存）。
     */
    private fun syncPlaybackServiceImageBitmapOwner(loader: ClassLoader, newOwner: Any): Boolean =
        runCatching {
            val service = resolvePlaybackServiceInstance(loader) ?: return false
            val serviceClass = service.javaClass
            val lockField = serviceClass.getDeclaredField("imageBitmapOwnerLock").apply { trySetAccessible() }
            val ownerField = serviceClass.getDeclaredField("imageBitmapOwner").apply { trySetAccessible() }
            val lock = lockField.get(service) ?: service
            val oldOwner: Any?
            synchronized(lock) {
                oldOwner = ownerField.get(service)
                if (oldOwner === newOwner) return true
                ownerField.set(service, newOwner)
            }
            if (oldOwner is AutoCloseable) {
                runCatching { oldOwner.close() }
            }
            true
        }.onFailure { err ->
            logger.debug(TAG, "同步 PlaybackService.imageBitmapOwner 跳过: ${err.message}")
        }.getOrDefault(false)

    /**
     * 异步触发宿主 PlaybackService.updateJMTC(currentPiscesMediaItem)，通过宿主原生的
     * JmtcCoverFileCache + JmtcManager 将当前 Apple Music 封面安全写入本地缓存文件并推送到 Windows SMTC。
     */
    private fun triggerPlaybackServiceJmtcUpdateAsync(
        loader: ClassLoader,
        expectedEpoch: Long,
        expectedTrackId: String?,
        coverFile: Path,
    ) {
        runCatching {
            smtcSyncExecutor.execute {
                if (!installed.get() || !overrideEnabled.get()) return@execute
                if (playbackEpoch.get() != expectedEpoch) return@execute
                runCatching {
                    val service = resolvePlaybackServiceInstance(loader) ?: return@runCatching
                    val monitorClass = Class.forName("com.xuncorp.voxzen.service.PlaybackMonitor", false, loader)
                    val monitor = monitorClass.getField("INSTANCE").get(null)
                    val mediaItemFlow = monitorClass.getMethod("getMediaItem").invoke(monitor) ?: return@runCatching
                    val stateFlowClass = Class.forName("kotlinx.coroutines.flow.StateFlow", false, loader)
                    val piscesMediaItem = stateFlowClass.getMethod("getValue").invoke(mediaItemFlow)
                        ?: return@runCatching

                    val piscesClass = Class.forName("com.xuncorp.pisces.PiscesMediaItem", false, loader)
                    val updateJmtcMethod = service.javaClass.declaredMethods.firstOrNull { method ->
                        method.name == "updateJMTC" &&
                            method.parameterCount == 2 &&
                            method.parameterTypes[0].isAssignableFrom(piscesClass) &&
                            Continuation::class.java.isAssignableFrom(method.parameterTypes[1])
                    } ?: return@runCatching
                    updateJmtcMethod.trySetAccessible()

                    val continuation = object : Continuation<Unit> {
                        override val context: CoroutineContext = Dispatchers.IO
                        override fun resumeWith(result: Result<Unit>) {
                            result.onFailure { err ->
                                logger.debug(TAG, "宿主 updateJMTC 异步执行失败: ${err.message}")
                            }
                        }
                    }
                    updateJmtcMethod.invoke(service, piscesMediaItem, continuation)
                    logger.debug(
                        TAG,
                        "已触发宿主 updateJMTC 同步 Windows SMTC 封面 (trackId=${expectedTrackId ?: "<none>"}): ${coverFile.fileName}",
                    )
                }.onFailure { err ->
                    logger.debug(TAG, "触发宿主 updateJMTC 跳过: ${err.message}")
                }
            }
        }
    }

    private fun resolvePlaybackServiceInstance(loader: ClassLoader): Any? =
        runCatching {
            val controllerClass = Class.forName("com.xuncorp.voxzen.service.PlaybackController", false, loader)
            val controller = controllerClass.getField("INSTANCE").get(null)
            val getter = controllerClass.declaredMethods.firstOrNull { method ->
                method.parameterCount == 0 &&
                    method.returnType.name == "com.xuncorp.voxzen.service.PlaybackService"
            } ?: return null
            getter.trySetAccessible()
            getter.invoke(controller)
        }.getOrNull()

    /**
     * 请求宿主重新解码当前播放封面。
     *
     * 宿主 PlaybackController.INSTANCE.refreshCurrentCover() 是 1.19.3 的公开入口，
     * 会异步触发 PlaybackService.updateImageBitmap -> TagParser.readImage 或原始封面回退。
     * 反射失败时仅记录日志，不影响插件其它功能。
     */
    private fun refreshHostCurrentCover() {
        val loader = hostClassLoader
            ?: runCatching { WorkshopApi.instance.javaClass.classLoader }.getOrNull()
            ?: return
        runCatching {
            val controller = Class.forName("com.xuncorp.voxzen.service.PlaybackController", false, loader)
            val instance = controller.getField("INSTANCE").get(null)
            controller.getMethod("refreshCurrentCover").invoke(instance)
            logger.debug(TAG, "已请求宿主刷新当前播放封面")
        }.onFailure { error ->
            logger.debug(TAG, "宿主当前封面刷新不可用: ${error.message}")
        }
    }

    private fun logHookMiss(kind: String, path: String) {
        val index = hookMissLogBudget.getAndIncrement()
        if (index < 40) {
            logger.debug(TAG, "$kind 未命中封面映射: path=$path")
        }
    }

    @Composable
    private fun RenderTrackItemCoverOverlay(
        call: UiHookCall,
        site: SpwHostCoverTargets.ListCoverCallSite,
        audioCoverGetVriMethod: Method,
    ) {
        val revision = liveCoverRevision
        val audioCover = call.arguments.getOrNull(0)
        val songPath = remember(audioCover) {
            extractAudioCoverPath(audioCover, audioCoverGetVriMethod)
        }
        val resolvedFile = remember(songPath, revision) {
            resolveListCoverFile(songPath = songPath, preferThumbnail = true)
        }
        val entryCounter = listEntryLogBudgetByCategory.computeIfAbsent(site.role) { AtomicInteger(0) }
        if (entryCounter.getAndIncrement() < 12) {
            logger.debug(
                TAG,
                "TrackItemCoverOverlay(${site.role}): args=${call.arguments.size} " +
                    "path=$songPath resolved=${resolvedFile?.path?.fileName}",
            )
        }

        // 未匹配或覆盖关闭时直接返回，保持底层宿主原始 AudioCoverImage 零干扰显示
        if (resolvedFile == null) return

        val readyBitmap = rememberListCoverBitmap(
            resolvedFile = resolvedFile,
            decodeSizePx = site.decodeSizePx,
        ) ?: return

        val hitCounter = listHitLogBudgetByCategory.computeIfAbsent(site.role) { AtomicInteger(0) }
        if (hitCounter.getAndIncrement() < 25) {
            logger.debug(TAG, "列表封面替换命中 (${site.role}): path=$songPath resolved=${resolvedFile.path}")
        }
        val modifier = (call.arguments.getOrNull(3) as? ComposeModifier) ?: ComposeModifier
        Image(
            bitmap = readyBitmap,
            contentDescription = null,
            modifier = modifier,
            contentScale = ContentScale.Crop,
        )
    }

    @Composable
    private fun RenderListOrAlbumCover(
        call: UiHookCall,
        site: SpwHostCoverTargets.ListCoverCallSite,
        audioCoverImageMethod: Method,
        audioCoverGetVriMethod: Method,
    ) {
        val revision = liveCoverRevision
        val audioCover = call.arguments.getOrNull(0)
        val songPath = remember(audioCover) {
            extractAudioCoverPath(audioCover, audioCoverGetVriMethod)
        }
        val resolvedFile = remember(songPath, revision) {
            resolveListCoverFile(songPath = songPath, preferThumbnail = false)
        }
        val entryCounter = listEntryLogBudgetByCategory.computeIfAbsent(site.role) { AtomicInteger(0) }
        if (entryCounter.getAndIncrement() < 12) {
            logger.debug(
                TAG,
                "RenderListOrAlbumCover(${site.role}): args=${call.arguments.size} " +
                    "path=$songPath resolved=${resolvedFile?.path?.fileName}",
            )
        }

        if (resolvedFile == null) {
            InvokeOriginalAudioCoverImage(call, audioCoverImageMethod)
            return
        }

        val readyBitmap = rememberListCoverBitmap(
            resolvedFile = resolvedFile,
            decodeSizePx = site.decodeSizePx,
        )
        if (readyBitmap != null) {
            val hitCounter = listHitLogBudgetByCategory.computeIfAbsent(site.role) { AtomicInteger(0) }
            if (hitCounter.getAndIncrement() < 25) {
                logger.debug(TAG, "专辑封面替换命中 (${site.role}): path=$songPath resolved=${resolvedFile.path}")
            }
            val modifier = (call.arguments.getOrNull(3) as? ComposeModifier) ?: ComposeModifier
            val contentScale = (call.arguments.getOrNull(4) as? ContentScale) ?: ContentScale.Crop
            Image(
                bitmap = readyBitmap,
                contentDescription = null,
                modifier = modifier,
                contentScale = contentScale,
            )
        } else {
            InvokeOriginalAudioCoverImage(call, audioCoverImageMethod)
        }
    }

    private fun resolveListCoverFile(songPath: String?, preferThumbnail: Boolean): ResolvedCoverFile? {
        if (!installed.get() || !overrideEnabled.get() || songPath.isNullOrBlank()) return null
        val currentResolver = resolver
        if (currentResolver is FastThumbnailResolver) {
            return runCatching {
                currentResolver.resolveListThumbnail(songPath = songPath, preferThumbnail = preferThumbnail)
            }.getOrNull()
        }
        val fallback = runCatching { currentResolver.resolve(trackId = null, songPath = songPath) }
            .getOrNull()
            ?.takeIf { Files.isRegularFile(it) }
            ?: return null
        return ResolvedCoverFile(
            path = fallback,
            normalizedPath = fallback.toAbsolutePath().normalize().toString(),
            lastModifiedMillis = runCatching { Files.getLastModifiedTime(fallback).toMillis() }.getOrDefault(0L),
        )
    }

    @Composable
    private fun rememberListCoverBitmap(
        resolvedFile: ResolvedCoverFile,
        decodeSizePx: Int,
    ): ImageBitmap? {
        val target = decodeSizePx.coerceIn(MIN_DECODE_SIZE, MAX_DECODE_SIZE)
        val cacheKey = remember(resolvedFile.normalizedPath, resolvedFile.lastModifiedMillis, target) {
            BitmapCacheKey(resolvedFile.normalizedPath, resolvedFile.lastModifiedMillis, target, target)
        }
        // 无锁快速读：命中缓存时零阻塞直接返回，消除主线程锁争用与闪烁
        val cached = listThumbnailFastRead[cacheKey]
        var bitmap by remember(cacheKey) { mutableStateOf(cached) }

        if (bitmap == null) {
            LaunchedEffect(cacheKey) {
                val decoded = decodeListThumbnailDeduped(resolvedFile.path, target, cacheKey)
                if (decoded != null) {
                    bitmap = decoded
                }
            }
        }
        return bitmap
    }

    /**
     * 列表缩略图单飞去重 + 有界并发解码：
     * 同一专辑的多首歌曲同时进入视口时共享同一解码任务，避免重复解码与高并发 GC 抖动。
     */
    internal suspend fun decodeListThumbnailDeduped(
        coverFile: Path,
        targetSizePx: Int,
    ): ImageBitmap? = decodeListThumbnailDeduped(coverFile, targetSizePx, null)

    private suspend fun decodeListThumbnailDeduped(
        coverFile: Path,
        targetSizePx: Int,
        cacheKey: BitmapCacheKey?,
    ): ImageBitmap? {
        val target = targetSizePx.coerceIn(MIN_DECODE_SIZE, MAX_DECODE_SIZE)
        val key = cacheKey ?: BitmapCacheKey(
            normalizedPath = coverFile.toAbsolutePath().normalize().toString(),
            lastModifiedMillis = runCatching { Files.getLastModifiedTime(coverFile).toMillis() }.getOrDefault(0L),
            targetWidth = target,
            targetHeight = target,
        )
        listThumbnailFastRead[key]?.let { return it }

        val created = CompletableDeferred<ImageBitmap?>()
        val existing = inFlightListDecodes.putIfAbsent(key, created)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val decoded = listDecodeSemaphore.withPermit {
                listThumbnailFastRead[key] ?: withContext(Dispatchers.IO) {
                    decodeListThumbnail(coverFile, target, key)
                }
            }
            created.complete(decoded)
            decoded
        } catch (error: Throwable) {
            created.complete(null)
            if (error is kotlinx.coroutines.CancellationException) throw error
            null
        } finally {
            inFlightListDecodes.remove(key, created)
        }
    }

    @Composable
    private fun InvokeOriginalAudioCoverImage(
        call: UiHookCall,
        audioCoverImageMethod: Method,
    ) {
        val composer: Composer = currentComposer
        val audioCover = call.arguments.getOrNull(0) ?: return
        val size = call.arguments.getOrNull(1) ?: return
        val imageLoader = call.arguments.getOrNull(2) ?: return
        val modifier = (call.arguments.getOrNull(3) as? ComposeModifier) ?: ComposeModifier
        val contentScale = (call.arguments.getOrNull(4) as? ContentScale) ?: ContentScale.Fit
        val failure = call.arguments.getOrNull(5)
        audioCoverImageMethod.invoke(
            null,
            audioCover,
            size,
            imageLoader,
            modifier,
            contentScale,
            failure,
            composer,
            0,
            0,
        )
    }

    private fun extractAudioCoverPath(audioCover: Any?, getVriMethod: Method): String? {
        if (audioCover == null) return null
        return runCatching {
            getVriMethod.invoke(audioCover)?.toString()?.takeIf(String::isNotBlank)
        }.getOrNull()
    }

    internal fun decodeListThumbnail(coverFile: Path, targetSizePx: Int): ImageBitmap? =
        decodeListThumbnail(coverFile, targetSizePx, null)

    private fun decodeListThumbnail(
        coverFile: Path,
        targetSizePx: Int,
        cacheKey: BitmapCacheKey?,
    ): ImageBitmap? {
        if (!Files.isRegularFile(coverFile)) return null
        val target = targetSizePx.coerceIn(MIN_DECODE_SIZE, MAX_DECODE_SIZE)
        val key = cacheKey ?: BitmapCacheKey(
            normalizedPath = coverFile.toAbsolutePath().normalize().toString(),
            lastModifiedMillis = runCatching { Files.getLastModifiedTime(coverFile).toMillis() }.getOrDefault(0L),
            targetWidth = target,
            targetHeight = target,
        )
        listThumbnailFastRead[key]?.let { return it }
        synchronized(listThumbnailCache) {
            listThumbnailCache[key]?.let {
                listThumbnailFastRead[key] = it
                return it
            }
        }
        listDecodeExecutionCount.incrementAndGet()
        val decoded = decodeScaledImageBitmap(coverFile, target, target) ?: return null
        synchronized(listThumbnailCache) {
            listThumbnailCache[key] = decoded
            listThumbnailFastRead[key] = decoded
        }
        return decoded
    }

    private fun findUpdateImageBitmapMethod(monitorKt: Class<*>): Method? {
        val candidates = monitorKt.declaredMethods.filter { method ->
            Modifier.isStatic(method.modifiers) &&
                method.name == "updateImageBitmap" &&
                (method.parameterCount == 3 || method.parameterCount == 2)
        }
        return candidates.firstOrNull { it.parameterCount == 3 }
            ?: candidates.firstOrNull { it.parameterCount == 2 }
    }

    /**
     * 将插件数据目录中的独立图片文件按宿主请求尺寸安全解码为全新的 Compose ImageBitmap。
     * 每次调用都从缓存的缩放 BufferedImage 生成独立 Skia Bitmap，避免 SPW 1.20
     * RefCountedImageBitmap.close() 释放底层原生内存时误伤缓存或新位图。
     */
    internal fun decodeIndependentBitmap(coverFile: Path, reqWidth: Int, reqHeight: Int): ImageBitmap? {
        if (!Files.isRegularFile(coverFile)) return null
        val targetW = reqWidth.takeIf { it > 0 }?.coerceIn(MIN_DECODE_SIZE, MAX_DECODE_SIZE) ?: DEFAULT_DECODE_SIZE
        val targetH = reqHeight.takeIf { it > 0 }?.coerceIn(MIN_DECODE_SIZE, MAX_DECODE_SIZE) ?: DEFAULT_DECODE_SIZE
        val normalized = coverFile.toAbsolutePath().normalize().toString()
        val mtime = runCatching { Files.getLastModifiedTime(coverFile).toMillis() }.getOrDefault(0L)
        val cacheKey = BitmapCacheKey(normalized, mtime, targetW, targetH)

        val cachedBuffered = synchronized(bitmapCache) { bitmapCache[cacheKey] }
        val buffered = cachedBuffered ?: run {
            val decoded = decodeScaledBufferedImage(coverFile, targetW, targetH) ?: return null
            synchronized(bitmapCache) {
                bitmapCache[cacheKey] = decoded
            }
            decoded
        }

        return runCatching {
            buffered.toComposeImageBitmap()
        }.onFailure { error ->
            logger.warn(TAG, "构建独立封面 Skia 位图失败，自动回退宿主原始封面 ($coverFile)", error)
        }.getOrNull()
    }

    private fun decodeScaledImageBitmap(coverFile: Path, targetW: Int, targetH: Int): ImageBitmap? {
        val buffered = decodeScaledBufferedImage(coverFile, targetW, targetH) ?: return null
        return runCatching {
            buffered.toComposeImageBitmap()
        }.onFailure { error ->
            logger.warn(TAG, "解码独立封面失败，自动回退宿主原始封面 ($coverFile)", error)
        }.getOrNull()
    }

    private fun decodeScaledBufferedImage(coverFile: Path, targetW: Int, targetH: Int): BufferedImage? {
        return runCatching {
            val sourceImage = Files.newInputStream(coverFile).use { ImageIO.read(it) }
                ?: error("无法解码封面图像: $coverFile")
            try {
                val srcW = sourceImage.width
                val srcH = sourceImage.height
                require(srcW > 0 && srcH > 0) { "无效图片尺寸: ${srcW}x${srcH}" }

                if (srcW <= targetW && srcH <= targetH &&
                    sourceImage.type == BufferedImage.TYPE_INT_ARGB
                ) {
                    // 复制为独立 BufferedImage，避免 finally 中 sourceImage.flush() 影响缓存副本
                    BufferedImage(srcW, srcH, BufferedImage.TYPE_INT_ARGB).also { copy ->
                        val g2d = copy.createGraphics()
                        try {
                            g2d.drawImage(sourceImage, 0, 0, null)
                        } finally {
                            g2d.dispose()
                        }
                    }
                } else {
                    val ratio = minOf(targetW.toDouble() / srcW.toDouble(), targetH.toDouble() / srcH.toDouble())
                        .coerceAtMost(1.0)
                    val outW = (srcW * ratio).toInt().coerceAtLeast(1)
                    val outH = (srcH * ratio).toInt().coerceAtLeast(1)
                    BufferedImage(outW, outH, BufferedImage.TYPE_INT_ARGB).also { scaled ->
                        val g2d = scaled.createGraphics()
                        try {
                            g2d.setRenderingHint(
                                RenderingHints.KEY_INTERPOLATION,
                                RenderingHints.VALUE_INTERPOLATION_BICUBIC,
                            )
                            g2d.setRenderingHint(
                                RenderingHints.KEY_RENDERING,
                                RenderingHints.VALUE_RENDER_QUALITY,
                            )
                            g2d.drawImage(sourceImage, 0, 0, outW, outH, null)
                        } finally {
                            g2d.dispose()
                        }
                    }
                }
            } finally {
                sourceImage.flush()
            }
        }.onFailure { error ->
            logger.warn(TAG, "解码独立封面失败，自动回退宿主原始封面 ($coverFile)", error)
        }.getOrNull()
    }

    @Synchronized
    override fun close() {
        installed.set(false)
        uninstallHooks()
        listCoverHookCount = 0
        byteCoverHookCount = 0
        hookMissLogBudget.set(0)
        byteHitLogBudget.set(0)
        listEntryLogBudgetByCategory.clear()
        listHitLogBudgetByCategory.clear()
        synchronized(bitmapCache) {
            bitmapCache.clear()
        }
        synchronized(listThumbnailCache) {
            listThumbnailCache.clear()
            listThumbnailFastRead.clear()
        }
        clearLastPushedCover(closePreviousMonitorRef = true)
        coverHashCache.clear()
        failedCoverIdentities.clear()
        inFlightListDecodes.clear()
        currentTrack = null
        bumpLiveCoverRevisionOnUiThread()
        invalidateHostCompositions()
        refreshHostCurrentCover()
        amllCompatBridge.close()
        runCatching { smtcSyncExecutor.shutdownNow() }
        logger.info(TAG, "已释放全部主界面封面 Hook，恢复宿主原始封面显示逻辑")
    }

    private fun bumpLiveCoverRevisionOnUiThread() {
        if (SwingUtilities.isEventDispatchThread()) {
            liveCoverRevision++
        } else {
            SwingUtilities.invokeLater { liveCoverRevision++ }
        }
    }

    private fun invalidateHostCompositions() {
        val loader = hostClassLoader
            ?: runCatching { WorkshopApi.instance.javaClass.classLoader }.getOrNull()
            ?: return
        runCatching {
            val bridgeClass = Class.forName(
                "com.xuncorp.voxzen.workshop.hooks.WorkshopHookBridge",
                false,
                loader,
            )
            val instance = bridgeClass.getField("INSTANCE").get(null)
            val invalidate = bridgeClass.declaredMethods.firstOrNull { method ->
                method.name.startsWith("invalidateExistingCompositions") && method.parameterCount == 0
            } ?: return
            invalidate.trySetAccessible()
            invalidate.invoke(instance)
            logger.debug(TAG, "已触发宿主 Compose 视图失效以立即同步封面状态")
        }.onFailure { error ->
            logger.debug(TAG, "宿主 Compose 失效入口不可用（将在下一次重组自动生效）: ${error.message}")
        }
    }

    private fun uninstallHooks() {
        handles.asReversed().forEach { handle ->
            runCatching { handle.unhook() }
                .onFailure { logger.warn(TAG, "释放 HookHandle 时出现非致命异常", it) }
        }
        handles.clear()
    }

    companion object {
        private const val TAG = "CoverDisplayAdapter"
        private const val ROLE_TRACK_ITEM = "TrackItem"
        private const val DEFAULT_DECODE_SIZE = 1024
        private const val MIN_DECODE_SIZE = 64
        private const val MAX_DECODE_SIZE = 2048
        private const val MIN_LIST_DECODE_SIZE = 160
        private const val MAX_LIST_DECODE_SIZE = 512
        private const val DEFAULT_TRACK_LIST_DECODE_SIZE = 160
        private const val DEFAULT_ALBUM_DECODE_SIZE = 384
        private const val MAX_BITMAP_CACHE = 24
        private const val MAX_LIST_THUMBNAIL_CACHE = 256
        private const val MAX_CONCURRENT_LIST_DECODES = 2
        private const val MAX_COVER_HASH_CACHE = 64
        private const val MAX_FAILED_COVER_IDENTITIES = 64

        internal const val DEFAULT_MASK_MODIFIER = 1 shl 3       // param index 3 -> 8
        internal const val DEFAULT_MASK_CONTENT_SCALE = 1 shl 4  // param index 4 -> 16

        private val PIXEL_DIMENSION_REGEX = Regex("px=(\\d+)")
        private val BYPASS_COVER_HOOK = ThreadLocal<Boolean>()
        private val PUSHING_OWN_COVER = ThreadLocal<Boolean>()

        fun normalizePathKey(path: String): String =
            path.trim().replace('/', '\\').lowercase()

        internal fun resolveModifier(rawModifier: ComposeModifier?, defaultMask: Int): ComposeModifier =
            if ((defaultMask and DEFAULT_MASK_MODIFIER) != 0) {
                ComposeModifier
            } else {
                rawModifier ?: ComposeModifier
            }

        internal fun resolveOriginalContentScale(rawContentScale: ContentScale?, defaultMask: Int): ContentScale =
            if ((defaultMask and DEFAULT_MASK_CONTENT_SCALE) != 0) {
                ContentScale.Fit
            } else {
                rawContentScale ?: ContentScale.Fit
            }

        internal fun resolveCustomContentScale(rawContentScale: ContentScale?, defaultMask: Int): ContentScale =
            if ((defaultMask and DEFAULT_MASK_CONTENT_SCALE) != 0) {
                ContentScale.Crop
            } else {
                rawContentScale ?: ContentScale.Crop
            }

        internal fun classifyCoverRenderCategory(defaultMask: Int): String =
            if ((defaultMask and DEFAULT_MASK_CONTENT_SCALE) != 0) {
                "TrackItem"
            } else {
                "AlbumOrDetail"
            }

        private val BYPASSED_TRACK_IDS = ConcurrentHashMap<String, AtomicInteger>()

        internal fun enterTrackBypass(trackId: String) {
            val cleanId = trackId.trim()
            if (cleanId.isBlank()) return
            BYPASSED_TRACK_IDS.compute(cleanId) { _, existing ->
                (existing ?: AtomicInteger(0)).apply { incrementAndGet() }
            }
        }

        internal fun exitTrackBypass(trackId: String) {
            val cleanId = trackId.trim()
            if (cleanId.isBlank()) return
            BYPASSED_TRACK_IDS.compute(cleanId) { _, existing ->
                if (existing == null || existing.decrementAndGet() <= 0) null else existing
            }
        }

        internal fun isTrackBypassed(trackId: String): Boolean {
            if (BYPASS_COVER_HOOK.get() == true) return true
            val cleanId = trackId.trim()
            if (cleanId.isBlank()) return false
            return (BYPASSED_TRACK_IDS[cleanId]?.get() ?: 0) > 0
        }

        internal fun isBypassedOnCurrentThread(): Boolean =
            BYPASS_COVER_HOOK.get() == true

        internal fun resolveRequestedDecodeSizePx(size: Any?, defaultMask: Int): Int {
            val defaultSize = if ((defaultMask and DEFAULT_MASK_CONTENT_SCALE) != 0) {
                DEFAULT_TRACK_LIST_DECODE_SIZE
            } else {
                DEFAULT_ALBUM_DECODE_SIZE
            }
            val text = runCatching { size?.toString() }.getOrNull() ?: return defaultSize
            val maxPx = PIXEL_DIMENSION_REGEX.findAll(text)
                .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
                .maxOrNull()
                ?: return defaultSize
            return maxPx.coerceIn(MIN_LIST_DECODE_SIZE, MAX_LIST_DECODE_SIZE)
        }
    }
}

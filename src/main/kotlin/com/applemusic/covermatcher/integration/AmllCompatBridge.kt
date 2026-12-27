package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.nio.file.Files
import java.nio.file.Path
import java.util.LinkedHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.management.ObjectName

/**
 * AMLL into SPW (`io.github.gaboron.amllspw`) 专用兼容桥接器。
 *
 * 根因与机制（基于 AMLL 0.11.0 实机诊断验证）：
 * - AMLL 重构播放页（`rebuild_player_page = true`）的封面完全来自 `AmllRuntime.mutablePresentation.artwork`，
 *   由 `CoverPaletteReader.load(trackId)` 驱动；当 `artwork == null` 时，`PlayerArtworkKt.ArtworkSleeve`
 *   渲染纯黑背景占位块（`Modifier.background(Color.Black)`）。
 * - 实机诊断证明 `CoverPaletteReader.decode(byte[])` 对本插件提供的 sRGB JPEG 完全正常（返回合法 `Colors`），
 *   但双插件共存时 AMLL 的 `CoverPaletteReader.load(trackId)` 可能缓存 `trackId -> null`（纯黑）。
 * - 开启「AMLL 兼容模式」后，本桥接器在独立后台线程复用本插件已有的 `CoverMappingRepository` 解析替换封面，
 *   调用 AMLL 自身的 `CoverPaletteReader.decode(bytes)` 生成原生 `Colors`（含 `artwork`、`backgroundArtwork`、
 *   `palette`、`lyric`、`glow`），在 `synchronized(coversReader)` 下写入 `CoverPaletteReader.cache`，
 *   再经 `AmllRuntime.enqueue` 在 AMLL 自身 `amll-lyrics-io` 线程执行 `select(media, true)`，
 *   让 AMLL 原生渲染链路无缝呈现本插件替换封面（同时兼容沉浸式封面与普通专辑封套）。
 * - 关闭「AMLL 兼容模式」时完全静默：零 AMLL 反射、零 MBean 探测、零后台线程任务、不干扰其他插件。
 */
class AmllCompatBridge(
    private val logger: PluginLogger,
    private val coverPathResolver: (trackId: String?, songPath: String?) -> Path? = { _, _ -> null },
    private val runtimeResolver: () -> Any? = { defaultResolveLiveAmllRuntime() },
    private val rebuiltPlayerActiveProbe: () -> Boolean = { defaultProbeRebuiltPlayerMBean() },
    private val asyncDispatch: Boolean = true,
) : AutoCloseable {

    data class StatusSnapshot(
        val compatEnabled: Boolean,
        val amllDetected: Boolean,
        val rebuiltPlayerActive: Boolean,
        val lastReloadSummary: String,
    )

    private val enabled = AtomicBoolean(false)
    private val injectedIntoAmll = AtomicBoolean(false)
    private val syncGeneration = AtomicLong(0L)
    private val pendingSettleLock = Any()
    private val pendingSettleFutures = ArrayList<ScheduledFuture<*>>(4)
    private val injectedColorsByTrackId = object : LinkedHashMap<String, Any>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any>?): Boolean =
            size > MAX_INJECTED_TRACK_REFS
    }
    private val bridgePendingFutures = LinkedHashMap<String, CompletableFuture<Any?>>()

    @Volatile
    private var worker: ScheduledExecutorService? = null

    @Volatile
    private var lastReloadSummary: String = "未启用"

    private val normalizedBytesCache = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > MAX_NORMALIZED_CACHE_ENTRIES
    }

    fun isEnabled(): Boolean = enabled.get()

    /**
     * 幂等启用 AMLL 兼容模式。重复调用不会产生重复注册或重复刷新。
     */
    @Synchronized
    fun enable(
        currentTrackId: String? = null,
        currentTrackPath: String? = null,
        overrideActive: Boolean = true,
    ) {
        if (!enabled.compareAndSet(false, true)) {
            return
        }
        ensureWorkerStarted()
        // 后台预热 ImageIO JPEG 编码器注册表，缩短冷启动首次切歌解码耗时
        if (asyncDispatch) {
            runCatching {
                worker?.execute {
                    runCatching { ImageIO.getImageWritersByFormatName("jpeg") }
                }
            }
        }
        logger.info(TAG, "AMLL 兼容模式已启用")
        lastReloadSummary = "已开启，正在同步"
        if (overrideActive) {
            dispatchSync(
                trackId = currentTrackId,
                songPath = currentTrackPath,
                clearAllCache = true,
                injectCover = true,
                reason = "enable",
            )
        }
    }

    /**
     * 幂等关闭 AMLL 兼容模式。关闭后立即释放自有字节缓存与后台线程；
     * 若此前曾向 AMLL 注入过替换封面，安全触发一次清理重载以还原原始封面，此后不再干预 AMLL。
     */
    @Synchronized
    fun disable(currentTrackId: String? = null) {
        if (!enabled.compareAndSet(true, false)) {
            return
        }
        val gen = syncGeneration.incrementAndGet()
        cancelPendingSettles()
        completeAndClearBridgePendingFutures(null)
        clearNormalizedCache()
        clearInjectedTrackRefs()
        val wasInjected = injectedIntoAmll.getAndSet(false)
        if (wasInjected) {
            runSyncInternal(
                trackId = currentTrackId,
                songPath = null,
                clearAllCache = true,
                injectCover = false,
                reason = "disable-restore",
                expectedGeneration = gen,
            )
        }
        shutdownWorker()
        lastReloadSummary = "已关闭"
        logger.info(TAG, "AMLL 兼容模式已关闭（已清理 AMLL 专用缓存与状态）")
    }

    /**
     * 通知 AMLL 同步指定曲目（或全部缓存）的封面。仅在兼容模式开启时生效。
     */
    fun onCoverStateChanged(
        trackId: String?,
        songPath: String? = null,
        clearAllCache: Boolean,
        overrideActive: Boolean,
        reason: String,
    ) {
        if (!enabled.get()) return
        val gen = syncGeneration.incrementAndGet()
        cancelPendingSettles()
        if (clearAllCache) {
            clearNormalizedCache()
        }
        // 切歌瞬间同步占位 AMLL CoverPaletteReader.pending[trackId]（零磁盘/图像 I/O，<0.2ms）：
        // 先推进 syncGeneration 再在 synchronized(coversReader) 内占位，彻底消除与在途 enable(clearAllCache=true) 任务的并发竞态；
        // 让紧随其后的 AMLL covers.load(trackId) 复用该未完成 Future 并原生保持 artworkLoading=true，
        // 避免冷启动解码期间落入 null 暗色中间态而破坏上一首到新曲目的 1.8s 背景渐变动画。
        if (overrideActive && !clearAllCache && reason == "track-changed" && !trackId.isNullOrBlank()) {
            primePendingFutureIfMapped(trackId, songPath)
        }
        dispatchSync(
            trackId = trackId,
            songPath = songPath,
            clearAllCache = clearAllCache,
            injectCover = overrideActive,
            reason = reason,
            preallocatedGeneration = gen,
        )
    }

    /**
     * 为封面字节读取提供 AMLL 友好且带高速缓存的标准 sRGB JPEG 字节（最大边 1024px）。
     * 仅在兼容模式开启时使用；绝不修改磁盘上的原始封面文件。
     */
    fun loadAmllFriendlyCoverBytes(coverFile: Path): ByteArray? {
        if (!enabled.get()) return null
        if (!Files.isRegularFile(coverFile)) return null
        val mtime = runCatching { Files.getLastModifiedTime(coverFile).toMillis() }.getOrDefault(0L)
        val cacheKey = "${coverFile.toAbsolutePath()}|$mtime"
        synchronized(normalizedBytesCache) {
            normalizedBytesCache[cacheKey]?.let { return it }
        }

        val rawBytes = runCatching { Files.readAllBytes(coverFile) }
            .onFailure { logger.warn(TAG, "读取封面原文件失败: $coverFile", it) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return null

        val prepared = normalizeForAmllImageIo(rawBytes) ?: rawBytes
        synchronized(normalizedBytesCache) {
            normalizedBytesCache[cacheKey] = prepared
        }
        return prepared
    }

    /**
     * 采集当前 AMLL 兼容状态快照（用于设置页展示）。
     * 关闭状态下不触发任何 AMLL 反射或 MBean 探测。
     */
    fun currentStatus(): StatusSnapshot {
        if (!enabled.get()) {
            return StatusSnapshot(
                compatEnabled = false,
                amllDetected = false,
                rebuiltPlayerActive = false,
                lastReloadSummary = "未开启（零 AMLL 专用联动）",
            )
        }
        val runtime = runCatching { runtimeResolver() }.getOrNull()
        val rebuilt = runCatching { rebuiltPlayerActiveProbe() }.getOrDefault(false)
        return StatusSnapshot(
            compatEnabled = true,
            amllDetected = runtime != null || rebuilt,
            rebuiltPlayerActive = rebuilt,
            lastReloadSummary = lastReloadSummary,
        )
    }

    override fun close() {
        disable(currentTrackId = null)
    }

    @Synchronized
    private fun ensureWorkerStarted() {
        if (!asyncDispatch) return
        if (worker != null && !worker!!.isShutdown) return
        worker = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "amll-compat-sync").apply { isDaemon = true }
        }
    }

    @Synchronized
    private fun shutdownWorker() {
        val current = worker
        worker = null
        runCatching { current?.shutdownNow() }
    }

    private fun clearNormalizedCache() {
        synchronized(normalizedBytesCache) {
            normalizedBytesCache.clear()
        }
    }

    private fun clearInjectedTrackRefs() {
        synchronized(injectedColorsByTrackId) {
            injectedColorsByTrackId.clear()
        }
    }

    private fun cancelPendingSettles() {
        synchronized(pendingSettleLock) {
            pendingSettleFutures.forEach { future -> runCatching { future.cancel(false) } }
            pendingSettleFutures.clear()
        }
    }

    private fun dispatchSync(
        trackId: String?,
        songPath: String?,
        clearAllCache: Boolean,
        injectCover: Boolean,
        reason: String,
        preallocatedGeneration: Long? = null,
    ) {
        val gen = preallocatedGeneration ?: syncGeneration.incrementAndGet()
        if (preallocatedGeneration == null) {
            cancelPendingSettles()
        }
        if (clearAllCache) {
            clearInjectedTrackRefs()
        }
        if (!asyncDispatch) {
            runSyncInternal(trackId, songPath, clearAllCache, injectCover, reason, expectedGeneration = gen)
            return
        }
        val executor = worker ?: run {
            ensureWorkerStarted()
            worker
        }
        if (executor == null || executor.isShutdown) {
            runSyncInternal(trackId, songPath, clearAllCache, injectCover, reason, expectedGeneration = gen)
            return
        }
        runCatching {
            executor.execute {
                if (enabled.get() && syncGeneration.get() == gen) {
                    runSyncInternal(trackId, songPath, clearAllCache, injectCover, reason, expectedGeneration = gen)
                }
            }
            // 切歌或启用时 AMLL 的 onTrackChanged / CoverPaletteReader.load 可能晚于本插件到达；
            // 采用两段式可取消兜底校验（150ms + 450ms），且绑定代际令牌 gen，快速切歌时自动取消旧任务。
            if (injectCover && (reason == "track-changed" || reason == "enable")) {
                val delays = longArrayOf(SETTLE_DELAY_FAST_MS, SETTLE_DELAY_SLOW_MS)
                synchronized(pendingSettleLock) {
                    for (delayMs in delays) {
                        val future = executor.schedule(
                            {
                                if (enabled.get() && syncGeneration.get() == gen) {
                                    runSyncInternal(
                                        trackId = trackId,
                                        songPath = songPath,
                                        clearAllCache = false,
                                        injectCover = true,
                                        reason = "$reason-settle-${delayMs}ms",
                                        expectedGeneration = gen,
                                    )
                                }
                            },
                            delayMs,
                            TimeUnit.MILLISECONDS,
                        )
                        pendingSettleFutures += future
                    }
                }
            }
        }
    }

    /**
     * 将超大或非标准色彩空间的封面规范化为 AMLL `CoverPaletteReader` 100% 兼容的标准 sRGB JPEG（最长边 <= 1024px）。
     */
    internal fun normalizeForAmllImageIo(rawBytes: ByteArray): ByteArray? = runCatching {
        val decoded = ImageIO.read(ByteArrayInputStream(rawBytes)) ?: return null
        val width = decoded.width
        val height = decoded.height
        if (width <= 0 || height <= 0) return null

        val maxEdge = maxOf(width, height)
        val needsResize = maxEdge > AMLL_MAX_DECODE_EDGE_PX
        val needsColorNormalize = decoded.type != BufferedImage.TYPE_INT_RGB &&
            decoded.type != BufferedImage.TYPE_3BYTE_BGR
        if (!needsResize && !needsColorNormalize && rawBytes.size <= AMLL_PASSTHROUGH_MAX_BYTES) {
            return rawBytes
        }

        val targetEdge = minOf(maxEdge, AMLL_MAX_DECODE_EDGE_PX)
        val scale = targetEdge.toDouble() / maxEdge.toDouble()
        val targetW = (width * scale).toInt().coerceAtLeast(1)
        val targetH = (height * scale).toInt().coerceAtLeast(1)

        val rgb = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB)
        val g: Graphics2D = rgb.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(decoded, 0, 0, targetW, targetH, null)
        } finally {
            g.dispose()
        }

        val out = ByteArrayOutputStream(64 * 1024)
        val writer = ImageIO.getImageWritersByFormatName("jpeg").takeIf { it.hasNext() }?.next()
        if (writer != null) {
            try {
                val param = writer.defaultWriteParam.apply {
                    if (canWriteCompressed()) {
                        compressionMode = ImageWriteParam.MODE_EXPLICIT
                        compressionQuality = 0.92f
                    }
                }
                ImageIO.createImageOutputStream(out).use { ios ->
                    writer.output = ios
                    writer.write(null, IIOImage(rgb, null, null), param)
                }
            } finally {
                writer.dispose()
            }
        } else {
            ImageIO.write(rgb, "jpg", out)
        }
        out.toByteArray().takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * 核心同步流程：
     * 1. 动态解析当前存活的 AMLL `AmllRuntime`；
     * 2. 读取当前曲目（优先 AMLL 自身 `selectedMedia`，回退本插件传入的 `trackId`/`songPath`）；
     * 3. 若 `injectCover == true` 且存在本插件替换封面：
     *    - 用 AMLL 自身 `CoverPaletteReader.decode(bytes)` 解码出原生 `Colors`（含 `artwork`、`backgroundArtwork`、`palette`）；
     *    - 在 `synchronized(coversReader)` 下写入 `cache[effectiveTrackId] = colors`；
     *    - 经 `AmllRuntime.enqueue` 触发 `select(selectedMedia, true)`，AMLL 立即命中缓存并渲染替换大图！
     * 4. 若 `injectCover == false`（关闭兼容模式 / 关闭主开关 / 停用插件）：
     *    - 清理 `CoverPaletteReader.cache` 并触发 `select(selectedMedia, true)`，恢复原始封面。
     */
    private fun runSyncInternal(
        trackId: String?,
        songPath: String?,
        clearAllCache: Boolean,
        injectCover: Boolean,
        reason: String,
        expectedGeneration: Long,
    ) {
        if (syncGeneration.get() != expectedGeneration) return
        val runtime = runCatching { runtimeResolver() }.getOrNull()
        if (runtime == null) {
            lastReloadSummary = "未检测到运行中的 AMLL 插件（已安全跳过）"
            logger.debug(TAG, "AMLL 未运行或未安装，跳过兼容刷新 ($reason)")
            return
        }

        runCatching {
            val runtimeClass = runtime.javaClass
            val closed = readFieldValue(runtime, runtimeClass, "closed") as? Boolean ?: false
            if (closed) {
                lastReloadSummary = "AMLL 运行时已关闭（等待下次启用）"
                return
            }

            val coversReader = readFieldValue(runtime, runtimeClass, "covers")
            val selectedMedia = readFieldValue(runtime, runtimeClass, "selectedMedia")
                ?: invokeNoArgMethod(runtime, runtimeClass, "currentMediaItem")

            val selectedMediaId = extractMediaProp(selectedMedia, "getId")?.takeIf(String::isNotBlank)
            val selectedMediaPath = extractMediaProp(selectedMedia, "getPath")?.takeIf(String::isNotBlank)

            // 切歌事件传入的 trackId/songPath 为权威目标曲目（AMLL 的 selectedMedia 可能滞后 1~100ms）；
            // 仅当调用方未传入 trackId 时才回退读取 AMLL 当前 selectedMedia。
            val effectiveTrackId = trackId?.takeIf(String::isNotBlank) ?: selectedMediaId
            val effectiveSongPath = songPath?.takeIf(String::isNotBlank) ?: selectedMediaPath
            val selectedMediaMatchesTarget = selectedMediaId == null ||
                effectiveTrackId == null ||
                selectedMediaId == effectiveTrackId

            val isSettlePass = reason.contains("-settle")
            val presState = inspectPresentationState(runtime, runtimeClass)

            // 精准去重保护：仅当 AMLL selectedMedia 已对齐目标曲目、展示状态为 artwork=ready 且非 loading、
            // 且 AMLL 缓存中仍持有本插件注入的有效 Colors 引用时，才跳过重复解码与重载。
            if (!clearAllCache && injectCover &&
                (reason == "track-changed" || isSettlePass) &&
                selectedMediaMatchesTarget &&
                coversReader != null && effectiveTrackId != null
            ) {
                if (presState.hasArtwork && !presState.loading && hasExpectedInjectedCacheEntry(coversReader, effectiveTrackId)) {
                    return
                }
            }

            if (syncGeneration.get() != expectedGeneration) return

            var evictedCount = 0
            var injectedColors = false
            var resolvedColorsForApply: Any? = null
            var deliveredViaNativePending = false
            if (coversReader != null) {
                if (clearAllCache) {
                    synchronized(coversReader) {
                        if (syncGeneration.get() != expectedGeneration) return
                        evictedCount = evictCoverPaletteCache(coversReader, effectiveTrackId, clearAll = true, removePending = true)
                        clearInjectedTrackRefs()
                        completeAndClearBridgePendingFutures(null)
                    }
                }
                if (injectCover && effectiveTrackId != null) {
                    val coverFile = runCatching {
                        coverPathResolver(effectiveTrackId, effectiveSongPath)
                    }.getOrNull()
                    if (coverFile != null && Files.isRegularFile(coverFile)) {
                        val reusedColors = synchronized(injectedColorsByTrackId) {
                            injectedColorsByTrackId[effectiveTrackId]
                        }
                        val decodedColors = if (!clearAllCache && reusedColors != null) {
                            reusedColors
                        } else {
                            val bytes = loadAmllFriendlyCoverBytes(coverFile)
                                ?: runCatching { Files.readAllBytes(coverFile) }.getOrNull()
                            if (bytes != null && bytes.isNotEmpty()) {
                                decodeWithAmllReader(coversReader, bytes)
                            } else {
                                null
                            }
                        }
                        if (syncGeneration.get() != expectedGeneration) {
                            completeBridgePendingFuture(coversReader, effectiveTrackId, decodedColors)
                            return
                        }
                        if (decodedColors != null) {
                            deliveredViaNativePending = putDecodedColorsIntoAmllCache(
                                coversReader = coversReader,
                                trackId = effectiveTrackId,
                                colors = decodedColors,
                            )
                            synchronized(injectedColorsByTrackId) {
                                injectedColorsByTrackId[effectiveTrackId] = decodedColors
                            }
                            resolvedColorsForApply = decodedColors
                            injectedColors = true
                            injectedIntoAmll.set(true)
                        } else {
                            // 解码失败时务必安全完成占位 Future，防止 AMLL 长期停留在 artworkLoading=true
                            completeBridgePendingFuture(coversReader, effectiveTrackId, null)
                        }
                    } else if (!clearAllCache) {
                        completeBridgePendingFuture(coversReader, effectiveTrackId, null)
                        // 当前曲目无替换封面：仅清理曾由本插件注入过的旧条目；绝不删除 AMLL 正在加载原生封面的 pending 任务。
                        val wasPreviouslyInjected = synchronized(injectedColorsByTrackId) {
                            injectedColorsByTrackId.remove(effectiveTrackId) != null
                        }
                        if (wasPreviouslyInjected) {
                            evictedCount = evictCoverPaletteCache(
                                coversReader = coversReader,
                                trackId = effectiveTrackId,
                                clearAll = false,
                                removePending = !presState.loading,
                            )
                        }
                    }
                } else if (!injectCover && !clearAllCache) {
                    evictedCount = evictCoverPaletteCache(coversReader, effectiveTrackId, clearAll = true, removePending = true)
                    clearInjectedTrackRefs()
                    completeAndClearBridgePendingFutures(null)
                }
            }

            if (syncGeneration.get() != expectedGeneration) return

            var reloadScheduled = false
            // 若 AMLL 已挂载到本插件占位的 pending Future，完成该 Future 已直接触发 AMLL 原生 applyCover 与背景渐变动画；
            // 否则在 selectedMedia 已对齐目标曲目时，主动同步 AMLL 展示层与缓存：
            // - 命中替换封面（含 cover-cache-invalidated「获取封面」/「去除单曲回退专辑」）：立即 applyCover 刷新大图，
            //   并在 AMLL 1.3.x（NativeHandle 缓存）下同步调用 covers.load(trackId, refresh=true) 刷新原生缓存；
            // - 无替换封面（如「去除封面」回退原始内嵌封面或关闭兼容模式）：在 AMLL 1.3.x 下调用 covers.load(trackId, true)
            //   绕过原生缓存重读宿主原图并 applyCover，在旧版 AMLL 1.1.x 下回退 select(media, true)。
            val shouldReloadSelected = selectedMedia != null && selectedMediaMatchesTarget && (
                (injectedColors && !deliveredViaNativePending && (!presState.hasArtwork || presState.loading || !isSettlePass || clearAllCache)) ||
                    evictedCount > 0 ||
                    !injectCover ||
                    clearAllCache
                )
            if (shouldReloadSelected) {
                reloadScheduled = if (injectedColors && resolvedColorsForApply != null && effectiveTrackId != null) {
                    val applied = scheduleAmllCoverApply(runtime, runtimeClass, selectedMedia, effectiveTrackId, resolvedColorsForApply)
                    if (clearAllCache && coversReader != null) {
                        // 同步刷新 AMLL 1.3.x 原生 NativeHandle 缓存，确保后续切歌回到本曲也命中最新封面
                        triggerAmllNativeCacheRefreshOnly(coversReader, effectiveTrackId)
                    }
                    applied || scheduleAmllSelectReload(runtime, runtimeClass, selectedMedia)
                } else if (coversReader != null && effectiveTrackId != null && findCoverLoadRefreshMethod(coversReader) != null) {
                    scheduleAmllNativeCoverRefreshAndApply(
                        runtime = runtime,
                        runtimeClass = runtimeClass,
                        coversReader = coversReader,
                        mediaItem = selectedMedia,
                        trackId = effectiveTrackId,
                        expectedGeneration = expectedGeneration,
                    )
                } else {
                    scheduleAmllSelectReload(runtime, runtimeClass, selectedMedia)
                }
            }

            val rebuiltActive = runCatching { rebuiltPlayerActiveProbe() }.getOrDefault(false)
            val presentationSummary = presState.summary
            lastReloadSummary = if (injectedColors) {
                when {
                    deliveredViaNativePending -> "已通过 AMLL 原生异步链路送达封面 ($reason)"
                    selectedMediaMatchesTarget -> "已注入替换封面 ($reason)"
                    else -> "已预注入缓存等待AMLL切歌 ($reason)"
                }
            } else {
                "已同步 ($reason): 驱逐=$evictedCount, 重载=${if (reloadScheduled) "已调度" else "待切歌"}"
            }
            logger.info(
                TAG,
                "AMLL 封面兼容刷新 ($reason): gen=$expectedGeneration trackId=${effectiveTrackId ?: "<none>"} " +
                    "selectedMatch=$selectedMediaMatchesTarget injected=$injectedColors nativePending=$deliveredViaNativePending " +
                    "evicted=$evictedCount reloadScheduled=$reloadScheduled rebuiltPlayer=$rebuiltActive $presentationSummary",
            )
        }.onFailure { error ->
            lastReloadSummary = "AMLL 兼容同步异常（已安全降级）: ${error.message}"
            logger.warn(TAG, "AMLL 兼容刷新异常（已安全降级，不影响主功能）: $reason", error)
        }
    }

    private data class PresentationState(
        val hasArtwork: Boolean,
        val loading: Boolean,
        val summary: String,
    )

    private fun hasExpectedInjectedCacheEntry(coversReader: Any, trackId: String): Boolean = runCatching {
        val expected = synchronized(injectedColorsByTrackId) { injectedColorsByTrackId[trackId] } ?: return false
        val cacheMap = readFieldValue(coversReader, coversReader.javaClass, "cache") as? Map<*, *> ?: return false
        synchronized(coversReader) {
            cacheMap[trackId] === expected
        }
    }.getOrDefault(false)

    private fun decodeWithAmllReader(coversReader: Any, bytes: ByteArray): Any? = runCatching {
        val decodeMethod = coversReader.javaClass.declaredMethods.firstOrNull { method ->
            method.name == "decode" &&
                method.parameterCount == 1 &&
                method.parameterTypes[0] == ByteArray::class.java
        }?.apply { trySetAccessible() } ?: return null
        decodeMethod.invoke(coversReader, bytes)
    }.onFailure { error ->
        logger.warn(TAG, "调用 AMLL CoverPaletteReader.decode 失败", error.cause ?: error)
    }.getOrNull()

    @Suppress("UNCHECKED_CAST")
    private fun primePendingFutureIfMapped(trackId: String, songPath: String?) {
        runCatching {
            val coverFile = coverPathResolver(trackId, songPath) ?: return
            if (!Files.isRegularFile(coverFile)) return
            val runtime = runtimeResolver() ?: return
            val runtimeClass = runtime.javaClass
            if (readFieldValue(runtime, runtimeClass, "closed") as? Boolean == true) return
            val coversReader = readFieldValue(runtime, runtimeClass, "covers") ?: return
            val readerClass = coversReader.javaClass
            val cacheMap = readFieldValue(coversReader, readerClass, "cache") as? MutableMap<Any?, Any?> ?: return
            val pendingMap = readFieldValue(coversReader, readerClass, "pending") as? MutableMap<Any?, Any?> ?: return

            synchronized(coversReader) {
                val expected = synchronized(injectedColorsByTrackId) { injectedColorsByTrackId[trackId] }
                if (expected != null && cacheMap[trackId] === expected) {
                    return
                }
                // 若此前曾缓存 null（纯黑），先移除以便 AMLL load(trackId) 命中下方的 pending Future
                if (cacheMap.containsKey(trackId) && cacheMap[trackId] == null) {
                    cacheMap.remove(trackId)
                }
                val existingBridgeFuture = synchronized(bridgePendingFutures) { bridgePendingFutures[trackId] }
                if (existingBridgeFuture != null && !existingBridgeFuture.isDone && pendingMap[trackId] === existingBridgeFuture) {
                    return
                }
                val future = CompletableFuture<Any?>()
                pendingMap[trackId] = future
                synchronized(bridgePendingFutures) {
                    bridgePendingFutures[trackId] = future
                }
            }
        }
    }

    private fun completeBridgePendingFuture(coversReader: Any, trackId: String, result: Any?) {
        val future = synchronized(bridgePendingFutures) { bridgePendingFutures.remove(trackId) } ?: return
        runCatching {
            val pendingMap = readFieldValue(coversReader, coversReader.javaClass, "pending") as? MutableMap<*, *>
            synchronized(coversReader) {
                if (pendingMap?.get(trackId) === future) {
                    pendingMap.remove(trackId)
                }
            }
        }
        future.complete(result)
    }

    private fun completeAndClearBridgePendingFutures(result: Any?) {
        val snapshot = synchronized(bridgePendingFutures) {
            val list = bridgePendingFutures.values.toList()
            bridgePendingFutures.clear()
            list
        }
        snapshot.forEach { future -> runCatching { future.complete(result) } }
    }

    @Suppress("UNCHECKED_CAST")
    private fun putDecodedColorsIntoAmllCache(
        coversReader: Any,
        trackId: String,
        colors: Any,
    ): Boolean {
        val readerClass = coversReader.javaClass
        val cacheMap = readFieldValue(coversReader, readerClass, "cache") as? MutableMap<Any?, Any?> ?: return false
        val pendingMap = readFieldValue(coversReader, readerClass, "pending") as? MutableMap<*, *>
        val bridgeFuture = synchronized(bridgePendingFutures) { bridgePendingFutures.remove(trackId) }
        synchronized(coversReader) {
            cacheMap[trackId] = colors
            pendingMap?.remove(trackId)
        }
        if (bridgeFuture != null && !bridgeFuture.isDone) {
            val hadConsumer = bridgeFuture.numberOfDependents > 0
            bridgeFuture.complete(colors)
            return hadConsumer
        }
        return false
    }

    private fun evictCoverPaletteCache(
        coversReader: Any,
        trackId: String?,
        clearAll: Boolean,
        removePending: Boolean = true,
    ): Int {
        val readerClass = coversReader.javaClass
        val cacheMap = readFieldValue(coversReader, readerClass, "cache") as? MutableMap<*, *> ?: return 0
        val pendingMap = readFieldValue(coversReader, readerClass, "pending") as? MutableMap<*, *>
        return synchronized(coversReader) {
            if (clearAll || trackId.isNullOrBlank()) {
                val count = cacheMap.size
                cacheMap.clear()
                if (removePending) pendingMap?.clear()
                count
            } else {
                val removed = if (cacheMap.containsKey(trackId)) {
                    cacheMap.remove(trackId)
                    1
                } else {
                    0
                }
                if (removePending) pendingMap?.remove(trackId)
                removed
            }
        }
    }

    private fun scheduleAmllCoverApply(
        runtime: Any,
        runtimeClass: Class<*>,
        mediaItem: Any,
        artworkKey: String,
        colors: Any?,
    ): Boolean {
        val trackKey = readFieldValue(runtime, runtimeClass, "key") as? String ?: return false
        val applyMethod = findApplyCoverMethod(runtimeClass, mediaItem.javaClass, colors?.javaClass) ?: return false
        val enqueueMethod = findEnqueueMethod(runtimeClass)
        if (enqueueMethod != null) {
            val action: () -> Unit = {
                runCatching {
                    applyMethod.invoke(runtime, mediaItem, trackKey, artworkKey, colors)
                }.onFailure { err ->
                    logger.debug(TAG, "AMLL 原生 applyCover 调度异常: ${err.message}")
                }
            }
            enqueueMethod.invoke(runtime, action)
            return true
        }
        applyMethod.invoke(runtime, mediaItem, trackKey, artworkKey, colors)
        return true
    }

    private fun findApplyCoverMethod(
        runtimeClass: Class<*>,
        mediaClass: Class<*>,
        colorsClass: Class<*>?,
    ): Method? {
        return runtimeClass.declaredMethods.firstOrNull { method ->
            method.name == "applyCover" &&
                method.parameterCount == 4 &&
                method.parameterTypes[0].isAssignableFrom(mediaClass) &&
                method.parameterTypes[1] == String::class.java &&
                method.parameterTypes[2] == String::class.java &&
                (colorsClass == null || method.parameterTypes[3].isAssignableFrom(colorsClass))
        }?.apply { trySetAccessible() }
    }

    private fun findCoverLoadRefreshMethod(coversReader: Any): Method? {
        return coversReader.javaClass.declaredMethods.firstOrNull { method ->
            method.name == "load" &&
                method.parameterCount == 2 &&
                method.parameterTypes[0] == String::class.java &&
                method.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }?.apply { trySetAccessible() }
    }

    private fun triggerAmllNativeCacheRefreshOnly(coversReader: Any, trackId: String) {
        val loadRefresh = findCoverLoadRefreshMethod(coversReader) ?: return
        runCatching {
            loadRefresh.invoke(coversReader, trackId, true)
        }.onFailure { err ->
            logger.debug(TAG, "AMLL 原生封面缓存刷新跳过: ${err.message}")
        }
    }

    private fun scheduleAmllNativeCoverRefreshAndApply(
        runtime: Any,
        runtimeClass: Class<*>,
        coversReader: Any,
        mediaItem: Any,
        trackId: String,
        expectedGeneration: Long,
    ): Boolean {
        val loadRefresh = findCoverLoadRefreshMethod(coversReader) ?: return false
        val future = runCatching {
            loadRefresh.invoke(coversReader, trackId, true) as? CompletableFuture<*>
        }.onFailure { err ->
            logger.debug(TAG, "调用 AMLL CoverPaletteReader.load(trackId, true) 失败: ${err.message}")
        }.getOrNull() ?: return false

        future.whenComplete { refreshedColors, err ->
            if (err != null) {
                logger.debug(TAG, "AMLL 原生封面重读异常: ${err.message}")
                return@whenComplete
            }
            if (syncGeneration.get() != expectedGeneration) return@whenComplete
            runCatching {
                val closedNow = readFieldValue(runtime, runtimeClass, "closed") as? Boolean ?: false
                if (closedNow) return@runCatching
                val currentMedia = readFieldValue(runtime, runtimeClass, "selectedMedia")
                    ?: invokeNoArgMethod(runtime, runtimeClass, "currentMediaItem")
                val currentId = extractMediaProp(currentMedia, "getId")?.takeIf(String::isNotBlank)
                if (currentId != null && currentId != trackId) return@runCatching
                val targetMedia = currentMedia ?: mediaItem
                val applied = scheduleAmllCoverApply(runtime, runtimeClass, targetMedia, trackId, refreshedColors)
                if (!applied) {
                    scheduleAmllSelectReload(runtime, runtimeClass, targetMedia)
                }
            }.onFailure { applyErr ->
                logger.debug(TAG, "AMLL 原生封面回写展示层异常: ${applyErr.message}")
            }
        }
        return true
    }

    private fun scheduleAmllSelectReload(
        runtime: Any,
        runtimeClass: Class<*>,
        mediaItem: Any,
    ): Boolean {
        val selectMethod = findSelectMethod(runtimeClass, mediaItem.javaClass) ?: return false
        val invokeSelect: () -> Unit = {
            runCatching {
                if (selectMethod.parameterCount == 3) {
                    selectMethod.invoke(runtime, mediaItem, true, false)
                } else {
                    selectMethod.invoke(runtime, mediaItem, true)
                }
            }.onFailure { err ->
                logger.debug(TAG, "AMLL 异步封面重载执行异常: ${err.message}")
            }
        }
        val enqueueMethod = findEnqueueMethod(runtimeClass)
        if (enqueueMethod != null) {
            enqueueMethod.invoke(runtime, invokeSelect)
            return true
        }
        invokeSelect()
        return true
    }

    private fun inspectPresentationState(runtime: Any, runtimeClass: Class<*>): PresentationState = runCatching {
        val flow = invokeNoArgMethod(runtime, runtimeClass, "getPresentation")
            ?: readFieldValue(runtime, runtimeClass, "mutablePresentation")
            ?: return PresentationState(hasArtwork = false, loading = false, summary = "")
        val valueMethod = generateSequence<Class<*>>(flow.javaClass) { it.superclass }
            .flatMap { it.methods.asSequence() }
            .firstOrNull { it.name == "getValue" && it.parameterCount == 0 }
            ?: return PresentationState(hasArtwork = false, loading = false, summary = "")
        valueMethod.trySetAccessible()
        val presentation = valueMethod.invoke(flow)
            ?: return PresentationState(hasArtwork = false, loading = false, summary = "")
        val artwork = presentation.javaClass.methods
            .firstOrNull { it.name == "getArtwork" && it.parameterCount == 0 }
            ?.invoke(presentation)
        val loading = (presentation.javaClass.methods
            .firstOrNull { it.name == "getArtworkLoading" && it.parameterCount == 0 }
            ?.invoke(presentation) as? Boolean) ?: false
        val sizeText = if (artwork != null) {
            "ready(${artwork.javaClass.simpleName})"
        } else {
            "null"
        }
        PresentationState(
            hasArtwork = artwork != null,
            loading = loading,
            summary = "presentation[artwork=$sizeText, loading=$loading]",
        )
    }.getOrDefault(PresentationState(hasArtwork = false, loading = false, summary = ""))

    private fun extractMediaProp(media: Any?, getterName: String): String? {
        if (media == null) return null
        return runCatching {
            media.javaClass.methods
                .firstOrNull { it.name == getterName && it.parameterCount == 0 }
                ?.invoke(media)
                ?.toString()
        }.getOrNull()
    }

    private fun readFieldValue(target: Any, clazz: Class<*>, fieldName: String): Any? {
        val field: Field = generateSequence<Class<*>>(clazz) { it.superclass }
            .mapNotNull { c -> runCatching { c.getDeclaredField(fieldName) }.getOrNull() }
            .firstOrNull() ?: return null
        field.trySetAccessible()
        return field.get(target)
    }

    private fun invokeNoArgMethod(target: Any, clazz: Class<*>, methodName: String): Any? {
        val method: Method = generateSequence<Class<*>>(clazz) { it.superclass }
            .mapNotNull { c -> runCatching { c.getDeclaredMethod(methodName) }.getOrNull() }
            .firstOrNull() ?: return null
        method.trySetAccessible()
        return method.invoke(target)
    }

    private fun findSelectMethod(runtimeClass: Class<*>, mediaClass: Class<*>): Method? {
        val twoArg = runtimeClass.declaredMethods.firstOrNull { method ->
            method.name == "select" &&
                method.parameterCount == 2 &&
                method.parameterTypes[0].isAssignableFrom(mediaClass) &&
                method.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        if (twoArg != null) {
            return twoArg.apply { trySetAccessible() }
        }
        return runtimeClass.declaredMethods.firstOrNull { method ->
            method.name == "select" &&
                method.parameterCount == 3 &&
                method.parameterTypes[0].isAssignableFrom(mediaClass) &&
                method.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                method.parameterTypes[2] == Boolean::class.javaPrimitiveType
        }?.apply { trySetAccessible() }
    }

    private fun findEnqueueMethod(runtimeClass: Class<*>): Method? {
        return runtimeClass.declaredMethods.firstOrNull { method ->
            method.name == "enqueue" &&
                method.parameterCount == 1 &&
                method.parameterTypes[0].name == "kotlin.jvm.functions.Function0"
        }?.apply { trySetAccessible() }
    }

    companion object {
        private const val TAG = "AmllCompatBridge"
        private const val AMLL_PLUGIN_ID = "io.github.gaboron.amllspw"
        private const val AMLL_PLUGIN_CLASS = "io.github.gaboron.amllspw.host.AmllPlugin"
        private const val AMLL_REBUILT_PLAYER_MBEAN = "io.github.gaboron.amllspw:type=RebuiltPlayer,version=2"
        private const val AMLL_MAX_DECODE_EDGE_PX = 1024
        private const val AMLL_PASSTHROUGH_MAX_BYTES = 512 * 1024
        private const val MAX_NORMALIZED_CACHE_ENTRIES = 16
        private const val MAX_INJECTED_TRACK_REFS = 32
        private const val SETTLE_DELAY_FAST_MS = 150L
        private const val SETTLE_DELAY_SLOW_MS = 450L

        fun defaultProbeRebuiltPlayerMBean(): Boolean = runCatching {
            val server = ManagementFactory.getPlatformMBeanServer()
            val name = ObjectName(AMLL_REBUILT_PLAYER_MBEAN)
            if (!server.isRegistered(name)) return false
            (server.getAttribute(name, "Active") as? Boolean)
                ?: (server.invoke(name, "isActive", emptyArray(), emptyArray()) as? Boolean)
                ?: false
        }.getOrDefault(false)

        fun defaultResolveLiveAmllRuntime(): Any? = runCatching {
            val pluginManager = locatePf4jPluginManager() ?: return null
            val getPlugin = pluginManager.javaClass.getMethod("getPlugin", String::class.java)
            val wrapper = getPlugin.invoke(pluginManager, AMLL_PLUGIN_ID) ?: return null
            val state = runCatching {
                wrapper.javaClass.getMethod("getPluginState").invoke(wrapper)?.toString()
            }.getOrNull()
            if (state != null && !state.equals("STARTED", ignoreCase = true)) {
                return null
            }
            val amllClassLoader = wrapper.javaClass.getMethod("getPluginClassLoader").invoke(wrapper) as? ClassLoader
                ?: return null
            val amllPluginClass = Class.forName(AMLL_PLUGIN_CLASS, false, amllClassLoader)
            val currentField = runCatching { amllPluginClass.getDeclaredField("current") }.getOrNull()
            if (currentField != null) {
                currentField.trySetAccessible()
                return currentField.get(null)
            }
            val companion = runCatching { amllPluginClass.getField("Companion").get(null) }.getOrNull()
            companion?.javaClass?.methods
                ?.firstOrNull { it.name == "getCurrent" && it.parameterCount == 0 }
                ?.invoke(companion)
        }.getOrNull()

        private fun locatePf4jPluginManager(): Any? {
            val roots = listOfNotNull(
                runCatching { WorkshopApi.manager }.getOrNull(),
                runCatching { WorkshopApi.instance }.getOrNull(),
            )
            for (root in roots) {
                findPf4jPluginManagerInObject(root, depth = 0)?.let { return it }
            }
            return null
        }

        private fun findPf4jPluginManagerInObject(obj: Any?, depth: Int): Any? {
            if (obj == null || depth > 2) return null
            val clazz = obj.javaClass
            if (isPf4jPluginManager(clazz)) return obj
            var cursor: Class<*>? = clazz
            while (cursor != null && cursor != Any::class.java) {
                for (field in cursor.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                    val value = runCatching {
                        field.trySetAccessible()
                        field.get(obj)
                    }.getOrNull() ?: continue
                    if (isPf4jPluginManager(value.javaClass)) {
                        return value
                    }
                    if (depth < 2 && (value.javaClass.name.startsWith("com.xuncorp.") ||
                            value.javaClass.name.startsWith("androidx.compose.ui."))
                    ) {
                        findPf4jPluginManagerInObject(value, depth + 1)?.let { return it }
                    }
                }
                cursor = cursor.superclass
            }
            return null
        }

        private fun isPf4jPluginManager(clazz: Class<*>): Boolean {
            return generateSequence<Class<*>>(clazz) { it.superclass }.any { c ->
                c.name == "org.pf4j.PluginManager" ||
                    c.interfaces.any { it.name == "org.pf4j.PluginManager" }
            }
        }
    }
}

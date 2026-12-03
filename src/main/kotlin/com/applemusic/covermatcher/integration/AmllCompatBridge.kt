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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
        clearNormalizedCache()
        val wasInjected = injectedIntoAmll.getAndSet(false)
        if (wasInjected) {
            runSyncInternal(
                trackId = currentTrackId,
                songPath = null,
                clearAllCache = true,
                injectCover = false,
                reason = "disable-restore",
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
        if (clearAllCache) {
            clearNormalizedCache()
        }
        dispatchSync(
            trackId = trackId,
            songPath = songPath,
            clearAllCache = clearAllCache,
            injectCover = overrideActive,
            reason = reason,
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

    private fun dispatchSync(
        trackId: String?,
        songPath: String?,
        clearAllCache: Boolean,
        injectCover: Boolean,
        reason: String,
    ) {
        if (!asyncDispatch) {
            runSyncInternal(trackId, songPath, clearAllCache, injectCover, reason)
            return
        }
        val executor = worker ?: run {
            ensureWorkerStarted()
            worker
        }
        if (executor == null || executor.isShutdown) {
            runSyncInternal(trackId, songPath, clearAllCache, injectCover, reason)
            return
        }
        runCatching {
            executor.execute {
                if (enabled.get()) {
                    runSyncInternal(trackId, songPath, clearAllCache, injectCover, reason)
                }
            }
            // 启动或切歌时 AMLL 的 onTrackChanged 可能晚几十毫秒到达；
            // 若首次同步时尚未选中曲目，150ms 后补一次轻量校验，确保零竞态。
            if (injectCover && (reason == "track-changed" || reason == "enable")) {
                executor.schedule(
                    {
                        if (enabled.get()) {
                            runSyncInternal(
                                trackId = trackId,
                                songPath = songPath,
                                clearAllCache = false,
                                injectCover = true,
                                reason = "$reason-settle",
                            )
                        }
                    },
                    250L,
                    TimeUnit.MILLISECONDS,
                )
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
    ) {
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

            val effectiveTrackId = extractMediaProp(selectedMedia, "getId")
                ?.takeIf(String::isNotBlank)
                ?: trackId?.takeIf(String::isNotBlank)
            val effectiveSongPath = extractMediaProp(selectedMedia, "getPath")
                ?.takeIf(String::isNotBlank)
                ?: songPath?.takeIf(String::isNotBlank)

            // 去重保护：短时间内连续触发的 track-changed / settle，若当前曲目已在 AMLL 缓存且 presentation.artwork 非空，跳过重复解码
            if (!clearAllCache && injectCover &&
                (reason == "track-changed" || reason.endsWith("-settle")) &&
                coversReader != null && effectiveTrackId != null
            ) {
                val presCheck = inspectPresentationSummary(runtime, runtimeClass)
                if (presCheck.contains("artwork=ready") && hasNonNullCacheEntry(coversReader, effectiveTrackId)) {
                    return
                }
            }

            var evictedCount = 0
            var injectedColors = false
            if (coversReader != null) {
                if (clearAllCache) {
                    evictedCount = evictCoverPaletteCache(coversReader, effectiveTrackId, clearAll = true)
                }
                if (injectCover && effectiveTrackId != null) {
                    val coverFile = runCatching {
                        coverPathResolver(effectiveTrackId, effectiveSongPath)
                    }.getOrNull()
                    if (coverFile != null && Files.isRegularFile(coverFile)) {
                        val bytes = loadAmllFriendlyCoverBytes(coverFile)
                            ?: runCatching { Files.readAllBytes(coverFile) }.getOrNull()
                        if (bytes != null && bytes.isNotEmpty()) {
                            val decodedColors = decodeWithAmllReader(coversReader, bytes)
                            if (decodedColors != null) {
                                putDecodedColorsIntoAmllCache(coversReader, effectiveTrackId, decodedColors)
                                injectedColors = true
                                injectedIntoAmll.set(true)
                            }
                        }
                    } else if (!clearAllCache) {
                        // 当前曲目无替换封面：确保不会残留旧的 null/替换缓存
                        evictedCount = evictCoverPaletteCache(coversReader, effectiveTrackId, clearAll = false)
                    }
                } else if (!injectCover && !clearAllCache) {
                    evictedCount = evictCoverPaletteCache(coversReader, effectiveTrackId, clearAll = true)
                }
            }

            var reloadScheduled = false
            if (selectedMedia != null && (injectedColors || evictedCount > 0 || !injectCover || clearAllCache)) {
                reloadScheduled = scheduleAmllSelectReload(runtime, runtimeClass, selectedMedia)
            }

            val rebuiltActive = runCatching { rebuiltPlayerActiveProbe() }.getOrDefault(false)
            val presentationSummary = inspectPresentationSummary(runtime, runtimeClass)
            lastReloadSummary = if (injectedColors) {
                "已注入替换封面 ($reason)"
            } else {
                "已同步 ($reason): 驱逐=$evictedCount, 重载=${if (reloadScheduled) "已调度" else "待切歌"}"
            }
            logger.info(
                TAG,
                "AMLL 封面兼容刷新 ($reason): trackId=${effectiveTrackId ?: "<none>"} " +
                    "injected=$injectedColors evicted=$evictedCount reloadScheduled=$reloadScheduled " +
                    "rebuiltPlayer=$rebuiltActive $presentationSummary",
            )
        }.onFailure { error ->
            lastReloadSummary = "AMLL 兼容同步异常（已安全降级）: ${error.message}"
            logger.warn(TAG, "AMLL 兼容刷新异常（已安全降级，不影响主功能）: $reason", error)
        }
    }

    private fun hasNonNullCacheEntry(coversReader: Any, trackId: String): Boolean = runCatching {
        val cacheMap = readFieldValue(coversReader, coversReader.javaClass, "cache") as? Map<*, *> ?: return false
        synchronized(coversReader) {
            cacheMap[trackId] != null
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
    private fun putDecodedColorsIntoAmllCache(
        coversReader: Any,
        trackId: String,
        colors: Any,
    ) {
        val readerClass = coversReader.javaClass
        val cacheMap = readFieldValue(coversReader, readerClass, "cache") as? MutableMap<Any?, Any?> ?: return
        val pendingMap = readFieldValue(coversReader, readerClass, "pending") as? MutableMap<*, *>
        synchronized(coversReader) {
            cacheMap[trackId] = colors
            pendingMap?.remove(trackId)
        }
    }

    private fun evictCoverPaletteCache(
        coversReader: Any,
        trackId: String?,
        clearAll: Boolean,
    ): Int {
        val readerClass = coversReader.javaClass
        val cacheMap = readFieldValue(coversReader, readerClass, "cache") as? MutableMap<*, *> ?: return 0
        val pendingMap = readFieldValue(coversReader, readerClass, "pending") as? MutableMap<*, *>
        return synchronized(coversReader) {
            if (clearAll || trackId.isNullOrBlank()) {
                val count = cacheMap.size
                cacheMap.clear()
                pendingMap?.clear()
                count
            } else {
                val removed = if (cacheMap.containsKey(trackId)) {
                    cacheMap.remove(trackId)
                    1
                } else {
                    0
                }
                pendingMap?.remove(trackId)
                removed
            }
        }
    }

    private fun scheduleAmllSelectReload(
        runtime: Any,
        runtimeClass: Class<*>,
        mediaItem: Any,
    ): Boolean {
        val selectMethod = findSelectMethod(runtimeClass, mediaItem.javaClass) ?: return false
        val enqueueMethod = findEnqueueMethod(runtimeClass)
        if (enqueueMethod != null) {
            val action: () -> Unit = {
                runCatching {
                    selectMethod.invoke(runtime, mediaItem, true)
                }.onFailure { err ->
                    logger.debug(TAG, "AMLL 异步封面重载执行异常: ${err.message}")
                }
            }
            enqueueMethod.invoke(runtime, action)
            return true
        }
        selectMethod.invoke(runtime, mediaItem, true)
        return true
    }

    private fun inspectPresentationSummary(runtime: Any, runtimeClass: Class<*>): String = runCatching {
        val flow = invokeNoArgMethod(runtime, runtimeClass, "getPresentation")
            ?: readFieldValue(runtime, runtimeClass, "mutablePresentation")
            ?: return ""
        val valueMethod = generateSequence<Class<*>>(flow.javaClass) { it.superclass }
            .flatMap { it.methods.asSequence() }
            .firstOrNull { it.name == "getValue" && it.parameterCount == 0 }
            ?: return ""
        valueMethod.trySetAccessible()
        val presentation = valueMethod.invoke(flow) ?: return ""
        val artwork = presentation.javaClass.methods
            .firstOrNull { it.name == "getArtwork" && it.parameterCount == 0 }
            ?.invoke(presentation)
        val loading = presentation.javaClass.methods
            .firstOrNull { it.name == "getArtworkLoading" && it.parameterCount == 0 }
            ?.invoke(presentation)
        val sizeText = if (artwork != null) {
            "ready(${artwork.javaClass.simpleName})"
        } else {
            "null"
        }
        "presentation[artwork=$sizeText, loading=$loading]"
    }.getOrDefault("")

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
        return runtimeClass.declaredMethods.firstOrNull { method ->
            method.name == "select" &&
                method.parameterCount == 2 &&
                method.parameterTypes[0].isAssignableFrom(mediaClass) &&
                method.parameterTypes[1] == Boolean::class.javaPrimitiveType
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

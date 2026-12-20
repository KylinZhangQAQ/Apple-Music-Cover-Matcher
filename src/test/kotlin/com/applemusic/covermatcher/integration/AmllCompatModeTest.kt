package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.application.PluginSettings
import com.applemusic.covermatcher.diagnostics.PluginLogger
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AmllCompatModeTest {

    @Suppress("unused")
    private class FakeCoverPaletteReader {
        val cache: MutableMap<String, Any?> = LinkedHashMap()
        val pending: MutableMap<String, Any?> = LinkedHashMap()
        val decodeCalls = AtomicInteger(0)

        fun decode(bytes: ByteArray): Any {
            decodeCalls.incrementAndGet()
            return "decoded-colors:${bytes.size}"
        }
    }

    @Suppress("unused")
    private class FakeMediaItem(
        private val id: String,
        private val path: String,
    ) {
        fun getId(): String = id
        fun getPath(): String = path
    }

    @Suppress("unused")
    private class FakePresentation(
        private val artwork: Any?,
        private val loading: Boolean,
    ) {
        fun getArtwork(): Any? = artwork
        fun getArtworkLoading(): Boolean = loading
    }

    @Suppress("unused")
    private class FakePresentationFlow(
        @Volatile var current: FakePresentation,
    ) {
        fun getValue(): FakePresentation = current
    }

    @Suppress("unused")
    private class FakeAmllRuntime(
        val covers: FakeCoverPaletteReader,
        @Volatile var selectedMedia: Any? = "fake-media-item",
        @Volatile var closed: Boolean = false,
        val mutablePresentation: FakePresentationFlow = FakePresentationFlow(FakePresentation(null, false)),
    ) {
        val enqueueCalls = AtomicInteger(0)
        val selectCalls = AtomicInteger(0)
        val selectedIds = java.util.Collections.synchronizedList(mutableListOf<String>())
        var lastReloadFlag: Boolean? = null

        fun getPresentation(): FakePresentationFlow = mutablePresentation

        fun enqueue(action: () -> Unit) {
            enqueueCalls.incrementAndGet()
            action.invoke()
        }

        fun select(media: Any, reload: Boolean) {
            selectCalls.incrementAndGet()
            lastReloadFlag = reload
            if (media is FakeMediaItem) {
                selectedIds += media.getId()
                val cached = synchronized(covers) { covers.cache[media.getId()] }
                mutablePresentation.current = FakePresentation(artwork = cached, loading = false)
            }
        }
    }

    @Test
    fun amllCompatModeDefaultsToFalseAndStaysIndependentOfMainCoverToggle() {
        val defaults = PluginSettings()
        assertFalse(defaults.amllCompatModeEnabled)
        assertTrue(defaults.overrideMainPlayerCover)

        val toggledMainOffCompatOn = defaults.copy(
            overrideMainPlayerCover = false,
            amllCompatModeEnabled = true,
        )
        assertFalse(toggledMainOffCompatOn.overrideMainPlayerCover)
        assertTrue(toggledMainOffCompatOn.amllCompatModeEnabled)
    }

    @Test
    fun disabledBridgePerformsZeroProbingAndZeroSideEffects() {
        val tempDir = Files.createTempDirectory("amll-compat-disabled-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val resolverCalls = AtomicInteger(0)
            val probeCalls = AtomicInteger(0)
            val bridge = AmllCompatBridge(
                logger = logger,
                runtimeResolver = {
                    resolverCalls.incrementAndGet()
                    null
                },
                rebuiltPlayerActiveProbe = {
                    probeCalls.incrementAndGet()
                    false
                },
            )

            assertFalse(bridge.isEnabled())
            val status = bridge.currentStatus()
            assertFalse(status.compatEnabled)
            assertFalse(status.amllDetected)
            bridge.onCoverStateChanged(
                trackId = "track-1",
                clearAllCache = true,
                overrideActive = true,
                reason = "test-disabled",
            )
            assertNull(bridge.loadAmllFriendlyCoverBytes(tempDir.resolve("missing.jpg")))
            assertEquals("关闭状态下不应探测 AMLL 运行时", 0, resolverCalls.get())
            assertEquals("关闭状态下不应探测 AMLL MBean", 0, probeCalls.get())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun enabledBridgeEvictsNullCacheAndReloadsAcrossThreeToggleCycles() {
        val tempDir = Files.createTempDirectory("amll-compat-cycles-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val sampleCover = tempDir.resolve("sample.jpg")
            val img = BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB)
            ImageIO.write(img, "jpg", sampleCover.toFile())

            val fakeCovers = FakeCoverPaletteReader()
            val fakeRuntime = FakeAmllRuntime(covers = fakeCovers)
            val bridge = AmllCompatBridge(
                logger = logger,
                coverPathResolver = { _, _ -> sampleCover },
                runtimeResolver = { fakeRuntime },
                rebuiltPlayerActiveProbe = { true },
                asyncDispatch = false,
            )

            repeat(3) { round ->
                val trackId = "track-$round"
                fakeCovers.cache[trackId] = null // 模拟 AMLL CoverPaletteReader 锁死 null（导致纯黑）
                fakeCovers.pending[trackId] = "pending"

                val beforeSelect = fakeRuntime.selectCalls.get()
                bridge.enable(currentTrackId = trackId, overrideActive = true)
                bridge.enable(currentTrackId = trackId, overrideActive = true) // 幂等重复调用不应重复触发

                assertTrue(bridge.isEnabled())
                assertNotNull(fakeCovers.cache[trackId])
                assertTrue(fakeCovers.cache[trackId].toString().startsWith("decoded-colors:"))
                assertEquals("重复 enable 不应重复调度 select", beforeSelect + 1, fakeRuntime.selectCalls.get())
                assertEquals(true, fakeRuntime.lastReloadFlag)

                val status = bridge.currentStatus()
                assertTrue(status.compatEnabled)
                assertTrue(status.amllDetected)
                assertTrue(status.rebuiltPlayerActive)

                val beforeDisableSelect = fakeRuntime.selectCalls.get()
                bridge.disable(currentTrackId = trackId)
                bridge.disable(currentTrackId = trackId)
                assertFalse(bridge.isEnabled())
                assertTrue("关闭兼容模式应清空注入的 AMLL 缓存", fakeCovers.cache.isEmpty())
                assertEquals("关闭兼容模式应仅还原一次", beforeDisableSelect + 1, fakeRuntime.selectCalls.get())
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun enabledBridgeDegradesSafelyWhenAmllIsAbsentOrClosed() {
        val tempDir = Files.createTempDirectory("amll-compat-absent-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val absentBridge = AmllCompatBridge(
                logger = logger,
                runtimeResolver = { null },
                rebuiltPlayerActiveProbe = { false },
                asyncDispatch = false,
            )
            absentBridge.enable(currentTrackId = "track-x", overrideActive = true)
            assertTrue(absentBridge.isEnabled())
            val status = absentBridge.currentStatus()
            assertTrue(status.compatEnabled)
            assertFalse(status.amllDetected)
            absentBridge.close()
            assertFalse(absentBridge.isEnabled())

            val closedRuntime = FakeAmllRuntime(covers = FakeCoverPaletteReader(), closed = true)
            val closedBridge = AmllCompatBridge(
                logger = logger,
                runtimeResolver = { closedRuntime },
                rebuiltPlayerActiveProbe = { false },
                asyncDispatch = false,
            )
            closedBridge.enable(currentTrackId = "track-y", overrideActive = true)
            assertEquals("AMLL 已关闭时不应调用 select", 0, closedRuntime.selectCalls.get())
            closedBridge.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun normalizeForAmllImageIoDownscalesOversizedCoverToFastSrgbJpeg() {
        val tempDir = Files.createTempDirectory("amll-compat-img-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val bridge = AmllCompatBridge(logger = logger, runtimeResolver = { null })
            val oversized = BufferedImage(2000, 2000, BufferedImage.TYPE_INT_ARGB)
            val g = oversized.createGraphics()
            g.color = Color(210, 60, 90, 255)
            g.fillRect(0, 0, 2000, 2000)
            g.dispose()

            val rawOut = ByteArrayOutputStream()
            ImageIO.write(oversized, "png", rawOut)
            val normalized = bridge.normalizeForAmllImageIo(rawOut.toByteArray())
            assertNotNull(normalized)

            val decoded = ImageIO.read(ByteArrayInputStream(normalized))
            assertNotNull(decoded)
            assertEquals(1024, decoded.width)
            assertEquals(1024, decoded.height)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun staleSelectedMediaDuringTrackChangePreInjectsNewTrackWithoutReloadingOldTrack() {
        val tempDir = Files.createTempDirectory("amll-compat-stale-media-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val coverB = tempDir.resolve("coverB.jpg")
            ImageIO.write(BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB), "jpg", coverB.toFile())

            val fakeCovers = FakeCoverPaletteReader()
            val mediaA = FakeMediaItem("track-A", "D:/Music/A.flac")
            val mediaB = FakeMediaItem("track-B", "D:/Music/B.flac")
            // 模拟切歌瞬间 AMLL 的 selectedMedia 仍滞后停留在旧歌 A
            val fakeRuntime = FakeAmllRuntime(
                covers = fakeCovers,
                selectedMedia = mediaA,
                mutablePresentation = FakePresentationFlow(FakePresentation(artwork = "old-art-A", loading = false)),
            )
            val bridge = AmllCompatBridge(
                logger = logger,
                coverPathResolver = { id, _ -> if (id == "track-B") coverB else null },
                runtimeResolver = { fakeRuntime },
                rebuiltPlayerActiveProbe = { true },
                asyncDispatch = false,
            )
            bridge.enable(currentTrackId = "track-A", overrideActive = true)
            val selectsBefore = fakeRuntime.selectCalls.get()

            // 切换到新歌 B，此时 selectedMedia 仍是旧歌 A
            bridge.onCoverStateChanged(
                trackId = "track-B",
                songPath = "D:/Music/B.flac",
                clearAllCache = false,
                overrideActive = true,
                reason = "track-changed",
            )

            assertNotNull("应优先为新歌 B 预注入缓存", fakeCovers.cache["track-B"])
            assertEquals("selectedMedia 仍为旧歌 A 时绝不可误重载 A", selectsBefore, fakeRuntime.selectCalls.get())

            // 模拟 AMLL 稍后更新 selectedMedia 为 B，且 presentation 处于纯黑状态
            fakeRuntime.selectedMedia = mediaB
            fakeRuntime.mutablePresentation.current = FakePresentation(artwork = null, loading = false)
            bridge.onCoverStateChanged(
                trackId = "track-B",
                songPath = "D:/Music/B.flac",
                clearAllCache = false,
                overrideActive = true,
                reason = "track-changed-settle-150ms",
            )
            assertEquals("selectedMedia 对齐 B 后应调度重载 B", "track-B", fakeRuntime.selectedIds.lastOrNull())
            assertNotNull("重载后 B 的 artwork 应恢复非空", fakeRuntime.mutablePresentation.current.getArtwork())
            bridge.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun rapidTrackSwitchingCancelsStaleSettleTasksAndDisplaysLatestTrackOnly() {
        val tempDir = Files.createTempDirectory("amll-compat-rapid-switch-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val coverA = tempDir.resolve("A.jpg")
            val coverB = tempDir.resolve("B.jpg")
            val coverC = tempDir.resolve("C.jpg")
            ImageIO.write(BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB), "jpg", coverA.toFile())
            ImageIO.write(BufferedImage(120, 120, BufferedImage.TYPE_INT_RGB), "jpg", coverB.toFile())
            ImageIO.write(BufferedImage(140, 140, BufferedImage.TYPE_INT_RGB), "jpg", coverC.toFile())

            val fakeCovers = FakeCoverPaletteReader()
            val mediaA = FakeMediaItem("track-A", "D:/Music/A.flac")
            val mediaB = FakeMediaItem("track-B", "D:/Music/B.flac")
            val mediaC = FakeMediaItem("track-C", "D:/Music/C.flac")
            val fakeRuntime = FakeAmllRuntime(covers = fakeCovers, selectedMedia = mediaA)

            val bridge = AmllCompatBridge(
                logger = logger,
                coverPathResolver = { id, _ ->
                    when (id) {
                        "track-A" -> coverA
                        "track-B" -> coverB
                        "track-C" -> coverC
                        else -> null
                    }
                },
                runtimeResolver = { fakeRuntime },
                rebuiltPlayerActiveProbe = { true },
                asyncDispatch = true,
            )
            bridge.enable(currentTrackId = "track-A", overrideActive = true)

            // 模拟 30ms 内快速连切 A -> B -> C，且 AMLL 最终停留在 C（并模拟一次偶发纯黑）
            fakeRuntime.selectedMedia = mediaB
            bridge.onCoverStateChanged("track-B", "D:/Music/B.flac", clearAllCache = false, overrideActive = true, reason = "track-changed")
            Thread.sleep(20)
            fakeRuntime.selectedMedia = mediaC
            fakeRuntime.mutablePresentation.current = FakePresentation(artwork = null, loading = false)
            fakeCovers.cache["track-C"] = null // 模拟 AMLL 异步加载覆写为 null（纯黑）
            bridge.onCoverStateChanged("track-C", "D:/Music/C.flac", clearAllCache = false, overrideActive = true, reason = "track-changed")

            // 等待两段 settle 校验完成
            Thread.sleep(650)

            assertNotNull("最终曲目 C 缓存应非空", fakeCovers.cache["track-C"])
            assertNotNull("最终曲目 C 展示封面应非空（不黑屏）", fakeRuntime.mutablePresentation.current.getArtwork())
            assertEquals("最后一次重载必须是当前曲目 C", "track-C", fakeRuntime.selectedIds.lastOrNull())
            bridge.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun unmappedTrackLoadingNativeCoverIsNotInterruptedByBridge() {
        val tempDir = Files.createTempDirectory("amll-compat-unmapped-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val fakeCovers = FakeCoverPaletteReader()
            val unmappedMedia = FakeMediaItem("track-unmapped", "D:/Music/Unmapped.flac")
            fakeCovers.pending["track-unmapped"] = "amll-in-flight-native-load"

            val fakeRuntime = FakeAmllRuntime(
                covers = fakeCovers,
                selectedMedia = unmappedMedia,
                mutablePresentation = FakePresentationFlow(FakePresentation(artwork = null, loading = true)),
            )
            val bridge = AmllCompatBridge(
                logger = logger,
                coverPathResolver = { _, _ -> null }, // 无替换封面
                runtimeResolver = { fakeRuntime },
                rebuiltPlayerActiveProbe = { true },
                asyncDispatch = false,
            )
            bridge.enable(currentTrackId = "track-unmapped", overrideActive = true)
            // 重新放置 pending，模拟切歌到无替换封面曲目时 AMLL 正在加载原生封面
            fakeCovers.pending["track-unmapped"] = "amll-in-flight-native-load"
            bridge.onCoverStateChanged(
                trackId = "track-unmapped",
                songPath = "D:/Music/Unmapped.flac",
                clearAllCache = false,
                overrideActive = true,
                reason = "track-changed",
            )

            assertTrue(
                "无替换封面且从未注入过的曲目，绝不可删除 AMLL 正在执行的 pending 任务",
                fakeCovers.pending.containsKey("track-unmapped"),
            )
            bridge.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun coldStartTrackChangePrimesPendingFutureSoAmllPreservesGradientTransition() {
        val tempDir = Files.createTempDirectory("amll-compat-cold-gradient-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val coverB = tempDir.resolve("coverB.jpg")
            ImageIO.write(BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB), "jpg", coverB.toFile())

            val decodeGate = java.util.concurrent.CountDownLatch(1)
            val decodeEntered = java.util.concurrent.CountDownLatch(1)
            val slowCovers = object {
                @Suppress("unused")
                val cache: MutableMap<String, Any?> = LinkedHashMap()
                @Suppress("unused")
                val pending: MutableMap<String, Any?> = LinkedHashMap()

                @Suppress("unused")
                fun decode(bytes: ByteArray): Any {
                    decodeEntered.countDown()
                    decodeGate.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    return "cold-decoded-colors:${bytes.size}"
                }
            }
            val mediaA = FakeMediaItem("track-A", "D:/Music/A.flac")
            val mediaB = FakeMediaItem("track-B", "D:/Music/B.flac")
            val runtime = object {
                @Suppress("unused")
                val covers: Any = slowCovers
                @Volatile
                @Suppress("unused")
                var selectedMedia: Any? = mediaA
                @Volatile
                @Suppress("unused")
                var closed: Boolean = false
                @Suppress("unused")
                val mutablePresentation = FakePresentationFlow(FakePresentation(artwork = "bg-A", loading = false))
                @Suppress("unused")
                fun getPresentation() = mutablePresentation
                @Suppress("unused")
                fun enqueue(action: () -> Unit) = action.invoke()
                @Suppress("unused")
                fun select(media: Any, reload: Boolean) {}
            }

            val bridge = AmllCompatBridge(
                logger = logger,
                coverPathResolver = { id, _ -> if (id == "track-B") coverB else null },
                runtimeResolver = { runtime },
                rebuiltPlayerActiveProbe = { true },
                asyncDispatch = true,
            )
            bridge.enable(currentTrackId = null, overrideActive = true)

            // 模拟首次冷加载切歌 A -> B
            bridge.onCoverStateChanged(
                trackId = "track-B",
                songPath = "D:/Music/B.flac",
                clearAllCache = false,
                overrideActive = true,
                reason = "track-changed",
            )

            // 切歌返回瞬间，covers.pending["track-B"] 应已存在未完成的 CompletableFuture
            val primedFuture = synchronized(slowCovers) {
                slowCovers.pending["track-B"] as? java.util.concurrent.CompletableFuture<*>
            }
            assertNotNull("冷加载切歌瞬间应同步占位 pending Future", primedFuture)
            assertFalse("解码完成前 Future 应保持未完成（AMLL 保持 artworkLoading=true 锁住旧背景）", primedFuture!!.isDone)

            // 模拟 AMLL 原生 covers.load("track-B") 复用该 Future 并挂载原生 applyCover 回调
            val receivedByAmllNative = java.util.concurrent.atomic.AtomicReference<Any?>(null)
            val callbackDone = java.util.concurrent.CountDownLatch(1)
            runtime.selectedMedia = mediaB
            primedFuture.thenAccept { colors ->
                receivedByAmllNative.set(colors)
                runtime.mutablePresentation.current = FakePresentation(artwork = colors, loading = false)
                callbackDone.countDown()
            }

            // 放行冷启动解码
            assertTrue(decodeEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            decodeGate.countDown()
            assertTrue("解码完成后 AMLL 原生回调应被自动触发", callbackDone.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(
                "AMLL 原生回调应直接收到有效 Colors",
                receivedByAmllNative.get().toString().startsWith("cold-decoded-colors:"),
            )
            assertNotNull("缓存应已写入新曲目 Colors", slowCovers.cache["track-B"])
            bridge.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun disableCompletesPendingBridgeFutureSoAmllNeverStaysStuckInLoading() {
        val tempDir = Files.createTempDirectory("amll-compat-disable-pending-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val coverB = tempDir.resolve("coverB.jpg")
            ImageIO.write(BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "jpg", coverB.toFile())

            val fakeCovers = FakeCoverPaletteReader()
            val fakeRuntime = FakeAmllRuntime(covers = fakeCovers, selectedMedia = FakeMediaItem("track-B", "D:/Music/B.flac"))
            val bridge = AmllCompatBridge(
                logger = logger,
                coverPathResolver = { _, _ -> coverB },
                runtimeResolver = { fakeRuntime },
                rebuiltPlayerActiveProbe = { true },
                asyncDispatch = true,
            )
            bridge.enable(currentTrackId = null, overrideActive = true)
            bridge.onCoverStateChanged("track-B", "D:/Music/B.flac", clearAllCache = false, overrideActive = true, reason = "track-changed")
            val primed = synchronized(fakeCovers) { fakeCovers.pending["track-B"] as? java.util.concurrent.CompletableFuture<*> }
            bridge.disable(currentTrackId = "track-B")
            if (primed != null) {
                assertTrue("关闭兼容模式时必须安全完成托管 Future", primed.isDone)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Suppress("unused")
    private class FakeAmll132CoverPaletteReader(
        private val nativeCoverSupplier: (String) -> Any?,
    ) {
        // 模拟 AMLL 1.3.2 的 NativeHandle 非 Map 缓存结构
        val cache: Any = Object()
        val pending: MutableMap<String, Any?> = LinkedHashMap()
        val loadRefreshCalls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val pendingRefreshFutures = java.util.Collections.synchronizedMap(mutableMapOf<String, java.util.concurrent.CompletableFuture<Any?>>())
        var deferRefreshFuture: Boolean = false

        fun decode(bytes: ByteArray): Any = "amll132-decoded:${bytes.size}"

        fun load(trackId: String, refresh: Boolean): java.util.concurrent.CompletableFuture<Any?> {
            loadRefreshCalls += trackId to refresh
            if (deferRefreshFuture) {
                val future = java.util.concurrent.CompletableFuture<Any?>()
                pendingRefreshFutures[trackId] = future
                return future
            }
            return java.util.concurrent.CompletableFuture.completedFuture(nativeCoverSupplier(trackId))
        }
    }

    @Suppress("unused")
    private class FakeAmll132Runtime(
        val covers: FakeAmll132CoverPaletteReader,
        @Volatile var selectedMedia: Any?,
        @Volatile var key: String = "track-key-1",
        @Volatile var closed: Boolean = false,
        val mutablePresentation: FakePresentationFlow = FakePresentationFlow(FakePresentation("initial-native", false)),
    ) {
        val applyCalls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Any?>>())
        val select3ArgCalls = AtomicInteger(0)

        fun getPresentation(): FakePresentationFlow = mutablePresentation

        fun enqueue(action: () -> Unit) {
            action.invoke()
        }

        fun applyCover(media: Any, trackKey: String, artworkKey: String, colors: Any?) {
            applyCalls += artworkKey to colors
            mutablePresentation.current = FakePresentation(artwork = colors, loading = false)
        }

        fun select(media: Any, reload: Boolean, metadataChanged: Boolean) {
            select3ArgCalls.incrementAndGet()
        }
    }

    @Test
    fun amll132ApplyRemoveAndTrackSwitchImmediatelyUpdateBigArtworkWithoutReplay() {
        val tempDir = Files.createTempDirectory("amll-132-refresh-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val albumCover = tempDir.resolve("album_cover.jpg")
            val singleCover = tempDir.resolve("single_cover.jpg")
            ImageIO.write(BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "jpg", albumCover.toFile())
            val singleImg = BufferedImage(96, 96, BufferedImage.TYPE_INT_RGB).apply {
                createGraphics().apply {
                    color = Color.RED
                    fillRect(0, 0, 96, 96)
                    dispose()
                }
            }
            ImageIO.write(singleImg, "jpg", singleCover.toFile())

            var activeMapping: java.nio.file.Path? = null
            val mediaA = FakeMediaItem("track-A", "D:/Music/A.flac")
            val mediaB = FakeMediaItem("track-B", "D:/Music/B.flac")
            val fakeCovers = FakeAmll132CoverPaletteReader { id -> "native-embedded:$id" }
            val fakeRuntime = FakeAmll132Runtime(covers = fakeCovers, selectedMedia = mediaA)

            val bridge = AmllCompatBridge(
                logger = logger,
                coverPathResolver = { id, _ -> if (id == "track-A") activeMapping else null },
                runtimeResolver = { fakeRuntime },
                rebuiltPlayerActiveProbe = { true },
                asyncDispatch = false,
            )

            bridge.enable(currentTrackId = "track-A", currentTrackPath = "D:/Music/A.flac", overrideActive = true)

            // 1. AMLL 1.3.2 开启：获取单曲独立封面 -> 立即通过 applyCover 更新大图并同步原生缓存
            activeMapping = singleCover
            bridge.onCoverStateChanged(
                trackId = "track-A",
                songPath = "D:/Music/A.flac",
                clearAllCache = true,
                overrideActive = true,
                reason = "cover-cache-invalidated",
            )
            val singleArtwork = fakeRuntime.mutablePresentation.current.getArtwork() as? String
            assertNotNull(singleArtwork)
            assertTrue("获取封面后 AMLL 大图必须立即更新为新解码封面", singleArtwork!!.startsWith("amll132-decoded:"))
            assertTrue("必须同步调用 load(trackId, true) 刷新原生缓存", fakeCovers.loadRefreshCalls.any { it == ("track-A" to true) })

            // 2. 去除单曲封面（存在专辑默认封面）-> 立即回退为专辑默认封面
            activeMapping = albumCover
            bridge.onCoverStateChanged(
                trackId = "track-A",
                songPath = "D:/Music/A.flac",
                clearAllCache = true,
                overrideActive = true,
                reason = "cover-cache-invalidated",
            )
            val albumArtwork = fakeRuntime.mutablePresentation.current.getArtwork() as? String
            assertNotNull(albumArtwork)
            assertTrue(albumArtwork!!.startsWith("amll132-decoded:"))
            assertTrue("去除单曲封面后应替换为专辑默认封面", albumArtwork != singleArtwork)

            // 3. 去除专辑默认封面（无映射）-> 调用 load(trackId, true) 重读宿主原图并立即回退原始内嵌封面
            activeMapping = null
            bridge.onCoverStateChanged(
                trackId = "track-A",
                songPath = "D:/Music/A.flac",
                clearAllCache = true,
                overrideActive = true,
                reason = "cover-cache-invalidated",
            )
            assertEquals("native-embedded:track-A", fakeRuntime.mutablePresentation.current.getArtwork())

            // 4. 获取/回退过程中快速切歌至 track-B -> 旧曲迟到 Future 不得覆盖当前 track-B 大图
            fakeCovers.deferRefreshFuture = true
            bridge.onCoverStateChanged(
                trackId = "track-A",
                songPath = "D:/Music/A.flac",
                clearAllCache = true,
                overrideActive = true,
                reason = "cover-cache-invalidated",
            )
            val staleFutureA = fakeCovers.pendingRefreshFutures["track-A"]
            assertNotNull(staleFutureA)

            // 切歌到 track-B 并设定 track-B 的展示封面
            fakeRuntime.selectedMedia = mediaB
            fakeRuntime.key = "track-key-2"
            fakeRuntime.mutablePresentation.current = FakePresentation("track-B-current-cover", false)
            fakeCovers.deferRefreshFuture = false
            bridge.onCoverStateChanged(
                trackId = "track-B",
                songPath = "D:/Music/B.flac",
                clearAllCache = false,
                overrideActive = true,
                reason = "track-changed",
            )

            // 此时旧曲 track-A 的异步回退结果迟到完成，必须被代际校验丢弃
            staleFutureA!!.complete("stale-cover-from-track-A")
            assertEquals("track-B-current-cover", fakeRuntime.mutablePresentation.current.getArtwork())

            bridge.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}

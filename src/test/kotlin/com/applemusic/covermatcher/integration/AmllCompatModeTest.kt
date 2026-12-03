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
    private class FakeAmllRuntime(
        val covers: FakeCoverPaletteReader,
        var selectedMedia: Any? = "fake-media-item",
        var closed: Boolean = false,
    ) {
        val enqueueCalls = AtomicInteger(0)
        val selectCalls = AtomicInteger(0)
        var lastReloadFlag: Boolean? = null

        fun enqueue(action: () -> Unit) {
            enqueueCalls.incrementAndGet()
            action.invoke()
        }

        fun select(media: Any, reload: Boolean) {
            selectCalls.incrementAndGet()
            lastReloadFlag = reload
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
}

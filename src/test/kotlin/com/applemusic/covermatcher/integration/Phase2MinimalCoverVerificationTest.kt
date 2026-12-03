package com.applemusic.covermatcher.integration

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.testkit.SimulatedSpwHost
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.voxzen.tag.TagParser
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import javax.imageio.ImageIO

/**
 * 第二阶段：最小化封面替换验证测试套件。
 *
 * 严格覆盖第六部分/第四部分要求的全部 6 项核心里程碑指标：
 * 1. 能否识别当前歌曲
 * 2. 能否正确加载插件目录中的固定测试图片
 * 3. 能否替换主播放界面的原始封面（且原始音乐文件字节 SHA-256 不变）
 * 4. 能否在切歌时同步更新（含快速连续切歌防串歌验证）
 * 5. 能否在没有独立封面时自动回退到原始封面
 * 6. 插件关闭后能否恢复原始显示逻辑
 */
class Phase2MinimalCoverVerificationTest {

    private lateinit var tempRoot: Path
    private lateinit var pluginDataDir: Path
    private lateinit var audioDir: Path
    private lateinit var host: SimulatedSpwHost

    private lateinit var song1Path: Path
    private lateinit var song2Path: Path
    private lateinit var song3UnmatchedPath: Path

    private lateinit var song1Sha256Before: ByteArray
    private lateinit var song2Sha256Before: ByteArray

    companion object {
        private const val ORIGINAL_BLUE_RGB = 0xFF1E88E5.toInt()
        private const val ORIGINAL_GREEN_RGB = 0xFF43A047.toInt()
        private const val ORIGINAL_AMBER_RGB = 0xFFFB8C00.toInt()
    }

    @Before
    fun setUp() {
        TagParser.clearEmbeddedCovers()
        tempRoot = Files.createTempDirectory("spw-cover-phase2-")
        pluginDataDir = tempRoot.resolve("plugin-data")
        audioDir = tempRoot.resolve("music-library")
        Files.createDirectories(audioDir)

        song1Path = audioDir.resolve("01-JayChou-Nocturne.flac")
        song2Path = audioDir.resolve("02-TaylorSwift-Lover.m4a")
        song3UnmatchedPath = audioDir.resolve("03-IndieDemo-LiveRecording.mp3")

        // 写入模拟原始音频字节并记录初始 SHA-256
        Files.write(song1Path, "FAKE-FLAC-STREAM-NOCTURNE-UNCHANGED-PAYLOAD".encodeToByteArray())
        Files.write(song2Path, "FAKE-M4A-STREAM-LOVER-UNCHANGED-PAYLOAD".encodeToByteArray())
        Files.write(song3UnmatchedPath, "FAKE-MP3-STREAM-DEMO-UNCHANGED-PAYLOAD".encodeToByteArray())

        song1Sha256Before = sha256(song1Path)
        song2Sha256Before = sha256(song2Path)

        host = SimulatedSpwHost(tempRoot.resolve("spw-config")).also { it.installAsGlobalInstance() }

        val track1 = MediaItem(
            title = "夜曲",
            artist = "周杰伦",
            album = "十一月的萧邦",
            albumArtist = "周杰伦",
            path = song1Path.toString(),
            id = "track-001",
            duration = 226_000L,
            readable = true,
        )
        val track2 = MediaItem(
            title = "Lover",
            artist = "Taylor Swift",
            album = "Lover",
            albumArtist = "Taylor Swift",
            path = song2Path.toString(),
            id = "track-002",
            duration = 221_000L,
            readable = true,
        )
        val track3 = MediaItem(
            title = "Unmatched Indie Track",
            artist = "Local Artist",
            album = "Demo Tape",
            albumArtist = "Local Artist",
            path = song3UnmatchedPath.toString(),
            id = "track-003",
            duration = 180_000L,
            readable = true,
        )

        host.tracks[track1.id] = track1
        host.tracks[track2.id] = track2
        host.tracks[track3.id] = track3

        host.embeddedCoverBytes[track1.id] = solidPngBytes(ORIGINAL_BLUE_RGB)
        host.embeddedCoverBytes[track2.id] = solidPngBytes(ORIGINAL_GREEN_RGB)
        host.embeddedCoverBytes[track3.id] = solidPngBytes(ORIGINAL_AMBER_RGB)

        TagParser.registerEmbeddedCover(song1Path.toString()) { w, h -> solidComposeBitmap(ORIGINAL_BLUE_RGB, w, h) }
        TagParser.registerEmbeddedCover(song2Path.toString()) { w, h -> solidComposeBitmap(ORIGINAL_GREEN_RGB, w, h) }
        TagParser.registerEmbeddedCover(song3UnmatchedPath.toString()) { w, h -> solidComposeBitmap(ORIGINAL_AMBER_RGB, w, h) }

        host.currentMediaItemValue = track1
    }

    @After
    fun tearDown() {
        TagParser.clearEmbeddedCovers()
        runCatching {
            Files.walk(tempRoot)
                .sorted(Comparator.reverseOrder())
                .forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun `verify all 6 phase 2 minimal cover replacement milestones end-to-end`() {
        val logger = PluginLogger(pluginDataDir.resolve("logs"))

        // 仅允许 track-001 与 track-002 使用独立测试封面；track-003 无独立封面用于验证回退
        val prototype = MinimalCoverPrototype(
            pluginDataRoot = pluginDataDir,
            spwVersion = "1.19.3",
            logger = logger,
            matchedSongPredicate = { trackId, songPath ->
                val normalized = songPath?.let(SpwCoverDisplayAdapter::normalizePathKey)
                trackId == "track-001" || trackId == "track-002" ||
                    normalized == SpwCoverDisplayAdapter.normalizePathKey(song1Path.toString()) ||
                    normalized == SpwCoverDisplayAdapter.normalizePathKey(song2Path.toString())
            },
        )

        // 1. 验证识别当前歌曲 + 2. 验证生成并加载插件目录中的固定测试图片
        val recognizedCurrent = prototype.start()
        assertNotNull("应当成功识别当前播放歌曲", recognizedCurrent)
        assertEquals("夜曲", recognizedCurrent?.title)
        assertEquals("周杰伦", recognizedCurrent?.artist)
        assertTrue("插件数据目录中的测试封面图片必须存在", Files.isRegularFile(prototype.testCoverPath))
        assertTrue("主界面封面 Hook 必须已激活", prototype.displayAdapter.isInstalled())
        assertTrue(prototype.displayAdapter.compatibilityReport.isMainCoverSupported)

        // 3. 验证主播放界面封面已被替换为插件独立封面，且绕过通道仍可读取原始内嵌封面
        val replacedCoverSong1 = host.loadMainPlayerCover(song1Path.toString(), 256, 256)
        assertNotNull(replacedCoverSong1)
        assertEquals(
            "主播放界面封面中心像素应当变为插件独立封面特征色",
            MinimalCoverPrototype.TEST_COVER_SIGNATURE_RGB,
            centerPixelArgb(replacedCoverSong1!!),
        )

        val hookedLibraryBytes = host.library.getCoverById("track-001").toCompletableFuture().join()
        assertNotNull(hookedLibraryBytes)
        val originalEmbeddedBytes = prototype.displayAdapter.readOriginalEmbeddedCover("track-001").toCompletableFuture().join()
        assertNotNull(originalEmbeddedBytes)
        assertFalse(
            "原始封面旁路读取必须保持与替换后的独立封面不同（真实读取原内嵌封面）",
            hookedLibraryBytes!!.contentEquals(originalEmbeddedBytes!!),
        )

        // 4. 验证切歌同步更新 & 快速连续切歌防串歌 Epoch 校验
        val epochSong1 = prototype.displayAdapter.currentEpoch()
        val track2 = host.tracks.getValue("track-002")
        val track3 = host.tracks.getValue("track-003")

        host.currentMediaItemValue = track2
        val epochSong2 = prototype.displayAdapter.onTrackChanged(track2)
        host.currentMediaItemValue = track3
        val epochSong3 = prototype.displayAdapter.onTrackChanged(track3)

        assertFalse("旧曲目 Epoch 必须失效以阻断慢速异步串歌", prototype.displayAdapter.isStillCurrentTrack(epochSong1, "track-001", song1Path.toString()))
        assertFalse("中间曲目 Epoch 必须失效以阻断连续切歌串歌", prototype.displayAdapter.isStillCurrentTrack(epochSong2, "track-002", song2Path.toString()))
        assertTrue("当前最新曲目 Epoch 校验必须通过", prototype.displayAdapter.isStillCurrentTrack(epochSong3, "track-003", song3UnmatchedPath.toString()))

        // 5. 验证无独立封面曲目 (track-003) 自动回退到宿主原始内嵌封面
        val fallbackCoverSong3 = host.loadMainPlayerCover(song3UnmatchedPath.toString(), 256, 256)
        assertNotNull(fallbackCoverSong3)
        assertEquals(
            "无独立封面映射的歌曲必须原样回退至宿主原始封面颜色",
            ORIGINAL_AMBER_RGB,
            centerPixelArgb(fallbackCoverSong3!!),
        )

        // 切回有独立封面的 track-002 验证同步显示插件封面
        host.currentMediaItemValue = track2
        prototype.displayAdapter.onTrackChanged(track2)
        val replacedCoverSong2 = host.loadMainPlayerCover(song2Path.toString(), 256, 256)
        assertEquals(
            MinimalCoverPrototype.TEST_COVER_SIGNATURE_RGB,
            centerPixelArgb(replacedCoverSong2!!),
        )

        // 6. 验证插件关闭 (close/stop) 后立即释放所有 Hook 并恢复原始封面显示逻辑
        prototype.close()
        assertFalse(prototype.displayAdapter.isInstalled())
        assertEquals("关闭后所有注册的 HookHandle 必须全部卸载", 0, host.simulatedHookRegistrar.activeHookCount())

        val restoredCoverSong1 = host.loadMainPlayerCover(song1Path.toString(), 256, 256)
        val restoredCoverSong2 = host.loadMainPlayerCover(song2Path.toString(), 256, 256)
        assertEquals("停用插件后歌曲 1 必须立即恢复原始蓝色封面", ORIGINAL_BLUE_RGB, centerPixelArgb(restoredCoverSong1!!))
        assertEquals("停用插件后歌曲 2 必须立即恢复原始绿色封面", ORIGINAL_GREEN_RGB, centerPixelArgb(restoredCoverSong2!!))

        // 校验原始音频文件字节内容 100% 未发生任何改变
        assertArrayEquals("歌曲 1 原始音频文件 SHA-256 必须完全不变", song1Sha256Before, sha256(song1Path))
        assertArrayEquals("歌曲 2 原始音频文件 SHA-256 必须完全不变", song2Sha256Before, sha256(song2Path))
    }

    private fun solidComposeBitmap(argb: Int, width: Int, height: Int): ImageBitmap {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.color = Color(argb, true)
            g.fillRect(0, 0, width, height)
        } finally {
            g.dispose()
        }
        return img.toComposeImageBitmap().also { img.flush() }
    }

    private fun solidPngBytes(argb: Int): ByteArray {
        val img = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.color = Color(argb, true)
            g.fillRect(0, 0, 64, 64)
        } finally {
            g.dispose()
        }
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        img.flush()
        return out.toByteArray()
    }

    private fun centerPixelArgb(bitmap: ImageBitmap): Int {
        val awt = bitmap.toAwtImage()
        return awt.getRGB(awt.width / 2, awt.height / 2)
    }

    private fun sha256(path: Path): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))
}

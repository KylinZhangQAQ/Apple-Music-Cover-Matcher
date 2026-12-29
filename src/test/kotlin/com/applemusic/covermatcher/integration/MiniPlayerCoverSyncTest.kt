package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.application.CoverApplyService
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.provider.AppleHttpTransport
import com.applemusic.covermatcher.provider.ArtworkDownloader
import com.applemusic.covermatcher.storage.CoverDatabase
import com.applemusic.covermatcher.storage.CoverFileStore
import com.applemusic.covermatcher.storage.CoverMappingRepository
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/**
 * 专项回归测试：Salt Player 1.21.0+ 底栏迷你播放条（FloatPlaybackCover -> FullScreenCover -> PlaybackMonitorKt）
 * 封面同步、4 参 updateImageBitmap 适配、连续替换、无封面回退及重启恢复。
 */
class MiniPlayerCoverSyncTest {

    private val dummyTransport = object : AppleHttpTransport {
        override fun get(url: String, headers: Map<String, String>, timeoutMs: Long) =
            AppleHttpTransport.Response(statusCode = 404, body = ByteArray(0), headers = emptyMap())
    }

    private fun writeSolidJpeg(path: Path, color: Color, size: Int = 512): Path {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = color
        g.fillRect(0, 0, size, size)
        g.dispose()
        Files.createDirectories(path.parent)
        ImageIO.write(img, "jpg", path.toFile())
        return path
    }

    private fun newTrack(
        id: String,
        title: String,
        album: String = "叶惠美",
        artist: String = "周杰伦",
    ) = LocalTrack(
        spwTrackId = id,
        title = title,
        artist = artist,
        album = album,
        albumArtist = artist,
        path = "D:\\Music\\$artist\\$album\\$title.flac",
        durationMs = 240_000L,
        year = 2003,
    )

    private fun toPlaybackTrack(track: LocalTrack) = MediaItem(
        title = track.title,
        artist = track.artist,
        album = track.album,
        albumArtist = track.albumArtist,
        path = track.path,
        id = track.spwTrackId,
        duration = track.durationMs,
    )

    // 模拟 SPW 1.21.0+ 的 4 参 PlaybackMonitorKt.updateImageBitmap(PlaybackMonitor, RefCountedImageBitmap, String, Boolean)
    object FakeMonitorKt121 {
        @JvmField var lastMonitor: Any? = null
        @JvmField var lastBitmap: Any? = null
        @JvmField var lastSourceId: String? = null
        @JvmField var lastIsResize: Boolean? = null
        @JvmField var callCount: Int = 0

        @JvmStatic
        fun updateImageBitmap(monitor: Any, bitmap: Any?, sourceId: String?, isResize: Boolean) {
            lastMonitor = monitor
            lastBitmap = bitmap
            lastSourceId = sourceId
            lastIsResize = isResize
            callCount++
        }

        fun reset() {
            lastMonitor = null
            lastBitmap = null
            lastSourceId = null
            lastIsResize = null
            callCount = 0
        }
    }

    // 模拟 SPW 1.20.x 的 3 参签名
    object FakeMonitorKt120 {
        @JvmField var lastSourceId: String? = null
        @JvmField var callCount: Int = 0

        @JvmStatic
        fun updateImageBitmap(monitor: Any, bitmap: Any?, sourceId: String?) {
            lastSourceId = sourceId
            callCount++
        }

        fun reset() {
            lastSourceId = null
            callCount = 0
        }
    }

    // 模拟 SPW 1.19.x 的 2 参签名
    object FakeMonitorKt119 {
        @JvmField var lastBitmap: Any? = null
        @JvmField var callCount: Int = 0

        @JvmStatic
        fun updateImageBitmap(monitor: Any, bitmap: Any?) {
            lastBitmap = bitmap
            callCount++
        }

        fun reset() {
            lastBitmap = null
            callCount = 0
        }
    }

    @Test
    fun `findUpdateImageBitmapMethod and invokeUpdateImageBitmap support SPW 1_21 4-param alongside 1_20 and 1_19`() {
        val tempDir = Files.createTempDirectory("mini-player-sig-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val adapter = SpwCoverDisplayAdapter(
                spwVersion = "1.21.0",
                cacheDir = tempDir.resolve("cache"),
                logger = logger,
                resolver = SpwCoverDisplayAdapter.CoverPathResolver { _, _ -> null },
            )

            // 1. SPW 1.21.0+ 4 参 (PlaybackMonitor, RefCountedImageBitmap, String?, Boolean)
            FakeMonitorKt121.reset()
            val m121 = adapter.findUpdateImageBitmapMethod(FakeMonitorKt121::class.java)
            assertNotNull("必须识别 SPW 1.21.0 的 4 参 updateImageBitmap", m121)
            assertEquals(4, m121!!.parameterCount)
            val monitorToken = Object()
            val bitmapToken = Object()
            adapter.invokeUpdateImageBitmap(m121, monitorToken, bitmapToken, "track-121")
            assertEquals(1, FakeMonitorKt121.callCount)
            assertEquals(monitorToken, FakeMonitorKt121.lastMonitor)
            assertEquals(bitmapToken, FakeMonitorKt121.lastBitmap)
            assertEquals("track-121", FakeMonitorKt121.lastSourceId)
            assertEquals("推送新封面时 isResize 必须为 false 以更新底栏与主播放页 artworkKey", false, FakeMonitorKt121.lastIsResize)

            // 2. SPW 1.20.x 3 参向后兼容
            FakeMonitorKt120.reset()
            val m120 = adapter.findUpdateImageBitmapMethod(FakeMonitorKt120::class.java)
            assertNotNull(m120)
            assertEquals(3, m120!!.parameterCount)
            adapter.invokeUpdateImageBitmap(m120, monitorToken, bitmapToken, "track-120")
            assertEquals(1, FakeMonitorKt120.callCount)
            assertEquals("track-120", FakeMonitorKt120.lastSourceId)

            // 3. SPW 1.19.x 2 参向后兼容
            FakeMonitorKt119.reset()
            val m119 = adapter.findUpdateImageBitmapMethod(FakeMonitorKt119::class.java)
            assertNotNull(m119)
            assertEquals(2, m119!!.parameterCount)
            adapter.invokeUpdateImageBitmap(m119, monitorToken, bitmapToken, "track-119")
            assertEquals(1, FakeMonitorKt119.callCount)
            assertEquals(bitmapToken, FakeMonitorKt119.lastBitmap)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `mini player syncs custom cover across track switches, consecutive replacements, fallback, album list and restart`() = runBlocking {
        val tempDir = Files.createTempDirectory("mini-player-e2e-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val fileStore = CoverFileStore(tempDir, logger)
            val dbPath = tempDir.resolve("database/cover-index.db")
            val db = CoverDatabase(dbPath, logger)
            val repo = CoverMappingRepository(db, fileStore, logger)
            val downloader = ArtworkDownloader(fileStore.temporaryDir, dummyTransport, logger)
            val applyService = CoverApplyService(downloader, fileStore, repo, logger)

            val trackA = newTrack("track-a", "晴天", album = "叶惠美")
            val trackB = newTrack("track-b", "七里香", album = "七里香")
            val trackUnmatched = newTrack("track-c", "无封面曲目", album = "未知专辑")
            repo.syncLibraryTracks(listOf(trackA, trackB, trackUnmatched))

            val adapter = SpwCoverDisplayAdapter(
                spwVersion = "1.21.0",
                cacheDir = tempDir.resolve("cache"),
                logger = logger,
                resolver = repo,
            )

            // 1. 为曲目 A 应用红色专辑封面 -> 迷你播放条与主播放页统一拦截宿主原封面并推送插件封面
            val redFile = writeSolidJpeg(tempDir.resolve("in/red.jpg"), Color.RED)
            applyService.applyLocalImageFile(trackA, redFile, CoverScope.ALBUM_DEFAULT)
            val resolvedA1 = repo.resolve(trackA.spwTrackId, trackA.path)
            assertNotNull(resolvedA1)
            val idA1 = adapter.resolveCoverIdentity(resolvedA1!!)
            assertNotNull(idA1)

            val playbackA = toPlaybackTrack(trackA)
            val decisionA1 = adapter.evaluateHostCoverUpdate(
                sourceId = playbackA.id,
                activeTrack = playbackA,
                epoch = 1L,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.BLOCK_HOST_AND_PUSH_CACHE, decisionA1.action)
            assertEquals(resolvedA1, decisionA1.coverFile)

            // 记录已推送状态（模拟主播放页与底栏共享的 PlaybackMonitor 状态）
            val trackAIdentity = SpwPlaybackAdapter.stableTrackIdentity(playbackA)
            adapter.recordPushedCoverForTest(trackAIdentity, idA1!!)
            assertTrue(
                "同曲同封面且位图存活时应跳过重复推送，保持底栏与主播放页一致无闪烁",
                adapter.shouldSkipDuplicatePush(trackAIdentity, idA1, forcePush = false),
            )

            // 2. 同一歌曲连续替换为蓝色封面 -> 必须允许重新推送最新封面，且专辑列表/详情页同步更新
            val blueFile = writeSolidJpeg(tempDir.resolve("in/blue.jpg"), Color.BLUE)
            applyService.applyLocalImageFile(trackA, blueFile, CoverScope.ALBUM_DEFAULT)
            val revBefore = adapter.liveCoverRevision
            adapter.invalidateCoverCache()
            assertTrue(adapter.liveCoverRevision > revBefore)

            val resolvedA2 = repo.resolve(trackA.spwTrackId, trackA.path)
            assertNotNull(resolvedA2)
            assertNotEquals(resolvedA1, resolvedA2)
            val idA2 = adapter.resolveCoverIdentity(resolvedA2!!)
            assertNotNull(idA2)
            assertFalse(
                "连续替换不同封面后绝不能被去重跳过，迷你播放条必须更新为最新封面",
                adapter.shouldSkipDuplicatePush(trackAIdentity, idA2!!, forcePush = false),
            )
            assertEquals(
                "专辑列表/详情页必须同步解析到最新蓝色封面",
                resolvedA2,
                repo.resolveListThumbnail(trackA.path, preferThumbnail = false)?.path,
            )

            // 3. 切换到曲目 B（绿色封面）-> 迷你播放条决策必须切换为推送曲目 B 封面
            val greenFile = writeSolidJpeg(tempDir.resolve("in/green.jpg"), Color.GREEN)
            applyService.applyLocalImageFile(trackB, greenFile, CoverScope.TRACK_OVERRIDE)
            val resolvedB = repo.resolve(trackB.spwTrackId, trackB.path)
            assertNotNull(resolvedB)
            val playbackB = toPlaybackTrack(trackB)
            val decisionB = adapter.evaluateHostCoverUpdate(
                sourceId = playbackB.id,
                activeTrack = playbackB,
                epoch = 2L,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.BLOCK_HOST_AND_PUSH_CACHE, decisionB.action)
            assertEquals(resolvedB, decisionB.coverFile)

            // 4. 切换到无自定义封面的曲目 C -> 必须放行宿主默认封面
            val playbackC = toPlaybackTrack(trackUnmatched)
            val decisionC = adapter.evaluateHostCoverUpdate(
                sourceId = playbackC.id,
                activeTrack = playbackC,
                epoch = 3L,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.ALLOW_HOST, decisionC.action)
            assertEquals("NO_CACHE_MAPPING", decisionC.reason)
            assertNull(repo.resolveListThumbnail(trackUnmatched.path, preferThumbnail = false))

            // 5. 模拟播放器重启：重新打开 SQLite 与 SpwCoverDisplayAdapter，验证底栏与专辑页均能恢复最新封面
            val restartedDb = CoverDatabase(dbPath, logger)
            val restartedRepo = CoverMappingRepository(restartedDb, fileStore, logger)
            restartedRepo.syncLibraryTracks(listOf(trackA, trackB, trackUnmatched))
            val restartedAdapter = SpwCoverDisplayAdapter(
                spwVersion = "1.21.0",
                cacheDir = tempDir.resolve("cache"),
                logger = logger,
                resolver = restartedRepo,
            )
            val restartDecisionA = restartedAdapter.evaluateHostCoverUpdate(
                sourceId = playbackA.id,
                activeTrack = playbackA,
                epoch = 1L,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.BLOCK_HOST_AND_PUSH_CACHE, restartDecisionA.action)
            assertEquals(resolvedA2, restartDecisionA.coverFile)
            assertEquals(resolvedA2, restartedRepo.resolveListThumbnail(trackA.path, preferThumbnail = false)?.path)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}

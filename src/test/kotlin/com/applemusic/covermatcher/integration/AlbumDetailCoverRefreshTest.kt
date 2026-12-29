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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
 * 专项回归测试：专辑详情页、专辑列表、歌曲列表与播放页的统一封面更新、缓存失效与跨重启一致性。
 */
class AlbumDetailCoverRefreshTest {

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

    private fun newTrack(id: String, title: String, album: String = "叶惠美", artist: String = "周杰伦") = LocalTrack(
        spwTrackId = id,
        title = title,
        artist = artist,
        album = album,
        albumArtist = artist,
        path = "D:\\Music\\$artist\\$album\\$title.flac",
        durationMs = 240_000L,
        year = 2003,
    )

    @Test
    fun `replacing album cover invalidates resolver and display adapter caches immediately for all album tracks and consecutive updates`() = runBlocking {
        val tempDir = Files.createTempDirectory("album-detail-refresh-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val fileStore = CoverFileStore(tempDir, logger)
            val db = CoverDatabase(tempDir.resolve("database/cover-index.db"), logger)
            val repo = CoverMappingRepository(db, fileStore, logger)
            val downloader = ArtworkDownloader(fileStore.temporaryDir, dummyTransport, logger)
            val applyService = CoverApplyService(downloader, fileStore, repo, logger)

            val track1 = newTrack("t1", "晴天")
            val track2 = newTrack("t2", "以父之名")
            val otherAlbumTrack = newTrack("t3", "七里香", album = "七里香")
            repo.syncLibraryTracks(listOf(track1, track2, otherAlbumTrack))

            val adapter = SpwCoverDisplayAdapter(
                spwVersion = "1.21.0",
                cacheDir = tempDir.resolve("cache"),
                logger = logger,
                resolver = repo,
            )

            // 1. 首次应用红色专辑封面 -> 专辑内两首歌曲均命中红色封面，另一张专辑不受影响
            val redFile = writeSolidJpeg(tempDir.resolve("input/red.jpg"), Color.RED)
            applyService.applyLocalImageFile(
                targetTrack = track1,
                localImageFile = redFile,
                scope = CoverScope.ALBUM_DEFAULT,
            )
            val rev1 = adapter.liveCoverRevision
            adapter.invalidateCoverCache()
            assertTrue("invalidateCoverCache 必须递增 liveCoverRevision 触发专辑详情页重组", adapter.liveCoverRevision > rev1)

            val resolved1A = repo.resolveListThumbnail(track1.path, preferThumbnail = false)
            val resolved2A = repo.resolveListThumbnail(track2.path, preferThumbnail = false)
            assertNotNull(resolved1A)
            assertEquals("同专辑多首歌曲必须共享同一新封面文件", resolved1A!!.path, resolved2A!!.path)
            assertNull("无关专辑不应被误更新", repo.resolveListThumbnail(otherAlbumTrack.path, preferThumbnail = false))

            val bmpRed = adapter.decodeListThumbnailDeduped(resolved1A.path, 512)
            assertNotNull(bmpRed)

            // 2. 连续第二次替换为蓝色专辑封面 -> 缓存失效后必须立刻解析到蓝色新文件与新位图
            val blueFile = writeSolidJpeg(tempDir.resolve("input/blue.jpg"), Color.BLUE)
            applyService.applyLocalImageFile(
                targetTrack = track1,
                localImageFile = blueFile,
                scope = CoverScope.ALBUM_DEFAULT,
            )
            val rev2 = adapter.liveCoverRevision
            adapter.invalidateCoverCache()
            assertTrue("连续第二次替换封面必须再次递增 liveCoverRevision", adapter.liveCoverRevision > rev2)

            val resolved1B = repo.resolveListThumbnail(track1.path, preferThumbnail = false)
            val resolved2B = repo.resolveListThumbnail(track2.path, preferThumbnail = false)
            assertNotNull(resolved1B)
            assertEquals(resolved1B!!.path, resolved2B!!.path)
            assertNotEquals("第二次替换后文件路径/内容标识必须切换为新封面", resolved1A.path, resolved1B.path)
            val bmpBlue = adapter.decodeListThumbnailDeduped(resolved1B.path, 512)
            assertNotNull(bmpBlue)

            // 3. 单曲独立覆盖：仅替换 track1 为绿色，track2 保持蓝色专辑默认封面
            val greenFile = writeSolidJpeg(tempDir.resolve("input/green.jpg"), Color.GREEN)
            applyService.applyLocalImageFile(
                targetTrack = track1,
                localImageFile = greenFile,
                scope = CoverScope.TRACK_OVERRIDE,
            )
            adapter.invalidateCoverCache()

            val resolved1C = repo.resolveListThumbnail(track1.path, preferThumbnail = false)
            val resolved2C = repo.resolveListThumbnail(track2.path, preferThumbnail = false)
            assertNotEquals("单曲覆盖后 track1 应指向绿色独立封面", resolved1B.path, resolved1C!!.path)
            assertEquals("track2 应继续保持蓝色专辑默认封面", resolved1B.path, resolved2C!!.path)

            // 4. 模拟重启 Salt Player 后重新打开数据库仓储，最新映射依然持久化一致
            db.close()
            val dbAfterRestart = CoverDatabase(tempDir.resolve("database/cover-index.db"), logger)
            val repoAfterRestart = CoverMappingRepository(dbAfterRestart, fileStore, logger)
            repoAfterRestart.syncLibraryTracks(listOf(track1, track2, otherAlbumTrack))
            assertEquals(resolved1C.path, repoAfterRestart.resolveListThumbnail(track1.path, preferThumbnail = false)?.path)
            assertEquals(resolved2C.path, repoAfterRestart.resolveListThumbnail(track2.path, preferThumbnail = false)?.path)
            dbAfterRestart.close()
            adapter.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `resolveRequestedDecodeSizePx maps Coil Size for both thumbnails and album detail headers`() {
        assertEquals(384, SpwCoverDisplayAdapter.resolveRequestedDecodeSizePx(null, defaultMask = 0))
        assertEquals(160, SpwCoverDisplayAdapter.resolveRequestedDecodeSizePx(null, defaultMask = 16))
        assertEquals(512, SpwCoverDisplayAdapter.resolveRequestedDecodeSizePx("Size(width=Pixels(px=600), height=Pixels(px=600))", defaultMask = 0))
        assertEquals(256, SpwCoverDisplayAdapter.resolveRequestedDecodeSizePx("Size(width=Pixels(px=256), height=Pixels(px=256))", defaultMask = 0))
    }
}

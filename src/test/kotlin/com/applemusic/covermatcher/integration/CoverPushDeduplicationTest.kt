@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.LocalTrack
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

class CoverPushDeduplicationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeRef(
        var closed: Boolean = false,
        private var closeRequested: Boolean = false,
    ) {
        fun isClosed(): Boolean = closed
        fun requestClose() {
            closeRequested = true
        }
    }

    private fun createPngBytes(color: Color): ByteArray {
        val img = BufferedImage(48, 48, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = color
        g.fillRect(0, 0, 48, 48)
        g.dispose()
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    @Test
    fun `duration and metadata completion do not trigger duplicate track change or cover push`() {
        val root = tempFolder.newFolder("dedup-duration").toPath()
        val logger = PluginLogger(root.resolve("logs"))
        val displayAdapter = SpwCoverDisplayAdapter(
            spwVersion = "1.20.0",
            cacheDir = root.resolve("cache"),
            logger = logger,
            resolver = SpwCoverDisplayAdapter.CoverPathResolver { _, _ -> null },
        )
        val settledCount = AtomicInteger(0)
        val playbackAdapter = SpwPlaybackAdapter(
            displayAdapter = displayAdapter,
            logger = logger,
            onNewTrackSettled = { _, _ -> settledCount.incrementAndGet() },
        )

        try {
            val prelimTrack = LocalTrack(
                spwTrackId = "d97d3b23-08e1-4e2e-b7b2-9e618cb393a7",
                title = "淡水海边",
                artist = "不能说的秘密",
                album = "不能说的秘密 电影原声带",
                path = "D:\\MUSIC\\QQ音乐\\淡水海边.flac",
                durationMs = 0L,
                year = 0,
                trackNumber = 0,
            )
            val completedTrack = prelimTrack.copy(
                durationMs = 165_000L,
                year = 2007,
                trackNumber = 4,
            )

            // 确认原 fingerprintKey 确实因 duration 补全而改变，但 stableTrackIdentity 保持不变
            assertNotEquals(prelimTrack.identity.fingerprintKey, completedTrack.identity.fingerprintKey)
            assertEquals(
                SpwPlaybackAdapter.stableTrackIdentity(prelimTrack),
                SpwPlaybackAdapter.stableTrackIdentity(completedTrack),
            )

            // 1. 首次切歌到达（duration=0）
            playbackAdapter.publishIfChanged(prelimTrack, playing = true, eventName = "EXTENSION_TRACK_LOADING")
            val epochAfterInitial = playbackAdapter.state.value.epoch
            assertEquals(1, settledCount.get())

            // 2. 元数据与 duration 补全 -> 仅更新快照，不触发切歌/不递增 epoch/不重推封面
            playbackAdapter.publishIfChanged(completedTrack, playing = true, eventName = "METADATA_REFRESH")
            assertEquals(1, settledCount.get())
            assertEquals(epochAfterInitial, playbackAdapter.state.value.epoch)
            assertEquals(165_000L, playbackAdapter.state.value.currentTrack?.durationMs)

            // 3. 连续 10 次暂停/播放/状态切换 -> 绝不触发切歌或封面推送
            repeat(10) { idx ->
                playbackAdapter.onExtensionIsPlayingChanged(idx % 2 == 0)
                playbackAdapter.onExtensionStateChanged(
                    if (idx % 2 == 0) PlaybackExtensionPoint.State.Ready else PlaybackExtensionPoint.State.Buffering,
                )
            }
            assertEquals(1, settledCount.get())
            assertEquals(epochAfterInitial, playbackAdapter.state.value.epoch)
        } finally {
            playbackAdapter.close()
            displayAdapter.close()
        }
    }

    @Test
    fun `genuine track change including same title different track triggers new epoch and cover update`() {
        val root = tempFolder.newFolder("dedup-track-switch").toPath()
        val logger = PluginLogger(root.resolve("logs"))
        val displayAdapter = SpwCoverDisplayAdapter(
            spwVersion = "1.20.0",
            cacheDir = root.resolve("cache"),
            logger = logger,
            resolver = SpwCoverDisplayAdapter.CoverPathResolver { _, _ -> null },
        )
        val settledCount = AtomicInteger(0)
        val playbackAdapter = SpwPlaybackAdapter(
            displayAdapter = displayAdapter,
            logger = logger,
            onNewTrackSettled = { _, _ -> settledCount.incrementAndGet() },
        )

        try {
            val songA = LocalTrack(
                spwTrackId = "uuid-song-a",
                title = "晴天",
                artist = "周杰伦",
                album = "叶惠美",
                path = "D:\\MUSIC\\叶惠美\\晴天.flac",
                durationMs = 269_000L,
            )
            val songBSameTitle = LocalTrack(
                spwTrackId = "uuid-song-b",
                title = "晴天",
                artist = "周杰伦",
                album = "地表最强 Live",
                path = "D:\\MUSIC\\Live\\晴天.flac",
                durationMs = 285_000L,
            )

            playbackAdapter.publishIfChanged(songA, playing = true)
            assertEquals(1, settledCount.get())
            val epochA = playbackAdapter.state.value.epoch

            // 同名但不同曲目 -> 必须识别为真正切歌
            playbackAdapter.publishIfChanged(songBSameTitle, playing = true)
            assertEquals(2, settledCount.get())
            assertTrue(playbackAdapter.state.value.epoch > epochA)

            // 切回 songA -> 必须再次识别为真正切歌
            playbackAdapter.publishIfChanged(songA, playing = true)
            assertEquals(3, settledCount.get())
        } finally {
            playbackAdapter.close()
            displayAdapter.close()
        }
    }

    @Test
    fun `coverIdentity deduplicates same image content across paths and allows new cover or closed ref rebuild`() {
        val root = tempFolder.newFolder("dedup-cover-identity").toPath()
        val logger = PluginLogger(root.resolve("logs"))
        val displayAdapter = SpwCoverDisplayAdapter(
            spwVersion = "1.20.0",
            cacheDir = root.resolve("cache"),
            logger = logger,
            resolver = SpwCoverDisplayAdapter.CoverPathResolver { _, _ -> null },
        )

        try {
            val coverA1 = root.resolve("cover_a1.png")
            val coverA2Copy = root.resolve("cover_a2_copy.png")
            val coverB = root.resolve("cover_b.png")
            val bytesA = createPngBytes(Color.RED)
            val bytesB = createPngBytes(Color.BLUE)
            Files.write(coverA1, bytesA)
            Files.write(coverA2Copy, bytesA)
            Files.write(coverB, bytesB)

            val idA1 = displayAdapter.resolveCoverIdentity(coverA1)
            val idA2Copy = displayAdapter.resolveCoverIdentity(coverA2Copy)
            val idB = displayAdapter.resolveCoverIdentity(coverB)
            assertNotNull(idA1)
            assertNotNull(idA2Copy)
            assertNotNull(idB)

            // 相同图片内容即使在不同路径下也应识别为同一封面
            assertTrue(idA1!!.hasSameContent(idA2Copy))
            assertFalse(idA1.hasSameContent(idB))

            val trackId = "id:uuid-track-1"
            val fakeRef = FakeRef(closed = false)
            displayAdapter.recordPushedCoverForTest(trackId, idA1, fakeRef)

            // 1. 同曲 + 同封面 + 未强制 + 旧引用存活 -> 必须跳过重复推送
            assertTrue(displayAdapter.shouldSkipDuplicatePush(trackId, idA1, forcePush = false))
            assertTrue(displayAdapter.shouldSkipDuplicatePush(trackId, idA2Copy!!, forcePush = false))

            // 2. 同曲 + 新封面 -> 必须允许推送
            assertFalse(displayAdapter.shouldSkipDuplicatePush(trackId, idB!!, forcePush = false))

            // 3. 不同曲目 + 同封面 -> 允许推送
            assertFalse(displayAdapter.shouldSkipDuplicatePush("id:uuid-track-2", idA1, forcePush = false))

            // 4. 强制刷新（例如用户主动重搜）-> 允许推送
            assertFalse(displayAdapter.shouldSkipDuplicatePush(trackId, idA1, forcePush = true))

            // 5. 旧 RefCountedImageBitmap 被宿主标记 closeRequested=true（即使 closed 仍为 false）->
            //    acquire() 会返回 null，绝不能跳过推送，必须重建开放位图防止冷启动底栏空白！
            fakeRef.requestClose()
            assertFalse(displayAdapter.isRefAliveForAcquire(fakeRef))
            assertFalse(displayAdapter.shouldSkipDuplicatePush(trackId, idA1, forcePush = false))

            // 6. 旧 RefCountedImageBitmap 已被彻底关闭 -> 禁止复用已释放位图，必须允许重建
            fakeRef.closed = true
            assertFalse(displayAdapter.isRefAliveForAcquire(fakeRef))
            assertFalse(displayAdapter.shouldSkipDuplicatePush(trackId, idA1, forcePush = false))
        } finally {
            displayAdapter.close()
        }
    }
}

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

    @Test
    fun `host cover update blocks embedded cover on cache hit, allows on miss, and falls back safely on missing or corrupt cache`() {
        val root = tempFolder.newFolder("host-cover-interception").toPath()
        val logger = PluginLogger(root.resolve("logs"))
        val validCover = root.resolve("valid_cover.png")
        val emptyCover = root.resolve("empty_cover.png")
        val corruptCover = root.resolve("corrupt_cover.jpg")
        val missingCover = root.resolve("missing_cover.jpg")
        Files.write(validCover, createPngBytes(Color.GREEN))
        Files.write(emptyCover, ByteArray(0))
        Files.write(corruptCover, "not-a-valid-image".toByteArray())

        val mapping = mutableMapOf<String, java.nio.file.Path>(
            "track-cached" to validCover,
            "track-empty" to emptyCover,
            "track-corrupt" to corruptCover,
            "track-missing" to missingCover,
        )
        val displayAdapter = SpwCoverDisplayAdapter(
            spwVersion = "1.20.0",
            cacheDir = root.resolve("cache"),
            logger = logger,
            resolver = SpwCoverDisplayAdapter.CoverPathResolver { trackId, _ -> mapping[trackId] },
        )

        fun mediaItem(id: String, title: String): PlaybackExtensionPoint.MediaItem =
            PlaybackExtensionPoint.MediaItem(
                title = title,
                artist = "Sample Artist",
                album = "Sample Album",
                albumArtist = "Sample Artist",
                path = "D:\\Music\\$title.flac",
                id = id,
                duration = 210_000L,
            )

        try {
            val cachedTrack = mediaItem("track-cached", "Cached Song")
            val uncachedTrack = mediaItem("track-uncached", "未匹配歌曲")
            val missingTrack = mediaItem("track-missing", "缺失缓存")
            val emptyTrack = mediaItem("track-empty", "空文件缓存")
            val corruptTrack = mediaItem("track-corrupt", "损坏缓存")

            // 1. 命中有效本地缓存且尚未推送 -> 拦截宿主内嵌封面，调度单次缓存封面推送
            val hitDecision = displayAdapter.evaluateHostCoverUpdate(
                sourceId = cachedTrack.id,
                activeTrack = cachedTrack,
                epoch = 10L,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.BLOCK_HOST_AND_PUSH_CACHE, hitDecision.action)
            assertEquals("HOST_CALLBACK_FIRST_SYNC", hitDecision.reason)
            assertEquals(validCover, hitDecision.coverFile)
            assertNotNull(hitDecision.coverIdentity)

            // 2. 已推送相同且存活的缓存封面 -> 拦截宿主迟到覆盖，跳过重复推送
            val aliveRef = FakeRef(closed = false)
            displayAdapter.recordPushedCoverForTest(hitDecision.trackIdentity, hitDecision.coverIdentity!!, aliveRef)
            val alreadyPushedDecision = displayAdapter.evaluateHostCoverUpdate(
                sourceId = cachedTrack.id,
                activeTrack = cachedTrack,
                epoch = 10L,
            )
            assertEquals(
                SpwCoverDisplayAdapter.HostCoverDecisionAction.BLOCK_HOST_ALREADY_PUSHED,
                alreadyPushedDecision.action,
            )
            assertEquals("ALREADY_PUSHED_SAME_COVER", alreadyPushedDecision.reason)

            // 3. 旧 monitorRef 被标记 closeRequested -> 拦截宿主并触发重建推送
            aliveRef.requestClose()
            val rebuildDecision = displayAdapter.evaluateHostCoverUpdate(
                sourceId = cachedTrack.id,
                activeTrack = cachedTrack,
                epoch = 10L,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.BLOCK_HOST_AND_PUSH_CACHE, rebuildDecision.action)
            assertEquals("REBUILD_CLOSED_MONITOR_REF", rebuildDecision.reason)

            // 4. 无缓存映射的歌曲 -> 放行宿主原生内嵌封面
            val missDecision = displayAdapter.evaluateHostCoverUpdate(
                sourceId = uncachedTrack.id,
                activeTrack = uncachedTrack,
                epoch = 11L,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.ALLOW_HOST, missDecision.action)
            assertEquals("NO_CACHE_MAPPING", missDecision.reason)

            // 5. sourceId 与当前曲目不一致 -> 放行宿主
            val mismatchDecision = displayAdapter.evaluateHostCoverUpdate(
                sourceId = "other-track-id",
                activeTrack = cachedTrack,
                epoch = 10L,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.ALLOW_HOST, mismatchDecision.action)
            assertEquals("SOURCE_ID_MISMATCH", mismatchDecision.reason)

            // 6. 缓存文件不存在或 0 字节 -> 回退放行宿主封面，绝不产生空白封面
            val missingDecision = displayAdapter.evaluateHostCoverUpdate(
                sourceId = missingTrack.id,
                activeTrack = missingTrack,
                epoch = 12L,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.FALLBACK_ALLOW_HOST, missingDecision.action)
            assertEquals("CACHE_FILE_MISSING_OR_UNREADABLE", missingDecision.reason)

            val emptyDecision = displayAdapter.evaluateHostCoverUpdate(
                sourceId = emptyTrack.id,
                activeTrack = emptyTrack,
                epoch = 13L,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.FALLBACK_ALLOW_HOST, emptyDecision.action)
            assertEquals("CACHE_FILE_MISSING_OR_UNREADABLE", emptyDecision.reason)

            // 7. 损坏缓存文件首次拦截后推送失败 -> 记录失败指纹并触发回退刷新，后续放行宿主封面无死循环
            val corruptEpoch = displayAdapter.onTrackChanged(corruptTrack)
            val corruptFirst = displayAdapter.evaluateHostCoverUpdate(
                sourceId = corruptTrack.id,
                activeTrack = corruptTrack,
                epoch = corruptEpoch,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.BLOCK_HOST_AND_PUSH_CACHE, corruptFirst.action)
            val corruptIdentity = requireNotNull(corruptFirst.coverIdentity)
            val fallbackCount = AtomicInteger(0)
            val pushResult = displayAdapter.executeScheduledCacheCoverPush(
                coverFile = corruptCover,
                expectedEpoch = corruptEpoch,
                expectedTrackId = corruptTrack.id,
                expectedTrackIdentity = corruptFirst.trackIdentity,
                expectedCoverIdentity = corruptIdentity,
                pushReason = corruptFirst.reason,
                requireInstalled = false,
                pushAction = { false },
                fallbackAction = { fallbackCount.incrementAndGet() },
            )
            assertFalse(pushResult)
            assertEquals(1, fallbackCount.get())

            val corruptSecond = displayAdapter.evaluateHostCoverUpdate(
                sourceId = corruptTrack.id,
                activeTrack = corruptTrack,
                epoch = corruptEpoch,
                pushed = null,
            )
            assertEquals(SpwCoverDisplayAdapter.HostCoverDecisionAction.FALLBACK_ALLOW_HOST, corruptSecond.action)
            assertEquals("PREVIOUSLY_FAILED_DECODE", corruptSecond.reason)

            // 8. 快速切歌后旧 epoch 异步任务 -> 直接忽略（STALE_EPOCH_IGNORED），不推送旧封面也不触发回退
            val nextEpoch = displayAdapter.onTrackChanged(cachedTrack)
            assertTrue(nextEpoch > corruptEpoch)
            val stalePushCalls = AtomicInteger(0)
            val staleFallbackCalls = AtomicInteger(0)
            val staleOk = displayAdapter.executeScheduledCacheCoverPush(
                coverFile = validCover,
                expectedEpoch = corruptEpoch,
                expectedTrackId = corruptTrack.id,
                expectedTrackIdentity = corruptFirst.trackIdentity,
                expectedCoverIdentity = corruptIdentity,
                pushReason = "HOST_CALLBACK_FIRST_SYNC",
                requireInstalled = false,
                pushAction = {
                    stalePushCalls.incrementAndGet()
                    true
                },
                fallbackAction = { staleFallbackCalls.incrementAndGet() },
            )
            assertFalse(staleOk)
            assertEquals(0, stalePushCalls.get())
            assertEquals(0, staleFallbackCalls.get())
        } finally {
            displayAdapter.close()
        }
    }
}

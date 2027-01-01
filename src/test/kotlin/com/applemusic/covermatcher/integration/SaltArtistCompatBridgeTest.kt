package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.application.AutoMatchService
import com.applemusic.covermatcher.application.BatchMatchService
import com.applemusic.covermatcher.application.CoverApplyService
import com.applemusic.covermatcher.application.PluginSettings
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.provider.AppleHttpTransport
import com.applemusic.covermatcher.provider.AppleMusicSearchProvider
import com.applemusic.covermatcher.provider.ArtworkDownloader
import com.applemusic.covermatcher.shared.CoverQuery
import com.applemusic.covermatcher.shared.CoverResolution
import com.applemusic.covermatcher.shared.CoverResolver
import com.applemusic.covermatcher.storage.CoverDatabase
import com.applemusic.covermatcher.storage.CoverFileStore
import com.applemusic.covermatcher.storage.CoverMappingRepository
import com.applemusic.covermatcher.storage.SearchCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

/**
 * 专项测试：统一封面变更通知（CoverResolver）与 Salt Artist 0.3.8 缓存失效桥接（SaltArtistCompatBridge），
 * 覆盖单曲/批量替换、删除与恢复通知、多 side 精准清理、历史缓存迁移、异常降级及并发防旧图回写。
 */
class SaltArtistCompatBridgeTest {

    private val dummyTransport = object : AppleHttpTransport {
        override fun get(url: String, headers: Map<String, String>, timeoutMs: Long) =
            AppleHttpTransport.Response(statusCode = 404, body = ByteArray(0), headers = emptyMap())
    }

    private fun writeSolidJpeg(path: Path, color: Color, size: Int = 256): Path {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = color
        g.fillRect(0, 0, size, size)
        g.dispose()
        Files.createDirectories(path.parent)
        ImageIO.write(img, "jpg", path.toFile())
        return path
    }

    private fun createCachedPng(coverDir: Path, trackId: String, side: Int, payload: String = "old", mtimeMs: Long? = null): Path {
        Files.createDirectories(coverDir)
        val hash = SaltArtistCompatBridge.sha256TrackIdHex(trackId)
        val file = coverDir.resolve("$hash-$side.png")
        Files.writeString(file, payload)
        if (mtimeMs != null) {
            Files.setLastModifiedTime(file, FileTime.fromMillis(mtimeMs))
        }
        return file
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

    /**
     * 忠实模拟 Salt Artist 0.3.8 DemandArtworkCache 的 lock + generation + epoch 守卫行为。
     */
    private class FakeSaltArtistArtworkCache(override val coverDirectory: Path) : SaltArtistCompatBridge.SaltArtistHandle {
        val lock = Any()
        val generation = AtomicLong(0L)
        val memory = HashMap<String, String>()
        val clearCalls = AtomicInteger(0)

        override fun clearMemoryAndRunLocked(action: () -> Unit): Boolean {
            synchronized(lock) {
                generation.incrementAndGet()
                memory.clear()
                clearCalls.incrementAndGet()
                action()
            }
            return true
        }

        override fun clearAllViaArtworkStore(): Int? {
            var count = 0
            clearMemoryAndRunLocked {
                if (Files.isDirectory(coverDirectory)) {
                    Files.list(coverDirectory).use { stream ->
                        stream.filter { Files.isRegularFile(it) }.forEach {
                            if (Files.deleteIfExists(it)) count++
                        }
                    }
                }
            }
            return count
        }

        override fun currentGeneration(): Long = generation.get()

        fun beginLoadEpoch(): Long = synchronized(lock) { generation.get() }

        /**
         * 模拟 DemandArtworkCache$Context.commit：仅在 generation == epoch 时允许写盘和写入内存。
         */
        fun tryCommitLoad(epoch: Long, trackId: String, side: Int, payload: String): Boolean {
            synchronized(lock) {
                if (generation.get() != epoch) {
                    return false
                }
                val hash = SaltArtistCompatBridge.sha256TrackIdHex(trackId)
                Files.createDirectories(coverDirectory)
                Files.writeString(coverDirectory.resolve("$hash-$side.png"), payload)
                memory["$trackId:$side"] = payload
                return true
            }
        }
    }

    @Test
    fun `unified change notifications carry exact affected trackIds after commit for single, album, delete, restore, and batch`() {
        val tempDir = Files.createTempDirectory("cover-notify-test-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val fileStore = CoverFileStore(tempDir, logger)
            val db = CoverDatabase(tempDir.resolve("database/cover-index.db"), logger)
            val repo = CoverMappingRepository(db, fileStore, logger)
            val resolver = CoverResolver(repo, logger = logger)
            val downloader = ArtworkDownloader(fileStore.temporaryDir, dummyTransport, logger)
            val searchProvider = AppleMusicSearchProvider(
                transport = dummyTransport,
                searchCache = SearchCache(tempDir.resolve("cache/search"), logger),
                logger = logger,
            )

            val events = CopyOnWriteArrayList<CoverResolver.CoverChangeEvent>()
            val legacyCount = AtomicInteger(0)
            resolver.addChangeListener { _, _ -> legacyCount.incrementAndGet() }
            resolver.addDetailedChangeListener { ev -> events += ev }

            val applyService = CoverApplyService(
                downloader = downloader,
                fileStore = fileStore,
                repository = repo,
                logger = logger,
                onMappingMutatedWithTracks = { reason, ids ->
                    resolver.invalidateCache(reason, ids, isFullInvalidation = ids.isEmpty())
                },
            )
            val autoMatchService = AutoMatchService(searchProvider, applyService, repo, { PluginSettings() }, logger)
            val batchService = BatchMatchService(
                applyService = applyService,
                autoMatchService = autoMatchService,
                repository = repo,
                settingsProvider = { PluginSettings() },
                logger = logger,
                onMappingsMutatedWithTracks = { reason, ids ->
                    resolver.invalidateCache(reason, ids, isFullInvalidation = ids.isEmpty())
                },
            )

            val t1 = newTrack("track-1", "晴天", album = "叶惠美")
            val t2 = newTrack("track-2", "以父之名", album = "叶惠美")
            val tOther = newTrack("track-other", "七里香", album = "七里香")
            repo.syncLibraryTracks(listOf(t1, t2, tOther))

            // 1. 专辑级替换：必须同时通知同专辑的 track-1 与 track-2，绝不包含无关的 track-other
            val redImg = writeSolidJpeg(tempDir.resolve("in/red.jpg"), Color.RED)
            applyService.applyLocalImageFile(t1, redImg, CoverScope.ALBUM_DEFAULT)
            assertEquals(1, events.size)
            assertEquals(1, legacyCount.get())
            assertFalse(events.last().isFullInvalidation)
            assertEquals(setOf("track-1", "track-2"), events.last().affectedTrackIds)
            assertTrue(resolver.resolve(CoverQuery.byTrackId("track-1")) is CoverResolution.Hit)

            // 2. 单曲覆盖：仅通知 track-1
            val blueImg = writeSolidJpeg(tempDir.resolve("in/blue.jpg"), Color.BLUE)
            applyService.applyLocalImageFile(t1, blueImg, CoverScope.TRACK_OVERRIDE)
            assertEquals(2, events.size)
            assertEquals(setOf("track-1"), events.last().affectedTrackIds)

            // 3. 恢复单曲至专辑默认：仅通知 track-1
            assertTrue(applyService.restoreTrackToAlbumDefault(t1.identity.fingerprintKey))
            assertEquals(3, events.size)
            assertEquals(setOf("track-1"), events.last().affectedTrackIds)

            // 4. 恢复原始封面（含专辑默认排除）：通知同专辑 track-1 与 track-2
            applyService.removeEffectiveCoverForTrack(t1, includeAlbumDefault = true)
            assertEquals(4, events.size)
            assertEquals(setOf("track-1", "track-2"), events.last().affectedTrackIds)
            assertTrue(resolver.resolve(CoverQuery.byTrackId("track-1")) is CoverResolution.UserExcluded)

            // 5. 批量删除映射：先为 tOther 应用单曲封面再批量删除，仅通知 track-other
            val greenImg = writeSolidJpeg(tempDir.resolve("in/green.jpg"), Color.GREEN)
            applyService.applyLocalImageFile(tOther, greenImg, CoverScope.TRACK_OVERRIDE)
            val mappings = repo.snapshot.value.trackMappings
            assertTrue(batchService.batchDeleteMappings(mappings, listOf(t1, t2, tOther)) > 0)
            assertEquals(setOf("track-other"), events.last().affectedTrackIds)
            assertFalse(events.last().affectedTrackIds.contains("track-1"))

            db.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `salt artist bridge deletes all side pngs for affected trackIds while preserving unrelated caches and bumping generation`() {
        val tempDir = Files.createTempDirectory("salt-artist-targeted-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val coverDir = tempDir.resolve("dev.saltartist/library-covers")
            val fakeCache = FakeSaltArtistArtworkCache(coverDir)
            val bridge = SaltArtistCompatBridge(
                dataRoot = tempDir.resolve("plugin-data"),
                logger = logger,
                handleResolver = { fakeCache },
                fallbackCoverDirResolver = { coverDir },
                asyncDispatch = false,
            )

            // 同一 trackId 的多个 side 尺寸（96 / 320 / 640）与无关 trackId 缓存
            val target96 = createCachedPng(coverDir, "track-a", 96)
            val target320 = createCachedPng(coverDir, "track-a", 320)
            val target640 = createCachedPng(coverDir, "track-a", 640)
            val keep320 = createCachedPng(coverDir, "track-unrelated", 320)
            fakeCache.memory["track-a:640"] = "old-bitmap"

            val outcome = bridge.applyChangeEvent(
                CoverResolver.CoverChangeEvent(
                    revision = 2L,
                    reason = "apply-local-image",
                    affectedTrackIds = setOf("track-a"),
                    isFullInvalidation = false,
                ),
            )

            assertTrue(outcome.handled)
            assertEquals(3, outcome.deletedDiskFiles)
            assertTrue(outcome.memoryInvalidated)
            assertEquals(1L, outcome.generationAfter)
            assertFalse("track-a 96px 缓存应被清理", Files.exists(target96))
            assertFalse("track-a 320px 缓存应被清理", Files.exists(target320))
            assertFalse("track-a 640px 缓存应被清理", Files.exists(target640))
            assertTrue("无关曲目磁盘缓存必须完整保留", Files.exists(keep320))
            assertTrue("内存缓存应已清空", fakeCache.memory.isEmpty())

            bridge.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `historical cache migration cleans stale files once and subsequent startups skip fresh caches`() {
        val tempDir = Files.createTempDirectory("salt-artist-history-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val coverDir = tempDir.resolve("dev.saltartist/library-covers")
            val dataRoot = tempDir.resolve("plugin-data")
            val fakeCache = FakeSaltArtistArtworkCache(coverDir)
            val bridge = SaltArtistCompatBridge(
                dataRoot = dataRoot,
                logger = logger,
                handleResolver = { fakeCache },
                fallbackCoverDirResolver = { coverDir },
                asyncDispatch = false,
            )

            val now = System.currentTimeMillis()
            val histMapped = createCachedPng(coverDir, "track-mapped", 640, mtimeMs = now - 86_400_000L)
            val histExcluded = createCachedPng(coverDir, "track-excluded", 320, mtimeMs = now - 86_400_000L)
            val histUnmatched = createCachedPng(coverDir, "track-unmatched", 320, mtimeMs = now - 86_400_000L)

            // 1. 首次启动：清理已映射与已排除的历史缓存，保留未匹配曲目缓存，写入标记文件
            val first = bridge.reconcileHistoricalCacheOnStartup(
                mappedTrackUpdatedAt = mapOf("track-mapped" to (now - 10_000L)),
                excludedTrackIds = setOf("track-excluded"),
            )
            assertTrue(first.handled)
            assertEquals(2, first.deletedDiskFiles)
            assertTrue(first.memoryInvalidated)
            assertFalse(Files.exists(histMapped))
            assertFalse(Files.exists(histExcluded))
            assertTrue("未匹配曲目缓存不应被误删", Files.exists(histUnmatched))

            // 2. 模拟 Salt Artist 重新拉取并缓存了最新的 PNG（mtime 晚于 mapping updatedAt）
            val freshMapped = createCachedPng(coverDir, "track-mapped", 640, payload = "new-apple-cover", mtimeMs = now)
            val clearCountBeforeSecondStart = fakeCache.clearCalls.get()

            // 3. 第二次启动：缓存时间戳已最新，绝不无条件清空缓存
            val second = bridge.reconcileHistoricalCacheOnStartup(
                mappedTrackUpdatedAt = mapOf("track-mapped" to (now - 10_000L)),
                excludedTrackIds = setOf("track-excluded"),
            )
            assertTrue(second.handled)
            assertEquals(0, second.deletedDiskFiles)
            assertFalse(second.memoryInvalidated)
            assertEquals(clearCountBeforeSecondStart, fakeCache.clearCalls.get())
            assertTrue(Files.exists(freshMapped))

            // 4. 若在 Salt Artist 停用期间用户更新了映射（updatedAt 晚于磁盘文件），下次启动仅精准清理该过期文件
            val third = bridge.reconcileHistoricalCacheOnStartup(
                mappedTrackUpdatedAt = mapOf("track-mapped" to (now + 5_000L)),
                excludedTrackIds = emptySet(),
            )
            assertEquals(1, third.deletedDiskFiles)
            assertTrue(third.memoryInvalidated)
            assertFalse(Files.exists(freshMapped))

            bridge.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `missing salt artist and incompatible handle degrade safely without throwing`() {
        val tempDir = Files.createTempDirectory("salt-artist-degrade-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))

            // 1. Salt Artist 未安装
            val absentBridge = SaltArtistCompatBridge(
                dataRoot = tempDir.resolve("plugin-data-1"),
                logger = logger,
                handleResolver = { null },
                fallbackCoverDirResolver = { null },
                asyncDispatch = false,
            )
            val absentOutcome = absentBridge.applyChangeEvent(
                CoverResolver.CoverChangeEvent(2L, "apply-local-image", setOf("t1"), false),
            )
            assertFalse(absentOutcome.handled)
            assertEquals("salt-artist-not-present", absentOutcome.degradedReason)
            absentBridge.close()

            // 2. Salt Artist 不兼容版本（内存清理 API 不可用，安全降级为精准磁盘清理）
            val coverDir = tempDir.resolve("incompatible/library-covers")
            val staleFile = createCachedPng(coverDir, "t1", 640)
            val incompatibleHandle = object : SaltArtistCompatBridge.SaltArtistHandle {
                override val coverDirectory: Path = coverDir
                override fun clearMemoryAndRunLocked(action: () -> Unit): Boolean = false
                override fun clearAllViaArtworkStore(): Int? = null
                override fun currentGeneration(): Long? = null
            }
            val degradedBridge = SaltArtistCompatBridge(
                dataRoot = tempDir.resolve("plugin-data-2"),
                logger = logger,
                handleResolver = { incompatibleHandle },
                fallbackCoverDirResolver = { coverDir },
                asyncDispatch = false,
            )
            val degradedOutcome = degradedBridge.applyChangeEvent(
                CoverResolver.CoverChangeEvent(3L, "apply-local-image", setOf("t1"), false),
            )
            assertTrue(degradedOutcome.handled)
            assertEquals(1, degradedOutcome.deletedDiskFiles)
            assertFalse(degradedOutcome.memoryInvalidated)
            assertFalse("降级模式下仍应安全删除磁盘旧缓存", Files.exists(staleFile))
            degradedBridge.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `concurrent stale load finishing after invalidation is blocked from writing back old cover`() {
        val tempDir = Files.createTempDirectory("salt-artist-concurrency-")
        try {
            val logger = PluginLogger(tempDir.resolve("logs"))
            val coverDir = tempDir.resolve("dev.saltartist/library-covers")
            val fakeCache = FakeSaltArtistArtworkCache(coverDir)
            val bridge = SaltArtistCompatBridge(
                dataRoot = tempDir.resolve("plugin-data"),
                logger = logger,
                handleResolver = { fakeCache },
                fallbackCoverDirResolver = { coverDir },
                asyncDispatch = false,
            )

            val trackId = "track-race"
            createCachedPng(coverDir, trackId, 640, payload = "very-old")

            // 1. 后台旧任务在 epoch=0 开始加载旧封面，并在写回前挂起
            val oldTaskStarted = CountDownLatch(1)
            val allowOldTaskCommit = CountDownLatch(1)
            val oldTaskCommitted = AtomicInteger(-1)

            val oldWorker = Thread {
                val epoch = fakeCache.beginLoadEpoch()
                oldTaskStarted.countDown()
                assertTrue(allowOldTaskCommit.await(5, TimeUnit.SECONDS))
                val committed = fakeCache.tryCommitLoad(epoch, trackId, 640, "stale-old-cover")
                oldTaskCommitted.set(if (committed) 1 else 0)
            }
            oldWorker.start()
            assertTrue(oldTaskStarted.await(5, TimeUnit.SECONDS))

            // 2. 在旧任务完成前，用户替换封面 -> 触发桥接在锁内递增 generation 并删除旧磁盘文件
            val outcome = bridge.applyChangeEvent(
                CoverResolver.CoverChangeEvent(10L, "apply-local-image", setOf(trackId), false),
            )
            assertEquals(1, outcome.deletedDiskFiles)
            assertEquals(1L, outcome.generationAfter)

            // 3. 放行旧任务尝试提交 -> 必须被 generation != epoch 拒绝，不得回写磁盘与内存
            allowOldTaskCommit.countDown()
            oldWorker.join(5_000L)
            assertEquals("过期旧任务绝不能提交旧缓存", 0, oldTaskCommitted.get())
            val cacheFile = coverDir.resolve("${SaltArtistCompatBridge.sha256TrackIdHex(trackId)}-640.png")
            assertFalse("过期旧任务绝不能将旧封面回写磁盘", Files.exists(cacheFile))
            assertTrue(fakeCache.memory.isEmpty())

            // 4. 新加载请求在 epoch=1 拉取新封面并成功提交
            val newEpoch = fakeCache.beginLoadEpoch()
            assertEquals(1L, newEpoch)
            assertTrue(fakeCache.tryCommitLoad(newEpoch, trackId, 640, "fresh-apple-music-cover"))
            assertEquals("fresh-apple-music-cover", Files.readString(cacheFile))
            assertEquals("fresh-apple-music-cover", fakeCache.memory["$trackId:640"])

            // 5. 连续第二次替换 -> 再次失效并加载第三版封面，无状态错乱
            val secondOutcome = bridge.applyChangeEvent(
                CoverResolver.CoverChangeEvent(11L, "apply-local-image", setOf(trackId), false),
            )
            assertEquals(1, secondOutcome.deletedDiskFiles)
            assertEquals(2L, secondOutcome.generationAfter)
            assertFalse(Files.exists(cacheFile))
            val thirdEpoch = fakeCache.beginLoadEpoch()
            assertTrue(fakeCache.tryCommitLoad(thirdEpoch, trackId, 640, "third-apple-music-cover"))
            assertEquals("third-apple-music-cover", Files.readString(cacheFile))

            bridge.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}

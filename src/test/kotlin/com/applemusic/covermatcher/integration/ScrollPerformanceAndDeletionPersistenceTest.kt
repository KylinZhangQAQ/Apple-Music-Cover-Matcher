@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.application.AutoMatchService
import com.applemusic.covermatcher.application.BatchMatchService
import com.applemusic.covermatcher.application.CoverApplyService
import com.applemusic.covermatcher.application.ManualSearchService
import com.applemusic.covermatcher.application.PluginSettings
import com.applemusic.covermatcher.application.PluginSettingsStore
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.AppleStorefront
import com.applemusic.covermatcher.domain.ArtworkQuality
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.MatchCandidate
import com.applemusic.covermatcher.domain.MatchingEngine
import com.applemusic.covermatcher.provider.AppleHttpTransport
import com.applemusic.covermatcher.provider.AppleMusicSearchProvider
import com.applemusic.covermatcher.provider.ArtworkDownloader
import com.applemusic.covermatcher.storage.CoverDatabase
import com.applemusic.covermatcher.storage.CoverFileStore
import com.applemusic.covermatcher.storage.CoverMappingRepository
import com.applemusic.covermatcher.storage.SearchCache
import com.applemusic.covermatcher.ui.CoverMatcherViewModel
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

class ScrollPerformanceAndDeletionPersistenceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ==================== 问题一：列表滚动性能回归测试 ====================

    @Test
    fun `list thumbnail fast resolver prefers 256px thumbnail over full cover and skips disk stat on cache hit`() = runBlocking {
        val root = tempFolder.newFolder("perf-thumb-resolver").toPath()
        val logger = PluginLogger(root.resolve("logs"))
        val fileStore = CoverFileStore(root, logger)
        val db = CoverDatabase(root.resolve("database/cover-index.db"), logger)
        val repo = CoverMappingRepository(db, fileStore, logger)
        val transport = StaticMockTransport(createJpegBytes(1200, 1200, Color(220, 60, 90)))
        val downloader = ArtworkDownloader(fileStore.temporaryDir, transport, logger)
        val applyService = CoverApplyService(downloader, fileStore, repo, logger)

        val track = sampleTrack("t1", "七里香", "周杰伦", "七里香", "D:/Music/七里香.flac")
        repo.syncLibraryTracks(listOf(track))
        applyService.applyCandidate(
            targetTracks = listOf(track),
            candidate = sampleCandidate("七里香", "周杰伦", "1001"),
            scope = CoverScope.ALBUM_DEFAULT,
            matchScore = 96.0,
            isManual = false,
            quality = ArtworkQuality.HD_1200,
        )

        val fullPath = repo.resolve(track.spwTrackId, track.path)
        val listThumb = repo.resolveListThumbnail(track.path, preferThumbnail = true)
        val albumFull = repo.resolveListThumbnail(track.path, preferThumbnail = false)

        assertNotNull(fullPath)
        assertNotNull(listThumb)
        assertNotNull(albumFull)
        assertTrue(
            "歌曲列表缩略图应优先解析预生成的 256px thumbnails 文件，避免滚动时解码 1200px+ 原图: ${listThumb!!.path}",
            listThumb.path.toString().replace('\\', '/').contains("/thumbnails/"),
        )
        assertEquals(fullPath!!.toAbsolutePath().normalize(), albumFull!!.path.toAbsolutePath().normalize())

        // 二次调用命中 resolvedListPathCache，返回同一对象
        val cachedAgain = repo.resolveListThumbnail(track.path, preferThumbnail = true)
        assertEquals(listThumb, cachedAgain)
        db.close()
    }

    @Test
    fun `concurrent list thumbnail requests for same album deduplicate into a single decode`() = runBlocking {
        val root = tempFolder.newFolder("perf-singleflight").toPath()
        val logger = PluginLogger(root.resolve("logs"))
        val coverPath = root.resolve("album_shared.jpg")
        java.nio.file.Files.write(coverPath, createJpegBytes(800, 800, Color(50, 140, 220)))

        val adapter = SpwCoverDisplayAdapter(
            spwVersion = "1.20.0",
            cacheDir = root.resolve("cache"),
            logger = logger,
            resolver = SpwCoverDisplayAdapter.CoverPathResolver { _, _ -> coverPath },
        )

        val results = (1..12).map {
            async(Dispatchers.IO) {
                adapter.decodeListThumbnailDeduped(coverPath, 192)
            }
        }.awaitAll()

        assertTrue("12 个并发请求都应拿到有效位图", results.all { it != null })
        assertEquals(
            "同专辑 12 首歌曲同时进入列表视口时，单飞去重应只触发 1 次真实图片解码",
            1,
            adapter.listDecodeExecutionCount.get(),
        )
        adapter.close()
    }

    @Test
    fun `onTrackChanged does not increment liveCoverRevision so track switching avoids full list recomposition`() {
        val root = tempFolder.newFolder("perf-track-change-rev").toPath()
        val logger = PluginLogger(root.resolve("logs"))
        val adapter = SpwCoverDisplayAdapter(
            spwVersion = "1.20.0",
            cacheDir = root.resolve("cache"),
            logger = logger,
            resolver = SpwCoverDisplayAdapter.CoverPathResolver { _, _ -> null },
        )

        val before = adapter.liveCoverRevision
        adapter.onTrackChanged(
            MediaItem(
                id = "track-1",
                title = "晴天",
                artist = "周杰伦",
                album = "叶惠美",
                albumArtist = "周杰伦",
                path = "D:/Music/晴天.flac",
                duration = 269000L,
            ),
        )
        assertEquals("切歌不应递增 liveCoverRevision 以避免触发整个歌单列表全量重组", before, adapter.liveCoverRevision)
        adapter.close()
    }

    // ==================== 问题二：删除封面关联持久化回归测试 ====================

    @Test
    fun `test 1 and 2 - deleted cover persists across plugin restart and blocks silent playback auto-match`() = runBlocking {
        val root = tempFolder.newFolder("persist-delete-restart").toPath()
        val track = sampleTrack("spw-1", "夜曲", "周杰伦", "十一月的萧邦", "D:/Music/夜曲.flac")
        val jpegBytes = createJpegBytes(600, 600, Color(30, 30, 80))

        // Session 1: 匹配并应用封面 -> 用户删除封面关联 -> 立即恢复原始封面
        run {
            val env = createSession(root, jpegBytes, listOf(track))
            env.applyService.applyCandidate(
                targetTracks = listOf(track),
                candidate = sampleCandidate("十一月的萧邦", "周杰伦", "2001"),
                scope = CoverScope.TRACK_OVERRIDE,
                matchScore = 95.0,
                isManual = false,
                quality = ArtworkQuality.HD_1200,
            )
            assertNotNull("应用后应能解析到独立封面", env.repo.resolve(track.spwTrackId, track.path))

            assertTrue(env.applyService.deleteTrackCoverMapping(track.identity.fingerprintKey, fallbackTrack = track))
            assertNull("删除后应立即恢复原始封面", env.repo.resolve(track.spwTrackId, track.path))
            assertTrue("删除后应写入排除状态", env.repo.isTrackExcluded(track))
            env.close()
        }

        // Session 2: 模拟重启插件 / 重启 Salt Player
        run {
            val env = createSession(root, jpegBytes, listOf(track))
            assertNull("重启后仍必须保持原始封面，不得自动恢复", env.repo.resolve(track.spwTrackId, track.path))
            assertTrue("重启后排除状态必须持久保留", env.repo.isTrackExcluded(track))

            // 模拟开启播放时静默自动匹配（autoMatchOnTrackPlay = true）
            val silentApplied = env.autoMatch.matchSingleTrackSilentlyIfMissing(track)
            assertFalse("播放时静默自动匹配不得重新覆盖用户主动删除的歌曲", silentApplied)
            assertEquals("已排除歌曲甚至不应触发网络请求", 0, env.transport.searchRequestCount.get())
            assertNull(env.repo.resolve(track.spwTrackId, track.path))

            // 模拟重启恢复待确认记录
            env.autoMatch.recoverPersistedItems(listOf(track))
            assertTrue("已排除歌曲不应重新出现在待确认恢复列表中", env.autoMatch.state.value.items.isEmpty())
            env.close()
        }
    }

    @Test
    fun `test 3 - explicit auto-search uncovered tracks re-enables matching and clears exclusion on success`() = runBlocking {
        val root = tempFolder.newFolder("persist-delete-research").toPath()
        val track = sampleTrack("spw-2", "稻香", "周杰伦", "魔杰座", "D:/Music/稻香.flac")
        val jpegBytes = createJpegBytes(600, 600, Color(80, 180, 90))

        // Session 1: 应用专辑封面 -> 删除专辑封面 -> 验证持久化排除
        run {
            val env = createSession(root, jpegBytes, listOf(track))
            env.applyService.applyCandidate(
                targetTracks = listOf(track),
                candidate = sampleCandidate("魔杰座", "周杰伦", "2002"),
                scope = CoverScope.ALBUM_DEFAULT,
                matchScore = 97.0,
                isManual = false,
                quality = ArtworkQuality.HD_1200,
            )
            assertTrue(env.applyService.removeAlbumDefaultCover(track.identity.albumKey!!, relatedTracks = listOf(track)))
            assertNull(env.repo.resolve(track.spwTrackId, track.path))
            assertTrue(env.repo.isTrackExcluded(track))
            env.close()
        }

        // Session 2: 点击「开始匹配未覆盖歌曲」(includeUserExcluded = true) -> 重新搜索并恢复封面
        run {
            val env = createSession(root, jpegBytes, listOf(track))
            assertTrue(env.repo.isTrackExcluded(track))

            env.autoMatch.start(listOf(track), skipExistingCovers = true, includeUserExcluded = true)
            awaitAutoMatchFinished(env.autoMatch)

            assertFalse("主动重新匹配成功后应解除该曲目的排除状态", env.repo.isTrackExcluded(track))
            assertNotNull("重新匹配成功后应恢复独立封面显示", env.repo.resolve(track.spwTrackId, track.path))
            env.close()
        }

        // Session 3: 再次重启插件验证新匹配结果正常保留
        run {
            val env = createSession(root, jpegBytes, listOf(track))
            assertFalse(env.repo.isTrackExcluded(track))
            assertNotNull("再次重启后新匹配结果必须正常保留", env.repo.resolve(track.spwTrackId, track.path))
            env.close()
        }
    }

    @Test
    fun `test 4 - deleting tracks A and B keeps track C intact and researching A does not clear B exclusion`() = runBlocking {
        val root = tempFolder.newFolder("persist-multi-track-isolation").toPath()
        val trackA = sampleTrack("spw-a", "晴天", "周杰伦", "叶惠美", "D:/Music/晴天.flac")
        val trackB = sampleTrack("spw-b", "简单爱", "周杰伦", "范特西", "D:/Music/简单爱.flac")
        val trackC = sampleTrack("spw-c", "江南", "林俊杰", "第二天堂", "D:/Music/江南.flac")
        val allTracks = listOf(trackA, trackB, trackC)
        val jpegBytes = createJpegBytes(600, 600, Color(100, 120, 210))

        // Session 1: A/B/C 全部应用封面，然后删除 A 和 B，保留 C
        run {
            val env = createSession(root, jpegBytes, allTracks)
            env.applyService.applyCandidate(listOf(trackA), sampleCandidate("叶惠美", "周杰伦", "3001"), CoverScope.TRACK_OVERRIDE, 95.0, false, ArtworkQuality.HD_1200)
            env.applyService.applyCandidate(listOf(trackB), sampleCandidate("范特西", "周杰伦", "3002"), CoverScope.TRACK_OVERRIDE, 95.0, false, ArtworkQuality.HD_1200)
            env.applyService.applyCandidate(listOf(trackC), sampleCandidate("第二天堂", "林俊杰", "3003"), CoverScope.TRACK_OVERRIDE, 95.0, false, ArtworkQuality.HD_1200)

            assertTrue(env.applyService.deleteTrackCoverMapping(trackA.identity.fingerprintKey, fallbackTrack = trackA))
            assertTrue(env.applyService.deleteTrackCoverMapping(trackB.identity.fingerprintKey, fallbackTrack = trackB))
            env.close()
        }

        // Session 2: 重启后 A/B 保持删除，C 保持覆盖；只对 A 主动重搜，不得误清 B 的删除记录
        run {
            val env = createSession(root, jpegBytes, allTracks)
            assertNull(env.repo.resolve(trackA.spwTrackId, trackA.path))
            assertNull(env.repo.resolve(trackB.spwTrackId, trackB.path))
            assertNotNull("歌曲 C 应保持原有封面不受影响", env.repo.resolve(trackC.spwTrackId, trackC.path))

            env.autoMatch.start(listOf(trackA), skipExistingCovers = true, includeUserExcluded = true)
            awaitAutoMatchFinished(env.autoMatch)

            assertNotNull("A 重新匹配后应恢复封面", env.repo.resolve(trackA.spwTrackId, trackA.path))
            assertTrue("重搜 A 绝不能意外清除 B 的删除记录", env.repo.isTrackExcluded(trackB))
            assertNull(env.repo.resolve(trackB.spwTrackId, trackB.path))
            assertNotNull("C 仍保持原有封面", env.repo.resolve(trackC.spwTrackId, trackC.path))
            env.close()
        }
    }

    @Test
    fun `test 5 - mid-search deletion race guard and moved path migration preserve exclusion`() = runBlocking {
        val root = tempFolder.newFolder("persist-race-and-move").toPath()
        val track = sampleTrack("spw-race", "告白气球", "周杰伦", "周杰伦的床边故事", "D:/Music/告白气球.flac")
        val jpegBytes = createJpegBytes(600, 600, Color(200, 100, 140))

        val searchEntered = CountDownLatch(1)
        val allowSearchReturn = CountDownLatch(1)

        val env = createSession(
            root = root,
            jpegBytes = jpegBytes,
            tracks = listOf(track),
            onSearchHook = {
                searchEntered.countDown()
                allowSearchReturn.await(5, TimeUnit.SECONDS)
            },
        )

        // 先启动自动匹配，在网络请求挂起期间用户主动删除/排除该曲目
        env.autoMatch.start(listOf(track), skipExistingCovers = true, includeUserExcluded = true)
        assertTrue("搜索任务应进入网络请求阶段", searchEntered.await(5, TimeUnit.SECONDS))
        delay(20) // 确保 excludedAt > taskStartedAtMs
        env.applyService.deleteTrackCoverMapping(track.identity.fingerprintKey, fallbackTrack = track)
        allowSearchReturn.countDown()
        awaitAutoMatchFinished(env.autoMatch)

        assertTrue("搜索过程中删除封面后，排除状态必须保持", env.repo.isTrackExcluded(track))
        assertNull("竞态防护必须阻止旧搜索任务将封面重新写回", env.repo.resolve(track.spwTrackId, track.path))

        // 模拟歌曲文件移动到新路径、SPW ID 变更
        val movedTrack = track.copy(spwTrackId = "spw-race-new", path = "E:/Archive/告白气球.flac")
        env.repo.syncLibraryTracks(listOf(movedTrack))
        assertTrue("歌曲移动路径后排除状态应自动迁移保持生效", env.repo.isTrackExcluded(movedTrack))
        assertNull(env.repo.resolve(movedTrack.spwTrackId, movedTrack.path))
        env.close()
    }

    // ==================== 问题三：单曲匹配结果列表滚动重置与防串台回归测试 ====================

    @Test
    fun `manual match resets scroll token on track switch, storefront switch, and drops stale async results`() = runBlocking {
        val root = tempFolder.newFolder("manual-scroll-reset").toPath()
        val host = com.applemusic.covermatcher.testkit.SimulatedSpwHost(root.resolve("spw-config")).also {
            it.installAsGlobalInstance()
        }
        val logger = PluginLogger(root.resolve("logs"))
        val fileStore = CoverFileStore(root, logger)
        val db = CoverDatabase(root.resolve("database/cover-index.db"), logger)
        val repo = CoverMappingRepository(db, fileStore, logger)
        val searchCache = SearchCache(root.resolve("cache/search"), logger)
        val jpegBytes = createJpegBytes(400, 400, Color(120, 80, 190))

        val slowFirstEntered = CountDownLatch(1)
        val releaseSlowFirst = CountDownLatch(1)
        val trackA = sampleTrack("m-a", "旧歌A", "歌手A", "专辑A", "D:/Music/A.flac")
        val trackB = sampleTrack("m-b", "新歌B", "歌手B", "专辑B", "D:/Music/B.flac")

        val transport = object : AppleHttpTransport {
            override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
                if (url.contains("mzstatic.com")) {
                    return AppleHttpTransport.Response(200, jpegBytes, mapOf("content-type" to listOf("image/jpeg")))
                }
                val isFirst = url.contains("%E6%97%A7%E6%AD%8C") || url.contains("旧歌")
                if (isFirst) {
                    slowFirstEntered.countDown()
                    releaseSlowFirst.await(5, TimeUnit.SECONDS)
                    val payload = """{"resultCount":1,"results":[{"wrapperType":"track","kind":"song","collectionId":111,"trackId":1110,"artistName":"歌手A","collectionName":"专辑A","trackName":"旧歌A","artworkUrl100":"https://mock.mzstatic.com/image/111/100x100bb.jpg","trackTimeMillis":200000,"trackCount":8}]}"""
                    return AppleHttpTransport.Response(200, payload.toByteArray(Charsets.UTF_8), mapOf("content-type" to listOf("application/json")))
                }
                val sfTag = if (url.contains("country=jp", ignoreCase = true)) "JP" else "CN"
                val payload = """{"resultCount":1,"results":[{"wrapperType":"collection","collectionType":"Album","collectionId":222,"artistName":"歌手B","collectionName":"专辑B_$sfTag","artworkUrl100":"https://mock.mzstatic.com/image/222/100x100bb.jpg","trackCount":8}]}"""
                return AppleHttpTransport.Response(200, payload.toByteArray(Charsets.UTF_8), mapOf("content-type" to listOf("application/json")))
            }
        }

        val provider = AppleMusicSearchProvider(transport = transport, searchCache = searchCache, logger = logger)
        val downloader = ArtworkDownloader(fileStore.temporaryDir, transport, logger)
        val applyService = CoverApplyService(downloader, fileStore, repo, logger)
        val settingsStore = PluginSettingsStore(null)
        val manualService = ManualSearchService(provider, downloader, fileStore) { MatchingEngine() }
        val autoMatch = AutoMatchService(provider, applyService, repo, { settingsStore.state.value }, logger)
        val batchService = BatchMatchService(applyService, autoMatch, repo, { settingsStore.state.value }, logger)
        val displayAdapter = SpwCoverDisplayAdapter("1.20.0", root.resolve("cache"), logger, repo)
        val libraryAdapter = SpwLibraryAdapter(logger)
        val playbackAdapter = SpwPlaybackAdapter(displayAdapter, logger)
        val vm = CoverMatcherViewModel(
            pluginContext = PluginContext(
                pluginId = "com.applemusic.covermatcher",
                pluginVersion = "1.0.3",
                pluginPath = root.toString(),
                spwVersion = "1.20.0",
                spwChannel = com.xuncorp.spw.workshop.api.Channel.Steam,
            ),
            libraryAdapter = libraryAdapter,
            playbackAdapter = playbackAdapter,
            displayAdapter = displayAdapter,
            autoMatchService = autoMatch,
            manualSearchService = manualService,
            batchMatchService = batchService,
            coverApplyService = applyService,
            repository = repo,
            fileStore = fileStore,
            searchCache = searchCache,
            settingsStore = settingsStore,
            downloader = downloader,
            logger = logger,
        )

        // 1. 打开歌曲 A 发起慢速搜索
        vm.openManualMatchForTrack(trackA, autoTriggerSearch = true)
        val tokenA = vm.manualState.value.resultsResetToken
        assertTrue("歌曲 A 搜索应已进入网络层", slowFirstEntered.await(5, TimeUnit.SECONDS))

        // 2. 在歌曲 A 尚未返回时快速切换到歌曲 B -> 触发滚动重置令牌递增，旧请求代次失效
        vm.openManualMatchForTrack(trackB, autoTriggerSearch = true)
        val tokenB = vm.manualState.value.resultsResetToken
        assertTrue("切换歌曲后 resultsResetToken 必须递增以触发列表回到顶部", tokenB > tokenA)

        // 3. 释放旧的歌曲 A 慢请求，验证旧结果被代次门禁丢弃且歌曲 B 正常展示
        releaseSlowFirst.countDown()
        for (i in 0 until 150) {
            if (!vm.manualState.value.searching && vm.manualState.value.candidates.isNotEmpty()) break
            delay(20)
        }
        assertEquals("旧歌曲 A 的延迟返回绝不能覆盖当前歌曲 B 的结果", "专辑B_CN", vm.manualState.value.candidates.first().candidate.albumName)
        assertEquals(trackB.identity.fingerprintKey, vm.manualState.value.selectedTrack?.identity?.fingerprintKey)

        // 4. 切换搜索来源/地区 CN -> JP 并重新搜索 -> 触发滚动重置令牌递增并加载 JP 结果
        val tokenBeforeStorefront = vm.manualState.value.resultsResetToken
        vm.updateManualStorefront(AppleStorefront.JP)
        assertTrue("切换搜索来源后 resultsResetToken 必须递增", vm.manualState.value.resultsResetToken > tokenBeforeStorefront)
        vm.triggerManualSearch()
        for (i in 0 until 200) {
            if (!vm.manualState.value.searching && vm.manualState.value.candidates.firstOrNull()?.candidate?.albumName == "专辑B_JP") break
            delay(25)
        }
        assertEquals("切换来源后应展示 JP 区新结果", "专辑B_JP", vm.manualState.value.candidates.first().candidate.albumName)

        vm.close()
        autoMatch.close()
        displayAdapter.close()
        db.close()
        assertNotNull(host)
    }

    // ==================== 测试夹具 ====================

    private data class TestEnv(
        val db: CoverDatabase,
        val repo: CoverMappingRepository,
        val applyService: CoverApplyService,
        val autoMatch: AutoMatchService,
        val transport: StaticMockTransport,
    ) {
        fun close() {
            autoMatch.close()
            db.close()
        }
    }

    private fun createSession(
        root: Path,
        jpegBytes: ByteArray,
        tracks: List<LocalTrack>,
        onSearchHook: (() -> Unit)? = null,
    ): TestEnv {
        val logger = PluginLogger(root.resolve("logs"))
        val fileStore = CoverFileStore(root, logger)
        val db = CoverDatabase(root.resolve("database/cover-index.db"), logger)
        val repo = CoverMappingRepository(db, fileStore, logger)
        repo.syncLibraryTracks(tracks)
        val searchCache = SearchCache(root.resolve("cache/search"), logger)
        val transport = StaticMockTransport(jpegBytes, tracks, onSearchHook)
        val provider = AppleMusicSearchProvider(transport = transport, searchCache = searchCache, logger = logger)
        val downloader = ArtworkDownloader(fileStore.temporaryDir, transport, logger)
        val applyService = CoverApplyService(downloader, fileStore, repo, logger)
        val autoMatch = AutoMatchService(
            searchProvider = provider,
            applyService = applyService,
            repository = repo,
            settingsProvider = {
                PluginSettings(
                    autoApplyHighConfidence = true,
                    autoMatchOnTrackPlay = true,
                    maxConcurrency = 1,
                )
            },
            logger = logger,
        )
        return TestEnv(db, repo, applyService, autoMatch, transport)
    }

    private suspend fun awaitAutoMatchFinished(service: AutoMatchService) {
        repeat(200) {
            val phase = service.state.value.phase
            if (phase == AutoMatchService.TaskPhase.COMPLETED || phase == AutoMatchService.TaskPhase.CANCELLED) {
                return
            }
            delay(25)
        }
        error("AutoMatchService did not complete in time, current phase=${service.state.value.phase}")
    }

    private fun sampleTrack(id: String, title: String, artist: String, album: String, path: String) = LocalTrack(
        spwTrackId = id,
        title = title,
        artist = artist,
        album = album,
        albumArtist = artist,
        path = path,
        durationMs = 240_000L,
    )

    private fun sampleCandidate(album: String, artist: String, albumId: String) = MatchCandidate(
        appleAlbumId = albumId,
        appleTrackId = "trk_$albumId",
        albumName = album,
        artistName = artist,
        trackName = album,
        rawArtworkUrl = "https://mock.mzstatic.com/image/$albumId/100x100bb.jpg",
        storefront = "CN",
    )

    private fun createJpegBytes(width: Int, height: Int, color: Color): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = color
            g.fillRect(0, 0, width, height)
        } finally {
            g.dispose()
        }
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "jpg", out)
        img.flush()
        return out.toByteArray()
    }

    private class StaticMockTransport(
        private val jpegBytes: ByteArray,
        private val knownTracks: List<LocalTrack> = emptyList(),
        private val onSearchHook: (() -> Unit)? = null,
    ) : AppleHttpTransport {
        val searchRequestCount = AtomicInteger(0)

        override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
            if (url.contains("mzstatic.com")) {
                return AppleHttpTransport.Response(200, jpegBytes, mapOf("content-type" to listOf("image/jpeg")))
            }
            searchRequestCount.incrementAndGet()
            onSearchHook?.invoke()
            val resultsJson = knownTracks.mapIndexed { idx, t ->
                val cid = 9000 + idx
                """
                {
                  "wrapperType": "track",
                  "kind": "song",
                  "collectionId": $cid,
                  "trackId": ${cid * 10},
                  "artistName": "${t.artist}",
                  "collectionName": "${t.album}",
                  "trackName": "${t.title}",
                  "artworkUrl100": "https://mock.mzstatic.com/image/$cid/100x100bb.jpg",
                  "trackTimeMillis": ${t.durationMs},
                  "trackCount": 10
                }
                """.trimIndent()
            }.joinToString(",")
            val payload = """{"resultCount": ${knownTracks.size}, "results": [$resultsJson]}"""
            return AppleHttpTransport.Response(200, payload.toByteArray(Charsets.UTF_8), mapOf("content-type" to listOf("application/json")))
        }
    }
}

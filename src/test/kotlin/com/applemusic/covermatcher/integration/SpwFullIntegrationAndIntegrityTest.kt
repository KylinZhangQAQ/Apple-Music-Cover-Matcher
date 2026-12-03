@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.integration

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.applemusic.covermatcher.application.AutoMatchService
import com.applemusic.covermatcher.application.BatchMatchService
import com.applemusic.covermatcher.application.CoverApplyService
import com.applemusic.covermatcher.application.ManualSearchService
import com.applemusic.covermatcher.application.PluginSettings
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.ArtworkQuality
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.MatchingEngine
import com.applemusic.covermatcher.provider.AppleHttpTransport
import com.applemusic.covermatcher.provider.AppleMusicSearchProvider
import com.applemusic.covermatcher.provider.ArtworkDownloader
import com.applemusic.covermatcher.storage.CoverDatabase
import com.applemusic.covermatcher.storage.CoverFileStore
import com.applemusic.covermatcher.storage.CoverMappingRepository
import com.applemusic.covermatcher.storage.SearchCache
import com.applemusic.covermatcher.testkit.SimulatedSpwHost
import com.xuncorp.spw.workshop.api.Channel
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import com.xuncorp.voxzen.tag.TagParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO

/**
 * 覆盖第十部分「SPW 集成测试 (1~9)」与「原始文件完整性 SHA-256 全流程校验」的端到端集成测试。
 */
class SpwFullIntegrationAndIntegrityTest {

    private lateinit var tempRoot: Path
    private lateinit var audioDir: Path
    private lateinit var dataDir: Path
    private lateinit var host: SimulatedSpwHost

    private lateinit var audioFiles: Map<String, Path>
    private lateinit var initialAudioSha256: Map<String, String>

    companion object {
        private const val HOST_EMBEDDED_GRAY = 0xFF607D8B.toInt()
        private const val APPLE_ALBUM_GOLD = 0xFFFFB300.toInt()
        private const val APPLE_TRACK_PURPLE = 0xFF8E24AA.toInt()
        private const val PREVIEW_CYAN = 0xFF00ACC1.toInt()
    }

    @Before
    fun setUp() {
        PluginRuntime.stop()
        TagParser.clearEmbeddedCovers()

        tempRoot = Files.createTempDirectory("am-cover-e2e-")
        audioDir = tempRoot.resolve("audio")
        dataDir = tempRoot.resolve("plugin-data")
        Files.createDirectories(audioDir)

        // 创建 MP3 / FLAC / M4A / WAV 四种典型格式测试音频文件，内含模拟元数据与内嵌歌词字节
        audioFiles = mapOf(
            "mp3" to audioDir.resolve("Track1-AlbumShared.mp3").also {
                Files.write(it, "ID3-MP3-ORIGINAL-AUDIO-AND-LYRICS-BYTES-001".toByteArray())
            },
            "flac" to audioDir.resolve("Track2-AlbumShared.flac").also {
                Files.write(it, "fLaC-VORBIS-COMMENT-ORIGINAL-AUDIO-BYTES-002".toByteArray())
            },
            "m4a" to audioDir.resolve("Track3-SingleOverride.m4a").also {
                Files.write(it, "ftypM4A-MP4-ATOM-ORIGINAL-AUDIO-BYTES-003".toByteArray())
            },
            "wav" to audioDir.resolve("Track4-UnmatchedRaw.wav").also {
                Files.write(it, "RIFF-WAVE-PCM-ORIGINAL-AUDIO-BYTES-004".toByteArray())
            },
        )
        initialAudioSha256 = audioFiles.mapValues { (_, p) -> sha256Hex(p) }

        host = SimulatedSpwHost(tempRoot.resolve("spw-cfg")).also { it.installAsGlobalInstance() }

        val items = listOf(
            MediaItem("以父之名", "周杰伦", "叶惠美", "周杰伦", audioFiles.getValue("mp3").toString(), id = "id-1", duration = 342_000L, readable = true),
            MediaItem("晴天", "周杰伦", "叶惠美", "周杰伦", audioFiles.getValue("flac").toString(), id = "id-2", duration = 269_000L, readable = true),
            MediaItem("夜曲", "周杰伦", "十一月的萧邦", "周杰伦", audioFiles.getValue("m4a").toString(), id = "id-3", duration = 226_000L, readable = true),
            MediaItem("无名录音室小样", "未知乐队", "", "", audioFiles.getValue("wav").toString(), id = "id-4", duration = 90_000L, readable = true),
        )
        items.forEach { m ->
            host.tracks[m.id] = m
            host.embeddedCoverBytes[m.id] = makePngBytes(HOST_EMBEDDED_GRAY)
            TagParser.registerEmbeddedCover(m.path) { w, h -> solidBitmap(HOST_EMBEDDED_GRAY, w, h) }
        }
        host.currentMediaItemValue = items.first()
    }

    @After
    fun tearDown() {
        PluginRuntime.stop()
        TagParser.clearEmbeddedCovers()
        runCatching {
            Files.walk(tempRoot).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun `full workflow two-tier priority preview isolation rapid switching coexisting plugins and SHA256 invariance`() = runBlocking {
        val logger = PluginLogger(dataDir.resolve("logs"))
        val fileStore = CoverFileStore(dataDir, logger)
        val db = CoverDatabase(dataDir.resolve("database/cover-index.db"), logger)
        val repo = CoverMappingRepository(db, fileStore, logger)
        val searchCache = SearchCache(dataDir.resolve("cache/search"), logger)

        val albumGoldPng = makePngBytes(APPLE_ALBUM_GOLD)
        val trackPurplePng = makePngBytes(APPLE_TRACK_PURPLE)
        val previewCyanPng = makePngBytes(PREVIEW_CYAN)

        // 模拟 Apple Music 搜索与 CDN 下载响应
        val mockTransport = object : AppleHttpTransport {
            override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
                return when {
                    url.contains("itunes.apple.com/search") && (url.contains("%E5%8F%B6%E6%83%A0%E7%BE%8E") || url.contains("Yehuimei")) -> {
                        val json = """
                            {"resultCount":1,"results":[{"wrapperType":"collection","collectionId":1001,
                            "artistName":"周杰伦","collectionName":"叶惠美","releaseDate":"2003-07-31T00:00:00Z",
                            "artworkUrl100":"https://is1-ssl.mzstatic.com/image/thumb/Music/yehuimei/100x100bb.jpg"}]}
                        """.trimIndent()
                        AppleHttpTransport.Response(200, json.toByteArray(StandardCharsets.UTF_8))
                    }
                    url.contains("itunes.apple.com/search") && url.contains("%E5%8D%81%E4%B8%80%E6%9C%88") -> {
                        val json = """
                            {"resultCount":1,"results":[{"wrapperType":"collection","collectionId":1002,
                            "artistName":"周杰伦","collectionName":"十一月的萧邦","releaseDate":"2005-11-01T00:00:00Z",
                            "artworkUrl100":"https://is1-ssl.mzstatic.com/image/thumb/Music/chopins/100x100bb.jpg"}]}
                        """.trimIndent()
                        AppleHttpTransport.Response(200, json.toByteArray(StandardCharsets.UTF_8))
                    }
                    url.contains("itunes.apple.com/search") && url.contains("PreviewCandidate") -> {
                        val json = """
                            {"resultCount":1,"results":[{"wrapperType":"collection","collectionId":9999,
                            "artistName":"周杰伦","collectionName":"叶惠美 (Preview Test)","releaseDate":"2003-07-31T00:00:00Z",
                            "artworkUrl100":"https://is1-ssl.mzstatic.com/image/thumb/Music/previewonly/100x100bb.jpg"}]}
                        """.trimIndent()
                        AppleHttpTransport.Response(200, json.toByteArray(StandardCharsets.UTF_8))
                    }
                    url.contains("itunes.apple.com/search") -> {
                        AppleHttpTransport.Response(200, """{"resultCount":0,"results":[]}""".toByteArray())
                    }
                    url.contains("mzstatic.com") && url.contains("yehuimei") -> AppleHttpTransport.Response(200, albumGoldPng)
                    url.contains("mzstatic.com") && url.contains("chopins") -> AppleHttpTransport.Response(200, trackPurplePng)
                    url.contains("mzstatic.com") && url.contains("previewonly") -> AppleHttpTransport.Response(200, previewCyanPng)
                    else -> AppleHttpTransport.Response(404, ByteArray(0))
                }
            }
        }

        val searchProvider = AppleMusicSearchProvider(mockTransport, searchCache, logger, minRequestIntervalMs = 0L)
        val downloader = ArtworkDownloader(fileStore.temporaryDir, mockTransport, logger)
        val displayAdapter = SpwCoverDisplayAdapter("1.19.3", dataDir.resolve("cache"), logger, repo)
        displayAdapter.install()

        // 模拟另一个插件（例如 SPW-Animated-Album-Art 的 after hook 和 SPW-Lyrics 的歌词回调）同时运行！
        val companionAfterHookTriggered = AtomicBoolean(false)
        val tagParserMethod = TagParser::class.java.getDeclaredMethod(
            "decodeEmbeddedArtwork",
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        val companionHandle = host.simulatedHookRegistrar.hookMethod(
            tagParserMethod.declaringClass.name,
            tagParserMethod.name,
            tagParserMethod.parameterTypes.map { it.name },
            object : MethodHook(priority = 50) {
                override fun after(call: MethodHookParam) {
                    if (call.result is ImageBitmap) {
                        companionAfterHookTriggered.set(true)
                    }
                }
            },
        )

        val applyService = CoverApplyService(downloader, fileStore, repo, logger) { displayAdapter.invalidateCoverCache() }
        val manualService = ManualSearchService(searchProvider, downloader, fileStore) { MatchingEngine() }
        val settings = PluginSettings(autoApplyHighConfidence = true, preferredQuality = ArtworkQuality.HD_1200)
        val autoService = AutoMatchService(searchProvider, applyService, repo, { settings }, logger)
        val batchService = BatchMatchService(applyService, autoService, repo, { settings }, logger) { displayAdapter.invalidateCoverCache() }
        val libraryAdapter = SpwLibraryAdapter(logger)

        try {
            // 阶段 A：匹配前校验全部原始文件哈希
            assertAllAudioHashesUnchanged("匹配前基线")

            // 扫描本地曲库并执行全曲库自动匹配
            val libraryTracks = libraryAdapter.loadAllLibraryTracks().getOrThrow()
            assertEquals(4, libraryTracks.size)

            autoService.start(libraryTracks, skipExistingCovers = true)
            var waited = 0
            while (autoService.state.value.phase != AutoMatchService.TaskPhase.COMPLETED && waited < 100) {
                delay(40L)
                waited++
            }
            assertEquals(AutoMatchService.TaskPhase.COMPLETED, autoService.state.value.phase)
            // id-1 与 id-2 属于同一张《叶惠美》专辑，必须共享同一张专辑级黄金封面！
            assertEquals(3, autoService.state.value.matchedCount)
            assertEquals(1, autoService.state.value.unmatchedCount)
            assertAllAudioHashesUnchanged("全库自动匹配完成后")

            // 验证两首《叶惠美》歌曲均显示专辑默认黄金色封面，且协同插件的 after Hook 也能正常收到位图
            val coverTrack1 = host.loadMainPlayerCover(audioFiles.getValue("mp3").toString())!!
            val coverTrack2 = host.loadMainPlayerCover(audioFiles.getValue("flac").toString())!!
            assertEquals(APPLE_ALBUM_GOLD, centerRgb(coverTrack1))
            assertEquals(APPLE_ALBUM_GOLD, centerRgb(coverTrack2))
            assertTrue("多插件共存时下游插件的 after Hook 必须正常触发", companionAfterHookTriggered.get())

            // 验证未匹配歌曲 Track 4 自动回退宿主原始灰色封面
            val coverTrack4 = host.loadMainPlayerCover(audioFiles.getValue("wav").toString())!!
            assertEquals(HOST_EMBEDDED_GRAY, centerRgb(coverTrack4))

            // 阶段 B：验证大图预览绝不修改当前生效封面映射！
            val previewCandidates = manualService.searchCandidates(libraryTracks[0], "PreviewCandidate", settings.preferredStorefront)
            assertEquals(1, previewCandidates.size)
            val previewLoaded = manualService.loadCandidatePreview(previewCandidates.first().candidate)
            assertTrue(Files.isRegularFile(previewLoaded.temporaryImagePath))
            // 预览期间播放界面依然必须是黄金色封面，绝不是预览的青色！
            assertEquals(
                "预览阶段绝对不能修改已生效封面映射",
                APPLE_ALBUM_GOLD,
                centerRgb(host.loadMainPlayerCover(audioFiles.getValue("mp3").toString())!!),
            )

            // 阶段 C：验证两级封面映射优先级（单曲独立封面 > 专辑默认封面 > SPW 原始封面）
            // 为《晴天》(Track 2) 单独应用一张青色单曲独立覆盖封面
            applyService.applyCandidate(
                targetTracks = listOf(libraryTracks[1]),
                candidate = previewCandidates.first().candidate,
                scope = CoverScope.TRACK_OVERRIDE,
                matchScore = 100.0,
                isManual = true,
                quality = ArtworkQuality.HD_1200,
            )
            assertAllAudioHashesUnchanged("单曲独立封面覆盖应用后")

            // 此时同专辑 Track 1 仍是专辑黄金封面，而 Track 2 优先显示单曲青色覆盖封面！
            assertEquals(APPLE_ALBUM_GOLD, centerRgb(host.loadMainPlayerCover(audioFiles.getValue("mp3").toString())!!))
            assertEquals(PREVIEW_CYAN, centerRgb(host.loadMainPlayerCover(audioFiles.getValue("flac").toString())!!))

            // 移除 Track 2 的单曲覆盖 -> 立即无缝恢复到《叶惠美》专辑黄金封面！
            applyService.restoreTrackToAlbumDefault(libraryTracks[1].identity.fingerprintKey)
            assertEquals(
                "删除单曲覆盖后必须自动回退至所属专辑默认封面",
                APPLE_ALBUM_GOLD,
                centerRgb(host.loadMainPlayerCover(audioFiles.getValue("flac").toString())!!),
            )

            // 阶段 D：快速连续切歌 20 次防串歌校验
            var latestEpoch = 0L
            repeat(20) { i ->
                val item = host.tracks.values.elementAt(i % host.tracks.size)
                host.currentMediaItemValue = item
                latestEpoch = displayAdapter.onTrackChanged(item)
            }
            val finalItem = host.currentMediaItemValue!!
            assertFalse(displayAdapter.isStillCurrentTrack(latestEpoch - 1, finalItem.id, finalItem.path))
            assertTrue(displayAdapter.isStillCurrentTrack(latestEpoch, finalItem.id, finalItem.path))

            // 验证歌词扩展点回调固定返回 null，不拦截 SPW-Lyrics
            val ext = SpwPlaybackExtension()
            assertNull("onBeforeLoadLyrics 必须固定返回 null 保证多插件歌词链零干扰", ext.onBeforeLoadLyrics(finalItem))

            // 阶段 E：批量删除独立封面 & 缓存清理后再次校验 SHA-256
            val allMappings = repo.snapshot.value.albumMappings + repo.snapshot.value.trackMappings
            val impact = batchService.previewDeleteImpact(allMappings, libraryTracks)
            assertTrue(impact.affectedTrackCount >= 3)
            batchService.batchDeleteMappings(allMappings)
            repo.cleanUnreferencedFilesOnDisk()

            // 删除全部映射后所有歌曲均恢复宿主原始灰色封面
            assertEquals(HOST_EMBEDDED_GRAY, centerRgb(host.loadMainPlayerCover(audioFiles.getValue("mp3").toString())!!))
            assertEquals(HOST_EMBEDDED_GRAY, centerRgb(host.loadMainPlayerCover(audioFiles.getValue("m4a").toString())!!))

            assertAllAudioHashesUnchanged("批量删除与缓存清理后")
        } finally {
            companionHandle.unhook()
            autoService.close()
            displayAdapter.close()
            db.close()
        }

        // 阶段 F：验证完整 PluginRuntime 启停与权限降级安全
        val ctx = PluginContext(
            pluginId = "com.applemusic.covermatcher",
            pluginVersion = "1.0.0",
            pluginPath = tempRoot.toString(),
            spwVersion = "1.19.0",
            spwChannel = Channel.Steam,
        )
        host.grantedPermissions.remove(PluginPermission.CLASS_TRANSFORM)
        val degradedSession = PluginRuntime.start(ctx, overrideDataRoot = dataDir.resolve("degraded"))
        assertFalse("未授予 CLASS_TRANSFORM 时应安全降级不安装 Hook 且不崩溃", degradedSession.displayAdapter.isInstalled())
        PluginRuntime.stop()
        assertAllAudioHashesUnchanged("插件完整生命周期启停后")
    }

    private fun assertAllAudioHashesUnchanged(stageName: String) {
        for ((ext, file) in audioFiles) {
            val currentHash = sha256Hex(file)
            assertEquals(
                "[$stageName] $ext 原始音频文件字节内容必须 100% 保持不变 (文件: $file)",
                initialAudioSha256.getValue(ext),
                currentHash,
            )
        }
    }

    private fun solidBitmap(argb: Int, width: Int, height: Int): ImageBitmap {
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

    private fun makePngBytes(argb: Int): ByteArray {
        val img = BufferedImage(96, 96, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.color = Color(argb, true)
            g.fillRect(0, 0, 96, 96)
        } finally {
            g.dispose()
        }
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        img.flush()
        return out.toByteArray()
    }

    private fun centerRgb(bmp: ImageBitmap): Int {
        val awt = bmp.toAwtImage()
        return awt.getRGB(awt.width / 2, awt.height / 2)
    }

    private fun sha256Hex(path: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)))
}

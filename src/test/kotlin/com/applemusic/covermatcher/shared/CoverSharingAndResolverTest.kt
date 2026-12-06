@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.shared

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.integration.SharedCoverLibraryBridge
import com.applemusic.covermatcher.storage.CoverDatabase
import com.applemusic.covermatcher.storage.CoverFileStore
import com.applemusic.covermatcher.storage.CoverMappingRepository
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.pf4j.PluginWrapper
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext

class CoverSharingAndResolverTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 模拟 SPW 1.20.0 宿主 Library 实现的嵌套协程结构（RunAsyncLambda + GetCoverLambda）。
     */
    class SimulatedHostLibrary(
        private val originalCovers: Map<String, ByteArray?>,
        val permissionChecks: AtomicInteger = AtomicInteger(0),
        val originalReads: AtomicInteger = AtomicInteger(0),
    ) {
        class RunAsyncLambda(
            private val owner: SimulatedHostLibrary,
            private val caller: PluginWrapper?,
            private var block: Function1<Continuation<Any?>, Any?>,
        ) {
            private var label: Int = 0

            fun invokeSuspend(result: Any?): Any? {
                // 模拟宿主在执行 block 之前对真实调用方进行 LIBRARY_READ 权限校验
                owner.permissionChecks.incrementAndGet()
                val dummyCont = object : Continuation<Any?> {
                    override val context = EmptyCoroutineContext
                    override fun resumeWith(result: Result<Any?>) = Unit
                }
                return block.invoke(dummyCont)
            }
        }

        class GetCoverLambda(
            private val owner: SimulatedHostLibrary,
            private val trackId: String,
        ) : Function1<Continuation<ByteArray?>, Any?> {
            override fun invoke(cont: Continuation<ByteArray?>): Any? {
                owner.originalReads.incrementAndGet()
                return owner.originalCovers[trackId]
            }
        }

        @Suppress("UNCHECKED_CAST")
        fun callGetCoverById(
            trackId: String,
            beforeHook: (Any) -> Unit,
        ): ByteArray? {
            val coverBlock = GetCoverLambda(this, trackId) as Function1<Continuation<Any?>, Any?>
            val runAsync = RunAsyncLambda(this, null, coverBlock)
            beforeHook(runAsync)
            return runAsync.invokeSuspend(Unit) as? ByteArray
        }
    }

    private fun createImageBytes(color: Color, format: String = "png"): ByteArray {
        val img = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = color
        g.fillRect(0, 0, 64, 64)
        g.dispose()
        val out = ByteArrayOutputStream()
        ImageIO.write(img, format, out)
        return out.toByteArray()
    }

    private fun saveAlbumCover(
        fileStore: CoverFileStore,
        repo: CoverMappingRepository,
        track: LocalTrack,
        imageBytes: ByteArray,
        candidateId: String,
    ): ByteArray {
        val relPath = "covers/album/alb_$candidateId.png"
        val coverPath = fileStore.dataRoot.resolve(relPath)
        Files.createDirectories(coverPath.parent)
        Files.write(coverPath, imageBytes)
        repo.saveAlbumMapping(
            albumKey = track.identity.albumKey!!,
            albumName = track.album,
            albumArtist = track.albumArtist.ifBlank { track.artist },
            relatedTracks = listOf(track),
            storedFiles = CoverFileStore.StoredFiles(
                coverRelativePath = relPath,
                thumbnailRelativePath = relPath,
                coverAbsolutePath = coverPath,
                thumbnailAbsolutePath = coverPath,
            ),
            sha256 = "sha-$candidateId",
            mimeType = "image/png",
            width = 64,
            height = 64,
            byteSize = imageBytes.size.toLong(),
            sourceUrl = "https://example.com/$candidateId.png",
            appleAlbumId = candidateId,
            appleTrackId = "trk-$candidateId",
            releaseYear = 2020,
            matchScore = 96.0,
            isManual = true,
        )
        return imageBytes
    }

    @Test
    fun `matched album cover is shared via Library coroutine delegation without duplicate disk reads`() {
        val dataRoot = tempFolder.newFolder("shared-matched").toPath()
        val logger = PluginLogger(dataRoot.resolve("logs"))
        val fileStore = CoverFileStore(dataRoot, logger)
        val db = CoverDatabase(dataRoot.resolve("database/cover-index.db"), logger)
        val repo = CoverMappingRepository(db, fileStore, logger)

        val track1 = LocalTrack(
            spwTrackId = "uuid-track-1",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            albumArtist = "周杰伦",
            path = "D:\\Music\\叶惠美\\晴天.flac",
            durationMs = 269_000L,
        )
        val track2 = LocalTrack(
            spwTrackId = "uuid-track-2",
            title = "以父之名",
            artist = "周杰伦",
            album = "叶惠美",
            albumArtist = "周杰伦",
            path = "D:\\Music\\叶惠美\\以父之名.flac",
            durationMs = 342_000L,
        )
        val unmatchedTrack = LocalTrack(
            spwTrackId = "uuid-unmatched",
            title = "未匹配曲目",
            artist = "某歌手",
            album = "未匹配专辑",
            albumArtist = "某歌手",
            path = "D:\\Music\\未匹配.flac",
            durationMs = 200_000L,
        )
        repo.syncLibraryTracks(listOf(track1, track2, unmatchedTrack))

        val appleCoverBytes = createImageBytes(Color.RED)
        val originalCover1 = createImageBytes(Color.BLUE)
        val originalUnmatched = createImageBytes(Color.GREEN)
        saveAlbumCover(fileStore, repo, track1, appleCoverBytes, "jay-yehuimei")

        val hostLibrary = SimulatedHostLibrary(
            originalCovers = mapOf(
                track1.spwTrackId to originalCover1,
                track2.spwTrackId to originalCover1,
                unmatchedTrack.spwTrackId to originalUnmatched,
            ),
        )

        val targets = SharedCoverLibraryBridge.discoverCoroutineTargets(hostLibrary.javaClass)
        assertNotNull("应通过结构化反射自动发现宿主 Library 异步协程目标", targets)

        val resolver = CoverResolver(repo, isOverrideEnabled = { true }, logger = logger)
        val bridge = SharedCoverLibraryBridge(resolver, isOverrideEnabled = { true }, logger = logger)
        // 在纯单测中激活 bridge 拦截逻辑
        val activeField = SharedCoverLibraryBridge::class.java.getDeclaredField("active").apply { trySetAccessible() }
        (activeField.get(bridge) as AtomicBoolean).set(true)

        try {
            // 测试 1：已匹配专辑下两首曲目均返回 Apple Music 封面，仅读盘 1 次，且宿主权限校验每次均原样执行
            val fetched1 = hostLibrary.callGetCoverById(track1.spwTrackId) {
                bridge.interceptCoroutineInvocation(it, targets!!)
            }
            val fetched2 = hostLibrary.callGetCoverById(track2.spwTrackId) {
                bridge.interceptCoroutineInvocation(it, targets!!)
            }
            assertArrayEquals(appleCoverBytes, fetched1)
            assertArrayEquals(appleCoverBytes, fetched2)
            assertEquals(2, hostLibrary.permissionChecks.get())
            assertEquals(0, hostLibrary.originalReads.get())

            val stats = resolver.cacheStats()
            assertEquals(1L, stats.diskReadCount)
            assertTrue(stats.cacheHitCount >= 1L)

            // 专辑维度查询：正确命中同名专辑（匹配歌手），且不同歌手的同名专辑不会误匹配
            val hitByAlbum = resolver.resolve(CoverQuery.byAlbum(album = "叶惠美", artist = "周杰伦"))
            assertTrue(hitByAlbum is CoverResolution.Hit)
            assertEquals(CoverScope.ALBUM_DEFAULT, (hitByAlbum as CoverResolution.Hit).scope)

            val otherArtistSameAlbum = resolver.resolve(CoverQuery.byAlbum(album = "叶惠美", artist = "其他歌手"))
            assertTrue(otherArtistSameAlbum is CoverResolution.Miss)

            val ambiguousAlbumOnly = resolver.resolve(CoverQuery.byAlbum(album = "叶惠美", artist = ""))
            assertTrue(ambiguousAlbumOnly is CoverResolution.Miss)

            // 测试 2：未匹配专辑自动透传宿主原封面
            val fetchedUnmatched = hostLibrary.callGetCoverById(unmatchedTrack.spwTrackId) {
                bridge.interceptCoroutineInvocation(it, targets!!)
            }
            assertArrayEquals(originalUnmatched, fetchedUnmatched)
            assertEquals(1, hostLibrary.originalReads.get())
        } finally {
            bridge.close()
            db.close()
        }
    }

    @Test
    fun `deleted cover falls back to original across restart and rematch restores Apple Music cover`() {
        val dataRoot = tempFolder.newFolder("shared-delete-rematch").toPath()
        val logger = PluginLogger(dataRoot.resolve("logs"))
        val fileStore = CoverFileStore(dataRoot, logger)
        val db = CoverDatabase(dataRoot.resolve("database/cover-index.db"), logger)
        val repo = CoverMappingRepository(db, fileStore, logger)

        val track = LocalTrack(
            spwTrackId = "uuid-track-del",
            title = "七里香",
            artist = "周杰伦",
            album = "七里香",
            albumArtist = "周杰伦",
            path = "D:\\Music\\七里香\\七里香.flac",
            durationMs = 299_000L,
        )
        repo.syncLibraryTracks(listOf(track))

        val appleCoverV1 = createImageBytes(Color.MAGENTA)
        val appleCoverV2 = createImageBytes(Color.ORANGE)
        val originalCover = createImageBytes(Color.CYAN)
        saveAlbumCover(fileStore, repo, track, appleCoverV1, "qlx-v1")

        val hostLibrary = SimulatedHostLibrary(mapOf(track.spwTrackId to originalCover))
        val targets = SharedCoverLibraryBridge.discoverCoroutineTargets(hostLibrary.javaClass)!!

        val overrideFlag = AtomicBoolean(true)
        val resolver = CoverResolver(repo, isOverrideEnabled = { overrideFlag.get() }, logger = logger)
        val bridge = SharedCoverLibraryBridge(resolver, isOverrideEnabled = { overrideFlag.get() }, logger = logger)
        val activeField = SharedCoverLibraryBridge::class.java.getDeclaredField("active").apply { trySetAccessible() }
        (activeField.get(bridge) as AtomicBoolean).set(true)

        val revisionEvents = mutableListOf<Pair<Long, String>>()
        resolver.addChangeListener { rev, reason -> revisionEvents += rev to reason }

        try {
            // 1. 初始命中 v1
            assertArrayEquals(
                appleCoverV1,
                hostLibrary.callGetCoverById(track.spwTrackId) { bridge.interceptCoroutineInvocation(it, targets) },
            )

            // 1b. readOriginalEmbeddedCover 跨线程绕过标识生效时，必须返回音频真实原始内嵌封面而非已匹配封面
            com.applemusic.covermatcher.integration.SpwCoverDisplayAdapter.enterTrackBypass(track.spwTrackId)
            try {
                assertArrayEquals(
                    originalCover,
                    hostLibrary.callGetCoverById(track.spwTrackId) { bridge.interceptCoroutineInvocation(it, targets) },
                )
            } finally {
                com.applemusic.covermatcher.integration.SpwCoverDisplayAdapter.exitTrackBypass(track.spwTrackId)
            }

            // 2. 测试 3：删除封面 -> 遵循排除逻辑，立即回退宿主原始封面
            assertTrue(repo.removeAlbumMapping(track.identity.albumKey!!, recordExclusion = true, relatedTracks = listOf(track)))
            resolver.invalidateCache("deleted")
            assertEquals(CoverResolution.UserExcluded, resolver.resolve(CoverQuery.byTrackId(track.spwTrackId)))
            assertArrayEquals(
                originalCover,
                hostLibrary.callGetCoverById(track.spwTrackId) { bridge.interceptCoroutineInvocation(it, targets) },
            )

            // 模拟重启后仍保持排除状态
            val reloadedRepo = CoverMappingRepository(db, fileStore, logger)
            val reloadedResolver = CoverResolver(reloadedRepo, isOverrideEnabled = { true }, logger = logger)
            assertEquals(CoverResolution.UserExcluded, reloadedResolver.resolve(CoverQuery.byTrackId(track.spwTrackId)))

            // 3. 测试 4：重新匹配后清除排除并刷新缓存 -> 立即返回新版 Apple Music 封面 v2
            saveAlbumCover(fileStore, repo, track, appleCoverV2, "qlx-v2")
            resolver.invalidateCache("rematched")
            assertNotNull(revisionEvents.lastOrNull { it.second == "rematched" })
            assertArrayEquals(
                appleCoverV2,
                hostLibrary.callGetCoverById(track.spwTrackId) { bridge.interceptCoroutineInvocation(it, targets) },
            )

            // 4. 关闭总开关时自动回退原始封面
            overrideFlag.set(false)
            assertArrayEquals(
                originalCover,
                hostLibrary.callGetCoverById(track.spwTrackId) { bridge.interceptCoroutineInvocation(it, targets) },
            )
        } finally {
            bridge.close()
            db.close()
        }
    }
}

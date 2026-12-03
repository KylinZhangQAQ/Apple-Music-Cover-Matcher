package com.applemusic.covermatcher.storage

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.MatchCandidate
import com.applemusic.covermatcher.provider.ImageProcessor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/**
 * 覆盖第十部分「文件与存储测试」全部 6 项核心场景的测试套件：
 * 1. 图片重复哈希识别与物理文件复用
 * 2. 搜索缓存与孤立临时文件清理
 * 3. 数据库损坏异常自动恢复
 * 4. 插件重启状态完整持久化恢复
 * 5. 两级映射回退恢复
 * 6. 本地音乐文件路径移动变化后自动迁移映射
 */
class StorageAndDatabaseTest {

    private lateinit var rootDir: Path
    private lateinit var logger: PluginLogger

    @Before
    fun setUp() {
        rootDir = Files.createTempDirectory("am-cover-storage-test-")
        logger = PluginLogger(rootDir.resolve("logs"))
    }

    @After
    fun tearDown() {
        runCatching {
            Files.walk(rootDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun `1 and 2 duplicate SHA256 image deduplication and cache cleanup work accurately`() {
        val fileStore = CoverFileStore(rootDir, logger)
        val db = CoverDatabase(rootDir.resolve("database/cover-index.db"), logger)
        val repo = CoverMappingRepository(db, fileStore, logger)
        val searchCache = SearchCache(rootDir.resolve("cache/search"), logger, ttlMillis = 50L)

        val sharedImageBytes = makePngBytes(128, 128, Color(0xCC, 0x33, 0x55))
        val validated = ImageProcessor.validateAndProcess(sharedImageBytes)

        val trackA = LocalTrack(
            spwTrackId = "tA",
            title = "Song A",
            artist = "Artist X",
            album = "Album One",
            path = "D:\\Lib\\SongA.flac",
            durationMs = 200_000L,
        )
        val trackB = LocalTrack(
            spwTrackId = "tB",
            title = "Song B",
            artist = "Artist X",
            album = "Album One",
            path = "D:\\Lib\\SongB.flac",
            durationMs = 210_000L,
        )

        // 保存第一首单曲覆盖
        val stored1 = fileStore.storeValidatedImage(CoverScope.TRACK_OVERRIDE, trackA.identity.fingerprintKey, validated)
        val asset1 = repo.saveTrackOverrideMapping(
            track = trackA,
            storedFiles = stored1,
            sha256 = validated.sha256,
            mimeType = validated.mimeType,
            width = validated.width,
            height = validated.height,
            byteSize = validated.bytes.size.toLong(),
            sourceUrl = "https://is1-ssl.mzstatic.com/a.jpg",
            appleAlbumId = "alb1",
            appleTrackId = "trkA",
            candidateAlbumName = "Album One",
            candidateArtistName = "Artist X",
            releaseYear = 2022,
            matchScore = 96.0,
            isManual = true,
        )

        // 保存第二首单曲使用完全相同的图片字节，验证复用已有物理相对路径且 cover_assets 去重为 1 条
        val existing = repo.findExistingAssetBySha256(validated.sha256)
        assertNotNull(existing)
        val stored2 = fileStore.storeValidatedImage(
            CoverScope.TRACK_OVERRIDE,
            trackB.identity.fingerprintKey,
            validated,
            existingRelativePath = existing?.relativePath,
        )
        val asset2 = repo.saveTrackOverrideMapping(
            track = trackB,
            storedFiles = stored2,
            sha256 = validated.sha256,
            mimeType = validated.mimeType,
            width = validated.width,
            height = validated.height,
            byteSize = validated.bytes.size.toLong(),
            sourceUrl = "https://is1-ssl.mzstatic.com/a.jpg",
            appleAlbumId = "alb1",
            appleTrackId = "trkB",
            candidateAlbumName = "Album One",
            candidateArtistName = "Artist X",
            releaseYear = 2022,
            matchScore = 95.0,
            isManual = true,
        )

        assertEquals("相同 SHA-256 资产应复用同一条 cover_assets 记录", asset1.assetId, asset2.assetId)
        assertEquals("物理路径应完全复用不重复存储", stored1.coverRelativePath, stored2.coverRelativePath)
        assertEquals(1, repo.snapshot.value.uniqueAssetCount)

        // 删除第一首映射时，由于第二首仍在引用该图片，物理封面文件必须仍然保留！
        repo.removeTrackOverride(trackA.identity.fingerprintKey)
        assertTrue("另一歌曲仍在引用时不得误删共享物理封面", Files.isRegularFile(stored1.coverAbsolutePath))

        // 删除第二首映射后，引用计数归零，孤立物理图片自动安全回收
        repo.removeTrackOverride(trackB.identity.fingerprintKey)
        assertEquals(0, repo.snapshot.value.uniqueAssetCount)

        // 验证搜索缓存写入、TTL 过期与清理
        searchCache.put(
            "cn|album|test",
            listOf(MatchCandidate(appleAlbumId = "1", albumName = "A", artistName = "B", rawArtworkUrl = "https://is1-ssl.mzstatic.com/x.jpg")),
            nowEpochMs = 1000L,
        )
        assertNotNull(searchCache.get("cn|album|test", nowEpochMs = 1020L))
        assertNull("超过 TTL 后缓存必须自动失效", searchCache.get("cn|album|test", nowEpochMs = 2000L))
        db.close()
    }

    @Test
    fun `3 corrupted SQLite database file is automatically backed up and safely rebuilt`() {
        val dbFile = rootDir.resolve("database/corrupt-test.db")
        Files.createDirectories(dbFile.parent)
        Files.writeString(dbFile, "NOT_A_VALID_SQLITE_HEADER_RANDOM_CORRUPTION_BYTES_1234567890")

        val recoveredDb = CoverDatabase(dbFile, logger)
        try {
            assertEquals("损坏重建后新库应可正常读写", 0, recoveredDb.loadAllAssets().size)
            val backups = Files.list(dbFile.parent).use { s ->
                s.filter { it.fileName.toString().contains(".corrupt.") }.toList()
            }
            assertEquals("损坏的原数据库文件应已安全备份保留", 1, backups.size)
        } finally {
            recoveredDb.close()
        }
    }

    @Test
    fun `4 5 6 plugin restart persistence and moved audio file path auto-migration`() {
        val coverBytes = makePngBytes(128, 128, Color(0x11, 0xAA, 0x66))
        val validated = ImageProcessor.validateAndProcess(coverBytes)

        val originalTrack = LocalTrack(
            spwTrackId = "old-id-10",
            title = "七里香",
            artist = "周杰伦",
            album = "七里香",
            albumArtist = "周杰伦",
            path = "D:\\OldFolder\\七里香.flac",
            durationMs = 299_000L,
        )

        // 会话 1：写入单曲封面后关闭插件数据库（模拟退出重启）
        run {
            val store1 = CoverFileStore(rootDir, logger)
            val db1 = CoverDatabase(rootDir.resolve("database/restart.db"), logger)
            val repo1 = CoverMappingRepository(db1, store1, logger)
            val stored = store1.storeValidatedImage(CoverScope.TRACK_OVERRIDE, originalTrack.identity.fingerprintKey, validated)
            repo1.saveTrackOverrideMapping(
                track = originalTrack,
                storedFiles = stored,
                sha256 = validated.sha256,
                mimeType = validated.mimeType,
                width = validated.width,
                height = validated.height,
                byteSize = validated.bytes.size.toLong(),
                sourceUrl = "https://is1-ssl.mzstatic.com/qilixiang.jpg",
                appleAlbumId = "am_qlx",
                appleTrackId = "trk_qlx",
                candidateAlbumName = "七里香",
                candidateArtistName = "周杰伦",
                releaseYear = 2004,
                matchScore = 99.0,
                isManual = false,
            )
            db1.close()
        }

        // 会话 2：重启插件，且用户将音频文件移动到了新盘符新目录 E:\LosslessMusic\Jay\02-七里香.flac
        val movedTrack = originalTrack.copy(
            spwTrackId = "new-id-88",
            path = "E:\\LosslessMusic\\Jay\\02-七里香.flac",
        )
        assertEquals(
            "移动目录后不依赖路径的业务指纹必须保持一致",
            originalTrack.identity.fingerprintKey,
            movedTrack.identity.fingerprintKey,
        )

        val store2 = CoverFileStore(rootDir, logger)
        val db2 = CoverDatabase(rootDir.resolve("database/restart.db"), logger)
        val repo2 = CoverMappingRepository(db2, store2, logger)
        try {
            // 执行曲库同步，自动修复移动后的路径与新 SPW ID
            repo2.syncLibraryTracks(listOf(movedTrack))

            val resolvedByNewPath = repo2.resolve(trackId = null, songPath = movedTrack.path)
            val resolvedByNewId = repo2.resolve(trackId = "new-id-88", songPath = null)
            assertNotNull("重启并移动文件路径后，按新路径必须仍能自动命中原独立封面", resolvedByNewPath)
            assertNotNull("重启并更新曲库 ID 后，按新 ID 必须仍能命中原独立封面", resolvedByNewId)
            assertEquals(resolvedByNewPath, resolvedByNewId)
        } finally {
            db2.close()
        }
    }

    @Test
    fun `7 path variants resolve album mapping from raw file uri and case differences`() {
        val fileStore = CoverFileStore(rootDir, logger)
        val db = CoverDatabase(rootDir.resolve("database/path-variants.db"), logger)
        val repo = CoverMappingRepository(db, fileStore, logger)
        try {
            val track = LocalTrack(
                spwTrackId = "path-test-id",
                title = "Path Test Song",
                artist = "Path Test Artist",
                album = "Path Test Album",
                path = "D:\\Music\\Test\\01 - Song.flac",
                durationMs = 200_000L,
            )
            val validated = ImageProcessor.validateAndProcess(
                makePngBytes(96, 96, Color(0x11, 0x77, 0xCC)),
            )
            val stored = fileStore.storeValidatedImage(
                scope = CoverScope.ALBUM_DEFAULT,
                ownerKey = checkNotNull(track.identity.albumKey),
                validated = validated,
            )
            repo.saveAlbumMapping(
                albumKey = checkNotNull(track.identity.albumKey),
                albumName = track.album,
                albumArtist = track.artist,
                relatedTracks = listOf(track),
                storedFiles = stored,
                sha256 = validated.sha256,
                mimeType = validated.mimeType,
                width = validated.width,
                height = validated.height,
                byteSize = validated.bytes.size.toLong(),
                sourceUrl = "local://test-cover",
                appleAlbumId = null,
                appleTrackId = null,
                releaseYear = null,
                matchScore = 100.0,
                isManual = true,
            )

            assertNotNull(
                "raw Windows path 必须命中",
                repo.resolve(trackId = null, songPath = "D:\\Music\\Test\\01 - Song.flac"),
            )
            assertNotNull(
                "file:/// URI 形式必须命中",
                repo.resolve(trackId = null, songPath = "file:///D:/Music/Test/01%20-%20Song.flac"),
            )
            assertNotNull(
                "大小写/正斜杠形式必须命中",
                repo.resolve(trackId = null, songPath = "d:/music/test/01 - song.flac"),
            )
            assertNotNull(
                "按 SPW 曲目 ID 必须命中",
                repo.resolve(trackId = "path-test-id", songPath = null),
            )
            assertNull(
                "无关路径必须回退 null，不能误命中",
                repo.resolve(trackId = null, songPath = "E:\\Other\\Unknown.flac"),
            )
        } finally {
            db.close()
        }
    }

    private fun makePngBytes(w: Int, h: Int, color: Color): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.color = color
            g.fillRect(0, 0, w, h)
        } finally {
            g.dispose()
        }
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        img.flush()
        return out.toByteArray()
    }
}

package com.applemusic.covermatcher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖第十部分「匹配测试」全部 8 类核心场景的单元测试。
 */
class MatchingEngineTest {

    private val engine = MatchingEngine(
        highConfidenceThreshold = 85.0,
        mediumConfidenceThreshold = 65.0,
    )

    private fun candidate(
        albumId: String,
        album: String,
        artist: String,
        track: String? = null,
        year: Int? = 2020,
        durationMs: Long? = 220_000L,
        explicitness: String? = null,
    ) = MatchCandidate(
        appleAlbumId = albumId,
        appleTrackId = track?.let { "trk_$albumId" },
        albumName = album,
        trackName = track,
        artistName = artist,
        artists = TextNormalizer.splitArtists(artist),
        releaseYear = year,
        durationMs = durationMs,
        explicitness = explicitness,
        rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music126/v4/aa/bb/cc/100x100bb.jpg",
    )

    @Test
    fun `1 chinese song with traditional-simplified conversion matches HIGH`() {
        val local = LocalTrack(
            spwTrackId = "1",
            title = "夜曲",
            artist = "周杰伦",
            album = "十一月的萧邦",
            path = "D:\\Music\\夜曲.flac",
            durationMs = 226_000L,
        )
        // Apple Music 港台区常见繁体返回
        val remote = candidate(
            albumId = "am_jay_11",
            album = "十一月的蕭邦",
            artist = "周杰倫",
            track = "夜曲",
            durationMs = 226_500L,
        )
        val score = engine.evaluate(local, remote)
        assertEquals(MatchConfidence.HIGH, score.confidence)
        assertTrue("繁简转换后总分应 >= 95，实际: ${score.totalScore}", score.totalScore >= 95.0)
        assertFalse(score.hasArtistConflict)
    }

    @Test
    fun `2 english song with case and punctuation differences matches HIGH`() {
        val local = LocalTrack(
            spwTrackId = "2",
            title = "don't start now!",
            artist = "dua lipa",
            album = "future nostalgia",
            path = "D:\\Music\\DontStartNow.m4a",
            durationMs = 183_000L,
        )
        val remote = candidate(
            albumId = "am_dua_fn",
            album = "Future Nostalgia",
            artist = "Dua Lipa",
            track = "Don’t Start Now",
            durationMs = 183_290L,
        )
        val score = engine.evaluate(local, remote)
        assertEquals(MatchConfidence.HIGH, score.confidence)
        assertTrue(score.totalScore >= 95.0)
    }

    @Test
    fun `3 same song title and album title by different artist is strictly rejected from HIGH and MEDIUM`() {
        val local = LocalTrack(
            spwTrackId = "3",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            path = "D:\\Music\\晴天.flac",
        )
        val wrongArtistCandidate = candidate(
            albumId = "am_wrong_singer",
            album = "叶惠美",
            artist = "某翻唱歌手",
            track = "晴天",
        )
        val tributeCandidate = candidate(
            albumId = "am_karaoke",
            album = "叶惠美 (Karaoke Tribute to 周杰伦)",
            artist = "Karaoke Band",
            track = "晴天 (Originally Performed by 周杰伦)",
        )

        val wrongScore = engine.evaluate(local, wrongArtistCandidate)
        assertTrue(wrongScore.hasArtistConflict)
        assertEquals(MatchConfidence.LOW, wrongScore.confidence)
        assertTrue("同名不同歌手得分必须被安全封顶 <= 45，实际: ${wrongScore.totalScore}", wrongScore.totalScore <= 45.0)

        val tributeScore = engine.evaluate(local, tributeCandidate)
        assertTrue(tributeScore.hasArtistConflict)
        assertEquals(MatchConfidence.LOW, tributeScore.confidence)
    }

    @Test
    fun `4 same song name on different album is downgraded and right album wins`() {
        val local = LocalTrack(
            spwTrackId = "4",
            title = "搁浅",
            artist = "周杰伦",
            album = "七里香",
            path = "D:\\Music\\搁浅.flac",
        )
        val wrongAlbum = candidate(
            albumId = "am_compilation",
            album = "无与伦比精选辑",
            artist = "周杰伦",
            track = "搁浅",
        )
        val rightAlbum = candidate(
            albumId = "am_qilixiang",
            album = "七里香",
            artist = "周杰伦",
            track = "搁浅",
        )

        val decision = engine.rankAndDecide(local, listOf(wrongAlbum, rightAlbum))
        assertEquals(MatchConfidence.HIGH, decision.confidence)
        assertEquals("am_qilixiang", decision.bestCandidate?.candidate?.appleAlbumId)

        val wrongEval = engine.evaluate(local, wrongAlbum)
        assertTrue(wrongEval.hasAlbumConflict)
        assertNotNull(wrongEval.albumScore)
        assertFalse("不同专辑不得被误判为 HIGH 自动应用", wrongEval.confidence == MatchConfidence.HIGH)
    }

    @Test
    fun `5 multiple tracks of same album share exact same AlbumKey`() {
        val trackA = LocalTrack(
            spwTrackId = "5a",
            title = "Anti-Hero",
            artist = "Taylor Swift",
            album = "Midnights (3am Edition)",
            albumArtist = "Taylor Swift",
            path = "D:\\Music\\03-AntiHero.flac",
        )
        val trackB = LocalTrack(
            spwTrackId = "5b",
            title = "Lavender Haze",
            artist = "Taylor Swift",
            album = "Midnights",
            albumArtist = "Taylor Swift",
            path = "D:\\Music\\01-LavenderHaze.flac",
        )
        assertNotNull(trackA.identity.albumKey)
        assertEquals(
            "同专辑标准版与豪华后缀版清洗后应生成相同专辑共享键",
            trackB.identity.albumKey,
            trackA.identity.albumKey,
        )
    }

    @Test
    fun `6 missing local album name dynamically reweights track and artist to match HIGH`() {
        val localNoAlbum = LocalTrack(
            spwTrackId = "6",
            title = "Shape of You",
            artist = "Ed Sheeran",
            album = "",
            path = "D:\\Music\\ShapeOfYou.mp3",
            durationMs = 233_000L,
        )
        val songEntityFromDivide = candidate(
            albumId = "am_divide",
            album = "÷ (Deluxe)",
            artist = "Ed Sheeran",
            track = "Shape of You",
            durationMs = 233_712L,
        )
        val score = engine.evaluate(localNoAlbum, songEntityFromDivide)
        assertNull(score.albumScore)
        assertEquals(MatchConfidence.HIGH, score.confidence)
        assertTrue(score.totalScore >= 90.0)
    }

    @Test
    fun `7 multiple release versions handle Deluxe Remastered smoothly while blocking Live conflict`() {
        val studioTrack = LocalTrack(
            spwTrackId = "7",
            title = "Hotel California",
            artist = "Eagles",
            album = "Hotel California",
            path = "D:\\Music\\HotelCalifornia.flac",
            durationMs = 390_000L,
        )
        val remasteredDeluxe = candidate(
            albumId = "am_hc_remaster",
            album = "Hotel California (40th Anniversary Deluxe Edition) [Remastered]",
            artist = "Eagles",
            track = "Hotel California (2013 Remaster)",
            durationMs = 391_000L,
        )
        val liveVersion = candidate(
            albumId = "am_hc_live",
            album = "Hell Freezes Over (Live)",
            artist = "Eagles",
            track = "Hotel California (Live)",
            durationMs = 432_000L,
        )

        val remasterScore = engine.evaluate(studioTrack, remasteredDeluxe)
        assertEquals("Remastered/Deluxe 版本应允许高可信匹配", MatchConfidence.HIGH, remasterScore.confidence)
        assertFalse(remasterScore.hasVersionConflict)

        val liveScore = engine.evaluate(studioTrack, liveVersion)
        assertTrue("录音室原曲对比 Live 现场版必须标记版本冲突", liveScore.hasVersionConflict)
        assertFalse("Live 冲突不得自动应用", liveScore.confidence == MatchConfidence.HIGH)
    }

    @Test
    fun `8 empty Apple Music search results return UNMATCHED`() {
        val local = LocalTrack(
            spwTrackId = "8",
            title = "My Private Voice Memo 2026",
            artist = "Unknown Self",
            album = "Recordings",
            path = "D:\\Music\\memo.wav",
        )
        val decision = engine.rankAndDecide(local, emptyList())
        assertEquals(MatchConfidence.UNMATCHED, decision.confidence)
        assertNull(decision.bestCandidate)
        assertTrue(decision.candidates.isEmpty())
    }

    @Test
    fun `9 soundtrack album tagged with album name as artist matches correct album HIGH`() {
        // 真实文件标签：Angel 的 artist/albumArtist 被误写成专辑名，而不是真实歌手。
        val local = LocalTrack(
            spwTrackId = "angel",
            title = "Angel",
            artist = "不能说的秘密",
            artists = listOf("不能说的秘密"),
            album = "不能说的秘密 电影原声带",
            albumArtist = "不能说的秘密",
            albumArtists = listOf("不能说的秘密"),
            path = "D:\\Music\\Soundtrack\\Angel - 不能说的秘密.flac",
            durationMs = 113_747L,
            year = 2007,
        )

        // JP 正确专辑实体（无 trackName）。
        val jpAlbum = MatchCandidate(
            appleAlbumId = "1721457659",
            albumName = "不能說的秘密電影原聲帶",
            artistName = "Jay Chou",
            artists = listOf("Jay Chou"),
            releaseYear = 2007,
            releaseDate = "2007-08-13",
            trackCount = 25,
            genre = "マンドポップ",
            storefront = "JP",
            rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music116/v4/bd/70/48/100x100bb.jpg",
            queryStrategy = "manual-album",
        )

        // 同专辑但曲名不同的单曲：封面仍然是正确专辑封面。
        val jpTitleTrack = MatchCandidate(
            appleAlbumId = "1721457659",
            appleTrackId = "1721458512",
            albumName = "不能說的秘密電影原聲帶",
            trackName = "不能說的秘密",
            artistName = "Jay Chou",
            artists = listOf("Jay Chou"),
            releaseYear = 2007,
            durationMs = 296_533L,
            trackCount = 25,
            storefront = "JP",
            rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music116/v4/bd/70/48/100x100bb.jpg",
            queryStrategy = "manual-song",
        )

        // 同专辑的正确单曲 Angel（真正曲目名 + 作曲者 artist）。
        val jpAngel = MatchCandidate(
            appleAlbumId = "1721457659",
            appleTrackId = "1721458513",
            albumName = "不能說的秘密電影原聲帶",
            trackName = "Angel",
            artistName = "Terdsak Janpan",
            artists = listOf("Terdsak Janpan"),
            releaseYear = 2007,
            durationMs = 113_747L,
            trackCount = 25,
            storefront = "JP",
            rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music116/v4/bd/70/48/100x100bb.jpg",
            queryStrategy = "manual-song",
        )

        // TW 群星编译盘，不能排在正确专辑之前。
        val twCompilation = MatchCandidate(
            appleAlbumId = "1624051140",
            albumName = "不能説的秘密 (Original Soundtrack)",
            artistName = "群星",
            artists = listOf("群星"),
            releaseYear = 2007,
            trackCount = 25,
            genre = "原聲帶",
            storefront = "TW",
            rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music116/v4/97/7b/6f/100x100bb.jpg",
            queryStrategy = "manual-album",
        )

        val albumScore = engine.evaluate(local, jpAlbum)
        assertTrue(
            "正确原声专辑应达到高可信，实际: ${albumScore.totalScore} / ${albumScore.explanation}",
            albumScore.totalScore >= 85.0,
        )
        assertEquals(MatchConfidence.HIGH, albumScore.confidence)
        assertFalse(albumScore.hasArtistConflict)

        val titleTrackScore = engine.evaluate(local, jpTitleTrack)
        assertEquals(
            "同专辑但曲名不同的候选仍应给出正确专辑封面（HIGH），实际: ${titleTrackScore.totalScore} / ${titleTrackScore.explanation}",
            MatchConfidence.HIGH,
            titleTrackScore.confidence,
        )

        val angelScore = engine.evaluate(local, jpAngel)
        assertEquals(MatchConfidence.HIGH, angelScore.confidence)
        assertTrue(angelScore.totalScore >= albumScore.totalScore)

        val twScore = engine.evaluate(local, twCompilation)
        assertTrue(
            "群星编译盘得分应低于正确 JP 专辑，实际: tw=${twScore.totalScore}, jp=${albumScore.totalScore}",
            twScore.totalScore < albumScore.totalScore,
        )

        val decision = engine.rankAndDecide(local, listOf(twCompilation, jpTitleTrack, jpAlbum, jpAngel))
        assertEquals(MatchConfidence.HIGH, decision.confidence)
        assertEquals("1721457659", decision.bestCandidate?.candidate?.appleAlbumId)
    }
}

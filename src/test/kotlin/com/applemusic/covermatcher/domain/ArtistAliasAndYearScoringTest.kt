package com.applemusic.covermatcher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 专项回归测试：歌手名称中英文/罗马化归一化、年份软惩罚机制与歌手不匹配保护边界。
 */
class ArtistAliasAndYearScoringTest {

    private val engine = MatchingEngine()

    private fun track(
        title: String,
        artist: String,
        album: String,
        albumArtist: String = artist,
        year: Int = 2011,
        durationMs: Long = 240_000L,
    ) = LocalTrack(
        spwTrackId = "trk-${title.hashCode()}-${artist.hashCode()}",
        title = title,
        artist = artist,
        album = album,
        albumArtist = albumArtist,
        path = "D:/Music/$artist/$album/$title.flac",
        year = year,
        durationMs = durationMs,
    )

    private fun candidate(
        albumId: String,
        album: String,
        artist: String,
        trackName: String? = null,
        year: Int? = 2011,
        storefront: String = "GB",
        durationMs: Long? = 240_000L,
    ) = MatchCandidate(
        appleAlbumId = albumId,
        appleTrackId = trackName?.let { "am-trk-$albumId" },
        albumName = album,
        trackName = trackName,
        artistName = artist,
        artists = TextNormalizer.splitArtists(artist),
        releaseYear = year,
        durationMs = durationMs,
        storefront = storefront,
        estimatedMaxDimension = 3000,
        rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music/$albumId/{w}x{h}bb.jpg",
    )

    @Test
    fun `1 Sun Yanzi matches Yanzi Sun on screenshot case without artist conflict protection`() {
        // 复现用户实机截图场景：当冬夜渐暖 / 孙燕姿 / 是时候 vs GB 区 當冬夜漸暖 / Yanzi Sun / 是時候 (2011)
        val localSameYear = track("当冬夜渐暖", "孙燕姿", "是时候", year = 2011)
        val localRetaggedLater = track("当冬夜渐暖", "孙燕姿", "是时候", year = 2020)
        val gbCand = candidate(
            albumId = "gb-shishihou",
            album = "是時候",
            artist = "Yanzi Sun",
            trackName = "當冬夜漸暖",
            year = 2011,
            storefront = "GB",
        )

        val sameYearScore = engine.evaluate(localSameYear, gbCand)
        assertFalse("孙燕姿与 Yanzi Sun 不应触发歌手不匹配保护", sameYearScore.hasArtistConflict)
        assertEquals(MatchConfidence.HIGH, sameYearScore.confidence)
        assertTrue("歌手分应 >= 95，实际=${sameYearScore.artistScore}", sameYearScore.artistScore >= 95.0)
        assertTrue("同年份总分应 >= 95，实际=${sameYearScore.totalScore}", sameYearScore.totalScore >= 95.0)

        // 即使本地文件年份标签为后期重贴标（差 9 年），歌曲+专辑+歌手三项均匹配，应采用年份软惩罚而非压低到 16%
        val retaggedScore = engine.evaluate(localRetaggedLater, gbCand)
        assertFalse("不应触发歌手不匹配保护", retaggedScore.hasArtistConflict)
        assertEquals("三项核心匹配+年份软惩罚应保持 HIGH，实际=${retaggedScore.totalScore}", MatchConfidence.HIGH, retaggedScore.confidence)
        assertTrue("软惩罚后得分应 >= 85，实际=${retaggedScore.totalScore}", retaggedScore.totalScore >= 85.0)
    }

    @Test
    fun `2 Sun Yanzi matches Stefanie Sun and Sun Yanzi`() {
        val local = track("当冬夜渐暖", "孙燕姿", "是时候", year = 2011)
        val stefanie = candidate("us-1", "是時候", "Stefanie Sun", trackName = "當冬夜漸暖", year = 2011, storefront = "US")
        val reversed = candidate("us-2", "是時候", "Sun Yanzi", trackName = "當冬夜漸暖", year = 2011, storefront = "US")

        val s1 = engine.evaluate(local, stefanie)
        val s2 = engine.evaluate(local, reversed)

        assertEquals(MatchConfidence.HIGH, s1.confidence)
        assertFalse(s1.hasArtistConflict)
        assertTrue(s1.artistScore >= 95.0)

        assertEquals(MatchConfidence.HIGH, s2.confidence)
        assertFalse(s2.hasArtistConflict)
        assertTrue(s2.artistScore >= 95.0)
    }

    @Test
    fun `3 Chinese artists match English and romanized names including reversed Latin order`() {
        assertTrue(TextNormalizer.artistNameSimilarity("孙燕姿", "Yanzi Sun") >= 0.95)
        assertTrue(TextNormalizer.artistNameSimilarity("孙燕姿", "Stefanie Sun") >= 0.95)
        assertTrue(TextNormalizer.artistNameSimilarity("周杰伦", "Zhou Jielun") >= 0.95)
        assertTrue(TextNormalizer.artistNameSimilarity("林俊杰", "Junjie Lin") >= 0.95)
        assertTrue(TextNormalizer.artistNameSimilarity("陈奕迅", "Chen Yixun") >= 0.95)
        assertTrue(TextNormalizer.artistNameSimilarity("Yanzi Sun", "Sun Yanzi") >= 0.95)
        assertTrue(TextNormalizer.artistNameSimilarity("Ronghao Li", "Li Ronghao") >= 0.95)
        // 不同拉丁人名绝不误合并
        assertTrue(TextNormalizer.artistNameSimilarity("Yanzi Sun", "Taylor Swift") < 0.30)
    }

    @Test
    fun `4 same artist with different album is blocked from HIGH`() {
        val local = track("当冬夜渐暖", "孙燕姿", "是时候", year = 2011)
        val differentAlbum = candidate("gb-niguang", "逆光", "Yanzi Sun", trackName = "我懷念的", year = 2007)

        val score = engine.evaluate(local, differentAlbum)
        assertFalse("同歌手不同专辑绝不能误判为 HIGH，实际=${score.totalScore}", score.confidence == MatchConfidence.HIGH)
        assertTrue(score.hasAlbumConflict)
    }

    @Test
    fun `5 different artists with same song title trigger artist conflict protection`() {
        val local = track("遇见", "孙燕姿", "The Moment", year = 2003)
        val wrongArtistSameScript = candidate("am-other-1", "The Moment", "林俊杰", trackName = "遇见", year = 2003)
        val wrongArtistCrossScript = candidate("am-other-2", "The Moment", "JJ Lin", trackName = "遇见", year = 2003)

        val s1 = engine.evaluate(local, wrongArtistSameScript)
        assertTrue("同语种不同歌手必须触发歌手不匹配保护", s1.hasArtistConflict)
        assertEquals(MatchConfidence.LOW, s1.confidence)
        assertTrue(s1.totalScore <= 45.0)

        val s2 = engine.evaluate(local, wrongArtistCrossScript)
        assertTrue("跨语种但属于已知不同歌手（孙燕姿 vs JJ Lin）必须触发歌手不匹配保护", s2.hasArtistConflict)
        assertEquals(MatchConfidence.LOW, s2.confidence)
        assertTrue(s2.totalScore <= 45.0)
    }

    @Test
    fun `6 same album across regional release years uses reasonable soft penalty`() {
        val local = track("当冬夜渐暖", "孙燕姿", "是时候", year = 2011)
        val diff1Year = candidate("y1", "是時候", "Yanzi Sun", trackName = "當冬夜漸暖", year = 2012)
        val diff3Years = candidate("y3", "是時候", "Yanzi Sun", trackName = "當冬夜漸暖", year = 2014)
        val diff6Years = candidate("y6", "是時候", "Yanzi Sun", trackName = "當冬夜漸暖", year = 2017)

        val s1 = engine.evaluate(local, diff1Year)
        val s3 = engine.evaluate(local, diff3Years)
        val s6 = engine.evaluate(local, diff6Years)

        assertEquals(MatchConfidence.HIGH, s1.confidence)
        assertTrue("1年地区发行差应 >= 96，实际=${s1.totalScore}", s1.totalScore >= 96.0)
        assertEquals(MatchConfidence.HIGH, s3.confidence)
        assertTrue("3年再版差应 >= 92，实际=${s3.totalScore}", s3.totalScore >= 92.0)
        assertEquals(MatchConfidence.HIGH, s6.confidence)
        assertTrue("歌曲+专辑+歌手均一致时 6 年再版差应柔和扣分保持 HIGH，实际=${s6.totalScore}", s6.totalScore >= 85.0)
        assertTrue("年份差越大得分应单调递减", s1.totalScore > s3.totalScore && s3.totalScore > s6.totalScore)
    }

    @Test
    fun `7 collaborating artists and Featuring formats normalize cleanly`() {
        val parts1 = TextNormalizer.splitArtists("周杰伦 (feat. 费玉清)")
        assertEquals(listOf("周杰伦", "费玉清"), parts1)

        val parts2 = TextNormalizer.splitArtists("Jay Chou Featuring A-Mei")
        assertEquals(listOf("Jay Chou", "A-Mei"), parts2)

        val local = track("千里之外", "周杰伦 / 费玉清", "依然范特西", albumArtist = "周杰伦", year = 2006)
        val remote = candidate(
            albumId = "us-still-fantasy",
            album = "依然范特西",
            artist = "Jay Chou (feat. Fei Yu-Ching)",
            trackName = "千里之外",
            year = 2006,
            storefront = "US",
        )
        val score = engine.evaluate(local, remote)
        assertFalse("合作曲目匹配主歌手不应触发歌手冲突", score.hasArtistConflict)
        assertEquals(MatchConfidence.HIGH, score.confidence)
    }

    @Test
    fun `8 exact song and album match with unlisted cross-script artist avoids false artist conflict veto`() {
        // 未收录在别名表中的中文独立歌手 vs 英文艺名，但曲名与专辑名完全一致
        val local = track("冬日海风", "林微光", "海岸线笔记", year = 2022)
        val remote = candidate(
            albumId = "gb-indie",
            album = "海岸線筆記",
            artist = "Weiguang Lin",
            trackName = "冬日海風",
            year = 2022,
            storefront = "GB",
        )

        val score = engine.evaluate(local, remote)
        assertFalse("歌曲和专辑均完全一致的未收录跨语种歌手不应触发硬性歌手不匹配保护", score.hasArtistConflict)
        assertEquals("应停留在 MEDIUM 待确认，不误杀到 16% LOW 也不盲目自动应用 HIGH", MatchConfidence.MEDIUM, score.confidence)
        assertTrue("分数应处于合理待确认区间 (70..80)，实际=${score.totalScore}", score.totalScore in 70.0..80.0)
    }

    @Test
    fun `9 true artist mismatch and tribute covers remain strictly blocked`() {
        val local = track("当冬夜渐暖", "孙燕姿", "是时候", year = 2011)
        val coverArtist = candidate("cover-1", "是时候", "翻唱乐队", trackName = "当冬夜渐暖", year = 2011)
        val karaoke = candidate(
            albumId = "karaoke-1",
            album = "是时候 (Karaoke Tribute)",
            artist = "Karaoke Studio",
            trackName = "当冬夜渐暖 (Instrumental)",
            year = 2011,
        )

        val sCover = engine.evaluate(local, coverArtist)
        assertTrue(sCover.hasArtistConflict)
        assertEquals(MatchConfidence.LOW, sCover.confidence)
        assertTrue(sCover.totalScore <= 45.0)

        val sKaraoke = engine.evaluate(local, karaoke)
        assertTrue(sKaraoke.hasArtistConflict)
        assertEquals(MatchConfidence.LOW, sKaraoke.confidence)
        assertTrue(sKaraoke.totalScore <= 38.0)
    }
}

package com.applemusic.covermatcher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 匹配算法泛化能力系统性回归测试：
 * 覆盖日文/韩文/欧美重音拉丁/乐队组合/复杂合作格式/appleArtistId 跨区聚合/缺失元数据等全场景。
 */
class MatchingGeneralizationAuditTest {

    private val engine = MatchingEngine()

    private fun track(
        title: String,
        artist: String,
        album: String,
        albumArtist: String = artist,
        year: Int = 0,
    ) = LocalTrack(
        spwTrackId = "gen-${title.hashCode()}-${artist.hashCode()}-${album.hashCode()}",
        title = title,
        artist = artist,
        album = album,
        albumArtist = albumArtist,
        path = "D:/Music/$artist/$album/$title.flac",
        year = year,
    )

    private fun candidate(
        albumId: String,
        album: String,
        artist: String,
        trackName: String? = null,
        artistId: String? = null,
        year: Int? = null,
        storefront: String = "US",
    ) = MatchCandidate(
        appleAlbumId = albumId,
        appleTrackId = trackName?.let { "trk-$albumId" },
        appleArtistId = artistId,
        albumName = album,
        trackName = trackName,
        artistName = artist,
        artists = TextNormalizer.splitArtists(artist),
        releaseYear = year,
        storefront = storefront,
        estimatedMaxDimension = 3000,
        rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music/$albumId/{w}x{h}bb.jpg",
    )

    @Test
    fun `1 Japanese artists with Kanji Kana and romanization match HIGH while preserving Kana dakuten`() {
        // 确保拉丁音标折叠绝不破坏日文浊音/半浊音（が != か, ば != は）
        assertNotEquals(TextNormalizer.normalize("が"), TextNormalizer.normalize("か"))
        assertNotEquals(TextNormalizer.normalize("ば"), TextNormalizer.normalize("は"))

        val utada = track("First Love", "宇多田ヒカル", "First Love", year = 1999)
        val utadaCand = candidate("jp-1", "First Love", "Hikaru Utada", trackName = "First Love", year = 1999, storefront = "US")
        val s1 = engine.evaluate(utada, utadaCand)
        assertEquals(MatchConfidence.HIGH, s1.confidence)
        assertFalse(s1.hasArtistConflict)

        val aimyon = track("マリーゴールド", "あいみょん", "瞬間的シックスセンス", year = 2019)
        val aimyonCand = candidate("jp-2", "瞬間的シックスセンス", "Aimyon", trackName = "マリーゴールド", year = 2019, storefront = "GB")
        val s2 = engine.evaluate(aimyon, aimyonCand)
        assertEquals(MatchConfidence.HIGH, s2.confidence)
        assertFalse(s2.hasArtistConflict)

        val yonezu = track("Lemon", "米津玄師", "STRAY SHEEP", year = 2020)
        val yonezuCand = candidate("jp-3", "STRAY SHEEP", "Kenshi Yonezu", trackName = "Lemon", year = 2020, storefront = "US")
        val s3 = engine.evaluate(yonezu, yonezuCand)
        assertEquals(MatchConfidence.HIGH, s3.confidence)
    }

    @Test
    fun `2 Korean artists match romanized names and unlisted Korean cross-script avoids false veto while blocking known mismatch`() {
        val iu = track("밤편지", "아이유", "Palette", year = 2017)
        val iuCand = candidate("kr-1", "Palette", "IU", trackName = "밤편지", year = 2017, storefront = "US")
        val s1 = engine.evaluate(iu, iuCand)
        assertEquals(MatchConfidence.HIGH, s1.confidence)
        assertFalse(s1.hasArtistConflict)

        // 已知不同韩语艺人（아이유 vs BTS）即便同曲同专仍严格拦截
        val wrongKorean = candidate("kr-wrong", "Palette", "BTS", trackName = "밤편지", year = 2017, storefront = "US")
        val sWrong = engine.evaluate(iu, wrongKorean)
        assertTrue(sWrong.hasArtistConflict)
        assertEquals(MatchConfidence.LOW, sWrong.confidence)

        // 未收录韩语独立艺人 + 英文艺名 + 曲名专辑均一致 -> MEDIUM 待确认而非误杀
        val indieKr = track("겨울바다", "김하늘별", "푸른노트", year = 2023)
        val indieKrCand = candidate("kr-indie", "푸른노트", "Haneulbyeol Kim", trackName = "겨울바다", year = 2023, storefront = "GB")
        val sIndie = engine.evaluate(indieKr, indieKrCand)
        assertFalse(sIndie.hasArtistConflict)
        assertEquals(MatchConfidence.MEDIUM, sIndie.confidence)
    }

    @Test
    fun `3 European accented Latin artists and Western bands match accurately`() {
        val beyonce = track("Halo", "Beyonce", "I Am... Sasha Fierce", year = 2008)
        val beyonceCand = candidate("us-bey", "I Am... Sasha Fierce", "Beyoncé", trackName = "Halo", year = 2008)
        val s1 = engine.evaluate(beyonce, beyonceCand)
        assertEquals(MatchConfidence.HIGH, s1.confidence)
        assertTrue("重音折叠后艺人分应为 100，实际=${s1.artistScore}", s1.artistScore >= 99.0)

        val maneskin = track("ZITTI E BUONI", "Maneskin", "Teatro d'ira - Vol. I", year = 2021)
        val maneskinCand = candidate("eu-man", "Teatro d'ira - Vol. I", "Måneskin", trackName = "ZITTI E BUONI", year = 2021)
        assertEquals(MatchConfidence.HIGH, engine.evaluate(maneskin, maneskinCand).confidence)

        val beatles = track("Yesterday", "Beatles", "Help!", year = 1965)
        val beatlesCand = candidate("gb-btl", "Help!", "The Beatles", trackName = "Yesterday", year = 1965)
        val sBand = engine.evaluate(beatles, beatlesCand)
        assertEquals(MatchConfidence.HIGH, sBand.confidence)
        assertTrue("乐队 The 前缀容错后艺人分应 >= 95，实际=${sBand.artistScore}", sBand.artistScore >= 95.0)
    }

    @Test
    fun `4 collaboration x separator splits collaborations without breaking Lil Nas X or X Japan`() {
        assertEquals(listOf("Ed Sheeran", "Justin Bieber"), TextNormalizer.splitArtists("Ed Sheeran x Justin Bieber"))
        assertEquals(listOf("Lil Nas X"), TextNormalizer.splitArtists("Lil Nas X"))
        assertEquals(listOf("X Japan"), TextNormalizer.splitArtists("X Japan"))
    }

    @Test
    fun `5 unknown cross-region artist merges automatically via shared appleArtistId without alias table`() {
        // 虚构未收录于任何别名表的艺人，TW 返回中文名、GB 返回罗马化名，但共享同一个 Apple Music artistId
        val local = track("星河漫步", "林星河", "夜航船", year = 2024)
        val twCand = candidate(
            albumId = "tw-9001",
            album = "夜航船",
            artist = "林星河",
            trackName = "星河漫步",
            artistId = "99887766",
            year = 2024,
            storefront = "TW",
        )
        val gbCand = candidate(
            albumId = "gb-9002",
            album = "夜航船",
            artist = "Xinghe Lin",
            trackName = "星河漫步",
            artistId = "99887766",
            year = 2024,
            storefront = "GB",
        )

        val decision = engine.rankAndDecide(local, listOf(gbCand, twCand))
        assertEquals("同 appleArtistId + 同专辑应自动跨区聚合为 1 个候选", 1, decision.candidates.size)
        assertEquals(MatchConfidence.HIGH, decision.confidence)
        val merged = decision.bestCandidate!!.candidate
        assertEquals(setOf("GB", "TW"), merged.mergedStorefronts.toSet())
    }

    @Test
    fun `6 missing year album artist or title degrades gracefully without score distortion`() {
        // 1. 缺少年份（year = 0）
        val noYear = track("晴天", "周杰伦", "叶惠美", year = 0)
        val cand = candidate("am-1", "葉惠美", "Jay Chou", trackName = "晴天", year = 2003)
        val sNoYear = engine.evaluate(noYear, cand)
        assertEquals(MatchConfidence.HIGH, sNoYear.confidence)
        assertTrue(sNoYear.totalScore >= 95.0)

        // 2. 缺少歌手名但专辑与曲目完全匹配
        val noArtist = track("晴天", "", "叶惠美", albumArtist = "", year = 2003)
        val sNoArtist = engine.evaluate(noArtist, cand)
        assertFalse(sNoArtist.hasArtistConflict)
        assertTrue(sNoArtist.totalScore in 80.0..95.0)

        // 3. 缺少歌曲名（纯专辑模式）
        val noTitle = track("", "周杰伦", "叶惠美", year = 2003)
        val albumOnlyCand = candidate("am-2", "葉惠美", "Jay Chou", trackName = null, year = 2003)
        val sNoTitle = engine.evaluate(noTitle, albumOnlyCand)
        assertEquals(MatchConfidence.HIGH, sNoTitle.confidence)
    }

    @Test
    fun `7 different regional artistId or missing artistId falls back safely and picks best match`() {
        val local = track("当冬夜渐暖", "孙燕姿", "是时候", year = 2011)
        val twWithId = candidate("tw-1", "是時候", "孫燕姿", trackName = "當冬夜漸暖", artistId = "368183298", year = 2011, storefront = "TW")
        val gbDiffId = candidate("gb-2", "是時候", "Yanzi Sun", trackName = "當冬夜漸暖", artistId = "999000111", year = 2011, storefront = "GB")
        val usNoId = candidate("us-3", "是時候", "Stefanie Sun", trackName = "當冬夜漸暖", artistId = null, year = 2011, storefront = "US")

        val decision = engine.rankAndDecide(local, listOf(gbDiffId, usNoId, twWithId))
        assertEquals(MatchConfidence.HIGH, decision.confidence)
        assertFalse(decision.bestCandidate!!.score.hasArtistConflict)
        assertTrue(decision.bestCandidate!!.score.totalScore >= 95.0)
    }

    @Test
    fun `8 band The prefix and x separator never merge unrelated bands or break multi-artist collaborations`() {
        assertTrue(TextNormalizer.artistNameSimilarity("The Doors", "The Cure") < 0.62)
        val bandConflict = engine.evaluate(
            track("Light My Fire", "The Doors", "The Doors", year = 1967),
            candidate("gb-cure", "The Doors", "The Cure", trackName = "Light My Fire", year = 1967),
        )
        assertTrue("不同 The 乐队必须触发歌手冲突保护", bandConflict.hasArtistConflict)
        assertEquals(MatchConfidence.LOW, bandConflict.confidence)
        assertEquals(listOf("The xx"), TextNormalizer.splitArtists("The xx"))

        val collab = track("Beautiful People", "Ed Sheeran & Khalid", "No.6 Collaborations Project", year = 2019)
        val remote = candidate(
            albumId = "us-ed-6",
            album = "No.6 Collaborations Project",
            artist = "Ed Sheeran x Khalid",
            trackName = "Beautiful People (feat. Khalid)",
            artistId = "183313439",
            year = 2019,
        )
        val score = engine.evaluate(collab, remote)
        assertEquals(MatchConfidence.HIGH, score.confidence)
        assertFalse(score.hasArtistConflict)
    }

    @Test
    fun `9 cross-script artist mitigation never leaks when album or song does not match`() {
        // 同名不同专辑 + 跨语种未知歌手：绝不可触发跨语种缓和，必须严格拦截为 LOW
        val local = track("冬日海风", "林微光", "海岸线笔记", year = 2022)
        val wrongAlbumCrossScript = candidate(
            albumId = "gb-wrong",
            album = "完全不同的专辑",
            artist = "Random English Singer",
            trackName = "冬日海風",
            year = 2022,
            storefront = "GB",
        )
        val score = engine.evaluate(local, wrongAlbumCrossScript)
        assertTrue("专辑不符时跨语种未知歌手必须触发歌手不匹配保护", score.hasArtistConflict)
        assertEquals(MatchConfidence.LOW, score.confidence)
        assertTrue(score.totalScore <= 45.0)
    }
}

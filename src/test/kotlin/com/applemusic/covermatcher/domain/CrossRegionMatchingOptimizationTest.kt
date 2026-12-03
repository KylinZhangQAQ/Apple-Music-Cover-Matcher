package com.applemusic.covermatcher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨地区、跨简繁体与反向防误判专辑封面匹配专项测试。
 *
 * 覆盖五大测试类别：
 * A. 简繁对照 & 台湾/香港异体字（OpenCC 词典完整验证）
 * B. US / TW / HK / CN 多地区同专辑聚合与元数据补充
 * C. 中英混排、双语艺人映射、符号与副标题差异
 * D. 反向防误判测试（同名不同艺人、同艺人不同专辑、Standard/Deluxe/Remastered 隔离、精选/原声/Live 隔离、年份差、曲目不匹配）
 * E. 阈值保持（85/65 未降低）、原始字段不被破坏与可控调试日志验证
 */
class CrossRegionMatchingOptimizationTest {

    private val engine = MatchingEngine()

    private fun evalSingle(
        track: LocalTrack,
        cand: MatchCandidate,
        albumTracks: List<LocalTrack> = emptyList(),
    ): ScoredCandidate {
        val score = engine.evaluate(track, cand, albumTracks = albumTracks)
        return ScoredCandidate(candidate = cand, score = score)
    }

    private fun localTrack(
        title: String,
        artist: String,
        album: String,
        albumArtist: String = artist,
        year: Int = 0,
        trackNumber: Int = 0,
    ): LocalTrack = LocalTrack(
        spwTrackId = "spw-${title.hashCode()}-${album.hashCode()}",
        title = title,
        artist = artist,
        album = album,
        albumArtist = albumArtist,
        path = "D:/Music/$artist/$album/$title.flac",
        year = year,
        trackNumber = trackNumber,
    )

    private fun candidate(
        albumId: String,
        albumName: String,
        artistName: String,
        storefront: String = "TW",
        trackName: String? = null,
        releaseYear: Int? = null,
        trackCount: Int? = null,
        trackTitles: List<String> = emptyList(),
        estimatedMaxDimension: Int = 3000,
    ): MatchCandidate = MatchCandidate(
        appleAlbumId = albumId,
        albumName = albumName,
        artistName = artistName,
        trackName = trackName,
        rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music/$albumId/{w}x{h}bb.jpg",
        releaseYear = releaseYear,
        trackCount = trackCount,
        storefront = storefront,
        estimatedMaxDimension = estimatedMaxDimension,
        trackTitles = trackTitles,
    )

    // =========================================================================
    // A. 简繁对照与台湾/香港异体字测试
    // =========================================================================

    @Test
    fun `A1 OpenCC dictionaries load and convert common simplified-traditional and TW-HK variants`() {
        val (variantCount, tradToSimpCount) = OpenCcConverter.dictionaryStats()
        assertTrue("港台异体词典应加载超过 200 条有效差异映射，实际=$variantCount", variantCount > 200)
        assertTrue("繁简标准词典应加载超过 3500 条有效映射，实际=$tradToSimpCount", tradToSimpCount > 3500)

        // 常见艺人/专辑繁简（含旧映射表缺失的 孫/榮/謙/軒/鋒/艷/顏/臺/裏）
        assertEquals("周杰伦", OpenCcConverter.toSimplified("周杰倫"))
        assertEquals("叶惠美", OpenCcConverter.toSimplified("葉惠美"))
        assertEquals("不能说的秘密", OpenCcConverter.toSimplified("不能說的秘密"))
        assertEquals("七里香", OpenCcConverter.toSimplified("七里香"))
        assertEquals("孙燕姿", OpenCcConverter.toSimplified("孫燕姿"))
        assertEquals("李荣浩", OpenCcConverter.toSimplified("李榮浩"))
        assertEquals("薛之谦", OpenCcConverter.toSimplified("薛之謙"))
        assertEquals("张国荣", OpenCcConverter.toSimplified("張國榮"))
        assertEquals("谢霆锋", OpenCcConverter.toSimplified("謝霆鋒"))
        assertEquals("张敬轩", OpenCcConverter.toSimplified("張敬軒"))
        assertEquals("颜人中", OpenCcConverter.toSimplified("顏人中"))
        // 台湾/香港异体字
        assertEquals("台湾", OpenCcConverter.toSimplified("臺灣"))
        assertEquals("台湾", OpenCcConverter.toSimplified("台灣"))
        assertEquals("里面", OpenCcConverter.toSimplified("裏面"))
        assertEquals("里面", OpenCcConverter.toSimplified("裡面"))
        assertEquals("为你写诗", OpenCcConverter.toSimplified("為你寫詩"))
    }

    @Test
    fun `A2 simplified local album matches traditional TW and HK candidates with HIGH confidence`() {
        val pairs = listOf(
            Triple(
                localTrack("晴天", "周杰伦", "叶惠美", year = 2003),
                candidate("1001", "葉惠美", "周杰倫", storefront = "TW", releaseYear = 2003, trackCount = 11),
                "周杰伦《叶惠美》",
            ),
            Triple(
                localTrack("不能说的秘密", "周杰伦", "不能说的秘密", year = 2007),
                candidate("1002", "不能說的秘密", "周杰倫", storefront = "HK", releaseYear = 2007, trackCount = 25),
                "周杰伦《不能说的秘密》",
            ),
            Triple(
                localTrack("我怀念的", "孙燕姿", "逆光", year = 2007),
                candidate("1003", "逆光", "孫燕姿", storefront = "TW", releaseYear = 2007, trackCount = 12),
                "孙燕姿《逆光》",
            ),
            Triple(
                localTrack("李白", "李荣浩", "模特", year = 2013),
                candidate("1004", "模特", "李榮浩", storefront = "HK", releaseYear = 2013, trackCount = 10),
                "李荣浩《模特》",
            ),
            Triple(
                localTrack("演员", "薛之谦", "绅士", year = 2015),
                candidate("1005", "紳士", "薛之謙", storefront = "TW", releaseYear = 2015, trackCount = 3),
                "薛之谦《绅士》",
            ),
            Triple(
                localTrack("追", "张国荣", "宠爱", year = 1995),
                candidate("1006", "寵愛", "張國榮", storefront = "HK", releaseYear = 1995, trackCount = 10),
                "张国荣《宠爱》",
            ),
        )

        for ((track, cand, label) in pairs) {
            val scored = evalSingle(track, cand)
            assertEquals("$label 应达到 HIGH 置信度，实际=${scored.score.totalScore}", MatchConfidence.HIGH, scored.score.confidence)
            assertTrue("$label 总分应 >= 85，实际=${scored.score.totalScore}", scored.score.totalScore >= 85.0)
            assertEquals("$label 原始候选专辑名不应被改写", cand.albumName, scored.candidate.albumName)
            assertEquals("$label 原始候选艺人名不应被改写", cand.artistName, scored.candidate.artistName)
        }
    }

    // =========================================================================
    // B. US / TW / HK / CN 多地区数据聚合与元数据补充测试
    // =========================================================================

    @Test
    fun `B1 cross-region US TW HK candidates of same album merge into one enriched candidate`() {
        val track = localTrack("晴天", "周杰伦", "叶惠美", year = 2003)
        val usCand = candidate(
            albumId = "us-5360001",
            albumName = "Yeh Hui-Mei",
            artistName = "Jay Chou",
            storefront = "US",
            releaseYear = 2003,
            trackCount = 11,
            estimatedMaxDimension = 3000,
        )
        val twCand = candidate(
            albumId = "tw-5360002",
            albumName = "葉惠美",
            artistName = "周杰倫",
            storefront = "TW",
            releaseYear = 2003,
            trackCount = 11,
            estimatedMaxDimension = 3000,
        )
        val hkCand = candidate(
            albumId = "hk-5360003",
            albumName = "葉惠美",
            artistName = "周杰倫",
            storefront = "HK",
            releaseYear = 2003,
            trackCount = 11,
            estimatedMaxDimension = 1400,
        )

        // TW 和 HK 语义完全等价，应当合并；合并后保留最高分辨率并记录多地区来源
        val decision = engine.rankAndDecide(track, listOf(usCand, twCand, hkCand))
        assertEquals("应命中高置信度", MatchConfidence.HIGH, decision.confidence)
        val best = decision.bestCandidate
        assertNotNull(best)
        assertTrue("TW/HK 同专辑应合并", best!!.candidate.mergedStorefronts.containsAll(listOf("TW", "HK")))
        assertEquals("合并后应保留高分辨率", 3000, best.candidate.estimatedMaxDimension)
        assertEquals("跨区合并后候选数应减少", 2, decision.candidates.size)
    }

    @Test
    fun `B2 cross-region merge preserves alternate album and artist names across CN and TW`() {
        val track = localTrack("七里香", "周杰伦", "七里香", year = 2004)
        val cnCand = candidate("cn-1", "七里香", "周杰伦", storefront = "CN", releaseYear = 2004, trackCount = 10)
        val twCand = candidate("tw-2", "七里香", "周杰倫", storefront = "TW", releaseYear = 2004, trackCount = 10)
        val hkCand = candidate("hk-3", "七里香", "周杰倫", storefront = "HK", releaseYear = 2004, trackCount = 10)

        val decision = engine.rankAndDecide(track, listOf(cnCand, twCand, hkCand))
        assertEquals("CN/TW/HK 同专辑应聚合为 1 个候选", 1, decision.candidates.size)
        val merged = decision.bestCandidate!!.candidate
        assertEquals(setOf("CN", "TW", "HK"), merged.mergedStorefronts.toSet())
        val allArtistNames = listOf(merged.artistName) + merged.alternateArtistNames
        assertTrue("合并后应保留繁简艺人名，实际=$allArtistNames", allArtistNames.containsAll(listOf("周杰伦", "周杰倫")))
        assertEquals(MatchConfidence.HIGH, decision.confidence)
    }

    // =========================================================================
    // C. 中英混排、双语艺人映射、符号与副标题差异测试
    // =========================================================================

    @Test
    fun `C1 bilingual artist names match accurately between Chinese and English US storefront`() {
        val cases = listOf(
            localTrack("晴天", "周杰伦", "叶惠美", year = 2003) to
                candidate("us-1", "葉惠美 (Ye Hui Mei)", "Jay Chou", storefront = "US", releaseYear = 2003),
            localTrack("我怀念的", "孙燕姿", "逆光", year = 2007) to
                candidate("us-2", "逆光", "Stefanie Sun", storefront = "US", releaseYear = 2007),
            localTrack("江南", "林俊杰", "第二天堂", year = 2004) to
                candidate("us-3", "第二天堂", "JJ Lin", storefront = "US", releaseYear = 2004),
            localTrack("十年", "陈奕迅", "黑白灰", year = 2003) to
                candidate("us-4", "黑白灰", "Eason Chan", storefront = "US", releaseYear = 2003),
            localTrack("泡沫", "邓紫棋", "Xposed", year = 2012) to
                candidate("us-5", "Xposed", "G.E.M.", storefront = "US", releaseYear = 2012),
        )

        for ((track, cand) in cases) {
            val scored = evalSingle(track, cand)
            assertEquals(
                "${track.artist}/${cand.artistName} 双语映射应达到 HIGH，实际=${scored.score.totalScore}, exp=${scored.score.explanation}",
                MatchConfidence.HIGH,
                scored.score.confidence,
            )
            assertTrue("艺人分应 >= 95", scored.score.artistScore >= 95.0)
        }
    }

    @Test
    fun `C2 punctuation fullwidth and subtitle differences do not break valid match`() {
        val track = localTrack("夜曲", "周杰伦", "十一月的萧邦", year = 2005)
        val cand = candidate(
            albumId = "tw-chopin",
            albumName = "11月的蕭邦：全亞洲典藏版",
            artistName = "周杰倫 (Jay Chou)",
            storefront = "TW",
            releaseYear = 2005,
        )
        // 验证全角冒号/括号/中英混合艺人清洗不会崩盘，且正常匹配
        val normArtist = TextNormalizer.artistNameSimilarity("周杰伦", "周杰倫 (Jay Chou)")
        assertTrue("中英双语艺人括号格式相似度应 >= 0.90，实际=$normArtist", normArtist >= 0.90)

        val track2 = localTrack("倔强", "五月天", "神的孩子都在跳舞", year = 2004)
        val cand2 = candidate(
            albumId = "tw-mayday",
            albumName = "神的孩子都在跳舞 - 正式發行",
            artistName = "五月天 / Mayday",
            storefront = "TW",
            releaseYear = 2004,
        )
        val scored2 = evalSingle(track2, cand2)
        assertEquals("主标题一致+副标题噪声应达到 HIGH，实际=${scored2.score.totalScore}", MatchConfidence.HIGH, scored2.score.confidence)
    }

    // =========================================================================
    // D. 反向防误判测试（严格控制假阳性）
    // =========================================================================

    @Test
    fun `D1 same album name with different artist is strictly rejected as LOW`() {
        val track = localTrack("模特", "李荣浩", "模特", year = 2013)
        val wrongArtist = candidate("wrong-1", "模特", "未知翻唱歌手", storefront = "CN", releaseYear = 2013)

        val scored = evalSingle(track, wrongArtist)
        assertEquals("同名专辑不同艺人必须判为 LOW", MatchConfidence.LOW, scored.score.confidence)
        assertTrue("总分必须 <= 45，实际=${scored.score.totalScore}", scored.score.totalScore <= 45.0)
        assertTrue("应记录艺人冲突罚分", scored.score.penalties.any { it.contains("艺人") })
    }

    @Test
    fun `D2 same artist with completely different album must never be HIGH`() {
        val track = localTrack("晴天", "周杰伦", "叶惠美", year = 2003)
        val wrongAlbum = candidate("wrong-2", "范特西", "周杰倫", storefront = "TW", releaseYear = 2001)

        val scored = evalSingle(track, wrongAlbum)
        assertFalse("同艺人不同专辑绝不能是 HIGH，实际=${scored.score.totalScore}", scored.score.confidence == MatchConfidence.HIGH)
        assertTrue("总分必须 <= 55，实际=${scored.score.totalScore}", scored.score.totalScore <= 55.0)
    }

    @Test
    fun `D3 Standard Deluxe and Remastered editions are NOT merged across regions`() {
        val track = localTrack("Anti-Hero", "Taylor Swift", "Midnights", year = 2022)
        val standard = candidate("us-std", "Midnights", "Taylor Swift", storefront = "US", releaseYear = 2022, trackCount = 13)
        val deluxe = candidate("tw-dlx", "Midnights (Deluxe Edition)", "Taylor Swift", storefront = "TW", releaseYear = 2022, trackCount = 20)
        val remastered = candidate("hk-rm", "Midnights (Remastered)", "Taylor Swift", storefront = "HK", releaseYear = 2022, trackCount = 13)

        val decision = engine.rankAndDecide(track, listOf(standard, deluxe, remastered))
        assertEquals("Standard / Deluxe / Remastered 必须保持 3 个独立候选，不可误合并", 3, decision.candidates.size)
        assertEquals("标准版应排第一", "us-std", decision.bestCandidate?.candidate?.appleAlbumId)
    }

    @Test
    fun `D4 Soundtrack Compilation and Live versions are penalized against studio album and blocked from HIGH`() {
        val studioTrack = localTrack("稻香", "周杰伦", "魔杰座", year = 2008)
        val liveCand = candidate("live-1", "魔杰座 (Live)", "周杰倫", storefront = "TW", releaseYear = 2008)
        val compCand = candidate("comp-1", "魔杰座 精選輯 (Greatest Hits)", "周杰倫", storefront = "HK", releaseYear = 2012)
        val ostCand = candidate("ost-1", "魔杰座 (電影原聲帶)", "周杰倫", storefront = "TW", releaseYear = 2008)

        val liveScored = evalSingle(studioTrack, liveCand)
        val compScored = evalSingle(studioTrack, compCand)
        val ostScored = evalSingle(studioTrack, ostCand)

        assertFalse("Live 版本不应被普通录音室专辑误判为 HIGH，实际=${liveScored.score.totalScore}", liveScored.score.confidence == MatchConfidence.HIGH)
        assertFalse("精选辑不应被普通录音室专辑误判为 HIGH，实际=${compScored.score.totalScore}", compScored.score.confidence == MatchConfidence.HIGH)
        assertFalse("原声带不应被普通录音室专辑误判为 HIGH，实际=${ostScored.score.totalScore}", ostScored.score.confidence == MatchConfidence.HIGH)
    }

    @Test
    fun `D5 large release year gap applies negative penalty and prevents false HIGH`() {
        val track = localTrack("夜曲", "周杰伦", "十一月的萧邦", year = 2005)
        val exactYear = candidate("y-2005", "十一月的蕭邦", "周杰倫", storefront = "TW", releaseYear = 2005)
        val farYear = candidate("y-2023", "十一月的蕭邦", "周杰倫", storefront = "TW", releaseYear = 2023)

        val exactScored = evalSingle(track, exactYear)
        val farScored = evalSingle(track, farYear)

        assertEquals(MatchConfidence.HIGH, exactScored.score.confidence)
        assertTrue(
            "年份差 18 年应显著扣分：exact=${exactScored.score.totalScore}, far=${farScored.score.totalScore}",
            farScored.score.totalScore <= exactScored.score.totalScore - 15.0,
        )
        assertFalse("年份差 18 年不应误判为 HIGH，实际=${farScored.score.totalScore}", farScored.score.confidence == MatchConfidence.HIGH)
    }

    @Test
    fun `D6 track list mismatch penalizes wrong album even when album name looks similar`() {
        val albumTracks = listOf(
            localTrack("以父之名", "周杰伦", "叶惠美", year = 2003),
            localTrack("懦夫", "周杰伦", "叶惠美", year = 2003),
            localTrack("晴天", "周杰伦", "叶惠美", year = 2003),
            localTrack("三年二班", "周杰伦", "叶惠美", year = 2003),
            localTrack("东风破", "周杰伦", "叶惠美", year = 2003),
        )
        val wrongTrackListCand = candidate(
            albumId = "fake-tracklist",
            albumName = "葉惠美",
            artistName = "周杰倫",
            storefront = "TW",
            releaseYear = 2003,
            trackCount = 5,
            trackTitles = listOf("完全无关曲目一", "完全无关曲目二", "完全无关曲目三", "完全无关曲目四", "完全无关曲目五"),
        )
        val rightTrackListCand = candidate(
            albumId = "real-tracklist",
            albumName = "葉惠美",
            artistName = "周杰倫",
            storefront = "TW",
            releaseYear = 2003,
            trackCount = 5,
            trackTitles = listOf("以父之名", "懦夫", "晴天", "三年二班", "東風破"),
        )

        val wrongScored = evalSingle(albumTracks.first(), wrongTrackListCand, albumTracks = albumTracks)
        val rightScored = evalSingle(albumTracks.first(), rightTrackListCand, albumTracks = albumTracks)

        assertEquals("曲目列表一致应为 HIGH", MatchConfidence.HIGH, rightScored.score.confidence)
        assertFalse(
            "曲目列表完全不匹配绝不应误判为 HIGH，实际=${wrongScored.score.totalScore}",
            wrongScored.score.confidence == MatchConfidence.HIGH,
        )
        assertTrue("应包含曲目不匹配罚分", wrongScored.score.penalties.any { it.contains("曲目") })
    }

    // =========================================================================
    // E. 阈值保持与可控调试日志验证
    // =========================================================================

    @Test
    fun `E1 default thresholds stay strictly 85 and 65 and debugLogger captures score breakdown`() {
        val logs = mutableListOf<String>()
        val loggedEngine = MatchingEngine(debugLogger = { logs += it })
        assertEquals(85.0, loggedEngine.highConfidenceThreshold, 0.001)
        assertEquals(65.0, loggedEngine.mediumConfidenceThreshold, 0.001)

        val track = localTrack("晴天", "周杰伦", "叶惠美", year = 2003)
        val cand = candidate("tw-1", "葉惠美", "周杰倫", storefront = "TW", releaseYear = 2003)
        loggedEngine.rankAndDecide(track, listOf(cand))

        assertTrue("debugLogger 应输出详细评分拆解日志", logs.isNotEmpty())
        val combinedLog = logs.joinToString("\n")
        assertTrue("日志应包含原始字段与规范化后字段", combinedLog.contains("葉惠美") && combinedLog.contains("叶惠美"))
        assertTrue("日志应包含分项得分", combinedLog.contains("album=") && combinedLog.contains("artist="))
    }
}

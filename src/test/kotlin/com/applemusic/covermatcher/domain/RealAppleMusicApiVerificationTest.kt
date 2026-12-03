package com.applemusic.covermatcher.domain

import com.applemusic.covermatcher.provider.AppleMusicSearchProvider
import com.applemusic.covermatcher.provider.JdkAppleHttpTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 真实 Apple Music (US / TW / HK / CN) 在线 API 验证测试。
 *
 * 默认离线单元测试跳过；传入 `-DrealAppleApiVerify=true` 时实际请求 `itunes.apple.com/search`，
 * 打印多地区原始元数据、规范化结果、五维分项得分及反向防误判结果。
 */
class RealAppleMusicApiVerificationTest {

    @Test
    fun `verify real Apple Music US TW HK CN responses and negative cases`() = runBlocking {
        assumeTrue("仅在 -DrealAppleApiVerify=true 时执行真实网络验证", System.getProperty("realAppleApiVerify") == "true")

        val provider = AppleMusicSearchProvider(
            transport = JdkAppleHttpTransport(connectTimeoutMs = 8_000L),
            minRequestIntervalMs = 350L,
            maxRetries = 1,
        )
        val engine = MatchingEngine()

        val testTracks = listOf(
            LocalTrack(spwTrackId = "t1", title = "晴天", artist = "周杰伦", album = "叶惠美", albumArtist = "周杰伦", path = "D:/Music/Jay/yhm.flac", year = 2003, trackNumber = 3),
            LocalTrack(spwTrackId = "t2", title = "七里香", artist = "周杰伦", album = "七里香", albumArtist = "周杰伦", path = "D:/Music/Jay/qlx.flac", year = 2004, trackNumber = 2),
            LocalTrack(spwTrackId = "t3", title = "不能说的秘密", artist = "周杰伦", album = "不能说的秘密", albumArtist = "周杰伦", path = "D:/Music/Jay/secret.flac", year = 2007, trackNumber = 1),
            LocalTrack(spwTrackId = "t4", title = "我怀念的", artist = "孙燕姿", album = "逆光", albumArtist = "孙燕姿", path = "D:/Music/Sun/ng.flac", year = 2007, trackNumber = 3),
            LocalTrack(spwTrackId = "t5", title = "演员", artist = "薛之谦", album = "绅士", albumArtist = "薛之谦", path = "D:/Music/Xue/ss.flac", year = 2015, trackNumber = 2),
            LocalTrack(spwTrackId = "t6", title = "追", artist = "张国荣", album = "宠爱", albumArtist = "张国荣", path = "D:/Music/Leslie/ca.flac", year = 1995, trackNumber = 1),
            LocalTrack(spwTrackId = "t7", title = "十年", artist = "陈奕迅", album = "黑白灰", albumArtist = "陈奕迅", path = "D:/Music/Eason/hbh.flac", year = 2003, trackNumber = 3),
            LocalTrack(spwTrackId = "t8", title = "李白", artist = "李荣浩", album = "模特", albumArtist = "李荣浩", path = "D:/Music/Li/mt.flac", year = 2013, trackNumber = 1),
        )
        val storefronts = listOf(AppleStorefront.US, AppleStorefront.TW, AppleStorefront.HK, AppleStorefront.CN)

        println("================ REAL APPLE MUSIC MULTI-REGION VERIFICATION ================")
        var highCount = 0
        for (track in testTracks) {
            println("\n--- LOCAL: ${track.artist} / ${track.album} (${track.year}) ---")
            val allRegionHits = mutableListOf<MatchCandidate>()
            for (sf in storefronts) {
                provider.preferredStorefront = sf
                val hits = runCatching {
                    provider.searchManual("${track.album} ${track.artist}", storefront = sf, limit = 6)
                }.getOrDefault(emptyList())
                allRegionHits += hits
                val dec = engine.rankAndDecide(track, hits, albumTracks = listOf(track))
                val best = dec.bestCandidate
                if (best != null) {
                    val c = best.candidate
                    val s = best.score
                    println(
                        "  [${sf.code}] rawAlbum='${c.albumName}' rawArtist='${c.artistName}' year=${c.releaseYear} " +
                            "-> normAlbum='${TextNormalizer.normalize(c.albumName)}' normArtist='${TextNormalizer.normalize(c.artistName)}' " +
                            "| total=${s.totalScore} (${s.confidence}) " +
                            "[rawAlb=${s.rawAlbumScore} alb=${s.albumScore} art=${s.artistScore} yr=${s.yearScore} ver=${s.versionScore}] " +
                            "penalties=${s.penalties}",
                    )
                } else {
                    println("  [${sf.code}] NO HITS")
                }
            }
            val merged = engine.rankAndDecide(track, allRegionHits, albumTracks = listOf(track))
            val best = merged.bestCandidate
            assertNotNull("跨地区合并后应至少找到候选: ${track.album}", best)
            println(
                "  [MERGED] raw=${allRegionHits.size} -> merged=${merged.candidates.size} " +
                    "| winner='${best!!.candidate.albumName}' / '${best.candidate.artistName}' " +
                    "storefronts=${best.candidate.mergedStorefronts} total=${best.score.totalScore} (${best.score.confidence})",
            )
            if (best.score.confidence == MatchConfidence.HIGH) {
                highCount++
            }
        }
        assertTrue("至少 5/8 真实华语专辑应在跨地区匹配中达到 HIGH，实际=$highCount", highCount >= 5)

        // 反向防误判：真实 API 返回的错误专辑绝不能误判为 HIGH
        println("\n--- NEGATIVE REAL-API VERIFICATION ---")
        val jayYhm = testTracks.first()
        val fantasyHits = provider.searchManual("范特西 周杰伦", storefront = AppleStorefront.TW, limit = 5)
        val negSameArtist = engine.rankAndDecide(jayYhm, fantasyHits, albumTracks = listOf(jayYhm))
        negSameArtist.bestCandidate?.let { nb ->
            println(
                "  [NEG same-artist-diff-album] local='周杰伦/叶惠美' vs real='${nb.candidate.artistName}/${nb.candidate.albumName}' " +
                    "-> total=${nb.score.totalScore} (${nb.score.confidence}) penalties=${nb.score.penalties}",
            )
            assertFalse("同艺人不同专辑绝不能误判为 HIGH", nb.score.confidence == MatchConfidence.HIGH)
        }

        val sunHits = provider.searchManual("逆光 孙燕姿", storefront = AppleStorefront.TW, limit = 5)
        val negDiffArtist = engine.rankAndDecide(jayYhm, sunHits, albumTracks = listOf(jayYhm))
        negDiffArtist.bestCandidate?.let { nb ->
            println(
                "  [NEG diff-artist-diff-album] local='周杰伦/叶惠美' vs real='${nb.candidate.artistName}/${nb.candidate.albumName}' " +
                    "-> total=${nb.score.totalScore} (${nb.score.confidence}) penalties=${nb.score.penalties}",
            )
            assertFalse("不同艺人不同专辑绝不能误判为 HIGH", nb.score.confidence == MatchConfidence.HIGH)
        }
        println("============================================================================")
    }
}

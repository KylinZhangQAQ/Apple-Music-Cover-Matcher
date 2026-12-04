package com.applemusic.covermatcher.domain

import com.applemusic.covermatcher.application.ManualSearchService
import com.applemusic.covermatcher.provider.AppleHttpTransport
import com.applemusic.covermatcher.provider.AppleMusicSearchProvider
import com.applemusic.covermatcher.provider.ArtworkDownloader
import com.applemusic.covermatcher.storage.CoverFileStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * 封面检索由「专辑名称」调整为「歌曲名称 + 艺术家名称」专项测试。
 */
class TrackArtistSearchMigrationTest {

    private val engine = MatchingEngine()

    @Test
    fun `1 searchForTrack prioritizes song entity with title plus artist and preserves original track metadata`() = runBlocking {
        val requestedUrls = mutableListOf<String>()
        val fakeTransport = object : AppleHttpTransport {
            override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
                requestedUrls += url
                val body = """
                    {
                      "resultCount": 3,
                      "results": [
                        {
                          "wrapperType": "track",
                          "collectionId": 5360001,
                          "trackId": 536000101,
                          "collectionName": "葉惠美",
                          "trackName": "晴天",
                          "artistName": "周杰倫",
                          "releaseDate": "2003-07-31T07:00:00Z",
                          "trackTimeMillis": 269000,
                          "artworkUrl100": "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/100x100bb.jpg"
                        },
                        {
                          "wrapperType": "track",
                          "collectionId": 5360002,
                          "trackId": 536000201,
                          "collectionName": "葉惠美",
                          "trackName": "晴天",
                          "artistName": "周杰倫",
                          "releaseDate": "2003-07-31T07:00:00Z",
                          "trackTimeMillis": 269000,
                          "artworkUrl100": "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/dd/100x100bb.jpg"
                        },
                        {
                          "wrapperType": "track",
                          "collectionId": 5360003,
                          "trackId": 536000301,
                          "collectionName": "葉惠美",
                          "trackName": "晴天",
                          "artistName": "周杰倫",
                          "releaseDate": "2003-07-31T07:00:00Z",
                          "trackTimeMillis": 269000,
                          "artworkUrl100": "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/ee/100x100bb.jpg"
                        }
                      ]
                    }
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
                return AppleHttpTransport.Response(200, body)
            }
        }

        val provider = AppleMusicSearchProvider(
            transport = fakeTransport,
            minRequestIntervalMs = 0L,
            maxRetries = 0,
        )
        provider.preferredStorefront = AppleStorefront.TW

        val track = LocalTrack(
            spwTrackId = "trk-1",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            albumArtist = "周杰伦",
            path = "D:/Music/Jay/qingtian.flac",
            durationMs = 269_000L,
            year = 2003,
        )

        val candidates = provider.searchForTrack(track, limit = 10)
        assertTrue("应返回候选结果", candidates.isNotEmpty())
        assertTrue("首次请求必须是 entity=song", requestedUrls.first().contains("entity=song"))
        val decodedFirstUrl = URLDecoder.decode(requestedUrls.first(), StandardCharsets.UTF_8)
        assertTrue("首次检索词必须包含歌曲名与艺术家: $decodedFirstUrl", decodedFirstUrl.contains("晴天 周杰伦"))
        assertEquals("原始歌曲标题不得被修改", "晴天", track.title)
        assertEquals("原始艺术家不得被修改", "周杰伦", track.artist)
        assertEquals("原始专辑名不得被修改", "叶惠美", track.album)
    }

    @Test
    fun `2 simplified Chinese search falls back to traditional keyword variant on TW storefront`() = runBlocking {
        val requestedTerms = mutableListOf<String>()
        val fakeTransport = object : AppleHttpTransport {
            override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
                val decoded = URLDecoder.decode(url, StandardCharsets.UTF_8)
                requestedTerms += decoded
                // 仅当使用繁体关键词「不能說的秘密 周杰倫」时返回命中
                val body = if (decoded.contains("不能說的秘密") || decoded.contains("周杰倫")) {
                    """
                    {
                      "resultCount": 1,
                      "results": [
                        {
                          "wrapperType": "track",
                          "collectionId": 99001,
                          "trackId": 9900101,
                          "collectionName": "不能說的秘密",
                          "trackName": "不能說的秘密",
                          "artistName": "周杰倫",
                          "releaseDate": "2007-08-13T07:00:00Z",
                          "artworkUrl100": "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/11/22/33/100x100bb.jpg"
                        }
                      ]
                    }
                    """.trimIndent()
                } else {
                    """{"resultCount":0,"results":[]}"""
                }
                return AppleHttpTransport.Response(200, body.toByteArray(StandardCharsets.UTF_8))
            }
        }

        val provider = AppleMusicSearchProvider(
            transport = fakeTransport,
            minRequestIntervalMs = 0L,
            maxRetries = 0,
        )
        provider.preferredStorefront = AppleStorefront.TW

        val track = LocalTrack(
            spwTrackId = "trk-2",
            title = "不能说的秘密",
            artist = "周杰伦",
            album = "不能说的秘密",
            albumArtist = "周杰伦",
            path = "D:/Music/Jay/secret.flac",
            year = 2007,
        )

        val candidates = provider.searchForTrack(track, limit = 10)
        assertTrue("通过繁体变体关键词应成功召回候选", candidates.any { it.appleAlbumId == "99001" })
        assertTrue(
            "应包含原简体与繁体变体两次检索尝试: $requestedTerms",
            requestedTerms.any { it.contains("不能说的秘密") } && requestedTerms.any { it.contains("不能說的秘密") },
        )
    }

    @Test
    fun `3 ManualSearchService defaultQueryFor prioritizes title plus artist over album`() {
        val tempDir = Files.createTempDirectory("manual-query-test")
        try {
            val fileStore = CoverFileStore(tempDir)
            val service = ManualSearchService(
                searchProvider = AppleMusicSearchProvider(minRequestIntervalMs = 0L),
                downloader = ArtworkDownloader(fileStore.temporaryDir),
                fileStore = fileStore,
                matchingEngineProvider = { engine },
            )
            val track = LocalTrack(
                spwTrackId = "trk-3",
                title = "晴天",
                artist = "周杰伦",
                album = "叶惠美",
                albumArtist = "周杰伦",
                path = "D:/Music/Jay/qingtian.flac",
            )
            assertEquals("晴天 周杰伦", service.defaultQueryFor(track))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `4 same song title with different artist is strictly rejected as LOW`() {
        val track = LocalTrack(
            spwTrackId = "trk-4",
            title = "勇气",
            artist = "梁静茹",
            album = "",
            path = "D:/Music/Fish/yongqi.flac",
        )
        val wrongArtist = MatchCandidate(
            appleAlbumId = "am-wrong-artist",
            appleTrackId = "am-wrong-artist-1",
            albumName = "勇气 - Single",
            trackName = "勇气",
            artistName = "棉子",
            rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music/100x100bb.jpg",
        )
        val score = engine.evaluate(track, wrongArtist)
        assertTrue("同名不同艺人必须触发艺人冲突", score.hasArtistConflict)
        assertEquals("同名不同艺人必须判为 LOW", MatchConfidence.LOW, score.confidence)
        assertTrue("总分应 <= 45，实际=${score.totalScore}", score.totalScore <= 45.0)
    }

    @Test
    fun `5 same artist with different song title is penalized and blocked from HIGH`() {
        val track = LocalTrack(
            spwTrackId = "trk-5",
            title = "晴天",
            artist = "周杰伦",
            album = "",
            path = "D:/Music/Jay/qingtian.flac",
        )
        val wrongSong = MatchCandidate(
            appleAlbumId = "am-wrong-song",
            appleTrackId = "am-wrong-song-1",
            albumName = "七里香",
            trackName = "七里香",
            artistName = "周杰倫",
            rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music/100x100bb.jpg",
        )
        val score = engine.evaluate(track, wrongSong)
        assertFalse("同艺人不同歌曲绝不可判为 HIGH，实际=${score.totalScore}", score.confidence == MatchConfidence.HIGH)
        assertTrue("应包含歌曲名称不符扣分: ${score.penalties}", score.penalties.any { it.contains("歌曲名称不符") })
    }

    @Test
    fun `6 OpenCcConverter produces both simplified and traditional keyword variants`() {
        assertEquals("周杰倫", OpenCcConverter.toTraditional("周杰伦"))
        assertEquals("葉惠美", OpenCcConverter.toTraditional("叶惠美"))
        val variants = OpenCcConverter.buildSearchKeywordVariants("晴天 周杰伦")
        assertTrue(variants.contains("晴天 周杰伦"))
        assertTrue(variants.contains("晴天 周杰倫"))
    }

    @Test
    fun `7 punctuation-only garbage local album tag like question mark does not penalize song plus artist match`() {
        val track = LocalTrack(
            spwTrackId = "trk-7",
            title = "孤勇者",
            artist = "陈奕迅",
            album = "?",
            path = "D:/Music/Eason/guyongzhe.flac",
        )
        val cand = MatchCandidate(
            appleAlbumId = "am-eason-gyz",
            appleTrackId = "am-eason-gyz-1",
            albumName = "孤勇者 - Single",
            trackName = "孤勇者",
            artistName = "陳奕迅",
            rawArtworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music/100x100bb.jpg",
        )
        val score = engine.evaluate(track, cand)
        assertFalse("纯符号乱码专辑标签 '?' 不应触发专辑冲突", score.hasAlbumConflict)
        assertEquals("曲名+艺术家准确命中应达 HIGH，实际=${score.totalScore}", MatchConfidence.HIGH, score.confidence)
    }
}

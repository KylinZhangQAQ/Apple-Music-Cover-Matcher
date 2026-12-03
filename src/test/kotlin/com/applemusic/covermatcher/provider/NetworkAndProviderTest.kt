package com.applemusic.covermatcher.provider

import com.applemusic.covermatcher.domain.ArtworkQuality
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.domain.MatchCandidate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

/**
 * 覆盖第十部分「网络测试」全部 6 项异常、限流重试、尺寸回退与损坏图片拦截用例。
 */
class NetworkAndProviderTest {

    private lateinit var tempDir: Path

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("am-cover-net-test-")
    }

    @After
    fun tearDown() {
        runCatching {
            Files.walk(tempDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun `1 and 2 network disconnect and timeout fail gracefully after bounded retries`() = runBlocking {
        val attempts = AtomicInteger(0)
        val failingTransport = object : AppleHttpTransport {
            override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
                attempts.incrementAndGet()
                throw SocketTimeoutException("Simulated connect/read timeout")
            }
        }
        val provider = AppleMusicSearchProvider(
            transport = failingTransport,
            minRequestIntervalMs = 0L,
            maxRetries = 2,
        )
        val track = LocalTrack(
            spwTrackId = "t1",
            title = "Yellow",
            artist = "Coldplay",
            album = "Parachutes",
            path = "D:\\Yellow.flac",
        )
        try {
            provider.searchForTrack(track)
            fail("超时应当抛出受控 IOException 供上层任务记录")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("timeout", ignoreCase = true))
            assertEquals("初始请求 1 次 + 重试 2 次 = 共 3 次", 3, attempts.get())
        }
    }

    @Test
    fun `5 and 6 HTTP 429 rate limit retries automatically and succeeds on subsequent attempt`() = runBlocking {
        val callCount = AtomicInteger(0)
        val sampleJson = """
            {
              "resultCount": 1,
              "results": [
                {
                  "wrapperType": "collection",
                  "collectionId": 1440857781,
                  "artistName": "Coldplay",
                  "collectionName": "Parachutes",
                  "releaseDate": "2000-07-10T07:00:00Z",
                  "artworkUrl100": "https://is1-ssl.mzstatic.com/image/thumb/Music115/v4/11/22/33/100x100bb.jpg"
                }
              ]
            }
        """.trimIndent()

        val flakyTransport = object : AppleHttpTransport {
            override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
                val n = callCount.incrementAndGet()
                return if (n <= 2) {
                    AppleHttpTransport.Response(429, ByteArray(0))
                } else {
                    AppleHttpTransport.Response(200, sampleJson.toByteArray(StandardCharsets.UTF_8))
                }
            }
        }

        val provider = AppleMusicSearchProvider(
            transport = flakyTransport,
            minRequestIntervalMs = 0L,
            maxRetries = 2,
        )
        val hits = provider.searchManual("Parachutes Coldplay")
        assertTrue(hits.isNotEmpty())
        assertEquals("1440857781", hits.first().appleAlbumId)
        assertEquals("Parachutes", hits.first().albumName)
    }

    @Test
    fun `5 malformed API JSON throws clean IOException without uncaught crash`() = runBlocking {
        val brokenJsonTransport = object : AppleHttpTransport {
            override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response =
                AppleHttpTransport.Response(200, "<html>502 Bad Gateway Not JSON</html>".toByteArray())
        }
        val provider = AppleMusicSearchProvider(
            transport = brokenJsonTransport,
            minRequestIntervalMs = 0L,
            maxRetries = 0,
        )
        try {
            provider.searchManual("Broken Query")
            fail("非法 JSON 应抛出受控 IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("JSON"))
        }
    }

    @Test
    fun `3 artwork downloader falls back from 3000px 404 to 1200px valid image`() = runBlocking {
        val valid1200Bytes = createValidJpegBytes(256, 256, Color(0x22, 0x88, 0xDD))
        val transport = object : AppleHttpTransport {
            override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
                return if (url.contains("3000x3000bb")) {
                    AppleHttpTransport.Response(404, ByteArray(0))
                } else {
                    AppleHttpTransport.Response(200, valid1200Bytes)
                }
            }
        }
        val downloader = ArtworkDownloader(
            temporaryDir = tempDir,
            transport = transport,
            maxRetriesPerUrl = 1,
        )
        val candidate = MatchCandidate(
            appleAlbumId = "999",
            albumName = "Fallback Test Album",
            artistName = "Test Artist",
            rawArtworkUrl = "https://is2-ssl.mzstatic.com/image/thumb/Music122/v4/ab/cd/ef/100x100bb.jpg",
        )
        val downloaded = downloader.downloadCandidateArtwork(candidate, ArtworkQuality.ULTRA_3000)
        assertTrue(downloaded.resolvedUrl.contains("1200x1200bb.jpg"))
        assertEquals(256, downloaded.validated.width)
        assertEquals("image/jpeg", downloaded.validated.mimeType)
    }

    @Test
    fun `4 corrupted image bytes and unsupported GIF format are strictly rejected`() {
        // 截断损坏的 PNG 头 + 随机垃圾数据
        val corruptedPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A,
        )
        try {
            ImageProcessor.validateAndProcess(corruptedPng)
            fail("损坏的 PNG 必须被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.isNotBlank())
        }

        // 不支持的 GIF89a 格式
        val unsupportedGif = "GIF89a12345678901234567890".toByteArray(StandardCharsets.US_ASCII)
        try {
            ImageProcessor.validateAndProcess(unsupportedGif)
            fail("不支持的 GIF 格式必须被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("不支持的图片格式"))
        }
    }

    @Test
    fun `7 CJK fallback merges JP original when TW only returns compilation`() = runBlocking {
        fun albumJson(id: Long, album: String, artist: String): String = """
            {
              "resultCount": 1,
              "results": [
                {
                  "wrapperType": "collection",
                  "collectionType": "Album",
                  "collectionId": $id,
                  "artistName": "$artist",
                  "collectionName": "$album",
                  "releaseDate": "2007-08-13T07:00:00Z",
                  "trackCount": 25,
                  "artworkUrl100": "https://is1-ssl.mzstatic.com/image/thumb/Music116/v4/bd/70/48/100x100bb.jpg"
                }
              ]
            }
        """.trimIndent()

        val transport = object : AppleHttpTransport {
            override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
                val country = Regex("""[?&]country=([a-z]+)""").find(url)?.groupValues?.get(1).orEmpty()
                val body = when (country) {
                    "tw" -> albumJson(1624051140L, "不能説的秘密 (Original Soundtrack)", "群星")
                    "jp" -> albumJson(1721457659L, "不能說的秘密電影原聲帶", "Jay Chou")
                    else -> """{"resultCount":0,"results":[]}"""
                }
                return AppleHttpTransport.Response(200, body.toByteArray(StandardCharsets.UTF_8))
            }
        }

        val provider = AppleMusicSearchProvider(
            transport = transport,
            minRequestIntervalMs = 0L,
            maxRetries = 0,
        )
        val track = LocalTrack(
            spwTrackId = "angel",
            title = "Angel",
            artist = "不能说的秘密",
            album = "不能说的秘密 电影原声带",
            albumArtist = "不能说的秘密",
            path = "D:\\Music\\Angel.flac",
            durationMs = 113_747L,
            year = 2007,
        )

        val hits = provider.searchForTrack(track, limit = 10)
        assertTrue(
            "CN 为空时应回退并保留 JP 正确原声专辑，实际: ${hits.map { it.appleAlbumId to it.albumName }}",
            hits.any { it.appleAlbumId == "1721457659" },
        )
        assertTrue(
            "TW 群星编译盘也应保留用于对比评分",
            hits.any { it.appleAlbumId == "1624051140" },
        )
    }

    @Test
    fun `8 HTTP 403 trips a cooldown and does not retry or hammer`() = runBlocking {
        val calls = AtomicInteger(0)
        val transport = object : AppleHttpTransport {
            override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): AppleHttpTransport.Response {
                calls.incrementAndGet()
                return AppleHttpTransport.Response(403, ByteArray(0))
            }
        }
        val provider = AppleMusicSearchProvider(
            transport = transport,
            minRequestIntervalMs = 0L,
            maxRetries = 3,
        )

        try {
            provider.searchManual("周杰伦")
            fail("403 应抛出受控异常")
        } catch (expected: IOException) {
            assertTrue(
                "403 应明确提示风控冷却，实际: ${expected.message}",
                expected.message.orEmpty().contains("403") || expected.message.orEmpty().contains("冷却"),
            )
        }
        val afterFirst = calls.get()
        assertEquals("403 不应重试，只发一次请求", 1, afterFirst)

        try {
            provider.searchManual("周杰伦")
            fail("冷却期内再次搜索应快速失败")
        } catch (expected: IOException) {
            assertTrue(
                "冷却期错误应说明剩余时间，实际: ${expected.message}",
                expected.message.orEmpty().contains("冷却"),
            )
        }
        assertEquals("冷却期内不得再发请求", afterFirst, calls.get())
    }

    private fun createValidJpegBytes(w: Int, h: Int, color: Color): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = color
            g.fillRect(0, 0, w, h)
        } finally {
            g.dispose()
        }
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "jpg", out)
        img.flush()
        return out.toByteArray()
    }
}

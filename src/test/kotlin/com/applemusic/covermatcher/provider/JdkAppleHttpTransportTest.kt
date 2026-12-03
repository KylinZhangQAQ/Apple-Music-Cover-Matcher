package com.applemusic.covermatcher.provider

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

/**
 * 针对真实 HttpURLConnection 传输实现的本地回环冒烟测试。
 *
 * 说明：宿主运行时没有 java.net.http，因此生产实现必须只依赖 java.base；
 * 本测试不依赖 java.net.http，也不访问外网。
 */
class JdkAppleHttpTransportTest {

    private lateinit var server: ServerSocket
    private var serverThread: Thread? = null

    @Before
    fun setUp() {
        server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
        serverThread?.join(2_000)
    }

    @Test
    fun `gzip response is decoded and status headers are preserved`() {
        val payload = """{"resultCount":1,"results":[]}""".toByteArray(StandardCharsets.UTF_8)
        val gzipped = gzip(payload)
        respondOnce(
            status = "200 OK",
            body = gzipped,
            headers = mapOf("Content-Encoding" to "gzip", "Content-Type" to "application/json"),
        )

        val response = JdkAppleHttpTransport(connectTimeoutMs = 5_000)
            .get("http://127.0.0.1:${server.localPort}/search", timeoutMs = 5_000)

        assertEquals(200, response.statusCode)
        assertEquals(String(payload, StandardCharsets.UTF_8), String(response.body, StandardCharsets.UTF_8))
        assertTrue(
            "Content-Encoding 响应头应被保留",
            response.headers.entries.any { it.key.equals("Content-Encoding", ignoreCase = true) },
        )
    }

    @Test
    fun `non-2xx response body is read from error stream`() {
        respondOnce(
            status = "404 Not Found",
            body = "missing".toByteArray(StandardCharsets.UTF_8),
            headers = mapOf("Content-Type" to "text/plain"),
        )

        val response = JdkAppleHttpTransport(connectTimeoutMs = 5_000)
            .get("http://127.0.0.1:${server.localPort}/not-found", timeoutMs = 5_000)

        assertEquals(404, response.statusCode)
        assertEquals("missing", String(response.body, StandardCharsets.UTF_8))
    }

    private fun respondOnce(status: String, body: ByteArray, headers: Map<String, String>) {
        serverThread = thread(name = "am-cover-http-test-server", isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader(StandardCharsets.ISO_8859_1)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val output = socket.getOutputStream()
                    val headerText = buildString {
                        append("HTTP/1.1 ").append(status).append("\r\n")
                        for ((name, value) in headers) {
                            append(name).append(": ").append(value).append("\r\n")
                        }
                        append("Content-Length: ").append(body.size).append("\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    output.write(headerText.toByteArray(StandardCharsets.ISO_8859_1))
                    output.write(body)
                    output.flush()
                }
            }
        }
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(bytes) }
        return output.toByteArray()
    }
}

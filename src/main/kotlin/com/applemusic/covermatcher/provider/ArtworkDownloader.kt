package com.applemusic.covermatcher.provider

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.ArtworkQuality
import com.applemusic.covermatcher.domain.MatchCandidate
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/**
 * Apple Music 封面下载器。
 *
 * 严格遵守安全规范：
 * 1. 先下载写入 temporary 临时文件，绝不直接覆盖正式封面文件；
 * 2. 下载后执行 ImageProcessor 魔数、像素解码、尺寸与 SHA-256 完整性校验；
 * 3. 支持分辨率自动降级回退（3000 -> 1200 -> 600）与失败自动重试；
 * 4. 同一 URL 并发锁，防止重复并发下载。
 */
class ArtworkDownloader(
    private val temporaryDir: Path,
    private val transport: AppleHttpTransport = JdkAppleHttpTransport(),
    private val logger: PluginLogger? = null,
    private val maxRetriesPerUrl: Int = 2,
    private val allowLoopbackForTests: Boolean = false,
) {
    data class DownloadedArtwork(
        val validated: ImageProcessor.ValidatedImage,
        val resolvedUrl: String,
    )

    private val urlLocks = ConcurrentHashMap<String, Any>()

    init {
        runCatching { Files.createDirectories(temporaryDir) }
    }

    /**
     * 按首选清晰度下载并校验候选封面（若高分辨率节点不可用，自动尝试次一级分辨率）。
     */
    suspend fun downloadCandidateArtwork(
        candidate: MatchCandidate,
        preferredQuality: ArtworkQuality = ArtworkQuality.HD_1200,
    ): DownloadedArtwork {
        val qualityFallbacks = when (preferredQuality) {
            ArtworkQuality.ULTRA_3000 -> listOf(
                ArtworkQuality.ULTRA_3000,
                ArtworkQuality.HD_1200,
                ArtworkQuality.STANDARD_600,
            )
            ArtworkQuality.HD_1200 -> listOf(
                ArtworkQuality.HD_1200,
                ArtworkQuality.STANDARD_600,
            )
            ArtworkQuality.STANDARD_600 -> listOf(
                ArtworkQuality.STANDARD_600,
            )
        }

        val candidateUrls = qualityFallbacks
            .map { candidate.artworkUrlForQuality(it) }
            .filter(String::isNotBlank)
            .distinct()

        require(candidateUrls.isNotEmpty()) { "候选结果不包含有效的封面图片 URL" }

        var lastException: Throwable? = null
        for (url in candidateUrls) {
            coroutineContext.ensureActive()
            try {
                return downloadVerifiedUrl(url)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (error: Throwable) {
                coroutineContext.ensureActive()
                lastException = error
                logger?.warn("ArtworkDownloader", "尝试下载封面尺寸失败 ($url): ${error.message}")
            }
        }
        throw IOException("封面下载失败: ${lastException?.message ?: "所有尺寸节点均不可用"}", lastException)
    }

    /**
     * 下载指定尺寸预览图（仅保存在内存或临时目录，绝不修改生效封面映射）。
     */
    suspend fun downloadPreviewBytes(url: String): ImageProcessor.ValidatedImage =
        downloadVerifiedUrl(url).validated

    suspend fun downloadVerifiedUrl(url: String): DownloadedArtwork {
        validateAllowedArtworkUrl(url)
        var lastError: Throwable? = null

        for (attempt in 0..maxRetriesPerUrl) {
            coroutineContext.ensureActive()
            val lock = urlLocks.computeIfAbsent(url) { Any() }
            try {
                val validated = synchronized(lock) {
                    fetchToTempAndValidateBlocking(url)
                }
                return DownloadedArtwork(validated = validated, resolvedUrl = url)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (error: Throwable) {
                coroutineContext.ensureActive()
                lastError = error
                // 若是图片内容格式错误（如非 JPEG/PNG），不再盲目同地址重试
                if (error is IllegalArgumentException && attempt >= 1) break
                if (attempt < maxRetriesPerUrl) {
                    val backoff = 400L * (1L shl attempt)
                    logger?.warn("ArtworkDownloader", "封面下载重试 (${attempt + 1}/$maxRetriesPerUrl): $url -> ${error.message}")
                    delay(backoff)
                }
            } finally {
                urlLocks.remove(url, lock)
            }
        }
        throw IOException("下载封面失败 ($url): ${lastError?.message}", lastError)
    }

    private fun fetchToTempAndValidateBlocking(url: String): ImageProcessor.ValidatedImage {
        Files.createDirectories(temporaryDir)
        val tempFile = Files.createTempFile(temporaryDir, "cover-dl-", ".part")
        try {
            val response = transport.get(
                url = url,
                headers = mapOf("Accept" to "image/jpeg, image/png"),
                timeoutMs = 15_000L,
            )
            if (response.statusCode !in 200..299) {
                throw IOException("封面服务器返回 HTTP ${response.statusCode}")
            }
            require(response.body.isNotEmpty()) { "下载到的封面内容为空" }
            require(response.body.size <= ImageProcessor.MAX_IMAGE_BYTES) { "下载封面超过 20 MiB 限制" }

            // 先完整落盘到临时文件再执行校验
            Files.write(tempFile, response.body)
            return ImageProcessor.validateAndProcess(tempFile)
        } finally {
            runCatching { Files.deleteIfExists(tempFile) }
        }
    }

    private fun validateAllowedArtworkUrl(url: String) {
        val uri = runCatching { URI.create(url.trim()) }.getOrElse {
            throw IllegalArgumentException("封面 URL 格式非法: $url", it)
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        require(!host.isNullOrBlank() && uri.userInfo == null) { "封面 URL 缺少有效主机名" }

        if (allowLoopbackForTests && (host == "127.0.0.1" || host == "localhost")) {
            require(scheme == "http" || scheme == "https") { "测试封面地址协议无效" }
            return
        }

        require(scheme == "https") { "正式环境仅允许 HTTPS 安全协议下载封面" }
        val allowed = host.endsWith(".mzstatic.com") || host.endsWith(".apple.com") || host == "mzstatic.com"
        require(allowed) { "不受信任的封面域名: $host（仅允许 Apple 官方 CDN）" }
    }
}

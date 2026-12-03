package com.applemusic.covermatcher.provider

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

/**
 * 封面图片格式校验、尺寸检测、哈希去重指纹计算与缩略图生成器。
 *
 * 仅允许合法的 JPEG / PNG 图片进入正式封面目录，损坏图片或不支持格式将抛出明确可读异常。
 */
object ImageProcessor {

    const val MAX_IMAGE_BYTES: Int = 20 * 1024 * 1024 // 20 MiB
    const val MAX_PIXELS: Long = 25_000_000L // 2500 万像素上限 (例如 5000x5000)
    private const val THUMBNAIL_MAX_EDGE: Int = 240

    data class ValidatedImage(
        val bytes: ByteArray,
        val sha256: String,
        val mimeType: String,
        val extension: String,
        val width: Int,
        val height: Int,
        val thumbnailBytes: ByteArray,
    )

    fun validateAndProcess(path: Path): ValidatedImage {
        require(Files.isRegularFile(path)) { "封面文件不存在: $path" }
        val size = Files.size(path)
        require(size > 16L) { "封面图片文件为空或已损坏（字节数过小: $size）" }
        require(size <= MAX_IMAGE_BYTES.toLong()) { "封面图片超过最大限制 20 MiB（当前 ${size / 1024} KiB）" }
        val bytes = Files.readAllBytes(path)
        return validateAndProcess(bytes)
    }

    fun validateAndProcess(bytes: ByteArray): ValidatedImage {
        require(bytes.size > 16) { "封面图片数据为空或已截断" }
        require(bytes.size <= MAX_IMAGE_BYTES) { "封面图片超过最大限制 20 MiB" }

        val detectedFormat = sniffMagicHeader(bytes)
            ?: throw IllegalArgumentException("不支持的图片格式，仅支持有效的 JPEG 或 PNG 图片")

        return MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { inputStream ->
            val reader = ImageIO.getImageReaders(inputStream).asSequence().firstOrNull()
                ?: throw IllegalArgumentException("无法识别图片编码结构，图片可能已损坏")
            try {
                reader.input = inputStream
                val formatLower = reader.formatName.lowercase()
                val (mimeType, ext) = when (formatLower) {
                    "jpeg", "jpg" -> "image/jpeg" to "jpg"
                    "png" -> "image/png" to "png"
                    else -> throw IllegalArgumentException("不支持的图片格式 ($formatLower)，仅支持 JPEG 或 PNG")
                }
                check(ext == detectedFormat) { "图片文件头与实际编码不一致，疑似损坏数据" }

                val (width, height) = runCatching {
                    reader.getWidth(0) to reader.getHeight(0)
                }.getOrElse { cause ->
                    throw IllegalArgumentException("封面图片文件头或尺寸元数据已损坏: ${cause.message}", cause)
                }
                require(width >= 32 && height >= 32) { "封面图片尺寸过小 (${width}×${height})，至少需要 32×32 像素" }
                require(width.toLong() * height.toLong() <= MAX_PIXELS) {
                    "封面图片像素尺寸过大 (${width}×${height})，最高支持 2500 万像素"
                }

                // 完整解码第一帧以确认压缩数据流未截断损坏
                val decoded: BufferedImage = runCatching {
                    reader.read(0)
                }.getOrElse { cause ->
                    throw IllegalArgumentException("封面图片像素流已损坏，无法完整解码: ${cause.message}", cause)
                } ?: throw IllegalArgumentException("封面图片解码结果为空")

                try {
                    val sha256 = sha256Hex(bytes)
                    val thumb = createThumbnailPng(decoded)
                    ValidatedImage(
                        bytes = bytes,
                        sha256 = sha256,
                        mimeType = mimeType,
                        extension = ext,
                        width = width,
                        height = height,
                        thumbnailBytes = thumb,
                    )
                } finally {
                    decoded.flush()
                }
            } finally {
                reader.dispose()
            }
        }
    }

    fun sha256Hex(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun sniffMagicHeader(bytes: ByteArray): String? {
        // JPEG: FF D8 FF
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "jpg"
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        ) {
            return "png"
        }
        return null
    }

    private fun createThumbnailPng(source: BufferedImage): ByteArray {
        val maxEdge = maxOf(source.width, source.height)
        val scale = (THUMBNAIL_MAX_EDGE.toDouble() / maxEdge.toDouble()).coerceAtMost(1.0)
        val targetW = (source.width * scale).toInt().coerceAtLeast(1)
        val targetH = (source.height * scale).toInt().coerceAtLeast(1)

        val thumb = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_ARGB)
        val g = thumb.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(source, 0, 0, targetW, targetH, null)
        } finally {
            g.dispose()
        }
        val out = ByteArrayOutputStream(16 * 1024)
        ImageIO.write(thumb, "png", out)
        thumb.flush()
        return out.toByteArray()
    }
}

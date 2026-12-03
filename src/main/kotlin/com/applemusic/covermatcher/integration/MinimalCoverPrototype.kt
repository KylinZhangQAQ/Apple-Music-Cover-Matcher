package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.awt.Color
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/**
 * 第二阶段：最小化封面替换验证组件。
 *
 * 只执行三个核心验证动作：
 * 1. 读取当前播放歌曲（WorkshopApi.playback.getCurrentMediaItem）。
 * 2. 从插件数据目录准备/加载固定测试图片（covers/test/minimal-verify-cover.png）。
 * 3. 通过 SpwCoverDisplayAdapter 让 SPW 主播放界面针对绑定歌曲优先显示该图片，未绑定歌曲回退原始封面，关闭后恢复。
 */
class MinimalCoverPrototype(
    private val pluginDataRoot: Path,
    private val spwVersion: String,
    private val logger: PluginLogger,
    private val matchedSongPredicate: (trackId: String?, songPath: String?) -> Boolean = { _, _ -> true },
) : AutoCloseable {

    val testCoverPath: Path = pluginDataRoot.resolve("covers/test/minimal-verify-cover.png")

    val displayAdapter = SpwCoverDisplayAdapter(
        spwVersion = spwVersion,
        cacheDir = pluginDataRoot.resolve("cache"),
        logger = logger,
        resolver = { trackId, songPath ->
            if (matchedSongPredicate(trackId, songPath) && Files.isRegularFile(testCoverPath)) {
                testCoverPath
            } else {
                null
            }
        },
    )

    fun start(): MediaItem? {
        ensureFixedTestImage()
        displayAdapter.install()
        val current = readCurrentPlayingTrack()
        displayAdapter.onTrackChanged(current)
        logger.info(
            "MinimalPrototype",
            "最小化封面验证已启动: 当前歌曲=${current?.title ?: "<无>"} (${current?.path ?: ""}), 测试封面=$testCoverPath",
        )
        return current
    }

    fun readCurrentPlayingTrack(): MediaItem? {
        if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ)) {
            logger.warn("MinimalPrototype", "缺少 LIBRARY_READ 权限，无法读取当前歌曲")
            return null
        }
        return WorkshopApi.playback.getCurrentMediaItem()
    }

    fun ensureFixedTestImage(primaryArgb: Int = TEST_COVER_SIGNATURE_RGB): Path {
        if (Files.isRegularFile(testCoverPath) && Files.size(testCoverPath) > 64) {
            return testCoverPath
        }
        Files.createDirectories(testCoverPath.parent)
        val image = BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val baseColor = Color(primaryArgb, true)
            g.paint = GradientPaint(0f, 0f, baseColor, 512f, 512f, baseColor.darker())
            g.fillRect(0, 0, 512, 512)
            // Keep center 128x128 solid signature color so automated pixel tests can assert exact RGB deterministically
            g.color = baseColor
            g.fillRect(192, 192, 128, 128)
        } finally {
            g.dispose()
        }
        val temp = testCoverPath.resolveSibling("minimal-verify-cover.png.tmp")
        Files.newOutputStream(temp).use { out ->
            check(ImageIO.write(image, "png", out)) { "写入测试封面 PNG 失败" }
        }
        image.flush()
        Files.move(temp, testCoverPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        return testCoverPath
    }

    override fun close() {
        displayAdapter.close()
    }

    companion object {
        const val TEST_COVER_SIGNATURE_RGB: Int = 0xFFFA2D48.toInt() // Apple Music Signature Crimson
    }
}

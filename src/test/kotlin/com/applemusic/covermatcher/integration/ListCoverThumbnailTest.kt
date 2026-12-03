package com.applemusic.covermatcher.integration

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.testkit.SimulatedSpwHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

class ListCoverThumbnailTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `list thumbnail decode scales accurately, caches repeated lookups, and clears on invalidate`() {
        val root = tempFolder.newFolder("list-thumb-test").toPath()
        val logger = PluginLogger(root.resolve("logs"))
        val coverPath = createTestJpeg(root.resolve("cover-1200.jpg"), 1200, 1200, Color(220, 48, 82))

        val adapter = SpwCoverDisplayAdapter(
            spwVersion = "1.19.3",
            cacheDir = root.resolve("cache"),
            logger = logger,
            resolver = SpwCoverDisplayAdapter.CoverPathResolver { _, _ -> coverPath },
        )

        val thumb192a = adapter.decodeListThumbnail(coverPath, 192)
        assertNotNull(thumb192a)
        assertEquals(192, thumb192a!!.width)
        assertEquals(192, thumb192a.height)

        val thumb192b = adapter.decodeListThumbnail(coverPath, 192)
        assertSame("同路径同尺寸应命中列表缩略图内存缓存", thumb192a, thumb192b)

        val thumb384 = adapter.decodeListThumbnail(coverPath, 384)
        assertNotNull(thumb384)
        assertEquals(384, thumb384!!.width)
        assertEquals(384, thumb384.height)

        val beforeRevision = adapter.liveCoverRevision
        adapter.invalidateCoverCache()
        assertTrue("invalidateCoverCache 应递增 liveCoverRevision 触发列表重组刷新", adapter.liveCoverRevision > beforeRevision)

        val thumb192AfterClear = adapter.decodeListThumbnail(coverPath, 192)
        assertNotNull(thumb192AfterClear)
        assertEquals(192, thumb192AfterClear!!.width)

        val missing = adapter.decodeListThumbnail(root.resolve("missing.jpg"), 192)
        assertNull(missing)

        adapter.close()
    }

    @Test
    fun `compatibility report remains safe when AudioCoverImage is absent in pure API environment`() {
        val root = tempFolder.newFolder("list-discover-test").toPath()
        val host = SimulatedSpwHost(root.resolve("spw-config")).also { it.installAsGlobalInstance() }
        val logger = PluginLogger(root.resolve("logs"))
        val targets = SpwHostCoverTargets.discover(
            spwVersion = "1.19.3-test",
            cacheFile = root.resolve("cache/host-cover-targets.properties"),
            logger = logger,
        )
        assertTrue("纯测试环境下无 AudioCoverImage 时应安全返回空列表", targets.listCoverCallSites.isEmpty())
        assertTrue("TagParser 核心 Hook 仍应正常发现", targets.tagParserReadImage != null)
        assertNotNull(host)
    }

    @Test
    fun `defaultMask resolution handles TrackItem defaultMask 16, AlbumCover defaultMask 0, and corrupt files safely`() {
        // TrackItem passes defaultMask = 16 (contentScale omitted, modifier provided)
        assertEquals("TrackItem", SpwCoverDisplayAdapter.classifyCoverRenderCategory(16))
        assertEquals(ContentScale.Fit, SpwCoverDisplayAdapter.resolveOriginalContentScale(null, 16))
        assertEquals(ContentScale.Crop, SpwCoverDisplayAdapter.resolveCustomContentScale(null, 16))
        assertSame(Modifier, SpwCoverDisplayAdapter.resolveModifier(null, 8))

        // AlbumCover / AlbumContentScreen passes defaultMask = 0 with explicit ContentScale.Crop
        assertEquals("AlbumOrDetail", SpwCoverDisplayAdapter.classifyCoverRenderCategory(0))
        assertEquals(ContentScale.Crop, SpwCoverDisplayAdapter.resolveOriginalContentScale(ContentScale.Crop, 0))
        assertEquals(ContentScale.Crop, SpwCoverDisplayAdapter.resolveCustomContentScale(ContentScale.Crop, 0))

        // Size extraction & clamping
        assertEquals(160, SpwCoverDisplayAdapter.resolveRequestedDecodeSizePx("Size(width=Pixels(px=128), height=Pixels(px=128))", 16))
        assertEquals(512, SpwCoverDisplayAdapter.resolveRequestedDecodeSizePx("Size(width=Pixels(px=1024), height=Pixels(px=1024))", 0))
        assertEquals(160, SpwCoverDisplayAdapter.resolveRequestedDecodeSizePx("Size(width=Undefined, height=Undefined)", 16))
        assertEquals(384, SpwCoverDisplayAdapter.resolveRequestedDecodeSizePx("Size(width=Undefined, height=Undefined)", 0))

        // Corrupt cover file returns null cleanly without throwing
        val root = tempFolder.newFolder("corrupt-cover-test").toPath()
        val corruptFile = root.resolve("corrupt.jpg")
        Files.write(corruptFile, byteArrayOf(0x00, 0x01, 0x02, 0x03))
        val adapter = SpwCoverDisplayAdapter(
            spwVersion = "1.19.3",
            cacheDir = root.resolve("cache"),
            logger = PluginLogger(root.resolve("logs")),
            resolver = SpwCoverDisplayAdapter.CoverPathResolver { _, _ -> corruptFile },
        )
        assertNull("损坏的图片文件应安全返回 null 回退宿主原始封面", adapter.decodeListThumbnail(corruptFile, 160))
        adapter.close()
    }

    @Test
    fun `discover excludes readImageToByteArrayOrThrow and repeated install-close cycles remain clean`() {
        val root = tempFolder.newFolder("lifecycle-cycles-test").toPath()
        val host = SimulatedSpwHost(root.resolve("spw-config")).also { it.installAsGlobalInstance() }
        val logger = PluginLogger(root.resolve("logs"))
        val targets = SpwHostCoverTargets.discover(
            spwVersion = "1.19.3-test",
            cacheFile = root.resolve("cache/host-cover-targets.properties"),
            logger = logger,
        )
        assertTrue(
            "不得拦截 readImageToByteArrayOrThrow 以避免污染或破坏宿主 shared_cover 磁盘缓存",
            targets.tagParserReadImageBytes.none { it.name.contains("OrThrow", ignoreCase = true) },
        )

        val coverPath = createTestJpeg(root.resolve("cycle-cover.jpg"), 600, 600, Color(40, 120, 220))
        val adapter = SpwCoverDisplayAdapter(
            spwVersion = "1.19.3-test",
            cacheDir = root.resolve("cache"),
            logger = logger,
            resolver = SpwCoverDisplayAdapter.CoverPathResolver { _, _ -> coverPath },
        )

        repeat(3) {
            adapter.install()
            assertTrue("第 ${it + 1} 轮启用后应处于已安装状态", adapter.isInstalled())
            assertNotNull(adapter.decodeListThumbnail(coverPath, 160))
            adapter.close()
            assertTrue("第 ${it + 1} 轮关闭后应彻底卸载", !adapter.isInstalled())
        }
        assertNotNull(host)
    }

    private fun createTestJpeg(path: Path, width: Int, height: Int, color: Color): Path {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = color
            g.fillRect(0, 0, width, height)
        } finally {
            g.dispose()
        }
        ImageIO.write(img, "jpg", path.toFile())
        img.flush()
        return path
    }
}

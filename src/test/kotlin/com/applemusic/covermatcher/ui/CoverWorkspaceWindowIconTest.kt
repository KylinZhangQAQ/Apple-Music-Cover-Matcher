package com.applemusic.covermatcher.ui

import com.applemusic.covermatcher.integration.SpwCaptionBarEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage

class CoverWorkspaceWindowIconTest {

    @Test
    fun `caption bar vector icon scales linearly and stays optically centered across Windows DPI levels`() {
        val dpiScenarios = listOf(1.0f, 1.25f, 1.5f, 2.0f)
        val base = SpwCaptionBarEntry.computePixelMetrics(1.0f)
        val baseAspect = base.glyphWidthPx / base.glyphHeightPx

        assertEquals(18.0f, base.containerPx, 0.001f)
        assertEquals(0xFFFA2D48.toInt(), SpwCaptionBarEntry.CAPTION_ICON_COLOR.value.shr(32).toInt())

        dpiScenarios.forEach { density ->
            val m = SpwCaptionBarEntry.computePixelMetrics(density)
            assertEquals(18.0f * density, m.containerPx, 0.001f)
            assertEquals(m.containerPx * 0.5f, m.centerX, 0.01f)
            assertEquals(m.containerPx * 0.5f, m.centerY, 0.01f)
            assertEquals(baseAspect, m.glyphWidthPx / m.glyphHeightPx, 0.0001f)
            assertTrue("Glyph must stay inside container at density=$density", m.glyphWidthPx < m.containerPx)
            assertTrue("Glyph must stay inside container at density=$density", m.glyphHeightPx < m.containerPx)
        }
    }

    @Test
    fun `workspace window icons cover Windows titlebar and taskbar DPI sizes with crimson badge and white glyph`() {
        val icons = CoverWorkspaceWindowManager.createWorkspaceWindowIcons()
        val expectedSizes = listOf(16, 20, 24, 32, 48, 64, 128, 256)
        assertEquals(expectedSizes, icons.map { it.width })
        assertEquals(expectedSizes, icons.map { it.height })

        val crimson = Color(0xFA, 0x2D, 0x48)
        icons.forEach { img ->
            assertEquals(BufferedImage.TYPE_INT_ARGB, img.type)
            // 圆角外侧像素应保持透明
            val cornerAlpha = (img.getRGB(0, 0) ushr 24) and 0xFF
            assertTrue("Expected transparent corner for ${img.width}px icon, got alpha=$cornerAlpha", cornerAlpha < 64)

            var crimsonPixels = 0
            var whitePixels = 0
            for (y in 0 until img.height) {
                for (x in 0 until img.width) {
                    val argb = img.getRGB(x, y)
                    val a = (argb ushr 24) and 0xFF
                    if (a < 200) continue
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    if (kotlin.math.abs(r - crimson.red) <= 12 &&
                        kotlin.math.abs(g - crimson.green) <= 12 &&
                        kotlin.math.abs(b - crimson.blue) <= 12
                    ) {
                        crimsonPixels++
                    } else if (r >= 235 && g >= 235 && b >= 235) {
                        whitePixels++
                    }
                }
            }
            assertTrue("Expected crimson badge pixels in ${img.width}px icon", crimsonPixels > 0)
            assertTrue("Expected white note glyph pixels in ${img.width}px icon", whitePixels > 0)
        }
    }

    @Test
    fun `restoreFromIconifiedState clears ICONIFIED bit while preserving MAXIMIZED_BOTH state`() {
        val normal = javax.swing.JFrame.NORMAL
        val iconified = javax.swing.JFrame.ICONIFIED
        val maximized = javax.swing.JFrame.MAXIMIZED_BOTH
        val maximizedAndIconified = maximized or iconified

        assertEquals(normal, CoverWorkspaceWindowManager.restoreFromIconifiedState(normal))
        assertEquals(normal, CoverWorkspaceWindowManager.restoreFromIconifiedState(iconified))
        assertEquals(maximized, CoverWorkspaceWindowManager.restoreFromIconifiedState(maximized))
        assertEquals(maximized, CoverWorkspaceWindowManager.restoreFromIconifiedState(maximizedAndIconified))
    }

    @Test
    fun `applyWindowIcons keeps all 8 multi-DPI icons intact across non-headless show hide reopen lifecycle`() {
        if (java.awt.GraphicsEnvironment.isHeadless()) {
            // 离线 Gradle 单测运行在 -Djava.awt.headless=true 下，此处验证图标构建结果非空且尺寸完整；
            // 真实 HWND 标题栏小图标与任务栏大图标需在桌面环境实机目视验收。
            assertEquals(8, CoverWorkspaceWindowManager.createWorkspaceWindowIcons().size)
            return
        }
        val expectedSizes = listOf(16, 20, 24, 32, 48, 64, 128, 256)
        javax.swing.SwingUtilities.invokeAndWait {
            val testFrame = javax.swing.JFrame("Window Icon Lifecycle Test")
            try {
                CoverWorkspaceWindowManager.applyWindowIcons(testFrame)
                testFrame.setSize(320, 200)
                testFrame.isVisible = true
                CoverWorkspaceWindowManager.applyWindowIcons(testFrame)
                assertEquals(expectedSizes, testFrame.iconImages.map { it.getWidth(null) })

                // 模拟 HIDE_ON_CLOSE 隐藏后重新打开
                testFrame.isVisible = false
                CoverWorkspaceWindowManager.applyWindowIcons(testFrame)
                testFrame.isVisible = true
                CoverWorkspaceWindowManager.applyWindowIcons(testFrame)
                assertEquals(expectedSizes, testFrame.iconImages.map { it.getWidth(null) })
            } finally {
                testFrame.isVisible = false
                testFrame.dispose()
            }
        }
    }
}

package com.applemusic.covermatcher.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.applemusic.covermatcher.ui.components.ActionButton
import com.applemusic.covermatcher.ui.pages.AutoMatchPage
import com.applemusic.covermatcher.ui.pages.CoverLibraryPage
import com.applemusic.covermatcher.ui.pages.CoverPreviewDialog
import com.applemusic.covermatcher.ui.pages.HomePage
import com.applemusic.covermatcher.ui.pages.ManualMatchPage
import com.applemusic.covermatcher.ui.pages.SettingsPage
import com.applemusic.covermatcher.ui.theme.AppPalette
import com.applemusic.covermatcher.ui.theme.CoverMatcherTheme
import com.applemusic.covermatcher.ui.theme.SystemThemeMonitor
import com.applemusic.covermatcher.ui.theme.ThemePreference
import com.applemusic.covermatcher.ui.theme.WindowsTitleBarTheme
import com.applemusic.covermatcher.ui.theme.resolveIsDarkTheme
import com.applemusic.covermatcher.ui.theme.resolveWindowBackgroundAwtColor
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import java.awt.BasicStroke
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.Image
import java.awt.RenderingHints
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import javax.swing.JFrame
import javax.swing.WindowConstants

@Composable
fun CoverMatcherAppShell(
    viewModel: CoverMatcherViewModel,
    systemThemeMonitor: SystemThemeMonitor = SystemThemeMonitor(logger = viewModel.logger),
    onResolvedDarkThemeChanged: (Boolean) -> Unit = {},
) {
    val activePage by viewModel.currentPage.collectAsState()
    val previewSession by viewModel.previewState.collectAsState()
    val banner by viewModel.bannerMessage.collectAsState()
    val themePref by viewModel.themePreference.collectAsState()
    val settings by viewModel.settingsStore.state.collectAsState()
    val systemIsDark by systemThemeMonitor.isSystemDark.collectAsState()

    LaunchedEffect(themePref, systemThemeMonitor) {
        if (themePref == ThemePreference.FOLLOW_SYSTEM) {
            systemThemeMonitor.refreshNow()
            while (isActive) {
                delay(1_500L)
                systemThemeMonitor.refreshNow()
            }
        }
    }

    val isDark = resolveIsDarkTheme(themePref, systemIsDark)
    LaunchedEffect(isDark) {
        onResolvedDarkThemeChanged(isDark)
    }

    CoverMatcherTheme(
        isDarkTheme = isDark,
        fontFamilyName = settings.appearanceFontFamily,
        fontScale = settings.appearanceFontScale,
    ) {
        val stateHolder = rememberSaveableStateHolder()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(AppPalette.BgMain),
        ) {
            Row(modifier = Modifier.fillMaxSize()) {
                // 左侧导航侧边栏
                Column(
                    modifier = Modifier
                        .width(210.dp)
                        .fillMaxHeight()
                        .background(AppPalette.BgCard)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(AppPalette.AppleCrimson),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("♫", color = Color.White, style = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.Bold))
                            }
                            Column {
                                Text(
                                    text = "Cover Matcher",
                                    style = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.Bold, fontSize = 14.sp),
                                    color = AppPalette.TextPrimary,
                                )
                                Text(
                                    text = "Apple Music 独立封面",
                                    style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp),
                                    color = AppPalette.TextSecondary,
                                )
                            }
                        }

                        Spacer(Modifier.height(6.dp))

                        WorkspacePage.entries.forEach { page ->
                            val selected = activePage == page
                            val bg = if (selected) AppPalette.Accent.copy(alpha = 0.16f) else Color.Transparent
                            val fg = if (selected) AppPalette.Accent else AppPalette.TextPrimary
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(bg)
                                    .clickable { viewModel.selectPage(page) }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(if (selected) AppPalette.Accent else Color.Transparent),
                                )
                                Text(
                                    text = page.title,
                                    color = fg,
                                    style = SaltTheme.textStyles.main.copy(
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                )
                            }
                        }
                    }
                }

                // 右侧分割线
                Box(Modifier.width(1.dp).fillMaxHeight().background(AppPalette.Stroke.copy(alpha = 0.5f)))

                // 主内容区域
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (banner != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(9.dp))
                                .background(AppPalette.Accent.copy(alpha = 0.14f))
                                .border(1.dp, AppPalette.Accent.copy(alpha = 0.35f), RoundedCornerShape(9.dp))
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = banner!!,
                                style = SaltTheme.textStyles.main.copy(fontSize = 13.sp),
                                color = AppPalette.TextPrimary,
                                modifier = Modifier.weight(1f).padding(end = 12.dp),
                            )
                            ActionButton("知道了", onClick = { viewModel.dismissBanner() })
                        }
                    }

                    Crossfade(
                        targetState = activePage,
                        animationSpec = tween(160),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        label = "page_transition",
                    ) { targetPage ->
                        stateHolder.SaveableStateProvider(targetPage.name) {
                            when (targetPage) {
                                WorkspacePage.HOME -> HomePage(viewModel)
                                WorkspacePage.AUTO_MATCH -> AutoMatchPage(viewModel)
                                WorkspacePage.MANUAL_MATCH -> ManualMatchPage(viewModel)
                                WorkspacePage.COVER_LIBRARY -> CoverLibraryPage(viewModel)
                                WorkspacePage.SETTINGS -> SettingsPage(viewModel)
                            }
                        }
                    }
                }
            }

            // 顶层大图预览对比模态层
            if (previewSession != null) {
                CoverPreviewDialog(session = previewSession!!, viewModel = viewModel)
            }
        }
    }
}

/**
 * 独立现代桌面窗口承载器（基于宿主共享 Skiko/ComposePanel，支持多插件并存及侧边实时对比预览）。
 */
class CoverWorkspaceWindowManager(
    private val viewModel: CoverMatcherViewModel,
    private val systemThemeMonitor: SystemThemeMonitor = SystemThemeMonitor(logger = viewModel.logger),
) : AutoCloseable {

    private var frame: JFrame? = null
    private var closed = false

    @Volatile
    private var lastResolvedDarkTheme: Boolean = resolveIsDarkTheme(
        preference = viewModel.themePreference.value,
        systemIsDark = systemThemeMonitor.isSystemDark.value,
    )

    fun open(targetPage: WorkspacePage? = null) {
        targetPage?.let { viewModel.selectPage(it) }
        systemThemeMonitor.refreshNow()
        lastResolvedDarkTheme = resolveCurrentDarkTheme()
        if (viewModel.libraryAdapter.libraryTracks.value.isEmpty()) {
            viewModel.refreshLibrary()
        }
        runOnEdt {
            if (closed) return@runOnEdt
            val existing = frame
            if (existing != null && existing.isDisplayable) {
                systemThemeMonitor.refreshNow()
                lastResolvedDarkTheme = resolveCurrentDarkTheme()
                applyWindowIcons(existing)
                existing.isVisible = true
                val restoredState = restoreFromIconifiedState(existing.extendedState)
                if (restoredState != existing.extendedState) {
                    existing.extendedState = restoredState
                }
                applyWindowIcons(existing)
                applyWindowTitleBarTheme(existing, lastResolvedDarkTheme)
                existing.toFront()
                existing.requestFocus()
                schedulePostShowIconSync(existing)
                return@runOnEdt
            }

            val initialWindowBg = resolveWindowBackgroundAwtColor(lastResolvedDarkTheme)
            val composePanel = ComposePanel().apply {
                background = initialWindowBg
                isOpaque = true
                setContent {
                    CoverMatcherAppShell(
                        viewModel = viewModel,
                        systemThemeMonitor = systemThemeMonitor,
                        onResolvedDarkThemeChanged = { isDark ->
                            lastResolvedDarkTheme = isDark
                            runOnEdt {
                                val activeFrame = frame
                                if (!closed && activeFrame != null && activeFrame.isDisplayable) {
                                    applyWindowTitleBarTheme(activeFrame, isDark)
                                }
                            }
                        },
                    )
                }
            }

            val uiScale = (viewModel.settingsStore.state.value.appearanceFontScale.coerceIn(85, 125)) / 100.0
            val newFrame = JFrame("Apple Music Cover Matcher — Salt Player 独立封面管理").apply {
                applyWindowIcons(this)
                background = initialWindowBg
                contentPane.background = initialWindowBg
                defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
                minimumSize = Dimension((940 * uiScale).toInt(), (620 * uiScale).toInt())
                size = Dimension((1160 * uiScale).toInt(), (760 * uiScale).toInt())
                setLocationRelativeTo(null)
                contentPane.add(composePanel)
                addWindowListener(object : WindowAdapter() {
                    override fun windowOpened(e: WindowEvent?) {
                        applyWindowIcons(this@apply)
                        systemThemeMonitor.refreshNow()
                        lastResolvedDarkTheme = resolveCurrentDarkTheme()
                        applyWindowTitleBarTheme(this@apply, lastResolvedDarkTheme)
                    }

                    override fun windowActivated(e: WindowEvent?) {
                        systemThemeMonitor.refreshNow()
                        val resolved = resolveCurrentDarkTheme()
                        lastResolvedDarkTheme = resolved
                        applyWindowTitleBarTheme(this@apply, resolved)
                    }

                    override fun windowDeiconified(e: WindowEvent?) {
                        applyWindowIcons(this@apply)
                        systemThemeMonitor.refreshNow()
                        val resolved = resolveCurrentDarkTheme()
                        lastResolvedDarkTheme = resolved
                        applyWindowTitleBarTheme(this@apply, resolved)
                    }

                    override fun windowClosing(e: WindowEvent?) {
                        viewModel.closePreview()
                    }
                })
                isVisible = true
            }
            frame = newFrame
            applyWindowIcons(newFrame)
            applyWindowTitleBarTheme(newFrame, lastResolvedDarkTheme)
            schedulePostShowIconSync(newFrame)
        }
    }

    override fun close() {
        closed = true
        runOnEdt {
            frame?.let {
                it.isVisible = false
                it.dispose()
            }
            frame = null
        }
    }

    private fun resolveCurrentDarkTheme(): Boolean =
        resolveIsDarkTheme(
            preference = viewModel.themePreference.value,
            systemIsDark = systemThemeMonitor.isSystemDark.value,
        )

    private fun applyWindowTitleBarTheme(targetFrame: JFrame, isDark: Boolean) {
        applyWindowBackgroundColor(targetFrame, isDark)
        WindowsTitleBarTheme.applyDarkTitleBar(
            window = targetFrame,
            isDark = isDark,
            logger = viewModel.logger,
        )
    }

    private fun applyWindowBackgroundColor(targetFrame: JFrame, isDark: Boolean) {
        val bg = resolveWindowBackgroundAwtColor(isDark)
        targetFrame.background = bg
        targetFrame.contentPane?.background = bg
        targetFrame.contentPane?.components?.forEach { child ->
            child.background = bg
        }
    }

    private fun schedulePostShowIconSync(targetFrame: JFrame) {
        EventQueue.invokeLater {
            if (!closed && frame === targetFrame && targetFrame.isDisplayable) {
                applyWindowIcons(targetFrame)
                applyWindowTitleBarTheme(targetFrame, lastResolvedDarkTheme)
            }
        }
    }

    private fun runOnEdt(block: () -> Unit) {
        if (EventQueue.isDispatchThread()) block() else EventQueue.invokeLater(block)
    }

    companion object {
        private val WINDOW_ICON_SIZES = listOf(16, 20, 24, 32, 48, 64, 128, 256)
        private val APPLE_CRIMSON_AWT = java.awt.Color(0xFA, 0x2D, 0x48)

        private val workspaceWindowIcons: List<Image> by lazy {
            createWorkspaceWindowIcons()
        }

        /**
         * 同步设置 JFrame 多分辨率图标列表；当窗口已完成 addNotify()（HWND 已创建）时，
         * setIconImages 会直接触发 WWindowPeer.updateIconImages() 向 Win32 派发 WM_SETICON
         * （同时覆盖标题栏小图标 ICON_SMALL 与任务栏大图标 ICON_BIG）。
         */
        internal fun applyWindowIcons(targetFrame: JFrame) {
            targetFrame.iconImages = workspaceWindowIcons
        }

        /**
         * 仅清除 ICONIFIED 最小化标志位，完整保留 MAXIMIZED_BOTH 等最大化状态。
         */
        internal fun restoreFromIconifiedState(currentState: Int): Int =
            if (currentState and JFrame.ICONIFIED != 0) {
                currentState and JFrame.ICONIFIED.inv()
            } else {
                currentState
            }

        /**
         * 复用左侧边栏已有的红底圆角白色双音符（♫）应用图标，生成多分辨率 AWT 窗口图标集合，
         * 覆盖 Windows 原生标题栏左上角（ICON_SMALL）与任务栏（ICON_BIG），替代 JetBrains Runtime 默认 JB 图标。
         */
        internal fun createWorkspaceWindowIcons(): List<BufferedImage> =
            WINDOW_ICON_SIZES.map { size -> renderWorkspaceWindowIcon(size) }

        internal fun renderWorkspaceWindowIcon(size: Int): BufferedImage {
            val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)

                val s = size.toDouble()
                val inset = (s * 0.04).coerceAtLeast(0.5)
                val boxSize = s - inset * 2.0
                val arc = boxSize * 0.5 // RoundRectangle2D arcWidth/arcHeight = 2 * cornerRadius (25% radius)

                g.color = APPLE_CRIMSON_AWT
                g.fill(RoundRectangle2D.Double(inset, inset, boxSize, boxSize, arc, arc))

                // 绘制居中白色双八分音符（♫）矢量图形，确保任意 DPI 与无特定符号字体环境下均清晰锐利
                g.color = java.awt.Color.WHITE
                val stemWidth = (s * 0.085).coerceAtLeast(1.3)
                g.stroke = BasicStroke(stemWidth.toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)

                val leftStemX = s * 0.39
                val rightStemX = s * 0.69
                val leftTopY = s * 0.31
                val rightTopY = s * 0.25
                val leftBottomY = s * 0.68
                val rightBottomY = s * 0.63

                // 音符竖杆
                g.draw(Path2D.Double().apply {
                    moveTo(leftStemX, leftTopY)
                    lineTo(leftStemX, leftBottomY)
                    moveTo(rightStemX, rightTopY)
                    lineTo(rightStemX, rightBottomY)
                })

                // 顶部倾斜连接横梁
                val beamThickness = (s * 0.11).coerceAtLeast(1.8)
                val beam = Path2D.Double().apply {
                    moveTo(leftStemX - stemWidth * 0.45, leftTopY)
                    lineTo(rightStemX + stemWidth * 0.45, rightTopY)
                    lineTo(rightStemX + stemWidth * 0.45, rightTopY + beamThickness)
                    lineTo(leftStemX - stemWidth * 0.45, leftTopY + beamThickness)
                    closePath()
                }
                g.fill(beam)

                // 左右椭圆符头
                val headW = s * 0.21
                val headH = s * 0.155
                g.fill(Ellipse2D.Double(leftStemX - headW + stemWidth * 0.42, leftBottomY - headH * 0.55, headW, headH))
                g.fill(Ellipse2D.Double(rightStemX - headW + stemWidth * 0.42, rightBottomY - headH * 0.55, headW, headH))
            } finally {
                g.dispose()
            }
            return image
        }
    }
}

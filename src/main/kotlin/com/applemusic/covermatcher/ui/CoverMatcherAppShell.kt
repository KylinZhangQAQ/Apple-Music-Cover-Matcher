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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
import com.applemusic.covermatcher.ui.theme.ThemePreference
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JFrame
import javax.swing.WindowConstants

@Composable
fun CoverMatcherAppShell(
    viewModel: CoverMatcherViewModel,
    hostDarkThemeSupplier: () -> Boolean = { true },
) {
    val activePage by viewModel.currentPage.collectAsState()
    val previewSession by viewModel.previewState.collectAsState()
    val banner by viewModel.bannerMessage.collectAsState()
    val themePref by viewModel.themePreference.collectAsState()
    val settings by viewModel.settingsStore.state.collectAsState()

    val isDark = when (themePref) {
        ThemePreference.DARK -> true
        ThemePreference.LIGHT -> false
        ThemePreference.FOLLOW_HOST -> hostDarkThemeSupplier()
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
    private val hostDarkThemeSupplier: () -> Boolean = { true },
) : AutoCloseable {

    private var frame: JFrame? = null
    private var closed = false

    fun open(targetPage: WorkspacePage? = null) {
        targetPage?.let { viewModel.selectPage(it) }
        if (viewModel.libraryAdapter.libraryTracks.value.isEmpty()) {
            viewModel.refreshLibrary()
        }
        runOnEdt {
            if (closed) return@runOnEdt
            val existing = frame
            if (existing != null && existing.isDisplayable) {
                existing.isVisible = true
                if (existing.extendedState and JFrame.ICONIFIED != 0) {
                    existing.extendedState = existing.extendedState and JFrame.ICONIFIED.inv()
                }
                existing.toFront()
                existing.requestFocus()
                return@runOnEdt
            }

            val composePanel = ComposePanel().apply {
                setContent {
                    CoverMatcherAppShell(
                        viewModel = viewModel,
                        hostDarkThemeSupplier = hostDarkThemeSupplier,
                    )
                }
            }

            val uiScale = (viewModel.settingsStore.state.value.appearanceFontScale.coerceIn(85, 125)) / 100.0
            val newFrame = JFrame("Apple Music Cover Matcher — Salt Player 独立封面管理").apply {
                defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
                minimumSize = Dimension((940 * uiScale).toInt(), (620 * uiScale).toInt())
                size = Dimension((1160 * uiScale).toInt(), (760 * uiScale).toInt())
                setLocationRelativeTo(null)
                contentPane.add(composePanel)
                addWindowListener(object : WindowAdapter() {
                    override fun windowClosing(e: WindowEvent?) {
                        viewModel.closePreview()
                    }
                })
                isVisible = true
            }
            frame = newFrame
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

    private fun runOnEdt(block: () -> Unit) {
        if (EventQueue.isDispatchThread()) block() else EventQueue.invokeLater(block)
    }
}

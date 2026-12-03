package com.applemusic.covermatcher.ui.theme

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import com.moriafly.salt.ui.SaltConfigs
import com.moriafly.salt.ui.SaltTheme

enum class ThemePreference(val label: String) {
    FOLLOW_HOST("跟随宿主"),
    DARK("深色模式"),
    LIGHT("浅色模式"),
}

object AppPalette {
    val AppleCrimson = Color(0xFFFA2D48)
    val SuccessGreen = Color(0xFF2EAD65)
    val WarningAmber = Color(0xFFE69900)
    val DangerRed = Color(0xFFE04646)

    val BgMain: Color @Composable get() = SaltTheme.colors.background
    val BgCard: Color @Composable get() = SaltTheme.colors.subBackground
    val TextPrimary: Color @Composable get() = SaltTheme.colors.text
    val TextSecondary: Color @Composable get() = SaltTheme.colors.subText
    val Stroke: Color @Composable get() = SaltTheme.colors.stroke
    val Accent: Color @Composable get() = SaltTheme.colors.highlight
}

/**
 * 全局主题：在 Salt UI 默认主题之上叠加 updatemod 风格的界面字体与字号缩放。
 *
 * - fontFamilyName 为空：使用 Salt UI/宿主默认字体；
 * - 非空：通过 Compose Desktop 的系统字体族 API 应用（无需复制字体文件）；
 * - fontScale：85–125%，通过 LocalDensity 同时缩放文字与 dp 布局，保持相对比例。
 */
@OptIn(ExperimentalTextApi::class)
@Composable
fun CoverMatcherTheme(
    isDarkTheme: Boolean,
    fontFamilyName: String = "",
    fontScale: Int = 100,
    content: @Composable () -> Unit,
) {
    SaltTheme(configs = SaltConfigs.default(isDarkTheme = isDarkTheme)) {
        val baseStyles = SaltTheme.textStyles
        val family = fontFamilyName.trim()
            .takeIf(String::isNotEmpty)
            ?.let { runCatching { FontFamily(it) }.getOrNull() }
        val styledTextStyles = if (family == null) {
            baseStyles
        } else {
            baseStyles.copy(
                main = baseStyles.main.copy(fontFamily = family),
                sub = baseStyles.sub.copy(fontFamily = family),
                paragraph = baseStyles.paragraph.copy(fontFamily = family),
                largeTitle = baseStyles.largeTitle.copy(fontFamily = family),
            )
        }

        SaltTheme(
            configs = SaltTheme.configs,
            textStyles = styledTextStyles,
        ) {
            val baseDensity = LocalDensity.current
            val scale = fontScale.coerceIn(85, 125) / 100f
            val scaledDensity = Density(
                density = baseDensity.density * scale,
                fontScale = baseDensity.fontScale * scale,
            )
            val scrollbar = LocalScrollbarStyle.current.copy(
                unhoverColor = SaltTheme.colors.subText.copy(alpha = 0.30f),
                hoverColor = SaltTheme.colors.subText.copy(alpha = 0.68f),
                hoverDurationMillis = 150,
            )
            CompositionLocalProvider(
                LocalDensity provides scaledDensity,
                LocalScrollbarStyle provides scrollbar,
                LocalIndication provides SaltTheme.configs.indication,
                content = content,
            )
        }
    }
}

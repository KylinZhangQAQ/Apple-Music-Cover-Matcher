package com.applemusic.covermatcher.ui.theme

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.moriafly.salt.ui.SaltConfigs
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.darkSaltColors
import com.moriafly.salt.ui.lightSaltColors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class ThemePreference(val configValue: String, val label: String) {
    FOLLOW_SYSTEM("FOLLOW_SYSTEM", "跟随系统"),
    DARK("DARK", "深色模式"),
    LIGHT("LIGHT", "浅色模式"),
    ;

    companion object {
        fun fromConfigValue(raw: String?): ThemePreference =
            when (raw?.trim()?.uppercase()) {
                "FOLLOW_SYSTEM", "FOLLOW_HOST", "SYSTEM" -> FOLLOW_SYSTEM
                "LIGHT" -> LIGHT
                "DARK" -> DARK
                else -> FOLLOW_SYSTEM
            }
    }
}

fun resolveIsDarkTheme(preference: ThemePreference, systemIsDark: Boolean): Boolean =
    when (preference) {
        ThemePreference.DARK -> true
        ThemePreference.LIGHT -> false
        ThemePreference.FOLLOW_SYSTEM -> systemIsDark
    }

/**
 * 统一不透明表面色解析：
 * - 若表面色已完全不透明（alpha >= 0.999），原样返回；
 * - 若带透明度（如 Salt UI 的半透明卡片表面），则合成到当前主题的不透明底色上并强制 alpha = 1.0，
 *   确保弹窗、模态对话框、下拉菜单与悬浮面板在深/浅色模式下均不发生背景穿透。
 */
fun resolveOpaqueSurfaceColor(surfaceColor: Color, fallbackBackground: Color): Color {
    if (surfaceColor.alpha >= 0.999f) return surfaceColor
    return surfaceColor.compositeOver(fallbackBackground.copy(alpha = 1f)).copy(alpha = 1f)
}

/**
 * 为弹出下拉菜单解析 100% 不透明的表面背景色（复用统一不透明表面色规则）。
 */
fun resolveOpaquePopupBackground(popupColor: Color, fallbackBackground: Color): Color =
    resolveOpaqueSurfaceColor(popupColor, fallbackBackground)

/**
 * 为 Swing JFrame / contentPane / ComposePanel 解析与当前 Salt UI 主题完全一致的不透明 AWT 背景色，
 * 避免深色模式下窗口首次打开、缩放或隐藏重开时闪现 Swing 默认浅灰底色或边缘白边。
 */
fun resolveWindowBackgroundAwtColor(isDarkTheme: Boolean): java.awt.Color {
    val saltBg = if (isDarkTheme) darkSaltColors().background else lightSaltColors().background
    val opaqueBg = resolveOpaqueSurfaceColor(saltBg, saltBg)
    return java.awt.Color(opaqueBg.toArgb() and 0x00FFFFFF, false)
}

fun interface SystemThemeDetector {
    /**
     * 检测当前操作系统是否处于深色应用外观模式；检测失败时返回 null。
     */
    fun detectSystemDarkTheme(): Boolean?
}

/**
 * Windows 系统浅色/深色应用外观检测器（零第三方依赖）：
 * 1. 优先复用 Compose Desktop / Skiko 原生 Win32 接口（直接读取 HKCU\...\Personalize\AppsUseLightTheme，无子进程开销）；
 * 2. 若 Skiko 接口不可用，在 Windows 下回退通过 `reg query` 读取 AppsUseLightTheme（带超时保护）；
 * 3. 检测异常时返回 null，由上层安全回退默认主题并记录诊断日志。
 */
object WindowsSystemThemeDetector : SystemThemeDetector {

    private val APPS_USE_LIGHT_THEME_REGEX = Regex("""AppsUseLightTheme\s+REG_DWORD\s+0x([0-9a-fA-F]+)""")

    override fun detectSystemDarkTheme(): Boolean? {
        detectViaSkiko()?.let { return it }
        return detectViaWindowsRegistry()
    }

    private fun detectViaSkiko(): Boolean? =
        runCatching {
            val ktClass = Class.forName("org.jetbrains.skiko.SystemTheme_awtKt")
            val method = ktClass.getMethod("getCurrentSystemTheme")
            val theme = method.invoke(null)?.toString()?.uppercase() ?: return null
            when (theme) {
                "DARK" -> true
                "LIGHT" -> false
                else -> null
            }
        }.getOrNull()

    private fun detectViaWindowsRegistry(): Boolean? {
        val osName = System.getProperty("os.name").orEmpty()
        if (!osName.contains("Windows", ignoreCase = true)) return null
        return runCatching {
            val process = ProcessBuilder(
                "reg",
                "query",
                """HKCU\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize""",
                "/v",
                "AppsUseLightTheme",
            ).redirectErrorStream(true).start()
            val finished = process.waitFor(1500L, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return null
            }
            if (process.exitValue() != 0) return null
            val output = process.inputStream.bufferedReader().use { it.readText() }
            parseAppsUseLightThemeOutput(output)
        }.getOrNull()
    }

    internal fun parseAppsUseLightThemeOutput(output: String): Boolean? {
        val match = APPS_USE_LIGHT_THEME_REGEX.find(output) ?: return null
        val value = match.groupValues[1].toIntOrNull(16) ?: return null
        return value == 0
    }
}

class SystemThemeMonitor(
    private val detector: SystemThemeDetector = WindowsSystemThemeDetector,
    private val fallbackDark: Boolean = true,
    private val logger: PluginLogger? = null,
) {
    private val failureLogged = AtomicBoolean(false)
    private val mutableIsSystemDark = MutableStateFlow(probeSafely())
    val isSystemDark: StateFlow<Boolean> = mutableIsSystemDark.asStateFlow()

    fun refreshNow(): Boolean {
        val next = probeSafely()
        if (mutableIsSystemDark.value != next) {
            mutableIsSystemDark.value = next
        }
        return next
    }

    private fun probeSafely(): Boolean {
        val detected = runCatching { detector.detectSystemDarkTheme() }.getOrNull()
        if (detected != null) {
            failureLogged.set(false)
            return detected
        }
        if (failureLogged.compareAndSet(false, true)) {
            logger?.debug("Theme", "无法检测 Windows 系统主题，已安全回退默认深色外观 (fallbackDark=$fallbackDark)")
        }
        return fallbackDark
    }
}

object AppPalette {
    val AppleCrimson = Color(0xFFFA2D48)
    val SuccessGreen = Color(0xFF2EAD65)
    val WarningAmber = Color(0xFFE69900)
    val DangerRed = Color(0xFFE04646)

    val BgMain: Color
        @Composable get() = resolveOpaqueSurfaceColor(
            surfaceColor = SaltTheme.colors.background,
            fallbackBackground = SaltTheme.colors.background,
        )
    val BgCard: Color @Composable get() = SaltTheme.colors.subBackground
    val BgPopup: Color
        @Composable get() = resolveOpaquePopupBackground(
            popupColor = SaltTheme.colors.popup,
            fallbackBackground = SaltTheme.colors.background,
        )
    val BgDialog: Color
        @Composable get() = resolveOpaqueSurfaceColor(
            surfaceColor = SaltTheme.colors.popup,
            fallbackBackground = SaltTheme.colors.background,
        )
    val Scrim: Color = Color.Black.copy(alpha = 0.58f)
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

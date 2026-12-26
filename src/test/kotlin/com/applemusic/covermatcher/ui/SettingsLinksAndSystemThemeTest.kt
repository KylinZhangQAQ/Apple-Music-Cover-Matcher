@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.ui

import androidx.compose.ui.graphics.Color
import com.applemusic.covermatcher.application.PluginSettingsStore
import com.applemusic.covermatcher.ui.pages.PROJECT_GITHUB_URL
import com.applemusic.covermatcher.ui.pages.SALT_PLAYER_PLUGINS_TOPIC_URL
import com.applemusic.covermatcher.ui.theme.SystemThemeDetector
import com.applemusic.covermatcher.ui.theme.SystemThemeMonitor
import com.applemusic.covermatcher.ui.theme.ThemePreference
import com.applemusic.covermatcher.ui.theme.WindowsSystemThemeDetector
import com.applemusic.covermatcher.ui.theme.WindowsTitleBarTheme
import com.applemusic.covermatcher.ui.theme.resolveIsDarkTheme
import com.applemusic.covermatcher.ui.theme.resolveOpaquePopupBackground
import com.applemusic.covermatcher.ui.theme.resolveOpaqueSurfaceColor
import com.applemusic.covermatcher.ui.theme.resolveWindowBackgroundAwtColor
import com.moriafly.salt.ui.darkSaltColors
import com.moriafly.salt.ui.lightSaltColors
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class SettingsLinksAndSystemThemeTest {

    @Test
    fun `settings page GitHub repository URL and community URL are exact`() {
        assertEquals("https://github.com/KylinZhangQAQ/Apple-Music-Cover-Matcher", PROJECT_GITHUB_URL)
        assertEquals("https://github.com/topics/salt-player-plugins", SALT_PLAYER_PLUGINS_TOPIC_URL)
    }

    @Test
    fun `theme preference labels use follow system and resolve all 6 matrix combinations`() {
        assertEquals(listOf("跟随系统", "深色模式", "浅色模式"), ThemePreference.entries.map { it.label })

        // 跟随系统
        assertTrue(resolveIsDarkTheme(ThemePreference.FOLLOW_SYSTEM, systemIsDark = true))
        assertFalse(resolveIsDarkTheme(ThemePreference.FOLLOW_SYSTEM, systemIsDark = false))
        // 深色模式
        assertTrue(resolveIsDarkTheme(ThemePreference.DARK, systemIsDark = true))
        assertTrue(resolveIsDarkTheme(ThemePreference.DARK, systemIsDark = false))
        // 浅色模式
        assertFalse(resolveIsDarkTheme(ThemePreference.LIGHT, systemIsDark = true))
        assertFalse(resolveIsDarkTheme(ThemePreference.LIGHT, systemIsDark = false))
    }

    @Test
    fun `legacy FOLLOW_HOST config migrates cleanly to FOLLOW_SYSTEM`() {
        assertEquals(ThemePreference.FOLLOW_SYSTEM, ThemePreference.fromConfigValue("FOLLOW_HOST"))
        assertEquals(ThemePreference.FOLLOW_SYSTEM, ThemePreference.fromConfigValue("follow_host"))
        assertEquals(ThemePreference.FOLLOW_SYSTEM, ThemePreference.fromConfigValue("FOLLOW_SYSTEM"))
        assertEquals(ThemePreference.FOLLOW_SYSTEM, ThemePreference.fromConfigValue("system"))
        assertEquals(ThemePreference.DARK, ThemePreference.fromConfigValue("DARK"))
        assertEquals(ThemePreference.LIGHT, ThemePreference.fromConfigValue("LIGHT"))
        assertEquals(ThemePreference.FOLLOW_SYSTEM, ThemePreference.fromConfigValue(null))
        assertEquals(ThemePreference.FOLLOW_SYSTEM, ThemePreference.fromConfigValue("UNKNOWN"))
    }

    @Test
    fun `Windows registry AppsUseLightTheme parser identifies dark and light accurately`() {
        val darkOut = """
            HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize
                AppsUseLightTheme    REG_DWORD    0x0
        """.trimIndent()
        val lightOut = """
            HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize
                AppsUseLightTheme    REG_DWORD    0x1
        """.trimIndent()

        assertEquals(true, WindowsSystemThemeDetector.parseAppsUseLightThemeOutput(darkOut))
        assertEquals(false, WindowsSystemThemeDetector.parseAppsUseLightThemeOutput(lightOut))
        assertNull(WindowsSystemThemeDetector.parseAppsUseLightThemeOutput("ERROR: The system was unable to find the specified registry key"))
    }

    @Test
    fun `SystemThemeMonitor responds to system dark light changes and falls back safely on error`() {
        val simulated = AtomicReference<Boolean?>(true)
        val shouldThrow = AtomicBoolean(false)
        val detector = SystemThemeDetector {
            if (shouldThrow.get()) throw IllegalStateException("registry access denied")
            simulated.get()
        }
        val monitor = SystemThemeMonitor(detector = detector, fallbackDark = true)

        assertTrue(monitor.isSystemDark.value)

        // Windows 切换为浅色模式
        simulated.set(false)
        assertFalse(monitor.refreshNow())
        assertFalse(monitor.isSystemDark.value)

        // Windows 切回深色模式
        simulated.set(true)
        assertTrue(monitor.refreshNow())
        assertTrue(monitor.isSystemDark.value)

        // 检测返回 null 或抛出异常时安全回退默认深色主题
        simulated.set(null)
        assertTrue(monitor.refreshNow())
        assertTrue(monitor.isSystemDark.value)

        shouldThrow.set(true)
        assertTrue(monitor.refreshNow())
        assertTrue(monitor.isSystemDark.value)
    }

    @Test
    fun `PluginSettingsStore persists theme mode across restart, migrates legacy FOLLOW_HOST, and handles rapid switching`() {
        val backingMap = mutableMapOf<String, Any?>(
            "appearance.theme_mode" to "FOLLOW_HOST",
        )
        val configManager = createInMemoryConfigManager(backingMap)

        // 1. 冷启动加载旧配置 FOLLOW_HOST -> 自动兼容识别为 FOLLOW_SYSTEM
        val store1 = PluginSettingsStore(configManager)
        try {
            assertEquals(ThemePreference.FOLLOW_SYSTEM.configValue, store1.state.value.appearanceThemeMode)

            // 2. 快速连续切换主题不乱序，最终状态与持久化一致
            store1.update { it.copy(appearanceThemeMode = ThemePreference.LIGHT.configValue) }
            store1.update { it.copy(appearanceThemeMode = ThemePreference.DARK.configValue) }
            store1.update { it.copy(appearanceThemeMode = ThemePreference.FOLLOW_SYSTEM.configValue) }
            store1.update { it.copy(appearanceThemeMode = ThemePreference.LIGHT.configValue) }
            assertEquals(ThemePreference.LIGHT.configValue, store1.state.value.appearanceThemeMode)
            assertEquals(ThemePreference.LIGHT.configValue, backingMap["appearance.theme_mode"])
        } finally {
            store1.close()
        }

        // 3. 模拟重启 Salt Player 后重新加载，配置保持 LIGHT
        val store2 = PluginSettingsStore(configManager)
        try {
            assertEquals(ThemePreference.LIGHT.configValue, store2.state.value.appearanceThemeMode)
            // 切回跟随系统并再次模拟重启
            store2.update { it.copy(appearanceThemeMode = ThemePreference.FOLLOW_SYSTEM.configValue) }
        } finally {
            store2.close()
        }

        val store3 = PluginSettingsStore(configManager)
        try {
            assertEquals(ThemePreference.FOLLOW_SYSTEM.configValue, store3.state.value.appearanceThemeMode)
        } finally {
            store3.close()
        }
    }

    @Test
    fun `resolveOpaquePopupBackground guarantees fully opaque surface in both dark and light themes`() {
        val opaqueDark = Color(0xFF282828)
        val opaqueLight = Color(0xFFFFFFFF)
        val darkMainBg = Color(0xFF1A1A1A)
        val lightMainBg = Color(0xFFF4F4F4)

        // 已经不透明的 popup 颜色原样返回
        assertEquals(opaqueDark, resolveOpaquePopupBackground(opaqueDark, darkMainBg))
        assertEquals(opaqueLight, resolveOpaquePopupBackground(opaqueLight, lightMainBg))

        // 半透明（如 SaltColors.subBackground 在浅色 0x80FFFFFF / 深色低 alpha）必须合成为 100% 不透明
        val semiLight = Color(0x80FFFFFF)
        val resolvedLight = resolveOpaquePopupBackground(semiLight, lightMainBg)
        assertEquals(1f, resolvedLight.alpha, 0.0001f)

        val semiDark = Color(0x1FFFFFFF)
        val resolvedDark = resolveOpaquePopupBackground(semiDark, darkMainBg)
        assertEquals(1f, resolvedDark.alpha, 0.0001f)
        assertTrue(resolvedDark.red > darkMainBg.red)
    }

    @Test
    fun `WindowsTitleBarTheme applies attr 20 for dark and light, falls back to attr 19, and handles errors safely`() {
        val calls = mutableListOf<Triple<Long, Int, Int>>()
        val refreshedHwnds = mutableListOf<Long>()

        // 1. 深色模式 -> attr=20, value=1
        val darkRes = WindowsTitleBarTheme.applyDarkTitleBarToHwnd(
            hwnd = 0x1234L,
            isDark = true,
            setter = { h, attr, v ->
                calls += Triple(h, attr, v)
                0
            },
            frameRefresher = { refreshedHwnds += it },
        )
        assertTrue(darkRes.applied)
        assertEquals(0x1234L, darkRes.hwnd)
        assertEquals("0x1234", darkRes.hwndHex)
        assertEquals(0, darkRes.hresult)
        assertEquals("0x00000000", darkRes.hresultHex)
        assertEquals(WindowsTitleBarTheme.DWMWA_USE_IMMERSIVE_DARK_MODE, darkRes.usedAttribute)
        assertEquals(listOf(Triple(0x1234L, 20, 1)), calls)
        assertEquals(listOf(0x1234L), refreshedHwnds)

        // 2. 浅色模式 -> attr=20, value=0
        calls.clear()
        refreshedHwnds.clear()
        val lightRes = WindowsTitleBarTheme.applyDarkTitleBarToHwnd(
            hwnd = 0x1234L,
            isDark = false,
            setter = { h, attr, v ->
                calls += Triple(h, attr, v)
                0
            },
            frameRefresher = { refreshedHwnds += it },
        )
        assertTrue(lightRes.applied)
        assertEquals(WindowsTitleBarTheme.DWMWA_USE_IMMERSIVE_DARK_MODE, lightRes.usedAttribute)
        assertEquals(listOf(Triple(0x1234L, 20, 0)), calls)
        assertEquals(listOf(0x1234L), refreshedHwnds)

        // 3. Win10 旧版不支持 attr=20 时自动回退 attr=19
        calls.clear()
        refreshedHwnds.clear()
        val fallbackRes = WindowsTitleBarTheme.applyDarkTitleBarToHwnd(
            hwnd = 0x5678L,
            isDark = true,
            setter = { h, attr, v ->
                calls += Triple(h, attr, v)
                if (attr == 20) -2147024809 else 0
            },
            frameRefresher = { refreshedHwnds += it },
        )
        assertTrue(fallbackRes.applied)
        assertEquals(WindowsTitleBarTheme.DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1, fallbackRes.usedAttribute)
        assertEquals(listOf(Triple(0x5678L, 20, 1), Triple(0x5678L, 19, 1)), calls)
        assertEquals(listOf(0x5678L), refreshedHwnds)

        // 4. 两个属性都失败或 HWND 无效时不抛异常、不触发重绘
        refreshedHwnds.clear()
        val failRes = WindowsTitleBarTheme.applyDarkTitleBarToHwnd(
            hwnd = 0x9999L,
            isDark = true,
            setter = { _, _, _ -> -1 },
            frameRefresher = { refreshedHwnds += it },
        )
        assertFalse(failRes.applied)
        assertTrue(refreshedHwnds.isEmpty())

        val invalidHwndRes = WindowsTitleBarTheme.applyDarkTitleBarToHwnd(
            hwnd = 0L,
            isDark = true,
            setter = { _, _, _ -> 0 },
            frameRefresher = { refreshedHwnds += it },
        )
        assertFalse(invalidHwndRes.applied)
        assertTrue(refreshedHwnds.isEmpty())
    }

    @Test
    fun `Salt UI dark and light dialog popup and window backgrounds are 100 percent opaque and theme consistent`() {
        val dark = darkSaltColors()
        val light = lightSaltColors()

        // 验证 Salt UI 原生 subBackground 确实带透明度，而统一解析出的 dialog/popup/main 均 100% 不透明
        assertTrue(dark.subBackground.alpha < 1f)
        assertTrue(light.subBackground.alpha < 1f)

        val darkDialog = resolveOpaqueSurfaceColor(dark.popup, dark.background)
        val lightDialog = resolveOpaqueSurfaceColor(light.popup, light.background)
        val darkFallbackCard = resolveOpaqueSurfaceColor(dark.subBackground, dark.background)
        val lightFallbackCard = resolveOpaqueSurfaceColor(light.subBackground, light.background)

        assertEquals(1f, darkDialog.alpha, 0.0001f)
        assertEquals(1f, lightDialog.alpha, 0.0001f)
        assertEquals(1f, darkFallbackCard.alpha, 0.0001f)
        assertEquals(1f, lightFallbackCard.alpha, 0.0001f)

        // 验证 Swing JFrame / ComposePanel 原生背景色在深浅色下均不透明且明暗区分明显
        val darkAwt = resolveWindowBackgroundAwtColor(isDarkTheme = true)
        val lightAwt = resolveWindowBackgroundAwtColor(isDarkTheme = false)

        assertEquals(255, darkAwt.alpha)
        assertEquals(255, lightAwt.alpha)
        assertTrue("Dark window background should be dark: $darkAwt", darkAwt.red < 60 && darkAwt.green < 60 && darkAwt.blue < 60)
        assertTrue("Light window background should be light: $lightAwt", lightAwt.red > 220 && lightAwt.green > 220 && lightAwt.blue > 220)
    }

    private fun createInMemoryConfigManager(store: MutableMap<String, Any?>): ConfigManager {
        val helper = Proxy.newProxyInstance(
            ConfigHelper::class.java.classLoader,
            arrayOf(ConfigHelper::class.java),
        ) { _, method, args ->
            when (method.name) {
                "get" -> {
                    val key = args[0] as String
                    val defaultVal = args[1]
                    store[key] ?: defaultVal
                }
                "set" -> {
                    val key = args[0] as String
                    store[key] = args[1]
                    if (method.returnType == Boolean::class.javaPrimitiveType) true else null
                }
                "reload", "save" -> if (method.returnType == Boolean::class.javaPrimitiveType) true else null
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Double::class.javaPrimitiveType -> 0.0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as ConfigHelper

        return Proxy.newProxyInstance(
            ConfigManager::class.java.classLoader,
            arrayOf(ConfigManager::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getConfig" -> helper
                "addConfigChangeListener", "removeConfigChangeListener" -> null
                else -> null
            }
        } as ConfigManager
    }
}

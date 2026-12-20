@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.ui

import com.applemusic.covermatcher.application.PluginSettingsStore
import com.applemusic.covermatcher.ui.pages.PROJECT_GITHUB_URL
import com.applemusic.covermatcher.ui.pages.SALT_PLAYER_PLUGINS_TOPIC_URL
import com.applemusic.covermatcher.ui.theme.SystemThemeDetector
import com.applemusic.covermatcher.ui.theme.SystemThemeMonitor
import com.applemusic.covermatcher.ui.theme.ThemePreference
import com.applemusic.covermatcher.ui.theme.WindowsSystemThemeDetector
import com.applemusic.covermatcher.ui.theme.resolveIsDarkTheme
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

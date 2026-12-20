@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.application

import com.applemusic.covermatcher.domain.AppleStorefront
import com.applemusic.covermatcher.domain.ArtworkQuality
import com.applemusic.covermatcher.ui.theme.ThemePreference
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.function.Consumer

/**
 * 插件用户配置模型（与 preference_config.json 及插件内设置页双向同步）。
 */
data class PluginSettings(
    val overrideMainPlayerCover: Boolean = true,
    /** AMLL into SPW 兼容模式独立开关，默认关闭；关闭时不激活任何 AMLL 专用联动。 */
    val amllCompatModeEnabled: Boolean = false,
    val autoMatchOnTrackPlay: Boolean = false,
    val autoApplyHighConfidence: Boolean = true,
    val highConfidenceThreshold: Double = 85.0,
    val mediumConfidenceThreshold: Double = 65.0,
    val preferredQuality: ArtworkQuality = ArtworkQuality.HD_1200,
    val preferredStorefront: AppleStorefront = AppleStorefront.CN,
    val optionalDeveloperToken: String = "",
    val maxConcurrency: Int = 2,
    /** 界面字体族；空字符串表示跟随 Salt UI / 宿主默认字体。 */
    val appearanceFontFamily: String = "",
    /** 界面字体与整体 UI 缩放，范围 85–125（%）。 */
    val appearanceFontScale: Int = 100,
    /** 工作台主题外观模式（FOLLOW_SYSTEM / DARK / LIGHT；兼容旧值 FOLLOW_HOST）。 */
    val appearanceThemeMode: String = ThemePreference.FOLLOW_SYSTEM.configValue,
)

class PluginSettingsStore(
    private val configManager: ConfigManager?,
    private val onSettingsApplied: (PluginSettings) -> Unit = {},
) : AutoCloseable {

    private val mutableState = MutableStateFlow(PluginSettings())
    val state: StateFlow<PluginSettings> = mutableState.asStateFlow()

    private val configListener = Consumer<ConfigHelper> { helper ->
        val loaded = readFromHelper(helper)
        mutableState.value = loaded
        onSettingsApplied(loaded)
    }

    init {
        configManager?.let { manager ->
            val helper = manager.getConfig()
            helper.reload()
            val initial = readFromHelper(helper)
            mutableState.value = initial
            manager.addConfigChangeListener(configListener)
            onSettingsApplied(initial)
        }
    }

    fun update(transform: (PluginSettings) -> PluginSettings) {
        val current = mutableState.value
        val updated = sanitize(transform(current))
        mutableState.value = updated
        configManager?.getConfig()?.let { helper ->
            writeToHelper(helper, updated)
            helper.save()
        }
        onSettingsApplied(updated)
    }

    private fun readFromHelper(helper: ConfigHelper): PluginSettings {
        val rawHigh = helper.get("match.high_threshold", 85.0)
        val rawMed = helper.get("match.medium_threshold", 65.0)
        val rawConcurrency = helper.get("network.max_concurrency", 2)
        return sanitize(
            PluginSettings(
                overrideMainPlayerCover = helper.get("cover.override_main_player", true),
                amllCompatModeEnabled = helper.get("compat.amll_enabled", false),
                autoMatchOnTrackPlay = helper.get("match.auto_match_on_play", false),
                autoApplyHighConfidence = helper.get("match.auto_apply_high_confidence", true),
                highConfidenceThreshold = (rawHigh as? Number)?.toDouble() ?: 85.0,
                mediumConfidenceThreshold = (rawMed as? Number)?.toDouble() ?: 65.0,
                preferredQuality = ArtworkQuality.fromConfigValue(helper.get("artwork.preferred_quality", "1200")),
                preferredStorefront = AppleStorefront.fromCode(helper.get("apple.storefront", "CN")),
                optionalDeveloperToken = helper.get("apple.developer_token", ""),
                maxConcurrency = (rawConcurrency as? Number)?.toInt() ?: 2,
                appearanceFontFamily = (helper.get("appearance.font_family", "") as? String).orEmpty(),
                appearanceFontScale = (helper.get("appearance.font_scale", 100) as? Number)?.toInt() ?: 100,
                appearanceThemeMode = ThemePreference.fromConfigValue(
                    helper.get("appearance.theme_mode", ThemePreference.FOLLOW_SYSTEM.configValue) as? String,
                ).configValue,
            ),
        )
    }

    private fun writeToHelper(helper: ConfigHelper, settings: PluginSettings) {
        helper.set("cover.override_main_player", settings.overrideMainPlayerCover)
        helper.set("compat.amll_enabled", settings.amllCompatModeEnabled)
        helper.set("match.auto_match_on_play", settings.autoMatchOnTrackPlay)
        helper.set("match.auto_apply_high_confidence", settings.autoApplyHighConfidence)
        helper.set("match.high_threshold", settings.highConfidenceThreshold)
        helper.set("match.medium_threshold", settings.mediumConfidenceThreshold)
        helper.set("artwork.preferred_quality", settings.preferredQuality.dimensionPx.toString())
        helper.set("apple.storefront", settings.preferredStorefront.code)
        helper.set("apple.developer_token", settings.optionalDeveloperToken)
        helper.set("network.max_concurrency", settings.maxConcurrency)
        helper.set("appearance.font_family", settings.appearanceFontFamily)
        helper.set("appearance.font_scale", settings.appearanceFontScale)
        helper.set("appearance.theme_mode", settings.appearanceThemeMode)
    }

    private fun sanitize(input: PluginSettings): PluginSettings {
        val high = input.highConfidenceThreshold.coerceIn(60.0, 99.0)
        val med = input.mediumConfidenceThreshold.coerceIn(35.0, high - 5.0)
        return input.copy(
            highConfidenceThreshold = high,
            mediumConfidenceThreshold = med,
            maxConcurrency = input.maxConcurrency.coerceIn(1, 5),
            appearanceFontFamily = input.appearanceFontFamily.trim().take(80),
            appearanceFontScale = input.appearanceFontScale.coerceIn(85, 125),
            appearanceThemeMode = ThemePreference.fromConfigValue(input.appearanceThemeMode).configValue,
        )
    }

    override fun close() {
        runCatching { configManager?.removeConfigChangeListener(configListener) }
    }
}

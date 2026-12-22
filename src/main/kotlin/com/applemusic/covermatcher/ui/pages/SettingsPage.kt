package com.applemusic.covermatcher.ui.pages

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.applemusic.covermatcher.domain.AppleStorefront
import com.applemusic.covermatcher.domain.ArtworkQuality
import com.applemusic.covermatcher.ui.CoverMatcherViewModel
import com.applemusic.covermatcher.ui.components.ActionButton
import com.applemusic.covermatcher.ui.components.FilterChipPill
import com.applemusic.covermatcher.ui.components.SaltInputBox
import com.applemusic.covermatcher.ui.components.SaltToggleRow
import com.applemusic.covermatcher.ui.components.SectionCard
import com.applemusic.covermatcher.ui.components.formatBytesReadable
import com.applemusic.covermatcher.ui.theme.AppPalette
import com.applemusic.covermatcher.ui.theme.ThemePreference
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import java.awt.GraphicsEnvironment

internal const val SALT_PLAYER_PLUGINS_TOPIC_URL = "https://github.com/topics/salt-player-plugins"
internal const val PROJECT_GITHUB_URL = "https://github.com/KylinZhangQAQ/Apple-Music-Cover-Matcher"

/**
 * 页面五：设置、缓存治理与宿主兼容性诊断页。
 */
@Composable
fun SettingsPage(viewModel: CoverMatcherViewModel) {
    val settings by viewModel.settingsStore.state.collectAsState()
    val cacheStats by viewModel.cacheStats.collectAsState()
    val themePref by viewModel.themePreference.collectAsState()
    val scrollState = rememberScrollState()

    val availableFonts = remember {
        val installed = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toList()
        }.getOrDefault(emptyList())
        (listOf("") + installed).distinct()
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(end = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. 主界面封面显示与外观设置
            SectionCard(
                title = "主播放界面封面与界面外观",
                subtitle = "控制 SPW 播放歌曲时是否优先显示本插件管理的独立高清封面",
            ) {
                SaltToggleRow(
                    title = "主播放界面独立封面覆盖开关",
                    summary = "启用后按「单曲独立封面 > 专辑默认封面 > SPW 原始封面」优先级显示，关闭后立即恢复原始封面",
                    checked = settings.overrideMainPlayerCover,
                    onCheckedChange = { enabled ->
                        viewModel.updateSettings { it.copy(overrideMainPlayerCover = enabled) }
                    },
                )

                SaltToggleRow(
                    title = "AMLL 兼容模式",
                    summary = "开启后为 AMLL into SPW 播放页大图提供专用缓存同步与图像适配；关闭后不启用 AMLL 专用兼容逻辑，不干扰其他插件",
                    checked = settings.amllCompatModeEnabled,
                    onCheckedChange = { enabled ->
                        viewModel.updateSettings { it.copy(amllCompatModeEnabled = enabled) }
                    },
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("工作台主题外观", color = AppPalette.TextPrimary, style = SaltTheme.textStyles.main)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ThemePreference.entries.forEach { pref ->
                            FilterChipPill(
                                text = pref.label,
                                selected = themePref == pref,
                                onClick = { viewModel.setThemePreference(pref) },
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("界面字体", color = AppPalette.TextPrimary, style = SaltTheme.textStyles.main)
                        Text(
                            "读取系统已安装字体，立即应用到工作台全部文字",
                            style = SaltTheme.textStyles.sub,
                            color = AppPalette.TextSecondary,
                        )
                    }
                    FontFamilyPicker(
                        selected = settings.appearanceFontFamily,
                        fonts = availableFonts,
                        onSelected = { family ->
                            viewModel.updateSettings { it.copy(appearanceFontFamily = family) }
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "界面字体大小 (${settings.appearanceFontScale}%)",
                            color = AppPalette.TextPrimary,
                            style = SaltTheme.textStyles.main,
                        )
                        Text(
                            "同时缩放文字与布局，范围 85%–125%，修改后立即生效",
                            style = SaltTheme.textStyles.sub,
                            color = AppPalette.TextSecondary,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(85, 90, 100, 110, 120, 125).forEach { scale ->
                            FilterChipPill(
                                text = "$scale%",
                                selected = settings.appearanceFontScale == scale,
                                onClick = {
                                    viewModel.updateSettings { it.copy(appearanceFontScale = scale) }
                                },
                            )
                        }
                    }
                }
            }

            // 2. 自动匹配与阈值策略设置
            SectionCard(
                title = "匹配策略与图片质量",
                subtitle = "配置自动匹配规则、评分门禁阈值与 Apple Music 封面清晰度",
            ) {
                SaltToggleRow(
                    title = "播放切歌时自动匹配缺失封面",
                    summary = "播放尚未配置独立封面的本地歌曲时，在后台静默搜索高可信度 Apple Music 封面",
                    checked = settings.autoMatchOnTrackPlay,
                    onCheckedChange = { checked ->
                        viewModel.updateSettings { it.copy(autoMatchOnTrackPlay = checked) }
                    },
                )

                SaltToggleRow(
                    title = "自动应用匹配结果（高/中可信度）",
                    summary = "自动匹配产生高可信度或中可信度候选时直接写入独立封面；关闭后所有结果进入「待确认」列表",
                    checked = settings.autoApplyHighConfidence,
                    onCheckedChange = { checked ->
                        viewModel.updateSettings { it.copy(autoApplyHighConfidence = checked) }
                    },
                )

                // 高可信度阈值档位选择
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text("高可信度自动应用阈值 (${settings.highConfidenceThreshold.toInt()}%)", color = AppPalette.TextPrimary)
                        Text("分数越高越严格，推荐 85%", style = SaltTheme.textStyles.sub, color = AppPalette.TextSecondary)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(75.0, 80.0, 85.0, 90.0, 95.0).forEach { threshold ->
                            FilterChipPill(
                                text = "${threshold.toInt()}%",
                                selected = settings.highConfidenceThreshold.toInt() == threshold.toInt(),
                                onClick = { viewModel.updateSettings { it.copy(highConfidenceThreshold = threshold) } },
                            )
                        }
                    }
                }

                // 中可信度阈值档位选择
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text("中可信度待确认阈值 (${settings.mediumConfidenceThreshold.toInt()}%)", color = AppPalette.TextPrimary)
                        Text("介于中可信度与高可信度之间的候选等待人工确认", style = SaltTheme.textStyles.sub, color = AppPalette.TextSecondary)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(50.0, 60.0, 65.0, 70.0).forEach { threshold ->
                            FilterChipPill(
                                text = "${threshold.toInt()}%",
                                selected = settings.mediumConfidenceThreshold.toInt() == threshold.toInt(),
                                onClick = { viewModel.updateSettings { it.copy(mediumConfidenceThreshold = threshold) } },
                            )
                        }
                    }
                }

                // 图片下载质量档位
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("封面图片下载分辨率", color = AppPalette.TextPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ArtworkQuality.entries.forEach { q ->
                            FilterChipPill(
                                text = q.displayName,
                                selected = settings.preferredQuality == q,
                                onClick = { viewModel.updateSettings { it.copy(preferredQuality = q) } },
                            )
                        }
                    }
                }

                // 默认国家地区与并发度
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("首选 Apple Music 曲库地区", color = AppPalette.TextPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppleStorefront.entries.forEach { sf ->
                            FilterChipPill(
                                text = sf.code,
                                selected = settings.preferredStorefront == sf,
                                onClick = { viewModel.updateSettings { it.copy(preferredStorefront = sf) } },
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("自动匹配网络并发度", color = AppPalette.TextPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(1, 2, 3, 4).forEach { n ->
                            FilterChipPill(
                                text = "${n} 线程",
                                selected = settings.maxConcurrency == n,
                                onClick = { viewModel.updateSettings { it.copy(maxConcurrency = n) } },
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("可选：Apple Music Developer Token（留空即使用官方公开免授权搜索接口）", color = AppPalette.TextPrimary)
                    SaltInputBox(
                        value = settings.optionalDeveloperToken,
                        onValueChange = { token -> viewModel.updateSettings { it.copy(optionalDeveloperToken = token) } },
                        placeholder = "可选填写自定义 MusicKit JWT，绝不硬编码任何密钥",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // 3. 缓存与存储管理
            SectionCard(
                title = "缓存与独立存储管理",
                subtitle = "数据目录：${viewModel.fileStore.dataRoot}",
                trailingHeader = {
                    ActionButton("打开存储目录", onClick = { viewModel.openDataFolderInExplorer() })
                },
            ) {
                val st = cacheStats.storageStats
                Text(
                    text = "正式封面占用：${formatBytesReadable(st.coversBytes)} (${st.totalCoverCount} 个文件)  ·  " +
                        "缩略图：${formatBytesReadable(st.thumbnailsBytes)} (${st.thumbnailCount} 张)  ·  " +
                        "搜索缓存：${formatBytesReadable(cacheStats.searchCacheBytes)} (${cacheStats.searchCacheEntries} 条)  ·  " +
                        "临时文件：${formatBytesReadable(st.temporaryBytes)}",
                    style = SaltTheme.textStyles.sub,
                    color = AppPalette.TextSecondary,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton("刷新统计", onClick = { viewModel.refreshCacheStats() })
                    ActionButton("清理搜索与临时缓存", onClick = { viewModel.clearSearchAndTempCache() })
                    ActionButton("扫描清理无引用孤立图片", onClick = { viewModel.cleanOrphanCoverFiles() })
                    ActionButton("清空最近匹配历史", onClick = { viewModel.clearMatchHistory() })
                }
            }
            // 4. 关于与插件社区
            SectionCard(
                title = "关于与插件社区",
                subtitle = "Apple Music Cover Matcher v${viewModel.pluginContext.pluginVersion} · 探索更多 Salt Player 生态插件",
            ) {
                Text(
                    text = "访问 Salt Player 插件社区发现更多由社区创作的实用插件，或前往本项目 GitHub 仓库查看更新与反馈问题。",
                    style = SaltTheme.textStyles.sub,
                    color = AppPalette.TextSecondary,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton(
                        text = "Salt Player 插件社区",
                        primary = true,
                        onClick = { viewModel.openExternalUrl(SALT_PLAYER_PLUGINS_TOPIC_URL) },
                    )
                    ActionButton(
                        text = "项目开源仓库",
                        onClick = { viewModel.openExternalUrl(PROJECT_GITHUB_URL) },
                    )
                }
            }
            // 运行诊断与日志面板已对普通用户隐藏；完整运行日志仍由 PluginLogger 持续写入 logs/plugin.log。
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(scrollState),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
        )
    }
}

@Composable
private fun FontFamilyPicker(
    selected: String,
    fonts: List<String>,
    onSelected: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val selectedLabel = selected.ifBlank { "系统默认" }
    Box {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(AppPalette.BgMain)
                .border(1.dp, AppPalette.Stroke.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
                .clickable { expanded = !expanded }
                .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = selectedLabel,
                color = AppPalette.TextPrimary,
                style = SaltTheme.textStyles.main,
                maxLines = 1,
            )
            Text("▾", color = AppPalette.TextSecondary, style = SaltTheme.textStyles.sub)
        }

        if (expanded) {
            Popup(
                alignment = Alignment.TopStart,
                offset = with(density) { IntOffset(0, 42.dp.roundToPx()) },
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true),
            ) {
                val popupBg = AppPalette.BgPopup
                val selectedRowBg = AppPalette.Accent.copy(alpha = 0.18f).compositeOver(popupBg)
                val popupShape = RoundedCornerShape(10.dp)
                Column(
                    modifier = Modifier
                        .width(320.dp)
                        .heightIn(max = 420.dp)
                        .shadow(elevation = 10.dp, shape = popupShape, clip = false)
                        .clip(popupShape)
                        .background(popupBg)
                        .border(1.dp, AppPalette.Stroke.copy(alpha = 0.75f), popupShape)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 6.dp),
                ) {
                    fonts.forEach { family ->
                        val isSelected = family == selected
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(if (isSelected) selectedRowBg else popupBg)
                                .clickable {
                                    onSelected(family)
                                    expanded = false
                                }
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = family.ifBlank { "系统默认" },
                                color = if (isSelected) AppPalette.Accent else AppPalette.TextPrimary,
                                style = SaltTheme.textStyles.main,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

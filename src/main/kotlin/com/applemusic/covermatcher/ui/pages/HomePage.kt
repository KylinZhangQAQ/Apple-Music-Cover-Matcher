@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.applemusic.covermatcher.ui.pages

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.applemusic.covermatcher.ui.CoverMatcherViewModel
import com.applemusic.covermatcher.ui.WorkspacePage
import com.applemusic.covermatcher.ui.components.ActionButton
import com.applemusic.covermatcher.ui.components.AsyncCoverBox
import com.applemusic.covermatcher.ui.components.CoverImageSource
import com.applemusic.covermatcher.ui.components.SectionCard
import com.applemusic.covermatcher.ui.components.StatMetricCard
import com.applemusic.covermatcher.ui.components.formatBytesReadable
import com.applemusic.covermatcher.ui.theme.AppPalette
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 页面一：首页仪表盘。
 *
 * 展示：插件名称、当前音乐库歌曲数、已匹配数、未匹配数、独立封面数量、缓存占用、
 * 自动匹配入口、单曲匹配入口、最近匹配记录。
 */
@Composable
fun HomePage(viewModel: CoverMatcherViewModel) {
    val libraryTracks by viewModel.libraryAdapter.libraryTracks.collectAsState()
    val repoSnapshot by viewModel.repository.snapshot.collectAsState()
    val playback by viewModel.playbackAdapter.state.collectAsState()
    val cacheStats by viewModel.cacheStats.collectAsState()
    val scanning by viewModel.scanningLibrary.collectAsState()

    val totalTracks = libraryTracks.size
    val matchedTracksCount = remember(libraryTracks, repoSnapshot) {
        libraryTracks.count { viewModel.repository.hasAnyEffectiveCover(it) }
    }
    val unmatchedTracksCount = (totalTracks - matchedTracksCount).coerceAtLeast(0)
    val totalMappingsCount = repoSnapshot.albumMappings.size + repoSnapshot.trackMappings.size

    val scrollState = rememberScrollState()
    val timeFormatter = remember {
        DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(end = 12.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 顶部品牌与快捷入口卡片
            SectionCard(
                title = "Apple Music Cover Matcher",
                subtitle = "独立高清专辑封面匹配与管理系统 · 100% 零修改保护原始音乐文件",
            ) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val compact = maxWidth < 1000.dp
                    if (compact) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ActionButton(
                                text = if (scanning) "正在扫描..." else "扫描刷新曲库",
                                enabled = !scanning,
                                onClick = { viewModel.refreshLibrary() },
                            )
                            ActionButton(
                                text = "全库自动匹配封面",
                                primary = true,
                                onClick = { viewModel.startFullLibraryAutoMatch(skipExisting = true) },
                            )
                            ActionButton(
                                text = "单曲精准匹配（当前播放）",
                                onClick = {
                                    viewModel.selectPage(WorkspacePage.MANUAL_MATCH)
                                    viewModel.useCurrentPlayingForManualSearch(autoTriggerSearch = true)
                                },
                            )
                            ActionButton(
                                text = "管理已存独立封面 (${totalMappingsCount})",
                                onClick = { viewModel.selectPage(WorkspacePage.COVER_LIBRARY) },
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ActionButton(
                                text = if (scanning) "正在扫描..." else "扫描刷新曲库",
                                enabled = !scanning,
                                onClick = { viewModel.refreshLibrary() },
                            )
                            ActionButton(
                                text = "全库自动匹配封面",
                                primary = true,
                                onClick = { viewModel.startFullLibraryAutoMatch(skipExisting = true) },
                            )
                            ActionButton(
                                text = "单曲精准匹配（当前播放）",
                                onClick = {
                                    viewModel.selectPage(WorkspacePage.MANUAL_MATCH)
                                    viewModel.useCurrentPlayingForManualSearch(autoTriggerSearch = true)
                                },
                            )
                            ActionButton(
                                text = "管理已存独立封面 (${totalMappingsCount})",
                                onClick = { viewModel.selectPage(WorkspacePage.COVER_LIBRARY) },
                            )
                        }
                    }
                }

                // 当前正在播放歌曲实时卡片
                val playingTrack = playback.currentTrack
                if (playingTrack != null) {
                    val activeCover = viewModel.repository.resolveActiveMappingForTrack(playingTrack)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(AppPalette.BgMain)
                            .border(1.dp, AppPalette.Stroke.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val thumbSource = if (activeCover != null) {
                            CoverImageSource.LocalFile(activeCover.absoluteThumbnailPath ?: activeCover.absoluteCoverPath)
                        } else {
                            CoverImageSource.None
                        }
                        AsyncCoverBox(
                            source = thumbSource,
                            modifier = Modifier.size(54.dp),
                            cornerRadius = 8.dp,
                            emptyText = "原封面",
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "正在播放：${playingTrack.title}",
                                style = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.SemiBold),
                                color = AppPalette.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${playingTrack.artist.ifBlank { "未知艺术家" }} · ${playingTrack.album.ifBlank { "未知专辑" }}",
                                style = SaltTheme.textStyles.sub,
                                color = AppPalette.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (activeCover != null) {
                                    "当前生效：${activeCover.scope.label} (${activeCover.asset.width}×${activeCover.asset.height})"
                                } else {
                                    "当前生效：SPW 宿主原始封面"
                                },
                                style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp),
                                color = if (activeCover != null) AppPalette.SuccessGreen else AppPalette.TextSecondary,
                            )
                        }
                        ActionButton(
                            text = "为此曲匹配封面",
                            onClick = { viewModel.openManualMatchForTrack(playingTrack, autoTriggerSearch = true) },
                        )
                    }
                }
            }

            // 五大核心统计指标卡片（可换行，窄窗口不会被裁掉）
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                StatMetricCard(
                    label = "当前音乐库歌曲",
                    value = totalTracks.toString(),
                    hint = if (totalTracks == 0) "点击上方扫描曲库" else "只读曲库快照",
                    accentColor = AppPalette.Accent,
                    modifier = Modifier.width(170.dp),
                )
                StatMetricCard(
                    label = "已匹配歌曲",
                    value = matchedTracksCount.toString(),
                    hint = if (totalTracks > 0) "覆盖率 ${(matchedTracksCount * 100 / totalTracks)}%" else "含同专辑共享",
                    accentColor = AppPalette.SuccessGreen,
                    modifier = Modifier.width(170.dp),
                )
                StatMetricCard(
                    label = "未匹配歌曲",
                    value = unmatchedTracksCount.toString(),
                    hint = "可一键自动匹配",
                    accentColor = AppPalette.WarningAmber,
                    modifier = Modifier.width(170.dp),
                )
                StatMetricCard(
                    label = "独立封面文件",
                    value = repoSnapshot.uniqueAssetCount.toString(),
                    hint = "专辑 ${repoSnapshot.albumMappings.size} · 单曲 ${repoSnapshot.trackMappings.size}",
                    accentColor = AppPalette.AppleCrimson,
                    modifier = Modifier.width(170.dp),
                )
                StatMetricCard(
                    label = "本地缓存占用",
                    value = formatBytesReadable(cacheStats.totalCacheBytes),
                    hint = "支持哈希去重复用",
                    accentColor = AppPalette.Accent,
                    modifier = Modifier.width(170.dp),
                )
            }

            // 最近匹配记录时间线
            SectionCard(
                title = "最近匹配记录",
                subtitle = "展示最近从 Apple Music 或本地保存的独立封面流水",
                trailingHeader = {
                    if (repoSnapshot.recentHistory.isNotEmpty()) {
                        ActionButton("清空记录", onClick = { viewModel.clearMatchHistory() })
                    }
                },
            ) {
                if (repoSnapshot.recentHistory.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "暂无匹配记录。点击上方「全库自动匹配封面」或「单曲精准匹配」开始获取高清封面。",
                            style = SaltTheme.textStyles.sub,
                            color = AppPalette.TextSecondary,
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        repoSnapshot.recentHistory.take(15).forEach { item ->
                            val thumbFile = (item.thumbnailRelativePath ?: item.coverRelativePath)
                                .let(viewModel.fileStore::resolveAbsolute)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(AppPalette.BgMain)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                AsyncCoverBox(
                                    source = CoverImageSource.LocalFile(thumbFile),
                                    modifier = Modifier.size(42.dp),
                                    cornerRadius = 6.dp,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${item.albumName.ifBlank { item.trackTitle }} — ${item.artistName}",
                                        style = SaltTheme.textStyles.main.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                        color = AppPalette.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${item.scope.label} · 评分 ${item.score.toInt()}% · ${if (item.isManual) "人工确认" else "自动应用"}",
                                        style = SaltTheme.textStyles.sub,
                                        color = AppPalette.TextSecondary,
                                        maxLines = 1,
                                    )
                                }
                                Text(
                                    text = timeFormatter.format(Instant.ofEpochMilli(item.createdAtEpochMs)),
                                    style = SaltTheme.textStyles.sub,
                                    color = AppPalette.TextSecondary,
                                )
                            }
                        }
                    }
                }
            }
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(scrollState),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
        )
    }
}


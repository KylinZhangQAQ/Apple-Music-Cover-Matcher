@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.applemusic.covermatcher.ui.pages

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.applemusic.covermatcher.application.AutoMatchService
import com.applemusic.covermatcher.application.AutoMatchService.ItemApplyState
import com.applemusic.covermatcher.application.AutoMatchService.TaskPhase
import com.applemusic.covermatcher.ui.CoverMatcherViewModel
import com.applemusic.covermatcher.ui.components.ActionButton
import com.applemusic.covermatcher.ui.components.AsyncCoverBox
import com.applemusic.covermatcher.ui.components.ConfidenceBadge
import com.applemusic.covermatcher.ui.components.CoverImageSource
import com.applemusic.covermatcher.ui.components.FilterChipPill
import com.applemusic.covermatcher.ui.components.SectionCard
import com.applemusic.covermatcher.ui.components.SimpleCheckBox
import com.applemusic.covermatcher.ui.theme.AppPalette
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text

private enum class AutoResultFilter(val label: String) {
    ALL("全部"),
    PENDING("待确认"),
    MATCHED("已匹配"),
    UNMATCHED("未匹配"),
    FAILED("异常"),
}

/**
 * 页面二：自动匹配中心。
 *
 * 完整展示进度、统计、开始/暂停/继续/取消/失败重试、匹配结果列表、预览对比与批量应用影响范围确认。
 */
@Composable
fun AutoMatchPage(viewModel: CoverMatcherViewModel) {
    val taskState by viewModel.autoMatchService.state.collectAsState()
    var activeFilter by remember { mutableStateOf(AutoResultFilter.ALL) }
    var showErrorLogs by remember { mutableStateOf(false) }

    val filteredItems = remember(taskState.items, activeFilter) {
        when (activeFilter) {
            AutoResultFilter.ALL -> taskState.items
            AutoResultFilter.PENDING -> taskState.items.filter {
                it.state == ItemApplyState.PENDING_CONFIRM || it.state == ItemApplyState.HIGH_READY
            }
            AutoResultFilter.MATCHED -> taskState.items.filter {
                it.state == ItemApplyState.AUTO_APPLIED || it.state == ItemApplyState.ALREADY_MAPPED
            }
            AutoResultFilter.UNMATCHED -> taskState.items.filter { it.state == ItemApplyState.UNMATCHED }
            AutoResultFilter.FAILED -> taskState.items.filter { it.state == ItemApplyState.FAILED }
        }
    }

    val animatedProgress by animateFloatAsState(
        targetValue = taskState.progressFraction,
        animationSpec = tween(220),
        label = "auto_progress",
    )

    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 进度与任务生命周期控制卡
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compactHeader = maxWidth < 800.dp
                SectionCard(
                    title = "自动匹配任务控制 (${taskState.phase.label})",
                    subtitle = if (taskState.currentTrackDisplay.isNotBlank()) {
                        "当前处理：${taskState.currentTrackDisplay}"
                    } else {
                        "支持扫描全曲库，相同专辑自动合并检索并共享独立封面"
                    },
                    trailingHeader = if (!compactHeader) {
                        { AutoMatchTaskActions(viewModel, taskState) }
                    } else {
                        null
                    },
                ) {
                    if (compactHeader) {
                        AutoMatchTaskActions(viewModel, taskState)
                    }
                    // 进度条
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(AppPalette.BgMain),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(animatedProgress)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(4.dp))
                                .background(AppPalette.AppleCrimson),
                        )
                    }

                    // 统计摘要行（窄窗口自动换行）
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "扫描进度：${taskState.processedTracks} / ${taskState.totalTracks} (${(animatedProgress * 100).toInt()}%)  ·  " +
                                "已匹配 ${taskState.matchedCount}  ·  待确认 ${taskState.pendingConfirmCount}  ·  " +
                                "未匹配 ${taskState.unmatchedCount}  ·  失败 ${taskState.failedCount}",
                            style = SaltTheme.textStyles.sub,
                            color = AppPalette.TextSecondary,
                        )
                        if (taskState.errorLogs.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ActionButton(
                                    text = if (showErrorLogs) "收起异常日志" else "异常日志 (${taskState.errorLogs.size})",
                                    onClick = { showErrorLogs = !showErrorLogs },
                                )
                            }
                        }
                    }

                    if (showErrorLogs && taskState.errorLogs.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(AppPalette.BgMain)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            taskState.errorLogs.takeLast(6).forEach { logLine ->
                                Text(logLine, style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp), color = AppPalette.DangerRed)
                            }
                        }
                    }
                }
            }

            // 筛选栏与批量应用操作栏（宽窗口恢复横排，窄窗口自动换行）
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compactBar = maxWidth < 950.dp
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (compactBar) {
                        AutoMatchFilterChips(
                            activeFilter = activeFilter,
                            onSelect = { activeFilter = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        AutoMatchBatchActions(
                            viewModel = viewModel,
                            selectedCount = taskState.items.count { it.selectedForBatch },
                            refreshEnabled = taskState.phase != TaskPhase.RUNNING && taskState.phase != TaskPhase.PAUSED,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            AutoMatchFilterChips(
                                activeFilter = activeFilter,
                                onSelect = { activeFilter = it },
                            )
                            AutoMatchBatchActions(
                                viewModel = viewModel,
                                selectedCount = taskState.items.count { it.selectedForBatch },
                                refreshEnabled = taskState.phase != TaskPhase.RUNNING && taskState.phase != TaskPhase.PAUSED,
                            )
                        }
                    }

                    val manualSelectedCount = taskState.items.count { it.selectedForBatch }
                    Text(
                        text = "已勾选 $manualSelectedCount 条 · 点击「自动匹配已勾选」只处理这些歌曲，完成后按设置自动应用",
                        style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp),
                        color = AppPalette.TextSecondary,
                    )
                }
            }

            // 虚拟化结果列表
            val listState = rememberLazyListState()
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(AppPalette.BgCard)
                    .border(1.dp, AppPalette.Stroke.copy(alpha = 0.5f), RoundedCornerShape(12.dp)),
            ) {
                if (filteredItems.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = if (taskState.items.isEmpty()) {
                                "点击右上方「开始匹配未覆盖歌曲」扫描本地曲库并自动匹配 Apple Music 高清封面"
                            } else {
                                "当前筛选条件下没有记录"
                            },
                            style = SaltTheme.textStyles.sub,
                            color = AppPalette.TextSecondary,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().padding(end = 10.dp),
                        contentPadding = PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(
                            items = filteredItems,
                            key = { it.track.identity.fingerprintKey + "|" + it.track.spwTrackId },
                        ) { row ->
                            AutoMatchResultRow(row = row, viewModel = viewModel)
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(listState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AutoMatchTaskActions(
    viewModel: CoverMatcherViewModel,
    taskState: AutoMatchService.TaskSnapshot,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (taskState.phase) {
            TaskPhase.RUNNING -> {
                ActionButton("暂停", onClick = { viewModel.autoMatchService.pause() })
                ActionButton("取消任务", danger = true, onClick = { viewModel.autoMatchService.cancel() })
            }
            TaskPhase.PAUSED -> {
                ActionButton("继续执行", primary = true, onClick = { viewModel.autoMatchService.resume() })
                ActionButton("取消任务", danger = true, onClick = { viewModel.autoMatchService.cancel() })
            }
            else -> {
                ActionButton(
                    text = "开始匹配未覆盖歌曲",
                    primary = true,
                    onClick = { viewModel.startFullLibraryAutoMatch(skipExisting = true) },
                )
                ActionButton(
                    text = "全库强制重新扫描",
                    onClick = { viewModel.startFullLibraryAutoMatch(skipExisting = false) },
                )
                if (taskState.failedCount > 0) {
                    ActionButton(
                        text = "重试失败 (${taskState.failedCount})",
                        onClick = { viewModel.autoMatchService.retryFailed() },
                    )
                }
            }
        }
    }
}

@Composable
private fun AutoMatchFilterChips(
    activeFilter: AutoResultFilter,
    onSelect: (AutoResultFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AutoResultFilter.entries.forEach { filter ->
            FilterChipPill(
                text = filter.label,
                selected = activeFilter == filter,
                onClick = { onSelect(filter) },
            )
        }
    }
}

@Composable
private fun AutoMatchBatchActions(
    viewModel: CoverMatcherViewModel,
    selectedCount: Int,
    refreshEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ActionButton("全选待确认", onClick = { viewModel.autoMatchService.selectAllConfirmable(true) })
        ActionButton("取消勾选", onClick = { viewModel.autoMatchService.selectAllConfirmable(false) })
        ActionButton(
            text = "刷新列表",
            enabled = refreshEnabled,
            onClick = {
                viewModel.autoMatchService.refreshItems(viewModel.libraryAdapter.libraryTracks.value)
            },
        )
        ActionButton(
            text = "自动匹配已勾选 ($selectedCount)",
            primary = true,
            enabled = selectedCount > 0,
            onClick = { viewModel.startAutoMatchSelected() },
        )
    }
}

@Composable
private fun AutoMatchResultRow(
    row: AutoMatchService.MatchRowItem,
    viewModel: CoverMatcherViewModel,
) {
    val winner = row.bestCandidate
    val thumbSource = if (winner != null) {
        CoverImageSource.RemoteUrl(winner.candidate.previewThumbnailUrl) { viewModel.loadRemoteThumbnailBytes(it) }
    } else {
        val active = viewModel.repository.resolveActiveMappingForTrack(row.track)
        if (active != null) CoverImageSource.LocalFile(active.absoluteThumbnailPath ?: active.absoluteCoverPath)
        else CoverImageSource.None
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 760.dp
        if (!compact) {
            // 恢复上一版的横向行布局：勾选、缩略图、信息、置信度、操作按钮在同一行。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(AppPalette.BgMain)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SimpleCheckBox(
                    checked = row.selectedForBatch,
                    enabled = true,
                    onCheckedChange = { checked ->
                        viewModel.autoMatchService.toggleSelection(row.track.identity.fingerprintKey, checked)
                    },
                )

                AsyncCoverBox(
                    source = thumbSource,
                    modifier = Modifier.size(48.dp),
                    cornerRadius = 8.dp,
                    emptyText = "无图",
                )

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${row.track.title} — ${row.track.artist.ifBlank { "未知艺术家" }}",
                        style = SaltTheme.textStyles.main.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        color = AppPalette.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (winner != null) {
                            "候选：${winner.candidate.albumName} · ${winner.candidate.artistName}" +
                                (winner.candidate.releaseYear?.let { " ($it)" } ?: "")
                        } else {
                            row.errorMessage ?: "本地专辑：${row.track.album.ifBlank { "<未填写>" }}"
                        },
                        style = SaltTheme.textStyles.sub,
                        color = AppPalette.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = row.state.label,
                        style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp),
                        color = when (row.state) {
                            ItemApplyState.AUTO_APPLIED, ItemApplyState.ALREADY_MAPPED -> AppPalette.SuccessGreen
                            ItemApplyState.PENDING_CONFIRM, ItemApplyState.HIGH_READY -> AppPalette.WarningAmber
                            ItemApplyState.FAILED -> AppPalette.DangerRed
                            ItemApplyState.UNMATCHED -> AppPalette.TextSecondary
                        },
                    )
                }

                ConfidenceBadge(row.confidence, winner?.score?.totalScore)

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (winner != null) {
                        ActionButton(
                            text = "预览对比",
                            onClick = {
                                viewModel.openCoverPreview(
                                    targetTracks = listOf(row.track),
                                    candidates = row.allCandidates.ifEmpty { listOf(winner) },
                                    initialIndex = 0,
                                )
                            },
                        )
                    }
                    ActionButton(
                        text = "手动搜索",
                        onClick = { viewModel.openManualMatchForTrack(row.track, autoTriggerSearch = true) },
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(AppPalette.BgMain)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SimpleCheckBox(
                        checked = row.selectedForBatch,
                        enabled = true,
                        onCheckedChange = { checked ->
                            viewModel.autoMatchService.toggleSelection(row.track.identity.fingerprintKey, checked)
                        },
                    )
                    AsyncCoverBox(
                        source = thumbSource,
                        modifier = Modifier.size(44.dp),
                        cornerRadius = 8.dp,
                        emptyText = "无图",
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "${row.track.title} — ${row.track.artist.ifBlank { "未知艺术家" }}",
                            style = SaltTheme.textStyles.main.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                            color = AppPalette.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (winner != null) {
                                "候选：${winner.candidate.albumName} · ${winner.candidate.artistName}" +
                                    (winner.candidate.releaseYear?.let { " ($it)" } ?: "")
                            } else {
                                row.errorMessage ?: "本地专辑：${row.track.album.ifBlank { "<未填写>" }}"
                            },
                            style = SaltTheme.textStyles.sub,
                            color = AppPalette.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = row.state.label,
                            style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp),
                            color = when (row.state) {
                                ItemApplyState.AUTO_APPLIED, ItemApplyState.ALREADY_MAPPED -> AppPalette.SuccessGreen
                                ItemApplyState.PENDING_CONFIRM, ItemApplyState.HIGH_READY -> AppPalette.WarningAmber
                                ItemApplyState.FAILED -> AppPalette.DangerRed
                                ItemApplyState.UNMATCHED -> AppPalette.TextSecondary
                            },
                        )
                    }
                }

                ConfidenceBadge(row.confidence, winner?.score?.totalScore)

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (winner != null) {
                        ActionButton(
                            text = "预览对比",
                            onClick = {
                                viewModel.openCoverPreview(
                                    targetTracks = listOf(row.track),
                                    candidates = row.allCandidates.ifEmpty { listOf(winner) },
                                    initialIndex = 0,
                                )
                            },
                        )
                    }
                    ActionButton(
                        text = "手动搜索",
                        onClick = { viewModel.openManualMatchForTrack(row.track, autoTriggerSearch = true) },
                    )
                }
            }
        }
    }
}


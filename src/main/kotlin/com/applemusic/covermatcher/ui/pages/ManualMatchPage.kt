@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.applemusic.covermatcher.ui.pages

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.applemusic.covermatcher.domain.AppleStorefront
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.ScoredCandidate
import com.applemusic.covermatcher.ui.CoverMatcherViewModel
import com.applemusic.covermatcher.ui.components.ActionButton
import com.applemusic.covermatcher.ui.components.AsyncCoverBox
import com.applemusic.covermatcher.ui.components.ConfidenceBadge
import com.applemusic.covermatcher.ui.components.CoverImageSource
import com.applemusic.covermatcher.ui.components.FilterChipPill
import com.applemusic.covermatcher.ui.components.SaltInputBox
import com.applemusic.covermatcher.ui.components.SectionCard
import com.applemusic.covermatcher.ui.theme.AppPalette
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text

/**
 * 页面三：单曲精准匹配。
 *
 * 展示歌曲信息、当前封面、可修改搜索框、曲库地区切换、Apple Music 候选结果列表、大图预览对比及应用封面入口。
 */
@Composable
fun ManualMatchPage(viewModel: CoverMatcherViewModel) {
    val manual by viewModel.manualState.collectAsState()
    val repoSnapshot by viewModel.repository.snapshot.collectAsState()
    val libraryTracks by viewModel.libraryAdapter.libraryTracks.collectAsState()
    var showTrackSelector by remember { mutableStateOf(false) }
    var trackFilterQuery by remember { mutableStateOf("") }

    val selectedTrack = manual.selectedTrack
    val activeMapping = remember(selectedTrack, repoSnapshot) {
        selectedTrack?.let { viewModel.repository.resolveActiveMappingForTrack(it) }
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 当前目标歌曲与当前封面卡片
            SectionCard(
                title = "目标歌曲与当前封面",
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ActionButton(
                        text = "同步当前播放歌曲",
                        onClick = { viewModel.useCurrentPlayingForManualSearch(autoTriggerSearch = true) },
                    )
                    ActionButton(
                        text = "从曲库选择歌曲 (${libraryTracks.size})",
                        onClick = {
                            if (libraryTracks.isEmpty()) viewModel.refreshLibrary()
                            showTrackSelector = true
                        },
                    )
                }

                if (selectedTrack == null) {
                    Text(
                        text = "尚未选定目标歌曲。请点击右上角「同步当前播放歌曲」或「从曲库选择歌曲」。",
                        style = SaltTheme.textStyles.sub,
                        color = AppPalette.TextSecondary,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        val coverSource = when {
                            activeMapping != null -> CoverImageSource.LocalFile(activeMapping.absoluteCoverPath)
                            manual.originalEmbeddedCoverBytes != null -> CoverImageSource.MemoryBytes(
                                "manual-orig:${selectedTrack.spwTrackId}",
                                manual.originalEmbeddedCoverBytes!!,
                            )
                            else -> CoverImageSource.None
                        }
                        AsyncCoverBox(
                            source = coverSource,
                            modifier = Modifier.size(84.dp),
                            cornerRadius = 10.dp,
                            emptyText = "暂无封面",
                        )

                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = selectedTrack.title,
                                style = SaltTheme.textStyles.main.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold),
                                color = AppPalette.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "艺术家：${selectedTrack.artist.ifBlank { "未知" }}   ·   专辑：${selectedTrack.album.ifBlank { "<无专辑信息>" }}",
                                style = SaltTheme.textStyles.sub,
                                color = AppPalette.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = when {
                                    activeMapping != null -> "当前封面状态：${activeMapping.scope.label} (${activeMapping.asset.width}×${activeMapping.asset.height})"
                                    manual.originalEmbeddedCoverBytes != null -> "当前封面状态：显示 SPW 原始音频内嵌封面"
                                    else -> "当前封面状态：无独立封面"
                                },
                                style = SaltTheme.textStyles.sub,
                                color = if (activeMapping != null) AppPalette.SuccessGreen else AppPalette.TextSecondary,
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
                            ActionButton(
                                text = "从本地图片替换",
                                onClick = {
                                    val scope = if (selectedTrack.identity.albumKey != null) {
                                        CoverScope.ALBUM_DEFAULT
                                    } else {
                                        CoverScope.TRACK_OVERRIDE
                                    }
                                    viewModel.chooseAndImportLocalCover(selectedTrack, scope)
                                },
                            )
                            if (activeMapping != null) {
                                ActionButton(
                                    text = if (activeMapping.scope == CoverScope.TRACK_OVERRIDE) "恢复专辑默认封面" else "恢复原始封面",
                                    danger = true,
                                    onClick = { viewModel.removeSingleMapping(activeMapping) },
                                )
                            }
                        }
                    }
                }
            }

            // 搜索框与国家地区栏（窄窗口搜索框独占一行，避免被按钮挤没）
            SectionCard {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val compact = maxWidth < 1100.dp
                    if (compact) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SaltInputBox(
                                value = manual.searchKeywords,
                                onValueChange = { viewModel.updateManualKeywords(it) },
                                placeholder = "输入歌曲名、专辑名或艺术家搜索 Apple Music...",
                                modifier = Modifier.fillMaxWidth(),
                                onEnter = { viewModel.triggerManualSearch() },
                            )
                            ActionButton(
                                text = if (manual.searching) "搜索中..." else "搜索 Apple Music",
                                primary = true,
                                enabled = !manual.searching,
                                onClick = { viewModel.triggerManualSearch() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            SaltInputBox(
                                value = manual.searchKeywords,
                                onValueChange = { viewModel.updateManualKeywords(it) },
                                placeholder = "输入歌曲名、专辑名或艺术家搜索 Apple Music...",
                                modifier = Modifier.weight(1f),
                                onEnter = { viewModel.triggerManualSearch() },
                            )
                            ActionButton(
                                text = if (manual.searching) "搜索中..." else "搜索 Apple Music",
                                primary = true,
                                enabled = !manual.searching,
                                onClick = { viewModel.triggerManualSearch() },
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("Apple Music 地区：", style = SaltTheme.textStyles.sub, color = AppPalette.TextSecondary)
                        AppleStorefront.entries.forEach { sf ->
                            FilterChipPill(
                                text = sf.code,
                                selected = manual.storefront == sf,
                                onClick = {
                                    viewModel.updateManualStorefront(sf)
                                    if (manual.searchKeywords.isNotBlank()) viewModel.triggerManualSearch()
                                },
                            )
                        }
                    }
                    Text(
                        manual.statusText,
                        style = SaltTheme.textStyles.sub,
                        color = AppPalette.TextSecondary,
                        maxLines = 2,
                    )
                }
            }

            // 候选结果列表（仅重置本列表滚动位置，不影响插件内其他列表）
            val listState = rememberLazyListState()
            val selectedTrackKey = selectedTrack?.identity?.fingerprintKey
            LaunchedEffect(selectedTrackKey, manual.storefront, manual.resultsResetToken, manual.searching) {
                listState.scrollToItem(0, 0)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(AppPalette.BgCard)
                    .border(1.dp, AppPalette.Stroke.copy(alpha = 0.5f), RoundedCornerShape(12.dp)),
            ) {
                if (manual.candidates.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = if (manual.searching) "正在从 Apple Music 获取候选专辑封面..." else "输入关键词点击「搜索 Apple Music」查看高清候选封面",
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
                        itemsIndexed(
                            items = manual.candidates,
                            key = { idx, item -> "${item.candidate.appleAlbumId}_${item.candidate.appleTrackId}_$idx" },
                        ) { index, scored ->
                            ManualCandidateRow(
                                scored = scored,
                                index = index,
                                allCandidates = manual.candidates,
                                viewModel = viewModel,
                            )
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(listState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(4.dp),
                    )
                }
            }
        }

        // 从本地曲库选择目标歌曲弹窗
        if (showTrackSelector) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(AppPalette.Scrim)
                    .clickable { showTrackSelector = false },
                contentAlignment = Alignment.Center,
            ) {
                val modalShape = RoundedCornerShape(14.dp)
                Column(
                    modifier = Modifier
                        .width(620.dp)
                        .heightIn(max = 520.dp)
                        .shadow(elevation = 16.dp, shape = modalShape, clip = false)
                        .clip(modalShape)
                        .background(AppPalette.BgDialog)
                        .border(1.dp, AppPalette.Stroke, modalShape)
                        .clickable(enabled = false) {}
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("从本地曲库选择歌曲", style = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.Bold), color = AppPalette.TextPrimary)
                        ActionButton("关闭", onClick = { showTrackSelector = false })
                    }
                    SaltInputBox(
                        value = trackFilterQuery,
                        onValueChange = { trackFilterQuery = it },
                        placeholder = "搜索歌名、歌手或专辑...",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val shownTracks = remember(libraryTracks, trackFilterQuery) {
                        val q = trackFilterQuery.trim().lowercase()
                        if (q.isEmpty()) libraryTracks
                        else libraryTracks.filter {
                            it.title.lowercase().contains(q) ||
                                it.artist.lowercase().contains(q) ||
                                it.album.lowercase().contains(q)
                        }
                    }
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(shownTracks, key = { it.identity.fingerprintKey + "|" + it.spwTrackId }) { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(AppPalette.BgMain)
                                    .clickable {
                                        showTrackSelector = false
                                        viewModel.openManualMatchForTrack(item, autoTriggerSearch = true)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.title, style = SaltTheme.textStyles.main, color = AppPalette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${item.artist} · ${item.album}", style = SaltTheme.textStyles.sub, color = AppPalette.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Text("选择 →", style = SaltTheme.textStyles.sub, color = AppPalette.Accent)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ManualCandidateRow(
    scored: ScoredCandidate,
    index: Int,
    allCandidates: List<ScoredCandidate>,
    viewModel: CoverMatcherViewModel,
) {
    val manual by viewModel.manualState.collectAsState()
    val target = manual.selectedTrack
    val c = scored.candidate

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 1100.dp
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(AppPalette.BgMain)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                AsyncCoverBox(
                    source = CoverImageSource.RemoteUrl(c.previewThumbnailUrl) { viewModel.loadRemoteThumbnailBytes(it) },
                    modifier = Modifier.size(if (compact) 52.dp else 64.dp),
                    cornerRadius = 8.dp,
                    emptyText = "预览",
                )

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = c.albumName + (c.trackName?.let { " · 单曲《$it》" } ?: ""),
                        style = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.SemiBold),
                        color = AppPalette.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "艺术家：${c.artistName}   ·   年份：${c.releaseYear ?: "未知"}   ·   最高分辨率：${c.resolutionLabel}",
                        style = SaltTheme.textStyles.sub,
                        color = AppPalette.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = scored.score.explanation,
                        style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp),
                        color = AppPalette.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (!compact) {
                    ConfidenceBadge(scored.score.confidence, scored.score.totalScore)
                }
            }

            if (compact) {
                ConfidenceBadge(scored.score.confidence, scored.score.totalScore)
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ActionButton(
                    text = "大图预览",
                    enabled = target != null,
                    onClick = {
                        if (target != null) {
                            viewModel.openCoverPreview(
                                targetTracks = listOf(target),
                                candidates = allCandidates,
                                initialIndex = index,
                            )
                        }
                    },
                )
                ActionButton(
                    text = "仅此单曲",
                    enabled = target != null && !manual.applying,
                    onClick = {
                        if (target != null) {
                            viewModel.confirmApplyCandidate(
                                targetTracks = listOf(target),
                                scored = scored,
                                scope = CoverScope.TRACK_OVERRIDE,
                                closePreviewAfter = false,
                            )
                        }
                    },
                )
                if (target?.identity?.albumKey != null) {
                    ActionButton(
                        text = "应用全专辑",
                        primary = true,
                        enabled = !manual.applying,
                        onClick = {
                            viewModel.confirmApplyCandidate(
                                targetTracks = listOf(target),
                                scored = scored,
                                scope = CoverScope.ALBUM_DEFAULT,
                                closePreviewAfter = false,
                            )
                        },
                    )
                }
            }
        }
    }
}

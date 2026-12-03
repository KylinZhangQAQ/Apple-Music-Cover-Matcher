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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import com.applemusic.covermatcher.domain.ActiveCoverMapping
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.domain.LocalTrack
import com.applemusic.covermatcher.ui.CoverMatcherViewModel
import com.applemusic.covermatcher.ui.components.ActionButton
import com.applemusic.covermatcher.ui.components.AsyncCoverBox
import com.applemusic.covermatcher.ui.components.CoverImageSource
import com.applemusic.covermatcher.ui.components.FilterChipPill
import com.applemusic.covermatcher.ui.components.ModalConfirmOverlay
import com.applemusic.covermatcher.ui.components.SaltInputBox
import com.applemusic.covermatcher.ui.components.SectionCard
import com.applemusic.covermatcher.ui.components.SimpleCheckBox
import com.applemusic.covermatcher.ui.components.formatBytesReadable
import com.applemusic.covermatcher.ui.theme.AppPalette
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text

private enum class LibraryTab(val label: String) {
    ALBUMS("已匹配专辑默认封面"),
    TRACKS("已匹配单曲独立覆盖"),
}

private enum class SourceFilter(val label: String) {
    ALL("全部来源"),
    APPLE("Apple Music"),
    LOCAL("本地导入"),
}

/**
 * 页面四：独立封面库与批量管理页。
 *
 * 展示已匹配专辑与单曲缩略图、来源与尺寸信息、搜索筛选，以及删除、替换、恢复、批量重新匹配操作。
 */
@Composable
fun CoverLibraryPage(viewModel: CoverMatcherViewModel) {
    val repoSnapshot by viewModel.repository.snapshot.collectAsState()
    val libraryTracks by viewModel.libraryAdapter.libraryTracks.collectAsState()

    var activeTab by remember { mutableStateOf(LibraryTab.ALBUMS) }
    var sourceFilter by remember { mutableStateOf(SourceFilter.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedKeys by remember { mutableStateOf(setOf<String>()) }
    var pendingBatchDelete by remember { mutableStateOf(false) }

    val baseList = when (activeTab) {
        LibraryTab.ALBUMS -> repoSnapshot.albumMappings
        LibraryTab.TRACKS -> repoSnapshot.trackMappings
    }

    val filteredMappings = remember(baseList, sourceFilter, searchQuery) {
        val q = searchQuery.trim().lowercase()
        baseList.filter { item ->
            val matchSource = when (sourceFilter) {
                SourceFilter.ALL -> true
                SourceFilter.APPLE -> !item.asset.sourceUrl.startsWith("local://")
                SourceFilter.LOCAL -> item.asset.sourceUrl.startsWith("local://")
            }
            val matchText = q.isEmpty() ||
                item.titleOrAlbum.lowercase().contains(q) ||
                item.artistName.lowercase().contains(q) ||
                item.albumName.lowercase().contains(q)
            matchSource && matchText
        }
    }

    val selectedMappings = remember(filteredMappings, selectedKeys) {
        filteredMappings.filter { "${it.scope}:${it.targetKey}" in selectedKeys }
    }

    val deleteImpact = remember(selectedMappings, libraryTracks) {
        viewModel.batchMatchService.previewDeleteImpact(selectedMappings, libraryTracks)
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionCard(
                title = "独立封面资源库",
                subtitle = "专辑默认封面 ${repoSnapshot.albumMappings.size} 项 · 单曲独立覆盖 ${repoSnapshot.trackMappings.size} 项 · 去重物理图像 ${repoSnapshot.uniqueAssetCount} 张",
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ActionButton("打开封面存储文件夹", onClick = { viewModel.openDataFolderInExplorer() })
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val compact = maxWidth < 1200.dp
                    if (compact) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                LibraryTab.entries.forEach { tab ->
                                    FilterChipPill(
                                        text = tab.label,
                                        selected = activeTab == tab,
                                        onClick = {
                                            activeTab = tab
                                            selectedKeys = emptySet()
                                        },
                                    )
                                }
                            }
                            SaltInputBox(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = "搜索专辑名、歌名或艺术家...",
                                modifier = Modifier.fillMaxWidth(),
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SourceFilter.entries.forEach { sf ->
                                    FilterChipPill(
                                        text = sf.label,
                                        selected = sourceFilter == sf,
                                        onClick = { sourceFilter = sf },
                                    )
                                }
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            LibraryTab.entries.forEach { tab ->
                                FilterChipPill(
                                    text = tab.label,
                                    selected = activeTab == tab,
                                    onClick = {
                                        activeTab = tab
                                        selectedKeys = emptySet()
                                    },
                                )
                            }
                            SaltInputBox(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = "搜索专辑名、歌名或艺术家...",
                                modifier = Modifier.weight(1f),
                            )
                            SourceFilter.entries.forEach { sf ->
                                FilterChipPill(
                                    text = sf.label,
                                    selected = sourceFilter == sf,
                                    onClick = { sourceFilter = sf },
                                )
                            }
                        }
                    }
                }

                // 批量管理操作栏（窄窗口自动换行）
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val compact = maxWidth < 1200.dp
                    if (compact) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ActionButton(
                                    text = "全选当前列表 (${filteredMappings.size})",
                                    enabled = filteredMappings.isNotEmpty(),
                                    onClick = {
                                        selectedKeys = filteredMappings.map { "${it.scope}:${it.targetKey}" }.toSet()
                                    },
                                )
                                ActionButton(
                                    text = "清空选择",
                                    enabled = selectedKeys.isNotEmpty(),
                                    onClick = { selectedKeys = emptySet() },
                                )
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (activeTab == LibraryTab.TRACKS) {
                                    ActionButton(
                                        text = "批量恢复专辑默认封面 (${selectedMappings.size})",
                                        enabled = selectedMappings.isNotEmpty(),
                                        onClick = {
                                            viewModel.executeBatchRestoreTracksToAlbum(selectedMappings)
                                            selectedKeys = emptySet()
                                        },
                                    )
                                }
                                ActionButton(
                                    text = "批量重新匹配 (${selectedMappings.size})",
                                    enabled = selectedMappings.isNotEmpty(),
                                    onClick = {
                                        viewModel.executeBatchRematchMappings(selectedMappings)
                                        selectedKeys = emptySet()
                                    },
                                )
                                ActionButton(
                                    text = "批量删除独立封面 (${selectedMappings.size})",
                                    danger = true,
                                    enabled = selectedMappings.isNotEmpty(),
                                    onClick = { pendingBatchDelete = true },
                                )
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ActionButton(
                                    text = "全选当前列表 (${filteredMappings.size})",
                                    enabled = filteredMappings.isNotEmpty(),
                                    onClick = {
                                        selectedKeys = filteredMappings.map { "${it.scope}:${it.targetKey}" }.toSet()
                                    },
                                )
                                ActionButton(
                                    text = "清空选择",
                                    enabled = selectedKeys.isNotEmpty(),
                                    onClick = { selectedKeys = emptySet() },
                                )
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (activeTab == LibraryTab.TRACKS) {
                                    ActionButton(
                                        text = "批量恢复专辑默认封面 (${selectedMappings.size})",
                                        enabled = selectedMappings.isNotEmpty(),
                                        onClick = {
                                            viewModel.executeBatchRestoreTracksToAlbum(selectedMappings)
                                            selectedKeys = emptySet()
                                        },
                                    )
                                }
                                ActionButton(
                                    text = "批量重新匹配 (${selectedMappings.size})",
                                    enabled = selectedMappings.isNotEmpty(),
                                    onClick = {
                                        viewModel.executeBatchRematchMappings(selectedMappings)
                                        selectedKeys = emptySet()
                                    },
                                )
                                ActionButton(
                                    text = "批量删除独立封面 (${selectedMappings.size})",
                                    danger = true,
                                    enabled = selectedMappings.isNotEmpty(),
                                    onClick = { pendingBatchDelete = true },
                                )
                            }
                        }
                    }
                }
            }

            // 封面列表
            val listState = rememberLazyListState()
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(AppPalette.BgCard)
                    .border(1.dp, AppPalette.Stroke.copy(alpha = 0.5f), RoundedCornerShape(12.dp)),
            ) {
                if (filteredMappings.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = "当前分类下暂无独立封面记录",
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
                            items = filteredMappings,
                            key = { "${it.scope}:${it.targetKey}" },
                        ) { mapping ->
                            val itemKey = "${mapping.scope}:${mapping.targetKey}"
                            val checked = itemKey in selectedKeys
                            CoverMappingRow(
                                mapping = mapping,
                                checked = checked,
                                onCheckedChange = { next ->
                                    selectedKeys = if (next) selectedKeys + itemKey else selectedKeys - itemKey
                                },
                                onReplaceInSearch = {
                                    val track = findRepresentativeTrack(mapping, libraryTracks)
                                    viewModel.openManualMatchForTrack(track, autoTriggerSearch = true)
                                },
                                onDeleteOrRestore = {
                                    viewModel.removeSingleMapping(mapping)
                                    selectedKeys = selectedKeys - itemKey
                                },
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

        if (pendingBatchDelete) {
            ModalConfirmOverlay(
                title = "确认批量移除独立封面",
                message = "将移除已选中的 ${deleteImpact.selectedItemCount} 项独立封面映射，预计影响 ${deleteImpact.affectedTrackCount} 首歌曲" +
                    (if (deleteImpact.affectedAlbumCount > 0) "（${deleteImpact.affectedAlbumCount} 张专辑）" else "") +
                    "，使其恢复显示默认/原始封面。\n\n仅清理插件自有数据，原始音乐文件不会受任何影响。",
                confirmText = "确认移除",
                danger = true,
                onConfirm = {
                    pendingBatchDelete = false
                    viewModel.executeBatchDeleteMappings(selectedMappings)
                    selectedKeys = emptySet()
                },
                onCancel = { pendingBatchDelete = false },
            )
        }
    }
}

@Composable
private fun CoverMappingRow(
    mapping: ActiveCoverMapping,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onReplaceInSearch: () -> Unit,
    onDeleteOrRestore: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(AppPalette.BgMain)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SimpleCheckBox(checked = checked, onCheckedChange = onCheckedChange)

        AsyncCoverBox(
            source = CoverImageSource.LocalFile(mapping.absoluteThumbnailPath ?: mapping.absoluteCoverPath),
            modifier = Modifier.size(56.dp),
            cornerRadius = 8.dp,
        )

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = mapping.titleOrAlbum,
                style = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.SemiBold),
                color = AppPalette.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${mapping.artistName} · ${mapping.scope.label}",
                style = SaltTheme.textStyles.sub,
                color = AppPalette.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val originText = if (mapping.asset.sourceUrl.startsWith("local://")) {
                "本地导入图片"
            } else {
                "Apple Music (${mapping.asset.appleAlbumId ?: "Catalog"})"
            }
            Text(
                text = "$originText · ${mapping.asset.width}×${mapping.asset.height} px · ${formatBytesReadable(mapping.asset.byteSize)} · SHA256:${mapping.asset.sha256.take(8)}",
                style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp),
                color = AppPalette.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton("重新搜索替换", onClick = onReplaceInSearch)
            ActionButton(
                text = if (mapping.scope == CoverScope.TRACK_OVERRIDE) "恢复专辑封面" else "删除恢复原封面",
                danger = true,
                onClick = onDeleteOrRestore,
            )
        }
    }
}

private fun findRepresentativeTrack(
    mapping: ActiveCoverMapping,
    libraryTracks: List<LocalTrack>,
): LocalTrack {
    if (mapping.scope == CoverScope.TRACK_OVERRIDE) {
        libraryTracks.firstOrNull { it.identity.fingerprintKey == mapping.targetKey }?.let { return it }
    } else {
        libraryTracks.firstOrNull { it.identity.albumKey == mapping.targetKey }?.let { return it }
    }
    return LocalTrack(
        spwTrackId = mapping.spwTrackId.orEmpty(),
        title = mapping.titleOrAlbum,
        artist = mapping.artistName,
        album = mapping.albumName,
        path = mapping.normalizedPath.orEmpty(),
    )
}

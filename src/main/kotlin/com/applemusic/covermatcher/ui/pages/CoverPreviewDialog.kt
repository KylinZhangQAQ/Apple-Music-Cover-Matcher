package com.applemusic.covermatcher.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.ui.CoverMatcherViewModel
import com.applemusic.covermatcher.ui.PreviewSessionState
import com.applemusic.covermatcher.ui.components.ActionButton
import com.applemusic.covermatcher.ui.components.AsyncCoverBox
import com.applemusic.covermatcher.ui.components.ConfidenceBadge
import com.applemusic.covermatcher.ui.components.CoverImageSource
import com.applemusic.covermatcher.ui.components.FilterChipPill
import com.applemusic.covermatcher.ui.components.formatBytesReadable
import com.applemusic.covermatcher.ui.theme.AppPalette
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text

/**
 * 大图预览与对比模态框（支持“当前封面 vs Apple Music 候选封面对比”、多候选左右切换、尺寸与来源展示、分层确认应用）。
 *
 * 预览全过程严格只读/仅使用临时目录，绝不修改当前已生效封面映射。
 */
@Composable
fun CoverPreviewDialog(
    session: PreviewSessionState,
    viewModel: CoverMatcherViewModel,
) {
    val activeScored = session.activeScoredCandidate ?: return
    val candidate = activeScored.candidate
    val primaryTrack = session.targetTracks.first()
    val hasAlbumScope = primaryTrack.identity.albumKey != null

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AppPalette.Scrim)
            .clickable { viewModel.closePreview() },
        contentAlignment = Alignment.Center,
    ) {
        val cardShape = RoundedCornerShape(16.dp)
        Column(
            modifier = Modifier
                .widthIn(min = 680.dp, max = 960.dp)
                .fillMaxHeight(0.90f)
                .shadow(elevation = 16.dp, shape = cardShape, clip = false)
                .clip(cardShape)
                .background(AppPalette.BgDialog)
                .border(1.dp, AppPalette.Stroke, cardShape)
                .clickable(enabled = false) {}
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 顶部标题与模式切换栏
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "封面高清预览与对比",
                        style = SaltTheme.textStyles.main.copy(fontSize = 17.sp, fontWeight = FontWeight.Bold),
                        color = AppPalette.TextPrimary,
                    )
                    Text(
                        text = "目标歌曲：${primaryTrack.title} · ${primaryTrack.artist}" +
                            if (session.targetTracks.size > 1) "（共 ${session.targetTracks.size} 首同组歌曲）" else "",
                        style = SaltTheme.textStyles.sub,
                        color = AppPalette.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilterChipPill(
                        text = if (session.comparisonMode) "并排对比视图" else "候选大图独享",
                        selected = session.comparisonMode,
                        onClick = { viewModel.togglePreviewComparisonMode() },
                    )
                    ActionButton("关闭", onClick = { viewModel.closePreview() })
                }
            }

            // 多候选左右切换工具条
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(AppPalette.BgMain)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                ActionButton(
                    text = "← 上一个候选",
                    enabled = session.currentIndex > 0,
                    onClick = { viewModel.switchPreviewCandidate(session.currentIndex - 1) },
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "候选 ${session.currentIndex + 1} / ${session.candidates.size}",
                        style = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.SemiBold),
                        color = AppPalette.TextPrimary,
                    )
                    ConfidenceBadge(activeScored.score.confidence, activeScored.score.totalScore)
                }
                ActionButton(
                    text = "下一个候选 →",
                    enabled = session.currentIndex < session.candidates.lastIndex,
                    onClick = { viewModel.switchPreviewCandidate(session.currentIndex + 1) },
                )
            }

            // 中部大图展示区（对比模式 vs 独享大图模式）
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (session.comparisonMode) {
                    // 左侧：当前封面（已生效独立封面 或 SPW 原始内嵌封面）
                    Column(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        val currentMapping = session.currentEffectiveMapping
                        val leftLabel = when {
                            currentMapping != null -> "当前生效 (${currentMapping.scope.label})"
                            session.originalCoverBytes != null -> "当前封面 (SPW 原始内嵌封面)"
                            else -> "当前封面 (暂无内嵌封面)"
                        }
                        Text(leftLabel, style = SaltTheme.textStyles.sub.copy(fontWeight = FontWeight.SemiBold), color = AppPalette.TextSecondary)
                        Spacer(Modifier.height(8.dp))
                        val leftSource = when {
                            currentMapping != null -> CoverImageSource.LocalFile(currentMapping.absoluteCoverPath)
                            session.originalCoverBytes != null -> CoverImageSource.MemoryBytes("orig:${primaryTrack.spwTrackId}", session.originalCoverBytes)
                            else -> CoverImageSource.None
                        }
                        AsyncCoverBox(
                            source = leftSource,
                            modifier = Modifier.weight(1f, fill = false).aspectRatio(1f),
                            cornerRadius = 12.dp,
                            emptyText = "当前无封面",
                            contentScale = ContentScale.Fit,
                        )
                        Spacer(Modifier.height(6.dp))
                        val leftDetail = if (currentMapping != null) {
                            "${currentMapping.asset.width}×${currentMapping.asset.height} px · ${formatBytesReadable(currentMapping.asset.byteSize)}"
                        } else if (session.originalCoverBytes != null) {
                            "原始音频内嵌数据 · ${formatBytesReadable(session.originalCoverBytes.size.toLong())}"
                        } else {
                            "未检测到任何封面"
                        }
                        Text(leftDetail, style = SaltTheme.textStyles.sub, color = AppPalette.TextSecondary)
                    }
                }

                // 右侧（或全宽）：Apple Music 候选高清大图
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "Apple Music 候选封面 (${candidate.storefront})",
                        style = SaltTheme.textStyles.sub.copy(fontWeight = FontWeight.SemiBold),
                        color = AppPalette.AppleCrimson,
                    )
                    Spacer(Modifier.height(8.dp))
                    val previewLoaded = session.loadedPreview
                    val rightSource = when {
                        previewLoaded != null -> CoverImageSource.LocalFile(previewLoaded.temporaryImagePath)
                        else -> CoverImageSource.RemoteUrl(candidate.previewThumbnailUrl) { viewModel.loadRemoteThumbnailBytes(it) }
                    }
                    AsyncCoverBox(
                        source = rightSource,
                        modifier = Modifier.weight(1f, fill = false).aspectRatio(1f),
                        cornerRadius = 12.dp,
                        emptyText = if (session.loadingHighRes) "正在加载高清原图..." else (session.errorText ?: "预览不可用"),
                        contentScale = ContentScale.Fit,
                    )
                    Spacer(Modifier.height(6.dp))
                    val rightDetail = when {
                        session.loadingHighRes -> "正在获取高清预览尺寸..."
                        previewLoaded != null -> "实际尺寸 ${previewLoaded.width}×${previewLoaded.height} px · ${formatBytesReadable(previewLoaded.byteSize)}"
                        session.errorText != null -> session.errorText
                        else -> "预计最高 ${candidate.resolutionLabel}"
                    }
                    Text(rightDetail, style = SaltTheme.textStyles.sub, color = AppPalette.TextSecondary)
                }
            }

            // 候选元数据与来源说明面板
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(AppPalette.BgMain)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "${candidate.albumName} — ${candidate.artistName}" +
                        (candidate.releaseYear?.let { " ($it)" } ?: ""),
                    style = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.SemiBold),
                    color = AppPalette.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "来源：${candidate.sourceApi} (${candidate.storefront}) · Apple 专辑 ID: ${candidate.appleAlbumId} · ${activeScored.score.explanation}",
                    style = SaltTheme.textStyles.sub,
                    color = AppPalette.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // 底部确认与取消操作栏
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "提示：预览不会修改当前映射；确认应用后仅写入插件独立目录，原始音乐文件完全不变。",
                    style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp),
                    color = AppPalette.TextSecondary,
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton("取消", onClick = { viewModel.closePreview() })
                    ActionButton(
                        text = "仅应用此单曲",
                        onClick = {
                            viewModel.confirmApplyCandidate(
                                targetTracks = session.targetTracks,
                                scored = activeScored,
                                scope = CoverScope.TRACK_OVERRIDE,
                            )
                        },
                    )
                    if (hasAlbumScope) {
                        ActionButton(
                            text = "应用为专辑默认封面",
                            primary = true,
                            onClick = {
                                viewModel.confirmApplyCandidate(
                                    targetTracks = session.targetTracks,
                                    scored = activeScored,
                                    scope = CoverScope.ALBUM_DEFAULT,
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

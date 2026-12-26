package com.applemusic.covermatcher.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.applemusic.covermatcher.domain.MatchConfidence
import com.applemusic.covermatcher.ui.theme.AppPalette
import com.moriafly.salt.ui.Button
import com.moriafly.salt.ui.ButtonAppearance
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

object UiImageMemoryCache {
    private val cache = object : LinkedHashMap<String, ImageBitmap>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean =
            size > 96
    }

    @Synchronized
    fun get(key: String): ImageBitmap? = cache[key]

    @Synchronized
    fun put(key: String, bitmap: ImageBitmap) {
        cache[key] = bitmap
    }

    @Synchronized
    fun clear() = cache.clear()
}

sealed interface CoverImageSource {
    data object None : CoverImageSource
    data class LocalFile(val path: Path) : CoverImageSource
    data class MemoryBytes(val key: String, val bytes: ByteArray) : CoverImageSource
    data class RemoteUrl(val url: String, val loader: suspend (String) -> ByteArray?) : CoverImageSource
}

@Composable
fun AsyncCoverBox(
    source: CoverImageSource,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 10.dp,
    emptyText: String = "无封面",
    contentScale: ContentScale = ContentScale.Crop,
) {
    val sourceKey = when (source) {
        CoverImageSource.None -> "none"
        is CoverImageSource.LocalFile -> "file:${source.path.toAbsolutePath().normalize()}"
        is CoverImageSource.MemoryBytes -> "mem:${source.key}:${source.bytes.size}"
        is CoverImageSource.RemoteUrl -> "url:${source.url}"
    }

    val loadedBitmap by produceState<ImageBitmap?>(initialValue = UiImageMemoryCache.get(sourceKey), key1 = sourceKey) {
        if (source is CoverImageSource.None) {
            value = null
            return@produceState
        }
        UiImageMemoryCache.get(sourceKey)?.let {
            value = it
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            runCatching {
                val rawBytes: ByteArray? = when (source) {
                    CoverImageSource.None -> null
                    is CoverImageSource.LocalFile -> {
                        if (Files.isRegularFile(source.path)) Files.readAllBytes(source.path) else null
                    }
                    is CoverImageSource.MemoryBytes -> source.bytes
                    is CoverImageSource.RemoteUrl -> {
                        if (source.url.isNotBlank()) source.loader(source.url) else null
                    }
                }
                if (rawBytes == null || rawBytes.isEmpty()) return@runCatching null
                val awt = ImageIO.read(ByteArrayInputStream(rawBytes)) ?: return@runCatching null
                try {
                    awt.toComposeImageBitmap().also { UiImageMemoryCache.put(sourceKey, it) }
                } finally {
                    awt.flush()
                }
            }.getOrNull()
        }
    }

    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier
            .clip(shape)
            .background(AppPalette.BgCard)
            .border(1.dp, AppPalette.Stroke.copy(alpha = 0.6f), shape),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = loadedBitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = emptyText,
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
            )
        } else {
            Text(
                text = emptyText,
                style = SaltTheme.textStyles.sub,
                color = AppPalette.TextSecondary.copy(alpha = 0.7f),
                maxLines = 1,
            )
        }
    }
}

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    subtitle: String? = null,
    trailingHeader: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(AppPalette.BgCard)
            .border(1.dp, AppPalette.Stroke.copy(alpha = 0.5f), shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (title != null || trailingHeader != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    if (title != null) {
                        Text(
                            text = title,
                            style = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
                            color = AppPalette.TextPrimary,
                        )
                    }
                    if (!subtitle.isNullOrBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = subtitle,
                            style = SaltTheme.textStyles.sub,
                            color = AppPalette.TextSecondary,
                        )
                    }
                }
                trailingHeader?.invoke()
            }
        }
        content()
    }
}

@Composable
fun StatMetricCard(
    label: String,
    value: String,
    hint: String = "",
    accentColor: Color = AppPalette.AppleCrimson,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(AppPalette.BgCard)
            .border(1.dp, AppPalette.Stroke.copy(alpha = 0.5f), shape)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(accentColor))
            Text(text = label, style = SaltTheme.textStyles.sub, color = AppPalette.TextSecondary, maxLines = 1)
        }
        Text(
            text = value,
            style = SaltTheme.textStyles.main.copy(fontSize = 22.sp, fontWeight = FontWeight.Bold),
            color = AppPalette.TextPrimary,
            maxLines = 1,
        )
        if (hint.isNotBlank()) {
            Text(text = hint, style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp), color = AppPalette.TextSecondary, maxLines = 1)
        }
    }
}

@Composable
fun ActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
) {
    if (danger) {
        val bg = if (enabled) AppPalette.DangerRed.copy(alpha = 0.14f) else AppPalette.BgCard
        val fg = if (enabled) AppPalette.DangerRed else AppPalette.TextSecondary.copy(alpha = 0.45f)
        val shape = RoundedCornerShape(8.dp)
        Box(
            modifier = modifier
                .clip(shape)
                .background(bg)
                .border(1.dp, fg.copy(alpha = 0.35f), shape)
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = text, color = fg, style = SaltTheme.textStyles.main.copy(fontSize = 13.sp), maxLines = 1)
        }
    } else {
        Button(
            onClick = onClick,
            text = text,
            modifier = modifier,
            enabled = enabled,
            appearance = if (primary) ButtonAppearance.Filled else ButtonAppearance.Subtle,
            maxLines = 1,
        )
    }
}

@Composable
fun SaltInputBox(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    enabled: Boolean = true,
    onEnter: () -> Unit = {},
) {
    var focused by remember { mutableStateOf(false) }
    val borderColor by animateColorAsState(
        targetValue = if (focused) AppPalette.Accent else AppPalette.Stroke,
        animationSpec = tween(140),
        label = "input_border",
    )
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = modifier
            .heightIn(min = 38.dp)
            .clip(shape)
            .background(AppPalette.BgMain)
            .border(1.dp, borderColor, shape)
            .onFocusChanged { focused = it.hasFocus }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { evt ->
                    if (evt.type == KeyEventType.KeyDown && (evt.key == Key.Enter || evt.key == Key.NumPadEnter)) {
                        onEnter()
                        true
                    } else {
                        false
                    }
                },
            readOnly = !enabled,
            singleLine = true,
            textStyle = SaltTheme.textStyles.main.copy(color = AppPalette.TextPrimary, fontSize = 13.sp),
            cursorBrush = SolidColor(AppPalette.Accent),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        Text(placeholder, color = AppPalette.TextSecondary.copy(alpha = 0.65f), style = SaltTheme.textStyles.main.copy(fontSize = 13.sp))
                    }
                    inner()
                }
            },
        )
    }
}

@Composable
fun SaltToggleRow(
    title: String,
    summary: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 6.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, color = AppPalette.TextPrimary, style = SaltTheme.textStyles.main)
            if (summary.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(summary, color = AppPalette.TextSecondary, style = SaltTheme.textStyles.sub)
            }
        }
        val pillBg by animateColorAsState(
            if (checked) AppPalette.Accent else AppPalette.Stroke.copy(alpha = 0.7f),
            tween(150),
            label = "switch_bg",
        )
        Box(
            modifier = Modifier
                .width(44.dp)
                .height(24.dp)
                .clip(CircleShape)
                .background(pillBg)
                .padding(3.dp),
            contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(Modifier.size(18.dp).clip(CircleShape).background(Color.White))
        }
    }
}

@Composable
fun FilterChipPill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (selected) AppPalette.Accent.copy(alpha = 0.16f) else Color.Transparent
    val border = if (selected) AppPalette.Accent else AppPalette.Stroke
    val fg = if (selected) AppPalette.Accent else AppPalette.TextSecondary
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = fg, style = SaltTheme.textStyles.sub.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal))
    }
}

@Composable
fun ConfidenceBadge(confidence: MatchConfidence, score: Double? = null) {
    val color = when (confidence) {
        MatchConfidence.HIGH -> AppPalette.SuccessGreen
        MatchConfidence.MEDIUM -> AppPalette.WarningAmber
        MatchConfidence.LOW -> AppPalette.DangerRed
        MatchConfidence.UNMATCHED -> AppPalette.TextSecondary
    }
    val label = if (score != null && score > 0.0) {
        "${confidence.label} · ${score.toInt()}%"
    } else {
        confidence.label
    }
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.35f), shape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(label, color = color, style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium))
    }
}

@Composable
fun SimpleCheckBox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(5.dp)
    val bg = if (checked) AppPalette.Accent else Color.Transparent
    val border = if (checked) AppPalette.Accent else AppPalette.Stroke
    Box(
        modifier = Modifier
            .size(18.dp)
            .clip(shape)
            .background(bg)
            .border(1.5.dp, border, shape)
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Text("✓", color = Color.White, style = SaltTheme.textStyles.sub.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
        }
    }
}

@Composable
fun ModalConfirmOverlay(
    title: String,
    message: String,
    confirmText: String,
    danger: Boolean = false,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AppPalette.Scrim)
            .clickable(onClick = onCancel),
        contentAlignment = Alignment.Center,
    ) {
        val shape = RoundedCornerShape(14.dp)
        Column(
            modifier = Modifier
                .widthIn(min = 340.dp, max = 460.dp)
                .shadow(elevation = 16.dp, shape = shape, clip = false)
                .clip(shape)
                .background(AppPalette.BgDialog)
                .border(1.dp, AppPalette.Stroke, shape)
                .clickable(enabled = false) {}
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(title, style = SaltTheme.textStyles.main.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold), color = AppPalette.TextPrimary)
            Text(message, style = SaltTheme.textStyles.main.copy(fontSize = 13.sp), color = AppPalette.TextSecondary)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            ) {
                ActionButton("取消", onClick = onCancel)
                ActionButton(confirmText, onClick = onConfirm, primary = !danger, danger = danger)
            }
        }
    }
}

fun formatBytesReadable(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format("%.2f MB", mb)
    return String.format("%.2f GB", mb / 1024.0)
}

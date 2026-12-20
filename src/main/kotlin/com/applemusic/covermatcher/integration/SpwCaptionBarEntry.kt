@file:OptIn(
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class,
    androidx.compose.runtime.InternalComposeApi::class,
)

package com.applemusic.covermatcher.integration

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentComposer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path as ComposePath
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.ui.WorkspacePage
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import java.lang.classfile.ClassFile
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.invoke.MethodType
import java.lang.reflect.Method
import java.lang.reflect.Modifier as JvmModifier
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.zip.ZipFile

/**
 * SPW 主窗口顶部标题栏快捷图标入口集成器。
 *
 * 采用非独占的 HookRegistrar.afterComposable 追加按钮，因此与 SPW-Lyrics、AMLL-into-SPW 等插件
 * 同时启用时 100% 互不覆盖、并排共存！后台异步扫描宿主字节码，绝不阻塞插件启动。
 */
class SpwCaptionBarEntry(
    private val logger: PluginLogger,
    private val onOpenWorkspace: (WorkspacePage) -> Unit,
) : AutoCloseable {

    private data class MethodKey(val owner: String, val name: String, val descriptor: String)

    private data class DiscoveredCaption(
        val entryOwner: String,
        val entryMethod: String,
        val entryCaller: String,
        val captionControlMethod: Method,
    )

    private val scanner = Executors.newSingleThreadExecutor { r ->
        Thread(r, "am-cover-caption-scan").apply { isDaemon = true }
    }

    @Volatile
    private var closed = false

    @Volatile
    private var hookHandle: HookHandle? = null

    fun startAsync() {
        scanner.execute {
            if (closed) return@execute
            runCatching {
                if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) return@runCatching
                val hostClass = WorkshopApi.instance.javaClass
                val archive = SpwHostCoverTargets.locateHostArchive(hostClass) ?: return@runCatching
                val discovered = inspectCaptionTargets(archive, hostClass.classLoader) ?: return@runCatching
                if (closed) return@runCatching
                installHook(discovered)
            }.onFailure { err ->
                logger.debug("SpwCaptionBarEntry", "顶部栏快捷图标可选挂载未启用（可通过模组设置按钮或快捷键打开工作台）: ${err.message}")
            }
        }
    }

    private fun installHook(target: DiscoveredCaption) {
        hookHandle = WorkshopApi.hookRegistrar.afterComposable(
            className = target.entryOwner,
            methodName = target.entryMethod,
            inClass = target.entryCaller,
            parameterTypes = emptyList(),
        ) {
            CaptionBarButton(target.captionControlMethod)
        }
        logger.info("SpwCaptionBarEntry", "成功在 SPW 顶部标题栏追加「封面管理」快捷按钮")
    }

    @Composable
    private fun CaptionBarButton(captionControl: Method) {
        val iconSlot: @Composable BoxScope.() -> Unit = {
            Canvas(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(CAPTION_ICON_CONTAINER_DP),
            ) {
                drawCaptionMusicNote(CAPTION_ICON_COLOR)
            }
        }
        val onClick: () -> Unit = { onOpenWorkspace(WorkspacePage.HOME) }
        val composer = currentComposer
        invokeCaptionControlReflectively(captionControl, onClick, iconSlot, composer)
    }

    private fun invokeCaptionControlReflectively(
        captionControl: Method,
        onClick: () -> Unit,
        iconSlot: Any,
        composer: Any,
    ) {
        runCatching {
            captionControl.invoke(
                null,
                onClick,
                "Apple Music 封面管理",
                Modifier,
                true,
                null,
                0f,
                iconSlot,
                composer,
                0,
                32,
            )
        }
    }

    private fun inspectCaptionTargets(archive: Path, loader: ClassLoader): DiscoveredCaption? {
        val composeNoArgDesc = "(Landroidx/compose/runtime/Composer;I)V"
        val captionDesc = "(Lkotlin/jvm/functions/Function0;Ljava/lang/String;Landroidx/compose/ui/Modifier;ZLjava/lang/String;FLkotlin/jvm/functions/Function3;Landroidx/compose/runtime/Composer;II)V"
        val innerPrefix = "Lkotlin/jvm/functions/Function0;Ljava/lang/String;Landroidx/compose/ui/Modifier;ZLjava/lang/String;Lkotlin/jvm/functions/Function3;"

        data class ParsedMethod(val key: MethodKey, val flags: Int, val calls: List<MethodKey>)
        val methods = ArrayList<ParsedMethod>()

        val acceptBytes: (ByteArray) -> Unit = { bytes ->
            val ascii = String(bytes, StandardCharsets.ISO_8859_1)
            if (ascii.contains("androidx/compose/runtime/Composer")) {
                val model = ClassFile.of().parse(bytes)
                val owner = model.thisClass().asInternalName()
                for (m in model.methods()) {
                    val code = m.code().orElse(null) ?: continue
                    val calls = ArrayList<MethodKey>()
                    for (el in code) {
                        if (el is InvokeInstruction) {
                            calls += MethodKey(
                                el.owner().asInternalName(),
                                el.name().stringValue(),
                                el.type().stringValue(),
                            )
                        }
                    }
                    methods += ParsedMethod(
                        MethodKey(owner, m.methodName().stringValue(), m.methodType().stringValue()),
                        m.flags().flagsMask(),
                        calls,
                    )
                }
            }
        }

        if (Files.isDirectory(archive)) {
            Files.walk(archive).use { stream ->
                stream.filter { it.toString().endsWith(".class") }.forEach { acceptBytes(Files.readAllBytes(it)) }
            }
        } else if (Files.isRegularFile(archive)) {
            ZipFile(archive.toFile()).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.name.endsWith(".class")) {
                        zip.getInputStream(e).use { acceptBytes(it.readAllBytes()) }
                    }
                }
            }
        }

        val captionControlCandidates = methods.filter { b ->
            b.key.descriptor == captionDesc &&
                JvmModifier.isStatic(b.flags) &&
                b.calls.any { it.descriptor.contains(innerPrefix) }
        }
        val captionControl = captionControlCandidates.singleOrNull()?.key ?: return null

        val entryMethod = methods.filter { b ->
            b.key.descriptor == composeNoArgDesc && b.calls.contains(captionControl)
        }.singleOrNull()?.key ?: return null

        val callers = methods.filter { b ->
            b.key.owner != entryMethod.owner &&
                b.calls.contains(entryMethod) &&
                b.key.descriptor.contains("Landroidx/compose/runtime/Composer;")
        }.map { it.key.owner }.distinct()
        val callerOwner = callers.singleOrNull() ?: return null

        val callCount = methods.filter { it.key.owner == callerOwner }
            .flatMap { it.calls }
            .count { it == entryMethod }
        if (callCount != 1) return null

        val mt = MethodType.fromMethodDescriptorString(captionControl.descriptor, loader)
        val reflected = Class.forName(captionControl.owner.replace('/', '.'), false, loader)
            .getDeclaredMethod(captionControl.name, *mt.parameterArray())
            .apply { check(trySetAccessible()) }

        return DiscoveredCaption(
            entryOwner = entryMethod.owner.replace('/', '.'),
            entryMethod = entryMethod.name,
            entryCaller = callerOwner.replace('/', '.'),
            captionControlMethod = reflected,
        )
    }

    override fun close() {
        closed = true
        scanner.shutdownNow()
        runCatching { hookHandle?.unhook() }
        hookHandle = null
    }

    internal data class CaptionIconPixelMetrics(
        val density: Float,
        val containerPx: Float,
        val glyphWidthPx: Float,
        val glyphHeightPx: Float,
        val centerX: Float,
        val centerY: Float,
    )

    companion object {
        internal val CAPTION_ICON_CONTAINER_DP: Dp = 18.dp
        internal val CAPTION_ICON_COLOR: Color = Color(0xFFFA2D48)

        // 归一化矢量几何参数（在 [0, 1] x [0, 1] 画布内精确居中：X=[0.125, 0.875], Y=[0.11, 0.89]）
        private const val HEAD_W = 0.28f
        private const val HEAD_H = 0.21f
        private const val LEFT_HEAD_X = 0.125f
        private const val LEFT_HEAD_Y = 0.68f
        private const val RIGHT_HEAD_X = 0.585f
        private const val RIGHT_HEAD_Y = 0.61f
        private const val STEM_WIDTH = 0.10f
        private const val LEFT_STEM_X = 0.365f
        private const val RIGHT_STEM_X = 0.825f
        private const val LEFT_TOP_Y = 0.20f
        private const val RIGHT_TOP_Y = 0.11f
        private const val LEFT_BOTTOM_Y = 0.77f
        private const val RIGHT_BOTTOM_Y = 0.70f
        private const val BEAM_THICKNESS = 0.13f

        internal fun computePixelMetrics(density: Float): CaptionIconPixelMetrics {
            val containerPx = CAPTION_ICON_CONTAINER_DP.value * density
            val minX = LEFT_HEAD_X * containerPx
            val maxX = (RIGHT_STEM_X + STEM_WIDTH * 0.5f) * containerPx
            val minY = RIGHT_TOP_Y * containerPx
            val maxY = (LEFT_HEAD_Y + HEAD_H) * containerPx
            return CaptionIconPixelMetrics(
                density = density,
                containerPx = containerPx,
                glyphWidthPx = maxX - minX,
                glyphHeightPx = maxY - minY,
                centerX = (minX + maxX) * 0.5f,
                centerY = (minY + maxY) * 0.5f,
            )
        }

        internal fun DrawScope.drawCaptionMusicNote(tint: Color) {
            val s = minOf(size.width, size.height)
            if (s <= 0f) return
            val offsetX = (size.width - s) * 0.5f
            val offsetY = (size.height - s) * 0.5f
            val strokePx = s * STEM_WIDTH

            // 双音符竖杆
            drawLine(
                color = tint,
                start = Offset(offsetX + s * LEFT_STEM_X, offsetY + s * LEFT_TOP_Y),
                end = Offset(offsetX + s * LEFT_STEM_X, offsetY + s * LEFT_BOTTOM_Y),
                strokeWidth = strokePx,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = tint,
                start = Offset(offsetX + s * RIGHT_STEM_X, offsetY + s * RIGHT_TOP_Y),
                end = Offset(offsetX + s * RIGHT_STEM_X, offsetY + s * RIGHT_BOTTOM_Y),
                strokeWidth = strokePx,
                cap = StrokeCap.Round,
            )

            // 顶部倾斜连接横梁
            val halfStroke = strokePx * 0.5f
            val beamLeftX = offsetX + s * LEFT_STEM_X - halfStroke
            val beamRightX = offsetX + s * RIGHT_STEM_X + halfStroke
            val beamThicknessPx = s * BEAM_THICKNESS
            val beamPath = ComposePath().apply {
                moveTo(beamLeftX, offsetY + s * LEFT_TOP_Y)
                lineTo(beamRightX, offsetY + s * RIGHT_TOP_Y)
                lineTo(beamRightX, offsetY + s * RIGHT_TOP_Y + beamThicknessPx)
                lineTo(beamLeftX, offsetY + s * LEFT_TOP_Y + beamThicknessPx)
                close()
            }
            drawPath(path = beamPath, color = tint)

            // 左右椭圆符头
            drawOval(
                color = tint,
                topLeft = Offset(offsetX + s * LEFT_HEAD_X, offsetY + s * LEFT_HEAD_Y),
                size = Size(s * HEAD_W, s * HEAD_H),
            )
            drawOval(
                color = tint,
                topLeft = Offset(offsetX + s * RIGHT_HEAD_X, offsetY + s * RIGHT_HEAD_Y),
                size = Size(s * HEAD_W, s * HEAD_H),
            )
        }
    }
}

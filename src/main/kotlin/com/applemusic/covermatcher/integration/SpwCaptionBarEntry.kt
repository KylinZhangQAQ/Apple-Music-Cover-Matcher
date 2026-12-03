@file:OptIn(
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class,
    androidx.compose.runtime.InternalComposeApi::class,
)

package com.applemusic.covermatcher.integration

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentComposer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.ui.WorkspacePage
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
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
            Text(
                text = "♫",
                color = Color(0xFFFA2D48),
                style = SaltTheme.textStyles.main.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold),
                modifier = Modifier.align(Alignment.Center).size(18.dp),
            )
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
}

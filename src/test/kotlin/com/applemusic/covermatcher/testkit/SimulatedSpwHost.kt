@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.testkit

import androidx.compose.ui.graphics.ImageBitmap
import com.xuncorp.spw.workshop.api.ActionShortcut
import com.xuncorp.spw.workshop.api.KeyBindingManager
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.LyricsLine
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.PluginPermissionDeniedException
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.ContentHook
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.HookRegistrar
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import com.xuncorp.voxzen.tag.TagParser
import java.lang.reflect.Method
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Consumer

/**
 * 仿真 SPW 宿主运行时容器。
 *
 * 完整实现 WorkshopApi (Library / Playback / Manager / Ui / HookRegistrar) 及宿主 TagParser 调度管线，
 * 用于在独立 JVM 测试环境中对封面拦截、切歌同步、回退与停用恢复执行 100% 确定性验证。
 */
class SimulatedSpwHost(
    private val configRoot: Path,
) : WorkshopApi {

    val grantedPermissions = ConcurrentHashMap.newKeySet<PluginPermission>().apply {
        add(PluginPermission.LIBRARY_READ)
        add(PluginPermission.CLASS_TRANSFORM)
        add(PluginPermission.KEY_BINDINGS)
    }

    val tracks = ConcurrentHashMap<String, MediaItem>()
    val embeddedCoverBytes = ConcurrentHashMap<String, ByteArray>()
    val toasts = CopyOnWriteArrayList<Pair<String, WorkshopApi.Ui.ToastType>>()

    @Volatile
    var currentMediaItemValue: MediaItem? = null

    @Volatile
    var isPlayingValue: Boolean = false

    val simulatedHookRegistrar = SimulatedHookRegistrar()

    override val playback: WorkshopApi.Playback = object : WorkshopApi.Playback {
        override fun getCurrentMediaItem(): MediaItem? {
            requirePermission(PluginPermission.LIBRARY_READ)
            return currentMediaItemValue
        }

        override fun getLyricsLines(): List<LyricsLine> = emptyList()
        override fun changeExclusive(exclusive: Boolean) {}
        override fun pause() { isPlayingValue = false }
        override fun play() { isPlayingValue = true }
        override fun isPlaying(): Boolean = isPlayingValue
        override fun previous() {}
        override fun next() {}
        override fun seekTo(position: Long) {}
    }

    override val ui: WorkshopApi.Ui = object : WorkshopApi.Ui {
        override fun toast(text: String, type: WorkshopApi.Ui.ToastType) {
            toasts += text to type
        }
    }

    override val hookRegistrar: HookRegistrar = simulatedHookRegistrar

    override val manager: WorkshopApi.Manager = object : WorkshopApi.Manager {
        private val cfgManager = SimulatedConfigManager(configRoot)

        @Deprecated("Deprecated in API")
        override fun createConfigManager(pluginId: String): ConfigManager = cfgManager

        override fun createConfigManager(): ConfigManager = cfgManager

        override val keyBindingManager: KeyBindingManager = object : KeyBindingManager {
            val registered = ConcurrentHashMap<String, Runnable>()
            override fun register(
                actionId: String,
                title: String,
                defaultShortcut: ActionShortcut?,
                hasGlobal: Boolean,
                handler: Runnable,
            ): AutoCloseable {
                requirePermission(PluginPermission.KEY_BINDINGS)
                registered[actionId] = handler
                return AutoCloseable { registered.remove(actionId) }
            }

            override fun unregister(actionId: String) {
                registered.remove(actionId)
            }
        }

        override fun isPermissionGranted(permission: PluginPermission): Boolean =
            grantedPermissions.contains(permission)
    }

    override val library: WorkshopApi.Library = LibraryImpl()

    inner class LibraryImpl : WorkshopApi.Library {
        override fun getTrackById(id: String): CompletionStage<MediaItem?> {
            if (!grantedPermissions.contains(PluginPermission.LIBRARY_READ)) {
                return CompletableFuture.failedStage(
                    PluginPermissionDeniedException("com.applemusic.covermatcher", PluginPermission.LIBRARY_READ),
                )
            }
            return CompletableFuture.completedFuture(tracks[id])
        }

        @Suppress("UNCHECKED_CAST")
        override fun getCoverById(id: String): CompletionStage<ByteArray?> {
            val method = LibraryImpl::class.java.getMethod("getCoverById", String::class.java)
            return simulatedHookRegistrar.dispatch(
                method = method,
                receiver = this,
                args = arrayOf(id),
            ) { actualArgs ->
                val actualId = actualArgs[0] as String
                if (!grantedPermissions.contains(PluginPermission.LIBRARY_READ)) {
                    CompletableFuture.failedStage(
                        PluginPermissionDeniedException("com.applemusic.covermatcher", PluginPermission.LIBRARY_READ),
                    )
                } else {
                    CompletableFuture.completedFuture(embeddedCoverBytes[actualId]?.copyOf())
                }
            } as CompletionStage<ByteArray?>
        }

        override fun getAllTracks(): CompletionStage<List<MediaItem>> {
            if (!grantedPermissions.contains(PluginPermission.LIBRARY_READ)) {
                return CompletableFuture.failedStage(
                    PluginPermissionDeniedException("com.applemusic.covermatcher", PluginPermission.LIBRARY_READ),
                )
            }
            return CompletableFuture.completedFuture(tracks.values.sortedBy { it.id })
        }

        override fun getTracks(afterId: String?, limit: Int): CompletionStage<List<MediaItem>> {
            if (limit <= 0) return CompletableFuture.failedStage(IllegalArgumentException("limit must be positive"))
            if (!grantedPermissions.contains(PluginPermission.LIBRARY_READ)) {
                return CompletableFuture.failedStage(
                    PluginPermissionDeniedException("com.applemusic.covermatcher", PluginPermission.LIBRARY_READ),
                )
            }
            val sorted = tracks.values.sortedBy { it.id }
            val page = if (afterId == null) sorted.take(limit) else sorted.filter { it.id > afterId }.take(limit)
            return CompletableFuture.completedFuture(page)
        }
    }

    /**
     * 模拟宿主主播放界面通过 TagParser 加载歌曲封面的完整调用链。
     */
    fun loadMainPlayerCover(songPath: String, width: Int = 512, height: Int = 512): ImageBitmap? {
        val method = TagParser::class.java.getDeclaredMethod(
            "decodeEmbeddedArtwork",
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        return simulatedHookRegistrar.dispatch(
            method = method,
            receiver = TagParser,
            args = arrayOf(songPath, width, height),
        ) { actualArgs ->
            TagParser.decodeEmbeddedArtwork(
                actualArgs[0] as String,
                actualArgs[1] as Int,
                actualArgs[2] as Int,
            )
        } as? ImageBitmap
    }

    fun installAsGlobalInstance() {
        WorkshopApi.instance = this
    }

    private fun requirePermission(permission: PluginPermission) {
        if (!grantedPermissions.contains(permission)) {
            throw PluginPermissionDeniedException("com.applemusic.covermatcher", permission)
        }
    }

    class SimulatedHookRegistrar : HookRegistrar() {
        private data class RegisteredMethodHook(
            val className: String,
            val methodName: String,
            val parameterTypes: List<String>?,
            val callback: MethodHook,
        )

        private val methodHooks = CopyOnWriteArrayList<RegisteredMethodHook>()

        fun activeHookCount(): Int = methodHooks.size

        override fun hookMethod(
            className: String,
            methodName: String,
            parameterTypes: List<String>?,
            callback: MethodHook,
        ): HookHandle {
            val entry = RegisteredMethodHook(className, methodName, parameterTypes, callback)
            methodHooks.add(entry)
            return object : HookHandle {
                override fun unhook() {
                    methodHooks.remove(entry)
                }
            }
        }

        override fun replaceComposable(
            className: String,
            methodName: String,
            inClass: String,
            parameterTypes: List<String>?,
            priority: Int,
            content: ComposableHook,
        ): HookHandle = object : HookHandle {
            override fun unhook() {}
        }

        override fun afterComposable(
            className: String,
            methodName: String,
            inClass: String,
            parameterTypes: List<String>?,
            priority: Int,
            content: ComposableHook,
        ): HookHandle = object : HookHandle {
            override fun unhook() {}
        }

        override fun <S : Any> appendContent(
            className: String,
            methodName: String,
            inClass: String,
            parameter: String,
            scopeType: Class<S>,
            parameterTypes: List<String>?,
            priority: Int,
            content: ContentHook<S>,
        ): HookHandle = object : HookHandle {
            override fun unhook() {}
        }

        fun dispatch(
            method: Method,
            receiver: Any?,
            args: Array<Any?>,
            originalInvoker: (Array<Any?>) -> Any?,
        ): Any? {
            val paramNames = method.parameterTypes.map { it.name }
            val matching = methodHooks
                .filter { hook ->
                    hook.className == method.declaringClass.name &&
                        hook.methodName == method.name &&
                        (hook.parameterTypes == null || hook.parameterTypes == paramNames)
                }
                .sortedByDescending { it.callback.priority }

            if (matching.isEmpty()) {
                return originalInvoker(args)
            }

            val context = object : MethodHookParam() {
                override val method: Method = method
                override val thisObject: Any? = receiver
                override val args: Array<Any?> = args.copyOf()
                private var currentResult: Any? = null
                private var currentThrowable: Throwable? = null
                private var skipped: Boolean = false

                override val result: Any? get() = currentResult
                override val throwable: Throwable? get() = currentThrowable
                override val isOriginalSkipped: Boolean get() = skipped

                override fun setResult(result: Any?) {
                    currentResult = result
                    currentThrowable = null
                    skipped = true
                }

                override fun setThrowable(throwable: Throwable) {
                    currentThrowable = throwable
                    currentResult = null
                    skipped = true
                }

                override fun invokeOriginal(): Any? = originalInvoker(this.args)

                fun executeOriginalIfNeeded() {
                    if (!skipped) {
                        try {
                            currentResult = originalInvoker(this.args)
                        } catch (t: Throwable) {
                            currentThrowable = t
                        }
                    }
                }
            }

            val executedBefore = mutableListOf<RegisteredMethodHook>()
            for (hook in matching) {
                executedBefore += hook
                hook.callback.before(context)
                if (context.isOriginalSkipped) break
            }

            context.executeOriginalIfNeeded()

            for (hook in executedBefore.asReversed()) {
                hook.callback.after(context)
            }

            context.throwable?.let { throw it }
            return context.result
        }
    }

    private class SimulatedConfigManager(private val root: Path) : ConfigManager {
        private val helpers = ConcurrentHashMap<String, SimulatedConfigHelper>()
        private val listeners = CopyOnWriteArrayList<Pair<String, Consumer<ConfigHelper>>>()

        override fun getConfig(): ConfigHelper = getConfig("config.json")

        override fun getConfig(fileName: String): ConfigHelper =
            helpers.computeIfAbsent(fileName) { name ->
                val path = root.resolve(name)
                Files.createDirectories(path.parent)
                SimulatedConfigHelper(path) { helper ->
                    listeners.filter { it.first == name }.forEach { it.second.accept(helper) }
                }
            }

        override fun addConfigChangeListener(listener: Consumer<ConfigHelper>) {
            addConfigChangeListener("config.json", listener)
        }

        override fun addConfigChangeListener(fileName: String, listener: Consumer<ConfigHelper>) {
            listeners += fileName to listener
        }

        override fun removeConfigChangeListener(listener: Consumer<ConfigHelper>) {
            listeners.removeIf { it.second == listener }
        }
    }

    private class SimulatedConfigHelper(
        private val file: Path,
        private val onSaved: (ConfigHelper) -> Unit,
    ) : ConfigHelper {
        private val map = ConcurrentHashMap<String, Any>()

        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: String, defaultValue: T): T {
            val value = map[key] ?: return defaultValue
            return value as? T ?: defaultValue
        }

        override fun set(key: String, value: Any) {
            map[key] = value
        }

        override fun save(): Boolean {
            Files.createDirectories(file.parent)
            if (!Files.exists(file)) Files.writeString(file, "{}")
            onSaved(this)
            return true
        }

        override fun reload(): Boolean = true

        override fun getConfigPath(): Path = file
    }
}

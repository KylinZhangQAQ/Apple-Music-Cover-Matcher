package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException
import java.lang.classfile.ClassFile
import java.lang.classfile.CodeElement
import java.lang.classfile.instruction.ConstantInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.classfile.instruction.StoreInstruction
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.net.JarURLConnection
import java.net.URL
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Properties
import java.util.zip.ZipFile

/**
 * 结构化发现 SPW 宿主封面解码与主界面渲染 Hook 目标。
 *
 * 严格遵守不硬编码混淆方法名的原则，所有成员均通过唯一 JVM 参数签名或源码常量特征定位。
 */
class SpwHostCoverTargets(
    val tagParserReadImage: Method?,
    val tagParserSingleton: Any?,
    val libraryGetCoverById: Method?,
    val fullScreenCoverSite: ComposableCallSite?,
    val playbackMonitorSingleton: Any?,
    val artworkStateFlowField: Field?,
    val artworkGenerationField: Field?,
    val spwVersion: String,
    val tagParserReadImageBytes: List<Method> = emptyList(),
    val hostClassLoader: ClassLoader = SpwHostCoverTargets::class.java.classLoader,
    val audioCoverImageMethod: Method? = null,
    val loadAudioCoverMethod: Method? = null,
    val audioCoverGetVriMethod: Method? = null,
    val listCoverCallSites: List<ListCoverCallSite> = emptyList(),
    val supportsMethodHookReturnOverride: Boolean = true,
) {
    data class ComposableCallSite(
        val ownerClass: String,
        val methodName: String,
        val callerClass: String,
        val reflectedMethod: Method,
    )

    data class ListCoverCallSite(
        val role: String,
        val ownerClass: String,
        val methodName: String,
        val callerClass: String,
        val decodeSizePx: Int,
    )

    data class CompatibilityReport(
        val spwVersion: String,
        val tagParserHookReady: Boolean,
        val libraryCoverHookReady: Boolean,
        val fullScreenCoverHookReady: Boolean,
        val playbackMonitorReady: Boolean,
        val details: List<String>,
    ) {
        val isMainCoverSupported: Boolean
            get() = tagParserHookReady || fullScreenCoverHookReady
    }

    fun toReport(): CompatibilityReport {
        val details = buildList {
            if (tagParserReadImage != null) {
                if (supportsMethodHookReturnOverride) {
                    add("TagParser 封面解码方法已就绪: ${tagParserReadImage.declaringClass.name}.${tagParserReadImage.name}(String, int, int)")
                } else {
                    add("TagParser.readImage 保持原生透传（规避宿主 WorkshopMethodAdvice 返回值丢失缺陷，已由 PlaybackService/PlaybackMonitor/SMTC 统一同步接管）")
                }
            } else {
                add("TagParser 封面解码方法未找到（宿主版本可能变更或处于纯 API 环境）")
            }
            if (libraryGetCoverById != null) {
                if (supportsMethodHookReturnOverride) {
                    add("Library.getCoverById 封面字节接口已就绪: ${libraryGetCoverById.declaringClass.name}.${libraryGetCoverById.name}(String)")
                } else {
                    add("Library.getCoverById 保持原生透传（保护第三方统计/扩展插件封面读取兼容）")
                }
            } else {
                add("Library.getCoverById 接口未就绪")
            }
            if (tagParserReadImageBytes.isNotEmpty()) {
                if (supportsMethodHookReturnOverride) {
                    add(
                        "TagParser 字节封面读取方法已就绪: " +
                            tagParserReadImageBytes.joinToString("; ") {
                                "${it.declaringClass.name}.${it.name}(com.xuncorp.spc.v.Vri) -> byte[]"
                            },
                    )
                } else {
                    add("TagParser 字节封面读取保持原生透传（规避宿主 WorkshopMethodAdvice 返回值丢失缺陷）")
                }
            } else {
                add("TagParser 字节封面读取方法未找到（底部栏/列表 Coil 封面链路可能无法覆盖）")
            }
            if (fullScreenCoverSite != null) {
                add("主播放界面 FullScreenCover 组件已定位: ${fullScreenCoverSite.ownerClass}.${fullScreenCoverSite.methodName} <- ${fullScreenCoverSite.callerClass}")
            } else {
                add("FullScreenCover UI 调用点未启用（已由 TagParser 原生解码层接管）")
            }
            if (playbackMonitorSingleton != null) {
                add("PlaybackMonitor 状态流监控已识别")
            }
            if (audioCoverImageMethod != null && audioCoverGetVriMethod != null) {
                val roles = listCoverCallSites.joinToString(", ") { it.role }
                val loadSuffix = if (loadAudioCoverMethod != null) " + LoadAudioCover(无defaultMask统一入口)" else ""
                add(
                    "列表/专辑封面统一入口已就绪: ${audioCoverImageMethod.declaringClass.name}.${audioCoverImageMethod.name}$loadSuffix" +
                        if (roles.isNotBlank()) " (已确认调用方: $roles)" else "",
                )
            }
        }
        return CompatibilityReport(
            spwVersion = spwVersion,
            tagParserHookReady = tagParserReadImage != null,
            libraryCoverHookReady = libraryGetCoverById != null,
            fullScreenCoverHookReady = fullScreenCoverSite != null,
            playbackMonitorReady = playbackMonitorSingleton != null,
            details = details,
        )
    }

    companion object {
        private const val TAG = "HostCoverTargets"
        private const val TAG_PARSER_CLASS = "com.xuncorp.voxzen.tag.TagParser"
        private const val PLAYBACK_MONITOR_CLASS = "com.xuncorp.voxzen.service.PlaybackMonitor"
        private const val PLAYBACK_ARTWORK_STATE_CLASS = "com.xuncorp.voxzen.service.PlaybackArtworkState"
        private const val AUDIO_COVER_CLASS = "com.xuncorp.voxzen.image.AudioCover"
        private const val AUDIO_COVER_IMAGE_KT_CLASS = "com.xuncorp.voxzen.image.AudioCoverImageKt"
        private const val AUDIO_COVER_IMAGE_KT_INTERNAL = "com/xuncorp/voxzen/image/AudioCoverImageKt"
        private const val AUDIO_COVER_IMAGE_METHOD = "AudioCoverImage"
        private const val LOAD_AUDIO_COVER_METHOD = "LoadAudioCover"
        private const val TRACK_ITEM_TRACE = "com.xuncorp.voxzen.ui.screen.track.TrackItem"
        private const val ALBUM_COVER_TRACE = "com.xuncorp.voxzen.ui.screen.artist.AlbumCover"
        private const val ALBUM_TITLE_TRACE = "com.xuncorp.voxzen.ui.screen.album.AlbumTitle"
        private const val FULL_SCREEN_COVER_TRACE = "com.xuncorp.voxzen.ui.player.FullScreenCover (FullScreenCover.kt:"
        private const val FLOAT_COVER_CALLER_TRACE = "com.xuncorp.voxzen.ui.player.FloatPlaybackCover (FloatPlaybackCover.kt:"
        private const val FULL_SCREEN_COVER_DESCRIPTOR =
            "(Lkotlin/jvm/functions/Function0;ZZZLandroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;II)V"

        fun discover(
            spwVersion: String,
            hostClassLoader: ClassLoader = runCatching { WorkshopApi.instance.javaClass.classLoader }
                .getOrElse { SpwHostCoverTargets::class.java.classLoader },
            cacheFile: Path? = null,
            logger: PluginLogger? = null,
        ): SpwHostCoverTargets {
            // 1. Discover TagParser.(String, int, int)
            var tagParserMethod: Method? = null
            var tagParserInstance: Any? = null
            val tagParserClass = runCatching {
                Class.forName(TAG_PARSER_CLASS, false, hostClassLoader)
            }.getOrNull()

            if (tagParserClass != null) {
                runCatching {
                    tagParserMethod = uniqueMethod(
                        owner = tagParserClass,
                        isStatic = false,
                        parameterTypes = arrayOf(
                            String::class.java,
                            Int::class.javaPrimitiveType!!,
                            Int::class.javaPrimitiveType!!,
                        ),
                    )
                    tagParserInstance = singletonOrNull(tagParserClass)
                }.onFailure { error ->
                    logger?.warn(TAG, "TagParser 方法签名检查未唯一匹配，已跳过该目标", error)
                }
            }

            // 1b. Discover TagParser.readImageToByteArray(Vri) (非 OrThrow)
            //     注意：必须排除 readImageToByteArrayOrThrow*（其专供 DesktopAudioCoverFetcher 写入宿主
            //     cache/shared_cover 持久化磁盘缓存；拦截该方法会导致宿主把大量有封面的曲目永久缓存为
            //     voxzen:no-artwork:v1 或污染原缓存键，导致插件关闭甚至重启 SPW 后列表/专辑封面无法显示）。
            //     列表与专辑 Tab 封面已由 Compose UI Hook（afterComposable / replaceComposable）完全接管。
            var tagParserByteMethods: List<Method> = emptyList()
            if (tagParserClass != null) {
                val vriClass = runCatching {
                    Class.forName("com.xuncorp.spc.v.Vri", false, hostClassLoader)
                }.getOrNull()
                if (vriClass != null) {
                    tagParserByteMethods = tagParserClass.declaredMethods
                        .filter { method ->
                            !Modifier.isStatic(method.modifiers) &&
                                !method.isBridge &&
                                !method.isSynthetic &&
                                !method.name.contains("OrThrow", ignoreCase = true) &&
                                method.returnType == ByteArray::class.java &&
                                method.parameterTypes.contentEquals(arrayOf(vriClass))
                        }
                        .sortedBy { it.name }
                        .onEach { method -> runCatching { method.trySetAccessible() } }
                    if (tagParserByteMethods.isEmpty()) {
                        logger?.warn(TAG, "未找到 TagParser 的 (Vri) -> byte[] 封面读取方法")
                    } else {
                        logger?.info(
                            TAG,
                            "TagParser 字节封面读取方法: " +
                                tagParserByteMethods.joinToString("; ") { it.name },
                        )
                    }
                } else {
                    logger?.warn(TAG, "未找到宿主 Vri 类，无法发现 TagParser 字节封面读取方法")
                }
            }

            // 2. Discover WorkshopApi.library.getCoverById(String)
            val libraryCoverMethod = runCatching {
                val libraryImpl = WorkshopApi.library.javaClass
                libraryImpl.methods.firstOrNull { method ->
                    !Modifier.isStatic(method.modifiers) &&
                        method.name == "getCoverById" &&
                        method.parameterTypes.contentEquals(arrayOf(String::class.java))
                }?.apply { trySetAccessible() }
            }.getOrNull()

            // 3. Discover PlaybackMonitor & PlaybackArtworkState for live refresh support
            var monitorInstance: Any? = null
            var artworkFlowField: Field? = null
            var artworkGenField: Field? = null
            runCatching {
                val monitorClass = Class.forName(PLAYBACK_MONITOR_CLASS, false, hostClassLoader)
                val stateClass = Class.forName(PLAYBACK_ARTWORK_STATE_CLASS, false, hostClassLoader)
                monitorInstance = singletonOrNull(monitorClass)
                artworkFlowField = monitorClass.declaredFields.firstOrNull { field ->
                    !Modifier.isStatic(field.modifiers) && StateFlow::class.java.isAssignableFrom(field.type) &&
                        (field.genericType as? ParameterizedType)?.actualTypeArguments?.firstOrNull() == stateClass
                }?.apply { trySetAccessible() }
                artworkGenField = stateClass.declaredFields.singleOrNull { field ->
                    !Modifier.isStatic(field.modifiers) && !field.isSynthetic && field.type == Int::class.javaPrimitiveType
                }?.apply { trySetAccessible() }
            }.onFailure {
                logger?.debug(TAG, "PlaybackMonitor 可选状态流未命中: ${it.message}")
            }

            // 4. Discover FullScreenCover composable call site via bytecode trace (with disk cache)
            val fullScreenCoverSite = if (tagParserClass != null) {
                runCatching {
                    discoverFullScreenCover(tagParserClass, hostClassLoader, spwVersion, cacheFile, logger)
                }.onFailure {
                    logger?.debug(TAG, "FullScreenCover 可选 UI Hook 未命中: ${it.message}")
                }.getOrNull()
            } else {
                null
            }

            // 5. Discover AudioCoverImage / LoadAudioCover list/album cover call sites (TrackItem / AlbumCover / AlbumContentScreen)
            var audioCoverImageMethod: Method? = null
            var loadAudioCoverMethod: Method? = null
            var audioCoverGetVriMethod: Method? = null
            var listCoverCallSites: List<ListCoverCallSite> = emptyList()
            if (tagParserClass != null) {
                runCatching {
                    val audioCoverClass = Class.forName(AUDIO_COVER_CLASS, false, hostClassLoader)
                    val audioCoverImageKtClass = Class.forName(AUDIO_COVER_IMAGE_KT_CLASS, false, hostClassLoader)
                    audioCoverGetVriMethod = audioCoverClass.declaredMethods.firstOrNull { method ->
                        !Modifier.isStatic(method.modifiers) &&
                            method.name == "getVri" &&
                            method.parameterCount == 0
                    }?.apply { trySetAccessible() }
                    audioCoverImageMethod = audioCoverImageKtClass.declaredMethods.firstOrNull { method ->
                        Modifier.isStatic(method.modifiers) &&
                            method.name == AUDIO_COVER_IMAGE_METHOD &&
                            method.parameterCount == 9 &&
                            method.parameterTypes.firstOrNull() == audioCoverClass
                    }?.apply { trySetAccessible() }
                    // SPW 1.21.0+ 在 AudioCoverImage 内解析完默认参数后调用 8 参数无 defaultMask 的 LoadAudioCover：
                    // 当 AlbumContentScreen / AlbumCover 以 defaultMask=4 调用 AudioCoverImage 时，replaceComposable
                    // 会被宿主 WorkshopUiHookTransformer 跳过；而拦截无 defaultMask 的 LoadAudioCover 可 100% 稳定覆盖专辑详情页、专辑列表与歌曲列表。
                    loadAudioCoverMethod = audioCoverImageKtClass.declaredMethods.firstOrNull { method ->
                        Modifier.isStatic(method.modifiers) &&
                            method.name == LOAD_AUDIO_COVER_METHOD &&
                            method.parameterCount == 8 &&
                            method.parameterTypes.firstOrNull() == audioCoverClass
                    }?.apply { trySetAccessible() }
                    if (audioCoverImageMethod != null && audioCoverGetVriMethod != null) {
                        val listCacheFile = cacheFile?.parent?.resolve("host-list-cover-targets.properties")
                        listCoverCallSites = discoverListCoverCallSites(
                            anchor = tagParserClass,
                            spwVersion = spwVersion,
                            cacheFile = listCacheFile,
                            logger = logger,
                        )
                    }
                }.onFailure { error ->
                    logger?.debug(TAG, "AudioCoverImage 列表缩略图调用点发现跳过: ${error.message}")
                }
            }

            val supportsReturnOverride = inspectMethodHookReturnOverrideSupport(hostClassLoader, logger)

            return SpwHostCoverTargets(
                tagParserReadImage = tagParserMethod,
                tagParserSingleton = tagParserInstance,
                libraryGetCoverById = libraryCoverMethod,
                fullScreenCoverSite = fullScreenCoverSite,
                playbackMonitorSingleton = monitorInstance,
                artworkStateFlowField = artworkFlowField,
                artworkGenerationField = artworkGenField,
                spwVersion = spwVersion,
                tagParserReadImageBytes = tagParserByteMethods,
                hostClassLoader = hostClassLoader,
                audioCoverImageMethod = audioCoverImageMethod,
                loadAudioCoverMethod = loadAudioCoverMethod,
                audioCoverGetVriMethod = audioCoverGetVriMethod,
                listCoverCallSites = listCoverCallSites,
                supportsMethodHookReturnOverride = supportsReturnOverride,
            )
        }

        /**
         * 检测 SPW 宿主 `WorkshopMethodAdvice.exit` 是否真正将 `MethodHookParam.getResult()`
         * 写回 `@Advice.Return` 参数槽 1（`astore 1`）。
         *
         * 在 SPW 1.19.3 / 1.20.0 中，宿主 R8/ProGuard 将 `returnValue = frame.getResult()` 优化为 `pop`，
         * 导致所有非 void 方法的 `MethodHook.before() { call.setResult(x) }` 跳过原方法体后永远返回 `null`，
         * 进而破坏所有第三方插件（SPW-Listen-Stats、SPW-island、salt-artist 等）对
         * `WorkshopApi.library.getCoverById` 的正常调用。
         */
        internal fun inspectMethodHookReturnOverrideSupport(
            hostClassLoader: ClassLoader,
            logger: PluginLogger? = null,
        ): Boolean {
            val resource = "com/xuncorp/voxzen/workshop/hooks/WorkshopMethodAdvice.class"
            val bytes = runCatching {
                hostClassLoader.getResourceAsStream(resource)?.use { it.readAllBytes() }
            }.getOrNull() ?: return true
            return runCatching {
                val supported = checkAdviceExitWritesReturnSlot(bytes)
                if (!supported) {
                    logger?.info(
                        TAG,
                        "检测到宿主 WorkshopMethodAdvice.exit 未写回 @Advice.Return 槽位，将保持 Library.getCoverById 与 TagParser.readImageToByteArray 原生透传以兼容第三方插件",
                    )
                }
                supported
            }.getOrDefault(true)
        }

        internal fun checkAdviceExitWritesReturnSlot(classBytes: ByteArray): Boolean {
            val model = ClassFile.of().parse(classBytes)
            val exitMethod = model.methods().firstOrNull { method ->
                method.methodName().stringValue() == "exit" &&
                    method.methodType().stringValue() ==
                    "(Lcom/xuncorp/voxzen/workshop/hooks/WorkshopMethodFrame;Ljava/lang/Object;Ljava/lang/Throwable;)V"
            } ?: return true
            val code = exitMethod.code().orElse(null) ?: return true
            for (element in code) {
                if (element is StoreInstruction && element.slot() == 1) {
                    return true
                }
            }
            return false
        }

        private fun discoverFullScreenCover(
            anchor: Class<*>,
            loader: ClassLoader,
            spwVersion: String,
            cacheFile: Path?,
            logger: PluginLogger?,
        ): ComposableCallSite? {
            val archive = locateHostArchive(anchor) ?: return null
            val fingerprint = buildFingerprint(spwVersion, archive)

            if (cacheFile != null && Files.isRegularFile(cacheFile)) {
                runCatching {
                    val props = Properties().apply {
                        Files.newInputStream(cacheFile).use(::load)
                    }
                    if (props.getProperty("fingerprint") == fingerprint) {
                        val owner = props.getProperty("owner")
                        val method = props.getProperty("method")
                        val caller = props.getProperty("caller")
                        if (!owner.isNullOrBlank() && !method.isNullOrBlank() && !caller.isNullOrBlank()) {
                            return resolveComposableSite(owner, method, caller, loader)
                        }
                    }
                }.onFailure {
                    logger?.debug(TAG, "宿主 UI 目标缓存失效，将重新扫描: ${it.message}")
                }
            }

            val candidates = mutableListOf<ByteArray>()
            if (Files.isDirectory(archive)) {
                Files.walk(archive).use { stream ->
                    stream.filter { it.toString().endsWith(".class") }.forEach { path ->
                        val bytes = Files.readAllBytes(path)
                        val ascii = String(bytes, StandardCharsets.ISO_8859_1)
                        if (ascii.contains(FULL_SCREEN_COVER_TRACE) || ascii.contains(FLOAT_COVER_CALLER_TRACE)) {
                            candidates += bytes
                        }
                    }
                }
            } else if (Files.isRegularFile(archive)) {
                ZipFile(archive.toFile()).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (!entry.name.endsWith(".class")) continue
                        val bytes = zip.getInputStream(entry).use { it.readAllBytes() }
                        val ascii = String(bytes, StandardCharsets.ISO_8859_1)
                        if (ascii.contains(FULL_SCREEN_COVER_TRACE) || ascii.contains(FLOAT_COVER_CALLER_TRACE)) {
                            candidates += bytes
                        }
                    }
                }
            }
            if (candidates.isEmpty()) return null

            val models = candidates.map { ClassFile.of().parse(it) }
            val matchedMethods = buildList {
                for (model in models) {
                    for (method in model.methods()) {
                        if (method.methodType().stringValue() == FULL_SCREEN_COVER_DESCRIPTOR &&
                            hasStringPrefix(method, FULL_SCREEN_COVER_TRACE)
                        ) {
                            add(model.thisClass().asInternalName() to method.methodName().stringValue())
                        }
                    }
                }
            }
            if (matchedMethods.size != 1) return null
            val (ownerInternal, methodName) = matchedMethods.single()

            val callers = buildList {
                for (model in models) {
                    if (model.methods().none { hasStringPrefix(it, FLOAT_COVER_CALLER_TRACE) }) continue
                    var callCount = 0
                    for (method in model.methods()) {
                        val code = method.code().orElse(null) ?: continue
                        for (element: CodeElement in code) {
                            if (element is InvokeInstruction &&
                                element.owner().asInternalName() == ownerInternal &&
                                element.name().stringValue() == methodName &&
                                element.type().stringValue() == FULL_SCREEN_COVER_DESCRIPTOR
                            ) {
                                callCount++
                            }
                        }
                    }
                    if (callCount == 1) {
                        add(model.thisClass().asInternalName().replace('/', '.'))
                    }
                }
            }
            if (callers.size != 1) return null

            val site = resolveComposableSite(ownerInternal.replace('/', '.'), methodName, callers.single(), loader)
            if (cacheFile != null) {
                runCatching {
                    Files.createDirectories(cacheFile.parent)
                    val props = Properties().apply {
                        setProperty("fingerprint", fingerprint)
                        setProperty("owner", site.ownerClass)
                        setProperty("method", site.methodName)
                        setProperty("caller", site.callerClass)
                    }
                    Files.newOutputStream(cacheFile).use { props.store(it, "SPW Cover Matcher Host Targets") }
                }
            }
            return site
        }

        private fun discoverListCoverCallSites(
            anchor: Class<*>,
            spwVersion: String,
            cacheFile: Path?,
            logger: PluginLogger?,
        ): List<ListCoverCallSite> {
            val archive = locateHostArchive(anchor) ?: return emptyList()
            val fingerprint = buildFingerprint(spwVersion, archive)

            val roleSpecs = listOf(
                Triple("TrackItem", TRACK_ITEM_TRACE, 192),
                Triple("AlbumCover", ALBUM_COVER_TRACE, 384),
                Triple("AlbumContentScreen", ALBUM_TITLE_TRACE, 512),
            )

            if (cacheFile != null && Files.isRegularFile(cacheFile)) {
                runCatching {
                    val props = Properties().apply {
                        Files.newInputStream(cacheFile).use(::load)
                    }
                    if (props.getProperty("fingerprint") == fingerprint) {
                        val cached = roleSpecs.mapNotNull { (role, _, sizePx) ->
                            val caller = props.getProperty("caller.$role")?.takeIf(String::isNotBlank)
                                ?: return@mapNotNull null
                            ListCoverCallSite(
                                role = role,
                                ownerClass = AUDIO_COVER_IMAGE_KT_CLASS,
                                methodName = AUDIO_COVER_IMAGE_METHOD,
                                callerClass = caller,
                                decodeSizePx = sizePx,
                            )
                        }
                        if (cached.isNotEmpty()) {
                            return cached
                        }
                    }
                }.onFailure {
                    logger?.debug(TAG, "列表封面调用点缓存失效，将重新扫描: ${it.message}")
                }
            }

            val candidates = mutableListOf<ByteArray>()
            if (Files.isDirectory(archive)) {
                Files.walk(archive).use { stream ->
                    stream.filter { it.toString().endsWith(".class") }.forEach { path ->
                        val bytes = Files.readAllBytes(path)
                        val ascii = String(bytes, StandardCharsets.ISO_8859_1)
                        if (ascii.contains(AUDIO_COVER_IMAGE_KT_INTERNAL)) {
                            candidates += bytes
                        }
                    }
                }
            } else if (Files.isRegularFile(archive)) {
                ZipFile(archive.toFile()).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (!entry.name.endsWith(".class") || entry.name.startsWith("META-INF/versions/")) continue
                        val bytes = zip.getInputStream(entry).use { it.readAllBytes() }
                        val ascii = String(bytes, StandardCharsets.ISO_8859_1)
                        if (ascii.contains(AUDIO_COVER_IMAGE_KT_INTERNAL)) {
                            candidates += bytes
                        }
                    }
                }
            }
            if (candidates.isEmpty()) return emptyList()

            val discoveredByRole = LinkedHashMap<String, MutableList<String>>()
            for (bytes in candidates) {
                val model = runCatching { ClassFile.of().parse(bytes) }.getOrNull() ?: continue
                val internalName = model.thisClass().asInternalName()
                if (internalName == AUDIO_COVER_IMAGE_KT_INTERNAL) continue

                var callCount = 0
                for (method in model.methods()) {
                    val code = method.code().orElse(null) ?: continue
                    for (element: CodeElement in code) {
                        if (element is InvokeInstruction &&
                            element.owner().asInternalName() == AUDIO_COVER_IMAGE_KT_INTERNAL &&
                            element.name().stringValue() == AUDIO_COVER_IMAGE_METHOD
                        ) {
                            callCount++
                        }
                    }
                }
                if (callCount != 1) continue

                val matchedRole = roleSpecs.firstOrNull { (_, tracePrefix, _) ->
                    model.methods().any { hasStringPrefix(it, tracePrefix) }
                } ?: continue

                discoveredByRole
                    .getOrPut(matchedRole.first) { mutableListOf() }
                    .add(internalName.replace('/', '.'))
            }

            val resolved = roleSpecs.mapNotNull { (role, _, sizePx) ->
                val callers = discoveredByRole[role].orEmpty()
                if (callers.size != 1) return@mapNotNull null
                ListCoverCallSite(
                    role = role,
                    ownerClass = AUDIO_COVER_IMAGE_KT_CLASS,
                    methodName = AUDIO_COVER_IMAGE_METHOD,
                    callerClass = callers.single(),
                    decodeSizePx = sizePx,
                )
            }

            if (cacheFile != null && resolved.isNotEmpty()) {
                runCatching {
                    Files.createDirectories(cacheFile.parent)
                    val props = Properties().apply {
                        setProperty("fingerprint", fingerprint)
                        resolved.forEach { site ->
                            setProperty("caller.${site.role}", site.callerClass)
                        }
                    }
                    Files.newOutputStream(cacheFile).use { props.store(it, "SPW Cover Matcher List Cover Targets") }
                }
            }
            return resolved
        }

        private fun resolveComposableSite(
            ownerClass: String,
            methodName: String,
            callerClass: String,
            loader: ClassLoader,
        ): ComposableCallSite {
            val owner = Class.forName(ownerClass, false, loader)
            val reflected = owner.getDeclaredMethod(
                methodName,
                Class.forName("kotlin.jvm.functions.Function0", false, loader),
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Class.forName("androidx.compose.ui.Modifier", false, loader),
                Class.forName("androidx.compose.runtime.Composer", false, loader),
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            ).apply { check(trySetAccessible()) }
            return ComposableCallSite(ownerClass, methodName, callerClass, reflected)
        }

        private fun hasStringPrefix(method: java.lang.classfile.MethodModel, prefix: String): Boolean {
            val code = method.code().orElse(null) ?: return false
            for (element in code) {
                if (element is ConstantInstruction) {
                    val value: Any = element.constantValue()
                    if (value is String && value.startsWith(prefix)) return true
                }
            }
            return false
        }

        private fun buildFingerprint(spwVersion: String, archive: Path): String {
            val size = runCatching { if (Files.isRegularFile(archive)) Files.size(archive) else -1L }.getOrDefault(-1L)
            val mtime = runCatching { Files.getLastModifiedTime(archive).toMillis() }.getOrDefault(-1L)
            return "$spwVersion|$archive|$size|$mtime"
        }

        fun locateHostArchive(anchor: Class<*>): Path? {
            val entry = anchor.name.replace('.', '/') + ".class"
            val candidates = LinkedHashSet<Path>()
            runCatching {
                anchor.protectionDomain?.codeSource?.location?.let { addUrlCandidate(candidates, it, entry, false) }
            }
            runCatching {
                anchor.getResource("/$entry")?.let { addUrlCandidate(candidates, it, entry, true) }
            }
            var loader: ClassLoader? = anchor.classLoader
            while (loader != null) {
                if (loader is URLClassLoader) {
                    loader.urLs.forEach { addUrlCandidate(candidates, it, entry, false) }
                }
                loader = loader.parent
            }
            System.getProperty("java.class.path", "")
                .split(File.pathSeparator)
                .filter(String::isNotBlank)
                .forEach { cp ->
                    runCatching { candidates.add(Path.of(cp).toAbsolutePath().normalize()) }
                }
            for (path in candidates) {
                if (Files.isDirectory(path)) {
                    if (Files.isRegularFile(path.resolve(entry))) return path
                } else if (Files.isRegularFile(path)) {
                    runCatching {
                        ZipFile(path.toFile()).use { zip ->
                            if (zip.getEntry(entry) != null) return path
                        }
                    }
                }
            }
            return null
        }

        private fun addUrlCandidate(paths: MutableSet<Path>, url: URL, entry: String, isClassResource: Boolean) {
            runCatching {
                when (url.protocol) {
                    "jar" -> {
                        val conn = url.openConnection() as JarURLConnection
                        conn.useCaches = false
                        addUrlCandidate(paths, conn.jarFileURL, entry, false)
                    }
                    "file" -> {
                        var path: Path? = Path.of(url.toURI())
                        if (isClassResource) {
                            repeat(entry.split('/').size) {
                                path = path?.parent
                            }
                        }
                        path?.let { paths.add(it.toAbsolutePath().normalize()) }
                    }
                }
            }
        }

        private fun uniqueMethod(owner: Class<*>, isStatic: Boolean, parameterTypes: Array<Class<*>>): Method {
            val matches = owner.declaredMethods.filter { m ->
                !m.isBridge && !m.isSynthetic &&
                    Modifier.isStatic(m.modifiers) == isStatic &&
                    !m.returnType.isPrimitive &&
                    m.returnType != Void.TYPE &&
                    m.parameterTypes.contentEquals(parameterTypes)
            }
            if (matches.size != 1) {
                throw IOException("${owner.name} 参数签名 ${parameterTypes.contentToString()} 期望唯一方法，实际找到 ${matches.size} 个")
            }
            return matches.single().apply { check(trySetAccessible()) }
        }

        private fun singletonOrNull(owner: Class<*>): Any? {
            val field = owner.declaredFields.singleOrNull {
                Modifier.isStatic(it.modifiers) && it.type == owner
            } ?: return null
            field.trySetAccessible()
            return field.get(null)
        }
    }
}

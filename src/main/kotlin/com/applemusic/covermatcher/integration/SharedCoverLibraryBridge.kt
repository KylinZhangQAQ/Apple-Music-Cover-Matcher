@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.shared.CoverQuery
import com.applemusic.covermatcher.shared.CoverResolution
import com.applemusic.covermatcher.shared.CoverResolver
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.lang.reflect.Field
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/**
 * 第三方插件封面共享适配桥（通用接口层，零硬编码任何第三方插件 ID 或混淆符号名）。
 *
 * 工作原理：
 * 1. 所有第三方插件（SPW-Listen-Stats、SPW-island、salt-artist、AMLL-into-SPW 等）均通过
 *    官方公共 API `WorkshopApi.library.getCoverById(trackId)` 获取专辑封面字节。
 * 2. 绝不替换 `WorkshopApi.instance`（保留宿主原始对象与 ProtectionDomain/codeSource，
 *    确保 SPW-Listen-Stats、Salt Artist、AMLL-into-SPW 等插件的宿主字节码发现完全不受影响）。
 * 3. 在 SPW 1.19.3 / 1.20.0 中，由于宿主 `WorkshopMethodAdvice.exit` 存在 R8 优化缺陷
 *    （`setResult(nonNull)` 返回 `null`），本适配桥不调用 `MethodHookParam.setResult(...)`：
 *    - 通过结构化反射发现 `WorkshopApi.library` 内部异步执行协程类（持有 `PluginWrapper` + `Function1` 字段）
 *      与 `getCoverById` 协程块类（实现 `Function1<Continuation<? super byte[]>, Object>` 且持有 `String` trackId 字段）；
 *    - 通过官方 `WorkshopApi.hookRegistrar.hookMethod` 观察 `runAsync` 协程首次进入 `invokeSuspend` 时，
 *      仅将 `block` 字段替换为轻量委派包装器（不跳过原方法、不修改返回值）：
 *      * 宿主自身的 `PluginPermission.LIBRARY_READ` 权限校验依然对真实调用方插件原样生效；
 *      * 已匹配曲目在宿主 `Dispatchers.IO` 线程直接返回 `CoverResolver` 共享字节缓存中的 Apple Music 封面；
 *      * 用户已删除（UserExcluded）或未匹配（Miss）曲目原样执行宿主原始 `block` 读取原生内嵌封面。
 * 4. 插件停用/卸载时通过 `HookHandle.close()` 彻底释放，零残留。
 */
class SharedCoverLibraryBridge(
    private val coverResolver: CoverResolver,
    private val isOverrideEnabled: () -> Boolean,
    private val logger: PluginLogger,
) : AutoCloseable {

    internal data class DiscoveredLibraryCoroutineTargets(
        val runAsyncLambdaClass: Class<*>,
        val labelField: Field,
        val blockField: Field,
        val getCoverByIdLambdaClass: Class<*>,
        val trackIdField: Field,
    )

    private val active = AtomicBoolean(false)
    private val hitLogBudget = AtomicInteger(0)
    private val fallbackLogBudget = AtomicInteger(0)

    @Volatile
    private var hookHandle: HookHandle? = null

    @Synchronized
    fun install(): Boolean {
        if (active.get()) return true

        val hasTransformPermission = runCatching {
            WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)
        }.getOrDefault(false)
        if (!hasTransformPermission) {
            logger.warn(TAG, "缺少 CLASS_TRANSFORM 权限，第三方插件统一封面共享桥接未启用")
            return false
        }

        val libraryClass = runCatching { WorkshopApi.library.javaClass }.getOrNull() ?: run {
            logger.warn(TAG, "WorkshopApi.library 尚未就绪，跳过第三方插件封面共享桥接")
            return false
        }

        val targets = discoverCoroutineTargets(libraryClass) ?: run {
            logger.info(TAG, "未检测到可桥接的 Library 异步协程结构（${libraryClass.name}），第三方插件保持宿主原生封面读取")
            return false
        }

        val handle = runCatching {
            WorkshopApi.hookRegistrar.hookMethod(
                className = targets.runAsyncLambdaClass.name,
                methodName = "invokeSuspend",
                parameterTypes = listOf(Object::class.java.name),
                callback = object : MethodHook(priority = 40) {
                    override fun before(call: MethodHookParam) {
                        interceptCoroutineInvocation(call.thisObject, targets)
                    }
                },
            )
        }.onFailure { err ->
            logger.warn(TAG, "注册第三方插件封面共享 Hook 失败，第三方插件将保持宿主原生封面读取", err)
        }.getOrNull() ?: return false

        hookHandle = handle
        active.set(true)
        logger.info(
            TAG,
            "第三方插件统一封面共享桥接已启用（通过官方 Library.getCoverById 协程委派优先提供已匹配封面，不修改 WorkshopApi.instance）",
        )
        return true
    }

    fun isInstalled(): Boolean = active.get()

    @Synchronized
    override fun close() {
        active.set(false)
        val handle = hookHandle
        hookHandle = null
        if (handle != null) {
            runCatching { handle.close() }
                .onFailure { err -> logger.warn(TAG, "释放第三方插件封面共享 Hook 失败", err) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun interceptCoroutineInvocation(
        coroutineInstance: Any?,
        targets: DiscoveredLibraryCoroutineTargets,
    ) {
        if (coroutineInstance == null || !active.get() || !isOverrideEnabled() ||
            SpwCoverDisplayAdapter.isBypassedOnCurrentThread()
        ) {
            return
        }
        // 仅在协程首次进入（label == 0）时检查并替换 block
        val label = runCatching { targets.labelField.getInt(coroutineInstance) }.getOrDefault(-1)
        if (label != 0) return

        val originalBlock = runCatching { targets.blockField.get(coroutineInstance) }.getOrNull() ?: return
        if (!targets.getCoverByIdLambdaClass.isInstance(originalBlock)) return

        val trackId = runCatching { targets.trackIdField.get(originalBlock) as? String }
            .getOrNull()
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?: return

        // 若本插件正在通过 readOriginalEmbeddedCover 异步读取真实内嵌原图，必须透传宿主原始逻辑
        if (SpwCoverDisplayAdapter.isTrackBypassed(trackId)) {
            return
        }

        when (val resolution = coverResolver.resolve(CoverQuery.byTrackId(trackId, source = "spw-library-api"))) {
            is CoverResolution.UserExcluded -> {
                if (fallbackLogBudget.getAndIncrement() < 40) {
                    logger.debug(TAG, "共享封面查询遵循用户删除状态，回退宿主原封面: trackId=$trackId")
                }
                return
            }

            is CoverResolution.Miss -> return

            is CoverResolution.Hit -> {
                val originalFn = originalBlock as? Function1<Any?, Any?> ?: return
                val wrappedFn: Function1<Any?, Any?> = { continuation ->
                    val bytes = if (active.get() && isOverrideEnabled() &&
                        !SpwCoverDisplayAdapter.isTrackBypassed(trackId)
                    ) {
                        coverResolver.resolveBytesForHit(resolution)
                    } else {
                        null
                    }
                    if (bytes != null && bytes.isNotEmpty()) {
                        if (hitLogBudget.getAndIncrement() < 40) {
                            logger.debug(
                                TAG,
                                "共享封面命中 (Library.getCoverById): trackId=$trackId scope=${resolution.scope} bytes=${bytes.size}",
                            )
                        }
                        bytes
                    } else {
                        originalFn.invoke(continuation)
                    }
                }
                runCatching {
                    targets.blockField.set(coroutineInstance, wrappedFn)
                }.onFailure { err ->
                    logger.warn(TAG, "替换 Library.getCoverById 协程块失败，回退原封面: trackId=$trackId", err)
                }
            }
        }
    }

    companion object {
        private const val TAG = "SharedCoverLibraryBridge"

        internal fun discoverCoroutineTargets(libraryClass: Class<*>): DiscoveredLibraryCoroutineTargets? {
            val nestedClasses = LinkedHashSet<Class<*>>()
            runCatching { libraryClass.declaredClasses.forEach { nestedClasses.add(it) } }
            runCatching {
                libraryClass.nestMembers.forEach { member ->
                    if (member != libraryClass) nestedClasses.add(member)
                }
            }
            if (nestedClasses.isEmpty()) {
                // R8 可能会剥离 InnerClasses / NestMembers 属性，此时从宿主归档按 `<libraryClass>$*.class` 前缀加载同属嵌套类
                discoverNestedClassesFromCodeSource(libraryClass).forEach { nestedClasses.add(it) }
            }
            if (nestedClasses.isEmpty()) return null

            var runAsyncClass: Class<*>? = null
            var labelField: Field? = null
            var blockField: Field? = null

            var getCoverClass: Class<*>? = null
            var trackIdField: Field? = null

            for (nested in nestedClasses) {
                val fields = runCatching { nested.declaredFields.toList() }.getOrElse { emptyList() }
                val hasPluginWrapperField = fields.any {
                    !Modifier.isStatic(it.modifiers) && it.type.name == "org.pf4j.PluginWrapper"
                }
                val fn1Field = fields.firstOrNull {
                    !Modifier.isStatic(it.modifiers) && it.type == Function1::class.java
                }
                val intField = fields.firstOrNull {
                    !Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType
                }

                if (hasPluginWrapperField && fn1Field != null && intField != null) {
                    runAsyncClass = nested
                    labelField = intField.apply { trySetAccessible() }
                    blockField = fn1Field.apply { trySetAccessible() }
                }

                if (isByteArrayContinuationFunction1(nested)) {
                    val strField = fields.firstOrNull {
                        !Modifier.isStatic(it.modifiers) && it.type == String::class.java
                    }
                    if (strField != null) {
                        getCoverClass = nested
                        trackIdField = strField.apply { trySetAccessible() }
                    }
                }
            }

            if (runAsyncClass == null || labelField == null || blockField == null ||
                getCoverClass == null || trackIdField == null
            ) {
                return null
            }

            return DiscoveredLibraryCoroutineTargets(
                runAsyncLambdaClass = runAsyncClass,
                labelField = labelField,
                blockField = blockField,
                getCoverByIdLambdaClass = getCoverClass,
                trackIdField = trackIdField,
            )
        }

        private fun discoverNestedClassesFromCodeSource(libraryClass: Class<*>): List<Class<*>> {
            val location = runCatching { libraryClass.protectionDomain?.codeSource?.location?.toURI() }.getOrNull()
                ?: return emptyList()
            val archivePath = runCatching { Path.of(location) }.getOrNull() ?: return emptyList()
            if (!Files.isRegularFile(archivePath)) return emptyList()
            val prefix = libraryClass.name.replace('.', '/') + "$"
            val loader = libraryClass.classLoader ?: return emptyList()
            val result = mutableListOf<Class<*>>()
            runCatching {
                ZipFile(archivePath.toFile()).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val name = entries.nextElement().name
                        if (name.startsWith(prefix) && name.endsWith(".class")) {
                            val className = name.removeSuffix(".class").replace('/', '.')
                            runCatching { Class.forName(className, false, loader) }
                                .getOrNull()
                                ?.let { result += it }
                        }
                    }
                }
            }
            return result
        }

        private fun isByteArrayContinuationFunction1(clazz: Class<*>): Boolean {
            if (!Function1::class.java.isAssignableFrom(clazz)) return false
            val genericIfaces = runCatching { clazz.genericInterfaces }.getOrElse { return false }
            for (iface in genericIfaces) {
                if (iface !is ParameterizedType) continue
                if (iface.rawType != Function1::class.java) continue
                val firstArg = iface.actualTypeArguments.firstOrNull() ?: continue
                if (containsByteArrayContinuation(firstArg)) return true
            }
            return false
        }

        private fun containsByteArrayContinuation(type: Type): Boolean {
            if (type !is ParameterizedType) return false
            if (type.rawType.typeName != "kotlin.coroutines.Continuation") return false
            val contArg = type.actualTypeArguments.firstOrNull() ?: return false
            val target = when (contArg) {
                is WildcardType -> contArg.lowerBounds.firstOrNull() ?: contArg.upperBounds.firstOrNull()
                else -> contArg
            } ?: return false
            return target == ByteArray::class.java ||
                (target is GenericArrayType && target.genericComponentType == Byte::class.javaPrimitiveType)
        }
    }
}

package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.shared.CoverResolver
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Salt Artist (`dev.saltartist`) 专用封面缓存同步与失效桥接器。
 *
 * 工作原理（基于 Salt Artist 0.3.8 实机字节码验证）：
 * 1. Salt Artist 通过官方 `WorkshopApi.library.getCoverById(trackId)` 拉取专辑与歌曲封面，
 *    但在此之前会先检查两层私有缓存：
 *    - 内存缓存：`ArtworkStore.covers`（`DemandArtworkCache<CoverKey, Artwork>`，带 Compose `MutableLongState` 的 `generation`）
 *    - 磁盘缓存：`workshop/data/dev.saltartist/library-covers/<sha256(trackId)>-<side>.png`（无 TTL / 无版本戳）
 * 2. 本桥接器订阅 `CoverResolver.DetailedChangeListener`，在封面替换、删除、恢复或开关变更时：
 *    - 优先通过 `DemandArtworkCache.clear(action: () -> Unit)` 在 Salt Artist 原生 `synchronized(lock)` 内
 *      递增 `generation`（触发 Compose `rememberLibraryCover` 立即重组）、清空内存条目并精准删除受影响 `trackId` 的
 *      所有 `<sha256(trackId)>-<side>.png` 磁盘文件；
 *    - 利用 `DemandArtworkCache$Context.commit` 的 `generation == entry.epoch` 守卫，从机制上阻断在途旧加载任务
 *      将过期封面回写到磁盘或内存，彻底避免旧图回写与新旧闪烁；
 *    - 未受影响曲目的磁盘 PNG 完整保留，无需重复拉取。
 * 3. 首次启动通过一次性标记文件安全清理历史陈旧缓存；后续启动仅按 `file.lastModified() < updatedAtEpochMs`
 *    按需清理过期条目，绝不每次启动无条件清空全部缓存。
 * 4. Salt Artist 未安装、未启动或未来版本不兼容时自动静默降级，零异常外泄，不影响主插件运行。
 */
class SaltArtistCompatBridge(
    private val dataRoot: Path,
    private val logger: PluginLogger,
    private val handleResolver: () -> SaltArtistHandle? = { defaultResolveSaltArtistHandle(logger) },
    private val fallbackCoverDirResolver: () -> Path? = { defaultResolveFallbackCoverDir(dataRoot) },
    private val asyncDispatch: Boolean = true,
) : CoverResolver.DetailedChangeListener, AutoCloseable {

    interface SaltArtistHandle {
        val coverDirectory: Path?
        fun clearMemoryAndRunLocked(action: () -> Unit): Boolean
        fun clearAllViaArtworkStore(): Int?
        fun currentGeneration(): Long?
    }

    data class SyncOutcome(
        val handled: Boolean,
        val deletedDiskFiles: Int,
        val memoryInvalidated: Boolean,
        val generationAfter: Long?,
        val degradedReason: String? = null,
    )

    private val closed = AtomicBoolean(false)
    private val markerFile: Path = dataRoot.resolve("cache").resolve(MIGRATION_MARKER_NAME)

    private val worker: ExecutorService? = if (asyncDispatch) {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "salt-artist-compat-sync").apply { isDaemon = true }
        }
    } else {
        null
    }

    override fun onCoverChanged(event: CoverResolver.CoverChangeEvent) {
        if (closed.get()) return
        // library-synced 由 reconcileHistoricalCacheOnStartup 按时间戳精准处理，避免普通启动触发全量清空
        if (event.reason == "library-synced") return
        val task = Runnable {
            if (!closed.get()) {
                runCatching { applyChangeEvent(event) }
                    .onFailure { err ->
                        logger.debug(TAG, "Salt Artist 封面缓存同步异常已隔离 (${event.reason}): ${err.message}")
                    }
            }
        }
        val exec = worker
        if (exec != null) {
            runCatching { exec.execute(task) }
        } else {
            task.run()
        }
    }

    /**
     * 历史缓存一次性安全迁移 + 后续启动按时间戳增量校验。
     */
    fun reconcileHistoricalCacheOnStartup(
        mappedTrackUpdatedAt: Map<String, Long>,
        excludedTrackIds: Set<String>,
    ): SyncOutcome {
        if (closed.get()) {
            return SyncOutcome(false, 0, false, null, degradedReason = "closed")
        }
        val handle = runCatching { handleResolver() }.getOrNull()
        val coverDir = handle?.coverDirectory ?: runCatching { fallbackCoverDirResolver() }.getOrNull()
        if (coverDir == null || !Files.isDirectory(coverDir)) {
            return SyncOutcome(false, 0, false, null, degradedReason = "salt-artist-not-present")
        }

        val firstRun = !Files.isRegularFile(markerFile)
        val staleFiles: List<Path> = if (firstRun) {
            val allRelevantIds = LinkedHashSet<String>(mappedTrackUpdatedAt.size + excludedTrackIds.size)
            allRelevantIds.addAll(mappedTrackUpdatedAt.keys)
            allRelevantIds.addAll(excludedTrackIds)
            findMatchingCoverFiles(coverDir, allRelevantIds)
        } else {
            findOutdatedCoverFiles(coverDir, mappedTrackUpdatedAt)
        }

        if (staleFiles.isEmpty()) {
            if (firstRun) {
                writeMigrationMarker(deletedCount = 0)
            }
            return SyncOutcome(
                handled = true,
                deletedDiskFiles = 0,
                memoryInvalidated = false,
                generationAfter = handle?.currentGeneration(),
            )
        }

        var deleted = 0
        val memoryCleared = if (handle != null) {
            handle.clearMemoryAndRunLocked {
                deleted = deleteFilesSafely(staleFiles)
            }
        } else {
            deleted = deleteFilesSafely(staleFiles)
            false
        }

        if (firstRun) {
            writeMigrationMarker(deletedCount = deleted)
        }

        val genAfter = handle?.currentGeneration()
        logger.info(
            TAG,
            "Salt Artist 历史封面缓存同步完成 (firstRun=$firstRun, deletedDiskFiles=$deleted, " +
                "memoryInvalidated=$memoryCleared, generation=${genAfter ?: "<unavailable>"})",
        )
        return SyncOutcome(
            handled = true,
            deletedDiskFiles = deleted,
            memoryInvalidated = memoryCleared,
            generationAfter = genAfter,
        )
    }

    internal fun applyChangeEvent(event: CoverResolver.CoverChangeEvent): SyncOutcome {
        val handle = runCatching { handleResolver() }.getOrNull()
        val coverDir = handle?.coverDirectory ?: runCatching { fallbackCoverDirResolver() }.getOrNull()
        if (handle == null && (coverDir == null || !Files.isDirectory(coverDir))) {
            return SyncOutcome(false, 0, false, null, degradedReason = "salt-artist-not-present")
        }

        if (event.isFullInvalidation) {
            var deleted = 0
            var memoryInvalidated = false
            if (handle != null) {
                val clearedByStore = handle.clearAllViaArtworkStore()
                if (clearedByStore != null) {
                    deleted = clearedByStore
                    memoryInvalidated = true
                } else {
                    memoryInvalidated = handle.clearMemoryAndRunLocked {
                        deleted = coverDir?.let(::deleteAllPngFilesInDir) ?: 0
                    }
                    if (!memoryInvalidated && coverDir != null) {
                        deleted = deleteAllPngFilesInDir(coverDir)
                    }
                }
            } else if (coverDir != null) {
                deleted = deleteAllPngFilesInDir(coverDir)
            }
            val genAfter = handle?.currentGeneration()
            logger.debug(
                TAG,
                "Salt Artist 全量封面缓存失效完成 (rev=${event.revision}, reason=${event.reason}, " +
                    "deletedDiskFiles=$deleted, memoryInvalidated=$memoryInvalidated, generation=${genAfter ?: "<none>"})",
            )
            return SyncOutcome(
                handled = true,
                deletedDiskFiles = deleted,
                memoryInvalidated = memoryInvalidated,
                generationAfter = genAfter,
            )
        }

        // 精准按受影响 trackIds 清理磁盘 PNG，并在 DemandArtworkCache 锁内递增 generation + 清理内存
        var deleted = 0
        var memoryInvalidated = false
        if (handle != null) {
            memoryInvalidated = handle.clearMemoryAndRunLocked {
                if (coverDir != null && Files.isDirectory(coverDir)) {
                    deleted = deleteFilesSafely(findMatchingCoverFiles(coverDir, event.affectedTrackIds))
                }
            }
            if (!memoryInvalidated) {
                // 兼容降级：若未知版本移除了 DemandArtworkCache.clear(Function0)，退化为精准磁盘删除 + 可选 clearLibraryCovers
                if (coverDir != null && Files.isDirectory(coverDir)) {
                    deleted = deleteFilesSafely(findMatchingCoverFiles(coverDir, event.affectedTrackIds))
                }
                val fallbackCleared = handle.clearAllViaArtworkStore()
                if (fallbackCleared != null) {
                    memoryInvalidated = true
                }
            }
        } else if (coverDir != null && Files.isDirectory(coverDir)) {
            deleted = deleteFilesSafely(findMatchingCoverFiles(coverDir, event.affectedTrackIds))
        }

        val genAfter = handle?.currentGeneration()
        logger.debug(
            TAG,
            "Salt Artist 精准封面缓存失效完成 (rev=${event.revision}, reason=${event.reason}, " +
                "tracks=${event.affectedTrackIds.size}, deletedDiskFiles=$deleted, " +
                "memoryInvalidated=$memoryInvalidated, generation=${genAfter ?: "<none>"})",
        )
        return SyncOutcome(
            handled = true,
            deletedDiskFiles = deleted,
            memoryInvalidated = memoryInvalidated,
            generationAfter = genAfter,
        )
    }

    private fun writeMigrationMarker(deletedCount: Int) {
        runCatching {
            Files.createDirectories(markerFile.parent)
            Files.writeString(
                markerFile,
                "version=1\nreconciledAt=${System.currentTimeMillis()}\ndeletedCount=$deletedCount\n",
                StandardCharsets.UTF_8,
            )
        }.onFailure { err ->
            logger.debug(TAG, "写入 Salt Artist 历史缓存迁移标记失败: ${err.message}")
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        worker?.let { runCatching { it.shutdownNow() } }
    }

    /**
     * 基于反射的 Salt Artist 0.3.8 实时句柄实现（按 ArtworkStore 实例缓存反射成员，零重复类扫描）。
     */
    private class ReflectiveSaltArtistHandle(
        private val artworkStore: Any,
        override val coverDirectory: Path?,
        private val coversCache: Any?,
        private val cacheClearMethod: Method?,
        private val cacheGetGenerationMethod: Method?,
        private val clearLibraryCoversMethod: Method?,
    ) : SaltArtistHandle {

        override fun clearMemoryAndRunLocked(action: () -> Unit): Boolean {
            val cache = coversCache ?: return false
            val clearMethod = cacheClearMethod ?: return false
            return runCatching {
                val callback: () -> Unit = { action() }
                clearMethod.invoke(cache, callback)
                true
            }.getOrDefault(false)
        }

        override fun clearAllViaArtworkStore(): Int? {
            val method = clearLibraryCoversMethod ?: return null
            return runCatching {
                (method.invoke(artworkStore) as? Number)?.toInt()
            }.getOrNull()
        }

        override fun currentGeneration(): Long? {
            val cache = coversCache ?: return null
            val getter = cacheGetGenerationMethod ?: return null
            return runCatching {
                (getter.invoke(cache) as? Number)?.toLong()
            }.getOrNull()
        }
    }

    companion object {
        private const val TAG = "SaltArtistCompatBridge"
        private const val SALT_ARTIST_PLUGIN_ID = "dev.saltartist"
        private const val SALT_ARTIST_PLUGIN_CLASS = "dev.saltartist.SaltArtistPlugin"
        private const val MIGRATION_MARKER_NAME = "salt-artist-compat-v1.marker"

        private val cachedArtworkStoreRef = AtomicReference<Pair<Any, ReflectiveSaltArtistHandle>?>(null)

        internal fun sha256TrackIdHex(trackId: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(trackId.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        internal fun findMatchingCoverFiles(coverDir: Path, trackIds: Collection<String>): List<Path> {
            if (trackIds.isEmpty() || !Files.isDirectory(coverDir)) return emptyList()
            val hashes = trackIds.asSequence()
                .map(String::trim)
                .filter(String::isNotBlank)
                .map(::sha256TrackIdHex)
                .toHashSet()
            if (hashes.isEmpty()) return emptyList()
            return runCatching {
                Files.list(coverDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter { file ->
                            val name = file.fileName?.toString() ?: return@filter false
                            val dashIdx = name.indexOf('-')
                            dashIdx > 0 &&
                                name.endsWith(".png", ignoreCase = true) &&
                                name.substring(0, dashIdx) in hashes
                        }
                        .toList()
                }
            }.getOrDefault(emptyList())
        }

        internal fun findOutdatedCoverFiles(
            coverDir: Path,
            mappedTrackUpdatedAt: Map<String, Long>,
        ): List<Path> {
            if (mappedTrackUpdatedAt.isEmpty() || !Files.isDirectory(coverDir)) return emptyList()
            val updatedAtByHash = HashMap<String, Long>(mappedTrackUpdatedAt.size * 2)
            for ((trackId, updatedAt) in mappedTrackUpdatedAt) {
                val clean = trackId.trim()
                if (clean.isEmpty() || updatedAt <= 0L) continue
                val hash = sha256TrackIdHex(clean)
                val prev = updatedAtByHash[hash]
                if (prev == null || updatedAt > prev) {
                    updatedAtByHash[hash] = updatedAt
                }
            }
            if (updatedAtByHash.isEmpty()) return emptyList()
            return runCatching {
                Files.list(coverDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter { file ->
                            val name = file.fileName?.toString() ?: return@filter false
                            val dashIdx = name.indexOf('-')
                            if (dashIdx <= 0 || !name.endsWith(".png", ignoreCase = true)) return@filter false
                            val requiredUpdatedAt = updatedAtByHash[name.substring(0, dashIdx)] ?: return@filter false
                            val fileModified = runCatching { Files.getLastModifiedTime(file).toMillis() }
                                .getOrDefault(0L)
                            fileModified < requiredUpdatedAt
                        }
                        .toList()
                }
            }.getOrDefault(emptyList())
        }

        private fun deleteFilesSafely(files: List<Path>): Int {
            var count = 0
            for (file in files) {
                if (runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) {
                    count++
                }
            }
            return count
        }

        private fun deleteAllPngFilesInDir(coverDir: Path): Int {
            if (!Files.isDirectory(coverDir)) return 0
            val files = runCatching {
                Files.list(coverDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter { it.fileName?.toString()?.endsWith(".png", ignoreCase = true) == true }
                        .toList()
                }
            }.getOrDefault(emptyList())
            return deleteFilesSafely(files)
        }

        private fun defaultResolveFallbackCoverDir(dataRoot: Path): Path? {
            // 常规目录结构：<workshop>/data/com.applemusic.covermatcher/apple-music-cover-data
            // 目标目录：<workshop>/data/dev.saltartist/library-covers
            val candidate = dataRoot.parent?.parent?.resolve(SALT_ARTIST_PLUGIN_ID)?.resolve("library-covers")
            return candidate?.takeIf { Files.isDirectory(it) }
        }

        fun defaultResolveSaltArtistHandle(logger: PluginLogger? = null): SaltArtistHandle? = runCatching {
            val pluginManager = locatePf4jPluginManager() ?: return null
            val getPlugin = pluginManager.javaClass.getMethod("getPlugin", String::class.java)
            val wrapper = getPlugin.invoke(pluginManager, SALT_ARTIST_PLUGIN_ID) ?: return null
            val state = runCatching {
                wrapper.javaClass.getMethod("getPluginState").invoke(wrapper)?.toString()
            }.getOrNull()
            if (state != null && !state.equals("STARTED", ignoreCase = true)) {
                cachedArtworkStoreRef.set(null)
                return null
            }
            val classLoader = wrapper.javaClass.getMethod("getPluginClassLoader").invoke(wrapper) as? ClassLoader
                ?: return null
            val pluginClass = Class.forName(SALT_ARTIST_PLUGIN_CLASS, false, classLoader)

            val deps = resolveActiveDeps(pluginClass, wrapper) ?: return null
            val getArtwork = deps.javaClass.methods.firstOrNull {
                it.name == "getArtwork" && it.parameterCount == 0
            }?.apply { trySetAccessible() } ?: return null
            val artworkStore = getArtwork.invoke(deps) ?: return null

            cachedArtworkStoreRef.get()?.let { (cachedStore, cachedHandle) ->
                if (cachedStore === artworkStore) return cachedHandle
            }

            val storeClass = artworkStore.javaClass
            val coverDirField = storeClass.declaredFields.firstOrNull {
                it.name == "coverDirectory" && File::class.java.isAssignableFrom(it.type)
            }?.apply { trySetAccessible() }
            val coverDir = (coverDirField?.get(artworkStore) as? File)?.toPath()

            val coversField = storeClass.declaredFields.firstOrNull {
                it.name == "covers"
            }?.apply { trySetAccessible() }
            val coversCache = coversField?.get(artworkStore)

            val cacheClearMethod = coversCache?.javaClass?.methods?.firstOrNull { method ->
                method.name == "clear" &&
                    method.parameterCount == 1 &&
                    Function0::class.java.isAssignableFrom(method.parameterTypes[0])
            }?.apply { trySetAccessible() }

            val cacheGetGenMethod = coversCache?.javaClass?.methods?.firstOrNull { method ->
                method.name == "getGeneration" && method.parameterCount == 0
            }?.apply { trySetAccessible() }

            val clearLibraryCoversMethod = storeClass.methods.firstOrNull { method ->
                method.name == "clearLibraryCovers" && method.parameterCount == 0
            }?.apply { trySetAccessible() }

            val handle = ReflectiveSaltArtistHandle(
                artworkStore = artworkStore,
                coverDirectory = coverDir,
                coversCache = coversCache,
                cacheClearMethod = cacheClearMethod,
                cacheGetGenerationMethod = cacheGetGenMethod,
                clearLibraryCoversMethod = clearLibraryCoversMethod,
            )
            cachedArtworkStoreRef.set(artworkStore to handle)
            logger?.info(
                TAG,
                "已连接 Salt Artist 运行时缓存句柄 (coverDir=${coverDir != null}, " +
                    "lockedClear=${cacheClearMethod != null}, clearAll=${clearLibraryCoversMethod != null})",
            )
            handle
        }.getOrNull()

        private fun resolveActiveDeps(pluginClass: Class<*>, wrapper: Any): Any? {
            val staticField = runCatching {
                pluginClass.getDeclaredField("activeDeps").apply { trySetAccessible() }
            }.getOrNull()
            staticField?.get(null)?.let { return it }

            val pluginInstance = runCatching {
                wrapper.javaClass.getMethod("getPlugin").invoke(wrapper)
            }.getOrNull() ?: return null
            val instanceField = runCatching {
                pluginClass.getDeclaredField("deps").apply { trySetAccessible() }
            }.getOrNull()
            return instanceField?.get(pluginInstance)
        }

        private fun locatePf4jPluginManager(): Any? {
            val roots = listOfNotNull(
                runCatching { WorkshopApi.manager }.getOrNull(),
                runCatching { WorkshopApi.instance }.getOrNull(),
            )
            for (root in roots) {
                findPf4jPluginManagerInObject(root, depth = 0)?.let { return it }
            }
            return null
        }

        private fun findPf4jPluginManagerInObject(obj: Any?, depth: Int): Any? {
            if (obj == null || depth > 2) return null
            val clazz = obj.javaClass
            if (isPf4jPluginManager(clazz)) return obj
            var cursor: Class<*>? = clazz
            while (cursor != null && cursor != Any::class.java) {
                for (field in cursor.declaredFields) {
                    if (Modifier.isStatic(field.modifiers)) continue
                    val value = runCatching {
                        field.trySetAccessible()
                        field.get(obj)
                    }.getOrNull() ?: continue
                    if (isPf4jPluginManager(value.javaClass)) {
                        return value
                    }
                    if (depth < 2 && (value.javaClass.name.startsWith("com.xuncorp.") ||
                            value.javaClass.name.startsWith("androidx.compose.ui."))
                    ) {
                        findPf4jPluginManagerInObject(value, depth + 1)?.let { return it }
                    }
                }
                cursor = cursor.superclass
            }
            return null
        }

        private fun isPf4jPluginManager(clazz: Class<*>): Boolean {
            return generateSequence<Class<*>>(clazz) { it.superclass }.any { c ->
                c.name == "org.pf4j.PluginManager" ||
                    c.interfaces.any { it.name == "org.pf4j.PluginManager" }
            }
        }

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )
    }
}

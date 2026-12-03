package com.applemusic.covermatcher.storage

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.CoverScope
import com.applemusic.covermatcher.provider.ImageProcessor
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * 独立封面文件物理存储管理器。
 *
 * 目录布局：
 * - covers/album/      专辑默认独立封面
 * - covers/track/      单曲覆盖独立封面
 * - covers/thumbnails/ 240px 高速列表缩略图
 * - cache/temporary/   原子写入中转临时区
 */
class CoverFileStore(
    val dataRoot: Path,
    private val logger: PluginLogger? = null,
) {
    data class StoredFiles(
        val coverRelativePath: String,
        val thumbnailRelativePath: String,
        val coverAbsolutePath: Path,
        val thumbnailAbsolutePath: Path,
    )

    data class StorageStats(
        val albumCoverCount: Int,
        val trackCoverCount: Int,
        val thumbnailCount: Int,
        val coversBytes: Long,
        val thumbnailsBytes: Long,
        val temporaryBytes: Long,
    ) {
        val totalCoverCount: Int get() = albumCoverCount + trackCoverCount
        val totalManagedBytes: Long get() = coversBytes + thumbnailsBytes + temporaryBytes
    }

    val albumCoversDir: Path = dataRoot.resolve("covers/album")
    val trackCoversDir: Path = dataRoot.resolve("covers/track")
    val thumbnailsDir: Path = dataRoot.resolve("covers/thumbnails")
    val temporaryDir: Path = dataRoot.resolve("cache/temporary")

    private val writeLocks = ConcurrentHashMap<String, Any>()

    init {
        ensureDirectories()
    }

    fun ensureDirectories() {
        Files.createDirectories(albumCoversDir)
        Files.createDirectories(trackCoversDir)
        Files.createDirectories(thumbnailsDir)
        Files.createDirectories(temporaryDir)
    }

    fun resolveAbsolute(relativePath: String): Path =
        dataRoot.resolve(relativePath).normalize()

    /**
     * 保存已校验通过的图片资产。若传入了已存在且文件完好的同哈希相对路径，则直接复用物理文件，避免重复存储。
     */
    fun storeValidatedImage(
        scope: CoverScope,
        ownerKey: String,
        validated: ImageProcessor.ValidatedImage,
        existingRelativePath: String? = null,
    ): StoredFiles {
        ensureDirectories()
        val safeKey = ownerKey.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(36).ifBlank { "item" }
        val shaShort = validated.sha256.take(12)

        val thumbRel = "covers/thumbnails/${validated.sha256.take(32)}.png"
        val thumbAbs = resolveAbsolute(thumbRel)

        val existingAbs = existingRelativePath?.let(::resolveAbsolute)
        if (existingRelativePath != null && existingAbs != null &&
            Files.isRegularFile(existingAbs) && Files.size(existingAbs) == validated.bytes.size.toLong()
        ) {
            writeAtomicallyIfMissing(thumbAbs, validated.thumbnailBytes)
            return StoredFiles(
                coverRelativePath = existingRelativePath,
                thumbnailRelativePath = thumbRel,
                coverAbsolutePath = existingAbs,
                thumbnailAbsolutePath = thumbAbs,
            )
        }

        val subFolder = when (scope) {
            CoverScope.ALBUM_DEFAULT -> "covers/album"
            CoverScope.TRACK_OVERRIDE -> "covers/track"
        }
        val coverRel = "$subFolder/${safeKey}-${shaShort}.${validated.extension}"
        val coverAbs = resolveAbsolute(coverRel)

        val lock = writeLocks.computeIfAbsent(validated.sha256) { Any() }
        try {
            synchronized(lock) {
                writeAtomically(coverAbs, validated.bytes)
                writeAtomicallyIfMissing(thumbAbs, validated.thumbnailBytes)
            }
        } finally {
            writeLocks.remove(validated.sha256, lock)
        }

        return StoredFiles(
            coverRelativePath = coverRel,
            thumbnailRelativePath = thumbRel,
            coverAbsolutePath = coverAbs,
            thumbnailAbsolutePath = thumbAbs,
        )
    }

    /**
     * 在临时目录保存预览文件（预览阶段不影响正式 covers/ 目录与数据库）。
     */
    fun writeTemporaryPreview(validated: ImageProcessor.ValidatedImage): Path {
        ensureDirectories()
        val previewPath = temporaryDir.resolve("preview-${validated.sha256.take(20)}.${validated.extension}")
        writeAtomicallyIfMissing(previewPath, validated.bytes)
        return previewPath
    }

    fun deletePhysicalAssetIfUnreferenced(relativePath: String, thumbnailRelativePath: String?) {
        runCatching {
            val coverPath = resolveAbsolute(relativePath)
            // 安全边界检查：仅允许删除插件自身 covers/ 目录下的文件，绝不触碰外部目录！
            check(coverPath.startsWith(dataRoot.resolve("covers").normalize())) {
                "安全拦截：禁止删除插件封面目录以外的文件: $coverPath"
            }
            Files.deleteIfExists(coverPath)
            thumbnailRelativePath?.let { thumbRel ->
                val thumbPath = resolveAbsolute(thumbRel)
                if (thumbPath.startsWith(thumbnailsDir.normalize())) {
                    Files.deleteIfExists(thumbPath)
                }
            }
        }.onFailure { error ->
            logger?.warn("CoverFileStore", "清理未引用封面文件失败: $relativePath", error)
        }
    }

    /**
     * 清理所有临时文件与数据库不再引用的孤立封面/缩略图文件。
     */
    fun cleanTemporaryAndOrphans(
        referencedCoverRelPaths: Set<String>,
        referencedThumbRelPaths: Set<String>,
    ): Long {
        var freedBytes = 0L
        freedBytes += clearDirectoryFiles(temporaryDir) { true }

        val activeCoversAbs = referencedCoverRelPaths.map { resolveAbsolute(it) }.toSet()
        val activeThumbsAbs = referencedThumbRelPaths.map { resolveAbsolute(it) }.toSet()

        freedBytes += clearDirectoryFiles(albumCoversDir) { it.normalize() !in activeCoversAbs }
        freedBytes += clearDirectoryFiles(trackCoversDir) { it.normalize() !in activeCoversAbs }
        freedBytes += clearDirectoryFiles(thumbnailsDir) { it.normalize() !in activeThumbsAbs }
        return freedBytes
    }

    fun clearTemporaryOnly(): Long =
        clearDirectoryFiles(temporaryDir) { true }

    fun computeStats(): StorageStats {
        val (albumCount, albumBytes) = countAndSize(albumCoversDir)
        val (trackCount, trackBytes) = countAndSize(trackCoversDir)
        val (thumbCount, thumbBytes) = countAndSize(thumbnailsDir)
        val (_, tempBytes) = countAndSize(temporaryDir)
        return StorageStats(
            albumCoverCount = albumCount,
            trackCoverCount = trackCount,
            thumbnailCount = thumbCount,
            coversBytes = albumBytes + trackBytes,
            thumbnailsBytes = thumbBytes,
            temporaryBytes = tempBytes,
        )
    }

    private fun writeAtomicallyIfMissing(target: Path, bytes: ByteArray) {
        if (Files.isRegularFile(target) && Files.size(target) == bytes.size.toLong()) return
        writeAtomically(target, bytes)
    }

    private fun writeAtomically(target: Path, bytes: ByteArray) {
        Files.createDirectories(target.parent)
        Files.createDirectories(temporaryDir)
        val temp = Files.createTempFile(temporaryDir, "commit-", ".tmp")
        try {
            Files.write(temp, bytes)
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    private fun countAndSize(dir: Path): Pair<Int, Long> {
        if (!Files.isDirectory(dir)) return 0 to 0L
        var count = 0
        var total = 0L
        runCatching {
            Files.list(dir).use { stream ->
                stream.forEach { file ->
                    if (Files.isRegularFile(file)) {
                        count++
                        total += runCatching { Files.size(file) }.getOrDefault(0L)
                    }
                }
            }
        }
        return count to total
    }

    private fun clearDirectoryFiles(dir: Path, predicate: (Path) -> Boolean): Long {
        if (!Files.isDirectory(dir)) return 0L
        var freed = 0L
        runCatching {
            Files.list(dir).use { stream ->
                stream.forEach { file ->
                    if (Files.isRegularFile(file) && predicate(file)) {
                        val size = runCatching { Files.size(file) }.getOrDefault(0L)
                        if (runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) {
                            freed += size
                        }
                    }
                }
            }
        }
        return freed
    }
}

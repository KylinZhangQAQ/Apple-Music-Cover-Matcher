package com.applemusic.covermatcher.storage

import com.applemusic.covermatcher.diagnostics.PluginLogger
import com.applemusic.covermatcher.domain.MatchCandidate
import com.applemusic.covermatcher.domain.TrackIdentity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Apple Music 搜索结果持久化与内存二级缓存。
 *
 * 支持过期失效检测 (TTL)、损坏文件自动剔除、占用统计与一键缓存清理。
 */
class SearchCache(
    private val searchCacheDir: Path,
    private val logger: PluginLogger? = null,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
) {
    @Serializable
    private data class CachedEntry(
        val queryKey: String,
        val createdAtEpochMs: Long,
        val candidates: List<MatchCandidate>,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val memoryLru = object : LinkedHashMap<String, CachedEntry>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEntry>?): Boolean =
            size > MAX_MEMORY_ENTRIES
    }

    private val lock = Any()

    init {
        runCatching { Files.createDirectories(searchCacheDir) }
    }

    fun get(queryKey: String, nowEpochMs: Long = System.currentTimeMillis()): List<MatchCandidate>? {
        val normalizedKey = queryKey.trim().lowercase()
        synchronized(lock) {
            memoryLru[normalizedKey]?.let { entry ->
                if (!isExpired(entry.createdAtEpochMs, nowEpochMs)) {
                    return entry.candidates
                }
                memoryLru.remove(normalizedKey)
            }
        }

        val file = fileForKey(normalizedKey)
        if (!Files.isRegularFile(file)) return null

        val entry = runCatching {
            val raw = Files.readString(file, StandardCharsets.UTF_8)
            json.decodeFromString<CachedEntry>(raw)
        }.onFailure { error ->
            logger?.warn("SearchCache", "检测到损坏的搜索缓存文件，自动清理: $file", error)
            runCatching { Files.deleteIfExists(file) }
        }.getOrNull() ?: return null

        if (isExpired(entry.createdAtEpochMs, nowEpochMs)) {
            runCatching { Files.deleteIfExists(file) }
            return null
        }

        synchronized(lock) {
            memoryLru[normalizedKey] = entry
        }
        return entry.candidates
    }

    fun put(queryKey: String, candidates: List<MatchCandidate>, nowEpochMs: Long = System.currentTimeMillis()) {
        val normalizedKey = queryKey.trim().lowercase()
        val entry = CachedEntry(
            queryKey = normalizedKey,
            createdAtEpochMs = nowEpochMs,
            candidates = candidates,
        )
        synchronized(lock) {
            memoryLru[normalizedKey] = entry
        }

        val target = fileForKey(normalizedKey)
        synchronized(lock) {
            runCatching {
                Files.createDirectories(searchCacheDir)
                val temp = Files.createTempFile(searchCacheDir, "sc-", ".tmp")
                try {
                    Files.writeString(temp, json.encodeToString(entry), StandardCharsets.UTF_8)
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
            }.onFailure { error ->
                logger?.warn("SearchCache", "写入搜索缓存失败: $target", error)
            }
        }
    }

    fun purgeExpired(nowEpochMs: Long = System.currentTimeMillis()): Int {
        var removed = 0
        synchronized(lock) {
            val iter = memoryLru.entries.iterator()
            while (iter.hasNext()) {
                if (isExpired(iter.next().value.createdAtEpochMs, nowEpochMs)) {
                    iter.remove()
                }
            }
            if (Files.isDirectory(searchCacheDir)) {
                Files.list(searchCacheDir).use { stream ->
                    stream.forEach { file ->
                        if (!Files.isRegularFile(file)) return@forEach
                        val valid = runCatching {
                            val entry = json.decodeFromString<CachedEntry>(Files.readString(file, StandardCharsets.UTF_8))
                            !isExpired(entry.createdAtEpochMs, nowEpochMs)
                        }.getOrDefault(false)
                        if (!valid && runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) {
                            removed++
                        }
                    }
                }
            }
        }
        return removed
    }

    fun clearAll(): Long {
        var freedBytes = 0L
        synchronized(lock) {
            memoryLru.clear()
            if (Files.isDirectory(searchCacheDir)) {
                Files.list(searchCacheDir).use { stream ->
                    stream.forEach { file ->
                        if (Files.isRegularFile(file)) {
                            val size = runCatching { Files.size(file) }.getOrDefault(0L)
                            if (runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) {
                                freedBytes += size
                            }
                        }
                    }
                }
            }
        }
        return freedBytes
    }

    fun totalSizeBytes(): Long {
        if (!Files.isDirectory(searchCacheDir)) return 0L
        return runCatching {
            Files.list(searchCacheDir).use { stream ->
                stream.filter { Files.isRegularFile(it) }
                    .mapToLong { runCatching { Files.size(it) }.getOrDefault(0L) }
                    .sum()
            }
        }.getOrDefault(0L)
    }

    fun entryCount(): Int {
        if (!Files.isDirectory(searchCacheDir)) return 0
        return runCatching {
            Files.list(searchCacheDir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }.count().toInt()
            }
        }.getOrDefault(0)
    }

    private fun isExpired(createdAt: Long, now: Long): Boolean =
        now - createdAt > ttlMillis

    private fun fileForKey(normalizedKey: String): Path {
        val hash = TrackIdentity.sha256Hex(normalizedKey).take(32)
        return searchCacheDir.resolve("$hash.json")
    }

    companion object {
        const val DEFAULT_TTL_MILLIS: Long = 7L * 24 * 60 * 60 * 1000L // 7 天
        private const val MAX_MEMORY_ENTRIES = 256
    }
}

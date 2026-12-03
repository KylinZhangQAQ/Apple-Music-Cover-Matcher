package com.applemusic.covermatcher.diagnostics

import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 线程安全的插件滚动日志记录器，同时保留内存最近日志供设置页与诊断面板实时查看。
 */
class PluginLogger(
    private val logDir: Path? = null,
    private val maxInMemoryEntries: Int = 300,
    private val maxFileBytes: Long = 2 * 1024 * 1024L,
) {
    data class Entry(
        val timestamp: String,
        val level: Level,
        val tag: String,
        val message: String,
        val stackTrace: String? = null,
    ) {
        fun formatLine(): String = buildString {
            append('[').append(timestamp).append("] [").append(level.name).append("] [").append(tag).append("] ").append(message)
            if (!stackTrace.isNullOrBlank()) {
                append('\n').append(stackTrace.trimEnd())
            }
        }
    }

    enum class Level {
        INFO,
        WARN,
        ERROR,
        DEBUG,
    }

    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val entries = ConcurrentLinkedDeque<Entry>()
    private val fileLock = Any()

    val logFile: Path? = logDir?.resolve("plugin.log")

    fun info(tag: String, message: String) = record(Level.INFO, tag, message, null)
    fun debug(tag: String, message: String) = record(Level.DEBUG, tag, message, null)
    fun warn(tag: String, message: String, error: Throwable? = null) = record(Level.WARN, tag, message, error)
    fun error(tag: String, message: String, error: Throwable? = null) = record(Level.ERROR, tag, message, error)

    fun recentEntries(limit: Int = 100): List<Entry> = entries.toList().takeLast(limit)

    fun clearMemory() = entries.clear()

    private fun record(level: Level, tag: String, message: String, throwable: Throwable?) {
        val trace = throwable?.let {
            StringWriter().also { sw -> it.printStackTrace(PrintWriter(sw)) }.toString()
        }
        val entry = Entry(
            timestamp = LocalDateTime.now().format(formatter),
            level = level,
            tag = tag,
            message = message,
            stackTrace = trace,
        )
        entries.addLast(entry)
        while (entries.size > maxInMemoryEntries) {
            entries.pollFirst()
        }
        val target = logFile ?: return
        synchronized(fileLock) {
            runCatching {
                Files.createDirectories(target.parent)
                if (Files.isRegularFile(target) && Files.size(target) >= maxFileBytes) {
                    val backup = target.resolveSibling("plugin.log.1")
                    Files.move(target, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                Files.writeString(
                    target,
                    entry.formatLine() + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND,
                )
            }
        }
    }
}

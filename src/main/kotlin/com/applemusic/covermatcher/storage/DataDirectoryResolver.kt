package com.applemusic.covermatcher.storage

import com.xuncorp.spw.workshop.api.Channel
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.nio.file.Files
import java.nio.file.Path

/**
 * 统一数据目录路径解析器：兼容 Steam 版（标准 Win32 文件系统）与 Microsoft Store 版（MSIX 容器虚拟化）。
 *
 * 在 Microsoft Store (MSIX) 环境下，容器内 Java 进程访问 `%APPDATA%\Salt Player for Windows\...`
 * 会由 Windows 自动虚拟化重定向到 `%LOCALAPPDATA%\Packages\<PFN>\LocalCache\Roaming\...`；
 * 但通过 `Desktop.open` / `explorer.exe` 启动外部资源管理器时，外部进程运行在 MSIX 容器之外，
 * 传入虚拟的 `AppData\Roaming` 路径会提示“位置不可用”。
 *
 * 本类在不硬编码任何用户名、安装路径或包哈希的前提下，将逻辑数据目录自动解析为可供外部资源管理器
 * 直接打开的真实物理路径。
 */
object DataDirectoryResolver {

    data class ExplorerTarget(
        val physicalPath: Path,
        val isMsixRedirected: Boolean,
    )

    /**
     * 确保逻辑数据目录存在，并解析出可供 Windows 资源管理器（外部进程）直接打开的真实物理目录。
     */
    fun resolvePhysicalPathForExplorer(
        logicalPath: Path,
        context: PluginContext? = null,
        hostCodeSourcePath: Path? = detectHostInstallPath(),
        roamingAppData: Path? = envPath("APPDATA"),
        localAppData: Path? = envPath("LOCALAPPDATA"),
    ): ExplorerTarget {
        val normalizedLogical = logicalPath.toAbsolutePath().normalize()
        runCatching { Files.createDirectories(normalizedLogical) }

        val relativeFromRoaming = extractRelativeUnderRoaming(normalizedLogical, roamingAppData)
        if (relativeFromRoaming != null && localAppData != null) {
            val packagesRoot = localAppData.resolve("Packages")

            // 1. 优先从当前运行的宿主 WindowsApps 路径动态提取精确的 MSIX PackageFamilyName
            val pfnFromHost = hostCodeSourcePath?.let(::extractPackageFamilyNameFromWindowsApps)
            if (pfnFromHost != null) {
                val candidate = packagesRoot
                    .resolve(pfnFromHost)
                    .resolve("LocalCache")
                    .resolve("Roaming")
                    .resolve(relativeFromRoaming)
                    .normalize()
                if (Files.isDirectory(candidate)) {
                    return ExplorerTarget(candidate, isMsixRedirected = true)
                }
            }

            // 2. 若渠道为 Microsoft Store 或宿主路径位于 WindowsApps，回退扫描 %LOCALAPPDATA%\Packages
            val likelyMsix = context?.spwChannel == Channel.MS ||
                (hostCodeSourcePath?.toString()?.contains("WindowsApps", ignoreCase = true) == true) ||
                !Files.isDirectory(normalizedLogical)

            if (likelyMsix && Files.isDirectory(packagesRoot)) {
                val scanned = scanMsixPackagesForPhysicalDir(packagesRoot, relativeFromRoaming)
                if (scanned != null) {
                    return ExplorerTarget(scanned, isMsixRedirected = true)
                }
            }
        }

        // 3. Steam 版 / 非 MSIX Win32 环境：逻辑路径本身即真实物理路径
        return ExplorerTarget(normalizedLogical, isMsixRedirected = false)
    }

    /**
     * 从 `...\WindowsApps\<Name>_<Version>_<Arch>_<ResourceId>_<PublisherId>\...` 中提取
     * MSIX PackageFamilyName（`<Name>_<PublisherId>`）。
     */
    internal fun extractPackageFamilyNameFromWindowsApps(hostPath: Path): String? {
        val normalized = hostPath.toAbsolutePath().normalize()
        val count = normalized.nameCount
        for (i in 0 until count - 1) {
            if (normalized.getName(i).toString().equals("WindowsApps", ignoreCase = true)) {
                val packageFullName = normalized.getName(i + 1).toString()
                return parsePackageFamilyName(packageFullName)
            }
        }
        return null
    }

    internal fun parsePackageFamilyName(packageFullName: String): String? {
        val trimmed = packageFullName.trim()
        if (trimmed.isEmpty()) return null
        val firstUnderscore = trimmed.indexOf('_')
        val lastUnderscore = trimmed.lastIndexOf('_')
        if (firstUnderscore <= 0 || lastUnderscore <= firstUnderscore) return null
        val name = trimmed.substring(0, firstUnderscore)
        val publisherId = trimmed.substring(lastUnderscore + 1)
        if (name.isBlank() || publisherId.isBlank()) return null
        return "${name}_$publisherId"
    }

    internal fun extractRelativeUnderRoaming(logicalPath: Path, roamingAppData: Path?): Path? {
        val normalized = logicalPath.toAbsolutePath().normalize()
        if (roamingAppData != null) {
            val normRoaming = roamingAppData.toAbsolutePath().normalize()
            if (normalized.startsWith(normRoaming) && normalized.nameCount > normRoaming.nameCount) {
                return normRoaming.relativize(normalized)
            }
        }
        // 兜底：若路径包含 AppData\Roaming 段（例如单元测试或自定义用户目录）
        val count = normalized.nameCount
        for (i in 0 until count - 2) {
            if (normalized.getName(i).toString().equals("AppData", ignoreCase = true) &&
                normalized.getName(i + 1).toString().equals("Roaming", ignoreCase = true)
            ) {
                return normalized.subpath(i + 2, count)
            }
        }
        return null
    }

    private fun scanMsixPackagesForPhysicalDir(packagesRoot: Path, relativeFromRoaming: Path): Path? {
        val candidates = mutableListOf<Pair<Int, Path>>()
        runCatching {
            Files.list(packagesRoot).use { stream ->
                stream.forEach { pkgDir ->
                    if (!Files.isDirectory(pkgDir)) return@forEach
                    val target = pkgDir.resolve("LocalCache").resolve("Roaming").resolve(relativeFromRoaming).normalize()
                    if (Files.isDirectory(target)) {
                        var score = 0
                        val pkgName = pkgDir.fileName?.toString().orEmpty()
                        if (pkgName.contains("SaltPlayer", ignoreCase = true)) score += 10
                        if (Files.isRegularFile(target.resolve("database/cover-index.db"))) score += 5
                        if (Files.isRegularFile(target.resolve("logs/plugin.log"))) score += 3
                        candidates += score to target
                    }
                }
            }
        }
        return candidates.maxByOrNull { it.first }?.second
    }

    private fun detectHostInstallPath(): Path? {
        val fromWorkshop = runCatching {
            val loc = WorkshopApi.instance.javaClass.protectionDomain?.codeSource?.location
            loc?.toURI()?.let(Path::of)?.toAbsolutePath()?.normalize()
        }.getOrNull()
        if (fromWorkshop != null) return fromWorkshop
        return runCatching {
            System.getProperty("java.home")?.takeIf(String::isNotBlank)?.let(Path::of)?.toAbsolutePath()?.normalize()
        }.getOrNull()
    }

    private fun envPath(name: String): Path? =
        System.getenv(name)?.takeIf(String::isNotBlank)?.let { runCatching { Path.of(it) }.getOrNull() }
}

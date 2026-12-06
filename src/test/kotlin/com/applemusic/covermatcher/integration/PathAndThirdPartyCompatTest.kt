@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.storage.DataDirectoryResolver
import com.xuncorp.spw.workshop.api.Channel
import com.xuncorp.spw.workshop.api.PluginContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.classfile.ClassFile
import java.lang.constant.ClassDesc
import java.lang.constant.MethodTypeDesc
import java.nio.file.Files
import java.nio.file.Path

class PathAndThirdPartyCompatTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ==================== 问题四：Steam / Microsoft Store 数据目录路径解析测试 ====================

    @Test
    fun `extractPackageFamilyNameFromWindowsApps parses arbitrary Store package names without hardcoding`() {
        val hostPath = Path.of(
            "C:\\Program Files\\WindowsApps\\Sakawish.SaltPlayerforWindows_1.20.0.0_x64__q65q631pyh094\\app\\ffmpeg-x64.dll",
        )
        assertEquals(
            "Sakawish.SaltPlayerforWindows_q65q631pyh094",
            DataDirectoryResolver.extractPackageFamilyNameFromWindowsApps(hostPath),
        )

        val steamPath = Path.of("D:\\SteamLibrary\\steamapps\\common\\Salt Player\\app\\voxzen.jar")
        assertNull(DataDirectoryResolver.extractPackageFamilyNameFromWindowsApps(steamPath))
    }

    @Test
    fun `resolvePhysicalPathForExplorer maps MSIX Store virtual Roaming path to real LocalCache physical path`() {
        val fakeUser = tempFolder.newFolder("user-测试 空间").toPath()
        val roaming = fakeUser.resolve("AppData/Roaming")
        val local = fakeUser.resolve("AppData/Local")
        val rel = Path.of("Salt Player for Windows/workshop/data/com.applemusic.covermatcher/apple-music-cover-data")
        val logical = roaming.resolve(rel)
        val pfn = "Sakawish.SaltPlayerforWindows_q65q631pyh094"
        val physical = local.resolve("Packages").resolve(pfn).resolve("LocalCache/Roaming").resolve(rel)
        Files.createDirectories(physical)

        val hostInstall = Path.of("C:\\Program Files\\WindowsApps\\Sakawish.SaltPlayerforWindows_1.20.0.0_x64__q65q631pyh094\\app\\ffmpeg-x64.dll")
        val msCtx = PluginContext("com.applemusic.covermatcher", "1.0.4", fakeUser.toString(), "1.20.0", Channel.MS)

        val result = DataDirectoryResolver.resolvePhysicalPathForExplorer(
            logicalPath = logical,
            context = msCtx,
            hostCodeSourcePath = hostInstall,
            roamingAppData = roaming,
            localAppData = local,
        )

        assertTrue("Microsoft Store (MSIX) 应自动重定向至 LocalCache 物理路径", result.isMsixRedirected)
        assertEquals(physical.toAbsolutePath().normalize(), result.physicalPath)
    }

    @Test
    fun `resolvePhysicalPathForExplorer keeps Steam path directly and creates missing directory with spaces and CJK`() {
        val fakeUser = tempFolder.newFolder("steam-用户 目录").toPath()
        val roaming = fakeUser.resolve("AppData/Roaming")
        val local = fakeUser.resolve("AppData/Local")
        val logical = roaming.resolve("Salt Player for Windows/workshop/data/com.applemusic.covermatcher/apple-music-cover-data")
        assertFalse("首次使用前目录尚未创建", Files.exists(logical))

        val steamCtx = PluginContext("com.applemusic.covermatcher", "1.0.4", fakeUser.toString(), "1.20.0", Channel.Steam)
        val steamHost = Path.of("D:\\SteamLibrary\\steamapps\\common\\Salt Player\\app\\voxzen.jar")

        val result = DataDirectoryResolver.resolvePhysicalPathForExplorer(
            logicalPath = logical,
            context = steamCtx,
            hostCodeSourcePath = steamHost,
            roamingAppData = roaming,
            localAppData = local,
        )

        assertFalse("Steam 版不应触发 MSIX 重定向", result.isMsixRedirected)
        assertEquals(logical.toAbsolutePath().normalize(), result.physicalPath)
        assertTrue("目录不存在时应安全自动创建", Files.isDirectory(result.physicalPath))
    }

    @Test
    fun `resolvePhysicalPathForExplorer falls back to scanning Packages when WindowsApps host path is unavailable`() {
        val fakeUser = tempFolder.newFolder("msix-fallback-user").toPath()
        val roaming = fakeUser.resolve("AppData/Roaming")
        val local = fakeUser.resolve("AppData/Local")
        val rel = Path.of("Salt Player for Windows/workshop/data/com.applemusic.covermatcher/apple-music-cover-data")
        val logical = roaming.resolve(rel)
        val physical = local.resolve("Packages/Sakawish.SaltPlayerforWindows_custom123/LocalCache/Roaming").resolve(rel)
        Files.createDirectories(physical.resolve("database"))
        Files.writeString(physical.resolve("database/cover-index.db"), "stub")

        val msCtx = PluginContext("com.applemusic.covermatcher", "1.0.4", fakeUser.toString(), "1.20.0", Channel.MS)
        val result = DataDirectoryResolver.resolvePhysicalPathForExplorer(
            logicalPath = logical,
            context = msCtx,
            hostCodeSourcePath = null,
            roamingAppData = roaming,
            localAppData = local,
        )

        assertTrue(result.isMsixRedirected)
        assertEquals(physical.toAbsolutePath().normalize(), result.physicalPath)
    }

    // ==================== 问题五：WorkshopMethodAdvice 返回值写回探测测试 ====================

    @Test
    fun `checkAdviceExitWritesReturnSlot detects stripped astore_1 vs valid astore_1 bytecode`() {
        val adviceDesc = ClassDesc.of("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodAdvice")
        val frameDesc = ClassDesc.of("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame")
        val exitType = MethodTypeDesc.ofDescriptor(
            "(Lcom/xuncorp/voxzen/workshop/hooks/WorkshopMethodFrame;Ljava/lang/Object;Ljava/lang/Throwable;)V",
        )

        // 模拟 SPW 1.19.3 / 1.20.0 被 R8 优化掉 astore_1 的字节码（只有 pop + return）
        val brokenBytes = ClassFile.of().build(adviceDesc) { cb ->
            cb.withMethodBody("exit", exitType, ClassFile.ACC_PUBLIC or ClassFile.ACC_STATIC) { code ->
                code.aload(1)
                code.pop()
                code.return_()
            }
        }
        assertFalse(
            "当 exit 方法未写回槽位 1 (returnValue) 时必须检测为 false，以跳过破坏性 Hook",
            SpwHostCoverTargets.checkAdviceExitWritesReturnSlot(brokenBytes),
        )

        // 模拟未来 SPW 修复后正确执行 astore_1 写回的字节码
        val fixedBytes = ClassFile.of().build(adviceDesc) { cb ->
            cb.withMethodBody("exit", exitType, ClassFile.ACC_PUBLIC or ClassFile.ACC_STATIC) { code ->
                code.aload(0)
                code.astore(1)
                code.return_()
            }
        }
        assertTrue(
            "当 exit 方法正确写回槽位 1 时应检测为 true",
            SpwHostCoverTargets.checkAdviceExitWritesReturnSlot(fixedBytes),
        )
        assertEquals("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame", frameDesc.packageName() + "." + frameDesc.displayName())
    }
}

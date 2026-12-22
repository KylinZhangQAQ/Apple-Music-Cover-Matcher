package com.applemusic.covermatcher.ui.theme

import com.applemusic.covermatcher.diagnostics.PluginLogger
import java.awt.Window
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.util.concurrent.atomic.AtomicReference

/**
 * Windows 原生标题栏深浅色主题同步器（基于 JDK 25 内置 FFM API，零额外依赖）。
 *
 * - 通过 `WComponentPeer.getHWnd()` 获取 JFrame 的原生 Win32 HWND；
 * - 调用 `dwmapi.dll` 的 `DwmSetWindowAttribute` 设置 `DWMWA_USE_IMMERSIVE_DARK_MODE (20)`，
 *   若在旧版 Windows 10 (1809–1909) 返回非 S_OK，自动回退尝试属性 `19`；
 * - 随后通过 `user32.dll` 的 `SetWindowPos(..., SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED)`
 *   通知 Windows 立即重绘非客户区标题栏，使运行期间实时切换深浅色即时生效且不闪烁/不移动窗口。
 */
object WindowsTitleBarTheme {

    internal const val DWMWA_USE_IMMERSIVE_DARK_MODE: Int = 20
    internal const val DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1: Int = 19
    private const val SWP_FRAME_REFRESH_FLAGS: Int = 0x0001 or 0x0002 or 0x0004 or 0x0010 or 0x0020

    internal fun interface DwmAttributeSetter {
        /**
         * 调用 DwmSetWindowAttribute，返回 Win32 HRESULT（0 表示 S_OK）。
         */
        fun setIntAttribute(hwnd: Long, attribute: Int, value: Int): Int
    }

    data class ApplyResult(
        val applied: Boolean,
        val hwnd: Long = 0L,
        val usedAttribute: Int? = null,
        val hresult: Int? = null,
        val reason: String,
    ) {
        val hwndHex: String get() = if (hwnd != 0L) "0x${hwnd.toULong().toString(16)}" else "0x0"
        val hresultHex: String get() = hresult?.let { "0x${it.toUInt().toString(16).padStart(8, '0')}" } ?: "N/A"
    }

    private data class HwndResolution(
        val hwnd: Long?,
        val peerClass: String? = null,
        val error: String? = null,
    )

    private val lastLoggedSignature = AtomicReference<String?>(null)

    private val dwmSetWindowAttributeHandle: MethodHandle? by lazy {
        if (!isWindowsOs()) return@lazy null
        runCatching {
            val lookup = SymbolLookup.libraryLookup("dwmapi", Arena.global())
            val symbol = lookup.find("DwmSetWindowAttribute").orElse(null) ?: return@runCatching null
            Linker.nativeLinker().downcallHandle(
                symbol,
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,      // HRESULT
                    ValueLayout.JAVA_LONG,     // HWND
                    ValueLayout.JAVA_INT,      // DWORD dwAttribute
                    ValueLayout.ADDRESS,       // LPCVOID pvAttribute
                    ValueLayout.JAVA_INT,      // DWORD cbAttribute
                ),
            )
        }.getOrNull()
    }

    private val setWindowPosHandle: MethodHandle? by lazy {
        if (!isWindowsOs()) return@lazy null
        runCatching {
            val lookup = SymbolLookup.libraryLookup("user32", Arena.global())
            val symbol = lookup.find("SetWindowPos").orElse(null) ?: return@runCatching null
            Linker.nativeLinker().downcallHandle(
                symbol,
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,      // BOOL
                    ValueLayout.JAVA_LONG,     // HWND
                    ValueLayout.JAVA_LONG,     // HWND hWndInsertAfter
                    ValueLayout.JAVA_INT,      // X
                    ValueLayout.JAVA_INT,      // Y
                    ValueLayout.JAVA_INT,      // cx
                    ValueLayout.JAVA_INT,      // cy
                    ValueLayout.JAVA_INT,      // uFlags
                ),
            )
        }.getOrNull()
    }

    private val nativeDwmSetter = DwmAttributeSetter { hwnd, attribute, value ->
        val handle = dwmSetWindowAttributeHandle ?: return@DwmAttributeSetter -1
        Arena.ofConfined().use { arena ->
            val valueBuf: MemorySegment = arena.allocateFrom(ValueLayout.JAVA_INT, value)
            (handle.invoke(hwnd, attribute, valueBuf, 4) as? Int) ?: -1
        }
    }

    fun applyDarkTitleBar(
        window: Window,
        isDark: Boolean,
        logger: PluginLogger? = null,
    ): ApplyResult {
        if (!isWindowsOs()) {
            return ApplyResult(applied = false, reason = "NON_WINDOWS")
        }
        if (!window.isDisplayable) {
            return ApplyResult(applied = false, reason = "WINDOW_NOT_DISPLAYABLE")
        }
        val resolved = resolveWindowHwnd(window)
        val hwnd = resolved.hwnd
        if (hwnd == null || hwnd == 0L) {
            val detail = resolved.error ?: "peer=${resolved.peerClass ?: "null"}"
            val res = ApplyResult(applied = false, hwnd = 0L, reason = "HWND_UNAVAILABLE:$detail")
            logOncePerState(
                logger = logger,
                signature = "FAIL:$detail",
                message = "无法获取 JFrame 原生 HWND (window=${window.javaClass.simpleName}, isDark=$isDark, detail=$detail)，跳过标题栏深浅色同步",
            )
            return res
        }
        val result = applyDarkTitleBarToHwnd(
            hwnd = hwnd,
            isDark = isDark,
            setter = nativeDwmSetter,
            frameRefresher = { h -> refreshNonClientFrame(h) },
        )
        val sig = "${result.hwndHex}:$isDark:${result.applied}:${result.usedAttribute}:${result.hresultHex}:${result.reason}"
        if (result.applied) {
            logOncePerState(
                logger = logger,
                signature = sig,
                message = "Windows 标题栏主题同步成功: hwnd=${result.hwndHex} peer=${resolved.peerClass} isDark=$isDark attr=${result.usedAttribute} hresult=${result.hresultHex} (${result.reason})",
            )
        } else {
            logOncePerState(
                logger = logger,
                signature = sig,
                message = "Windows DwmSetWindowAttribute 调用失败: hwnd=${result.hwndHex} peer=${resolved.peerClass} isDark=$isDark attr=${result.usedAttribute} hresult=${result.hresultHex} (${result.reason})",
            )
        }
        return result
    }

    internal fun applyDarkTitleBarToHwnd(
        hwnd: Long,
        isDark: Boolean,
        setter: DwmAttributeSetter,
        frameRefresher: (Long) -> Unit = {},
    ): ApplyResult {
        if (hwnd == 0L) {
            return ApplyResult(applied = false, hwnd = 0L, reason = "INVALID_HWND")
        }
        val flag = if (isDark) 1 else 0
        val hr20 = runCatching { setter.setIntAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, flag) }.getOrDefault(-1)
        if (hr20 == 0) {
            runCatching { frameRefresher(hwnd) }
            return ApplyResult(
                applied = true,
                hwnd = hwnd,
                usedAttribute = DWMWA_USE_IMMERSIVE_DARK_MODE,
                hresult = hr20,
                reason = "OK_ATTR_20",
            )
        }
        val hr19 = runCatching {
            setter.setIntAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1, flag)
        }.getOrDefault(-1)
        if (hr19 == 0) {
            runCatching { frameRefresher(hwnd) }
            return ApplyResult(
                applied = true,
                hwnd = hwnd,
                usedAttribute = DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1,
                hresult = hr19,
                reason = "OK_ATTR_19",
            )
        }
        return ApplyResult(
            applied = false,
            hwnd = hwnd,
            usedAttribute = DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1,
            hresult = hr19,
            reason = "DWM_FAILED_HR20_0x${hr20.toUInt().toString(16)}_HR19_0x${hr19.toUInt().toString(16)}",
        )
    }

    private fun refreshNonClientFrame(hwnd: Long) {
        val handle = setWindowPosHandle ?: return
        runCatching {
            handle.invoke(hwnd, 0L, 0, 0, 0, 0, SWP_FRAME_REFRESH_FLAGS)
        }
    }

    internal fun resolveWindowHwndValue(window: Window): Long? = resolveWindowHwnd(window).hwnd

    private fun resolveWindowHwnd(window: Window): HwndResolution =
        try {
            // 必须通过已开放模块 sun.awt 的公共接口 AWTAccessor$ComponentAccessor 调用 getPeer，
            // 不能通过实现类 compAccessor.javaClass（位于未开放的 java.awt.Component$1），否则在 JVM 25 下会抛 IllegalAccessException。
            val accessorClass = Class.forName("sun.awt.AWTAccessor")
            val compAccessorIface = Class.forName("sun.awt.AWTAccessor\$ComponentAccessor")
            val compAccessor = accessorClass.getMethod("getComponentAccessor").invoke(null)
            val peer = compAccessorIface.getMethod("getPeer", java.awt.Component::class.java)
                .invoke(compAccessor, window)
                ?: return HwndResolution(hwnd = null, error = "peer_is_null")

            val wComponentPeerClass = runCatching { Class.forName("sun.awt.windows.WComponentPeer") }.getOrNull()
            val getHwndMethod = wComponentPeerClass
                ?.takeIf { it.isInstance(peer) }
                ?.let { runCatching { it.getMethod("getHWnd") }.getOrNull() }
                ?: generateSequence<Class<*>>(peer.javaClass) { it.superclass }
                    .mapNotNull { c -> runCatching { c.getDeclaredMethod("getHWnd") }.getOrNull() }
                    .firstOrNull()
                    ?.apply { trySetAccessible() }
                ?: return HwndResolution(hwnd = null, peerClass = peer.javaClass.name, error = "getHWnd_not_found")

            val hwnd = (getHwndMethod.invoke(peer) as? Long)?.takeIf { it != 0L }
            HwndResolution(
                hwnd = hwnd,
                peerClass = peer.javaClass.name,
                error = if (hwnd == null) "hwnd_is_zero" else null,
            )
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            HwndResolution(hwnd = null, error = "${cause.javaClass.simpleName}:${cause.message}")
        }

    private fun isWindowsOs(): Boolean =
        System.getProperty("os.name").orEmpty().contains("Windows", ignoreCase = true)

    private fun logOncePerState(logger: PluginLogger?, signature: String, message: String) {
        if (lastLoggedSignature.getAndSet(signature) != signature) {
            logger?.debug("TitleBarTheme", message)
        }
    }
}

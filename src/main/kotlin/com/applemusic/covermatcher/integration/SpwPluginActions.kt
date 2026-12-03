package com.applemusic.covermatcher.integration

import com.applemusic.covermatcher.ui.WorkspacePage

/**
 * 供 src/main/resources/preference_config.json 中按钮项 (on_click) 反射调用的静态动作入口。
 */
object SpwPluginActions {

    @JvmStatic
    fun openWorkspaceHome() {
        PluginRuntime.openWorkspace(WorkspacePage.HOME)
    }

    @JvmStatic
    fun openAutoMatch() {
        PluginRuntime.openWorkspace(WorkspacePage.AUTO_MATCH)
    }

    @JvmStatic
    fun openManualMatchCurrent() {
        PluginRuntime.openManualMatchForCurrentSong()
    }

    @JvmStatic
    fun openCoverLibrary() {
        PluginRuntime.openWorkspace(WorkspacePage.COVER_LIBRARY)
    }

    @JvmStatic
    fun openDataDirectory() {
        PluginRuntime.openDataDirectory()
    }

    @JvmStatic
    fun clearPluginCaches() {
        PluginRuntime.clearSearchAndTempCaches()
    }
}

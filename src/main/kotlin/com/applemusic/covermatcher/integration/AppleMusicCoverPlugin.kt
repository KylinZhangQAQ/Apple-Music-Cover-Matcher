package com.applemusic.covermatcher.integration

import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.SpwPlugin

/**
 * Apple Music Cover Matcher 插件入口类。
 * 继承自官方 SpwPlugin，管理完整生命周期与资源释放。
 */
class AppleMusicCoverPlugin(
    pluginContext: PluginContext,
) : SpwPlugin(pluginContext) {

    override fun start() {
        PluginRuntime.start(pluginContext)
    }

    override fun stop() {
        PluginRuntime.stop()
    }

    override fun update() {
        PluginRuntime.onUpdate(pluginContext)
    }

    override fun delete() {
        PluginRuntime.onDelete()
    }
}

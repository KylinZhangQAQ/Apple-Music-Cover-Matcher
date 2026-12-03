package com.applemusic.covermatcher.integration

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import org.pf4j.Extension

/**
 * 播放状态与换曲监听扩展点。
 *
 * 注意：onBeforeLoadLyrics 仅用于在换曲第一时间感知新 MediaItem，始终返回 null，
 * 确保零侵入保留 SPW 原生歌词加载与 SPW-Lyrics 等第三方歌词插件的完整执行链。
 */
@Extension
class SpwPlaybackExtension : PlaybackExtensionPoint {
    override fun onStateChanged(state: PlaybackExtensionPoint.State) {
        PluginRuntime.onPlaybackStateChanged(state)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        PluginRuntime.onIsPlayingChanged(isPlaying)
    }

    override fun onBeforeLoadLyrics(mediaItem: PlaybackExtensionPoint.MediaItem): String? {
        PluginRuntime.onTrackLoading(mediaItem)
        return null
    }
}

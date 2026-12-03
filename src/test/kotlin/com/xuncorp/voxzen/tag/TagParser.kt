package com.xuncorp.voxzen.tag

import androidx.compose.ui.graphics.ImageBitmap

/**
 * 仿真 SPW 宿主封面解码单例 (com.xuncorp.voxzen.tag.TagParser)，
 * 保持与真实 SPW 完全一致的类名、INSTANCE 单例结构与 (String, int, int) -> Object 方法签名。
 */
object TagParser {
    private val embeddedCovers = LinkedHashMap<String, (Int, Int) -> ImageBitmap?>()

    fun registerEmbeddedCover(songPath: String, generator: (Int, Int) -> ImageBitmap?) {
        embeddedCovers[songPath] = generator
    }

    fun clearEmbeddedCovers() {
        embeddedCovers.clear()
    }

    /**
     * 模拟混淆后的宿主封面读取方法：参数签名严格为 (String, int, int)，返回类型为 Any? (对应 Kotlin Result<ImageBitmap?> / ImageBitmap?)。
     */
    fun decodeEmbeddedArtwork(songPath: String, width: Int, height: Int): Any? {
        return embeddedCovers[songPath]?.invoke(width, height)
    }
}

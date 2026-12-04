package com.applemusic.covermatcher.domain

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * 基于 OpenCC 官方标准词表（Apache-2.0）的纯 Kotlin 多阶段繁简与港台异体转换器。
 *
 * 转换流水线（最长前向匹配 FMM，绝不修改原始元数据）：
 * 1. 阶段一（港台异体与地域词组归一化 -> OpenCC 标准繁体）：
 *    合并 `TWVariantsRevPhrases`、`HKVariantsRevPhrases` 与反向 `TWVariants`、`HKVariants`；
 * 2. 阶段二（OpenCC 标准繁体 -> 简体中文）：
 *    合并 `TSPhrases`（词组级优先）与 `TSCharacters`（5,000+ 标准繁简字表）。
 *
 * 特点：
 * - 零第三方传递依赖、零 native DLL、100% 兼容 SPW 裁剪 JRE 与离线构建；
 * - 词表懒加载并缓存，单次转换 O(N * maxKeyLen)，内存占用极小。
 */
object OpenCcConverter {

    private class FmmDict(
        private val entries: Map<String, String>,
        private val maxKeyLength: Int,
    ) {
        fun convert(input: String): String {
            if (input.isEmpty() || entries.isEmpty()) return input
            val len = input.length
            var changed = false
            val out = StringBuilder(len)
            var i = 0
            while (i < len) {
                var matchedLen = 0
                var replacement: String? = null
                val limit = minOf(maxKeyLength, len - i)
                for (l in limit downTo 1) {
                    val sub = input.substring(i, i + l)
                    val mapped = entries[sub]
                    if (mapped != null) {
                        matchedLen = l
                        replacement = mapped
                        break
                    }
                }
                if (replacement != null) {
                    out.append(replacement)
                    if (!changed && replacement != input.substring(i, i + matchedLen)) {
                        changed = true
                    }
                    i += matchedLen
                } else {
                    out.append(input[i])
                    i++
                }
            }
            return if (changed) out.toString() else input
        }

        val size: Int get() = entries.size
    }

    private val variantToStandardDict: FmmDict by lazy {
        val merged = HashMap<String, String>(2048)
        // 1. 反向加载 TWVariants / HKVariants（原文件为 标准 -> 异体，反转为 异体 -> 标准）
        loadInto(merged, "/opencc/TWVariants.txt", reverse = true)
        loadInto(merged, "/opencc/HKVariants.txt", reverse = true)
        // 2. 加载港台异体词组表（词组优先覆盖单字）
        loadInto(merged, "/opencc/TWVariantsRevPhrases.txt", reverse = false)
        loadInto(merged, "/opencc/HKVariantsRevPhrases.txt", reverse = false)
        buildFmmDict(merged)
    }

    private val tradToSimpDict: FmmDict by lazy {
        val merged = HashMap<String, String>(8192)
        // 先加载单字，再用词组覆盖以保证词组级语义优先
        loadInto(merged, "/opencc/TSCharacters.txt", reverse = false)
        loadInto(merged, "/opencc/TSPhrases.txt", reverse = false)
        // 补充常见音乐元数据港台异体/通用简体映射（防止异体字漏网）
        val extras = mapOf(
            "臺" to "台",
            "裏" to "里",
            "裡" to "里",
            "爲" to "为",
            "為" to "为",
            "啓" to "启",
            "啟" to "启",
            "羣" to "群",
            "衆" to "众",
            "峯" to "峰",
            "綫" to "线",
            "眞" to "真",
            "着" to "着",
            "著" to "着",
            "妳" to "你",
            "牠" to "它",
            "汙" to "污",
            "煙" to "烟",
            "菸" to "烟",
            "遊" to "游",
            "餘" to "余",
            "嘆" to "叹",
            "歎" to "叹",
            "癡" to "痴",
            "獃" to "呆",
            "樑" to "梁",
        )
        for ((k, v) in extras) {
            merged.putIfAbsent(k, v)
        }
        buildFmmDict(merged)
    }

    private val simpToTradDict: FmmDict by lazy {
        val merged = HashMap<String, String>(8192)
        // 基于已内置的 OpenCC TSCharacters / TSPhrases 反向构建轻量简→繁表（不新增外部依赖）
        loadInto(merged, "/opencc/TSCharacters.txt", reverse = true)
        loadInto(merged, "/opencc/TSPhrases.txt", reverse = true)
        // 音乐元数据高频无歧义简→繁优先覆盖（避免一对多映射选到生僻异体字）
        val musicPreferredTrad = mapOf(
            "叶" to "葉",
            "伦" to "倫",
            "孙" to "孫",
            "荣" to "榮",
            "谦" to "謙",
            "张" to "張",
            "陈" to "陳",
            "国" to "國",
            "说" to "說",
            "爱" to "愛",
            "风" to "風",
            "梦" to "夢",
            "听" to "聽",
            "声" to "聲",
            "乐" to "樂",
            "华" to "華",
            "东" to "東",
            "龙" to "龍",
            "专" to "專",
            "辑" to "輯",
            "选" to "選",
            "记" to "記",
            "恋" to "戀",
            "画" to "畫",
            "电" to "電",
            "词" to "詞",
            "语" to "語",
            "双" to "雙",
            "节" to "節",
            "无" to "無",
            "与" to "與",
            "为" to "為",
            "红" to "紅",
            "蓝" to "藍",
            "绿" to "綠",
            "远" to "遠",
            "边" to "邊",
            "后" to "後",
            "发" to "發",
            "台" to "台",
            "里" to "裡",
            "秘" to "秘",
            "秘密" to "秘密",
            "轩" to "軒",
            "锋" to "鋒",
            "颜" to "顏",
            "宠" to "寵",
            "绅" to "紳",
            "萧" to "蕭",
            "杰" to "杰",
            "周杰伦" to "周杰倫",
            "叶惠美" to "葉惠美",
            "孙燕姿" to "孫燕姿",
            "李荣浩" to "李榮浩",
            "薛之谦" to "薛之謙",
            "张国荣" to "張國榮",
            "陈奕迅" to "陳奕迅",
            "邓紫棋" to "鄧紫棋",
            "林俊杰" to "林俊傑",
            "谢霆锋" to "謝霆鋒",
            "张敬轩" to "張敬軒",
        )
        merged.putAll(musicPreferredTrad)
        buildFmmDict(merged)
    }

    /**
     * 将任意简体、台湾繁体、香港繁体或混用中文文本归一化为标准简体中文（仅用于匹配计算）。
     */
    fun toSimplified(input: String): String {
        if (input.isEmpty()) return input
        val standardized = variantToStandardDict.convert(input)
        return tradToSimpDict.convert(standardized)
    }

    /**
     * 将输入文本转换为常见繁体中文（仅用于搜索阶段按需尝试繁体关键词，绝不修改原始元数据）。
     */
    fun toTraditional(input: String): String {
        if (input.isEmpty()) return input
        return simpToTradDict.convert(input)
    }

    /**
     * 生成去重后的检索关键词变体列表（顺序：原词 -> 简体 -> 繁体），供搜索阶段按需回退尝试。
     */
    fun buildSearchKeywordVariants(keywords: String): List<String> {
        val trimmed = keywords.trim()
        if (trimmed.isEmpty()) return emptyList()
        val variants = LinkedHashSet<String>(3)
        variants += trimmed
        val simp = toSimplified(trimmed)
        if (simp.isNotBlank()) variants += simp
        val trad = toTraditional(trimmed)
        if (trad.isNotBlank()) variants += trad
        return variants.toList()
    }

    /**
     * 诊断信息：确认词典是否成功加载。
     */
    fun dictionaryStats(): Pair<Int, Int> = variantToStandardDict.size to tradToSimpDict.size

    private fun buildFmmDict(map: Map<String, String>): FmmDict {
        var maxLen = 1
        for (k in map.keys) {
            if (k.length > maxLen) maxLen = k.length
        }
        return FmmDict(map, maxLen)
    }

    private fun loadInto(
        target: MutableMap<String, String>,
        resourcePath: String,
        reverse: Boolean,
    ) {
        val stream = OpenCcConverter::class.java.getResourceAsStream(resourcePath) ?: return
        BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
            reader.lineSequence().forEach { rawLine ->
                val line = rawLine.trimStart('\uFEFF').trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEach
                val tabIdx = line.indexOf('\t')
                if (tabIdx <= 0 || tabIdx >= line.length - 1) return@forEach
                val left = line.substring(0, tabIdx).trim()
                val rightTokens = line.substring(tabIdx + 1).trim().split(' ').filter(String::isNotBlank)
                if (left.isEmpty() || rightTokens.isEmpty()) return@forEach
                if (!reverse) {
                    val canonical = rightTokens.first()
                    if (left != canonical) {
                        target[left] = canonical
                    }
                } else {
                    for (variant in rightTokens) {
                        if (variant != left) {
                            target.putIfAbsent(variant, left)
                        }
                    }
                }
            }
        }
    }
}

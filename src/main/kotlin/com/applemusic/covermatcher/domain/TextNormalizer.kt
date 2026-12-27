package com.applemusic.covermatcher.domain

import java.text.Normalizer
import kotlin.math.max

/**
 * 多语种音乐元数据文本归一化、OpenCC 繁简/港台异体折算、多歌手拆分、双语别名解析、
 * 版本标签提取与混合相似度计算工具。
 *
 * 原则：原始元数据永不就地修改；所有归一化结果仅用于匹配与可信度评分。
 */
object TextNormalizer {

    enum class VersionTag {
        DELUXE,
        REMASTERED,
        LIVE,
        EXPLICIT,
        CLEAN,
        ACOUSTIC,
        INSTRUMENTAL,
        REMIX,
        DEMO,
        TRIBUTE_OR_COVER,
        ANNIVERSARY,
        SOUNDTRACK,
        COMPILATION,
        SINGLE_OR_EP,
    }

    private val BRACKET_CONTENT_REGEX = Regex("""[\[【(（「『《]([^\]】)）」』》]+)[\]】)）」』》]""")
    private val PUNCTUATION_REGEX = Regex("""[^\p{L}\p{N}]+""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val SUBTITLE_SPLIT_REGEX = Regex("""\s*(?::|：|\s-\s|\s–\s|\s—\s|\s/\s)\s*""")

    private val ARTIST_SPLIT_REGEX = Regex(
        """(?i)\s*(?:/|、|,|，|;|；|&|＆|\+|×|\||\bfeat\.?(?=\s|$)|\bft\.?(?=\s|$)|\bfeaturing\b|\bwith\b|\bvs\.?(?=\s|$))\s*|(?<=\S)\s+[xX]\s+(?=\S)""",
    )
    private val LATIN_COMBINING_MARKS_REGEX = Regex("""[\u0300-\u036F]+""")
    private val LEADING_THE_REGEX = Regex("""^the\s+""")

    private val EDITION_STRIP_REGEX = Regex(
        """(?i)[\s\-–—:：]*[\[【(（]?(?:""" +
            """\b(?:deluxe(?:\s*edition|\s*version)?|expanded(?:\s*edition)?|remaster(?:ed)?(?:\s*\d{4})?|""" +
            """bonus\s*track(?:\s*version)?|special\s*edition|anniversary(?:\s*edition)?|collector'?s\s*edition|""" +
            """standard\s*edition|explicit(?:\s*version)?|clean(?:\s*version)?|single|ep)\b""" +
            """|豪华版|典藏版|珍藏版|庆功版|预购版|影音版|精装版|限量版|特别版|纪念版|周年版|重制版|母带重制""" +
            """)[\]】)）]?""",
    )

    private val TRIBUTE_NOISE_REGEX = Regex(
        """(?i)\b(karaoke|tribute\s+to|originally\s+performed\s+by|made\s+famous\s+by|in\s+the\s+style\s+of|8-bit|lullaby\s+renditions|piano\s+cover|伴奏|卡拉ok|翻唱)\b""",
    )

    /**
     * 使用 OpenCC 官方标准词表（港台异体 -> 标准繁体 -> 简体）将文本转换为简体中文。
     */
    fun toSimplified(input: String): String = OpenCcConverter.toSimplified(input)

    /**
     * 剥离拉丁字符附加音标（如 é -> e、ö -> o、å -> a、ñ -> n），
     * 仅作用于 Unicode 拉丁组合音标区（U+0300..U+036F），完整保留日文浊音/半浊音（U+3099/U+309A）及韩文音节。
     */
    fun foldLatinDiacritics(input: String): String {
        if (input.isEmpty() || !containsLatin(input)) return input
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
        val stripped = LATIN_COMBINING_MARKS_REGEX.replace(decomposed, "")
        return Normalizer.normalize(stripped, Normalizer.Form.NFC)
    }

    /**
     * 基础归一化：NFKC（全半角统一）、拉丁音标折叠、OpenCC 繁简/港台异体折算、小写化、可选去括号与标点。
     */
    fun normalize(raw: String, stripBrackets: Boolean = true): String {
        if (raw.isBlank()) return ""
        var text = toSimplified(foldLatinDiacritics(Normalizer.normalize(raw, Normalizer.Form.NFKC)))
            .lowercase()
            .replace('’', '\'')
            .replace('‘', '\'')
        if (stripBrackets) {
            text = BRACKET_CONTENT_REGEX.replace(text, " ")
        }
        text = PUNCTUATION_REGEX.replace(text, " ")
        return WHITESPACE_REGEX.replace(text, " ").trim()
    }

    /**
     * 仅做格式归一化（NFKC、小写、去标点/空白），**不做繁简转换**，用于计算原始字符相似度参考分。
     */
    fun normalizeRawFormatOnly(raw: String, stripBrackets: Boolean = true): String {
        if (raw.isBlank()) return ""
        var text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .lowercase()
            .replace('’', '\'')
            .replace('‘', '\'')
        if (stripBrackets) {
            text = BRACKET_CONTENT_REGEX.replace(text, " ")
        }
        text = PUNCTUATION_REGEX.replace(text, " ")
        return WHITESPACE_REGEX.replace(text, " ").trim()
    }

    fun compact(raw: String, stripBrackets: Boolean = true): String =
        normalize(raw, stripBrackets).replace(" ", "")

    fun stripEditionNoiseForAlbumKey(album: String): String {
        val simplified = toSimplified(Normalizer.normalize(album, Normalizer.Form.NFKC))
        return EDITION_STRIP_REGEX.replace(simplified, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    /**
     * 提取主名称、副标题分段与括号内别名（例如 "葉惠美 (Ye Hui Mei)" -> ["叶惠美", "ye hui mei", "叶惠美 ye hui mei"]）。
     */
    fun extractAliases(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val aliases = LinkedHashSet<String>()
        val main = normalize(raw, stripBrackets = true)
        if (main.isNotBlank()) aliases += main

        // 拆分冒号/破折号副标题（如 "范特西 - 特别版" 或 "Ye Hui Mei: Special"）
        val simplifiedRaw = toSimplified(Normalizer.normalize(raw, Normalizer.Form.NFKC))
        val subtitleParts = SUBTITLE_SPLIT_REGEX.split(simplifiedRaw)
        if (subtitleParts.size > 1) {
            val head = normalize(subtitleParts.first(), stripBrackets = true)
            if (head.length >= 2) aliases += head
        }

        BRACKET_CONTENT_REGEX.findAll(raw).forEach { match ->
            val inner = match.groupValues[1]
            // 若括号内不是纯版本标签，则视作外文名/别名/副标题
            if (extractVersionTags(inner).isEmpty()) {
                val cleanInner = normalize(inner, stripBrackets = false)
                if (cleanInner.isNotBlank()) aliases += cleanInner
            }
        }
        val full = normalize(raw, stripBrackets = false)
        if (full.isNotBlank()) aliases += full
        return aliases.toList()
    }

    /**
     * 扩展单个艺人名称的双语等价别名（含原始归一化形式、括号别名及跨地区双语艺名）。
     */
    fun expandArtistAliases(rawArtist: String): Set<String> {
        val result = LinkedHashSet<String>()
        for (alias in extractAliases(rawArtist)) {
            val comp = alias.replace(" ", "")
            if (comp.isNotBlank()) {
                result += alias
                ArtistAliasRegistry.lookupGroup(comp)?.let { equivalents ->
                    result.addAll(equivalents)
                }
            }
        }
        return result
    }

    /**
     * 判断两个艺人名是否命中已知跨地区双语别名等价组（如 周杰伦 <-> Jay Chou、米津玄師 <-> Kenshi Yonezu、아이유 <-> IU）。
     */
    fun areBilingualArtistAliases(left: String, right: String): Boolean {
        val leftCompacts = extractAliases(left).map { it.replace(" ", "") }.filter(String::isNotBlank)
        val rightCompacts = extractAliases(right).map { it.replace(" ", "") }.filter(String::isNotBlank)
        if (leftCompacts.isEmpty() || rightCompacts.isEmpty()) return false
        for (l in leftCompacts) {
            val group = ArtistAliasRegistry.lookupGroup(l) ?: continue
            if (rightCompacts.any { it in group }) return true
        }
        return false
    }

    fun splitArtists(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.split(ARTIST_SPLIT_REGEX)
            .map { part -> part.trim().trim('(', ')', '（', '）', '[', ']', '【', '】').trim() }
            .filter(String::isNotBlank)
            .distinctBy { compact(it, stripBrackets = false) }
    }

    fun extractVersionTags(raw: String): Set<VersionTag> {
        if (raw.isBlank()) return emptySet()
        val lower = toSimplified(Normalizer.normalize(raw, Normalizer.Form.NFKC)).lowercase()
        val tags = LinkedHashSet<VersionTag>()
        if (Regex("""\bdeluxe\b|\bexpanded\b|豪华版|典藏版|珍藏版|庆功版|精装版|特别版""").containsMatchIn(lower)) {
            tags += VersionTag.DELUXE
        }
        if (Regex("""\bremaster(?:ed)?\b|重制版|母带重制""").containsMatchIn(lower)) {
            tags += VersionTag.REMASTERED
        }
        if (Regex("""\blive\b|\bconcert\b|现场版?|演唱会|巡回""").containsMatchIn(lower)) {
            tags += VersionTag.LIVE
        }
        if (Regex("""\bexplicit\b""").containsMatchIn(lower)) tags += VersionTag.EXPLICIT
        if (Regex("""\bclean\b""").containsMatchIn(lower)) tags += VersionTag.CLEAN
        if (Regex("""\bacoustic\b|\bunplugged\b|不插电|木吉他版""").containsMatchIn(lower)) {
            tags += VersionTag.ACOUSTIC
        }
        if (Regex("""\binstrumental\b|\binst\.?\b|\boff\s*vocal\b|伴奏|纯音乐""").containsMatchIn(lower)) {
            tags += VersionTag.INSTRUMENTAL
        }
        if (Regex("""\bremix\b|混音版""").containsMatchIn(lower)) tags += VersionTag.REMIX
        if (Regex("""\bdemo\b|小样""").containsMatchIn(lower)) tags += VersionTag.DEMO
        if (TRIBUTE_NOISE_REGEX.containsMatchIn(lower)) tags += VersionTag.TRIBUTE_OR_COVER
        if (Regex("""\banniversary\b|周年""").containsMatchIn(lower)) tags += VersionTag.ANNIVERSARY
        if (Regex("""\bsoundtrack\b|\bost\b|original\s+motion\s+picture|电影原声|电视原声|原声带|原声大碟""").containsMatchIn(lower)) {
            tags += VersionTag.SOUNDTRACK
        }
        if (Regex("""\bgreatest\s+hits\b|\bbest\s+of\b|\bcollection\b|\banthology\b|精选辑?|新歌\s*\+\s*精选|金曲精选|全记录""").containsMatchIn(lower)) {
            tags += VersionTag.COMPILATION
        }
        if (Regex("""\bsingle\b|\bep\b""").containsMatchIn(lower)) tags += VersionTag.SINGLE_OR_EP
        return tags
    }

    fun isTributeOrKaraokeNoise(raw: String): Boolean =
        TRIBUTE_NOISE_REGEX.containsMatchIn(toSimplified(Normalizer.normalize(raw, Normalizer.Form.NFKC)))

    fun containsCjk(raw: String): Boolean =
        raw.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }

    fun containsKoreanHangul(raw: String): Boolean =
        raw.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HANGUL }

    fun containsEastAsianScript(raw: String): Boolean =
        containsCjk(raw) || containsJapaneseKana(raw) || containsKoreanHangul(raw)

    fun containsLatin(raw: String): Boolean =
        raw.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN }

    /**
     * 判断两个艺人名是否分属完全不同的书写体系（一侧为东亚文字：汉字/日文假名/韩文，另一侧为纯拉丁字母）。
     */
    fun isCrossScriptNonLatinAndLatin(left: String, right: String): Boolean {
        val leftEa = containsEastAsianScript(left)
        val leftLatin = containsLatin(left)
        val rightEa = containsEastAsianScript(right)
        val rightLatin = containsLatin(right)
        return (leftEa && !leftLatin && rightLatin && !rightEa) ||
            (leftLatin && !leftEa && rightEa && !rightLatin)
    }

    /**
     * 兼容保留旧方法名。
     */
    fun isCrossScriptCjkAndLatin(left: String, right: String): Boolean =
        isCrossScriptNonLatinAndLatin(left, right)

    /**
     * 判断两个艺人名是否命中了“已知但互不相同的两个双语艺人组”（如 周杰伦 vs JJ Lin、아이유 vs BTS）。
     * 用于在跨语种场景中依然严格阻断真正的不同歌手冲突。
     */
    fun areKnownDifferentBilingualArtists(left: String, right: String): Boolean {
        if (areBilingualArtistAliases(left, right)) return false
        val leftGroups = extractAliases(left)
            .map { it.replace(" ", "") }
            .mapNotNull { ArtistAliasRegistry.lookupGroup(it) }
        val rightGroups = extractAliases(right)
            .map { it.replace(" ", "") }
            .mapNotNull { ArtistAliasRegistry.lookupGroup(it) }
        if (leftGroups.isEmpty() || rightGroups.isEmpty()) return false
        return leftGroups.none { lg -> rightGroups.any { rg -> lg == rg } }
    }

    fun containsJapaneseKana(raw: String): Boolean =
        raw.any {
            val script = Character.UnicodeScript.of(it.code)
            script == Character.UnicodeScript.HIRAGANA || script == Character.UnicodeScript.KATAKANA
        }

    /**
     * 计算未做繁简转换时的原始格式相似度（用于评分诊断对比）。
     */
    fun rawSimilarity(left: String?, right: String?): Double {
        if (left.isNullOrBlank() && right.isNullOrBlank()) return 1.0
        if (left.isNullOrBlank() || right.isNullOrBlank()) return 0.0
        val l = normalizeRawFormatOnly(left, stripBrackets = false)
        val r = normalizeRawFormatOnly(right, stripBrackets = false)
        if (l.isEmpty() || r.isEmpty()) return 0.0
        return coreSimilarity(l, r)
    }

    /**
     * 计算两个名称（含 OpenCC 繁简/异体归一化与括号/副标题别名）在 [0.0, 1.0] 区间的最高语义相似度。
     */
    fun similarity(left: String?, right: String?): Double {
        if (left.isNullOrBlank() && right.isNullOrBlank()) return 1.0
        if (left.isNullOrBlank() || right.isNullOrBlank()) return 0.0

        val leftAliases = extractAliases(left)
        val rightAliases = extractAliases(right)
        if (leftAliases.isEmpty() || rightAliases.isEmpty()) return 0.0

        var best = 0.0
        for (l in leftAliases) {
            for (r in rightAliases) {
                val score = coreSimilarity(l, r)
                if (score > best) best = score
                if (best >= 0.999) return 1.0
            }
        }
        return best.coerceIn(0.0, 1.0)
    }

    /**
     * 艺人专用相似度：支持 OpenCC 繁简归一化 + 拉丁音标折叠 + 跨地区双语艺名等价 + 拉丁语序反转 + 欧美乐队冠词 "The " 容错。
     */
    fun artistNameSimilarity(left: String?, right: String?): Double {
        if (left.isNullOrBlank() && right.isNullOrBlank()) return 1.0
        if (left.isNullOrBlank() || right.isNullOrBlank()) return 0.0
        if (areBilingualArtistAliases(left, right)) return 0.98
        if (isReversedLatinNameMatch(left, right)) return 0.96
        if (isLeadingTheBandMatch(left, right)) return 0.97
        return similarity(left, right)
    }

    /**
     * 识别欧美乐队/艺人冠词差异（如 "The Beatles" <-> "Beatles"、"The Weeknd" <-> "Weeknd"）。
     */
    private fun isLeadingTheBandMatch(left: String, right: String): Boolean {
        if (containsEastAsianScript(left) || containsEastAsianScript(right)) return false
        val normL = normalize(left, stripBrackets = true)
        val normR = normalize(right, stripBrackets = true)
        val strippedL = LEADING_THE_REGEX.replaceFirst(normL, "")
        val strippedR = LEADING_THE_REGEX.replaceFirst(normR, "")
        if (strippedL.length < 4 || strippedR.length < 4) return false
        return (normL != strippedL || normR != strippedR) && strippedL == strippedR
    }

    /**
     * 识别拉丁化人名姓氏/名字顺序反转（如 "Yanzi Sun" <-> "Sun Yanzi"、"Utada Hikaru" <-> "Hikaru Utada"）。
     * 仅在两侧均为纯拉丁字母且包含 2–3 个长度 >= 2 的词元、且词元集合完全一致时生效，避免误合并不同歌手。
     */
    private fun isReversedLatinNameMatch(left: String, right: String): Boolean {
        if (containsEastAsianScript(left) || containsEastAsianScript(right)) return false
        val lTokens = normalize(left, stripBrackets = true).split(' ').filter(String::isNotBlank)
        val rTokens = normalize(right, stripBrackets = true).split(' ').filter(String::isNotBlank)
        if (lTokens.size !in 2..3 || lTokens.size != rTokens.size) return false
        if (lTokens.any { it.length < 2 } || rTokens.any { it.length < 2 }) return false
        return lTokens.toSet() == rTokens.toSet()
    }

    private fun coreSimilarity(normLeft: String, normRight: String): Double {
        if (normLeft == normRight) return 1.0
        val compactLeft = normLeft.replace(" ", "")
        val compactRight = normRight.replace(" ", "")
        if (compactLeft.isEmpty() || compactRight.isEmpty()) return 0.0
        if (compactLeft == compactRight) return 1.0

        val maxLen = max(compactLeft.length, compactRight.length).toDouble()
        val editSim = 1.0 - levenshtein(compactLeft, compactRight).toDouble() / maxLen
        val diceSim = bigramDice(compactLeft, compactRight)
        val tokenSim = tokenDice(normLeft, normRight)

        val containment = if (compactLeft.length >= 2 && compactRight.length >= 2 &&
            (compactLeft.contains(compactRight) || compactRight.contains(compactLeft))
        ) {
            val ratio = minOf(compactLeft.length, compactRight.length).toDouble() / maxLen
            // 仅当包含比例足够高（例如主专辑名 vs 带副标题专辑名）时给予适度加分
            if (ratio >= 0.45) 0.76 + 0.24 * ratio else 0.0
        } else {
            0.0
        }

        val blended = editSim * 0.55 + maxOf(diceSim, tokenSim) * 0.45
        return maxOf(containment, blended).coerceIn(0.0, 1.0)
    }

    private fun tokenDice(left: String, right: String): Double {
        val lTokens = left.split(' ').filter(String::isNotBlank).toSet()
        val rTokens = right.split(' ').filter(String::isNotBlank).toSet()
        if (lTokens.isEmpty() || rTokens.isEmpty()) return 0.0
        val inter = lTokens.intersect(rTokens).size
        return 2.0 * inter / (lTokens.size + rTokens.size)
    }

    private fun bigramDice(left: String, right: String): Double {
        if (left.length < 2 || right.length < 2) {
            return if (left == right) 1.0 else 0.0
        }
        val lGrams = HashSet<String>(left.length)
        for (i in 0 until left.length - 1) lGrams += left.substring(i, i + 2)
        val rGrams = HashSet<String>(right.length)
        for (i in 0 until right.length - 1) rGrams += right.substring(i, i + 2)
        val inter = lGrams.count { it in rGrams }
        return 2.0 * inter / (lGrams.size + rGrams.size)
    }

    private fun levenshtein(left: String, right: String): Int {
        if (left.isEmpty()) return right.length
        if (right.isEmpty()) return left.length
        var prev = IntArray(right.length + 1) { it }
        var curr = IntArray(right.length + 1)
        for (i in 1..left.length) {
            curr[0] = i
            val lc = left[i - 1]
            for (j in 1..right.length) {
                val cost = if (lc == right[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost,
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[right.length]
    }
}

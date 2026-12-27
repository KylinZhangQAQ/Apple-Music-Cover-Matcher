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
        """(?i)\s*(?:/|、|,|，|;|；|&|＆|\+|×|\||\bfeat\.?(?=\s|$)|\bft\.?(?=\s|$)|\bfeaturing\b|\bwith\b|\bvs\.?(?=\s|$))\s*""",
    )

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
     * 高频跨地区（US / TW / HK / CN）华语与国际艺人双语别名等价组。
     * Apple Music US 区常对华语艺人返回纯英文名（如 "Jay Chou"、"JJ Lin"、"Stefanie Sun"），
     * 此表仅用于艺人维度辅助等价匹配，绝不放宽不同艺人之间的安全门禁。
     */
    private val BILINGUAL_ARTIST_GROUPS: List<Set<String>> = listOf(
        setOf("周杰伦", "jay chou", "zhou jielun", "jielun zhou"),
        setOf("林俊杰", "jj lin", "lin junjie", "junjie lin"),
        setOf("陈奕迅", "eason chan", "chen yixun", "yixun chen"),
        setOf("邓紫棋", "g e m", "gem", "g.e.m.", "deng ziqi", "gloria tang"),
        setOf("孙燕姿", "stefanie sun", "yanzi sun", "sun yanzi", "yan zi sun", "sun yan zi"),
        setOf("五月天", "mayday"),
        setOf("蔡依林", "jolin tsai", "cai yilin", "yilin cai"),
        setOf("田馥甄", "hebe tien", "hebe", "tian fuzhen", "fuzhen tian"),
        setOf("蔡健雅", "tanya chua", "cai jianya", "jianya cai"),
        setOf("莫文蔚", "karen mok", "mo wenwei", "wenwei mo"),
        setOf("薛之谦", "joker xue", "xue zhiqian", "zhiqian xue"),
        setOf("李荣浩", "ronghao li", "li ronghao"),
        setOf("周兴哲", "eric chou", "zhou xingzhe", "xingzhe zhou"),
        setOf("王力宏", "leehom wang", "wang leehom", "wang lihong", "lihong wang"),
        setOf("陶喆", "david tao", "tao zhe", "zhe tao"),
        setOf("梁静茹", "fish leong", "liang jingru", "jingru liang"),
        setOf("张学友", "jacky cheung", "zhang xueyou", "xueyou zhang"),
        setOf("刘德华", "andy lau", "liu dehua", "dehua liu"),
        setOf("张国荣", "leslie cheung", "zhang guorong", "guorong zhang"),
        setOf("王菲", "faye wong", "wang fei", "fei wang"),
        setOf("张惠妹", "amei", "a mei", "a-mei", "amit", "zhang huimei", "huimei zhang"),
        setOf("林宥嘉", "yoga lin", "lin youjia", "youjia lin"),
        setOf("苏打绿", "sodagreen"),
        setOf("鱼丁糸", "oaeen"),
        setOf("告五人", "accusefive"),
        setOf("毛不易", "mao buyi", "buyi mao"),
        setOf("周深", "zhou shen", "shen zhou", "charlie zhou"),
        setOf("华晨宇", "hua chenyu", "chenyu hua"),
        setOf("张敬轩", "hins cheung", "zhang jingxuan", "jingxuan zhang"),
        setOf("杨千嬅", "miriam yeung", "yang qianhua", "qianhua yang"),
        setOf("容祖儿", "joey yung", "rong zuer", "zuer rong"),
        setOf("古巨基", "leo ku", "gu juji", "juji gu"),
        setOf("许嵩", "xu song", "song xu", "vae"),
        setOf("汪苏泷", "silence wang", "wang sulong", "sulong wang"),
        setOf("张韶涵", "angela zhang", "angela chang", "zhang shaohan", "shaohan zhang"),
        setOf("杨丞琳", "rainie yang", "yang chenglin", "chenglin yang"),
        setOf("王心凌", "cyndi wang", "wang xinling", "xinling wang"),
        setOf("徐佳莹", "lala hsu", "xu jiaying", "jiaying xu"),
        setOf("韦礼安", "weibird", "william wei", "wei lian"),
        setOf("卢广仲", "crowd lu", "lu guangzhong"),
        setOf("落日飞车", "sunset rollercoaster"),
        setOf("草东没有派对", "no party for cao dong"),
        setOf("万能青年旅店", "omnipotent youth society"),
        setOf("张杰", "jason zhang", "zhang jie", "jie zhang"),
        setOf("李宇春", "chris lee", "li yuchun", "yuchun li"),
        setOf("张靓颖", "jane zhang", "zhang liangying", "liangying zhang"),
        setOf("周笔畅", "bibi zhou", "zhou bichang", "bichang zhou"),
        setOf("刘若英", "rene liu", "liu ruoying", "ruoying liu"),
        setOf("郑秀文", "sammi cheng", "zheng xiuwen", "xiuwen zheng"),
        setOf("谢霆锋", "nicholas tse", "xie tingfeng", "tingfeng xie"),
        setOf("梅艳芳", "anita mui", "mei yanfang"),
        setOf("黄家驹", "wong ka kui", "huang jiaju"),
        setOf("罗大佑", "lo ta yu", "luo dayou", "dayou luo"),
        setOf("李宗盛", "jonathan lee", "li zongsheng", "zongsheng li"),
        setOf("伍佰", "wu bai", "bai wu"),
        setOf("齐秦", "chyi chin", "qi qin", "qin qi"),
        setOf("动力火车", "power station"),
        setOf("飞儿乐团", "f i r", "fir"),
        setOf("潘玮柏", "will pan", "wilber pan", "pan weibo", "weibo pan"),
        setOf("吴克群", "kenji wu", "wu kequn", "kequn wu"),
        setOf("胡彦斌", "tiger hu", "hu yanbin", "yanbin hu"),
        setOf("魏如萱", "waa wei", "wei ruxuan", "ruxuan wei"),
        setOf("艾怡良", "eve ai", "ai yiliang"),
        setOf("郁可唯", "yisa yu", "yu kewei", "kewei yu"),
        setOf("袁娅维", "tia ray", "yuan yawei", "yawei yuan"),
        setOf("谭维维", "sitar tan", "tan weiwei", "weiwei tan"),
        setOf("陈粒", "chen li", "li chen"),
        setOf("赵雷", "zhao lei", "lei zhao"),
        setOf("朴树", "pu shu", "shu pu"),
        setOf("许巍", "xu wei", "wei xu"),
        setOf("汪峰", "wang feng", "feng wang"),
        setOf("那英", "na ying", "ying na"),
        setOf("韩红", "han hong", "hong han"),
        setOf("陈绮贞", "cheer chen", "chen qizhen", "qizhen chen"),
        setOf("张悬", "deserts chang", "anpu", "安溥"),
        setOf("方大同", "khalil fong", "fang datong", "datong fang"),
        setOf("萧敬腾", "jam hsiao", "xiao jingteng", "jingteng xiao"),
        setOf("萧亚轩", "elva hsiao", "xiao yaxuan", "yaxuan xiao"),
        setOf("光良", "michael wong", "guang liang"),
        setOf("品冠", "victor wong", "pin guan"),
        setOf("范玮琪", "christine fan", "fanfan", "fan weiqi"),
        setOf("郭静", "claire kuo", "guo jing"),
        setOf("张信哲", "jeff chang", "zhang xinzhe", "xinzhe zhang"),
        setOf("周华健", "emil chau", "wakin chau", "zhou huajian", "huajian zhou"),
        setOf("任贤齐", "richie jen", "ren xianqi", "xianqi ren"),
        setOf("周传雄", "steve chou", "zhou chuanxiong", "chuanxiong zhou"),
        setOf("张宇", "phil chang", "zhang yu", "yu zhang"),
        setOf("陈小春", "jordan chan", "chen xiaochun"),
        setOf("郑中基", "ronald cheng", "zheng zhongji"),
        setOf("卫兰", "janice vidal", "wei lan"),
        setOf("侧田", "justin lo", "ce tian"),
        setOf("李克勤", "hacken lee", "li keqin", "keqin li"),
        setOf("谭咏麟", "alan tam", "tan yonglin", "yonglin tan"),
        setOf("林忆莲", "sandy lam", "lin yilian", "yilian lin"),
        setOf("叶倩文", "sally yeh", "ye qianwen"),
        setOf("陈慧娴", "priscilla chan", "chen huixian"),
        setOf("陈慧琳", "kelly chen", "chen huilin", "huilin chen"),
        setOf("梁咏琪", "gigi leung", "liang yongqi", "yongqi liang"),
        setOf("于文文", "kelly yu", "yu wenwen", "wenwen yu"),
        setOf("李健", "li jian", "jian li"),
        setOf("胡夏", "hu xia", "xia hu"),
        setOf("郭顶", "guo ding", "ding guo"),
        setOf("颜人中", "ele yan", "yan renzhong"),
    )

    private val ARTIST_ALIAS_INDEX: Map<String, Set<String>> by lazy {
        val index = HashMap<String, MutableSet<String>>(256)
        for (group in BILINGUAL_ARTIST_GROUPS) {
            val normalizedGroup = group.map { compact(it, stripBrackets = false) }.filter(String::isNotBlank).toSet()
            for (member in normalizedGroup) {
                index.computeIfAbsent(member) { LinkedHashSet() }.addAll(normalizedGroup)
            }
        }
        index
    }

    /**
     * 使用 OpenCC 官方标准词表（港台异体 -> 标准繁体 -> 简体）将文本转换为简体中文。
     */
    fun toSimplified(input: String): String = OpenCcConverter.toSimplified(input)

    /**
     * 基础归一化：NFKC（全半角统一）、OpenCC 繁简/港台异体折算、小写化、可选去括号与标点。
     */
    fun normalize(raw: String, stripBrackets: Boolean = true): String {
        if (raw.isBlank()) return ""
        var text = toSimplified(Normalizer.normalize(raw, Normalizer.Form.NFKC))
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
                ARTIST_ALIAS_INDEX[comp]?.let { equivalents ->
                    result.addAll(equivalents)
                }
            }
        }
        return result
    }

    /**
     * 判断两个艺人名是否命中已知跨地区双语别名等价组（如 周杰伦 <-> Jay Chou）。
     */
    fun areBilingualArtistAliases(left: String, right: String): Boolean {
        val leftCompacts = extractAliases(left).map { it.replace(" ", "") }.filter(String::isNotBlank)
        val rightCompacts = extractAliases(right).map { it.replace(" ", "") }.filter(String::isNotBlank)
        if (leftCompacts.isEmpty() || rightCompacts.isEmpty()) return false
        for (l in leftCompacts) {
            val group = ARTIST_ALIAS_INDEX[l] ?: continue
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

    fun containsLatin(raw: String): Boolean =
        raw.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN }

    /**
     * 判断两个艺人名是否分属完全不同的书写体系（一侧纯中文/汉字、另一侧纯拉丁字母）。
     */
    fun isCrossScriptCjkAndLatin(left: String, right: String): Boolean {
        val leftCjk = containsCjk(left)
        val leftLatin = containsLatin(left)
        val rightCjk = containsCjk(right)
        val rightLatin = containsLatin(right)
        return (leftCjk && !leftLatin && rightLatin && !rightCjk) ||
            (leftLatin && !leftCjk && rightCjk && !rightLatin)
    }

    /**
     * 判断两个艺人名是否命中了“已知但互不相同的两个双语艺人组”（如 周杰伦 vs JJ Lin）。
     * 用于在跨语种场景中依然严格阻断真正的不同歌手冲突。
     */
    fun areKnownDifferentBilingualArtists(left: String, right: String): Boolean {
        if (areBilingualArtistAliases(left, right)) return false
        val leftGroups = extractAliases(left)
            .map { it.replace(" ", "") }
            .mapNotNull { ARTIST_ALIAS_INDEX[it] }
        val rightGroups = extractAliases(right)
            .map { it.replace(" ", "") }
            .mapNotNull { ARTIST_ALIAS_INDEX[it] }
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
     * 艺人专用相似度：支持 OpenCC 繁简归一化 + 跨地区中英文/罗马化双语艺名等价 + 拉丁语序反转匹配（如 Yanzi Sun <-> Sun Yanzi）。
     */
    fun artistNameSimilarity(left: String?, right: String?): Double {
        if (left.isNullOrBlank() && right.isNullOrBlank()) return 1.0
        if (left.isNullOrBlank() || right.isNullOrBlank()) return 0.0
        if (areBilingualArtistAliases(left, right)) return 0.98
        if (isReversedLatinNameMatch(left, right)) return 0.96
        return similarity(left, right)
    }

    /**
     * 识别拉丁化人名姓氏/名字顺序反转（如 "Yanzi Sun" <-> "Sun Yanzi"、"Ronghao Li" <-> "Li Ronghao"）。
     * 仅在两侧均为纯拉丁字母且包含 2–3 个长度 >= 2 的词元、且词元集合完全一致时生效，避免误合并不同歌手。
     */
    private fun isReversedLatinNameMatch(left: String, right: String): Boolean {
        if (containsCjk(left) || containsCjk(right)) return false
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

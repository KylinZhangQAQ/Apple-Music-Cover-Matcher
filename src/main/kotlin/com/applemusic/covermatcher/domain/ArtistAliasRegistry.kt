package com.applemusic.covermatcher.domain

/**
 * 跨地区、跨语种艺人已验证别名注册表（数据与归一化算法分离，便于长期维护与扩展）。
 *
 * 设计原则：
 * 1. 仅收录 Apple Music 多地区（CN / HK / TW / JP / US / GB）高频出现的已验证等价艺名；
 * 2. 涵盖华语（中文/英文/罗马化）、日语（汉字/假名/罗马化）与韩语（韩文/英文）代表艺人；
 * 3. 仅用于确认同一艺人的等价关系或阻断“已知不同艺人”冲突，绝不放宽陌生艺人之间的安全门禁。
 */
object ArtistAliasRegistry {

    val VERIFIED_ALIAS_GROUPS: List<Set<String>> = listOf(
        // 华语艺人（中文 / 英文艺名 / 罗马化正反序）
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

        // 日本艺人（汉字 / 假名 / 罗马化）
        setOf("宇多田ヒカル", "宇多田光", "hikaru utada", "utada hikaru"),
        setOf("米津玄師", "米津玄师", "kenshi yonezu", "yonezu kenshi"),
        setOf("あいみょん", "aimyon"),
        setOf("ヨルシカ", "yorushika"),
        setOf("ずっと真夜中でいいのに。", "zutomayo", "zutto mayonaka de ii noni"),
        setOf("藤井 風", "藤井风", "fujii kaze", "kaze fujii"),
        setOf("椎名林檎", "sheena ringo", "ringo sheena", "shiina ringo"),
        setOf("久石譲", "久石让", "joe hisaishi", "hisaishi joe"),
        setOf("坂本龍一", "坂本龙一", "ryuichi sakamoto", "sakamoto ryuichi"),
        setOf("中島みゆき", "中岛美雪", "miyuki nakajima", "nakajima miyuki"),
        setOf("中島美嘉", "中岛美嘉", "mika nakashima", "nakashima mika"),
        setOf("Official髭男dism", "official hige dandism"),
        setOf("サカナクション", "sakanaction"),
        setOf("星野源", "gen hoshino", "hoshino gen"),
        setOf("スピッツ", "spitz"),
        setOf("嵐", "arashi"),
        setOf("優里", "优里", "yuuri"),
        setOf("菅田将暉", "菅田将晖", "masaki suda", "suda masaki"),

        // 韩国艺人（韩文 / 英文艺名）
        setOf("아이유", "iu", "lee ji eun"),
        setOf("방탄소년단", "bts", "bangtan sonyeondan"),
        setOf("블랙핑크", "blackpink"),
        setOf("뉴진스", "newjeans"),
        setOf("태연", "taeyeon"),
        setOf("트와이스", "twice"),
        setOf("세븐틴", "seventeen"),
        setOf("엑소", "exo"),
        setOf("빅뱅", "bigbang"),
        setOf("소녀시대", "girls generation", "snsd"),
        setOf("에스파", "aespa"),
        setOf("르세라핌", "le sserafim"),
        setOf("아이브", "ive"),
        setOf("임영웅", "lim young woong"),
        setOf("악뮤", "akmu", "akdong musician"),
    )

    private val aliasIndex: Map<String, Set<String>> by lazy {
        val index = HashMap<String, MutableSet<String>>(512)
        for (group in VERIFIED_ALIAS_GROUPS) {
            val normalizedGroup = group
                .map { TextNormalizer.compact(it, stripBrackets = false) }
                .filter(String::isNotBlank)
                .toSet()
            for (member in normalizedGroup) {
                index.computeIfAbsent(member) { LinkedHashSet() }.addAll(normalizedGroup)
            }
        }
        index
    }

    fun lookupGroup(compactNormalizedArtist: String): Set<String>? =
        aliasIndex[compactNormalizedArtist]
}

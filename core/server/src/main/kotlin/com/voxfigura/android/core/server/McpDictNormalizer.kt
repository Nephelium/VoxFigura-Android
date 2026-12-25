package com.voxfigura.android.core.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.text.Normalizer

internal const val MCPDICT_CLEANER_VERSION = 4
internal const val APK_DB_MEMBER = "assets/databases/mcpdict.db"
internal const val MAX_APK_DB_UNCOMPRESSED_BYTES = 1_500_000_000L

internal val SQLITE_MAGIC: ByteArray = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
internal val ZIP_MAGIC_LOCAL: ByteArray = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 0x03, 0x04)
internal val ZIP_MAGIC_EMPTY: ByteArray = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 0x05, 0x06)
internal val ALLOWED_MCPDICT_EXTENSIONS: Set<String> = setOf(".apk", ".db", ".sqlite", ".sqlite3")

internal data class McpPackedSlot(
    val slot: Int,
    val name: String,
    val shortName: String,
    val duplicateBuiltinId: String,
    val duplicateKind: String,
)

internal data class McpDuplicateRule(
    val pattern: Regex,
    val builtinId: String,
    val kind: String,
)

internal data class McpDictReading(
    val ipa: String,
    val displayIpa: String = "",
    val raw: String,
    val toneClass: String,
    val toneName: String,
    val variantTag: String,
    val note: String,
    val tags: List<String> = emptyList(),
    val gloss: String = "",
)

internal data class McpDictDialectRecord(
    val langKey: String,
    val sourceColumn: String,
    val packedKind: String,
    val packedSlot: Int,
    val historicalKind: String,
    val name: String,
    val shortName: String,
    val location: String,
    val province: String,
    val atlasPartition: String,
    val partition: String,
    val wordCount: Int,
    val tonesMap: Map<String, Pair<String, String>>,
    val toneSummary: String,
    val sourceBook: String,
    val reference: String,
    val inWideTable: Boolean,
    val isNonIpaMeta: Boolean,
    val isHistorical: Boolean,
    val isMicro: Boolean,
    val duplicateBuiltinId: String,
    val duplicateKind: String,
    val mapLevel: Int = 0,
    val adminLevel: String = "",
    val isIsland: Boolean = false,
    val origIdx: Int = 0,
    val nameFold: String = "",
    val shortFold: String = "",
    val hayFold: String = "",
    val isTonelessMeta: Boolean = false,
)

internal data class McpDictProbeResult(
    val synthTier: String,
    val probeReason: String,
    val isToneless: Boolean = false,
)

internal object McpDictNormalizer {
    private val tonesJson = Json { ignoreUnknownKeys = true; isLenient = true }

    val NON_IPA_INFO_RE = Regex(
        "漢字|字典|字書|康熙|說文|漢大|匯纂|集韻|反切|音韻地位|地位|" +
            "倉頡|五筆|鄭碼|四角|筆畫|總筆畫|異體|檢字|兩分|山人|部件|" +
            "拼音|羅馬字|注音|粵拼|台羅|教羅|白話字|平話字|假名|諺文|國語字|喃字|八思巴",
    )

    val NON_SINITIC_OR_ORTHO_PART_RE = Regex(
        "域外|現代標準漢語|现代标准汉语|普通話|普通话|國語|国语|日語|日语|" +
            "朝鮮|朝鲜|韓國|韩国|越南|吳音|漢音|唐音|慣用音|中世韓",
    )

    val IPA_EXEMPT_NAME_RE = Regex("\\bIPA\\b|國際音標|国际音标", RegexOption.IGNORE_CASE)

    val HTML_TAG_RE = Regex("<[^>]+>")

    private val SUPER_GLIDE_MAP: Map<Char, Char> = mapOf(
        '\u1d58' to 'ʷ',
        '\u2071' to 'ʲ',
        '\u02b8' to 'ᶣ',
    )

    private val SUPER_GLIDE_POST_VOWEL_MAP: Map<Char, String> = mapOf(
        '\u1d58' to "u\u032f",
        '\u2071' to "i\u032f",
        '\u02b8' to "y\u032f",
    )

    private val SOLE_SUPER_VOWEL_MAP: List<Pair<String, String>> = listOf(
        "\u1d43" to "a",
        "\u1d49" to "e",
        "\u1d52" to "o",
        "\u1d4b" to "\u025b",
        "\u1d53" to "\u0254",
    )

    private val MC_YINYANG_NAME_TONES: List<Pair<String, String>> = listOf(
        "陰平" to "44", "阴平" to "44",
        "陽平" to "22", "阳平" to "22",
        "陰上" to "35", "阴上" to "35",
        "陽上" to "13", "阳上" to "13",
        "陰去" to "51", "阴去" to "51",
        "陽去" to "31", "阳去" to "31",
        "陰入" to "4", "阴入" to "4",
        "陽入" to "2", "阳入" to "2",
    )

    private val MC_FOUR_NAME_TONES: List<Pair<String, String>> = listOf(
        "平" to "33", "上" to "35", "去" to "51", "入" to "3",
    )

    private fun normalizeHomoglyphs(text: String): String = text
        .replace('g', 'ɡ')
        .replace('\u01dd', '\u0259')
        .replace('\u0242', '\u0294')
        .replace('\u015f', '\u0282')
        .replace('\u0142', '\u026c')
        .replace("\u01f3", "dz")

    private fun applySuperGlides(body: String): String {
        var out = POST_VOWEL_SUPER_GLIDE_RE.replace(body) { match ->
            val supChar = match.groupValues[2][0]
            match.groupValues[1] + (SUPER_GLIDE_POST_VOWEL_MAP[supChar] ?: match.groupValues[2])
        }
        for ((sup, glide) in SUPER_GLIDE_MAP) {
            if (sup in out) out = out.replace(sup, glide)
        }
        return out
    }

    private fun applyVowelNasalSuper(body: String): String {
        if ('\u207f' !in body) return body
        val nfd = Normalizer.normalize(body, Normalizer.Form.NFD)
        val replaced = VOWEL_SUPER_NASAL_RE.replace(nfd) { match ->
            val seg = match.groupValues[1]
            if ('\u0303' in seg) seg else seg + "\u0303"
        }
        return if (replaced == nfd) body else Normalizer.normalize(replaced, Normalizer.Form.NFC)
    }

    private fun stripOrPromoteUnregisteredSupers(body: String): String {
        if (!UNREGISTERED_SUPER_RE.containsMatchIn(body)) return body
        var out = body
        if (!HAS_ORDINARY_VOWEL_RE.containsMatchIn(out)) {
            for ((supV, fullV) in SOLE_SUPER_VOWEL_MAP) {
                if (supV in out) {
                    out = out.replaceFirst(supV, fullV)
                    break
                }
            }
        }
        return UNREGISTERED_SUPER_RE.replace(out, "")
    }

    fun fillHistoricalEmptyTones(
        tonesMap: Map<String, Pair<String, String>>,
        profile: String,
    ): Map<String, Pair<String, String>> {
        if (profile == "zyyy") {
            if (tonesMap.isEmpty()) return ZYYY_DEFAULT_TONES.toMap()
            val filled = LinkedHashMap<String, Pair<String, String>>()
            for ((k, pair) in tonesMap) {
                val (valStr, rawName) = pair
                if (valStr.isNotEmpty()) {
                    filled[k] = pair
                    continue
                }
                var name = rawName
                var resolved = when {
                    "陰平" in name || "阴平" in name -> "33"
                    "陽" in name || "阳" in name -> "35"
                    "上" in name -> "214"
                    "去" in name -> "51"
                    "入" in name -> "33"
                    else -> ""
                }
                if (resolved.isEmpty() && k in ZYYY_DEFAULT_TONES) {
                    val fb = ZYYY_DEFAULT_TONES.getValue(k)
                    resolved = fb.first
                    if (name.isEmpty()) name = fb.second
                }
                filled[k] = resolved to name
            }
            return filled
        }
        if (tonesMap.isEmpty()) return ZT_DEFAULT_TONES.toMap()
        val hasYinyang = tonesMap.values.any { (_, n) ->
            n.isNotEmpty() && ("陰" in n || "陽" in n || "阴" in n || "阳" in n)
        }
        val filled = LinkedHashMap<String, Pair<String, String>>()
        for ((k, pair) in tonesMap) {
            val (valStr, rawName) = pair
            if (valStr.isNotEmpty()) {
                filled[k] = pair
                continue
            }
            var name = rawName
            var resolved = ""
            if (name.isNotEmpty()) {
                if (hasYinyang) {
                    resolved = MC_YINYANG_NAME_TONES.firstOrNull { (tok, _) -> tok in name }?.second.orEmpty()
                }
                if (resolved.isEmpty()) {
                    resolved = MC_FOUR_NAME_TONES.firstOrNull { (tok, _) -> tok in name }?.second.orEmpty()
                }
            }
            if (resolved.isEmpty() && k in ZT_DEFAULT_TONES) {
                val fb = ZT_DEFAULT_TONES.getValue(k)
                resolved = fb.first
                if (name.isEmpty()) name = fb.second
            }
            filled[k] = resolved to name
        }
        return filled
    }

    val HISTORICAL_INFO_RE = Regex(
        "歷史音|历史音|上古|中古|近代|切韻|切韵|廣韻|广韵|韻圖|韵图|韻書|韵书|" +
            "中原音韻|中原音韵|中唐|盛唐|北宋|蒙古字韻|蒙古字韵|洪武正韻|老國音|老国音|" +
            "西儒耳目資|西儒耳目资|1792宜興|1792宜兴|鄭張上古|郑张上古|白[－\\-—]?沙上古",
    )

    val GY_PACKED_SLOTS: List<McpPackedSlot> = listOf(
        McpPackedSlot(4, "廣韻 · 高本漢擬音", "高本漢", "builtin:ltc-karlgren", "exact"),
        McpPackedSlot(5, "廣韻 · 王力（1957）擬音", "王力1957", "builtin:ltc-wangli", "exact"),
        McpPackedSlot(6, "廣韻 · 王力（1985）擬音", "王力1985", "", ""),
        McpPackedSlot(7, "廣韻 · 李榮擬音", "李榮", "", ""),
        McpPackedSlot(8, "廣韻 · 邵榮芬擬音", "邵榮芬", "", ""),
        McpPackedSlot(9, "廣韻 · 蒲立本擬音", "蒲立本", "", ""),
        McpPackedSlot(10, "廣韻 · 鄭張尚芳擬音", "鄭張中古", "builtin:ltc-zhengzhang", "exact"),
        McpPackedSlot(11, "廣韻 · 潘悟雲（2000）擬音", "潘悟雲2000", "", ""),
        McpPackedSlot(12, "廣韻 · 潘悟雲（2013）擬音", "潘悟雲2013", "", ""),
        McpPackedSlot(13, "廣韻 · 潘悟雲（2023）擬音", "潘悟雲2023", "builtin:ltc-panwuyun", "exact"),
        McpPackedSlot(14, "廣韻字表 · unt（2026 切韻擬音 RTR）", "unt切韻RTR", "builtin:ltc-unt", "exact"),
        McpPackedSlot(15, "廣韻字表 · unt（2026 切韻擬音 ATR）", "unt切韻ATR", "", ""),
        McpPackedSlot(16, "廣韻字表 · unt（2023 切韻通俗擬音）", "unt通俗", "", ""),
        McpPackedSlot(17, "廣韻 · msoeg 擬音", "msoeg", "builtin:ltc-msoeg", "exact"),
    )

    val ZT_PACKED_SLOTS: List<McpPackedSlot> = listOf(
        McpPackedSlot(0, "中唐（韻圖）· unt 擬音", "中唐unt", "builtin:ltc-mid-tang", "exact"),
        McpPackedSlot(1, "中唐（韻圖）· 辛克擬音", "中唐辛克", "", ""),
    )

    val ZYYY_PACKED_SLOTS: List<McpPackedSlot> = listOf(
        McpPackedSlot(0, "中原音韻 · 楊耐思擬音", "中原楊耐思", "", ""),
        McpPackedSlot(1, "中原音韻 · 寧繼福擬音", "中原寧繼福", "", ""),
        McpPackedSlot(2, "中原音韻 · 薛鳳生（音位）", "中原薛鳳生", "", ""),
        McpPackedSlot(3, "中原音韻 · unt（音位）", "中原unt音位", "", ""),
        McpPackedSlot(4, "中原音韻 · unt 擬音", "中原unt", "builtin:ltc-zhongyuan", "exact"),
    )

    private val GY_FOUR_TONE_CHAO = mapOf("平" to "˧", "上" to "˧˥", "去" to "˥˩", "入" to "˧")

    val ZYYY_DEFAULT_TONES: Map<String, Pair<String, String>> = mapOf(
        "1" to ("33" to "阴平"),
        "2" to ("35" to "阳平"),
        "3" to ("214" to "上声"),
        "4" to ("51" to "去声"),
    )

    val ZT_DEFAULT_TONES: Map<String, Pair<String, String>> = mapOf(
        "1" to ("33" to "平声"),
        "2" to ("35" to "上声"),
        "3" to ("51" to "去声"),
        "4" to ("33" to "入声"),
    )

    val BUILTIN_HISTORICAL_DUPLICATE_RULES: List<McpDuplicateRule> = listOf(
        McpDuplicateRule(Regex("鄭張上古|郑张上古|^SG$"), "builtin:ltc-zhengzhang-oc", "upgrade"),
        McpDuplicateRule(Regex("白[－\\-—]?沙上古|白一平"), "builtin:ltc-sagart2019-oc", "upgrade"),
        McpDuplicateRule(Regex("老國音|老国音"), "builtin:ltc-onp", "exact"),
        McpDuplicateRule(Regex("盛唐|平水韻"), "builtin:ltc-high-tang", "exact"),
        McpDuplicateRule(Regex("北宋|聲音唱和"), "builtin:ltc-n-song", "exact"),
        McpDuplicateRule(Regex("蒙古字韻"), "builtin:ltc-mongol", "exact"),
        McpDuplicateRule(Regex("pboc|nulll", RegexOption.IGNORE_CASE), "builtin:ltc-pboc", "exact"),
        McpDuplicateRule(Regex("許思萊.*上古|\\bocm\\b", RegexOption.IGNORE_CASE), "builtin:ltc-schuessler-oc", "exact"),
        McpDuplicateRule(Regex("(?:許思萊.*(?:東漢|後漢)|\\blhan\\b)", RegexOption.IGNORE_CASE), "builtin:ltc-schuessler-lhan", "exact"),
        McpDuplicateRule(Regex("王力上古"), "builtin:ltc-wangli-oc", "exact"),
        McpDuplicateRule(Regex("李方桂"), "builtin:ltc-lifangkuei-oc", "exact"),
        McpDuplicateRule(Regex("古韻實用|polyhedron", RegexOption.IGNORE_CASE), "builtin:ltc-polyhedron", "exact"),
    )

    val BUILTIN_DIALECT_DUPLICATE_RULES: List<McpDuplicateRule> = listOf(
        McpDuplicateRule(Regex("^(?:臺北|台北)(?:話|话)?$"), "builtin:dia-nan-tw", "complementary"),
        McpDuplicateRule(Regex("^(?:梅縣|梅县)(?:話|话)?$"), "builtin:dia-hak-mh", "complementary"),
        McpDuplicateRule(Regex("^(?:成都)(?:話|话)?$"), "builtin:dia-cmn-cd", "complementary"),
        McpDuplicateRule(Regex("^(?:上海)(?:閒話|闲话|話|话)?$"), "builtin:dia-wuu-sh", "complementary"),
    )

    val STANDALONE_HISTORICAL_KEYS: Set<String> = setOf(
        "廣韻", "GY", "中唐", "ZT", "中原音韻", "ZYYY", "鄭張上古", "SG",
        "白－沙上古", "白沙上古", "BA", "老國音", "西儒耳目資", "1792宜興",
    )

    private val VARIANT_TAG_LABELS: Map<String, String> = mapOf(
        "=" to "文读",
        "\\" to "口语",
        "-" to "白读",
        "/" to "书面",
        "+" to "又读",
        "*" to "俗读",
        "@" to "训读",
        "?" to "存疑",
    )

    private val VARIANT_CODE_TO_TAG: Map<String, String> = mapOf(
        "=" to "wen",
        "-" to "bai",
        "\\" to "colloquial",
        "/" to "written",
        "+" to "alt",
        "*" to "vulgar",
        "@" to "xundu",
        "?" to "uncertain",
    )

    private val VARIANT_PRIORITY: Map<String, Int> = mapOf(
        "" to 0,
        "-" to 1,
        "\\" to 1,
        "=" to 1,
        "/" to 2,
        "+" to 3,
        "*" to 4,
        "@" to 5,
        "?" to 6,
    )

    private val TECH_NOTE_PREFIX_RE = Regex("^(?:原式|原调值|原調值|多调值|多調值|连读|連讀|未定义调类|未定義調類|变调|變調|又音)[:：]")
    private val PURE_TONE_NOTE_RE = Regex("^(?:[阴陰阳陽]?[平上去入][声聲]?|轻声|輕聲|调值|調值)$")
    private val NOTE_SPLIT_RE = Regex("[,，、;；·\\s/]+")
    private val SINGLE_CHAR_NOTE_TAG: Map<String, String> = mapOf(
        "文" to "wen",
        "白" to "bai",
        "老" to "old",
        "旧" to "old",
        "舊" to "old",
        "新" to "new",
        "又" to "alt",
        "俗" to "vulgar",
        "训" to "xundu",
        "訓" to "xundu",
        "口" to "colloquial",
        "书" to "written",
        "書" to "written",
    )
    private val TWO_CHAR_COMBO_TAGS: Map<String, List<String>> = mapOf(
        "老文" to listOf("old", "wen"),
        "老白" to listOf("old", "bai"),
        "新文" to listOf("new", "wen"),
        "新白" to listOf("new", "bai"),
        "旧文" to listOf("old", "wen"),
        "舊文" to listOf("old", "wen"),
        "旧白" to listOf("old", "bai"),
        "舊白" to listOf("old", "bai"),
        "文老" to listOf("wen", "old"),
        "白老" to listOf("bai", "old"),
        "文新" to listOf("wen", "new"),
        "白新" to listOf("bai", "new"),
        "文旧" to listOf("wen", "old"),
        "文舊" to listOf("wen", "old"),
        "白旧" to listOf("bai", "old"),
        "白舊" to listOf("bai", "old"),
        "又文" to listOf("alt", "wen"),
        "又白" to listOf("alt", "bai"),
        "文又" to listOf("wen", "alt"),
        "白又" to listOf("bai", "alt"),
        "老又" to listOf("old", "alt"),
        "新又" to listOf("new", "alt"),
        "俗白" to listOf("vulgar", "bai"),
        "白俗" to listOf("bai", "vulgar"),
        "老俗" to listOf("old", "vulgar"),
        "次文" to listOf("wen"),
        "次白" to listOf("bai"),
        "古文" to listOf("old", "wen"),
        "今文" to listOf("new", "wen"),
        "古白" to listOf("old", "bai"),
        "今白" to listOf("new", "bai"),
    )
    private val MULTI_CHAR_NOTE_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("文[读讀音]|[读讀][书書]音|文言音?") to "wen",
        Regex("白[读讀音]|[话話]音|白[话話]音?") to "bai",
        Regex("老派|老[读讀音]|旧派|舊派|旧[读讀音]|舊[读讀音]|古[读讀音]|[传傳][统統][读讀音]") to "old",
        Regex("新派|新[读讀音]|青派|青年[读讀音]?|少派") to "new",
        Regex("又[读讀音]|亦[读讀音]|或[读讀音]") to "alt",
        Regex("俗[读讀音]") to "vulgar",
        Regex("[训訓][读讀音]") to "xundu",
        Regex("口[语語]音?") to "colloquial",
        Regex("[书書]面[语語音]?") to "written",
        Regex("存疑|待考") to "uncertain",
    )
    private val PURE_MULTI_LAYER_SEG_RE = Regex(
        "^(?:老派|新派|旧派|舊派|青派|青年|少派|[传傳][统統]|文[读讀音]?|白[读讀音]?|[读讀][书書]音|[话話]音|" +
            "老[读讀音]?|新[读讀音]?|旧[读讀音]?|舊[读讀音]?|古[读讀音]|又[读讀音]?|亦[读讀音]|或[读讀音]|" +
            "俗[读讀音]?|[训訓][读讀音]?|口[语語]音?|[书書]面[语語音]?|存疑|待考|次文|次白)+$",
    )

    /** 1:1 mirror of `extract_reading_tags_from_note` in upstream `engine/mcpdict_bridge.py`. */
    fun extractReadingTagsFromNote(rawNote: String?): Pair<List<String>, String> {
        val text = rawNote?.trim().orEmpty()
        if (text.isEmpty()) return emptyList<String>() to ""
        val tags = ArrayList<String>()
        val kept = ArrayList<String>()
        fun addTag(tag: String) {
            if (tag.isNotEmpty() && tag !in tags) tags.add(tag)
        }
        for (segRaw in NOTE_SPLIT_RE.split(text)) {
            val seg = segRaw.trim()
            if (seg.isEmpty()) continue
            if (TECH_NOTE_PREFIX_RE.containsMatchIn(seg) || PURE_TONE_NOTE_RE.matches(seg)) continue
            val single = SINGLE_CHAR_NOTE_TAG[seg]
            if (single != null) {
                addTag(single)
                continue
            }
            val combo = TWO_CHAR_COMBO_TAGS[seg]
            if (combo != null) {
                for (t in combo) addTag(t)
                continue
            }
            var matched = false
            for ((pat, tag) in MULTI_CHAR_NOTE_PATTERNS) {
                if (pat.containsMatchIn(seg)) {
                    addTag(tag)
                    matched = true
                }
            }
            if (matched && PURE_MULTI_LAYER_SEG_RE.matches(seg)) continue
            kept.add(seg)
        }
        val gloss = kept.joinToString(" · ").take(40).trim()
        return tags to gloss
    }

    private val CHAO_MAP: Map<Char, Char> = mapOf(
        '1' to '˩',
        '2' to '˨',
        '3' to '˧',
        '4' to '˦',
        '5' to '˥',
    )

    private val SUPER_CHAO_MAP: Map<Char, Char> = mapOf(
        '¹' to '˩',
        '²' to '˨',
        '³' to '˧',
        '⁴' to '˦',
        '⁵' to '˥',
    )

    private val CHAO_CHARS: Set<Char> = setOf('˩', '˨', '˧', '˦', '˥', '⁰')

    private val PINYIN_DIGRAM_RE = Regex(
        "(?:^|[^a-z])(?:zh|ch|sh|[bpmfdtnlgkhjqxrzcsyw]?(?:iang|uang|iong|ang|eng|ing|ong|iao|uai|uei|ian|uan|uen))(?:$|[^a-z])",
        RegexOption.IGNORE_CASE,
    )
    private val ROMANIZATION_DIGRAM_RE = Regex(
        "(?:^|[^a-z])(?:zh|ch|sh|tsh|gw|kw|jyu?|ph|th|kh|[bpmfdtnlgkhjqxrzcsyw]?(?:iang|uang|iong|ang|eng|ing|ong|iao|uai|uei|ian|uan|uen))" +
            "|(?:ng|aa|oe|eo|oo)(?=[0-9a-z=\\\\/*+@?-]|$)",
        RegexOption.IGNORE_CASE,
    )
    private val ASCII_ONLY_READING_RE = Regex("^[a-z0-9\\s,'\\-./=\\\\+*?@]+$", RegexOption.IGNORE_CASE)
    private val IPA_EXCLUSIVE_RE = Regex("[ŋɕʂʐʑɲɳȵɴɬɮɸβθðɣχʁħʕɦʔɿʅʮʯᴀᴇɔɛɤœøæɑɒʌəɜɞɨʉɯʊɪʏɓɗɠʄʛʰʱʷʲˠˤ˞̩̍̚]")
    private val HAN_RE = Regex("[\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF\\x{20000}-\\x{3347F}]")
    private val NON_IPA_SCRIPT_RE = Regex("[\\u3040-\\u30FF\\u3100-\\u312F\\uAC00-\\uD7AF\\u1100-\\u11FF\\u0110\\u0111\\u01A0\\u01A1\\u01AF\\u01B0\\u1EA0-\\u1EBB\\u1EBE-\\u1EF7]")
    private val UNREGISTERED_SUPER_RE = Regex("[ᶻᵛᶾᶡᶽˢᶿˣᶠᶴᶹᵑᵐᵇᵊⱼᶶᵃᵉᵒᵋᵓ]")
    private const val VOWEL_CHAR_CLASS = "aeiouɑɔəɛɪʊɯʌæøœyɿʅʮʯɨʉɜɞɐɒɘɵɶɤᴀᴇɚɝ"
    private val HAS_ORDINARY_VOWEL_RE = Regex("[$VOWEL_CHAR_CLASS]")
    private val POST_VOWEL_SUPER_GLIDE_RE = Regex("([$VOWEL_CHAR_CLASS][\\u0300-\\u036fːˑ]*)([\\u1d58\\u2071\\u02b8])")
    private val VOWEL_SUPER_NASAL_RE = Regex("([$VOWEL_CHAR_CLASS][\\u0300-\\u036fːˑ]*)\\u207f")
    private val UNMAPPED_TONE_CLASS_RE = Regex("[1-9][a-z]?")
    private val BAISHA_UNCERTAIN_PAREN_RE = Regex("\\([^)]*\\)")
    private val MURMUR_STOP_RE = Regex("([pbtdʈɖcɟkɡqɢʦʣʧʤʨʥ]|d͡?[zʑʐʒ]|t͡?[sɕʂʃ])ɦ")
    private val STOP_FINAL_RE = Regex("([ptkq])(?=$|[˩˨˧˦˥⁰]+$)")
    private val OUTER_PAREN_RE = Regex("(\\{[^}]*\\}|\\([^)]*\\)|（[^）]*）|\\[[^\\]]*\\]|〚[^〛]*〛)")
    private val PURE_CHAO_PAREN_RE = Regex("^[(\\（]([1-5˩˨˧˦˥⁰\\-~/]+)[)\\）]$")
    private val TONE_CHARS_TAIL_RE = Regex("([˩˨˧˦˥⁰]+)$")
    private val TRAILING_VARIANT_RE = Regex("([=\\\\/+*?@-]+)$")
    private val TRAILING_TONE_RUN_RE = Regex("(\\d+[a-z]?)$", RegexOption.IGNORE_CASE)
    private val SUPERSCRIPT_DIGITS_RE = Regex("[¹²³⁴⁵]+")
    private val ASCII_DIGIT_OR_CTRL_RE = Regex("[0-9\\u0000-\\u001F]")
    private val VALID_IPA_LETTER_RE = Regex(
        "[a-zA-Zæøœɐɑɒɓɔɕɖɗɘəɚɛɜɞɟɠɡɢɣɤɥɦɧɨɩɪɫɬɭɮɯɰɱɲɳɴɵɶɷɸɹɺɻɼɽɾʀʁʂʃʄʅʆʇʈʉʊʋʌʍʎʏʐʑʒʓʔʕʘʙʛʜʝʞʟʠʡʢʣʤʥʦʧʨʩʪʫɿʮʯᴀᴇŋçðθβχȵȶȡ]",
    )
    private val ASPIRATED_QUOTE_RE = Regex("(tɕ|tʂ|tʃ|ts|dʑ|dʐ|dʒ|dz|pf|kx|[pbtdʈɖcɟkɡqɢʦʣʧʤʨʥ])'")
    private val Z_APICAL_RE = Regex("z[\\u0329\\u030d]")
    private val ZH_APICAL_RE = Regex("ʐ[\\u0329\\u030d]")
    private val SYLLABIC_MARK_RE = Regex("([mnŋlv])\\u030d")
    private val DIRECT_CHAO_DIGITS_RE = Regex("[1-6]{1,4}|0")
    private val PROBE_DIRECT_CHAO_RE = Regex("[1-6]{2,4}|0")
    private val TONE_SPLIT_RE = Regex("[/~]")
    private val WHITESPACE_SPLIT_RE = Regex("\\s+")
    private val OC_FIRST_VOWEL_RE = Regex("[aeiouɑɔəɛɪʊɯʌæøœy]")
    private val BAISHA_N_PREFIX_RE = Regex("(?:^|(?<=[.\\s-]))N-?([a-zɡɢʔʁɦ])")
    private val OC_PREINITIAL_C_RE = Regex("(?:^|\\b)C(?:ə[.-]?|[.-])")
    private val OC_ASPIRATE_H_RE = Regex("([ptk])h")
    private val OC_BAISHA_ASPIRATE_H_RE = Regex("([ptkq])h")
    private val OC_UVULAR_STOP_CODA_RE = Regex("q$")

    fun parseTonesJson(rawTones: String?): Map<String, Pair<String, String>> {
        val text = rawTones?.trim().orEmpty()
        if (text.isEmpty()) return emptyMap()
        val root = runCatching { tonesJson.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, Pair<String, String>>()
        for ((k, v) in root) {
            val key = k.trim().lowercase()
            if (key.isEmpty()) continue
            when (v) {
                is JsonArray -> {
                    if (v.isNotEmpty()) {
                        val v0 = v[0]
                        val valueStr = if (v0 is JsonNull) "" else (v0 as? JsonPrimitive)?.content?.trim().orEmpty()
                        val nameStr = if (v.size >= 4 && v[3] !is JsonNull) {
                            (v[3] as? JsonPrimitive)?.content?.trim().orEmpty()
                        } else {
                            ""
                        }
                        out[key] = valueStr to nameStr
                    }
                }
                is JsonPrimitive -> {
                    if (v !is JsonNull) {
                        out[key] = v.content.trim() to ""
                    }
                }
                else -> {}
            }
        }
        return out
    }

    fun digitsToChao(rawVal: String): Pair<String, Boolean> {
        val trimmed = rawVal.trim()
        if (trimmed == "0") return "⁰" to false
        var clamped = false
        val out = StringBuilder(trimmed.length)
        for (ch in trimmed) {
            when {
                ch in CHAO_MAP -> out.append(CHAO_MAP.getValue(ch))
                ch == '0' -> out.append('˩')
                ch == '6' -> {
                    out.append('˥')
                    clamped = true
                }
                ch in CHAO_CHARS -> out.append(ch)
            }
        }
        return out.toString() to clamped
    }

    fun isValidSynthIpa(ipa: String): Boolean {
        if (ipa.isEmpty()) return false
        if (HAN_RE.containsMatchIn(ipa) || NON_IPA_SCRIPT_RE.containsMatchIn(ipa)) return false
        if (ASCII_DIGIT_OR_CTRL_RE.containsMatchIn(ipa)) return false
        if (ipa.any { it in "()（）{}[]<>/\\*`~·・" }) return false
        return VALID_IPA_LETTER_RE.containsMatchIn(ipa)
    }

    fun splitOuterTokens(text: String?): List<String> {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty()) return emptyList()
        val chunks = ArrayList<String>()
        val buf = StringBuilder()
        var depth = 0
        for (ch in clean) {
            when {
                ch in "({[（〚" -> {
                    depth++
                    buf.append(ch)
                }
                ch in ")}]）〛" -> {
                    depth = (depth - 1).coerceAtLeast(0)
                    buf.append(ch)
                }
                depth == 0 && ch in charArrayOf(',', '、', ';', '；', '\t', '\n', ' ') -> {
                    val tok = buf.toString().trim()
                    if (tok.isNotEmpty()) chunks.add(tok)
                    buf.setLength(0)
                }
                else -> buf.append(ch)
            }
        }
        val lastTok = buf.toString().trim()
        if (lastTok.isNotEmpty()) chunks.add(lastTok)
        return chunks
    }

    fun splitOuterTokensWithMidSlash(text: String?): List<String> {
        val s = text?.trim().orEmpty()
        if (s.isEmpty()) return emptyList()
        val chunks = ArrayList<String>()
        val buf = StringBuilder()
        var depth = 0
        val delims = setOf(',', '、', ';', '；', '\t', '\n', ' ')
        val n = s.length
        for (idx in 0 until n) {
            val ch = s[idx]
            when {
                ch in "({[（〚" -> {
                    depth++
                    buf.append(ch)
                }
                ch in ")}]）〛" -> {
                    depth = (depth - 1).coerceAtLeast(0)
                    buf.append(ch)
                }
                depth == 0 && ch in delims -> {
                    val tok = buf.toString().trim()
                    if (tok.isNotEmpty()) chunks.add(tok)
                    buf.setLength(0)
                }
                depth == 0 &&
                    ch == '/' &&
                    buf.isNotEmpty() &&
                    idx + 1 < n &&
                    s[idx + 1] !in delims &&
                    s[idx + 1] != '/' &&
                    s[idx + 1] != ')' -> {
                    val tok = buf.toString().trim()
                    if (tok.isNotEmpty()) chunks.add(tok)
                    buf.setLength(0)
                }
                else -> buf.append(ch)
            }
        }
        val lastTok = buf.toString().trim()
        if (lastTok.isNotEmpty()) chunks.add(lastTok)
        return chunks
    }

    private fun replaceSuperscriptDigits(s: String): String =
        SUPERSCRIPT_DIGITS_RE.replace(s) { m ->
            buildString(m.value.length) {
                for (c in m.value) append(SUPER_CHAO_MAP[c] ?: c)
            }
        }

    fun normalizeMcpDictCell(
        rawCell: String?,
        tonesMap: Map<String, Pair<String, String>>? = null,
    ): List<McpDictReading> {
        val text = rawCell?.trim().orEmpty()
        if (text.isEmpty() || text in setOf("□", "-", "—", "/")) return emptyList()
        val tones = tonesMap ?: emptyMap()
        val chunks = splitOuterTokensWithMidSlash(text)

        data class RankedItem(val priority: Int, val reading: McpDictReading)

        val ranked = ArrayList<RankedItem>()
        val seenIpa = HashSet<String>()

        for (rawTok in chunks) {
            if (rawTok.isEmpty() || rawTok in setOf("□", "-", "—")) continue
            val notes = ArrayList<String>()
            val parenNotes = ArrayList<String>()
            var sandhiSuffix = ""

            // Step 1: Extract outer annotations (preserving trailing pure Chao sandhi parens)
            var body = OUTER_PAREN_RE.replace(rawTok) { match ->
                val seg = match.value
                if (PURE_CHAO_PAREN_RE.matches(seg) && match.range.last + 1 == rawTok.length) {
                    val inner = seg.substring(1, seg.length - 1)
                    val (chaoInner, _) = digitsToChao(replaceSuperscriptDigits(inner))
                    if (chaoInner.isNotEmpty()) sandhiSuffix = chaoInner
                    ""
                } else {
                    val innerClean = seg.substring(1, seg.length - 1).trim()
                    if (innerClean.isNotEmpty()) {
                        notes.add(innerClean)
                        parenNotes.add(innerClean)
                    }
                    ""
                }
            }.trim()
            if (body.isEmpty()) continue

            // Step 3: Variant marker & layer tag extraction
            var variantCode = ""
            val readingTags = ArrayList<String>()
            val mVar = TRAILING_VARIANT_RE.find(body)
            if (mVar != null) {
                val run = mVar.groupValues[1]
                variantCode = if (run.isNotEmpty()) run[0].toString() else ""
                body = body.substring(0, body.length - run.length).trim()
                for (ch in run) {
                    val key = ch.toString()
                    val cTag = VARIANT_CODE_TO_TAG[key].orEmpty()
                    if (cTag.isNotEmpty() && cTag !in readingTags) readingTags.add(cTag)
                    val vLabel = VARIANT_TAG_LABELS[key].orEmpty()
                    if (vLabel.isNotEmpty()) notes.add(vLabel)
                }
            }
            val glossParts = ArrayList<String>()
            for (pNote in parenNotes) {
                val (pTags, pGloss) = extractReadingTagsFromNote(pNote)
                for (t in pTags) {
                    if (t !in readingTags) readingTags.add(t)
                }
                if (pGloss.isNotEmpty() && pGloss !in glossParts) glossParts.add(pGloss)
            }

            // Normalize superscript digits first
            body = replaceSuperscriptDigits(body)

            // Step 4: Tone key lookup via info.聲調 or direct Chao digits
            var toneClass = ""
            var toneName = ""
            var toneBars = ""
            val mTkey = TRAILING_TONE_RUN_RE.find(body)
            if (mTkey != null) {
                val candKey = mTkey.groupValues[1].lowercase()
                val mappedTone = tones[candKey]
                if (mappedTone != null) {
                    toneClass = candKey
                    val (tVal, mappedName) = mappedTone
                    toneName = mappedName
                    body = body.substring(0, body.length - candKey.length)
                    if (tVal == "0" || (tVal.isEmpty() && candKey == "0")) {
                        toneBars = "⁰"
                    } else if (tVal.isNotEmpty()) {
                        var primaryVal = TONE_SPLIT_RE.split(tVal)[0]
                        if ('/' in tVal || '~' in tVal) {
                            notes.add("多调值:$tVal")
                        }
                        if ('-' in primaryVal) {
                            val citPart = primaryVal.substringBefore('-')
                            notes.add("连读:$primaryVal")
                            primaryVal = citPart
                        }
                        primaryVal = primaryVal.trim('_').trim()
                        val (bars, clamped6) = digitsToChao(primaryVal)
                        toneBars = bars
                        if (clamped6) notes.add("原调值:$tVal")
                    }
                } else if (
                    (tones.isEmpty() && DIRECT_CHAO_DIGITS_RE.matches(candKey)) ||
                    (tones.isNotEmpty() && PROBE_DIRECT_CHAO_RE.matches(candKey))
                ) {
                    body = body.substring(0, body.length - candKey.length)
                    if (candKey == "0") {
                        toneBars = "⁰"
                    } else {
                        val (bars, clamped6) = digitsToChao(candKey)
                        toneBars = bars
                        if (clamped6) notes.add("原调值:$candKey")
                    }
                } else if (tones.isNotEmpty() && UNMAPPED_TONE_CLASS_RE.matches(candKey)) {
                    body = body.substring(0, body.length - candKey.length)
                    toneClass = candKey
                    notes.add("未定义调类:$candKey")
                }
            } else {
                val mExistingTone = TONE_CHARS_TAIL_RE.find(body)
                if (mExistingTone != null) {
                    toneBars = mExistingTone.groupValues[1]
                    body = body.substring(0, body.length - toneBars.length)
                }
            }

            if (sandhiSuffix.isNotEmpty() && toneBars.isNotEmpty()) {
                notes.add("变调:($sandhiSuffix)")
            }

            // Faithful scholarly display IPA before acoustic synthesis adaptations
            var displayBody = normalizeHomoglyphs(body).replace('ʻ', 'ʰ')
            displayBody = ASPIRATED_QUOTE_RE.replace(displayBody) { "${it.groupValues[1]}ʰ" }
            val displayIpa = Normalizer.normalize(displayBody + toneBars, Normalizer.Form.NFC).trim()

            // Step 5: Sinological symbol normalization
            body = displayBody
            body = Z_APICAL_RE.replace(body, "ɿ")
            body = ZH_APICAL_RE.replace(body, "ʅ")
            body = SYLLABIC_MARK_RE.replace(body) { "${it.groupValues[1]}\u0329" }

            // Step 6: Unreleased oral stop codas
            body = STOP_FINAL_RE.replace(body) { "${it.groupValues[1]}̚" }
            body = body.replace("ʔ̚", "ʔ").replace("ʔʰ", "ʔ")

            // Step 7: Wu / Old Xiang murmured stop `ɦ` -> `ʱ`
            if (MURMUR_STOP_RE.containsMatchIn(body)) {
                notes.add("原式:$rawTok")
                body = MURMUR_STOP_RE.replace(body) { "${it.groupValues[1]}ʱ" }
            }

            // Map superscript glide vowels (post-vocalic -> diphthong glide, post-consonantal -> secondary articulation)
            val glideApplied = applySuperGlides(body)
            if (glideApplied != body) {
                notes.add("原式:$rawTok")
                body = glideApplied
            }

            // Map vowel superscript nasal `Vⁿ` -> `Ṽ`
            val nasalApplied = applyVowelNasalSuper(body)
            if (nasalApplied != body) {
                notes.add("原式:$rawTok")
                body = nasalApplied
            }

            if ('·' in body || '・' in body) {
                notes.add("原式:$rawTok")
                body = body.replace("·", "").replace("・", "")
            }

            // Step 8: Strip unregistered superscript fricativization letters (promoting sole superscript vowel first)
            if (UNREGISTERED_SUPER_RE.containsMatchIn(body)) {
                notes.add("原式:$rawTok")
                body = stripOrPromoteUnregisteredSupers(body)
            }

            // Step 9: Unicode NFC + validity gate
            val ipa = Normalizer.normalize(body + toneBars, Normalizer.Form.NFC).trim()
            if (!isValidSynthIpa(ipa)) continue
            if (!seenIpa.add(ipa)) continue

            val dedupNotes = ArrayList<String>()
            for (n in notes) {
                if (n.isNotEmpty() && n !in dedupNotes) dedupNotes.add(n)
            }
            ranked.add(
                RankedItem(
                    priority = VARIANT_PRIORITY[variantCode] ?: 9,
                    reading = McpDictReading(
                        ipa = ipa,
                        displayIpa = displayIpa,
                        raw = rawTok,
                        toneClass = toneClass,
                        toneName = toneName,
                        variantTag = VARIANT_TAG_LABELS[variantCode].orEmpty(),
                        note = dedupNotes.joinToString("；"),
                        tags = readingTags.toList(),
                        gloss = glossParts.joinToString(" · ").take(40),
                    ),
                ),
            )
        }

        ranked.sortBy { it.priority }
        return ranked.map { it.reading }
    }

    private fun stripCombiningToneAccents(text: String): String {
        val nfd = Normalizer.normalize(text, Normalizer.Form.NFD)
        val cleaned = buildString(nfd.length) {
            for (ch in nfd) {
                if (ch !in charArrayOf('\u0301', '\u0300', '\u0302', '\u0304', '\u030c')) {
                    append(ch)
                }
            }
        }
        return Normalizer.normalize(cleaned, Normalizer.Form.NFC)
    }

    fun normalizeGyPackedCell(rawCell: String?, slot: Int): List<McpDictReading> {
        val out = ArrayList<McpDictReading>()
        val seenIpa = HashSet<String>()
        for (tok in splitOuterTokens(rawCell)) {
            if ('/' !in tok) continue
            val ss = tok.split('/')
            if (ss.size <= slot) continue
            val slotRaw = ss[slot].trim()
            if (slotRaw.isEmpty() || slotRaw in setOf("□", "-", "—")) continue
            val desc = if (ss.size > 18) ss[18].trim() else ""
            val fanqie = if (ss.size > 23) ss[23].trim() else ""
            val toneChar = if (desc.isNotEmpty()) desc.last().toString() else ""
            var toneBar = GY_FOUR_TONE_CHAO[toneChar].orEmpty()

            var body = slotRaw.replace("*", "")
            val displayIpa = Normalizer.normalize(normalizeHomoglyphs(body).replace('ʻ', 'ʰ'), Normalizer.Form.NFC).trim()
            val mChao = TONE_CHARS_TAIL_RE.find(body)
            if (mChao != null) {
                val tail = mChao.groupValues[1]
                if (toneBar.isEmpty()) toneBar = tail
                body = body.substring(0, body.length - tail.length)
            } else {
                body = stripCombiningToneAccents(body)
                if (body.endsWith("X") || body.endsWith("H")) {
                    if (toneBar.isEmpty()) {
                        toneBar = if (body.endsWith("X")) "˧˥" else "˥˩"
                    }
                    body = body.substring(0, body.length - 1)
                } else if (toneChar == "上" && (body.endsWith("q") || body.endsWith("ʔ"))) {
                    body = body.substring(0, body.length - 1)
                } else if (toneChar == "去" && (body.endsWith("h") || (body.endsWith("d") && slot in setOf(14, 15, 16, 17)))) {
                    body = body.substring(0, body.length - 1)
                } else if (toneBar.isEmpty() && (body.endsWith("q") || body.endsWith("h")) && slot in setOf(14, 15, 16, 17)) {
                    if (body.endsWith("q")) {
                        toneBar = "˧˥"
                        body = body.substring(0, body.length - 1)
                    } else if (body.endsWith("h")) {
                        toneBar = "˥˩"
                        body = body.substring(0, body.length - 1)
                    }
                }
            }

            body = normalizeHomoglyphs(body).replace('ʻ', 'ʰ').replace('\'', 'ʰ')
            body = applySuperGlides(body)
            body = applyVowelNasalSuper(body)
            body = Z_APICAL_RE.replace(body, "ɿ")
            body = ZH_APICAL_RE.replace(body, "ʅ")
            body = SYLLABIC_MARK_RE.replace(body) { "${it.groupValues[1]}\u0329" }
            body = MURMUR_STOP_RE.replace(body) { "${it.groupValues[1]}ʱ" }
            body = stripOrPromoteUnregisteredSupers(body)
            body = STOP_FINAL_RE.replace(body) { "${it.groupValues[1]}̚" }
            body = body.replace("ʔ̚", "ʔ").replace("ʔʰ", "ʔ")

            val ipa = Normalizer.normalize(body + toneBar, Normalizer.Form.NFC).trim()
            if (!isValidSynthIpa(ipa) || !seenIpa.add(ipa)) continue
            val notes = listOfNotNull(
                desc.ifEmpty { null },
                when {
                    fanqie.isEmpty() -> null
                    fanqie.endsWith("切") -> fanqie
                    else -> "${fanqie}切"
                },
                "原式:$slotRaw",
            )
            out.add(
                McpDictReading(
                    ipa = ipa,
                    displayIpa = displayIpa,
                    raw = slotRaw,
                    toneClass = toneChar,
                    toneName = if (toneChar.isNotEmpty()) "${toneChar}聲" else "",
                    variantTag = "",
                    note = notes.joinToString(" · "),
                ),
            )
        }
        return out
    }

    fun normalizePackedZyyyOrZt(
        rawCell: String?,
        slot: Int,
        kind: String,
        tonesMap: Map<String, Pair<String, String>>,
    ): List<McpDictReading> {
        val effTones = fillHistoricalEmptyTones(tonesMap, if (kind == "zyyy") "zyyy" else "mc")
        val out = ArrayList<McpDictReading>()
        val seen = HashSet<String>()
        for (tok in splitOuterTokens(rawCell)) {
            var extraNote = ""
            var cleanTok = tok
            if (cleanTok.startsWith("**") && cleanTok.endsWith("**") && cleanTok.length > 4) {
                cleanTok = cleanTok.substring(2, cleanTok.length - 2)
                extraNote = "入派三聲/去作陽"
            }
            val parts = cleanTok.split('/')
            if (parts.size <= slot) continue
            val subRaw = parts[slot].trim()
            if (subRaw.isEmpty() || subRaw in setOf("□", "-", "—")) continue
            for (item in normalizeMcpDictCell(subRaw, effTones)) {
                if (!seen.add(item.ipa)) continue
                val mergedNote = if (extraNote.isNotEmpty()) {
                    if (item.note.isNotEmpty()) "$extraNote；${item.note}" else extraNote
                } else {
                    item.note
                }
                out.add(item.copy(note = mergedNote))
            }
        }
        return out
    }

    private fun convertOcVoicelessOnset(body: String): String {
        val mv = OC_FIRST_VOWEL_RE.find(body)
        val splitAt = mv?.range?.first ?: body.length
        var onset = body.substring(0, splitAt)
        val rest = body.substring(splitAt)
        val replacements = listOf(
            "hng" to "ŋ̊", "hŋ" to "ŋ̊", "hm" to "m̥", "hn" to "n̥",
            "hl" to "l̥", "hr" to "r̥", "hw" to "w̥",
        )
        for ((src, dst) in replacements) {
            if (src in onset) onset = onset.replace(src, dst)
        }
        return onset + rest
    }

    private fun assimilateBaishaNPrefix(body: String): String {
        if ('N' !in body) return body
        return BAISHA_N_PREFIX_RE.replace(body) { match ->
            val nxt = match.groupValues[1]
            val prefix = when (nxt) {
                in "pbm" -> "m"
                in "kɡŋ" -> "ŋ"
                in "qɢ" -> "ɴ"
                in "tdszlrn" -> "n"
                else -> "ɴ"
            }
            prefix + nxt
        }
    }

    fun normalizeHistoricalOcCell(rawCell: String?, ocKind: String): List<McpDictReading> {
        val text = rawCell?.trim().orEmpty()
        if (text.isEmpty() || text in setOf("□", "-", "—", "/")) return emptyList()
        val out = ArrayList<McpDictReading>()
        val seen = HashSet<String>()
        for (tok in splitOuterTokensWithMidSlash(text)) {
            val notes = ArrayList<String>().apply { add("原式:$tok") }
            var body = tok
                .replace('．', '.')
                .replace('－', '-')
                .replace('（', '(')
                .replace('）', ')')
                .replace('［', '[')
                .replace('］', ']')
                .replace('〈', '<')
                .replace('〉', '>')
            val mVar = TRAILING_VARIANT_RE.find(body)
            var vTag = ""
            val ocTags = ArrayList<String>()
            val ocGlossParts = ArrayList<String>()
            if (mVar != null) {
                val run = mVar.groupValues[1]
                vTag = VARIANT_TAG_LABELS[if (run.isNotEmpty()) run[0].toString() else ""].orEmpty()
                for (ch in run) {
                    val key = ch.toString()
                    val cTag = VARIANT_CODE_TO_TAG[key].orEmpty()
                    if (cTag.isNotEmpty() && cTag !in ocTags) ocTags.add(cTag)
                    val lbl = VARIANT_TAG_LABELS[key].orEmpty()
                    if (lbl.isNotEmpty()) notes.add(lbl)
                }
                body = body.substring(0, body.length - run.length)
            }
            body = OUTER_PAREN_RE.replace(body) { m ->
                val seg = m.value
                if (seg.startsWith("[")) {
                    seg
                } else if (ocKind == "baisha" && seg.startsWith("(") && !HAN_RE.containsMatchIn(seg)) {
                    seg
                } else {
                    val inner = seg.substring(1, seg.length - 1).trim()
                    if (inner.isNotEmpty()) {
                        notes.add(inner)
                        val (pTags, pGloss) = extractReadingTagsFromNote(inner)
                        for (t in pTags) {
                            if (t !in ocTags) ocTags.add(t)
                        }
                        if (pGloss.isNotEmpty() && pGloss !in ocGlossParts) ocGlossParts.add(pGloss)
                    }
                    ""
                }
            }
            var dispRaw = body.replace("*", "").replace("~", "").trim()
            if (ocKind == "baisha") {
                dispRaw = dispRaw.replace('G', 'ɢ').replace('ˁ', 'ˤ').replace('@', 'ə')
            }
            val displayIpa = Normalizer.normalize(normalizeHomoglyphs(dispRaw), Normalizer.Form.NFC).trim()

            body = body.replace("*", "").replace("~", "").replace("·", "").replace("・", "")
            if (ocKind == "baisha") {
                body = BAISHA_UNCERTAIN_PAREN_RE.replace(body, "")
                body = body.replace("[", "").replace("]", "").replace("<", "").replace(">", "")
                body = body.replace('G', 'ɢ').replace('ˁ', 'ˤ').replace('@', 'ə')
                body = OC_PREINITIAL_C_RE.replace(body, "")
                body = assimilateBaishaNPrefix(body)
                body = body.replace("-", "").replace(".", "")
                body = OC_BAISHA_ASPIRATE_H_RE.replace(body) { "${it.groupValues[1]}ʰ" }
                body = body.replace("ng", "ŋ")
            } else {
                body = OC_PREINITIAL_C_RE.replace(body, "")
                body = body.replace("[", "").replace("]", "").replace("<", "").replace(">", "")
                    .replace("-", "").replace(".", "")
                body = OC_ASPIRATE_H_RE.replace(body) { "${it.groupValues[1]}ʰ" }
                body = convertOcVoicelessOnset(body)
                body = body.replace("ng", "ŋ")
                body = OC_UVULAR_STOP_CODA_RE.replace(body, "ʔ")
            }
            body = replaceSuperscriptDigits(body)
            body = normalizeHomoglyphs(body).replace('ʻ', 'ʰ').replace("'", "").replace("ẘ", "w̥")
            body = applySuperGlides(body)
            body = applyVowelNasalSuper(body)
            body = MURMUR_STOP_RE.replace(body) { "${it.groupValues[1]}ʱ" }
            body = stripOrPromoteUnregisteredSupers(body)
            body = body.replace("ʔ̚", "ʔ").replace("ʔʰ", "ʔ")

            val ipa = Normalizer.normalize(body, Normalizer.Form.NFC).trim()
            if (!isValidSynthIpa(ipa) || !seen.add(ipa)) continue
            out.add(
                McpDictReading(
                    ipa = ipa,
                    displayIpa = displayIpa.ifEmpty { ipa },
                    raw = tok,
                    toneClass = "",
                    toneName = "",
                    variantTag = vTag,
                    note = notes.filter { it.isNotEmpty() }.joinToString(" · "),
                    tags = ocTags.toList(),
                    gloss = ocGlossParts.joinToString(" · ").take(40),
                ),
            )
        }
        return out
    }

    fun normalizeMcpDictItemCell(item: McpDictDialectRecord, rawCell: String?): List<McpDictReading> {
        return when {
            item.packedKind == "gy" -> normalizeGyPackedCell(rawCell, item.packedSlot)
            item.packedKind == "zyyy" || item.packedKind == "zt" -> {
                normalizePackedZyyyOrZt(rawCell, item.packedSlot, item.packedKind, item.tonesMap)
            }
            item.historicalKind == "baisha" || item.historicalKind == "old_chinese" -> {
                normalizeHistoricalOcCell(rawCell, item.historicalKind)
            }
            else -> normalizeMcpDictCell(rawCell, item.tonesMap)
        }
    }

    fun evaluateProbeSamples(item: McpDictDialectRecord, samples: List<String>): McpDictProbeResult {
        if (item.isNonIpaMeta) {
            return McpDictProbeResult("lookup_only", "词表元数据标注为字书/编码或非 IPA 拼写方案", isToneless = item.isTonelessMeta)
        }
        if (samples.isEmpty()) {
            return McpDictProbeResult("lookup_only", "无可用读音样本", isToneless = item.isTonelessMeta)
        }
        if (item.packedKind.isNotEmpty() || item.historicalKind.isNotEmpty()) {
            val validPacked = samples.count { normalizeMcpDictItemCell(item, it).isNotEmpty() }
            val rate = validPacked.toDouble() / samples.size.toDouble()
            return if (rate >= 0.65) {
                McpDictProbeResult("ipa_ready", "", isToneless = false)
            } else {
                McpDictProbeResult("lookup_only", "历史音标有效解析率 ${Math.round(100.0 * rate)}% 低于阈值", isToneless = false)
            }
        }

        var hanziCount = 0
        var nonIpaScriptCount = 0
        var pinyinDigramCount = 0
        var romanDigramCount = 0
        var asciiOnlyCount = 0
        var ipaExclusiveCount = 0
        var toneKeyTotal = 0
        var toneKeyHits = 0
        var validNormalized = 0
        var withChaoTone = 0
        var totalReadings = 0

        for (cell in samples) {
            val stripped = OUTER_PAREN_RE.replace(cell, "").trim()
            if (stripped.isEmpty()) continue
            totalReadings++
            if (HAN_RE.containsMatchIn(stripped)) hanziCount++
            if (NON_IPA_SCRIPT_RE.containsMatchIn(stripped)) nonIpaScriptCount++
            if (PINYIN_DIGRAM_RE.containsMatchIn(stripped)) pinyinDigramCount++
            if (ROMANIZATION_DIGRAM_RE.containsMatchIn(stripped)) romanDigramCount++
            if (ASCII_ONLY_READING_RE.matches(stripped)) asciiOnlyCount++
            if (IPA_EXCLUSIVE_RE.containsMatchIn(stripped)) ipaExclusiveCount++
            val firstPart = WHITESPACE_SPLIT_RE.split(stripped.substringBefore(','))[0]
            val cleanVar = TRAILING_VARIANT_RE.replace(firstPart, "").trim()
            val mTk = TRAILING_TONE_RUN_RE.find(cleanVar)
            if (item.tonesMap.isNotEmpty() && mTk != null) {
                toneKeyTotal++
                val tk = mTk.groupValues[1].lowercase()
                if (tk in item.tonesMap || PROBE_DIRECT_CHAO_RE.matches(tk)) {
                    toneKeyHits++
                }
            }
            val norm = normalizeMcpDictCell(cell, item.tonesMap)
            if (norm.isNotEmpty()) {
                validNormalized++
                if (norm.any { TONE_CHARS_TAIL_RE.containsMatchIn(it.ipa) }) {
                    withChaoTone++
                }
            }
        }

        val isToneless = (!item.isHistorical) && (
            item.isTonelessMeta ||
                (validNormalized > 0 && (withChaoTone.toDouble() / validNormalized.toDouble()) < 0.20)
            )

        val totalD = totalReadings.toDouble()
        return when {
            totalReadings == 0 -> McpDictProbeResult("lookup_only", "无有效样本条目", isToneless = isToneless)
            hanziCount / totalD > 0.05 -> McpDictProbeResult("lookup_only", "含汉字反切/直音或释义，非纯 IPA 表", isToneless = isToneless)
            nonIpaScriptCount / totalD > 0.05 -> McpDictProbeResult("lookup_only", "含假名/谚文/国语字等非 IPA 文字", isToneless = isToneless)
            (pinyinDigramCount / totalD > 0.25 || romanDigramCount / totalD > 0.12) && ipaExclusiveCount == 0 -> {
                McpDictProbeResult("lookup_only", "疑似粤拼/台罗/拼音等纯拉丁罗马字拼写方案，非标准 IPA", isToneless = isToneless)
            }
            item.tonesMap.isNotEmpty() && toneKeyTotal >= 10 && (toneKeyHits.toDouble() / toneKeyTotal.toDouble()) < 0.70 -> {
                McpDictProbeResult("lookup_only", "读音调类与声调调值定义匹配度低于 70%", isToneless = isToneless)
            }
            validNormalized / totalD < 0.90 -> {
                McpDictProbeResult("lookup_only", "音标规范准入率 ${Math.round(100.0 * validNormalized / totalD)}% 低于阈值", isToneless = isToneless)
            }
            else -> McpDictProbeResult("ipa_ready", "", isToneless = isToneless)
        }
    }
}

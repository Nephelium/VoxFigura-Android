package com.voxfigura.android.core.domain

import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-JVM Kotlin port of upstream VoxFigura `kf_ipa_synth/phonetics.py` (32-dim PanPhon-enhanced
 * phonological vectors, IPA 2020 canonicalization & compositional diacritic geometry, 20-dim organ
 * masks, 33-dim M33 diacritic rules, and VoQS morph preset metadata).
 */
object IpaPhonetics32 {
    const val PHON_FEAT_DIM_22 = 22
    const val PHON_FEAT_DIM_32 = 32

    private val INDEX_MAP: Map<String, Int> = mapOf(
        "is_sil" to 0,
        "is_vowel" to 1,
        "is_consonant" to 2,
        "place_labial" to 3,
        "place_labiodent" to 4,
        "place_coronal" to 5,
        "place_retroflex" to 6,
        "place_palatal" to 7,
        "place_velar" to 8,
        "place_glottal" to 9,
        "manner_stop" to 10,
        "manner_fric" to 11,
        "manner_affric" to 12,
        "manner_nasal" to 13,
        "manner_lateral" to 14,
        "manner_approx" to 15,
        "manner_tap_trill" to 16,
        "voiced" to 17,
        "aspirated" to 18,
        "rounded" to 19,
        "vowel_height" to 20,
        "vowel_backness" to 21,
        "place_dental" to 22,
        "manner_sibilant" to 23,
        "place_uvular" to 24,
        "place_pharyngeal" to 25,
        "is_syllabic" to 26,
        "is_unreleased" to 27,
        "phonation_breathy" to 28,
        "phonation_creaky" to 29,
        "airstream_glottalic" to 30,
        "airstream_velaric" to 31,
    )

    private val DIACRITIC_CHARS: Set<Char> = (
        "\u0303\u0306\u0308\u030a\u030d\u0311\u0318\u0319\u031a\u031c\u031d\u031e\u031f\u0320" +
            "\u0324\u0325\u0329\u032a\u032c\u032f\u0330\u0334\u0339\u033a\u033b\u033c\u033d\u0346" +
            "\u0347\u0348\u0351\u0357" +
            "ʰʱʷꟹᵝʲᶨᶣˠˤʶˀˁᵚᶤʼ˞ʴːˑˈˌⁿˡ˘˔˕˖˗˓˒˚ˬ" +
            "ᶽᶝᶻˢᶼᶳᶾᶴᵛᶠᶿᵟᵠᵞˣᵡᶡᶹ"
        ).toSet()

    private val FRICATIVE_SUPERSCRIPT_MAP: Map<Char, String> = mapOf(
        'ᶽ' to "ʑ",
        'ᶨ' to "ʝ",
        'ᶝ' to "ɕ",
        'ᶻ' to "z",
        'ˢ' to "s",
        'ᶼ' to "ʐ",
        'ᶳ' to "ʂ",
        'ᶾ' to "ʒ",
        'ᶴ' to "ʃ",
        'ᵛ' to "v",
        'ᶠ' to "f",
        'ᶿ' to "θ",
        'ᵟ' to "ð",
        'ᵠ' to "ɸ",
        'ᵞ' to "ɣ",
        'ˣ' to "x",
        'ᵡ' to "χ",
    )

    private val EXTRA_STRIP_CHARS: Set<Char> = setOf(
        '\u0300', '\u0301', '\u0302', '\u0304', '\u030b', '\u030c', '\u030f',
        '\u1dc4', '\u1dc5', '\u1dc6', '\u1dc7', '\u1dc8', '\u1dc9',
    )

    private val COMBINING_TONE_MARKS_RE = Regex("[\u0300\u0301\u0302\u0304\u030b\u030c\u030f\u1dc4-\u1dc9]+")
    private val SUPRASEGMENTAL_TONE_MARKS_RE = Regex(
        "(?:[\u02e5-\u02e9\ua712-\ua716][\u0330\u0324]*" +
            "|[\u0300\u0301\u0302\u0304\u030b\u030c\u030f\u1dc4-\u1dc9" +
            "\u2070\u00b9\u00b2\u00b3\u2074\u2075\ua71b\ua71c\u2197\u2198])+",
    )

    private val PHONATION_DIACRITICS_NFD: Set<Char> =
        setOf('\u0324', '\u0330', '\u0325', '\u030a', '\u032c', '\u0348', 'ʱ', 'ʼ', 'ˀ')

    private val VOWEL_CHARS: Set<Char> =
        "aeiouyɑæɐɒɔəɚɛɜɝɤɨɪɵøœɶʉʊʌɿʅʮʯɯᴀᴇ".toSet()

    private val NON_PULMONIC_BASES = setOf("ɓ", "ɗ", "ᶑ", "ʄ", "ɠ", "ʛ", "ʘ", "ǀ", "ǃ", "ǂ", "ǁ")
    private val BILABIAL_BASES = setOf("p", "b", "m", "ʙ", "ɸ", "β", "ɓ", "ʘ")
    private val LABIODENTAL_BASES = setOf("f", "v", "ɱ", "ⱱ", "ʋ")
    private val ALVEOLOPALATAL_BASES = setOf("tɕ", "dʑ", "ȶɕ", "ȡʑ", "ȶ", "ȡ", "ȵ", "ɕ", "ʑ")
    private val PALATAL_BASES = setOf("c", "ɟ", "ɲ", "ç", "ʝ", "j", "ʎ", "ʄ", "ǂ", "ɥ", "cç", "ɟʝ")
    private val UVULAR_BASES = setOf("q", "ɢ", "ɴ", "ʀ", "χ", "ʁ", "ʛ", "qχ", "ɢʁ")
    private val PHARYNGEAL_BASES = setOf("ħ", "ʕ", "ʜ", "ʢ", "ʡ", "ʡħ", "ʡʕ")
    private val GLOTTAL_BASES = setOf("h", "ɦ", "ʔ")
    private val VELAR_BASES = setOf("k", "ɡ", "g", "ŋ", "x", "ɣ", "ɰ", "ʟ", "ɠ", "w", "ʍ", "kx", "ɡɣ", "ɧ")

    private val SPACING_DIACRITIC_EQUIV: List<Pair<String, String>> = listOf(
        "\u25cc" to "",
        "˖" to "\u031f",
        "˗" to "\u0320",
        "˔" to "\u031d",
        "˕" to "\u031e",
        "˒" to "\u0339",
        "˓" to "\u031c",
        "\u0357" to "\u0339",
        "\u0351" to "\u031c",
        "˘" to "\u0306",
        "\u0311" to "\u032f",
        "˚" to "\u0325",
        "ˬ" to "\u032c",
        "g" to "ɡ",
    )

    private val PRECOMPOSED_IPA_MAP: List<Pair<String, String>> = listOf(
        "ä" to "a\u0308", "ë" to "e\u0308", "ï" to "i\u0308", "ö" to "o\u0308", "ü" to "u\u0308",
        "ã" to "a\u0303", "ẽ" to "e\u0303", "ĩ" to "i\u0303", "õ" to "o\u0303", "ũ" to "u\u0303",
        "ḛ" to "e\u0330", "ḭ" to "i\u0330", "ṵ" to "u\u0330", "ṳ" to "u\u0324", "ḁ" to "a\u0325",
    )

    private val VOICELESS_TO_VOICED: Map<Char, Char> = mapOf(
        'p' to 'b', 't' to 'd', 'ʈ' to 'ɖ', 'ȶ' to 'ȡ', 'c' to 'ɟ', 'k' to 'ɡ', 'q' to 'ɢ',
        'ɸ' to 'β', 'f' to 'v', 'θ' to 'ð', 's' to 'z', 'ʃ' to 'ʒ', 'ʂ' to 'ʐ', 'ɕ' to 'ʑ',
        'ç' to 'ʝ', 'x' to 'ɣ', 'χ' to 'ʁ', 'ħ' to 'ʕ', 'ʜ' to 'ʢ', 'h' to 'ɦ', 'ɬ' to 'ɮ', 'ʍ' to 'w',
    )

    private val VOICED_TO_VOICELESS: Map<Char, Char> =
        VOICELESS_TO_VOICED.entries.associate { (k, v) -> v to k } + ('g' to 'k')

    val COLLISION_FORCE_REF_DYN: Set<String> = setOf(
        "ʜ", "ⱱ̟",
        "ɬ", "ɮ", "tɬ", "dɮ",
        "ʎ", "ʟ", "ɭ",
        "ɢ", "cʰ", "ɟ", "kx", "kxʰ",
        "ɸ", "β", "β̞", "χ", "ʁ", "ħ", "ʕ", "ʡ",
        "ʙ", "ʀ",
    )

    val FORCE_REF_USE_CANONICAL_POSE: Set<String> = setOf("χ", "cʰ")

    val DIRECT_CAL_CHARS_NFD: Set<Char> = setOf('\u0348', 'ⁿ', 'ˡ', '\u0303', '\u0324', 'ʱ', 'ʰ', '\u0330')

    val M33_RECOMPOSE_FROM_VOICED: Set<String> =
        setOf("ɯ̥̈ᵝ", "ɯ̟̥ᵝ", "ɹ̠̊ꟹ").map(::nfc).toSet()

    val M33_RECOMPOSE_FROM_BASE: Set<String> = setOf(
        "õ", "œ̃", "ɡʷ", "kʷ", "qʷ", "χʷ",
        "e̞", "o̞", "tʃ̺", "ʃ̺",
        "m̥", "n̥", "ŋ̊",
        "i̥", "ɯ̥̈ᵝ", "ɯ̟̥ᵝ", "ɹ̠̊ꟹ",
    ).map(::nfc).toSet()

    val M33_RECOMPOSE_CLOSURE_FROM_BASE: Set<String> = setOf("kʷ", "qʷ").map(::nfc).toSet()

    private val ARTICULATORY_DIACRITICS: Set<Char> = (
        "ʷꟹᵝʲᶨᶣˠˤʶˁᵚᶤ˞ʴʼˀⁿˡ" +
            "\u0303\u0308\u0318\u0319\u031c\u031d\u031e\u031f\u0320\u032a\u0334\u0339\u033a\u033b\u033c\u033d\u0346\u0347\u0348"
        ).toSet()

    val CALIBRATED_CREAKY_SOURCE13: FloatArray = floatArrayOf(
        780.0f, 0.030f, 0.028f, 0.004f, 1.58f, 0.84f, 10.0f, 0.38f, 0.24f, 0.01f, 0.00f, -0.25f, 10.5f,
    )

    // Calibrated V5.1-Hybrid-TD-FIR voiced/murmured aspiration (bʱ/dʱ/ɡʱ/bʰ/dʰ/ɡʰ/dʑʱ & pʱ/b̥ʱ) 13D source vectors
    // [PR(Pa), XB, XT, CA, LAG, RA, FL(%), DP, SKEW, REG, ASP_G, ASP_TILT, SHIM(%)].
    val CALIBRATED_VOICED_ASP_SOURCE13: FloatArray = floatArrayOf(
        1040.0f, 0.098f, 0.082f, 0.120f, 1.32f, 0.32f, 6.5f, 0.02f, -0.18f, 0.06f, 0.78f, 0.06f, 1.2f,
    )
    val CALIBRATED_VOICED_ASP_AFFRIC_REL_SOURCE13: FloatArray = floatArrayOf(
        1050.0f, 0.084f, 0.070f, 0.088f, 1.22f, 0.45f, 6.0f, 0.02f, -0.10f, 0.04f, 0.56f, 0.06f, 1.0f,
    )
    val CALIBRATED_VOICED_ASP_CARRYOVER_SOURCE13: FloatArray = floatArrayOf(
        980.0f, 0.086f, 0.072f, 0.102f, 1.35f, 0.42f, 6.2f, 0.02f, -0.16f, 0.05f, 0.66f, 0.05f, 1.1f,
    )

    data class VoicedAspirationInfo(
        val base: String,
        val isStopOrAff: Boolean,
        val isAffricate: Boolean,
        val isTrueVoiced: Boolean,
        val isVoicelessMurmur: Boolean,
        val hasDevoice: Boolean,
        val sNfd: String,
        val ignored: Set<Char>,
    )

    fun classifyVoicedAspiration(symbol: String): VoicedAspirationInfo? {
        val sRaw = canonicalizeIpaLookup(symbol.trim())
        if (sRaw.isEmpty()) return null
        val s = nfd(canonicalizeAffricateIpa(sRaw))
        if (!s.contains('ʱ') && !s.contains('ʰ')) return null
        val (base, ignored) = validateIpaDiacriticsBase(s)
        val baseInfo = classifyIpaForDiacritics(base)
        fun act(ch: Char): Boolean = s.contains(ch) && ch !in ignored
        val hasMurmur = act('ʱ')
        val hasAsp = act('ʰ')
        if (!hasMurmur && !hasAsp) return null
        val isStopOrAff = baseInfo.isPlosiveOrAffric
        val isAffricate = baseInfo.manner == "affricate"
        val baseVoiced = baseInfo.voiced
        val hasDevoice = act('\u0325') || act('\u030a')
        val hasVoice = act('\u032c')
        val isTrueVoiced: Boolean
        val isVoicelessMurmur: Boolean
        when {
            hasMurmur -> {
                isTrueVoiced = (baseVoiced || hasVoice) && !hasDevoice
                isVoicelessMurmur = !isTrueVoiced
            }
            hasAsp && isStopOrAff && (baseVoiced || hasVoice) && !hasDevoice -> {
                isTrueVoiced = true
                isVoicelessMurmur = false
            }
            else -> return null
        }
        return VoicedAspirationInfo(
            base = base,
            isStopOrAff = isStopOrAff,
            isAffricate = isAffricate,
            isTrueVoiced = isTrueVoiced,
            isVoicelessMurmur = isVoicelessMurmur,
            hasDevoice = hasDevoice,
            sNfd = s,
            ignored = ignored,
        )
    }

    val M33_LOOKUP_ALIASES: Map<String, String> = mapOf(
        "g" to "ɡ", "gʲ" to "ɡʲ", "gʷ" to "ɡʷ", "gʰ" to "ɡʰ", "g̚" to "ɡ̚", "g̥" to "ɡ̥",
        "ɻ̩" to "ɻ̍", "ɹ̍" to "ɹ̩", "ɹ̟̍" to "ɹ̩", "ɹ̠̩" to "ɻ̍", "ɹ̩̠" to "ɻ̍", "ɹ̠̍" to "ɻ̍", "ɿ" to "ɹ̩", "ʅ" to "ɻ̍",
        "ʈʂ" to "tʂ", "ʈʂʰ" to "tʂʰ", "ɖʐ" to "dʐ",
        "lˠ" to "ɫ", "l̴" to "ɫ", "ə˞" to "ɚ",
        "ḛ" to "ḛ", "ḭ" to "ḭ", "ṵ" to "ṵ", "ṳ" to "ṳ",
        "ɯ̟̈ᵝ" to "ɯ̟ᵝ", "ɯ̟̥̈ᵝ" to "ɯ̟̥ᵝ",
        "ɹ̠̹" to "ɹ̠ꟹ", "ɹ̠̹̊" to "ɹ̠̊ꟹ", "ɹ̠ʷ" to "ɹ̠ꟹ", "ɹ̠̊ʷ" to "ɹ̠̊ꟹ",
        "ʃ̹" to "ʃꟹ", "ʒ̹" to "ʒꟹ", "tʃ̹" to "tʃꟹ", "tʃʰ̹" to "tʃꟹʰ", "tʃ̹ʰ" to "tʃꟹʰ", "tʃʰꟹ" to "tʃꟹʰ", "dʒ̹" to "dʒꟹ",
        "tʃʰ̺" to "tʃ̺ʰ",
        "ȶ" to "tʲ", "ȶʰ" to "tʲʰ", "ȡ" to "dʲ", "ȵ" to "ɲ",
        "ȶɕ" to "tɕ", "ȶɕʰ" to "tɕʰ", "ȡʑ" to "dʑ", "p̪f" to "pf",
        "ʦ" to "ts", "ʦʰ" to "tsʰ", "ʣ" to "dz",
        "ʧ" to "tʃ", "ʧʰ" to "tʃʰ", "ʧꟹʰ" to "tʃꟹʰ", "ʤ" to "dʒ",
        "ʨ" to "tɕ", "ʨʰ" to "tɕʰ", "ʨ͈" to "tɕ͈", "ʥ" to "dʑ",
        "ꭧ" to "tʂ", "ꭧʰ" to "tʂʰ", "ꭦ" to "dʐ",
        "ᴇ" to "e̞",
        "m̊" to "m̥", "n̊" to "n̥", "l̊" to "l̥", "r̊" to "r̥", "ŋ̥" to "ŋ̊",
    ).entries.associate { (k, v) -> nfc(k) to nfc(v) }

    private val IPA_SPECS: Map<String, Map<String, Float>> = buildMap {
        put("sil", mapOf("is_sil" to 1f))
        // Plosives
        put("p", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_stop" to 1f))
        put("pʰ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_stop" to 1f, "aspirated" to 1f))
        put("b", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("t", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_stop" to 1f))
        put("tʰ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_stop" to 1f, "aspirated" to 1f))
        put("d", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("ʈ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_stop" to 1f))
        put("ɖ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("c", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "manner_stop" to 1f))
        put("ɟ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("ȶ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_stop" to 1f))
        put("ȡ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_stop" to 1f, "voiced" to 1f))
        put("k", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_stop" to 1f))
        put("kʰ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_stop" to 1f, "aspirated" to 1f))
        put("ɡ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("g", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("q", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_stop" to 1f))
        put("ɢ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "place_glottal" to 0.25f, "manner_stop" to 1f, "voiced" to 1f))
        put("ʡ", mapOf("is_consonant" to 1f, "place_glottal" to 1f, "manner_stop" to 1f))
        put("ʔ", mapOf("is_consonant" to 1f, "place_glottal" to 1f, "manner_stop" to 1f))
        // Affricates
        put("ts", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("tsʰ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "aspirated" to 1f))
        put("dz", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("tʃ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.6f, "place_palatal" to 0.4f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "rounded" to 0.35f))
        put("tʃʰ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.6f, "place_palatal" to 0.4f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "aspirated" to 1f, "rounded" to 0.35f))
        put("dʒ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.6f, "place_palatal" to 0.4f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f, "rounded" to 0.35f))
        put("tʂ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("tʂʰ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "aspirated" to 1f))
        put("ʈʂ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("dʐ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("ɖʐ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("tɕ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("tɕʰ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "aspirated" to 1f))
        put("dʑ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("ȶɕ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("ȶɕʰ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "aspirated" to 1f))
        put("ȡʑ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("pf", mapOf("is_consonant" to 1f, "place_labial" to 1f, "place_labiodent" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("bv", mapOf("is_consonant" to 1f, "place_labial" to 1f, "place_labiodent" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("pɸ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("bβ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("tθ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("dð", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("tɬ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "manner_lateral" to 1f))
        put("dɮ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "manner_lateral" to 1f, "voiced" to 1f))
        put("ʈꞎ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "manner_lateral" to 1f))
        put("ɖ\uD837\uDF05", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "manner_lateral" to 1f, "voiced" to 1f))
        put("cç", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("ɟʝ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("kx", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("ɡɣ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("qχ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "place_glottal" to 0.25f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("ɢʁ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "place_glottal" to 0.25f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        put("ʡħ", mapOf("is_consonant" to 1f, "place_glottal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f))
        put("ʡʕ", mapOf("is_consonant" to 1f, "place_glottal" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f))
        // Fricatives
        put("f", mapOf("is_consonant" to 1f, "place_labial" to 1f, "place_labiodent" to 1f, "manner_fric" to 1f))
        put("v", mapOf("is_consonant" to 1f, "place_labial" to 1f, "place_labiodent" to 1f, "manner_fric" to 1f, "voiced" to 1f))
        put("ɸ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_fric" to 1f))
        put("β", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_fric" to 1f, "voiced" to 1f))
        put("θ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_fric" to 1f))
        put("ð", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_fric" to 1f, "voiced" to 1f))
        put("s", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_fric" to 1f))
        put("z", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_fric" to 1f, "voiced" to 1f))
        put("ɬ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_fric" to 1f, "manner_lateral" to 1f))
        put("ɮ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_fric" to 1f, "manner_lateral" to 1f, "voiced" to 1f))
        put("ʃ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.6f, "place_palatal" to 0.4f, "manner_fric" to 1f, "rounded" to 0.35f))
        put("ʒ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.6f, "place_palatal" to 0.4f, "manner_fric" to 1f, "voiced" to 1f, "rounded" to 0.35f))
        put("ʂ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_fric" to 1f))
        put("ʐ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_fric" to 0.6f, "manner_approx" to 0.5f, "voiced" to 1f))
        put("ɕ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_fric" to 1f))
        put("ʑ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_fric" to 1f, "voiced" to 1f))
        put("ç", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "manner_fric" to 1f))
        put("ʝ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "manner_fric" to 1f, "voiced" to 1f))
        put("x", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_fric" to 1f))
        put("ɣ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_fric" to 1f, "voiced" to 1f))
        put("χ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_fric" to 1f))
        put("ʁ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "place_glottal" to 0.25f, "manner_fric" to 1f, "voiced" to 1f))
        put("ħ", mapOf("is_consonant" to 1f, "place_glottal" to 1f, "manner_fric" to 1f))
        put("ʕ", mapOf("is_consonant" to 1f, "place_glottal" to 1f, "manner_fric" to 1f, "voiced" to 1f))
        put("ʜ", mapOf("is_consonant" to 1f, "place_glottal" to 1f, "manner_fric" to 1f))
        put("ʢ", mapOf("is_consonant" to 1f, "place_glottal" to 1f, "manner_fric" to 0.7f, "manner_tap_trill" to 0.7f, "voiced" to 1f))
        put("h", mapOf("is_consonant" to 1f, "place_glottal" to 1f, "manner_fric" to 1f))
        put("ɦ", mapOf("is_consonant" to 1f, "place_glottal" to 1f, "manner_fric" to 1f, "voiced" to 1f))
        put("ʍ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "place_velar" to 0.8f, "manner_fric" to 0.8f, "manner_approx" to 0.4f, "rounded" to 1f))
        put("ɧ", mapOf("is_consonant" to 1f, "place_coronal" to 0.7f, "place_palatal" to 0.5f, "place_velar" to 1f, "manner_fric" to 1f))
        // Nasals
        put("m", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_nasal" to 1f, "voiced" to 1f))
        put("m̩", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_nasal" to 1f, "voiced" to 1f))
        put("ɱ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "place_labiodent" to 1f, "manner_nasal" to 1f, "voiced" to 1f))
        put("n", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_nasal" to 1f, "voiced" to 1f))
        put("n̩", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_nasal" to 1f, "voiced" to 1f))
        put("ɳ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_nasal" to 1f, "voiced" to 1f))
        put("ɲ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "manner_nasal" to 1f, "voiced" to 1f))
        put("ȵ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_nasal" to 1f, "voiced" to 1f))
        put("ŋ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_nasal" to 1f, "voiced" to 1f))
        put("ŋ̩", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_nasal" to 1f, "voiced" to 1f))
        put("ɴ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "place_glottal" to 0.25f, "manner_nasal" to 1f, "voiced" to 1f))
        put("ɾ̃", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_nasal" to 0.7f, "manner_tap_trill" to 1f, "voiced" to 1f))
        // Liquids, taps, trills, approximants
        put("l", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_lateral" to 1f, "manner_approx" to 0.5f, "voiced" to 1f))
        put("l̩", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_lateral" to 1f, "manner_approx" to 0.5f, "voiced" to 1f))
        put("ɫ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_velar" to 0.6f, "manner_lateral" to 1f, "manner_approx" to 0.5f, "voiced" to 1f))
        put("ɭ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_lateral" to 1f, "manner_approx" to 0.5f, "voiced" to 1f))
        put("ʎ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "manner_lateral" to 1f, "manner_approx" to 0.5f, "voiced" to 1f))
        put("ʟ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_lateral" to 1f, "manner_approx" to 0.5f, "voiced" to 1f))
        put("ʋ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "place_labiodent" to 1f, "manner_approx" to 1f, "voiced" to 1f))
        put("ɹ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.8f, "manner_approx" to 1f, "voiced" to 1f, "rounded" to 0.3f))
        put("ɻ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_approx" to 1f, "voiced" to 1f))
        put("ⱱ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "place_labiodent" to 1f, "manner_tap_trill" to 1f, "voiced" to 1f))
        put("ɾ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_tap_trill" to 1f, "voiced" to 1f))
        put("ɽ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_tap_trill" to 1f, "voiced" to 1f))
        put("ɺ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_lateral" to 1f, "manner_tap_trill" to 1f, "voiced" to 1f))
        put("ʙ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_tap_trill" to 1f, "voiced" to 1f))
        put("r", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_tap_trill" to 1f, "voiced" to 1f))
        put("ʀ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "place_glottal" to 0.25f, "manner_tap_trill" to 1f, "voiced" to 1f))
        put("j", mapOf("is_consonant" to 0.5f, "is_vowel" to 0.5f, "place_palatal" to 1f, "manner_approx" to 1f, "voiced" to 1f, "vowel_height" to 1f, "vowel_backness" to 0f))
        put("ɰ", mapOf("is_consonant" to 0.5f, "is_vowel" to 0.5f, "place_velar" to 1f, "manner_approx" to 1f, "voiced" to 1f, "vowel_height" to 1f, "vowel_backness" to 1f))
        put("w", mapOf("is_consonant" to 0.5f, "is_vowel" to 0.5f, "place_labial" to 1f, "place_velar" to 0.8f, "manner_approx" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 1f, "vowel_backness" to 1f))
        put("ɥ", mapOf("is_consonant" to 0.5f, "is_vowel" to 0.5f, "place_labial" to 1f, "place_palatal" to 0.8f, "manner_approx" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 1f, "vowel_backness" to 0f))
        // Non-pulmonic
        put("ɓ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("ɗ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("ᶑ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("ʄ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("ɠ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "manner_stop" to 1f, "voiced" to 1f))
        put("ʛ", mapOf("is_consonant" to 1f, "place_velar" to 1f, "place_glottal" to 0.25f, "manner_stop" to 1f, "voiced" to 1f))
        put("ʘ", mapOf("is_consonant" to 1f, "place_labial" to 1f, "place_velar" to 0.8f, "manner_stop" to 1f))
        put("ǀ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_velar" to 0.8f, "manner_stop" to 1f))
        put("ǃ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.5f, "place_velar" to 0.8f, "manner_stop" to 1f))
        put("ǂ", mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "place_velar" to 0.8f, "manner_stop" to 1f))
        put("ǁ", mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_velar" to 0.8f, "manner_stop" to 1f, "manner_lateral" to 1f))
        // Vowels & diphthongs
        put("i", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 1f, "vowel_backness" to 0f))
        put("ɪ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.82f, "vowel_backness" to 0.15f))
        put("ɨ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.92f, "vowel_backness" to 0.5f))
        put("y", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 1f, "vowel_backness" to 0.05f))
        put("ʏ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 0.9f, "vowel_height" to 0.82f, "vowel_backness" to 0.18f))
        put("ʉ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 0.95f, "vowel_backness" to 0.55f))
        put("u", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 1f, "vowel_backness" to 1f))
        put("ʊ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 0.85f, "vowel_height" to 0.82f, "vowel_backness" to 0.85f))
        put("ɯ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.95f, "vowel_backness" to 1f))
        put("e", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.68f, "vowel_backness" to 0.08f))
        put("ᴇ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.52f, "vowel_backness" to 0.10f))
        put("ø", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 0.68f, "vowel_backness" to 0.12f))
        put("ɘ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.66f, "vowel_backness" to 0.50f))
        put("ɵ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 0.66f, "vowel_backness" to 0.50f))
        put("ɤ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.62f, "vowel_backness" to 0.92f))
        put("o", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 0.65f, "vowel_backness" to 0.95f))
        put("ə", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.50f, "vowel_backness" to 0.50f))
        put("ə̥", mapOf("is_vowel" to 1f, "voiced" to 0.2f, "vowel_height" to 0.50f, "vowel_backness" to 0.50f))
        put("ɚ", mapOf("is_vowel" to 1f, "voiced" to 1f, "place_retroflex" to 0.85f, "vowel_height" to 0.52f, "vowel_backness" to 0.55f))
        put("ɝ", mapOf("is_vowel" to 1f, "voiced" to 1f, "place_retroflex" to 0.95f, "vowel_height" to 0.55f, "vowel_backness" to 0.55f))
        put("ɛ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.36f, "vowel_backness" to 0.12f))
        put("œ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 0.36f, "vowel_backness" to 0.16f))
        put("ɜ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.36f, "vowel_backness" to 0.50f))
        put("ɞ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 0.36f, "vowel_backness" to 0.50f))
        put("ʌ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.35f, "vowel_backness" to 0.72f))
        put("ɔ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 0.9f, "vowel_height" to 0.35f, "vowel_backness" to 0.95f))
        put("æ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.16f, "vowel_backness" to 0.14f))
        put("a", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.05f, "vowel_backness" to 0.25f))
        put("ᴀ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.05f, "vowel_backness" to 0.58f))
        put("ɶ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 1f, "vowel_height" to 0.05f, "vowel_backness" to 0.10f))
        put("ɐ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.18f, "vowel_backness" to 0.50f))
        put("ɑ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.05f, "vowel_backness" to 0.92f))
        put("ɒ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 0.8f, "vowel_height" to 0.05f, "vowel_backness" to 0.95f))
        put("ɿ", mapOf("is_vowel" to 1f, "voiced" to 1f, "place_coronal" to 0.85f, "vowel_height" to 0.92f, "vowel_backness" to 0.25f))
        put("ʅ", mapOf("is_vowel" to 1f, "voiced" to 1f, "place_coronal" to 0.85f, "place_retroflex" to 1f, "vowel_height" to 0.88f, "vowel_backness" to 0.45f))
        put("ʮ", mapOf("is_vowel" to 1f, "voiced" to 1f, "place_coronal" to 0.85f, "rounded" to 1f, "vowel_height" to 0.92f, "vowel_backness" to 0.25f))
        put("ʯ", mapOf("is_vowel" to 1f, "voiced" to 1f, "place_coronal" to 0.85f, "place_retroflex" to 1f, "rounded" to 1f, "vowel_height" to 0.88f, "vowel_backness" to 0.45f))
        put("eɪ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.72f, "vowel_backness" to 0.10f))
        put("aɪ", mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.32f, "vowel_backness" to 0.25f))
        put("ɔɪ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 0.65f, "vowel_height" to 0.50f, "vowel_backness" to 0.65f))
        put("aʊ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 0.65f, "vowel_height" to 0.32f, "vowel_backness" to 0.72f))
        put("oʊ", mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 0.95f, "vowel_height" to 0.72f, "vowel_backness" to 0.92f))
    }

    private val EXTRA_32_SPECS: Map<String, Map<String, Float>> = buildMap {
        fun add(sym: String, k: String, v: Float) {
            val prev = get(sym)
            put(sym, if (prev == null) mapOf(k to v) else prev + (k to v))
        }
        for (s in listOf("s", "z", "ʃ", "ʒ", "ʂ", "ʐ", "ɕ", "ʑ", "ts", "tsʰ", "dz", "tʃ", "tʃʰ", "dʒ", "tʂ", "tʂʰ", "ʈʂ", "ʈʂʰ", "dʐ", "ɖʐ", "tɕ", "tɕʰ", "dʑ", "ȶɕ", "ȶɕʰ", "ȡʑ")) {
            add(s, "manner_sibilant", 1f)
        }
        for (s in listOf("θ", "ð", "tθ", "dð")) add(s, "place_dental", 1f)
        for (s in listOf("q", "ɢ", "ɴ", "ʀ", "χ", "ʁ", "ʛ", "qχ", "ɢʁ")) add(s, "place_uvular", 1f)
        for (s in listOf("ħ", "ʕ", "ʜ", "ʢ", "ʡ", "ʡħ", "ʡʕ")) add(s, "place_pharyngeal", 1f)
        for (s in listOf("ɹ̩", "ɻ̩", "ɿ", "ʅ", "ʮ", "ʯ", "z̩", "z̍", "ʐ̩", "ʐ̍", "l̩", "l̍", "ɫ̩", "m̩", "m̍", "n̩", "n̍", "ŋ̩", "ŋ̍")) add(s, "is_syllabic", 1f)
        add("ɦ", "phonation_breathy", 1f)
        add("h", "phonation_breathy", 0.6f)
        for (s in listOf("ʔ", "ʡ")) add(s, "phonation_creaky", 1f)
        for (s in listOf("ɓ", "ɗ", "ᶑ", "ʄ", "ɠ", "ʛ")) add(s, "airstream_glottalic", -1f)
        for (s in listOf("ʘ", "ǀ", "ǃ", "ǂ", "ǁ")) add(s, "airstream_velaric", 1f)
    }

    private val OVERRIDE_32_SPECS: Map<String, Map<String, Float>> = mapOf(
        "ʃ" to mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.6f, "place_palatal" to 0.4f, "manner_fric" to 1f, "manner_sibilant" to 1f),
        "ʒ" to mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.6f, "place_palatal" to 0.4f, "manner_fric" to 1f, "voiced" to 1f, "manner_sibilant" to 1f),
        "tʃ" to mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.6f, "place_palatal" to 0.4f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "manner_sibilant" to 1f),
        "tʃʰ" to mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.6f, "place_palatal" to 0.4f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "aspirated" to 1f, "manner_sibilant" to 1f),
        "dʒ" to mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 0.6f, "place_palatal" to 0.4f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f, "manner_sibilant" to 1f),
        "ʈʂʰ" to mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "aspirated" to 1f, "manner_sibilant" to 1f),
        "ȶ" to mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_stop" to 1f),
        "ȡ" to mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_stop" to 1f, "voiced" to 1f),
        "ȵ" to mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_nasal" to 1f, "voiced" to 1f),
        "ȶɕ" to mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "manner_sibilant" to 1f),
        "ȡʑ" to mapOf("is_consonant" to 1f, "place_palatal" to 1f, "place_coronal" to 0.5f, "manner_affric" to 1f, "manner_stop" to 0.5f, "manner_fric" to 0.5f, "voiced" to 1f, "manner_sibilant" to 1f),
        "ʐ" to mapOf("is_consonant" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_fric" to 1f, "voiced" to 1f, "manner_sibilant" to 1f),
        "ɹ" to mapOf("is_consonant" to 1f, "place_coronal" to 1f, "manner_approx" to 1f, "voiced" to 1f),
        "ä" to mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.05f, "vowel_backness" to 0.50f),
        "a\u0308" to mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.05f, "vowel_backness" to 0.50f),
        "ᴀ" to mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.05f, "vowel_backness" to 0.50f),
        "ᴇ" to mapOf("is_vowel" to 1f, "voiced" to 1f, "vowel_height" to 0.52f, "vowel_backness" to 0.10f),
        "ɹ̩" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "manner_approx" to 1f, "vowel_height" to 0.92f, "vowel_backness" to 0.25f, "is_syllabic" to 1f),
        "ɹ̍" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "manner_approx" to 1f, "vowel_height" to 0.92f, "vowel_backness" to 0.25f, "is_syllabic" to 1f),
        "ɹ̟̍" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "manner_approx" to 1f, "vowel_height" to 0.92f, "vowel_backness" to 0.25f, "is_syllabic" to 1f),
        "ɻ̩" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_approx" to 1f, "vowel_height" to 0.88f, "vowel_backness" to 0.45f, "is_syllabic" to 1f),
        "ɻ̍" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_approx" to 1f, "vowel_height" to 0.88f, "vowel_backness" to 0.45f, "is_syllabic" to 1f),
        "ɿ" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "manner_approx" to 1f, "vowel_height" to 0.92f, "vowel_backness" to 0.25f, "is_syllabic" to 1f),
        "z\u0329" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "manner_approx" to 1f, "vowel_height" to 0.92f, "vowel_backness" to 0.25f, "is_syllabic" to 1f),
        "z\u030d" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "manner_approx" to 1f, "vowel_height" to 0.92f, "vowel_backness" to 0.25f, "is_syllabic" to 1f),
        "ʅ" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_approx" to 1f, "vowel_height" to 0.88f, "vowel_backness" to 0.45f, "is_syllabic" to 1f),
        "ʐ\u0329" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_approx" to 1f, "vowel_height" to 0.88f, "vowel_backness" to 0.45f, "is_syllabic" to 1f),
        "ʐ\u030d" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_approx" to 1f, "vowel_height" to 0.88f, "vowel_backness" to 0.45f, "is_syllabic" to 1f),
        "ʮ" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "manner_approx" to 1f, "rounded" to 1f, "vowel_height" to 0.92f, "vowel_backness" to 0.25f, "is_syllabic" to 1f),
        "ʯ" to mapOf("is_vowel" to 0.5f, "is_consonant" to 1f, "voiced" to 1f, "place_coronal" to 1f, "place_retroflex" to 1f, "manner_approx" to 1f, "rounded" to 1f, "vowel_height" to 0.88f, "vowel_backness" to 0.45f, "is_syllabic" to 1f),
        "ɑʊ" to mapOf("is_vowel" to 1f, "voiced" to 1f, "rounded" to 0.65f, "vowel_height" to 0.30f, "vowel_backness" to 0.88f),
    )

    private val AFFRICATE_LIGATURE_MAP: Map<String, String> = mapOf(
        "ʦ" to "ts",
        "ʣ" to "dz",
        "ʧ" to "tʃ",
        "ʤ" to "dʒ",
        "ʨ" to "tɕ",
        "ʥ" to "dʑ",
        "ꭧ" to "tʂ",
        "ꭦ" to "dʐ",
    )
    private val AFFRICATE_STOPS: Set<String> = setOf(
        "p", "b", "t", "d", "ʈ", "ɖ", "ȶ", "ȡ", "c", "ɟ", "k", "ɡ", "q", "ɢ", "ʡ",
    )
    private val AFFRICATE_FRICATIVES: Set<String> = setOf(
        "ɸ", "β", "f", "v", "θ", "ð", "s", "z", "ʃ", "ʒ", "ʂ", "ʐ", "ɕ", "ʑ",
        "ç", "ʝ", "x", "ɣ", "χ", "ʁ", "ħ", "ʕ", "ʜ", "ʢ", "h", "ɦ", "ɬ", "ɮ",
        "ꞎ", "\uD837\uDF05",
    )
    private val AFFRICATE_PLACE_MARKS: Set<Char> = setOf('\u031f', '\u0320', '\u032a', '\u033c', '\u0346', '\u0347')

    private data class AffricateCanonRule(val prefix: String, val canon: String, val guardPlaceTail: Boolean)

    private val AFFRICATE_CANON_PREFIX_RULES: List<AffricateCanonRule> = listOf(
        // Alveolo-palatal (in-vocab M33 `tɕ` / `dʑ`)
        AffricateCanonRule("ȶɕ", "tɕ", false),
        AffricateCanonRule("t\u0320ɕ", "tɕ", false),
        AffricateCanonRule("c\u031fɕ", "tɕ", false),
        AffricateCanonRule("ȡʑ", "dʑ", false),
        AffricateCanonRule("d\u0320ʑ", "dʑ", false),
        AffricateCanonRule("ɟ\u031fʑ", "dʑ", false),
        // Retroflex (in-vocab M33 `tʂ` / `dʐ`)
        AffricateCanonRule("ʈʂ", "tʂ", false),
        AffricateCanonRule("t\u0320ʂ", "tʂ", false),
        AffricateCanonRule("ɖʐ", "dʐ", false),
        AffricateCanonRule("d\u0320ʐ", "dʐ", false),
        // Postalveolar (in-vocab M33 `tʃ` / `dʒ`)
        AffricateCanonRule("t\u0320ʃ", "tʃ", false),
        AffricateCanonRule("d\u0320ʒ", "dʒ", false),
        // Labiodental (voiceless -> in-vocab M33 `pf`; voiced -> OOV dyn-bank canonical `b̪v`)
        AffricateCanonRule("p\u032af\u032a", "pf", false),
        AffricateCanonRule("p\u032af", "pf", false),
        AffricateCanonRule("pf\u032a", "pf", false),
        AffricateCanonRule("b\u032av\u032a", "b\u032av", false),
        AffricateCanonRule("b\u032av", "b\u032av", false),
        AffricateCanonRule("bv\u032a", "b\u032av", false),
        AffricateCanonRule("bv", "b\u032av", true),
        // Dental non-sibilant (OOV dyn-bank canonical `t̪θ` / `d̪ð`)
        AffricateCanonRule("t\u032aθ\u032a", "t\u032aθ", false),
        AffricateCanonRule("t\u032aθ", "t\u032aθ", false),
        AffricateCanonRule("tθ\u032a", "t\u032aθ", false),
        AffricateCanonRule("tθ", "t\u032aθ", true),
        AffricateCanonRule("d\u032að\u032a", "d\u032að", false),
        AffricateCanonRule("d\u032að", "d\u032að", false),
        AffricateCanonRule("dð\u032a", "d\u032að", false),
        AffricateCanonRule("dð", "d\u032að", true),
        // Dental sibilant (`t̪s̪` / `d̪z̪`)
        AffricateCanonRule("t\u032as\u032a", "t\u032as\u032a", false),
        AffricateCanonRule("t\u032as", "t\u032as\u032a", true),
        AffricateCanonRule("ts\u032a", "t\u032as\u032a", true),
        AffricateCanonRule("d\u032az\u032a", "d\u032az\u032a", false),
        AffricateCanonRule("d\u032az", "d\u032az\u032a", true),
        AffricateCanonRule("dz\u032a", "d\u032az\u032a", true),
        // Retracted alveolar (`t̠s̠` / `d̠z̠`)
        AffricateCanonRule("t\u0320s\u0320", "t\u0320s\u0320", false),
        AffricateCanonRule("t\u0320s", "t\u0320s\u0320", true),
        AffricateCanonRule("ts\u0320", "t\u0320s\u0320", true),
        AffricateCanonRule("d\u0320z\u0320", "d\u0320z\u0320", false),
        AffricateCanonRule("d\u0320z", "d\u0320z\u0320", true),
        AffricateCanonRule("dz\u0320", "d\u0320z\u0320", true),
        // Alveolar (`t͇s͇` / `d͇z͇`)
        AffricateCanonRule("t\u0347s\u0347", "t\u0347s\u0347", false),
        AffricateCanonRule("t\u0347s", "t\u0347s\u0347", true),
        AffricateCanonRule("ts\u0347", "t\u0347s\u0347", true),
        AffricateCanonRule("d\u0347z\u0347", "d\u0347z\u0347", false),
        AffricateCanonRule("d\u0347z", "d\u0347z\u0347", true),
        AffricateCanonRule("dz\u0347", "d\u0347z\u0347", true),
        // Dentolabial (`p͆f͆` / `b͆v͆`)
        AffricateCanonRule("p\u0346f\u0346", "p\u0346f\u0346", false),
        AffricateCanonRule("p\u0346f", "p\u0346f\u0346", true),
        AffricateCanonRule("pf\u0346", "p\u0346f\u0346", true),
        AffricateCanonRule("b\u0346v\u0346", "b\u0346v\u0346", false),
        AffricateCanonRule("b\u0346v", "b\u0346v\u0346", true),
        AffricateCanonRule("bv\u0346", "b\u0346v\u0346", true),
        // Linguolabial (`t̼θ̼` / `d̼ð̼`)
        AffricateCanonRule("t\u033cθ\u033c", "t\u033cθ\u033c", false),
        AffricateCanonRule("t\u033cθ", "t\u033cθ\u033c", true),
        AffricateCanonRule("tθ\u033c", "t\u033cθ\u033c", true),
        AffricateCanonRule("d\u033cð\u033c", "d\u033cð\u033c", false),
        AffricateCanonRule("d\u033cð", "d\u033cð\u033c", true),
        AffricateCanonRule("dð\u033c", "d\u033cð\u033c", true),
        // Retroflex lateral affricates
        AffricateCanonRule("tꞎ", "ʈꞎ", false),
        AffricateCanonRule("d\uD837\uDF05", "ɖ\uD837\uDF05", false),
    )

    fun nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)

    fun stripIpaToneMarks(sym: String): String {
        var s = sym.trim()
        if (s.isEmpty()) return ""
        val hasCedilla = s.contains('ç')
        if (hasCedilla) s = s.replace("ç", "\uE000")
        s = Normalizer.normalize(s, Normalizer.Form.NFD)
        s = SUPRASEGMENTAL_TONE_MARKS_RE.replace(s, "")
        if (hasCedilla) s = s.replace("\uE000", "ç")
        return Normalizer.normalize(s, Normalizer.Form.NFC)
    }

    fun canonicalizeIpaInput(sym: String): String {
        var s = sym.trim()
        if (s.isEmpty()) return ""
        for ((k, v) in PRECOMPOSED_IPA_MAP) {
            if (s.contains(k)) s = s.replace(k, v)
        }
        for ((lig, exp) in AFFRICATE_LIGATURE_MAP) {
            if (s.contains(lig)) s = s.replace(lig, exp)
        }
        val hasCedilla = s.contains('ç')
        if (hasCedilla) s = s.replace("ç", "\uE000")
        s = Normalizer.normalize(s, Normalizer.Form.NFD)
        s = SUPRASEGMENTAL_TONE_MARKS_RE.replace(s, "")
        if (hasCedilla) s = s.replace("\uE000", "ç")
        for ((k, v) in SPACING_DIACRITIC_EQUIV) {
            if (s.contains(k)) s = s.replace(k, v)
        }
        return s
    }

    fun decomposePrecomposedIpa(sym: String): String = canonicalizeIpaInput(sym)

    fun activeArticulatoryDiacritics(symbol: String): Set<Char> {
        val base = stripIpaDiacritics(symbol)
        if (base.isEmpty() || base == symbol) return emptySet()
        val ignored = computeIgnoredDiacritics(symbol)
        val out = LinkedHashSet<Char>()
        for (ch in extractDiacriticList(symbol)) {
            if (ch in ARTICULATORY_DIACRITICS && ch !in ignored) out.add(ch)
        }
        return out
    }

    /**
     * Returns M33 tract20 indices controlled by active orthogonal secondary diacritics
     * (including native TRX/TRY/LH dims 17..19 for non-primary-pharyngeal symbols).
     */
    fun m33SecondaryDiacriticDims(activeDiacs: Set<Char>, features32: FloatArray): IntArray {
        if (activeDiacs.isEmpty()) return IntArray(0)
        val dims = LinkedHashSet<Int>()
        val isPrimaryLabial = (features32.getOrElse(3) { 0f } >= 0.8f) || (features32.getOrElse(4) { 0f } >= 0.5f)
        val isPrimaryPalatal = features32.getOrElse(7) { 0f } >= 0.8f
        val isPrimaryVelar = features32.getOrElse(8) { 0f } >= 0.8f
        val isPrimaryPhar = (features32.getOrElse(25) { 0f } >= 0.5f) || (features32.getOrElse(9) { 0f } >= 0.5f)
        if ('ʷ' in activeDiacs || 'ꟹ' in activeDiacs || 'ᵝ' in activeDiacs || 'ᶣ' in activeDiacs || '\u0339' in activeDiacs || '\u031c' in activeDiacs) {
            dims.add(4)
            if (!isPrimaryLabial) dims.add(5)
        }
        if (('ʲ' in activeDiacs || 'ᶨ' in activeDiacs || 'ᶣ' in activeDiacs) && !isPrimaryPalatal) {
            dims.add(12); dims.add(13)
            if (!isPrimaryVelar) { dims.add(8); dims.add(9) }
        }
        if ('ᶤ' in activeDiacs) {
            dims.add(8); dims.add(9); dims.add(12); dims.add(13)
        }
        if (('ˠ' in activeDiacs || '\u0334' in activeDiacs || 'ᵚ' in activeDiacs) && !isPrimaryVelar) {
            dims.add(8); dims.add(9)
            if ('\u0334' in activeDiacs) dims.add(0)
        }
        if ('ˤ' in activeDiacs || 'ˁ' in activeDiacs || 'ʶ' in activeDiacs || '\u0318' in activeDiacs || '\u0319' in activeDiacs) {
            dims.add(0); dims.add(1)
            if (!isPrimaryVelar && !isPrimaryPalatal) { dims.add(8); dims.add(9) }
        }
        if (!isPrimaryPhar && ('ˤ' in activeDiacs || 'ˁ' in activeDiacs || 'ʶ' in activeDiacs || '\u0318' in activeDiacs || '\u0319' in activeDiacs || '\u0334' in activeDiacs)) {
            dims.add(17); dims.add(18); dims.add(19)
        }
        if ('\u0303' in activeDiacs || 'ⁿ' in activeDiacs) {
            dims.add(6); dims.add(7)
        }
        if ('ˡ' in activeDiacs) {
            dims.add(15); dims.add(16)
        }
        return dims.sorted().toIntArray()
    }

    fun canonicalizeAffricateIpa(sym: String): String {
        val raw = sym.trim()
        if (raw.isEmpty() || raw.lowercase() in setOf("sil", "sp", "pau", "<blank>")) return sym
        var changed = AFFRICATE_LIGATURE_MAP.keys.any { raw.contains(it) }
        var sWork = canonicalizeIpaInput(raw)

        if (containsTie(sWork)) {
            val parts = splitTieLimbs(sWork)
            if (parts.size == 2) {
                val b1 = parts[0].filter { it !in DIACRITIC_CHARS }
                val b2 = parts[1].filter { it !in DIACRITIC_CHARS }
                if (b1 in AFFRICATE_STOPS && b2 in AFFRICATE_FRICATIVES) {
                    val oppositePlace = (sWorkPartsHaveOppositePlace(parts[0], parts[1]))
                    if (!oppositePlace) {
                        sWork = parts[0] + parts[1]
                        changed = true
                    } else {
                        return if (changed) nfc(sWork) else sym
                    }
                } else {
                    return if (changed) nfc(sWork) else sym
                }
            } else {
                return if (changed) nfc(sWork) else sym
            }
        }

        if (raw.contains('g') && sWork.startsWith("ɡɣ")) {
            changed = true
        }

        for (rule in AFFRICATE_CANON_PREFIX_RULES) {
            if (!sWork.startsWith(rule.prefix)) continue
            val rest = sWork.substring(rule.prefix.length)
            if (rule.guardPlaceTail && rest.isNotEmpty() && rest[0] in AFFRICATE_PLACE_MARKS) continue
            if (rule.prefix != rule.canon) {
                sWork = rule.canon + rest
                changed = true
            }
            break
        }
        return if (changed) nfc(sWork) else sym
    }

    private fun sWorkPartsHaveOppositePlace(p0: String, p1: String): Boolean =
        (p0.contains('\u031f') && p1.contains('\u0320')) ||
            (p0.contains('\u0320') && p1.contains('\u031f')) ||
            (p0.contains('\u033a') && p1.contains('\u033b')) ||
            (p0.contains('\u033b') && p1.contains('\u033a')) ||
            (p0.contains('\u0318') && p1.contains('\u0319')) ||
            (p0.contains('\u0319') && p1.contains('\u0318'))

    private val REPEATED_ASP_RE = Regex("ʰ{2,}")
    private val REPEATED_BREATHY_ASP_RE = Regex("ʱ{2,}")

    fun foldRepeatedAspiration(sym: String): String =
        REPEATED_BREATHY_ASP_RE.replace(REPEATED_ASP_RE.replace(sym, "ʰ"), "ʱ")

    fun canonicalizeIpaLookup(sym: String): String {
        val cleaned = foldRepeatedAspiration(stripIpaToneMarks(sym))
        if (cleaned.isEmpty()) return ""
        val s1 = canonicalizeAffricateIpa(cleaned)
        val s2 = resolveVoicingCounterpart(s1)
        return canonicalizeAffricateIpa(s2)
    }

    fun cleanTiesAndLength(sym: String): String =
        sym.replace("ː", "").replace("ˑ", "").replace("͡", "").replace("͜", "")
            .replace("ˈ", "").replace("ˌ", "")

    fun nfd(sym: String): String = Normalizer.normalize(sym, Normalizer.Form.NFD)

    fun extractDiacriticList(sym: String): List<Char> {
        val canon = canonicalizeIpaInput(sym)
        return buildList(canon.length) {
            for (ch in canon) {
                if (ch in DIACRITIC_CHARS) add(ch)
            }
        }
    }

    fun cleanM33LookupKey(sRaw: String): String {
        if (sRaw.isEmpty()) return ""
        val hasCedilla = sRaw.contains('ç')
        val guarded = if (hasCedilla) sRaw.replace("ç", "\uE000") else sRaw
        val nfd = Normalizer.normalize(guarded, Normalizer.Form.NFD)
        val out = buildString(nfd.length) {
            for (ch in nfd) {
                when (ch) {
                    '˔' -> append('\u031d')
                    '˕' -> append('\u031e')
                    '˖' -> append('\u031f')
                    '˗' -> append('\u0320')
                    '˒' -> append('\u0339')
                    '˓' -> append('\u031c')
                    '\u0357' -> append('\u0339')
                    '\u0351' -> append('\u031c')
                    '˚' -> append('\u0325')
                    'ˬ' -> append('\u032c')
                    '˘', '\u0306', '͡', '͜', '͢', 'ː', 'ˑ', 'ˈ', 'ˌ',
                    '\u0300', '\u0301', '\u0302', '\u0304', '\u030b', '\u030c', '\u030f',
                    in '\u1dc4'..'\u1dc9',
                    in '\u02e5'..'\u02e9',
                    in '\ua712'..'\ua716',
                    '\u2070', '\u00b9', '\u00b2', '\u00b3', '\u2074', '\u2075',
                    '\ua71b', '\ua71c', '\u2197', '\u2198' -> Unit
                    else -> append(ch)
                }
            }
        }
        val restored = if (hasCedilla) out.replace("\uE000", "ç") else out
        return Normalizer.normalize(restored, Normalizer.Form.NFC)
    }

    fun stripIgnoredDiacriticsNfc(sClean: String, ignored: Set<Char>): String {
        if (ignored.isEmpty()) return sClean
        val hasCedilla = sClean.contains('ç')
        val guarded = if (hasCedilla) sClean.replace("ç", "\uE000") else sClean
        val nfd = Normalizer.normalize(guarded, Normalizer.Form.NFD)
        val kept = buildString(nfd.length) {
            for (ch in nfd) {
                if (ch !in ignored) append(ch)
            }
        }
        val restored = if (hasCedilla) kept.replace("\uE000", "ç") else kept
        return cleanM33LookupKey(restored)
    }

    fun needsM33RecomposePin(symbol: String): Boolean {
        val sRaw = canonicalizeIpaLookup(symbol.trim())
        if (sRaw.isEmpty()) return false
        val sClean = cleanM33LookupKey(sRaw)
        val aliased = M33_LOOKUP_ALIASES[sClean] ?: ""
        return (sClean in M33_RECOMPOSE_FROM_BASE) || (aliased in M33_RECOMPOSE_FROM_BASE)
    }

    fun stripIpaDiacritics(sym: String): String {
        val cleaned = cleanTiesAndLength(canonicalizeIpaInput(sym))
        return buildString(cleaned.length) {
            for (ch in cleaned) {
                if (ch !in DIACRITIC_CHARS) append(ch)
            }
        }
    }

    fun hasPhonationDiacritics(symbol: String): Boolean {
        val sRaw = canonicalizeIpaLookup(symbol.trim())
        if (sRaw.isEmpty()) return false
        val s = Normalizer.normalize(sRaw, Normalizer.Form.NFD)
        if (!s.any { it in PHONATION_DIACRITICS_NFD } && !s.contains('ʰ')) return false
        val ignored = computeIgnoredDiacritics(s)
        if (s.any { it in PHONATION_DIACRITICS_NFD && it !in ignored }) return true
        if (s.contains('ʰ') && 'ʰ' !in ignored) {
            val base = stripIpaDiacritics(canonicalizeIpaInput(s))
            val info = classifyIpaForDiacritics(base)
            if (info.voiced && info.isPlosiveOrAffric) return true
        }
        return false
    }

    fun isVowelOrSyllabic(ph: String): Boolean {
        if (ph.isEmpty()) return false
        val nfd = Normalizer.normalize(ph, Normalizer.Form.NFD)
        return nfd.any { it in VOWEL_CHARS || it == '\u0329' || it == '\u030d' }
    }

    private fun containsTie(s: String): Boolean = s.contains('͡') || s.contains('͜')

    private fun splitTieLimbs(s: String): List<String> =
        s.split('͡', '͜').map { it.trim() }.filter { it.isNotEmpty() }

    private fun lookupBaseSpec(sym: String, for32: Boolean): Map<String, Float>? {
        if (for32) {
            OVERRIDE_32_SPECS[sym]?.let { return it }
        }
        val base = IPA_SPECS[sym] ?: return null
        if (!for32) return base
        val extra = EXTRA_32_SPECS[sym] ?: return base
        return base + extra
    }

    data class IpaClassInfo(
        val kind: String,
        val primaryPlace: String,
        val manner: String,
        val voiced: Boolean,
        val isStop: Boolean,
        val isPlosiveOrAffric: Boolean,
        val isObstruent: Boolean,
        val isNasal: Boolean,
        val isLateral: Boolean,
        val isSonorant: Boolean,
        val isGlottalStop: Boolean,
        val isNonPulmonic: Boolean,
    )

    fun validateIpaDiacriticsBase(sym: String): Pair<String, Set<Char>> {
        val s = canonicalizeIpaInput(canonicalizeAffricateIpa(sym))
        val base = stripIpaDiacritics(s)
        val ignored = computeIgnoredDiacritics(sym)
        return base to ignored
    }

    fun classifyIpaForDiacritics(baseSym: String): IpaClassInfo {
        val b = baseSym.trim()
        if (b.isEmpty() || b == "sil" || b == "sp" || b == "pau") {
            return IpaClassInfo("sil", "none", "sil", false, false, false, false, false, false, false, false, false)
        }
        val spec = resolveIpaSpec(b, for32 = false, validate = false) ?: emptyMap()
        val isVowel = (spec["is_vowel"] ?: 0f) >= 0.5f && (spec["is_consonant"] ?: 0f) < 0.5f
        val isStop = (spec["manner_stop"] ?: 0f) >= 0.5f
        val isAffric = (spec["manner_affric"] ?: 0f) >= 0.5f
        val isFric = (spec["manner_fric"] ?: 0f) >= 0.5f
        val isNasal = (spec["manner_nasal"] ?: 0f) >= 0.5f
        val isLat = (spec["manner_lateral"] ?: 0f) >= 0.5f
        val isApprox = (spec["manner_approx"] ?: 0f) >= 0.5f
        val isTap = (spec["manner_tap_trill"] ?: 0f) >= 0.5f
        val isVoiced = (spec["voiced"] ?: 0f) >= 0.5f

        val place: String
        val manner: String
        if (isVowel) {
            place = "vowel"
            manner = "vowel"
        } else {
            place = when {
                b in GLOTTAL_BASES -> "glottal"
                b in PHARYNGEAL_BASES -> "pharyngeal"
                b in UVULAR_BASES -> "uvular"
                b in BILABIAL_BASES -> "bilabial"
                b in LABIODENTAL_BASES -> "labiodental"
                b in ALVEOLOPALATAL_BASES -> "alveolopalatal"
                b in PALATAL_BASES -> "palatal"
                b in VELAR_BASES -> "velar"
                (spec["place_retroflex"] ?: 0f) >= 0.5f -> "retroflex"
                (spec["place_coronal"] ?: 0f) >= 0.5f -> "coronal"
                (spec["place_palatal"] ?: 0f) >= 0.5f -> "palatal"
                (spec["place_velar"] ?: 0f) >= 0.5f -> "velar"
                (spec["place_labiodent"] ?: 0f) >= 0.5f -> "labiodental"
                (spec["place_labial"] ?: 0f) >= 0.5f -> "bilabial"
                (spec["place_glottal"] ?: 0f) >= 0.5f -> "glottal"
                else -> "unknown"
            }
            manner = when {
                b in NON_PULMONIC_BASES -> if (b in setOf("ʘ", "ǀ", "ǃ", "ǂ", "ǁ")) "click" else "implosive"
                isAffric -> "affricate"
                isStop -> "plosive"
                isNasal -> "nasal"
                isLat && isFric -> "lateral_fric"
                isFric -> "fricative"
                isLat -> "lateral_approx"
                isTap -> "tap_trill"
                isApprox -> "approximant"
                else -> "consonant"
            }
        }
        val isPlosiveOrAffric = manner in setOf("plosive", "affricate", "implosive")
        val isObstruent = manner in setOf("plosive", "affricate", "fricative", "lateral_fric", "implosive", "click")
        val isSonorant = isVowel || manner in setOf("nasal", "lateral_approx", "approximant", "tap_trill")
        return IpaClassInfo(
            kind = if (isVowel) "vowel" else if (spec.isNotEmpty()) "consonant" else "unknown",
            primaryPlace = place,
            manner = manner,
            voiced = isVoiced,
            isStop = isStop,
            isPlosiveOrAffric = isPlosiveOrAffric,
            isObstruent = isObstruent,
            isNasal = isNasal,
            isLateral = isLat,
            isSonorant = isSonorant,
            isGlottalStop = b == "ʔ",
            isNonPulmonic = b in NON_PULMONIC_BASES,
        )
    }

    fun resolveVoicingCounterpart(ipaSym: String): String {
        val raw = ipaSym.trim()
        if (raw.isEmpty()) return raw
        val s = canonicalizeIpaInput(raw)
        val hasVoiceless = s.contains('\u0325') || s.contains('\u030a')
        val hasVoiced = s.contains('\u032c')
        if (hasVoiceless == hasVoiced) return raw
        if (hasVoiced && s.contains('\u0348')) return raw

        val base = stripIpaDiacritics(s)
        if (base.isEmpty()) return raw

        if (hasVoiced) {
            val info = classifyIpaForDiacritics(base)
            val isValid = info.kind == "consonant" &&
                !info.isGlottalStop &&
                !info.voiced &&
                !base.contains('ʔ') &&
                base.all { it in VOICELESS_TO_VOICED || it == 'ʡ' } &&
                base.any { it in VOICELESS_TO_VOICED }
            if (isValid) {
                val mapped = buildString(s.length) {
                    for (ch in s) {
                        if (ch == '\u032c') continue
                        append(VOICELESS_TO_VOICED[ch] ?: ch)
                    }
                }
                return nfc(mapped)
            }
            return nfc(s.replace("\u032c", ""))
        }

        if (base.all { it in VOICED_TO_VOICELESS }) {
            val mapped = buildString(s.length) {
                for (ch in s) {
                    if (ch == '\u0325' || ch == '\u030a') continue
                    append(VOICED_TO_VOICELESS[ch] ?: ch)
                }
            }
            return nfc(mapped)
        }
        val info = classifyIpaForDiacritics(base)
        if (info.kind == "consonant" && !info.voiced) {
            return nfc(s.replace("\u0325", "").replace("\u030a", ""))
        }
        return raw
    }

    private fun applyIpaDiacritics(
        baseSpec: Map<String, Float>,
        fullSym: String,
        for32: Boolean,
        validate: Boolean = true,
    ): Map<String, Float> {
        val spec = baseSpec.toMutableMap()
        val fullCanon = canonicalizeIpaInput(fullSym)
        if (for32 && !fullCanon.any { it in DIACRITIC_CHARS }) return spec
        val baseSym = stripIpaDiacritics(fullCanon)
        val ignored = if (validate && fullCanon.any { it in DIACRITIC_CHARS }) {
            computeIgnoredDiacritics(fullCanon)
        } else {
            emptySet()
        }
        fun act(ch: Char): Boolean = fullCanon.contains(ch) && ch !in ignored

        val isPlosiveOrAffric = (spec["manner_stop"] ?: 0f) >= 0.5f || (spec["manner_affric"] ?: 0f) >= 0.5f
        val isGlottalBase = baseSym in GLOTTAL_BASES
        val isGlottalStop = baseSym == "ʔ"
        val hasVoiceless = act('\u0325') || act('\u030a')
        val hasVoiced = act('\u032c')

        if (hasVoiceless && !hasVoiced) {
            spec["voiced"] = 0f
        } else if (hasVoiced && !hasVoiceless && !isGlottalStop) {
            spec["voiced"] = 1f
        }
        if (act('ʰ') && (spec["is_vowel"] ?: 0f) < 0.5f && !isGlottalBase && !act('\u031a')) {
            spec["aspirated"] = 1f
            if (for32 && (spec["voiced"] ?: 0f) >= 0.5f && isPlosiveOrAffric) {
                spec["phonation_breathy"] = max(spec["phonation_breathy"] ?: 0f, 1f)
            }
        }
        if (act('ʱ') && (spec["is_vowel"] ?: 0f) < 0.5f && !isGlottalStop && !act('\u031a')) {
            spec["aspirated"] = 1f
            if (for32) spec["phonation_breathy"] = max(spec["phonation_breathy"] ?: 0f, 1f)
            if (!hasVoiceless) spec["voiced"] = 1f
        }
        if (act('\u0348') && (spec["is_vowel"] ?: 0f) < 0.5f && !isGlottalStop) {
            spec["voiced"] = 0f
            spec["aspirated"] = 0f
            if (for32) spec["phonation_creaky"] = max(spec["phonation_creaky"] ?: 0f, 0.35f)
        }
        if (for32 && act('\u031a')) {
            spec["is_unreleased"] = 1f
            spec["aspirated"] = 0f
        }
        if (for32 && act('\u0324')) spec["phonation_breathy"] = 1f
        if (for32 && act('\u0330')) spec["phonation_creaky"] = 1f

        val isObstr = isPlosiveOrAffric || (spec["manner_fric"] ?: 0f) >= 0.5f
        if (act('ʼ') && isObstr && !isGlottalStop && (spec["voiced"] ?: 0f) < 0.5f) {
            spec["voiced"] = 0f
            spec["place_glottal"] = max(spec["place_glottal"] ?: 0f, 0.5f)
            if (for32) spec["airstream_glottalic"] = 1f
        }

        if (for32) {
            when {
                act('ʷ') || act('ᶣ') -> spec["rounded"] = 1f
                act('ꟹ') -> spec["rounded"] = max(spec["rounded"] ?: 0f, 0.75f)
                act('\u0339') -> spec["rounded"] = max(spec["rounded"] ?: 0f, 0.65f)
                act('ᵝ') -> {
                    spec["rounded"] = max(spec["rounded"] ?: 0f, 0.45f)
                    if ((spec["is_vowel"] ?: 0f) >= 0.5f && baseSym == "ɯ") {
                        spec["vowel_backness"] = max(0.55f, (spec["vowel_backness"] ?: 1f) - 0.15f)
                    }
                }
            }
        } else {
            when {
                act('ʷ') || act('ᶣ') -> spec["rounded"] = 1f
                act('ꟹ') -> spec["rounded"] = max(spec["rounded"] ?: 0f, 0.75f)
                act('\u0339') -> spec["rounded"] = max(spec["rounded"] ?: 0f, 1f)
                act('ᵝ') -> {
                    spec["rounded"] = max(spec["rounded"] ?: 0f, 0.45f)
                    if ((spec["is_vowel"] ?: 0f) >= 0.5f && baseSym == "ɯ") {
                        spec["vowel_backness"] = max(0.55f, (spec["vowel_backness"] ?: 1f) - 0.15f)
                    }
                }
            }
        }

        if (act('\u031c')) {
            spec["rounded"] = max(0f, (spec["rounded"] ?: 0f) - 0.5f)
        }
        if (act('ʲ') || act('ᶨ') || act('ᶣ')) spec["place_palatal"] = max(spec["place_palatal"] ?: 0f, 0.7f)
        if (act('ᶤ')) spec["place_palatal"] = max(spec["place_palatal"] ?: 0f, 0.45f)
        if (act('ˠ') || act('\u0334')) {
            spec["place_velar"] = max(spec["place_velar"] ?: 0f, 0.7f)
            if (for32 && act('\u0334') && isObstr) {
                spec["place_pharyngeal"] = max(spec["place_pharyngeal"] ?: 0f, 0.55f)
            }
        }
        if (act('ᵚ')) spec["place_velar"] = max(spec["place_velar"] ?: 0f, 0.55f)
        if (act('ˤ') || act('ˁ')) {
            spec["place_glottal"] = max(spec["place_glottal"] ?: 0f, 0.6f)
            if (for32) spec["place_pharyngeal"] = max(spec["place_pharyngeal"] ?: 0f, 0.7f)
        }
        if (act('ʶ')) {
            if (for32) {
                spec["place_uvular"] = max(spec["place_uvular"] ?: 0f, 0.75f)
                spec["place_pharyngeal"] = max(spec["place_pharyngeal"] ?: 0f, 0.45f)
            } else {
                spec["place_velar"] = max(spec["place_velar"] ?: 0f, 0.55f)
                spec["place_glottal"] = max(spec["place_glottal"] ?: 0f, 0.4f)
            }
        }
        if (act('ˀ') && !isGlottalStop) {
            spec["place_glottal"] = max(spec["place_glottal"] ?: 0f, 0.45f)
            if (for32) spec["phonation_creaky"] = max(spec["phonation_creaky"] ?: 0f, 0.70f)
        }
        if (for32 && act('ⁿ') && isPlosiveOrAffric && !isGlottalStop && !act('\u031a')) {
            spec["manner_nasal"] = max(spec["manner_nasal"] ?: 0f, 0.35f)
        }
        if (for32 && act('ˡ') && isPlosiveOrAffric && !isGlottalStop && !act('\u031a')) {
            spec["manner_lateral"] = max(spec["manner_lateral"] ?: 0f, 0.50f)
        }
        if (act('˞') || act('ʴ')) spec["place_retroflex"] = max(spec["place_retroflex"] ?: 0f, 0.85f)

        if (for32) {
            if (act('\u0329') || act('\u030d')) {
                spec["is_syllabic"] = 1f
                if ((spec["is_consonant"] ?: 0f) >= 0.5f && (spec["is_vowel"] ?: 0f) < 0.5f) spec["is_vowel"] = 0.5f
                if (baseSym == "ɹ") {
                    spec["vowel_height"] = max(spec["vowel_height"] ?: 0f, 0.92f)
                    spec["vowel_backness"] = max(spec["vowel_backness"] ?: 0f, 0.25f)
                } else if (baseSym == "ɻ") {
                    spec["vowel_height"] = max(spec["vowel_height"] ?: 0f, 0.88f)
                    spec["vowel_backness"] = max(spec["vowel_backness"] ?: 0f, 0.45f)
                }
            } else if ((act('\u032f') || act('\u0311')) && (spec["is_vowel"] ?: 0f) >= 0.5f) {
                spec["is_syllabic"] = 0f
                spec["manner_approx"] = max(spec["manner_approx"] ?: 0f, 0.50f)
            }
            if (act('\u0308') && (spec["is_vowel"] ?: 0f) >= 0.5f) {
                val vb = spec["vowel_backness"] ?: 0.5f
                spec["vowel_backness"] = vb + 0.75f * (0.50f - vb)
            }
            if (act('\u033d') && (spec["is_vowel"] ?: 0f) >= 0.5f) {
                val vb = spec["vowel_backness"] ?: 0.5f
                val vh = spec["vowel_height"] ?: 0.5f
                spec["vowel_backness"] = vb + 0.50f * (0.50f - vb)
                spec["vowel_height"] = vh + 0.50f * (0.50f - vh)
            }
            if (act('\u0318') && (spec["is_vowel"] ?: 0f) >= 0.5f) {
                spec["vowel_height"] = min(1f, (spec["vowel_height"] ?: 0.5f) + 0.06f)
                spec["vowel_backness"] = max(0f, (spec["vowel_backness"] ?: 0.5f) - 0.06f)
            }
            if (act('\u0319')) {
                spec["place_pharyngeal"] = max(spec["place_pharyngeal"] ?: 0f, 0.35f)
                if ((spec["is_vowel"] ?: 0f) >= 0.5f) {
                    spec["vowel_height"] = max(0f, (spec["vowel_height"] ?: 0.5f) - 0.06f)
                    spec["vowel_backness"] = min(1f, (spec["vowel_backness"] ?: 0.5f) + 0.06f)
                }
            }
            if (act('\u033a') && (spec["place_coronal"] ?: 0f) >= 0.5f) {
                if ((spec["place_retroflex"] ?: 0f) >= 0.5f || baseSym in setOf("ʃ", "ʒ", "tʃ", "dʒ")) {
                    spec["place_retroflex"] = max(spec["place_retroflex"] ?: 0f, 0.90f)
                    spec["place_palatal"] = min(spec["place_palatal"] ?: 0f, 0.15f)
                    if (!act('ʷ') && !act('\u0339') && !act('ꟹ') && !act('ᵝ')) {
                        spec["rounded"] = 0f
                    }
                }
            }
            if (act('\u033b') && (spec["place_coronal"] ?: 0f) >= 0.5f) {
                spec["place_palatal"] = max(spec["place_palatal"] ?: 0f, 0.30f)
            }
        }

        if (act('\u0346')) {
            spec["place_labial"] = max(spec["place_labial"] ?: 0f, 1f)
            spec["place_labiodent"] = 1f
            if (for32) spec["place_dental"] = max(spec["place_dental"] ?: 0f, 0.5f)
        }
        if (act('\u0347')) spec["place_coronal"] = max(spec["place_coronal"] ?: 0f, 1f)
        if (act('\u032a')) {
            if ((spec["place_labial"] ?: 0f) >= 0.5f && (spec["place_coronal"] ?: 0f) < 0.5f) {
                spec["place_labiodent"] = 1f
            } else if (for32) {
                spec["place_dental"] = 1f
            }
        }
        if (act('\u033c') && ((spec["place_coronal"] ?: 0f) >= 0.5f || (spec["place_labial"] ?: 0f) >= 0.5f)) {
            spec["place_labial"] = max(spec["place_labial"] ?: 0f, 0.7f)
            if (for32) spec["place_dental"] = max(spec["place_dental"] ?: 0f, 0.8f)
        }
        if (act('\u031e') && !isGlottalBase && !isPlosiveOrAffric) {
            if ((spec["manner_fric"] ?: 0f) >= 0.5f) {
                spec["manner_approx"] = 1f
                spec["manner_fric"] = 0.2f
            } else if ((spec["is_vowel"] ?: 0f) >= 0.5f) {
                spec["vowel_height"] = max(0f, (spec["vowel_height"] ?: 0.5f) - 0.10f)
            }
        }
        if (act('\u031d') && !isGlottalBase && !isPlosiveOrAffric) {
            if ((spec["manner_approx"] ?: 0f) >= 0.5f && (spec["is_vowel"] ?: 0f) < 0.5f) {
                spec["manner_fric"] = max(spec["manner_fric"] ?: 0f, 0.75f)
            } else if ((spec["is_vowel"] ?: 0f) >= 0.5f) {
                spec["vowel_height"] = min(1f, (spec["vowel_height"] ?: 0.5f) + 0.10f)
            }
        }
        if (!for32 && act('\u0308') && (spec["is_vowel"] ?: 0f) >= 0.5f) {
            val vb = spec["vowel_backness"] ?: 0.5f
            spec["vowel_backness"] = vb + 0.75f * (0.50f - vb)
        }
        if (act('\u031f') && !isGlottalBase) {
            if ((spec["is_vowel"] ?: 0f) >= 0.5f) {
                if (for32 && baseSym == "ɯ" && act('ᵝ')) {
                    spec["vowel_backness"] = min(0.45f, max(0f, (spec["vowel_backness"] ?: 0.5f) - 0.15f))
                } else {
                    spec["vowel_backness"] = max(0f, (spec["vowel_backness"] ?: 0.5f) - 0.10f)
                }
            } else if (for32 && (spec["place_coronal"] ?: 0f) >= 0.5f) {
                spec["place_dental"] = max(spec["place_dental"] ?: 0f, 0.50f)
            } else if (for32 && (spec["place_velar"] ?: 0f) >= 0.5f) {
                spec["place_palatal"] = max(spec["place_palatal"] ?: 0f, 0.35f)
            }
        }
        if (act('\u0320') && !isGlottalBase) {
            if ((spec["is_vowel"] ?: 0f) >= 0.5f) {
                spec["vowel_backness"] = min(1f, (spec["vowel_backness"] ?: 0.5f) + 0.10f)
            } else if ((spec["place_coronal"] ?: 0f) >= 0.5f) {
                spec["place_retroflex"] = max(spec["place_retroflex"] ?: 0f, if (for32) 0.35f else 0.3f)
            }
        }
        return spec
    }

    data class FricativizedVowel(
        val vowelPart: String,
        val fricativePart: String,
        val fricWeight: Float,
    )

    private fun isPureVowelSpec(sp: Map<String, Float>?): Boolean =
        sp != null && (sp["is_vowel"] ?: 0f) >= 0.5f && (sp["is_consonant"] ?: 0f) < 0.5f

    private fun isPureFricativeSpec(sp: Map<String, Float>?): Boolean =
        sp != null &&
            (sp["manner_fric"] ?: 0f) >= 0.5f &&
            (sp["manner_stop"] ?: 0f) < 0.5f &&
            (sp["manner_affric"] ?: 0f) < 0.5f

    fun parseFricativizedVowel(sym: String): FricativizedVowel? {
        val s = canonicalizeAffricateIpa(sym.trim())
        if (s.isEmpty()) return null
        val sNorm = canonicalizeIpaInput(s)
        if (containsTie(sNorm)) {
            val parts = splitTieLimbs(sNorm)
            if (parts.size == 2) {
                val b1 = parts[0].filter { it !in DIACRITIC_CHARS }.trim()
                val b2 = parts[1].filter { it !in DIACRITIC_CHARS }.trim()
                val sp1 = IPA_SPECS[b1]
                val sp2 = IPA_SPECS[b2]
                if (isPureVowelSpec(sp1) && isPureFricativeSpec(sp2)) {
                    return FricativizedVowel(parts[0], parts[1], 0.48f)
                }
                if (isPureFricativeSpec(sp1) && isPureVowelSpec(sp2)) {
                    return FricativizedVowel(parts[1], parts[0], 0.48f)
                }
            }
            return null
        }
        val fricChars = sNorm.filter { it in FRICATIVE_SUPERSCRIPT_MAP }
        if (fricChars.isEmpty()) return null
        val vowelPart = sNorm.filter { it !in FRICATIVE_SUPERSCRIPT_MAP }.trim()
        if (vowelPart.isEmpty()) return null
        val baseV = cleanTiesAndLength(vowelPart).filter { it !in DIACRITIC_CHARS }
        val spBase = IPA_SPECS[baseV]
        if (!isPureVowelSpec(spBase)) return null
        val fricSym = FRICATIVE_SUPERSCRIPT_MAP[fricChars.last()] ?: return null
        return FricativizedVowel(vowelPart, fricSym, 0.40f)
    }

    private fun blendFricativizedVowelSpec(
        spV: Map<String, Float>,
        spF: Map<String, Float>,
        fricWeight: Float,
    ): Map<String, Float> {
        val out = spV.toMutableMap()
        val isTie = fricWeight >= 0.45f
        val placeScale = if (isTie) 0.78f else 0.68f
        out["is_vowel"] = 1f
        out["is_consonant"] = kotlin.math.round(fricWeight * 100f) / 100f
        out["manner_fric"] = max(out["manner_fric"] ?: 0f, if (isTie) 0.56f else 0.46f)
        if ((spF["manner_sibilant"] ?: 0f) >= 0.5f) {
            out["manner_sibilant"] = max(out["manner_sibilant"] ?: 0f, if (isTie) 0.70f else 0.60f)
        }
        for (placeK in listOf(
            "place_labial",
            "place_labiodent",
            "place_dental",
            "place_coronal",
            "place_retroflex",
            "place_palatal",
            "place_velar",
            "place_uvular",
            "place_pharyngeal",
        )) {
            val fv = spF[placeK] ?: 0f
            if (fv > 0f) {
                out[placeK] = max(out[placeK] ?: 0f, kotlin.math.round(placeScale * fv * 1000f) / 1000f)
            }
        }
        out["voiced"] = spV["voiced"] ?: 1f
        return out
    }

    private fun resolveIpaSpec(sym: String, for32: Boolean, validate: Boolean = true): Map<String, Float>? {
        var s = canonicalizeAffricateIpa(sym.trim())
        if (s.isEmpty()) return mapOf("is_sil" to 1f)
        lookupBaseSpec(s, for32)?.let { return it }
        s = canonicalizeIpaInput(s)
        lookupBaseSpec(s, for32)?.let { return it }

        parseFricativizedVowel(s)?.let { fv ->
            val spV = resolveIpaSpec(fv.vowelPart, for32, validate)
            val spF = resolveIpaSpec(fv.fricativePart, for32, validate)
            if (spV != null && spF != null) {
                return blendFricativizedVowelSpec(spV, spF, fv.fricWeight)
            }
        }

        val eff = resolveVoicingCounterpart(s)
        if (eff != s) {
            resolveIpaSpec(eff, for32, validate)?.let { return it }
        }

        val clean = cleanTiesAndLength(s)
        lookupBaseSpec(clean, for32)?.let { return it }

        if (containsTie(s)) {
            val parts = splitTieLimbs(s)
            if (parts.size == 2) {
                val sp1 = resolveIpaSpec(parts[0], for32, validate)
                val sp2 = resolveIpaSpec(parts[1], for32, validate)
                if (sp1 != null && sp2 != null) {
                    val merged = mutableMapOf<String, Float>()
                    for (k in sp1.keys + sp2.keys) {
                        merged[k] = max(sp1[k] ?: 0f, sp2[k] ?: 0f)
                    }
                    if ((sp1["manner_stop"] ?: 0f) >= 0.5f && (sp2["manner_fric"] ?: 0f) >= 0.5f) {
                        merged["manner_affric"] = 1f
                        merged["manner_stop"] = 0.5f
                        merged["manner_fric"] = 0.5f
                        if (parts[0] != "ʡ" && ((sp1["voiced"] ?: 0f) < 0.5f || (sp2["voiced"] ?: 0f) < 0.5f)) {
                            merged["voiced"] = 0f
                        }
                    }
                    return merged
                }
            }
        }

        var base = buildString(clean.length) {
            for (ch in clean) {
                if (ch !in DIACRITIC_CHARS) append(ch)
            }
        }
        if (base.isNotEmpty() && lookupBaseSpec(base, for32) == null) {
            val noAccent = buildString(base.length) {
                for (ch in base) {
                    if (ch !in EXTRA_STRIP_CHARS) append(ch)
                }
            }
            if (noAccent.isNotEmpty() && lookupBaseSpec(noAccent, for32) != null) {
                base = noAccent
            } else {
                // Strip unknown extIPA combining marks (Unicode Mn) so the base symbol never degrades to [ə]
                val src = if (noAccent.isNotEmpty()) noAccent else base
                val noMn = buildString(src.length) {
                    for (ch in src) {
                        if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) append(ch)
                    }
                }
                if (noMn.isNotEmpty()) base = noMn
            }
        }
        if (base.isNotEmpty()) {
            lookupBaseSpec(base, for32)?.let { return applyIpaDiacritics(it, clean, for32, validate) }
            if (base.length == 2) {
                val sp1 = lookupBaseSpec(base.substring(0, 1), for32)
                val sp2 = lookupBaseSpec(base.substring(1, 2), for32)
                if (sp1 != null && sp2 != null) {
                    val bothVowels = (sp1["is_vowel"] ?: 0f) >= 0.5f && (sp1["is_consonant"] ?: 0f) < 0.5f &&
                        (sp2["is_vowel"] ?: 0f) >= 0.5f && (sp2["is_consonant"] ?: 0f) < 0.5f
                    val merged = mutableMapOf<String, Float>()
                    if (bothVowels) {
                        for (k in sp1.keys + sp2.keys) {
                            merged[k] = 0.55f * (sp1[k] ?: 0f) + 0.45f * (sp2[k] ?: 0f)
                        }
                        merged["is_vowel"] = 1f
                    } else {
                        for (k in sp1.keys + sp2.keys) {
                            merged[k] = max(sp1[k] ?: 0f, sp2[k] ?: 0f)
                        }
                        if ((sp1["manner_stop"] ?: 0f) >= 0.5f && (sp2["manner_fric"] ?: 0f) >= 0.5f) {
                            merged["manner_affric"] = 1f
                            merged["manner_stop"] = 0.5f
                            merged["manner_fric"] = 0.5f
                            if ((sp1["voiced"] ?: 0f) < 0.5f || (sp2["voiced"] ?: 0f) < 0.5f) {
                                merged["voiced"] = 0f
                            }
                        }
                    }
                    return applyIpaDiacritics(merged, clean, for32, validate)
                }
            }
        }
        return null
    }

    fun ipaToPhonFeatures32Checked(ipa: String): Pair<FloatArray, Boolean> {
        val vec = FloatArray(PHON_FEAT_DIM_32)
        val sym = ipa.trim()
        if (sym.isEmpty()) {
            vec[0] = 1f
            return vec to true
        }
        val spec = resolveIpaSpec(sym, for32 = true) ?: return vec to false
        for ((k, v) in spec) {
            val idx = INDEX_MAP[k] ?: continue
            vec[idx] = v
        }
        return vec to true
    }

    fun ipaToPhonFeatures32(ipa: String): FloatArray {
        val (vec, matched) = ipaToPhonFeatures32Checked(ipa)
        if (matched) return vec
        vec[1] = 0.5f
        vec[17] = 1f
        vec[20] = 0.5f
        vec[21] = 0.5f
        return vec
    }

    fun ipaToPhonFeatures22Checked(ipa: String): Pair<FloatArray, Boolean> {
        val vec = FloatArray(PHON_FEAT_DIM_22)
        val sym = ipa.trim()
        if (sym.isEmpty()) {
            vec[0] = 1f
            return vec to true
        }
        val spec = resolveIpaSpec(sym, for32 = false) ?: return vec to false
        for ((k, v) in spec) {
            val idx = INDEX_MAP[k] ?: continue
            if (idx < PHON_FEAT_DIM_22) vec[idx] = v
        }
        return vec to true
    }

    fun isIpaVoiced(ipa: String): Boolean = ipaToPhonFeatures32(canonicalizeAffricateIpa(ipa))[17] >= 0.5f

    fun isIpaStopOrAffricate(ipa: String): Boolean {
        val f = ipaToPhonFeatures32(canonicalizeAffricateIpa(ipa))
        return f[10] >= 0.5f || f[12] >= 0.5f
    }

    fun isIpaAspirated(ipa: String): Boolean = ipaToPhonFeatures32(canonicalizeAffricateIpa(ipa))[18] >= 0.5f

    fun computeIgnoredDiacritics(sym: String): Set<Char> {
        val s = canonicalizeIpaInput(canonicalizeAffricateIpa(sym))
        val base = stripIpaDiacritics(s)
        if (s.isEmpty() || base in setOf("sil", "sp", "pau") || !s.any { it in DIACRITIC_CHARS }) return emptySet()
        if (containsTie(s)) {
            val limbs = splitTieLimbs(s)
            if (limbs.size >= 2) {
                val perLimb = limbs.map { computeIgnoredDiacritics(it) }
                val out = mutableSetOf<Char>()
                for ((idx, igSet) in perLimb.withIndex()) {
                    for (ch in igSet) {
                        if (limbs.indices.all { j -> j == idx || !limbs[j].contains(ch) || ch in perLimb[j] }) {
                            out.add(ch)
                        }
                    }
                }
                return out
            }
        }
        val info = classifyIpaForDiacritics(base)
        val ignored = mutableSetOf<Char>()
        val hasVoiceless = s.contains('\u0325') || s.contains('\u030a')
        val hasVoiced = s.contains('\u032c')
        val effVoiced = when {
            hasVoiceless && !hasVoiced -> false
            hasVoiced && !hasVoiceless && !info.isGlottalStop && !info.voiced && info.kind == "consonant" -> true
            else -> info.voiced
        }
        if (hasVoiceless && hasVoiced) ignored.addAll(listOf('\u0325', '\u030a', '\u032c'))
        if (s.contains('\u031f') && s.contains('\u0320')) ignored.addAll(listOf('\u031f', '\u0320'))
        if (s.contains('\u031d') && s.contains('\u031e')) ignored.addAll(listOf('\u031d', '\u031e'))
        if (s.contains('\u0339') && s.contains('\u031c')) ignored.addAll(listOf('\u0339', '\u031c'))
        if (s.any { it == 'ʷ' || it == 'ꟹ' || it == 'ᵝ' || it == 'ᶣ' } && s.contains('\u031c')) {
            ignored.addAll(listOf('ʷ', 'ꟹ', 'ᵝ', 'ᶣ', '\u031c'))
        }
        if (s.contains('\u0318') && s.contains('\u0319')) ignored.addAll(listOf('\u0318', '\u0319'))
        if (s.contains('\u033a') && s.contains('\u033b')) ignored.addAll(listOf('\u033a', '\u033b'))
        if (s.contains('\u0329') && s.contains('\u032f')) ignored.addAll(listOf('\u0329', '\u032f'))
        if (s.contains('\u0324') && s.contains('\u0330')) ignored.addAll(listOf('\u0324', '\u0330'))
        if (s.contains('ː') && s.contains('\u0306')) ignored.addAll(listOf('ː', '\u0306'))
        if (s.contains('ⁿ') && s.contains('ˡ')) ignored.addAll(listOf('ⁿ', 'ˡ'))
        if (s.contains('\u031a') && (s.contains('ʰ') || s.contains('ⁿ') || s.contains('ˡ'))) {
            ignored.addAll(listOf('ʰ', 'ⁿ', 'ˡ'))
        }
        if (s.contains('\u0303') && (info.isGlottalStop || info.isPlosiveOrAffric || info.isNasal)) {
            ignored.add('\u0303')
        }
        if (s.contains('\u031a') && (info.isGlottalStop || !info.isPlosiveOrAffric)) ignored.add('\u031a')
        if (s.contains('ⁿ') && (info.isGlottalStop || !info.isPlosiveOrAffric)) ignored.add('ⁿ')
        if (s.contains('ˡ') && (info.isGlottalStop || !info.isPlosiveOrAffric || info.primaryPlace in setOf("bilabial", "labiodental", "pharyngeal", "glottal"))) {
            ignored.add('ˡ')
        }
        if (s.contains('ʰ') && (info.kind == "vowel" || info.primaryPlace == "glottal")) ignored.add('ʰ')
        if (s.contains('ʱ') && (info.kind == "vowel" || info.isGlottalStop)) ignored.add('ʱ')
        if (s.contains('\u0348')) {
            if (info.kind == "vowel" || info.isGlottalStop) {
                ignored.add('\u0348')
            } else if (s.contains('ʰ') || s.contains('ʱ') || s.contains('\u032c')) {
                ignored.add('\u0348')
                if (s.contains('ʰ')) ignored.add('ʰ')
                if (s.contains('ʱ')) ignored.add('ʱ')
                if (s.contains('\u032c')) ignored.add('\u032c')
            }
        }
        if (s.contains('ʼ') && (info.kind == "vowel" || info.isGlottalStop || !info.isObstruent || effVoiced)) ignored.add('ʼ')
        if (s.contains('\u031d') && info.isPlosiveOrAffric) ignored.add('\u031d')
        if (s.contains('\u031e') && info.isPlosiveOrAffric) ignored.add('\u031e')
        if ((s.contains('\u0324') || s.contains('\u0330')) && !effVoiced) ignored.addAll(listOf('\u0324', '\u0330'))
        if (hasVoiced && (info.isGlottalStop || info.kind != "consonant")) ignored.add('\u032c')
        if ((s.contains('\u0329') || s.contains('\u030d')) && (info.kind == "vowel" || info.isGlottalStop)) {
            ignored.addAll(listOf('\u0329', '\u030d'))
        }
        if (s.contains('\u032f') && info.isObstruent) ignored.add('\u032f')
        if (s.contains('\u032a') && info.primaryPlace !in setOf("coronal", "retroflex", "bilabial")) ignored.add('\u032a')
        if ((s.contains('\u033a') || s.contains('\u033b')) && info.primaryPlace !in setOf("coronal", "retroflex", "alveolopalatal")) {
            ignored.addAll(listOf('\u033a', '\u033b'))
        }
        if (s.contains('\u033c') && info.primaryPlace !in setOf("coronal", "retroflex", "bilabial")) ignored.add('\u033c')
        if (info.primaryPlace == "glottal") {
            for (ch in charArrayOf('\u031f', '\u0320', '\u031d', '\u031e', '\u0308', '\u033d')) {
                if (s.contains(ch)) ignored.add(ch)
            }
        }
        if ((s.contains('\u0308') || s.contains('\u033d')) && info.kind != "vowel") {
            ignored.addAll(listOf('\u0308', '\u033d'))
        }
        if (hasVoiceless && !info.voiced && !hasVoiced) ignored.addAll(listOf('\u0325', '\u030a'))
        if (hasVoiced && info.voiced && info.kind == "consonant" && !hasVoiceless) ignored.add('\u032c')
        return ignored
    }

    fun hasActiveCreakyDiacritic(ipaSym: String): Boolean {
        val s = canonicalizeIpaInput(ipaSym)
        if (!s.contains('\u0330') || s.contains('\u0324')) return false
        return '\u0330' !in computeIgnoredDiacritics(s)
    }

    fun computeM33OrganMask20(
        symbol: String,
        isClosure: Boolean = false,
        isRelease: Boolean = false,
        isAspiration: Boolean = false,
    ): FloatArray {
        val w20 = FloatArray(20)
        val s = canonicalizeIpaInput(canonicalizeIpaLookup(symbol))
        if (s.isEmpty() || s.lowercase() in setOf("<blank>", "sil", "sp", "pau", "h#", "epi")) return w20

        val w17 = FloatArray(17)
        fun setW(idx: Int, v: Float) {
            if (idx in 0 until 17) w17[idx] = max(w17[idx], v)
        }
        fun setAll(indices: IntArray, v: Float) {
            for (i in indices) setW(i, v)
        }

        val (feat, matched) = ipaToPhonFeatures22Checked(s)
        if (!matched) {
            setAll(intArrayOf(3, 4, 5, 7, 8, 9, 10, 11, 12, 13), 0.85f)
            setAll(intArrayOf(0, 1, 2, 6, 14, 15, 16), 0.45f)
        } else {
            val fvMask = parseFricativizedVowel(s)
            if (fvMask != null) {
                val wV = computeM33OrganMask20(fvMask.vowelPart, isClosure, isRelease, isAspiration)
                val wF = computeM33OrganMask20(fvMask.fricativePart, isClosure, isRelease, isAspiration)
                return FloatArray(20) { i -> max(wV[i], 0.90f * wF[i]).coerceIn(0f, 1f) }
            }
            if (containsTie(s) && feat[12] < 0.5f) {
                val limbs = splitTieLimbs(s)
                if (limbs.size == 2) {
                    val w1 = computeM33OrganMask20(limbs[0], isClosure, isRelease, isAspiration)
                    val w2 = computeM33OrganMask20(limbs[1], isClosure, isRelease, isAspiration)
                    return FloatArray(20) { i -> max(w1[i], w2[i]).coerceIn(0f, 1f) }
                }
            }
            val isVowel = feat[1] >= 0.5f
            val isCons = feat[2] >= 0.5f
            val labial = feat[3] >= 0.5f
            val labiodent = feat[4] >= 0.5f
            val coronal = feat[5] >= 0.5f
            val retroflex = feat[6] >= 0.5f
            val palatal = feat[7] >= 0.5f
            val velar = feat[8] >= 0.5f
            val glottal = feat[9] >= 0.5f
            val isStop = feat[10] >= 0.5f || isClosure
            val isFric = feat[11] >= 0.5f
            val isAffric = feat[12] >= 0.5f
            val isNasal = feat[13] >= 0.5f
            val isLateral = feat[14] >= 0.5f
            val isApprox = feat[15] >= 0.5f
            val isTap = feat[16] >= 0.5f
            val rounded = feat[19] >= 0.5f

            if (isVowel && !(isCons && !isApprox)) {
                setAll(intArrayOf(8, 9, 4, 7), 1.0f)
                setAll(intArrayOf(3, 5), 0.90f)
                setAll(intArrayOf(2, 0, 1), 0.45f)
                setAll(intArrayOf(12, 13), 0.35f)
                setAll(intArrayOf(10, 11), 0.15f)
                if (retroflex || coronal) setAll(intArrayOf(10, 11, 12, 13, 15, 16), 0.95f)
                if (palatal) setAll(intArrayOf(12, 13), 0.90f)
            } else {
                setW(7, 1.0f)
                if (labial) {
                    setW(5, 1.0f)
                    setW(4, if (labiodent) 0.70f else if (rounded) 0.85f else 0.25f)
                    setW(3, if (isStop || isNasal) 0.35f else 0.45f)
                }
                if (coronal) {
                    setAll(intArrayOf(10, 11), 1.0f)
                    setAll(intArrayOf(12, 13), if (retroflex || isFric || isAffric) 0.85f else 0.70f)
                    setAll(intArrayOf(15, 16), if (isLateral || isFric || isAffric || isStop) 0.85f else 0.40f)
                    setW(14, if (isLateral) 0.50f else 0.20f)
                    setW(3, if (isFric || isAffric) 0.55f else 0.35f)
                    if (rounded) setW(4, 0.45f)
                }
                if (palatal) {
                    setAll(intArrayOf(12, 13, 9), 1.0f)
                    setW(8, 0.85f)
                    setAll(intArrayOf(14, 15), 0.70f)
                    if (isFric || isAffric) setAll(intArrayOf(10, 11), 0.65f)
                }
                if (velar) {
                    setAll(intArrayOf(8, 9), 1.0f)
                    setW(6, 0.65f)
                    setW(14, if (isStop) 0.50f else 0.30f)
                }
                if (glottal) setW(7, 0.75f)
                if (isNasal) setAll(intArrayOf(7, 6), 1.0f)
                if (isTap) setAll(intArrayOf(10, 11), 0.90f)
                if (isRelease && !isClosure) {
                    when {
                        labial -> w17[5] = 0.65f
                        coronal -> w17[11] = 0.65f
                        velar -> w17[9] = 0.65f
                    }
                }
            }
            val ignored = computeIgnoredDiacritics(s)
            fun act(ch: Char) = s.contains(ch) && ch !in ignored
            if (act('ʲ') || act('ᶨ') || act('ᶣ')) {
                when {
                    labial && !coronal && !velar -> { setAll(intArrayOf(8, 9, 12, 13), 0.88f); setW(11, 0.55f) }
                    coronal -> { setAll(intArrayOf(8, 9), 0.78f); setAll(intArrayOf(12, 13), 0.88f) }
                    velar -> { setAll(intArrayOf(8, 9), 1.0f); setAll(intArrayOf(12, 13), 0.75f) }
                    else -> setAll(intArrayOf(8, 9, 12, 13), 0.82f)
                }
            }
            if (act('ᶤ')) setAll(intArrayOf(8, 9, 12, 13), 0.82f)
            if (act('ʷ') || act('ꟹ') || act('ᵝ') || act('ᶣ') || act('\u0339') || act('\u031c')) {
                setW(4, if (isVowel) 0.96f else 0.94f)
                when {
                    isVowel -> {
                        setW(5, 0.95f)
                        if (act('ʷ') || act('ꟹ') || act('ᶣ') || act('\u0339')) setW(13, 0.72f)
                    }
                    labial && (isStop || isNasal) && !(isRelease && !isClosure) -> setW(5, 1.0f)
                    labial && isRelease && !isClosure -> setW(5, 0.70f)
                    else -> setW(5, 0.86f)
                }
                if (act('ʷ') && !palatal && !isVowel && !glottal && !isLateral) setW(8, 0.35f)
            }
            if (act('ˠ') || act('\u0334') || act('ᵚ')) {
                setAll(intArrayOf(8, 9), if (labial) 0.88f else 0.82f)
                if (coronal) setW(13, 0.72f)
                if (act('\u0334')) setW(0, 0.65f)
            }
            if (act('ˤ') || act('ˁ') || act('ʶ') || act('\u0318') || act('\u0319')) {
                setAll(intArrayOf(0, 1), if (labial) 0.90f else 0.86f)
                setAll(intArrayOf(8, 9), if (velar) 0.95f else 0.88f)
                if (coronal && (act('ˤ') || act('ˁ') || act('ʶ'))) setW(13, 0.75f)
            }
            if (act('\u0303')) {
                setW(7, if (isFric || isAffric) 0.90f else 1.0f)
                setW(6, if (isFric || isAffric) 0.75f else 0.85f)
            }
            if (act('˞') || act('ʴ')) {
                setAll(intArrayOf(10, 11), if (coronal) 0.95f else 0.88f)
                setAll(intArrayOf(12, 13), 0.85f)
            }
            if (act('\u0346') || labiodent || (act('\u032a') && labial)) setAll(intArrayOf(2, 4, 5, 3), 0.85f)
            if (act('\u0347')) {
                setAll(intArrayOf(10, 11), 1.0f)
                setAll(intArrayOf(12, 13), 0.75f)
            }
            if (act('\u031f') || act('\u0320')) {
                if (labial) {
                    setW(4, 0.85f)
                    setW(2, 0.70f)
                } else if (glottal || s.any { it in setOf('ħ', 'ʕ', 'ʜ', 'ʢ') }) {
                    setAll(intArrayOf(0, 8), 0.85f)
                }
            }
            if (act('\u033c')) setAll(intArrayOf(10, 11, 12, 13, 3), 0.92f)
            if (act('ˡ')) setAll(intArrayOf(16, 15), 0.95f)
            if (act('ⁿ')) setAll(intArrayOf(7, 6), 1.0f)
        }

        for (i in 0 until 17) w20[i] = w17[i].coerceIn(0f, 1f)
        val (f32, ok32) = ipaToPhonFeatures32Checked(s)
        val sNfd = Normalizer.normalize(s, Normalizer.Form.NFD)
        val isRoot = (ok32 && (f32[25] >= 0.35f || f32[24] >= 0.5f)) ||
            sNfd.any { it in setOf('ˤ', 'ˁ', 'ʶ', '\u0318', '\u0319', '\u0334', 'ħ', 'ʕ', 'ʡ', 'ʜ', 'ʢ') }
        if (isRoot) {
            w20[17] = 0.90f; w20[18] = 0.85f; w20[19] = 0.65f
        } else if (ok32 && f32[1] >= 0.5f && f32[2] < 0.5f) {
            w20[17] = 0.45f; w20[18] = 0.45f; w20[19] = 0.25f
        }
        if ((w20.maxOrNull() ?: 0f) < 0.15f) w20[7] = 0.75f
        return w20
    }

    /**
     * Port of `m33_onnx_runtime.py::apply_diacritics_to_phys33` (including core 27D Place x Manner
     * articulatory offsets plus native M33 TRX/TRY/LH & 13D glottis rules).
     */
    fun applyDiacriticsToPhys33(phys33: FloatArray, ipaSym: String): FloatArray {
        val out = phys33.copyOf()
        val s = canonicalizeIpaInput(canonicalizeAffricateIpa(ipaSym))
        if (s.isEmpty()) return out

        val ignored = computeIgnoredDiacritics(s)
        val base = stripIpaDiacritics(s)
        val info = classifyIpaForDiacritics(base)
        val kind = info.kind
        val place = info.primaryPlace
        val manner = info.manner
        val isStopLike = info.isStop || info.isNasal || info.isPlosiveOrAffric
        val isFricLike = manner in setOf("fricative", "lateral_fric")
        val isApproxLike = manner in setOf("approximant", "lateral_approx")
        val isLateral = info.isLateral
        fun active(ch: Char): Boolean = s.contains(ch) && ch !in ignored

        val tcx0In = phys33[8]
        val tcy0In = phys33[9]
        val tractDeltaBase = out.copyOfRange(0, 17)
        val m = out.copyOfRange(0, 17)
        // Only compute delta over tract17 so higher M33 caps (VO/TTX/TBX) are not clipped down
        if (active('\u031f')) {
            when {
                kind == "vowel" -> {
                    val tcx0 = m[8]; val tcy0 = m[9]
                    val (dTcx, dTbx) = if (tcx0 <= 1.50f) 0.55f to 0.35f else {
                        val tAdv = min(1f, (tcx0 - 1.50f) / 1.30f)
                        (0.55f - 0.33f * tAdv) to (0.35f - 0.20f * tAdv)
                    }
                    m[8] = if (tcx0 < 2.85f) min(if (tcy0 > -1.40f) 2.78f else 2.85f, tcx0 + dTcx) else tcx0 + 0.08f
                    m[12] = min(4.30f, m[12] + dTbx)
                    if (tcx0 > 1.80f && tcy0 > -1.45f) {
                        m[9] -= if (tcy0 > -0.90f) 0.34f else 0.24f
                        m[13] -= 0.32f
                    }
                }
                place in setOf("bilabial", "labiodental") -> { m[4] += 0.28f; if (isFricLike) m[5] += 0.10f }
                place in setOf("coronal", "retroflex") -> { m[10] += 0.45f; m[11] -= 0.25f; m[12] += 0.25f }
                place in setOf("alveolopalatal", "palatal") -> {
                    m[12] += 0.40f; m[8] += 0.32f
                    if ((isFricLike || isApproxLike) && m[13] > 1.50f) m[13] -= 0.08f
                }
                place in setOf("velar", "uvular") -> when {
                    isStopLike -> { m[8] += 0.55f; m[9] += 0.38f; m[12] += 0.30f }
                    isLateral -> { m[8] += 0.45f; m[12] = min(5.30f, m[12] + 0.20f); m[6] = max(m[6], 0.85f); m[9] = min(m[9], -0.45f) }
                    else -> { m[8] += 0.50f; m[12] += 0.25f; if (isFricLike && m[9] > -0.75f) m[9] -= 0.06f }
                }
                place == "pharyngeal" -> { m[0] += 0.22f; m[8] += 0.35f }
            }
        }
        if (active('\u0320')) {
            when {
                kind == "vowel" -> {
                    val tcx0 = m[8]; val tcy0 = m[9]
                    val (dTcx, dTbx) = if (tcx0 >= 0.40f) 0.55f to 0.35f else {
                        val tRet = min(1f, max(0f, (0.40f - tcx0) / 1.05f))
                        (0.55f - 0.47f * tRet) to (0.35f - 0.22f * tRet)
                    }
                    m[8] = max(if (tcy0 < -2.00f) -0.76f else -0.82f, tcx0 - dTcx)
                    m[12] -= dTbx
                    if (tcx0 < -0.35f) m[0] = max(m[0], if (tcy0 < -2.10f) 0.30f else 0.26f)
                }
                place in setOf("bilabial", "labiodental") -> {
                    m[4] -= 0.26f
                    when {
                        isStopLike -> m[2] -= 0.12f
                        isFricLike -> { m[5] += if (place == "bilabial") 0.18f else 0.10f; if (m[2] > -0.20f) m[2] -= 0.04f }
                        else -> m[2] -= 0.08f
                    }
                }
                place in setOf("coronal", "retroflex") -> { m[10] -= 0.48f; m[11] += 0.38f; m[12] -= 0.20f }
                place in setOf("alveolopalatal", "palatal") -> { m[12] -= 0.45f; m[8] -= 0.40f }
                place in setOf("velar", "uvular") -> when {
                    isStopLike -> { m[8] -= 0.55f; m[9] += 0.22f; m[6] += 0.10f }
                    isLateral -> { m[8] -= 0.45f; m[6] = max(m[6], 0.85f); m[9] = min(m[9], -0.45f) }
                    else -> { m[8] -= 0.45f; m[9] += 0.05f; m[6] += 0.10f }
                }
                place == "pharyngeal" -> { m[0] = max(0.16f, m[0] - 0.07f); m[8] = max(-0.92f, m[8] - 0.08f); m[1] += 0.12f }
            }
        }
        if (active('\u031d')) {
            when {
                kind == "vowel" -> {
                    val tcy0 = m[9]
                    when {
                        tcy0 <= -1.65f -> { m[9] += 0.38f; m[13] += 0.25f; m[3] += 0.55f }
                        tcy0 <= -1.25f -> {
                            val t = (tcy0 + 1.65f) / 0.40f
                            m[9] += 0.38f - 0.24f * t; m[13] += 0.25f - 0.15f * t; m[3] += 0.55f - 0.35f * t
                        }
                        else -> {
                            m[9] += if (tcy0 > -1.12f) 0.05f else 0.09f; m[13] += 0.05f
                            m[3] += if (tcy0 > -1.12f) 0.08f else 0.14f
                        }
                    }
                }
                place in setOf("bilabial", "labiodental") -> { m[5] -= 0.24f; m[3] += 0.30f }
                place in setOf("coronal", "retroflex") -> { m[11] += 0.32f; m[13] += 0.18f; m[3] += 0.30f }
                place in setOf("alveolopalatal", "palatal") -> { m[13] += 0.35f; m[9] += 0.24f; m[3] += 0.28f }
                place in setOf("velar", "uvular") -> if (isLateral) {
                    m[6] = max(m[6], 0.85f); m[9] = min(m[9], -0.45f)
                } else {
                    m[9] += 0.32f; m[3] += 0.22f
                }
                place == "pharyngeal" -> { m[0] = max(0.16f, m[0] - 0.08f); m[8] = max(-0.92f, m[8] - 0.08f) }
            }
        }
        if (active('\u031e')) {
            when {
                kind == "vowel" -> if (m[9] < -2.15f && m[8] < -0.20f) {
                    m[9] -= 0.14f; m[13] -= 0.18f; m[3] -= 0.45f
                } else {
                    m[9] -= 0.38f; m[13] -= 0.25f; m[3] -= 0.60f
                }
                place in setOf("bilabial", "labiodental") -> { m[5] += 0.28f; m[3] -= 0.35f }
                place in setOf("coronal", "retroflex") -> { m[11] -= 0.34f; m[13] -= 0.20f; m[3] -= 0.30f }
                place in setOf("alveolopalatal", "palatal") -> { m[13] -= 0.38f; m[9] -= 0.28f; m[3] -= 0.30f }
                place in setOf("velar", "uvular") -> { m[9] -= 0.40f; m[3] -= 0.25f }
                place == "pharyngeal" -> { m[0] += 0.18f; m[8] += 0.28f }
            }
        }
        if (active('\u032a')) {
            if (place == "bilabial") {
                m[2] = min(m[2], -0.35f); m[4] = min(m[4], -0.25f); m[3] = max(m[3], -2.50f)
                if (isFricLike) m[5] = max(m[5], 0.45f)
            } else if (place in setOf("coronal", "retroflex")) {
                m[10] = max(m[10] + 0.35f, 4.92f); m[11] -= 0.32f
            }
        }
        if (active('\u033c')) {
            m[10] = min(6.95f, max(m[10] + 1.40f, 6.20f))
            m[12] = min(5.40f, max(m[12] + 1.20f, 4.30f))
            if (isStopLike) {
                m[11] = -0.45f; m[3] = m[3].coerceIn(-4.10f, -3.60f)
            } else {
                m[11] = min(m[11], -1.05f); m[3] = min(m[3], -4.10f)
            }
            if (place == "bilabial") m[5] = max(m[5], 0.55f)
        }
        if (active('\u033a')) { m[11] += 0.30f; m[13] -= 0.35f }
        if (active('\u033b')) { m[13] += 0.45f; m[12] += 0.25f; m[11] -= 0.18f }
        if (active('\u0346')) { m[2] = min(0f, m[2] + 0.20f); m[4] = max(-1f, m[4] - 0.15f); m[3] = max(m[3], -2.50f) }
        if (active('\u0347')) { m[10] = m[10] + 0.35f * (4.65f - m[10]); m[11] += 0.12f }
        if (active('\u0308')) { m[8] += 0.40f * (0.099f - m[8]); m[12] += 0.30f * (2.320f - m[12]) }
        if (active('\u033d')) { m[8] += 0.40f * (0.099f - m[8]); m[9] += 0.40f * (-1.938f - m[9]); m[3] += 0.35f * (-4.929f - m[3]) }
        if (active('\u0318')) {
            m[0] += 0.28f; m[1] -= 0.20f
            if (kind == "vowel") {
                if (m[8] < 1.95f) m[8] += 0.18f else if (m[8] < 2.35f) m[8] += 0.08f
                if (m[9] < -1.45f) m[9] += 0.14f else if (m[9] < -1.15f) m[9] += 0.05f
            } else {
                m[8] += 0.20f
                if (!isFricLike && !isApproxLike) m[9] += 0.14f
            }
        }
        if (active('\u0319')) {
            when {
                kind == "vowel" -> {
                    val tcx0 = m[8]; val tcy0 = m[9]
                    if (tcx0 > -0.15f) {
                        m[0] -= 0.28f; m[1] += 0.20f; m[8] -= 0.25f; m[9] -= 0.18f
                    } else if (tcy0 < -2.15f) {
                        m[0] = max(if (tcy0 < -2.25f) 0.31f else 0.28f, m[0] - (if (tcy0 < -2.25f) 0.02f else 0.08f))
                        m[1] += if (tcy0 < -2.25f) 0.06f else 0.20f
                        m[8] = max(-0.76f, tcx0 - (if (tcy0 < -2.25f) 0.01f else 0.04f))
                        if (tcy0 >= -2.25f) m[9] -= 0.02f
                    } else {
                        m[0] = max(0.24f, m[0] - 0.10f); m[1] += 0.22f; m[8] = max(-0.78f, tcx0 - 0.06f); m[9] -= 0.05f
                    }
                }
                place in setOf("velar", "uvular", "palatal") && isStopLike -> { m[0] -= 0.28f; m[1] += 0.20f; m[8] -= 0.20f; m[9] += 0.14f }
                place == "pharyngeal" -> { m[0] = max(0.16f, m[0] - 0.08f); m[1] += 0.18f; m[8] = max(-0.90f, m[8] - 0.07f); m[9] -= 0.10f }
                else -> { m[0] -= 0.28f; m[1] += 0.20f; m[8] -= 0.22f; m[9] -= 0.14f }
            }
        }

        if (active('ʷ') || active('ꟹ') || active('ᶣ') || active('\u0339')) {
            val strongW = active('ʷ') || active('ᶣ')
            val openProtrude = active('ꟹ') && !strongW
            if (kind == "vowel") {
                val lp0 = m[4]; val ld0 = m[5]; val ja0 = m[3]; val tcx0 = m[8]; val tcy0 = m[9]; val tby0 = m[13]
                if (lp0 >= 0.45f && ld0 <= 0.50f) {
                    m[4] = min(1f, max(lp0 + 0.25f, 0.94f))
                    m[5] = max(0.23f, min(ld0 - 0.05f, 0.27f))
                } else {
                    m[4] = min(0.98f, max(lp0 + (if (openProtrude) 0.58f else 0.68f), if (strongW) 0.90f else if (openProtrude) 0.78f else 0.88f))
                    m[5] = if ((ja0 < -5.15f && tcy0 < -1.85f) || openProtrude) {
                        max(0.26f, min(ld0, if (strongW) 0.50f else if (openProtrude) 0.48f else 0.56f))
                    } else {
                        max(0.23f, min(ld0, if (strongW) 0.25f else 0.26f))
                    }
                    if (tcx0 > 2.15f && tcy0 > -1.45f && lp0 < 0.30f) {
                        m[8] -= 0.14f
                        if (tby0 > 0.60f) m[13] -= 0.35f
                    }
                }
            } else if (place in setOf("bilabial", "labiodental")) {
                when {
                    isStopLike -> {
                        m[4] = max(m[4] + (if (strongW) 0.65f else if (openProtrude) 0.52f else 0.42f), if (strongW) 0.74f else if (openProtrude) 0.56f else 0.45f)
                        if (strongW) { m[8] -= 0.18f; m[9] += 0.12f }
                    }
                    isFricLike -> {
                        if (place == "bilabial") {
                            m[4] = max(m[4] + (if (strongW) 0.58f else if (openProtrude) 0.50f else 0.42f), if (strongW) 0.62f else if (openProtrude) 0.52f else 0.42f)
                            m[5] = max(m[5] + (if (strongW) 0.14f else 0.12f), 0.17f)
                        } else {
                            m[4] = max(m[4] + (if (strongW) 0.68f else if (openProtrude) 0.52f else 0.42f), if (strongW) 0.35f else if (openProtrude) 0.20f else 0.05f)
                            m[5] = max(m[5] + 0.10f, 0.65f)
                        }
                        if (strongW) { m[8] -= 0.15f; m[9] += 0.10f }
                    }
                    else -> {
                        m[4] = max(m[4] + (if (strongW) 0.60f else if (openProtrude) 0.50f else 0.40f), if (strongW) 0.65f else if (openProtrude) 0.52f else 0.40f)
                        m[5] = max(0.24f, min(m[5], 0.40f))
                    }
                }
            } else {
                m[4] = max(m[4] + (if (strongW) 0.68f else if (openProtrude) 0.56f else 0.45f), if (strongW) 0.74f else if (openProtrude) 0.58f else 0.48f)
                m[5] = max(0.28f, min(m[5] - (if (strongW) 0.28f else if (openProtrude) 0.20f else 0.18f), if (strongW) 0.34f else if (openProtrude) 0.46f else 0.42f))
                if (!isStopLike && m[2] < -0.25f && m[3] > -3.10f) { m[2] = max(m[2], -0.20f); m[3] = min(m[3], -3.05f) }
                if (place == "velar" && isLateral) { m[6] = max(m[6], 0.90f); m[9] = min(m[9], -0.72f); if (m[3] > -3.10f) m[3] = -3.30f }
                if (strongW) {
                    if (place in setOf("coronal", "retroflex", "glottal")) m[8] -= 0.16f
                    else if (place == "velar" && !isLateral && !isFricLike) m[8] -= 0.18f
                }
            }
        }
        if (active('ᵝ')) {
            if (kind == "vowel") {
                m[4] = min(m[4], 0.08f); m[5] = max(0.28f, min(m[5] - 0.30f, 0.48f))
                if (base == "ɯ") m[8] = if (active('\u031f')) max(m[8], 0.35f) else m[8] + 0.28f * (0.85f - m[8])
            } else if (place in setOf("bilabial", "labiodental") && isStopLike) {
                m[4] = min(m[4], 0.05f)
            } else {
                m[4] = min(m[4], 0.08f); m[5] = max(0.24f, min(m[5] - 0.32f, 0.42f))
            }
        }
        if (active('\u031c')) {
            if (kind == "vowel") {
                val lp0 = m[4]; val ld0 = m[5]
                if (lp0 > 0.25f || ld0 < 0.50f) {
                    m[4] = min(lp0 - 0.62f, 0.05f)
                    m[5] = max(ld0 + 0.45f, if (m[3] >= -5.0f) 0.72f else 0.90f)
                } else {
                    m[4] = max(-0.85f, lp0 - 0.35f); m[5] = min(3.20f, ld0 + 0.25f)
                }
            } else if (place in setOf("bilabial", "labiodental") && isStopLike) {
                m[4] -= 0.38f; m[3] = max(m[3], -3.50f); m[5] = min(m[5], -0.60f)
            } else if (place in setOf("bilabial", "labiodental") && isFricLike) {
                m[4] -= 0.26f; m[5] += if (place == "bilabial") 0.22f else 0.10f
            } else {
                m[4] -= 0.38f; m[5] += 0.22f
            }
        }
        if (active('ʲ') || active('ᶨ') || active('ᶣ')) {
            when {
                kind == "vowel" -> {
                    val tcx0 = m[8]; val tcy0 = m[9]
                    m[8] = tcx0 + 0.38f * (2.40f - tcx0)
                    if (tcy0 < -1.35f) m[9] = min(-1.25f, tcy0 + 0.30f) else if (tcx0 < 1.80f) m[9] = min(tcy0, -1.25f)
                    m[12] += 0.30f * (3.45f - m[12])
                    if (tcy0 < -1.25f) m[13] = min(1.10f, m[13] + 0.25f)
                }
                place in setOf("bilabial", "labiodental") -> {
                    m[8] = max(m[8] + 0.85f, 2.10f); m[9] = max(m[9] + 1.20f, -0.80f)
                    m[12] = max(m[12] + 0.90f, 3.60f); m[13] = max(m[13] + 1.00f, 0.92f)
                    m[11] = min(m[11], -0.45f)
                    if (isFricLike) m[5] += if (place == "bilabial") 0.12f else 0.08f
                }
                place in setOf("coronal", "retroflex") -> {
                    m[8] = max(m[8] + 0.48f, 1.62f); m[9] = max(m[9] + 0.72f, -1.18f)
                    m[12] = max(m[12] + 0.38f, 2.95f); m[13] = max(m[13] + 0.48f, 0.55f); m[14] = max(m[14], 0.22f)
                }
                place in setOf("velar", "uvular") -> {
                    m[8] = max(m[8] + 0.85f, 1.48f)
                    when {
                        isStopLike -> m[9] = max(m[9] + 0.22f, -0.35f)
                        isFricLike -> m[9] = min(m[9] - 0.05f, -0.58f)
                        isLateral -> { m[6] = max(m[6], 0.85f); m[9] = min(m[9], -0.55f) }
                        else -> m[9] = min(m[9] + 0.10f, -0.85f)
                    }
                    m[12] = min(5.40f, max(m[12] + 0.55f, 3.05f))
                    m[13] = max(m[13] + (if (isFricLike) 0.30f else 0.55f), 0.85f)
                }
                place in setOf("alveolopalatal", "palatal") -> {
                    m[8] += 0.18f
                    if (isLateral) { if (m[13] > 1.70f) m[13] -= 0.08f }
                    else { m[9] += if (isStopLike) 0.12f else 0.04f; m[13] += if (isStopLike) 0.15f else 0.06f }
                }
                else -> { m[8] = max(m[8] + 0.70f, 1.85f); m[9] = max(m[9] + 0.95f, -0.95f); m[12] = max(m[12] + 0.70f, 3.35f); m[13] = max(m[13] + 0.80f, 0.80f) }
            }
        }
        if (active('ᶤ')) {
            if (kind == "vowel") {
                val tcx0 = m[8]; val tcy0 = m[9]
                m[8] = tcx0 + 0.25f * (0.85f - tcx0)
                if (tcy0 < -1.35f) m[9] = min(-1.25f, tcy0 + 0.18f)
                m[12] += 0.22f * (3.00f - m[12])
            } else {
                m[8] = max(m[8] + 0.32f, 0.75f); m[9] = max(m[9] + 0.40f, -1.25f); m[12] = max(m[12] + 0.25f, 2.75f); m[13] = max(m[13] + 0.30f, 0.35f)
            }
        }
        if (active('ᵚ')) {
            when {
                kind == "vowel" -> { m[8] = m[8] + 0.25f * (-0.38f - m[8]); m[9] = min(-1.12f, max(m[9], -1.55f)) }
                place in setOf("velar", "uvular") -> { m[8] -= 0.18f; m[9] = min(m[9] + (if (isStopLike) 0.08f else 0.02f), -0.68f) }
                else -> { m[8] = min(m[8] - 0.36f, 0.20f); m[9] = max(m[9] + 0.24f, -1.18f) }
            }
        }
        if (active('ˠ') || active('\u0334')) {
            when {
                kind == "vowel" -> {
                    val tcx0 = m[8]; val tcy0 = m[9]
                    if (tcx0 > 0.05f) m[8] = max(-0.20f, tcx0 - min(0.85f, 0.55f * tcx0))
                    else if (tcx0 > -0.60f) m[8] = max(-0.68f, tcx0 - 0.08f)
                    m[9] = if (tcy0 < -1.42f) min(-1.35f, tcy0 + 0.35f) else min(tcy0, -1.30f)
                    if (active('\u0334')) m[0] = max(0.22f, m[0] - 0.12f)
                }
                place in setOf("bilabial", "labiodental") -> {
                    m[8] = min(m[8] - 0.85f, 0.15f); m[9] = max(m[9] + 0.75f, -0.88f)
                    if (isFricLike) m[5] += if (place == "bilabial") 0.12f else 0.09f
                }
                place in setOf("coronal", "retroflex") -> { m[8] = min(m[8] - 0.65f, 0.28f); m[9] = max(m[9] + 0.52f, -1.05f); m[13] -= 0.24f }
                place in setOf("alveolopalatal", "palatal") -> { m[8] -= 0.35f; m[9] += if (isStopLike) 0.18f else 0.05f }
                place in setOf("velar", "uvular") -> when {
                    isStopLike -> { m[8] -= 0.25f; m[9] += 0.15f }
                    isLateral -> { m[8] -= 0.35f; m[6] = max(m[6], 0.85f); m[9] = min(m[9], -0.55f) }
                    else -> { m[8] -= 0.28f; m[9] = min(m[9] + 0.06f, -0.65f) }
                }
                place == "pharyngeal" -> { m[8] = max(-0.90f, m[8] - 0.06f); m[9] = min(-1.25f, m[9] + 0.45f) }
                else -> { m[8] = min(m[8] - 0.60f, 0.25f); m[9] = max(m[9] + 0.45f, -1.05f) }
            }
            if (active('\u0334') && kind != "vowel") {
                m[0] = max(if (place == "pharyngeal") 0.16f else 0.10f, m[0] - (if (place == "pharyngeal") 0.06f else 0.16f))
            }
        }
        if (active('ˤ') || active('ˁ')) {
            when {
                kind == "vowel" -> {
                    val tcx0 = m[8]; val tcy0 = m[9]
                    if (tcx0 > -0.15f) {
                        m[0] = max(0.22f, m[0] - 0.24f); m[1] += 0.18f
                        m[8] = max(-0.58f, tcx0 - min(0.75f, 0.55f * (tcx0 + 0.55f)))
                        m[9] = min(tcy0 - 0.16f, -1.55f)
                    } else if (tcy0 < -2.15f) {
                        m[0] = max(if (tcy0 < -2.25f) 0.31f else 0.28f, m[0] - (if (tcy0 < -2.25f) 0.02f else 0.08f))
                        m[1] += if (tcy0 < -2.25f) 0.06f else 0.20f
                        m[8] = max(-0.76f, tcx0 - (if (tcy0 < -2.25f) 0.01f else 0.04f))
                        if (tcy0 >= -2.25f) m[9] -= 0.02f
                    } else {
                        m[0] = max(0.24f, m[0] - 0.10f); m[1] += 0.20f; m[8] = max(-0.76f, tcx0 - 0.05f); m[9] -= 0.05f
                    }
                }
                place in setOf("bilabial", "labiodental") -> {
                    m[0] = min(m[0] - 0.42f, 0.05f); m[1] += 0.18f; m[8] = min(m[8] - 0.85f, -0.45f); m[9] = min(m[9] - 0.30f, -1.55f)
                    if (isFricLike) m[5] += if (place == "bilabial") 0.10f else 0.08f
                }
                place in setOf("coronal", "retroflex") -> {
                    m[0] = min(m[0] - 0.38f, 0.08f); m[8] = min(m[8] - 0.72f, -0.32f); m[9] = min(m[9] - 0.22f, -1.45f); m[13] -= 0.28f
                }
                place in setOf("velar", "uvular") -> {
                    m[0] = min(m[0] - 0.30f, 0.12f)
                    when {
                        isStopLike -> { m[8] -= 0.45f; m[9] += 0.10f }
                        isFricLike -> { m[8] -= 0.32f; m[9] -= 0.12f }
                        isLateral -> { m[8] -= 0.30f; m[6] = max(m[6], 0.85f); m[9] = min(m[9], -0.55f) }
                        else -> { m[8] -= 0.35f; m[9] -= 0.10f }
                    }
                }
                place == "pharyngeal" -> { m[0] = max(0.16f, m[0] - 0.08f); m[1] += 0.16f; m[8] = max(-0.90f, m[8] - 0.08f); m[9] -= 0.12f }
                else -> { m[0] = min(m[0] - 0.35f, 0.10f); m[8] = min(m[8] - 0.65f, -0.35f); m[9] = min(m[9] - 0.25f, -1.45f) }
            }
        }
        if (active('ʶ') && !(active('ˤ') || active('ˁ'))) { m[0] = max(0.18f, m[0] - 0.18f); m[8] = max(-0.72f, m[8] - 0.32f); m[9] -= 0.08f }
        if (active('˞') || active('ʴ')) {
            when {
                kind == "vowel" -> {
                    m[10] = min(m[10] - 0.85f, 3.35f)
                    m[11] = if (m[8] > 1.80f && m[9] > -1.15f) {
                        m[9] -= 0.45f; max(m[11] + 0.55f, 0.10f)
                    } else {
                        max(m[11] + 0.85f, 0.55f)
                    }
                    m[12] -= 0.30f; m[13] -= 0.25f; m[4] += 0.18f
                }
                place in setOf("coronal", "retroflex", "alveolopalatal") -> { m[10] -= 0.40f; m[11] += 0.35f }
                else -> { m[10] = min(m[10] - 0.90f, 3.35f); m[11] = max(m[11] + 0.85f, 0.55f); m[12] -= 0.30f; m[13] -= 0.25f; m[4] += 0.18f }
            }
        }
        if (active('\u0303')) {
            when {
                info.isObstruent -> { m[7] = max(m[7], 0.28f); m[6] = min(m[6], 0.86f) }
                kind == "vowel" -> {
                    m[7] = max(m[7], 0.58f); m[6] = max(m[6], 0.98f)
                    if (m[9] > -1.30f && m[8] < 1.60f) {
                        if (m[9] > -1.15f && m[8] < 0.70f) { m[9] -= 0.36f; m[8] += 0.08f }
                        else if (m[9] > -1.15f) { m[9] -= 0.28f; m[13] -= 0.12f }
                        else m[9] -= 0.18f
                    } else if (m[9] > -1.60f && m[8] < 0.70f) {
                        m[9] -= 0.22f
                    }
                }
                else -> {
                    m[7] = max(m[7], 0.58f)
                    if (place == "velar" || (m[9] > -1.35f && m[8] < 1.20f)) {
                        m[6] = max(m[6], 0.92f)
                        if (m[9] > -1.35f && m[8] < 1.20f) { m[9] -= 0.36f; m[8] += 0.08f }
                    } else {
                        m[6] = min(m[6], 0.80f)
                    }
                }
            }
        }
        if ((active('\u0329') || active('\u030d')) && info.isObstruent) {
            if (m[11] > 0.35f) m[11] -= 0.08f
            m[3] = min(m[3], -2.80f)
        }
        if (active('ⁿ') && isStopLike) { m[7] = max(m[7], 0.55f); m[6] = max(m[6], 0.85f) }
        if (active('ˡ') && isStopLike) { m[16] = min(m[16], -0.82f); m[15] = min(m[15], 0.0f) }

        for (j in 0 until 17) {
            out[j] += m[j] - tractDeltaBase[j]
        }

        // Native M33 tongue-root & larynx height rules
        if (active('\u0318')) { out[17] += 0.45f; out[18] += 0.15f; out[19] -= 0.12f }
        if (active('\u0319')) {
            val rtrScale = if (kind == "vowel") {
                when {
                    tcx0In > -0.15f -> 1.0f
                    tcy0In < -2.25f -> 0.25f
                    tcy0In < -2.15f -> 0.35f
                    else -> 0.36f
                }
            } else {
                1.0f
            }
            out[17] -= 0.45f * rtrScale
            out[18] -= 0.18f * rtrScale
            out[19] += 0.12f * rtrScale
        }
        if (active('ˤ') || active('ˁ')) { out[17] -= 0.65f; out[18] -= 0.25f; out[19] += 0.18f }
        if (active('ʶ') && !(active('ˤ') || active('ˁ'))) { out[17] -= 0.40f; out[18] -= 0.14f; out[19] += 0.10f }
        if (active('ᵚ')) out[17] -= 0.18f
        if (active('\u0334')) { out[17] -= 0.35f; out[18] -= 0.10f }
        if (active('ʼ')) { out[19] = max(out[19] + 0.55f, 0.45f); out[20] = max(out[20], 950f); out[25] = 0f }

        // Port M27 glottis/pressure updates before M33 source overlays (matching m33_onnx_runtime.py:3196-3207).
        val isVoicedAspStop = active('ʰ') && info.voiced && info.isPlosiveOrAffric
        if (active('\u0325') || active('\u030a')) {
            out[25] = 0f
            out[21] = max(out[21], 0.16f); out[22] = max(out[22], 0.16f)
            out[20] = max(out[20], 760f)
        }
        if (active('\u032c')) {
            out[20] = max(out[20], 780f); out[25] = max(out[25], 0.90f)
            out[21] = min(out[21], 0.042f); out[22] = min(out[22], 0.042f); out[23] = min(out[23], 0.025f)
        }
        if (active('\u0324') || active('ʱ') || isVoicedAspStop) {
            out[21] = max(out[21], 0.085f); out[22] = max(out[22], 0.085f); out[23] = max(out[23], 0.105f)
            out[24] = min(out[24], 0.72f); out[25] = min(out[25], 0.76f)
            out[26] = max(out[26], 28f); out[32] = max(out[32], 18f)
        }
        if (active('ˀ') && !active('\u0330') && !info.isGlottalStop) {
            out[20] = min(out[20], 620f)
            out[21] = min(out[21], 0.014f); out[22] = min(out[22], 0.014f); out[23] = min(out[23], 0.008f)
            out[24] = max(out[24], 1.55f); out[26] = max(out[26], 35f); out[32] = max(out[32], 35f)
        }
        if (active('\u0330')) {
            out[20] = min(out[20], 540f)
            out[21] = min(out[21], 0.005f); out[22] = min(out[22], 0.005f); out[23] = min(out[23], 0f)
            out[24] = max(out[24], 2.20f); out[26] = max(out[26], 70f); out[32] = max(out[32], 70f)
        }
        if (active('\u0348')) {
            out[20] = max(out[20], 880f)
            out[21] = min(out[21], 0.015f); out[22] = min(out[22], 0.015f); out[23] = min(out[23], 0f)
            out[24] = max(out[24], 1.55f)
        }

        // Glottal & M33 G2019 source rules in exact m33_onnx_runtime.py order
        if (active('\u0348')) {
            out[19] = max(out[19] + 0.15f, 0.12f); out[20] = max(out[20], 900f)
            out[21] = min(out[21], 0.015f); out[22] = min(out[22], 0.015f); out[23] = min(out[23], 0f)
            out[24] = max(out[24], 1.55f); out[28] = max(out[28], 0.30f); out[29] = min(out[29], 0.10f); out[30] = min(out[30], 0.04f)
        }
        if (active('\u0324') || active('ʱ') || isVoicedAspStop) {
            if (active('ʱ') || isVoicedAspStop) {
                val vaSrc = if (manner == "affricate" && !active('\u0324')) {
                    CALIBRATED_VOICED_ASP_AFFRIC_REL_SOURCE13
                } else {
                    CALIBRATED_VOICED_ASP_SOURCE13
                }
                for (k in 0 until 13) out[20 + k] = vaSrc[k]
                out[20] = max(phys33[20], vaSrc[0])
                if (!(active('ʼ') || active('\u0319') || active('ˤ') || active('ˁ'))) {
                    out[19] -= 0.12f
                }
            } else {
                val isRoundedBreathyVowel = active('\u0324') &&
                    kind == "vowel" &&
                    base in setOf("o", "u", "ɔ", "ʊ", "ø", "œ", "ɒ", "ɵ", "ʉ", "y", "ʏ", "ɶ")
                out[21] = max(out[21], 0.075f); out[22] = max(out[22], 0.054f)
                out[23] = max(out[23], if (isRoundedBreathyVowel) 0.095f else 0.075f)
                out[25] = min(out[25], if (isRoundedBreathyVowel) 0.36f else 0.42f)
                out[28] = min(out[28], -0.04f)
                out[30] = max(out[30], if (isRoundedBreathyVowel) 0.68f else 0.52f)
                out[31] = if (isRoundedBreathyVowel) 0.05f else 0.03f
                if (isRoundedBreathyVowel) out[20] = max(out[20], 1060f)
            }
        }
        if (active('ˀ') && !active('\u0330') && !info.isGlottalStop) {
            out[21] = min(out[21], 0.015f); out[22] = min(out[22], 0.015f); out[23] = min(out[23], 0.006f)
            out[24] = max(out[24], 1.50f); out[27] = max(out[27], 0.25f); out[28] = max(out[28], 0.28f)
        }
        if (active('\u0330')) {
            for (k in 0 until 13) out[20 + k] = CALIBRATED_CREAKY_SOURCE13[k]
        }
        if (active('\u0325') || active('\u030a')) {
            if (info.isNasal) {
                out[6] = max(out[6], 0.82f)
                out[7] = max(out[7], 0.85f)
                out[20] = max(out[20], 1060f)
                out[21] = 0.130f
                out[22] = 0.135f
                out[23] = 0.072f
                out[25] = -0.06f
                out[30] = max(out[30], 0.72f)
                out[31] = -0.18f
            } else {
                out[25] = -0.40f
                if (!info.isPlosiveOrAffric && manner != "fricative") {
                    out[21] = max(out[21], 0.28f); out[22] = max(out[22], 0.28f); out[23] = max(out[23], 0.23f)
                    out[30] = max(out[30], 0.26f); out[31] = min(out[31], -0.58f)
                } else {
                    out[30] = max(out[30], 0.26f)
                }
            }
        }
        if (active('\u032c')) {
            out[20] = max(out[20], 780f); out[25] = max(out[25], 0.90f)
            out[21] = min(out[21], 0.042f); out[22] = min(out[22], 0.042f); out[23] = min(out[23], 0.025f)
        }
        if (active('\u031a')) { out[20] = min(out[20], 320f); out[30] = 0f }

        for (j in 0 until M33Contract.M33_WIDTH) {
            out[j] = out[j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
        }
        return out
    }
}

data class VoqsMorphProfile(
    val presetId: VoqsPresetId,
    val jsonKey: String,
    val fallbackSource14Pa: DoubleArray,
    val f0ShiftSemitones: Double? = 0.0,
    val f0TargetHz: Double? = null,
    val f0MinLiftSemitones: Double = 0.0,
    val defaultF0Coupling: Boolean = false,
    val isVoicelessTarget: Boolean = false,
    val supportsCreakIrregularity: Boolean = false,
    val defaultCreakIrregularity: Double = 0.30,
    val f0JitterRatio: Double = 0.0,
    val prPulseRatio: Double = 0.0,
    val larynxHyDeltaCm: Double = 0.0,
    val prModulationRatio: Double = 0.65,
    val lhOverrideCm: Double? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoqsMorphProfile) return false
        return presetId == other.presetId &&
            jsonKey == other.jsonKey &&
            fallbackSource14Pa.contentEquals(other.fallbackSource14Pa)
    }

    override fun hashCode(): Int = 31 * presetId.hashCode() + fallbackSource14Pa.contentHashCode()
}

val VOQS_MORPH_PROFILES: Map<VoqsPresetId, VoqsMorphProfile> = listOf(
    VoqsMorphProfile(
        presetId = VoqsPresetId.MODAL,
        jsonKey = "modal",
        fallbackSource14Pa = doubleArrayOf(1020.0, 0.037, 0.036, 0.013, 1.36, 0.93, 7.0, 0.0, 0.22, 0.015, 0.01, 0.06, 0.8, 0.05),
        f0ShiftSemitones = 0.0,
        defaultF0Coupling = false,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.BREATHY,
        jsonKey = "breathy",
        fallbackSource14Pa = doubleArrayOf(920.0, 0.074, 0.056, 0.072, 1.45, 0.55, 6.8, 0.0, -0.34, 0.18, 0.38, 0.08, 0.9, -0.04),
        f0ShiftSemitones = -0.5,
        defaultF0Coupling = false,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.PRESSED,
        jsonKey = "pressed",
        fallbackSource14Pa = doubleArrayOf(1220.0, 0.020, 0.020, 0.002, 1.52, 0.94, 5.5, 0.0, 0.34, 0.0, 0.0, 0.0, 0.5, 0.12),
        f0ShiftSemitones = 1.0,
        defaultF0Coupling = false,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.CREAKY,
        jsonKey = "creaky",
        fallbackSource14Pa = doubleArrayOf(780.0, 0.030, 0.028, 0.004, 1.58, 0.84, 10.0, 0.38, 0.24, 0.01, 0.0, -0.25, 1.5, 0.0),
        f0ShiftSemitones = -12.0,
        f0TargetHz = 66.0,
        f0JitterRatio = 0.08,
        prPulseRatio = 0.18,
        supportsCreakIrregularity = true,
        defaultF0Coupling = true,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.FALSETTO,
        jsonKey = "falsetto",
        fallbackSource14Pa = doubleArrayOf(880.0, 0.046, 0.046, 0.020, 0.76, 0.68, 7.0, 0.0, 0.05, 0.60, 0.03, 0.0, 0.5, 0.04),
        f0ShiftSemitones = 10.0,
        f0TargetHz = 400.0,
        f0MinLiftSemitones = 8.0,
        defaultF0Coupling = true,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.WHISPERY,
        jsonKey = "whispery",
        fallbackSource14Pa = doubleArrayOf(1000.0, 0.102, 0.068, 0.130, 1.68, 0.15, 7.0, 0.0, -0.14, 0.03, 0.90, 0.45, 0.8, 0.16),
        f0ShiftSemitones = 0.0,
        defaultF0Coupling = false,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.WHISPER,
        jsonKey = "whisper",
        fallbackSource14Pa = doubleArrayOf(880.0, 0.098, 0.064, 0.115, 1.70, -0.85, 0.0, 0.0, 0.0, 0.0, 0.86, 0.48, 0.0, 0.22),
        f0ShiftSemitones = 0.0,
        defaultF0Coupling = false,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.VOICELESS,
        jsonKey = "voiceless",
        fallbackSource14Pa = doubleArrayOf(680.0, 0.280, 0.280, 0.230, 1.22, -0.40, 0.0, 0.0, 0.0, 0.0, 0.26, -0.58, 0.0, 0.0),
        f0ShiftSemitones = 0.0,
        defaultF0Coupling = false,
        isVoicelessTarget = true,
        prModulationRatio = 0.72,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.CREAK,
        jsonKey = "creak",
        fallbackSource14Pa = doubleArrayOf(640.0, 0.032, 0.032, 0.004, 1.74, 0.72, 12.0, 0.52, 0.24, 0.01, 0.0, -0.35, 1.8, -0.10),
        f0ShiftSemitones = -12.0,
        f0TargetHz = 34.0,
        f0JitterRatio = 0.12,
        prPulseRatio = 0.28,
        supportsCreakIrregularity = true,
        defaultF0Coupling = true,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.WHISPERY_CREAKY,
        jsonKey = "whispery_creaky",
        fallbackSource14Pa = doubleArrayOf(1280.0, 0.066, 0.046, 0.076, 1.74, 0.50, 12.0, 0.56, 0.10, 0.02, 0.68, 0.12, 2.8, -0.06),
        f0ShiftSemitones = -12.0,
        f0TargetHz = 60.0,
        f0JitterRatio = 0.09,
        prPulseRatio = 0.16,
        supportsCreakIrregularity = true,
        defaultF0Coupling = true,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.WHISPERY_FALSETTO,
        jsonKey = "whispery_falsetto",
        fallbackSource14Pa = doubleArrayOf(1060.0, 0.076, 0.052, 0.076, 0.78, 0.30, 8.0, 0.0, -0.14, 0.64, 0.52, 0.12, 1.1, 0.0),
        f0ShiftSemitones = 8.0,
        f0TargetHz = 360.0,
        f0MinLiftSemitones = 7.0,
        defaultF0Coupling = true,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.CREAKY_FALSETTO,
        jsonKey = "creaky_falsetto",
        fallbackSource14Pa = doubleArrayOf(820.0, 0.036, 0.036, 0.014, 0.88, 0.72, 16.0, 0.82, 0.05, 0.68, 0.02, -0.12, 18.0, 0.03),
        f0ShiftSemitones = 7.0,
        f0TargetHz = 340.0,
        f0MinLiftSemitones = 6.0,
        f0JitterRatio = 0.09,
        prPulseRatio = 0.28,
        supportsCreakIrregularity = true,
        defaultF0Coupling = true,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.WHISPERY_CREAKY_FALSETTO,
        jsonKey = "whispery_creaky_falsetto",
        fallbackSource14Pa = doubleArrayOf(1080.0, 0.092, 0.064, 0.125, 1.02, 0.28, 15.0, 0.80, -0.08, 0.62, 0.80, 0.06, 16.0, 0.0),
        f0ShiftSemitones = 6.5,
        f0TargetHz = 310.0,
        f0MinLiftSemitones = 5.5,
        f0JitterRatio = 0.09,
        prPulseRatio = 0.28,
        supportsCreakIrregularity = true,
        defaultF0Coupling = true,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.RAISED_LARYNX,
        jsonKey = "raised_larynx",
        fallbackSource14Pa = doubleArrayOf(1080.0, 0.036, 0.036, 0.014, 1.38, 0.93, 6.5, 0.0, 0.28, 0.02, 0.01, 0.08, 0.8, 0.85),
        f0ShiftSemitones = 1.2,
        larynxHyDeltaCm = 0.25,
        lhOverrideCm = 0.85,
    ),
    VoqsMorphProfile(
        presetId = VoqsPresetId.LOWERED_LARYNX,
        jsonKey = "lowered_larynx",
        fallbackSource14Pa = doubleArrayOf(980.0, 0.048, 0.048, 0.017, 1.26, 0.89, 8.5, 0.0, 0.16, 0.03, 0.01, -0.12, 1.5, -0.85),
        f0ShiftSemitones = -1.2,
        larynxHyDeltaCm = -0.25,
        lhOverrideCm = -0.85,
    ),
).associateBy { it.presetId }

package com.voxfigura.android.core.domain

enum class ModelPackId(
    val id: String,
    val titleZh: String,
    val subtitleZh: String,
    val requiredForSynthesis: Boolean,
) {
    CORE_SYNTH(
        id = "core-synth",
        titleZh = "核心神经语音合成包",
        subtitleZh = "Text2Prosody + IPA2Tract + Tract2Area + Tract2Vox (4 模 80.14 MiB)",
        requiredForSynthesis = true,
    ),
    MIRROR_INVERSION(
        id = "mirror-inversion",
        titleZh = "声道重建与音素对齐包",
        subtitleZh = "Vox2Tract-Lite + Vox2Align-Lite v2 (2 模 60.27 MiB)",
        requiredForSynthesis = false,
    ),
    DENOISE(
        id = "denoise",
        titleZh = "48 kHz 语音增强降噪",
        subtitleZh = "DPDFNet2 高解析擦音保护降噪 (10.01 MiB)",
        requiredForSynthesis = false,
    ),
    VOICE_CLONE(
        id = "voice-clone",
        titleZh = "端侧音色声纹扩展",
        subtitleZh = "Vox2Spk-Lite 512 维说话人编码器 (8.79 MiB)",
        requiredForSynthesis = false,
    ),
    IPA_RECORDINGS(
        id = "ipa-recordings",
        titleZh = "国际音标实录轨迹参考库",
        subtitleZh = "真实发音人参考构音证据包 (1.95 MiB)",
        requiredForSynthesis = false,
    ),
}

sealed interface PackInstallState {
    data object NotInstalled : PackInstallState
    data class Downloading(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val currentFile: String,
        val mirrorLabel: String,
    ) : PackInstallState
    data object Verifying : PackInstallState
    data class Installed(
        val totalBytes: Long,
        val isBundled: Boolean = false,
    ) : PackInstallState
    data class Failed(val message: String) : PackInstallState
}

data class ArticulatoryTrack50Hz(
    val frames: Int,
    val m33PhysFlat: FloatArray,
    val f0Hz: FloatArray,
    val voiced: FloatArray,
    val phoneSpans: List<PhoneSpan> = emptyList(),
) {
    init {
        require(frames >= 0) { "frames must be >= 0" }
        require(m33PhysFlat.size == frames * M33Contract.M33_WIDTH) {
            "m33PhysFlat length ${m33PhysFlat.size} != ${frames * M33Contract.M33_WIDTH}"
        }
        require(f0Hz.size == frames) { "f0Hz length ${f0Hz.size} != $frames" }
        require(voiced.size == frames) { "voiced length ${voiced.size} != $frames" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArticulatoryTrack50Hz) return false
        return frames == other.frames &&
            m33PhysFlat.contentEquals(other.m33PhysFlat) &&
            f0Hz.contentEquals(other.f0Hz) &&
            voiced.contentEquals(other.voiced) &&
            phoneSpans == other.phoneSpans
    }

    override fun hashCode(): Int {
        var result = frames
        result = 31 * result + m33PhysFlat.contentHashCode()
        result = 31 * result + f0Hz.contentHashCode()
        result = 31 * result + voiced.contentHashCode()
        result = 31 * result + phoneSpans.hashCode()
        return result
    }
}

data class PhoneSpan(
    val startFrame50Hz: Int,
    val endFrame50Hz: Int,
    val ipa: String,
    val phase: String = "",
)

data class AudioFrontend16kResult(
    val frames50Hz: Int,
    val acoustic165Flat: FloatArray,
    val pitch4Flat: FloatArray,
    val f0Hz: FloatArray,
    val voiced: FloatArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioFrontend16kResult) return false
        return frames50Hz == other.frames50Hz &&
            acoustic165Flat.contentEquals(other.acoustic165Flat) &&
            pitch4Flat.contentEquals(other.pitch4Flat) &&
            f0Hz.contentEquals(other.f0Hz) &&
            voiced.contentEquals(other.voiced)
    }

    override fun hashCode(): Int {
        var result = frames50Hz
        result = 31 * result + acoustic165Flat.contentHashCode()
        result = 31 * result + pitch4Flat.contentHashCode()
        result = 31 * result + f0Hz.contentHashCode()
        result = 31 * result + voiced.contentHashCode()
        return result
    }
}

/**
 * Reserved interface for v0.2 Mirror inversion (Vox2Tract / Vox2Align / SwiftF0).
 */
interface AudioFrontend16k {
    suspend fun extractFeatures(pcm16k: FloatArray): AudioFrontend16kResult
}

enum class VoqsPresetId(val tag: String, val labelZh: String) {
    MODAL("V", "常态浊声"),
    BREATHY("V̤", "气声"),
    PRESSED("V͈", "紧声"),
    CREAKY("V̰", "嘎裂声"),
    FALSETTO("F", "假声"),
    WHISPERY("Ṿ", "耳语声"),
    WHISPER("W", "耳语"),
    VOICELESS("V̥", "清化"),
    CREAK("C", "嘎裂"),
    WHISPERY_CREAKY("V̰̣", "耳语嘎裂声"),
    WHISPERY_FALSETTO("F̣", "耳语假声"),
    CREAKY_FALSETTO("F̰", "嘎裂假声"),
    WHISPERY_CREAKY_FALSETTO("F̰̣", "耳语嘎裂假声"),
    RAISED_LARYNX("L̝", "喉位偏高声"),
    LOWERED_LARYNX("L̞", "喉位偏低声"),
}

enum class ToneLabelKind(val badgeZh: String) {
    LEXICAL_CITATION("本调"),
    RULE_SANDHI("规则变调"),
    HISTORICAL_RECON("历史拟音"),
    PITCH_ACCENT("高低音调"),
    PHONOLOGICAL_RULE("语流音变"),
    LEXICAL_TRANSCRIPTION("词典记音"),
}

enum class LexiconLanguage(val code: String, val labelZh: String) {
    MANDARIN("zh", "普通话"),
    CANTONESE("yue", "粤语"),
    SINITIC_DIALECT("sinitic", "汉语方言"),
    HISTORICAL_CHINESE("ltc", "古汉语拟音"),
    JAPANESE("ja", "日语"),
    KOREAN("ko", "韩语"),
    ENGLISH("en", "英语"),
    SPANISH("es", "西班牙语"),
}

enum class SpeakerProfile(
    val id: String,
    val labelZh: String,
    val defaultBaseF0Hz: Float,
    val assetRel: String,
) {
    MALE_JD2("jd2-male", "男声 JD2", 145f, "acoustic/synthesis-preview-embedding.f32"),
    FEMALE("female", "女声", 225f, "acoustic/synthesis-female-embedding.f32"),
}

data class SynthesisSyllableInput(
    val text: String,
    val phones: List<String>,
    val tone: String = "",
    val langHint: String = "ipa",
    val pauseMs: Float = 0f,
    val phraseEnd: Boolean = false,
    val isQuestion: Boolean = false,
    val explicitTone: Boolean = false,
    val accentPhraseEnd: Boolean = false,
)

data class VtlTractFrame2D(
    val phoneLabel: String,
    val f1Hz: Float,
    val f2Hz: Float,
    val minAreaCm2: Float,
    val nasalPortAreaCm2: Float,
    val contours: List<FloatArray>,
    val jawAngleDeg: Float = -2.5f,
    val jawXCm: Float = -0.1f,
    val velumOpen: Float = 0f,
    val timeSec: Double = 0.0,
)

data class SynthesisStageTimings(
    val prosodyMs: Long,
    val articulationMs: Long,
    val vocoderMs: Long,
    val geometryMs: Long,
    val totalMs: Long,
)

data class CoreSynthesisResult(
    val pcm24k: FloatArray,
    val sampleRateHz: Int,
    val track50Hz: ArticulatoryTrack50Hz,
    val tractFrames25fps: List<VtlTractFrame2D>,
    val timings: SynthesisStageTimings,
    val usedNeuralModels: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CoreSynthesisResult) return false
        return pcm24k.contentEquals(other.pcm24k) &&
            sampleRateHz == other.sampleRateHz &&
            track50Hz == other.track50Hz &&
            tractFrames25fps == other.tractFrames25fps &&
            timings == other.timings &&
            usedNeuralModels == other.usedNeuralModels
    }

    override fun hashCode(): Int {
        var result = pcm24k.contentHashCode()
        result = 31 * result + sampleRateHz
        result = 31 * result + track50Hz.hashCode()
        result = 31 * result + tractFrames25fps.hashCode()
        result = 31 * result + timings.hashCode()
        result = 31 * result + usedNeuralModels.hashCode()
        return result
    }
}

data class CustomSpeakerProfile(
    val id: String,
    val labelZh: String,
    val embedding512: FloatArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CustomSpeakerProfile) return false
        return id == other.id && labelZh == other.labelZh && embedding512.contentEquals(other.embedding512)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + labelZh.hashCode()
        result = 31 * result + embedding512.contentHashCode()
        return result
    }
}

data class MirrorAnalysisResult(
    val pcm16k: FloatArray,
    val pcmPlayback24k: FloatArray,
    val durationSec: Double,
    val usedDenoise: Boolean,
    val track50Hz: ArticulatoryTrack50Hz,
    val tractFrames25fps: List<VtlTractFrame2D>,
    val alignedPhones: List<PhoneSpan>,
    val medianF0Hz: Float,
    val vtlnAlphaPharynx: Float,
    val vtlnAlphaOral: Float,
    val totalMs: Long,
    val vtlnMode: String = "off",
    val vtlnFBreakHz: Float = 1800f,
    val vtlnF0P60Hz: Float? = null,
    val vtlnActive: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MirrorAnalysisResult) return false
        return pcm16k.contentEquals(other.pcm16k) &&
            pcmPlayback24k.contentEquals(other.pcmPlayback24k) &&
            durationSec == other.durationSec &&
            usedDenoise == other.usedDenoise &&
            track50Hz == other.track50Hz &&
            tractFrames25fps == other.tractFrames25fps &&
            alignedPhones == other.alignedPhones &&
            medianF0Hz == other.medianF0Hz &&
            vtlnAlphaPharynx == other.vtlnAlphaPharynx &&
            vtlnAlphaOral == other.vtlnAlphaOral &&
            totalMs == other.totalMs &&
            vtlnMode == other.vtlnMode &&
            vtlnFBreakHz == other.vtlnFBreakHz &&
            vtlnF0P60Hz == other.vtlnF0P60Hz &&
            vtlnActive == other.vtlnActive
    }

    override fun hashCode(): Int {
        var result = pcm16k.contentHashCode()
        result = 31 * result + pcmPlayback24k.contentHashCode()
        result = 31 * result + durationSec.hashCode()
        result = 31 * result + usedDenoise.hashCode()
        result = 31 * result + track50Hz.hashCode()
        result = 31 * result + tractFrames25fps.hashCode()
        result = 31 * result + alignedPhones.hashCode()
        result = 31 * result + medianF0Hz.hashCode()
        result = 31 * result + vtlnAlphaPharynx.hashCode()
        result = 31 * result + vtlnAlphaOral.hashCode()
        result = 31 * result + totalMs.hashCode()
        result = 31 * result + vtlnMode.hashCode()
        result = 31 * result + vtlnFBreakHz.hashCode()
        result = 31 * result + (vtlnF0P60Hz?.hashCode() ?: 0)
        result = 31 * result + vtlnActive.hashCode()
        return result
    }
}

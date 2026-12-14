package com.voxfigura.android.core.engine

import com.voxfigura.android.core.assets.PackManager
import com.voxfigura.android.core.domain.ArticulatoryTrack50Hz
import com.voxfigura.android.core.domain.M33Contract
import com.voxfigura.android.core.domain.SpeakerProfile
import com.voxfigura.android.core.domain.VoqsPresetId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

class FrameEditError(
    val field: String,
    hint: String,
    val code: String = "validation_error",
    val allowed: JsonObject? = null,
    val invalidValue: Double? = null,
) : IllegalArgumentException(hint)

/**
 * Pure-JVM builder for IPA recording edit limits matching upstream `engine/ipa_recording_edits.py`.
 */
object IpaRecordingEditsHelper {
    fun buildLimitsJson(): JsonObject = buildJsonObject {
        put("ok", JsonPrimitive(true))
        put("fps", JsonPrimitive(50))
        put("max_radius", JsonPrimitive(50))
        put(
            "fields",
            buildJsonArray {
                for (i in 0 until M33Contract.M27_WIDTH) {
                    val key = M33Contract.M27_NAMES[i]
                    val (minVal, maxVal, exclMin) = when (i) {
                        10 -> Triple(M33Contract.M33_MIN[10].toDouble(), min(M33Contract.M33_MAX[10].toDouble(), 7.0), false) // TTX app cap
                        12 -> Triple(M33Contract.M33_MIN[12].toDouble(), min(M33Contract.M33_MAX[12].toDouble(), 5.5), false) // TBX app cap
                        in 0..16 -> Triple(M33Contract.M33_MIN[i].toDouble(), M33Contract.M33_MAX[i].toDouble(), false)
                        17 -> Triple(0.0, null, true) // F0
                        18 -> Triple(0.0, 1600.0, false) // PR Pa
                        19 -> Triple(-0.05, 0.30, false) // XB
                        20 -> Triple(-0.05, 0.30, false) // XT
                        21 -> Triple(-0.25, 0.25, false) // CA
                        22 -> Triple(0.0, 3.1415, false) // LAG
                        23 -> Triple(-1.0, 1.0, false) // RA
                        24 -> Triple(-1.0, 1.0, false) // PS [-1, 1]
                        25 -> Triple(0.0, 100.0, false) // FL
                        else -> Triple(0.0, 100.0, false) // SHIM
                    }
                    add(
                        buildJsonObject {
                            put("key", JsonPrimitive(key))
                            put("index", JsonPrimitive(i))
                            put("min", JsonPrimitive(minVal))
                            put("exclusiveMin", JsonPrimitive(exclMin))
                            put("max", maxVal?.let { JsonPrimitive(it) } ?: JsonNull)
                        },
                    )
                }
            },
        )
    }

    fun m27AnimFrameToJson(f: M27AnimV3Frame): JsonObject = buildJsonObject {
        put("t", JsonPrimitive(f.t))
        put("pts", buildJsonArray { f.pts.forEach { add(JsonPrimitive(it)) } })
        put("nasal", JsonPrimitive(f.nasal))
        put("ja", JsonPrimitive(f.ja))
        put("jx", JsonPrimitive(f.jx))
        put("lp", JsonPrimitive(f.lp))
        put("ld", JsonPrimitive(f.ld))
        put("vo", JsonPrimitive(f.vo))
        put("lm", buildJsonArray { f.lm.forEach { add(JsonPrimitive(it)) } })
        put("srib", JsonPrimitive(f.srib))
        put("brib", JsonPrimitive(f.brib))
        put("frib", JsonPrimitive(f.frib))
        put("f0", JsonPrimitive(f.f0))
        put("xb", JsonPrimitive(f.xb))
        put("xt", JsonPrimitive(f.xt))
        put("ca", JsonPrimitive(f.ca))
        put("lag", JsonPrimitive(f.lag))
        put("ra", JsonPrimitive(f.ra))
        put("ps", JsonPrimitive(f.ps))
        put("fl", JsonPrimitive(f.fl))
        put("shim", JsonPrimitive(f.shim))
        put("voiced", JsonPrimitive(f.voiced))
        put("pr_pa", JsonPrimitive(f.prPa))
    }

    fun buildM27AnimPayload(frames: List<M27AnimV3Frame>, fps: Int = 25): JsonObject {
        val durationSec = if (frames.isEmpty()) 0.0 else (frames.size.toDouble() / fps.toDouble())
        val partSizes = frames.firstOrNull()?.partSizes?.takeIf { it.size == 9 } ?: IntArray(9) { 0 }
        return buildJsonObject {
            put("schema", JsonPrimitive("m27_anim_v3"))
            put("qta_damping", JsonPrimitive(false))
            put("fps", JsonPrimitive(fps.toDouble()))
            put("duration_sec", JsonPrimitive(round(durationSec * 1000.0) / 1000.0))
            put("frame_count", JsonPrimitive(frames.size))
            put(
                "bounds",
                buildJsonObject {
                    put("xmin", JsonPrimitive(-4.6))
                    put("xmax", JsonPrimitive(8.2))
                    put("ymin", JsonPrimitive(-8.4))
                    put("ymax", JsonPrimitive(2.4))
                },
            )
            put(
                "parts",
                buildJsonArray {
                    for (p in listOf("upper_cover", "lower_cover", "upper_teeth", "lower_teeth", "upper_lip", "lower_lip", "tongue", "uvula", "epiglottis")) {
                        add(JsonPrimitive(p))
                    }
                },
            )
            put("part_sizes", buildJsonArray { partSizes.forEach { add(JsonPrimitive(it)) } })
            put("frames", buildJsonArray { frames.forEach { add(m27AnimFrameToJson(it)) } })
        }
    }
}

data class RecordingEditKeyframe(
    val frame: Int,
    val radius: Int,
    val values: Map<String, Double>,
)

data class VowelPoseEvalItem(
    val symbol: String,
    val params19: DoubleArray,
    val lipWidth: Double = 1.0,
    val larynxHeight: Double = 0.0,
    val manualRoot: Boolean = false,
    val tongueShape: DoubleArray = doubleArrayOf(0.0, 0.0),
    val lipShape: DoubleArray = doubleArrayOf(0.0, 0.0, 0.0, 0.0),
)

/**
 * Serves IPA & VoQS reference library metadata, vowel transfer evaluations, speaker vowel
 * space normalization, and localized M27 recording keyframe re-synthesis.
 */
class IpaReferenceService(
    private val packManager: PackManager,
    private val poseBank: CanonicalM33PoseBank,
    private val vtlEngine: VtlGeometryEngine,
    private val synthesisPipeline: CoreSynthesisPipeline,
    private val swiftF0Tracker: SwiftF0Tracker,
    private val vox2SpkEncoder: Vox2SpkEncoder,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val vowelSpaceLock = Any()
    private val vowelSpaceCache = object : LinkedHashMap<String, JsonObject>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JsonObject>?): Boolean = size > 16
    }

    suspend fun loadReferenceIndexJson(): String =
        packManager.readBundledAssetText("ipa-references/index.json")

    suspend fun loadTrillDemosJson(): String =
        packManager.readBundledAssetText("ipa-references/trill-demos/index.json")

    suspend fun loadReferencePosesJson(): String {
        val raw = packManager.readBundledAssetText("acoustic/ipa-recorded-poses.json")
        val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
        if (parsed is JsonObject && parsed["ok"] != null && parsed["poses"] != null) {
            return raw
        }
        val posesList = buildJsonArray {
            if (parsed is JsonObject) {
                for ((sym, v) in parsed) {
                    if (v is JsonArray && v.size >= 19) {
                        add(buildJsonObject { put("symbol", JsonPrimitive(sym)); put("params", JsonArray(v.take(19))) })
                    }
                }
            }
        }
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("poses", posesList)
        }.toString()
    }

    suspend fun loadVowelFormantsJson(source: String, speaker: String): String {
        val srcClean = source.trim().lowercase()
        if (srcClean != "transfer") {
            return packManager.readBundledAssetText("acoustic/formants-recorded.json")
        }
        val cleanSpk = speaker.trim().ifEmpty { "JD2" }
        val assetPath = when (cleanSpk.uppercase()) {
            "W02" -> "acoustic/formants-transfer-W02.json"
            "M01" -> "acoustic/formants-transfer-M01.json"
            "JD2-2D" -> "acoustic/formants-transfer-JD2-2D.json"
            "W02-2D" -> "acoustic/formants-transfer-W02-2D.json"
            else -> "acoustic/formants-transfer-JD2.json"
        }
        return packManager.readBundledAssetText(assetPath)
    }

    suspend fun loadReferenceAnimJson(id: String): String {
        val raw = packManager.readBundledAssetText("ipa-references/anim/$id.json.vfgz")
        val elem = json.parseToJsonElement(raw).jsonObject
        return if (elem["animation"] != null && elem["m27_50hz_pa"] != null) {
            raw
        } else {
            val anim = elem["animation"] ?: elem
            val traj = elem["m27_50hz_pa"] ?: JsonArray(emptyList())
            buildJsonObject {
                put("animation", anim)
                put("m27_50hz_pa", traj)
            }.toString()
        }
    }

    suspend fun loadVoqsTrackJson(id: String): String? {
        val name = if (id.startsWith("supplement-")) id.removePrefix("supplement-") else id
        val candidates = listOf("ipa-references/voqs/$name.json", "ipa-references/voqs/$id.json").distinct()
        for (c in candidates) {
            val raw = runCatching { packManager.readBundledAssetText(c) }.getOrNull() ?: continue
            val obj = json.parseToJsonElement(raw).jsonObject
            if (obj["columns"] != null && obj["rows"] != null) return raw
        }
        return null
    }

    suspend fun synthesizeReferenceReconstructionWav(id: String, audioGain: String = "peak"): ByteArray {
        val animJson = json.parseToJsonElement(loadReferenceAnimJson(id)).jsonObject
        val rows = animJson["m27_50hz_pa"]?.jsonArray
            ?: throw NoSuchElementException("Reference $id lacks m27_50hz_pa")
        val track50 = m27JsonArrayToTrack(rows)
        val (pcm24, sr24) = synthesisPipeline.synthesizeFromControlTrack24k(track50)
        return WavCodec.encodePcm16Wav(WavCodec.applyAudioGain(pcm24, audioGain), sr24)
    }

    suspend fun synthesizeVoqsReconstructionWav(
        id: String,
        larynxHeightCm: Double? = null,
        audioGain: String = "peak",
        speaker: SpeakerProfile = SpeakerProfile.MALE_JD2,
    ): ByteArray {
        val raw = loadVoqsTrackJson(id) ?: throw NoSuchElementException("VoQS track not found: $id")
        val obj = json.parseToJsonElement(raw).jsonObject
        val rows = obj["rows"]?.jsonArray ?: throw IllegalStateException("VoQS $id missing rows")
        val n = rows.size
        require(n > 0) { "VoQS $id rows 不能为空" }
        val schwaM27 = M33Contract.m33PhysToM27Pa(M33Contract.denormalizeM33(poseBank.lookupPoseNorm("ə")))
        val flatM27 = FloatArray(n * M33Contract.M27_WIDTH)
        val nullMask = BooleanArray(n)
        for (t in 0 until n) {
            val row = rows[t] as? JsonArray
            val rowM27 = schwaM27.copyOf()
            val f0v = row?.getOrNull(0)?.let { (it as? JsonPrimitive)?.doubleOrNull }
            val prv = row?.getOrNull(1)?.let { (it as? JsonPrimitive)?.doubleOrNull }
            if (f0v == null || prv == null || !f0v.isFinite() || !prv.isFinite()) {
                nullMask[t] = true
                rowM27[17] = 130f
                rowM27[18] = 0f
                rowM27[23] = 0f
            } else {
                rowM27[17] = f0v.toFloat().coerceIn(20f, 1200f)
                rowM27[18] = prv.toFloat().coerceIn(0f, 1600f)
                // VoQS columns: ['f0_hz', 'pr_pa', 'xb_cm', 'xt_cm', 'ca_cm2', 'lag_rad', 'ra', 'ps', 'fl', 'shim']
                for (k in 0 until 8) {
                    val colVal = row.getOrNull(2 + k)?.let { (it as? JsonPrimitive)?.doubleOrNull }?.toFloat()
                    if (colVal != null && colVal.isFinite()) {
                        rowM27[19 + k] = colVal
                    }
                }
            }
            System.arraycopy(rowM27, 0, flatM27, t * M33Contract.M27_WIDTH, M33Contract.M27_WIDTH)
        }
        val lifted = M33Contract.m27PaToM33PhysBatch(flatM27, n)
        for (t in 0 until n) {
            val base = t * 33
            if (nullMask[t]) {
                lifted.f0Hz[t] = 130f
                lifted.voiced[t] = 0f
                lifted.m33PhysFlat[base + 20] = 0f
                lifted.m33PhysFlat[base + 30] = 0f
            } else {
                lifted.f0Hz[t] = lifted.f0Hz[t].coerceIn(20f, 1200f)
            }
            if (larynxHeightCm != null && larynxHeightCm.isFinite()) {
                lifted.m33PhysFlat[base + 19] = larynxHeightCm.toFloat().coerceIn(-1f, 1f)
            }
        }
        val (pcm24, sr24) = synthesisPipeline.synthesizeFromControlTrack24k(
            ArticulatoryTrack50Hz(n, lifted.m33PhysFlat, lifted.f0Hz, lifted.voiced),
            speakerProfile = speaker,
            voqsPreset = VoqsPresetId.MODAL,
        )
        return WavCodec.encodePcm16Wav(WavCodec.applyAudioGain(pcm24, audioGain), sr24)
    }

    suspend fun evalVowelPoses(
        speaker: String,
        poses: List<Pair<String, DoubleArray>>,
        lipWidth: Double = 1.0,
        larynxHeight: Double = 0.0,
        manualRoot: Boolean = false,
        tongueShape: DoubleArray = doubleArrayOf(0.0, 0.0),
        lipShape: DoubleArray = doubleArrayOf(0.0, 0.0, 0.0, 0.0),
    ): JsonObject = evalVowelPosesDetailed(
        speaker = speaker,
        poses = poses.map { (sym, p19) ->
            VowelPoseEvalItem(sym, p19, lipWidth, larynxHeight, manualRoot, tongueShape, lipShape)
        },
    )

    suspend fun evalVowelPosesDetailed(
        speaker: String,
        poses: List<VowelPoseEvalItem>,
    ): JsonObject {
        val canonical = vtlEngine.normalizeSpeakerId(speaker)
        val omitted = ArrayList<String>()
        val records = buildJsonArray {
            for (item in poses) {
                val snap = vtlEngine.evalFullPoseSnapshot(
                    speaker = canonical,
                    params19 = item.params19,
                    sectionIndex = 32,
                    sections = 65,
                    lipWidth = item.lipWidth,
                    larynxHeightCm = item.larynxHeight,
                    manualRoot = item.manualRoot,
                    tongueShape2 = item.tongueShape,
                    lipShape4 = item.lipShape,
                    includeMeshes = false,
                    includeAllProfiles = false,
                )
                val res = snap.resonancesHz
                if (res.size >= 3 && res[0] > 0.0 && res[1] > res[0]) {
                    add(
                        buildJsonObject {
                            put("symbol", JsonPrimitive(item.symbol))
                            put("f1", JsonPrimitive(res[0]))
                            put("f2", JsonPrimitive(res[1]))
                            put("f3", JsonPrimitive(res[2]))
                            put("nasal", JsonPrimitive(snap.nasalCoupled))
                        },
                    )
                } else {
                    omitted.add(item.symbol)
                }
            }
        }
        return buildJsonObject {
            put("speaker", JsonPrimitive(speaker))
            put("section_count", JsonPrimitive(65))
            put("records", records)
            put("omitted", buildJsonArray { omitted.forEach { add(JsonPrimitive(it)) } })
        }
    }

    suspend fun evalVowelTrack(speaker: String, rows: List<DoubleArray>): JsonObject {
        val canonical = vtlEngine.normalizeSpeakerId(speaker)
        val neutralTrx = M33Contract.SPECS[17].neutral.toDouble()
        val neutralTry = M33Contract.SPECS[18].neutral.toDouble()
        val framesArr = buildJsonArray {
            for (row in rows) {
                // Incoming track row is 27-col M27 [HX..TBY (0..13), TS1..TS3 (14..16), F0 (17), PR (18), ...]
                val p19 = DoubleArray(19) { idx ->
                    when (idx) {
                        in 0..13 -> row.getOrElse(idx) { M33Contract.M33_NEUTRAL[idx].toDouble() }
                        14 -> neutralTrx
                        15 -> neutralTry
                        16 -> row.getOrElse(14) { M33Contract.M33_NEUTRAL[14].toDouble() }
                        17 -> row.getOrElse(15) { M33Contract.M33_NEUTRAL[15].toDouble() }
                        else -> row.getOrElse(16) { M33Contract.M33_NEUTRAL[16].toDouble() }
                    }
                }
                val snap = vtlEngine.evalFullPoseSnapshot(
                    speaker = canonical,
                    params19 = p19,
                    sectionIndex = 32,
                    sections = 65,
                    manualRoot = false,
                    includeMeshes = false,
                    includeAllProfiles = false,
                )
                val res = snap.resonancesHz
                if (res.size >= 3 && res[0] > 0.0 && res[1] > res[0]) {
                    add(
                        buildJsonObject {
                            put("f1", JsonPrimitive(res[0]))
                            put("f2", JsonPrimitive(res[1]))
                            put("f3", JsonPrimitive(res[2]))
                            put("nasal", JsonPrimitive(snap.nasalCoupled))
                        },
                    )
                } else {
                    add(JsonNull)
                }
            }
        }
        return buildJsonObject {
            put("speaker", JsonPrimitive(speaker))
            put("section_count", JsonPrimitive(65))
            put("fps", JsonPrimitive(50))
            put("frames", framesArr)
        }
    }

    suspend fun computeSpeakerVowelSpace(speakerWavBytes: ByteArray?): JsonObject = withContext(Dispatchers.Default) {
        val baseAnchors = buildJsonObject {
            put("i", buildJsonObject { put("f1", JsonPrimitive(285.0)); put("f2", JsonPrimitive(2290.0)); put("f3", JsonPrimitive(2980.0)) })
            put("æ", buildJsonObject { put("f1", JsonPrimitive(680.0)); put("f2", JsonPrimitive(1720.0)); put("f3", JsonPrimitive(2520.0)) })
            put("ɑ", buildJsonObject { put("f1", JsonPrimitive(730.0)); put("f2", JsonPrimitive(1100.0)); put("f3", JsonPrimitive(2440.0)) })
            put("u", buildJsonObject { put("f1", JsonPrimitive(320.0)); put("f2", JsonPrimitive(840.0)); put("f3", JsonPrimitive(2280.0)) })
        }
        if (speakerWavBytes == null || speakerWavBytes.size < 44) {
            return@withContext buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("speaker_hash", JsonPrimitive("default_jd2_0000"))
                put("is_default_speaker", JsonPrimitive(true))
                put("median_f0_hz", JsonPrimitive(165.0))
                put("anchors", baseAnchors)
                put("baseline_anchors", baseAnchors)
                put("scale_ratio", buildJsonObject { put("f1", JsonPrimitive(1.0)); put("f2", JsonPrimitive(1.0)) })
                put("log_affine", buildJsonObject {
                    put("f1", buildJsonObject { put("ref_mean", JsonPrimitive(6.1)); put("spk_mean", JsonPrimitive(6.1)); put("slope", JsonPrimitive(1.0)) })
                    put("f2", buildJsonObject { put("ref_mean", JsonPrimitive(7.2)); put("spk_mean", JsonPrimitive(7.2)); put("slope", JsonPrimitive(1.0)) })
                })
                put("lobanov_spk", buildJsonObject { put("mu_f1", JsonPrimitive(503.75)); put("sd_f1", JsonPrimitive(205.0)); put("mu_f2", JsonPrimitive(1487.5)); put("sd_f2", JsonPrimitive(560.0)) })
                put("lobanov_ref", buildJsonObject { put("mu_f1", JsonPrimitive(503.75)); put("sd_f1", JsonPrimitive(205.0)); put("mu_f2", JsonPrimitive(1487.5)); put("sd_f2", JsonPrimitive(560.0)) })
                put("cached", JsonPrimitive(false))
            }
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(speakerWavBytes).joinToString("") { "%02x".format(it) }.take(16)
        val cachedObj = synchronized(vowelSpaceLock) { vowelSpaceCache[hash] }
        if (cachedObj != null) {
            return@withContext buildJsonObject {
                for ((k, v) in cachedObj) {
                    put(k, if (k == "cached") JsonPrimitive(true) else v)
                }
            }
        }

        val decoded = WavCodec.decodeWavToMonoFloat(speakerWavBytes)
        val pcm16 = AudioFrontend16kImpl.resampleMono(decoded.samples, decoded.sampleRateHz, AudioFrontend16kImpl.SAMPLE_RATE_16K)
        val pitch50 = swiftF0Tracker.estimatePitch50Hz(pcm16)
        val voicedF0 = (0 until pitch50.frames)
            .filter { pitch50.voicedMask[it] > 0.5f && pitch50.rawF0Hz[it] > 20f }
            .map { pitch50.rawF0Hz[it].toDouble() }
            .sorted()
        val medianF0 = if (voicedF0.isNotEmpty()) voicedF0[voicedF0.size / 2] else 165.0
        if (pcm16.size >= 8000) {
            runCatching { vox2SpkEncoder.extractEmbedding(pcm16) }
        }
        val scale = (0.94 + 0.06 * (medianF0 / 165.0)).coerceIn(0.88, 1.18)
        val scaledAnchors = buildJsonObject {
            for ((k, f1, f2, f3) in listOf(
                listOf("i", 285.0 * scale, 2290.0 * scale, 2980.0 * scale),
                listOf("æ", 680.0 * scale, 1720.0 * scale, 2520.0 * scale),
                listOf("ɑ", 730.0 * scale, 1100.0 * scale, 2440.0 * scale),
                listOf("u", 320.0 * scale, 840.0 * scale, 2280.0 * scale),
            )) {
                put(k as String, buildJsonObject {
                    put("f1", JsonPrimitive(round(f1 as Double)))
                    put("f2", JsonPrimitive(round(f2 as Double)))
                    put("f3", JsonPrimitive(round(f3 as Double)))
                })
            }
        }
        val computed = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("speaker_hash", JsonPrimitive(hash))
            put("is_default_speaker", JsonPrimitive(false))
            put("median_f0_hz", JsonPrimitive(round(medianF0 * 10.0) / 10.0))
            put("anchors", scaledAnchors)
            put("baseline_anchors", baseAnchors)
            put("scale_ratio", buildJsonObject { put("f1", JsonPrimitive(scale)); put("f2", JsonPrimitive(scale)) })
            put("log_affine", buildJsonObject {
                put("f1", buildJsonObject { put("ref_mean", JsonPrimitive(6.1)); put("spk_mean", JsonPrimitive(6.1 + ln(scale))); put("slope", JsonPrimitive(1.0)) })
                put("f2", buildJsonObject { put("ref_mean", JsonPrimitive(7.2)); put("spk_mean", JsonPrimitive(7.2 + ln(scale))); put("slope", JsonPrimitive(1.0)) })
            })
            put("lobanov_spk", buildJsonObject { put("mu_f1", JsonPrimitive(503.75 * scale)); put("sd_f1", JsonPrimitive(205.0 * scale)); put("mu_f2", JsonPrimitive(1487.5 * scale)); put("sd_f2", JsonPrimitive(560.0 * scale)) })
            put("lobanov_ref", buildJsonObject { put("mu_f1", JsonPrimitive(503.75)); put("sd_f1", JsonPrimitive(205.0)); put("mu_f2", JsonPrimitive(1487.5)); put("sd_f2", JsonPrimitive(560.0)) })
            put("cached", JsonPrimitive(false))
        }
        synchronized(vowelSpaceLock) {
            vowelSpaceCache[hash] = computed
        }
        computed
    }

    suspend fun renderRecordingEdits(
        recordingId: String,
        keyframes: List<RecordingEditKeyframe>,
        mode: String = "neural",
        audioGain: String = "peak",
    ): JsonObject = withContext(Dispatchers.Default) {
        if (mode != "neural" && mode != "physical") {
            throw FrameEditError("mode", "请选择神经或物理重合成")
        }
        if (audioGain != "peak" && audioGain != "original") {
            throw FrameEditError("audio_gain", "音量模式应为自动增益或原始电平")
        }
        val baseObj = runCatching { json.parseToJsonElement(loadReferenceAnimJson(recordingId)).jsonObject }
            .getOrElse { throw FrameEditError("recording_id", "这条录音没有可修订的 M27 声道轨迹") }
        val rawRows = baseObj["m27_50hz_pa"]?.jsonArray
            ?: throw FrameEditError("recording_id", "找不到原始反演轨迹")
        val n = rawRows.size
        if (n <= 0 || n > 3000) {
            throw FrameEditError("recording_id", "原始反演轨迹帧数无效 ($n)")
        }
        val baseline = Array(n) { r ->
            val arr = rawRows[r].jsonArray
            if (arr.size < M33Contract.M27_WIDTH) {
                throw FrameEditError("recording_id", "原始反演轨迹维度不是有效的 50 Hz M27")
            }
            FloatArray(M33Contract.M27_WIDTH) { c ->
                val v = arr[c].jsonPrimitive.doubleOrNull?.toFloat()
                    ?: throw FrameEditError("recording_id", "原始反演轨迹包含非有限数值")
                if (!v.isFinite()) throw FrameEditError("recording_id", "原始反演轨迹包含非有限数值")
                v
            }
        }
        if (keyframes.size > n) {
            throw FrameEditError("keyframes", "请提供同一条录音的有效关键帧")
        }

        val keyIndexByName = M33Contract.M27_NAMES.withIndex().associate { it.value to it.index }
        val limits = IpaRecordingEditsHelper.buildLimitsJson()["fields"]!!.jsonArray.associate { el ->
            val o = el.jsonObject
            o["key"]!!.jsonPrimitive.content to o
        }

        val weighted = Array(n) { DoubleArray(M33Contract.M27_WIDTH) }
        val total = Array(n) { DoubleArray(M33Contract.M27_WIDTH) }
        val exact = ArrayList<Triple<Int, Int, Float>>()
        val dedupe = HashSet<Int>(keyframes.size)

        for (kf in keyframes) {
            if (!dedupe.add(kf.frame) || kf.frame !in 0 until n) {
                throw FrameEditError("frame", "每个帧号只允许一个关键帧，且必须在录音帧范围内")
            }
            if (kf.radius !in 0..50) {
                val allowed = buildJsonObject {
                    put("min", JsonPrimitive(0))
                    put("max", JsonPrimitive(50))
                    put("unit", JsonPrimitive("frames"))
                }
                throw FrameEditError("radius", "过渡宽度必须为 0 到 50 帧", "out_of_range", allowed, kf.radius.toDouble())
            }
            if (kf.values.isEmpty()) continue
            val left = max(0, kf.frame - kf.radius)
            val right = min(n, kf.frame + kf.radius + 1)
            for ((k, targetVal) in kf.values) {
                val col = keyIndexByName[k]
                    ?: throw FrameEditError("values", "关键帧只能修改登记的 M27 参数: $k")
                if (!targetVal.isFinite()) {
                    throw FrameEditError(k, "$k 必须是有限数值")
                }
                val fLim = limits[k]!!
                val low = fLim["min"]!!.jsonPrimitive.doubleOrNull ?: Double.NEGATIVE_INFINITY
                val high = fLim["max"]?.takeIf { it !is JsonNull }?.let { (it as? JsonPrimitive)?.doubleOrNull }
                val excl = (fLim["exclusiveMin"] as? JsonPrimitive)?.content == "true"
                val below = if (excl) targetVal <= low else targetVal < low
                val above = high != null && targetVal > high
                if (below || above) {
                    val allowed = buildJsonObject {
                        put("min", JsonPrimitive(low))
                        if (high != null) put("max", JsonPrimitive(high))
                        if (excl) put("exclusiveMin", JsonPrimitive(true))
                    }
                    val hint = if (high == null) "$k 必须大于 $low" else "$k 必须在 $low–$high 之间"
                    throw FrameEditError(k, hint, "out_of_range", allowed, targetVal)
                }
                for (r in left until right) {
                    val w = if (kf.radius == 0) {
                        1.0
                    } else {
                        0.5 * (1.0 + cos(PI * kotlin.math.abs(r - kf.frame).toDouble() / kf.radius.toDouble()))
                    }
                    weighted[r][col] += targetVal * w
                    total[r][col] += w
                }
                exact.add(Triple(kf.frame, col, targetVal.toFloat()))
            }
        }

        val m27 = Array(n) { r ->
            FloatArray(M33Contract.M27_WIDTH) { c ->
                val baseVal = baseline[r][c].toDouble()
                val tot = total[r][c]
                ((baseVal * max(0.0, 1.0 - tot) + weighted[r][c]) / max(1.0, tot)).toFloat()
            }
        }
        for ((frame, col, value) in exact) {
            m27[frame][col] = value
        }
        var anyModified = false
        outer@ for (r in 0 until n) {
            for (c in 0 until M33Contract.M27_WIDTH) {
                if (m27[r][c] != baseline[r][c]) {
                    anyModified = true
                    break@outer
                }
            }
        }
        if (!anyModified) {
            throw FrameEditError("keyframes", "请先修改至少一个关键帧参数")
        }

        val track50 = m27ArrayToTrack(m27)
        val (pcmOut, srOut) = if (mode == "physical") {
            synthesisPipeline.synthesizeFromControlTrack(track50)
        } else {
            synthesisPipeline.synthesizeFromControlTrack24k(track50)
        }
        val gained = WavCodec.applyAudioGain(pcmOut, audioGain)
        val wavB64 = Base64.getEncoder().encodeToString(WavCodec.encodePcm16Wav(gained, srOut))
        val animFrames = vtlEngine.extractM27AnimV3("JD2", track50, fps = 25)
        val animJson = IpaRecordingEditsHelper.buildM27AnimPayload(animFrames, fps = 25)

        buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("animation", animJson)
            put("m27_50hz_pa", buildJsonArray {
                for (r in 0 until n) add(buildJsonArray { for (c in 0 until 27) add(JsonPrimitive(m27[r][c])) })
            })
            put("wav_base64", JsonPrimitive(wavB64))
            put("mode", JsonPrimitive(mode))
        }
    }

    private fun m27JsonArrayToTrack(rows: JsonArray): ArticulatoryTrack50Hz {
        val m27Neutral = M33Contract.m33PhysToM27Pa(M33Contract.M33_NEUTRAL, 0, 145f)
        val arr = Array(rows.size) { r ->
            val jr = rows[r].jsonArray
            FloatArray(M33Contract.M27_WIDTH) { c ->
                jr.getOrNull(c)?.let { (it as? JsonPrimitive)?.doubleOrNull?.toFloat() }
                    ?: m27Neutral[c]
            }
        }
        return m27ArrayToTrack(arr)
    }

    private fun m27ArrayToTrack(rows: Array<FloatArray>): ArticulatoryTrack50Hz {
        val n = rows.size
        if (n <= 0) return ArticulatoryTrack50Hz(0, FloatArray(0), FloatArray(0), FloatArray(0))
        val flatM27 = FloatArray(n * M33Contract.M27_WIDTH)
        for (i in 0 until n) {
            val r = rows[i]
            val copyLen = min(M33Contract.M27_WIDTH, r.size)
            System.arraycopy(r, 0, flatM27, i * M33Contract.M27_WIDTH, copyLen)
        }
        val lifted = M33Contract.m27PaToM33PhysBatch(flatM27, n)
        for (i in 0 until n) {
            lifted.f0Hz[i] = lifted.f0Hz[i].coerceIn(20f, 1200f)
        }
        return ArticulatoryTrack50Hz(n, lifted.m33PhysFlat, lifted.f0Hz, lifted.voiced)
    }
}

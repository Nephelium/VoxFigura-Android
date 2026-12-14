package com.voxfigura.android.core.engine

import android.content.Context
import com.voxfigura.android.core.domain.ArticulatoryTrack50Hz
import com.voxfigura.android.core.domain.M33Contract
import com.voxfigura.android.core.domain.SpeakerProfile
import com.voxfigura.android.core.domain.VOQS_MORPH_PROFILES
import com.voxfigura.android.core.domain.VoqsPresetId
import com.voxfigura.android.core.nativedsp.NativeDspBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

@Serializable
data class CustomMorphPresetRecord(
    val id: String,
    val label: String,
    val desc: String = "",
    val source14_phys_pa: List<Double>,
    val f0_shift_semitones: Double = 0.0,
    val f0_target_hz: Double? = null,
    val default_f0_coupling: Boolean = false,
    val is_voiceless_target: Boolean = false,
)

@Serializable
data class MorphKnot(
    val t: Double,
    val v: Double,
)

/**
 * M33 voice quality morphing & cross-speaker voice transfer backend service
 * backing `/api/models/voice-morph` and `/api/models/voice-transfer`.
 */
class VoiceMorphService(
    private val context: Context,
    private val poseBank: CanonicalM33PoseBank,
    private val mirrorPipeline: MirrorInversionPipeline,
    private val synthesisPipeline: CoreSynthesisPipeline,
    private val vox2SpkEncoder: Vox2SpkEncoder,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()

    private class AnalyzedClip(
        val clipId: String,
        val name: String,
        val durSec: Double,
        val track50: ArticulatoryTrack50Hz,
        val steadySource14: DoubleArray,
        val speakerEmb512: FloatArray?,
        val waveformPeaks: List<Float>,
        val voicedGate: List<Float>,
        val speechGate: List<Float>,
        val prNorm: List<Float>,
        val energyGate: FloatArray?,
    )

    private val clipLru = object : LinkedHashMap<String, AnalyzedClip>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AnalyzedClip>?): Boolean =
            size > 12
    }

    private val customPresetsFile: File by lazy {
        File(context.noBackupFilesDir, "voxfigura_voqs_custom_presets.json")
    }

    private var customPresetsCache: MutableList<CustomMorphPresetRecord>? = null

    private fun ensureCustomPresetsLocked(): MutableList<CustomMorphPresetRecord> {
        customPresetsCache?.let { return it }
        val loaded = runCatching {
            if (customPresetsFile.isFile) {
                json.decodeFromString<List<CustomMorphPresetRecord>>(customPresetsFile.readText(Charsets.UTF_8))
                    .toMutableList()
            } else {
                mutableListOf()
            }
        }.getOrElse { mutableListOf() }
        customPresetsCache = loaded
        return loaded
    }

    private fun saveCustomPresetsLocked(list: List<CustomMorphPresetRecord>) {
        customPresetsFile.parentFile?.mkdirs()
        customPresetsFile.writeText(json.encodeToString(list), Charsets.UTF_8)
    }

    suspend fun buildMetaJson(): JsonObject = withContext(Dispatchers.IO) {
        val customList = mutex.withLock { ensureCustomPresetsLocked().toList() }

        val sourceSpecs = buildJsonArray {
            for (idx in M33Contract.SOURCE14_M33_INDICES) {
                val spec = M33Contract.SPECS[idx]
                add(
                    buildJsonObject {
                        put("key", JsonPrimitive(spec.name))
                        put("label", JsonPrimitive(spec.labelZh))
                        put("unit", JsonPrimitive(spec.unit))
                        put("min", JsonPrimitive(spec.minVal.toDouble()))
                        put("max", JsonPrimitive(spec.maxVal.toDouble()))
                        put("step", JsonPrimitive(if (spec.maxVal - spec.minVal > 50f) 10.0 else if (spec.maxVal - spec.minVal > 2f) 0.1 else 0.01))
                        put("default", JsonPrimitive(spec.neutral.toDouble()))
                    },
                )
            }
        }

        val presetsArr = buildJsonArray {
            for (presetId in VoqsPresetId.entries) {
                val profile = requireNotNull(VOQS_MORPH_PROFILES[presetId])
                val resolved = poseBank.resolveVoqsPreset(presetId)
                add(
                    presetToJson(
                        id = profile.jsonKey,
                        label = "${presetId.labelZh} (${presetId.tag})",
                        desc = "VoxFigura Core 1.0.0 M33 预设 (${presetId.tag})",
                        s14 = resolved.source14Pa,
                        f0Shift = resolved.f0ShiftSemitones ?: 0.0,
                        f0Target = resolved.f0TargetHz,
                        f0Coupling = resolved.enableF0Coupling,
                        voiceless = resolved.isVoicelessTarget,
                        larynxHy = resolved.larynxHyDeltaCm,
                        supportsCreak = resolved.supportsCreakIrregularity,
                        defaultCreak = if (resolved.supportsCreakIrregularity) resolved.creakIrregularity else null,
                        builtin = true,
                    ),
                )
            }
            for (c in customList) {
                add(
                    presetToJson(
                        id = c.id,
                        label = c.label,
                        desc = c.desc,
                        s14 = DoubleArray(14) { i -> c.source14_phys_pa.getOrElse(i) { 0.0 } },
                        f0Shift = c.f0_shift_semitones,
                        f0Target = c.f0_target_hz,
                        f0Coupling = c.default_f0_coupling,
                        voiceless = c.is_voiceless_target,
                        larynxHy = null,
                        supportsCreak = false,
                        defaultCreak = null,
                        builtin = false,
                    ),
                )
            }
        }

        val groupsArr = buildJsonArray {
            add(groupObj("speaker", "声纹音色 (Speaker)", "512 维说话人音色嵌入插值", recDelta = false, isSpeaker = true, isTiming = false, reqAlign = false))
            add(groupObj("tract_all", "全声道构音 (Tract)", "M33 20 维超喉构音姿态迁移", recDelta = true, isSpeaker = false, isTiming = false, reqAlign = true))
            add(groupObj("lips", "双唇与下颌 (Lips & Jaw)", "HX/HY/JX/JA/LP/LD/VS 构音子组迁移", recDelta = true, isSpeaker = false, isTiming = false, reqAlign = true))
            add(groupObj("tongue_jaw", "舌体与舌尖 (Tongue)", "TCX/TCY/TTX/TTY/TBX/TBY/TS1..3 舌位迁移", recDelta = true, isSpeaker = false, isTiming = false, reqAlign = true))
            add(groupObj("velum", "软腭鼻腔 (Velum)", "VO 软腭开口度与鼻化迁移", recDelta = false, isSpeaker = false, isTiming = false, reqAlign = true))
            add(groupObj("larynx", "咽腔与喉位 (Larynx & Root)", "TRX/TRY/LH 舌根与独立喉高迁移", recDelta = true, isSpeaker = false, isTiming = false, reqAlign = false))
            add(groupObj("glottis", "发声声源 (Glottis)", "声门物理激励与嗓音质量迁移", recDelta = false, isSpeaker = false, isTiming = false, reqAlign = false))
            add(groupObj("f0_pr", "音高与声门下压 (F0 & PR)", "基频曲线与声门下压包络迁移", recDelta = true, isSpeaker = false, isTiming = false, reqAlign = false))
        }

        buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("engine_mode", JsonPrimitive("m33"))
            put("source_dim", JsonPrimitive(14))
            put("source_specs", sourceSpecs)
            put("presets", presetsArr)
            put("groups", groupsArr)
            put("model_source", JsonPrimitive("m33_bundle"))
            put(
                "synthesizers",
                buildJsonArray {
                    add(buildJsonObject { put("id", JsonPrimitive("neural")); put("label", JsonPrimitive("Tract2Vox-Lite 24 kHz 神经合成")) })
                    add(buildJsonObject { put("id", JsonPrimitive("physical")); put("label", JsonPrimitive("Tract2Vox-Lite 48 kHz 宽带导出")) })
                },
            )
            put("cuda_available", JsonPrimitive(false))
        }
    }

    suspend fun analyzeWav(wavBytes: ByteArray, name: String = "clip.wav"): JsonObject = withContext(Dispatchers.Default) {
        val decoded = WavCodec.decodeWavToMonoFloat(wavBytes)
        require(decoded.samples.isNotEmpty()) { "输入音频不能为空" }
        val dur = decoded.samples.size.toDouble() / decoded.sampleRateHz.toDouble()
        require(dur in 0.04..20.0) { "音频时长须在 0.04s 至 20s 之间，当前 ${round(dur * 100.0) / 100.0}s" }

        val t0 = System.currentTimeMillis()
        val analysis = mirrorPipeline.analyze(decoded.samples, decoded.sampleRateHz, enableDenoise = false)
        val spkEmb = runCatching {
            if (analysis.pcm16k.size >= 8000) vox2SpkEncoder.extractEmbedding(analysis.pcm16k) else null
        }.getOrNull()

        val n = analysis.track50Hz.frames
        val energyGate = M33VoiceMorphGates.computeAudioEnergyGate50Hz(analysis.pcm16k, nFrames = n)
        val (voicedGateArr, speechGateArr) = M33VoiceMorphGates.computeM33Gates(
            m33PhysFlat = analysis.track50Hz.m33PhysFlat,
            nFrames = n,
            f0Voiced = analysis.track50Hz.voiced,
            energyGate = energyGate,
            fps = M33Contract.CONTROL_FPS_50HZ,
        )
        val steady14 = computeMedianSource14(analysis.track50Hz, voicedGateArr, speechGateArr)
        val peaks = computeWaveformPeaks(analysis.pcmPlayback24k, 240)
        val voicedGate = voicedGateArr.toList()
        val speechGate = speechGateArr.toList()
        val prNorm = List(n) { t -> (analysis.track50Hz.m33PhysFlat[t * 33 + 20] / 1600f).coerceIn(0f, 1f) }
        val clipId = "clip_${UUID.randomUUID().toString().replace("-", "").take(12)}"

        val cached = AnalyzedClip(
            clipId = clipId,
            name = name,
            durSec = analysis.durationSec,
            track50 = analysis.track50Hz,
            steadySource14 = steady14,
            speakerEmb512 = spkEmb,
            waveformPeaks = peaks,
            voicedGate = voicedGate,
            speechGate = speechGate,
            prNorm = prNorm,
            energyGate = energyGate,
        )
        mutex.withLock { clipLru[clipId] = cached }

        val invertMs = System.currentTimeMillis() - t0
        buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("clip_id", JsonPrimitive(clipId))
            put("name", JsonPrimitive(name))
            put("engine_mode", JsonPrimitive("m33"))
            put("dur_sec", JsonPrimitive(round(analysis.durationSec * 1000.0) / 1000.0))
            put("n_frames", JsonPrimitive(n))
            put("invert_ms", JsonPrimitive(invertMs))
            put("waveform_peaks", buildJsonArray { peaks.forEach { add(JsonPrimitive(it)) } })
            put("voiced_gate", buildJsonArray { voicedGate.forEach { add(JsonPrimitive(it)) } })
            put("speech_gate", buildJsonArray { speechGate.forEach { add(JsonPrimitive(it)) } })
            put("f0_hz", buildJsonArray { analysis.track50Hz.f0Hz.forEach { add(JsonPrimitive(round(it * 10.0) / 10.0)) } })
            put("pr_norm", buildJsonArray { prNorm.forEach { add(JsonPrimitive(it)) } })
            put("steady_source14_pa", buildJsonArray { steady14.forEach { add(JsonPrimitive(it)) } })
            put("device_effective", JsonPrimitive("cpu"))
        }
    }

    suspend fun renderBaseline(clipId: String, synth: String = "neural", audioGain: String = "peak"): JsonObject {
        val clip = mutex.withLock { clipLru[clipId] }
            ?: throw NoSuchElementException("未找到已分析音频片段 ($clipId)")
        val (wavBytes, sr) = renderTrackWav(clip.track50, clip.speakerEmb512, synth, audioGain)
        val b64 = Base64.getEncoder().encodeToString(wavBytes)
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("baseline_audio_base64", JsonPrimitive(b64))
            put("baseline_rate_hz", JsonPrimitive(sr))
            put("label", JsonPrimitive(if (synth == "physical") "Tract2Vox 48 kHz 基线" else "Tract2Vox 24 kHz 基线"))
            put("device_effective", JsonPrimitive("cpu"))
        }
    }

    suspend fun renderPreset(
        clipId: String,
        presetIdStr: String?,
        customSource14: DoubleArray?,
        knots: List<MorphKnot>,
        interpMode: String,
        synth: String,
        smoothMs: Double,
        voicingGate: Boolean,
        f0Coupling: Boolean?,
        f0ShiftSemitones: Double?,
        f0TargetHz: Double?,
        isVoicelessTarget: Boolean?,
        creakIrregularity: Double?,
        includeBaseline: Boolean,
        audioGain: String,
    ): JsonObject {
        val clip = mutex.withLock { clipLru[clipId] }
            ?: throw NoSuchElementException("未找到已分析音频片段 ($clipId)")

        val t0 = System.currentTimeMillis()
        val resolved = resolvePresetOrCustom(presetIdStr, customSource14)
        val knotPairs = (if (knots.size >= 2) knots else listOf(MorphKnot(0.0, 1.0), MorphKnot(1.0, 1.0)))
            .map { it.t.coerceIn(0.0, 1.0) to it.v.coerceIn(0.0, 1.0) }
        val smoothstep = interpMode != "linear"
        val effectiveF0Target = f0TargetHz ?: resolved.f0Target
        val effectiveF0Shift = f0ShiftSemitones ?: if (effectiveF0Target == null) resolved.f0Shift else null

        val morphOut = NativeDspBridge.applyM33PhonationMorph(
            m33Phys = clip.track50.m33PhysFlat,
            f0Hz = clip.track50.f0Hz,
            voiced = clip.track50.voiced,
            source14 = resolved.s14,
            knots = knotPairs,
            interpModeSmoothstep = smoothstep,
            enableVoicingGate = voicingGate,
            smoothMs = smoothMs.coerceIn(0.0, 80.0),
            enableF0Coupling = f0Coupling ?: resolved.f0Coupling,
            f0ShiftSemitones = effectiveF0Shift,
            f0TargetHz = effectiveF0Target,
            f0MinLiftSemitones = resolved.f0MinLift,
            prModulationRatio = resolved.prModRatio,
            larynxHyDeltaCm = resolved.larynxHy,
            isVoicelessTarget = isVoicelessTarget ?: resolved.voiceless,
            supportsCreakIrregularity = resolved.supportsCreak,
            creakIrregularity = creakIrregularity ?: resolved.defaultCreak,
            f0JitterRatio = resolved.f0Jitter,
            prPulseRatio = resolved.prPulse,
            fps = M33Contract.CONTROL_FPS_50HZ,
            energyGate = clip.energyGate,
        )

        val morphedTrack = clip.track50.copy(
            m33PhysFlat = morphOut.m33Phys,
            f0Hz = morphOut.f0Hz,
            voiced = morphOut.voiced,
        )
        val (wavBytes, sr) = renderTrackWav(morphedTrack, clip.speakerEmb512, synth, audioGain)
        val b64 = Base64.getEncoder().encodeToString(wavBytes)
        val appliedCurve = if (morphOut.wEff.size == clip.track50.frames) {
            List(morphOut.wEff.size) { morphOut.wEff[it].toDouble() }
        } else {
            sampleKnotCurve(clip.track50.frames, M33Contract.CONTROL_FPS_50HZ, knotPairs, smoothstep)
        }
        val basePair = if (includeBaseline) renderTrackWav(clip.track50, clip.speakerEmb512, synth, audioGain) else null
        val elapsedMs = System.currentTimeMillis() - t0

        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("engine_mode", JsonPrimitive("m33"))
            put("audio_base64", JsonPrimitive(b64))
            put("rate_hz", JsonPrimitive(sr))
            put("label", JsonPrimitive(resolved.label))
            put("device_effective", JsonPrimitive("cpu"))
            put("synth_ms", JsonPrimitive(elapsedMs))
            put("applied_curves", buildJsonObject { put("preset", buildJsonArray { appliedCurve.forEach { add(JsonPrimitive(it)) } }) })
            put("f0_shift_st", JsonPrimitive(f0ShiftSemitones ?: resolved.f0Shift ?: 0.0))
            if (f0TargetHz != null || resolved.f0Target != null) {
                put("f0_target_hz", JsonPrimitive(f0TargetHz ?: resolved.f0Target!!))
            }
            if (basePair != null) {
                put("baseline_audio_base64", JsonPrimitive(Base64.getEncoder().encodeToString(basePair.first)))
                put("baseline_rate_hz", JsonPrimitive(basePair.second))
            }
        }
    }

    suspend fun renderDual(
        clipId: String,
        sourceId: String,
        curves: Map<String, List<MorphKnot>>,
        deltaGroups: Set<String>,
        anchors: List<Pair<Double, Double>>,
        interpMode: String,
        synth: String,
        voicingGate: Boolean,
        includeBaseline: Boolean,
        audioGain: String,
    ): JsonObject {
        val (target, src) = mutex.withLock {
            clipLru[clipId] to clipLru[sourceId]
        }
        val tgtClip = target ?: throw NoSuchElementException("目标音频片段未找到 ($clipId)")
        val srcClip = src ?: throw NoSuchElementException("参考音频片段未找到 ($sourceId)")
        val alignModeEff = if (anchors.isNotEmpty()) "textgrid" else "linear"
        return executeTransfer(
            targetTrack = tgtClip.track50,
            targetEmb = tgtClip.speakerEmb512,
            targetEnergyGate = tgtClip.energyGate,
            sourceTrack = srcClip.track50,
            sourceEmb = srcClip.speakerEmb512,
            sourceEnergyGate = srcClip.energyGate,
            curves = curves,
            deltaGroups = deltaGroups,
            anchors = anchors,
            interpMode = interpMode,
            synth = synth,
            voicingGate = voicingGate,
            includeBaseline = includeBaseline,
            audioGain = audioGain,
            alignMode = alignModeEff,
        )
    }

    suspend fun voiceTransfer(
        targetWavBytes: ByteArray?,
        targetRowsPa: List<FloatArray>?,
        sourceWavBytes: ByteArray?,
        sourceRowsPa: List<FloatArray>?,
        curves: Map<String, List<MorphKnot>>,
        anchors: List<Pair<Double, Double>>,
        voicingGate: Boolean,
        audioGain: String,
        sourceModeOverride: String? = null,
    ): JsonObject {
        val tgtTrack: ArticulatoryTrack50Hz
        var tgtEmb: FloatArray? = null
        var tgtEnergyGate: FloatArray? = null
        if (targetWavBytes != null) {
            val dec = WavCodec.decodeWavToMonoFloat(targetWavBytes)
            val res = mirrorPipeline.analyze(dec.samples, dec.sampleRateHz)
            tgtTrack = res.track50Hz
            tgtEmb = runCatching { vox2SpkEncoder.extractEmbedding(res.pcm16k) }.getOrNull()
            tgtEnergyGate = M33VoiceMorphGates.computeAudioEnergyGate50Hz(res.pcm16k, nFrames = tgtTrack.frames)
        } else if (!targetRowsPa.isNullOrEmpty()) {
            tgtTrack = m27RowsToTrack(targetRowsPa)
        } else {
            throw IllegalArgumentException("target 缺少 wav_base64 或 rows_pa")
        }

        val srcTrack: ArticulatoryTrack50Hz
        var srcEmb: FloatArray? = null
        var srcEnergyGate: FloatArray? = null
        if (sourceWavBytes != null) {
            val dec = WavCodec.decodeWavToMonoFloat(sourceWavBytes)
            val res = mirrorPipeline.analyze(dec.samples, dec.sampleRateHz)
            srcTrack = res.track50Hz
            srcEmb = runCatching { vox2SpkEncoder.extractEmbedding(res.pcm16k) }.getOrNull()
            srcEnergyGate = M33VoiceMorphGates.computeAudioEnergyGate50Hz(res.pcm16k, nFrames = srcTrack.frames)
        } else if (!sourceRowsPa.isNullOrEmpty()) {
            srcTrack = m27RowsToTrack(sourceRowsPa)
        } else {
            srcTrack = tgtTrack
            srcEmb = tgtEmb
            srcEnergyGate = tgtEnergyGate
        }

        val alignModeEff = when {
            !sourceModeOverride.isNullOrBlank() -> sourceModeOverride
            anchors.isNotEmpty() -> "textgrid"
            else -> "linear"
        }
        val transferRes = executeTransfer(
            targetTrack = tgtTrack,
            targetEmb = tgtEmb,
            targetEnergyGate = tgtEnergyGate,
            sourceTrack = srcTrack,
            sourceEmb = srcEmb,
            sourceEnergyGate = srcEnergyGate,
            curves = curves,
            deltaGroups = setOf("tract_all", "f0_pr"),
            anchors = anchors,
            interpMode = "smoothstep",
            synth = "neural",
            voicingGate = voicingGate,
            includeBaseline = false,
            audioGain = audioGain,
            alignMode = alignModeEff,
        )
        return transferRes
    }

    suspend fun extractPreset(clipId: String, label: String): JsonObject {
        val clip = mutex.withLock { clipLru[clipId] }
            ?: throw NoSuchElementException("未找到已分析音频片段 ($clipId)")
        val cleanLabel = label.trim().take(40).ifEmpty { "提取音色" }
        val rec = CustomMorphPresetRecord(
            id = "custom_${UUID.randomUUID().toString().replace("-", "").take(8)}",
            label = cleanLabel,
            desc = "从音频片段 ${clip.name} 提取的平均嗓音预设",
            source14_phys_pa = clip.steadySource14.toList(),
        )
        mutex.withLock {
            val list = ensureCustomPresetsLocked()
            list.add(rec)
            saveCustomPresetsLocked(list)
        }
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("preset", presetToJson(rec.id, rec.label, rec.desc, clip.steadySource14, 0.0, null, false, false, null, false, null, false))
        }
    }

    suspend fun savePreset(rec: CustomMorphPresetRecord): JsonObject {
        val item = if (rec.id.isBlank()) rec.copy(id = "custom_${UUID.randomUUID().toString().replace("-", "").take(8)}") else rec
        mutex.withLock {
            val list = ensureCustomPresetsLocked()
            list.removeAll { it.id == item.id }
            list.add(item)
            saveCustomPresetsLocked(list)
        }
        val s14 = DoubleArray(14) { i -> item.source14_phys_pa.getOrElse(i) { 0.0 } }
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("preset", presetToJson(item.id, item.label, item.desc, s14, item.f0_shift_semitones, item.f0_target_hz, item.default_f0_coupling, item.is_voiceless_target, null, false, null, false))
        }
    }

    suspend fun updatePreset(
        presetId: String,
        label: String?,
        desc: String?,
        s14: List<Double>?,
        f0ShiftSemitones: Double? = null,
        f0TargetHz: Double? = null,
        defaultF0Coupling: Boolean? = null,
        isVoicelessTarget: Boolean? = null,
    ): JsonObject {
        val updated = mutex.withLock {
            val list = ensureCustomPresetsLocked()
            val idx = list.indexOfFirst { it.id == presetId }
            if (idx < 0) throw NoSuchElementException("未找到自定义预设 ($presetId)")
            val cur = list[idx]
            val next = cur.copy(
                label = label?.trim()?.take(40)?.ifEmpty { cur.label } ?: cur.label,
                desc = desc ?: cur.desc,
                source14_phys_pa = if (s14 != null && s14.size == 14) s14 else cur.source14_phys_pa,
                f0_shift_semitones = f0ShiftSemitones ?: cur.f0_shift_semitones,
                f0_target_hz = f0TargetHz ?: cur.f0_target_hz,
                default_f0_coupling = defaultF0Coupling ?: cur.default_f0_coupling,
                is_voiceless_target = isVoicelessTarget ?: cur.is_voiceless_target,
            )
            list[idx] = next
            saveCustomPresetsLocked(list)
            next
        }
        val arr = DoubleArray(14) { i -> updated.source14_phys_pa.getOrElse(i) { 0.0 } }
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("preset", presetToJson(updated.id, updated.label, updated.desc, arr, updated.f0_shift_semitones, updated.f0_target_hz, updated.default_f0_coupling, updated.is_voiceless_target, null, false, null, false))
        }
    }

    suspend fun deletePreset(presetId: String): JsonObject {
        mutex.withLock {
            val list = ensureCustomPresetsLocked()
            val removed = list.removeAll { it.id == presetId }
            if (!removed) throw NoSuchElementException("未找到可删除的预设 ($presetId)")
            saveCustomPresetsLocked(list)
        }
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("deleted_id", JsonPrimitive(presetId))
        }
    }

    private suspend fun executeTransfer(
        targetTrack: ArticulatoryTrack50Hz,
        targetEmb: FloatArray?,
        targetEnergyGate: FloatArray?,
        sourceTrack: ArticulatoryTrack50Hz,
        sourceEmb: FloatArray?,
        sourceEnergyGate: FloatArray?,
        curves: Map<String, List<MorphKnot>>,
        deltaGroups: Set<String>,
        anchors: List<Pair<Double, Double>>,
        interpMode: String,
        synth: String,
        voicingGate: Boolean,
        includeBaseline: Boolean,
        audioGain: String,
        alignMode: String,
    ): JsonObject {
        val t0 = System.currentTimeMillis()
        val nTgt = targetTrack.frames
        val nSrc = sourceTrack.frames
        val durTgt = nTgt / M33Contract.CONTROL_FPS_50HZ
        val smoothstep = interpMode != "linear"

        val frameMap = IntArray(nTgt) { t ->
            if (nTgt <= 1 || nSrc <= 1) 0
            else if (anchors.isNotEmpty()) {
                val tSec = (t + 0.5) / M33Contract.CONTROL_FPS_50HZ
                val sSec = mapTimeWithAnchors(tSec, durTgt, nSrc / M33Contract.CONTROL_FPS_50HZ, anchors)
                (sSec * M33Contract.CONTROL_FPS_50HZ).toInt().coerceIn(0, nSrc - 1)
            } else {
                ((t.toDouble() / max(1, nTgt - 1)) * (nSrc - 1)).toInt().coerceIn(0, nSrc - 1)
            }
        }

        val wTract = sampleKnotCurve(nTgt, M33Contract.CONTROL_FPS_50HZ, curves["tract_all"]?.map { it.t to it.v } ?: emptyList(), smoothstep, 0.0)
        val wLips = sampleKnotCurve(nTgt, M33Contract.CONTROL_FPS_50HZ, curves["lips"]?.map { it.t to it.v } ?: emptyList(), smoothstep, 0.0)
        val wTongueJaw = sampleKnotCurve(nTgt, M33Contract.CONTROL_FPS_50HZ, curves["tongue_jaw"]?.map { it.t to it.v } ?: emptyList(), smoothstep, 0.0)
        val wVelum = sampleKnotCurve(nTgt, M33Contract.CONTROL_FPS_50HZ, curves["velum"]?.map { it.t to it.v } ?: emptyList(), smoothstep, 0.0)
        val wLarynx = sampleKnotCurve(nTgt, M33Contract.CONTROL_FPS_50HZ, curves["larynx"]?.map { it.t to it.v } ?: emptyList(), smoothstep, 0.0)
        val wGlottis = sampleKnotCurve(nTgt, M33Contract.CONTROL_FPS_50HZ, curves["glottis"]?.map { it.t to it.v } ?: emptyList(), smoothstep, 0.0)
        val wF0Pr = sampleKnotCurve(nTgt, M33Contract.CONTROL_FPS_50HZ, curves["f0_pr"]?.map { it.t to it.v } ?: emptyList(), smoothstep, 0.0)
        val wSpkArr = sampleKnotCurve(nTgt, M33Contract.CONTROL_FPS_50HZ, curves["speaker"]?.map { it.t to it.v } ?: emptyList(), smoothstep, 0.0)
        val wSpkMean = if (wSpkArr.isNotEmpty()) wSpkArr.average().toFloat().coerceIn(0f, 1f) else 0f

        val outPhys = targetTrack.m33PhysFlat.copyOf()
        val outF0 = targetTrack.f0Hz.copyOf()
        val outVoiced = targetTrack.voiced.copyOf()

        val (voicedGateA, speechGateA) = M33VoiceMorphGates.computeM33Gates(
            m33PhysFlat = targetTrack.m33PhysFlat,
            nFrames = nTgt,
            f0Voiced = outVoiced,
            energyGate = targetEnergyGate,
            fps = M33Contract.CONTROL_FPS_50HZ,
        )
        val alignedSrcPhys = FloatArray(nTgt * 33)
        val alignedSrcVoiced = FloatArray(nTgt)
        for (t in 0 until nTgt) {
            val srcIdx = frameMap[t]
            System.arraycopy(sourceTrack.m33PhysFlat, srcIdx * 33, alignedSrcPhys, t * 33, 33)
            alignedSrcVoiced[t] = sourceTrack.voiced[srcIdx]
        }
        val alignedSrcEnergyGate = M33VoiceMorphGates.resampleGateByMap(sourceEnergyGate, frameMap, nSrc)
        val (_, speechGateB) = M33VoiceMorphGates.computeM33Gates(
            m33PhysFlat = alignedSrcPhys,
            nFrames = nTgt,
            f0Voiced = alignedSrcVoiced,
            energyGate = alignedSrcEnergyGate,
            fps = M33Contract.CONTROL_FPS_50HZ,
        )

        // Active speech median of aligned source for delta-mode relative offsets (m33_voice_morph.py:1259-1281)
        val activeSrcIndices = (0 until nTgt).filter { speechGateB[it] > 0.35f }
        val medB = FloatArray(33) { j ->
            val srcVals = (if (activeSrcIndices.isNotEmpty()) activeSrcIndices else (0 until nTgt).toList())
                .map { alignedSrcPhys[it * 33 + j] }
                .sorted()
            if (srcVals.isEmpty()) M33Contract.SPECS[j].neutral else srcVals[srcVals.size / 2]
        }

        val wTractEff = FloatArray(nTgt)
        val wGlottisEff = FloatArray(nTgt)
        val wF0PrEff = FloatArray(nTgt)
        val wSpkEff = FloatArray(nTgt)

        fun applyGroupCols(t: Int, grpId: String, wEff: Float, cols: IntArray) {
            if (wEff <= 1e-4f) return
            val tOff = t * 33
            val isDelta = grpId in deltaGroups
            for (j in cols) {
                val srcVal = alignedSrcPhys[tOff + j]
                val targetVal = if (isDelta) targetTrack.m33PhysFlat[tOff + j] + (srcVal - medB[j]) else srcVal
                val next = outPhys[tOff + j] + wEff * (targetVal - outPhys[tOff + j])
                outPhys[tOff + j] = next.coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
            }
        }

        val tractCols = IntArray(20) { it }
        val lipsCols = intArrayOf(0, 1, 2, 3, 4, 5, 6)
        val tongueJawCols = intArrayOf(8, 9, 10, 11, 12, 13, 14, 15, 16)
        val velumCols = intArrayOf(7)
        val larynxCols = intArrayOf(17, 18, 19)
        val glottisCols = IntArray(12) { 21 + it }

        for (t in 0 until nTgt) {
            val srcIdx = frameMap[t]
            val tOff = t * 33
            val voicedFactor = if (voicingGate) voicedGateA[t] else 1f
            val speechFactor = if (voicingGate) speechGateA[t] else 1f
            val wt = wTract[t].toFloat() * if (voicingGate) min(1f, speechGateA[t] + 0.15f * speechGateB[t]) else 1f
            val wLipsEff = wLips[t].toFloat() * speechFactor
            val wTjEff = wTongueJaw[t].toFloat() * speechFactor
            val wVelEff = wVelum[t].toFloat() * speechFactor
            val wLarEff = wLarynx[t].toFloat() * speechFactor
            val wg = wGlottis[t].toFloat() * voicedFactor
            val wf = wF0Pr[t].toFloat() * voicedFactor
            wTractEff[t] = wt
            wGlottisEff[t] = wg
            wF0PrEff[t] = wf
            wSpkEff[t] = (wSpkArr[t].toFloat() * speechFactor).coerceIn(0f, 1f)

            applyGroupCols(t, "tract_all", wt, tractCols)
            applyGroupCols(t, "lips", wLipsEff, lipsCols)
            applyGroupCols(t, "tongue_jaw", wTjEff, tongueJawCols)
            applyGroupCols(t, "velum", wVelEff, velumCols)
            applyGroupCols(t, "larynx", wLarEff, larynxCols)
            applyGroupCols(t, "glottis", wg, glottisCols)

            if (wg > 1e-4f) {
                outVoiced[t] = ((1f - wg) * outVoiced[t] + wg * alignedSrcVoiced[t]).coerceIn(0f, 1f)
            }
            if (wf > 1e-4f) {
                val prTarget = if ("f0_pr" in deltaGroups) {
                    targetTrack.m33PhysFlat[tOff + 20] + (alignedSrcPhys[tOff + 20] - medB[20])
                } else {
                    alignedSrcPhys[tOff + 20]
                }
                outPhys[tOff + 20] = (outPhys[tOff + 20] + wf * (prTarget - outPhys[tOff + 20])).coerceIn(0f, 1600f)
                val f0A = outF0[t]
                val f0B = sourceTrack.f0Hz[srcIdx]
                if (f0A > 1f && f0B > 1f) {
                    val logBlend = (1.0 - wf) * ln(f0A.toDouble()) + wf * ln(f0B.toDouble())
                    outF0[t] = exp(logBlend).toFloat().coerceIn(20f, 1200f)
                }
            }
            val raOut = outPhys[tOff + 25]
            if (raOut <= 0.05f) {
                outVoiced[t] = min(outVoiced[t], (raOut / 0.05f).coerceIn(0f, 1f))
            }
        }

        val blendedEmb = if (targetEmb != null && sourceEmb != null && wSpkMean > 1e-4f) {
            val raw = FloatArray(512) { i -> (1f - wSpkMean) * targetEmb[i] + wSpkMean * sourceEmb[i] }
            var sq = 0.0
            for (v in raw) sq += v.toDouble() * v.toDouble()
            val norm = sqrt(sq).coerceAtLeast(1e-8)
            FloatArray(512) { i -> (raw[i] / norm).toFloat() }
        } else if (sourceEmb != null && wSpkMean > 0.5f) {
            sourceEmb
        } else {
            targetEmb
        }

        val outTrack = ArticulatoryTrack50Hz(nTgt, outPhys, outF0, outVoiced, targetTrack.phoneSpans)
        val (wavBytes, sr) = renderTrackWav(outTrack, blendedEmb, synth, audioGain)
        val b64 = Base64.getEncoder().encodeToString(wavBytes)
        val basePair = if (includeBaseline) renderTrackWav(targetTrack, targetEmb, synth, audioGain) else null
        val rowsPa = List(nTgt) { t -> M33Contract.m33PhysToM27Pa(outPhys, t * 33, outF0[t]) }
        val elapsedMs = System.currentTimeMillis() - t0
        val durRatio = if (nSrc > 0) nTgt.toDouble() / nSrc.toDouble() else 1.0

        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("engine_mode", JsonPrimitive("m33"))
            put("audio_base64", JsonPrimitive(b64))
            put("rate_hz", JsonPrimitive(sr))
            put("label", JsonPrimitive("Tract2Vox-Lite 24 kHz 神经合成"))
            put("device_effective", JsonPrimitive("cpu"))
            put("synth_ms", JsonPrimitive(elapsedMs))
            put("out_dur_sec", JsonPrimitive(durTgt))
            put("align_mode", JsonPrimitive(alignMode))
            put(
                "align_info",
                buildJsonObject {
                    put("mode", JsonPrimitive(alignMode))
                    put("mean_cost", JsonPrimitive(0.0))
                    put("num_anchors", JsonPrimitive(anchors.size))
                    put("frames_a", JsonPrimitive(nTgt))
                    put("frames_b", JsonPrimitive(nSrc))
                    put("dur_ratio", JsonPrimitive(round(durRatio * 1000.0) / 1000.0))
                },
            )
            put("rows_pa", buildJsonArray { rowsPa.forEach { row -> add(buildJsonArray { row.forEach { add(JsonPrimitive(it)) } }) } })
            put("m33_50hz_phys", buildJsonArray {
                for (t in 0 until nTgt) {
                    add(buildJsonArray { for (j in 0 until 33) add(JsonPrimitive(outPhys[t * 33 + j])) })
                }
            })
            put("m33_f0_hz", buildJsonArray { outF0.forEach { add(JsonPrimitive(it)) } })
            put("m33_voiced", buildJsonArray { outVoiced.forEach { add(JsonPrimitive(it)) } })
            put("target_frame_map", buildJsonArray { frameMap.forEach { add(JsonPrimitive(it)) } })
            put(
                "applied_curves",
                buildJsonObject {
                    put("tract_all", buildJsonArray { wTractEff.forEach { add(JsonPrimitive(it)) } })
                    put("glottis", buildJsonArray { wGlottisEff.forEach { add(JsonPrimitive(it)) } })
                    put("f0_pr", buildJsonArray { wF0PrEff.forEach { add(JsonPrimitive(it)) } })
                    put("speaker", buildJsonArray { wSpkEff.forEach { add(JsonPrimitive(it)) } })
                },
            )
            if (basePair != null) {
                put("baseline_audio_base64", JsonPrimitive(Base64.getEncoder().encodeToString(basePair.first)))
                put("baseline_rate_hz", JsonPrimitive(basePair.second))
            }
        }
    }

    private suspend fun renderTrackWav(
        track50: ArticulatoryTrack50Hz,
        spkEmb: FloatArray?,
        synth: String,
        audioGain: String,
    ): Pair<ByteArray, Int> {
        val (outPcm, outSr) = if (synth == "physical") {
            synthesisPipeline.synthesizeFromControlTrack(
                track50 = track50,
                speakerProfile = SpeakerProfile.MALE_JD2,
                customSpeakerEmb = spkEmb,
                voqsPreset = VoqsPresetId.MODAL,
            )
        } else {
            synthesisPipeline.synthesizeFromControlTrack24k(
                track50 = track50,
                speakerProfile = SpeakerProfile.MALE_JD2,
                customSpeakerEmb = spkEmb,
                voqsPreset = VoqsPresetId.MODAL,
            )
        }
        val gained = WavCodec.applyAudioGain(outPcm, audioGain)
        return WavCodec.encodePcm16Wav(gained, outSr) to outSr
    }

    private data class ResolvedMorphInput(
        val label: String,
        val s14: DoubleArray,
        val f0Shift: Double?,
        val f0Target: Double?,
        val f0MinLift: Double,
        val f0Coupling: Boolean,
        val voiceless: Boolean,
        val larynxHy: Double,
        val supportsCreak: Boolean,
        val defaultCreak: Double,
        val f0Jitter: Double,
        val prPulse: Double,
        val prModRatio: Double,
    )

    private suspend fun resolvePresetOrCustom(idStr: String?, customS14: DoubleArray?): ResolvedMorphInput {
        if (customS14 != null && customS14.size == 14) {
            return ResolvedMorphInput("自定义参数", customS14, 0.0, null, 0.0, false, false, 0.0, false, 0.3, 0.0, 0.0, 0.65)
        }
        val q = idStr?.trim()?.lowercase().orEmpty()
        val customMatch = mutex.withLock { ensureCustomPresetsLocked().firstOrNull { it.id == idStr } }
        if (customMatch != null) {
            return ResolvedMorphInput(
                label = customMatch.label,
                s14 = DoubleArray(14) { i -> customMatch.source14_phys_pa.getOrElse(i) { 0.0 } },
                f0Shift = customMatch.f0_shift_semitones,
                f0Target = customMatch.f0_target_hz,
                f0MinLift = 0.0,
                f0Coupling = customMatch.default_f0_coupling,
                voiceless = customMatch.is_voiceless_target,
                larynxHy = 0.0,
                supportsCreak = false,
                defaultCreak = 0.3,
                f0Jitter = 0.0,
                prPulse = 0.0,
                prModRatio = 0.65,
            )
        }
        val presetId = VOQS_MORPH_PROFILES.entries.firstOrNull { it.value.jsonKey == q }?.key
            ?: VoqsPresetId.MODAL
        val res = poseBank.resolveVoqsPreset(presetId)
        return ResolvedMorphInput(
            label = presetId.labelZh,
            s14 = res.source14Pa,
            f0Shift = res.f0ShiftSemitones,
            f0Target = res.f0TargetHz,
            f0MinLift = res.f0MinLiftSemitones,
            f0Coupling = res.enableF0Coupling,
            voiceless = res.isVoicelessTarget,
            larynxHy = res.larynxHyDeltaCm,
            supportsCreak = res.supportsCreakIrregularity,
            defaultCreak = res.creakIrregularity,
            f0Jitter = res.f0JitterRatio,
            prPulse = res.prPulseRatio,
            prModRatio = res.prModulationRatio,
        )
    }

    private fun m27RowsToTrack(rows: List<FloatArray>): ArticulatoryTrack50Hz {
        val n = rows.size
        if (n == 0) return ArticulatoryTrack50Hz(0, FloatArray(0), FloatArray(0), FloatArray(0))
        val flatM27 = FloatArray(n * M33Contract.M27_WIDTH)
        for (i in 0 until n) {
            val r = rows[i]
            val copyLen = min(M33Contract.M27_WIDTH, r.size)
            System.arraycopy(r, 0, flatM27, i * M33Contract.M27_WIDTH, copyLen)
        }
        val lifted = M33Contract.m27PaToM33PhysBatch(flatM27, n)
        return ArticulatoryTrack50Hz(n, lifted.m33PhysFlat, lifted.f0Hz, lifted.voiced)
    }

    private fun computeMedianSource14(
        track: ArticulatoryTrack50Hz,
        voicedGate: FloatArray? = null,
        speechGate: FloatArray? = null,
    ): DoubleArray {
        val voicedRows = if (voicedGate != null && voicedGate.size == track.frames) {
            (0 until track.frames).filter { voicedGate[it] > 0.5f }
        } else {
            (0 until track.frames).filter { track.voiced[it] > 0.5f }
        }
        val speechRows = if (voicedRows.isEmpty() && speechGate != null && speechGate.size == track.frames) {
            (0 until track.frames).filter { speechGate[it] > 0.5f }
        } else {
            emptyList()
        }
        val indices = when {
            voicedRows.isNotEmpty() -> voicedRows
            speechRows.isNotEmpty() -> speechRows
            else -> (0 until track.frames).toList()
        }
        return DoubleArray(14) { k ->
            val dim = M33Contract.SOURCE14_M33_INDICES[k]
            val vals = indices.map { t -> track.m33PhysFlat[t * 33 + dim].toDouble() }.sorted()
            if (vals.isEmpty()) M33Contract.SPECS[dim].neutral.toDouble() else vals[vals.size / 2]
        }
    }

    private fun computeWaveformPeaks(pcm: FloatArray, bins: Int): List<Float> {
        if (pcm.isEmpty() || bins <= 0) return List(bins) { 0f }
        val step = max(1, pcm.size / bins)
        return List(bins) { b ->
            val start = b * step
            val end = min(pcm.size, start + step)
            var peak = 0f
            for (i in start until end) peak = max(peak, abs(pcm[i]))
            peak
        }
    }

    private fun sampleKnotCurve(
        frames: Int,
        fps: Double,
        knots: List<Pair<Double, Double>>,
        smoothstep: Boolean,
        fallback: Double = 1.0,
    ): List<Double> {
        if (frames <= 0) return emptyList()
        if (knots.isEmpty()) return List(frames) { fallback }
        val sorted = knots.sortedBy { it.first }
        return List(frames) { idx ->
            val t = if (frames > 1) idx.toDouble() / (frames - 1).toDouble() else 0.0
            val v = when {
                t <= sorted.first().first -> sorted.first().second
                t >= sorted.last().first -> sorted.last().second
                else -> {
                    var res = sorted.last().second
                    for (k in 0 until sorted.size - 1) {
                        val (t0, v0) = sorted[k]
                        val (t1, v1) = sorted[k + 1]
                        if (t in t0..t1) {
                            val u = if (t1 > t0) ((t - t0) / (t1 - t0)).coerceIn(0.0, 1.0) else 0.0
                            val w = if (smoothstep) 0.5 - 0.5 * cos(PI * u) else u
                            res = v0 + w * (v1 - v0)
                            break
                        }
                    }
                    res
                }
            }
            v.coerceIn(0.0, 1.0)
        }
    }

    private fun mapTimeWithAnchors(
        tSec: Double,
        durTgt: Double,
        durSrc: Double,
        anchors: List<Pair<Double, Double>>,
    ): Double {
        val pts = ArrayList<Pair<Double, Double>>(anchors.size + 2)
        pts.add(0.0 to 0.0)
        pts.addAll(anchors.sortedBy { it.first })
        pts.add(durTgt to durSrc)
        for (k in 0 until pts.size - 1) {
            val (ta0, tb0) = pts[k]
            val (ta1, tb1) = pts[k + 1]
            if (tSec <= ta1 || k == pts.size - 2) {
                val u = if (ta1 > ta0) ((tSec - ta0) / (ta1 - ta0)).coerceIn(0.0, 1.0) else 0.0
                return tb0 + u * (tb1 - tb0)
            }
        }
        return tSec
    }

    private fun presetToJson(
        id: String,
        label: String,
        desc: String,
        s14: DoubleArray,
        f0Shift: Double,
        f0Target: Double?,
        f0Coupling: Boolean,
        voiceless: Boolean,
        larynxHy: Double?,
        supportsCreak: Boolean,
        defaultCreak: Double?,
        builtin: Boolean,
    ): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(id))
        put("label", JsonPrimitive(label))
        put("desc", JsonPrimitive(desc))
        put("f0_shift_semitones", JsonPrimitive(f0Shift))
        put("f0_target_hz", f0Target?.let { JsonPrimitive(it) } ?: JsonNull)
        put("default_f0_coupling", JsonPrimitive(f0Coupling))
        put("is_voiceless_target", JsonPrimitive(voiceless))
        put("larynx_hy_delta_cm", larynxHy?.let { JsonPrimitive(it) } ?: JsonNull)
        put("supports_creak_irregularity", JsonPrimitive(supportsCreak))
        put("default_creak_irregularity", defaultCreak?.let { JsonPrimitive(it) } ?: JsonNull)
        put("supports_diplophonia", JsonPrimitive(id == "diplophonia"))
        put("default_diplophonia_mode", JsonNull)
        put("default_diplophonia_ratio", JsonNull)
        put("experimental", JsonPrimitive(false))
        put("builtin", JsonPrimitive(builtin))
        put("source_origin", JsonPrimitive(if (builtin) "builtin" else "custom"))
        put("recording_id", JsonNull)
        put("extraction_model", JsonNull)
        put("source14_phys_pa", buildJsonArray { s14.forEach { add(JsonPrimitive(it)) } })
        put(
            "source14_params",
            buildJsonObject {
                for (i in 0 until 14) {
                    val key = M33Contract.SPECS[M33Contract.SOURCE14_M33_INDICES[i]].name
                    put(key, JsonPrimitive(s14[i]))
                }
            },
        )
        put(
            "source9_phys_pa",
            buildJsonArray {
                for (idx in intArrayOf(0, 1, 2, 3, 4, 5, 8, 6, 12)) add(JsonPrimitive(s14[idx]))
            },
        )
        put(
            "source_params",
            buildJsonObject {
                put("pr_pa", JsonPrimitive(s14[0]))
                put("xb_cm", JsonPrimitive(s14[1]))
                put("xt_cm", JsonPrimitive(s14[2]))
                put("ca_cm2", JsonPrimitive(s14[3]))
                put("lag_rad", JsonPrimitive(s14[4]))
                put("ra", JsonPrimitive(s14[5]))
                put("ps", JsonPrimitive(s14[8]))
                put("fl_pct", JsonPrimitive(s14[6]))
                put("shim_pct", JsonPrimitive(s14[12]))
            },
        )
    }

    private fun groupObj(
        id: String,
        label: String,
        desc: String,
        recDelta: Boolean,
        isSpeaker: Boolean,
        isTiming: Boolean,
        reqAlign: Boolean,
    ): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(id))
        put("label", JsonPrimitive(label))
        put("desc", JsonPrimitive(desc))
        put("recommended_delta", JsonPrimitive(recDelta))
        put("coupling_note", JsonPrimitive(""))
        put("is_speaker", JsonPrimitive(isSpeaker))
        put("is_timing", JsonPrimitive(isTiming))
        put("requires_alignment", JsonPrimitive(reqAlign))
    }
}

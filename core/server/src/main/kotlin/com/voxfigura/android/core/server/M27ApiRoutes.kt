package com.voxfigura.android.core.server

import com.voxfigura.android.core.domain.ArticulatoryTrack50Hz
import com.voxfigura.android.core.domain.M33Contract
import com.voxfigura.android.core.domain.SpeakerProfile
import com.voxfigura.android.core.domain.VOQS_MORPH_PROFILES
import com.voxfigura.android.core.domain.VoqsPresetId
import com.voxfigura.android.core.engine.AudioFrontend16kImpl
import com.voxfigura.android.core.engine.IpaRecordingEditsHelper
import com.voxfigura.android.core.engine.WavCodec
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

internal data class ValidatedVtlnArgs(
    val mode: String,
    val alphaPharynx: Double?,
    val alphaOral: Double?,
    val fBreakHz: Double,
)

internal data class ValidatedHoldPreviewArgs(
    val m27: FloatArray,
    val frames: Int,
    val audioGain: String,
    val speakerProfile: SpeakerProfile,
    val customSpeakerB64: String?,
)

internal object M27RequestValidator {
    fun parseVtlnArgs(obj: JsonObject): Pair<ValidatedVtlnArgs?, Pair<String, String>?> {
        val rawMode = obj["anatomy_vtln_mode"]
        val mode = when {
            rawMode == null || rawMode is JsonNull -> "off"
            rawMode is JsonPrimitive && rawMode.isString -> {
                val norm = rawMode.content.trim().lowercase()
                if (norm !in AudioFrontend16kImpl.VTLN_MODES) {
                    return null to ("validation_error" to "anatomy_vtln_mode 须为 ${AudioFrontend16kImpl.VTLN_MODES.joinToString(", ")}")
                }
                norm
            }
            else -> return null to ("validation_error" to "anatomy_vtln_mode 须为字符串")
        }

        fun parseOptionalScalar(field: String, lo: Double, hi: Double): Pair<Double?, Pair<String, String>?> {
            val el = obj[field]
            if (el == null || el is JsonNull) return null to null
            val d = if (el is JsonPrimitive && !el.isString) el.doubleOrNull() else null
            if (d == null || !d.isFinite() || d < lo || d > hi) {
                return null to ("out_of_range" to "$field 必须在 [$lo, $hi] 范围内")
            }
            return d to null
        }

        val (ap, apErr) = parseOptionalScalar(
            "anatomy_vtln_alpha_pharynx",
            AudioFrontend16kImpl.VTLN_ALPHA_PHARYNX_MIN,
            AudioFrontend16kImpl.VTLN_ALPHA_PHARYNX_MAX,
        )
        if (apErr != null) return null to apErr

        val (ao, aoErr) = parseOptionalScalar(
            "anatomy_vtln_alpha_oral",
            AudioFrontend16kImpl.VTLN_ALPHA_ORAL_MIN,
            AudioFrontend16kImpl.VTLN_ALPHA_ORAL_MAX,
        )
        if (aoErr != null) return null to aoErr

        val (fb, fbErr) = parseOptionalScalar(
            "anatomy_vtln_f_break_hz",
            AudioFrontend16kImpl.VTLN_BREAK_HZ_MIN,
            AudioFrontend16kImpl.VTLN_BREAK_HZ_MAX,
        )
        if (fbErr != null) return null to fbErr

        return ValidatedVtlnArgs(
            mode = mode,
            alphaPharynx = ap,
            alphaOral = ao,
            fBreakHz = fb ?: AudioFrontend16kImpl.VTLN_DEFAULT_BREAK_HZ,
        ) to null
    }

    fun parseHoldPreviewArgs(
        obj: JsonObject,
        resolveProfile: (String?) -> SpeakerProfile = { raw ->
            when (raw?.trim()?.lowercase()) {
                "default-female", "female" -> SpeakerProfile.FEMALE
                else -> SpeakerProfile.MALE_JD2
            }
        },
    ): Pair<ValidatedHoldPreviewArgs?, Pair<String, String>?> {
        val ctrl = obj["controls"].asJsonArrayOrNull()
            ?: return null to ("validation_error" to "controls 必须为 27 维向量")
        if (ctrl.size != M33Contract.M27_WIDTH) {
            return null to ("validation_error" to "controls 必须为 27 维向量")
        }
        val m27 = FloatArray(M33Contract.M27_WIDTH) { i ->
            val p = ctrl[i] as? JsonPrimitive
            val d = if (p != null && !p.isString && p !is JsonNull) p.doubleOrNull() else null
            if (d == null || !d.isFinite()) {
                return null to ("validation_error" to "controls[$i] 必须为有限数值")
            }
            d.toFloat()
        }

        val rawFrames = obj["frames"]
        val frames = when {
            rawFrames == null || rawFrames is JsonNull -> 50
            rawFrames is JsonPrimitive && !rawFrames.isString -> {
                val d = rawFrames.doubleOrNull()
                if (d == null || !d.isFinite() || d != floor(d) || d < 25.0 || d > 150.0) {
                    return null to ("out_of_range" to "frames 预览帧数须为 25–150 帧")
                }
                d.toInt()
            }
            else -> return null to ("out_of_range" to "frames 预览帧数须为 25–150 帧")
        }

        val rawSpk = obj["speaker_wav_base64"].takeUnless { it == null || it is JsonNull }
            ?: obj["speaker_ref_wav_base64"].takeUnless { it == null || it is JsonNull }
            ?: obj["speaker_ref_base64"].takeUnless { it == null || it is JsonNull }
        val customSpkB64 = when {
            rawSpk == null -> null
            rawSpk is JsonPrimitive && rawSpk.isString -> rawSpk.content.trim().takeIf { it.isNotEmpty() }
            else -> return null to ("validation_error" to "speaker_wav_base64 须为 Base64 WAV 字符串")
        }

        val spkProfileStr = obj["speaker_profile"].stringOrNull()
        val gain = obj["audio_gain"].stringOrNull() ?: "peak"

        return ValidatedHoldPreviewArgs(
            m27 = m27,
            frames = frames,
            audioGain = gain,
            speakerProfile = resolveProfile(spkProfileStr),
            customSpeakerB64 = customSpkB64,
        ) to null
    }
}

private data class CachedRealtimeSpeaker(
    val embedding512: FloatArray,
    val medianF0Hz: Double,
)

private data class RealtimeLeftContext(
    val physFlat: FloatArray,
    val f0Hz: FloatArray,
    val voiced: FloatArray,
    val frames: Int,
)

private const val MAX_REALTIME_LRU_ENTRIES = 24
private const val MAX_LEFT_CONTEXT_FRAMES = 15

/**
 * Registers M27/M33 acoustic inversion, alignment, resynthesis, Live Mirror real-time tracking,
 * and ASR compatibility routes under `/api/m27/...`.
 */
internal fun Route.registerM27ApiRoutes(
    services: LocalEngineServices,
    interactiveDispatcher: CoroutineDispatcher,
    heavyDispatcher: CoroutineDispatcher,
) {
    val json = Json { ignoreUnknownKeys = true }
    val realtimeSpeakers = Collections.synchronizedMap(
        object : LinkedHashMap<String, CachedRealtimeSpeaker>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedRealtimeSpeaker>?): Boolean =
                size > MAX_REALTIME_LRU_ENTRIES
        },
    )
    val realtimeLeftContexts = Collections.synchronizedMap(
        object : LinkedHashMap<String, RealtimeLeftContext>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RealtimeLeftContext>?): Boolean =
                size > MAX_REALTIME_LRU_ENTRIES
        },
    )

    fun resolveSpeakerProfile(raw: String?): SpeakerProfile = when (raw?.trim()?.lowercase()) {
        "default-female", "female" -> SpeakerProfile.FEMALE
        else -> SpeakerProfile.MALE_JD2
    }

    fun resolveVoqsPreset(raw: String?): VoqsPresetId {
        val clean = raw?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty() || clean == "none") return VoqsPresetId.MODAL
        return VOQS_MORPH_PROFILES.entries.firstOrNull { it.value.jsonKey == clean }?.key ?: VoqsPresetId.MODAL
    }

    fun resolveSpeakerSelection(obj: JsonObject): Triple<String?, Boolean, Pair<String, String>?> {
        val refA = obj["speaker_ref_wav_base64"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val refB = obj["speaker_ref_base64"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val refC = obj["speaker_wav_base64"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val distinctRefs = listOfNotNull(refA, refB, refC).distinct()
        if (distinctRefs.size > 1) {
            return Triple(null, false, "speaker_ref_wav_base64" to "多个说话人参考音频字段内容冲突")
        }
        val spkB64 = distinctRefs.firstOrNull()
        val rawProfile = obj["speaker_profile"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        if (rawProfile != null) {
            val validBuiltins = setOf("default-male", "male", "default-female", "female")
            if (rawProfile.lowercase() !in validBuiltins || spkB64 != null) {
                return Triple(null, true, "speaker_profile" to "请选择内置默认男声、默认女声或上传一个参考音")
            }
        }
        return Triple(spkB64, rawProfile != null, null)
    }

    suspend fun extractSpeakerEmbAndF0(wavB64: String?): Pair<FloatArray?, Double?> {
        if (wavB64.isNullOrBlank()) return null to null
        val bytes = decodeBase64Strict(wavB64) ?: return null to null
        val decoded = try {
            withContext(heavyDispatcher) {
                AudioFormatDecoder.decodeAudioBytesToMonoFloat(bytes, null, services.compressedAudioDecoder)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null to null
        }
        val pcm16 = AudioFrontend16kImpl.trimCenteredMaxDuration16k(
            AudioFrontend16kImpl.resampleMono(decoded.samples, decoded.sampleRateHz, 16000),
            AudioFrontend16kImpl.MAX_SPEAKER_REF_DURATION_SEC,
        )
        val emb = services.vox2SpkEncoder?.let { enc ->
            runCatching {
                if (pcm16.size >= 8000) withContext(heavyDispatcher) { enc.extractEmbedding(pcm16) } else null
            }.getOrNull()
        }
        val medF0 = services.swiftF0Tracker?.let { tr ->
            runCatching {
                val p = withContext(heavyDispatcher) { tr.estimatePitch50Hz(pcm16) }
                val vals = (0 until p.frames).filter { p.voicedMask[it] > 0.5f && p.rawF0Hz[it] > 20f }.map { p.rawF0Hz[it].toDouble() }.sorted()
                if (vals.isNotEmpty()) vals[vals.size / 2] else null
            }.getOrNull()
        }
        return emb to medF0
    }

    fun parseTrackChecked(
        m27Arr: JsonArray,
        m33Arr: JsonArray?,
        m33F0Arr: JsonArray?,
        m33VoicedArr: JsonArray?,
    ): Pair<ArticulatoryTrack50Hz?, Pair<String, Pair<String, String>>?> {
        val t = m27Arr.size
        if (t == 0) return ArticulatoryTrack50Hz(0, FloatArray(0), FloatArray(0), FloatArray(0)) to null

        if (m33Arr != null) {
            if (m33Arr.size != t) {
                return null to ("validation_error" to ("m33_50hz_phys" to "m33_50hz_phys 帧数必须与 m27_50hz_pa 一致"))
            }
            val physFlat = FloatArray(t * M33Contract.M33_WIDTH)
            val f0 = FloatArray(t)
            val voiced = FloatArray(t)
            for (r in 0 until t) {
                val row = m33Arr[r].asJsonArrayOrNull()
                    ?: return null to ("validation_error" to ("m33_50hz_phys[$r]" to "m33_50hz_phys[$r] 必须为数组"))
                if (row.size < M33Contract.M33_WIDTH) {
                    return null to ("validation_error" to ("m33_50hz_phys[$r]" to "m33_50hz_phys[$r] 维度不足 33"))
                }
                for (c in 0 until M33Contract.M33_WIDTH) {
                    val d = row[c].doubleOrNull()
                    if (d == null || !d.isFinite()) {
                        return null to ("out_of_range" to ("m33_50hz_phys[$r][$c]" to "m33_50hz_phys[$r][$c] 必须为有限数值"))
                    }
                    val lo = M33Contract.M33_MIN[c].toDouble() - 1e-2
                    val hi = M33Contract.M33_MAX[c].toDouble() + 1e-2
                    if (d < lo || d > hi) {
                        return null to ("out_of_range" to ("m33_50hz_phys[$r][$c]" to "m33_50hz_phys[$r][$c] 超出合理物理范围 [$lo, $hi] ($d)"))
                    }
                    physFlat[r * 33 + c] = d.toFloat().coerceIn(M33Contract.M33_MIN[c], M33Contract.M33_MAX[c])
                }
                val f0Val = if (m33F0Arr != null && r < m33F0Arr.size) {
                    val v = m33F0Arr[r].doubleOrNull()
                    if (v == null || !v.isFinite() || v !in 1.0..4000.0) {
                        return null to ("out_of_range" to ("m33_f0_hz[$r]" to "m33_f0_hz[$r] 超出有效基频范围 ($v)"))
                    }
                    v.toFloat()
                } else {
                    145f
                }
                f0[r] = f0Val
                voiced[r] = m33VoicedArr?.getOrNull(r).doubleOrNull()?.takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f)
                    ?: if (physFlat[r * 33 + 20] > 40f) 1f else 0f
            }
            return ArticulatoryTrack50Hz(t, physFlat, f0, voiced) to null
        }

        val rawM27 = FloatArray(t * M33Contract.M27_WIDTH)
        for (r in 0 until t) {
            val row = m27Arr[r].asJsonArrayOrNull()
                ?: return null to ("validation_error" to ("m27_50hz_pa[$r]" to "m27_50hz_pa[$r] 必须为 27 维数组"))
            if (row.size < M33Contract.M27_WIDTH) {
                return null to ("validation_error" to ("m27_50hz_pa[$r]" to "m27_50hz_pa[$r] 维度不足 27"))
            }
            for (c in 0 until M33Contract.M27_WIDTH) {
                val d = row[c].doubleOrNull()
                if (d == null || !d.isFinite() || kotlin.math.abs(d) > 1e5) {
                    return null to ("out_of_range" to ("m27_50hz_pa[$r][$c]" to "m27_50hz_pa[$r][$c] 超出有限范围 ($d)"))
                }
                rawM27[r * M33Contract.M27_WIDTH + c] = d.toFloat()
            }
        }
        val lifted = M33Contract.m27PaToM33PhysBatch(rawM27, t)
        return ArticulatoryTrack50Hz(t, lifted.m33PhysFlat, lifted.f0Hz, lifted.voiced) to null
    }

    fun m33FlatToM27Json(track: ArticulatoryTrack50Hz): JsonArray = buildJsonArray {
        for (r in 0 until track.frames) {
            val m27 = M33Contract.m33PhysToM27Pa(track.m33PhysFlat, r * 33, track.f0Hz[r])
            add(buildJsonArray { for (v in m27) add(JsonPrimitive(round(v.toDouble() * 10000.0) / 10000.0)) })
        }
    }

    fun m33FlatToM33Json(track: ArticulatoryTrack50Hz): JsonArray = buildJsonArray {
        for (r in 0 until track.frames) {
            add(
                buildJsonArray {
                    for (c in 0 until M33Contract.M33_WIDTH) {
                        add(JsonPrimitive(round(track.m33PhysFlat[r * 33 + c].toDouble() * 10000.0) / 10000.0))
                    }
                },
            )
        }
    }

    fun computeGlottisSummary(track: ArticulatoryTrack50Hz): String {
        val voicedIdx = (0 until track.frames).filter { track.voiced[it] > 0.5f && track.f0Hz[it] > 20f }
        val f0Mean = if (voicedIdx.isNotEmpty()) voicedIdx.map { track.f0Hz[it].toDouble() }.average() else 145.0
        val prMean = (0 until track.frames).map { track.m33PhysFlat[it * 33 + 20].toDouble() }.average()
        val xbMean = (0 until track.frames).map { track.m33PhysFlat[it * 33 + 21].toDouble() }.average()
        val xtMean = (0 until track.frames).map { track.m33PhysFlat[it * 33 + 22].toDouble() }.average()
        val caMean = (0 until track.frames).map { track.m33PhysFlat[it * 33 + 23].toDouble() }.average()
        return "F0均值 ${f0Mean.toInt()} Hz · PR ${prMean.toInt()} Pa · XB ${"%.3f".format(xbMean)}/XT ${"%.3f".format(xtMean)} · CA ${"%.3f".format(caMean)}"
    }

    post("/api/m27/reconstruct") {
        val mirror = services.mirrorPipeline
        val vtl = services.vtlEngine
        val synth = services.synthesisPipeline
        if (mirror == null || vtl == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "声道反演与对齐管线未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        if (obj["device"].stringOrNull()?.trim()?.lowercase() == "cuda") {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "device_unavailable", "Android 设备仅支持 CPU/XNNPACK 推理")
            return@post
        }
        val (spkRefB64, hasExplicitProfile, spkSelErr) = resolveSpeakerSelection(obj)
        if (spkSelErr != null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", spkSelErr.second, field = spkSelErr.first)
            return@post
        }
        val (vtlnArgs, vtlnErr) = M27RequestValidator.parseVtlnArgs(obj)
        if (vtlnArgs == null) {
            val (errCode, errMsg) = vtlnErr ?: ("validation_error" to "VTLN 参数无效")
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, errCode, errMsg)
            return@post
        }

        val wavB64 = obj["wav_base64"].stringOrNull() ?: obj["audio_base64"].stringOrNull()
        if (wavB64.isNullOrBlank()) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "缺少 wav_base64")
            return@post
        }
        val wavBytes = decodeBase64Strict(wavB64)
        if (wavBytes == null || wavBytes.size < 16) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "wav_base64 解码失败或音频过短")
            return@post
        }
        val decoded = try {
            withContext(heavyDispatcher) {
                AudioFormatDecoder.decodeAudioBytesToMonoFloat(
                    wavBytes,
                    obj["filename"].stringOrNull(),
                    services.compressedAudioDecoder,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "音频解码失败: ${err.message}")
            return@post
        }
        val durCheck = decoded.samples.size.toDouble() / decoded.sampleRateHz.toDouble()
        if (durCheck > 60.5) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "输入音频时长超过 60 秒上限")
            return@post
        }

        val lang = obj["lang"].stringOrNull() ?: "auto"
        val alignModeReq = obj["alignment_mode"].stringOrNull()?.trim()?.lowercase() ?: "blind"
        val synthMode = obj["synth_mode"].stringOrNull()?.trim()?.lowercase() ?: "both"
        val audioGain = obj["audio_gain"].stringOrNull() ?: "peak"
        val fps = (obj["fps"].intOrNull() ?: 25).coerceIn(5, 50)
        val spkProfileStr = obj["speaker_profile"].stringOrNull() ?: "default-male"
        val spkProfile = resolveSpeakerProfile(spkProfileStr)

        var customEmb: FloatArray? = null
        if (spkRefB64 != null) {
            val (emb, _) = extractSpeakerEmbAndF0(spkRefB64)
            if (emb == null) {
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "speaker_ref_wav_base64 解码或声纹提取失败")
                return@post
            }
            customEmb = emb
        }

        val tStart = System.currentTimeMillis()
        val analysis = runCatching {
            withContext(heavyDispatcher) {
                mirror.analyze(
                    pcm = decoded.samples,
                    sampleRateHz = decoded.sampleRateHz,
                    enableDenoise = false,
                    langCode = lang,
                    vtlnMode = vtlnArgs.mode,
                    vtlnAlphaPharynx = vtlnArgs.alphaPharynx,
                    vtlnAlphaOral = vtlnArgs.alphaOral,
                    vtlnFBreakHz = vtlnArgs.fBreakHz,
                )
            }
        }.getOrElse { err ->
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", err.message ?: "声道反演失败")
            return@post
        }

        val track = analysis.track50Hz
        if (synthMode == "glottis") {
            val glottisRows = buildJsonArray {
                for (r in 0 until track.frames) {
                    val o = r * 33
                    add(
                        buildJsonArray {
                            add(JsonPrimitive(track.f0Hz[r].toDouble()))
                            add(JsonPrimitive(track.m33PhysFlat[o + 20].toDouble()))
                            add(JsonPrimitive(track.m33PhysFlat[o + 21].toDouble()))
                            add(JsonPrimitive(track.m33PhysFlat[o + 22].toDouble()))
                            add(JsonPrimitive(track.m33PhysFlat[o + 23].toDouble()))
                            add(JsonPrimitive(track.m33PhysFlat[o + 24].toDouble()))
                            add(JsonPrimitive(track.m33PhysFlat[o + 25].toDouble()))
                            add(JsonPrimitive(track.m33PhysFlat[o + 28].toDouble()))
                            add(JsonPrimitive(track.m33PhysFlat[o + 26].toDouble()))
                            add(JsonPrimitive(track.m33PhysFlat[o + 32].toDouble()))
                        },
                    )
                }
            }
            ServerSecurityGuard.respondJsonString(
                call,
                buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("device_effective", JsonPrimitive("cpu"))
                    put("glottis_50hz_pa", glottisRows)
                    put("wall_seconds", JsonPrimitive((System.currentTimeMillis() - tStart) / 1000.0))
                }.toString(),
            )
            return@post
        }

        val wantNeural = synthMode in setOf("both", "neural", "auto")
        val wantVtl = synthMode in setOf("both", "vtl", "auto")
        if ((wantNeural || spkRefB64 != null) && customEmb == null && !hasExplicitProfile && analysis.pcm16k.size >= 8000) {
            customEmb = services.vox2SpkEncoder?.let { enc ->
                runCatching { withContext(heavyDispatcher) { enc.extractEmbedding(analysis.pcm16k) } }.getOrNull()
            }
        }

        var neuralWavB64: String? = null
        var vtlWavB64: String? = null
        if ((wantNeural || wantVtl) && synth != null) {
            val (pcm48, _) = withContext(heavyDispatcher) {
                synth.synthesizeFromControlTrack(track, spkProfile, customEmb, VoqsPresetId.MODAL)
            }
            if (wantNeural) {
                val pcm24 = AudioFrontend16kImpl.resampleMono(pcm48, 48000, 24000)
                val w24 = WavCodec.encodePcm16Wav(WavCodec.applyAudioGain(pcm24, audioGain), 24000)
                neuralWavB64 = Base64.getEncoder().encodeToString(w24)
            }
            if (wantVtl) {
                val w48 = WavCodec.encodePcm16Wav(WavCodec.applyAudioGain(pcm48, audioGain), 48000)
                vtlWavB64 = Base64.getEncoder().encodeToString(w48)
            }
        }

        val skipAlign = alignModeReq == "none"
        val decodedDurSec = decoded.samples.size.toDouble() / decoded.sampleRateHz.coerceAtLeast(8000).toDouble()
        val tgMarginSec = if (AudioFormatDecoder.isRiffWaveBytes(wavBytes)) 0.0005 else 0.010
        val tgDurSec = max(0.02, floor((decodedDurSec - tgMarginSec) * 1_000_000.0) / 1_000_000.0)

        val animFrames = withContext(interactiveDispatcher) { vtl.extractM27AnimV3("JD2", track, fps) }
        val animJson = IpaRecordingEditsHelper.buildM27AnimPayload(animFrames, fps)
        val textGridStr = if (skipAlign) "" else mirror.buildTextGrid(analysis.alignedPhones, tgDurSec)
        val phonesArr = if (skipAlign) {
            JsonArray(emptyList())
        } else {
            buildJsonArray {
                for (sp in analysis.alignedPhones) {
                    val s0 = sp.startFrame50Hz * 0.02
                    val s1 = sp.endFrame50Hz * 0.02
                    add(
                        buildJsonObject {
                            put("ipa", JsonPrimitive(sp.ipa))
                            put("pid", JsonPrimitive(0))
                            put("start_s", JsonPrimitive(s0))
                            put("end_s", JsonPrimitive(s1))
                            put("dur_ms", JsonPrimitive(round((s1 - s0) * 1000.0).toInt()))
                            put("conf", JsonPrimitive(0.85))
                            put("is_sil", JsonPrimitive(sp.ipa == "sil" || sp.ipa.isBlank()))
                            put("is_vowel", JsonPrimitive(false))
                            put("lang", JsonPrimitive(lang))
                        },
                    )
                }
            }
        }

        val wallSec = (System.currentTimeMillis() - tStart) / 1000.0
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("job_id", JsonPrimitive("m27_${System.currentTimeMillis()}"))
            put("dur_sec", JsonPrimitive(round(analysis.durationSec * 1000.0) / 1000.0))
            put("device_effective", JsonPrimitive("cpu"))
            put("fps_hz", JsonPrimitive(50))
            put("m27_names", buildJsonArray { M33Contract.M27_NAMES.forEach { add(JsonPrimitive(it)) } })
            put("m27_50hz_pa", m33FlatToM27Json(track))
            put("m33_names", buildJsonArray { M33Contract.M33_NAMES.forEach { add(JsonPrimitive(it)) } })
            put("m33_50hz_phys", m33FlatToM33Json(track))
            put("m33_f0_hz", buildJsonArray { track.f0Hz.forEach { add(JsonPrimitive(round(it * 100.0) / 100.0)) } })
            put("m33_voiced", buildJsonArray { track.voiced.forEach { add(JsonPrimitive(it)) } })
            put(
                "anatomy_vtln",
                buildJsonObject {
                    put("mode", JsonPrimitive(analysis.vtlnMode))
                    put("alpha_pharynx", JsonPrimitive(analysis.vtlnAlphaPharynx))
                    put("alpha_oral", JsonPrimitive(analysis.vtlnAlphaOral))
                    put("f_break_hz", JsonPrimitive(analysis.vtlnFBreakHz))
                    val f0P60 = analysis.vtlnF0P60Hz
                    if (f0P60 != null) put("f0_p60_hz", JsonPrimitive(f0P60)) else put("f0_p60_hz", JsonNull)
                    put("active", JsonPrimitive(analysis.vtlnActive))
                },
            )
            put("tract_glottis_anim", animJson)
            if (vtlWavB64 != null) put("vtl_48k_wav_base64", JsonPrimitive(vtlWavB64))
            if (neuralWavB64 != null) put("neural_16k_wav_base64", JsonPrimitive(neuralWavB64))
            put("voice_profile", JsonPrimitive(spkProfileStr))
            put("glottis_summary", JsonPrimitive(computeGlottisSummary(track)))
            put(
                "alignment",
                buildJsonObject {
                    put("textgrid", JsonPrimitive(textGridStr))
                    put("mode", JsonPrimitive(if (skipAlign) "none" else "blind"))
                    put("model", JsonPrimitive("Vox2Align-Lite v2"))
                    put("model_version", JsonPrimitive("m33"))
                    put("model_step", JsonNull)
                    put("align_score", if (skipAlign) JsonNull else JsonPrimitive(0.85))
                    put("phones", phonesArr)
                    put("syllables", JsonArray(emptyList()))
                },
            )
            put(
                "provenance",
                buildJsonObject {
                    put("inversion_note", JsonPrimitive("反演轨迹为 Vox2Tract-Lite M33 模型候选解释，非实测器官运动"))
                    put("physical_badge", JsonPrimitive("Tract2Vox-Lite 48 kHz 宽带输出"))
                    put("neural_badge", JsonPrimitive("神经声码器渲染 (Tract2Vox-Lite ONNX)"))
                },
            )
            put("wall_seconds", JsonPrimitive(round(wallSec * 1000.0) / 1000.0))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/m27/align") {
        val mirror = services.mirrorPipeline
        if (mirror == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "音素强制对齐模型未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        val wavB64 = obj?.get("wav_base64").stringOrNull() ?: obj?.get("audio_base64").stringOrNull()
        if (wavB64.isNullOrBlank()) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "缺少 wav_base64")
            return@post
        }
        val decodedBytes = decodeBase64Strict(wavB64)
        if (decodedBytes == null || decodedBytes.size < 16) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "wav_base64 解码失败或音频过短")
            return@post
        }
        val decoded = try {
            withContext(heavyDispatcher) {
                AudioFormatDecoder.decodeAudioBytesToMonoFloat(
                    decodedBytes,
                    obj?.get("filename").stringOrNull(),
                    services.compressedAudioDecoder,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "音频解码失败: ${err.message}")
            return@post
        }
        val lang = obj?.get("lang").stringOrNull() ?: "auto"
        val alignModeReq = obj?.get("alignment_mode").stringOrNull()?.trim()?.lowercase() ?: "blind"
        if (alignModeReq == "none") {
            val payload = buildJsonObject {
                put("ok", JsonPrimitive(true))
                put(
                    "alignment",
                    buildJsonObject {
                        put("textgrid", JsonPrimitive(""))
                        put("mode", JsonPrimitive("none"))
                        put("model", JsonPrimitive("Vox2Align-Lite v2"))
                        put("model_version", JsonPrimitive("m33"))
                        put("model_step", JsonNull)
                        put("align_score", JsonNull)
                        put("phones", JsonArray(emptyList()))
                        put("syllables", JsonArray(emptyList()))
                    },
                )
                put("device_effective", JsonPrimitive("cpu"))
            }.toString()
            ServerSecurityGuard.respondJsonString(call, payload)
            return@post
        }
        val aligned = runCatching {
            withContext(heavyDispatcher) { mirror.alignOnly(decoded.samples, decoded.sampleRateHz, lang) }
        }.getOrElse { err ->
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", err.message ?: "对齐失败")
            return@post
        }
        val phonesArr = buildJsonArray {
            for (sp in aligned.spans) {
                val s0 = sp.startFrame50Hz * 0.02
                val s1 = sp.endFrame50Hz * 0.02
                add(
                    buildJsonObject {
                        put("ipa", JsonPrimitive(sp.ipa))
                        put("pid", JsonPrimitive(0))
                        put("start_s", JsonPrimitive(s0))
                        put("end_s", JsonPrimitive(s1))
                        put("dur_ms", JsonPrimitive(round((s1 - s0) * 1000.0).toInt()))
                        put("conf", JsonPrimitive(0.85))
                        put("is_sil", JsonPrimitive(sp.ipa == "sil" || sp.ipa.isBlank()))
                        put("is_vowel", JsonPrimitive(false))
                        put("lang", JsonPrimitive(lang))
                    },
                )
            }
        }
        val alignDurSec = decoded.samples.size.toDouble() / decoded.sampleRateHz.coerceAtLeast(8000).toDouble()
        val alignMarginSec = if (AudioFormatDecoder.isRiffWaveBytes(decodedBytes)) 0.0005 else 0.010
        val alignTgDurSec = max(0.02, floor((alignDurSec - alignMarginSec) * 1_000_000.0) / 1_000_000.0)
        val alignTextGrid = mirror.buildTextGrid(aligned.spans, alignTgDurSec)
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put(
                "alignment",
                buildJsonObject {
                    put("textgrid", JsonPrimitive(alignTextGrid))
                    put("mode", JsonPrimitive("blind"))
                    put("model", JsonPrimitive("Vox2Align-Lite v2"))
                    put("model_version", JsonPrimitive("m33"))
                    put("model_step", JsonNull)
                    put("align_score", JsonPrimitive(aligned.alignScore))
                    put("phones", phonesArr)
                    put("syllables", JsonArray(emptyList()))
                },
            )
            put("device_effective", JsonPrimitive("cpu"))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/m27/resynthesize") {
        val vtl = services.vtlEngine
        val synth = services.synthesisPipeline
        if (vtl == null || synth == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "重合成引擎未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        if (obj["device"].stringOrNull()?.trim()?.lowercase() == "cuda") {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "device_unavailable", "Android 设备仅支持 CPU/XNNPACK 推理")
            return@post
        }
        val (spkRefB64, _, spkSelErr) = resolveSpeakerSelection(obj)
        if (spkSelErr != null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", spkSelErr.second, field = spkSelErr.first)
            return@post
        }
        val m27Arr = obj["m27_50hz_pa"].asJsonArrayOrNull() ?: obj["trajectory_pa"].asJsonArrayOrNull()
        if (m27Arr == null || m27Arr.isEmpty() || m27Arr.size > 3000) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "m27_50hz_pa 帧数必须在 [1, 3000] 范围内")
            return@post
        }
        val synthMode = obj["synth_mode"].stringOrNull()?.trim()?.lowercase() ?: "both"
        val fps = (obj["fps"].intOrNull() ?: 25).coerceIn(5, 50)
        val audioGain = obj["audio_gain"].stringOrNull() ?: "peak"
        val spkStr = obj["speaker_profile"].stringOrNull() ?: "default-male"
        val (track, trackErr) = parseTrackChecked(
            m27Arr,
            obj["m33_50hz_phys"].asJsonArrayOrNull(),
            obj["m33_f0_hz"].asJsonArrayOrNull(),
            obj["m33_voiced"].asJsonArrayOrNull(),
        )
        if (track == null || trackErr != null) {
            val (code, detail) = trackErr ?: ("validation_error" to ("m27_50hz_pa" to "控制轨迹格式错误"))
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, code, detail.second, field = detail.first)
            return@post
        }
        var customEmb: FloatArray? = null
        if (spkRefB64 != null) {
            val (emb, _) = extractSpeakerEmbAndF0(spkRefB64)
            if (emb == null) {
                ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "speaker_ref_wav_base64 解码或声纹提取失败")
                return@post
            }
            customEmb = emb
        }
        val (pcm48, _) = withContext(heavyDispatcher) {
            synth.synthesizeFromControlTrack(track, resolveSpeakerProfile(spkStr), customEmb, VoqsPresetId.MODAL)
        }
        val animFrames = withContext(interactiveDispatcher) { vtl.extractM27AnimV3("JD2", track, fps) }
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("device_effective", JsonPrimitive("cpu"))
            put("tract_glottis_anim", IpaRecordingEditsHelper.buildM27AnimPayload(animFrames, fps))
            if (synthMode == "vtl" || synthMode == "both") {
                val w48 = WavCodec.encodePcm16Wav(WavCodec.applyAudioGain(pcm48, audioGain), 48000)
                put("vtl_48k_wav_base64", JsonPrimitive(Base64.getEncoder().encodeToString(w48)))
            }
            if (synthMode == "neural" || synthMode == "both") {
                val p24 = AudioFrontend16kImpl.resampleMono(pcm48, 48000, 24000)
                val w24 = WavCodec.encodePcm16Wav(WavCodec.applyAudioGain(p24, audioGain), 24000)
                put("neural_16k_wav_base64", JsonPrimitive(Base64.getEncoder().encodeToString(w24)))
            }
            put("voice_profile", JsonPrimitive(spkStr))
            put("source_badge", JsonPrimitive("Tract2Vox-Lite ONNX"))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/m27/extract-anim") {
        val vtl = services.vtlEngine
        if (vtl == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "VTL 几何引擎未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        val m27Arr = obj?.get("m27_50hz_pa").asJsonArrayOrNull() ?: obj?.get("trajectory_pa").asJsonArrayOrNull()
        if (m27Arr == null || m27Arr.isEmpty() || m27Arr.size > 3000) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "out_of_range", "m27_50hz_pa 帧数必须在 [1, 3000] 范围内")
            return@post
        }
        val fps = (obj?.get("fps").intOrNull() ?: 25).coerceIn(5, 50)
        val (track, trackErr) = parseTrackChecked(m27Arr, null, null, null)
        if (track == null || trackErr != null) {
            val (code, detail) = trackErr ?: ("validation_error" to ("m27_50hz_pa" to "控制轨迹格式错误"))
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, code, detail.second, field = detail.first)
            return@post
        }
        val frames = withContext(interactiveDispatcher) { vtl.extractM27AnimV3("JD2", track, fps) }
        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("anim", IpaRecordingEditsHelper.buildM27AnimPayload(frames, fps))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    post("/api/m27/hold-preview") {
        val synth = services.synthesisPipeline
        if (synth == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "神经声码器未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        val (args, parseErr) = M27RequestValidator.parseHoldPreviewArgs(obj, ::resolveSpeakerProfile)
        if (args == null) {
            val (errCode, errMsg) = parseErr ?: ("validation_error" to "hold-preview 参数无效")
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, errCode, errMsg)
            return@post
        }
        val nFrames = args.frames
        val gain = args.audioGain
        val m27 = args.m27
        val rawM27 = FloatArray(nFrames * 27)
        for (t in 0 until nFrames) System.arraycopy(m27, 0, rawM27, t * 27, 27)
        val lifted = M33Contract.m27PaToM33PhysBatch(rawM27, nFrames)
        val track = ArticulatoryTrack50Hz(nFrames, lifted.m33PhysFlat, lifted.f0Hz, lifted.voiced)
        val (customEmb, _) = extractSpeakerEmbAndF0(args.customSpeakerB64)
        val t0 = System.currentTimeMillis()
        val (pcm48, _) = withContext(heavyDispatcher) {
            synth.synthesizeFromControlTrack(track, args.speakerProfile, customEmb, VoqsPresetId.MODAL)
        }
        val pcm24 = AudioFrontend16kImpl.resampleMono(pcm48, 48000, 24000)
        val wavB64 = Base64.getEncoder().encodeToString(WavCodec.encodePcm16Wav(WavCodec.applyAudioGain(pcm24, gain), 24000))
        val elapsed = System.currentTimeMillis() - t0
        ServerSecurityGuard.respondJsonString(
            call,
            buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("wav_base64", JsonPrimitive(wavB64))
                put("model_ms", JsonPrimitive(elapsed))
                put("device", JsonPrimitive("cpu"))
                put("duration_s", JsonPrimitive(nFrames * 0.02))
            }.toString(),
        )
    }

    post("/api/m27/realtime-speaker") {
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        val b64 = (obj?.get("speaker_wav_base64") ?: obj?.get("speaker_ref_wav_base64") ?: obj?.get("speaker_ref_base64")).stringOrNull()
        if (b64.isNullOrBlank()) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "缺少 speaker_wav_base64")
            return@post
        }
        val wavBytes = decodeBase64Strict(b64)
        if (wavBytes == null || wavBytes.size < 16) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "音频无效")
            return@post
        }
        val spkKey = MessageDigest.getInstance("SHA-256").digest(wavBytes).joinToString("") { "%02x".format(it) }.take(24)
        val existing = realtimeSpeakers[spkKey]
        if (existing != null) {
            ServerSecurityGuard.respondJsonString(
                call,
                buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("speaker_key", JsonPrimitive(spkKey))
                    put("cached", JsonPrimitive(true))
                    put("extract_ms", JsonPrimitive(0.2))
                    put("median_f0_hz", JsonPrimitive(existing.medianF0Hz))
                }.toString(),
            )
            return@post
        }
        val t0 = System.currentTimeMillis()
        val (emb, f0Med) = extractSpeakerEmbAndF0(b64)
        if (emb == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "说话人音色模型未就绪或音频过短")
            return@post
        }
        val finalF0 = f0Med ?: 165.0
        realtimeSpeakers[spkKey] = CachedRealtimeSpeaker(emb, finalF0)
        val elapsed = (System.currentTimeMillis() - t0).toDouble()
        ServerSecurityGuard.respondJsonString(
            call,
            buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("speaker_key", JsonPrimitive(spkKey))
                put("cached", JsonPrimitive(false))
                put("extract_ms", JsonPrimitive(elapsed))
                put("median_f0_hz", JsonPrimitive(round(finalF0 * 10.0) / 10.0))
            }.toString(),
        )
    }

    post("/api/m27/realtime-step") {
        val mirror = services.mirrorPipeline
        if (mirror == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", "实时反演引擎未就绪")
            return@post
        }
        val raw = ServerSecurityGuard.readLimitedBodyBytes(call) ?: return@post
        val obj = runCatching { json.parseToJsonElement(raw.toString(Charsets.UTF_8)).asJsonObjectOrNull() }.getOrNull()
        if (obj == null) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "请求体不是有效 JSON")
            return@post
        }
        if (obj["warmup"].booleanOrNull() == true) {
            val t0 = System.nanoTime()
            val mgr = services.sessionManager
            if (mgr != null) {
                withContext(heavyDispatcher) {
                    runCatching { mgr.warmLoadModel("Vox2Tract-Lite.onnx") }
                    runCatching { mgr.warmLoadModel("swift-f0.onnx") }
                    if (obj["synthesize_audio"].booleanOrNull() == true) {
                        runCatching { mgr.warmLoadModel("Tract2Vox-Lite.onnx") }
                    }
                    val useTimbre = obj["use_timbre_model"].booleanOrNull() != false
                    val speakerMode = obj["speaker_mode"].stringOrNull() ?: ""
                    if (useTimbre && speakerMode == "input") {
                        runCatching { mgr.warmLoadModel("Vox2Spk-Lite.onnx") }
                    }
                }
            }
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            ServerSecurityGuard.respondJsonString(call, """{"ok":true,"compute_ms":${round(ms * 10.0) / 10.0}}""")
            return@post
        }
        val b64 = obj["pcm16le_base64"].stringOrNull()
        val pcmBytes = decodeBase64Strict(b64)
        if (pcmBytes == null || pcmBytes.size % 2 != 0 || pcmBytes.isEmpty()) {
            ServerSecurityGuard.respondError(call, HttpStatusCode.BadRequest, "validation_error", "无效的 pcm16le_base64 帧数据")
            return@post
        }
        val nSamples = pcmBytes.size / 2
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val pcm16 = FloatArray(nSamples) { bb.short.toFloat() / 32768f }

        val emitFrames = (obj["emit_frames"].intOrNull() ?: 5).coerceIn(1, 64)
        val includeGeo = obj["include_tract_geometry"].booleanOrNull() ?: true
        val include3d = obj["include_tract_3d"].booleanOrNull() ?: false
        val includeTopo = obj["include_tract_3d_topology"].booleanOrNull() ?: false
        val synthesizeAudio = obj["synthesize_audio"].booleanOrNull() ?: false
        val fps = (obj["fps"].intOrNull() ?: 25).coerceIn(10, 50)
        val sessionId = obj["session_id"].stringOrNull() ?: "default"
        val resetSession = obj["reset_session"].booleanOrNull() ?: false
        if (resetSession) {
            realtimeLeftContexts.remove(sessionId)
        }

        val step = runCatching {
            withContext(interactiveDispatcher) {
                mirror.realtimeStep(
                    sessionId = sessionId,
                    pcm16k = pcm16,
                    emitFrames = emitFrames,
                    includeTractGeometry = includeGeo,
                    includeTract3d = include3d,
                    includeTopology = includeTopo,
                    fps = fps,
                    resetSession = resetSession,
                )
            }
        }.getOrElse { err ->
            ServerSecurityGuard.respondError(call, HttpStatusCode.ServiceUnavailable, "model_unavailable", err.message ?: "实时步进反演失败")
            return@post
        }

        val track = ArticulatoryTrack50Hz(step.emitFrames, step.m33PhysFlat, step.f0Hz, step.voiced)
        val spkKey = obj["speaker_key"].stringOrNull()?.trim().orEmpty()
        val spkMode = obj["speaker_mode"].stringOrNull()?.trim()?.lowercase() ?: "input"
        val cachedSpk = realtimeSpeakers[spkKey]
        val phonationPreset = obj["phonation_preset"].stringOrNull() ?: "none"

        var pcm24OutB64: String? = null
        var overlapLeft = 0
        if (synthesizeAudio) {
            val synthPipe = services.synthesisPipeline
            if (step.silent || synthPipe == null) {
                realtimeLeftContexts.remove(sessionId)
                val silentPcm = FloatArray(step.emitFrames * 480)
                pcm24OutB64 = Base64.getEncoder().encodeToString(WavCodec.encodePcm16LeBytes(silentPcm))
            } else {
                val leftCtx = realtimeLeftContexts[sessionId]
                val leftFrames = leftCtx?.frames ?: 0
                val totalFrames = leftFrames + track.frames
                val combinedPhys = FloatArray(totalFrames * 33)
                val combinedF0 = FloatArray(totalFrames)
                val combinedVoiced = FloatArray(totalFrames)
                if (leftCtx != null && leftFrames > 0) {
                    System.arraycopy(leftCtx.physFlat, 0, combinedPhys, 0, leftFrames * 33)
                    System.arraycopy(leftCtx.f0Hz, 0, combinedF0, 0, leftFrames)
                    System.arraycopy(leftCtx.voiced, 0, combinedVoiced, 0, leftFrames)
                }
                System.arraycopy(track.m33PhysFlat, 0, combinedPhys, leftFrames * 33, track.frames * 33)
                System.arraycopy(track.f0Hz, 0, combinedF0, leftFrames, track.frames)
                System.arraycopy(track.voiced, 0, combinedVoiced, leftFrames, track.frames)

                val combinedTrack = ArticulatoryTrack50Hz(totalFrames, combinedPhys, combinedF0, combinedVoiced)
                val spkProf = SpeakerProfile.MALE_JD2
                val customEmb = if (obj["use_timbre_model"].booleanOrNull() != false) cachedSpk?.embedding512 else null
                val (pcm24, _) = withContext(heavyDispatcher) {
                    synthPipe.synthesizeFromControlTrack24k(
                        track50 = combinedTrack,
                        speakerProfile = spkProf,
                        customSpeakerEmb = customEmb,
                        voqsPreset = resolveVoqsPreset(phonationPreset),
                    )
                }
                overlapLeft = leftFrames * 480
                val keepFrames = min(MAX_LEFT_CONTEXT_FRAMES, totalFrames)
                val startKeep = totalFrames - keepFrames
                realtimeLeftContexts[sessionId] = RealtimeLeftContext(
                    physFlat = combinedPhys.copyOfRange(startKeep * 33, totalFrames * 33),
                    f0Hz = combinedF0.copyOfRange(startKeep, totalFrames),
                    voiced = combinedVoiced.copyOfRange(startKeep, totalFrames),
                    frames = keepFrames,
                )
                pcm24OutB64 = Base64.getEncoder().encodeToString(WavCodec.encodePcm16LeBytes(pcm24))
            }
        }

        val lastIdx = max(0, step.emitFrames - 1)
        val lastF0 = step.f0Hz.getOrElse(lastIdx) { 120f }.toDouble()
        val lastPr = step.m33PhysFlat.getOrElse(lastIdx * 33 + 20) { 0f }.toDouble()
        val lastVoiced = step.voiced.getOrElse(lastIdx) { 0f } > 0.5f

        val payload = buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("silent", JsonPrimitive(step.silent))
            put("engine_mode", JsonPrimitive("m33"))
            put("emit_frames", JsonPrimitive(step.emitFrames))
            put("m33_50hz_phys", m33FlatToM33Json(track))
            put("m33_f0_hz", buildJsonArray { step.f0Hz.forEach { add(JsonPrimitive(it)) } })
            put("m33_voiced", buildJsonArray { step.voiced.forEach { add(JsonPrimitive(it)) } })
            put("m27_50hz_pa", m33FlatToM27Json(track))
            put("f0_hz", JsonPrimitive(lastF0))
            put("pr_pa", JsonPrimitive(lastPr))
            put("voiced", JsonPrimitive(lastVoiced))
            put(
                "timbre_status",
                JsonPrimitive(
                    when {
                        obj["use_timbre_model"].booleanOrNull() == false -> "off"
                        step.silent -> "idle"
                        spkMode == "lecture" -> "lecture-default"
                        cachedSpk != null -> "reference-cached"
                        else -> "builtin-default"
                    },
                ),
            )
            put("phonation_preset", JsonPrimitive(phonationPreset))
            put("speaker_f0_ratio", JsonPrimitive(1.0))
            put("speaker_target_f0_hz", cachedSpk?.medianF0Hz?.let { JsonPrimitive(it) } ?: JsonNull)
            if (includeGeo) {
                put("tract_glottis_anim", IpaRecordingEditsHelper.buildM27AnimPayload(step.animFrames, fps))
            }
            val snap = step.lastSnapshot
            val verts = step.tract3dVerticesF32
            if (include3d && snap != null && verts != null) {
                val partNames = listOf("upper_cover", "lower_cover", "upper_teeth", "lower_teeth", "upper_lip", "lower_lip", "tongue", "uvula", "epiglottis")
                put(
                    "tract_3d",
                    buildJsonObject {
                        put("vertices_f32_b64", JsonPrimitive(Base64.getEncoder().encodeToString(verts)))
                        put("limited", buildJsonArray { snap.limited19.forEach { add(JsonPrimitive(it)) } })
                        put("tongue_floor_rib", JsonPrimitive(snap.tongueFloorRib))
                        put(
                            "contours",
                            buildJsonObject {
                                for (i in partNames.indices) {
                                    val xy = snap.contours.getOrNull(i) ?: FloatArray(0)
                                    put(
                                        partNames[i],
                                        buildJsonArray {
                                            var p = 0
                                            while (p + 1 < xy.size) {
                                                add(buildJsonArray { add(JsonPrimitive(xy[p])); add(JsonPrimitive(xy[p + 1])) })
                                                p += 2
                                            }
                                        },
                                    )
                                }
                            },
                        )
                        put("nasal_port_area", JsonPrimitive(snap.nasalPortAreaCm2))
                        put("ja_deg", JsonPrimitive(snap.limited19.getOrElse(3) { -4.5f }))
                        put("jx_cm", JsonPrimitive(snap.limited19.getOrElse(2) { -0.1f }))
                        put("ld_cm", JsonPrimitive(snap.limited19.getOrElse(5) { 0.8f }))
                        put("lp_cm", JsonPrimitive(snap.limited19.getOrElse(4) { 0.0f }))
                        put("vo", JsonPrimitive(snap.limited19.getOrElse(7) { -0.1f }))
                        put("tcy_cm", JsonPrimitive(snap.limited19.getOrElse(9) { -1.7f }))
                        put("tty_cm", JsonPrimitive(snap.limited19.getOrElse(11) { -0.9f }))
                        step.tract3dTopology?.let { topoList ->
                            put(
                                "topology",
                                buildJsonArray {
                                    for (t in topoList) {
                                        add(
                                            buildJsonObject {
                                                put("name", JsonPrimitive(t.name))
                                                put("nv", JsonPrimitive(t.nv))
                                                put("ribs", JsonPrimitive(t.ribs))
                                                put("points", JsonPrimitive(t.points))
                                                put("triangles_u16_b64", JsonPrimitive(Base64.getEncoder().encodeToString(t.trianglesU16)))
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    },
                )
            }
            if (pcm24OutB64 != null) {
                put("audio_sr", JsonPrimitive(24000))
                put("overlap_left_samples", JsonPrimitive(overlapLeft))
                put("pcm16le_base64", JsonPrimitive(pcm24OutB64))
            }
            put("compute_ms", JsonPrimitive(round(step.computeMs * 10.0) / 10.0))
        }.toString()
        ServerSecurityGuard.respondJsonString(call, payload)
    }

    get("/api/m27/asr-install") {
        ServerSecurityGuard.respondJsonString(
            call,
            """{"model":"sensevoice-small","models":[],"state":"missing","hint":"Android 端暂未内置离线语音识别权重，可直接输入原文；如需 SenseVoice 离线自动转写请前往网页版或桌面 EXE 版"}""",
        )
    }

    post("/api/m27/asr-install") {
        ServerSecurityGuard.respondJsonString(
            call,
            """{"model":"sensevoice-small","models":[],"state":"missing","hint":"Android 端暂未内置离线语音识别权重，可直接输入原文；如需 SenseVoice 离线自动转写请前往网页版或桌面 EXE 版"}""",
        )
    }

    post("/api/m27/transcribe") {
        ServerSecurityGuard.respondError(
            call,
            HttpStatusCode.ServiceUnavailable,
            "model_unavailable",
            "Android 端暂未内置离线语音识别模型，可直接输入原文或前往网页版 / 桌面 EXE 版使用自动转写",
            field = "model",
        )
    }
}

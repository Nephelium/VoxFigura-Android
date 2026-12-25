package com.voxfigura.android.core.engine

import com.voxfigura.android.core.assets.PackManager
import com.voxfigura.android.core.domain.IpaPhonetics32
import com.voxfigura.android.core.domain.M33Contract
import com.voxfigura.android.core.domain.SpeakerProfile
import com.voxfigura.android.core.domain.VOQS_MORPH_PROFILES
import com.voxfigura.android.core.domain.VoqsPresetId
import com.voxfigura.android.core.nativedsp.V5NsfParamsNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class DynamicM33Template(
    val symbol: String,
    val vocabId: Int?,
    val medianFrames50Hz: Int,
    val organMask20: FloatArray,
    val traj16x33Norm: FloatArray,
)

data class ResolvedVoqsPreset(
    val presetId: VoqsPresetId,
    val source14Pa: DoubleArray,
    val f0ShiftSemitones: Double?,
    val f0TargetHz: Double?,
    val f0MinLiftSemitones: Double,
    val enableF0Coupling: Boolean,
    val isVoicelessTarget: Boolean,
    val supportsCreakIrregularity: Boolean,
    val creakIrregularity: Double,
    val f0JitterRatio: Double,
    val prPulseRatio: Double,
    val larynxHyDeltaCm: Double,
    val prModulationRatio: Double,
)

@Serializable
private data class CanonicalPoseBankJson(
    @SerialName("poses_norm") val posesNorm: Map<String, List<Float>> = emptyMap(),
    @SerialName("closure_poses_norm") val closurePosesNorm: Map<String, List<Float>> = emptyMap(),
    @SerialName("aspiration_poses_norm") val aspirationPosesNorm: Map<String, List<Float>> = emptyMap(),
)

@Serializable
private data class DynamicBankJson(
    val templates: Map<String, DynamicTemplateEntryJson> = emptyMap(),
)

@Serializable
private data class DynamicTemplateEntryJson(
    @SerialName("vocab_id") val vocabId: Int? = null,
    @SerialName("median_frames_50hz") val medianFrames50Hz: Int = 8,
    @SerialName("organ_mask_20") val organMask20: List<Float> = emptyList(),
    @SerialName("traj_16x33_norm") val traj16x33Norm: List<List<Float>> = emptyList(),
)

@Serializable
private data class VoqsPresetsFileJson(
    val presets: Map<String, VoqsPresetEntryJson> = emptyMap(),
)

@Serializable
private data class VoqsPresetEntryJson(
    @SerialName("source14_phys_pa") val source14PhysPa: List<Double> = emptyList(),
    @SerialName("larynx_hy_delta_cm") val larynxHyDeltaCm: Double? = null,
)

@Serializable
private data class V5NsfParamsJson(
    val sr: Int = 24_000,
    @SerialName("hop_ctrl") val hopCtrl: Int = 480,
    @SerialName("hop_stft") val hopStft: Int = 240,
    @SerialName("n_fft") val nFft: Int = 1024,
    @SerialName("fir_len") val firLen: Int = 384,
    @SerialName("fir_tail") val firTail: Int = 48,
    @SerialName("n_harmonics") val nHarmonics: Int = 64,
    @SerialName("w_imp_decay") val wImpDecay: Double = 0.085,
    @SerialName("jit_fl") val jitFl: Double = 0.018,
    @SerialName("jit_dp") val jitDp: Double = 0.036,
    @SerialName("jit_rescue") val jitRescue: Double = 0.048,
    @SerialName("jit_cap") val jitCap: Double = 0.09,
    @SerialName("asp_tilt_in_harm") val aspTiltInHarm: Boolean = true,
    @SerialName("valley_guard_scale") val valleyGuardScale: Double = 1.0,
    @SerialName("runtime_lh_vtln_scale") val runtimeLhVtlnScale: Double = 1.0,
)

internal class LoadedPoseBank(
    val posesNorm: Map<String, FloatArray>,
    val closurePosesNorm: Map<String, FloatArray>,
    val aspirationPosesNorm: Map<String, FloatArray>,
    val silPose: FloatArray,
    val nnSymbols: List<String>,
    val nnFeatsUnit: Array<FloatArray>,
)

/**
 * Thread-safe cached loader for canonical M33 pose/dynamic banks, VoQS extracted presets,
 * V5 Glottis-NSF sidecar configuration, and L2-normalized 512-dim speaker embeddings.
 */
class CanonicalM33PoseBank(private val packManager: PackManager) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    @Volatile private var poseBank: LoadedPoseBank? = null
    @Volatile private var dynBank: Map<String, DynamicM33Template>? = null
    @Volatile private var voqsCache: Map<VoqsPresetId, ResolvedVoqsPreset>? = null
    @Volatile private var nsfCache: V5NsfParamsNative? = null
    private val speakerEmbCache = mutableMapOf<SpeakerProfile, FloatArray>()

    private suspend fun ensurePoseBank(): LoadedPoseBank {
        poseBank?.let { return it }
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                poseBank?.let { return@withLock it }
                val raw = packManager.readBundledAssetText("acoustic/canonical-m33-poses-narrow.json")
                loadPoseBankFromJson(raw).also { poseBank = it }
            }
        }
    }

    private suspend fun ensureDynBank(): Map<String, DynamicM33Template> {
        dynBank?.let { return it }
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                dynBank?.let { return@withLock it }
                val raw = packManager.readBundledAssetText("acoustic/ref-dynamic-m33-bank.json.vfgz")
                val parsed = json.decodeFromString<DynamicBankJson>(raw)
                val out = LinkedHashMap<String, DynamicM33Template>(parsed.templates.size * 2)
                for ((sym, entry) in parsed.templates) {
                    val org20 = FloatArray(20) { j ->
                        entry.organMask20.getOrElse(j) { 1f }.coerceIn(0f, 1f)
                    }
                    val rows = entry.traj16x33Norm.size
                    val traj = FloatArray(rows * 33)
                    for (r in 0 until rows) {
                        val row = entry.traj16x33Norm[r]
                        for (c in 0 until 33) {
                            traj[r * 33 + c] = row.getOrElse(c) { 0f }.coerceIn(-1f, 1f)
                        }
                    }
                    val item = DynamicM33Template(sym, entry.vocabId, entry.medianFrames50Hz, org20, traj)
                    out[sym] = item
                    val nfcSym = IpaPhonetics32.nfc(sym)
                    out.putIfAbsent(nfcSym, item)
                }
                dynBank = out
                out
            }
        }
    }

    suspend fun getNsfParams(): V5NsfParamsNative {
        nsfCache?.let { return it }
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                nsfCache?.let { return@withLock it }
                val raw = packManager.readBundledAssetText("acoustic/tract2vox-m33-nsf-params.json")
                val p = json.decodeFromString<V5NsfParamsJson>(raw)
                V5NsfParamsNative(
                    sr = p.sr,
                    hopCtrl = p.hopCtrl,
                    hopStft = p.hopStft,
                    nFft = p.nFft,
                    firLen = p.firLen,
                    firTail = p.firTail,
                    nHarmonics = p.nHarmonics,
                    wImpDecay = p.wImpDecay,
                    jitFl = p.jitFl,
                    jitDp = p.jitDp,
                    jitRescue = p.jitRescue,
                    jitCap = p.jitCap,
                    aspTiltInHarm = p.aspTiltInHarm,
                    valleyGuardScale = p.valleyGuardScale,
                    runtimeLhVtlnScale = p.runtimeLhVtlnScale,
                ).also { nsfCache = it }
            }
        }
    }

    suspend fun getSpeakerEmbedding(profile: SpeakerProfile): FloatArray {
        speakerEmbCache[profile]?.let { return it.copyOf() }
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                speakerEmbCache[profile]?.let { return@withLock it.copyOf() }
                val bytes = packManager.readBundledAssetBytes(profile.assetRel)
                require(bytes.size == 512 * 4) {
                    "Expected 2048-byte f32 embedding for ${profile.id}, got ${bytes.size}"
                }
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val raw = FloatArray(512)
                buf.get(raw)
                var sq = 0.0
                for (v in raw) sq += v.toDouble() * v.toDouble()
                val inv = (1.0 / max(sqrt(sq), 1e-6)).toFloat()
                val normalized = FloatArray(512) { raw[it] * inv }
                speakerEmbCache[profile] = normalized
                normalized.copyOf()
            }
        }
    }

    suspend fun resolveVoqsPreset(presetId: VoqsPresetId): ResolvedVoqsPreset {
        val map = voqsCache ?: withContext(Dispatchers.IO) {
            mutex.withLock {
                voqsCache ?: run {
                    val extracted = runCatching {
                        val raw = packManager.readBundledAssetText("acoustic/m33_voqs_presets.json")
                        json.decodeFromString<VoqsPresetsFileJson>(raw).presets
                    }.getOrDefault(emptyMap())

                    VoqsPresetId.entries.associateWith { id ->
                        val tpl = requireNotNull(VOQS_MORPH_PROFILES[id])
                        val rec = extracted[tpl.jsonKey]
                        val s14 = if (rec != null && rec.source14PhysPa.size == 14) {
                            rec.source14PhysPa.toDoubleArray().also { arr ->
                                tpl.lhOverrideCm?.let { arr[13] = it }
                            }
                        } else {
                            tpl.fallbackSource14Pa.copyOf()
                        }
                        ResolvedVoqsPreset(
                            presetId = id,
                            source14Pa = s14,
                            f0ShiftSemitones = tpl.f0ShiftSemitones,
                            f0TargetHz = tpl.f0TargetHz,
                            f0MinLiftSemitones = tpl.f0MinLiftSemitones,
                            enableF0Coupling = tpl.defaultF0Coupling,
                            isVoicelessTarget = tpl.isVoicelessTarget,
                            supportsCreakIrregularity = tpl.supportsCreakIrregularity,
                            creakIrregularity = tpl.defaultCreakIrregularity,
                            f0JitterRatio = tpl.f0JitterRatio,
                            prPulseRatio = tpl.prPulseRatio,
                            larynxHyDeltaCm = rec?.larynxHyDeltaCm ?: tpl.larynxHyDeltaCm,
                            prModulationRatio = tpl.prModulationRatio,
                        )
                    }.also { voqsCache = it }
                }
            }
        }
        return requireNotNull(map[presetId])
    }

    suspend fun silPoseNorm(): FloatArray = ensurePoseBank().silPose.copyOf()

    private val M33_DYN_BANK_ALIASES: Map<String, String> = mapOf(
        "pfʰ" to "p̪fʰ",
    )

    suspend fun isExactCanonicalSymbol(symbol: String): Boolean {
        val bank = ensurePoseBank()
        return isExactCanonicalSymbolSync(bank, symbol)
    }

    suspend fun canonicalChecker(): (String) -> Boolean {
        val bank = ensurePoseBank()
        return { sym -> isExactCanonicalSymbolSync(bank, sym) }
    }

    suspend fun lookupDynamicTemplate(symbol: String): DynamicM33Template? {
        val sRaw = IpaPhonetics32.canonicalizeIpaLookup(symbol.trim())
        if (sRaw.isEmpty() || sRaw.lowercase() in setOf("sil", "sp", "pau", "<blank>")) return null
        val bank = ensureDynBank()
        bank[sRaw]?.let { return it }
        val sNfc = IpaPhonetics32.nfc(sRaw)
        bank[sNfc]?.let { return it }
        val sClean = IpaPhonetics32.cleanM33LookupKey(sRaw)
        bank[sClean]?.let { return it }
        return M33_DYN_BANK_ALIASES[sClean]?.let { bank[it] }
    }

    suspend fun lookupPoseNorm(
        symbol: String,
        isClosure: Boolean = false,
        isAspiration: Boolean = false,
    ): FloatArray {
        val bank = ensurePoseBank()
        return lookupPoseNormSync(bank, symbol, isClosure, isAspiration)
    }

    suspend fun lookupRawPoseNorm(symbol: String): FloatArray? =
        ensurePoseBank().posesNorm[symbol]?.copyOf()

    companion object {
        private val bankJson = Json { ignoreUnknownKeys = true }

        internal fun isExactCanonicalSymbolSync(bank: LoadedPoseBank, symbol: String): Boolean {
            val sRaw = IpaPhonetics32.canonicalizeIpaLookup(symbol.trim())
            if (sRaw.isEmpty() || sRaw.lowercase() in setOf("sil", "sp", "pau", "<blank>")) return true
            val poses = bank.posesNorm
            if (sRaw in poses) return true
            val sNfc = IpaPhonetics32.nfc(sRaw)
            if (sNfc in poses) return true
            val sClean = IpaPhonetics32.cleanM33LookupKey(sRaw)
            if (sClean in poses) return true
            val aliased = IpaPhonetics32.M33_LOOKUP_ALIASES[sClean]
            if (aliased != null && aliased in poses) return true
            val ignored = IpaPhonetics32.computeIgnoredDiacritics(sClean)
            if (ignored.isNotEmpty()) {
                val sValid = IpaPhonetics32.stripIgnoredDiacriticsNfc(sClean, ignored)
                if (sValid in poses) return true
                val aliasedV = IpaPhonetics32.M33_LOOKUP_ALIASES[sValid]
                if (aliasedV != null && aliasedV in poses) return true
            }
            return false
        }

        internal fun loadPoseBankFromJson(rawJson: String): LoadedPoseBank {
            val parsed = bankJson.decodeFromString<CanonicalPoseBankJson>(rawJson)
            val poses = buildPoseMap(parsed.posesNorm)
            val closures = buildPoseMap(parsed.closurePosesNorm)
            val aspirations = buildPoseMap(parsed.aspirationPosesNorm)
            val sil = poses["sil"]?.copyOf() ?: M33Contract.normalizeM33(M33Contract.REST_M33_PHYS)

            val syms = poses.keys.filter { it != "<blank>" && it != "sil" }
            val feats = Array(syms.size) { idx ->
                val f = IpaPhonetics32.ipaToPhonFeatures32(syms[idx])
                var n2 = 0f
                for (v in f) n2 += v * v
                val norm = max(sqrt(n2), 1e-6f)
                FloatArray(f.size) { j -> f[j] / norm }
            }
            return LoadedPoseBank(poses, closures, aspirations, sil, syms, feats)
        }

        internal fun lookupPoseNormSync(
            bank: LoadedPoseBank,
            symbol: String,
            isClosure: Boolean = false,
            isAspiration: Boolean = false,
        ): FloatArray {
        val sRaw = IpaPhonetics32.canonicalizeIpaLookup(symbol.trim())
        if (sRaw.isEmpty() || sRaw.lowercase() in setOf("sil", "sp", "pau", "<blank>")) {
            return bank.silPose.copyOf()
        }
        val sNfc = IpaPhonetics32.nfc(sRaw)
        val sClean = IpaPhonetics32.cleanM33LookupKey(sRaw)
        val vaInfo = IpaPhonetics32.classifyVoicedAspiration(sClean)

        if (isClosure) {
            if (vaInfo != null) {
                val vaBase = vaInfo.base
                var baseClHit = bank.closurePosesNorm[vaBase]
                    ?: IpaPhonetics32.M33_LOOKUP_ALIASES[vaBase]?.let { bank.closurePosesNorm[it] }
                if (baseClHit == null) {
                    for (cand in listOf(sRaw, sNfc, sClean, IpaPhonetics32.M33_LOOKUP_ALIASES[sClean].orEmpty())) {
                        if (cand.isNotEmpty()) {
                            bank.closurePosesNorm[cand]?.let { baseClHit = it; break }
                        }
                    }
                }
                if (baseClHit == null) {
                    baseClHit = bank.posesNorm[vaBase]
                }
                if (baseClHit != null) {
                    var clPhys = M33Contract.denormalizeM33(baseClHit!!)
                    val nonAspSym = IpaPhonetics32.nfc(
                        buildString(vaInfo.sNfd.length) {
                            for (ch in vaInfo.sNfd) {
                                if (ch != 'ʱ' && ch != 'ʰ' && ch != '\u0324') append(ch)
                            }
                        },
                    )
                    if (nonAspSym.isNotEmpty() && nonAspSym != vaBase) {
                        clPhys = IpaPhonetics32.applyDiacriticsToPhys33(clPhys, nonAspSym)
                    }
                    if (vaInfo.isTrueVoiced) {
                        clPhys[20] = clPhys[20].coerceIn(700.0f, 860.0f)
                        clPhys[21] = min(clPhys[21], 0.048f)
                        clPhys[22] = min(clPhys[22], 0.048f)
                        clPhys[23] = min(clPhys[23], 0.022f)
                        clPhys[25] = clPhys[25].coerceIn(0.58f, 0.78f)
                        clPhys[26] = min(clPhys[26], 3.0f)
                        clPhys[30] = min(clPhys[30], 0.04f)
                        clPhys[32] = min(clPhys[32], 1.0f)
                        clPhys[19] -= 0.10f
                    } else {
                        clPhys[25] = min(clPhys[25], -0.10f)
                        clPhys[26] = min(clPhys[26], 2.0f)
                        clPhys[30] = min(clPhys[30], 0.03f)
                        clPhys[32] = min(clPhys[32], 0.5f)
                    }
                    for (j in 0 until 33) clPhys[j] = clPhys[j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
                    return M33Contract.normalizeM33(clPhys)
                }
            }
            val canonicalClKey = IpaPhonetics32.M33_LOOKUP_ALIASES[sClean] ?: sClean
            val recomposeClSym = when {
                canonicalClKey in IpaPhonetics32.M33_RECOMPOSE_CLOSURE_FROM_BASE -> canonicalClKey
                sClean in IpaPhonetics32.M33_RECOMPOSE_CLOSURE_FROM_BASE -> sClean
                else -> ""
            }
            if (recomposeClSym.isNotEmpty()) {
                val clBase = IpaPhonetics32.stripIpaDiacritics(recomposeClSym)
                val baseClHit = bank.closurePosesNorm[clBase]
                    ?: IpaPhonetics32.M33_LOOKUP_ALIASES[clBase]?.let { bank.closurePosesNorm[it] }
                if (baseClHit != null) {
                    val basePhys = M33Contract.denormalizeM33(baseClHit)
                    val modPhys = IpaPhonetics32.applyDiacriticsToPhys33(basePhys, recomposeClSym)
                    System.arraycopy(basePhys, 20, modPhys, 20, 13)
                    modPhys[25] = min(modPhys[25], -0.15f)
                    return M33Contract.normalizeM33(modPhys)
                }
            }
            for (cand in listOf(sRaw, sNfc, sClean, IpaPhonetics32.M33_LOOKUP_ALIASES[sClean].orEmpty())) {
                if (cand.isNotEmpty()) bank.closurePosesNorm[cand]?.let { return it.copyOf() }
            }
        } else if (isAspiration) {
            for (cand in listOf(sRaw, sNfc, sClean, IpaPhonetics32.M33_LOOKUP_ALIASES[sClean].orEmpty())) {
                if (cand.isNotEmpty()) {
                    bank.aspirationPosesNorm[cand]?.let { aspHit ->
                        if (vaInfo != null) {
                            val aspPhys = M33Contract.denormalizeM33(aspHit)
                            for (k in 0 until 13) aspPhys[20 + k] = IpaPhonetics32.CALIBRATED_VOICED_ASP_SOURCE13[k]
                            aspPhys[19] -= 0.12f
                            for (j in 0 until 33) aspPhys[j] = aspPhys[j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
                            return M33Contract.normalizeM33(aspPhys)
                        }
                        return aspHit.copyOf()
                    }
                }
            }
        }

        if (isClosure || isAspiration) {
            val baseEarly = IpaPhonetics32.stripIpaDiacritics(sClean)
            if (baseEarly.isNotEmpty() && baseEarly != sClean) {
                val sNfdEarly = IpaPhonetics32.nfd(IpaPhonetics32.canonicalizeAffricateIpa(sClean))
                val ignoredEarly = IpaPhonetics32.computeIgnoredDiacritics(sNfdEarly)
                val baseFeatEarly = IpaPhonetics32.ipaToPhonFeatures32(baseEarly)
                val hasVoicelessAspEarly = sNfdEarly.contains('ʰ') && 'ʰ' !in ignoredEarly && baseFeatEarly[17] < 0.5f
                val aspCandEarly = if (hasVoicelessAspEarly) "${baseEarly}ʰ" else ""
                val aspAliasEarly = if (aspCandEarly.isNotEmpty()) IpaPhonetics32.M33_LOOKUP_ALIASES[aspCandEarly].orEmpty() else ""
                val baseAliasEarly = IpaPhonetics32.M33_LOOKUP_ALIASES[baseEarly].orEmpty()

                var phaseHit: FloatArray? = null
                if (isClosure) {
                    if (aspCandEarly.isNotEmpty()) {
                        phaseHit = bank.closurePosesNorm[aspCandEarly]
                            ?: aspAliasEarly.takeIf { it.isNotEmpty() }?.let { bank.closurePosesNorm[it] }
                    }
                    if (phaseHit == null) {
                        phaseHit = bank.closurePosesNorm[baseEarly]
                            ?: baseAliasEarly.takeIf { it.isNotEmpty() }?.let { bank.closurePosesNorm[it] }
                    }
                } else if (aspCandEarly.isNotEmpty()) {
                    phaseHit = bank.aspirationPosesNorm[aspCandEarly]
                        ?: aspAliasEarly.takeIf { it.isNotEmpty() }?.let { bank.aspirationPosesNorm[it] }
                }
                if (phaseHit != null) {
                    val phys = M33Contract.denormalizeM33(phaseHit)
                    val modded = IpaPhonetics32.applyDiacriticsToPhys33(phys, sClean)
                    return M33Contract.normalizeM33(modded)
                }
            }
        }

        val poses = bank.posesNorm
        val canonicalKey = IpaPhonetics32.M33_LOOKUP_ALIASES[sClean] ?: sClean
        val recomposeSym = when {
            canonicalKey in IpaPhonetics32.M33_RECOMPOSE_FROM_BASE -> canonicalKey
            sClean in IpaPhonetics32.M33_RECOMPOSE_FROM_BASE -> sClean
            else -> ""
        }
        if (recomposeSym.isNotEmpty() && !isClosure && !isAspiration) {
            var seedHit: FloatArray? = null
            if (recomposeSym in IpaPhonetics32.M33_RECOMPOSE_FROM_VOICED) {
                val nfdRec = Normalizer.normalize(recomposeSym, Normalizer.Form.NFD)
                val voicedSrc = IpaPhonetics32.nfc(
                    buildString(nfdRec.length) {
                        for (ch in nfdRec) {
                            if (ch != '\u0325' && ch != '\u030a') append(ch)
                        }
                    },
                )
                seedHit = poses[voicedSrc] ?: IpaPhonetics32.M33_LOOKUP_ALIASES[voicedSrc]?.let { poses[it] }
            }
            val fromVoiced = seedHit != null
            val rBase = IpaPhonetics32.stripIpaDiacritics(recomposeSym)
            if (seedHit == null) {
                seedHit = poses[rBase] ?: IpaPhonetics32.M33_LOOKUP_ALIASES[rBase]?.let { poses[it] }
            }
            if (seedHit != null) {
                val recomposeInput = if (fromVoiced) "${rBase}\u0325" else recomposeSym
                val phys = IpaPhonetics32.applyDiacriticsToPhys33(M33Contract.denormalizeM33(seedHit), recomposeInput)
                val rFeat = IpaPhonetics32.ipaToPhonFeatures32(rBase)
                val rNfd = Normalizer.normalize(recomposeSym, Normalizer.Form.NFD)
                if (rFeat[13] >= 0.5f && (rNfd.contains('\u0325') || rNfd.contains('\u030a'))) {
                    phys[6] = max(phys[6], 0.82f)
                    phys[7] = max(phys[7], 0.85f)
                    phys[20] = max(phys[20], 1060f)
                    phys[21] = 0.130f
                    phys[22] = 0.135f
                    phys[23] = 0.072f
                    phys[25] = -0.06f
                    phys[30] = max(phys[30], 0.72f)
                    phys[31] = -0.18f
                } else if (recomposeSym == "tʃ̺" || recomposeSym == "ʃ̺") {
                    phys[25] = min(phys[25], -0.04f)
                }
                return M33Contract.normalizeM33(phys)
            }
        }

        val directHit = poses[sRaw]
            ?: poses[sNfc]
            ?: poses[sClean]
            ?: IpaPhonetics32.M33_LOOKUP_ALIASES[sClean]?.let { poses[it] }
        if (directHit != null) {
            if (!isClosure && !isAspiration) {
                val sNfd = Normalizer.normalize(IpaPhonetics32.canonicalizeAffricateIpa(sClean), Normalizer.Form.NFD)
                if (!sNfd.any { it in IpaPhonetics32.DIRECT_CAL_CHARS_NFD }) {
                    return directHit.copyOf()
                }
                val ignored = IpaPhonetics32.computeIgnoredDiacritics(sNfd)
                val baseFeat = IpaPhonetics32.ipaToPhonFeatures32(IpaPhonetics32.stripIpaDiacritics(sClean))
                fun actD(ch: Char): Boolean = sNfd.contains(ch) && ch !in ignored
                val phys = M33Contract.denormalizeM33(directHit)
                var calibrated = false
                val needsFullCal = actD('\u0348') ||
                    (actD('ⁿ') && !actD('\u031a') && !actD('ˡ')) ||
                    (actD('ˡ') && !actD('\u031a') && !actD('ⁿ'))
                if (needsFullCal) {
                    val cal = IpaPhonetics32.applyDiacriticsToPhys33(phys, sNfd)
                    System.arraycopy(cal, 0, phys, 0, 33)
                    calibrated = true
                }
                if (actD('\u0303') && baseFeat[1] >= 0.5f && baseFeat[2] < 0.5f) {
                    phys[6] = max(phys[6], 0.90f)
                    phys[7] = max(phys[7], 0.50f)
                    calibrated = true
                }
                val isVoicedAsp = actD('ʰ') && baseFeat[17] >= 0.5f && (baseFeat[10] >= 0.5f || baseFeat[12] >= 0.5f)
                if (!needsFullCal && (actD('\u0324') || actD('ʱ') || isVoicedAsp)) {
                    val srcCal = IpaPhonetics32.applyDiacriticsToPhys33(phys, sNfd)
                    System.arraycopy(srcCal, 20, phys, 20, 13)
                    calibrated = true
                }
                if (actD('\u0330') && !actD('\u0324')) {
                    for (k in 0 until 13) phys[20 + k] = IpaPhonetics32.CALIBRATED_CREAKY_SOURCE13[k]
                    calibrated = true
                }
                if (calibrated) {
                    return M33Contract.normalizeM33(phys)
                }
            } else if (!isClosure && vaInfo != null) {
                val phys = M33Contract.denormalizeM33(directHit)
                for (k in 0 until 13) phys[20 + k] = IpaPhonetics32.CALIBRATED_VOICED_ASP_SOURCE13[k]
                phys[19] -= 0.12f
                for (j in 0 until 33) phys[j] = phys[j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
                return M33Contract.normalizeM33(phys)
            }
            return directHit.copyOf()
        }

        // Fricativized vowels (tie-bar `i͡ʝ`/`i͡ʑ` or superscript `iᶨ`/`iᶽ`/`yᶽ`/`uᵛ`/`iᶻ`)
        val fvHit = IpaPhonetics32.parseFricativizedVowel(sRaw)
        if (fvHit != null) {
            val vPart = fvHit.vowelPart
            val fPart = fvHit.fricativePart
            val alpha = fvHit.fricWeight
            val cogMap = mapOf("ʝ" to "ç", "v" to "f", "ð" to "θ", "ɣ" to "x", "β" to "ɸ")
            val fTractSym = cogMap[fPart] ?: fPart
            val usedCog = fTractSym != fPart
            val pV = lookupPoseNormSync(bank, vPart, isClosure = false, isAspiration = false)
            val pF = lookupPoseNormSync(bank, fPart, isClosure = false, isAspiration = false)
            val pFt = if (usedCog) lookupPoseNormSync(bank, fTractSym, isClosure = false, isAspiration = false) else pF
            val physV = M33Contract.denormalizeM33(pV)
            val physF = M33Contract.denormalizeM33(pF)
            val physFt = M33Contract.denormalizeM33(pFt)
            val wF20 = IpaPhonetics32.computeM33OrganMask20(fPart)
            val tractAlpha = if (usedCog) {
                if (alpha < 0.45f) 0.34f else 0.44f
            } else {
                alpha
            }
            val outPhys = physV.copyOf()
            for (d in 0 until 20) {
                val aD = if (wF20[d] >= 0.70f) min(0.62f, tractAlpha + 0.14f) else tractAlpha
                outPhys[d] = (1f - aD) * physV[d] + aD * physFt[d]
            }
            if (fPart == "v" || fPart == "f") {
                outPhys[4] = min(outPhys[4], -0.12f)
                outPhys[5] = max(outPhys[5], if (alpha >= 0.45f) 0.40f else 0.36f).coerceIn(0.34f, 0.50f)
            }
            val vNfd = Normalizer.normalize(vPart, Normalizer.Form.NFD)
            if (!vNfd.contains('\u0303')) {
                outPhys[7] = min(physV[7], physF[7])
            }
            val vDevoiced = vNfd.contains('\u0325') || vNfd.contains('\u030a')
            outPhys[20] = max(physV[20], 940f + 100f * alpha).coerceIn(700f, 1020f)
            if (vDevoiced) {
                outPhys[25] = min(physV[25], -0.08f)
                outPhys[21] = max(physV[21], 0.115f)
                outPhys[22] = max(physV[22], 0.120f)
                outPhys[23] = max(physV[23], 0.045f)
                outPhys[30] = max(max(physV[30], physF[30]), 0.24f)
            } else {
                outPhys[25] = max(0.70f, (1f - 0.25f * alpha) * physV[25] + 0.25f * alpha * max(physF[25], 0.60f))
                outPhys[23] = max(
                    physV[23],
                    when {
                        fPart == "v" || fPart == "f" -> 0.062f
                        usedCog -> 0.036f
                        else -> 0.028f
                    },
                )
                val baseAspG = when {
                    fPart == "v" || fPart == "f" -> if (alpha >= 0.45f) 0.58f else 0.52f
                    usedCog -> if (alpha >= 0.45f) 0.24f else 0.18f
                    else -> if (alpha >= 0.45f) 0.14f else 0.10f
                }
                outPhys[30] = max(max(physV[30], baseAspG), 0.65f * physF[30])
                outPhys[31] = when {
                    fPart == "v" || fPart == "f" -> 0.08f
                    usedCog -> 0.05f
                    else -> 0.5f * (physV[31] + physF[31])
                }
            }
            for (j in 0 until 33) {
                outPhys[j] = outPhys[j].coerceIn(M33Contract.M33_MIN[j], M33Contract.M33_MAX[j])
            }
            return M33Contract.normalizeM33(outPhys)
        }

        val base = IpaPhonetics32.stripIpaDiacritics(sClean)
        var baseHit: FloatArray? = null
        if (base.isNotEmpty()) {
            val sNfdFb = IpaPhonetics32.nfd(IpaPhonetics32.canonicalizeAffricateIpa(sClean))
            val ignoredFb = IpaPhonetics32.computeIgnoredDiacritics(sNfdFb)
            val baseFeatFb = IpaPhonetics32.ipaToPhonFeatures32(base)
            val hasVoicelessAsp = sNfdFb.contains('ʰ') && 'ʰ' !in ignoredFb && baseFeatFb[17] < 0.5f
            val aspCand = if (hasVoicelessAsp) "${base}ʰ" else ""
            val aspAlias = if (aspCand.isNotEmpty()) IpaPhonetics32.M33_LOOKUP_ALIASES[aspCand].orEmpty() else ""
            val baseAlias = IpaPhonetics32.M33_LOOKUP_ALIASES[base].orEmpty()

            if (isClosure) {
                if (aspCand.isNotEmpty()) {
                    baseHit = bank.closurePosesNorm[aspCand]
                        ?: aspAlias.takeIf { it.isNotEmpty() }?.let { bank.closurePosesNorm[it] }
                }
                if (baseHit == null) {
                    baseHit = bank.closurePosesNorm[base]
                        ?: baseAlias.takeIf { it.isNotEmpty() }?.let { bank.closurePosesNorm[it] }
                }
            } else if (isAspiration && aspCand.isNotEmpty()) {
                baseHit = bank.aspirationPosesNorm[aspCand]
                    ?: aspAlias.takeIf { it.isNotEmpty() }?.let { bank.aspirationPosesNorm[it] }
            }
            if (baseHit == null && aspCand.isNotEmpty()) {
                baseHit = poses[aspCand]
                    ?: aspAlias.takeIf { it.isNotEmpty() }?.let { poses[it] }
            }
            if (baseHit == null) {
                baseHit = poses[base]
                    ?: baseAlias.takeIf { it.isNotEmpty() }?.let { poses[it] }
            }
        }
        if (baseHit != null) {
            if (base != sClean) {
                val basePhys = M33Contract.denormalizeM33(baseHit)
                val modded = IpaPhonetics32.applyDiacriticsToPhys33(basePhys, sClean)
                if (vaInfo != null) {
                    val vaSrc = when {
                        isAspiration -> IpaPhonetics32.CALIBRATED_VOICED_ASP_SOURCE13
                        vaInfo.isAffricate -> IpaPhonetics32.CALIBRATED_VOICED_ASP_AFFRIC_REL_SOURCE13
                        else -> IpaPhonetics32.CALIBRATED_VOICED_ASP_SOURCE13
                    }
                    for (k in 0 until 13) modded[20 + k] = vaSrc[k]
                    modded[19] = (basePhys[19] - 0.12f).coerceIn(M33Contract.M33_MIN[19], M33Contract.M33_MAX[19])
                }
                return M33Contract.normalizeM33(modded)
            }
            return baseHit.copyOf()
        }

        if (sNfc.contains('͡') || sNfc.contains('͜')) {
            val limbs = sNfc.split('͡', '͜').map { it.trim() }.filter { it.isNotEmpty() }
            if (limbs.size == 2) {
                val p1 = lookupPoseNormSync(bank, limbs[0], isClosure = isClosure, isAspiration = isAspiration)
                val p2 = lookupPoseNormSync(bank, limbs[1], isClosure = isClosure, isAspiration = isAspiration)
                val w1 = IpaPhonetics32.computeM33OrganMask20(limbs[0])
                val w2 = IpaPhonetics32.computeM33OrganMask20(limbs[1])
                val outN = FloatArray(33)
                for (j in 0 until 20) {
                    val w1Sq = w1[j] * w1[j]
                    val w2Sq = w2[j] * w2[j]
                    val a1 = if (max(w1[j], w2[j]) >= 0.40f) {
                        w1Sq / (w1Sq + w2Sq + 1e-6f)
                    } else {
                        0.5f
                    }
                    outN[j] = (a1 * p1[j] + (1f - a1) * p2[j]).coerceIn(-1f, 1f)
                }
                for (j in 20 until 33) {
                    outN[j] = when {
                        p1[25] < 0f && p2[25] >= 0f -> p1[j]
                        p2[25] < 0f && p1[25] >= 0f -> p2[j]
                        else -> 0.5f * (p1[j] + p2[j])
                    }.coerceIn(-1f, 1f)
                }
                return outN
            }
        }

        if (bank.nnSymbols.isNotEmpty()) {
            val q = IpaPhonetics32.ipaToPhonFeatures32(sNfc)
            var qNorm2 = 0f
            for (v in q) qNorm2 += v * v
            val qNorm = sqrt(qNorm2)
            if (qNorm > 1e-5f) {
                var bestIdx = 0
                var bestSim = -2f
                for (idx in bank.nnSymbols.indices) {
                    val u = bank.nnFeatsUnit[idx]
                    var dot = 0f
                    for (j in q.indices) dot += u[j] * q[j]
                    val sim = dot / qNorm
                    if (sim > bestSim) {
                        bestSim = sim
                        bestIdx = idx
                    }
                }
                val bestSym = bank.nnSymbols[bestIdx]
                val bestPose = poses[bestSym] ?: return bank.silPose.copyOf()
                if (bestSym != sClean && IpaPhonetics32.stripIpaDiacritics(sClean) != sClean) {
                    val bestDiacs = IpaPhonetics32.extractDiacriticList(bestSym).toSet()
                    val missingDiacs = IpaPhonetics32.extractDiacriticList(sClean).filter { it !in bestDiacs }
                    if (missingDiacs.isNotEmpty()) {
                        val phys = M33Contract.denormalizeM33(bestPose)
                        val baseClean = IpaPhonetics32.stripIpaDiacritics(sClean)
                        val modded = IpaPhonetics32.applyDiacriticsToPhys33(phys, baseClean + missingDiacs.joinToString(""))
                        return M33Contract.normalizeM33(modded)
                    }
                }
                return bestPose.copyOf()
            }
        }
        return bank.silPose.copyOf()
    }

        private fun buildPoseMap(raw: Map<String, List<Float>>): Map<String, FloatArray> {
            val out = LinkedHashMap<String, FloatArray>(raw.size * 2)
            for ((k, list) in raw) {
                val arr = FloatArray(33) { j -> list.getOrElse(j) { 0f }.coerceIn(-1f, 1f) }
                out[k] = arr
                val nfcK = IpaPhonetics32.nfc(k)
                out.putIfAbsent(nfcK, arr)
            }
            return out
        }
    }
}

package com.voxfigura.android.core.nativedsp

import kotlin.math.roundToInt

data class V5NsfParamsNative(
    val sr: Int = 24_000,
    val hopCtrl: Int = 480,
    val hopStft: Int = 240,
    val nFft: Int = 1024,
    val firLen: Int = 384,
    val firTail: Int = 48,
    val nHarmonics: Int = 64,
    val wImpDecay: Double = 0.085,
    val jitFl: Double = 0.018,
    val jitDp: Double = 0.036,
    val jitRescue: Double = 0.048,
    val jitCap: Double = 0.09,
    val aspTiltInHarm: Boolean = true,
    val valleyGuardScale: Double = 1.0,
    val runtimeLhVtlnScale: Double = 1.0,
) {
    fun toDoubleArray(): DoubleArray = doubleArrayOf(
        sr.toDouble(),
        hopCtrl.toDouble(),
        hopStft.toDouble(),
        nFft.toDouble(),
        firLen.toDouble(),
        firTail.toDouble(),
        nHarmonics.toDouble(),
        wImpDecay,
        jitFl,
        jitDp,
        jitRescue,
        jitCap,
        if (aspTiltInHarm) 1.0 else 0.0,
        valleyGuardScale,
        runtimeLhVtlnScale,
    )
}

class V5PreResult(
    val frames: Int,
    val excLogMag: FloatArray,
    val excUCos: FloatArray,
    val excUSin: FloatArray,
    val nWb: FloatArray,
    val excHi: FloatArray? = null,
)

class LowCreakProbeInputs(
    val probeM33Norm: FloatArray,
    val probeF0: FloatArray,
)

class PhonationMorphOutput(
    val m33Phys: FloatArray,
    val f0Hz: FloatArray,
    val voiced: FloatArray,
    val wEff: FloatArray = FloatArray(0),
)

/**
 * Real VTL 2.4 mid-sagittal 9-contour geometry (in cm, matching `registered-head.json` coordinates).
 * Contours order: 0=UPPER_COVER, 1=LOWER_COVER, 2=UPPER_TEETH, 3=LOWER_TEETH,
 * 4=UPPER_LIP, 5=LOWER_LIP, 6=TONGUE, 7=UVULA, 8=EPIGLOTTIS.
 */
class VtlNativeFrame(
    val f1Hz: Float,
    val f2Hz: Float,
    val minAreaCm2: Float,
    val nasalPortAreaCm2: Float,
    val contours: List<FloatArray>,
)

class VtlFastContourFrame(
    val limited: FloatArray,
    val oralMinAreaCm2: Float,
    val nasalPortAreaCm2: Float,
    val uvulaContactLift: Float,
    val tongueBladeRib: Float,
    val tongueSurfaceRib: Float,
    val tongueSideRibs: FloatArray,
    val tongueFloorRib: Int,
    val contours: List<FloatArray>,
)

class VtlMeshData(
    val name: String,
    val vertices: DoubleArray,
    val triangles: IntArray,
    val ribs: Int,
    val points: Int,
)

class VtlAirwaySection(
    val index: Int,
    val area: Float,
    val upper: FloatArray,
    val lower: FloatArray,
)

class VtlNativeSnapshot(
    val sectionCount: Int,
    val sectionIndex: Int,
    val limited: FloatArray,
    val uvulaContactLift: Float,
    val tongueBladeRib: Float,
    val tongueSurfaceRib: Float,
    val tongueSideRibs: FloatArray,
    val tongueFloorRib: Int,
    val tubeLengths: FloatArray,
    val tubeAreas: FloatArray,
    val rawTubeAreas: FloatArray,
    val nasalLengths: FloatArray,
    val nasalAreas: FloatArray,
    val nasalPortPosCm: Float,
    val nasalPortAreaCm2: Float,
    val oralMinAreaCm2: Float,
    val geometryAreaMaxError: Float,
    val centerline5: FloatArray,
    val rawAreas: FloatArray,
    val sectionUpper: FloatArray,
    val sectionLower: FloatArray,
    val airwaySections: List<VtlAirwaySection>,
    val contours: List<FloatArray>,
    val transferDb: FloatArray,
    val transferPhase: FloatArray,
    val meshes: List<VtlMeshData>,
)

object NativeDspBridge {
    private val loaded: Boolean = if (BuildConfig.NATIVE_DSP_ENABLED) {
        try {
            System.loadLibrary("vtl_geo")
            System.loadLibrary("voxfigura_native")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    } else {
        false
    }

    val isAvailable: Boolean get() = loaded

    fun abi(): String = if (loaded) nativeAbi() else "jvm-fallback (NATIVE_DSP_ENABLED=false)"

    fun engineTag(): String = if (loaded) nativeEngineTag() else "Native DSP disabled in build"

    fun qta3rdOrder1D(targets: DoubleArray, dtSec: Double, tauSec: Double): DoubleArray {
        require(loaded) { "libvoxfigura_native.so is not loaded" }
        require(dtSec.isFinite() && dtSec > 0.0) { "dtSec must be > 0, got $dtSec" }
        require(tauSec.isFinite() && tauSec > 0.0) { "tauSec must be > 0, got $tauSec" }
        return nativeQta3rdOrder1D(targets, dtSec, tauSec)
    }

    fun computeM33QtaBaseline50Hz(
        rawTargets33: FloatArray,
        n50: Int,
        isClosure50: ByteArray? = null,
    ): FloatArray {
        require(loaded) { "libvoxfigura_native.so is not loaded" }
        require(n50 > 0) { "n50 must be > 0, got $n50" }
        require(rawTargets33.size == n50 * 33) { "rawTargets33 size ${rawTargets33.size} != ${n50 * 33}" }
        if (isClosure50 != null) {
            require(isClosure50.size == n50) { "isClosure50 size ${isClosure50.size} != $n50" }
        }
        return nativeComputeM33QtaBaseline50Hz(rawTargets33, n50, isClosure50)
    }

    fun qtaFilterM33_50to200(
        m33_50hz: FloatArray,
        n50: Int,
        targetN200: Int = n50 * 4,
    ): FloatArray {
        require(loaded) { "libvoxfigura_native.so is not loaded" }
        require(n50 > 0 && targetN200 > 0) { "n50 ($n50) and targetN200 ($targetN200) must be > 0" }
        require(m33_50hz.size == n50 * 33) { "m33_50hz size ${m33_50hz.size} != ${n50 * 33}" }
        return nativeQtaFilterM33_50to200(m33_50hz, n50, targetN200)
    }

    fun synthesizeV5Pre(
        m33Norm: FloatArray,
        f0Hz: FloatArray,
        voiced: FloatArray,
        params: V5NsfParamsNative = V5NsfParamsNative(),
        seed: Int = 20261122,
        wideband: Boolean = false,
    ): V5PreResult {
        require(loaded) { "libvoxfigura_native.so is not loaded" }
        val tCount = f0Hz.size
        require(tCount > 0) { "f0Hz must be non-empty" }
        require(voiced.size == tCount) { "voiced size ${voiced.size} != $tCount" }
        require(m33Norm.size == tCount * 33) { "m33Norm size ${m33Norm.size} != ${tCount * 33}" }

        val packed = nativeSynthesizeV5Pre(m33Norm, f0Hz, voiced, params.toDoubleArray(), seed, wideband)
        check(packed.isNotEmpty()) { "nativeSynthesizeV5Pre returned empty buffer" }
        val frames = packed[0].roundToInt()
        val plane = 513 * frames
        val nWbLen = tCount * params.hopCtrl
        var cursor = 1
        val excLogMag = packed.copyOfRange(cursor, cursor + plane); cursor += plane
        val excUCos = packed.copyOfRange(cursor, cursor + plane); cursor += plane
        val excUSin = packed.copyOfRange(cursor, cursor + plane); cursor += plane
        val nWb = packed.copyOfRange(cursor, cursor + nWbLen); cursor += nWbLen
        val excHi = if (wideband) packed.copyOfRange(cursor, cursor + nWbLen) else null
        return V5PreResult(frames, excLogMag, excUCos, excUSin, nWb, excHi)
    }

    fun buildLowCreakProbe(m33Norm: FloatArray, f0Hz: FloatArray, voiced: FloatArray): LowCreakProbeInputs {
        require(loaded) { "libvoxfigura_native.so is not loaded" }
        val tCount = f0Hz.size
        require(tCount > 0 && voiced.size == tCount && m33Norm.size == tCount * 33) { "Invalid low-creak probe shapes" }
        val packed = nativeBuildLowCreakProbe(m33Norm, f0Hz, voiced)
        val nSize = tCount * 33
        check(packed.size >= nSize + tCount) { "nativeBuildLowCreakProbe returned invalid buffer (${packed.size})" }
        return LowCreakProbeInputs(
            probeM33Norm = packed.copyOfRange(0, nSize),
            probeF0 = packed.copyOfRange(nSize, nSize + tCount),
        )
    }

    fun buildHighF0ModalProbe(
        m33Norm: FloatArray,
        f0Hz: FloatArray,
        voiced: FloatArray,
        params: V5NsfParamsNative = V5NsfParamsNative(),
    ): FloatArray {
        require(loaded) { "libvoxfigura_native.so is not loaded" }
        val tCount = f0Hz.size
        require(tCount > 0 && voiced.size == tCount && m33Norm.size == tCount * 33) { "Invalid high-F0 probe shapes" }
        return nativeBuildHighF0ModalProbe(m33Norm, f0Hz, voiced, params.toDoubleArray())
    }

    fun applyLowF0Anchor(
        lmV5: FloatArray,
        lmProbe: FloatArray,
        f0Hz: FloatArray,
        voiced: FloatArray,
        frames: Int,
    ): FloatArray {
        require(loaded) { "libvoxfigura_native.so is not loaded" }
        val tCount = f0Hz.size
        val plane = 513 * frames
        require(tCount > 0 && voiced.size == tCount) { "Invalid f0/voiced lengths" }
        require(lmV5.size == plane && lmProbe.size == plane) { "STFT plane mismatch (expected $plane)" }
        return nativeApplyLowF0Anchor(lmV5, lmProbe, f0Hz, voiced, frames)
    }

    fun synthesizeV5Post(
        m33Norm: FloatArray,
        f0Hz: FloatArray,
        voiced: FloatArray,
        pre: V5PreResult,
        logMag: FloatArray,
        deltaCos: FloatArray,
        deltaSin: FloatArray,
        freeCos: FloatArray,
        freeSin: FloatArray,
        noiseLogMag: FloatArray,
        params: V5NsfParamsNative = V5NsfParamsNative(),
    ): FloatArray {
        require(loaded) { "libvoxfigura_native.so is not loaded" }
        val tCount = voiced.size
        val plane = 513 * pre.frames
        require(tCount > 0 && f0Hz.size == tCount && m33Norm.size == tCount * 33) { "Invalid M33/F0 shapes" }
        require(logMag.size == plane && deltaCos.size == plane && deltaSin.size == plane &&
            freeCos.size == plane && freeSin.size == plane && noiseLogMag.size == plane) {
            "STFT tensor size mismatch (expected $plane)"
        }
        val out = nativeSynthesizeV5Post(
            m33Norm, f0Hz, voiced,
            pre.excLogMag, pre.excUCos, pre.excUSin,
            logMag, deltaCos, deltaSin, freeCos, freeSin, noiseLogMag,
            pre.nWb, params.toDoubleArray(), pre.frames,
        )
        check(out.isNotEmpty()) { "nativeSynthesizeV5Post returned empty audio" }
        return out
    }

    fun synthesizeV5WidePost(
        m33Norm: FloatArray,
        f0Hz: FloatArray,
        voiced: FloatArray,
        pre: V5PreResult,
        logMag: FloatArray,
        deltaCos: FloatArray,
        deltaSin: FloatArray,
        freeCos: FloatArray,
        freeSin: FloatArray,
        noiseLogMag: FloatArray,
        probeLm: FloatArray,
        probeElm: FloatArray,
        probeNlm: FloatArray,
        params: V5NsfParamsNative = V5NsfParamsNative(),
        lowCreakProbeLm: FloatArray? = null,
    ): FloatArray {
        require(loaded) { "libvoxfigura_native.so is not loaded" }
        val excHi = requireNotNull(pre.excHi) { "synthesizeV5WidePost requires wideband V5PreResult" }
        val tCount = voiced.size
        val plane = 513 * pre.frames
        require(tCount > 0 && f0Hz.size == tCount && m33Norm.size == tCount * 33) { "Invalid M33/F0 shapes" }
        require(pre.frames >= 2) { "Wideband synthesis requires frames >= 2 (got ${pre.frames})" }
        require(
            logMag.size == plane && deltaCos.size == plane && deltaSin.size == plane &&
                freeCos.size == plane && freeSin.size == plane && noiseLogMag.size == plane &&
                probeLm.size == plane && probeElm.size == plane && probeNlm.size == plane,
        ) {
            "Wideband STFT tensor size mismatch (expected $plane)"
        }
        val out = nativeSynthesizeV5WidePost(
            m33Norm, f0Hz, voiced,
            pre.excLogMag, pre.excUCos, pre.excUSin,
            logMag, deltaCos, deltaSin, freeCos, freeSin, noiseLogMag,
            excHi, probeLm, probeElm, probeNlm,
            pre.nWb, params.toDoubleArray(), pre.frames, lowCreakProbeLm,
        )
        check(out.isNotEmpty()) { "nativeSynthesizeV5WidePost returned empty audio" }
        return out
    }

    fun applyM33PhonationMorph(
        m33Phys: FloatArray,
        f0Hz: FloatArray,
        voiced: FloatArray,
        source14: DoubleArray,
        knots: List<Pair<Double, Double>>,
        interpModeSmoothstep: Boolean = true,
        enableVoicingGate: Boolean = true,
        smoothMs: Double = 25.0,
        enableF0Coupling: Boolean = false,
        f0ShiftSemitones: Double? = null,
        f0TargetHz: Double? = null,
        f0MinLiftSemitones: Double = 0.0,
        f0CouplingStrength: Double = 1.0,
        prModulationRatio: Double = 0.65,
        larynxHyDeltaCm: Double = 0.0,
        isVoicelessTarget: Boolean = false,
        supportsCreakIrregularity: Boolean = false,
        creakIrregularity: Double = 0.30,
        f0JitterRatio: Double = 0.0,
        prPulseRatio: Double = 0.0,
        fps: Double = 50.0,
        timeOffsetSec: Double = 0.0,
        energyGate: FloatArray? = null,
    ): PhonationMorphOutput {
        require(loaded) { "libvoxfigura_native.so is not loaded" }
        val tCount = f0Hz.size
        require(tCount > 0 && voiced.size == tCount && m33Phys.size == tCount * 33) { "Invalid phonation morph shapes" }
        require(source14.size == 14) { "source14 must have length 14" }

        val scalars = DoubleArray(18 + knots.size * 2)
        scalars[0] = if (interpModeSmoothstep) 1.0 else 0.0
        scalars[1] = if (enableVoicingGate) 1.0 else 0.0
        scalars[2] = smoothMs
        scalars[3] = if (enableF0Coupling) 1.0 else 0.0
        scalars[4] = f0ShiftSemitones ?: Double.NaN
        scalars[5] = f0TargetHz ?: Double.NaN
        scalars[6] = f0MinLiftSemitones
        scalars[7] = f0CouplingStrength
        scalars[8] = prModulationRatio
        scalars[9] = larynxHyDeltaCm
        scalars[10] = if (isVoicelessTarget) 1.0 else 0.0
        scalars[11] = if (supportsCreakIrregularity) 1.0 else 0.0
        scalars[12] = creakIrregularity
        scalars[13] = f0JitterRatio
        scalars[14] = prPulseRatio
        scalars[15] = fps
        scalars[16] = timeOffsetSec
        scalars[17] = knots.size.toDouble()
        for (i in knots.indices) {
            scalars[18 + i * 2] = knots[i].first
            scalars[18 + i * 2 + 1] = knots[i].second
        }

        val packed = nativeApplyM33PhonationMorph(m33Phys, f0Hz, voiced, source14, scalars, energyGate)
        val nSize = tCount * 33
        check(packed.size >= nSize + 3 * tCount) { "nativeApplyM33PhonationMorph returned invalid buffer (${packed.size})" }
        return PhonationMorphOutput(
            m33Phys = packed.copyOfRange(0, nSize),
            f0Hz = packed.copyOfRange(nSize, nSize + tCount),
            voiced = packed.copyOfRange(nSize + tCount, nSize + 2 * tCount),
            wEff = packed.copyOfRange(nSize + 2 * tCount, nSize + 3 * tCount),
        )
    }

    fun openVtlSpeaker(speakerPath: String, sections: Int = 257): Int {
        require(loaded) { "libvtl_geo.so / libvoxfigura_native.so is not loaded" }
        require(sections in intArrayOf(33, 65, 129, 257)) { "Unsupported VTL sections count: $sections" }
        return nativeVtlOpenSpeaker(speakerPath, sections)
    }

    fun closeVtlSpeaker() {
        if (loaded) nativeVtlClose()
    }

    fun evalVtlFrame(
        tract19: DoubleArray,
        larynxOffsetCm: Double = 0.0,
        lipWidth: Double = 1.0,
    ): VtlNativeFrame {
        require(loaded) { "libvtl_geo.so / libvoxfigura_native.so is not loaded" }
        require(tract19.size == 19) { "tract19 must have 19 controls, got ${tract19.size}" }
        val packed = nativeVtlEvalFrame(tract19, larynxOffsetCm, lipWidth)
        check(packed.size >= 5) { "nativeVtlEvalFrame failed" }
        val f1Hz = packed[0]
        val f2Hz = packed[1]
        val minAreaCm2 = packed[2]
        val nasalPortAreaCm2 = packed[3]
        var cursor = 4
        val contours = ArrayList<FloatArray>(9)
        for (c in 0 until 9) {
            val pts = packed[cursor++].roundToInt().coerceAtLeast(0)
            val xy = packed.copyOfRange(cursor, cursor + pts * 2)
            cursor += pts * 2
            contours.add(xy)
        }
        return VtlNativeFrame(f1Hz, f2Hz, minAreaCm2, nasalPortAreaCm2, contours)
    }

    fun openVtlHandle(speakerPath: String, sections: Int = 257): Int {
        require(loaded) { "libvtl_geo.so / libvoxfigura_native.so is not loaded" }
        require(sections in intArrayOf(33, 65, 129, 257)) { "Unsupported VTL sections count: $sections" }
        return nativeVtlOpenHandle(speakerPath, sections)
    }

    fun closeVtlHandle(handle: Int) {
        if (loaded && handle > 0) nativeVtlCloseHandle(handle)
    }

    fun setVtlSections(handle: Int, sections: Int): Int {
        require(loaded) { "libvtl_geo.so / libvoxfigura_native.so is not loaded" }
        require(sections in intArrayOf(33, 65, 129, 257)) { "Unsupported VTL sections count: $sections" }
        return nativeVtlSetSections(handle, sections)
    }

    fun evalVtlFastContour(
        handle: Int,
        tract19: DoubleArray,
        larynxOffsetCm: Double = 0.0,
        lipWidth: Double = 1.0,
        manualRoot: Boolean = false,
        tongueShape2: DoubleArray? = null,
        lipShape4: DoubleArray? = null,
    ): VtlFastContourFrame {
        require(loaded) { "libvtl_geo.so / libvoxfigura_native.so is not loaded" }
        require(tract19.size == 19) { "tract19 must have 19 controls, got ${tract19.size}" }
        val packed = nativeVtlEvalFastContour(
            handle, tract19, larynxOffsetCm, lipWidth, manualRoot, tongueShape2, lipShape4,
        )
        check(packed.size >= 28 + 9) { "nativeVtlEvalFastContour failed (handle=$handle)" }
        val limited = packed.copyOfRange(0, 19)
        val oralMinArea = packed[19]
        val nasalPortArea = packed[20]
        val uvulaLift = packed[21]
        val bladeRib = packed[22]
        val surfaceRib = packed[23]
        val sideRibs = floatArrayOf(packed[24], packed[25], packed[26])
        val floorRib = packed[27].roundToInt()
        var cursor = 28
        val contours = ArrayList<FloatArray>(9)
        for (c in 0 until 9) {
            val pts = packed[cursor++].roundToInt().coerceAtLeast(0)
            val xy = packed.copyOfRange(cursor, cursor + pts * 2)
            cursor += pts * 2
            contours.add(xy)
        }
        return VtlFastContourFrame(
            limited = limited,
            oralMinAreaCm2 = oralMinArea,
            nasalPortAreaCm2 = nasalPortArea,
            uvulaContactLift = uvulaLift,
            tongueBladeRib = bladeRib,
            tongueSurfaceRib = surfaceRib,
            tongueSideRibs = sideRibs,
            tongueFloorRib = floorRib,
            contours = contours,
        )
    }

    fun evalVtlSnapshot(
        handle: Int,
        tract19: DoubleArray,
        sectionIndex: Int = 128,
        larynxOffsetCm: Double = 0.0,
        lipWidth: Double = 1.0,
        manualRoot: Boolean = false,
        tongueShape2: DoubleArray? = null,
        lipShape4: DoubleArray? = null,
        includeMeshes: Boolean = true,
        includeAllProfiles: Boolean = true,
    ): VtlNativeSnapshot {
        require(loaded) { "libvtl_geo.so / libvoxfigura_native.so is not loaded" }
        require(tract19.size == 19) { "tract19 must have 19 controls, got ${tract19.size}" }
        val raw = nativeVtlEvalSnapshot(
            handle, tract19, sectionIndex, larynxOffsetCm, lipWidth, manualRoot,
            tongueShape2, lipShape4, includeMeshes, includeAllProfiles,
        )
        check(raw.size == 3) { "nativeVtlEvalSnapshot failed (handle=$handle)" }
        val meshVertsAll = raw[0] as DoubleArray
        val meshIntsAll = raw[1] as IntArray
        val floats = raw[2] as FloatArray
        check(floats.size >= 10) { "nativeVtlEvalSnapshot empty floats (handle=$handle)" }

        var cursor = 0
        val nSec = floats[cursor++].roundToInt()
        val keepBins = floats[cursor++].roundToInt()
        val clampedSec = floats[cursor++].roundToInt()
        val hasMeshes = floats[cursor++] > 0.5f
        val hasAllProfiles = floats[cursor++] > 0.5f

        val limited = floats.copyOfRange(cursor, cursor + 19); cursor += 19
        val uvulaLift = floats[cursor++]
        val bladeRib = floats[cursor++]
        val surfaceRib = floats[cursor++]
        val sideRibs = floatArrayOf(floats[cursor++], floats[cursor++], floats[cursor++])
        val floorRib = floats[cursor++].roundToInt()

        val tubeLengths = floats.copyOfRange(cursor, cursor + 50); cursor += 50
        val tubeAreas = floats.copyOfRange(cursor, cursor + 50); cursor += 50
        val rawTubeAreas = floats.copyOfRange(cursor, cursor + 50); cursor += 50
        val nasalLengths = floats.copyOfRange(cursor, cursor + 19); cursor += 19
        val nasalAreas = floats.copyOfRange(cursor, cursor + 19); cursor += 19
        val nasalPortPos = floats[cursor++]
        val nasalPortArea = floats[cursor++]
        val oralMinArea = floats[cursor++]
        val maxAreaErr = floats[cursor++]

        val centerline5 = floats.copyOfRange(cursor, cursor + nSec * 5); cursor += nSec * 5
        val rawAreas = floats.copyOfRange(cursor, cursor + nSec); cursor += nSec
        val sectionUpper = floats.copyOfRange(cursor, cursor + 96); cursor += 96
        val sectionLower = floats.copyOfRange(cursor, cursor + 96); cursor += 96

        val airwaySections = if (hasAllProfiles) {
            ArrayList<VtlAirwaySection>(nSec).apply {
                for (s in 0 until nSec) {
                    val area = floats[cursor++]
                    val up = floats.copyOfRange(cursor, cursor + 96); cursor += 96
                    val lo = floats.copyOfRange(cursor, cursor + 96); cursor += 96
                    add(VtlAirwaySection(index = s, area = area, upper = up, lower = lo))
                }
            }
        } else {
            emptyList()
        }

        val contours = ArrayList<FloatArray>(9)
        for (c in 0 until 9) {
            val pts = floats[cursor++].roundToInt().coerceAtLeast(0)
            contours.add(floats.copyOfRange(cursor, cursor + pts * 2))
            cursor += pts * 2
        }

        val transferDb = floats.copyOfRange(cursor, cursor + keepBins); cursor += keepBins
        val transferPhase = floats.copyOfRange(cursor, cursor + keepBins); cursor += keepBins

        val meshNames = arrayOf(
            "upper_cover", "lower_cover", "upper_teeth", "lower_teeth",
            "upper_lip", "lower_lip", "tongue", "uvula", "epiglottis",
        )
        val meshes = if (hasMeshes && meshIntsAll.size >= 36) {
            ArrayList<VtlMeshData>(9).apply {
                var vOff = 0
                var tOff = 36
                for (i in 0 until 9) {
                    val nv = meshIntsAll[i * 4].coerceAtLeast(0)
                    val nt = meshIntsAll[i * 4 + 1].coerceAtLeast(0)
                    val nr = meshIntsAll[i * 4 + 2]
                    val np = meshIntsAll[i * 4 + 3]
                    val verts = meshVertsAll.copyOfRange(vOff, vOff + nv * 3)
                    val tris = meshIntsAll.copyOfRange(tOff, tOff + nt * 3)
                    vOff += nv * 3
                    tOff += nt * 3
                    add(VtlMeshData(meshNames[i], verts, tris, nr, np))
                }
            }
        } else {
            emptyList()
        }

        return VtlNativeSnapshot(
            sectionCount = nSec,
            sectionIndex = clampedSec,
            limited = limited,
            uvulaContactLift = uvulaLift,
            tongueBladeRib = bladeRib,
            tongueSurfaceRib = surfaceRib,
            tongueSideRibs = sideRibs,
            tongueFloorRib = floorRib,
            tubeLengths = tubeLengths,
            tubeAreas = tubeAreas,
            rawTubeAreas = rawTubeAreas,
            nasalLengths = nasalLengths,
            nasalAreas = nasalAreas,
            nasalPortPosCm = nasalPortPos,
            nasalPortAreaCm2 = nasalPortArea,
            oralMinAreaCm2 = oralMinArea,
            geometryAreaMaxError = maxAreaErr,
            centerline5 = centerline5,
            rawAreas = rawAreas,
            sectionUpper = sectionUpper,
            sectionLower = sectionLower,
            airwaySections = airwaySections,
            contours = contours,
            transferDb = transferDb,
            transferPhase = transferPhase,
            meshes = meshes,
        )
    }

    fun openVtlLiveHandle(speakerPath: String): Int {
        require(loaded) { "libvtl_geo.so / libvoxfigura_native.so is not loaded" }
        return nativeVtlLiveOpen(speakerPath)
    }

    fun closeVtlLiveHandle(liveHandle: Int) {
        if (loaded && liveHandle > 0) nativeVtlLiveClose(liveHandle)
    }

    fun pullVtlLiveAudio(
        liveHandle: Int,
        tract19: DoubleArray,
        lipWidth: Double = 1.0,
        larynxHeightCm: Double = 0.0,
        manualRoot: Boolean = false,
        tongueShape2: DoubleArray? = null,
        lipShape4: DoubleArray? = null,
        f0Hz: Double = 160.0,
        pressurePa: Double = 800.0,
        glottis8: DoubleArray? = null,
        blocks: Int = 5,
        reset: Boolean = false,
        peakGain: Boolean = true,
    ): FloatArray {
        require(loaded) { "libvtl_geo.so / libvoxfigura_native.so is not loaded" }
        require(tract19.size == 19) { "tract19 must have 19 controls, got ${tract19.size}" }
        val pcm = nativeVtlLivePull(
            liveHandle = liveHandle,
            tract19 = tract19,
            lipWidth = lipWidth,
            larynxHeightCm = larynxHeightCm,
            manualRoot = manualRoot,
            tongueShape2 = tongueShape2,
            lipShape4 = lipShape4,
            f0Hz = f0Hz,
            pressurePa = pressurePa,
            glottis = glottis8,
            blocks = blocks.coerceIn(1, 12),
            reset = reset,
            peakGain = peakGain,
        )
        check(pcm.isNotEmpty()) { "nativeVtlLivePull failed (liveHandle=$liveHandle)" }
        return pcm
    }

    private external fun nativeAbi(): String
    private external fun nativeEngineTag(): String
    private external fun nativeQta3rdOrder1D(targets: DoubleArray, dtSec: Double, tauSec: Double): DoubleArray
    private external fun nativeComputeM33QtaBaseline50Hz(rawTargets33: FloatArray, n50: Int, isClosure50: ByteArray?): FloatArray
    private external fun nativeQtaFilterM33_50to200(m33_50hz: FloatArray, n50: Int, targetN200: Int): FloatArray
    private external fun nativeSynthesizeV5Pre(m33Norm: FloatArray, f0Hz: FloatArray, voiced: FloatArray, params: DoubleArray, seed: Int, wideband: Boolean): FloatArray
    private external fun nativeBuildLowCreakProbe(m33Norm: FloatArray, f0Hz: FloatArray, voiced: FloatArray): FloatArray
    private external fun nativeBuildHighF0ModalProbe(m33Norm: FloatArray, f0Hz: FloatArray, voiced: FloatArray, params: DoubleArray): FloatArray
    private external fun nativeApplyLowF0Anchor(lmV5: FloatArray, lmProbe: FloatArray, f0Hz: FloatArray, voiced: FloatArray, frames: Int): FloatArray
    private external fun nativeSynthesizeV5Post(
        m33Norm: FloatArray, f0Hz: FloatArray, voiced: FloatArray,
        excLogMag: FloatArray, excUCos: FloatArray, excUSin: FloatArray,
        logMag: FloatArray, deltaCos: FloatArray, deltaSin: FloatArray,
        freeCos: FloatArray, freeSin: FloatArray, noiseLogMag: FloatArray,
        nWb: FloatArray, params: DoubleArray, frames: Int,
    ): FloatArray
    private external fun nativeSynthesizeV5WidePost(
        m33Norm: FloatArray, f0Hz: FloatArray, voiced: FloatArray,
        excLogMag: FloatArray, excUCos: FloatArray, excUSin: FloatArray,
        logMag: FloatArray, deltaCos: FloatArray, deltaSin: FloatArray,
        freeCos: FloatArray, freeSin: FloatArray, noiseLogMag: FloatArray,
        excHi: FloatArray, probeLm: FloatArray, probeElm: FloatArray, probeNlm: FloatArray,
        nWb: FloatArray, params: DoubleArray, frames: Int, lowCreakProbeLm: FloatArray?,
    ): FloatArray
    private external fun nativeApplyM33PhonationMorph(
        m33Phys: FloatArray, f0Hz: FloatArray, voiced: FloatArray,
        source14: DoubleArray, scalars: DoubleArray, energyGate: FloatArray?,
    ): FloatArray
    private external fun nativeVtlOpenSpeaker(speakerPath: String, sections: Int): Int
    private external fun nativeVtlClose()
    private external fun nativeVtlEvalFrame(tract19: DoubleArray, larynxOffsetCm: Double, lipWidth: Double): FloatArray
    private external fun nativeVtlOpenHandle(speakerPath: String, sections: Int): Int
    private external fun nativeVtlCloseHandle(handle: Int)
    private external fun nativeVtlSetSections(handle: Int, sections: Int): Int
    private external fun nativeVtlEvalFastContour(
        handle: Int, tract19: DoubleArray, larynxOffsetCm: Double, lipWidth: Double,
        manualRoot: Boolean, tongueShape2: DoubleArray?, lipShape4: DoubleArray?,
    ): FloatArray
    private external fun nativeVtlEvalSnapshot(
        handle: Int, tract19: DoubleArray, sectionIndex: Int, larynxOffsetCm: Double,
        lipWidth: Double, manualRoot: Boolean, tongueShape2: DoubleArray?, lipShape4: DoubleArray?,
        includeMeshes: Boolean, includeAllProfiles: Boolean,
    ): Array<Any>
    private external fun nativeVtlLiveOpen(speakerPath: String): Int
    private external fun nativeVtlLiveClose(liveHandle: Int)
    private external fun nativeVtlLivePull(
        liveHandle: Int,
        tract19: DoubleArray,
        lipWidth: Double,
        larynxHeightCm: Double,
        manualRoot: Boolean,
        tongueShape2: DoubleArray?,
        lipShape4: DoubleArray?,
        f0Hz: Double,
        pressurePa: Double,
        glottis: DoubleArray?,
        blocks: Int,
        reset: Boolean,
        peakGain: Boolean,
    ): FloatArray
}

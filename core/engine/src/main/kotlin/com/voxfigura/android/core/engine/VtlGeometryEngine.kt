package com.voxfigura.android.core.engine

import com.voxfigura.android.core.assets.PackManager
import com.voxfigura.android.core.domain.ArticulatoryTrack50Hz
import com.voxfigura.android.core.domain.M33Contract
import com.voxfigura.android.core.domain.VtlTractFrame2D
import com.voxfigura.android.core.nativedsp.NativeDspBridge
import com.voxfigura.android.core.nativedsp.VtlAirwaySection
import com.voxfigura.android.core.nativedsp.VtlMeshData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt

data class VtlAntiformant(
    val fHz: Double,
    val db: Double,
)

data class VtlPoseSnapshot(
    val speaker: String,
    val sectionCount: Int,
    val sectionIndex: Int,
    val params19: DoubleArray,
    val limited19: FloatArray,
    val larynxHeightCm: Double,
    val lipWidth: Double,
    val manualRoot: Boolean,
    val tongueShape: DoubleArray,
    val lipShape: DoubleArray,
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
    val frequencyHz: FloatArray,
    val transferDb: FloatArray,
    val transferPhase: FloatArray,
    val resonancesHz: List<Double>,
    val nasalCoupled: Boolean,
    val antiformants: List<VtlAntiformant>,
    val meshes: List<VtlMeshData>,
    val computeMs: Double,
)

data class VtlContourRequest(
    val params19: DoubleArray,
    val larynxHeightCm: Double = 0.0,
    val lipWidth: Double = 1.0,
    val manualRoot: Boolean? = null,
    val tongueShape2: DoubleArray? = null,
    val lipShape4: DoubleArray? = null,
)

data class VtlBatchContourResult(
    val contours: List<FloatArray>,
    val limited: FloatArray,
    val oralMinAreaCm2: Float,
    val nasalPortAreaCm2: Float,
    val uvulaContactLift: Float,
    val tongueBladeRib: Float,
    val tongueSurfaceRib: Float,
    val tongueFloorRib: Int,
)

data class M27AnimV3Frame(
    val t: Double,
    val pts: FloatArray,
    val nasal: Double,
    val ja: Double,
    val jx: Double,
    val lp: Double,
    val ld: Double,
    val vo: Double,
    val lm: DoubleArray,
    val srib: Double,
    val brib: Double,
    val frib: Int,
    val f0: Double,
    val xb: Double,
    val xt: Double,
    val ca: Double,
    val lag: Double,
    val ra: Double,
    val ps: Double,
    val fl: Double,
    val shim: Double,
    val voiced: Int,
    val prPa: Double,
    val partSizes: IntArray = IntArray(0),
)

/**
 * Pure-JVM implementation matching `engine/vtl_native/phonetic_core/vocal_tract/engine.py`
 * `_transfer_peaks` and `_transfer_antiformants` (`scipy.signal.find_peaks`).
 */
object VtlTransferAnalyzer {
    private const val VTL_SR_HZ = 48000.0
    private const val VTL_NFFT = 4096

    fun frequencyAxis(bins: Int, sr: Double = VTL_SR_HZ, nFft: Int = VTL_NFFT): FloatArray =
        FloatArray(bins) { k -> ((k * sr) / nFft).toFloat() }

    private fun detectLocalMaxima(x: DoubleArray, endExclusive: Int): List<Int> {
        val n = min(x.size, endExclusive)
        if (n < 3) return emptyList()
        val maxima = ArrayList<Int>(32)
        var i = 1
        val limit = n - 1
        while (i < limit) {
            if (x[i - 1] < x[i]) {
                var iAhead = i + 1
                while (iAhead < limit && x[iAhead] == x[i]) {
                    iAhead++
                }
                if (x[iAhead] < x[i]) {
                    val leftEdge = i
                    val rightEdge = iAhead - 1
                    maxima.add((leftEdge + rightEdge) / 2)
                    i = iAhead
                    continue
                }
            }
            i++
        }
        return maxima
    }

    private fun filterByDistance(peaks: List<Int>, x: DoubleArray, minDistance: Int): List<Int> {
        if (peaks.size <= 1 || minDistance <= 1) return peaks
        val sortedByHeight = peaks.sortedWith(compareByDescending<Int> { x[it] }.thenBy { it })
        val kept = ArrayList<Int>(peaks.size)
        for (p in sortedByHeight) {
            var tooClose = false
            for (k in kept) {
                if (abs(p - k) < minDistance) {
                    tooClose = true
                    break
                }
            }
            if (!tooClose) kept.add(p)
        }
        return kept.sorted()
    }

    private fun peakProminence(x: DoubleArray, peakIdx: Int): Double {
        val h = x[peakIdx]
        var leftMin = h
        var i = peakIdx - 1
        while (i >= 0) {
            if (x[i] < leftMin) leftMin = x[i]
            if (x[i] > h) break
            i--
        }
        var rightMin = h
        var j = peakIdx + 1
        while (j < x.size) {
            if (x[j] < rightMin) rightMin = x[j]
            if (x[j] > h) break
            j++
        }
        return h - max(leftMin, rightMin)
    }

    fun findResonances(
        transferDb: FloatArray,
        sr: Double = VTL_SR_HZ,
        nFft: Int = VTL_NFFT,
        full: Boolean = true,
    ): List<Double> {
        if (transferDb.size < 3) return emptyList()
        val db = DoubleArray(transferDb.size) { transferDb[it].toDouble() }
        val df = sr / nFft.toDouble()
        val stop = if (full) {
            var idx = 0
            while (idx < db.size && idx * df <= 12000.0) idx++
            min(db.size, idx + 1)
        } else {
            min(db.size, 513)
        }
        val candidates = filterByDistance(detectLocalMaxima(db, stop), db, minDistance = 8)
        val out = ArrayList<Double>(16)
        for (idx in candidates) {
            if (peakProminence(db, idx) < 3.0) continue
            val freq = idx * df
            if (freq > 100.0 && freq <= 12000.0) {
                out.add(round(freq * 10.0) / 10.0)
                if (!full && out.size >= 4) break
            }
        }
        return out
    }

    fun findAntiformants(
        transferDb: FloatArray,
        portArea: Double,
        ts3: Double,
        sr: Double = VTL_SR_HZ,
        nFft: Int = VTL_NFFT,
    ): Pair<Boolean, List<VtlAntiformant>> {
        val nasalCoupled = portArea >= 0.08
        if (!nasalCoupled && ts3 > -0.35) {
            return false to emptyList()
        }
        if (transferDb.size < 3) return nasalCoupled to emptyList()
        val negDb = DoubleArray(transferDb.size) { -transferDb[it].toDouble() }
        val df = sr / nFft.toDouble()
        var idx6k = 0
        while (idx6k < negDb.size && idx6k * df <= 6000.0) idx6k++
        val stop = min(negDb.size, idx6k + 1)
        val candidates = filterByDistance(detectLocalMaxima(negDb, stop), negDb, minDistance = 8)
        val out = ArrayList<VtlAntiformant>(4)
        for (idx in candidates) {
            if (peakProminence(negDb, idx) < 4.0) continue
            val freq = idx * df
            if (freq in 250.0..5500.0) {
                out.add(
                    VtlAntiformant(
                        fHz = round(freq * 10.0) / 10.0,
                        db = round(transferDb[idx].toDouble() * 100.0) / 100.0,
                    ),
                )
                if (out.size >= 4) break
            }
        }
        return nasalCoupled to out
    }
}

/**
 * Pure-JVM XML + JSON builder for `M01.speaker` metadata matching `engine.py:metadata()`.
 */
object VtlSpeakerMetaBuilder {
    private val json = Json { ignoreUnknownKeys = true }

    fun buildM01MetaJson(jd2TemplateJson: String, m01XmlBytes: ByteArray): String {
        val baseObj = json.parseToJsonElement(jd2TemplateJson).jsonObject
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(m01XmlBytes))
        doc.documentElement.normalize()

        val labelByParamName = LinkedHashMap<String, String>()
        baseObj["parameters"]?.jsonArray?.forEach { elem ->
            val o = elem.jsonObject
            val n = o["name"]?.jsonPrimitive?.content ?: return@forEach
            val l = o["label"]?.jsonPrimitive?.content ?: n
            labelByParamName[n] = l
        }

        val vtModel = doc.getElementsByTagName("vocal_tract_model").item(0) as? Element
            ?: error("Missing <vocal_tract_model> in M01.speaker")
        val anatomyEl = vtModel.getElementsByTagName("anatomy").item(0) as? Element
            ?: error("Missing <anatomy> in M01.speaker")

        val paramNodes = anatomyEl.getElementsByTagName("param")
        val paramOrder = ArrayList<String>(19)
        val paramObjs = ArrayList<JsonObject>(19)
        for (i in 0 until paramNodes.length) {
            val el = paramNodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name").trim()
            if (name.isEmpty()) continue
            val minV = el.getAttribute("min").toDoubleOrNull() ?: 0.0
            val maxV = el.getAttribute("max").toDoubleOrNull() ?: 0.0
            val neuV = el.getAttribute("neutral").toDoubleOrNull() ?: 0.0
            paramOrder.add(name)
            paramObjs.add(
                buildJsonObject {
                    put("name", JsonPrimitive(name))
                    put("label", JsonPrimitive(labelByParamName[name] ?: name))
                    put("min", JsonPrimitive(minV))
                    put("max", JsonPrimitive(maxV))
                    put("neutral", JsonPrimitive(neuV))
                },
            )
        }

        val presetsMap = LinkedHashMap<String, List<Double>>()
        val shapesEls = vtModel.getElementsByTagName("shapes")
        if (shapesEls.length > 0) {
            val shapesRoot = shapesEls.item(0) as Element
            val shapeList = shapesRoot.getElementsByTagName("shape")
            for (i in 0 until shapeList.length) {
                val shapeEl = shapeList.item(i) as? Element ?: continue
                val shapeName = shapeEl.getAttribute("name").trim()
                if (shapeName.isEmpty()) continue
                val valuesByName = HashMap<String, Double>()
                val pList = shapeEl.getElementsByTagName("param")
                for (j in 0 until pList.length) {
                    val pEl = pList.item(j) as? Element ?: continue
                    val pName = pEl.getAttribute("name").trim()
                    val pVal = pEl.getAttribute("value").toDoubleOrNull() ?: continue
                    valuesByName[pName] = pVal
                }
                if (valuesByName.size >= paramOrder.size) {
                    presetsMap[shapeName] = paramOrder.mapIndexed { idx, pName ->
                        valuesByName[pName] ?: paramObjs[idx]["neutral"]!!.jsonPrimitive.content.toDouble()
                    }
                }
            }
        }

        val glottisNames = ArrayList<String>(9)
        val glottisNeutral = ArrayList<Double>(9)
        val glottisModels = doc.getElementsByTagName("glottis_model")
        var selectedGlottis: Element? = null
        for (i in 0 until glottisModels.length) {
            val el = glottisModels.item(i) as? Element ?: continue
            if (el.getAttribute("selected") == "1") {
                selectedGlottis = el
                break
            }
        }
        if (selectedGlottis == null && glottisModels.length > 0) {
            selectedGlottis = glottisModels.item(0) as? Element
        }
        if (selectedGlottis != null) {
            val cpEls = selectedGlottis.getElementsByTagName("control_params")
            if (cpEls.length > 0) {
                val cpRoot = cpEls.item(0) as Element
                val gParams = cpRoot.getElementsByTagName("param")
                for (i in 0 until gParams.length) {
                    val gp = gParams.item(i) as? Element ?: continue
                    val abbr = gp.getAttribute("abbr").trim().ifEmpty { gp.getAttribute("name").trim() }
                    val defV = gp.getAttribute("default").toDoubleOrNull()
                        ?: gp.getAttribute("value").toDoubleOrNull()
                        ?: 0.0
                    glottisNames.add(abbr)
                    glottisNeutral.add(defV)
                }
            }
        }

        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(m01XmlBytes)
            .joinToString("") { "%02x".format(it) }

        val updated = buildJsonObject {
            for ((k, v) in baseObj) {
                when (k) {
                    "speaker" -> put("speaker", JsonPrimitive("M01"))
                    "speaker_sha256" -> put("speaker_sha256", JsonPrimitive(sha256))
                    "starter_poses" -> put("starter_poses", JsonObject(emptyMap()))
                    "parameters" -> put("parameters", JsonArray(paramObjs))
                    "presets" -> put(
                        "presets",
                        buildJsonObject {
                            for ((pName, vec) in presetsMap) {
                                put(pName, buildJsonArray { vec.forEach { add(JsonPrimitive(it)) } })
                            }
                        },
                    )
                    "glottis_names" -> if (glottisNames.isNotEmpty()) {
                        put("glottis_names", buildJsonArray { glottisNames.forEach { add(JsonPrimitive(it)) } })
                    } else {
                        put(k, v)
                    }
                    "glottis_neutral" -> if (glottisNeutral.isNotEmpty()) {
                        put("glottis_neutral", buildJsonArray { glottisNeutral.forEach { add(JsonPrimitive(it)) } })
                    } else {
                        put(k, v)
                    }
                    else -> put(k, v)
                }
            }
        }
        return updated.toString()
    }
}

/**
 * Thread-safe coroutine facade over `libvtl_geo.so` / `NativeDspBridge` managing concurrent
 * VTL 2.4 speaker handles (`JD2`, `W02`, `M01`), fast contour tracks, and full M10 r21 snapshots.
 */
class VtlGeometryEngine(
    private val packManager: PackManager,
    private val poseBank: CanonicalM33PoseBank,
) {
    private val poolMutex = Mutex()
    private val closeLock = Any()
    private val speakerHandles = ConcurrentHashMap<String, Int>()
    private val handleMutexes = ConcurrentHashMap<Int, Mutex>()
    private val liveHandles = ConcurrentHashMap<String, Int>()
    private val liveMutexes = ConcurrentHashMap<String, Mutex>()
    private val metaCache = ConcurrentHashMap<String, String>()
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        private val VALID_SECTION_COUNTS = intArrayOf(33, 65, 129, 257)
        private val TONGUE_SHAPE_LIMITS = doubleArrayOf(0.5, 0.8, 0.5, 0.4)
        private const val LIP_SHAPE_LIMIT = 0.8
        private const val SHAPE_TOL = 1e-9
    }

    fun normalizeSpeakerId(speaker: String): String = when (speaker.trim().uppercase()) {
        "W02", "W02-2D" -> "W02"
        "M01" -> "M01"
        else -> "JD2"
    }

    private fun validateRange(v: Double, lo: Double, hi: Double, name: String): Double {
        require(v.isFinite() && v in (lo - SHAPE_TOL)..(hi + SHAPE_TOL)) {
            "$name ($v) must be finite and within [$lo, $hi]"
        }
        return v.coerceIn(lo, hi)
    }

    private fun validateTongueShape(raw: DoubleArray?): DoubleArray {
        val out = DoubleArray(4)
        if (raw == null) return out
        require(raw.size <= 4) { "tongue_shape length (${raw.size}) must be <= 4" }
        for (i in raw.indices) {
            val lim = TONGUE_SHAPE_LIMITS[i]
            val v = raw[i]
            require(v.isFinite() && abs(v) <= lim + SHAPE_TOL) {
                "tongue_shape[$i] ($v) out of range [-$lim, $lim]"
            }
            out[i] = v.coerceIn(-lim, lim)
        }
        return out
    }

    private fun validateLipShape(raw: DoubleArray?): DoubleArray {
        val out = DoubleArray(4)
        if (raw == null) return out
        require(raw.size <= 4) { "lip_shape length (${raw.size}) must be <= 4" }
        for (i in raw.indices) {
            val v = raw[i]
            require(v.isFinite() && abs(v) <= LIP_SHAPE_LIMIT + SHAPE_TOL) {
                "lip_shape[$i] ($v) out of range [-$LIP_SHAPE_LIMIT, $LIP_SHAPE_LIMIT]"
            }
            out[i] = v.coerceIn(-LIP_SHAPE_LIMIT, LIP_SHAPE_LIMIT)
        }
        return out
    }

    private suspend fun ensureHandleLocked(canonicalSpeaker: String, sections: Int): Int {
        val key = "$canonicalSpeaker:$sections"
        val existing = speakerHandles[key]
        if (existing != null && existing > 0) {
            return existing
        }
        val spkAsset = "anatomy/$canonicalSpeaker.speaker"
        val spkFile = packManager.bundledAssetFile(spkAsset, "$canonicalSpeaker.speaker")
        val handle = NativeDspBridge.openVtlHandle(spkFile.absolutePath, sections)
        check(handle >= 1) { "Failed to open VTL 2.4 $canonicalSpeaker.speaker sections=$sections (handle=$handle)" }
        speakerHandles[key] = handle
        handleMutexes.putIfAbsent(handle, Mutex())
        return handle
    }

    private suspend fun getHandle(speaker: String, sections: Int = 257): Int {
        val canonical = normalizeSpeakerId(speaker)
        val key = "$canonical:$sections"
        val fastHandle = speakerHandles[key]
        if (fastHandle != null && fastHandle > 0) {
            handleMutexes.putIfAbsent(fastHandle, Mutex())
            return fastHandle
        }
        return poolMutex.withLock {
            ensureHandleLocked(canonical, sections)
        }
    }

    private suspend fun <T> withLockedHandle(speaker: String, sections: Int, block: (Int) -> T): T {
        val handle = getHandle(speaker, sections)
        val mutex = handleMutexes.computeIfAbsent(handle) { Mutex() }
        return mutex.withLock {
            block(handle)
        }
    }

    private suspend fun ensureLiveHandle(canonicalSpeaker: String): Pair<Int, Mutex> {
        val mutex = liveMutexes.computeIfAbsent(canonicalSpeaker) { Mutex() }
        val existing = liveHandles[canonicalSpeaker]
        if (existing != null && existing > 0) {
            return existing to mutex
        }
        val opened = poolMutex.withLock {
            liveHandles[canonicalSpeaker]?.takeIf { it > 0 } ?: run {
                val spkFile = packManager.bundledAssetFile("anatomy/$canonicalSpeaker.speaker", "$canonicalSpeaker.speaker")
                val handle = NativeDspBridge.openVtlLiveHandle(spkFile.absolutePath)
                check(handle >= 1) { "Failed to open VTL 2.4 live synth $canonicalSpeaker.speaker (handle=$handle)" }
                liveHandles[canonicalSpeaker] = handle
                handle
            }
        }
        return opened to mutex
    }

    suspend fun loadSpeakerMetaJson(speaker: String = "JD2"): String = withContext(Dispatchers.IO) {
        val requested = speaker.trim().ifEmpty { "JD2" }
        metaCache[requested]?.let { return@withContext it }

        val canonical = normalizeSpeakerId(requested)
        val raw = when (canonical) {
            "W02" -> packManager.readBundledAssetText("anatomy/meta_W02.json")
            "M01" -> {
                val jd2 = packManager.readBundledAssetText("anatomy/meta_JD2.json")
                val xmlBytes = packManager.readBundledAssetBytes("anatomy/M01.speaker")
                VtlSpeakerMetaBuilder.buildM01MetaJson(jd2, xmlBytes)
            }
            else -> packManager.readBundledAssetText("anatomy/meta_JD2.json")
        }

        val finalJson = if (!requested.equals(canonical, ignoreCase = true) && canonical != "M01") {
            val obj = json.parseToJsonElement(raw).jsonObject
            buildJsonObject {
                for ((k, v) in obj) {
                    if (k == "speaker") put("speaker", JsonPrimitive(requested)) else put(k, v)
                }
            }.toString()
        } else {
            raw
        }
        metaCache[requested] = finalJson
        finalJson
    }

    internal suspend fun readVisualPoseBankJson(): String = withContext(Dispatchers.IO) {
        packManager.readBundledAssetText("acoustic/ipa-recorded-poses.json")
    }

    suspend fun evalM33Phys(
        m33Phys: FloatArray,
        phoneLabel: String,
        timeSec: Double = 0.0,
        speaker: String = "JD2",
    ): VtlTractFrame2D = withContext(Dispatchers.Default) {
        require(m33Phys.size == M33Contract.M33_WIDTH) {
            "Expected M33 width ${M33Contract.M33_WIDTH}, got ${m33Phys.size}"
        }
        withLockedHandle(speaker, sections = 257) { handle ->
            evalLegacyFrameWithHandle(handle, m33Phys, 0, phoneLabel, timeSec)
        }
    }

    suspend fun evalIpaPose(ipa: String, speaker: String = "JD2"): VtlTractFrame2D =
        withContext(Dispatchers.Default) {
            val label = ipa.trim().ifEmpty { "ə" }
            val norm = poseBank.lookupPoseNorm(label)
            val phys = M33Contract.denormalizeM33(norm)
            withLockedHandle(speaker, sections = 257) { handle ->
                evalLegacyFrameWithHandle(handle, phys, 0, label, 0.0)
            }
        }

    suspend fun evalTrack25fps(
        track50Hz: ArticulatoryTrack50Hz,
        speaker: String = "JD2",
    ): List<VtlTractFrame2D> = withContext(Dispatchers.Default) {
        if (track50Hz.frames <= 0) return@withContext emptyList()
        val out = ArrayList<VtlTractFrame2D>((track50Hz.frames + 1) / 2)
        val spans = track50Hz.phoneSpans
        withLockedHandle(speaker, sections = 257) { handle ->
            var spanIdx = 0
            var i = 0
            while (i < track50Hz.frames) {
                while (spanIdx + 1 < spans.size && spans[spanIdx].endFrame50Hz <= i) {
                    spanIdx++
                }
                val span = spans.getOrNull(spanIdx)
                val label = if (span != null && i in span.startFrame50Hz until span.endFrame50Hz) {
                    span.ipa
                } else {
                    "sil"
                }
                val offset = i * M33Contract.M33_WIDTH
                out.add(
                    evalLegacyFrameWithHandle(
                        handle,
                        track50Hz.m33PhysFlat,
                        offset,
                        label,
                        i / M33Contract.CONTROL_FPS_50HZ,
                    ),
                )
                i += 2
            }
        }
        out
    }

    suspend fun evalFullPoseSnapshot(
        speaker: String = "JD2",
        params19: DoubleArray,
        sectionIndex: Int = 128,
        sections: Int = 257,
        lipWidth: Double = 1.0,
        larynxHeightCm: Double = 0.0,
        manualRoot: Boolean = false,
        tongueShape2: DoubleArray = doubleArrayOf(0.0, 0.0),
        lipShape4: DoubleArray = doubleArrayOf(0.0, 0.0, 0.0, 0.0),
        includeMeshes: Boolean = true,
        includeAllProfiles: Boolean = true,
    ): VtlPoseSnapshot = withContext(Dispatchers.Default) {
        require(params19.size == 19) { "params19 must have 19 controls, got ${params19.size}" }
        require(params19.all { it.isFinite() }) { "params19 must contain finite values" }
        require(sections in VALID_SECTION_COUNTS) { "Unsupported sectionCount=$sections" }
        require(sectionIndex in 0 until sections) { "sectionIndex=$sectionIndex out of range [0, ${sections - 1}]" }
        val t0 = System.nanoTime()
        val requestedSpeaker = speaker.trim().ifEmpty { "JD2" }
        val safeLipWidth = validateRange(lipWidth, 0.55, 1.6, "lipWidth")
        val safeLarynx = validateRange(larynxHeightCm, -1.0, 1.0, "larynxHeightCm")
        val safeTongue4 = validateTongueShape(tongueShape2)
        val safeTongue2 = doubleArrayOf(safeTongue4[0], safeTongue4[1])
        val safeLip4 = validateLipShape(lipShape4)

        val snap = withLockedHandle(requestedSpeaker, sections) { handle ->
            NativeDspBridge.evalVtlSnapshot(
                handle = handle,
                tract19 = params19,
                sectionIndex = sectionIndex,
                larynxOffsetCm = safeLarynx,
                lipWidth = safeLipWidth,
                manualRoot = manualRoot,
                tongueShape2 = safeTongue2,
                lipShape4 = safeLip4,
                includeMeshes = includeMeshes,
                includeAllProfiles = includeAllProfiles,
            )
        }
        val freq = VtlTransferAnalyzer.frequencyAxis(snap.transferDb.size)
        val resonances = VtlTransferAnalyzer.findResonances(snap.transferDb, full = true)
        val (nasalCoupled, antiformants) = VtlTransferAnalyzer.findAntiformants(
            transferDb = snap.transferDb,
            portArea = snap.nasalPortAreaCm2.toDouble(),
            ts3 = snap.limited[18].toDouble(),
        )
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        VtlPoseSnapshot(
            speaker = requestedSpeaker,
            sectionCount = snap.sectionCount,
            sectionIndex = snap.sectionIndex,
            params19 = params19.copyOf(),
            limited19 = snap.limited,
            larynxHeightCm = safeLarynx,
            lipWidth = safeLipWidth,
            manualRoot = manualRoot,
            tongueShape = safeTongue4,
            lipShape = safeLip4,
            uvulaContactLift = snap.uvulaContactLift,
            tongueBladeRib = snap.tongueBladeRib,
            tongueSurfaceRib = snap.tongueSurfaceRib,
            tongueSideRibs = snap.tongueSideRibs,
            tongueFloorRib = snap.tongueFloorRib,
            tubeLengths = snap.tubeLengths,
            tubeAreas = snap.tubeAreas,
            rawTubeAreas = snap.rawTubeAreas,
            nasalLengths = snap.nasalLengths,
            nasalAreas = snap.nasalAreas,
            nasalPortPosCm = snap.nasalPortPosCm,
            nasalPortAreaCm2 = snap.nasalPortAreaCm2,
            oralMinAreaCm2 = snap.oralMinAreaCm2,
            geometryAreaMaxError = snap.geometryAreaMaxError,
            centerline5 = snap.centerline5,
            rawAreas = snap.rawAreas,
            sectionUpper = snap.sectionUpper,
            sectionLower = snap.sectionLower,
            airwaySections = snap.airwaySections,
            contours = snap.contours,
            frequencyHz = freq,
            transferDb = snap.transferDb,
            transferPhase = snap.transferPhase,
            resonancesHz = resonances,
            nasalCoupled = nasalCoupled,
            antiformants = antiformants,
            meshes = snap.meshes,
            computeMs = elapsedMs,
        )
    }

    suspend fun evalBatchContours(
        speaker: String = "JD2",
        frames: List<VtlContourRequest>,
        sections: Int = 65,
        manualRoot: Boolean = false,
    ): List<VtlBatchContourResult> = withContext(Dispatchers.Default) {
        if (frames.isEmpty()) return@withContext emptyList()
        require(sections in VALID_SECTION_COUNTS) { "Unsupported sectionCount=$sections" }
        val validatedFrames = frames.map { req ->
            require(req.params19.size == 19) { "params19 must have 19 controls" }
            require(req.params19.all { it.isFinite() }) { "params19 must contain finite values" }
            val safeLarynx = validateRange(req.larynxHeightCm, -1.0, 1.0, "larynxHeightCm")
            val safeLipWidth = validateRange(req.lipWidth, 0.55, 1.6, "lipWidth")
            val ts4 = validateTongueShape(req.tongueShape2)
            val ls4 = validateLipShape(req.lipShape4)
            arrayOf(req.params19, safeLarynx, safeLipWidth, req.manualRoot ?: manualRoot, doubleArrayOf(ts4[0], ts4[1]), ls4)
        }
        withLockedHandle(speaker, sections) { handle ->
            validatedFrames.map { tuple ->
                val p19 = tuple[0] as DoubleArray
                val safeLarynx = tuple[1] as Double
                val safeLipWidth = tuple[2] as Double
                val frameManualRoot = tuple[3] as Boolean
                val ts2 = tuple[4] as DoubleArray
                val ls4 = tuple[5] as DoubleArray
                val fast = NativeDspBridge.evalVtlFastContour(
                    handle = handle,
                    tract19 = p19,
                    larynxOffsetCm = safeLarynx,
                    lipWidth = safeLipWidth,
                    manualRoot = frameManualRoot,
                    tongueShape2 = ts2,
                    lipShape4 = ls4,
                )
                VtlBatchContourResult(
                    contours = fast.contours,
                    limited = fast.limited,
                    oralMinAreaCm2 = fast.oralMinAreaCm2,
                    nasalPortAreaCm2 = fast.nasalPortAreaCm2,
                    uvulaContactLift = fast.uvulaContactLift,
                    tongueBladeRib = fast.tongueBladeRib,
                    tongueSurfaceRib = fast.tongueSurfaceRib,
                    tongueFloorRib = fast.tongueFloorRib,
                )
            }
        }
    }

    suspend fun livePull(
        speaker: String = "JD2",
        params19: DoubleArray,
        f0Hz: Double = 160.0,
        pressurePa: Double = 800.0,
        glottis8: DoubleArray? = null,
        lipWidth: Double = 1.0,
        larynxHeightCm: Double = 0.0,
        manualRoot: Boolean = false,
        tongueShape: DoubleArray? = null,
        lipShape: DoubleArray? = null,
        blocks: Int = 5,
        reset: Boolean = false,
        peakGain: Boolean = true,
    ): FloatArray = withContext(Dispatchers.Default) {
        require(params19.size == 19) { "params19 must have 19 controls, got ${params19.size}" }
        require(params19.all { it.isFinite() }) { "params19 must contain finite values" }
        require(blocks in 1..12) { "blocks ($blocks) must be in 1..12" }
        val safeF0 = validateRange(f0Hz, 40.0, 600.0, "f0Hz")
        val safePressure = validateRange(pressurePa, 0.0, 1600.0, "pressurePa")
        val safeLipWidth = validateRange(lipWidth, 0.55, 1.6, "lipWidth")
        val safeLarynx = validateRange(larynxHeightCm, -1.0, 1.0, "larynxHeightCm")
        val safeTs = validateTongueShape(tongueShape)
        val safeTs2 = doubleArrayOf(safeTs[0], safeTs[1])
        val safeLs4 = validateLipShape(lipShape)
        val safeGlottis = glottis8?.let { g ->
            require(g.size in 7..8) { "glottis length (${g.size}) must be 7 or 8" }
            DoubleArray(8) { idx ->
                if (idx < g.size) {
                    require(g[idx].isFinite()) { "glottis[$idx] must be finite" }
                    g[idx]
                } else {
                    0.0
                }
            }
        }
        val canonical = normalizeSpeakerId(speaker)
        val (handle, mutex) = ensureLiveHandle(canonical)
        mutex.withLock {
            NativeDspBridge.pullVtlLiveAudio(
                liveHandle = handle,
                tract19 = params19,
                lipWidth = safeLipWidth,
                larynxHeightCm = safeLarynx,
                manualRoot = manualRoot,
                tongueShape2 = safeTs2,
                lipShape4 = safeLs4,
                f0Hz = safeF0,
                pressurePa = safePressure,
                glottis8 = safeGlottis,
                blocks = blocks,
                reset = reset,
                peakGain = peakGain,
            )
        }
    }

    suspend fun extractM27AnimV3(
        speaker: String = "JD2",
        track50Hz: ArticulatoryTrack50Hz,
        fps: Int = 25,
        visualTract19_50hz: Array<FloatArray>? = null,
        visualLarynxHeight50hz: FloatArray? = null,
        visualManualRoot50hz: BooleanArray? = null,
    ): List<M27AnimV3Frame> = withContext(Dispatchers.Default) {
        if (track50Hz.frames <= 0) return@withContext emptyList()
        val targetFps = fps.coerceIn(1, 50)
        val durationSec = track50Hz.frames / M33Contract.CONTROL_FPS_50HZ
        val outFrames = max(1, round(durationSec * targetFps).toInt())
        val useVisualTract = visualTract19_50hz != null && visualTract19_50hz.size == track50Hz.frames
        val useVisualLh = visualLarynxHeight50hz != null && visualLarynxHeight50hz.size == track50Hz.frames
        val useVisualMr = visualManualRoot50hz != null && visualManualRoot50hz.size == track50Hz.frames
        val result = ArrayList<M27AnimV3Frame>(outFrames)
        withLockedHandle(speaker, sections = 257) { handle ->
            for (k in 0 until outFrames) {
                val tSec = k.toDouble() / targetFps.toDouble()
                val idx50 = ((tSec * M33Contract.CONTROL_FPS_50HZ).toInt()).coerceIn(0, track50Hz.frames - 1)
                val base = idx50 * M33Contract.M33_WIDTH
                val visRow = if (useVisualTract) visualTract19_50hz!![idx50] else null
                val tract19 = if (visRow != null && visRow.size >= 19) {
                    DoubleArray(19) { d ->
                        visRow[d].toDouble().coerceIn(
                            VisualTractRetargeter.TRACT19_JD2_MIN[d],
                            VisualTractRetargeter.TRACT19_JD2_MAX[d],
                        )
                    }
                } else {
                    extractTract19(track50Hz.m33PhysFlat, base)
                }
                val larynxOffsetCm = if (useVisualLh) {
                    visualLarynxHeight50hz!![idx50].coerceIn(-1.0f, 1.0f).toDouble()
                } else {
                    track50Hz.m33PhysFlat[base + 19].coerceIn(-1.0f, 1.0f).toDouble()
                }
                val manualRoot = if (useVisualMr) visualManualRoot50hz!![idx50] else false
                val fast = NativeDspBridge.evalVtlFastContour(
                    handle = handle,
                    tract19 = tract19,
                    larynxOffsetCm = larynxOffsetCm,
                    lipWidth = 1.0,
                    manualRoot = manualRoot,
                )

                var totalFloats = 0
            for (c in fast.contours) totalFloats += c.size
            val partSizes = IntArray(fast.contours.size) { idx -> fast.contours[idx].size / 2 }
            val flatPts = FloatArray(totalFloats)
            var pCursor = 0
            for (c in fast.contours) {
                for (v in c) {
                    flatPts[pCursor++] = (round(v * 100f) / 100f)
                }
            }

            fun r2(v: Float): Double = round(v.toDouble() * 100.0) / 100.0
            fun r3(v: Float): Double = round(v.toDouble() * 1000.0) / 1000.0

            val lm8 = DoubleArray(8) { j -> r2(fast.limited[8 + j]) }
            result.add(
                M27AnimV3Frame(
                    t = r3(tSec.toFloat()),
                    pts = flatPts,
                    nasal = r3(fast.nasalPortAreaCm2),
                    ja = r2(fast.limited[3]),
                    jx = r2(fast.limited[2]),
                    lp = r2(fast.limited[4]),
                    ld = r2(fast.limited[5]),
                    vo = r2(fast.limited[7]),
                    lm = lm8,
                    srib = r3(fast.tongueSurfaceRib),
                    brib = r3(fast.tongueBladeRib),
                    frib = fast.tongueFloorRib,
                    f0 = round(track50Hz.f0Hz[idx50].toDouble() * 10.0) / 10.0,
                    xb = r3(track50Hz.m33PhysFlat[base + 21]),
                    xt = r3(track50Hz.m33PhysFlat[base + 22]),
                    ca = r3(track50Hz.m33PhysFlat[base + 23]),
                    lag = r2(track50Hz.m33PhysFlat[base + 24]),
                    ra = r2(track50Hz.m33PhysFlat[base + 25]),
                    ps = r2(track50Hz.m33PhysFlat[base + 28]),
                    fl = round(track50Hz.m33PhysFlat[base + 26].toDouble() * 10.0) / 10.0,
                    shim = round(track50Hz.m33PhysFlat[base + 32].toDouble() * 10.0) / 10.0,
                    voiced = if (track50Hz.voiced[idx50] > 0.5f) 1 else 0,
                prPa = r2(track50Hz.m33PhysFlat[base + 20]),
                partSizes = partSizes,
            ),
        )
        }
        }
        result
    }

    suspend fun closeAsync() {
        val handlePairs: List<Pair<Int, Mutex?>>
        val livePairs: List<Pair<Int, Mutex?>>
        synchronized(closeLock) {
            handlePairs = speakerHandles.entries.map { (_, h) -> h to handleMutexes[h] }
            livePairs = liveHandles.entries.map { (spk, lh) -> lh to liveMutexes[spk] }
            speakerHandles.clear()
            handleMutexes.clear()
            liveHandles.clear()
            liveMutexes.clear()
        }
        poolMutex.withLock {
            for ((h, mtx) in handlePairs) {
                if (h > 0) {
                    if (mtx != null) {
                        mtx.withLock { NativeDspBridge.closeVtlHandle(h) }
                    } else {
                        NativeDspBridge.closeVtlHandle(h)
                    }
                }
            }
            for ((lh, mtx) in livePairs) {
                if (lh > 0) {
                    if (mtx != null) {
                        mtx.withLock { NativeDspBridge.closeVtlLiveHandle(lh) }
                    } else {
                        NativeDspBridge.closeVtlLiveHandle(lh)
                    }
                }
            }
        }
    }

    fun close() {
        val handles: List<Int>
        val liveIds: List<Int>
        synchronized(closeLock) {
            handles = speakerHandles.values.toList()
            liveIds = liveHandles.values.toList()
            speakerHandles.clear()
            handleMutexes.clear()
            liveHandles.clear()
            liveMutexes.clear()
        }
        for (h in handles) {
            if (h > 0) NativeDspBridge.closeVtlHandle(h)
        }
        for (lh in liveIds) {
            if (lh > 0) NativeDspBridge.closeVtlLiveHandle(lh)
        }
    }

    private fun extractTract19(m33Flat: FloatArray, offset: Int): DoubleArray = DoubleArray(19) { k ->
        val srcIdx = M33Contract.M33_TO_VTL19[k]
        m33Flat[offset + srcIdx]
            .coerceIn(M33Contract.M33_MIN[srcIdx], M33Contract.M33_MAX[srcIdx])
            .toDouble()
    }

    private fun evalLegacyFrameWithHandle(
        handle: Int,
        m33Flat: FloatArray,
        offset: Int,
        phoneLabel: String,
        timeSec: Double,
    ): VtlTractFrame2D {
        val tract19 = extractTract19(m33Flat, offset)
        val larynxOffsetCm = m33Flat[offset + 19].coerceIn(-1.0f, 1.0f).toDouble()
        val snap = NativeDspBridge.evalVtlSnapshot(
            handle = handle,
            tract19 = tract19,
            sectionIndex = 128,
            larynxOffsetCm = larynxOffsetCm,
            lipWidth = 1.0,
            manualRoot = false,
            tongueShape2 = null,
            lipShape4 = null,
            includeMeshes = false,
            includeAllProfiles = false,
        )
        val resonances = VtlTransferAnalyzer.findResonances(snap.transferDb, full = false)
        val f1Hz = resonances.getOrElse(0) { 520.0 }.toFloat()
        val f2Hz = resonances.getOrElse(1) { 1480.0 }.toFloat()
        val velumOpen = ((m33Flat[offset + 7] + 0.1f) / 1.6f).coerceIn(0f, 1f)
        return VtlTractFrame2D(
            phoneLabel = phoneLabel,
            f1Hz = f1Hz,
            f2Hz = f2Hz,
            minAreaCm2 = snap.oralMinAreaCm2,
            nasalPortAreaCm2 = snap.nasalPortAreaCm2,
            contours = snap.contours,
            jawAngleDeg = m33Flat[offset + 3].coerceIn(-7.0f, 0.0f),
            jawXCm = m33Flat[offset + 2].coerceIn(-0.5f, 0.0f),
            velumOpen = velumOpen,
            timeSec = timeSec,
        )
    }
}

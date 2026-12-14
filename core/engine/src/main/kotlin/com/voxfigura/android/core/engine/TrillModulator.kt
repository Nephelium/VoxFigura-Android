package com.voxfigura.android.core.engine

import com.voxfigura.android.core.domain.IpaPhonetics32
import com.voxfigura.android.core.domain.M33Contract
import java.text.Normalizer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

data class TrillSpanInput(
    val startSec: Double,
    val endSec: Double,
    val rawIpaOrPlace: String,
)

/**
 * Verbatim Kotlin port of upstream `engine/trills.py` (calibrated 21.5 Hz VTL 2.4 JD2 trill gestures).
 */
object TrillModulator {
    const val TRILL_RATE_HZ: Double = 21.5

    private val TRILL_PLACES: Map<String, String> = mapOf(
        "ʙ" to "bilabial",
        "ʙ̥" to "bilabial",
        "ʙ̊" to "bilabial",
        "r̼" to "linguolabial",
        "r̼̊" to "linguolabial",
        "r̼̥" to "linguolabial",
        "r̪" to "dental",
        "r̪̊" to "dental",
        "r̪̥" to "dental",
        "r" to "alveolar",
        "r̊" to "alveolar",
        "r̥" to "alveolar",
        "r̠" to "postalveolar",
        "r̠̊" to "postalveolar",
        "r̠̥" to "postalveolar",
        "ʀ" to "uvular",
        "ʀ̥" to "uvular",
        "ʀ̊" to "uvular",
    ).entries.associate { (k, v) -> IpaPhonetics32.nfc(k) to v }

    private data class TrillControlOffset(
        val dimM33: Int,
        val dimTract19: Int,
        val opened: Double,
        val closed: Double,
    )

    private val CAL_TRILL_VOICED: Map<String, List<TrillControlOffset>> = mapOf(
        "bilabial" to listOf(TrillControlOffset(5, 5, +0.48, -0.32)),
        "linguolabial" to listOf(TrillControlOffset(11, 11, -1.05, +0.20), TrillControlOffset(5, 5, +0.28, -0.08)),
        "dental" to listOf(TrillControlOffset(11, 11, -0.58, +0.34)),
        "alveolar" to listOf(TrillControlOffset(11, 11, -0.60, +0.34)),
        "postalveolar" to listOf(TrillControlOffset(11, 11, -0.75, +0.18)),
        "uvular" to listOf(
            TrillControlOffset(6, 6, -0.90, 0.00),
            TrillControlOffset(9, 9, -0.15, +0.62),
            TrillControlOffset(15, 17, -0.25, -0.25),
        ),
    )

    private val CAL_TRILL_VOICELESS: Map<String, List<TrillControlOffset>> = mapOf(
        "bilabial" to listOf(TrillControlOffset(5, 5, +0.14, -0.35)),
        "linguolabial" to listOf(TrillControlOffset(11, 11, -1.05, +0.20), TrillControlOffset(5, 5, +0.25, -0.08)),
        "dental" to listOf(TrillControlOffset(11, 11, -0.26, +0.35)),
        "alveolar" to listOf(TrillControlOffset(11, 11, -0.22, +0.35)),
        "postalveolar" to listOf(TrillControlOffset(11, 11, -0.34, +0.20)),
        "uvular" to listOf(
            TrillControlOffset(6, 6, -0.65, 0.00),
            TrillControlOffset(9, 9, +0.18, +0.65),
            TrillControlOffset(15, 17, -0.25, -0.25),
        ),
    )

    private val STRIP_NON_PLACE: Set<Char> =
        "\u0325\u030a\u032c\u0324\u0330\u0329\u032f\u0303ʰʷʲˠˤʼːˑˈˌ".toSet()

    private val NON_TRILL_MODIFIERS: Set<Char> = setOf('\u0306', '\u031e')

    private val TRACT19_MIN = floatArrayOf(
        -0.50f, -6.00f, -0.50f, -7.00f, -1.00f, -2.00f, 0.00f, -0.10f,
        -3.00f, -3.00f, 1.50f, -3.00f, -3.00f, -3.00f, -2.50f, -3.00f, 0.00f, 0.00f, -1.00f,
    )
    private val TRACT19_MAX = floatArrayOf(
        0.50f, -1.50f, 0.00f, 1.00f, 1.00f, 4.00f, 1.00f, 1.00f,
        4.00f, 1.00f, 7.00f, 2.50f, 5.50f, 5.00f, 1.50f, 1.00f, 1.00f, 1.00f, 1.00f,
    )

    fun isVoicelessTrill(symbolOrPlace: String?): Boolean {
        if (symbolOrPlace.isNullOrBlank()) return false
        val nfd = Normalizer.normalize(symbolOrPlace, Normalizer.Form.NFD)
        val low = nfd.lowercase()
        return nfd.contains('\u0325') || nfd.contains('\u030a') ||
            low.contains("voiceless") || low.contains("unvoiced")
    }

    fun resolveTrillPlace(symbolOrPlace: String?): String? {
        if (symbolOrPlace.isNullOrBlank()) return null
        val raw = symbolOrPlace.trim()
        if (raw in CAL_TRILL_VOICED) return raw
        val nfc = IpaPhonetics32.nfc(raw)
        TRILL_PLACES[nfc]?.let { return it }
        val nfd = Normalizer.normalize(raw, Normalizer.Form.NFD)
        if (nfd.any { it in NON_TRILL_MODIFIERS }) return null
        val cleaned = buildString(nfd.length) {
            for (ch in nfd) {
                if (ch !in STRIP_NON_PLACE) append(ch)
            }
        }
        TRILL_PLACES[IpaPhonetics32.nfc(cleaned)]?.let { return it }
        if (nfd.contains('ʙ')) return "bilabial"
        if (nfd.contains('ʀ')) return "uvular"
        if (nfd.contains('r')) {
            return when {
                nfd.contains('\u033c') -> "linguolabial"
                nfd.contains('\u032a') -> "dental"
                nfd.contains('\u0320') -> "postalveolar"
                else -> "alveolar"
            }
        }
        return null
    }

    fun applyTrillToM3350Hz(
        m33PhysFlat: FloatArray,
        nFrames: Int,
        spans: List<TrillSpanInput>,
        stepHz: Double = 50.0,
        modulateAerodynamics50Hz: Boolean = true,
    ) {
        if (spans.isEmpty() || nFrames <= 0 || m33PhysFlat.size < nFrames * 33) return
        val effRate = if (stepHz <= 60.0) min(TRILL_RATE_HZ, 22.5) else TRILL_RATE_HZ
        val phaseOffset = if (stepHz <= 60.0) 0.35 else 0.0

        for (sp in spans) {
            val place = resolveTrillPlace(sp.rawIpaOrPlace) ?: continue
            if (sp.endSec <= sp.startSec) continue
            val cal = if (isVoicelessTrill(sp.rawIpaOrPlace)) {
                CAL_TRILL_VOICELESS[place]
            } else {
                CAL_TRILL_VOICED[place]
            } ?: continue

            for (t in 0 until nFrames) {
                val timeSec = (t + 0.5) / stepHz
                if (timeSec < sp.startSec || timeSec >= sp.endSec) continue
                val local = timeSec - sp.startSec
                val rem = sp.endSec - timeSec
                val u = min(1.0, max(0.0, min(local / 0.010, rem / 0.010)))
                val weight = min(1.0, u * u * (3.0 - 2.0 * u))
                val closure = 0.5 - 0.5 * cos(2.0 * PI * effRate * local + phaseOffset)
                val base = t * 33
                for (ctl in cal) {
                    val delta = ctl.opened + (ctl.closed - ctl.opened) * closure
                    val d = ctl.dimM33
                    m33PhysFlat[base + d] = (m33PhysFlat[base + d] + weight * delta)
                        .toFloat()
                        .coerceIn(M33Contract.M33_MIN[d], M33Contract.M33_MAX[d])
                }
                if (modulateAerodynamics50Hz) {
                    val prScale = 1.0 - weight * (0.28 * closure - 0.06 * (1.0 - closure))
                    m33PhysFlat[base + 20] = (m33PhysFlat[base + 20] * prScale).toFloat().coerceIn(0f, 1600f)
                }
            }
        }
    }

    fun applyTrillToTract19(
        tractFrames19: List<FloatArray>,
        spans: List<TrillSpanInput>,
        stepHz: Double,
    ): List<FloatArray> {
        if (spans.isEmpty() || tractFrames19.isEmpty() || stepHz < 200.0) return tractFrames19
        val out = List(tractFrames19.size) { idx -> tractFrames19[idx].copyOf() }
        val effRate = if (stepHz <= 60.0) min(TRILL_RATE_HZ, 0.44 * stepHz) else TRILL_RATE_HZ
        val phaseOffset = if (stepHz <= 60.0) 0.35 else 0.0

        for (sp in spans) {
            val place = resolveTrillPlace(sp.rawIpaOrPlace) ?: continue
            if (sp.endSec <= sp.startSec) continue
            val cal = if (isVoicelessTrill(sp.rawIpaOrPlace)) {
                CAL_TRILL_VOICELESS[place]
            } else {
                CAL_TRILL_VOICED[place]
            } ?: continue

            for (i in out.indices) {
                val timeSec = (i + 0.5) / stepHz
                if (timeSec < sp.startSec || timeSec >= sp.endSec) continue
                val local = timeSec - sp.startSec
                val rem = sp.endSec - timeSec
                val u = min(1.0, max(0.0, min(local / 0.010, rem / 0.010)))
                val weight = min(1.0, u * u * (3.0 - 2.0 * u))
                val closure = 0.5 - 0.5 * cos(2.0 * PI * effRate * local + phaseOffset)
                val row = out[i]
                for (ctl in cal) {
                    val d = ctl.dimTract19
                    if (d in row.indices) {
                        val delta = ctl.opened + (ctl.closed - ctl.opened) * closure
                        row[d] = (row[d] + weight * delta).toFloat().coerceIn(TRACT19_MIN[d], TRACT19_MAX[d])
                    }
                }
            }
        }
        return out
    }
}

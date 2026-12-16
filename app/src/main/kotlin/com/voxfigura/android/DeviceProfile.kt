package com.voxfigura.android

import android.content.Context
import android.content.pm.ActivityInfo
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

enum class FormFactor(val wire: String) {
    PHONE("phone"),
    TABLET("tablet"),
}

enum class OrientationMode(val wire: String) {
    AUTO("auto"),
    PORTRAIT("portrait"),
    LANDSCAPE("landscape"),
    ;

    companion object {
        fun fromWire(raw: String?): OrientationMode =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class PhoneSizeTier(val wire: String) {
    COMPACT("compact"),
    STANDARD("standard"),
    LARGE("large"),
}

data class DeviceProfile(
    val formFactor: FormFactor,
    val smallestWidthDp: Int,
    val windowWidthDp: Int,
    val windowHeightDp: Int,
    val orientation: String,
    val sizeTier: PhoneSizeTier,
    val defaultOrientation: OrientationMode,
    val tempOrientation: String?,
    val safeTopDp: Float,
    val safeBottomDp: Float,
    val safeLeftDp: Float,
    val safeRightDp: Float,
    val imeBottomDp: Float,
    val imeOpen: Boolean = imeBottomDp > 0f,
) {
    fun toJson(): String {
        fun r1(v: Float): Double = round(v.toDouble() * 10.0) / 10.0
        return buildJsonObject {
            put("formFactor", JsonPrimitive(formFactor.wire))
            put("smallestWidthDp", JsonPrimitive(smallestWidthDp))
            put("windowWidthDp", JsonPrimitive(windowWidthDp))
            put("windowHeightDp", JsonPrimitive(windowHeightDp))
            put("orientation", JsonPrimitive(orientation))
            put("sizeTier", JsonPrimitive(sizeTier.wire))
            put("defaultOrientation", JsonPrimitive(defaultOrientation.wire))
            put("tempOrientation", tempOrientation?.let { JsonPrimitive(it) } ?: JsonNull)
            put("safeTopDp", JsonPrimitive(r1(safeTopDp)))
            put("safeBottomDp", JsonPrimitive(r1(safeBottomDp)))
            put("safeLeftDp", JsonPrimitive(r1(safeLeftDp)))
            put("safeRightDp", JsonPrimitive(r1(safeRightDp)))
            put("imeBottomDp", JsonPrimitive(r1(imeBottomDp)))
            put("imeOpen", JsonPrimitive(imeOpen))
        }.toString()
    }
}

object DeviceProfileCalculator {
    fun compute(
        smallestWidthDp: Int,
        windowWidthDp: Int,
        windowHeightDp: Int,
        defaultOrientation: OrientationMode,
        tempOrientation: String?,
        safeTopDp: Float = 0f,
        safeBottomDp: Float = 0f,
        safeLeftDp: Float = 0f,
        safeRightDp: Float = 0f,
        imeBottomDp: Float = 0f,
        imeOpen: Boolean = imeBottomDp > 0f,
        unshrunkHeightDp: Int = windowHeightDp,
    ): DeviceProfile {
        val formFactor = if (smallestWidthDp >= 600) FormFactor.TABLET else FormFactor.PHONE
        val safeW = windowWidthDp.coerceAtLeast(1)
        val safeH = windowHeightDp.coerceAtLeast(1)
        val layoutH = max(safeH, unshrunkHeightDp.coerceAtLeast(1))
        val orientation = if (safeW >= layoutH) "landscape" else "portrait"
        val shortEdge = min(safeW, layoutH)
        val tier = when {
            shortEdge <= 375 -> PhoneSizeTier.COMPACT
            shortEdge <= 420 -> PhoneSizeTier.STANDARD
            else -> PhoneSizeTier.LARGE
        }
        val cleanTemp = tempOrientation?.trim()?.lowercase()?.takeIf { it == "portrait" || it == "landscape" }
        val cleanImeBottom = imeBottomDp.coerceAtLeast(0f)
        return DeviceProfile(
            formFactor = formFactor,
            smallestWidthDp = smallestWidthDp,
            windowWidthDp = safeW,
            windowHeightDp = safeH,
            orientation = orientation,
            sizeTier = tier,
            defaultOrientation = defaultOrientation,
            tempOrientation = cleanTemp,
            safeTopDp = safeTopDp.coerceAtLeast(0f),
            safeBottomDp = safeBottomDp.coerceAtLeast(0f),
            safeLeftDp = safeLeftDp.coerceAtLeast(0f),
            safeRightDp = safeRightDp.coerceAtLeast(0f),
            imeBottomDp = cleanImeBottom,
            imeOpen = imeOpen || cleanImeBottom > 0f,
        )
    }

    fun resolveRequestedOrientation(
        defaultOrientation: OrientationMode,
        tempOrientation: String?,
    ): Int {
        val cleanTemp = tempOrientation?.trim()?.lowercase()?.takeIf { it == "portrait" || it == "landscape" }
        return when (cleanTemp ?: defaultOrientation.wire) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        }
    }
}

class OrientationPrefsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): OrientationMode =
        OrientationMode.fromWire(prefs.getString(KEY_DEFAULT_ORIENTATION, OrientationMode.AUTO.wire))

    fun save(mode: OrientationMode) {
        prefs.edit().putString(KEY_DEFAULT_ORIENTATION, mode.wire).apply()
    }

    private companion object {
        const val PREFS_NAME = "vf_ui_prefs"
        const val KEY_DEFAULT_ORIENTATION = "default_orientation_mode"
    }
}

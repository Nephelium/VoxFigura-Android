package com.voxfigura.android

import android.content.pm.ActivityInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceProfileTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `tablet landscape and portrait stay in tablet form factor`() {
        val ls = DeviceProfileCalculator.compute(
            smallestWidthDp = 800,
            windowWidthDp = 1280,
            windowHeightDp = 800,
            defaultOrientation = OrientationMode.AUTO,
            tempOrientation = null,
        )
        assertEquals(FormFactor.TABLET, ls.formFactor)
        assertEquals("landscape", ls.orientation)

        val pt = DeviceProfileCalculator.compute(
            smallestWidthDp = 600,
            windowWidthDp = 600,
            windowHeightDp = 960,
            defaultOrientation = OrientationMode.AUTO,
            tempOrientation = null,
        )
        assertEquals(FormFactor.TABLET, pt.formFactor)
        assertEquals("portrait", pt.orientation)
    }

    @Test
    fun `phone size tiers map compact standard and large accurately in both orientations`() {
        val compactP = DeviceProfileCalculator.compute(360, 360, 800, OrientationMode.PORTRAIT, null)
        assertEquals(FormFactor.PHONE, compactP.formFactor)
        assertEquals(PhoneSizeTier.COMPACT, compactP.sizeTier)
        assertEquals("portrait", compactP.orientation)

        val compactL = DeviceProfileCalculator.compute(360, 800, 360, OrientationMode.AUTO, null)
        assertEquals(PhoneSizeTier.COMPACT, compactL.sizeTier)
        assertEquals("landscape", compactL.orientation)

        val standardP = DeviceProfileCalculator.compute(390, 390, 844, OrientationMode.AUTO, null)
        assertEquals(PhoneSizeTier.STANDARD, standardP.sizeTier)

        val standardL = DeviceProfileCalculator.compute(412, 915, 412, OrientationMode.LANDSCAPE, null)
        assertEquals(PhoneSizeTier.STANDARD, standardL.sizeTier)
        assertEquals("landscape", standardL.orientation)

        val largeP = DeviceProfileCalculator.compute(430, 430, 932, OrientationMode.AUTO, null)
        assertEquals(PhoneSizeTier.LARGE, largeP.sizeTier)

        val largeL = DeviceProfileCalculator.compute(430, 932, 430, OrientationMode.AUTO, null)
        assertEquals(PhoneSizeTier.LARGE, largeL.sizeTier)
        assertEquals("landscape", largeL.orientation)
    }

    @Test
    fun `tempOrientation overrides requestedOrientation without changing default and serializes cleanly`() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_FULL_USER,
            DeviceProfileCalculator.resolveRequestedOrientation(OrientationMode.AUTO, null),
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,
            DeviceProfileCalculator.resolveRequestedOrientation(OrientationMode.PORTRAIT, null),
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE,
            DeviceProfileCalculator.resolveRequestedOrientation(OrientationMode.PORTRAIT, "landscape"),
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,
            DeviceProfileCalculator.resolveRequestedOrientation(OrientationMode.LANDSCAPE, "portrait"),
        )

        val profile = DeviceProfileCalculator.compute(
            smallestWidthDp = 390,
            windowWidthDp = 390,
            windowHeightDp = 844,
            defaultOrientation = OrientationMode.PORTRAIT,
            tempOrientation = null,
            safeTopDp = 24.5f,
            imeBottomDp = 280.0f,
        )
        val parsed = json.parseToJsonElement(profile.toJson()).jsonObject
        assertEquals("phone", parsed["formFactor"]?.jsonPrimitive?.content)
        assertEquals("standard", parsed["sizeTier"]?.jsonPrimitive?.content)
        assertEquals("portrait", parsed["defaultOrientation"]?.jsonPrimitive?.content)
        assertNull(parsed["tempOrientation"]?.let { if (it.toString() == "null") null else it })
    }

    @Test
    fun `soft keyboard shrink preserves portrait orientation and serializes imeOpen`() {
        val profile = DeviceProfileCalculator.compute(
            smallestWidthDp = 390,
            windowWidthDp = 390,
            windowHeightDp = 360,
            defaultOrientation = OrientationMode.PORTRAIT,
            tempOrientation = null,
            safeBottomDp = 24f,
            imeBottomDp = 310f,
            imeOpen = true,
            unshrunkHeightDp = 844,
        )
        assertEquals(FormFactor.PHONE, profile.formFactor)
        assertEquals("portrait", profile.orientation)
        assertEquals(PhoneSizeTier.STANDARD, profile.sizeTier)
        assertEquals(true, profile.imeOpen)

        val parsed = json.parseToJsonElement(profile.toJson()).jsonObject
        assertEquals("portrait", parsed["orientation"]?.jsonPrimitive?.content)
        assertEquals("true", parsed["imeOpen"]?.jsonPrimitive?.content)
        assertEquals("310.0", parsed["imeBottomDp"]?.jsonPrimitive?.content)
    }
}

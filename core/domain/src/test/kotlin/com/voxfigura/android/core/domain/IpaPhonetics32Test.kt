package com.voxfigura.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IpaPhonetics32Test {

    @Test
    fun canonicalizationAndVoicingCounterpartsMatchUpstream() {
        assertEquals("a\u0308", IpaPhonetics32.canonicalizeIpaInput(" ä "))
        assertEquals("t", IpaPhonetics32.resolveVoicingCounterpart("d\u0325"))
        assertEquals("d", IpaPhonetics32.resolveVoicingCounterpart("t\u032c"))
        assertEquals("m\u0325", IpaPhonetics32.resolveVoicingCounterpart("m\u0325"))
        assertEquals("k", IpaPhonetics32.resolveVoicingCounterpart("g\u0325"))
        assertTrue(IpaPhonetics32.canonicalizeIpaInput("ç").startsWith("ç"))
    }

    @Test
    fun core32DimVectorsMatchRepresentativeIpaSymbols() {
        val (a, aOk) = IpaPhonetics32.ipaToPhonFeatures32Checked("a")
        assertTrue(aOk)
        assertEquals(1f, a[1], 1e-5f)
        assertEquals(0.05f, a[20], 1e-5f)
        assertEquals(0.25f, a[21], 1e-5f)

        val (i, _) = IpaPhonetics32.ipaToPhonFeatures32Checked("i")
        assertEquals(1f, i[20], 1e-5f)
        assertEquals(0f, i[21], 1e-5f)

        val (u, _) = IpaPhonetics32.ipaToPhonFeatures32Checked("u")
        assertEquals(1f, u[19], 1e-5f)
        assertEquals(1f, u[20], 1e-5f)
        assertEquals(1f, u[21], 1e-5f)

        val (ph, _) = IpaPhonetics32.ipaToPhonFeatures32Checked("pʰ")
        assertEquals(1f, ph[2], 1e-5f)
        assertEquals(1f, ph[3], 1e-5f)
        assertEquals(1f, ph[10], 1e-5f)
        assertEquals(0f, ph[17], 1e-5f)
        assertEquals(1f, ph[18], 1e-5f)

        val (tch, _) = IpaPhonetics32.ipaToPhonFeatures32Checked("t\u0361ɕʰ")
        assertEquals(1f, tch[12], 1e-5f)
        assertEquals(1f, tch[18], 1e-5f)
        assertEquals(1f, tch[23], 1e-5f)

        val (rSyl, rOk) = IpaPhonetics32.ipaToPhonFeatures32Checked("ɹ̩")
        assertTrue(rOk)
        assertEquals(1f, rSyl[26], 1e-5f)

        val (gl, _) = IpaPhonetics32.ipaToPhonFeatures32Checked("ʔ")
        assertEquals(1f, gl[29], 1e-5f)

        val (imp, _) = IpaPhonetics32.ipaToPhonFeatures32Checked("ɓ")
        assertEquals(-1f, imp[30], 1e-5f)

        val (clk, _) = IpaPhonetics32.ipaToPhonFeatures32Checked("ʘ")
        assertEquals(1f, clk[31], 1e-5f)

        assertTrue(IpaPhonetics32.isIpaVoiced("a"))
        assertTrue(IpaPhonetics32.isIpaVoiced("b\u02b1"))
        assertFalse(IpaPhonetics32.isIpaVoiced("k\u0348"))
        assertTrue(IpaPhonetics32.isIpaStopOrAffricate("t\u031a"))
        assertEquals(1f, IpaPhonetics32.ipaToPhonFeatures32("t\u031a")[27], 1e-5f)
        assertTrue(IpaPhonetics32.hasActiveCreakyDiacritic("a\u0330"))
    }

    @Test
    fun allFifteenVoqsMorphProfilesArePresent() {
        assertEquals(15, VoqsPresetId.entries.size)
        for (preset in VoqsPresetId.entries) {
            val profile = VOQS_MORPH_PROFILES[preset]
            assertTrue("Missing profile for $preset", profile != null)
            assertEquals(14, profile!!.fallbackSource14Pa.size)
        }
    }

    @Test
    fun affricateCanonicalizationUnifiesVariantsAndPreservesNonAffricates() {
        val groups = listOf(
            "dʑ" to listOf("dʑ", "d\u0361ʑ", "d\u035Cʑ", "ʥ", "ȡʑ", "ȡ\u0361ʑ", "d\u0320ʑ", "ɟ\u031fʑ"),
            "tɕ" to listOf("tɕ", "t\u0361ɕ", "t\u035Cɕ", "ʨ", "ȶɕ", "ȶ\u0361ɕ", "t\u0320ɕ", "c\u031fɕ"),
            "tʂ" to listOf("tʂ", "t\u0361ʂ", "ꭧ", "ʈʂ", "ʈ\u0361ʂ", "t\u0320ʂ"),
            "tʂʰ" to listOf("tʂʰ", "t\u0361ʂʰ", "ʈʂʰ"),
            "dʐ" to listOf("dʐ", "d\u0361ʐ", "ꭦ", "ɖʐ", "ɖ\u0361ʐ"),
            "tʃ" to listOf("tʃ", "t\u0361ʃ", "ʧ"),
            "dʒ" to listOf("dʒ", "d\u0361ʒ", "ʤ"),
            "ts" to listOf("ts", "t\u0361s", "ʦ"),
            "dz" to listOf("dz", "d\u0361z", "ʣ"),
            "pf" to listOf("pf", "p\u0361f", "p\u032a\u0361f"),
            "b\u032av" to listOf("b\u032av", "bv", "b\u0361v"),
            "t\u032aθ" to listOf("t\u032aθ", "t\u0361θ", "tθ"),
            "d\u032að" to listOf("d\u032að", "d\u0361ð", "dð"),
            "tɬ" to listOf("tɬ", "t\u0361ɬ"),
            "dɮ" to listOf("dɮ", "d\u0361ɮ"),
            "kx" to listOf("kx", "k\u0361x"),
            "qχ" to listOf("qχ", "q\u0361χ"),
            "ʈꞎ" to listOf("ʈꞎ", "ʈ\u0361ꞎ", "tꞎ"),
            "ɖ\uD837\uDF05" to listOf("ɖ\uD837\uDF05", "ɖ\u0361\uD837\uDF05", "d\uD837\uDF05"),
        )
        for ((expectedCanon, variants) in groups) {
            val expNfc = IpaPhonetics32.nfc(expectedCanon)
            val expFeat = IpaPhonetics32.ipaToPhonFeatures32(expNfc)
            for (v in variants) {
                val actual = IpaPhonetics32.canonicalizeAffricateIpa(v)
                assertEquals("Canonical mismatch for variant '$v'", expNfc, IpaPhonetics32.nfc(actual))
                val actualFeat = IpaPhonetics32.ipaToPhonFeatures32(v)
                for (k in expFeat.indices) {
                    assertEquals("Feature[$k] mismatch for '$v' vs '$expNfc'", expFeat[k], actualFeat[k], 1e-5f)
                }
            }
        }

        // Diacriticized tie-bar affricates
        assertEquals(IpaPhonetics32.canonicalizeAffricateIpa("dʑʷ"), IpaPhonetics32.canonicalizeAffricateIpa("d\u0361ʑʷ"))
        assertEquals(IpaPhonetics32.canonicalizeAffricateIpa("tɕʰ"), IpaPhonetics32.canonicalizeAffricateIpa("t\u0361ɕʰ"))
        assertEquals(IpaPhonetics32.canonicalizeAffricateIpa("tʂʷ"), IpaPhonetics32.canonicalizeAffricateIpa("t\u0361ʂʷ"))

        // Non-affricate coarticulated stops must preserve tie bars
        assertEquals("k\u0361p", IpaPhonetics32.canonicalizeAffricateIpa("k\u0361p"))
        assertEquals("ɡ\u0361b", IpaPhonetics32.canonicalizeAffricateIpa("ɡ\u0361b"))

        // Opposite ATR/RTR tongue-root modifiers must not merge across tie bar
        assertEquals("t\u0318\u0361s\u0319", IpaPhonetics32.canonicalizeAffricateIpa("t\u0318\u0361s\u0319"))
        assertEquals("t\u0319\u0361s\u0318", IpaPhonetics32.canonicalizeAffricateIpa("t\u0319\u0361s\u0318"))
    }

    @Test
    fun diacriticsParityRulesMatchUpstreamAudit5d6d64b4() {
        // 1. Spacing rounding direction (U+02D2 = more rounded, U+02D3 = less rounded)
        assertEquals("ɔ\u0339", IpaPhonetics32.canonicalizeIpaInput("ɔ˒"))
        assertEquals("ɔ\u031c", IpaPhonetics32.canonicalizeIpaInput("ɔ˓"))

        // 2. Nasalized vowels must NOT set manner_nasal (no alveolar [n] closure)
        assertEquals(0f, IpaPhonetics32.ipaToPhonFeatures32("ã")[13], 1e-6f)
        assertEquals(0f, IpaPhonetics32.ipaToPhonFeatures32("õ")[13], 1e-6f)
        assertEquals(0f, IpaPhonetics32.ipaToPhonFeatures32("a\u0303")[13], 1e-6f)

        // 3. Ignored diacritic gating & apical s vs retroflex sh
        assertEquals(0f, IpaPhonetics32.ipaToPhonFeatures32("pˡ")[14], 1e-6f)
        val baseP = IpaPhonetics32.ipaToPhonFeatures32("p")
        val breathyP = IpaPhonetics32.ipaToPhonFeatures32("p̤")
        for (i in baseP.indices) assertEquals(baseP[i], breathyP[i], 1e-6f)
        assertEquals("t̬͈", IpaPhonetics32.resolveVoicingCounterpart("t̬͈"))
        assertEquals(0f, IpaPhonetics32.ipaToPhonFeatures32("s̺")[6], 1e-6f)
        assertTrue(IpaPhonetics32.ipaToPhonFeatures32("ʃ̺")[6] >= 0.9f)
        assertEquals(IpaPhonetics32.ipaToPhonFeatures32("i")[19], IpaPhonetics32.ipaToPhonFeatures32("iʷ̜")[19], 1e-6f)

        // 4. Phonation diacritic detection & key cleaning / recompose sets
        assertTrue(!IpaPhonetics32.hasPhonationDiacritics("t̬͈"))
        assertTrue(!IpaPhonetics32.hasPhonationDiacritics("p̚"))
        assertTrue(IpaPhonetics32.hasPhonationDiacritics("a̰"))
        assertTrue(IpaPhonetics32.hasPhonationDiacritics("bʰ"))
        assertTrue(IpaPhonetics32.hasPhonationDiacritics("pʼ"))
        assertEquals("a", IpaPhonetics32.cleanM33LookupKey("a\u0306"))
        assertEquals("e\u031e", java.text.Normalizer.normalize(IpaPhonetics32.cleanM33LookupKey("e˕"), java.text.Normalizer.Form.NFD))
        assertEquals("i", IpaPhonetics32.stripIgnoredDiacriticsNfc("iʷ̜", IpaPhonetics32.computeIgnoredDiacritics("iʷ̜")))
        assertTrue("χ" in IpaPhonetics32.FORCE_REF_USE_CANONICAL_POSE)
        assertTrue(IpaPhonetics32.needsM33RecomposePin("õ"))
        assertTrue(IpaPhonetics32.needsM33RecomposePin("m̊"))
        assertTrue(!IpaPhonetics32.needsM33RecomposePin("a"))

        // 5. Physical bounds & VS/TS2 directions + NFC organ mask
        val neutral = M33Contract.M33_NEUTRAL.copyOf()
        val dNasal = IpaPhonetics32.applyDiacriticsToPhys33(neutral, "dⁿ")
        assertTrue("Expected dⁿ VS >= 0.85, got ${dNasal[6]}", dNasal[6] >= 0.85f)
        assertTrue("Expected dⁿ VO >= 0.55, got ${dNasal[7]}", dNasal[7] >= 0.55f)
        val tLat = IpaPhonetics32.applyDiacriticsToPhys33(neutral, "tˡ")
        assertTrue("Expected tˡ TS2 >= 0.0, got ${tLat[15]}", tLat[15] >= 0.0f)

        val maskA = IpaPhonetics32.computeM33OrganMask20("ã")
        assertTrue("Expected NFC ã velum mask VO=1.0, VS>=0.85", maskA[7] >= 0.99f && maskA[6] >= 0.84f)

        // 6. U+1DA8 palatal modifier ᶨ parity & exact \u0348 conflict set
        val palSuper = IpaPhonetics32.applyDiacriticsToPhys33(neutral, "tᶨ")
        val palStd = IpaPhonetics32.applyDiacriticsToPhys33(neutral, "tʲ")
        for (i in palSuper.indices) {
            assertEquals("Dimension $i mismatch between tᶨ and tʲ", palStd[i], palSuper[i], 1e-6f)
        }
        val ignFortisVoiced = IpaPhonetics32.computeIgnoredDiacritics("t̬͈")
        assertTrue('\u0348' in ignFortisVoiced && '\u032c' in ignFortisVoiced)
        assertTrue('ʰ' !in ignFortisVoiced && 'ʱ' !in ignFortisVoiced)
    }

    @Test
    fun combiningAndSuprasegmentalToneMarksDoNotDegradeIpaLookupOrFeatures() {
        val toneMarks = listOf(
            "\u0300", "\u0301", "\u0302", "\u0304", "\u030b", "\u030c", "\u030f",
            "\u1dc4", "\u1dc5", "\u1dc6", "\u1dc7", "\u1dc8", "\u1dc9",
            "˥", "˦", "˧", "˨", "˩", "꜒", "꜓", "꜔", "꜕", "꜖",
            "⁰", "¹", "²", "³", "⁴", "⁵", "ꜛ", "ꜜ", "↗", "↘",
        )
        for (base in listOf("a", "i", "u", "ã", "ç")) {
            val (baseFeat, baseOk) = IpaPhonetics32.ipaToPhonFeatures32Checked(base)
            assertTrue("Expected $base to match", baseOk)
            val baseCanonLookup = IpaPhonetics32.canonicalizeIpaLookup(base)
            val baseCleanKey = IpaPhonetics32.cleanM33LookupKey(base)
            for (tm in toneMarks) {
                val marked = base + tm
                assertEquals("stripIpaToneMarks failed for '$marked'", IpaPhonetics32.nfc(base), IpaPhonetics32.stripIpaToneMarks(marked))
                assertEquals("canonicalizeIpaLookup failed for '$marked'", baseCanonLookup, IpaPhonetics32.canonicalizeIpaLookup(marked))
                assertEquals("cleanM33LookupKey failed for '$marked'", baseCleanKey, IpaPhonetics32.cleanM33LookupKey(marked))
                val (markedFeat, markedOk) = IpaPhonetics32.ipaToPhonFeatures32Checked(marked)
                assertTrue("Expected '$marked' to match without schwa fallback", markedOk)
                for (k in baseFeat.indices) {
                    assertEquals("Feature[$k] mismatch for '$marked' vs '$base'", baseFeat[k], markedFeat[k], 1e-6f)
                }
            }
        }
        assertEquals("ç", IpaPhonetics32.canonicalizeIpaLookup("ç\u0301"))
        assertEquals("ç", IpaPhonetics32.canonicalizeIpaLookup("ç\u1dc8"))
        assertEquals("a", IpaPhonetics32.cleanM33LookupKey("a\u1dc4"))

        // Repeated aspiration markers fold cleanly to single aspiration for canonical lookup
        assertEquals("pʰ", IpaPhonetics32.canonicalizeIpaLookup("pʰʰ"))
        assertEquals("tɕʰ", IpaPhonetics32.canonicalizeIpaLookup("t\u0361ɕʰʰ"))
        assertEquals("sʰ", IpaPhonetics32.canonicalizeIpaLookup("sʰʰ"))
        assertEquals("bʱ", IpaPhonetics32.canonicalizeIpaLookup("bʱʱ"))
    }

    @Test
    fun labiodentalSuperscriptErhuaFuFeaturesMatchUpstream() {
        val baseFeat = IpaPhonetics32.ipaToPhonFeatures32("ʊ˞")
        val broadFu = IpaPhonetics32.ipaToPhonFeatures32("ʊ˞ᶹ")
        val narrowFu = IpaPhonetics32.ipaToPhonFeatures32("ʊ̜˞ᶹ")
        assertTrue("Expected broad ʊ˞ᶹ feature[6] >= 0.8, got ${broadFu[6]}", broadFu[6] >= 0.8f)
        assertTrue("Expected narrow ʊ̜˞ᶹ feature[6] >= 0.8, got ${narrowFu[6]}", narrowFu[6] >= 0.8f)
        assertTrue("Expected broad ʊ˞ᶹ feature[20] > 0.5, got ${broadFu[20]}", broadFu[20] > 0.5f)
        assertEquals(baseFeat[21], broadFu[21], 1e-4f)
    }

    @Test
    fun fricativizedVowelsDoublyArticulatedAndBreathyNasalRulesMatchUpstream() {
        val fvTie = IpaPhonetics32.parseFricativizedVowel("i\u0361ʝ")
        assertTrue(fvTie != null)
        assertEquals("i", fvTie!!.vowelPart)
        assertEquals("ʝ", fvTie.fricativePart)
        assertEquals(0.48f, fvTie.fricWeight, 1e-6f)

        val fvSup1 = IpaPhonetics32.parseFricativizedVowel("iᶽ")
        assertTrue(fvSup1 != null)
        assertEquals("i", fvSup1!!.vowelPart)
        assertEquals("ʑ", fvSup1.fricativePart)
        assertEquals(0.40f, fvSup1.fricWeight, 1e-6f)

        val fvSup2 = IpaPhonetics32.parseFricativizedVowel("uᵛ")
        assertTrue(fvSup2 != null)
        assertEquals("u", fvSup2!!.vowelPart)
        assertEquals("v", fvSup2.fricativePart)
        assertEquals(0.40f, fvSup2.fricWeight, 1e-6f)

        assertTrue(IpaPhonetics32.parseFricativizedVowel("tᶨ") == null)

        val (fvFeat, fvOk) = IpaPhonetics32.ipaToPhonFeatures32Checked("iᶽ")
        assertTrue(fvOk)
        assertEquals(1f, fvFeat[1], 1e-5f) // is_vowel
        assertTrue("Expected manner_fric >= 0.45, got ${fvFeat[11]}", fvFeat[11] >= 0.45f)
        assertTrue("Expected manner_sibilant >= 0.55, got ${fvFeat[23]}", fvFeat[23] >= 0.55f)
        assertTrue("Expected place_palatal >= 0.65, got ${fvFeat[7]}", fvFeat[7] >= 0.65f)

        val fvMask = IpaPhonetics32.computeM33OrganMask20("iᶽ")
        assertTrue("Expected iᶽ palatal/tongue-blade mask >= 0.70", fvMask[8] >= 0.70f && fvMask[12] >= 0.70f)
        val kpMask = IpaPhonetics32.computeM33OrganMask20("k\u0361p")
        val kMask = IpaPhonetics32.computeM33OrganMask20("k")
        val pMask = IpaPhonetics32.computeM33OrganMask20("p")
        assertTrue(
            "Expected k͡p mask to cover both labial closure (LD) and velar body (TCX/TCY)",
            kpMask[5] >= 0.95f && kpMask[8] >= 0.95f && kpMask[9] >= 0.95f,
        )
        for (idx in 0 until 20) {
            assertEquals("Expected k͡p organ mask[$idx] == max(k, p)", maxOf(kMask[idx], pMask[idx]), kpMask[idx], 1e-6f)
        }

        assertTrue("χ" in IpaPhonetics32.FORCE_REF_USE_CANONICAL_POSE)
        assertTrue("cʰ" in IpaPhonetics32.FORCE_REF_USE_CANONICAL_POSE)
        assertFalse("q" in IpaPhonetics32.COLLISION_FORCE_REF_DYN)
        assertFalse("c" in IpaPhonetics32.COLLISION_FORCE_REF_DYN)
        assertFalse("m\u0325" in IpaPhonetics32.COLLISION_FORCE_REF_DYN)

        val neutral = M33Contract.M33_NEUTRAL.copyOf()
        val breathyO = IpaPhonetics32.applyDiacriticsToPhys33(neutral, "o\u0324")
        assertTrue("Expected rounded breathy o̤ PR >= 1060, got ${breathyO[20]}", breathyO[20] >= 1060f)
        assertTrue("Expected rounded breathy o̤ CA >= 0.095, got ${breathyO[23]}", breathyO[23] >= 0.095f)
        assertTrue("Expected rounded breathy o̤ RA <= 0.36, got ${breathyO[25]}", breathyO[25] <= 0.36f)
        assertTrue("Expected rounded breathy o̤ ASP_G >= 0.68, got ${breathyO[30]}", breathyO[30] >= 0.68f)

        val voicelessM = IpaPhonetics32.applyDiacriticsToPhys33(neutral, "m\u0325")
        assertTrue("Expected voiceless nasal m̥ VS >= 0.82, got ${voicelessM[6]}", voicelessM[6] >= 0.82f)
        assertTrue("Expected voiceless nasal m̥ VO >= 0.85, got ${voicelessM[7]}", voicelessM[7] >= 0.85f)
        assertTrue("Expected voiceless nasal m̥ PR >= 1060, got ${voicelessM[20]}", voicelessM[20] >= 1060f)
        assertEquals(-0.06f, voicelessM[25], 1e-5f)
        assertTrue("Expected voiceless nasal m̥ ASP_G >= 0.72, got ${voicelessM[30]}", voicelessM[30] >= 0.72f)
    }

    @Test
    fun extendedModifiersAndCreakyToneStrippingMatchUpstream() {
        // Creaky/breathy marks attached directly to Chao tone letters strip cleanly without corrupting vowel phonation
        assertEquals("ɜ", IpaPhonetics32.stripIpaToneMarks("ɜ˨˩\u0330"))
        // Labial-palatalized ᶣ sets both rounded and place_palatal, and conflicts with less-rounded (̜)
        val (thq, thqOk) = IpaPhonetics32.ipaToPhonFeatures32Checked("tᶣ")
        assertTrue(thqOk)
        assertEquals(1f, thq[19], 1e-5f)
        assertTrue(thq[7] >= 0.7f)
        val ignHq = IpaPhonetics32.computeIgnoredDiacritics("tᶣ\u031c")
        assertTrue('ᶣ' in ignHq && '\u031c' in ignHq)

        // Rhotacized ʴ matches ˞ on retroflex feature & organ mask
        val (ar, arOk) = IpaPhonetics32.ipaToPhonFeatures32Checked("aʴ")
        assertTrue(arOk)
        assertTrue(ar[6] >= 0.85f)
        val maskAr = IpaPhonetics32.computeM33OrganMask20("aʴ")
        assertTrue(maskAr[10] >= 0.88f && maskAr[11] >= 0.88f)

        // Unknown extIPA combining Mn mark strips safely without degrading base consonant to schwa
        val (pExt, pExtOk) = IpaPhonetics32.ipaToPhonFeatures32Checked("p\u034a")
        assertTrue(pExtOk)
        assertEquals(1f, pExt[2], 1e-5f) // is_consonant
        assertEquals(1f, pExt[3], 1e-5f) // place_labial

        // Vowel centralization targets M33 [ə] center & back-low RTR attenuates native TRX/TRY/LH
        val highFront = M33Contract.M33_NEUTRAL.copyOf().apply { this[8] = 2.099f; this[12] = 3.320f }
        val cent = IpaPhonetics32.applyDiacriticsToPhys33(highFront, "i\u0308")
        assertEquals(2.099f + 0.40f * (0.099f - 2.099f), cent[8], 1e-4f)
        assertEquals(3.320f + 0.30f * (2.320f - 3.320f), cent[12], 1e-4f)

        val lowBack = M33Contract.M33_NEUTRAL.copyOf().apply { this[8] = -0.50f; this[9] = -2.35f }
        val rtrLow = IpaPhonetics32.applyDiacriticsToPhys33(lowBack, "ɑ\u0319")
        assertEquals(lowBack[17] - 0.45f * 0.25f, rtrLow[17], 1e-4f)
        assertEquals(lowBack[19] + 0.12f * 0.25f, rtrLow[19], 1e-4f)
        assertTrue("kʷ" in IpaPhonetics32.M33_RECOMPOSE_CLOSURE_FROM_BASE)
        assertTrue("qʷ" in IpaPhonetics32.M33_RECOMPOSE_CLOSURE_FROM_BASE)

        assertEquals("o", IpaPhonetics32.stripIpaToneMarks("o˥\u0324"))
        assertEquals("a\u0330", IpaPhonetics32.stripIpaToneMarks("a\u0330"))
        assertEquals("o\u0324", IpaPhonetics32.stripIpaToneMarks("o\u0324"))

        // Representative extended IPA modifiers (incl. ɘʴ, t͡ɕˢ, ɲ˖, ɹ̩̃, n̻̍ʲ) resolve cleanly
        val extendedTokens = listOf(
            "t\u0361ɕˢ", "t\u0361ɕˢʰ", "ɕˢ", "ɲ˖", "t\u0361ʃ˞", "t\u0361ʃ˞ʰ", "ʃ˞", "ɹ̠˞",
            "ɘʴ", "ɘ̻˞", "ɵ̻˞", "ȋ̞", "ɹ̩̃", "ɰ̃", "n̻̍ʲ", "ʌ˞", "ɵ̯˞", "ʋ", "q", "qʰ", "χ",
        )
        for (tok in extendedTokens) {
            val (_, ok) = IpaPhonetics32.ipaToPhonFeatures32Checked(tok)
            assertTrue("Expected extended IPA token '$tok' to match 32D phonetics", ok)
        }
    }
}

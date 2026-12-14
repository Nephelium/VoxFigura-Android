package com.voxfigura.android.core.assets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Sha256VerifierTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `verifies exact sha256 and byte size`() {
        val f = tempFolder.newFile("sample.bin")
        f.writeBytes("voxfigura-m33".toByteArray(Charsets.UTF_8))
        val digest = Sha256Verifier.sha256(f)
        assertEquals(64, digest.length)
        assertTrue(Sha256Verifier.verify(f, digest, 13L))
        assertFalse(Sha256Verifier.verify(f, digest, 99L))
        assertFalse(Sha256Verifier.verify(f, "0".repeat(64), 13L))
    }
}

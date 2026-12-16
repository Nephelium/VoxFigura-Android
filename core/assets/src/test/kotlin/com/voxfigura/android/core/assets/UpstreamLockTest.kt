package com.voxfigura.android.core.assets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpstreamLockTest {

    @Test
    fun `parses real repository upstream-lock json`() {
        val candidates = listOf(
            File("upstream-lock.json"),
            File("../../upstream-lock.json"),
        )
        val lockFile = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate upstream-lock.json from ${File(".").absolutePath}")

        val manifest = UpstreamLockParser.parse(lockFile.readText(Charsets.UTF_8))
        assertEquals("voxfigura_android_upstream_lock_v1", manifest.schema)
        assertTrue(manifest.mirrors.size >= 2)
        assertTrue(manifest.bundled.isNotEmpty())
        assertEquals(9, manifest.ondemand.size)

        val coreSynth = manifest.ondemand.filter { it.packId == "core-synth" }
        assertEquals(4, coreSynth.size)
        assertTrue(coreSynth.all { it.bundledInOfflineFull })
        assertTrue(coreSynth.sumOf { it.bytes } > 80_000_000L)
        assertTrue(
            manifest.ondemand.all {
                it.mirrorRel.startsWith("browser-models/") && it.mirrorRel.contains(it.sha256.take(16))
            },
        )
        assertTrue(manifest.bundled.any { it.targetRel == "catalog/ipa-plus-catalog.json.vfgz" })
        assertTrue(manifest.bundled.any { it.targetRel == "anatomy/registered-head.json" })
        assertTrue(manifest.bundled.any { it.targetRel == "licenses/VTL-LICENSE.txt" })
        assertTrue(manifest.bundled.any { it.targetRel == "dicts/sinitic-dialects-v1/beida-18.tsv.vfgz" })
        assertTrue(manifest.bundled.any { it.targetRel == "dicts/mc-qieyun-v1/schemes/yec-en-hua.tsv.vfgz" })
        assertTrue(manifest.bundled.any { it.targetRel == "licenses/beidasinitic-cc-by-4.0.txt" })
    }

    @Test
    fun `rejects invalid schema`() {
        assertThrows(IllegalArgumentException::class.java) {
            UpstreamLockParser.parse("""{"schema":"bad","upstream_commit":"abc","mirrors":[],"bundled":[],"ondemand":[]}""")
        }
    }
}

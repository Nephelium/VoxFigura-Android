package com.voxfigura.android.core.assets

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.zip.GZIPInputStream

/**
 * Resolves compressed or uncompressed assets under `assets/voxfigura/`, handling `.vfgz`
 * naming (used to keep Android AAPT2 from stripping `.gz` suffixes) and transparent gunzipping.
 */
class BundledAssetReader(private val context: Context) {

    fun openBytes(relUnderVoxfigura: String): ByteArray {
        val clean = relUnderVoxfigura.trimStart('/', '.')
        val noGz = clean.removeSuffix(".gz").removeSuffix(".vfgz")
        val candidates = listOf(
            clean,
            "$clean.vfgz",
            "$noGz.vfgz",
            noGz,
            "$clean.gz",
        ).distinct()

        val assetManager = context.assets
        var rawBytes: ByteArray? = null
        for (candidate in candidates) {
            val res = runCatching {
                assetManager.open("voxfigura/$candidate").use { it.readBytes() }
            }.getOrNull()
            if (res != null) {
                rawBytes = res
                break
            }
        }
        val bytes = rawBytes ?: throw FileNotFoundException("Bundled asset not found: voxfigura/$clean")
        return if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            GZIPInputStream(bytes.inputStream()).use { gz ->
                val out = ByteArrayOutputStream(bytes.size * 2)
                gz.copyTo(out)
                out.toByteArray()
            }
        } else {
            bytes
        }
    }

    fun readText(relUnderVoxfigura: String): String =
        openBytes(relUnderVoxfigura).toString(Charsets.UTF_8)
}

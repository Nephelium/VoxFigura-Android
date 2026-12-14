package com.voxfigura.android.core.server

import android.content.Context
import android.content.res.AssetFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream

interface OpenedAssetSlice : Closeable {
    val totalBytes: Long
    fun readSlice(offset: Long, length: Int): ByteArray
    fun readAll(): ByteArray
    override fun close() {}
}

/**
 * Decouples HTTP static/media serving from Android's `AssetManager` so JVM loopback integration
 * tests can mount `app/src/main/assets/voxfigura` directly from disk.
 */
interface AssetSource {
    suspend fun exists(relUnderVoxfigura: String): Boolean
    suspend fun openSlice(relUnderVoxfigura: String): OpenedAssetSlice?
    suspend fun readBytes(relUnderVoxfigura: String): ByteArray?
    suspend fun readTextGunzipped(relUnderVoxfigura: String): String?
}

private class FileAssetSlice(private val file: File) : OpenedAssetSlice {
    override val totalBytes: Long = file.length()

    override fun readSlice(offset: Long, length: Int): ByteArray {
        val safeLen = length.coerceAtLeast(0)
        val out = ByteArray(safeLen)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            var readTotal = 0
            while (readTotal < safeLen) {
                val n = raf.read(out, readTotal, safeLen - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            return if (readTotal == safeLen) out else out.copyOf(readTotal)
        }
    }

    override fun readAll(): ByteArray = file.readBytes()
}

private class InMemoryAssetSlice(private val bytes: ByteArray) : OpenedAssetSlice {
    override val totalBytes: Long = bytes.size.toLong()

    override fun readSlice(offset: Long, length: Int): ByteArray {
        val start = offset.toInt().coerceIn(0, bytes.size)
        val end = (start + length).coerceIn(start, bytes.size)
        return bytes.copyOfRange(start, end)
    }

    override fun readAll(): ByteArray = bytes
}

class FilesystemAssetSource(private val voxfiguraRoot: File) : AssetSource {
    private fun resolveSafe(rel: String): File? {
        val clean = rel.trimStart('/').replace('\\', '/')
        if (clean.isEmpty() || clean.contains("..") || clean.contains(':')) return null
        if (clean.startsWith("android-overlay/")) {
            val assetsParent = voxfiguraRoot.canonicalFile.parentFile
            if (assetsParent != null) {
                val overlayTarget = File(assetsParent, clean).canonicalFile
                if (overlayTarget.path.startsWith(assetsParent.path + File.separator) && overlayTarget.isFile) {
                    return overlayTarget
                }
            }
        }
        val target = File(voxfiguraRoot, clean).canonicalFile
        val rootCanon = voxfiguraRoot.canonicalFile
        if (!target.path.startsWith(rootCanon.path + File.separator)) return null
        return target.takeIf { it.isFile }
    }

    override suspend fun exists(relUnderVoxfigura: String): Boolean = withContext(Dispatchers.IO) {
        resolveSafe(relUnderVoxfigura) != null
    }

    override suspend fun openSlice(relUnderVoxfigura: String): OpenedAssetSlice? = withContext(Dispatchers.IO) {
        resolveSafe(relUnderVoxfigura)?.let { FileAssetSlice(it) }
    }

    override suspend fun readBytes(relUnderVoxfigura: String): ByteArray? = withContext(Dispatchers.IO) {
        resolveSafe(relUnderVoxfigura)?.readBytes()
    }

    override suspend fun readTextGunzipped(relUnderVoxfigura: String): String? {
        val raw = readBytes(relUnderVoxfigura) ?: return null
        return gunzipIfNeeded(raw).toString(Charsets.UTF_8)
    }
}

class AndroidAssetSource(context: Context) : AssetSource {
    private val am = context.assets

    private fun openAssetStream(relUnderVoxfigura: String): InputStream? {
        val clean = relUnderVoxfigura.trimStart('/')
        if (clean.startsWith("android-overlay/")) {
            runCatching { am.open(clean) }.getOrNull()?.let { return it }
        }
        return runCatching { am.open("voxfigura/$clean") }.getOrNull()
    }

    override suspend fun exists(relUnderVoxfigura: String): Boolean = withContext(Dispatchers.IO) {
        openAssetStream(relUnderVoxfigura)?.use { true } ?: false
    }

    override suspend fun openSlice(relUnderVoxfigura: String): OpenedAssetSlice? = withContext(Dispatchers.IO) {
        val clean = relUnderVoxfigura.trimStart('/')
        if (clean.startsWith("android-overlay/")) {
            val overlayBytes = runCatching { am.open(clean).use { it.readBytes() } }.getOrNull()
            if (overlayBytes != null) return@withContext InMemoryAssetSlice(overlayBytes)
        }
        val full = "voxfigura/$clean"
        val fd: AssetFileDescriptor? = runCatching { am.openFd(full) }.getOrNull()
        if (fd != null) {
            return@withContext object : OpenedAssetSlice {
                override val totalBytes: Long = fd.length

                @Volatile
                private var streamOpened = false

                private fun openFreshStream(): InputStream {
                    return synchronized(this) {
                        if (!streamOpened) {
                            streamOpened = true
                            fd.createInputStream()
                        } else {
                            am.open(full)
                        }
                    }
                }

                override fun readSlice(offset: Long, length: Int): ByteArray {
                    openFreshStream().use { input ->
                        skipExact(input, offset)
                        return readUpTo(input, length)
                    }
                }

                override fun readAll(): ByteArray = openFreshStream().use { it.readBytes() }

                override fun close() {
                    runCatching { fd.close() }
                }
            }
        }
        val all = runCatching { am.open(full).use { it.readBytes() } }.getOrNull() ?: return@withContext null
        InMemoryAssetSlice(all)
    }

    override suspend fun readBytes(relUnderVoxfigura: String): ByteArray? = withContext(Dispatchers.IO) {
        openAssetStream(relUnderVoxfigura)?.use { it.readBytes() }
    }

    override suspend fun readTextGunzipped(relUnderVoxfigura: String): String? {
        val raw = readBytes(relUnderVoxfigura) ?: return null
        return gunzipIfNeeded(raw).toString(Charsets.UTF_8)
    }

    private fun skipExact(input: InputStream, bytes: Long) {
        var rem = bytes
        val buf = ByteArray(8192)
        while (rem > 0) {
            val skipped = input.skip(rem)
            if (skipped > 0) {
                rem -= skipped
            } else {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                if (n <= 0) break
                rem -= n
            }
        }
    }

    private fun readUpTo(input: InputStream, length: Int): ByteArray {
        val safeLen = length.coerceAtLeast(0)
        val out = ByteArray(safeLen)
        var pos = 0
        while (pos < safeLen) {
            val n = input.read(out, pos, safeLen - pos)
            if (n <= 0) break
            pos += n
        }
        return if (pos == safeLen) out else out.copyOf(pos)
    }
}

internal fun gunzipIfNeeded(bytes: ByteArray): ByteArray {
    if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
        return GZIPInputStream(bytes.inputStream()).use { gz ->
            val out = ByteArrayOutputStream(bytes.size * 2)
            gz.copyTo(out)
            out.toByteArray()
        }
    }
    return bytes
}

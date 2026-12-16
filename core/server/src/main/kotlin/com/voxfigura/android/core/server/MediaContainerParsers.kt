package com.voxfigura.android.core.server

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

internal data class ParsedPngBatch(
    val frames: List<IntRange>,
    val width: Int,
    val height: Int,
)

internal data class WavPcmInfo(
    val audioFormat: Int, // 1 = PCM integer, 3 = IEEE float
    val channels: Int,
    val sampleRateHz: Int,
    val bitsPerSample: Int,
    val dataOffset: Long,
    val dataSizeBytes: Long,
) {
    val bytesPerSample: Int get() = bitsPerSample / 8
    val blockAlign: Int get() = channels * bytesPerSample
    val totalFrames: Long get() = if (blockAlign > 0) dataSizeBytes / blockAlign.toLong() else 0L
}

/**
 * Pure-JVM binary parsers & fast-start helpers for VoxFigura's studio MP4 & phonetic-card jobs.
 * Zero Android dependencies so every boundary condition is covered by JVM unit tests.
 */
internal object MediaContainerParsers {
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun sha256Hex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(bytes, offset, length)
        return bytesToHex(md.digest())
    }

    fun bytesToHex(digest: ByteArray): String {
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    /**
     * Validate and split a concatenated JPEG frame batch (`new Blob(jpegs)`) matching upstream
     * `server/studio-encoding.mjs` `countJpegs()`. Handles entropy-coded `FF 00` escapes and
     * restart markers (`FF D0..D7`). Returns inclusive byte ranges for each frame, or null on error.
     */
    fun parseConcatenatedJpegs(bytes: ByteArray): List<IntRange>? {
        if (bytes.isEmpty()) return null
        val ranges = ArrayList<IntRange>()
        var pos = 0
        val len = bytes.size
        while (pos < len) {
            val start = pos
            if (pos + 2 > len) return null
            if ((bytes[pos++].toInt() and 0xFF) != 0xFF || (bytes[pos++].toInt() and 0xFF) != 0xD8) {
                return null
            }
            var hasFrame = false
            var hasScan = false
            var scanning = false
            var complete = false
            while (pos < len) {
                if (scanning) {
                    var found = -1
                    for (i in pos until len) {
                        if ((bytes[i].toInt() and 0xFF) == 0xFF) {
                            found = i
                            break
                        }
                    }
                    if (found < 0) return null
                    pos = found
                }
                if (pos >= len || (bytes[pos++].toInt() and 0xFF) != 0xFF) return null
                while (pos < len && (bytes[pos].toInt() and 0xFF) == 0xFF) {
                    pos++
                }
                if (pos >= len) return null
                val marker = bytes[pos++].toInt() and 0xFF
                if (scanning && (marker == 0x00 || marker in 0xD0..0xD7)) {
                    continue
                }
                scanning = false
                if (marker == 0xD9) {
                    if (!hasFrame || !hasScan) return null
                    ranges.add(start until pos)
                    complete = true
                    break
                }
                if (marker < 0xC0 || marker == 0xD8 || marker in 0xD0..0xD7 || pos + 2 > len) {
                    return null
                }
                val segLen = readUInt16BE(bytes, pos)
                if (segLen < 2 || pos + segLen > len) return null
                if (marker == 0xC0 || marker == 0xC1 || marker == 0xC2) {
                    if (hasFrame || segLen < 8) return null
                    val h = readUInt16BE(bytes, pos + 3)
                    val w = readUInt16BE(bytes, pos + 5)
                    if (h == 0 || w == 0) return null
                    hasFrame = true
                }
                if (marker == 0xDA) {
                    if (!hasFrame || segLen < 6) return null
                    hasScan = true
                    scanning = true
                }
                pos += segLen
            }
            if (!complete) return null
        }
        return if (ranges.isNotEmpty()) ranges else null
    }

    /**
     * Validate and split a concatenated PNG batch (`new Blob(pngs)`) matching upstream
     * `server/card-encoding.mjs` `inspectPngConcat()`.
     */
    fun parseConcatenatedPngs(
        bytes: ByteArray,
        maxFrames: Int,
        requireEvenDims: Boolean,
        expectedWidth: Int = 0,
        expectedHeight: Int = 0,
    ): ParsedPngBatch? {
        if (bytes.isEmpty() || maxFrames <= 0) return null
        val ranges = ArrayList<IntRange>()
        var offset = 0
        var width = expectedWidth
        var height = expectedHeight
        val len = bytes.size
        while (offset < len) {
            if (ranges.size >= maxFrames) return null
            val start = offset
            if (offset + 33 > len) return null
            for (i in PNG_SIGNATURE.indices) {
                if (bytes[offset + i] != PNG_SIGNATURE[i]) return null
            }
            val ihdrLen = readUInt32BE(bytes, offset + 8)
            if (ihdrLen != 13L) return null
            if (
                bytes[offset + 12] != 'I'.code.toByte() ||
                bytes[offset + 13] != 'H'.code.toByte() ||
                bytes[offset + 14] != 'D'.code.toByte() ||
                bytes[offset + 15] != 'R'.code.toByte()
            ) {
                return null
            }
            val wLong = readUInt32BE(bytes, offset + 16)
            val hLong = readUInt32BE(bytes, offset + 20)
            if (wLong !in 360L..3840L || hLong !in 360L..3840L) return null
            val w = wLong.toInt()
            val h = hLong.toInt()
            if (requireEvenDims && (w % 2 != 0 || h % 2 != 0)) return null
            if (width > 0 && (w != width || h != height)) return null
            width = w
            height = h
            offset += 8
            var ended = false
            while (offset + 12 <= len) {
                val chunkLen = readUInt32BE(bytes, offset)
                val isEnd = bytes[offset + 4] == 'I'.code.toByte() &&
                    bytes[offset + 5] == 'E'.code.toByte() &&
                    bytes[offset + 6] == 'N'.code.toByte() &&
                    bytes[offset + 7] == 'D'.code.toByte()
                val nextOffset = offset.toLong() + chunkLen + 12L
                if (nextOffset > len.toLong()) return null
                offset = nextOffset.toInt()
                if (isEnd) {
                    ended = chunkLen == 0L
                    break
                }
            }
            if (!ended) return null
            ranges.add(start until offset)
        }
        return if (ranges.isNotEmpty()) ParsedPngBatch(ranges, width, height) else null
    }

    /**
     * Parse RIFF/WAVE header preserving multi-channel stereo layout (PCM 16-bit or IEEE Float 32-bit).
     * When [requireExactRiffSize] is true (matching `studio-encoding.mjs` `receiveMix`), enforces
     * `riffChunkSize + 8 == file.length()`.
     */
    fun parseWavPcmHeader(file: File, requireExactRiffSize: Boolean = false): WavPcmInfo? {
        if (!file.isFile) return null
        val fileLen = file.length()
        if (fileLen < 44L) return null
        RandomAccessFile(file, "r").use { raf ->
            val hdr = ByteArray(12)
            if (raf.read(hdr) != 12) return null
            if (
                hdr[0] != 'R'.code.toByte() || hdr[1] != 'I'.code.toByte() ||
                hdr[2] != 'F'.code.toByte() || hdr[3] != 'F'.code.toByte() ||
                hdr[8] != 'W'.code.toByte() || hdr[9] != 'A'.code.toByte() ||
                hdr[10] != 'V'.code.toByte() || hdr[11] != 'E'.code.toByte()
            ) {
                return null
            }
            val riffSize = readUInt32LE(hdr, 4)
            if (requireExactRiffSize && riffSize + 8L != fileLen) {
                return null
            }
            var audioFormat = -1
            var channels = 0
            var sampleRate = 0
            var bitsPerSample = 0
            var dataOffset = -1L
            var dataSize = -1L
            val chunkHdr = ByteArray(8)
            var pos = 12L
            while (pos + 8L <= fileLen) {
                raf.seek(pos)
                if (raf.read(chunkHdr) != 8) break
                val id = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                val size = readUInt32LE(chunkHdr, 4)
                val bodyPos = pos + 8L
                if (bodyPos + size > fileLen) {
                    // Allow truncated trailing data size only if non-strict
                    if (id == "data" && !requireExactRiffSize && bodyPos < fileLen) {
                        dataOffset = bodyPos
                        dataSize = fileLen - bodyPos
                    }
                    break
                }
                if (id == "fmt " && size >= 16L) {
                    val fmtBuf = ByteArray(16)
                    if (raf.read(fmtBuf) != 16) return null
                    audioFormat = readUInt16LE(fmtBuf, 0)
                    channels = readUInt16LE(fmtBuf, 2)
                    sampleRate = readUInt32LE(fmtBuf, 4).toInt()
                    bitsPerSample = readUInt16LE(fmtBuf, 14)
                } else if (id == "data") {
                    dataOffset = bodyPos
                    dataSize = size
                    if (audioFormat > 0) break
                }
                val paddedSize = size + (size and 1L)
                pos = bodyPos + paddedSize
            }
            if (audioFormat != 1 && audioFormat != 3) return null
            if (channels !in 1..2) return null
            if (sampleRate !in 8000..192000) return null
            if (audioFormat == 1 && bitsPerSample != 16) return null
            if (audioFormat == 3 && bitsPerSample != 32) return null
            if (dataOffset < 0L || dataSize <= 0L) return null
            return WavPcmInfo(
                audioFormat = audioFormat,
                channels = channels,
                sampleRateHz = sampleRate,
                bitsPerSample = bitsPerSample,
                dataOffset = dataOffset,
                dataSizeBytes = dataSize,
            )
        }
    }

    private fun readUInt16BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun readUInt32BE(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFFL) shl 24) or
            ((b[off + 1].toLong() and 0xFFL) shl 16) or
            ((b[off + 2].toLong() and 0xFFL) shl 8) or
            (b[off + 3].toLong() and 0xFFL)

    private fun readUInt16LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun readUInt32LE(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24)
}

/**
 * Pure-JVM ISO-BMFF MP4 Fast-Start relocator (`qt-faststart` algorithm).
 * Android's [android.media.MediaMuxer] writes `moov` at the end of the file after `mdat`;
 * moving `moov` immediately after `ftyp` and shifting all `stco`/`co64` chunk offsets by
 * `+moov.size` enables instant streaming & seeking across web players and mobile apps.
 */
internal object Mp4FastStartRelocator {
    private data class TopBox(val type: String, val offset: Long, val size: Long)

    private val CONTAINER_TYPES = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "udta")

    /**
     * Relocates `moov` before `mdat` into [output]. Returns `true` if relocation succeeded and
     * [output] was written; returns `false` if already fast-start or box layout is unsupported
     * (caller should then keep/copy [input] directly).
     */
    fun relocateMoovToFront(input: File, output: File): Boolean {
        if (!input.isFile) return false
        val fileLen = input.length()
        if (fileLen < 32L) return false

        val boxes = ArrayList<TopBox>()
        RandomAccessFile(input, "r").use { raf ->
            var pos = 0L
            val hdr = ByteArray(16)
            while (pos + 8L <= fileLen) {
                raf.seek(pos)
                val read = raf.read(hdr, 0, minOf(16L, fileLen - pos).toInt())
                if (read < 8) return false
                val size32 = readUInt32BE(hdr, 0)
                val type = String(hdr, 4, 4, Charsets.US_ASCII)
                val size: Long = when {
                    size32 == 0L -> fileLen - pos
                    size32 == 1L -> {
                        if (read < 16) return false
                        readUInt64BE(hdr, 8)
                    }
                    else -> size32
                }
                if (size < 8L || pos + size > fileLen) return false
                boxes.add(TopBox(type, pos, size))
                pos += size
            }
            if (pos != fileLen) return false
        }

        val moovIdx = boxes.indexOfFirst { it.type == "moov" }
        val mdatIdx = boxes.indexOfFirst { it.type == "mdat" }
        if (moovIdx < 0 || mdatIdx < 0 || moovIdx < mdatIdx) {
            return false // Already fast-start or missing expected atoms
        }
        val moovBox = boxes[moovIdx]
        if (moovBox.size > 32L * 1024L * 1024L) {
            return false // Guard against abnormal moov size in heap
        }

        val moovBytes = ByteArray(moovBox.size.toInt())
        RandomAccessFile(input, "r").use { raf ->
            raf.seek(moovBox.offset)
            raf.readFully(moovBytes)
        }

        val shift = moovBox.size
        if (!patchChunkOffsetsInContainer(moovBytes, 0, moovBytes.size, shift)) {
            return false
        }

        val ftypIdx = boxes.indexOfFirst { it.type == "ftyp" }
        val insertAfterIdx = if (ftypIdx >= 0 && ftypIdx < mdatIdx) ftypIdx else -1

        FileInputStream(input).use { fis ->
            val inCh = fis.channel
            FileOutputStream(output).use { fos ->
                val outCh = fos.channel
                fun copyBox(box: TopBox) {
                    var rem = box.size
                    var srcOff = box.offset
                    while (rem > 0L) {
                        val moved = inCh.transferTo(srcOff, rem, outCh)
                        if (moved <= 0L) throw IllegalStateException("Short transfer copying MP4 box ${box.type}")
                        srcOff += moved
                        rem -= moved
                    }
                }
                for (i in boxes.indices) {
                    if (i == moovIdx) continue
                    if (insertAfterIdx < 0 && i == 0) {
                        fos.write(moovBytes)
                    }
                    copyBox(boxes[i])
                    if (i == insertAfterIdx) {
                        fos.write(moovBytes)
                    }
                }
            }
        }
        return true
    }

    private fun patchChunkOffsetsInContainer(buf: ByteArray, start: Int, end: Int, delta: Long): Boolean {
        var pos = start
        while (pos + 8 <= end) {
            val size32 = readUInt32BE(buf, pos)
            val type = String(buf, pos + 4, 4, Charsets.US_ASCII)
            val headerLen: Int
            val boxSize: Long
            when {
                size32 == 0L -> {
                    headerLen = 8
                    boxSize = (end - pos).toLong()
                }
                size32 == 1L -> {
                    if (pos + 16 > end) return false
                    headerLen = 16
                    boxSize = readUInt64BE(buf, pos + 8)
                }
                else -> {
                    headerLen = 8
                    boxSize = size32
                }
            }
            if (boxSize < headerLen.toLong() || pos.toLong() + boxSize > end.toLong()) return false
            val bodyStart = pos + headerLen
            val boxEnd = (pos.toLong() + boxSize).toInt()
            when (type) {
                in CONTAINER_TYPES -> {
                    if (!patchChunkOffsetsInContainer(buf, bodyStart, boxEnd, delta)) return false
                }
                "stco" -> {
                    if (bodyStart + 8 > boxEnd) return false
                    val entryCount = readUInt32BE(buf, bodyStart + 4)
                    if (entryCount < 0 || bodyStart.toLong() + 8L + entryCount * 4L > boxEnd.toLong()) return false
                    var cursor = bodyStart + 8
                    for (i in 0 until entryCount.toInt()) {
                        val oldOff = readUInt32BE(buf, cursor)
                        val newOff = oldOff + delta
                        if (newOff > 0xFFFFFFFFL) return false // Would overflow 32-bit stco
                        writeUInt32BE(buf, cursor, newOff)
                        cursor += 4
                    }
                }
                "co64" -> {
                    if (bodyStart + 8 > boxEnd) return false
                    val entryCount = readUInt32BE(buf, bodyStart + 4)
                    if (entryCount < 0 || bodyStart.toLong() + 8L + entryCount * 8L > boxEnd.toLong()) return false
                    var cursor = bodyStart + 8
                    for (i in 0 until entryCount.toInt()) {
                        val oldOff = readUInt64BE(buf, cursor)
                        val newOff = oldOff + delta
                        writeUInt64BE(buf, cursor, newOff)
                        cursor += 8
                    }
                }
            }
            pos = boxEnd
        }
        return pos == end
    }

    private fun readUInt32BE(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFFL) shl 24) or
            ((b[off + 1].toLong() and 0xFFL) shl 16) or
            ((b[off + 2].toLong() and 0xFFL) shl 8) or
            (b[off + 3].toLong() and 0xFFL)

    private fun readUInt64BE(b: ByteArray, off: Int): Long =
        (readUInt32BE(b, off) shl 32) or readUInt32BE(b, off + 4)

    private fun writeUInt32BE(b: ByteArray, off: Int, v: Long) {
        b[off] = ((v ushr 24) and 0xFFL).toByte()
        b[off + 1] = ((v ushr 16) and 0xFFL).toByte()
        b[off + 2] = ((v ushr 8) and 0xFFL).toByte()
        b[off + 3] = (v and 0xFFL).toByte()
    }

    private fun writeUInt64BE(b: ByteArray, off: Int, v: Long) {
        writeUInt32BE(b, off, v ushr 32)
        writeUInt32BE(b, off + 4, v and 0xFFFFFFFFL)
    }
}

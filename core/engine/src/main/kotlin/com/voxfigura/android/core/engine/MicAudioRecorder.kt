package com.voxfigura.android.core.engine

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Safe Android microphone PCM16 capture helper capped at 20 seconds to bound RAM usage.
 */
class MicAudioRecorder(private val context: Context) {

    private val isRecordingFlag = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var readerThread: Thread? = null
    private var sampleRateHz: Int = 48_000
    private val captured = ByteArrayOutputStream(48_000 * 2 * 4)

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!hasRecordPermission() || !isRecordingFlag.compareAndSet(false, true)) return false
        captured.reset()

        val candidateRates = intArrayOf(48_000, 16_000)
        var created: AudioRecord? = null
        var chosenRate = 16_000
        for (sr in candidateRates) {
            val minBuf = AudioRecord.getMinBufferSize(
                sr,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) continue
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sr,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    max(minBuf * 2, sr / 2),
                )
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                created = rec
                chosenRate = sr
                break
            } else {
                rec?.release()
            }
        }
        val activeRec = created ?: run {
            isRecordingFlag.set(false)
            return false
        }

        recorder = activeRec
        sampleRateHz = chosenRate
        val maxBytes = chosenRate * 2 * MAX_SECONDS
        try {
            activeRec.startRecording()
        } catch (t: Throwable) {
            runCatching { activeRec.release() }
            recorder = null
            isRecordingFlag.set(false)
            throw t
        }

        val t = Thread({
            val buf = ShortArray(2048)
            val byteBuf = ByteArray(buf.size * 2)
            try {
                while (isRecordingFlag.get()) {
                    val read = activeRec.read(buf, 0, buf.size)
                    if (read < 0) {
                        isRecordingFlag.set(false)
                        break
                    }
                    if (read > 0) {
                        synchronized(captured) {
                            if (captured.size() >= maxBytes) {
                                isRecordingFlag.set(false)
                                break
                            }
                            for (i in 0 until read) {
                                val s = buf[i].toInt()
                                byteBuf[i * 2] = (s and 0xFF).toByte()
                                byteBuf[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                            }
                            captured.write(byteBuf, 0, read * 2)
                        }
                    }
                }
            } finally {
                runCatching { activeRec.stop() }
                runCatching { activeRec.release() }
            }
        }, "VoxFigura-Mic")
        readerThread = t
        t.start()
        return true
    }

    fun stop(): Pair<FloatArray, Int>? {
        isRecordingFlag.set(false)
        runCatching { recorder?.stop() }
        val t = readerThread
        runCatching { t?.join(800L) }
        if (t != null && !t.isAlive) {
            runCatching { recorder?.release() }
        }
        recorder = null
        readerThread = null

        val raw = synchronized(captured) {
            val copy = captured.toByteArray()
            captured.reset()
            copy
        }
        val sampleCount = raw.size / 2
        if (sampleCount <= 0) return null
        val pcm = FloatArray(sampleCount) { idx ->
            val lo = raw[idx * 2].toInt() and 0xFF
            val hi = raw[idx * 2 + 1].toInt() shl 8
            (lo or hi).toShort().toFloat() / 32768.0f
        }
        return pcm to sampleRateHz
    }

    private companion object {
        const val MAX_SECONDS = 20
    }
}

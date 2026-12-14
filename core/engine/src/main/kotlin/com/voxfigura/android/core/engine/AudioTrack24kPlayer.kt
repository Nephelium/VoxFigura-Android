package com.voxfigura.android.core.engine

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.voxfigura.android.core.domain.M33Contract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Native 24 kHz PCM float AudioTrack streamer with race-free stop/drain handling and 30 fps progress polling.
 */
class AudioTrack24kPlayer {

    private val playMutex = Mutex()

    @Volatile
    private var currentTrack: AudioTrack? = null

    @Volatile
    private var activeJob: Job? = null
    private val trackLock = Any()

    suspend fun play24k(
        pcm24k: FloatArray,
        speedRatio: Float = 1.0f,
        onProgressSec: ((Double) -> Unit)? = null,
    ) {
        stop()
        if (pcm24k.isEmpty()) return
        playMutex.withLock {
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()[Job]
                activeJob = job

                val effectiveRate = (M33Contract.SAMPLE_RATE_24K * speedRatio.coerceIn(0.4f, 1.5f)).roundToInt()
                val rawMinBuf = AudioTrack.getMinBufferSize(
                    effectiveRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_FLOAT,
                )
                require(rawMinBuf > 0) { "Unsupported AudioTrack parameters (rate=$effectiveRate, code=$rawMinBuf)" }
                val minBufBytes = rawMinBuf.coerceAtLeast(4096)

                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(effectiveRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(minBufBytes * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                check(track.state == AudioTrack.STATE_INITIALIZED) {
                    runCatching { track.release() }
                    "AudioTrack failed to initialize"
                }

                currentCoroutineContext().ensureActive()
                synchronized(trackLock) {
                    currentTrack = track
                }
                try {
                    currentCoroutineContext().ensureActive()
                    track.play()
                    coroutineScope {
                        val progressJob = if (onProgressSec != null) {
                            launch {
                                while (isActive) {
                                    val head = runCatching { track.playbackHeadPosition }.getOrDefault(0)
                                    val sec = (head.toDouble() / M33Contract.SAMPLE_RATE_24K)
                                        .coerceIn(0.0, pcm24k.size.toDouble() / M33Contract.SAMPLE_RATE_24K)
                                    onProgressSec(sec)
                                    delay(33L)
                                }
                            }
                        } else {
                            null
                        }
                        try {
                            var offset = 0
                            val chunk = 2048
                            while (offset < pcm24k.size && isActive) {
                                val count = minOf(chunk, pcm24k.size - offset)
                                val written = track.write(pcm24k, offset, count, AudioTrack.WRITE_BLOCKING)
                                if (written <= 0) break
                                offset += written
                            }
                            // Wait for AudioFlinger to drain remaining tail frames before calling stop()/release()
                            if (isActive && offset > 0) {
                                val expectedMs = ((offset.toLong() * 1000L) / effectiveRate).coerceAtLeast(100L)
                                val deadline = System.currentTimeMillis() + expectedMs + 600L
                                while (isActive && System.currentTimeMillis() < deadline) {
                                    val head = runCatching { track.playbackHeadPosition }.getOrDefault(offset)
                                    if (head >= offset) break
                                    delay(15L)
                                }
                                onProgressSec?.invoke(pcm24k.size.toDouble() / M33Contract.SAMPLE_RATE_24K)
                            }
                        } finally {
                            progressJob?.cancel()
                        }
                    }
                    runCatching { track.stop() }
                } catch (ce: CancellationException) {
                    runCatching {
                        track.pause()
                        track.flush()
                        track.stop()
                    }
                    throw ce
                } finally {
                    synchronized(trackLock) {
                        if (currentTrack === track) currentTrack = null
                        if (activeJob === job) activeJob = null
                        runCatching { track.release() }
                    }
                }
            }
        }
    }

    fun stop() {
        activeJob?.cancel()
        val t = synchronized(trackLock) { currentTrack } ?: return
        synchronized(trackLock) {
            runCatching {
                t.pause()
                t.flush()
                t.stop()
            }
        }
    }
}

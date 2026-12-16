package com.voxfigura.android.core.server

import java.io.File

/**
 * Pure-JVM contracts for native Android studio movie (H.264 + AAC MP4), phonetic card MP4,
 * and M4A audio transcoding. Isolating Android `MediaCodec`/`EGL`/`MediaMuxer` behind these
 * interfaces keeps `:core:server` route and protocol tests 100% pure JVM without Robolectric.
 */
data class EncoderProbeResult(
    val encoder: String,
    val encoderLabel: String,
)

interface VideoFrameMp4Session : AutoCloseable {
    /**
     * Decode and encode a single compressed image frame (JPEG or PNG slice) into the video track.
     * Frame dimensions lock on the first frame; subsequent frames must match exactly.
     */
    fun appendEncodedImageFrame(bytes: ByteArray, offset: Int, length: Int)

    /**
     * Finalize the H.264 video stream and optionally mux a RIFF/WAVE audio track (encoded to AAC-LC)
     * into [outputFile] as a standards-compliant MP4 (with Fast-Start `moov` relocation when possible).
     */
    fun finishToMp4(
        audioWavFile: File?,
        audioBitrateBps: Int,
        trimAudioToVideoDuration: Boolean,
        outputFile: File,
    )

    /** Abort in-flight encoding and release all native codec/EGL/muxer resources. */
    fun abort()

    override fun close() = abort()
}

interface StudioMediaEncoderBackend {
    fun probeEncoder(fps: Int): EncoderProbeResult

    fun openMp4Session(
        workDir: File,
        fps: Int,
        videoBitrateBps: Int? = null,
    ): VideoFrameMp4Session

    /** Encode a RIFF/WAVE file into an M4A (MP4/AAC-LC) file for `/api/studio/audio?format=m4a`. */
    fun transcodeWavToM4a(
        wavFile: File,
        outputFile: File,
        bitrateBps: Int = 256_000,
    )
}

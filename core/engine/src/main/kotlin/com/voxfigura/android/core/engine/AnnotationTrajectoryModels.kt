package com.voxfigura.android.core.engine

import com.voxfigura.android.core.domain.ArticulatoryTrack50Hz

data class AnnotationSpanInput(
    val startFrame: Int,
    val endFrame: Int,
    val startSample: Int,
    val endSample: Int,
    val ipa: String,
    val phase: String = "normal",
    val voiced: Boolean? = null,
    val locked: Boolean = false,
    val phonationLocked: Boolean = false,
    val pressureLocked: Boolean = false,
    val poseProtected: Boolean = false,
    val protectedPhoneStartSmp: Int? = null,
    val protectedPhoneEndSmp: Int? = null,
    val protectedPhoneReleaseSmp: Int? = null,
    val poseTarget19: FloatArray? = null,
    val targetU: Float = 0.5f,
    val m27Target: Map<Int, Float> = emptyMap(),
    val m27Delta: Map<Int, Float> = emptyMap(),
    val t19Target: Map<Int, Float> = emptyMap(),
    val t19Delta: Map<Int, Float> = emptyMap(),
    val syllableOnset: Boolean = false,
    val referenceAnchor: Boolean = false,
    val lang: String = "",
    val trill: String? = null,
)

data class AnnotationTrajectoryRequest(
    val stepHz: Int = 200,
    val sampleCount: Int,
    val tractFrames19: List<FloatArray>,
    val f0Hz: FloatArray,
    val pressurePa: FloatArray,
    val glottisFrames8: List<FloatArray> = emptyList(),
    val larynxHeightFrames: FloatArray? = null,
    val manualRootFrames: BooleanArray? = null,
    val flutter: Float = 0f,
    val shimmer: Float = 0f,
    val predictArticulation: Boolean = false,
    val poseSource: String? = null,
    val spans: List<AnnotationSpanInput> = emptyList(),
    val trillSpans: List<TrillSpanInput> = emptyList(),
    val phonationLocks: BooleanArray? = null,
    val pressureLocks: BooleanArray? = null,
    val voqsSource14_50hz: Array<FloatArray?>? = null,
    val voqsHyDelta50hz: FloatArray? = null,
    val referenceM33Phys50hz: Array<FloatArray>? = null,
    val referenceM33F0_50hz: FloatArray? = null,
    val referenceM33Voiced50hz: FloatArray? = null,
    val referenceInpaint: Boolean = false,
    val inpaintSpans: List<Pair<Int, Int>> = emptyList(),
    val bellModulated: Boolean = false,
    val trillModulated: Boolean = false,
    val hasSegmentEdits: Boolean = false,
    val timbreAnchor: TimbreAnchorSpec? = null,
    val synthMode: String = "physical",
    val isSinging: Boolean = false,
    val pitchAuthored: Boolean = false,
)

data class ControlChunkSpec(
    val index: Int,
    val startFrame: Int,
    val endFrame: Int,
    val leftIsSilence: Boolean,
    val rightIsSilence: Boolean,
    val cutReason: String,
) {
    val numFrames: Int get() = endFrame - startFrame
}

data class AnnotationTrajectoryResult(
    val track50: ArticulatoryTrack50Hz,
    val articulationMs: Long,
    val usedIpa2Tract: Boolean,
    val pressurePa200: FloatArray,
    val ra200: FloatArray? = null,
    val glottisFrames8Out: List<FloatArray>? = null,
    val visualTract19_50hz: Array<FloatArray>? = null,
    val visualLarynxHeight50hz: FloatArray? = null,
    val visualManualRoot50hz: BooleanArray? = null,
    val visualRetargetingApplied: Boolean = false,
)

package com.voxfigura.android.feature.mirror

import android.Manifest
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.voxfigura.android.core.assets.PackManager
import com.voxfigura.android.core.design.VoxCard
import com.voxfigura.android.core.design.VoxPill
import com.voxfigura.android.core.design.VoxSectionHeader
import com.voxfigura.android.core.design.VoxTheme
import com.voxfigura.android.core.domain.MirrorAnalysisResult
import com.voxfigura.android.core.domain.ModelPackId
import com.voxfigura.android.core.domain.PackInstallState
import com.voxfigura.android.core.domain.VtlTractFrame2D
import com.voxfigura.android.core.engine.AudioFrontend16kImpl
import com.voxfigura.android.core.engine.AudioTrack24kPlayer
import com.voxfigura.android.core.engine.EngineSessionManager
import com.voxfigura.android.core.engine.MicAudioRecorder
import com.voxfigura.android.core.engine.MirrorInversionPipeline
import com.voxfigura.android.core.engine.SwiftF0Tracker
import com.voxfigura.android.core.engine.Vox2SpkEncoder
import com.voxfigura.android.core.tract2d.SagittalTractCanvas
import com.voxfigura.android.core.tract2d.TractPose2D
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

private val MIRROR_LANG_OPTIONS = listOf(
    "auto" to "自动检测",
    "zh" to "普通话",
    "en" to "英语",
    "ja" to "日语",
    "ko" to "韩语",
)

private const val MAX_IMPORT_WAV_BYTES = 24 * 1024 * 1024

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MirrorScreen(
    sessionManager: EngineSessionManager,
    swiftF0Tracker: SwiftF0Tracker,
    mirrorPipeline: MirrorInversionPipeline,
    vox2SpkEncoder: Vox2SpkEncoder,
    micRecorder: MicAudioRecorder,
    audioPlayer: AudioTrack24kPlayer,
    packManager: PackManager,
    onOpenPackManager: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = VoxTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val packStates by packManager.states.collectAsState()
    val voiceCloneConsent by packManager.voiceCloneConsentAccepted.collectAsState()
    val customSpeaker by vox2SpkEncoder.customSpeaker.collectAsState()

    val mirrorState = packStates[ModelPackId.MIRROR_INVERSION] ?: PackInstallState.NotInstalled
    val denoiseState = packStates[ModelPackId.DENOISE] ?: PackInstallState.NotInstalled
    val voiceCloneState = packStates[ModelPackId.VOICE_CLONE] ?: PackInstallState.NotInstalled

    var capturedAudio by remember { mutableStateOf<Pair<FloatArray, Int>?>(null) }
    var audioSourceLabel by remember { mutableStateOf("尚未录音或导入 WAV") }
    var enableDenoise by remember { mutableStateOf(false) }
    var selectedLang by remember { mutableStateOf("auto") }
    var isRecording by remember { mutableStateOf(false) }
    var isAnalyzing by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var mirrorStatus by remember { mutableStateOf("准备就绪，请先录音或导入 WAV 音频") }
    var analysisResult by remember { mutableStateOf<MirrorAnalysisResult?>(null) }
    var activeVtlFrame by remember { mutableStateOf<VtlTractFrame2D?>(null) }
    var activePose by remember { mutableStateOf(TractPose2D(phoneLabel = "ə")) }
    var playbackProgress by remember { mutableStateOf<Float?>(null) }
    var selectedSpanIdx by remember { mutableIntStateOf(-1) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var playbackJob by remember { mutableStateOf<Job?>(null) }

    var diag by remember { mutableStateOf<com.voxfigura.android.core.engine.RuntimeDiagnosticInfo?>(null) }
    var diagExpanded by remember { mutableStateOf(false) }
    var swiftProbeStatus by remember { mutableStateOf("未运行") }
    var qtaProbeStatus by remember { mutableStateOf("未运行") }
    var voiceCloneExpanded by remember { mutableStateOf(false) }
    var voiceCloneStatus by remember { mutableStateOf<String?>(null) }
    var showVoiceCloneConsentDialog by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            activeJob?.cancel()
            playbackJob?.cancel()
            audioPlayer.stop()
            if (isRecording) {
                micRecorder.stop()
            }
        }
    }

    LaunchedEffect(Unit) {
        diag = withContext(Dispatchers.IO) { sessionManager.diagnosticInfo() }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            if (micRecorder.start()) {
                isRecording = true
                mirrorStatus = "正在录音（最长 20 秒），请再次点击结束"
            } else {
                mirrorStatus = "无法启动麦克风录音设备"
            }
        } else {
            mirrorStatus = "未授予麦克风权限，可改用“导入 WAV”分析本地音频"
        }
    }

    val wavPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val arr = input.readBytes()
                        require(arr.size <= MAX_IMPORT_WAV_BYTES) {
                            "WAV 文件过大（上限 24 MB）"
                        }
                        arr
                    } ?: error("无法读取所选文件")
                    AudioFrontend16kImpl.decodeWavBytes(bytes)
                }
            }.onSuccess { (pcm, sr) ->
                capturedAudio = pcm to sr
                analysisResult = null
                activeVtlFrame = null
                selectedSpanIdx = -1
                val sec = pcm.size / sr.toDouble()
                audioSourceLabel = String.format(Locale.US, "WAV %.2fs @ %d Hz", sec, sr)
                mirrorStatus = "已载入 WAV（${String.format(Locale.US, "%.2f", sec)} 秒），点击“开始声道重建”"
            }.onFailure { err ->
                mirrorStatus = "WAV 导入失败: ${err.message ?: err::class.simpleName}"
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.bgApp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. 2D Sagittal Reconstructed Vocal Tract Stage
        SagittalTractCanvas(
            pose = activePose,
            vtlFrame = activeVtlFrame,
            playbackProgress = playbackProgress,
        )

        // 2. Capture, WAV Import & Reconstruction Card
        VoxCard {
            VoxSectionHeader(title = "声道重建工作台", trailing = audioSourceLabel)
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        if (isRecording) {
                            val recorded = micRecorder.stop()
                            isRecording = false
                            if (recorded != null) {
                                capturedAudio = recorded
                                analysisResult = null
                                activeVtlFrame = null
                                selectedSpanIdx = -1
                                val sec = recorded.first.size / recorded.second.toDouble()
                                audioSourceLabel = String.format(Locale.US, "麦克风 %.2fs @ %d Hz", sec, recorded.second)
                                mirrorStatus = "录音完成（${String.format(Locale.US, "%.2f", sec)} 秒），点击“开始声道重建”"
                            } else {
                                mirrorStatus = "录音为空，请重新录制"
                            }
                        } else {
                            if (micRecorder.hasRecordPermission()) {
                                if (micRecorder.start()) {
                                    isRecording = true
                                    mirrorStatus = "正在录音（最长 20 秒），请再次点击结束"
                                } else {
                                    mirrorStatus = "无法启动麦克风录音设备"
                                }
                            } else {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = if (isRecording) "停止录音" else "麦克风录音",
                        style = VoxTheme.type.label.copy(
                            color = if (isRecording) VoxTheme.anatomy.playheadAlert else c.accent,
                        ),
                    )
                }

                OutlinedButton(
                    onClick = { wavPickerLauncher.launch(arrayOf("audio/wav", "audio/x-wav", "audio/*")) },
                    enabled = !isRecording && !isAnalyzing,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text("导入 WAV", style = VoxTheme.type.label.copy(color = c.accent))
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VoxPill(
                    text = if (denoiseState is PackInstallState.Installed) "48 kHz 降噪" else "降噪(未装)",
                    selected = enableDenoise && denoiseState is PackInstallState.Installed,
                    onClick = {
                        if (denoiseState is PackInstallState.Installed) {
                            enableDenoise = !enableDenoise
                        } else {
                            onOpenPackManager()
                        }
                    },
                )
                MIRROR_LANG_OPTIONS.forEach { (code, label) ->
                    VoxPill(
                        text = label,
                        selected = selectedLang == code,
                        onClick = { selectedLang = code },
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        if (mirrorState !is PackInstallState.Installed) {
                            onOpenPackManager()
                            return@Button
                        }
                        if (isAnalyzing) {
                            activeJob?.cancel()
                            isAnalyzing = false
                            mirrorStatus = "已取消声道重建"
                            return@Button
                        }
                        val audio = capturedAudio
                        if (audio == null) {
                            mirrorStatus = "请先录音或导入 WAV 音频"
                            return@Button
                        }
                        activeJob = scope.launch {
                            try {
                                isAnalyzing = true
                                val res = mirrorPipeline.analyze(
                                    pcm = audio.first,
                                    sampleRateHz = audio.second,
                                    enableDenoise = enableDenoise,
                                    langCode = selectedLang,
                                    onStage = { st -> mirrorStatus = st },
                                )
                                analysisResult = res
                                selectedSpanIdx = if (res.alignedPhones.isNotEmpty()) 0 else -1
                                if (res.tractFrames25fps.isNotEmpty()) {
                                    val firstIdx = res.alignedPhones.firstOrNull()?.let { span ->
                                        ((span.startFrame50Hz + span.endFrame50Hz) / 4).coerceIn(0, res.tractFrames25fps.lastIndex)
                                    } ?: 0
                                    val f = res.tractFrames25fps[firstIdx]
                                    activeVtlFrame = f
                                    activePose = TractPose2D(phoneLabel = f.phoneLabel)
                                }
                                mirrorStatus = String.format(
                                    Locale.US,
                                    "重建完成 · %.2fs · 耗时 %d ms · 中位 F0 %.1f Hz · VTLN(%.2f/%.2f)",
                                    res.durationSec,
                                    res.totalMs,
                                    res.medianF0Hz,
                                    res.vtlnAlphaPharynx,
                                    res.vtlnAlphaOral,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                mirrorStatus = "声道重建失败: ${e.message ?: e::class.simpleName}"
                            } finally {
                                isAnalyzing = false
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = c.accent,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    val btnText = when {
                        mirrorState !is PackInstallState.Installed -> "下载声道重建包"
                        isAnalyzing -> "取消分析"
                        else -> "开始声道重建"
                    }
                    Text(btnText, style = VoxTheme.type.label.copy(color = MaterialTheme.colorScheme.onPrimary))
                }

                val currentRes = analysisResult
                if (currentRes != null) {
                    OutlinedButton(
                        onClick = {
                            if (isPlaying) {
                                playbackJob?.cancel()
                                audioPlayer.stop()
                                isPlaying = false
                                playbackProgress = null
                                return@OutlinedButton
                            }
                            playbackJob = scope.launch {
                                try {
                                    isPlaying = true
                                    val totalSec = currentRes.pcmPlayback24k.size / 24000.0
                                    val frames = currentRes.tractFrames25fps
                                    val spans = currentRes.alignedPhones
                                    audioPlayer.play24k(
                                        pcm24k = currentRes.pcmPlayback24k,
                                        speedRatio = 1.0f,
                                        onProgressSec = { sec ->
                                            if (totalSec > 0.0) {
                                                playbackProgress = (sec / totalSec).toFloat().coerceIn(0f, 1f)
                                            }
                                            if (frames.isNotEmpty()) {
                                                val fIdx = (sec * 25.0).roundToInt().coerceIn(0, frames.lastIndex)
                                                val f = frames[fIdx]
                                                activeVtlFrame = f
                                                activePose = TractPose2D(phoneLabel = f.phoneLabel)
                                            }
                                            val f50 = (sec * 50.0).toInt()
                                            val match = spans.indexOfFirst { f50 in it.startFrame50Hz until it.endFrame50Hz }
                                            if (match >= 0) selectedSpanIdx = match
                                        },
                                    )
                                } finally {
                                    isPlaying = false
                                    playbackProgress = null
                                }
                            }
                        },
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            text = if (isPlaying) "停止回放" else "回放同步",
                            style = VoxTheme.type.label.copy(color = c.accent),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(text = mirrorStatus, style = VoxTheme.type.metricMono.copy(color = c.muted))

            val resPhones = analysisResult?.alignedPhones.orEmpty()
            if (resPhones.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text("音素强制对齐时间轴（点击跳转对应构音帧）", style = VoxTheme.type.label)
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    resPhones.forEachIndexed { idx, span ->
                        val selected = idx == selectedSpanIdx
                        Surface(
                            onClick = {
                                selectedSpanIdx = idx
                                val frames = analysisResult?.tractFrames25fps.orEmpty()
                                if (frames.isNotEmpty()) {
                                    val mid25 = ((span.startFrame50Hz + span.endFrame50Hz) / 4)
                                        .coerceIn(0, frames.lastIndex)
                                    val f = frames[mid25]
                                    activeVtlFrame = f
                                    activePose = TractPose2D(phoneLabel = span.ipa)
                                }
                            },
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) c.selected else c.surfaceSub,
                            border = BorderStroke(1.dp, if (selected) c.accent else c.border),
                        ) {
                            Text(
                                text = span.ipa,
                                style = VoxTheme.type.ipaCard,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }

        // 3. Opt-in Consent-Gated Voice Clone Extension (Vox2Spk-Lite)
        VoxCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (!voiceCloneConsent) {
                            showVoiceCloneConsentDialog = true
                        } else {
                            voiceCloneExpanded = !voiceCloneExpanded
                        }
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(ModelPackId.VOICE_CLONE.titleZh, style = VoxTheme.type.dialectHead)
                    Text(
                        text = when {
                            !voiceCloneConsent -> "默认折叠 · 需确认声纹合规声明后解锁"
                            customSpeaker != null -> "已解锁 · 自定义音色就绪（已在合成页可选）"
                            else -> "已解锁 · 点击${if (voiceCloneExpanded) "收起" else "展开"}提取 512 维声纹"
                        },
                        style = VoxTheme.type.label,
                    )
                }
                VoxPill(
                    text = if (voiceCloneConsent) {
                        if (voiceCloneExpanded) "收起" else "已解锁"
                    } else {
                        "解锁"
                    },
                    selected = voiceCloneConsent,
                    onClick = {
                        if (!voiceCloneConsent) {
                            showVoiceCloneConsentDialog = true
                        } else {
                            voiceCloneExpanded = !voiceCloneExpanded
                        }
                    },
                )
            }
            if (voiceCloneConsent && voiceCloneExpanded) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = ModelPackId.VOICE_CLONE.subtitleZh, style = VoxTheme.type.body)
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            if (voiceCloneState !is PackInstallState.Installed) {
                                onOpenPackManager()
                                return@Button
                            }
                            val audio = capturedAudio
                            if (audio == null) {
                                voiceCloneStatus = "请先在上方录制或导入不少于 0.5 秒的语音样本"
                                return@Button
                            }
                            scope.launch {
                                voiceCloneStatus = "正在端侧提取 512 维说话人嵌入..."
                                runCatching {
                                    val pcm16 = AudioFrontend16kImpl.resampleMono(
                                        audio.first,
                                        audio.second,
                                        AudioFrontend16kImpl.SAMPLE_RATE_16K,
                                    )
                                    vox2SpkEncoder.extractAndSave(pcm16)
                                }.onSuccess {
                                    voiceCloneStatus = "提取完成，已存入“自定义音色”并在合成工作台生效"
                                }.onFailure { err ->
                                    voiceCloneStatus = "提取失败: ${err.message ?: err::class.simpleName}"
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = c.accent,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text(
                            text = if (voiceCloneState is PackInstallState.Installed) "提取当前音频音色" else "下载声纹扩展包",
                            style = VoxTheme.type.label.copy(color = MaterialTheme.colorScheme.onPrimary),
                        )
                    }
                    if (customSpeaker != null) {
                        OutlinedButton(
                            onClick = {
                                vox2SpkEncoder.clearCustomSpeaker()
                                voiceCloneStatus = "已清除本地自定义音色"
                            },
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text("清除音色", style = VoxTheme.type.label)
                        }
                    }
                }
                voiceCloneStatus?.let { msg ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(msg, style = VoxTheme.type.metricMono.copy(color = c.muted))
                }
            }
        }

        // 4. Collapsible Runtime Diagnostics & Probes
        VoxCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { diagExpanded = !diagExpanded },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VoxSectionHeader(title = "端侧运行时诊断与探针")
                VoxPill(
                    text = if (diagExpanded) "收起" else "展开",
                    selected = diagExpanded,
                    onClick = { diagExpanded = !diagExpanded },
                )
            }
            if (diagExpanded) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                swiftProbeStatus = "正在执行 SwiftF0 (135 KB ONNX)..."
                                runCatching {
                                    val sr = 16000
                                    val pcm = FloatArray(sr) { i ->
                                        (0.35 * sin(2.0 * PI * 220.0 * i / sr)).toFloat()
                                    }
                                    swiftF0Tracker.estimatePitch(pcm)
                                }.onSuccess { res ->
                                    val valid = res.f0Hz.indices
                                        .filter { res.f0Hz[it] > 40f && res.confidence[it] > 0.45f }
                                        .map { res.f0Hz[it] }
                                        .sorted()
                                    val median = if (valid.isNotEmpty()) valid[valid.size / 2] else 0f
                                    swiftProbeStatus = "SwiftF0 通过: ${res.f0Hz.size} 帧, 中位 F0=${"%.1f".format(median)} Hz"
                                    diag = withContext(Dispatchers.IO) { sessionManager.diagnosticInfo() }
                                }.onFailure { err ->
                                    swiftProbeStatus = "SwiftF0 失败: ${err.message}"
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text("实测 SwiftF0", style = VoxTheme.type.label)
                    }

                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                qtaProbeStatus = "正在执行 Float64 qTA..."
                                runCatching {
                                    val step = DoubleArray(50) { if (it < 20) 0.0 else 1.0 }
                                    sessionManager.runQtaProbe(step, 0.02, 0.022)
                                }.onSuccess { out ->
                                    qtaProbeStatus = "C++17 qTA3 通过: len=${out.size}, tail=${"%.5f".format(out.last())}"
                                }.onFailure { err ->
                                    qtaProbeStatus = "Native qTA 不可用: ${err.message}"
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text("实测 C++ qTA3", style = VoxTheme.type.label)
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text("SwiftF0 状态: $swiftProbeStatus", style = VoxTheme.type.metricMono)
                Text("Native DSP 状态: $qtaProbeStatus", style = VoxTheme.type.metricMono)
                Spacer(modifier = Modifier.height(6.dp))
                val d = diag
                if (d == null) {
                    Text("正在后台初始化诊断信息...", style = VoxTheme.type.label)
                } else {
                    DiagRow("设备主 ABI", d.primaryAbi)
                    DiagRow("ONNX Runtime", d.ortVersion)
                    DiagRow("XNNPACK EP", if (d.xnnpackSupported) "支持并已启用" else "回退标准 CPU EP")
                    DiagRow("C++17 Native DSP", "${d.nativeDspAvailable} · ${d.nativeDspAbi}")
                    DiagRow("Native 引擎标识", d.nativeDspTag)
                    DiagRow("当前会话估算 RAM", "${"%.2f".format(d.estimatedLoadedRamMb)} MB / 220 MB 上限")
                }
            }
        }
    }

    if (showVoiceCloneConsentDialog) {
        AlertDialog(
            onDismissRequest = { showVoiceCloneConsentDialog = false },
            containerColor = c.surface,
            title = { Text("声纹与音色克隆知情同意声明", style = VoxTheme.type.dialectHead) },
            text = {
                Text(
                    text = "Vox2Spk-Lite 仅用于语音学教学、构音对比与本人授权声学研究，全部 512 维说话人特征均在本地端侧计算，不会上传任何音频或声纹数据。\n\n继续解锁即代表使用者确认：仅对本人声音或已获明确书面授权的录音样本使用音色提取功能，不用于冒充他人身份或生成欺诈性语音。",
                    style = VoxTheme.type.body,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        packManager.setVoiceCloneConsentAccepted(true)
                        voiceCloneExpanded = true
                        showVoiceCloneConsentDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = c.accent,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Text("确认并解锁", style = VoxTheme.type.label.copy(color = MaterialTheme.colorScheme.onPrimary))
                }
            },
            dismissButton = {
                TextButton(onClick = { showVoiceCloneConsentDialog = false }) {
                    Text("暂不开启", style = VoxTheme.type.label)
                }
            },
        )
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = VoxTheme.type.label)
        Text(value, style = VoxTheme.type.metricMono)
    }
}

package com.voxfigura.android.feature.synth

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.voxfigura.android.core.assets.PackManager
import com.voxfigura.android.core.design.VoxCard
import com.voxfigura.android.core.design.VoxPill
import com.voxfigura.android.core.design.VoxSectionHeader
import com.voxfigura.android.core.design.VoxTheme
import com.voxfigura.android.core.domain.CoreSynthesisResult
import com.voxfigura.android.core.domain.ModelPackId
import com.voxfigura.android.core.domain.PackInstallState
import com.voxfigura.android.core.domain.SpeakerProfile
import com.voxfigura.android.core.domain.SynthesisSyllableInput
import com.voxfigura.android.core.domain.VoqsPresetId
import com.voxfigura.android.core.domain.VtlTractFrame2D
import com.voxfigura.android.core.engine.AudioTrack24kPlayer
import com.voxfigura.android.core.engine.CoreSynthesisPipeline
import com.voxfigura.android.core.engine.Vox2SpkEncoder
import com.voxfigura.android.core.engine.VtlGeometryEngine
import com.voxfigura.android.core.g2p.QuickJsG2pEngine
import com.voxfigura.android.core.tract2d.SagittalTractCanvas
import com.voxfigura.android.core.tract2d.TractPose2D
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

private val IPA_STARTER_KEYS: List<Pair<String, String>> = listOf(
    "p" to "p", "t" to "t", "k" to "k", "t͡ɕ" to "t͡ɕ", "ʂ" to "ʂ", "ɕ" to "ɕ", "ŋ" to "ŋ",
    "i" to "i", "y" to "y", "u" to "u", "ə" to "ə", "a" to "a", "ɑ" to "ɑ",
    "ʰ" to "ʰ", "◌̃" to "\u0303", "ː" to "ː", "˥" to "˥", "˧˥" to "˧˥", "˨˩˦" to "˨˩˦", "˥˩" to "˥˩",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SynthScreen(
    inputText: String,
    onInputTextChange: (String) -> Unit,
    g2pEngine: QuickJsG2pEngine,
    packManager: PackManager,
    vtlGeometryEngine: VtlGeometryEngine,
    synthesisPipeline: CoreSynthesisPipeline,
    audioPlayer: AudioTrack24kPlayer,
    onOpenPackManager: () -> Unit,
    modifier: Modifier = Modifier,
    vox2SpkEncoder: Vox2SpkEncoder? = null,
) {
    val c = VoxTheme.colors
    val scope = rememberCoroutineScope()
    val packStates by packManager.states.collectAsState()
    val coreSynthState = packStates[ModelPackId.CORE_SYNTH] ?: PackInstallState.NotInstalled
    val customSpeaker = vox2SpkEncoder?.customSpeaker?.collectAsState()?.value

    var ipaOutput by remember { mutableStateOf("") }
    var ipaTokens by remember { mutableStateOf<List<String>>(emptyList()) }
    var structuredSyllables by remember { mutableStateOf<List<SynthesisSyllableInput>>(emptyList()) }
    var selectedTokenIdx by remember { mutableIntStateOf(-1) }
    var activeVoqs by remember { mutableStateOf(VoqsPresetId.MODAL) }
    var speakerProfile by remember { mutableStateOf(SpeakerProfile.MALE_JD2) }
    var useCustomSpeaker by remember { mutableStateOf(false) }
    var speed by remember { mutableFloatStateOf(1.0f) }
    var activePose by remember { mutableStateOf(TractPose2D(phoneLabel = "ə")) }
    var activeVtlFrame by remember { mutableStateOf<VtlTractFrame2D?>(null) }
    var playbackProgress by remember { mutableStateOf<Float?>(null) }
    var lastResult by remember { mutableStateOf<CoreSynthesisResult?>(null) }
    var lastSynthesisKey by remember { mutableStateOf("") }
    var isSynthesizing by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var statusNote by remember { mutableStateOf("G2P 就绪（QuickJS 离线词库）") }

    val activeCustomEmb = if (useCustomSpeaker) customSpeaker?.embedding512 else null
    val currentSynthKey = remember(structuredSyllables, speakerProfile, useCustomSpeaker, activeCustomEmb, activeVoqs, speed) {
        "${structuredSyllables.hashCode()}:${speakerProfile.id}:$useCustomSpeaker:${activeCustomEmb?.hashCode() ?: 0}:${activeVoqs.name}:$speed"
    }

    DisposableEffect(Unit) {
        onDispose {
            activeJob?.cancel()
            audioPlayer.stop()
        }
    }

    LaunchedEffect(currentSynthKey) {
        if (lastSynthesisKey.isNotEmpty() && lastSynthesisKey != currentSynthKey) {
            lastResult = null
            if (!isSynthesizing) {
                playbackProgress = null
            }
        }
    }

    LaunchedEffect(selectedTokenIdx, ipaTokens, isPlaying) {
        if (!isPlaying && selectedTokenIdx in ipaTokens.indices) {
            val ph = ipaTokens[selectedTokenIdx]
            activePose = estimateTractPose(ph)
            runCatching {
                vtlGeometryEngine.evalIpaPose(ph)
            }.onSuccess { frame ->
                activeVtlFrame = frame
            }
        }
    }

    LaunchedEffect(inputText) {
        activeJob?.cancel()
        audioPlayer.stop()
        isPlaying = false
        isSynthesizing = false
        playbackProgress = null
        lastResult = null
        lastSynthesisKey = ""

        val text = inputText.trim()
        if (text.isEmpty()) {
            ipaOutput = ""
            ipaTokens = emptyList()
            structuredSyllables = emptyList()
            selectedTokenIdx = -1
            activePose = TractPose2D(phoneLabel = "ə")
            activeVtlFrame = runCatching { vtlGeometryEngine.evalIpaPose("ə") }.getOrNull()
            statusNote = "请输入汉字、英文或 [IPA]"
            return@LaunchedEffect
        }
        if (text.startsWith("[") && text.endsWith("]") && text.length >= 2) {
            val rawIpa = text.removeSurrounding("[", "]").trim()
            ipaOutput = rawIpa
            statusNote = "直接 IPA 严式模式"
            val tokenized = runCatching { g2pEngine.tokenizeIpa(rawIpa) }
                .getOrElse { if (rawIpa.isBlank()) emptyList() else rawIpa.split(Regex("\\s+")) }
                .filter { it.isNotBlank() }
            ipaTokens = tokenized
            structuredSyllables = buildDirectIpaSyllables(rawIpa, tokenized, g2pEngine)
            selectedTokenIdx = if (tokenized.isNotEmpty()) 0 else -1
            if (tokenized.isNotEmpty()) {
                activePose = estimateTractPose(tokenized[0])
            }
            return@LaunchedEffect
        }

        val pureLatin = text.all { it.code < 128 && (it.isLetter() || it.isWhitespace() || it in "-'.,!?") } &&
            text.any { it.isLetter() }
        if (pureLatin) {
            runCatching {
                g2pEngine.lookupEnglish(text)
            }.onSuccess { res ->
                ipaOutput = res.ipa
                statusNote = "英语 CMUdict 转写 · ${res.syllables.size} 词"
                val tokenized = runCatching { g2pEngine.tokenizeIpa(res.ipa) }
                    .getOrElse { res.syllables.filter { it.isNotBlank() } }
                    .filter { it.isNotBlank() }
                ipaTokens = tokenized
                val wordChunks = res.ipa.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                structuredSyllables = if (wordChunks.isNotEmpty()) {
                    wordChunks.map { chunk ->
                        val phones = runCatching { g2pEngine.tokenizeIpa(stripToneAndStressMarkers(chunk)) }
                            .getOrElse { listOf(stripToneAndStressMarkers(chunk)) }
                            .filter { it.isNotBlank() }
                        SynthesisSyllableInput(
                            text = chunk,
                            phones = phones.ifEmpty { listOf("ə") },
                            tone = if ('ˈ' in chunk) "1" else if ('ˌ' in chunk) "2" else "0",
                            langHint = "en",
                        )
                    }
                } else {
                    emptyList()
                }
                selectedTokenIdx = if (tokenized.isNotEmpty()) 0 else -1
                if (tokenized.isNotEmpty()) {
                    activePose = estimateTractPose(tokenized[0])
                }
            }.onFailure { err ->
                structuredSyllables = emptyList()
                statusNote = "英语转写失败: ${err.message}"
            }
        } else {
            runCatching {
                g2pEngine.convertMandarin(text, "Standard Chinese (Beijing)严", true)
            }.onSuccess { res ->
                ipaOutput = res.ipa
                statusNote = "普通话严式记音 · ${res.tokens.size} 字符"
                val tokenized = runCatching { g2pEngine.tokenizeIpa(res.ipa) }
                    .getOrElse { res.tokens.map { it.ipa }.filter { it.isNotBlank() } }
                    .filter { it.isNotBlank() }
                ipaTokens = tokenized
                structuredSyllables = res.tokens.mapNotNull { tok ->
                    val cleanIpa = stripToneAndStressMarkers(tok.ipa)
                    if (cleanIpa.isBlank()) {
                        null
                    } else {
                        val phones = runCatching { g2pEngine.tokenizeIpa(cleanIpa) }
                            .getOrElse { listOf(cleanIpa) }
                            .map { stripToneAndStressMarkers(it) }
                            .filter { it.isNotBlank() }
                        SynthesisSyllableInput(
                            text = tok.char,
                            phones = phones.ifEmpty { listOf("ə") },
                            tone = when {
                                tok.tone in 1..4 -> tok.tone.toString()
                                tok.tone == 5 -> "0"
                                else -> inferMandarinToneFromIpa(tok.ipa)
                            },
                            langHint = "zh",
                        )
                    }
                }
                selectedTokenIdx = if (tokenized.isNotEmpty()) 0 else -1
                if (tokenized.isNotEmpty()) {
                    activePose = estimateTractPose(tokenized[0])
                }
            }.onFailure { err ->
                structuredSyllables = emptyList()
                statusNote = "转写失败: ${err.message}"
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
        if (coreSynthState !is PackInstallState.Installed) {
            Surface(
                onClick = onOpenPackManager,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = c.selected,
                border = BorderStroke(1.dp, c.accent),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "核心神经合成包未安装 (80.14 MiB)，当前可离线查音转写，点击下载",
                        style = VoxTheme.type.label.copy(color = c.accent),
                        modifier = Modifier.weight(1f),
                    )
                    Text("去下载", style = VoxTheme.type.label.copy(color = c.accent, fontWeight = FontWeight.Bold))
                }
            }
        }

        // 1. 2D Sagittal Vocal Tract Stage
        SagittalTractCanvas(
            pose = activePose,
            vtlFrame = activeVtlFrame,
            playbackProgress = playbackProgress,
        )

        // 2. Playback, Speaker & Speed Strip
        VoxCard(contentPadding = PaddingValues(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    listOf(0.4f to "0.4x", 0.7f to "0.7x", 1.0f to "1.0x").forEach { (ratio, label) ->
                        VoxPill(
                            text = label,
                            selected = speed == ratio,
                            onClick = { speed = ratio },
                        )
                    }
                    SpeakerProfile.entries.forEach { profile ->
                        VoxPill(
                            text = profile.labelZh,
                            selected = !useCustomSpeaker && speakerProfile == profile,
                            onClick = {
                                useCustomSpeaker = false
                                speakerProfile = profile
                            },
                        )
                    }
                    if (customSpeaker != null) {
                        VoxPill(
                            text = customSpeaker.labelZh,
                            selected = useCustomSpeaker,
                            onClick = { useCustomSpeaker = true },
                        )
                    }
                }
                Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                Button(
                    onClick = {
                        if (coreSynthState !is PackInstallState.Installed) {
                            onOpenPackManager()
                            return@Button
                        }
                        if (isPlaying || isSynthesizing) {
                            activeJob?.cancel()
                            audioPlayer.stop()
                            isPlaying = false
                            isSynthesizing = false
                            playbackProgress = null
                            statusNote = "已停止"
                            return@Button
                        }
                        if (structuredSyllables.isEmpty()) {
                            statusNote = "没有可合成的音节"
                            return@Button
                        }
                        activeJob = scope.launch {
                            try {
                                val cached = if (lastSynthesisKey == currentSynthKey) lastResult else null
                                val result = if (cached != null) {
                                    cached
                                } else {
                                    isSynthesizing = true
                                    synthesisPipeline.synthesize(
                                        syllables = structuredSyllables,
                                        speakerProfile = speakerProfile,
                                        voqsPreset = activeVoqs,
                                        baseF0Hz = speakerProfile.defaultBaseF0Hz,
                                        speedScale = speed,
                                        customSpeakerEmb = activeCustomEmb,
                                        onStage = { stage -> statusNote = stage },
                                    ).also { res ->
                                        lastResult = res
                                        lastSynthesisKey = currentSynthKey
                                    }
                                }
                                isSynthesizing = false
                                isPlaying = true
                                val totalSec = result.pcm24k.size / result.sampleRateHz.toDouble()
                                statusNote = String.format(
                                    Locale.US,
                                    "播放中 · %.2fs · 推理 %d ms (%s)",
                                    totalSec,
                                    result.timings.totalMs,
                                    activeVoqs.labelZh,
                                )
                                val frames = result.tractFrames25fps
                                val spans = result.track50Hz.phoneSpans
                                audioPlayer.play24k(
                                    pcm24k = result.pcm24k,
                                    speedRatio = 1.0f,
                                    onProgressSec = { sec ->
                                        if (totalSec > 0.0) {
                                            playbackProgress = (sec / totalSec).toFloat().coerceIn(0f, 1f)
                                        }
                                        if (frames.isNotEmpty()) {
                                            val fIdx = (sec * 25.0).roundToInt().coerceIn(0, frames.lastIndex)
                                            val f = frames[fIdx]
                                            activeVtlFrame = f
                                            activePose = estimateTractPose(f.phoneLabel)
                                        }
                                        val frame50 = (sec * 50.0).toInt()
                                        val span = spans.firstOrNull { frame50 in it.startFrame50Hz until it.endFrame50Hz }
                                        if (span != null) {
                                            val tokenMatch = ipaTokens.indexOfFirst { it == span.ipa }
                                            if (tokenMatch >= 0) {
                                                selectedTokenIdx = tokenMatch
                                            }
                                        }
                                    },
                                )
                                if (frames.isNotEmpty()) {
                                    activeVtlFrame = frames.first()
                                }
                                statusNote = String.format(
                                    Locale.US,
                                    "合成完成 %.2fs · 耗时 %d ms (%s)",
                                    totalSec,
                                    result.timings.totalMs,
                                    activeVoqs.labelZh,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                statusNote = "合成失败: ${e.message ?: e::class.simpleName}"
                            } finally {
                                isSynthesizing = false
                                isPlaying = false
                                playbackProgress = null
                            }
                        }
                    },
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = c.accent,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    val ctaLabel = when {
                        coreSynthState !is PackInstallState.Installed -> "下载模型出声"
                        isPlaying -> "停止播放"
                        isSynthesizing -> "取消合成"
                        lastSynthesisKey == currentSynthKey && lastResult != null -> "重放试听"
                        else -> "合成试听"
                    }
                    Text(
                        text = ctaLabel,
                        style = VoxTheme.type.label.copy(color = MaterialTheme.colorScheme.onPrimary),
                    )
                }
            }
        }

        // 3. Text / IPA Dual Display
        VoxCard {
            VoxSectionHeader(title = "文本 / 严式 IPA 输入", trailing = statusNote)
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = inputText,
                onValueChange = onInputTextChange,
                textStyle = VoxTheme.type.ipaCard,
                placeholder = { Text("输入中文、英文或 [IPA]，如 语音合成 / [pʰa˥]", style = VoxTheme.type.label) },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 3,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = if (ipaOutput.isBlank()) "[—]" else "[$ipaOutput]",
                style = VoxTheme.type.ipaDisplay,
            )
            if (ipaTokens.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ipaTokens.forEachIndexed { idx, ph ->
                        val selected = idx == selectedTokenIdx
                        Surface(
                            onClick = {
                                selectedTokenIdx = idx
                                activePose = estimateTractPose(ph)
                            },
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) c.selected else c.surfaceSub,
                            border = BorderStroke(1.dp, if (selected) c.accent else c.border),
                        ) {
                            Text(
                                text = ph,
                                style = VoxTheme.type.ipaCard,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }

        // 4. VoQS Voice Quality Capsules (tag rendered in PTBIPAPlus)
        VoxCard {
            VoxSectionHeader(title = "发声态胶囊（VoQS）", trailing = activeVoqs.labelZh)
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                VoqsPresetId.entries.forEach { preset ->
                    VoxPill(
                        leadingIpa = preset.tag,
                        text = preset.labelZh,
                        selected = preset == activeVoqs,
                        onClick = { activeVoqs = preset },
                    )
                }
            }
        }

        // 5. Touch IPA Keypad (bracket- & grapheme-aware)
        VoxCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("触控 IPA 快捷盘", style = VoxTheme.type.label)
                OutlinedButton(
                    onClick = {
                        onInputTextChange(backspaceIpaAware(inputText))
                    },
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text("退格", style = VoxTheme.type.label)
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IPA_STARTER_KEYS.forEach { (displayLabel, insertSeq) ->
                    Surface(
                        onClick = {
                            onInputTextChange(insertIpaUnit(inputText, ipaOutput, insertSeq))
                        },
                        modifier = Modifier
                            .defaultMinSize(minWidth = 44.dp, minHeight = 44.dp)
                            .heightIn(min = 44.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = c.surfaceSub,
                        border = BorderStroke(1.dp, c.border),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = displayLabel,
                                style = VoxTheme.type.ipaCard,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun insertIpaUnit(currentInput: String, currentIpa: String, key: String): String {
    val trimmed = currentInput.trim()
    return when {
        trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length >= 2 ->
            trimmed.dropLast(1) + key + "]"
        currentIpa.isNotBlank() ->
            "[$currentIpa$key]"
        else ->
            "[$key]"
    }
}

private fun backspaceIpaAware(currentInput: String): String {
    if (currentInput.isEmpty()) return ""
    if (currentInput.startsWith("[") && currentInput.endsWith("]") && currentInput.length >= 2) {
        val inner = currentInput.substring(1, currentInput.length - 1)
        if (inner.isEmpty()) return ""
        val trimmedInner = dropLastGrapheme(inner)
        return if (trimmedInner.isEmpty()) "" else "[$trimmedInner]"
    }
    return dropLastCodePoint(currentInput)
}

private fun dropLastGrapheme(s: String): String {
    if (s.isEmpty()) return ""
    var end = s.length
    while (end > 0) {
        val cp = s.codePointBefore(end)
        val count = Character.charCount(cp)
        end -= count
        val type = Character.getType(cp)
        val isCombiningOrTie = type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt() ||
            cp == 0x0361 || cp == 0x035C
        if (!isCombiningOrTie) break
    }
    return s.substring(0, end)
}

private fun dropLastCodePoint(s: String): String {
    if (s.isEmpty()) return ""
    val cp = s.codePointBefore(s.length)
    return s.substring(0, s.length - Character.charCount(cp))
}

private fun estimateTractPose(ipa: String): TractPose2D {
    val nasal = if (ipa.any { it in "mnɲŋɳɴ\u0303" }) 0.85f else 0.0f
    val front = when {
        ipa.any { it in "pbvmfɸβtdθðszlɾrniɪeɛæyøœ" } -> 0.82f
        ipa.any { it in "ɕʑtɕdʑjɲçʝ" } -> 0.68f
        ipa.any { it in "kgŋxɣɰuʊoɔɑɒɯʌ" } -> 0.24f
        else -> 0.50f
    }
    val high = when {
        ipa.any { it in "iuɨʉɯyptkɕsxçf" } -> 0.82f
        ipa.any { it in "eoøɵɤə" } -> 0.52f
        else -> 0.22f
    }
    return TractPose2D(
        phoneLabel = ipa,
        tongueFront = front,
        tongueHigh = high,
        velumOpen = nasal,
        jawOpen = 1.0f - high * 0.55f,
    )
}

private val TONE_AND_STRESS_REGEX = Regex("[˥˦˧˨˩꜒꜓꜔꜕꜖0-5ˈˌ]")

private fun stripToneAndStressMarkers(ipa: String): String {
    return ipa.replace(TONE_AND_STRESS_REGEX, "").trim()
}

private fun inferMandarinToneFromIpa(ipa: String): String {
    val chao = ipa.filter { it in "˥˦˧˨˩" }
    return when (chao) {
        "˥", "˥˥" -> "1"
        "˧˥", "˨˥" -> "2"
        "˨˩˦", "˨˩", "˨˩˩" -> "3"
        "˥˩", "˥˧" -> "4"
        "" -> "0"
        else -> "1"
    }
}

private suspend fun buildDirectIpaSyllables(
    rawIpa: String,
    tokenizedFallback: List<String>,
    g2pEngine: QuickJsG2pEngine,
): List<SynthesisSyllableInput> {
    val chunks = rawIpa.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    if (chunks.isEmpty()) return emptyList()
    val result = chunks.mapNotNull { chunk ->
        val clean = stripToneAndStressMarkers(chunk)
        if (clean.isBlank()) {
            null
        } else {
            val phones = runCatching { g2pEngine.tokenizeIpa(clean) }
                .getOrElse { listOf(clean) }
                .map { stripToneAndStressMarkers(it) }
                .filter { it.isNotBlank() }
            val tone = inferMandarinToneFromIpa(chunk).takeIf { chunk.any { ch -> ch in "˥˦˧˨˩" } }
                ?: chunk.lastOrNull { it in '1'..'5' }?.toString()
                ?: "0"
            SynthesisSyllableInput(
                text = chunk,
                phones = phones.ifEmpty { listOf("ə") },
                tone = tone,
                langHint = if (tone in listOf("1", "2", "3", "4", "5")) "zh" else "ipa",
            )
        }
    }
    if (result.isNotEmpty()) return result
    val fallbackPhones = tokenizedFallback.map { stripToneAndStressMarkers(it) }.filter { it.isNotBlank() }
    return if (fallbackPhones.isEmpty()) {
        emptyList()
    } else {
        listOf(SynthesisSyllableInput(text = rawIpa, phones = fallbackPhones, tone = "0", langHint = "ipa"))
    }
}

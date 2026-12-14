package com.voxfigura.android.feature.ipa

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxfigura.android.core.assets.PackManager
import com.voxfigura.android.core.design.VoxCard
import com.voxfigura.android.core.design.VoxPill
import com.voxfigura.android.core.design.VoxSectionHeader
import com.voxfigura.android.core.design.VoxTheme
import com.voxfigura.android.core.domain.ModelPackId
import com.voxfigura.android.core.domain.PackInstallState
import com.voxfigura.android.core.domain.SpeakerProfile
import com.voxfigura.android.core.domain.SynthesisSyllableInput
import com.voxfigura.android.core.domain.VoqsPresetId
import com.voxfigura.android.core.domain.VtlTractFrame2D
import com.voxfigura.android.core.engine.AudioTrack24kPlayer
import com.voxfigura.android.core.engine.CoreSynthesisPipeline
import com.voxfigura.android.core.engine.VtlGeometryEngine
import com.voxfigura.android.core.tract2d.SagittalTractCanvas
import com.voxfigura.android.core.tract2d.TractPose2D
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

@Serializable
data class IpaCatalogEntry(
    val id: String,
    val system: String,
    val section: String = "",
    val display: String,
    val insertText: String = "",
    val codePoints: List<String> = emptyList(),
    val nameZh: String = "",
    val nameEn: String = "",
    val descriptionZh: String = "",
    val usageZh: String = "",
    val contrastZh: String = "",
)

@Serializable
private data class IpaCatalogFile(
    val version: String = "",
    val total: Int = 0,
    val entries: List<IpaCatalogEntry> = emptyList(),
)

private enum class IpaFilterTab(val labelZh: String, val match: (IpaCatalogEntry) -> Boolean) {
    ALL("全部 (655)", { true }),
    CONSONANTS("辅音", { it.system == "ipa" && (it.section == "pulmonic" || it.section == "nonpulmonic" || it.section == "other") }),
    COMBINATIONS("组合与塞擦", { it.system == "ipa" && it.section == "combinations" }),
    VOWELS("元音", { it.system == "ipa" && it.section == "vowels" }),
    DIACRITICS("附加与超音段", { it.system == "ipa" && (it.section == "diacritics" || it.section == "suprasegmentals" || it.section == "tones") }),
    EXTIPA_VOQS("extIPA · VoQS", { it.system == "extipa" || it.system == "voqs" }),
}

private fun localizeSectionHeading(system: String, section: String): String = when (system to section) {
    "ipa" to "pulmonic" -> "IPA · 肺部气流辅音"
    "ipa" to "nonpulmonic" -> "IPA · 非肺部气流辅音"
    "ipa" to "combinations" -> "IPA · 组合与塞擦音"
    "ipa" to "other" -> "IPA · 其他辅音符号"
    "ipa" to "vowels" -> "IPA · 元音"
    "ipa" to "diacritics" -> "IPA · 附加符号"
    "ipa" to "suprasegmentals" -> "IPA · 超音段特征"
    "ipa" to "tones" -> "IPA · 声调与语调符号"
    "voqs" to "voice-quality" -> "VoQS · 发声态记音符号"
    else -> "${system.uppercase()} · ${section.ifBlank { "常规" }}"
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun IpaPlusScreen(
    packManager: PackManager,
    vtlGeometryEngine: VtlGeometryEngine,
    synthesisPipeline: CoreSynthesisPipeline,
    audioPlayer: AudioTrack24kPlayer,
    onOpenPackManager: () -> Unit,
    onInsertSymbolToSynth: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = VoxTheme.colors
    val scope = rememberCoroutineScope()
    val packStates by packManager.states.collectAsState()
    val coreSynthState = packStates[ModelPackId.CORE_SYNTH] ?: PackInstallState.NotInstalled
    var entries by remember { mutableStateOf<List<IpaCatalogEntry>>(emptyList()) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var activeTab by remember { mutableStateOf(IpaFilterTab.ALL) }
    var selectedEntry by remember { mutableStateOf<IpaCatalogEntry?>(null) }
    var sheetVtlFrame by remember { mutableStateOf<VtlTractFrame2D?>(null) }
    var sheetPlaybackProgress by remember { mutableStateOf<Float?>(null) }
    var sheetAuditionStatus by remember { mutableStateOf<String?>(null) }
    var isAuditionBusy by remember { mutableStateOf(false) }
    var auditionJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(Unit) {
        runCatching {
            val raw = packManager.readIpaCatalogJson()
            withContext(Dispatchers.Default) {
                val json = Json { ignoreUnknownKeys = true }
                json.decodeFromString<IpaCatalogFile>(raw).entries
            }
        }.onSuccess { entries = it }
            .onFailure { loadError = it.message ?: "无法加载音标库" }
    }

    val filtered = remember(entries, query, activeTab) {
        val q = query.trim().lowercase()
        entries.filter { entry ->
            activeTab.match(entry) && (
                q.isEmpty() ||
                    entry.display.lowercase().contains(q) ||
                    entry.insertText.lowercase().contains(q) ||
                    entry.nameZh.lowercase().contains(q) ||
                    entry.nameEn.lowercase().contains(q) ||
                    entry.codePoints.any { it.lowercase().contains(q) }
                )
        }
    }

    val grouped = remember(filtered) {
        filtered.groupBy { localizeSectionHeading(it.system, it.section) }
            .entries.toList()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.bgApp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            placeholder = { Text("搜索符号 / 中文名 / U+码位 / extIPA / VoQS", style = VoxTheme.type.label) },
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IpaFilterTab.entries.forEach { tab ->
                VoxPill(
                    text = tab.labelZh,
                    selected = tab == activeTab,
                    onClick = { activeTab = tab },
                )
            }
        }

        VoxSectionHeader(
            title = "国际音标表 Plus（IPA / extIPA / VoQS）",
            trailing = "${filtered.size} / ${entries.size} 项",
        )

        if (loadError != null) {
            VoxCard {
                Text(text = loadError!!, style = VoxTheme.type.body.copy(color = VoxTheme.anatomy.playheadAlert))
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(grouped, key = { it.key }) { (groupTitle, itemsInGroup) ->
                VoxCard {
                    VoxSectionHeader(title = groupTitle, trailing = "${itemsInGroup.size}")
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsInGroup.forEach { item ->
                            Surface(
                                onClick = { selectedEntry = item },
                                modifier = Modifier
                                    .widthIn(min = 52.dp, max = 104.dp)
                                    .defaultMinSize(minHeight = 48.dp),
                                shape = RoundedCornerShape(8.dp),
                                color = c.surfaceSub,
                                border = BorderStroke(1.dp, c.border),
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text(text = item.display, style = VoxTheme.type.ipaCard)
                                    if (item.nameZh.isNotBlank()) {
                                        Text(
                                            text = item.nameZh,
                                            style = VoxTheme.type.label.copy(fontSize = 10.sp),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val current = selectedEntry
    if (current != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        DisposableEffect(current.id) {
            onDispose {
                auditionJob?.cancel()
                audioPlayer.stop()
                isAuditionBusy = false
                sheetPlaybackProgress = null
                sheetAuditionStatus = null
            }
        }
        LaunchedEffect(current.id) {
            sheetVtlFrame = null
            sheetPlaybackProgress = null
            sheetAuditionStatus = null
            val probePhone = auditionPhoneForSymbol(current)
            runCatching { vtlGeometryEngine.evalIpaPose(probePhone) }
                .onSuccess { sheetVtlFrame = it }
        }
        ModalBottomSheet(
            onDismissRequest = { selectedEntry = null },
            sheetState = sheetState,
            containerColor = c.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .background(c.selected, RoundedCornerShape(10.dp))
                            .border(1.dp, c.accent, RoundedCornerShape(10.dp))
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = current.display,
                            style = VoxTheme.type.ipaDisplay.copy(fontSize = 30.sp, lineHeight = 46.sp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = current.nameZh.ifBlank { current.nameEn },
                            style = VoxTheme.type.dialectHead,
                        )
                        Text(
                            text = "${current.nameEn} · ${current.codePoints.joinToString(" ")}",
                            style = VoxTheme.type.metricMono.copy(color = c.muted),
                        )
                    }
                }

                SagittalTractCanvas(
                    pose = approximatePoseForSymbol(current),
                    vtlFrame = sheetVtlFrame,
                    playbackProgress = sheetPlaybackProgress,
                )

                sheetAuditionStatus?.let { msg ->
                    Text(
                        text = msg,
                        style = VoxTheme.type.metricMono.copy(color = c.muted),
                    )
                }

                if (current.descriptionZh.isNotBlank()) {
                    Text(text = current.descriptionZh, style = VoxTheme.type.body)
                }
                if (current.usageZh.isNotBlank()) {
                    Text(text = "用法示例：${current.usageZh}", style = VoxTheme.type.label.copy(color = c.text))
                }
                if (current.contrastZh.isNotBlank()) {
                    Text(
                        text = current.contrastZh,
                        style = VoxTheme.type.label.copy(color = c.muted),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            if (coreSynthState !is PackInstallState.Installed) {
                                onOpenPackManager()
                                return@OutlinedButton
                            }
                            if (isAuditionBusy) {
                                auditionJob?.cancel()
                                audioPlayer.stop()
                                isAuditionBusy = false
                                sheetPlaybackProgress = null
                                sheetAuditionStatus = "已停止"
                                return@OutlinedButton
                            }
                            auditionJob = scope.launch {
                                try {
                                    isAuditionBusy = true
                                    val probePhone = auditionPhoneForSymbol(current)
                                    val voqs = auditionVoqsForSymbol(current)
                                    val syllable = SynthesisSyllableInput(
                                        text = probePhone,
                                        phones = listOf(probePhone),
                                        tone = "1",
                                        langHint = "ipa",
                                    )
                                    sheetAuditionStatus = "正在合成单音 [$probePhone]..."
                                    val res = synthesisPipeline.synthesize(
                                        syllables = listOf(syllable),
                                        speakerProfile = SpeakerProfile.MALE_JD2,
                                        voqsPreset = voqs,
                                        baseF0Hz = SpeakerProfile.MALE_JD2.defaultBaseF0Hz,
                                        speedScale = 0.85f,
                                    )
                                    val totalSec = res.pcm24k.size / res.sampleRateHz.toDouble()
                                    val frames = res.tractFrames25fps
                                    sheetAuditionStatus = "单音试听 [$probePhone] · ${voqs.labelZh}"
                                    audioPlayer.play24k(
                                        pcm24k = res.pcm24k,
                                        speedRatio = 1.0f,
                                        onProgressSec = { sec ->
                                            if (totalSec > 0.0) {
                                                sheetPlaybackProgress = (sec / totalSec).toFloat().coerceIn(0f, 1f)
                                            }
                                            if (frames.isNotEmpty()) {
                                                val idx = (sec * 25.0).roundToInt().coerceIn(0, frames.lastIndex)
                                                sheetVtlFrame = frames[idx]
                                            }
                                        },
                                    )
                                    if (frames.isNotEmpty()) {
                                        sheetVtlFrame = frames[frames.size / 2]
                                    }
                                    sheetAuditionStatus = "试听完成 (${res.timings.totalMs} ms)"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    sheetAuditionStatus = "试听失败: ${e.message ?: e::class.simpleName}"
                                } finally {
                                    isAuditionBusy = false
                                    sheetPlaybackProgress = null
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        val label = when {
                            coreSynthState !is PackInstallState.Installed -> "下载模型试听"
                            isAuditionBusy -> "停止试听"
                            else -> "试听单音"
                        }
                        Text(label, style = VoxTheme.type.label.copy(color = c.accent))
                    }

                    Spacer(modifier = Modifier.width(2.dp))

                    Button(
                        onClick = {
                            val symbol = current.insertText.ifBlank { current.display }
                            onInsertSymbolToSynth(symbol)
                            selectedEntry = null
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = c.accent,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text(
                            "写入合成工作台",
                            style = VoxTheme.type.label.copy(
                                color = MaterialTheme.colorScheme.onPrimary,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

private fun approximatePoseForSymbol(entry: IpaCatalogEntry): TractPose2D {
    val label = entry.insertText.ifBlank { entry.display }
    val nasal = if (label.any { it in "mnɲŋɳɴ\u0303" }) 0.85f else 0.0f
    val front = when {
        label.any { it in "pbvmfɸβtdθðszlɾrniɪeɛæyøœ" } -> 0.82f
        label.any { it in "ɕʑtɕdʑjɲçʝ" } -> 0.68f
        label.any { it in "kgŋxɣɰuʊoɔɑɒɯʌ" } -> 0.24f
        else -> 0.50f
    }
    val high = when {
        label.any { it in "iuɨʉɯyptkɕsxçf" } -> 0.82f
        label.any { it in "eoøɵɤə" } -> 0.52f
        else -> 0.22f
    }
    return TractPose2D(
        phoneLabel = label,
        tongueFront = front,
        tongueHigh = high,
        velumOpen = nasal,
        jawOpen = 1.0f - high * 0.6f,
    )
}

private fun auditionVoqsForSymbol(entry: IpaCatalogEntry): VoqsPresetId {
    if (entry.system != "voqs") return VoqsPresetId.MODAL
    val key = (entry.id + " " + entry.display + " " + entry.nameEn).lowercase()
    return when {
        "whispery_creaky_falsetto" in key || "f̰̣" in key -> VoqsPresetId.WHISPERY_CREAKY_FALSETTO
        "whispery_falsetto" in key || "f̣" in key -> VoqsPresetId.WHISPERY_FALSETTO
        "creaky_falsetto" in key || "f̰" in key -> VoqsPresetId.CREAKY_FALSETTO
        "whispery_creaky" in key || "v̰̣" in key -> VoqsPresetId.WHISPERY_CREAKY
        "falsetto" in key -> VoqsPresetId.FALSETTO
        "breathy" in key -> VoqsPresetId.BREATHY
        "creaky" in key -> VoqsPresetId.CREAKY
        "creak" in key -> VoqsPresetId.CREAK
        "whispery" in key -> VoqsPresetId.WHISPERY
        "whisper" in key -> VoqsPresetId.WHISPER
        "pressed" in key || "harsh" in key -> VoqsPresetId.PRESSED
        "raised" in key -> VoqsPresetId.RAISED_LARYNX
        "lowered" in key -> VoqsPresetId.LOWERED_LARYNX
        else -> VoqsPresetId.MODAL
    }
}

private fun auditionPhoneForSymbol(entry: IpaCatalogEntry): String {
    if (entry.system == "voqs") return "a"
    val raw = (entry.insertText.ifBlank { entry.display })
        .replace("\u25CC", "")
        .replace(Regex("[˥˦˧˨˩꜒꜓꜔꜕꜖ˈˌ.|‖‿]"), "")
        .trim()
    if (raw.isEmpty()) return "ə"
    val firstCp = raw.codePointAt(0)
    val type = Character.getType(firstCp)
    val startsCombining = type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.COMBINING_SPACING_MARK.toInt() ||
        raw.first() in setOf('ʰ', 'ʷ', 'ʲ', 'ˠ', 'ˤ', 'ː', 'ˑ', '˞')
    return if (startsCombining) "a$raw" else raw
}

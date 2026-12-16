package com.voxfigura.android.feature.lexicon

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.voxfigura.android.core.design.VoxCard
import com.voxfigura.android.core.design.VoxPill
import com.voxfigura.android.core.design.VoxSectionHeader
import com.voxfigura.android.core.design.VoxTheme
import com.voxfigura.android.core.domain.ToneLabelKind
import com.voxfigura.android.core.g2p.DialectSchemeInfo
import com.voxfigura.android.core.g2p.HistoricalSchemeInfo
import com.voxfigura.android.core.g2p.QuickJsG2pEngine
import kotlinx.coroutines.launch

private data class LexiconCardItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val ipaText: String,
    val toneLabelKind: ToneLabelKind,
    val chaoContour: List<Int>,
    val altReadings: List<String> = emptyList(),
)

private val LEXICON_QUICK_EXAMPLES = listOf("天", "语音合成", "香港", "hello", "사랑")

private enum class LexiconGroup(val labelZh: String) {
    SINITIC("方言对比"),
    HISTORICAL("古汉语拟音"),
    MULTILANG("多语对照"),
}

@Composable
fun LexiconScreen(
    g2pEngine: QuickJsG2pEngine,
    onSendToSynth: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = VoxTheme.colors
    val scope = rememberCoroutineScope()

    var query by remember { mutableStateOf("天") }
    var activeGroup by remember { mutableStateOf(LexiconGroup.SINITIC) }
    var dialects by remember { mutableStateOf<List<DialectSchemeInfo>>(emptyList()) }
    var historical by remember { mutableStateOf<List<HistoricalSchemeInfo>>(emptyList()) }
    var cards by remember { mutableStateOf<List<LexiconCardItem>>(emptyList()) }
    var selectedReadings by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var isLoading by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    suspend fun runQuery() {
        val text = query.trim()
        if (text.isEmpty()) return
        isLoading = true
        errorMsg = null
        runCatching {
            val out = mutableListOf<LexiconCardItem>()
            when (activeGroup) {
                LexiconGroup.SINITIC -> {
                    val zh = g2pEngine.convertMandarin(text, "Standard Chinese (Beijing)严", true)
                    out += LexiconCardItem(
                        id = "zh-beijing",
                        title = "北京官话（标准普通话）",
                        subtitle = "北京官话严式记音 · 词典本调",
                        ipaText = zh.ipa,
                        toneLabelKind = ToneLabelKind.LEXICAL_CITATION,
                        chaoContour = extractFirstSyllableChao(zh.ipa),
                    )
                    val yue = g2pEngine.lookupCantonese(text)
                    out += LexiconCardItem(
                        id = "yue-hk",
                        title = "香港粤语",
                        subtitle = "粤拼转 Zee (1999) 严式记音",
                        ipaText = yue.ipa,
                        toneLabelKind = ToneLabelKind.LEXICAL_CITATION,
                        chaoContour = extractFirstSyllableChao(yue.ipa),
                    )
                    val targetDialects = if (dialects.isNotEmpty()) {
                        dialects.filterNot { it.catalogOnly }.map { it.id }
                    } else {
                        listOf("wuu-sh", "nan-tw", "hak-mh", "cmn-cd")
                    }
                    for (id in targetDialects) {
                        val res = g2pEngine.lookupDialect(id, text)
                        val variants = buildReadingVariants(res.perCharChoices)
                        val ipa = variants.firstOrNull() ?: "—"
                        val hasSandhiMarker = ipa.contains("(") || ipa.contains("（")
                        val kind = if (hasSandhiMarker) ToneLabelKind.RULE_SANDHI else ToneLabelKind.LEXICAL_CITATION
                        out += LexiconCardItem(
                            id = "dialect-$id",
                            title = res.dialectName,
                            subtitle = "ID: $id",
                            ipaText = ipa,
                            altReadings = variants,
                            toneLabelKind = kind,
                            chaoContour = extractFirstSyllableChao(ipa),
                        )
                    }
                }
                LexiconGroup.HISTORICAL -> {
                    val visibleHistorical = historical.filter { !it.hiddenByDefault && it.epistemicTier != "experimental" }
                    val targetSchemes = if (visibleHistorical.isNotEmpty()) {
                        visibleHistorical.map { it.id }
                    } else {
                        listOf("pboc", "sagart2019-oc", "schuessler-oc", "zhengzhang", "panwuyun", "high-tang", "zhongyuan")
                    }
                    for (id in targetSchemes) {
                        val res = g2pEngine.lookupHistorical(id, text)
                        val variants = buildReadingVariants(res.perCharChoices)
                        val ipa = variants.firstOrNull() ?: "—"
                        out += LexiconCardItem(
                            id = "hist-$id",
                            title = res.schemeName,
                            subtitle = "方案: $id",
                            ipaText = ipa,
                            altReadings = variants,
                            toneLabelKind = ToneLabelKind.HISTORICAL_RECON,
                            chaoContour = extractFirstSyllableChao(ipa),
                        )
                    }
                }
                LexiconGroup.MULTILANG -> {
                    val en = g2pEngine.lookupEnglish(text)
                    val ja = g2pEngine.lookupJapanese(text)
                    val ko = g2pEngine.lookupKorean(text)
                    val es = g2pEngine.lookupSpanish(text)
                    out += LexiconCardItem("en", "英语 (CMUdict)", "ARPAbet 转国际音标", en.ipa, ToneLabelKind.LEXICAL_TRANSCRIPTION, emptyList())
                    out += LexiconCardItem("ja", "日语（MFA + 东京高低音调）", "音拍与音调核", ja.ipa, ToneLabelKind.PITCH_ACCENT, emptyList())
                    out += LexiconCardItem("ko", "韩语（首尔 M33）", "标准语流音变严式记音", ko.ipa, ToneLabelKind.PHONOLOGICAL_RULE, emptyList())
                    out += LexiconCardItem("es", "西班牙语", "严式音位变体记音", es.ipa, ToneLabelKind.LEXICAL_TRANSCRIPTION, emptyList())
                }
            }
            out
        }.onSuccess { cards = it }
            .onFailure { errorMsg = it.message }
        isLoading = false
    }

    LaunchedEffect(activeGroup) {
        if (dialects.isEmpty() || historical.isEmpty()) {
            runCatching {
                dialects = g2pEngine.listDialectSchemes()
                historical = g2pEngine.listHistoricalSchemes()
            }
        }
        runQuery()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.bgApp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text("输入汉字 / 词语 / 假名 / 谚文 / 英文", style = VoxTheme.type.label) },
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = { scope.launch { runQuery() } },
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = c.accent,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Text(
                    text = if (isLoading) "查音中" else "对照",
                    style = VoxTheme.type.label.copy(color = MaterialTheme.colorScheme.onPrimary),
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LEXICON_QUICK_EXAMPLES.forEach { sample ->
                VoxPill(
                    text = sample,
                    selected = query.trim() == sample,
                    onClick = {
                        query = sample
                        scope.launch { runQuery() }
                    },
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LexiconGroup.entries.forEach { group ->
                VoxPill(
                    text = group.labelZh,
                    selected = group == activeGroup,
                    onClick = { activeGroup = group },
                )
            }
        }

        VoxSectionHeader(
            title = "词库已就绪 · 现代方言 / 古汉语 / 多语",
            trailing = "${dialects.count { !it.catalogOnly }} 方言 · ${historical.count { !it.hiddenByDefault && it.epistemicTier != "experimental" }} 古音",
        )

        if (errorMsg != null) {
            VoxCard {
                Text(errorMsg!!, style = VoxTheme.type.body.copy(color = VoxTheme.anatomy.playheadAlert))
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(cards, key = { it.id }) { card ->
                val activeIpa = selectedReadings[card.id]
                    ?.takeIf { card.altReadings.isEmpty() || it in card.altReadings }
                    ?: card.ipaText
                val activeChao = if (activeIpa == card.ipaText) card.chaoContour else extractFirstSyllableChao(activeIpa)
                val hasIpa = activeIpa.isNotBlank() && activeIpa != "—"
                VoxCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = card.title, style = VoxTheme.type.dialectHead)
                            Text(text = card.subtitle, style = VoxTheme.type.label)
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            VoxPill(
                                text = card.toneLabelKind.badgeZh,
                                selected = false,
                            )
                            if (activeChao.isNotEmpty()) {
                                ToneSparklineBadge(levels = activeChao)
                            }
                        }
                    }

                    if (card.altReadings.size > 1) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            card.altReadings.forEachIndexed { idx, variant ->
                                VoxPill(
                                    text = "读音 ${idx + 1}",
                                    leadingIpa = variant,
                                    selected = variant == activeIpa,
                                    onClick = { selectedReadings = selectedReadings + (card.id to variant) },
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (hasIpa) "[$activeIpa]" else "[—]",
                            style = VoxTheme.type.ipaCard,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = { onSendToSynth("[$activeIpa]") },
                            enabled = hasIpa,
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text("送入合成", style = VoxTheme.type.label.copy(color = if (hasIpa) c.accent else c.muted))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToneSparklineBadge(levels: List<Int>) {
    val c = VoxTheme.colors
    val f0Color = VoxTheme.anatomy.f0Curve
    Canvas(
        modifier = Modifier
            .size(width = 44.dp, height = 28.dp)
            .background(c.surfaceSub, RoundedCornerShape(6.dp))
            .border(1.dp, c.border, RoundedCornerShape(6.dp))
            .padding(4.dp),
    ) {
        val w = size.width
        val h = size.height
        for (lvl in listOf(0f, 0.5f, 1f)) {
            drawLine(c.border, Offset(0f, h * lvl), Offset(w, h * lvl), strokeWidth = 1f)
        }
        val pts = if (levels.size == 1) listOf(levels[0], levels[0]) else levels
        val path = Path()
        pts.forEachIndexed { idx, value ->
            val x = (idx.toFloat() / (pts.size - 1).coerceAtLeast(1)) * w
            val y = (1f - ((value.coerceIn(1, 5) - 1) / 4f)) * h
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path,
            color = f0Color,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

private fun extractFirstSyllableChao(ipa: String): List<Int> {
    val map = mapOf(
        '˩' to 1, '˨' to 2, '˧' to 3, '˦' to 4, '˥' to 5,
        '꜖' to 1, '꜕' to 2, '꜔' to 3, '꜓' to 4, '꜒' to 5,
    )
    val out = mutableListOf<Int>()
    var inToneRun = false
    for (ch in ipa) {
        if (ch == '(' || ch == '（') break
        val lvl = map[ch]
        if (lvl != null) {
            inToneRun = true
            out += lvl
        } else if (inToneRun) {
            break
        }
    }
    return out.take(4)
}

private fun buildReadingVariants(perCharChoices: List<List<String>>, maxVariants: Int = 6): List<String> {
    if (perCharChoices.isEmpty()) return emptyList()
    var combos = listOf("")
    for (choices in perCharChoices) {
        val opts = choices.filter { it.isNotBlank() }.distinct().ifEmpty { listOf("—") }
        val next = LinkedHashSet<String>(maxVariants)
        for (prefix in combos) {
            for (opt in opts) {
                val joined = if (prefix.isEmpty()) opt else "$prefix $opt"
                next.add(joined)
                if (next.size >= maxVariants) break
            }
            if (next.size >= maxVariants) break
        }
        combos = next.toList()
    }
    return combos
}

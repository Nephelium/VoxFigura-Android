package com.voxfigura.android

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import com.voxfigura.android.core.assets.PackManager
import com.voxfigura.android.core.design.VoxCard
import com.voxfigura.android.core.design.VoxPill
import com.voxfigura.android.core.design.VoxSectionHeader
import com.voxfigura.android.core.design.VoxTheme
import com.voxfigura.android.core.domain.ModelPackId
import com.voxfigura.android.core.domain.PackInstallState
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PackManagerSheet(
    packManager: PackManager,
    onDismiss: () -> Unit,
) {
    val c = VoxTheme.colors
    val scope = rememberCoroutineScope()
    val states by packManager.states.collectAsState()
    val voiceCloneConsent by packManager.voiceCloneConsentAccepted.collectAsState()
    var importNotice by remember { mutableStateOf<String?>(null) }
    var selectedLicenseRel by remember { mutableStateOf<String?>(null) }
    var licenseText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedLicenseRel) {
        val rel = selectedLicenseRel ?: return@LaunchedEffect
        licenseText = "正在读取许可正文..."
        licenseText = runCatching { packManager.readLicenseTextAsync(rel) }
            .getOrElse { err -> "读取失败: ${err.message}" }
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                importNotice = "正在流式校验本地资源包 SHA-256..."
                val res = packManager.importLocalFile(uri)
                importNotice = res.fold(
                    onSuccess = { spec -> "已导入并验签通过: ${spec.id}" },
                    onFailure = { err -> "导入失败: ${err.message}" },
                )
            }
        }
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = c.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("模型与资源包管理", style = VoxTheme.type.dialectHead)
                    Text(
                        text = if (BuildConfig.BUNDLED_OFFLINE_MODELS) {
                            "全量离线内置版（支持本地导入更新模型）"
                        } else {
                            "国内站 + GitHub CDN 自动回退 · SHA-256 断点续传"
                        },
                        style = VoxTheme.type.label,
                    )
                }
                OutlinedButton(
                    onClick = { filePicker.launch(arrayOf("*/*")) },
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("本地导入", style = VoxTheme.type.label.copy(color = c.accent))
                }
            }

            if (importNotice != null) {
                Text(importNotice!!, style = VoxTheme.type.label.copy(color = c.accent))
            }

            ModelPackId.entries.forEach { packId ->
                val state = states[packId] ?: PackInstallState.NotInstalled
                val sizeMb = packManager.totalBytesFor(packId) / (1024.0 * 1024.0)
                val isVoiceCloneLocked = packId == ModelPackId.VOICE_CLONE && !voiceCloneConsent
                VoxCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(packId.titleZh, style = VoxTheme.type.body.copy(fontWeight = FontWeight.SemiBold))
                            val sub = if (isVoiceCloneLocked) {
                                "${packId.subtitleZh} · 需在「声道重建」签署知情同意解锁"
                            } else {
                                packId.subtitleZh
                            }
                            Text(sub, style = VoxTheme.type.label)
                        }
                        when (state) {
                            is PackInstallState.Installed -> {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    VoxPill(
                                        text = when {
                                            isVoiceCloneLocked -> "内置待解锁"
                                            state.isBundled -> "已内置 · 离线就绪"
                                            else -> "已校验"
                                        },
                                        selected = true,
                                        accentColor = if (isVoiceCloneLocked) VoxTheme.anatomy.f0Curve else VoxTheme.anatomy.verifiedOk,
                                    )
                                    if (!state.isBundled) {
                                        OutlinedButton(
                                            onClick = { scope.launch { packManager.removePack(packId) } },
                                            shape = RoundedCornerShape(8.dp),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text("卸载", style = VoxTheme.type.label)
                                        }
                                    }
                                }
                            }
                            is PackInstallState.Downloading -> {
                                OutlinedButton(
                                    onClick = { packManager.cancelDownload(packId) },
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text("取消", style = VoxTheme.type.label.copy(color = VoxTheme.anatomy.playheadAlert))
                                }
                            }
                            PackInstallState.Verifying -> {
                                VoxPill(text = "验签中", selected = true)
                            }
                            else -> {
                                Button(
                                    onClick = { packManager.startDownload(packId) },
                                    shape = RoundedCornerShape(8.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = c.accent,
                                        contentColor = MaterialTheme.colorScheme.onPrimary,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = "${"%.1f".format(sizeMb)} MiB",
                                        style = VoxTheme.type.metricMono.copy(color = MaterialTheme.colorScheme.onPrimary),
                                    )
                                }
                            }
                        }
                    }
                    if (state is PackInstallState.Downloading) {
                        Spacer(modifier = Modifier.height(6.dp))
                        val frac = (state.bytesDownloaded.toFloat() / state.totalBytes.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                        Text(
                            text = "${state.mirrorLabel} · ${state.currentFile} (${(frac * 100).toInt()}%)",
                            style = VoxTheme.type.metricMono,
                        )
                    } else if (state is PackInstallState.Failed) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(state.message, style = VoxTheme.type.label.copy(color = VoxTheme.anatomy.playheadAlert))
                    }
                }
            }

            val licenseFiles = remember { packManager.listLicenseAssets() }
            VoxSectionHeader(
                title = "开源许可与第三方归属（GPL-3.0-or-later + CC-BY-SA-4.0）",
                trailing = "${licenseFiles.size} 份",
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                licenseFiles.forEach { rel ->
                    val name = rel.substringAfterLast('/').removeSuffix(".txt")
                    VoxPill(
                        text = name,
                        selected = selectedLicenseRel == rel,
                        onClick = { selectedLicenseRel = rel },
                    )
                }
            }
            if (selectedLicenseRel != null && licenseText != null) {
                VoxCard {
                    Text(selectedLicenseRel!!, style = VoxTheme.type.label.copy(color = c.accent))
                    Spacer(modifier = Modifier.height(6.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(licenseText!!, style = VoxTheme.type.metricMono)
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

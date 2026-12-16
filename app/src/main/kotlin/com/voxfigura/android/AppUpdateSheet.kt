package com.voxfigura.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.voxfigura.android.core.design.VoxCard
import com.voxfigura.android.core.design.VoxPill
import com.voxfigura.android.core.design.VoxSectionHeader
import com.voxfigura.android.core.design.VoxTheme
import kotlinx.coroutines.launch
import java.io.File

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AppUpdateSheet(
    updateManager: AppUpdateManager,
    onInstallApk: (File) -> Unit,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = VoxTheme.colors
    val scope = rememberCoroutineScope()
    val ui by updateManager.uiState.collectAsState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val flavorLabel = if (BuildConfig.BUNDLED_OFFLINE_MODELS) "离线全量版" else "轻量按需版"

    LaunchedEffect(Unit) {
        if (ui.lastCheck == null && !ui.checking && !ui.downloading) {
            updateManager.checkForUpdates(manual = true)
        }
    }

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
                    Text("应用版本检查与自动更新", style = VoxTheme.type.dialectHead)
                    Text(
                        text = "当前版本 v${AppUpdateContract.stripFlavorSuffix(BuildConfig.VERSION_NAME)} · $flavorLabel",
                        style = VoxTheme.type.label,
                    )
                }
                Button(
                    onClick = { scope.launch { updateManager.checkForUpdates(manual = true) } },
                    enabled = !ui.checking && !ui.downloading,
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = c.accent,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = if (ui.checking) "检查中…" else "立即检查更新",
                        style = VoxTheme.type.label.copy(color = MaterialTheme.colorScheme.onPrimary),
                    )
                }
            }

            VoxCard {
                VoxSectionHeader(title = "更新源通道", trailing = ui.sourceMode.label)
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    UpdateSourceMode.entries.forEach { mode ->
                        VoxPill(
                            text = mode.label,
                            selected = ui.sourceMode == mode,
                            onClick = {
                                if (!ui.downloading) {
                                    updateManager.setSourceMode(mode)
                                    scope.launch { updateManager.checkForUpdates(manual = true) }
                                }
                            },
                        )
                    }
                }
                val isGithubSourceActive = ui.sourceMode == UpdateSourceMode.GITHUB ||
                    (ui.sourceMode == UpdateSourceMode.AUTO &&
                        ui.lastCheck?.release?.sourceLabel?.contains("GitHub", ignoreCase = true) == true)
                if (isGithubSourceActive) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "中国大陆直连 GitHub 下载易遇连接重置；如打开失败，可切回官方服务器高速下载。",
                            style = VoxTheme.type.label,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = {
                                if (!ui.downloading) {
                                    updateManager.setSourceMode(UpdateSourceMode.SERVER)
                                    scope.launch { updateManager.checkForUpdates(manual = true) }
                                }
                            },
                            enabled = !ui.checking && !ui.downloading,
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text("改用官方服务器", style = VoxTheme.type.label)
                        }
                    }
                }
            }

            if (ui.statusMessage != null) {
                Text(ui.statusMessage!!, style = VoxTheme.type.label.copy(color = c.accent))
            }
            if (ui.errorMessage != null) {
                Text(ui.errorMessage!!, style = VoxTheme.type.label.copy(color = VoxTheme.anatomy.playheadAlert))
            }

            val release = ui.lastCheck?.release
            val hasNew = ui.lastCheck?.hasUpdate == true && release != null
            if (release != null) {
                VoxCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (hasNew) "发现新版本 v${release.version}" else "远端最新 v${release.version}",
                                style = VoxTheme.type.body.copy(fontWeight = FontWeight.SemiBold),
                            )
                            val metaLine = buildList {
                                if (release.sourceLabel.isNotEmpty()) add(release.sourceLabel)
                                if (release.releasedAt.isNotEmpty()) add(release.releasedAt)
                                val sz = release.sizeBytes
                                if (sz != null && sz > 0L) add("${"%.1f".format(sz / (1024.0 * 1024.0))} MiB")
                            }.joinToString(" · ")
                            if (metaLine.isNotEmpty()) {
                                Text(metaLine, style = VoxTheme.type.label)
                            }
                        }
                        if (release.sha256 != null) {
                            VoxPill(
                                text = "SHA-256 校验",
                                selected = true,
                                accentColor = VoxTheme.anatomy.verifiedOk,
                            )
                        }
                    }

                    if (release.notesMarkdown.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 180.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            Text(release.notesMarkdown, style = VoxTheme.type.body)
                        }
                    }

                    if (ui.downloading) {
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { ui.downloadProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        val dlMb = ui.downloadedBytes / (1024.0 * 1024.0)
                        val totMb = ui.totalBytes / (1024.0 * 1024.0)
                        val progText = if (ui.totalBytes > 0L) {
                            "${"%.1f".format(dlMb)} / ${"%.1f".format(totMb)} MiB (${(ui.downloadProgress * 100).toInt()}%)"
                        } else {
                            "已下载 ${"%.1f".format(dlMb)} MiB"
                        }
                        Text(progText, style = VoxTheme.type.metricMono)
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val buttonPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        val readyApk = ui.downloadedApkFile
                        if (readyApk != null && readyApk.isFile && ui.downloadedVersion == release.version) {
                            Button(
                                onClick = { onInstallApk(readyApk) },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = buttonPadding,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = VoxTheme.anatomy.verifiedOk,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            ) {
                                Text("立即安装更新", style = VoxTheme.type.label.copy(color = MaterialTheme.colorScheme.onPrimary))
                            }
                        } else if (ui.downloading) {
                            OutlinedButton(
                                onClick = { updateManager.cancelDownload() },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = buttonPadding,
                            ) {
                                Text("取消下载", style = VoxTheme.type.label.copy(color = VoxTheme.anatomy.playheadAlert))
                            }
                        } else if (hasNew) {
                            Button(
                                onClick = { updateManager.startDownload(release) },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = buttonPadding,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = c.accent,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            ) {
                                Text("下载并安装", style = VoxTheme.type.label.copy(color = MaterialTheme.colorScheme.onPrimary))
                            }
                        }

                        OutlinedButton(
                            onClick = { onOpenUrl(release.pageUrl) },
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = buttonPadding,
                        ) {
                            Text("打开发布页", style = VoxTheme.type.label)
                        }

                        if (hasNew && !ui.downloading) {
                            OutlinedButton(
                                onClick = {
                                    updateManager.dismissVersion(release.version)
                                    onDismiss()
                                },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = buttonPadding,
                            ) {
                                Text("忽略此版", style = VoxTheme.type.label)
                            }
                        }
                    }
                }
            } else {
                VoxCard {
                    Text(
                        text = "提示：未来发版支持官网 android-latest.json 清单与 GitHub Releases 附件自动识别，且新旧 APK 需保持同签名证书方可一键覆盖升级。",
                        style = VoxTheme.type.label,
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

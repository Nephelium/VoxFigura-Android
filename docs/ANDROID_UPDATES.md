# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-26T01:33:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.2.1",
      "version_code": 121000,
      "released_at": "2026-12-26",
      "title": "VoxFigura Android v1.2.1",
      "notes_markdown": "- 升级至 VoxFigura Core 2.3 (M33) 全系 9 槽模型（合并 v1.2.0 与 v1.2.1，同步上游 39e1aee，共 81.46 M 参数 / 161.58 MiB）：Vox2Tract-Lite v23、Vox2Align-Lite v2.3、Tract2Vox-Lite V5.1-Hybrid-TD-FIR、Vox2Spk-Lite v3.4、IPA2Tract-Lite v4.2、Text2Prosody-Lite v3.1，并同步净化规范姿态库与预置声纹\n- 双管线三相位与声学规则精修：WebView API 与原生 Compose 双管线同步清除越界双位 phase4=[0,1,1,0]，全类送气塞音/塞擦音（含 dʑʱ）统一 3 相位干净除阻构型；解除旧 880/890 Pa 封顶（ref_dynamic→0.475、歌唱上限→1180 Pa）并删除废弃 applyAlveoloPalatalAspFloor50hz；逐段将清辅音 RA <= -0.04 同步至 200 Hz glottisFrames（跳过吴语 pʱ/b̥ʱ 浊送气非闭塞段）\n- 韵律、词位、调值与分块平滑修复：补齐 Text2Prosody-Lite v3.1 中英文词位计算；区分 IPA 五度调单值 ˥/5（TONE_ZH_1）与普通话轻声 5（TONE_ZH_5）；同步 API 与原生 Compose 双路径 50 Hz 帧安全下限并透传韩语 accentPhraseEnd（KO_AP）；离线 24 kHz 480 采样余弦跨接拼接，流式保留 overlap_left_samples=480 与带书签 StreamingHighPass26Hz.processChunk() 及首块增益锁\n- 同步上游无空格连续 IPA 时长解锁、词中送气 isCoda: false、动态音色锚点静音裁切对齐、zh-CN 术语规范（声道重建），并完整保留 v1.1.10 超音段全链路生效、/api/models/audio-decode 多格式解码与 WebView 播放防冻结恢复",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.2.1-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.2.1",
      "sha256": "d3851f19a0aa1d104dbeda62a97e27a0dc8b71d4222ebcb570d5befd0f403033",
      "size_bytes": 230822586
    },
    "lite": {
      "version": "1.2.1",
      "version_code": 121000,
      "released_at": "2026-12-26",
      "title": "VoxFigura Android Lite v1.2.1",
      "notes_markdown": "- 升级至 VoxFigura Core 2.3 (M33) 全系 9 槽模型（合并 v1.2.0 与 v1.2.1，同步上游 39e1aee，共 81.46 M 参数 / 161.58 MiB）：Vox2Tract-Lite v23、Vox2Align-Lite v2.3、Tract2Vox-Lite V5.1-Hybrid-TD-FIR、Vox2Spk-Lite v3.4、IPA2Tract-Lite v4.2、Text2Prosody-Lite v3.1，并同步净化规范姿态库与预置声纹\n- 双管线三相位与声学规则精修：WebView API 与原生 Compose 双管线同步清除越界双位 phase4=[0,1,1,0]，全类送气塞音/塞擦音（含 dʑʱ）统一 3 相位干净除阻构型；解除旧 880/890 Pa 封顶（ref_dynamic→0.475、歌唱上限→1180 Pa）并删除废弃 applyAlveoloPalatalAspFloor50hz；逐段将清辅音 RA <= -0.04 同步至 200 Hz glottisFrames（跳过吴语 pʱ/b̥ʱ 浊送气非闭塞段）\n- 韵律、词位、调值与分块平滑修复：补齐 Text2Prosody-Lite v3.1 中英文词位计算；区分 IPA 五度调单值 ˥/5（TONE_ZH_1）与普通话轻声 5（TONE_ZH_5）；同步 API 与原生 Compose 双路径 50 Hz 帧安全下限并透传韩语 accentPhraseEnd（KO_AP）；离线 24 kHz 480 采样余弦跨接拼接，流式保留 overlap_left_samples=480 与带书签 StreamingHighPass26Hz.processChunk() 及首块增益锁\n- 同步上游无空格连续 IPA 时长解锁、词中送气 isCoda: false、动态音色锚点静音裁切对齐、zh-CN 术语规范（声道重建），并完整保留 v1.1.10 超音段全链路生效、/api/models/audio-decode 多格式解码与 WebView 播放防冻结恢复",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.2.1-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.2.1",
      "sha256": "61632510772f46e65c754416d64f2edbad1a65f7129f78e8215c3fa79d2f19ad",
      "size_bytes": 73276971
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

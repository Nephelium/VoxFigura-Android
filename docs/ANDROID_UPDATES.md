# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-25T21:59:26+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.2.0",
      "version_code": 120000,
      "released_at": "2026-12-25",
      "title": "VoxFigura Android v1.2.0",
      "notes_markdown": "- 升级至 VoxFigura Core 2.3 (M33) 全系 9 槽模型（同步上游 v1.2.0 提交 f39b93b，共 81.46 M 参数 / 161.58 MiB）：Vox2Tract-Lite v23、Vox2Align-Lite v2.3、Tract2Vox-Lite V5.1-Hybrid-TD-FIR、Vox2Spk-Lite v3.4、IPA2Tract-Lite v4.1、Text2Prosody-Lite v3.1，并同步重提预置声纹与净化规范姿态库\n- 同步 Core 2.3 运行时与 C++17 Native DSP 守卫：读取 asp_tilt_in_harm=false、valley_guard_scale=0.45、runtime_lh_vtln_scale=0.25 消除谐波气声串扰与喉高双重拉伸；声道反演与强制对齐改用对称重叠滑窗去接缝跳变；动态锚点收紧静音边界裁切（pad=3 帧 / tail_cap=6 帧）\n- 同步 v1.1.10 至 v1.2.0 声学与 G2P 规则：IPA 超音段与严式附加符号全链路生效、浊送气分段气声延续与基频微降、OptB ATR/RTR 分层增量（含喉塞音咽腔收缩与 [i̠] 腭顶净空触发斜坡 2.15）、330..420 Hz 声道高基频平顶桥接与 >600 Hz SwiftF0 倍频修正、VʔC 韵尾喉塞闭塞、歌唱清阻碍音气动护栏、韩语零 U+0348 紧音回退与 KO_AP THLH 韵律\n- 新增本地回环多格式音频解码接口 /api/models/audio-decode，修复部分安卓机型 WebView 音频上下文冻结无声问题（设备原生采样率 + HTMLAudioElement 自动回退）及《汉字音典》0 调类显式调值边界",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.2.0-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.2.0",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 230822922
    },
    "lite": {
      "version": "1.2.0",
      "version_code": 120000,
      "released_at": "2026-12-25",
      "title": "VoxFigura Android Lite v1.2.0",
      "notes_markdown": "- 升级至 VoxFigura Core 2.3 (M33) 全系 9 槽模型（同步上游 v1.2.0 提交 f39b93b，共 81.46 M 参数 / 161.58 MiB）：Vox2Tract-Lite v23、Vox2Align-Lite v2.3、Tract2Vox-Lite V5.1-Hybrid-TD-FIR、Vox2Spk-Lite v3.4、IPA2Tract-Lite v4.1、Text2Prosody-Lite v3.1，并同步重提预置声纹与净化规范姿态库\n- 同步 Core 2.3 运行时与 C++17 Native DSP 守卫：读取 asp_tilt_in_harm=false、valley_guard_scale=0.45、runtime_lh_vtln_scale=0.25 消除谐波气声串扰与喉高双重拉伸；声道反演与强制对齐改用对称重叠滑窗去接缝跳变；动态锚点收紧静音边界裁切（pad=3 帧 / tail_cap=6 帧）\n- 同步 v1.1.10 至 v1.2.0 声学与 G2P 规则：IPA 超音段与严式附加符号全链路生效、浊送气分段气声延续与基频微降、OptB ATR/RTR 分层增量（含喉塞音咽腔收缩与 [i̠] 腭顶净空触发斜坡 2.15）、330..420 Hz 声道高基频平顶桥接与 >600 Hz SwiftF0 倍频修正、VʔC 韵尾喉塞闭塞、歌唱清阻碍音气动护栏、韩语零 U+0348 紧音回退与 KO_AP THLH 韵律\n- 新增本地回环多格式音频解码接口 /api/models/audio-decode，修复部分安卓机型 WebView 音频上下文冻结无声问题（设备原生采样率 + HTMLAudioElement 自动回退）及《汉字音典》0 调类显式调值边界",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.2.0-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.2.0",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 73276311
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-20T14:58:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.10",
      "version_code": 12000,
      "released_at": "2026-12-20",
      "title": "VoxFigura Android v1.1.10",
      "notes_markdown": "- 同步上游 v1.1.7 语音合成与多轨时间轴升级：普通话默认转写支持 UntPhesoca 儿化（内置非儿化词例外表）与音标下方逐项切换/「全部拆分」按钮；多轨时间轴新增 Praat 风格宽带语谱图轨（Web Worker 异步绘制、频率刻度与实时读数），各轨道支持开关显示、折叠收起与上下排序；音素批处理新增音素序列倒放，手动插入静音改用纯空白间隔并同步平移后续音节、锚点与基频钉点\n- 参考音色与 WAV 导出加固：Kotlin 端 `AudioFrontend16kImpl`、`M27ApiRoutes` 与 `VtlApiRoutes` 新增 30 s 超长参考音色居中截取，`IpaPhonetics32` 补齐唇齿化上标儿化修饰符 `ᶹ`（`U+1DB9`，`ʊ˞ᶹ`/`ʊ̜˞ᶹ`）；语音合成导出弹窗在试听缓冲为空时支持按需合成并下载 16 位 PCM WAV，同时支持声道重建页解码音频直出\n- 剪辑工作台修复与海报字号调节：修复首次发送至剪辑出现默认双声道重叠与多余子轨、恢复朗读模式默认隐藏 `V3` 字幕、修复多条 `V1` 并列裁切与删空全部片段后时间轴塌缩；`V0` 声形海报属性面板新增右侧标题字号滑杆（`50%–160%`）；手机端窄轨道头隐藏拖拽把手防止文字挤压（保留「轨道」弹层排序），`test_g2p_bundle` 新增儿化与非儿化词典回归校验",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.10-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.10",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 228497558
    },
    "lite": {
      "version": "1.1.10",
      "version_code": 12000,
      "released_at": "2026-12-20",
      "title": "VoxFigura Android Lite v1.1.10",
      "notes_markdown": "- 同步上游 v1.1.7 语音合成与多轨时间轴升级：普通话默认转写支持 UntPhesoca 儿化（内置非儿化词例外表）与音标下方逐项切换/「全部拆分」按钮；多轨时间轴新增 Praat 风格宽带语谱图轨（Web Worker 异步绘制、频率刻度与实时读数），各轨道支持开关显示、折叠收起与上下排序；音素批处理新增音素序列倒放，手动插入静音改用纯空白间隔并同步平移后续音节、锚点与基频钉点\n- 参考音色与 WAV 导出加固：Kotlin 端 `AudioFrontend16kImpl`、`M27ApiRoutes` 与 `VtlApiRoutes` 新增 30 s 超长参考音色居中截取，`IpaPhonetics32` 补齐唇齿化上标儿化修饰符 `ᶹ`（`U+1DB9`，`ʊ˞ᶹ`/`ʊ̜˞ᶹ`）；语音合成导出弹窗在试听缓冲为空时支持按需合成并下载 16 位 PCM WAV，同时支持声道重建页解码音频直出\n- 剪辑工作台修复与海报字号调节：修复首次发送至剪辑出现默认双声道重叠与多余子轨、恢复朗读模式默认隐藏 `V3` 字幕、修复多条 `V1` 并列裁切与删空全部片段后时间轴塌缩；`V0` 声形海报属性面板新增右侧标题字号滑杆（`50%–160%`）；手机端窄轨道头隐藏拖拽把手防止文字挤压（保留「轨道」弹层排序），`test_g2p_bundle` 新增儿化与非儿化词典回归校验",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.10-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.10",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 73105575
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

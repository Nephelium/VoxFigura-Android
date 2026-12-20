# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-20T15:05:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.10",
      "version_code": 12000,
      "released_at": "2026-12-20",
      "title": "VoxFigura Android v1.1.10",
      "notes_markdown": "- 同步上游 v1.1.7 语音合成与多轨时间轴升级：默认普通话转写会自动识别常见儿化词（内置非儿化词例外表），按 UntPhesoca 宽/严规则合成带卷舌色彩的儿化韵母（同步补齐引擎侧 `ʊ˞ᶹ` 圆唇/唇齿儿化特征），音标下方可逐项切换或点「全部拆分」切回两字分开读；多轨时间轴新增 Praat 风格宽带语谱图（带频率刻度与光标读数，可拉高并随横向滚动同步），各轨道可单独隐藏、折叠收起或上下拖动调换顺序；音素批处理新增「倒放选中音素」，手动插入停顿改为插入纯空白间隔（无 `[sil]` 音素块，支持拖拽/双击改时长并整体顺移后续音节与锚点）\n- 参考音色与 WAV 导出修复：Kotlin 端 `AudioFrontend16kImpl`、`M27ApiRoutes` 与 `VtlApiRoutes` 新增 30 s 超长参考音色居中截取（过短给出明确提示）；发送到剪辑后保留已合成音频，打开导出弹窗即使试听缓冲已清空也会按当前音标和音色现算下载 16 位 WAV（声道重建页也支持直接导出载入音频）\n- 剪辑工作台修复与海报字号调节：`V0` 声形海报属性面板新增右侧标题字号滑杆（`50%–160%`），兼容竖排汉字与横转英文并同步预览/热区/视频导出；修复首次发送到剪辑出现双声道重叠与多余副轨（自动替换占位内容从 `00:00` 落入 `A1/V1` 主轨、朗读默认隐藏冗余字幕），以及删光全部片段后时间轴挤成一条的问题；手机端窄轨道头隐藏拖拽把手防止文字挤压（保留「轨道」弹层排序）",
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
      "notes_markdown": "- 同步上游 v1.1.7 语音合成与多轨时间轴升级：默认普通话转写会自动识别常见儿化词（内置非儿化词例外表），按 UntPhesoca 宽/严规则合成带卷舌色彩的儿化韵母（同步补齐引擎侧 `ʊ˞ᶹ` 圆唇/唇齿儿化特征），音标下方可逐项切换或点「全部拆分」切回两字分开读；多轨时间轴新增 Praat 风格宽带语谱图（带频率刻度与光标读数，可拉高并随横向滚动同步），各轨道可单独隐藏、折叠收起或上下拖动调换顺序；音素批处理新增「倒放选中音素」，手动插入停顿改为插入纯空白间隔（无 `[sil]` 音素块，支持拖拽/双击改时长并整体顺移后续音节与锚点）\n- 参考音色与 WAV 导出修复：Kotlin 端 `AudioFrontend16kImpl`、`M27ApiRoutes` 与 `VtlApiRoutes` 新增 30 s 超长参考音色居中截取（过短给出明确提示）；发送到剪辑后保留已合成音频，打开导出弹窗即使试听缓冲已清空也会按当前音标和音色现算下载 16 位 WAV（声道重建页也支持直接导出载入音频）\n- 剪辑工作台修复与海报字号调节：`V0` 声形海报属性面板新增右侧标题字号滑杆（`50%–160%`），兼容竖排汉字与横转英文并同步预览/热区/视频导出；修复首次发送到剪辑出现双声道重叠与多余副轨（自动替换占位内容从 `00:00` 落入 `A1/V1` 主轨、朗读默认隐藏冗余字幕），以及删光全部片段后时间轴挤成一条的问题；手机端窄轨道头隐藏拖拽把手防止文字挤压（保留「轨道」弹层排序）",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.10-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.10",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 73105575
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

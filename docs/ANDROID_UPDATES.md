# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-18T23:12:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.7",
      "version_code": 11700,
      "released_at": "2026-12-18",
      "title": "VoxFigura Android v1.1.7",
      "notes_markdown": "- 根治安卓端大退重启后界面设置与固定方言词典全部重置的问题：为全量版与精简版分配独立固定首选回环端口（开启 reuseAddress 与冲突顺延），同步实现 /api/user-data/lexicon 跨重启持久化词典备份并将外挂汉字音典状态迁至持久化目录\n- 修复国产安卓平板旧版系统 WebView 无法播放音频并弹出英文异常或提示请检查引擎的问题：首屏预注入零开销纯 ES5 兼容垫片（完整补齐 AbortSignal.any/timeout/throwIfAborted、Array.prototype.toReversed/at、roundRect、Promise.withResolvers 及 AudioContext 采样率回退）\n- 同步上游 v1.1.4 核心更新：端侧 Kotlin 全程 Float64 移植解耦视觉声道重定向引擎与声学感知流式分块规划，同步内置《壁上观》《关山酒》多轨合唱示例工程、多声部合唱舞台、语音合成页音素批处理「韵母」页签、古音拟音署名与长视频 600 秒导出超时\n- 优化移动端交互体验：屏蔽安卓 SAF 保存前的桌面假成功 Toast 并提升导出提示层级，修复 .rm-pbatch-popover 与编曲发送进度弹窗系统返回键及安全区/输入法避让，改进窄屏编曲 7 按钮两行排布",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.7-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.7",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 228284682
    },
    "lite": {
      "version": "1.1.7",
      "version_code": 11700,
      "released_at": "2026-12-18",
      "title": "VoxFigura Android Lite v1.1.7",
      "notes_markdown": "- 根治安卓端大退重启后界面设置与固定方言词典全部重置的问题：为全量版与精简版分配独立固定首选回环端口（开启 reuseAddress 与冲突顺延），同步实现 /api/user-data/lexicon 跨重启持久化词典备份并将外挂汉字音典状态迁至持久化目录\n- 修复国产安卓平板旧版系统 WebView 无法播放音频并弹出英文异常或提示请检查引擎的问题：首屏预注入零开销纯 ES5 兼容垫片（完整补齐 AbortSignal.any/timeout/throwIfAborted、Array.prototype.toReversed/at、roundRect、Promise.withResolvers 及 AudioContext 采样率回退）\n- 同步上游 v1.1.4 核心更新：端侧 Kotlin 全程 Float64 移植解耦视觉声道重定向引擎与声学感知流式分块规划，同步内置《壁上观》《关山酒》多轨合唱示例工程、多声部合唱舞台、语音合成页音素批处理「韵母」页签、古音拟音署名与长视频 600 秒导出超时\n- 优化移动端交互体验：屏蔽安卓 SAF 保存前的桌面假成功 Toast 并提升导出提示层级，修复 .rm-pbatch-popover 与编曲发送进度弹窗系统返回键及安全区/输入法避让，改进窄屏编曲 7 按钮两行排布",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.7-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.7",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 72892527
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

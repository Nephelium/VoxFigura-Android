# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-16T18:45:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.5",
      "version_code": 11500,
      "released_at": "2026-12-16",
      "title": "VoxFigura Android v1.1.5",
      "notes_markdown": "- 新增安卓端侧原生 MediaCodec（H.264 硬件加速 + 无头 EGL 精确帧时序 + AAC-LC 立体声）与 MediaMuxer Fast-Start MP4 封装后端，全面支持剪辑台 1080p 30/60fps MP4 成片导出、动态发音卡 MP4 导出及序列 M4A 音频导出；同步加固长视频导出防息屏、512 MiB SAF 大文件暂存与空间预检\n- 同步上游 v1.1.2 核心更新：声乐编曲台辅音抢拍精细拆分为清音字头提前、浊音与介音踩拍；朗读舞台底部长句按画布宽度动态自动分段与连续 IPA 方括号合并；语音合成送入剪辑台默认隐藏 V3 字幕轨并修复长序列逐帧预取、编曲 1 采样重叠与发音卡基频同步\n- 统一单一开源标准版交付与语音学术语「无闻除阻」，从应用移除试验推演音系，优化大文件保存进度提示、嵌套弹窗返回键层级及 IPA 字体冷启动预热",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.5-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.5",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 226888463
    },
    "lite": {
      "version": "1.1.5",
      "version_code": 11500,
      "released_at": "2026-12-16",
      "title": "VoxFigura Android Lite v1.1.5",
      "notes_markdown": "- 新增安卓端侧原生 MediaCodec（H.264 硬件加速 + 无头 EGL 精确帧时序 + AAC-LC 立体声）与 MediaMuxer Fast-Start MP4 封装后端，全面支持剪辑台 1080p 30/60fps MP4 成片导出、动态发音卡 MP4 导出及序列 M4A 音频导出；同步加固长视频导出防息屏、512 MiB SAF 大文件暂存与空间预检\n- 同步上游 v1.1.2 核心更新：声乐编曲台辅音抢拍精细拆分为清音字头提前、浊音与介音踩拍；朗读舞台底部长句按画布宽度动态自动分段与连续 IPA 方括号合并；语音合成送入剪辑台默认隐藏 V3 字幕轨并修复长序列逐帧预取、编曲 1 采样重叠与发音卡基频同步\n- 统一单一开源标准版交付与语音学术语「无闻除阻」，从应用移除试验推演音系，优化大文件保存进度提示、嵌套弹窗返回键层级及 IPA 字体冷启动预热",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.5-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.5",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 71496380
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

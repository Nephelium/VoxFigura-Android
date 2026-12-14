# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-14T23:00:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.2",
      "version_code": 11200,
      "released_at": "2026-12-14",
      "title": "VoxFigura Android v1.1.2",
      "notes_markdown": "- 屏蔽桌面网页版更新弹窗误报并统一收口至 Android 原生双源自动更新面板，支持官方服务器直下与 SHA-256 校验安装；隐藏时间轴「放大发声态」按钮",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.2-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.2",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 226526613
    },
    "lite": {
      "version": "1.1.2",
      "version_code": 11200,
      "released_at": "2026-12-14",
      "title": "VoxFigura Android Lite v1.1.2",
      "notes_markdown": "- 屏蔽桌面网页版更新弹窗误报并统一收口至 Android 原生双源自动更新面板，支持官方服务器直下与 SHA-256 校验安装；隐藏时间轴「放大发声态」按钮",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.2-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.2",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 71134422
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

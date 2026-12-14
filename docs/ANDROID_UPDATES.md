# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.1` / `versionCode = 11100`** 起）内置双通道版本检查与覆盖升级功能：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-14T20:00:00Z",
  "channels": {
    "offlineFull": {
      "version": "1.1.1",
      "version_code": 11100,
      "released_at": "2026-12-14",
      "title": "VoxFigura Android v1.1.1",
      "notes_markdown": "- 内嵌 AndroidX SQLite (FTS5) 原生库并补全汉字音典通用底表回退，彻底解决 `no such module: fts5`",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.1-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.1",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 265270270
    },
    "lite": {
      "version": "1.1.1",
      "version_code": 11100,
      "released_at": "2026-12-14",
      "title": "VoxFigura Android Lite v1.1.1",
      "notes_markdown": "- 内嵌 AndroidX SQLite (FTS5) 原生库并补全汉字音典通用底表回退，彻底解决 `no such module: fts5`",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.1-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.1",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 109321795
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

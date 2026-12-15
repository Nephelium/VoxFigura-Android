# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-16T00:40:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.3",
      "version_code": 11300,
      "released_at": "2026-12-16",
      "title": "VoxFigura Android v1.1.3",
      "notes_markdown": "- 同步上游 VoxFigura v1.1.1：置顶自建方言调型示例与四栏联动指引，升级连读变调规则写法速查表、逐条脚本解析校验与真实粤语变调示例，重构手机竖横屏与平板词典交互与 7 步交互导览联动\n- 升级端侧汉字音典清洗管线至 v3（支持学术展示音标 displayIpa、上古音与广韵入声 -q 保留、单上标元音提升与未定义调类保护），恢复内置北大《汉语方言词汇》十八方言对比分片\n- 修复端侧组合声调附加符（U+1DC4–U+1DC9）及超音段调号导致音素查询退化为央元音的问题，同步剪辑台朗读声形海报升级",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.3-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.3",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 226800743
    },
    "lite": {
      "version": "1.1.3",
      "version_code": 11300,
      "released_at": "2026-12-16",
      "title": "VoxFigura Android Lite v1.1.3",
      "notes_markdown": "- 同步上游 VoxFigura v1.1.1：置顶自建方言调型示例与四栏联动指引，升级连读变调规则写法速查表、逐条脚本解析校验与真实粤语变调示例，重构手机竖横屏与平板词典交互与 7 步交互导览联动\n- 升级端侧汉字音典清洗管线至 v3（支持学术展示音标 displayIpa、上古音与广韵入声 -q 保留、单上标元音提升与未定义调类保护），恢复内置北大《汉语方言词汇》十八方言对比分片\n- 修复端侧组合声调附加符（U+1DC4–U+1DC9）及超音段调号导致音素查询退化为央元音的问题，同步剪辑台朗读声形海报升级",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.3-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.3",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 71408608
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

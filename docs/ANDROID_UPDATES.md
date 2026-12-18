# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-18T12:28:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.6",
      "version_code": 11600,
      "released_at": "2026-12-18",
      "title": "VoxFigura Android v1.1.6",
      "notes_markdown": "- 同步上游 v1.1.3 三语国际化（简体中文 / English / 日本語）：完整同步三语工作台界面与英/日国际音标目录，联动移动端导航、设置入口、语言切换菜单及安卓原生更新/离线包管理与导出提示\n- 同步上游引用与致谢目录统一升级（149 条应用与官网同源引用）：新增逐条 BibTeX 复制、按 5 大类别筛选与许可元数据校订，并优化移动端窄屏引用卡片换行与署明文档\n- 同步上游 v1.1.3 声学合成与流式后端改进：新增全曲跨段音色锚定（timbre_anchor）与未标注喉高漂移护栏，补齐神经流式跨段连续 26 Hz 二阶 Butterworth 高通滤波、/api/portable/locale 接口及剪辑台编码结构化错误码\n- 修复移动端启动加载卡片偏右不居中问题，修复语音合成顶部工具栏点击展开后第二排发送音频等按钮被裁切为窄条的布局问题",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.6-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.6",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 227825345
    },
    "lite": {
      "version": "1.1.6",
      "version_code": 11600,
      "released_at": "2026-12-18",
      "title": "VoxFigura Android Lite v1.1.6",
      "notes_markdown": "- 同步上游 v1.1.3 三语国际化（简体中文 / English / 日本語）：完整同步三语工作台界面与英/日国际音标目录，联动移动端导航、设置入口、语言切换菜单及安卓原生更新/离线包管理与导出提示\n- 同步上游引用与致谢目录统一升级（149 条应用与官网同源引用）：新增逐条 BibTeX 复制、按 5 大类别筛选与许可元数据校订，并优化移动端窄屏引用卡片换行与署明文档\n- 同步上游 v1.1.3 声学合成与流式后端改进：新增全曲跨段音色锚定（timbre_anchor）与未标注喉高漂移护栏，补齐神经流式跨段连续 26 Hz 二阶 Butterworth 高通滤波、/api/portable/locale 接口及剪辑台编码结构化错误码\n- 修复移动端启动加载卡片偏右不居中问题，修复语音合成顶部工具栏点击展开后第二排发送音频等按钮被裁切为窄条的布局问题",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.6-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.6",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 72433462
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

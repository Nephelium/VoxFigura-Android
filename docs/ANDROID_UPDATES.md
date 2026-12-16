# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-16T15:18:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.4",
      "version_code": 11400,
      "released_at": "2026-12-16",
      "title": "VoxFigura Android v1.1.4",
      "notes_markdown": "- 修复手机端时间轴点击「插入音素」弹窗一闪即逝的问题，并修复顶栏撤销/重做误触发、返回键穿透、软键盘弹起误判横屏及弹层遮挡、DOM 轮询重绘与 SAF 导出提示缺失等移动端问题\n- 同步上游词典四层学术分级与标签、unt 2026 切韵拟音（RTR）与广韵槽位更新、默认隐藏趣味实验音系「不通话」（yec-en-hua），并优化原生更新弹窗国内源一键切换\n- 同步上游 24 kHz 声码器三段式噪声尖峰抑制守卫、擦化元音与双部位协同辅音合成、清鼻音/圆唇气声元音规则、女声 W02 声道与颤音元数据及微调钟形包络守卫",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.4-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.4",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 226865588
    },
    "lite": {
      "version": "1.1.4",
      "version_code": 11400,
      "released_at": "2026-12-16",
      "title": "VoxFigura Android Lite v1.1.4",
      "notes_markdown": "- 修复手机端时间轴点击「插入音素」弹窗一闪即逝的问题，并修复顶栏撤销/重做误触发、返回键穿透、软键盘弹起误判横屏及弹层遮挡、DOM 轮询重绘与 SAF 导出提示缺失等移动端问题\n- 同步上游词典四层学术分级与标签、unt 2026 切韵拟音（RTR）与广韵槽位更新、默认隐藏趣味实验音系「不通话」（yec-en-hua），并优化原生更新弹窗国内源一键切换\n- 同步上游 24 kHz 声码器三段式噪声尖峰抑制守卫、擦化元音与双部位协同辅音合成、清鼻音/圆唇气声元音规则、女声 W02 声道与颤音元数据及微调钟形包络守卫",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.4-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.4",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 71473345
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

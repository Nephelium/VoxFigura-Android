# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-21T01:12:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.11",
      "version_code": 12100,
      "released_at": "2026-12-21",
      "title": "VoxFigura Android v1.1.11",
      "notes_markdown": "- 同步上游 v1.1.8 声乐编曲台升级：「辅音抢拍」升级为可按音类配置的弹出规则面板（内置关闭 / 仅清音 / 清音 + 浊塞与浊塞擦 / 全部辅音不含介音四组预设，独立勾选清浊塞音/塞擦音/擦音/响音/介音并实时统计音节数）；新增非破坏性「入声韵尾」处理规则面板（默认保留 / 歌唱顺口 / 全部省略三组预设，支持按紧接辅音/元音/句末分别配置并区分口腔塞尾与喉塞尾，默认避开上古汉语上声 `-ʔ` 与外语塞音尾）\n- 自然韵尾时长与边界拖拽修复：区分入声塞尾（24–65 ms）与开尾/鼻尾/流音/擦音韵尾的歌唱时值（长音突破旧版 180 ms 上限并保持主元音主导）；修复编曲中塞音与塞擦音音素边界按当前宽度锁死导致只能右拉不能左缩的问题，改为物理刚性下限（不送气 11 ms、送气 16 ms）并补齐拖拽实时宽度预览；移除编曲页残留的手动送气/擦音设置下拉框并优化钢琴卷帘白键标注避让黑键\n- 全站播放交互与端侧对齐加固：统一声乐编曲台、语音合成、声道动态重建、发声调音台、发音探索等页面的空格键原地暂停/续播与选区内播放交互，同步更新三语使用指南；安卓端 Kotlin `IpaPhonetics32` 与 `test_g2p_bundle` 补齐 `ATR/RTR` 反向舌根附加符（`◌̘ / ◌̙`）塞擦音防误合并保护，编曲新增弹层复用 `.equalize-popover` 自动继承移动端避让与系统返回键关闭",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.11-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.11",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 228521702
    },
    "lite": {
      "version": "1.1.11",
      "version_code": 12100,
      "released_at": "2026-12-21",
      "title": "VoxFigura Android Lite v1.1.11",
      "notes_markdown": "- 同步上游 v1.1.8 声乐编曲台升级：「辅音抢拍」升级为可按音类配置的弹出规则面板（内置关闭 / 仅清音 / 清音 + 浊塞与浊塞擦 / 全部辅音不含介音四组预设，独立勾选清浊塞音/塞擦音/擦音/响音/介音并实时统计音节数）；新增非破坏性「入声韵尾」处理规则面板（默认保留 / 歌唱顺口 / 全部省略三组预设，支持按紧接辅音/元音/句末分别配置并区分口腔塞尾与喉塞尾，默认避开上古汉语上声 `-ʔ` 与外语塞音尾）\n- 自然韵尾时长与边界拖拽修复：区分入声塞尾（24–65 ms）与开尾/鼻尾/流音/擦音韵尾的歌唱时值（长音突破旧版 180 ms 上限并保持主元音主导）；修复编曲中塞音与塞擦音音素边界按当前宽度锁死导致只能右拉不能左缩的问题，改为物理刚性下限（不送气 11 ms、送气 16 ms）并补齐拖拽实时宽度预览；移除编曲页残留的手动送气/擦音设置下拉框并优化钢琴卷帘白键标注避让黑键\n- 全站播放交互与端侧对齐加固：统一声乐编曲台、语音合成、声道动态重建、发声调音台、发音探索等页面的空格键原地暂停/续播与选区内播放交互，同步更新三语使用指南；安卓端 Kotlin `IpaPhonetics32` 与 `test_g2p_bundle` 补齐 `ATR/RTR` 反向舌根附加符（`◌̘ / ◌̙`）塞擦音防误合并保护，编曲新增弹层复用 `.equalize-popover` 自动继承移动端避让与系统返回键关闭",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.11-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.11",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 73129771
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

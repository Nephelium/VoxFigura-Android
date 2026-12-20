# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-21T04:27:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.12",
      "version_code": 12200,
      "released_at": "2026-12-21",
      "title": "VoxFigura Android v1.1.12",
      "notes_markdown": "- 同步上游高基频声母清晰度全链路增强（基于上游 v1.1.8 补丁 998da9a）：安卓 Kotlin IPA2Tract-Lite 高音守卫新增 390–560 Hz 声道构型锚定与跨最长 240 ms 清辅音桥接，复用同一 200 Hz 参考通消除高音区塞音/塞擦音/擦音闭塞松弛，并完整保留显式声道锁、喉位高度钉选与发声态锁\n- C++17 Native DSP 宽带声码器（>600 Hz）三项精修对齐：为 >4.8 kHz 激励高频滚降加入起音与快速构音释放窗；反卷积声道传递函数与 50 Hz 增益平滑升级为边缘感知双边平滑，并引入 100 Hz 辅音保护门控（保护 0→1 发声起音、塞音除阻谱通量跃变与 2.5–9 kHz 口腔湍流，稳态高音元音纯净度保持不变）；>600 Hz 清辅音改用分布内 240 Hz 探测噪声谱，浊阻音与起音段按门控释放高频除阻/摩擦能量\n- 同步编曲台入声韵尾规则补充与三语界面更新：「入声韵尾」紧接辅音前过滤新增「仅在同部位辅音前不省略（异部位省略）」选项，与「仅在同部位辅音前省略」互斥，并补齐中/英/日三语词条与示例选择按钮图标排布微调",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.12-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.12",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 228537722
    },
    "lite": {
      "version": "1.1.12",
      "version_code": 12200,
      "released_at": "2026-12-21",
      "title": "VoxFigura Android Lite v1.1.12",
      "notes_markdown": "- 同步上游高基频声母清晰度全链路增强（基于上游 v1.1.8 补丁 998da9a）：安卓 Kotlin IPA2Tract-Lite 高音守卫新增 390–560 Hz 声道构型锚定与跨最长 240 ms 清辅音桥接，复用同一 200 Hz 参考通消除高音区塞音/塞擦音/擦音闭塞松弛，并完整保留显式声道锁、喉位高度钉选与发声态锁\n- C++17 Native DSP 宽带声码器（>600 Hz）三项精修对齐：为 >4.8 kHz 激励高频滚降加入起音与快速构音释放窗；反卷积声道传递函数与 50 Hz 增益平滑升级为边缘感知双边平滑，并引入 100 Hz 辅音保护门控（保护 0→1 发声起音、塞音除阻谱通量跃变与 2.5–9 kHz 口腔湍流，稳态高音元音纯净度保持不变）；>600 Hz 清辅音改用分布内 240 Hz 探测噪声谱，浊阻音与起音段按门控释放高频除阻/摩擦能量\n- 同步编曲台入声韵尾规则补充与三语界面更新：「入声韵尾」紧接辅音前过滤新增「仅在同部位辅音前不省略（异部位省略）」选项，与「仅在同部位辅音前省略」互斥，并补齐中/英/日三语词条与示例选择按钮图标排布微调",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.12-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.12",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 73145767
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

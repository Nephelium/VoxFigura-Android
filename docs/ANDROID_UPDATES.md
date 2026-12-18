# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-19T01:46:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.8",
      "version_code": 11800,
      "released_at": "2026-12-19",
      "title": "VoxFigura Android v1.1.8",
      "notes_markdown": "- 同步上游 v1.1.5 声乐编曲台升级：支持无待绑词直接落笔/双击画音符（自动补入默认开口元音）、多音符左右批量平移（同步平移手绘 F0）、重叠音符实时警示与一键「消除重叠」、真实比例琴键与窄音符防遮挡浮标、可见网格统一吸附、BPM 范围扩充至 20–300 及刷新自动恢复草稿\n- 轨道音量全链路修复与高分屏缩放：修复单人声试听/单音节试听/单轨导出忽略当前轨音量的问题，新增可实时调节并持久化的「监听总音量」（0%–200%，自动增益模式下后置至限幅器之后），外观页与布局页手动缩放统一扩充为 60%–130%（步长 1%）并修复多处暗色/皮肤样式\n- 端侧引擎与持久化词典备份加固：Kotlin 视觉声道重定向引擎新增 bellProtectMask 保护掩码与钟形覆盖逐段边界夹紧、锁定参考帧保留 VoQS HY 偏移及异常告警日志；本地词典备份服务端 1:1 同步 auxUpdatedAt 逐键时间戳 LWW、auxTombstones 删除墓碑、409 deleted_book_rejected 锁保护与 .bak 合法性校验；同步修复英语小写 ba 误拆双音节与多声部合唱舞台歌词优先读取",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.8-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.8",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 228301174
    },
    "lite": {
      "version": "1.1.8",
      "version_code": 11800,
      "released_at": "2026-12-19",
      "title": "VoxFigura Android Lite v1.1.8",
      "notes_markdown": "- 同步上游 v1.1.5 声乐编曲台升级：支持无待绑词直接落笔/双击画音符（自动补入默认开口元音）、多音符左右批量平移（同步平移手绘 F0）、重叠音符实时警示与一键「消除重叠」、真实比例琴键与窄音符防遮挡浮标、可见网格统一吸附、BPM 范围扩充至 20–300 及刷新自动恢复草稿\n- 轨道音量全链路修复与高分屏缩放：修复单人声试听/单音节试听/单轨导出忽略当前轨音量的问题，新增可实时调节并持久化的「监听总音量」（0%–200%，自动增益模式下后置至限幅器之后），外观页与布局页手动缩放统一扩充为 60%–130%（步长 1%）并修复多处暗色/皮肤样式\n- 端侧引擎与持久化词典备份加固：Kotlin 视觉声道重定向引擎新增 bellProtectMask 保护掩码与钟形覆盖逐段边界夹紧、锁定参考帧保留 VoQS HY 偏移及异常告警日志；本地词典备份服务端 1:1 同步 auxUpdatedAt 逐键时间戳 LWW、auxTombstones 删除墓碑、409 deleted_book_rejected 锁保护与 .bak 合法性校验；同步修复英语小写 ba 误拆双音节与多声部合唱舞台歌词优先读取",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.8-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.8",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 72909047
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

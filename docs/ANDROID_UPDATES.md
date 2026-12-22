# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-22T21:01:41+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.13",
      "version_code": 12300,
      "released_at": "2026-12-22",
      "title": "VoxFigura Android v1.1.13",
      "notes_markdown": "- 同步上游 VoxFigura v1.1.9（ddc4f35）：支持《汉字音典》文白与新老派读音层次筛选；安卓 Kotlin 端音典清洗管线升级至 v4，提取文读、白读、老派、新派、又读、俗读、训读、口语、书面与存疑标签并在查字与导出词典中完整保留，旧版已固定音典词典可一键刷新读音标签，同时放行高本汉拟音等短元音组合短音符\n- 端侧 Kotlin 声学管线五项精修：IPA2Tract-Lite 新增 ≥ 160 ms 长停顿零重叠跨句隔离，消除跨句协同构音串味并保留 ≤ 145 ms 短字间桥接；词尾无闻除阻喉塞 -ʔ 在 200 Hz 与 50 Hz 同步封口并保护词首与元音间除阻喉塞；汉学腭化塞音/鼻音（ȶ、ȶʰ、ȡ、ȵ）特征对齐 tʲ/tʲʰ/dʲ/ɲ；词尾送气塞音改为平滑尾音气压衰减；Text2Prosody 强送气 ʰʰ/ʱʱ 保持时长拉长\n- 同步前端多方言对比实验台字间间隔调节、非塞音/擦音清送气自动拆分、送气塞音韵尾释放保护及声乐编曲台与三语文案校准",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.13-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.13",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 228572974
    },
    "lite": {
      "version": "1.1.13",
      "version_code": 12300,
      "released_at": "2026-12-22",
      "title": "VoxFigura Android Lite v1.1.13",
      "notes_markdown": "- 同步上游 VoxFigura v1.1.9（ddc4f35）：支持《汉字音典》文白与新老派读音层次筛选；安卓 Kotlin 端音典清洗管线升级至 v4，提取文读、白读、老派、新派、又读、俗读、训读、口语、书面与存疑标签并在查字与导出词典中完整保留，旧版已固定音典词典可一键刷新读音标签，同时放行高本汉拟音等短元音组合短音符\n- 端侧 Kotlin 声学管线五项精修：IPA2Tract-Lite 新增 ≥ 160 ms 长停顿零重叠跨句隔离，消除跨句协同构音串味并保留 ≤ 145 ms 短字间桥接；词尾无闻除阻喉塞 -ʔ 在 200 Hz 与 50 Hz 同步封口并保护词首与元音间除阻喉塞；汉学腭化塞音/鼻音（ȶ、ȶʰ、ȡ、ȵ）特征对齐 tʲ/tʲʰ/dʲ/ɲ；词尾送气塞音改为平滑尾音气压衰减；Text2Prosody 强送气 ʰʰ/ʱʱ 保持时长拉长\n- 同步前端多方言对比实验台字间间隔调节、非塞音/擦音清送气自动拆分、送气塞音韵尾释放保护及声乐编曲台与三语文案校准",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.13-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.13",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 73181027
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

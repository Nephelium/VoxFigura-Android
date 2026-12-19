# VoxFigura Android 自动更新清单规范

VoxFigura Android 端（自 **`v1.1.2` / `versionCode = 11200`** 起）内置双通道版本检查与覆盖升级功能，本地回环 `/api/app/update-check` 固定屏蔽桌面网页版假更新弹窗，统一由原生 `AppUpdateManager` / `AppUpdateSheet` 从以下双源检查并校验安装：

1. **官网主清单**：`https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json`
2. **GitHub Releases 回退**：`https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest`（自动按风味匹配文件名含 `offlineFull` 或 `lite` 的 `.apk` 附件，以及 Release `digest` 中的 `sha256`）

## `android-latest.json` 示例格式

```json
{
  "schema": "voxfigura/android-update-manifest",
  "updated_at": "2026-12-20T04:40:00+08:00",
  "channels": {
    "offlineFull": {
      "version": "1.1.9",
      "version_code": 11900,
      "released_at": "2026-12-20",
      "title": "VoxFigura Android v1.1.9",
      "notes_markdown": "- 同步上游 v1.1.6 语音合成与时间轴升级：等时长改为自动/开/关三档（默认自动）并移除手动送气下限下拉框；已训练语言保留自然神经节奏，方言、古汉语与法/德/俄/泰/越/意/葡等未训练外语按舒入声分配时长（入声仅微缩韵母至 0.70×，声母保持原长，不误伤英语 `-t` 与上古汉语 `-ʔ`）；自动保证送气清晰，支持强送气 `ʰʰ` 与送气口腔擦音拆分，音节尾喉塞音 `ʔ` 仅持阻闭塞；时间轴塞音支持三段显示与拖拽分界手柄（总时长不变，手动拖后不被自动策略覆盖），并修复重开已保存工程调语速误改自然时长的问题\n- 古汉语拟音扩充至 21 套与繁简异体查字补全：将 Polyhedron 古韵拟音拆分为 2022 最新版与 2014 早期版两套并列方案（内置《关山酒》多轨编曲示例同步切换至 Polyhedron 2014），补录宋本《广韵》正字与异体字并重编台湾闽南语、梅县客家话、上海吴语、成都四川话方言分片；扩充一简对多繁与港台异体字双向对照，粤语三个入声调默认时长比例由 0.5 调为 0.7\n- 剪辑台导出容错、海报题目直点编辑与端侧对齐加固：缺失音频逐条分类提示并支持勾选跳过继续导出，点击监视器右侧海报题目区域直达标题编辑，补齐异步导入媒体引用保护防止偶发失效；安卓端 Kotlin `IpaPhonetics32` 同步新增重复送气标记折叠，G2P 回归校验扩展至 21 套古音、繁简扩展与新语种标签",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.9-offlineFull-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.9",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 228465908
    },
    "lite": {
      "version": "1.1.9",
      "version_code": 11900,
      "released_at": "2026-12-20",
      "title": "VoxFigura Android Lite v1.1.9",
      "notes_markdown": "- 同步上游 v1.1.6 语音合成与时间轴升级：等时长改为自动/开/关三档（默认自动）并移除手动送气下限下拉框；已训练语言保留自然神经节奏，方言、古汉语与法/德/俄/泰/越/意/葡等未训练外语按舒入声分配时长（入声仅微缩韵母至 0.70×，声母保持原长，不误伤英语 `-t` 与上古汉语 `-ʔ`）；自动保证送气清晰，支持强送气 `ʰʰ` 与送气口腔擦音拆分，音节尾喉塞音 `ʔ` 仅持阻闭塞；时间轴塞音支持三段显示与拖拽分界手柄（总时长不变，手动拖后不被自动策略覆盖），并修复重开已保存工程调语速误改自然时长的问题\n- 古汉语拟音扩充至 21 套与繁简异体查字补全：将 Polyhedron 古韵拟音拆分为 2022 最新版与 2014 早期版两套并列方案（内置《关山酒》多轨编曲示例同步切换至 Polyhedron 2014），补录宋本《广韵》正字与异体字并重编台湾闽南语、梅县客家话、上海吴语、成都四川话方言分片；扩充一简对多繁与港台异体字双向对照，粤语三个入声调默认时长比例由 0.5 调为 0.7\n- 剪辑台导出容错、海报题目直点编辑与端侧对齐加固：缺失音频逐条分类提示并支持勾选跳过继续导出，点击监视器右侧海报题目区域直达标题编辑，补齐异步导入媒体引用保护防止偶发失效；安卓端 Kotlin `IpaPhonetics32` 同步新增重复送气标记折叠，G2P 回归校验扩展至 21 套古音、繁简扩展与新语种标签",
      "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.9-lite-release.apk",
      "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.9",
      "sha256": "<64位小写SHA256>",
      "size_bytes": 73073941
    }
  }
}
```

> 发版约束：未来发布的新版本 APK 与上一版必须使用同一套持久化签名密钥（`voxfigura-release`）签名，并严格递增 `versionCode` 与 `versionName`，系统安装器才允许直接覆盖并保留用户本地模型与工程数据升级。

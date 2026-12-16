# VoxFigura-Android

[VoxFigura](https://github.com/Nephelium/VoxFigura) 的原生安卓端侧声学合成、国际音标查音与声道重建应用（**`v1.1.4`**，对应底层 **VoxFigura Core 2.2 M33**，同步上游最新词典四层学术分级、女声与擦化元音 / 双部位协同声学内核以及编曲与词典工作台升级）。

- 开源仓库：[https://github.com/Nephelium/VoxFigura-Android](https://github.com/Nephelium/VoxFigura-Android)
- 上游项目：[https://github.com/Nephelium/VoxFigura](https://github.com/Nephelium/VoxFigura)
- 官方主页：[https://www.phonetictoolbox.com/voxfigura/](https://www.phonetictoolbox.com/voxfigura/)

## 主要特性

- **同源端侧完整工作台**：通过原生 Jetpack Compose 外壳托管本地安全回环 HTTP 引擎（Ktor CIO）与上游 Web 工作台，并针对手机竖屏 / 横屏与平板自适应重构顶部「撤销 / 重做」快捷操作、底部导航、发音词典四层学术分级与连读变调规则校验交互、编曲钢琴卷帘批量音素/等分音符弹层及输入法防遮挡与防闪退时间轴交互。
- **Core 2.2 端侧神经声学与 C++17 NDK DSP**：
  - `onnxruntime-android`（文件路径 mmap + XNNPACK EP + `EngineSessionManager` 会话 LRU 峰值 ≤ 220 MB）驱动 `Text2Prosody-Lite`、`IPA2Tract-Lite`、`Tract2Area-Proxy`、`Tract2Vox-Lite`、`Vox2Tract-Lite`、`Vox2Align-Lite v2`、`DPDFNet2`、`Vox2Spk-Lite` 与内置 `SwiftF0`，支持擦化元音、双部位协同辅音、清鼻音、圆唇气声元音及女声 `W02` 全套声道与声门守卫。
  - C++17 NDK 原生计算层严格使用 `Float64` 完成 3 阶临界阻尼 `qTA` 递归、64 谐波 NSF、V5-TD-FIR / Wideband / LowCreak 24 kHz 声码器 DSP（含三段式噪声尖峰抑制守卫）、15 组 VoQS 发声态调制及并发 VTL 2.4 纯几何声道求解池。
- **零漂移 G2P 与词典系统**：嵌入式 QuickJS 单线程沙箱运行 `g2p-core.bundle.js`，离线覆盖普通话、粤语、现代汉语方言（含内置北大《汉语方言词汇》十八方言对比分片）、20 套古汉语拟音（含 2026 `unt` 切韵 RTR 方案）与可选隐藏趣味实验音系「不通话」，以及英/日/韩/西多语转写；严禁自内置 `osfans/MCPDict`，支持按需由用户通过系统文件选择器（SAF）只读挂载本地 `.db`/`.apk`（内嵌 `androidx.sqlite:sqlite-bundled` 原生 FTS5 引擎与 v3 学术标音清洗管线，全面兼容新版汉字音典全虚表数据库）。

## 双风味安装包（`v1.1.4`, `versionCode = 11400`）

| 风味 | 说明 |
| :--- | :--- |
| **`offlineFull`** | 内置全部 9 个 Core 2.2 离线模型与 IPA 实录证据包（161.16 MiB）及全量基础词典/字体，安装即全离线运行。 |
| **`lite`** | 内置全量词典、655 音标索引、`SwiftF0`（132 KB）与 `PTBIPAPlus` 字体；按需包走官网主镜像（`phonetictoolbox.com` / `browser-models/` 哈希命名直链）与 GitHub CDN 双源断点续传或本地导入。 |

## 许可证与合规声明

- 主程序源码与 VocalTractLab 2.4 派生纯几何模块遵循 **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)**，全文见 [`LICENSE`](./LICENSE)。
- 全部第三方组件、字体（`PTBIPAPlus` 为 `SIL OFL 1.1`）与词典独立聚合边界说明见 [`THIRD_PARTY_NOTICES.md`](./THIRD_PARTY_NOTICES.md)。

## 本地同步、测试与发布构建（Windows PowerShell）

```powershell
$env:JAVA_HOME = 'D:\Android Studio\jbr'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

# 1. 从只读上游同步资产、生成 upstream-lock.json 与验证 G2P Bundle / Native DSP
python -B -X utf8 scripts/sync_upstream.py --sync-from "..\黑客松"
python -B -X utf8 scripts/sync_upstream.py --verify --require-offline-models
node scripts/test_g2p_bundle.mjs
python -B -X utf8 scripts/test_native_dsp_parity.py

# 2. 仓库防线与全部单元测试（中文 Windows 测试需 COMPAT 读取 @argfile）
python -B -X utf8 scripts/check_repo_guard.py --all
.\gradlew.bat :core:domain:test :core:assets:testDebugUnitTest :core:engine:testDebugUnitTest :core:server:testDebugUnitTest :app:testOfflineFullDebugUnitTest :app:testLiteDebugUnitTest "-Dorg.gradle.jvmargs=-Xmx3072m -Dfile.encoding=COMPAT" --console=plain

# 3. 双风味 Debug & 签名 Release APK 构建
.\gradlew.bat :app:assembleOfflineFullDebug :app:assembleLiteDebug :app:assembleOfflineFullRelease :app:assembleLiteRelease --console=plain
```

> 签名凭证仅通过未入库的 `local.properties`（`VOXFIGURA_RELEASE_STORE_FILE` / `KEY_ALIAS` 等）或同名环境变量传入；禁止将 `.jks`、密码或 `local.properties` 提交至仓库。

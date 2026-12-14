# VoxFigura-Android 工程约定

> 适用范围：`VoxFigura-Android` 全仓（Kotlin + Jetpack Compose Shell + WebView/移动端适配叠加层 + Ktor CIO 本地回环引擎 + 嵌入式 QuickJS + ONNX Runtime Android + C++17 NDK / VTL 2.4）
> 许可证：`GPL-3.0-or-later`（含独立聚合方言分片，详见 [`LICENSE`](./LICENSE) 与 [`THIRD_PARTY_NOTICES.md`](./THIRD_PARTY_NOTICES.md)）

## 1. 模块分层与单向依赖

- `:app` → `:core:server` → `:core:{design, domain, g2p, engine, tract2d, assets}` → `:core:native-dsp`（保留 `:feature:{synth, ipa, lexicon, mirror}` 领域与设计扩展点，主交互壳由 `:app` + `:core:server` + 上游 `web` 产物及 `assets/android-overlay/` 驱动）
- `:core:domain` 为纯 JVM Kotlin 模块（零 Android 依赖），承载 M33 33 维契约与 32 维国际音标发音特征。
- UI / 路由层**严禁**绕过 `:core:engine` 直接持有未托管的 `OrtSession` 或模型文件路径；所有 `OrtSession` 生命周期统一归 `EngineSessionManager` 管理（文件路径 mmap、XNNPACK EP、关 `enableMemoryPattern`、LRU 峰值 ≤ 220 MB）。
- `:core:g2p` 将 QuickJS（128 MiB 堆上限）与 `g2p-core.bundle.js` 隔离在单线程调度器内，对外仅暴露 `suspend` API 与 `trimMemory()`。

## 2. 七条铁律

1. **上游只读**：上游桌面仓 `../黑客松` 对 Android 构建只读，资产、Core 2.2 模型清单与 `g2p-core.bundle.js` 均经 `upstream-lock.json` 与 `scripts/sync_upstream.py` 锁定 SHA-256。
2. **仓库防污染**：严禁提交 `.onnx` / `.so` / `.vfpack` / `.apk` / `.aab` / `.jks` / `local.properties` / 密钥 / `> 2 MiB` 文件与本机绝对路径（仅 `core/design/src/main/res/font/ptb_ipa_plus.ttf` 例外随仓库分发）。禁止 `git add .`、`git add -A` 或 `--no-verify`，必须显式列出提交文件并保持 `scripts/check_repo_guard.py --all` 通过。
3. **冻结声学契约**：严守 VoxFigura M33 33 维契约（`HX..SHIM`、`PR` 单位 `Pa`）、48 kHz 半开采样区间 `[start, end)` 与宽域 F0 守卫（`330/360/600/<80 Hz`）；领域 API 越界必须显式抛错，禁止静默夹紧。
4. **视觉与排版边界**：桌面与移动端图标/配色遵循 Editorial Phonetic Lab Token 与上游绘制图标体系，禁止 UI Emoji，禁用 M3 Dynamic Color；IPA 文本使用 `PTBIPAPlus-Regular` 并保留 `includeFontPadding = true`；手机端顶部栏在横竖屏下均须保留可用的「撤销 / 重做」操作入口。
5. **数值精度底线**：NSF 64 谐波累加与相位递推、1024-pt FFT/最小相位倒谱、3 阶临界阻尼 qTA 递归全程使用 `Float64`（`double`）。
6. **变更验证**：修改 DSP、qTA、G2P、服务端路线或模型管线后，必须通过单元测试、G2P 回归与 Native DSP 对拍并在提交前跑通全量检查。
7. **语音学术语规范**：严禁自造词，全仓界面、文档、JS/CSS 与注释须严格遵循 [`docs/TERMINOLOGY.md`](./docs/TERMINOLOGY.md) 标准语音学术语，并由 `scripts/check_repo_guard.py` 自动拦截禁词。

## 3. Windows PowerShell 构建与验证命令

```powershell
$env:JAVA_HOME = 'D:\Android Studio\jbr'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

# 1. 同步上游锁定资产、全量离线模型与 QuickJS G2P Bundle
python -B -X utf8 scripts/sync_upstream.py --sync-from "..\黑客松"
python -B -X utf8 scripts/sync_upstream.py --verify --require-offline-models
node scripts/test_g2p_bundle.mjs
python -B -X utf8 scripts/test_native_dsp_parity.py

# 2. 仓库防线、全部单元测试（中文 Windows 需 COMPAT 读取 @argfile）与双风味 APK 构建
python -B -X utf8 scripts/check_repo_guard.py --all
.\gradlew.bat :core:domain:test :core:assets:testDebugUnitTest :core:engine:testDebugUnitTest :core:server:testDebugUnitTest :app:testOfflineFullDebugUnitTest :app:testLiteDebugUnitTest "-Dorg.gradle.jvmargs=-Xmx3072m -Dfile.encoding=COMPAT" --console=plain
.\gradlew.bat :app:assembleOfflineFullDebug :app:assembleLiteDebug :app:assembleOfflineFullRelease :app:assembleLiteRelease --console=plain
```

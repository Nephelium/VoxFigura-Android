# VoxFigura-Android 系统架构设计

## 1. 技术栈与模块边界（v1.1.8 / Core 2.2）

```text
:app (Compose Shell, Android WebView, 顶部撤销/重做叠加层, PackManagerSheet, AppUpdateSheet, SAF Picker)
  │  └─ loopback HTTP/1.1 + HttpOnly SameSite=Strict Cookie + Host/Origin 校验
  ▼
:core:server (Ktor CIO LocalEngineServer 固定首选端口 + reuseAddress: 静态/gzip/.vfgz/.vcproj 服务, VTL/M27/Model/MCPDict/UserData 持久化词典 API, 原生 MediaCodec/EGL MP4 与 M4A 编码, Android SAF 暂存导出)
  ├── :core:domain   (纯 JVM: M33 33维契约, 32维音标特征, 15组 VoQS 预设, 48kHz 半开区间, Pa)
  ├── :core:assets   (upstream-lock.json SHA-256 校验, browser-models/ 双镜像断点续传, .vfpack 本地导入)
  ├── :core:g2p      (嵌入式 QuickJS 128 MiB 单线程沙箱 + g2p-core.bundle.js + AssetManager 按需解压)
  ├── :core:engine   (EngineSessionManager mmap/XNNPACK/LRU<=220MB, CoreSynthesisPipeline, MirrorInversion, SwiftF0, AudioTrack)
  ├── :core:tract2d  (矢状面几何辅助与表单映射)
  └── :core:design   (Editorial Phonetic Lab Token, PTBIPAPlus-Regular)
        │
        ▼
:core:native-dsp (C++17 NDK: Float64 3阶 qTA, V5-TD-FIR / Wideband / LowCreak 声码器 DSP, VoQS 调制, VTL 2.4 并发求解池)
```

## 2. 资源分层与按需包策略

| 分发层级 | 内容 | 体积 | 说明 |
| :--- | :--- | :--- | :--- |
| **Base APK 内置** | 全部多语/方言/古音词典（`.vfgz`） + 655 音标 + `SwiftF0` + `PTBIPAPlus` + 声学参考表 + 上游构建前端与移动适配层 | ~68 MiB（未压）/ ~43 MB APK | 安装即可离线查音、查音标与查看声道几何 |
| **按需包 `core-synth`** | `Text2Prosody-Lite` + `IPA2Tract-Lite` + `Tract2Area-Proxy` + `Tract2Vox-Lite` | 80.14 MiB | 端侧离线文本/IPA Core 2.2 神经合成（`offlineFull` 直接内置） |
| **按需包 `mirror-inversion`** | `Vox2Tract-Lite` + `Vox2Align-Lite v2` | 60.27 MiB | 声道重建动态与 CTC 音素强制对齐（`offlineFull` 直接内置） |
| **按需包 `denoise`** | `DPDFNet2` (`dpdfnet2_48khz_hr.onnx`) | 10.01 MiB | 48 kHz 擦音保护降噪（`offlineFull` 直接内置） |
| **按需包 `voice-clone`** | `Vox2Spk-Lite` (512 维声纹) | 8.79 MiB | 经知情同意弹窗后启用音色向量提取（`offlineFull` 直接内置） |
| **按需包 `ipa-recordings`** | `ipa-reference-evidence.vfpack` | 1.95 MiB | 真人 IPA 实录音频与参考声道轨迹（`offlineFull` 直接内置） |

## 3. 内存、安全与精度红线

- **ORT 会话 LRU**：`EngineSessionManager` 通过文件 mmap 加载（不一次性全量常驻内存），关闭 `enableMemoryPattern`、`interOp=1`，并在 `onTrimMemory` 与包变更时同步驱逐闲置会话，控制峰值 ≤ 220 MB。
- **Float64 关键路径**：3 阶 qTA 递归、64 谐波 NSF 相位累加、1024-pt FFT 与最小相位倒谱统一用 `double`。
- **本地安全边界**：`LocalEngineServer` 仅监听 `127.0.0.1` 随机端口，强制校验一次性引导 nonce 换取 `HttpOnly; SameSite=Strict` 会话 Cookie、Host/Origin/Sec-Fetch-Site 头以及路径穿越防护。

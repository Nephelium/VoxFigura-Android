# VoxFigura-Android Third-Party Notices & License Attribution

`VoxFigura-Android` application code and VocalTractLab-derived native geometry adapters are distributed under **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)**; see [`LICENSE`](./LICENSE).

---

## 1. Core Native & Font Components

- **VocalTractLab 2.4 (Pure Geometry & Speaker Presets)** — `GPL-3.0-or-later`
  - Upstream C++20/17 geometry solver under `core/native-dsp/src/main/cpp/vtl24/` and anatomical speakers `JD2.speaker`, `W02.speaker`, `M01.speaker`.
  - License text bundled in runtime assets (`app/src/main/assets/voxfigura/licenses/VTL-LICENSE.txt`).
- **PTBIPAPlus Font (`core/design/src/main/res/font/ptb_ipa_plus.ttf`)** — `SIL Open Font License 1.1 (OFL-1.1)`
  - Preserves tone-letter ligatures, pre-composed IPA/extIPA glyphs, and historical Chinese tone contours; full license at [`licenses/OFL-PTBIPAPlus.txt`](./licenses/OFL-PTBIPAPlus.txt).

## 2. Android Runtime Libraries

- **ONNX Runtime Android (`com.microsoft.onnxruntime:onnxruntime-android`)** — `MIT`
- **QuickJS / `quickjs-kt-android` (`io.github.dokar3:quickjs-kt-android`)** — `MIT`
- **Ktor Server CIO (`io.ktor:ktor-server-*`) & Kotlinx Serialization / Coroutines** — `Apache-2.0`
- **AndroidX Core / Activity / Compose / WebKit / Lifecycle** — `Apache-2.0`
- **AndroidX SQLite Bundled (`androidx.sqlite:sqlite-bundled:2.7.1`, with SQLite FTS5 & 16 KB ELF alignment)** — `Apache-2.0` & `SQLite Public Domain`

## 3. Bundled Micro-Models & On-Demand AI Extensions

- **SwiftF0 (`swift-f0.onnx`, bundled)** — `MIT`
- **DPDFNet2 (`dpdfnet2_48khz_hr.onnx`, on-demand / `offlineFull`)** — `MIT`
- **VoxFigura Core 2.2 Neural Models** (`Text2Prosody-Lite`, `IPA2Tract-Lite`, `Tract2Area-Proxy`, `Tract2Vox-Lite`, `Vox2Tract-Lite`, `Vox2Align-Lite v2`, `Vox2Spk-Lite`) — `GPL-3.0-or-later` / Upstream VoxFigura model release terms.
- **IPA Reference Evidence Pack (`ipa-reference-evidence.vfpack`)** — Author reference recordings & trajectories (attribution required).

## 4. Linguistic Datasets (Mere Aggregation in Runtime Assets)

Phonetic lexicons and dialect tables live as independent aggregated `.tsv.vfgz` / `.dict.vfgz` files under runtime assets (`app/src/main/assets/voxfigura/dicts/`, synced from upstream `public/vocal-tract/assets/` & `public/licenses/`):

- **Carnegie Mellon Pronouncing Dictionary (`cmudict.dict.vfgz`)** — `BSD-2-Clause`
- **Chengdu ShuPin (`sinitic-dialects-v1/cmn-cd.tsv.vfgz`, `Papnas/shupin`)** — `GPL-3.0` (sole version without `or later`, preserved verbatim as separate data aggregation)
- **PKU Zihui (`beida-zihui`), Liu-19, PBOC, Rime Cantonese, Korean MFA, Sagart-Baxter / Schuessler OC** — `CC BY 4.0`
- **Chhoetaigi iTaigi, NK2028** — `CC0 1.0`
- **Sinitic Dialects Aggregated Tables** — `CC-BY-SA-4.0` (`sinitic-dialects-attribution.txt`)
- **OpenCC Data, WikiPron, Shuowen** — `Apache-2.0`
- **NAIST Japanese Dictionary** — `NAIST-2003`
- **Unicode Character Database Excerpts** — `Unicode-3.0`

## 5. External Optional User-Mounted Database Policy

- **`osfans/MCPDict` (`mcpdict.db`)**: Zero copies are bundled, hosted, or mirrored in `VoxFigura-Android` APKs or repositories. Users optionally point the read-only SAF picker to a local `.db` obtained independently from `https://github.com/osfans/MCPDict/releases/latest` (or use online per-lect lookup inside Web UI).

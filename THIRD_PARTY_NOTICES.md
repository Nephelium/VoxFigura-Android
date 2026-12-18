# VoxFigura-Android Third-Party Notices & License Attribution

`VoxFigura-Android` application code and VocalTractLab-derived native geometry adapters are distributed under **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)**; see [`LICENSE`](./LICENSE).

---

## 1. Core Native & Font Components

- **VocalTractLab 2.4 (Pure Geometry & Speaker Presets)** — `GPL-3.0-or-later`
  - Upstream C++20/17 geometry solver under `core/native-dsp/src/main/cpp/vtl24/` and anatomical speakers `JD2.speaker`, `W02.speaker`, `M01.speaker`.
  - License text bundled in runtime assets (`app/src/main/assets/voxfigura/licenses/VTL-LICENSE.txt`).
- **PTBIPAPlus Font (`core/design/src/main/res/font/ptb_ipa_plus.ttf`)** — `SIL Open Font License 1.1 (OFL-1.1)`
  - Derived from **Doulos SIL v7.000** (SIL Global) and **Noto Sans Math**; preserves tone-letter ligatures, pre-composed IPA/extIPA glyphs, and historical Chinese tone contours; full license at [`licenses/OFL-PTBIPAPlus.txt`](./licenses/OFL-PTBIPAPlus.txt).
- **Doulos SIL v7.000 (`DoulosSIL-Regular.ttf`, Web UI runtime assets)** — `SIL Open Font License 1.1 (OFL-1.1)` (SIL Global)
- **3D Human Head Mesh (`anatomy/head.json`)** — `CC0-1.0` (`byzmod3d / FACE2`)
- **Statistical Healthy Human Nasal Cavity 3D Mesh (`web/vocal-tract/assets/nasal.json`)** — `CC BY 4.0`
  - Brüning, Hildebrandt, Heppt, Schmidt, Lamecker, Szengel, Amiridze, Ramm, Bindernagel, Zachow & Goubergrits (2020), Figshare DOI `10.6084/m9.figshare.9585410.v4`; spatially registered for real-time 2D/3D nasal cavity rendering with attribution preserved.

## 2. Android Runtime Libraries

- **ONNX Runtime Android (`com.microsoft.onnxruntime:onnxruntime-android`)** — `MIT`
- **QuickJS / `quickjs-kt-android` (`io.github.dokar3:quickjs-kt-android`)** — `MIT`
- **Ktor Server CIO (`io.ktor:ktor-server-*`) & Kotlinx Serialization / Coroutines** — `Apache-2.0`
- **AndroidX Core / Activity / Compose / WebKit / Lifecycle** — `Apache-2.0`
- **AndroidX SQLite Bundled (`androidx.sqlite:sqlite-bundled:2.7.1`, with SQLite FTS5 & 16 KB ELF alignment)** — `Apache-2.0` & `SQLite Public Domain`
- **PDF.js (`pdfjs-dist`, bundled in Web UI runtime assets with CMap tables)** — `Apache-2.0`
- **KaTeX (bundled in Web UI runtime assets for acoustic & phonetic formula rendering)** — `MIT`

## 3. Bundled Micro-Models & On-Demand AI Extensions

- **SwiftF0 (`swift-f0.onnx`, bundled)** — `MIT`
- **DPDFNet2 (`dpdfnet2_48khz_hr.onnx`, on-demand / `offlineFull`)** — `Apache-2.0`
- **VoxFigura Core 2.2 Neural Models** (`Text2Prosody-Lite`, `IPA2Tract-Lite`, `Tract2Area-Proxy`, `Tract2Vox-Lite`, `Vox2Tract-Lite`, `Vox2Align-Lite v2`, `Vox2Spk-Lite`) — `GPL-3.0-or-later` / Upstream VoxFigura model release terms.
- **IPA Reference Evidence Pack (`ipa-reference-evidence.vfpack`)** — Author reference recordings & trajectories (attribution required).

## 4. Linguistic Datasets (Mere Aggregation in Runtime Assets)

Phonetic lexicons and dialect tables live as independent aggregated `.tsv.vfgz` / `.dict.vfgz` files under runtime assets (`app/src/main/assets/voxfigura/dicts/`, synced from upstream `public/vocal-tract/assets/` & `public/licenses/`):

- **Carnegie Mellon Pronouncing Dictionary (`cmudict.dict.vfgz`)** — `BSD-2-Clause`
- **Chengdu ShuPin (`sinitic-dialects-v1/cmn-cd.tsv.vfgz`, `Papnas/shupin`)** — `GPL-3.0` (sole version without `or later`, preserved verbatim as separate data aggregation)
- **Beida 18-Dialect CLDF (`sinitic-dialects-v1/beida-18.tsv.vfgz`, `lexibank/beidasinitic` @ `6bb8f57`, derived from Peking University 1964 《汉语方言词汇》)** — `CC BY 4.0` (`licenses/beidasinitic-cc-by-4.0.txt`, catalog-only comparative table)
- **PBOC, Rime Cantonese, Korean MFA, Sagart-Baxter / Schuessler OC** — `CC BY 4.0`
- **Chhoetaigi iTaigi (`sinitic-dialects-v1/nan-tw-itaigi.tsv.vfgz`), NK2028** — `CC0 1.0`
- **NK2028 Qieyun / Historical Chinese Extrapolations (`mc-qieyun-v1/schemes/*.tsv.vfgz`, derived via `nk2028/tshet-uinh-examples`)** — `MIT`
- **Sinitic Dialects Aggregated Tables (`nan-tw-taihoa.tsv.vfgz`, `hak-mh.tsv.vfgz`, `wuu-sh.tsv.vfgz`)** — `CC-BY-SA-4.0` (`licenses/sinitic-dialects-attribution.txt`, GPLv3 §5 Mere Aggregation)
- **OpenCC Data, WikiPron, Shuowen** — `Apache-2.0`
- **NAIST Japanese Dictionary & UniDic (`ja-accent-v1/*`)** — `Modified BSD License (NAIST-2003)`
- **Salamander Grand Piano v3 (`web/audio/salamander-piano/*`)** — `CC BY 3.0` (Alexander Holm)
- **Unicode Character Database Excerpts** — `Unicode-3.0`

## 5. External Optional User-Mounted Database Policy

- **`osfans/MCPDict` (`mcpdict.db`)**: Zero copies are bundled, hosted, or mirrored in `VoxFigura-Android` APKs or repositories. Users optionally point the read-only SAF picker to a local `.db` obtained independently from `https://github.com/osfans/MCPDict/releases/latest` (or use online per-lect lookup inside Web UI).

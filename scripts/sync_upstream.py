#!/usr/bin/env python3
"""Generate upstream-lock.json, sync read-only assets from upstream VoxFigura, and verify SHA-256."""
from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

REPO_ROOT = Path(__file__).resolve().parent.parent
LOCK_PATH = REPO_ROOT / "upstream-lock.json"
ASSETS_ROOT = REPO_ROOT / "app" / "src" / "main" / "assets" / "voxfigura"
OFFLINE_FULL_MODELS_ROOT = REPO_ROOT / "app" / "src" / "offlineFull" / "assets" / "voxfigura" / "models"
VTL24_OUT_ROOT = REPO_ROOT / "core" / "native-dsp" / "src" / "main" / "cpp" / "vtl24"
FONT_OUT = REPO_ROOT / "core" / "design" / "src" / "main" / "res" / "font" / "ptb_ipa_plus.ttf"

EXPECTED_VTL24_API_SHA256 = "aa696bf4cf5c44cbd433304943aebb241e5ea3064b949daf5ea09f96567cff9b"
VTL24_CPP_NAMES = (
    "Geometry", "Surface", "VocalTract", "Tube", "Splines",
    "XmlNode", "XmlHelper", "Dsp", "Signal", "IirFilter",
    "Constants", "TlModel", "Matrix2x2",
    "Synthesizer", "TdsModel", "Glottis", "GeometricGlottis2019",
    "GeometricGlottis2025", "TriangularGlottis", "LfPulse",
    "GesturalScore", "TimeFunction", "Sampa", "SegmentSequence",
)

MIRRORS = [
    "https://www.phonetictoolbox.com/voxfigura/app/",
    "https://nephelium.github.io/VoxFigura/app/",
]

# Authoritative latest trained models live under engine/model_bundle/models/ (+ ptb neural)
ONDEMAND_PACKS = {
    "Text2Prosody-Lite.onnx": ("core-synth", "engine/model_bundle/models/Text2Prosody-Lite/text2prosody_lite.onnx", "Text2Prosody-Lite", "文本韵律预测模型", "VoxFigura Model Weights (Research/Check Upstream)"),
    "IPA2Tract-Lite.onnx": ("core-synth", "engine/model_bundle/models/IPA2Tract-Lite/ipa2tract_lite.onnx", "IPA2Tract-Lite", "音素声道构音协同预测模型", "VoxFigura Model Weights (Research/Check Upstream)"),
    "Tract2Area-Proxy.onnx": ("core-synth", "engine/model_bundle/models/IPA2Tract-Lite/tract2area_proxy.onnx", "Tract2Area-Proxy", "声道参数转截面面积代理模型", "VoxFigura Model Weights (Research/Check Upstream)"),
    "Tract2Vox-Lite.onnx": ("core-synth", "engine/model_bundle/models/Tract2Vox-Lite/tract2vox_lite.onnx", "Tract2Vox-Lite", "声道特征神经声码器", "VoxFigura Model Weights (Research/Check Upstream)"),
    "Vox2Tract-Lite.onnx": ("mirror-inversion", "engine/model_bundle/models/Vox2Tract-Lite/vox2tract_lite.onnx", "Vox2Tract-Lite", "声学反演声道构音重建模型", "VoxFigura Model Weights (Research/Check Upstream)"),
    "Vox2Align-Lite.onnx": ("mirror-inversion", "engine/model_bundle/models/Vox2Align-Lite/vox2align_lite_v2.onnx", "Vox2Align-Lite v2", "语音音素CTC与边界强制对齐模型", "VoxFigura Model Weights (Research/Check Upstream)"),
    "DPDFNet.onnx": ("denoise", "engine/model_bundle/ptb/resources/neural/dpdfnet2_48khz_hr.onnx", "DPDFNet2", "48 kHz 高解析擦音保护降噪模型", "Apache-2.0 / Upstream DPDFNet2"),
    "Vox2Spk-Lite.onnx": ("voice-clone", "engine/model_bundle/models/Vox2Spk-Lite/vox2spk_lite.onnx", "Vox2Spk-Lite", "512 维说话人声纹音色编码器", "VoxFigura Model Weights (Restricted / Opt-in Consent)"),
    "ipa-reference-evidence.vfpack": ("ipa-recordings", "assets/web-synthesis/ipa-reference-evidence.vfpack", "IPA Reference Evidence Pack", "国际音标实录与参考轨迹扩展包", "VoxFigura Author Recordings (Non-Commercial / Attribution)"),
}

VTL_CORRESPONDING_ZIP = "packages/model-adapters/src/browser-vtl-assets/corresponding-source.zip"
VTL_INNER_ZIP = "resources/vocal_tract/sources/VTL2.4-API-source.zip"


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def read_vtl_license_bytes(upstream: Path) -> bytes:
    outer = upstream / VTL_CORRESPONDING_ZIP
    with zipfile.ZipFile(outer) as zouter:
        inner_bytes = zouter.read(VTL_INNER_ZIP)
    with zipfile.ZipFile(io.BytesIO(inner_bytes)) as zinner:
        return zinner.read("license.txt")


_SPEAKER_META_CACHE: dict[tuple[Path, str], bytes] = {}


def read_speaker_meta_bytes(upstream: Path, speaker: str) -> bytes:
    """Generate fresh upstream VTL speaker metadata read-only; fall back to prewarm snapshots only on failure."""
    key = (upstream.resolve(), speaker)
    cached = _SPEAKER_META_CACHE.get(key)
    if cached is not None:
        return cached
    helper_code = (
        "import json, sys; "
        "from pathlib import Path; "
        "up = Path(sys.argv[1]); spk = sys.argv[2]; "
        "sys.path.insert(0, str(up / 'engine')); "
        "sys.path.insert(0, str(up)); "
        "from dense_channel import DenseEngineManager; "
        "meta = DenseEngineManager().metadata(spk); "
        "sys.stdout.buffer.write(json.dumps(meta, ensure_ascii=False).encode('utf-8'))"
    )
    try:
        data = subprocess.check_output(
            [sys.executable, "-B", "-X", "utf8", "-c", helper_code, str(upstream), speaker],
        )
        _SPEAKER_META_CACHE[key] = data
        return data
    except Exception:
        for candidate in (
            upstream / "public" / "prewarm" / f"meta_{speaker}.json",
            upstream / "dist-public" / "prewarm" / f"meta_{speaker}.json",
            upstream / "dist-public-engine" / "prewarm" / f"meta_{speaker}.json",
        ):
            if candidate.is_file():
                data = candidate.read_bytes()
                _SPEAKER_META_CACHE[key] = data
                return data
        raise


def copy_deterministic_file(src: Path, dst: Path, compress_gz: bool = False) -> tuple[int, str]:
    dst.parent.mkdir(parents=True, exist_ok=True)
    if compress_gz:
        data = src.read_bytes()
        with dst.open("wb") as raw_fh:
            with gzip.GzipFile(filename="", fileobj=raw_fh, mode="wb", mtime=0) as gz_fh:
                gz_fh.write(data)
    else:
        shutil.copyfile(src, dst)
    return dst.stat().st_size, sha256_file(dst)


def write_deterministic_bytes(data: bytes, dst: Path) -> tuple[int, str]:
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_bytes(data)
    return len(data), sha256_bytes(data)


def gz_to_vfgz_rel(rel: str) -> str:
    """Rename trailing .gz -> .vfgz so Android AAPT2 preserves gzip payloads intact."""
    return rel[:-3] + ".vfgz" if rel.endswith(".gz") else rel


def collect_bundled_specs(upstream: Path) -> list[dict]:
    specs: list[dict] = []

    def add(src_rel: str, dst_rel: str, category: str, license_name: str, compress_gz: bool = False) -> None:
        src = upstream / src_rel
        if not src.is_file():
            raise FileNotFoundError(f"Missing upstream asset: {src}")
        specs.append({
            "id": dst_rel,
            "category": category,
            "tier": "bundled",
            "upstream_rel": src_rel.replace("\\", "/"),
            "upstream_sha256": sha256_file(src),
            "upstream_bytes": src.stat().st_size,
            "target_rel": dst_rel.replace("\\", "/"),
            "compress_gz": compress_gz,
            "license": license_name,
        })

    # 1. Dictionaries under public/vocal-tract/assets (stage .gz as .vfgz to bypass AAPT2 stripping)
    vt_assets = upstream / "public" / "vocal-tract" / "assets"
    mc_manifest_path = vt_assets / "mc-qieyun-v1" / "manifest.json"
    mc_active_files: set[str] | None = None
    if mc_manifest_path.is_file():
        mc_manifest = json.loads(mc_manifest_path.read_text(encoding="utf-8"))
        if isinstance(mc_manifest.get("files"), dict):
            mc_active_files = set(mc_manifest["files"].keys())
    for f in sorted(vt_assets.rglob("*")):
        if not f.is_file():
            continue
        rel_sub = f.relative_to(vt_assets).as_posix()
        if rel_sub in ("nasal.json", "nasal-section.mjs"):
            continue
        if (
            rel_sub.startswith("mc-qieyun-v1/")
            and rel_sub != "mc-qieyun-v1/manifest.json"
            and mc_active_files is not None
            and rel_sub[len("mc-qieyun-v1/"):] not in mc_active_files
        ):
            continue
        if rel_sub == "head.json":
            add(f"public/vocal-tract/assets/{rel_sub}", "anatomy/head.json", "anatomy", "GPL-3.0-or-later")
        elif rel_sub == "cmudict.dict":
            add(f"public/vocal-tract/assets/{rel_sub}", "dicts/cmudict.dict.vfgz", "dictionary", "BSD-2-Clause (CMUdict)", compress_gz=True)
        else:
            add(f"public/vocal-tract/assets/{rel_sub}", f"dicts/{gz_to_vfgz_rel(rel_sub)}", "dictionary", "See public/licenses/ & sinitic-dialects-attribution.txt")

    # 2. Mandarin IPA data + 655 IPA Plus catalog (gzip-9 -> .vfgz)
    add("packages/g2p-ts/src/ipa-data.json", "dicts/ipa-data.json.vfgz", "dictionary", "GPL-3.0-or-later", compress_gz=True)
    add("public/data/ipa-plus-catalog.json", "catalog/ipa-plus-catalog.json.vfgz", "catalog", "CC-BY-SA / GPL-3.0-or-later", compress_gz=True)

    # 3. Updated authoritative model sidecars from engine/model_bundle/models/
    add("engine/model_bundle/models/IPA2Tract-Lite/canonical_m33_poses_narrow.json", "acoustic/canonical-m33-poses-narrow.json", "acoustic-helper", "VoxFigura Core 1.0.0")
    add("engine/model_bundle/models/IPA2Tract-Lite/ref_dynamic_m33_bank.json", "acoustic/ref-dynamic-m33-bank.json.vfgz", "acoustic-helper", "VoxFigura Core 1.0.0", compress_gz=True)
    add("engine/model_bundle/models/Tract2Vox-Lite/tract2vox_m33_24k_nsf_params.json", "acoustic/tract2vox-m33-nsf-params.json", "acoustic-helper", "VoxFigura Core 1.0.0")
    add("engine/model_bundle/models/Vox2Align-Lite/vox2align_m33_vocab.json", "acoustic/vox2align-m33-vocab.json", "acoustic-helper", "VoxFigura Core 1.0.0")

    # 4. Remaining acoustic helpers & 2D anatomy registrations
    for name in (
        "default-ipa-poses.vfpack",
        "synthesis-preview-embedding.f32",
        "synthesis-female-embedding.f32",
        "ipa-recorded-poses.json",
        "formants-recorded.json",
        "formants-transfer-JD2.json",
        "formants-transfer-W02.json",
        "formants-transfer-M01.json",
        "formants-transfer-JD2-2D.json",
        "formants-transfer-W02-2D.json",
    ):
        add(f"assets/web-synthesis/{name}", f"acoustic/{name}", "acoustic-helper", "VoxFigura Core 1.0.0")

    add("engine/m33_voqs_presets.json", "acoustic/m33_voqs_presets.json", "acoustic-helper", "VoxFigura Core 1.0.0")
    add("src/vendor/m27-tract-studio/registered-head.json", "anatomy/registered-head.json", "anatomy", "GPL-3.0-or-later / CC0")
    add("engine/vtl_native/native/JD2.speaker", "anatomy/JD2.speaker", "anatomy", "GPL-3.0-or-later (VTL 2.4)")
    add("engine/vtl_native/native/W02.speaker", "anatomy/W02.speaker", "anatomy", "GPL-3.0-or-later (VTL 2.4)")
    add("engine/vtl_native/native/M01.speaker", "anatomy/M01.speaker", "anatomy", "GPL-3.0-or-later (VTL 2.4)")
    for speaker in ("JD2", "W02"):
        meta_name = f"meta_{speaker}.json"
        meta_bytes = read_speaker_meta_bytes(upstream, speaker)
        specs.append({
            "id": f"anatomy/{meta_name}",
            "category": "anatomy",
            "tier": "bundled",
            "upstream_rel": f"engine/dense_channel.py!metadata({speaker})",
            "upstream_sha256": sha256_bytes(meta_bytes),
            "upstream_bytes": len(meta_bytes),
            "target_rel": f"anatomy/{meta_name}",
            "compress_gz": False,
            "license": "GPL-3.0-or-later (VTL 2.4)",
        })

    # 5. Bundled micro-model SwiftF0 (135 KB)
    add("engine/model_bundle/ptb/resources/neural/swift-f0-0.3.0.onnx", "models/swift-f0.onnx", "micro-model", "MIT")

    # 6. Font (PTBIPAPlus-Regular.ttf -> res/font/ptb_ipa_plus.ttf)
    add("public/fonts/PTBIPAPlus-Regular.ttf", "res:font/ptb_ipa_plus.ttf", "font", "SIL OFL 1.1")
    add("public/fonts/OFL-PTBIPAPlus.txt", "licenses/OFL-PTBIPAPlus.txt", "license", "SIL OFL 1.1")

    # 7. Attribution licenses + nested VTL 2.4 license
    lic_dir = upstream / "public" / "licenses"
    for f in sorted(lic_dir.glob("*.txt")):
        if f.name.startswith("onnxruntime-web-"):
            continue
        add(f"public/licenses/{f.name}", f"licenses/{f.name}", "license", "Attribution")

    vtl_lic_bytes = read_vtl_license_bytes(upstream)
    specs.append({
        "id": "licenses/VTL-LICENSE.txt",
        "category": "license",
        "tier": "bundled",
        "upstream_rel": f"{VTL_CORRESPONDING_ZIP}!{VTL_INNER_ZIP}!license.txt",
        "upstream_sha256": sha256_bytes(vtl_lic_bytes),
        "upstream_bytes": len(vtl_lic_bytes),
        "target_rel": "licenses/VTL-LICENSE.txt",
        "compress_gz": False,
        "license": "GPL-3.0-or-later (VocalTractLab 2.4)",
    })

    return specs


def collect_ondemand_specs(upstream: Path) -> list[dict]:
    out: list[dict] = []
    for key, (pack_id, upstream_rel, official_name, zh_name, lic) in ONDEMAND_PACKS.items():
        src = upstream / upstream_rel
        if not src.is_file():
            raise FileNotFoundError(f"Missing authoritative upstream model/pack: {src}")
        file_sha = sha256_file(src)
        p_key = Path(key)
        out.append({
            "id": key,
            "pack_id": pack_id,
            "tier": f"ondemand:{pack_id}",
            "official_name": official_name,
            "zh_name": zh_name,
            "bytes": src.stat().st_size,
            "sha256": file_sha,
            "mirror_rel": f"browser-models/{p_key.stem}-{file_sha[:16]}{p_key.suffix}",
            "upstream_bundle_rel": upstream_rel,
            "bundled_in_offline_full": True,
            "license": lic,
        })
    return out


def generate_lock(upstream: Path) -> dict:
    commit = subprocess.check_output(["git", "-C", str(upstream), "rev-parse", "HEAD"], text=True, encoding="utf-8").strip()
    upstream_dirty = bool(
        subprocess.check_output(["git", "-C", str(upstream), "status", "--porcelain"], text=True, encoding="utf-8").strip()
    )
    lock = {
        "schema": "voxfigura_android_upstream_lock_v1",
        "upstream_commit": commit,
        "upstream_dirty": upstream_dirty,
        "mirrors": MIRRORS,
        "bundled": collect_bundled_specs(upstream),
        "ondemand": collect_ondemand_specs(upstream),
        "generated_bundles": [],
    }
    LOCK_PATH.write_text(json.dumps(lock, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Generated {LOCK_PATH} (commit={commit[:12]}, bundled={len(lock['bundled'])}, models={len(lock['ondemand'])})")
    return lock


def sync_vtl24_sources(upstream: Path) -> list[dict]:
    outer = upstream / VTL_CORRESPONDING_ZIP
    if not outer.is_file():
        raise FileNotFoundError(f"Missing VTL corresponding-source archive: {outer}")

    with tempfile.TemporaryDirectory() as tmp_str:
        tmp_dir = Path(tmp_str)
        with zipfile.ZipFile(outer) as zouter:
            zouter.extractall(tmp_dir)

        inner_zip = tmp_dir / VTL_INNER_ZIP
        inner_sha = sha256_file(inner_zip)
        if inner_sha != EXPECTED_VTL24_API_SHA256:
            raise ValueError(
                f"VTL2.4-API-source.zip SHA256 mismatch: {inner_sha} != {EXPECTED_VTL24_API_SHA256}"
            )

        vtl_out = tmp_dir / "vtl_out"
        subprocess.check_call(
            [
                sys.executable,
                "-B",
                "-X",
                "utf8",
                str(tmp_dir / "scripts" / "build_m10_geometry.py"),
                "--output-dir",
                str(vtl_out),
                "--no-install",
                "--prepare-only",
                "--sections",
                "257",
            ],
            cwd=str(tmp_dir),
        )
        src_dir = vtl_out / "source"
        if VTL24_OUT_ROOT.exists():
            shutil.rmtree(VTL24_OUT_ROOT)
        VTL24_OUT_ROOT.mkdir(parents=True, exist_ok=True)

        entries: list[dict] = []

        def record_file(src_path: Path, dst_name: str) -> None:
            dst_path = VTL24_OUT_ROOT / dst_name
            size, digest = copy_deterministic_file(src_path, dst_path, compress_gz=False)
            entries.append({
                "path": dst_path.relative_to(REPO_ROOT).as_posix(),
                "bytes": size,
                "sha256": digest,
            })

        for name in VTL24_CPP_NAMES:
            record_file(src_dir / f"{name}.cpp", f"{name}.cpp")
        for hdr in sorted(src_dir.glob("*.h")):
            record_file(hdr, hdr.name)
        record_file(tmp_dir / "resources" / "vocal_tract" / "sources" / "geometry_bridge.cpp", "geometry_bridge.cpp")

        consts_data = (
            '#include "Tube.h"\n'
            'constexpr int Tube::SINUS_COUPLING_SECTION[Tube::NUM_SINUS_SECTIONS];\n'
        ).encode("utf-8")
        c_bytes, c_sha = write_deterministic_bytes(consts_data, VTL24_OUT_ROOT / "vtl_constants_def.cpp")
        entries.append({
            "path": (VTL24_OUT_ROOT / "vtl_constants_def.cpp").relative_to(REPO_ROOT).as_posix(),
            "bytes": c_bytes,
            "sha256": c_sha,
        })

        entries.sort(key=lambda e: e["path"])
        return entries


def should_include_web_file(rel: str) -> bool:
    if rel.endswith(".wasm"):
        return False
    if rel in ("fonts/notosanssc.woff2", "fonts/notoserifsc.woff2"):
        return False
    if rel.startswith("mediapipe-0.10.14/") and rel not in (
        "mediapipe-0.10.14/canonical_face_model.obj",
        "mediapipe-0.10.14/LICENSE",
    ):
        return False
    if rel.startswith("vocal-tract/assets/") and rel not in (
        "vocal-tract/assets/head.json",
        "vocal-tract/assets/nasal.json",
        "vocal-tract/assets/nasal-section.mjs",
    ):
        return False
    return True


def verify_public_web_clean(dist_root: Path) -> None:
    text_exts = {".html", ".js", ".mjs", ".json", ".css", ".svg", ".txt", ".dict"}
    forbidden_name_brand = re.compile(r"知乎探索|刘看山|kanshan|zhida[-_]|zhihu", re.IGNORECASE)
    forbidden_chunk = re.compile(r"(?:ExploreLabView|ExploreExport|ExploreZhihuPanel|KanshanCompanion)-")
    forbidden_route_or_asset = re.compile(r"/api/(?:zhihu/|explore/repo-)|/assets/kanshan/")
    forbidden_brand_content = re.compile(r"知乎探索|刘看山|kanshan|vocalcut\.hackathon\.zhihuNickname", re.IGNORECASE)
    forbidden_credential = re.compile(
        r"X-Zhihu-BYOK-Secret|zhihu-keyword|ZHIHU_ACCESS_SECRET|ZHIHU_OAUTH_APP_ID|"
        r"ZHIHU_OAUTH_APP_KEY|ZHIHU_OAUTH_REDIRECT_URI|ZHIHU_OAUTH_POST_LOGIN_URL|"
        r"ZHIHU_OAUTH_COOKIE_PATH|zhihu_search|zhihu-author-identity|"
        r"developer\.zhihu\.com|openapi\.zhihu\.com",
        re.IGNORECASE,
    )
    forbidden_contest_server = re.compile(
        r"\b(?:contest-routes|hosted-zhihu|repo-knowledge|zhihu-cli|zhihu-author-defaults|zhihu-oauth)\.mjs\b",
        re.IGNORECASE,
    )
    card_files: set[str] = set()
    file_count = 0
    for f in dist_root.rglob("*"):
        if not f.is_file():
            continue
        file_count += 1
        rel = f.relative_to(dist_root).as_posix()
        if rel.startswith("assets/CardHeaderButton-") and rel.endswith(".js"):
            card_files.add("card-entry")
        if rel.startswith("assets/browser-card-encoder-") and rel.endswith(".js"):
            card_files.add("card-encoding")
        if rel.startswith("assets/kanshan/") or forbidden_chunk.search(rel) or forbidden_name_brand.search(rel):
            raise RuntimeError(f"Public edition hygiene violation (file): {rel}")
        if f.suffix.lower() in text_exts:
            content = f.read_text(encoding="utf-8", errors="ignore")
            if "/api/explore/card-job" in content:
                card_files.add("card-encoding")
            if (
                forbidden_route_or_asset.search(content)
                or forbidden_brand_content.search(content)
                or forbidden_credential.search(content)
                or forbidden_contest_server.search(content)
            ):
                raise RuntimeError(f"Public edition hygiene violation (content): {rel}")
    if file_count == 0:
        raise RuntimeError("Public edition build output is empty")
    missing_cards = [k for k in ("card-entry", "card-encoding") if k not in card_files]
    if missing_cards:
        raise RuntimeError(f"Public edition missing required card artifacts: {', '.join(missing_cards)}")


ANDROID_WEB_TERM_REPLACEMENTS = (
    ("录音反演声道动画", "声道重构动画"),
    ("录音反演声道构型", "声道重构构型"),
    ("录音反演与重建", "声道重构"),
    ("导入录音反演 50 Hz", "导入录音进行声道重构，生成 50 Hz"),
    ("录音反演", "声道重构"),
    ("无声除阻", "无闻除阻"),
    ("无除阻入声尾", "无闻除阻入声尾"),
    ("补无除阻", "补无闻除阻"),
)
FORBIDDEN_ANDROID_WEB_TERM_RE = re.compile(r"录音反演|无声除阻|无除阻(?!脉冲)")


def normalize_android_web_terms(text: str) -> str:
    if not FORBIDDEN_ANDROID_WEB_TERM_RE.search(text):
        return text
    out = text
    for old, new in ANDROID_WEB_TERM_REPLACEMENTS:
        out = out.replace(old, new)
    return out


def sync_public_web(upstream: Path, lock: dict) -> None:
    vite_cli = upstream / "node_modules" / "vite" / "bin" / "vite.js"
    if not vite_cli.is_file():
        raise FileNotFoundError(f"Missing Vite CLI: {vite_cli}")

    raw_dist = REPO_ROOT / "build" / "upstream-web-raw"
    cache_dir = REPO_ROOT / "build" / "vite-cache"
    if raw_dist.exists():
        shutil.rmtree(raw_dist)
    cache_dir.mkdir(parents=True, exist_ok=True)

    untracked_public: set[str] = set()
    try:
        untracked_out = subprocess.check_output(
            ["git", "-C", str(upstream), "ls-files", "--others", "--exclude-standard", "public/"],
            text=True,
            encoding="utf-8",
        )
        for line in untracked_out.splitlines():
            clean = line.strip().replace("\\", "/")
            if clean.startswith("public/"):
                untracked_public.add(clean[len("public/"):])
    except Exception:
        pass

    env = os.environ.copy()
    env["VITE_CACHE_DIR"] = str(cache_dir)
    subprocess.check_call(
        [
            "node",
            str(vite_cli),
            "build",
            str(upstream),
            "--mode",
            "public",
            "--configLoader",
            "runner",
            "--outDir",
            str(raw_dist),
            "--emptyOutDir",
        ],
        cwd=str(REPO_ROOT),
        env=env,
    )
    verify_public_web_clean(raw_dist)

    web_dst = ASSETS_ROOT / "web"
    web_dst.mkdir(parents=True, exist_ok=True)
    manifest_entries: list[dict] = []
    for src in sorted(raw_dist.rglob("*")):
        if not src.is_file():
            continue
        rel = src.relative_to(raw_dist).as_posix()
        if rel in untracked_public or not should_include_web_file(rel):
            continue
        dst = web_dst / rel
        if src.suffix.lower() in (".html", ".js", ".mjs", ".css", ".json"):
            raw_text = src.read_text(encoding="utf-8")
            normalized = normalize_android_web_terms(raw_text)
            if normalized != raw_text:
                out_bytes, out_sha = write_deterministic_bytes(normalized.encode("utf-8"), dst)
            else:
                out_bytes, out_sha = copy_deterministic_file(src, dst, compress_gz=False)
        else:
            out_bytes, out_sha = copy_deterministic_file(src, dst, compress_gz=False)
        manifest_entries.append({"rel": rel, "bytes": out_bytes, "sha256": out_sha})

    shutil.rmtree(raw_dist)
    remaining = [
        e["rel"]
        for e in manifest_entries
        if Path(e["rel"]).suffix.lower() in (".html", ".js", ".mjs", ".css", ".json")
        and FORBIDDEN_ANDROID_WEB_TERM_RE.search((web_dst / e["rel"]).read_text(encoding="utf-8", errors="ignore"))
    ]
    if remaining:
        raise RuntimeError(f"Unreplaced forbidden term in web assets: {remaining}")
    manifest_path = ASSETS_ROOT / "web-manifest.json"
    manifest_bytes = (json.dumps({"files": manifest_entries}, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    m_bytes, m_sha = write_deterministic_bytes(manifest_bytes, manifest_path)
    lock["web_bundle"] = {
        "manifest_rel": "web-manifest.json",
        "manifest_bytes": m_bytes,
        "manifest_sha256": m_sha,
        "file_count": len(manifest_entries),
        "total_bytes": sum(item["bytes"] for item in manifest_entries),
    }


def sync_ipa_references(upstream: Path, lock: dict) -> None:
    src_root = upstream / "assets" / "web-ipa-references"
    if not src_root.is_dir():
        raise FileNotFoundError(f"Missing curated IPA reference directory: {src_root}")

    ipa_dst = ASSETS_ROOT / "ipa-references"
    ipa_dst.mkdir(parents=True, exist_ok=True)
    entries: list[dict] = []

    def stage_one(src_path: Path, rel_dst: str, compress_gz: bool = False) -> None:
        dst_path = ipa_dst / rel_dst
        out_bytes, out_sha = copy_deterministic_file(src_path, dst_path, compress_gz=compress_gz)
        entries.append({"rel": rel_dst.replace("\\", "/"), "bytes": out_bytes, "sha256": out_sha})

    stage_one(src_root / "index.json", "index.json")
    stage_one(src_root / "trill-demos" / "index.json", "trill-demos/index.json")
    for mp3 in sorted((src_root / "audio").glob("*.mp3")):
        stage_one(mp3, f"audio/{mp3.name}")
    for voqs_json in sorted((src_root / "voqs").glob("*.json")):
        stage_one(voqs_json, f"voqs/{voqs_json.name}")
    for anim_json in sorted((src_root / "anim").glob("*.json")):
        stage_one(anim_json, f"anim/{anim_json.name}.vfgz", compress_gz=True)

    manifest_path = ASSETS_ROOT / "ipa-references-manifest.json"
    manifest_bytes = (json.dumps({"files": entries}, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    m_bytes, m_sha = write_deterministic_bytes(manifest_bytes, manifest_path)
    lock["ipa_references_bundle"] = {
        "manifest_rel": "ipa-references-manifest.json",
        "manifest_bytes": m_bytes,
        "manifest_sha256": m_sha,
        "file_count": len(entries),
        "total_bytes": sum(item["bytes"] for item in entries),
    }


def sync_from(upstream: Path, regenerate: bool = True) -> None:
    lock = generate_lock(upstream) if (regenerate or not LOCK_PATH.is_file()) else json.loads(LOCK_PATH.read_text(encoding="utf-8"))

    # Remove obsolete staged assets (including old .gz files stripped by AAPT2)
    if ASSETS_ROOT.exists():
        shutil.rmtree(ASSETS_ROOT)
    ASSETS_ROOT.mkdir(parents=True, exist_ok=True)

    for item in lock["bundled"]:
        urel = item["upstream_rel"]
        dst = FONT_OUT if item["target_rel"] == "res:font/ptb_ipa_plus.ttf" else ASSETS_ROOT / item["target_rel"]
        if urel.endswith("!license.txt"):
            out_bytes, out_sha = write_deterministic_bytes(read_vtl_license_bytes(upstream), dst)
        elif urel.startswith("engine/dense_channel.py!metadata(") and urel.endswith(")"):
            speaker = urel[len("engine/dense_channel.py!metadata("):-1]
            out_bytes, out_sha = write_deterministic_bytes(read_speaker_meta_bytes(upstream, speaker), dst)
        else:
            src = upstream / urel
            out_bytes, out_sha = copy_deterministic_file(src, dst, compress_gz=bool(item.get("compress_gz", False)))
        item["target_bytes"] = out_bytes
        item["target_sha256"] = out_sha

    # Stage offlineFull models flavor (gitignored, latest trained ONNX + IPA recordings)
    if OFFLINE_FULL_MODELS_ROOT.exists():
        shutil.rmtree(OFFLINE_FULL_MODELS_ROOT)
    OFFLINE_FULL_MODELS_ROOT.mkdir(parents=True, exist_ok=True)
    for model_spec in lock["ondemand"]:
        if model_spec.get("bundled_in_offline_full", False):
            src = upstream / model_spec["upstream_bundle_rel"]
            dst = OFFLINE_FULL_MODELS_ROOT / model_spec["id"]
            out_bytes, out_sha = copy_deterministic_file(src, dst, compress_gz=False)
            assert out_bytes == model_spec["bytes"] and out_sha == model_spec["sha256"]

    # Sync VTL 2.4 pure-geometry patched C++ sources
    lock["vtl24Sources"] = sync_vtl24_sources(upstream)

    # Bundle g2p-ts + core-ts + pure-TS frontend helpers via upstream esbuild
    subprocess.check_call(
        ["node", str(REPO_ROOT / "scripts" / "bundle_g2p_ts.mjs"), "--upstream", str(upstream)],
        cwd=str(REPO_ROOT),
    )
    bundle_dst = ASSETS_ROOT / "js" / "g2p-core.bundle.js"
    lock["generated_bundles"] = [{
        "id": "js/g2p-core.bundle.js",
        "target_rel": "js/g2p-core.bundle.js",
        "target_bytes": bundle_dst.stat().st_size,
        "target_sha256": sha256_file(bundle_dst),
        "source_packages": ["packages/g2p-ts", "packages/core-ts", "src/data/{ipa-segments,sentence-compiler,voqs-parser}"],
    }]

    # Build & curate real upstream Vue 3 public edition + stage IPA reference tracks/animations
    sync_public_web(upstream, lock)
    sync_ipa_references(upstream, lock)

    LOCK_PATH.write_text(json.dumps(lock, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    shutil.copyfile(LOCK_PATH, ASSETS_ROOT / "upstream-lock.json")
    print(
        f"Synced {len(lock['bundled'])} bundled assets + {len(lock['ondemand'])} offlineFull packs "
        f"+ {lock['web_bundle']['file_count']} web files + {lock['ipa_references_bundle']['file_count']} ipa-reference files "
        f"+ {len(lock['vtl24Sources'])} VTL2.4 files + g2p-core.bundle.js ({bundle_dst.stat().st_size} bytes)"
    )


def verify(require_offline_models: bool = False) -> int:
    if not LOCK_PATH.is_file():
        print("Missing upstream-lock.json", file=sys.stderr)
        return 1
    lock = json.loads(LOCK_PATH.read_text(encoding="utf-8"))
    errors: list[str] = []

    stray_gz = list(ASSETS_ROOT.rglob("*.gz")) if ASSETS_ROOT.exists() else []
    if stray_gz:
        errors.append(f"Stale .gz files still staged under {ASSETS_ROOT}: {len(stray_gz)} (must use .vfgz)")

    stray_wasm = list(ASSETS_ROOT.rglob("*.wasm")) if ASSETS_ROOT.exists() else []
    if stray_wasm:
        errors.append(f"Disallowed .wasm files staged under {ASSETS_ROOT}: {len(stray_wasm)}")

    for bundle_key, subdir in (("web_bundle", "web"), ("ipa_references_bundle", "ipa-references")):
        meta = lock.get(bundle_key)
        if not isinstance(meta, dict):
            errors.append(f"Missing {bundle_key} metadata in upstream-lock.json")
            continue
        m_path = ASSETS_ROOT / meta["manifest_rel"]
        if not m_path.is_file():
            errors.append(f"Missing bundle manifest: {m_path}")
            continue
        if sha256_file(m_path) != meta["manifest_sha256"]:
            errors.append(f"Bundle manifest SHA256 mismatch: {meta['manifest_rel']}")
            continue
        entries = json.loads(m_path.read_text(encoding="utf-8")).get("files", [])
        if len(entries) != meta["file_count"]:
            errors.append(f"Bundle manifest file count mismatch for {bundle_key}")
        for entry in entries:
            dst = ASSETS_ROOT / subdir / entry["rel"]
            if not dst.is_file():
                errors.append(f"Missing {subdir} asset: {entry['rel']}")
            elif dst.stat().st_size != entry["bytes"] or sha256_file(dst) != entry["sha256"]:
                errors.append(f"SHA256/bytes mismatch in {subdir}: {entry['rel']}")

    for item in lock["bundled"]:
        dst = FONT_OUT if item["target_rel"] == "res:font/ptb_ipa_plus.ttf" else ASSETS_ROOT / item["target_rel"]
        if not dst.is_file():
            errors.append(f"Missing bundled target: {dst}")
            continue
        if "target_sha256" in item and sha256_file(dst) != item["target_sha256"]:
            errors.append(f"SHA256 mismatch: {item['target_rel']}")

    for b in lock.get("generated_bundles", []):
        dst = ASSETS_ROOT / b["target_rel"]
        if not dst.is_file():
            errors.append(f"Missing generated bundle: {dst}")
        elif sha256_file(dst) != b["target_sha256"]:
            errors.append(f"Bundle SHA256 mismatch: {b['target_rel']}")

    vtl_sources = lock.get("vtl24Sources", [])
    if not vtl_sources:
        errors.append("Missing vtl24Sources lock entries")
    for src_item in vtl_sources:
        dst = REPO_ROOT / src_item["path"]
        if not dst.is_file():
            errors.append(f"Missing VTL 2.4 source: {src_item['path']}")
        elif dst.stat().st_size != src_item["bytes"] or sha256_file(dst) != src_item["sha256"]:
            errors.append(f"VTL 2.4 source SHA256/bytes mismatch: {src_item['path']}")

    runtime_lock = ASSETS_ROOT / "upstream-lock.json"
    if not runtime_lock.is_file() or runtime_lock.read_bytes() != LOCK_PATH.read_bytes():
        errors.append("Runtime upstream-lock.json copy in assets is missing or out of sync")

    if require_offline_models or OFFLINE_FULL_MODELS_ROOT.is_dir():
        for m in lock["ondemand"]:
            if not m.get("bundled_in_offline_full", False):
                continue
            dst = OFFLINE_FULL_MODELS_ROOT / m["id"]
            if not dst.is_file():
                errors.append(f"Missing offlineFull model: {dst}")
            elif dst.stat().st_size != m["bytes"] or sha256_file(dst) != m["sha256"]:
                errors.append(f"offlineFull model SHA256/bytes mismatch: {m['id']}")

    if errors:
        for e in errors:
            print(f"ERROR: {e}", file=sys.stderr)
        return 1

    total_base = sum(f.stat().st_size for f in ASSETS_ROOT.rglob("*") if f.is_file()) + (FONT_OUT.stat().st_size if FONT_OUT.is_file() else 0)
    total_models = sum(f.stat().st_size for f in OFFLINE_FULL_MODELS_ROOT.rglob("*") if f.is_file()) if OFFLINE_FULL_MODELS_ROOT.is_dir() else 0
    print(f"sync_upstream verify OK: {len(lock['bundled'])} bundled ({total_base / (1024*1024):.2f} MiB) + {len(lock['ondemand'])} offlineFull models ({total_models / (1024*1024):.2f} MiB)")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", default=os.environ.get("VOXFIGURA_UPSTREAM") or str(REPO_ROOT.parent / "黑客松"))
    parser.add_argument("--generate-lock", action="store_true")
    parser.add_argument("--sync-from", metavar="PATH")
    parser.add_argument("--verify", action="store_true")
    parser.add_argument("--require-offline-models", action="store_true")
    args = parser.parse_args()

    if args.generate_lock:
        generate_lock(Path(args.upstream).resolve())
    if args.sync_from:
        sync_from(Path(args.sync_from).resolve(), regenerate=True)
    if args.verify:
        return verify(require_offline_models=args.require_offline_models)
    if not (args.generate_lock or args.sync_from or args.verify):
        parser.print_help()
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

#!/usr/bin/env python3
"""Host C++17 numerical parity & VTL 2.4 geometry verification against upstream VoxFigura."""
from __future__ import annotations

import ctypes as C
import json
import math
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

import numpy as np
import onnxruntime as ort

ANDROID_ROOT = Path(__file__).resolve().parent.parent
CPP_ROOT = ANDROID_ROOT / "core" / "native-dsp" / "src" / "main" / "cpp"
ASSETS_ROOT = ANDROID_ROOT / "app" / "src" / "main" / "assets" / "voxfigura"
MODELS_ROOT = ANDROID_ROOT / "app" / "src" / "offlineFull" / "assets" / "voxfigura" / "models"
UPSTREAM_ENGINE = ANDROID_ROOT.parent / "黑客松" / "engine"

if str(UPSTREAM_ENGINE) not in sys.path:
    sys.path.insert(0, str(UPSTREAM_ENGINE))

import m33_qta_baseline as py_qta
import m33_onnx_runtime as py_rt
import m33_voice_morph as py_morph


HOST_HARNESS_CPP = r"""
#include <cmath>
#include <cstdint>
#include <vector>

#include "m33_phonation_morph.h"
#include "qta_baseline.h"
#include "v5_vocoder_dsp.h"

extern "C" {
int p0_open(const char* file);
void p0_close();
int p5_sections(int count);
int p4_larynx(double offset);
int p2_update(double* params, double width, double* limited);
int p2_tube(double* lengths, double* areas, int* articulators, double* extras);
int p2_transfer(int n, double* magnitude, double* phase);
int p1_contour(int which, double* xy);
}

#ifdef _WIN32
#define HOST_EXPORT extern "C" __declspec(dllexport)
#else
#define HOST_EXPORT extern "C" __attribute__((visibility("default")))
#endif

HOST_EXPORT void host_qta_baseline_50hz(
    const float* raw_33, int n50, const uint8_t* is_closure50, float* out_33
) {
    auto res = voxfigura::computeM33QtaBaseline50Hz(raw_33, n50, is_closure50);
    for (size_t i = 0; i < res.size(); ++i) out_33[i] = res[i];
}

HOST_EXPORT void host_qta_filter_50_to_200(
    const float* m33_50hz, int n50, int target_n200, float* out_200
) {
    auto res = voxfigura::qtaFilterM33_50to200(m33_50hz, n50, target_n200);
    for (size_t i = 0; i < res.size(); ++i) out_200[i] = res[i];
}

HOST_EXPORT void host_generate_v5_noise_pack(
    int T, uint32_t seed, float* out_jit_100, float* out_rand_table, float* out_n_wb
) {
    auto p = voxfigura::generateV5NoisePack(T, seed);
    for (size_t i = 0; i < p.jitRand100Hz.size(); ++i) out_jit_100[i] = p.jitRand100Hz[i];
    for (size_t i = 0; i < p.randTable.size(); ++i) out_rand_table[i] = p.randTable[i];
    for (size_t i = 0; i < p.nWb.size(); ++i) out_n_wb[i] = p.nWb[i];
}

HOST_EXPORT int host_v5_pre_stft(
    const float* m33_norm, const float* f0_hz, const float* voiced, int T,
    uint32_t seed, int wideband, int asp_tilt_in_harm, double valley_guard_scale, double runtime_lh_vtln_scale,
    float* out_exc_lm, float* out_exc_cos, float* out_exc_sin,
    float* out_n_wb, float* out_exc_hi
) {
    voxfigura::V5NsfParams params;
    params.aspTiltInHarm = asp_tilt_in_harm != 0;
    params.valleyGuardScale = valley_guard_scale;
    params.runtimeLhVtlnScale = runtime_lh_vtln_scale;
    auto noise = voxfigura::generateV5NoisePack(T, seed);
    for (size_t i = 0; i < noise.nWb.size(); ++i) out_n_wb[i] = noise.nWb[i];

    voxfigura::V5ExcitationStft stft;
    if (wideband != 0) {
        auto wb = voxfigura::synthesizeWidebandGlottisExcV5_24k(m33_norm, f0_hz, voiced, T, noise, params);
        stft = voxfigura::computeExcitationStft100Hz(wb.excBase.data(), static_cast<int>(wb.excBase.size()));
        if (out_exc_hi != nullptr) {
            for (size_t i = 0; i < wb.excHi.size(); ++i) out_exc_hi[i] = wb.excHi[i];
        }
    } else {
        auto exc = voxfigura::synthesizeGlottisNsfV4_24k(m33_norm, f0_hz, voiced, T, noise, params);
        stft = voxfigura::computeExcitationStft100Hz(exc.data(), static_cast<int>(exc.size()));
    }
    for (size_t i = 0; i < stft.excLogMag.size(); ++i) {
        out_exc_lm[i] = stft.excLogMag[i];
        out_exc_cos[i] = stft.excUCos[i];
        out_exc_sin[i] = stft.excUSin[i];
    }
    return stft.frames;
}

HOST_EXPORT void host_build_low_creak_probe(
    const float* m33_norm, const float* f0_hz, const float* voiced, int T,
    float* out_probe_norm, float* out_probe_f0
) {
    std::vector<float> pn, pf;
    voxfigura::buildLowCreakProbeInputs(m33_norm, f0_hz, voiced, T, pn, pf);
    for (size_t i = 0; i < pn.size(); ++i) out_probe_norm[i] = pn[i];
    for (size_t i = 0; i < pf.size(); ++i) out_probe_f0[i] = pf[i];
}

HOST_EXPORT void host_build_high_f0_probe(
    const float* m33_norm, const float* f0_hz, const float* voiced, int T,
    int asp_tilt_in_harm, float* out_probe_norm
) {
    voxfigura::V5NsfParams params;
    params.aspTiltInHarm = asp_tilt_in_harm != 0;
    auto res = voxfigura::buildHighF0ModalProbeM33Norm(m33_norm, f0_hz, voiced, T, params);
    for (size_t i = 0; i < res.size(); ++i) out_probe_norm[i] = res[i];
}

HOST_EXPORT void host_apply_low_f0_anchor(
    const float* lm_v5, const float* lm_probe, const float* f0_hz, const float* voiced,
    int T, int frames, float* out_lm
) {
    auto res = voxfigura::applyLowF0SpeakerEnvelopeAnchor(lm_v5, lm_probe, f0_hz, voiced, T, frames);
    for (size_t i = 0; i < res.size(); ++i) out_lm[i] = res[i];
}

HOST_EXPORT void host_apply_v5_noise_spike_guard_24k(
    const float* nlm_v5, const float* m33_norm, const float* voiced,
    int T, int frames, float* out_nlm
) {
    auto res = voxfigura::applyV5NoiseSpikeGuard24k(nlm_v5, m33_norm, voiced, T, frames);
    for (size_t i = 0; i < res.size(); ++i) out_nlm[i] = res[i];
}

HOST_EXPORT void host_compute_high_f0_consonant_gates(
    const float* h_flux_100, const float* nlm_p_out, const double* v_100,
    int frames, float* out_cons_prot, float* out_steady_w
) {
    auto res = voxfigura::computeHighF0ConsonantGates100Hz(h_flux_100, nlm_p_out, v_100, frames);
    for (size_t i = 0; i < res.consProt.size(); ++i) out_cons_prot[i] = res.consProt[i];
    for (size_t i = 0; i < res.steadyW.size(); ++i) out_steady_w[i] = res.steadyW[i];
}

HOST_EXPORT void host_v5_post(
    const float* m33_norm, const float* voiced, const float* f0_hz, int T, int frames,
    const float* exc_lm, const float* exc_cos, const float* exc_sin,
    const float* log_mag, const float* d_cos, const float* d_sin,
    const float* f_cos, const float* f_sin, const float* noise_log_mag,
    const float* n_wb, int n_wb_len,
    int asp_tilt_in_harm, double valley_guard_scale, double runtime_lh_vtln_scale,
    float* out_wav
) {
    voxfigura::V5ExcitationStft stft;
    stft.frames = frames;
    const size_t total = static_cast<size_t>(voxfigura::kV5NBins) * frames;
    stft.excLogMag.assign(exc_lm, exc_lm + total);
    stft.excUCos.assign(exc_cos, exc_cos + total);
    stft.excUSin.assign(exc_sin, exc_sin + total);
    voxfigura::V5NsfParams params;
    params.aspTiltInHarm = asp_tilt_in_harm != 0;
    params.valleyGuardScale = valley_guard_scale;
    params.runtimeLhVtlnScale = runtime_lh_vtln_scale;
    auto wav = voxfigura::synthesizeTract2VoxV5Post(
        m33_norm, voiced, f0_hz, T, stft,
        log_mag, d_cos, d_sin, f_cos, f_sin, noise_log_mag,
        n_wb, n_wb_len, params
    );
    for (size_t i = 0; i < wav.size(); ++i) out_wav[i] = wav[i];
}

HOST_EXPORT void host_v5_wide_post(
    const float* m33_norm, const float* f0_hz, const float* voiced, int T, int frames,
    const float* exc_lm, const float* exc_cos, const float* exc_sin,
    const float* log_mag, const float* d_cos, const float* d_sin,
    const float* f_cos, const float* f_sin, const float* noise_log_mag,
    const float* exc_hi, int exc_hi_len,
    const float* probe_lm, const float* probe_elm, const float* probe_nlm,
    const float* n_wb, int n_wb_len,
    const float* low_creak_probe_lm,
    int asp_tilt_in_harm, double valley_guard_scale, double runtime_lh_vtln_scale,
    float* out_wav
) {
    voxfigura::V5ExcitationStft stft;
    stft.frames = frames;
    const size_t total = static_cast<size_t>(voxfigura::kV5NBins) * frames;
    stft.excLogMag.assign(exc_lm, exc_lm + total);
    stft.excUCos.assign(exc_cos, exc_cos + total);
    stft.excUSin.assign(exc_sin, exc_sin + total);
    voxfigura::V5NsfParams params;
    params.aspTiltInHarm = asp_tilt_in_harm != 0;
    params.valleyGuardScale = valley_guard_scale;
    params.runtimeLhVtlnScale = runtime_lh_vtln_scale;
    auto wav = voxfigura::synthesizeTract2VoxV5WidePost(
        m33_norm, f0_hz, voiced, T, stft,
        log_mag, d_cos, d_sin, f_cos, f_sin, noise_log_mag,
        exc_hi, exc_hi_len, probe_lm, probe_elm, probe_nlm,
        n_wb, n_wb_len, params, low_creak_probe_lm
    );
    for (size_t i = 0; i < wav.size(); ++i) out_wav[i] = wav[i];
}

HOST_EXPORT void host_phonation_morph(
    const float* phys_in, const float* f0_in, const float* voiced_in, int T,
    const float* energy_gate, int n_energy_gate,
    const double* src14, const double* scalars,
    float* out_phys, float* out_f0, float* out_voiced, float* out_w_eff
) {
    voxfigura::M33PhonationMorphRequest req;
    if (energy_gate != nullptr && n_energy_gate > 0) {
        req.energyGate.assign(energy_gate, energy_gate + n_energy_gate);
    }
    for (int i = 0; i < 14; ++i) req.source14[i] = src14[i];
    req.interpModeSmoothstep = scalars[0] > 0.5;
    req.enableVoicingGate = scalars[1] > 0.5;
    req.smoothMs = scalars[2];
    req.enableF0Coupling = scalars[3] > 0.5;
    req.hasExplicitF0Shift = std::isfinite(scalars[4]) != 0;
    req.f0ShiftSemitones = req.hasExplicitF0Shift ? scalars[4] : 0.0;
    req.hasF0TargetHz = std::isfinite(scalars[5]) != 0;
    req.f0TargetHz = req.hasF0TargetHz ? scalars[5] : 0.0;
    req.f0MinLiftSemitones = scalars[6];
    req.f0CouplingStrength = scalars[7];
    req.prModulationRatio = scalars[8];
    req.larynxHyDeltaCm = scalars[9];
    req.isVoicelessTarget = scalars[10] > 0.5;
    req.supportsCreakIrregularity = scalars[11] > 0.5;
    req.creakIrregularity = scalars[12];
    req.f0JitterRatio = scalars[13];
    req.prPulseRatio = scalars[14];
    req.fps = scalars[15];
    req.timeOffsetSec = scalars[16];
    const int nKnots = static_cast<int>(scalars[17]);
    for (int i = 0; i < nKnots; ++i) {
        req.knots.push_back(voxfigura::MorphKnot{scalars[18 + 2 * i], scalars[19 + 2 * i]});
    }
    auto res = voxfigura::applyM33PhonationMorph(phys_in, f0_in, voiced_in, T, req);
    for (size_t i = 0; i < res.m33Phys.size(); ++i) out_phys[i] = res.m33Phys[i];
    for (size_t i = 0; i < res.f0Hz.size(); ++i) out_f0[i] = res.f0Hz[i];
    for (size_t i = 0; i < res.voiced.size(); ++i) out_voiced[i] = res.voiced[i];
    if (out_w_eff != nullptr) {
        for (size_t i = 0; i < res.wEff.size(); ++i) out_w_eff[i] = res.wEff[i];
    }
}
"""


def find_host_clang() -> str:
    candidates = [
        shutil.which("clang++"),
        r"C:\Program Files\LLVM\bin\clang++.exe",
        r"D:\LLVM\bin\clang++.exe",
    ]
    for c in candidates:
        if c and Path(c).is_file():
            return str(c)
    raise RuntimeError("No host clang++ compiler found")


def compile_host_dll(tmp_dir: Path) -> C.CDLL:
    clang = find_host_clang()
    harness_cpp = tmp_dir / "host_harness.cpp"
    harness_cpp.write_text(HOST_HARNESS_CPP, encoding="utf-8")

    vtl_names = [
        "geometry_bridge.cpp", "vtl_constants_def.cpp", "Geometry.cpp", "Surface.cpp",
        "VocalTract.cpp", "Tube.cpp", "Splines.cpp", "XmlNode.cpp", "XmlHelper.cpp",
        "Dsp.cpp", "Signal.cpp", "IirFilter.cpp", "Constants.cpp", "TlModel.cpp", "Matrix2x2.cpp",
        "Synthesizer.cpp", "TdsModel.cpp", "Glottis.cpp", "GeometricGlottis2019.cpp",
        "GeometricGlottis2025.cpp", "TriangularGlottis.cpp", "LfPulse.cpp",
        "GesturalScore.cpp", "TimeFunction.cpp", "Sampa.cpp", "SegmentSequence.cpp",
    ]
    vtl_dir = CPP_ROOT / "vtl24"
    objs = []
    for name in vtl_names:
        obj = tmp_dir / (Path(name).stem + ".obj")
        cmd = [
            clang, "-c", str(vtl_dir / name), "-o", str(obj),
            "-O2", "-std=c++14", "-ffp-contract=off",
            "-D_USE_MATH_DEFINES", "-D_CRT_SECURE_NO_WARNINGS",
            "-iquote", str(vtl_dir),
            "-w",
        ]
        subprocess.check_call(cmd)
        objs.append(str(obj))

    dsp_names = ["qta_baseline.cpp", "v5_vocoder_dsp.cpp", "m33_phonation_morph.cpp"]
    for name in dsp_names:
        obj = tmp_dir / (Path(name).stem + ".obj")
        cmd = [
            clang, "-c", str(CPP_ROOT / name), "-o", str(obj),
            "-O2", "-std=c++17", "-ffp-contract=off",
            "-D_CRT_SECURE_NO_WARNINGS",
        ]
        subprocess.check_call(cmd)
        objs.append(str(obj))

    pool_obj = tmp_dir / "vtl_pool_bridge.obj"
    subprocess.check_call([
        clang, "-c", str(CPP_ROOT / "vtl_pool_bridge.cpp"), "-o", str(pool_obj),
        "-O2", "-std=c++14", "-ffp-contract=off",
        "-D_USE_MATH_DEFINES", "-D_CRT_SECURE_NO_WARNINGS",
        "-iquote", str(vtl_dir),
        "-w",
    ])
    objs.append(str(pool_obj))

    h_obj = tmp_dir / "host_harness.obj"
    subprocess.check_call([
        clang, "-c", str(harness_cpp), "-o", str(h_obj),
        "-O2", "-std=c++17", "-ffp-contract=off",
        "-I", str(CPP_ROOT), "-D_CRT_SECURE_NO_WARNINGS",
    ])
    objs.append(str(h_obj))

    dll_path = tmp_dir / "parity_host.dll"
    subprocess.check_call([clang, "-shared", *objs, "-o", str(dll_path)])
    return C.CDLL(str(dll_path))


def setup_ctypes(lib: C.CDLL) -> None:
    f32p = np.ctypeslib.ndpointer(dtype=np.float32, flags="C_CONTIGUOUS")
    f64p = np.ctypeslib.ndpointer(dtype=np.float64, flags="C_CONTIGUOUS")
    u8p = np.ctypeslib.ndpointer(dtype=np.uint8, flags="C_CONTIGUOUS")
    i32p = np.ctypeslib.ndpointer(dtype=np.int32, flags="C_CONTIGUOUS")

    lib.host_qta_baseline_50hz.argtypes = [f32p, C.c_int, u8p, f32p]
    lib.host_qta_filter_50_to_200.argtypes = [f32p, C.c_int, C.c_int, f32p]
    lib.host_generate_v5_noise_pack.argtypes = [C.c_int, C.c_uint32, f32p, f32p, f32p]
    lib.host_v5_pre_stft.argtypes = [f32p, f32p, f32p, C.c_int, C.c_uint32, C.c_int, C.c_int, C.c_double, C.c_double, f32p, f32p, f32p, f32p, C.c_void_p]
    lib.host_v5_pre_stft.restype = C.c_int
    lib.host_build_low_creak_probe.argtypes = [f32p, f32p, f32p, C.c_int, f32p, f32p]
    lib.host_build_high_f0_probe.argtypes = [f32p, f32p, f32p, C.c_int, C.c_int, f32p]
    lib.host_apply_low_f0_anchor.argtypes = [f32p, f32p, f32p, f32p, C.c_int, C.c_int, f32p]
    lib.host_apply_v5_noise_spike_guard_24k.argtypes = [f32p, f32p, f32p, C.c_int, C.c_int, f32p]
    lib.host_compute_high_f0_consonant_gates.argtypes = [f32p, f32p, f64p, C.c_int, f32p, f32p]
    lib.host_v5_post.argtypes = [f32p, f32p, f32p, C.c_int, C.c_int, f32p, f32p, f32p, f32p, f32p, f32p, f32p, f32p, f32p, f32p, C.c_int, C.c_int, C.c_double, C.c_double, f32p]
    lib.host_v5_wide_post.argtypes = [f32p, f32p, f32p, C.c_int, C.c_int, f32p, f32p, f32p, f32p, f32p, f32p, f32p, f32p, f32p, f32p, C.c_int, f32p, f32p, f32p, f32p, C.c_int, C.c_void_p, C.c_int, C.c_double, C.c_double, f32p]
    lib.host_phonation_morph.argtypes = [f32p, f32p, f32p, C.c_int, C.c_void_p, C.c_int, f64p, f64p, f32p, f32p, f32p, f32p]

    lib.p0_open.argtypes = [C.c_char_p]
    lib.p0_open.restype = C.c_int
    lib.p5_sections.argtypes = [C.c_int]
    lib.p5_sections.restype = C.c_int
    lib.p4_larynx.argtypes = [C.c_double]
    lib.p4_larynx.restype = C.c_int
    lib.p2_update.argtypes = [f64p, C.c_double, f64p]
    lib.p2_update.restype = C.c_int
    lib.p2_tube.argtypes = [f64p, f64p, i32p, f64p]
    lib.p2_tube.restype = C.c_int
    lib.p2_transfer.argtypes = [C.c_int, f64p, f64p]
    lib.p2_transfer.restype = C.c_int
    lib.p1_contour.argtypes = [C.c_int, C.c_void_p]
    lib.p1_contour.restype = C.c_int

    lib.vtl_h_open.argtypes = [C.c_char_p, C.c_int]
    lib.vtl_h_open.restype = C.c_int
    lib.vtl_h_close.argtypes = [C.c_int]
    lib.vtl_h_close.restype = None
    lib.vtl_h_set_manual_root.argtypes = [C.c_int, C.c_int]
    lib.vtl_h_set_manual_root.restype = C.c_int
    lib.vtl_h_set_controls.argtypes = [C.c_int, C.c_double, C.c_double, C.c_double, C.c_double, C.c_double, C.c_double, C.c_double]
    lib.vtl_h_set_controls.restype = C.c_int
    lib.vtl_h_update.argtypes = [C.c_int, f64p, C.c_double, f64p]
    lib.vtl_h_update.restype = C.c_int
    lib.vtl_h_contours.argtypes = [C.c_int, i32p, C.c_void_p, C.c_int]
    lib.vtl_h_contours.restype = C.c_int
    lib.vtl_h_mesh_counts.argtypes = [C.c_int, C.c_int, i32p]
    lib.vtl_h_mesh_counts.restype = C.c_int
    lib.vtl_h_sections.argtypes = [C.c_int, C.c_void_p, C.c_void_p, C.c_void_p]
    lib.vtl_h_sections.restype = C.c_int
    lib.vtl_h_tube.argtypes = [C.c_int, f64p, f64p, i32p, f64p]
    lib.vtl_h_tube.restype = C.c_int
    lib.vtl_h_transfer.argtypes = [C.c_int, C.c_int, f64p, f64p]
    lib.vtl_h_transfer.restype = C.c_int
    lib.vtl_h_metrics.argtypes = [C.c_int, f64p]
    lib.vtl_h_metrics.restype = C.c_int


def verify_qta(lib: C.CDLL) -> None:
    rng = np.random.default_rng(42)
    T = 40
    raw = np.zeros((T, 33), dtype=np.float32)
    segs = [(0, 10), (10, 16), (16, 26), (26, 31), (31, 40)]
    for a, b in segs:
        val = rng.uniform(-0.85, 0.85, size=(1, 33)).astype(np.float32)
        raw[a:b] = val
    cl = np.zeros(T, dtype=np.uint8)
    cl[10:16] = 1
    cl[26:31] = 1

    py50 = py_qta.compute_m33_qta_baseline_50hz(raw, is_closure_50hz=(cl > 0))
    cpp50 = np.empty_like(py50)
    lib.host_qta_baseline_50hz(raw, T, cl, cpp50)
    err50 = float(np.max(np.abs(py50 - cpp50)))
    assert err50 < 1e-5, f"qta_baseline_50hz err={err50}"

    target_n200 = 160
    py200 = py_qta.qta_filter_m27_anim_50_to_200(
        py50, target_n200=target_n200, tau_sec=py_qta.M33_ANIM_TAU_SEC
    )
    cpp200 = np.empty(py200.shape, dtype=np.float32)
    lib.host_qta_filter_50_to_200(cpp50, T, target_n200, cpp200)
    err200 = float(np.max(np.abs(py200 - cpp200)))
    assert err200 < 1e-5, f"qta_filter_50_to_200 err={err200}"
    print(f"[Suite 1 PASS] qTA3 50Hz max_err={err50:.3e}, 50->200Hz max_err={err200:.3e}")


def verify_v5_vocoder(lib: C.CDLL) -> None:
    with (ASSETS_ROOT / "acoustic" / "canonical-m33-poses-narrow.json").open("r", encoding="utf-8") as f:
        bank = json.load(f)
    with (ASSETS_ROOT / "acoustic" / "tract2vox-m33-nsf-params.json").open("r", encoding="utf-8") as f:
        nsf_params = json.load(f)
    spk = np.fromfile(ASSETS_ROOT / "acoustic" / "synthesis-preview-embedding.f32", dtype=np.float32)
    sess = ort.InferenceSession(str(MODELS_ROOT / "Tract2Vox-Lite.onnx"), providers=["CPUExecutionProvider"])

    T = 25
    F = 2 * T + 1
    a_norm = np.array(bank["poses_norm"]["a"], dtype=np.float32)
    i_norm = np.array(bank["poses_norm"]["i"], dtype=np.float32)
    sil_norm = np.array(bank["poses_norm"]["<blank>"], dtype=np.float32)

    base_phys = np.tile(py_rt.denormalize_m33(a_norm), (T, 1))
    u = np.linspace(0.0, 1.0, T)[:, None]
    i_phys = np.tile(py_rt.denormalize_m33(i_norm), (T, 1))
    base_phys = ((1.0 - 0.5 * u) * base_phys + (0.5 * u) * i_phys).astype(np.float32)
    # Include brief trailing silence frames so applyV5AerodynamicSilenceGate24k is exercised!
    sil_phys = py_rt.denormalize_m33(sil_norm)
    base_phys[-3:] = sil_phys

    cases = []
    # Case A: Modal 140..180 Hz + LH=0.5 (VTLN path)
    pA = base_phys.copy()
    pA[:-3, 19] = 0.5
    f0A = np.linspace(140.0, 180.0, T, dtype=np.float32)
    vA = np.ones(T, dtype=np.float32); vA[-3:] = 0.0
    cases.append(("Case A Modal+LH", pA, f0A, vA, False))

    # Case B: Mid-high 380..450 Hz (Harmonic valley guard)
    pB = base_phys.copy()
    pB[:, 23] = 0.015; pB[:, 30] = 0.01; pB[:, 27] = 0.0
    f0B = np.linspace(380.0, 450.0, T, dtype=np.float32)
    vB = np.ones(T, dtype=np.float32); vB[-3:] = 0.0
    cases.append(("Case B MidHigh Valley", pB, f0B, vB, False))

    # Case C: Low creak 55..70 Hz (Low-F0 speaker envelope anchor)
    pC = base_phys.copy()
    pC[:, 27] = 0.52; pC[:, 26] = 18.0; pC[:, 32] = 10.5
    f0C = np.linspace(55.0, 70.0, T, dtype=np.float32)
    vC = np.ones(T, dtype=np.float32); vC[-3:] = 0.0
    cases.append(("Case C LowCreak Anchor", pC, f0C, vC, False))

    # Case D: High soprano 640..820 Hz (Wideband crossover + 240 Hz probe)
    pD = base_phys.copy()
    f0D = np.linspace(640.0, 820.0, T, dtype=np.float32)
    vD = np.ones(T, dtype=np.float32); vD[-3:] = 0.0
    cases.append(("Case D HighF0 Wideband", pD, f0D, vD, True))

    # Case E: High soprano 1175 Hz CV consonant + voicing onset + oral turbulence + steady vowel
    s_norm = np.array(bank["poses_norm"].get("s", i_norm), dtype=np.float32)
    z_norm = np.array(bank["poses_norm"].get("z", s_norm), dtype=np.float32)
    pE = base_phys.copy()
    pE[0:5] = py_rt.denormalize_m33(s_norm)
    pE[13:16] = py_rt.denormalize_m33(z_norm)
    f0E = np.full(T, 1174.66, dtype=np.float32)
    vE = np.ones(T, dtype=np.float32)
    vE[0:5] = 0.0
    vE[-3:] = 0.0
    cases.append(("Case E HighF0 CV Consonants", pE, f0E, vE, True))

    seed = 20261122
    asp_tilt_flag = int(bool(nsf_params.get("asp_tilt_in_harm", True)))
    valley_scale = float(nsf_params.get("valley_guard_scale", 1.0))
    lh_vtln_scale = float(nsf_params.get("runtime_lh_vtln_scale", 1.0))
    spk_norm = spk / max(float(np.linalg.norm(spk)), 1e-6)
    L = T * 480

    for label, phys, f0, v, wideband in cases:
        m33_norm = py_rt.normalize_m33(phys)
        jit = np.empty(2 * T, dtype=np.float32)
        rtbl = np.empty(4096, dtype=np.float32)
        n_wb = np.empty(L, dtype=np.float32)
        lib.host_generate_v5_noise_pack(T, seed, jit, rtbl, n_wb)

        exc_lm = np.empty((513, F), dtype=np.float32)
        exc_cos = np.empty((513, F), dtype=np.float32)
        exc_sin = np.empty((513, F), dtype=np.float32)
        n_wb2 = np.empty(L, dtype=np.float32)
        exc_hi = np.empty(L, dtype=np.float32) if wideband else None

        f_ret = lib.host_v5_pre_stft(
            m33_norm, f0, v, T, seed, int(wideband), asp_tilt_flag, valley_scale, lh_vtln_scale,
            exc_lm, exc_cos, exc_sin, n_wb2,
            exc_hi.ctypes.data if exc_hi is not None else 0
        )
        assert f_ret == F

        # Run ORT using C++ pre STFT (with same F0 soft cap if wideband)
        f0_nn = f0.copy()
        if wideband:
            f0_nn = np.where(f0 > 690.0, 690.0 + 60.0 * np.tanh((f0 - 690.0) / 160.0), f0).astype(np.float32)
        lm, dc, ds, fc, fs, nlm = sess.run(
            ["log_mag", "delta_cos", "delta_sin", "free_cos", "free_sin", "noise_log_mag"],
            {
                "m33_norm": m33_norm[None, :, :],
                "f0_hz": f0_nn[None, :],
                "voiced": v[None, :],
                "spk_emb": spk_norm[None, :],
                "exc_log_mag": exc_lm[None, :, :],
            },
        )
        lm0, dc0, ds0, fc0, fs0, nlm0 = [np.ascontiguousarray(a[0]) for a in (lm, dc, ds, fc, fs, nlm)]

        has_low_creak = bool(np.any((v > 0.15) & (f0 > 1.0) & (f0 < 80.0)))
        low_probe_lm = None
        if has_low_creak:
            lp_norm = np.empty_like(m33_norm)
            lp_f0 = np.empty_like(f0)
            lib.host_build_low_creak_probe(m33_norm, f0, v, T, lp_norm, lp_f0)
            lp_exc_lm = np.empty((513, F), dtype=np.float32)
            lp_cos = np.empty_like(lp_exc_lm); lp_sin = np.empty_like(lp_exc_lm); lp_nwb = np.empty(L, dtype=np.float32)
            lib.host_v5_pre_stft(lp_norm, lp_f0, v, T, seed, 0, asp_tilt_flag, valley_scale, lh_vtln_scale, lp_exc_lm, lp_cos, lp_sin, lp_nwb, 0)
            low_probe_lm = np.ascontiguousarray(sess.run(["log_mag"], {
                "m33_norm": lp_norm[None, :, :], "f0_hz": lp_f0[None, :], "voiced": v[None, :],
                "spk_emb": spk_norm[None, :], "exc_log_mag": lp_exc_lm[None, :, :],
            })[0][0])

        cpp_wav = np.empty(L, dtype=np.float32)
        if not wideband:
            lm_use = lm0
            if low_probe_lm is not None:
                lm_use = np.empty_like(lm0)
                lib.host_apply_low_f0_anchor(lm0, low_probe_lm, f0, v, T, F, lm_use)
            lib.host_v5_post(
                m33_norm, v, f0, T, F, exc_lm, exc_cos, exc_sin,
                lm_use, dc0, ds0, fc0, fs0, nlm0, n_wb2, L,
                asp_tilt_flag, valley_scale, lh_vtln_scale, cpp_wav
            )
        else:
            p_norm = np.empty_like(m33_norm)
            lib.host_build_high_f0_probe(m33_norm, f0, v, T, asp_tilt_flag, p_norm)
            p_f0 = np.full(T, 240.0, dtype=np.float32)
            p_elm = np.empty((513, F), dtype=np.float32)
            p_cos = np.empty_like(p_elm); p_sin = np.empty_like(p_elm); p_nwb = np.empty(L, dtype=np.float32)
            lib.host_v5_pre_stft(p_norm, p_f0, v, T, seed, 0, asp_tilt_flag, valley_scale, lh_vtln_scale, p_elm, p_cos, p_sin, p_nwb, 0)
            p_lm_o, p_nlm_o = sess.run(["log_mag", "noise_log_mag"], {
                "m33_norm": p_norm[None, :, :], "f0_hz": p_f0[None, :], "voiced": v[None, :],
                "spk_emb": spk_norm[None, :], "exc_log_mag": p_elm[None, :, :],
            })
            lib.host_v5_wide_post(
                m33_norm, f0, v, T, F, exc_lm, exc_cos, exc_sin,
                lm0, dc0, ds0, fc0, fs0, nlm0, exc_hi, L,
                np.ascontiguousarray(p_lm_o[0]), p_elm, np.ascontiguousarray(p_nlm_o[0]),
                n_wb2, L, low_probe_lm.ctypes.data if low_probe_lm is not None else 0,
                asp_tilt_flag, valley_scale, lh_vtln_scale, cpp_wav
            )

        # Compare against Python m33_onnx_runtime.py using the EXACT same noise pack
        # (including probe calls inside _apply_low_f0_speaker_envelope_anchor_24k / high-F0 guard).
        _orig_glottis = py_rt.synthesize_glottis_nsf_v4_24k_np

        def _wrapped_glottis(*args, **kwargs):
            kwargs.setdefault("jit_rand_100hz", jit)
            kwargs.setdefault("shim_rand_table", rtbl)
            return _orig_glottis(*args, **kwargs)

        py_rt.synthesize_glottis_nsf_v4_24k_np = _wrapped_glottis
        try:
            py_wav = py_rt.synthesize_tract2vox_m33_24k_session(
                sess, nsf_params, m33_norm, f0, v, spk_norm,
                seed=seed, jit_rand_100hz=jit, shim_rand_table=rtbl, w_noise=n_wb,
                apply_silence_gate=True,
            )
        finally:
            py_rt.synthesize_glottis_nsf_v4_24k_np = _orig_glottis

        assert cpp_wav.shape == py_wav.shape
        assert np.all(np.isfinite(cpp_wav))
        diff = np.abs(cpp_wav - py_wav)
        max_err = float(np.max(diff))
        rms_err = float(np.sqrt(np.mean(diff * diff)))
        corr = float(np.corrcoef(cpp_wav, py_wav)[0, 1])
        print(f"  [{label}] max_err={max_err:.3e}, rms_err={rms_err:.3e}, corr={corr:.8f}")
        assert max_err < 5e-4 and rms_err < 5e-5 and corr > 0.99999, f"Parity failure in {label}"

    # Direct parity check for applyV5NoiseSpikeGuard24k (clean bit-exact, modal spikes, breathy/unvoiced exempt, whistle soft-knee)
    T_sg, F_sg = 8, 16
    m33_sg = np.zeros((T_sg, 33), dtype=np.float32)
    m33_sg[:, 30] = -1.0  # ASP_G = 0.0
    m33_sg[:, 23] = 0.0   # CA = 0.0
    v_sg = np.ones(T_sg, dtype=np.float32)
    v_sg[0:2] = 0.0
    m33_sg[5, 30] = 0.0   # breathy ASP_G = 0.5
    m33_sg[5, 23] = 0.32  # CA = 0.08

    clean_nlm = np.full((513, F_sg), -2.0, dtype=np.float32)
    cpp_clean = np.empty_like(clean_nlm)
    lib.host_apply_v5_noise_spike_guard_24k(clean_nlm, m33_sg, v_sg, T_sg, F_sg, cpp_clean)
    assert np.array_equal(cpp_clean, clean_nlm), "Clean noise_log_mag must stay bit-identical"

    spiked = clean_nlm.copy()
    spiked[100, 6] = 2.0      # isolated single-bin modal spike
    spiked[50, 7] = -0.8      # single-frame modal temporal jump (+1.2 > 0.70)
    spiked[50, 10] = -0.8     # breathy frame (exempt from Pass 2 temporal clamp)
    spiked[200:212, 10] = 2.46  # 12-bin narrowband whistle (+21.4 dB)
    cpp_spiked = np.empty_like(spiked)
    lib.host_apply_v5_noise_spike_guard_24k(spiked, m33_sg, v_sg, T_sg, F_sg, cpp_spiked)
    py_spiked = py_rt._apply_v5_noise_spike_guard_24k(spiked, m33_sg, v_sg)
    sg_err = float(np.max(np.abs(cpp_spiked - py_spiked)))
    assert sg_err < 1e-6, f"applyV5NoiseSpikeGuard24k parity mismatch: {sg_err}"
    assert np.all(cpp_spiked[200:212, 10] > -0.15) and np.all(cpp_spiked[200:212, 10] <= 0.2001)
    print(f"  [NoiseSpikeGuard24k] max_err={sg_err:.3e}, whistle_clamped_max={float(np.max(cpp_spiked[200:212, 10])):.4f}")

    # Direct parity check for computeHighF0ConsonantGates100Hz (steady vowel + voicing onset + stop flux + sibilant turbulence)
    F_cg = 30
    df_cg = 24000.0 / 1024.0
    b_lo_cg = int(math.ceil(2500.0 / df_cg))
    b_hi_cg = int(math.floor(9000.0 / df_cg))
    v_cg = np.ones(F_cg, dtype=np.float64)
    v_cg[:6] = 0.0
    hf_cg = np.full(F_cg, 0.10, dtype=np.float32)
    hf_cg[15] = 1.25
    nlm_cg = np.full((513, F_cg), -5.5, dtype=np.float32)
    nlm_cg[b_lo_cg : b_hi_cg + 1, 22:25] = -2.4
    cpp_cp = np.empty(F_cg, dtype=np.float32)
    cpp_sw = np.empty(F_cg, dtype=np.float32)
    lib.host_compute_high_f0_consonant_gates(hf_cg, nlm_cg, v_cg, F_cg, cpp_cp, cpp_sw)
    py_cp, py_sw = py_rt._compute_high_f0_consonant_gates_100hz(hf_cg, nlm_cg, v_cg.astype(np.float32))
    cg_cp_err = float(np.max(np.abs(cpp_cp - py_cp)))
    cg_sw_err = float(np.max(np.abs(cpp_sw - py_sw)))
    assert cg_cp_err < 1e-6 and cg_sw_err < 1e-6, f"ConsonantGates parity mismatch: cp={cg_cp_err}, sw={cg_sw_err}"
    assert float(cpp_cp[6]) > 0.95 and float(cpp_sw[6]) < 0.05
    assert float(cpp_cp[12]) == 0.0 and float(cpp_sw[12]) == 1.0
    assert float(cpp_cp[15]) > 0.95 and float(cpp_cp[23]) > 0.95
    print(f"  [HighF0ConsonantGates100Hz] cp_err={cg_cp_err:.3e}, sw_err={cg_sw_err:.3e}")
    print("[Suite 2 PASS] All 5 V5 vocoder regimes + NoiseSpikeGuard24k + HighF0ConsonantGates match upstream Python")


def verify_phonation_morph(lib: C.CDLL) -> None:
    presets = py_morph.load_m33_builtin_presets()
    with (ASSETS_ROOT / "acoustic" / "canonical-m33-poses-narrow.json").open("r", encoding="utf-8") as f:
        bank = json.load(f)
    T = 30
    a_norm = np.array(bank["poses_norm"]["a"], dtype=np.float32)
    m33_norm = np.tile(a_norm, (T, 1))
    m33_phys = py_rt.denormalize_m33(m33_norm).copy()
    # Mix voiced, low-RA voiceless fricative, and false-PR silence frames with energy_gate
    s_norm = np.array(bank["poses_norm"].get("s", a_norm), dtype=np.float32)
    m33_phys = py_rt.denormalize_m33(m33_norm).copy()
    m33_phys[10:15, 20] = 650.0
    m33_phys[10:15, 25] = 0.01  # low-RA voiceless fricative with spurious voiced flag
    m33_phys[-5:, :] = py_rt.denormalize_m33(s_norm)
    m33_phys[-5:, 20] = 450.0  # high inverted PR in acoustic silence
    m33_phys[-5:, 25] = 0.25
    m33_norm = py_rt.normalize_m33(m33_phys)
    f0 = np.linspace(125.0, 155.0, T, dtype=np.float32)
    voiced = np.ones(T, dtype=np.float32)
    energy_gate = np.ones(T, dtype=np.float32)
    energy_gate[-5:] = 0.0  # silence energy gate

    knots = [{"t": 0.0, "v": 0.2}, {"t": 0.5, "v": 1.0}, {"t": 1.0, "v": 0.6}]
    for pid in ("breathy", "creaky", "falsetto", "whisper", "raised_larynx"):
        pdict = presets[pid]
        cfg = py_morph.M33PresetMorphConfig(
            preset_id=pid,
            knots=knots,
            interp_mode="smoothstep",
            enable_voicing_gate=True,
            smooth_ms=25.0,
            enable_f0_coupling=bool(pdict.get("default_f0_coupling", False)),
            creak_irregularity=float(pdict.get("default_creak_irregularity", 0.30)),
        )
        for eg_label, eg_arr in (("none", None), ("gated", energy_gate)):
            py_res = py_morph.apply_m33_preset_phonation_morph(
                m33_norm, f0, voiced, cfg, preset_dict=pdict, energy_gate=eg_arr,
            )

            src14 = np.array(pdict["source14_phys_pa"], dtype=np.float64)
            scalars = np.array([
                1.0, 1.0, 25.0, 1.0 if cfg.enable_f0_coupling else 0.0,
                math.nan,
                float(pdict["f0_target_hz"]) if pdict.get("f0_target_hz") is not None else math.nan,
                float(pdict.get("f0_min_lift_semitones") or 0.0),
                1.0,
                float(pdict.get("pr_modulation_ratio", 0.65)),
                float(pdict.get("larynx_hy_delta_cm") or 0.0),
                1.0 if pdict.get("is_voiceless_target") else 0.0,
                1.0 if pdict.get("supports_creak_irregularity") else 0.0,
                cfg.creak_irregularity,
                float(pdict.get("f0_jitter_ratio") or 0.0),
                float(pdict.get("pr_pulse_ratio") or 0.0),
                50.0, 0.0, len(knots),
                *[coord for k in knots for coord in (k["t"], k["v"])],
            ], dtype=np.float64)
            cpp_phys = np.empty_like(py_res["m33_phys"])
            cpp_f0 = np.empty_like(py_res["f0_hz"])
            cpp_v = np.empty_like(py_res["voiced"])
            cpp_w = np.empty(T, dtype=np.float32)
            eg_ptr = eg_arr.ctypes.data_as(C.POINTER(C.c_float)) if eg_arr is not None else None
            lib.host_phonation_morph(
                m33_phys, f0, voiced, T, eg_ptr, int(len(eg_arr)) if eg_arr is not None else 0,
                src14, scalars, cpp_phys, cpp_f0, cpp_v, cpp_w,
            )

            err_p = float(np.max(np.abs(py_res["m33_phys"] - cpp_phys)))
            err_f = float(np.max(np.abs(py_res["f0_hz"] - cpp_f0)))
            err_v = float(np.max(np.abs(py_res["voiced"] - cpp_v)))
            err_w = float(np.max(np.abs(py_res["w_eff"] - cpp_w)))
            print(f"  [{pid}:{eg_label}] phys_err={err_p:.3e}, f0_err={err_f:.3e}, voiced_err={err_v:.3e}, w_eff_err={err_w:.3e}")
            assert err_p < 1e-4 and err_f < 1e-4 and err_v < 1e-4 and err_w < 1e-4
    print("[Suite 3 PASS] All 5 VoQS phonation morph presets (with/without energy_gate & ra_support) match upstream Python")


def _estimate_f1_f2(mag: np.ndarray, n_fft: int) -> tuple[float, float]:
    df = 48000.0 / float(n_fft)
    max_bin = min(255, int(math.floor(3900.0 / df)))
    db = 20.0 * np.log10(np.maximum(mag[: max_bin + 1], 1e-12))
    all_p, strong_p = [], []
    min_bin = max(2, int(math.ceil(150.0 / df)))
    for k in range(min_bin, max_bin):
        c, l, r = db[k], db[k - 1], db[k + 1]
        if not ((c >= l and c > r) or (c > l and c >= r)):
            continue
        denom = l - 2.0 * c + r
        delta = max(-0.5, min(0.5, 0.5 * (l - r) / denom)) if denom < -1e-9 else 0.0
        freq = (k + delta) * df
        prom = c - max(db[max(1, k - 4):k].min(), db[k + 1:min(max_bin, k + 4) + 1].min())
        all_p.append(freq)
        if prom >= 1.0:
            strong_p.append(freq)
    src = strong_p if len(strong_p) >= 2 else all_p
    f1 = next((f for f in src if 150.0 <= f <= 1200.0), 520.0)
    f2 = next((f for f in src if max(f1 + 180.0, 550.0) <= f <= 3600.0), src[1] if len(src) >= 2 else 1480.0)
    return f1, f2


def verify_vtl_geometry(lib: C.CDLL, work_dir: Path) -> None:
    with (ASSETS_ROOT / "acoustic" / "canonical-m33-poses-narrow.json").open("r", encoding="utf-8") as f:
        bank = json.load(f)
    spk_copy = work_dir / "JD2.speaker"
    shutil.copy2(ASSETS_ROOT / "anatomy" / "JD2.speaker", spk_copy)
    spk_path = str(spk_copy).encode("utf-8")
    rc = lib.p0_open(spk_path)
    assert rc == 0, f"p0_open failed: {rc}"
    assert lib.p5_sections(257) == 0

    m33_to_vtl19 = np.array([0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 17, 18, 14, 15, 16], dtype=np.int64)
    formants = {}
    for sym in ("ə", "i", "a", "u"):
        pose_norm = np.array(bank["poses_norm"][sym], dtype=np.float32)
        phys33 = py_rt.denormalize_m33(pose_norm)
        t19 = np.ascontiguousarray(phys33[m33_to_vtl19], dtype=np.float64)
        limited = np.empty(19, dtype=np.float64)
        assert lib.p4_larynx(C.c_double(float(phys33[19]))) == 0
        assert lib.p2_update(t19, C.c_double(1.0), limited) == 0

        lengths = np.empty(50, dtype=np.float64)
        areas = np.empty(50, dtype=np.float64)
        arts = np.empty(50, dtype=np.int32)
        extras = np.empty(4, dtype=np.float64)
        assert lib.p2_tube(lengths, areas, arts, extras) == 0
        min_area = float(np.min(areas[lengths > 1e-6]))
        assert min_area > 0.0 and np.isfinite(min_area)

        mag = np.empty(1024, dtype=np.float64)
        phase = np.empty(1024, dtype=np.float64)
        assert lib.p2_transfer(1024, mag, phase) == 0
        f1, f2 = _estimate_f1_f2(mag, 1024)
        formants[sym] = (f1, f2)

        for w in range(9):
            cnt = lib.p1_contour(w, 0)
            assert cnt > 0, f"Empty contour {w} for [{sym}]"
            xy = np.empty(2 * cnt, dtype=np.float64)
            lib.p1_contour(w, xy.ctypes.data)
            assert np.all(np.isfinite(xy))
        print(f"  [[{sym}]] Amin={min_area:.3f} cm2, F1={f1:.1f} Hz, F2={f2:.1f} Hz")

    lib.p0_close()
    assert formants["i"][1] > formants["u"][1] + 500.0, f"F2 order failed: {formants}"
    assert formants["a"][0] > formants["i"][0] + 200.0, f"F1 order failed: {formants}"
    print("[Suite 4 PASS] VTL 2.4 JD2 contours, tube areas & formant ordering verified")


def verify_vtl_pool_handles(lib: C.CDLL, work_dir: Path) -> None:
    with (ASSETS_ROOT / "acoustic" / "canonical-m33-poses-narrow.json").open("r", encoding="utf-8") as f:
        bank = json.load(f)
    m33_to_vtl19 = np.array([0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 17, 18, 14, 15, 16], dtype=np.int64)
    handles = {}
    for spk in ("JD2", "W02", "M01"):
        dst = work_dir / f"{spk}_pool.speaker"
        shutil.copy2(ASSETS_ROOT / "anatomy" / f"{spk}.speaker", dst)
        h = lib.vtl_h_open(str(dst).encode("utf-8"), 257)
        assert h >= 1, f"vtl_h_open failed for {spk}: {h}"
        handles[spk] = h
    assert len(set(handles.values())) == 3, f"Expected distinct handles: {handles}"

    try:
        for sym in ("a", "i"):
            pose_norm = np.array(bank["poses_norm"][sym], dtype=np.float32)
            phys33 = py_rt.denormalize_m33(pose_norm)
            t19 = np.ascontiguousarray(phys33[m33_to_vtl19], dtype=np.float64)
            limited = np.empty(19, dtype=np.float64)
            lengths = np.empty(50, dtype=np.float64)
            areas = np.empty(50, dtype=np.float64)
            arts = np.empty(50, dtype=np.int32)
            extras = np.empty(3, dtype=np.float64)
            mag = np.empty(4096, dtype=np.float64)
            phase = np.empty(4096, dtype=np.float64)
            metrics = np.empty(7, dtype=np.float64)
            counts9 = np.empty(9, dtype=np.int32)
            mesh_c4 = np.empty(4, dtype=np.int32)

            for spk, h in handles.items():
                assert lib.vtl_h_set_controls(h, float(phys33[19]), 0.0, 0.0, 0.0, 0.0, 0.0, 0.0) == 0
                assert lib.vtl_h_update(h, t19, 1.0, limited) == 0
                assert lib.vtl_h_sections(h, 0, 0, 0) == 257
                assert lib.vtl_h_tube(h, lengths, areas, arts, extras) == 0
                oral_min = float(np.min(areas[16:]))
                assert oral_min >= 0.0 and np.isfinite(oral_min)
                assert lib.vtl_h_transfer(h, 4096, mag, phase) == 0
                assert np.all(np.isfinite(mag)) and np.all(np.isfinite(phase))
                assert lib.vtl_h_metrics(h, metrics) == 0
                total_pts = lib.vtl_h_contours(h, counts9, 0, 0)
                assert total_pts > 50
                xy = np.empty(total_pts * 2, dtype=np.float64)
                assert lib.vtl_h_contours(h, counts9, xy.ctypes.data, xy.size) == total_pts
                assert np.all(np.isfinite(xy))
                assert lib.vtl_h_mesh_counts(h, 6, mesh_c4) == 0
                assert mesh_c4[0] > 0 and mesh_c4[1] > 0
                print(f"  [{spk}:{sym}] handle={h} oral_min={oral_min:.3f} pts={total_pts} tongueV={mesh_c4[0]}")
    finally:
        for h in handles.values():
            lib.vtl_h_close(h)
    print("[Suite 5 PASS] VTL 2.4 concurrent JD2/W02/M01 pool, oral_min(16..49), and 4096 transfer verified")


def verify_regressions(lib: C.CDLL, work_dir: Path) -> None:
    # (a) NaN/Inf sanitization in qTA baseline and VoQS phonation morph
    T = 16
    raw_qta = np.zeros((T, 33), dtype=np.float32)
    raw_qta[:, 0] = 0.25
    raw_qta[3, 0] = np.nan
    raw_qta[7, 19] = np.inf
    raw_qta[9, 20] = -np.inf
    is_cls = np.zeros(T, dtype=np.uint8)
    is_cls[4:6] = 1
    out_qta = np.empty_like(raw_qta)
    lib.host_qta_baseline_50hz(raw_qta, T, is_cls, out_qta)
    assert np.all(np.isfinite(out_qta)), "Expected qTA baseline to sanitize NaN/Inf"

    morph_in = np.zeros((T, 33), dtype=np.float32)
    morph_in[:, 19] = 0.0
    morph_in[:, 20] = 800.0
    morph_in[2, 21] = np.nan
    morph_in[5, 25] = np.inf
    f0 = np.full(T, 180.0, dtype=np.float32)
    f0[4] = np.nan
    voiced = np.ones(T, dtype=np.float32)
    src14 = np.zeros(14, dtype=np.float64)
    src14[0] = 0.012
    src14[2] = 0.22
    scalars = np.array([0.85, 0.0, 0.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.65, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 50.0, 0.0, 1.0, 0.0, 0.8], dtype=np.float64)
    m_phys = np.empty_like(morph_in)
    m_f0 = np.empty_like(f0)
    m_v = np.empty_like(voiced)
    m_w = np.empty(T, dtype=np.float32)
    lib.host_phonation_morph(morph_in, f0, voiced, T, None, 0, src14, scalars, m_phys, m_f0, m_v, m_w)
    assert np.all(np.isfinite(m_phys)) and np.all(np.isfinite(m_f0)) and np.all(np.isfinite(m_v)) and np.all(np.isfinite(m_w)), "Expected finite morph outputs"

    # (b) Deterministic V5 noise/jitter/shimmer pack for identical seed
    seed = 20261214
    jit1 = np.empty(2 * T, dtype=np.float32); r1 = np.empty(4096, dtype=np.float32); nwb1 = np.empty(T * 480, dtype=np.float32)
    jit2 = np.empty(2 * T, dtype=np.float32); r2 = np.empty(4096, dtype=np.float32); nwb2 = np.empty(T * 480, dtype=np.float32)
    lib.host_generate_v5_noise_pack(T, seed, jit1, r1, nwb1)
    lib.host_generate_v5_noise_pack(T, seed, jit2, r2, nwb2)
    assert np.array_equal(jit1, jit2) and np.array_equal(r1, r2) and np.array_equal(nwb1, nwb2), "Noise pack determinism failed"

    # (c) 48000 Hz formant ordering via handle pool & (d) clean close/reopen reuse
    with (ASSETS_ROOT / "acoustic" / "canonical-m33-poses-narrow.json").open("r", encoding="utf-8") as f:
        bank = json.load(f)
    m33_to_vtl19 = np.array([0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 17, 18, 14, 15, 16], dtype=np.int64)
    spk_dst = work_dir / "JD2_reg.speaker"
    shutil.copy2(ASSETS_ROOT / "anatomy" / "JD2.speaker", spk_dst)

    def eval_vowels_once() -> tuple[dict[str, tuple[float, float]], np.ndarray]:
        h = lib.vtl_h_open(str(spk_dst).encode("utf-8"), 257)
        assert h >= 1
        try:
            fmts = {}
            last_areas = np.empty(50, dtype=np.float64)
            for sym in ("i", "a", "u"):
                phys33 = py_rt.denormalize_m33(np.array(bank["poses_norm"][sym], dtype=np.float32))
                t19 = np.ascontiguousarray(phys33[m33_to_vtl19], dtype=np.float64)
                limited = np.empty(19, dtype=np.float64)
                lengths = np.empty(50, dtype=np.float64)
                areas = np.empty(50, dtype=np.float64)
                arts = np.empty(50, dtype=np.int32)
                extras = np.empty(3, dtype=np.float64)
                mag = np.empty(1024, dtype=np.float64)
                phase = np.empty(1024, dtype=np.float64)
                assert lib.vtl_h_set_controls(h, float(phys33[19]), 0.0, 0.0, 0.0, 0.0, 0.0, 0.0) == 0
                assert lib.vtl_h_update(h, t19, 1.0, limited) == 0
                assert lib.vtl_h_tube(h, lengths, areas, arts, extras) == 0
                assert lib.vtl_h_transfer(h, 1024, mag, phase) == 0
                fmts[sym] = _estimate_f1_f2(mag, 1024)
                last_areas = areas
            return fmts, last_areas
        finally:
            lib.vtl_h_close(h)

    fmts1, areas1 = eval_vowels_once()
    fmts2, areas2 = eval_vowels_once()
    assert fmts1["i"][1] > fmts1["u"][1] + 500.0, f"48k F2 ordering failed: {fmts1}"
    assert fmts1["a"][0] > fmts1["i"][0] + 200.0, f"48k F1 ordering failed: {fmts1}"
    assert np.all(np.isfinite(areas1)) and np.array_equal(areas1, areas2), "VTL handle close/reopen reuse mismatch"
    print("[Suite 6 PASS] NaN/Inf clamping, V5 noise determinism, 48kHz formants & VTL handle reuse verified")


def main() -> int:
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
        lib = compile_host_dll(Path(tmp))
        try:
            setup_ctypes(lib)
            verify_qta(lib)
            verify_v5_vocoder(lib)
            verify_phonation_morph(lib)
            verify_vtl_geometry(lib, Path(tmp))
            verify_vtl_pool_handles(lib, Path(tmp))
            verify_regressions(lib, Path(tmp))
        finally:
            if sys.platform == "win32":
                C.windll.kernel32.FreeLibrary(C.c_void_p(lib._handle))
    print("ALL NATIVE DSP PARITY TESTS PASSED")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

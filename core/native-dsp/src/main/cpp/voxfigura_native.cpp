#include <jni.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>
#include <mutex>
#include <new>
#include <stdexcept>
#include <vector>

#include "m33_phonation_morph.h"
#include "qta_baseline.h"
#include "v5_vocoder_dsp.h"

#if defined(__aarch64__)
#define VOX_ABI "arm64-v8a"
#elif defined(__x86_64__)
#define VOX_ABI "x86_64"
#elif defined(__arm__)
#define VOX_ABI "armeabi-v7a"
#else
#define VOX_ABI "unknown"
#endif

extern "C" {
int p0_open(const char* file);
void p0_close();
int p5_sections(int count);
int p4_larynx(double offset);
int p2_update(double* params, double width, double* limited);
int p2_tube(double* lengths, double* areas, int* articulators, double* extras);
int p2_transfer(int n, double* magnitude, double* phase);
int p1_contour(int which, double* xy);

int vtl_h_lock(int handle);
int vtl_h_unlock(int handle);
int vtl_h_open(const char* file, int sections);
void vtl_h_close(int handle);
int vtl_h_set_sections(int handle, int count);
int vtl_h_set_manual_root(int handle, int manual);
int vtl_h_set_controls(int handle, double larynxOffset, double tx, double ty, double ux, double uy, double lx, double ly);
int vtl_h_update(int handle, const double* params19, double lipWidth, double* limited19);
int vtl_h_contours(int handle, int* counts9, double* xyOut, int maxDoubles);
int vtl_h_mesh_counts(int handle, int which, int* counts4);
int vtl_h_mesh(int handle, int which, double* xyz, int* triangles, int* counts4);
int vtl_h_sections(int handle, double* center5, double* rawAreas, double* tubeAreas50);
int vtl_h_profile(int handle, int section, double* upper96, double* lower96);
int vtl_h_tube(int handle, double* lengths50, double* areas50, int* articulators50, double* extras3);
int vtl_h_nasal(int handle, double* lengths19, double* areas19, double* port2);
int vtl_h_transfer(int handle, int n, double* mag, double* phase);
int vtl_h_metrics(int handle, double* out7);
int vtl_live_open(const char* speakerFile);
void vtl_live_close(int liveHandle);
int vtl_live_pull(
    int liveHandle,
    const double* params19,
    double lipWidth,
    double larynxHeight,
    int manualRoot,
    const double* ts2,
    const double* ls4,
    double f0Hz,
    double pressurePa,
    const double* glottis8,
    int hasGlottis8,
    int blocks,
    int resetReq,
    int peakGain,
    float* outPcm,
    int maxSamples
);
}

namespace {

std::mutex g_vtl_mutex;

voxfigura::V5NsfParams sanitizeNsfParams(voxfigura::V5NsfParams p) {
    p.sr = voxfigura::kV5Sr;
    p.hopCtrl = voxfigura::kV5HopCtrl;
    p.hopStft = voxfigura::kV5HopStft;
    p.nFft = voxfigura::kV5NFft;
    p.firLen = std::max(1, std::min(voxfigura::kV5NFft - voxfigura::kV5HopStft, p.firLen));
    p.firTail = std::max(2, std::min(p.firLen, p.firTail));
    p.nHarmonics = std::max(1, std::min(256, p.nHarmonics));
    if (!std::isfinite(p.wImpDecay)) p.wImpDecay = 0.085;
    if (!std::isfinite(p.jitFl)) p.jitFl = 0.018;
    if (!std::isfinite(p.jitDp)) p.jitDp = 0.036;
    if (!std::isfinite(p.jitRescue)) p.jitRescue = 0.048;
    if (!std::isfinite(p.jitCap)) p.jitCap = 0.09;
    if (!std::isfinite(p.valleyGuardScale)) p.valleyGuardScale = 1.0;
    p.valleyGuardScale = std::max(0.0, std::min(2.0, p.valleyGuardScale));
    if (!std::isfinite(p.runtimeLhVtlnScale)) p.runtimeLhVtlnScale = 1.0;
    p.runtimeLhVtlnScale = std::max(0.0, std::min(2.0, p.runtimeLhVtlnScale));
    return p;
}

voxfigura::V5NsfParams parseNsfParams(JNIEnv* env, jdoubleArray arr) {
    voxfigura::V5NsfParams p;
    if (arr == nullptr) return sanitizeNsfParams(p);
    const jsize len = env->GetArrayLength(arr);
    if (len < 12) return sanitizeNsfParams(p);
    std::array<jdouble, 15> buf{};
    const jsize copyLen = std::min<jsize>(len, 15);
    env->GetDoubleArrayRegion(arr, 0, copyLen, buf.data());
    auto finiteToInt = [](double v, int fallback) -> int {
        if (!std::isfinite(v) || v < static_cast<double>(std::numeric_limits<int>::min()) ||
            v > static_cast<double>(std::numeric_limits<int>::max())) {
            return fallback;
        }
        return static_cast<int>(v);
    };
    p.sr = finiteToInt(buf[0], voxfigura::kV5Sr);
    p.hopCtrl = finiteToInt(buf[1], voxfigura::kV5HopCtrl);
    p.hopStft = finiteToInt(buf[2], voxfigura::kV5HopStft);
    p.nFft = finiteToInt(buf[3], voxfigura::kV5NFft);
    p.firLen = finiteToInt(buf[4], 384);
    p.firTail = finiteToInt(buf[5], 48);
    p.nHarmonics = finiteToInt(buf[6], 64);
    p.wImpDecay = buf[7];
    p.jitFl = buf[8];
    p.jitDp = buf[9];
    p.jitRescue = buf[10];
    p.jitCap = buf[11];
    if (copyLen >= 15) {
        p.aspTiltInHarm = buf[12] > 0.5;
        p.valleyGuardScale = buf[13];
        p.runtimeLhVtlnScale = buf[14];
    }
    return sanitizeNsfParams(p);
}

void throwJavaException(JNIEnv* env, const char* className, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exCls = env->FindClass(className);
    if (exCls != nullptr) {
        env->ThrowNew(exCls, message);
        env->DeleteLocalRef(exCls);
    }
}

template <typename Fn>
auto jniSafe(JNIEnv* env, Fn&& fn, decltype(fn()) fallback) -> decltype(fn()) {
    try {
        return fn();
    } catch (const std::bad_alloc&) {
        throwJavaException(env, "java/lang/OutOfMemoryError", "Native allocation failed");
        return fallback;
    } catch (const std::exception& e) {
        throwJavaException(env, "java/lang/RuntimeException", e.what());
        return fallback;
    } catch (...) {
        throwJavaException(env, "java/lang/RuntimeException", "Unknown native exception");
        return fallback;
    }
}

jfloatArray makeFloatArray(JNIEnv* env, const std::vector<float>& src) {
    if (src.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        throwJavaException(env, "java/lang/IllegalArgumentException", "Result exceeds jsize limit");
        return nullptr;
    }
    const jsize n = static_cast<jsize>(src.size());
    jfloatArray out = env->NewFloatArray(n);
    if (out == nullptr || env->ExceptionCheck()) {
        if (out != nullptr) env->DeleteLocalRef(out);
        return nullptr;
    }
    if (n > 0) {
        env->SetFloatArrayRegion(out, 0, n, src.data());
    }
    return out;
}

bool hasExactFloatLen(JNIEnv* env, jfloatArray arr, size_t expected) {
    if (arr == nullptr) return expected == 0;
    const jsize len = env->GetArrayLength(arr);
    return len >= 0 && static_cast<size_t>(len) == expected;
}

std::vector<float> readFloatArray(JNIEnv* env, jfloatArray arr) {
    if (arr == nullptr) return {};
    const jsize n = env->GetArrayLength(arr);
    std::vector<float> out(static_cast<size_t>(n));
    if (n > 0) {
        env->GetFloatArrayRegion(arr, 0, n, out.data());
    }
    return out;
}

void estimateFormantsF1F2(const double* mag, int nFft, float& outF1, float& outF2) {
    const double df = 48000.0 / static_cast<double>(nFft);
    const int maxBin = std::min(nFft / 2, static_cast<int>(std::floor(3900.0 / df)));
    std::vector<double> db(static_cast<size_t>(maxBin) + 1, -200.0);
    for (int k = 0; k <= maxBin; ++k) {
        db[static_cast<size_t>(k)] = 20.0 * std::log10(std::max(mag[k], 1e-12));
    }

    struct Peak {
        double freq;
        double prom;
    };
    std::vector<Peak> allPeaks;
    std::vector<Peak> strongPeaks;
    const int minBin = std::max(2, static_cast<int>(std::ceil(150.0 / df)));

    for (int k = minBin; k < maxBin; ++k) {
        const double c = db[static_cast<size_t>(k)];
        const double l = db[static_cast<size_t>(k - 1)];
        const double r = db[static_cast<size_t>(k + 1)];
        if (!(c >= l && c > r) && !(c > l && c >= r)) continue;

        const double denom = l - 2.0 * c + r;
        double delta = 0.0;
        if (denom < -1e-9) {
            delta = std::max(-0.5, std::min(0.5, 0.5 * (l - r) / denom));
        }
        const double freq = (static_cast<double>(k) + delta) * df;

        double leftMin = c;
        double rightMin = c;
        for (int j = std::max(1, k - 4); j < k; ++j) {
            leftMin = std::min(leftMin, db[static_cast<size_t>(j)]);
        }
        for (int j = k + 1; j <= std::min(maxBin, k + 4); ++j) {
            rightMin = std::min(rightMin, db[static_cast<size_t>(j)]);
        }
        const double prom = c - std::max(leftMin, rightMin);
        allPeaks.push_back(Peak{freq, prom});
        if (prom >= 1.0) {
            strongPeaks.push_back(Peak{freq, prom});
        }
    }

    const auto& src = strongPeaks.size() >= 2 ? strongPeaks : allPeaks;
    double f1 = 520.0;
    double f2 = 1480.0;
    bool foundF1 = false;
    for (const auto& pk : src) {
        if (pk.freq >= 150.0 && pk.freq <= 1200.0) {
            f1 = pk.freq;
            foundF1 = true;
            break;
        }
    }
    const double f2Min = foundF1 ? std::max(f1 + 180.0, 550.0) : 650.0;
    bool foundF2 = false;
    for (const auto& pk : src) {
        if (pk.freq >= f2Min && pk.freq <= 3600.0) {
            f2 = pk.freq;
            foundF2 = true;
            break;
        }
    }
    if (!foundF2 && src.size() >= 2) {
        f2 = src[1].freq;
    }
    outF1 = static_cast<float>(f1);
    outF2 = static_cast<float>(f2);
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeAbi(JNIEnv* env, jobject) {
    return env->NewStringUTF(VOX_ABI);
}

JNIEXPORT jstring JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeEngineTag(JNIEnv* env, jobject) {
    return env->NewStringUTF("voxfigura_native C++17 (Float64 qTA3 + V5-TD-FIR + VTL2.4)");
}

JNIEXPORT jdoubleArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeQta3rdOrder1D(
    JNIEnv* env,
    jobject,
    jdoubleArray targetsArray,
    jdouble dtSec,
    jdouble tauSec
) {
    return jniSafe(env, [&]() -> jdoubleArray {
        if (targetsArray == nullptr) {
            return env->NewDoubleArray(0);
        }
        const jsize len = env->GetArrayLength(targetsArray);
        if (len <= 0) {
            return env->NewDoubleArray(0);
        }
        std::vector<double> raw(static_cast<size_t>(len));
        env->GetDoubleArrayRegion(targetsArray, 0, len, raw.data());
        std::vector<double> filtered = voxfigura::qta3rdOrder1D(raw.data(), static_cast<int>(len), dtSec, tauSec);
        jdoubleArray result = env->NewDoubleArray(len);
        if (result == nullptr || env->ExceptionCheck()) {
            if (result != nullptr) env->DeleteLocalRef(result);
            return nullptr;
        }
        if (!filtered.empty()) {
            env->SetDoubleArrayRegion(result, 0, len, filtered.data());
        }
        return result;
    }, nullptr);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeComputeM33QtaBaseline50Hz(
    JNIEnv* env,
    jobject,
    jfloatArray rawTargets33,
    jint n50,
    jbyteArray isClosure50
) {
    return jniSafe(env, [&]() -> jfloatArray {
        if (rawTargets33 == nullptr || n50 <= 0) {
            return env->NewFloatArray(0);
        }
        const jsize rawLen = env->GetArrayLength(rawTargets33);
        if (rawLen <= 0 || static_cast<size_t>(rawLen) / 33u < static_cast<size_t>(n50)) {
            return env->NewFloatArray(0);
        }
        std::vector<float> raw = readFloatArray(env, rawTargets33);
        std::vector<uint8_t> cl;
        const uint8_t* clPtr = nullptr;
        if (isClosure50 != nullptr) {
            const jsize clLen = env->GetArrayLength(isClosure50);
            if (clLen >= n50) {
                cl.resize(static_cast<size_t>(n50));
                std::vector<jbyte> tmp(static_cast<size_t>(n50));
                env->GetByteArrayRegion(isClosure50, 0, n50, tmp.data());
                for (int i = 0; i < n50; ++i) {
                    cl[static_cast<size_t>(i)] = tmp[static_cast<size_t>(i)] != 0 ? 1 : 0;
                }
                clPtr = cl.data();
            }
        }
        return makeFloatArray(env, voxfigura::computeM33QtaBaseline50Hz(raw.data(), n50, clPtr));
    }, nullptr);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeQtaFilterM33_150to200(
    JNIEnv* env,
    jobject,
    jfloatArray m33_50hz,
    jint n50,
    jint targetN200
) {
    return jniSafe(env, [&]() -> jfloatArray {
        if (m33_50hz == nullptr || n50 <= 0 || targetN200 <= 0) {
            return env->NewFloatArray(0);
        }
        const jsize srcLen = env->GetArrayLength(m33_50hz);
        if (srcLen <= 0 || static_cast<size_t>(srcLen) / 33u < static_cast<size_t>(n50)) {
            return env->NewFloatArray(0);
        }
        std::vector<float> src = readFloatArray(env, m33_50hz);
        return makeFloatArray(env, voxfigura::qtaFilterM33_50to200(src.data(), n50, targetN200));
    }, nullptr);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeSynthesizeV5Pre(
    JNIEnv* env,
    jobject,
    jfloatArray m33NormArr,
    jfloatArray f0HzArr,
    jfloatArray voicedArr,
    jdoubleArray paramsArr,
    jint seed,
    jboolean wideband
) {
    return jniSafe(env, [&]() -> jfloatArray {
        if (m33NormArr == nullptr || f0HzArr == nullptr || voicedArr == nullptr) {
            return env->NewFloatArray(0);
        }
        const jsize tLen = env->GetArrayLength(f0HzArr);
        if (tLen <= 0) {
            return env->NewFloatArray(0);
        }
        const size_t T = static_cast<size_t>(tLen);
        if (!hasExactFloatLen(env, voicedArr, T) || !hasExactFloatLen(env, m33NormArr, T * 33u)) {
            return env->NewFloatArray(0);
        }
        const std::vector<float> m33Norm = readFloatArray(env, m33NormArr);
        const std::vector<float> f0Hz = readFloatArray(env, f0HzArr);
        const std::vector<float> voiced = readFloatArray(env, voicedArr);

        const voxfigura::V5NsfParams params = parseNsfParams(env, paramsArr);
        const int tInt = static_cast<int>(T);
        const voxfigura::V5NoisePack noise = voxfigura::generateV5NoisePack(tInt, static_cast<uint32_t>(seed));

        voxfigura::V5ExcitationStft excStft;
        std::vector<float> excHi;
        if (wideband == JNI_TRUE) {
            const auto wb = voxfigura::synthesizeWidebandGlottisExcV5_24k(m33Norm.data(), f0Hz.data(), voiced.data(), tInt, noise, params);
            excStft = voxfigura::computeExcitationStft100Hz(wb.excBase.data(), static_cast<int>(wb.excBase.size()));
            excHi = wb.excHi;
        } else {
            const auto excWav = voxfigura::synthesizeGlottisNsfV4_24k(m33Norm.data(), f0Hz.data(), voiced.data(), tInt, noise, params);
            excStft = voxfigura::computeExcitationStft100Hz(excWav.data(), static_cast<int>(excWav.size()));
        }

        const size_t stftPlane = excStft.excLogMag.size();
        const size_t total = 1 + 3 * stftPlane + noise.nWb.size() + excHi.size();
        std::vector<float> packed;
        packed.reserve(total);
        packed.push_back(static_cast<float>(excStft.frames));
        packed.insert(packed.end(), excStft.excLogMag.begin(), excStft.excLogMag.end());
        packed.insert(packed.end(), excStft.excUCos.begin(), excStft.excUCos.end());
        packed.insert(packed.end(), excStft.excUSin.begin(), excStft.excUSin.end());
        packed.insert(packed.end(), noise.nWb.begin(), noise.nWb.end());
        if (!excHi.empty()) {
            packed.insert(packed.end(), excHi.begin(), excHi.end());
        }
        return makeFloatArray(env, packed);
    }, nullptr);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeBuildLowCreakProbe(
    JNIEnv* env,
    jobject,
    jfloatArray m33NormArr,
    jfloatArray f0HzArr,
    jfloatArray voicedArr
) {
    return jniSafe(env, [&]() -> jfloatArray {
        if (m33NormArr == nullptr || f0HzArr == nullptr || voicedArr == nullptr) {
            return env->NewFloatArray(0);
        }
        const jsize tLen = env->GetArrayLength(f0HzArr);
        if (tLen <= 0) return env->NewFloatArray(0);
        const size_t T = static_cast<size_t>(tLen);
        if (!hasExactFloatLen(env, voicedArr, T) || !hasExactFloatLen(env, m33NormArr, T * 33u)) {
            return env->NewFloatArray(0);
        }
        const std::vector<float> m33Norm = readFloatArray(env, m33NormArr);
        const std::vector<float> f0Hz = readFloatArray(env, f0HzArr);
        const std::vector<float> voiced = readFloatArray(env, voicedArr);
        std::vector<float> probeNorm, probeF0;
        voxfigura::buildLowCreakProbeInputs(m33Norm.data(), f0Hz.data(), voiced.data(), static_cast<int>(T), probeNorm, probeF0);
        std::vector<float> packed;
        packed.reserve(probeNorm.size() + probeF0.size());
        packed.insert(packed.end(), probeNorm.begin(), probeNorm.end());
        packed.insert(packed.end(), probeF0.begin(), probeF0.end());
        return makeFloatArray(env, packed);
    }, nullptr);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeBuildHighF0ModalProbe(
    JNIEnv* env,
    jobject,
    jfloatArray m33NormArr,
    jfloatArray f0HzArr,
    jfloatArray voicedArr,
    jdoubleArray paramsArr
) {
    return jniSafe(env, [&]() -> jfloatArray {
        if (m33NormArr == nullptr || f0HzArr == nullptr || voicedArr == nullptr) {
            return env->NewFloatArray(0);
        }
        const jsize tLen = env->GetArrayLength(f0HzArr);
        if (tLen <= 0) return env->NewFloatArray(0);
        const size_t T = static_cast<size_t>(tLen);
        if (!hasExactFloatLen(env, voicedArr, T) || !hasExactFloatLen(env, m33NormArr, T * 33u)) {
            return env->NewFloatArray(0);
        }
        const std::vector<float> m33Norm = readFloatArray(env, m33NormArr);
        const std::vector<float> f0Hz = readFloatArray(env, f0HzArr);
        const std::vector<float> voiced = readFloatArray(env, voicedArr);
        const voxfigura::V5NsfParams params = parseNsfParams(env, paramsArr);
        return makeFloatArray(env, voxfigura::buildHighF0ModalProbeM33Norm(m33Norm.data(), f0Hz.data(), voiced.data(), static_cast<int>(T), params));
    }, nullptr);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeApplyLowF0Anchor(
    JNIEnv* env,
    jobject,
    jfloatArray lmV5Arr,
    jfloatArray lmProbeArr,
    jfloatArray f0HzArr,
    jfloatArray voicedArr,
    jint frames
) {
    return jniSafe(env, [&]() -> jfloatArray {
        if (lmV5Arr == nullptr || lmProbeArr == nullptr || f0HzArr == nullptr || voicedArr == nullptr || frames <= 0) {
            return env->NewFloatArray(0);
        }
        const jsize tLen = env->GetArrayLength(f0HzArr);
        if (tLen <= 0) return env->NewFloatArray(0);
        const size_t T = static_cast<size_t>(tLen);
        const size_t expected = static_cast<size_t>(voxfigura::kV5NBins) * static_cast<size_t>(frames);
        if (!hasExactFloatLen(env, voicedArr, T) || !hasExactFloatLen(env, lmV5Arr, expected) ||
            !hasExactFloatLen(env, lmProbeArr, expected)) {
            return env->NewFloatArray(0);
        }
        const std::vector<float> lmV5 = readFloatArray(env, lmV5Arr);
        const std::vector<float> lmProbe = readFloatArray(env, lmProbeArr);
        const std::vector<float> f0Hz = readFloatArray(env, f0HzArr);
        const std::vector<float> voiced = readFloatArray(env, voicedArr);
        return makeFloatArray(
            env,
            voxfigura::applyLowF0SpeakerEnvelopeAnchor(lmV5.data(), lmProbe.data(), f0Hz.data(), voiced.data(), static_cast<int>(T), frames)
        );
    }, nullptr);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeSynthesizeV5Post(
    JNIEnv* env,
    jobject,
    jfloatArray m33NormArr,
    jfloatArray f0HzArr,
    jfloatArray voicedArr,
    jfloatArray excLogMagArr,
    jfloatArray excUCosArr,
    jfloatArray excUSinArr,
    jfloatArray logMagArr,
    jfloatArray deltaCosArr,
    jfloatArray deltaSinArr,
    jfloatArray freeCosArr,
    jfloatArray freeSinArr,
    jfloatArray noiseLogMagArr,
    jfloatArray nWbArr,
    jdoubleArray paramsArr,
    jint frames
) {
    return jniSafe(env, [&]() -> jfloatArray {
        if (m33NormArr == nullptr || voicedArr == nullptr || excLogMagArr == nullptr ||
            excUCosArr == nullptr || excUSinArr == nullptr || logMagArr == nullptr ||
            deltaCosArr == nullptr || deltaSinArr == nullptr || freeCosArr == nullptr ||
            freeSinArr == nullptr || noiseLogMagArr == nullptr || nWbArr == nullptr || frames < 2) {
            return env->NewFloatArray(0);
        }
        const jsize tLen = env->GetArrayLength(voicedArr);
        if (tLen <= 0) return env->NewFloatArray(0);
        const size_t T = static_cast<size_t>(tLen);
        const size_t expected = static_cast<size_t>(voxfigura::kV5NBins) * static_cast<size_t>(frames);
        if (!hasExactFloatLen(env, m33NormArr, T * 33u) ||
            !hasExactFloatLen(env, excLogMagArr, expected) || !hasExactFloatLen(env, excUCosArr, expected) ||
            !hasExactFloatLen(env, excUSinArr, expected) || !hasExactFloatLen(env, logMagArr, expected) ||
            !hasExactFloatLen(env, deltaCosArr, expected) || !hasExactFloatLen(env, deltaSinArr, expected) ||
            !hasExactFloatLen(env, freeCosArr, expected) || !hasExactFloatLen(env, freeSinArr, expected) ||
            !hasExactFloatLen(env, noiseLogMagArr, expected)) {
            return env->NewFloatArray(0);
        }
        const std::vector<float> m33Norm = readFloatArray(env, m33NormArr);
        const std::vector<float> f0Hz = readFloatArray(env, f0HzArr);
        const std::vector<float> voiced = readFloatArray(env, voicedArr);

        voxfigura::V5ExcitationStft stft;
        stft.frames = frames;
        stft.excLogMag = readFloatArray(env, excLogMagArr);
        stft.excUCos = readFloatArray(env, excUCosArr);
        stft.excUSin = readFloatArray(env, excUSinArr);

        const std::vector<float> logMag = readFloatArray(env, logMagArr);
        const std::vector<float> dCos = readFloatArray(env, deltaCosArr);
        const std::vector<float> dSin = readFloatArray(env, deltaSinArr);
        const std::vector<float> fCos = readFloatArray(env, freeCosArr);
        const std::vector<float> fSin = readFloatArray(env, freeSinArr);
        const std::vector<float> nlm = readFloatArray(env, noiseLogMagArr);
        const std::vector<float> nWb = readFloatArray(env, nWbArr);
        const voxfigura::V5NsfParams params = parseNsfParams(env, paramsArr);

        const float* f0Ptr = f0Hz.size() == T ? f0Hz.data() : nullptr;
        return makeFloatArray(
            env,
            voxfigura::synthesizeTract2VoxV5Post(
                m33Norm.data(), voiced.data(), f0Ptr, static_cast<int>(T), stft,
                logMag.data(), dCos.data(), dSin.data(), fCos.data(), fSin.data(), nlm.data(),
                nWb.data(), static_cast<int>(nWb.size()), params
            )
        );
    }, nullptr);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeSynthesizeV5WidePost(
    JNIEnv* env,
    jobject,
    jfloatArray m33NormArr,
    jfloatArray f0HzArr,
    jfloatArray voicedArr,
    jfloatArray excLogMagArr,
    jfloatArray excUCosArr,
    jfloatArray excUSinArr,
    jfloatArray logMagArr,
    jfloatArray deltaCosArr,
    jfloatArray deltaSinArr,
    jfloatArray freeCosArr,
    jfloatArray freeSinArr,
    jfloatArray noiseLogMagArr,
    jfloatArray excHiArr,
    jfloatArray probeLmArr,
    jfloatArray probeElmArr,
    jfloatArray probeNlmArr,
    jfloatArray nWbArr,
    jdoubleArray paramsArr,
    jint frames,
    jfloatArray lowCreakProbeLmArr
) {
    return jniSafe(env, [&]() -> jfloatArray {
        if (m33NormArr == nullptr || f0HzArr == nullptr || voicedArr == nullptr ||
            excLogMagArr == nullptr || excUCosArr == nullptr || excUSinArr == nullptr ||
            logMagArr == nullptr || deltaCosArr == nullptr || deltaSinArr == nullptr ||
            freeCosArr == nullptr || freeSinArr == nullptr || noiseLogMagArr == nullptr ||
            excHiArr == nullptr || probeLmArr == nullptr || probeElmArr == nullptr ||
            probeNlmArr == nullptr || nWbArr == nullptr || frames < 2) {
            return env->NewFloatArray(0);
        }
        const jsize tLen = env->GetArrayLength(voicedArr);
        if (tLen <= 0) return env->NewFloatArray(0);
        const size_t T = static_cast<size_t>(tLen);
        const size_t expected = static_cast<size_t>(voxfigura::kV5NBins) * static_cast<size_t>(frames);
        if (!hasExactFloatLen(env, m33NormArr, T * 33u) || !hasExactFloatLen(env, f0HzArr, T) ||
            !hasExactFloatLen(env, excLogMagArr, expected) || !hasExactFloatLen(env, excUCosArr, expected) ||
            !hasExactFloatLen(env, excUSinArr, expected) || !hasExactFloatLen(env, logMagArr, expected) ||
            !hasExactFloatLen(env, deltaCosArr, expected) || !hasExactFloatLen(env, deltaSinArr, expected) ||
            !hasExactFloatLen(env, freeCosArr, expected) || !hasExactFloatLen(env, freeSinArr, expected) ||
            !hasExactFloatLen(env, noiseLogMagArr, expected) || !hasExactFloatLen(env, probeLmArr, expected) ||
            !hasExactFloatLen(env, probeElmArr, expected) || !hasExactFloatLen(env, probeNlmArr, expected)) {
            return env->NewFloatArray(0);
        }

        const std::vector<float> m33Norm = readFloatArray(env, m33NormArr);
        const std::vector<float> f0Hz = readFloatArray(env, f0HzArr);
        const std::vector<float> voiced = readFloatArray(env, voicedArr);

        voxfigura::V5ExcitationStft stft;
        stft.frames = frames;
        stft.excLogMag = readFloatArray(env, excLogMagArr);
        stft.excUCos = readFloatArray(env, excUCosArr);
        stft.excUSin = readFloatArray(env, excUSinArr);

        const std::vector<float> logMag = readFloatArray(env, logMagArr);
        const std::vector<float> dCos = readFloatArray(env, deltaCosArr);
        const std::vector<float> dSin = readFloatArray(env, deltaSinArr);
        const std::vector<float> fCos = readFloatArray(env, freeCosArr);
        const std::vector<float> fSin = readFloatArray(env, freeSinArr);
        const std::vector<float> nlm = readFloatArray(env, noiseLogMagArr);
        const std::vector<float> excHi = readFloatArray(env, excHiArr);
        const std::vector<float> probeLm = readFloatArray(env, probeLmArr);
        const std::vector<float> probeElm = readFloatArray(env, probeElmArr);
        const std::vector<float> probeNlm = readFloatArray(env, probeNlmArr);
        const std::vector<float> nWb = readFloatArray(env, nWbArr);
        const std::vector<float> lowCreak = readFloatArray(env, lowCreakProbeLmArr);
        const voxfigura::V5NsfParams params = parseNsfParams(env, paramsArr);

        const float* lowPtr = lowCreak.size() == expected ? lowCreak.data() : nullptr;
        return makeFloatArray(
            env,
            voxfigura::synthesizeTract2VoxV5WidePost(
                m33Norm.data(), f0Hz.data(), voiced.data(), static_cast<int>(T), stft,
                logMag.data(), dCos.data(), dSin.data(), fCos.data(), fSin.data(), nlm.data(),
                excHi.data(), static_cast<int>(excHi.size()),
                probeLm.data(), probeElm.data(), probeNlm.data(),
                nWb.data(), static_cast<int>(nWb.size()), params, lowPtr
            )
        );
    }, nullptr);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeApplyM33PhonationMorph(
    JNIEnv* env,
    jobject,
    jfloatArray m33PhysArr,
    jfloatArray f0HzArr,
    jfloatArray voicedArr,
    jdoubleArray source14Arr,
    jdoubleArray scalarsArr,
    jfloatArray energyGateArr
) {
    return jniSafe(env, [&]() -> jfloatArray {
        if (m33PhysArr == nullptr || f0HzArr == nullptr || voicedArr == nullptr ||
            source14Arr == nullptr || scalarsArr == nullptr) {
            return env->NewFloatArray(0);
        }
        const jsize tLen = env->GetArrayLength(f0HzArr);
        if (tLen <= 0 || env->GetArrayLength(source14Arr) < 14 || env->GetArrayLength(scalarsArr) < 18) {
            return env->NewFloatArray(0);
        }
        const size_t T = static_cast<size_t>(tLen);
        if (!hasExactFloatLen(env, voicedArr, T) || !hasExactFloatLen(env, m33PhysArr, T * 33u)) {
            return env->NewFloatArray(0);
        }
        const std::vector<float> physIn = readFloatArray(env, m33PhysArr);
        const std::vector<float> f0In = readFloatArray(env, f0HzArr);
        const std::vector<float> vIn = readFloatArray(env, voicedArr);

        voxfigura::M33PhonationMorphRequest req;
        env->GetDoubleArrayRegion(source14Arr, 0, 14, req.source14.data());

        const jsize scLen = env->GetArrayLength(scalarsArr);
        std::vector<jdouble> sc(static_cast<size_t>(scLen));
        env->GetDoubleArrayRegion(scalarsArr, 0, scLen, sc.data());

        req.interpModeSmoothstep = sc[0] > 0.5;
        req.enableVoicingGate = sc[1] > 0.5;
        req.smoothMs = sc[2];
        req.enableF0Coupling = sc[3] > 0.5;
        req.hasExplicitF0Shift = std::isfinite(sc[4]) != 0;
        req.f0ShiftSemitones = req.hasExplicitF0Shift ? sc[4] : 0.0;
        req.hasF0TargetHz = std::isfinite(sc[5]) != 0;
        req.f0TargetHz = req.hasF0TargetHz ? sc[5] : 0.0;
        req.f0MinLiftSemitones = sc[6];
        req.f0CouplingStrength = sc[7];
        req.prModulationRatio = sc[8];
        req.larynxHyDeltaCm = sc[9];
        req.isVoicelessTarget = sc[10] > 0.5;
        req.supportsCreakIrregularity = sc[11] > 0.5;
        req.creakIrregularity = sc[12];
        req.f0JitterRatio = sc[13];
        req.prPulseRatio = sc[14];
        req.fps = sc[15];
        req.timeOffsetSec = sc[16];
        if (std::isfinite(sc[17]) && sc[17] >= 0.0) {
            const int64_t maxKnots = (static_cast<int64_t>(scLen) - 18) / 2;
            const int64_t requestedKnots = (sc[17] > static_cast<double>(maxKnots))
                ? (maxKnots + 1)
                : static_cast<int64_t>(sc[17]);
            if (requestedKnots >= 0 && requestedKnots <= maxKnots) {
                const int nKnots = static_cast<int>(requestedKnots);
                req.knots.reserve(static_cast<size_t>(nKnots));
                for (int i = 0; i < nKnots; ++i) {
                    req.knots.push_back(voxfigura::MorphKnot{sc[static_cast<size_t>(18 + 2 * i)], sc[static_cast<size_t>(19 + 2 * i)]});
                }
            }
        }

        if (energyGateArr != nullptr) {
            req.energyGate = readFloatArray(env, energyGateArr);
        }

        const auto out = voxfigura::applyM33PhonationMorph(physIn.data(), f0In.data(), vIn.data(), static_cast<int>(T), req);
        std::vector<float> packed;
        packed.reserve(out.m33Phys.size() + out.f0Hz.size() + out.voiced.size() + out.wEff.size());
        packed.insert(packed.end(), out.m33Phys.begin(), out.m33Phys.end());
        packed.insert(packed.end(), out.f0Hz.begin(), out.f0Hz.end());
        packed.insert(packed.end(), out.voiced.begin(), out.voiced.end());
        packed.insert(packed.end(), out.wEff.begin(), out.wEff.end());
        return makeFloatArray(env, packed);
    }, nullptr);
}

JNIEXPORT jint JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlOpenSpeaker(
    JNIEnv* env,
    jobject,
    jstring speakerPath,
    jint sections
) {
    if (speakerPath == nullptr) return -1;
    const char* utfPath = env->GetStringUTFChars(speakerPath, nullptr);
    if (utfPath == nullptr) return -1;
    std::lock_guard<std::mutex> lock(g_vtl_mutex);
    int rc = p0_open(utfPath);
    env->ReleaseStringUTFChars(speakerPath, utfPath);
    if (rc == 0) {
        const int secRc = p5_sections(sections);
        if (secRc != 0) {
            p0_close();
            return secRc;
        }
    }
    return rc;
}

JNIEXPORT void JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlClose(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_vtl_mutex);
    p0_close();
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlEvalFrame(
    JNIEnv* env,
    jobject,
    jdoubleArray tract19Arr,
    jdouble larynxOffsetCm,
    jdouble lipWidth
) {
    if (tract19Arr == nullptr || env->GetArrayLength(tract19Arr) < 19) {
        return env->NewFloatArray(0);
    }
    std::array<double, 19> params{};
    std::array<double, 19> limited{};
    env->GetDoubleArrayRegion(tract19Arr, 0, 19, params.data());

    std::lock_guard<std::mutex> lock(g_vtl_mutex);
    if (p4_larynx(larynxOffsetCm) != 0) {
        return env->NewFloatArray(0);
    }
    if (p2_update(params.data(), lipWidth, limited.data()) != 0) {
        return env->NewFloatArray(0);
    }

    constexpr int kNumPharynxMouthSections = 50;
    std::array<double, kNumPharynxMouthSections> lengths{};
    std::array<double, kNumPharynxMouthSections> areas{};
    std::array<int, kNumPharynxMouthSections> articulators{};
    std::array<double, 4> extras{};
    float minAreaCm2 = 0.85f;
    float nasalPortAreaCm2 = 0.0f;
    if (p2_tube(lengths.data(), areas.data(), articulators.data(), extras.data()) == 0) {
        double bestMin = 1e9;
        for (int i = 16; i < kNumPharynxMouthSections; ++i) {
            bestMin = std::min(bestMin, areas[static_cast<size_t>(i)]);
        }
        minAreaCm2 = bestMin < 1e8 ? static_cast<float>(std::max(0.0, bestMin)) : 0.0f;
        nasalPortAreaCm2 = static_cast<float>(std::max(0.0, extras[1]));
    }

    constexpr int kTransferN = 4096;
    std::vector<double> tfMag(kTransferN, 0.0);
    std::vector<double> tfPhase(kTransferN, 0.0);
    float f1Hz = 520.0f;
    float f2Hz = 1480.0f;
    if (p2_transfer(kTransferN, tfMag.data(), tfPhase.data()) == 0) {
        estimateFormantsF1F2(tfMag.data(), kTransferN, f1Hz, f2Hz);
    }

    std::vector<float> out;
    out.reserve(512);
    out.push_back(f1Hz);
    out.push_back(f2Hz);
    out.push_back(minAreaCm2);
    out.push_back(nasalPortAreaCm2);

    std::vector<double> xyBuf;
    for (int which = 0; which < 9; ++which) {
        const int cnt = p1_contour(which, nullptr);
        if (cnt <= 0) {
            out.push_back(0.0f);
            continue;
        }
        xyBuf.resize(static_cast<size_t>(cnt) * 2);
        p1_contour(which, xyBuf.data());
        out.push_back(static_cast<float>(cnt));
        for (int i = 0; i < cnt * 2; ++i) {
            out.push_back(static_cast<float>(xyBuf[static_cast<size_t>(i)]));
        }
    }
    return makeFloatArray(env, out);
}

namespace {

struct HandleGuard {
    int handle;
    bool locked;
    explicit HandleGuard(int h) : handle(h), locked(vtl_h_lock(h) == 0) {}
    ~HandleGuard() {
        if (locked) vtl_h_unlock(handle);
    }
};

void readShapeArray(JNIEnv* env, jdoubleArray arr, double* out, jsize expected) {
    if (arr == nullptr) return;
    const jsize n = std::min(expected, env->GetArrayLength(arr));
    if (n > 0) env->GetDoubleArrayRegion(arr, 0, n, out);
}

}  // namespace

JNIEXPORT jint JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlOpenHandle(
    JNIEnv* env,
    jobject,
    jstring speakerPath,
    jint sections
) {
    if (speakerPath == nullptr) return -1;
    const char* utfPath = env->GetStringUTFChars(speakerPath, nullptr);
    if (utfPath == nullptr) return -1;
    const int handle = vtl_h_open(utfPath, sections);
    env->ReleaseStringUTFChars(speakerPath, utfPath);
    return handle;
}

JNIEXPORT void JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlCloseHandle(
    JNIEnv*,
    jobject,
    jint handle
) {
    vtl_h_close(handle);
}

JNIEXPORT jint JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlSetSections(
    JNIEnv*,
    jobject,
    jint handle,
    jint sections
) {
    return vtl_h_set_sections(handle, sections);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlEvalFastContour(
    JNIEnv* env,
    jobject,
    jint handle,
    jdoubleArray tract19Arr,
    jdouble larynxOffsetCm,
    jdouble lipWidth,
    jboolean manualRoot,
    jdoubleArray tongueShape2Arr,
    jdoubleArray lipShape4Arr
) {
    if (tract19Arr == nullptr || env->GetArrayLength(tract19Arr) < 19) {
        return env->NewFloatArray(0);
    }
    std::array<double, 19> params{};
    std::array<double, 19> limited{};
    std::array<double, 2> tShape{0.0, 0.0};
    std::array<double, 4> lShape{0.0, 0.0, 0.0, 0.0};
    env->GetDoubleArrayRegion(tract19Arr, 0, 19, params.data());
    readShapeArray(env, tongueShape2Arr, tShape.data(), 2);
    readShapeArray(env, lipShape4Arr, lShape.data(), 4);

    HandleGuard guard(handle);
    if (!guard.locked) return env->NewFloatArray(0);
    if (vtl_h_set_manual_root(handle, manualRoot ? 1 : 0) != 0) return env->NewFloatArray(0);
    if (vtl_h_set_controls(handle, larynxOffsetCm, tShape[0], tShape[1], lShape[0], lShape[1], lShape[2], lShape[3]) != 0) {
        return env->NewFloatArray(0);
    }
    if (vtl_h_update(handle, params.data(), lipWidth, limited.data()) != 0) {
        return env->NewFloatArray(0);
    }

    constexpr int kTubeN = 50;
    std::array<double, kTubeN> lengths{};
    std::array<double, kTubeN> areas{};
    std::array<int, kTubeN> articulators{};
    std::array<double, 3> extras{};
    float oralMinArea = 0.85f;
    float nasalPortArea = 0.0f;
    if (vtl_h_tube(handle, lengths.data(), areas.data(), articulators.data(), extras.data()) == 0) {
        double bestMin = areas[16];
        for (int i = 17; i < kTubeN; ++i) bestMin = std::min(bestMin, areas[static_cast<size_t>(i)]);
        oralMinArea = static_cast<float>(std::max(0.0, bestMin));
        nasalPortArea = static_cast<float>(std::max(0.0, extras[1]));
    }

    std::array<double, 7> metrics{};
    vtl_h_metrics(handle, metrics.data());

    std::array<int, 9> counts{};
    const int totalPts = vtl_h_contours(handle, counts.data(), nullptr, 0);
    if (totalPts < 0) return env->NewFloatArray(0);
    std::vector<double> xyBuf(static_cast<size_t>(totalPts) * 2);
    if (vtl_h_contours(handle, counts.data(), xyBuf.data(), static_cast<int>(xyBuf.size())) < 0) {
        return env->NewFloatArray(0);
    }

    std::vector<float> out;
    out.reserve(19 + 2 + 7 + 9 + static_cast<size_t>(totalPts) * 2);
    for (int i = 0; i < 19; ++i) out.push_back(static_cast<float>(limited[static_cast<size_t>(i)]));
    out.push_back(oralMinArea);
    out.push_back(nasalPortArea);
    for (double m : metrics) out.push_back(static_cast<float>(m));
    int xyCursor = 0;
    for (int c = 0; c < 9; ++c) {
        const int n = counts[static_cast<size_t>(c)];
        out.push_back(static_cast<float>(n));
        for (int k = 0; k < n * 2; ++k) {
            out.push_back(static_cast<float>(xyBuf[static_cast<size_t>(xyCursor++)]));
        }
    }
    return makeFloatArray(env, out);
}

JNIEXPORT jobjectArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlEvalSnapshot(
    JNIEnv* env,
    jobject,
    jint handle,
    jdoubleArray tract19Arr,
    jint sectionIndex,
    jdouble larynxOffsetCm,
    jdouble lipWidth,
    jboolean manualRoot,
    jdoubleArray tongueShape2Arr,
    jdoubleArray lipShape4Arr,
    jboolean includeMeshes,
    jboolean includeAllProfiles
) {
    jclass objCls = env->FindClass("java/lang/Object");
    if (objCls == nullptr) {
        return nullptr;
    }
    auto emptyObjArray = [&]() -> jobjectArray {
        jobjectArray arr = env->NewObjectArray(0, objCls, nullptr);
        env->DeleteLocalRef(objCls);
        return (arr != nullptr && !env->ExceptionCheck()) ? arr : nullptr;
    };
    if (tract19Arr == nullptr || env->GetArrayLength(tract19Arr) < 19) {
        return emptyObjArray();
    }
    return jniSafe(env, [&]() -> jobjectArray {
    std::array<double, 19> params{};
    std::array<double, 19> limited{};
    std::array<double, 2> tShape{0.0, 0.0};
    std::array<double, 4> lShape{0.0, 0.0, 0.0, 0.0};
    env->GetDoubleArrayRegion(tract19Arr, 0, 19, params.data());
    readShapeArray(env, tongueShape2Arr, tShape.data(), 2);
    readShapeArray(env, lipShape4Arr, lShape.data(), 4);

    HandleGuard guard(handle);
    if (!guard.locked) return emptyObjArray();
    if (vtl_h_set_manual_root(handle, manualRoot ? 1 : 0) != 0) return emptyObjArray();
    if (vtl_h_set_controls(handle, larynxOffsetCm, tShape[0], tShape[1], lShape[0], lShape[1], lShape[2], lShape[3]) != 0) {
        return emptyObjArray();
    }
    if (vtl_h_update(handle, params.data(), lipWidth, limited.data()) != 0) {
        return emptyObjArray();
    }

    const int nSec = vtl_h_sections(handle, nullptr, nullptr, nullptr);
    if (nSec <= 0) return emptyObjArray();
    const int clampedSec = std::max(0, std::min(nSec - 1, static_cast<int>(sectionIndex)));

    constexpr int kTubeN = 50;
    constexpr int kNasalN = 19;
    constexpr int kProfileN = 96;
    constexpr int kTransferN = 4096;

    std::vector<double> center5(static_cast<size_t>(nSec) * 5, 0.0);
    std::vector<double> rawAreas(static_cast<size_t>(nSec), 0.0);
    std::array<double, kTubeN> rawTubeAreas{};
    vtl_h_sections(handle, center5.data(), rawAreas.data(), rawTubeAreas.data());

    std::array<double, kTubeN> tubeLengths{};
    std::array<double, kTubeN> tubeAreas{};
    std::array<int, kTubeN> articulators{};
    std::array<double, 3> extras{};
    vtl_h_tube(handle, tubeLengths.data(), tubeAreas.data(), articulators.data(), extras.data());

    std::array<double, kNasalN> nasalLengths{};
    std::array<double, kNasalN> nasalAreas{};
    std::array<double, 2> nasalPort{};
    vtl_h_nasal(handle, nasalLengths.data(), nasalAreas.data(), nasalPort.data());

    std::array<double, 7> metrics{};
    vtl_h_metrics(handle, metrics.data());

    std::array<double, kProfileN> secUp{};
    std::array<double, kProfileN> secLo{};
    if (vtl_h_profile(handle, clampedSec, secUp.data(), secLo.data()) != kProfileN) {
        return emptyObjArray();
    }

    std::array<int, 9> counts{};
    const int totalPts = vtl_h_contours(handle, counts.data(), nullptr, 0);
    if (totalPts < 0) return emptyObjArray();
    std::vector<double> xyBuf(static_cast<size_t>(totalPts) * 2);
    vtl_h_contours(handle, counts.data(), xyBuf.data(), static_cast<int>(xyBuf.size()));

    std::vector<double> tfMag(kTransferN, 0.0);
    std::vector<double> tfPhase(kTransferN, 0.0);
    if (vtl_h_transfer(handle, kTransferN, tfMag.data(), tfPhase.data()) != 0) {
        return emptyObjArray();
    }

    int keepBins = 0;
    while (keepBins < kTransferN && (static_cast<double>(keepBins) * 48000.0 / 4096.0) <= 12000.0) {
        ++keepBins;
    }

    double oralMinArea = tubeAreas[16];
    for (int i = 17; i < kTubeN; ++i) oralMinArea = std::min(oralMinArea, tubeAreas[static_cast<size_t>(i)]);
    double maxAreaErr = 0.0;
    for (int i = 0; i < kTubeN; ++i) {
        maxAreaErr = std::max(maxAreaErr, std::abs(rawTubeAreas[static_cast<size_t>(i)] - tubeAreas[static_cast<size_t>(i)]));
    }

    std::vector<float> floats;
    floats.reserve(1024 + static_cast<size_t>(keepBins) * 2 + (includeAllProfiles ? static_cast<size_t>(nSec) * 193 : 0));
    floats.push_back(static_cast<float>(nSec));
    floats.push_back(static_cast<float>(keepBins));
    floats.push_back(static_cast<float>(clampedSec));
    floats.push_back(includeMeshes ? 1.0f : 0.0f);
    floats.push_back(includeAllProfiles ? 1.0f : 0.0f);

    for (double v : limited) floats.push_back(static_cast<float>(v));
    for (double m : metrics) floats.push_back(static_cast<float>(m));
    for (double v : tubeLengths) floats.push_back(static_cast<float>(v));
    for (double v : tubeAreas) floats.push_back(static_cast<float>(v));
    for (double v : rawTubeAreas) floats.push_back(static_cast<float>(v));
    for (double v : nasalLengths) floats.push_back(static_cast<float>(v));
    for (double v : nasalAreas) floats.push_back(static_cast<float>(v));
    floats.push_back(static_cast<float>(nasalPort[0]));
    floats.push_back(static_cast<float>(nasalPort[1]));
    floats.push_back(static_cast<float>(oralMinArea));
    floats.push_back(static_cast<float>(maxAreaErr));

    for (double v : center5) floats.push_back(static_cast<float>(v));
    for (double v : rawAreas) floats.push_back(static_cast<float>(v));

    const float nanVal = std::numeric_limits<float>::quiet_NaN();
    for (int j = 0; j < kProfileN; ++j) {
        const bool ok = std::abs(secUp[static_cast<size_t>(j)]) < 100.0 &&
            std::abs(secLo[static_cast<size_t>(j)]) < 100.0 &&
            secUp[static_cast<size_t>(j)] >= secLo[static_cast<size_t>(j)];
        floats.push_back(ok ? static_cast<float>(secUp[static_cast<size_t>(j)]) : nanVal);
    }
    for (int j = 0; j < kProfileN; ++j) {
        const bool ok = std::abs(secUp[static_cast<size_t>(j)]) < 100.0 &&
            std::abs(secLo[static_cast<size_t>(j)]) < 100.0 &&
            secUp[static_cast<size_t>(j)] >= secLo[static_cast<size_t>(j)];
        floats.push_back(ok ? static_cast<float>(secLo[static_cast<size_t>(j)]) : nanVal);
    }

    if (includeAllProfiles) {
        std::array<double, kProfileN> pUp{};
        std::array<double, kProfileN> pLo{};
        std::array<double, kProfileN> gap{};
        for (int s = 0; s < nSec; ++s) {
            vtl_h_profile(handle, s, pUp.data(), pLo.data());
            for (int j = 0; j < kProfileN; ++j) {
                const bool ok = std::abs(pUp[static_cast<size_t>(j)]) < 100.0 &&
                    std::abs(pLo[static_cast<size_t>(j)]) < 100.0 &&
                    pUp[static_cast<size_t>(j)] >= pLo[static_cast<size_t>(j)];
                gap[static_cast<size_t>(j)] = ok ? std::max(0.0, pUp[static_cast<size_t>(j)] - pLo[static_cast<size_t>(j)]) : 0.0;
            }
            double areaSum = 0.0;
            for (int j = 0; j < kProfileN - 1; ++j) {
                areaSum += (gap[static_cast<size_t>(j)] + gap[static_cast<size_t>(j + 1)]) * 0.5;
            }
            floats.push_back(static_cast<float>(areaSum * (7.0 / 96.0)));
            for (int j = 0; j < kProfileN; ++j) {
                const bool ok = std::abs(pUp[static_cast<size_t>(j)]) < 100.0 &&
                    std::abs(pLo[static_cast<size_t>(j)]) < 100.0 &&
                    pUp[static_cast<size_t>(j)] >= pLo[static_cast<size_t>(j)];
                floats.push_back(ok ? static_cast<float>(pUp[static_cast<size_t>(j)]) : nanVal);
            }
            for (int j = 0; j < kProfileN; ++j) {
                const bool ok = std::abs(pUp[static_cast<size_t>(j)]) < 100.0 &&
                    std::abs(pLo[static_cast<size_t>(j)]) < 100.0 &&
                    pUp[static_cast<size_t>(j)] >= pLo[static_cast<size_t>(j)];
                floats.push_back(ok ? static_cast<float>(pLo[static_cast<size_t>(j)]) : nanVal);
            }
        }
    }

    int xyCursor = 0;
    for (int c = 0; c < 9; ++c) {
        const int n = counts[static_cast<size_t>(c)];
        floats.push_back(static_cast<float>(n));
        for (int k = 0; k < n * 2; ++k) {
            floats.push_back(static_cast<float>(xyBuf[static_cast<size_t>(xyCursor++)]));
        }
    }

    for (int k = 0; k < keepBins; ++k) {
        floats.push_back(static_cast<float>(20.0 * std::log10(std::max(tfMag[static_cast<size_t>(k)], 1e-10))));
    }
    for (int k = 0; k < keepBins; ++k) {
        floats.push_back(static_cast<float>(tfPhase[static_cast<size_t>(k)]));
    }

    std::vector<double> meshVerts;
    std::vector<int> meshInts;
    if (includeMeshes) {
        std::array<std::array<int, 4>, 9> mCounts{};
        int totalV = 0;
        int totalT = 0;
        for (int i = 0; i < 9; ++i) {
            vtl_h_mesh_counts(handle, i, mCounts[static_cast<size_t>(i)].data());
            totalV += std::max(0, mCounts[static_cast<size_t>(i)][0]);
            totalT += std::max(0, mCounts[static_cast<size_t>(i)][1]);
        }
        meshVerts.resize(static_cast<size_t>(totalV) * 3);
        meshInts.resize(36 + static_cast<size_t>(totalT) * 3);
        int vOff = 0;
        int tOff = 36;
        for (int i = 0; i < 9; ++i) {
            std::array<int, 4> c4{};
            const int nv = std::max(0, mCounts[static_cast<size_t>(i)][0]);
            const int nt = std::max(0, mCounts[static_cast<size_t>(i)][1]);
            vtl_h_mesh(
                handle,
                i,
                nv > 0 ? &meshVerts[static_cast<size_t>(vOff)] : nullptr,
                nt > 0 ? &meshInts[static_cast<size_t>(tOff)] : nullptr,
                c4.data()
            );
            for (int j = 0; j < 4; ++j) meshInts[static_cast<size_t>(i * 4 + j)] = c4[static_cast<size_t>(j)];
            vOff += nv * 3;
            tOff += nt * 3;
        }
    }

    if (meshVerts.size() > static_cast<size_t>(std::numeric_limits<jsize>::max()) ||
        meshInts.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        env->DeleteLocalRef(objCls);
        throwJavaException(env, "java/lang/IllegalArgumentException", "Mesh exceeds jsize limit");
        return nullptr;
    }

    jdoubleArray jVerts = env->NewDoubleArray(static_cast<jsize>(meshVerts.size()));
    if (jVerts == nullptr || env->ExceptionCheck()) {
        if (jVerts != nullptr) env->DeleteLocalRef(jVerts);
        env->DeleteLocalRef(objCls);
        return nullptr;
    }
    if (!meshVerts.empty()) {
        env->SetDoubleArrayRegion(jVerts, 0, static_cast<jsize>(meshVerts.size()), meshVerts.data());
    }

    jintArray jInts = env->NewIntArray(static_cast<jsize>(meshInts.size()));
    if (jInts == nullptr || env->ExceptionCheck()) {
        if (jInts != nullptr) env->DeleteLocalRef(jInts);
        env->DeleteLocalRef(jVerts);
        env->DeleteLocalRef(objCls);
        return nullptr;
    }
    if (!meshInts.empty()) {
        env->SetIntArrayRegion(jInts, 0, static_cast<jsize>(meshInts.size()), meshInts.data());
    }

    jfloatArray jFloats = makeFloatArray(env, floats);
    if (jFloats == nullptr || env->ExceptionCheck()) {
        if (jFloats != nullptr) env->DeleteLocalRef(jFloats);
        env->DeleteLocalRef(jInts);
        env->DeleteLocalRef(jVerts);
        env->DeleteLocalRef(objCls);
        return nullptr;
    }

    jobjectArray result = env->NewObjectArray(3, objCls, nullptr);
    if (result == nullptr || env->ExceptionCheck()) {
        if (result != nullptr) env->DeleteLocalRef(result);
        env->DeleteLocalRef(jFloats);
        env->DeleteLocalRef(jInts);
        env->DeleteLocalRef(jVerts);
        env->DeleteLocalRef(objCls);
        return nullptr;
    }
    env->SetObjectArrayElement(result, 0, jVerts);
    env->SetObjectArrayElement(result, 1, jInts);
    env->SetObjectArrayElement(result, 2, jFloats);
    env->DeleteLocalRef(jFloats);
    env->DeleteLocalRef(jInts);
    env->DeleteLocalRef(jVerts);
    env->DeleteLocalRef(objCls);
    return result;
    }, nullptr);
}

JNIEXPORT jint JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlLiveOpen(
    JNIEnv* env,
    jobject,
    jstring speakerPath
) {
    if (speakerPath == nullptr) return -1;
    const char* utfPath = env->GetStringUTFChars(speakerPath, nullptr);
    if (utfPath == nullptr) return -1;
    const int handle = vtl_live_open(utfPath);
    env->ReleaseStringUTFChars(speakerPath, utfPath);
    return handle;
}

JNIEXPORT void JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlLiveClose(
    JNIEnv*,
    jobject,
    jint liveHandle
) {
    vtl_live_close(liveHandle);
}

JNIEXPORT jfloatArray JNICALL
Java_com_voxfigura_android_core_nativedsp_NativeDspBridge_nativeVtlLivePull(
    JNIEnv* env,
    jobject,
    jint liveHandle,
    jdoubleArray tract19Arr,
    jdouble lipWidth,
    jdouble larynxHeightCm,
    jboolean manualRoot,
    jdoubleArray tongueShape2Arr,
    jdoubleArray lipShape4Arr,
    jdouble f0Hz,
    jdouble pressurePa,
    jdoubleArray glottisArr,
    jint blocks,
    jboolean resetReq,
    jboolean peakGain
) {
    if (tract19Arr == nullptr || env->GetArrayLength(tract19Arr) < 19) {
        return env->NewFloatArray(0);
    }
    std::array<double, 19> params{};
    std::array<double, 2> tShape{0.0, 0.0};
    std::array<double, 4> lShape{0.0, 0.0, 0.0, 0.0};
    std::array<double, 8> gArr{};
    env->GetDoubleArrayRegion(tract19Arr, 0, 19, params.data());
    readShapeArray(env, tongueShape2Arr, tShape.data(), 2);
    readShapeArray(env, lipShape4Arr, lShape.data(), 4);
    int hasGlot = 0;
    if (glottisArr != nullptr) {
        const jsize glen = env->GetArrayLength(glottisArr);
        if (glen >= 7) {
            const jsize copyLen = std::min<jsize>(glen, 8);
            env->GetDoubleArrayRegion(glottisArr, 0, copyLen, gArr.data());
            hasGlot = 1;
        }
    }
    const int nBlocks = std::max(1, std::min(12, static_cast<int>(blocks)));
    const int maxSamples = nBlocks * 960;
    std::vector<float> pcm(static_cast<size_t>(maxSamples), 0.0f);
    const int produced = vtl_live_pull(
        liveHandle,
        params.data(),
        lipWidth,
        larynxHeightCm,
        manualRoot ? 1 : 0,
        tShape.data(),
        lShape.data(),
        f0Hz,
        pressurePa,
        hasGlot ? gArr.data() : nullptr,
        hasGlot,
        nBlocks,
        resetReq ? 1 : 0,
        peakGain ? 1 : 0,
        pcm.data(),
        maxSamples
    );
    if (produced <= 0) {
        return env->NewFloatArray(0);
    }
    if (produced < maxSamples) {
        pcm.resize(static_cast<size_t>(produced));
    }
    return makeFloatArray(env, pcm);
}

}  // extern "C"

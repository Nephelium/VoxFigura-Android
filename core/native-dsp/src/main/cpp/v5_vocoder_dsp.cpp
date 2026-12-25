#include "v5_vocoder_dsp.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <mutex>

namespace voxfigura {

const float kM33Min[33] = {
    0.0f, -6.0f, -0.5f, -7.0f, -1.0f, -2.0f, 0.0f, -0.1f, -3.0f, -3.0f,
    1.5f, -3.0f, -3.0f, -3.0f, 0.0f, 0.0f, -1.0f, -4.0f, -6.0f, -1.0f,
    0.0f, -0.05f, -0.05f, -0.25f, 0.0f, -1.0f, 0.0f, 0.0f, -0.5f, 0.0f,
    0.0f, -1.0f, 0.0f,
};

const float kM33Max[33] = {
    1.0f, -3.5f, 0.0f, 0.0f, 1.0f, 4.0f, 1.0f, 1.5f, 4.0f, 1.0f,
    7.5f, 2.5f, 6.5f, 5.0f, 1.0f, 1.0f, 1.0f, 2.0f, 0.0f, 1.0f,
    1600.0f, 0.30f, 0.30f, 0.25f, 3.1415f, 1.0f, 100.0f, 1.0f, 0.5f, 1.0f,
    1.0f, 1.0f, 100.0f,
};

const float kM33Neutral[33] = {
    0.50f, -4.75f, -0.10f, -2.50f, 0.00f, 0.90f, 0.40f, -0.10f, 0.10f, -1.40f,
    4.20f, -1.00f, 2.20f, 0.00f, 0.20f, 0.00f, 0.00f, -1.80f, -2.40f, 0.00f,
    800.0f, 0.05f, 0.05f, 0.02f, 1.222f, 1.0f, 20.0f, 0.0f, 0.15f, 0.15f,
    0.0f, 0.0f, 0.0f,
};

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kTwoPi = 2.0 * kPi;

inline double clampD(double v, double lo, double hi) {
    if (std::isnan(v)) return lo;
    return v <= lo ? lo : (v >= hi ? hi : v);
}

inline int clampI(int v, int lo, int hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline int roundHalfToEven(double x) {
    return static_cast<int>(std::nearbyint(x));
}

struct FftTables1024 {
    std::array<uint16_t, kV5NFft> bitRev{};
    std::array<double, kV5NFft / 2> twCos{};
    std::array<double, kV5NFft / 2> twSin{};
    std::array<double, kV5NFft> hannPeriodic{};
    std::array<double, kV5NFft> hannSq{};
    std::array<double, kV5NFft> mpWeights{};
    std::array<double, 432> hannGate432{};
};

const FftTables1024& fftTables() {
    static FftTables1024 tbl;
    static std::once_flag once;
    std::call_once(once, []() {
        for (int i = 0; i < kV5NFft; ++i) {
            int x = i;
            int r = 0;
            for (int b = 0; b < 10; ++b) {
                r = (r << 1) | (x & 1);
                x >>= 1;
            }
            tbl.bitRev[static_cast<size_t>(i)] = static_cast<uint16_t>(r);
            const double h = 0.5 - 0.5 * std::cos((kTwoPi * static_cast<double>(i)) / kV5NFft);
            tbl.hannPeriodic[static_cast<size_t>(i)] = h;
            tbl.hannSq[static_cast<size_t>(i)] = h * h;
        }
        for (int k = 0; k < kV5NFft / 2; ++k) {
            const double angle = (kTwoPi * static_cast<double>(k)) / kV5NFft;
            tbl.twCos[static_cast<size_t>(k)] = std::cos(angle);
            tbl.twSin[static_cast<size_t>(k)] = std::sin(angle);
        }
        tbl.mpWeights[0] = 1.0;
        for (int k = 1; k < kV5NFft / 2; ++k) {
            tbl.mpWeights[static_cast<size_t>(k)] = 2.0;
        }
        tbl.mpWeights[kV5NFft / 2] = 1.0;
        for (int k = kV5NFft / 2 + 1; k < kV5NFft; ++k) {
            tbl.mpWeights[static_cast<size_t>(k)] = 0.0;
        }
        double gateSum = 0.0;
        for (int i = 0; i < 432; ++i) {
            const double v = 0.5 - 0.5 * std::cos((kTwoPi * static_cast<double>(i)) / 431.0);
            tbl.hannGate432[static_cast<size_t>(i)] = v;
            gateSum += v;
        }
        for (int i = 0; i < 432; ++i) {
            tbl.hannGate432[static_cast<size_t>(i)] /= gateSum;
        }
    });
    return tbl;
}

void fft1024InPlace(double* re, double* im, bool inverse) {
    const auto& tbl = fftTables();
    for (int i = 0; i < kV5NFft; ++i) {
        const int j = tbl.bitRev[static_cast<size_t>(i)];
        if (j > i) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    const double sign = inverse ? 1.0 : -1.0;
    for (int size = 2; size <= kV5NFft; size <<= 1) {
        const int half = size >> 1;
        const int step = kV5NFft / size;
        for (int i = 0; i < kV5NFft; i += size) {
            for (int k = 0; k < half; ++k) {
                const int tw = k * step;
                const double wr = tbl.twCos[static_cast<size_t>(tw)];
                const double wi = sign * tbl.twSin[static_cast<size_t>(tw)];
                const int even = i + k;
                const int odd = even + half;
                const double orVal = re[odd];
                const double oiVal = im[odd];
                const double tr = wr * orVal - wi * oiVal;
                const double ti = wr * oiVal + wi * orVal;
                re[odd] = re[even] - tr;
                im[odd] = im[even] - ti;
                re[even] += tr;
                im[even] += ti;
            }
        }
    }
    if (inverse) {
        constexpr double invN = 1.0 / static_cast<double>(kV5NFft);
        for (int i = 0; i < kV5NFft; ++i) {
            re[i] *= invN;
            im[i] *= invN;
        }
    }
}

template <typename T>
std::vector<double> interp1dAlignFalse(const T* src, int srcLen, int targetLen) {
    std::vector<double> out(static_cast<size_t>(targetLen), 0.0);
    if (targetLen <= 0) {
        return out;
    }
    if (srcLen <= 1) {
        std::fill(out.begin(), out.end(), srcLen == 1 ? static_cast<double>(src[0]) : 0.0);
        return out;
    }
    const double scale = static_cast<double>(srcLen) / static_cast<double>(targetLen);
    const double maxIdx = static_cast<double>(srcLen - 1);
    for (int i = 0; i < targetLen; ++i) {
        const double coord = clampD((static_cast<double>(i) + 0.5) * scale - 0.5, 0.0, maxIdx);
        const int i0 = static_cast<int>(std::floor(coord));
        const int i1 = i0 < (srcLen - 1) ? i0 + 1 : (srcLen - 1);
        const double w = coord - static_cast<double>(i0);
        out[static_cast<size_t>(i)] =
            static_cast<double>(src[i0]) * (1.0 - w) + static_cast<double>(src[i1]) * w;
    }
    return out;
}

std::vector<float> smoothTractEnv2d(const float* lm, int frames, int lifter) {
    std::vector<float> out(static_cast<size_t>(kV5NBins) * static_cast<size_t>(frames), 0.0f);
    std::vector<double> col(kV5NBins), cep(kV5NFft), envRe(kV5NBins), envIm(kV5NBins), workRe(kV5NFft), workIm(kV5NFft);
    for (int t = 0; t < frames; ++t) {
        for (int k = 0; k < kV5NBins; ++k) {
            col[static_cast<size_t>(k)] = static_cast<double>(lm[static_cast<size_t>(k) * frames + t]);
        }
        irfft1024(col.data(), nullptr, cep.data(), workRe.data(), workIm.data());
        for (int k = lifter; k <= kV5NFft - lifter; ++k) {
            cep[static_cast<size_t>(k)] = 0.0;
        }
        rfft1024(cep.data(), envRe.data(), envIm.data(), workRe.data(), workIm.data());
        for (int k = 0; k < kV5NBins; ++k) {
            out[static_cast<size_t>(k) * frames + t] = static_cast<float>(envRe[static_cast<size_t>(k)]);
        }
    }
    return out;
}

struct DeconvTractLogH {
    std::vector<float> logH;
    std::vector<float> hFlux;
};

DeconvTractLogH extractDeconvTractLogH24k(
    const float* lmProbe,
    const float* elmProbe,
    int frames,
    double f0ProbeHz = kHighF0ProbeHz
) {
    constexpr double df = static_cast<double>(kV5Sr) / static_cast<double>(kV5NFft);
    std::vector<float> hRaw(static_cast<size_t>(kV5NBins) * static_cast<size_t>(frames), 0.0f);
    const int hw = std::max(1, roundHalfToEven((0.32 * f0ProbeHz) / df));
    const int maxK = static_cast<int>(std::floor(11200.0 / f0ProbeHz));
    std::vector<double> pkF(static_cast<size_t>(maxK + 2), 0.0);
    std::vector<double> pkH(static_cast<size_t>(maxK + 2), 0.0);

    for (int t = 0; t < frames; ++t) {
        int nPk = 0;
        for (int k = 1; k <= maxK; ++k) {
            const int c = roundHalfToEven((static_cast<double>(k) * f0ProbeHz) / df);
            const int lo = std::max(1, c - hw);
            const int hi = std::min(kV5NBins - 2, c + hw);
            int iPk = lo;
            double bestE = -1e9;
            for (int b = lo; b <= hi; ++b) {
                const double ev = static_cast<double>(elmProbe[static_cast<size_t>(b) * frames + t]);
                if (ev > bestE) {
                    bestE = ev;
                    iPk = b;
                }
            }
            if (bestE < -4.5) break;
            double bestY = -1e9;
            const int yLo = std::max(1, iPk - 1);
            const int yHi = std::min(kV5NBins - 2, iPk + 1);
            for (int b = yLo; b <= yHi; ++b) {
                const double yv = static_cast<double>(lmProbe[static_cast<size_t>(b) * frames + t]);
                if (yv > bestY) bestY = yv;
            }
            ++nPk;
            pkF[static_cast<size_t>(nPk)] = static_cast<double>(iPk) * df;
            pkH[static_cast<size_t>(nPk)] = bestY - bestE;
        }
        if (nPk < 3) {
            for (int b = 0; b < kV5NBins; ++b) {
                hRaw[static_cast<size_t>(b) * frames + t] = -6.0f;
            }
            continue;
        }
        pkF[0] = 0.0;
        pkH[0] = pkH[1] - 0.8;
        pkF[static_cast<size_t>(nPk + 1)] = 12000.0;
        pkH[static_cast<size_t>(nPk + 1)] = pkH[static_cast<size_t>(nPk)] - 1.5;
        const int totalPts = nPk + 2;
        int seg = 0;
        for (int b = 0; b < kV5NBins; ++b) {
            const double fb = static_cast<double>(b) * df;
            while (seg + 2 < totalPts && pkF[static_cast<size_t>(seg + 1)] < fb) {
                ++seg;
            }
            const double f0 = pkF[static_cast<size_t>(seg)];
            const double f1 = pkF[static_cast<size_t>(seg + 1)];
            const double u = f1 > f0 ? clampD((fb - f0) / (f1 - f0), 0.0, 1.0) : 0.0;
            hRaw[static_cast<size_t>(b) * frames + t] = static_cast<float>(
                pkH[static_cast<size_t>(seg)] * (1.0 - u) + pkH[static_cast<size_t>(seg + 1)] * u
            );
        }
    }

    constexpr int kLifter = 32;
    constexpr int kRamp = 8;
    std::vector<double> wCep(kV5NFft, 0.0);
    for (int i = 0; i < kLifter; ++i) wCep[static_cast<size_t>(i)] = 1.0;
    for (int i = 0; i < kRamp; ++i) {
        const double tv = 0.5 * (1.0 + std::cos((kPi * static_cast<double>(i)) / (kRamp - 1)));
        wCep[static_cast<size_t>(kLifter + i)] = tv;
        wCep[static_cast<size_t>(kV5NFft - kLifter - kRamp + 1 + i)] =
            0.5 * (1.0 + std::cos((kPi * static_cast<double>(kRamp - 1 - i)) / (kRamp - 1)));
    }
    for (int i = kV5NFft - kLifter + 1; i < kV5NFft; ++i) wCep[static_cast<size_t>(i)] = 1.0;

    std::vector<float> hSm(static_cast<size_t>(kV5NBins) * static_cast<size_t>(frames), 0.0f);
    std::vector<double> col(kV5NBins), cep(kV5NFft), outRe(kV5NBins), outIm(kV5NBins), workRe(kV5NFft), workIm(kV5NFft);
    for (int t = 0; t < frames; ++t) {
        for (int b = 0; b < kV5NBins; ++b) col[static_cast<size_t>(b)] = static_cast<double>(hRaw[static_cast<size_t>(b) * frames + t]);
        irfft1024(col.data(), nullptr, cep.data(), workRe.data(), workIm.data());
        for (int i = 0; i < kV5NFft; ++i) cep[static_cast<size_t>(i)] *= wCep[static_cast<size_t>(i)];
        rfft1024(cep.data(), outRe.data(), outIm.data(), workRe.data(), workIm.data());
        for (int b = 0; b < kV5NBins; ++b) hSm[static_cast<size_t>(b) * frames + t] = static_cast<float>(outRe[static_cast<size_t>(b)]);
    }

    std::vector<float> hFlux(static_cast<size_t>(frames), 0.0f);
    if (frames >= 2) {
        const int bLo = std::max(1, static_cast<int>(std::ceil(300.0 / df)));
        const int bHi = std::min(kV5NBins - 1, static_cast<int>(std::floor(6000.0 / df)));
        const int nBand = std::max(1, bHi - bLo + 1);
        std::vector<double> dAdj(static_cast<size_t>(frames - 1), 0.0);
        for (int t = 0; t < frames - 1; ++t) {
            double sq = 0.0;
            for (int b = bLo; b <= bHi; ++b) {
                const double diff = static_cast<double>(hSm[static_cast<size_t>(b) * static_cast<size_t>(frames) + static_cast<size_t>(t + 1)]) -
                    static_cast<double>(hSm[static_cast<size_t>(b) * static_cast<size_t>(frames) + static_cast<size_t>(t)]);
                sq += diff * diff;
            }
            const double dVal = std::sqrt(sq / static_cast<double>(nBand));
            dAdj[static_cast<size_t>(t)] = dVal;
            const float dF = static_cast<float>(dVal);
            if (dF > hFlux[static_cast<size_t>(t)]) hFlux[static_cast<size_t>(t)] = dF;
            if (dF > hFlux[static_cast<size_t>(t + 1)]) hFlux[static_cast<size_t>(t + 1)] = dF;
        }
        if (frames >= 3) {
            constexpr double invSig2 = 1.0 / (kHighF0LogHEdgeSigma * kHighF0LogHEdgeSigma);
            std::vector<double> wL(static_cast<size_t>(frames), 0.0);
            std::vector<double> wR(static_cast<size_t>(frames), 0.0);
            for (int t = 0; t < frames - 1; ++t) {
                const double sim = std::exp(-(dAdj[static_cast<size_t>(t)] * dAdj[static_cast<size_t>(t)]) * invSig2);
                wR[static_cast<size_t>(t)] = 0.20 * sim;
                wL[static_cast<size_t>(t + 1)] = 0.20 * sim;
            }
            std::vector<float> out(static_cast<size_t>(kV5NBins) * static_cast<size_t>(frames), 0.0f);
            for (int b = 0; b < kV5NBins; ++b) {
                const size_t row = static_cast<size_t>(b) * static_cast<size_t>(frames);
                for (int t = 0; t < frames; ++t) {
                    const int tm = t > 0 ? t - 1 : 0;
                    const int tp = t + 1 < frames ? t + 1 : frames - 1;
                    const double wl = wL[static_cast<size_t>(t)];
                    const double wr = wR[static_cast<size_t>(t)];
                    const double wc = 1.0 - wl - wr;
                    out[row + static_cast<size_t>(t)] = static_cast<float>(
                        wl * static_cast<double>(hSm[row + static_cast<size_t>(tm)]) +
                        wc * static_cast<double>(hSm[row + static_cast<size_t>(t)]) +
                        wr * static_cast<double>(hSm[row + static_cast<size_t>(tp)])
                    );
                }
            }
            return DeconvTractLogH{std::move(out), std::move(hFlux)};
        }
    }
    return DeconvTractLogH{std::move(hSm), std::move(hFlux)};
}

std::vector<float> applySopranoFormantTuning24k(
    const std::vector<float>& logH,
    const float* f0Hz,
    const float* voiced,
    int T,
    int frames,
    const float* steadyW100 = nullptr
) {
    constexpr double df = static_cast<double>(kV5Sr) / static_cast<double>(kV5NFft);
    std::vector<float> out = logH;
    const int denom = std::max(frames - 1, 1);
    const int bLo = static_cast<int>(std::ceil(280.0 / df));
    const int bHi = static_cast<int>(std::floor(3800.0 / df));

    for (int t = 0; t < frames; ++t) {
        const int tIdx = clampI(roundHalfToEven((static_cast<double>(t) * (T - 1)) / denom), 0, T - 1);
        const double ft = static_cast<double>(f0Hz[tIdx]);
        if (!(voiced[tIdx] >= 0.25f) || !std::isfinite(ft) || ft <= 560.0) continue;
        const double sw = steadyW100 != nullptr ? static_cast<double>(steadyW100[static_cast<size_t>(t)]) : 1.0;
        const double u = clampD((ft - 560.0) / 280.0, 0.0, 1.0);
        const double tuneW = 0.5 * (1.0 - std::cos(kPi * u)) * sw;
        double hRef = -1e9;
        for (int b = bLo; b <= bHi; ++b) {
            const double v = static_cast<double>(out[static_cast<size_t>(b) * frames + t]);
            if (v > hRef) hRef = v;
        }
        const int f0Bin = clampI(roundHalfToEven(ft / df), 1, kV5NBins - 2);
        const double hAtF0 = static_cast<double>(out[static_cast<size_t>(f0Bin) * frames + t]);
        const double deficit = std::max(0.0, (hRef - 0.45) - hAtF0);
        const double boost = (deficit > 0.05 && tuneW > 1e-5) ? std::min(deficit, 2.3) * tuneW : 0.0;
        const double sig = std::max(130.0, 0.24 * ft);
        const double invSig2 = boost > 0.0 ? -0.5 / (sig * sig) : 0.0;
        const double sfW = clampD((ft - 820.0) / 500.0, 0.0, 1.0) * clampD((2300.0 - ft) / 700.0, 0.35, 1.0);
        const double whistleW = clampD((ft - 720.0) / 700.0, 0.0, 1.0) * sw;

        for (int b = 0; b < kV5NBins; ++b) {
            const double fb = static_cast<double>(b) * df;
            double delta = 0.0;
            if (boost > 0.0) delta += boost * std::exp((fb - ft) * (fb - ft) * invSig2);
            if (sfW > 0.0) {
                const double z = (fb - 3150.0) / 680.0;
                delta += 0.38 * sfW * std::exp(-0.5 * z * z);
            }
            if (whistleW > 1e-5 && fb > 4800.0) {
                delta -= 0.60 * whistleW * std::min((fb - 4800.0) / 4200.0, 1.8);
            }
            out[static_cast<size_t>(b) * frames + t] = static_cast<float>(
                static_cast<double>(out[static_cast<size_t>(b) * frames + t]) + delta
            );
        }
    }
    return out;
}

}  // namespace

void normalizeM33Flat(const float* phys, int frames, float* outNorm) {
    for (int i = 0; i < frames; ++i) {
        const size_t base = static_cast<size_t>(i) * 33;
        for (int j = 0; j < 33; ++j) {
            const double lo = static_cast<double>(kM33Min[j]);
            const double hi = static_cast<double>(kM33Max[j]);
            const double clipped = clampD(static_cast<double>(phys[base + j]), lo, hi);
            outNorm[base + j] = static_cast<float>(2.0 * (clipped - lo) / (hi - lo) - 1.0);
        }
    }
}

void denormalizeM33Flat(const float* norm, int frames, float* outPhys) {
    for (int i = 0; i < frames; ++i) {
        const size_t base = static_cast<size_t>(i) * 33;
        for (int j = 0; j < 33; ++j) {
            const double c = clampD(static_cast<double>(norm[base + j]), -1.0, 1.0);
            const double lo = static_cast<double>(kM33Min[j]);
            const double hi = static_cast<double>(kM33Max[j]);
            outPhys[base + j] = static_cast<float>(0.5 * (c + 1.0) * (hi - lo) + lo);
        }
    }
}

void rfft1024(const double* input, double* outRe513, double* outIm513, double* workRe1024, double* workIm1024) {
    std::memcpy(workRe1024, input, static_cast<size_t>(kV5NFft) * sizeof(double));
    std::fill(workIm1024, workIm1024 + kV5NFft, 0.0);
    fft1024InPlace(workRe1024, workIm1024, false);
    std::memcpy(outRe513, workRe1024, static_cast<size_t>(kV5NBins) * sizeof(double));
    std::memcpy(outIm513, workIm1024, static_cast<size_t>(kV5NBins) * sizeof(double));
}

void irfft1024(const double* inRe513, const double* inIm513OrNull, double* out1024, double* workRe1024, double* workIm1024) {
    workRe1024[0] = inRe513[0];
    workIm1024[0] = 0.0;
    for (int k = 1; k < kV5NFft / 2; ++k) {
        const double r = inRe513[k];
        const double im = inIm513OrNull != nullptr ? inIm513OrNull[k] : 0.0;
        workRe1024[k] = r;
        workIm1024[k] = im;
        workRe1024[kV5NFft - k] = r;
        workIm1024[kV5NFft - k] = -im;
    }
    workRe1024[kV5NFft / 2] = inRe513[kV5NFft / 2];
    workIm1024[kV5NFft / 2] = 0.0;
    fft1024InPlace(workRe1024, workIm1024, true);
    std::memcpy(out1024, workRe1024, static_cast<size_t>(kV5NFft) * sizeof(double));
}

V5NoisePack generateV5NoisePack(int frames50Hz, uint32_t seed) {
    uint32_t state = seed;
    auto nextUniform = [&state]() -> double {
        state += 0x6d2b79f5u;
        uint32_t t = (state ^ (state >> 15)) * (1u | state);
        t = (t + (t ^ (t >> 7)) * (61u | t)) ^ t;
        return static_cast<double>(t ^ (t >> 14)) / 4294967296.0;
    };
    bool hasSpare = false;
    double spare = 0.0;
    auto nextGaussian = [&]() -> double {
        if (hasSpare) {
            hasSpare = false;
            return spare;
        }
        const double u1 = std::max(nextUniform(), 1e-12);
        const double u2 = nextUniform();
        const double mag = std::sqrt(-2.0 * std::log(u1));
        const double theta = kTwoPi * u2;
        spare = mag * std::sin(theta);
        hasSpare = true;
        return mag * std::cos(theta);
    };

    V5NoisePack pack;
    const int nJit = std::max(1, frames50Hz * 2);
    pack.jitRand100Hz.resize(static_cast<size_t>(nJit));
    for (int i = 0; i < nJit; ++i) pack.jitRand100Hz[static_cast<size_t>(i)] = static_cast<float>(nextGaussian());

    pack.randTable.resize(4096);
    for (int i = 0; i < 4096; ++i) pack.randTable[static_cast<size_t>(i)] = static_cast<float>(nextUniform() * 2.0 - 1.0);

    const int nWbLen = std::max(0, frames50Hz * kV5HopCtrl);
    pack.nWb.resize(static_cast<size_t>(nWbLen));
    for (int i = 0; i < nWbLen; ++i) pack.nWb[static_cast<size_t>(i)] = static_cast<float>(nextGaussian());
    return pack;
}

std::vector<float> fillUnvoicedF0Smooth(const float* f0Hz, const float* voiced, int T, double f0Max) {
    std::vector<float> out(static_cast<size_t>(std::max(0, T)), 0.0f);
    if (T <= 0) return out;
    if (T == 1) {
        out[0] = voiced[0] > 0.5f ? static_cast<float>(clampD(f0Hz[0], kF0WideMin, f0Max)) : 120.0f;
        return out;
    }
    std::vector<float> f0Clip(static_cast<size_t>(T));
    std::vector<uint8_t> vMask(static_cast<size_t>(T), 0);
    int voicedCount = 0;
    for (int i = 0; i < T; ++i) {
        f0Clip[static_cast<size_t>(i)] = static_cast<float>(clampD(f0Hz[i], kF0WideMin, f0Max));
        if (voiced[i] > 0.5f) {
            vMask[static_cast<size_t>(i)] = 1;
            ++voicedCount;
        }
    }
    if (voicedCount == 0) {
        std::fill(out.begin(), out.end(), 120.0f);
        return out;
    }
    if (voicedCount == T) {
        return f0Clip;
    }

    std::vector<float> leftVal(static_cast<size_t>(T));
    std::vector<int> leftIdx(static_cast<size_t>(T));
    float lastVal = -1.0f;
    int lastIdx = -1;
    for (int i = 0; i < T; ++i) {
        if (vMask[static_cast<size_t>(i)]) {
            lastVal = f0Clip[static_cast<size_t>(i)];
            lastIdx = i;
        }
        leftVal[static_cast<size_t>(i)] = lastVal;
        leftIdx[static_cast<size_t>(i)] = lastIdx;
    }

    std::vector<float> rightVal(static_cast<size_t>(T));
    std::vector<int> rightIdx(static_cast<size_t>(T));
    float nextVal = -1.0f;
    int nextIdx = -1;
    for (int i = T - 1; i >= 0; --i) {
        if (vMask[static_cast<size_t>(i)]) {
            nextVal = f0Clip[static_cast<size_t>(i)];
            nextIdx = i;
        }
        rightVal[static_cast<size_t>(i)] = nextVal;
        rightIdx[static_cast<size_t>(i)] = nextIdx;
    }

    for (int i = 0; i < T; ++i) {
        const size_t idx = static_cast<size_t>(i);
        if (vMask[idx]) {
            out[idx] = f0Clip[idx];
        } else if (leftIdx[idx] >= 0 && rightIdx[idx] >= 0) {
            const double distL = static_cast<double>(i - leftIdx[idx]);
            const double distR = static_cast<double>(rightIdx[idx] - i);
            const double alpha = distL / (distL + distR + 1e-6);
            out[idx] = static_cast<float>(leftVal[idx] * (1.0 - alpha) + rightVal[idx] * alpha);
        } else if (leftIdx[idx] >= 0) {
            out[idx] = leftVal[idx];
        } else if (rightIdx[idx] >= 0) {
            out[idx] = rightVal[idx];
        } else {
            out[idx] = 120.0f;
        }
    }
    return out;
}

std::vector<float> synthesizeGlottisNsfV4_24k(
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    const V5NoisePack& noise,
    const V5NsfParams& params
) {
    const int sr = params.sr;
    const int hopCtrl = params.hopCtrl;
    if (T <= 0 || sr <= 0 || hopCtrl <= 0 || params.nHarmonics <= 0) return {};
    const int64_t totalSamples64 = static_cast<int64_t>(T) * static_cast<int64_t>(hopCtrl);
    if (totalSamples64 <= 0 || totalSamples64 > std::numeric_limits<int>::max() / 2) return {};
    const int L = static_cast<int>(totalSamples64);

    const std::vector<float> f0Filled = fillUnvoicedF0Smooth(f0Hz, voiced, T);
    std::vector<double> pr01(T), raRaw(T), fl01(T), dp01(T), skewM11(T), reg01(T), asp01(T), shim01(T);
    std::vector<double> creakRescue(T), vGate(T), f0Safe(T);

    for (int t = 0; t < T; ++t) {
        const size_t base = static_cast<size_t>(t) * 33;
        const double pr = clampD((m33Norm[base + 20] + 1.0) * 0.5, 0.0, 1.0);
        const double ra = clampD(m33Norm[base + 25], -1.0, 1.0);
        const double fl = clampD((m33Norm[base + 26] + 1.0) * 0.5, 0.0, 1.0);
        const double dp = clampD((m33Norm[base + 27] + 1.0) * 0.5, 0.0, 1.0);
        const double skew = clampD(m33Norm[base + 28], -1.0, 1.0);
        const double reg = clampD((m33Norm[base + 29] + 1.0) * 0.5, 0.0, 1.0);
        const double asp = clampD((m33Norm[base + 30] + 1.0) * 0.5, 0.0, 1.0);
        const double shim = clampD((m33Norm[base + 32] + 1.0) * 0.5, 0.0, 1.0);

        const double rescue = clampD((dp - 0.10) / 0.16, 0.0, 1.0)
            * clampD((ra - 0.10) / 0.18, 0.0, 1.0)
            * (pr > 0.08 ? 1.0 : 0.0);
        const double vIn = clampD(voiced[t], 0.0, 1.0);
        const double vEff = std::max(vIn, rescue);
        const double vg = clampD(vEff * clampD((ra + 0.25) / 1.25, 0.0, 1.0) * (pr > 0.02 ? 1.0 : 0.0), 0.0, 1.0);
        const double f0FryCap = clampD(58.0 - 20.0 * dp, 32.0, 62.0);
        const double f0Use = (vIn < 0.5 && rescue > 0.05 && f0Filled[static_cast<size_t>(t)] > 95.0f)
            ? f0FryCap
            : static_cast<double>(f0Filled[static_cast<size_t>(t)]);

        pr01[t] = pr;
        raRaw[t] = ra;
        fl01[t] = fl;
        dp01[t] = dp;
        skewM11[t] = skew;
        reg01[t] = reg;
        asp01[t] = asp;
        shim01[t] = shim;
        creakRescue[t] = rescue;
        vGate[t] = vg;
        f0Safe[t] = f0Use;
    }

    const std::vector<double> f0Up = interp1dAlignFalse(f0Safe.data(), T, L);
    const std::vector<double> vUp = interp1dAlignFalse(vGate.data(), T, L);
    const std::vector<double> prUp = interp1dAlignFalse(pr01.data(), T, L);
    const std::vector<double> flUp = interp1dAlignFalse(fl01.data(), T, L);
    const std::vector<double> dpUp = interp1dAlignFalse(dp01.data(), T, L);
    const std::vector<double> rescueUp = interp1dAlignFalse(creakRescue.data(), T, L);
    const std::vector<double> skewUp = interp1dAlignFalse(skewM11.data(), T, L);
    const std::vector<double> regUp = interp1dAlignFalse(reg01.data(), T, L);
    const std::vector<double> aspUp = interp1dAlignFalse(asp01.data(), T, L);
    const std::vector<double> shimUp = interp1dAlignFalse(shim01.data(), T, L);
    const int jitSrcLen = std::min(static_cast<int>(noise.jitRand100Hz.size()), std::max(1, 2 * T));
    const std::vector<double> jitUp = interp1dAlignFalse(noise.jitRand100Hz.data(), jitSrcLen, L);

    // Onset & rapid-articulation clarity window for >4.8 kHz excitation roll-off:
    // Delays air_roll by ~25-35 ms after 0->1 voicing onset and opens during fast oral releases,
    // while staying 1.0 (bit-identical) throughout steady sustained high-F0 vowels.
    std::vector<double> airSteady50(static_cast<size_t>(T), 1.0);
    int ageV50 = (T > 0 && clampD(voiced[0], 0.0, 1.0) >= 0.35) ? 999 : 0;
    for (int t = 0; t < T; ++t) {
        const double vIn = clampD(voiced[t], 0.0, 1.0);
        double onsetS = 1.0;
        if (vIn < 0.35) {
            ageV50 = 0;
            onsetS = 0.0;
        } else {
            onsetS = (ageV50 == 0) ? 0.0 : ((ageV50 == 1) ? 0.5 : 1.0);
            if (ageV50 < 999) ++ageV50;
        }
        double dPrev = 0.0;
        if (t > 0) {
            double sq = 0.0;
            const size_t b0 = static_cast<size_t>(t) * 33;
            const size_t bp = static_cast<size_t>(t - 1) * 33;
            for (int d = 0; d < 19; ++d) {
                const double diff = static_cast<double>(m33Norm[b0 + static_cast<size_t>(d)]) -
                    static_cast<double>(m33Norm[bp + static_cast<size_t>(d)]);
                sq += diff * diff;
            }
            dPrev = std::sqrt(sq / 19.0);
        }
        double dNext = 0.0;
        if (t + 1 < T) {
            double sq = 0.0;
            const size_t b0 = static_cast<size_t>(t) * 33;
            const size_t bn = static_cast<size_t>(t + 1) * 33;
            for (int d = 0; d < 19; ++d) {
                const double diff = static_cast<double>(m33Norm[bn + static_cast<size_t>(d)]) -
                    static_cast<double>(m33Norm[b0 + static_cast<size_t>(d)]);
                sq += diff * diff;
            }
            dNext = std::sqrt(sq / 19.0);
        }
        const double tVel = std::max(dPrev, dNext);
        const double tractS = 1.0 - clampD((tVel - 0.06) / 0.12, 0.0, 1.0);
        airSteady50[static_cast<size_t>(t)] = onsetS * tractS;
    }
    const std::vector<double> airSteadyUp = interp1dAlignFalse(airSteady50.data(), T, L);

    std::vector<double> f0Jit(L), cumCycles(L), s1(L), c1(L), tiltSlope(L);
    double phaseAcc = 0.0;
    const double invSr = 1.0 / static_cast<double>(sr);
    for (int i = 0; i < L; ++i) {
        const size_t idx = static_cast<size_t>(i);
        const double jClip = clampD(jitUp[idx], -2.0, 2.0);
        const double jitDepth = clampD(
            params.jitFl * clampD(flUp[idx] - 0.25, 0.0, 0.75) +
                params.jitDp * dpUp[idx] +
                params.jitRescue * rescueUp[idx],
            0.0,
            params.jitCap
        );
        const double f = clampD(f0Up[idx] * (1.0 + jitDepth * jClip), kF0WideMin, kF0WideMax);
        f0Jit[idx] = f;
        phaseAcc += f * invSr;
        cumCycles[idx] = phaseAcc;
        const double p1 = kTwoPi * (phaseAcc - std::floor(phaseAcc));
        s1[idx] = std::sin(p1);
        c1[idx] = std::cos(p1);
        const double aspTiltTerm = params.aspTiltInHarm ? (0.085 * aspUp[idx]) : 0.0;
        tiltSlope[idx] = clampD(0.042 + 0.080 * regUp[idx] + aspTiltTerm - 0.028 * skewUp[idx], 0.015, 0.24);
    }

    const int nHarm = params.nHarmonics;
    std::vector<double> taper(nHarm, 1.0);
    if (nHarm > 12) {
        for (int i = 0; i < 12; ++i) {
            taper[static_cast<size_t>(nHarm - 12 + i)] = 0.5 * (1.0 + std::cos((kPi * static_cast<double>(i)) / 11.0));
        }
    }
    std::vector<double> wModal(nHarm), wImp(nHarm);
    double sumM = 0.0, sumI = 0.0;
    for (int k = 0; k < nHarm; ++k) {
        wModal[k] = std::pow(static_cast<double>(k + 1), -0.85);
        wImp[k] = std::exp(-params.wImpDecay * static_cast<double>(k));
        sumM += wModal[k];
        sumI += wImp[k];
    }
    for (int k = 0; k < nHarm; ++k) {
        wModal[k] /= sumM;
        wImp[k] /= sumI;
    }

    std::vector<double> modalHarm(L, 0.0), impHarm(L, 0.0);
    const double nyqHi = 0.48 * static_cast<double>(sr);
    const double invNyqWidth = 1.0 / (0.04 * static_cast<double>(sr));

    for (int i = 0; i < L; ++i) {
        const size_t idx = static_cast<size_t>(i);
        if (vUp[idx] <= 0.0) continue;
        const double f = (std::isfinite(f0Jit[idx]) && f0Jit[idx] > 1e-3) ? f0Jit[idx] : 1e-3;
        const int kMax = std::min(nHarm, static_cast<int>(std::ceil(nyqHi / f)));
        if (kMax <= 0) continue;
        const double s1i = s1[idx];
        const double c1i = c1[idx];
        const double decay = std::exp(-tiltSlope[idx]);
        double sk = s1i;
        double ck = c1i;
        double tiltPow = 1.0;
        double mAcc = 0.0;
        double iAcc = 0.0;
        for (int kIdx = 0; kIdx < kMax; ++kIdx) {
            const int kNum = kIdx + 1;
            const double nyqRaw = (nyqHi - f * static_cast<double>(kNum)) * invNyqWidth;
            const double nyq = nyqRaw >= 1.0 ? 1.0 : (nyqRaw <= 0.0 ? 0.0 : nyqRaw);
            const double tap = taper[static_cast<size_t>(kIdx)];
            if (nyq > 0.0 && tap != 0.0) {
                const double tapNyq = tap * nyq;
                mAcc += wModal[static_cast<size_t>(kIdx)] * tiltPow * tapNyq * sk;
                iAcc += wImp[static_cast<size_t>(kIdx)] * tapNyq * ck;
            }
            if (kIdx + 1 < kMax) {
                const double nextSk = sk * c1i + ck * s1i;
                ck = ck * c1i - sk * s1i;
                sk = nextSk;
                tiltPow *= decay;
            }
        }
        modalHarm[idx] = mAcc;
        impHarm[idx] = iAcc;
    }

    std::vector<float> excHar(L);
    bool needHiCreak = false;
    const int randMask = std::max(0, static_cast<int>(noise.randTable.size()) - 1);

    for (int i = 0; i < L; ++i) {
        const size_t idx = static_cast<size_t>(i);
        const double f = f0Jit[idx];
        const double dp = dpUp[idx];
        const double creakAmt = clampD(
            dp * 1.15 + (clampD(78.0 - f, 0.0, 58.0) / 58.0) * 0.85 + rescueUp[idx] * 0.70,
            0.0,
            1.0
        );
        const double excCore = (1.0 - creakAmt) * modalHarm[idx] + creakAmt * (impHarm[idx] * 1.25);

        const double cyc = cumCycles[idx];
        const double pHalf = kTwoPi * (cyc * 0.5 - std::floor(cyc * 0.5));
        const double pThird = kTwoPi * (cyc / 3.0 - std::floor(cyc / 3.0));
        const double oddEvenMod = 1.0 - 0.80 * dp * (0.5 * (1.0 - std::cos(pHalf)));
        const double hiF0Gate = clampD(f - 160.0, 0.0, 140.0) / 140.0;
        const double triMod = 1.0 - 0.40 * dp * hiF0Gate * (0.5 * (1.0 - std::cos(pThird)));
        const double subWave = (0.75 * std::sin(pHalf) + 0.25 * std::sin(pThird)) * (0.14 * dp);

        const int cycleIdx = static_cast<int>(std::floor(cyc)) & randMask;
        const double rVal = static_cast<double>(noise.randTable[static_cast<size_t>(cycleIdx)]);
        const double shimMod = clampD(1.0 + 0.36 * shimUp[idx] * rVal, 0.35, 1.65);

        const double val = (excCore * oddEvenMod * triMod * shimMod + subWave) * vUp[idx] * (0.3 + 0.7 * prUp[idx]);
        excHar[idx] = static_cast<float>(val);

        if (!needHiCreak && regUp[idx] > 0.35 && dp > 0.30 && f > 180.0) {
            const double hg = clampD((regUp[idx] - 0.35) / 0.25, 0.0, 1.0)
                * clampD((dp - 0.30) / 0.40, 0.0, 1.0)
                * clampD((f - 180.0) / 80.0, 0.0, 1.0);
            if (hg > 1e-3) needHiCreak = true;
        }
    }

    if (needHiCreak) {
        double pulseAcc = 0.0;
        for (int i = 0; i < L; ++i) {
            const size_t idx = static_cast<size_t>(i);
            const double tSec = static_cast<double>(i) * invSr;
            const double pulseHz = 44.0 + 4.5 * std::sin(kTwoPi * 3.7 * tSec + 0.6) + 2.5 * std::sin(kTwoPi * 7.1 * tSec + 1.9);
            pulseAcc += pulseHz * invSr;
            const double hiCreakGate = clampD((regUp[idx] - 0.35) / 0.25, 0.0, 1.0)
                * clampD((dpUp[idx] - 0.30) / 0.40, 0.0, 1.0)
                * clampD((f0Jit[idx] - 180.0) / 80.0, 0.0, 1.0);
            if (hiCreakGate > 0.0) {
                const double pFrac = pulseAcc - std::floor(pulseAcc);
                const double pulseEnv = 0.20 + 0.80 * std::pow(0.5 * (1.0 + std::cos(kTwoPi * pFrac)), 2.4);
                excHar[idx] = static_cast<float>(
                    static_cast<double>(excHar[idx]) * ((1.0 - hiCreakGate) + hiCreakGate * pulseEnv * 1.35)
                );
            }
        }
    }

    for (int i = 0; i < L; ++i) {
        excHar[static_cast<size_t>(i)] = static_cast<float>(clampD(excHar[static_cast<size_t>(i)], -1.5, 1.5));
    }
    return excHar;
}

V5WidebandExc synthesizeWidebandGlottisExcV5_24k(
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    const V5NoisePack& noise,
    const V5NsfParams& params
) {
    const int sr = params.sr;
    const int hopCtrl = params.hopCtrl;
    V5WidebandExc result;
    if (T <= 0 || sr <= 0 || hopCtrl <= 0 || params.nHarmonics <= 0) return result;
    const int64_t totalSamples64 = static_cast<int64_t>(T) * static_cast<int64_t>(hopCtrl);
    if (totalSamples64 <= 0 || totalSamples64 > std::numeric_limits<int>::max() / 2) return result;
    const int L = static_cast<int>(totalSamples64);

    const std::vector<float> f0Filled = fillUnvoicedF0Smooth(f0Hz, voiced, T, kF0SynthMax);
    std::vector<double> pr01(T), fl01(T), dp01(T), skewM11(T), reg01(T), asp01(T), shim01(T);
    std::vector<double> creakRescue(T), vGate(T), vGateHi(T), f0Safe(T);

    const double caRange = static_cast<double>(kM33Max[23] - kM33Min[23]);
    const double aspRange = static_cast<double>(kM33Max[30] - kM33Min[30]);
    for (int t = 0; t < T; ++t) {
        const size_t base = static_cast<size_t>(t) * 33;
        const double pr = clampD((m33Norm[base + 20] + 1.0) * 0.5, 0.0, 1.0);
        const double ra = clampD(m33Norm[base + 25], -1.0, 1.0);
        const double fl = clampD((m33Norm[base + 26] + 1.0) * 0.5, 0.0, 1.0);
        const double dp = clampD((m33Norm[base + 27] + 1.0) * 0.5, 0.0, 1.0);
        const double skew = clampD(m33Norm[base + 28], -1.0, 1.0);
        const double reg = clampD((m33Norm[base + 29] + 1.0) * 0.5, 0.0, 1.0);
        const double asp = clampD((m33Norm[base + 30] + 1.0) * 0.5, 0.0, 1.0);
        const double shim = clampD((m33Norm[base + 32] + 1.0) * 0.5, 0.0, 1.0);

        const double rescue = clampD((dp - 0.10) / 0.16, 0.0, 1.0)
            * clampD((ra - 0.10) / 0.18, 0.0, 1.0)
            * (pr > 0.08 ? 1.0 : 0.0);
        const double vIn = clampD(voiced[t], 0.0, 1.0);
        const double vEff = std::max(vIn, rescue);
        const double raDrive = clampD((ra + 0.25) / 1.25, 0.0, 1.0);
        const double caPhys = (m33Norm[base + 23] + 1.0) * 0.5 * caRange + static_cast<double>(kM33Min[23]);
        const double aspPhys = asp * aspRange + static_cast<double>(kM33Min[30]);
        const double caBreath = clampD((caPhys - 0.045) / 0.025, 0.0, 1.0);
        const double expBreath = params.aspTiltInHarm
            ? clampD((aspPhys - 0.42) / 0.18, 0.0, 1.0) * caBreath
            : caBreath;
        const double hiRaU = clampD((f0Filled[static_cast<size_t>(t)] - kHighF0XoverLo) / (kHighF0XoverHi - kHighF0XoverLo), 0.0, 1.0);
        const double hiRaW = 0.5 * (1.0 - std::cos(kPi * hiRaU)) * (1.0 - expBreath);
        const double raDriveHi = (1.0 - hiRaW) * raDrive + hiRaW * std::max(raDrive, 0.85);

        const double prAct = pr > 0.02 ? 1.0 : 0.0;
        vGate[t] = clampD(vEff * raDrive * prAct, 0.0, 1.0);
        vGateHi[t] = clampD(vEff * raDriveHi * prAct, 0.0, 1.0);

        const double f0FryCap = clampD(58.0 - 20.0 * dp, 32.0, 62.0);
        f0Safe[t] = (vIn < 0.5 && rescue > 0.05 && f0Filled[static_cast<size_t>(t)] > 95.0f)
            ? f0FryCap
            : static_cast<double>(f0Filled[static_cast<size_t>(t)]);
        pr01[t] = pr;
        fl01[t] = fl;
        dp01[t] = dp;
        skewM11[t] = skew;
        reg01[t] = reg;
        asp01[t] = asp;
        shim01[t] = shim;
        creakRescue[t] = rescue;
    }

    const std::vector<double> f0Up = interp1dAlignFalse(f0Safe.data(), T, L);
    const std::vector<double> vUp = interp1dAlignFalse(vGate.data(), T, L);
    const std::vector<double> vUpHi = interp1dAlignFalse(vGateHi.data(), T, L);
    const std::vector<double> prUp = interp1dAlignFalse(pr01.data(), T, L);
    const std::vector<double> flUp = interp1dAlignFalse(fl01.data(), T, L);
    const std::vector<double> dpUp = interp1dAlignFalse(dp01.data(), T, L);
    const std::vector<double> rescueUp = interp1dAlignFalse(creakRescue.data(), T, L);
    const std::vector<double> skewUp = interp1dAlignFalse(skewM11.data(), T, L);
    const std::vector<double> regUp = interp1dAlignFalse(reg01.data(), T, L);
    const std::vector<double> aspUp = interp1dAlignFalse(asp01.data(), T, L);
    const std::vector<double> shimUp = interp1dAlignFalse(shim01.data(), T, L);
    const int jitSrcLen = std::min(static_cast<int>(noise.jitRand100Hz.size()), std::max(1, 2 * T));
    const std::vector<double> jitUp = interp1dAlignFalse(noise.jitRand100Hz.data(), jitSrcLen, L);

    // Onset & rapid-articulation clarity window for >4.8 kHz excitation roll-off:
    // Delays air_roll by ~25-35 ms after 0->1 voicing onset and opens during fast oral releases,
    // while staying 1.0 (bit-identical) throughout steady sustained high-F0 vowels.
    std::vector<double> airSteady50(static_cast<size_t>(T), 1.0);
    int ageV50 = (T > 0 && clampD(voiced[0], 0.0, 1.0) >= 0.35) ? 999 : 0;
    for (int t = 0; t < T; ++t) {
        const double vIn = clampD(voiced[t], 0.0, 1.0);
        double onsetS = 1.0;
        if (vIn < 0.35) {
            ageV50 = 0;
            onsetS = 0.0;
        } else {
            onsetS = (ageV50 == 0) ? 0.0 : ((ageV50 == 1) ? 0.5 : 1.0);
            if (ageV50 < 999) ++ageV50;
        }
        double dPrev = 0.0;
        if (t > 0) {
            double sq = 0.0;
            const size_t b0 = static_cast<size_t>(t) * 33;
            const size_t bp = static_cast<size_t>(t - 1) * 33;
            for (int d = 0; d < 19; ++d) {
                const double diff = static_cast<double>(m33Norm[b0 + static_cast<size_t>(d)]) -
                    static_cast<double>(m33Norm[bp + static_cast<size_t>(d)]);
                sq += diff * diff;
            }
            dPrev = std::sqrt(sq / 19.0);
        }
        double dNext = 0.0;
        if (t + 1 < T) {
            double sq = 0.0;
            const size_t b0 = static_cast<size_t>(t) * 33;
            const size_t bn = static_cast<size_t>(t + 1) * 33;
            for (int d = 0; d < 19; ++d) {
                const double diff = static_cast<double>(m33Norm[bn + static_cast<size_t>(d)]) -
                    static_cast<double>(m33Norm[b0 + static_cast<size_t>(d)]);
                sq += diff * diff;
            }
            dNext = std::sqrt(sq / 19.0);
        }
        const double tVel = std::max(dPrev, dNext);
        const double tractS = 1.0 - clampD((tVel - 0.06) / 0.12, 0.0, 1.0);
        airSteady50[static_cast<size_t>(t)] = onsetS * tractS;
    }
    const std::vector<double> airSteadyUp = interp1dAlignFalse(airSteady50.data(), T, L);

    std::vector<double> f0Jit(L), cumCycles(L), hiClean(L), s1(L), c1(L), tiltBase(L), tiltHi(L);
    double phaseAcc = 0.0;
    const double invSr = 1.0 / static_cast<double>(sr);
    for (int i = 0; i < L; ++i) {
        const size_t idx = static_cast<size_t>(i);
        const double hcU = clampD((f0Up[idx] - kHighF0XoverLo) / 360.0, 0.0, 1.0);
        const double hc = 0.5 * (1.0 - std::cos(kPi * hcU));
        hiClean[idx] = hc;
        const double jClip = clampD(jitUp[idx], -2.0, 2.0);
        const double jitDepth = clampD(
            (params.jitFl * clampD(flUp[idx] - 0.25, 0.0, 0.75) +
                params.jitDp * dpUp[idx] +
                params.jitRescue * rescueUp[idx]) *
                (1.0 - 0.92 * hc),
            0.0,
            params.jitCap
        );
        const double f = clampD(f0Up[idx] * (1.0 + jitDepth * jClip), kF0WideMin, kF0SynthMax);
        f0Jit[idx] = f;
        phaseAcc += f * invSr;
        cumCycles[idx] = phaseAcc;
        const double p1 = kTwoPi * (phaseAcc - std::floor(phaseAcc));
        s1[idx] = std::sin(p1);
        c1[idx] = std::cos(p1);
        const double aspTiltTerm = params.aspTiltInHarm ? (0.085 * aspUp[idx]) : 0.0;
        const double tb = clampD(0.042 + 0.080 * regUp[idx] + aspTiltTerm - 0.028 * skewUp[idx], 0.015, 0.24);
        tiltBase[idx] = tb;
        tiltHi[idx] = tb + 0.15 * clampD((f - 780.0) / 1400.0, 0.0, 1.0);
    }

    const int nHarm = params.nHarmonics;
    std::vector<double> taper(nHarm, 1.0);
    if (nHarm > 12) {
        for (int i = 0; i < 12; ++i) {
            taper[static_cast<size_t>(nHarm - 12 + i)] = 0.5 * (1.0 + std::cos((kPi * static_cast<double>(i)) / 11.0));
        }
    }
    std::vector<double> wModal(nHarm), wImp(nHarm);
    double sumM = 0.0, sumI = 0.0;
    for (int k = 0; k < nHarm; ++k) {
        wModal[k] = std::pow(static_cast<double>(k + 1), -0.85);
        wImp[k] = std::exp(-params.wImpDecay * static_cast<double>(k));
        sumM += wModal[k];
        sumI += wImp[k];
    }
    for (int k = 0; k < nHarm; ++k) {
        wModal[k] /= sumM;
        wImp[k] /= sumI;
    }

    const double nyqHi = 0.475 * static_cast<double>(sr);
    const double invNyqWidth = 1.0 / (0.045 * static_cast<double>(sr));
    result.excBase.assign(static_cast<size_t>(L), 0.0f);
    result.excHi.assign(static_cast<size_t>(L), 0.0f);
    const int randMask = std::max(0, static_cast<int>(noise.randTable.size()) - 1);
    double pulseAcc = 0.0;

    for (int i = 0; i < L; ++i) {
        const size_t idx = static_cast<size_t>(i);
        const double tSec = static_cast<double>(i) * invSr;
        const double pulseHz = 44.0 + 4.5 * std::sin(kTwoPi * 3.7 * tSec + 0.6) + 2.5 * std::sin(kTwoPi * 7.1 * tSec + 1.9);
        pulseAcc += pulseHz * invSr;
        if (vUp[idx] <= 0.0 && vUpHi[idx] <= 0.0) continue;
        const double f = (std::isfinite(f0Jit[idx]) && f0Jit[idx] > 1e-3) ? f0Jit[idx] : 1e-3;
        const int kMax = std::min(nHarm, static_cast<int>(std::ceil(nyqHi / f)));
        const double hc = hiClean[idx];
        const double hcAir = hc * airSteadyUp[idx];
        const double creakAmt = clampD(
            dpUp[idx] * 1.15 + (clampD(78.0 - f, 0.0, 58.0) / 58.0) * 0.85 + rescueUp[idx] * 0.70,
            0.0,
            1.0
        );
        const bool needImp = creakAmt > 1e-4;

        const double s1i = s1[idx];
        const double c1i = c1[idx];
        const double decayBase = std::exp(-tiltBase[idx]);
        const double decayHi = std::exp(-tiltHi[idx]);
        double sk = s1i;
        double ck = c1i;
        double tPowB = 1.0;
        double tPowH = 1.0;
        double mBase = 0.0;
        double mHi = 0.0;
        double imp = 0.0;

        for (int k = 0; k < kMax; ++k) {
            const double freq = f * static_cast<double>(k + 1);
            const double nyq = clampD((nyqHi - freq) * invNyqWidth, 0.0, 1.0);
            if (nyq > 0.0) {
                const double tp = taper[static_cast<size_t>(k)];
                if (tp != 0.0) {
                    const double common = sk * nyq * wModal[static_cast<size_t>(k)] * tp;
                    mBase += common * tPowB;
                    const double airRoll = (freq > 4800.0 && hcAir > 0.0)
                        ? std::exp(-0.55 * hcAir * std::min((freq - 4800.0) / 3600.0, 2.2))
                        : 1.0;
                    mHi += common * tPowH * airRoll;
                    if (needImp) imp += ck * nyq * wImp[static_cast<size_t>(k)] * tp;
                }
            }
            if (k + 1 < kMax) {
                const double skN = sk * c1i + ck * s1i;
                ck = ck * c1i - sk * s1i;
                sk = skN;
                tPowB *= decayBase;
                tPowH *= decayHi;
            }
        }

        const double coreBase = (1.0 - creakAmt) * mBase + creakAmt * (imp * 1.25);
        const double coreHi = (1.0 - creakAmt) * mHi + creakAmt * (imp * 1.25);

        const double cc = cumCycles[idx];
        const double pHalf = kTwoPi * (cc * 0.5 - std::floor(cc * 0.5));
        const double pThird = kTwoPi * (cc / 3.0 - std::floor(cc / 3.0));
        const double dp = dpUp[idx];
        const double hiF0Gate = clampD(f - 160.0, 0.0, 140.0) / 140.0;
        const double oddEvenBase = 1.0 - 0.80 * dp * (0.5 * (1.0 - std::cos(pHalf)));
        const double triBase = 1.0 - 0.40 * dp * hiF0Gate * (0.5 * (1.0 - std::cos(pThird)));
        const double subBase = (0.75 * std::sin(pHalf) + 0.25 * std::sin(pThird)) * (0.14 * dp);

        const int cycIdx = static_cast<int>(std::floor(cc)) & randMask;
        const double rVal = static_cast<double>(noise.randTable[static_cast<size_t>(cycIdx)]);
        const double shimBase = clampD(1.0 + 0.36 * shimUp[idx] * rVal, 0.35, 1.65);

        const double creakKeep = clampD((dp - 0.20) / 0.25, 0.0, 1.0);
        const double purityGate = 1.0 - hc * (1.0 - creakKeep);
        const double shimHi = clampD(1.0 + 0.36 * (shimUp[idx] * (0.08 + 0.92 * purityGate)) * rVal, 0.35, 1.65);
        const double dpHi = dp * purityGate;
        const double oddEvenHi = 1.0 - 0.80 * dpHi * (0.5 * (1.0 - std::cos(pHalf)));
        const double triHi = 1.0 - 0.40 * dpHi * hiF0Gate * (0.5 * (1.0 - std::cos(pThird)));
        const double subHi = (0.75 * std::sin(pHalf) + 0.25 * std::sin(pThird)) * (0.14 * dpHi);

        const double prScale = 0.3 + 0.7 * prUp[idx];
        double eb = (coreBase * oddEvenBase * triBase * shimBase + subBase) * vUp[idx] * prScale;
        double eh = (coreHi * oddEvenHi * triHi * shimHi + subHi) * vUpHi[idx] * prScale;

        const double hiCreakGate = clampD((regUp[idx] - 0.35) / 0.25, 0.0, 1.0)
            * clampD((dp - 0.30) / 0.40, 0.0, 1.0)
            * clampD((f - 180.0) / 80.0, 0.0, 1.0);
        if (hiCreakGate > 1e-3) {
            const double pf = pulseAcc - std::floor(pulseAcc);
            const double pEnv = 0.20 + 0.80 * std::pow(0.5 * (1.0 + std::cos(kTwoPi * pf)), 2.4);
            const double mul = 1.0 - hiCreakGate + hiCreakGate * (pEnv * 1.35);
            eb *= mul;
            eh *= mul;
        }

        result.excBase[idx] = static_cast<float>(clampD(eb, -1.5, 1.5));
        result.excHi[idx] = static_cast<float>(clampD(eh, -1.5, 1.5));
    }
    return result;
}

V5ExcitationStft computeExcitationStft100Hz(const float* wav24k, int L) {
    V5ExcitationStft stft;
    if (L <= 0 || wav24k == nullptr) return stft;
    constexpr int pad = kV5NFft / 2;  // 512
    std::vector<double> padded(static_cast<size_t>(L + 2 * pad), 0.0);
    if (L > pad) {
        for (int i = 0; i < pad; ++i) padded[static_cast<size_t>(i)] = static_cast<double>(wav24k[pad - i]);
        for (int i = 0; i < L; ++i) padded[static_cast<size_t>(pad + i)] = static_cast<double>(wav24k[i]);
        for (int i = 0; i < pad; ++i) padded[static_cast<size_t>(pad + L + i)] = static_cast<double>(wav24k[L - 2 - i]);
    } else {
        for (int i = 0; i < L; ++i) padded[static_cast<size_t>(pad + i)] = static_cast<double>(wav24k[i]);
    }

    const int frames = (static_cast<int>(padded.size()) - kV5NFft) / kV5HopStft + 1;
    stft.frames = frames;
    stft.excLogMag.resize(static_cast<size_t>(kV5NBins) * static_cast<size_t>(frames));
    stft.excUCos.resize(static_cast<size_t>(kV5NBins) * static_cast<size_t>(frames));
    stft.excUSin.resize(static_cast<size_t>(kV5NBins) * static_cast<size_t>(frames));

    const auto& hann = fftTables().hannPeriodic;
    std::vector<double> frameBuf(kV5NFft), specRe(kV5NBins), specIm(kV5NBins), workRe(kV5NFft), workIm(kV5NFft);
    for (int t = 0; t < frames; ++t) {
        const int start = t * kV5HopStft;
        for (int i = 0; i < kV5NFft; ++i) {
            frameBuf[static_cast<size_t>(i)] = padded[static_cast<size_t>(start + i)] * hann[static_cast<size_t>(i)];
        }
        rfft1024(frameBuf.data(), specRe.data(), specIm.data(), workRe.data(), workIm.data());
        for (int k = 0; k < kV5NBins; ++k) {
            const double re = specRe[static_cast<size_t>(k)];
            const double im = specIm[static_cast<size_t>(k)];
            const double mag = std::sqrt(re * re + im * im + 1e-7);
            const size_t idx = static_cast<size_t>(k) * static_cast<size_t>(frames) + static_cast<size_t>(t);
            stft.excLogMag[idx] = static_cast<float>(std::log(std::max(mag, 1e-5)));
            stft.excUCos[idx] = static_cast<float>(re / mag);
            stft.excUSin[idx] = static_cast<float>(im / mag);
        }
    }
    return stft;
}

std::vector<float> istft100HzCenter(const double* specRe, const double* specIm, int frames, int outLen) {
    if (frames <= 0 || outLen <= 0 || specRe == nullptr || specIm == nullptr) return {};
    constexpr int pad = kV5NFft / 2;
    const int64_t totalLen64 = static_cast<int64_t>(frames - 1) * kV5HopStft + kV5NFft;
    if (totalLen64 <= 0 || static_cast<int64_t>(pad) + outLen > totalLen64 ||
        totalLen64 > std::numeric_limits<int>::max() / 2) {
        return {};
    }
    const int totalLen = static_cast<int>(totalLen64);
    std::vector<double> y(static_cast<size_t>(totalLen), 0.0);
    std::vector<double> winSq(static_cast<size_t>(totalLen), 0.0);
    std::vector<double> inRe(kV5NBins), inIm(kV5NBins), frameOut(kV5NFft), workRe(kV5NFft), workIm(kV5NFft);
    const auto& tbl = fftTables();

    for (int t = 0; t < frames; ++t) {
        for (int k = 0; k < kV5NBins; ++k) {
            const size_t idx = static_cast<size_t>(k) * static_cast<size_t>(frames) + static_cast<size_t>(t);
            inRe[static_cast<size_t>(k)] = specRe[idx];
            inIm[static_cast<size_t>(k)] = specIm[idx];
        }
        irfft1024(inRe.data(), inIm.data(), frameOut.data(), workRe.data(), workIm.data());
        const int start = t * kV5HopStft;
        for (int i = 0; i < kV5NFft; ++i) {
            const size_t pos = static_cast<size_t>(start + i);
            y[pos] += frameOut[static_cast<size_t>(i)] * tbl.hannPeriodic[static_cast<size_t>(i)];
            winSq[pos] += tbl.hannSq[static_cast<size_t>(i)];
        }
    }

    std::vector<float> out(static_cast<size_t>(outLen));
    for (int i = 0; i < outLen; ++i) {
        const size_t pos = static_cast<size_t>(pad + i);
        out[static_cast<size_t>(i)] = static_cast<float>(y[pos] / std::max(winSq[pos], 1e-8));
    }
    return out;
}

std::vector<float> warpLogMagVtln2d(const float* lm, int frames, const double* alphaT, int lifter) {
    std::vector<float> out(lm, lm + static_cast<size_t>(kV5NBins) * static_cast<size_t>(frames));
    std::vector<double> col(kV5NBins), env(kV5NBins), cep(kV5NFft), envRe(kV5NBins), envIm(kV5NBins), workRe(kV5NFft), workIm(kV5NFft);
    constexpr int maxBin = kV5NBins - 1;

    for (int t = 0; t < frames; ++t) {
        const double a = alphaT[t];
        if (!std::isfinite(a) || a <= 0.0 || std::abs(a - 1.0) < 1e-4) continue;
        for (int k = 0; k < kV5NBins; ++k) {
            col[static_cast<size_t>(k)] = static_cast<double>(lm[static_cast<size_t>(k) * frames + t]);
        }
        const double* srcForWarp = col.data();
        if (lifter > 0) {
            irfft1024(col.data(), nullptr, cep.data(), workRe.data(), workIm.data());
            for (int k = lifter; k <= kV5NFft - lifter; ++k) cep[static_cast<size_t>(k)] = 0.0;
            rfft1024(cep.data(), envRe.data(), envIm.data(), workRe.data(), workIm.data());
            for (int k = 0; k < kV5NBins; ++k) env[static_cast<size_t>(k)] = envRe[static_cast<size_t>(k)];
            srcForWarp = env.data();
        }
        const double invA = 1.0 / a;
        for (int k = 0; k < kV5NBins; ++k) {
            const double sk = clampD(static_cast<double>(k) * invA, 0.0, static_cast<double>(maxBin));
            const int k0 = static_cast<int>(std::floor(sk));
            const int k1 = k0 < maxBin ? k0 + 1 : maxBin;
            const double w = sk - static_cast<double>(k0);
            const double warped = srcForWarp[k0] * (1.0 - w) + srcForWarp[k1] * w;
            out[static_cast<size_t>(k) * frames + t] = static_cast<float>(
                lifter > 0 ? (col[static_cast<size_t>(k)] - env[static_cast<size_t>(k)]) + warped : warped
            );
        }
    }
    return out;
}

std::vector<float> tdMinphaseFirNoiseFilter(
    const float* noiseLogMag,
    int frames,
    const float* nWb,
    int nWbLen,
    const V5NsfParams& params,
    double lmMax,
    double expMax
) {
    const int nFr = frames - 1;
    const int hop = params.hopStft;
    const int firLen = params.firLen;
    const int tail = params.firTail;
    if (noiseLogMag == nullptr || nWb == nullptr || nFr <= 0 || hop < 2 || firLen < 1 || tail < 2 ||
        tail > firLen || firLen + hop > kV5NFft) {
        return {};
    }
    const int64_t l64 = static_cast<int64_t>(nFr) * static_cast<int64_t>(hop);
    if (l64 <= 0 || l64 > std::numeric_limits<int>::max() / 2) return {};
    const int L = static_cast<int>(l64);

    std::vector<double> hSpecRe(static_cast<size_t>(frames) * kV5NBins);
    std::vector<double> hSpecIm(static_cast<size_t>(frames) * kV5NBins);

    std::vector<double> taper(static_cast<size_t>(tail), 1.0);
    for (int i = 0; i < tail; ++i) {
        taper[static_cast<size_t>(i)] = 0.5 * (1.0 + std::cos((kPi * static_cast<double>(i)) / static_cast<double>(tail - 1)));
    }

    const auto& mpWeights = fftTables().mpWeights;
    std::vector<double> lmCol(kV5NBins), ceps(kV5NFft), specMinRe(kV5NBins), specMinIm(kV5NBins);
    std::vector<double> hMinRe(kV5NBins), hMinIm(kV5NBins), hFull(kV5NFft), hFir(kV5NFft), workRe(kV5NFft), workIm(kV5NFft);

    for (int t = 0; t < frames; ++t) {
        for (int k = 0; k < kV5NBins; ++k) {
            lmCol[static_cast<size_t>(k)] = clampD(static_cast<double>(noiseLogMag[static_cast<size_t>(k) * frames + t]), -11.5, lmMax);
        }
        irfft1024(lmCol.data(), nullptr, ceps.data(), workRe.data(), workIm.data());
        for (int i = 0; i < kV5NFft; ++i) ceps[static_cast<size_t>(i)] *= mpWeights[static_cast<size_t>(i)];
        rfft1024(ceps.data(), specMinRe.data(), specMinIm.data(), workRe.data(), workIm.data());
        for (int k = 0; k < kV5NBins; ++k) {
            const double mag = std::exp(clampD(specMinRe[static_cast<size_t>(k)], -12.0, expMax));
            const double ang = specMinIm[static_cast<size_t>(k)];
            hMinRe[static_cast<size_t>(k)] = mag * std::cos(ang);
            hMinIm[static_cast<size_t>(k)] = mag * std::sin(ang);
        }
        irfft1024(hMinRe.data(), hMinIm.data(), hFull.data(), workRe.data(), workIm.data());
        std::fill(hFir.begin(), hFir.end(), 0.0);
        for (int i = 0; i < firLen; ++i) hFir[static_cast<size_t>(i)] = hFull[static_cast<size_t>(i)];
        const int tailStart = firLen - tail;
        for (int i = 0; i < tail; ++i) hFir[static_cast<size_t>(tailStart + i)] *= taper[static_cast<size_t>(i)];
        rfft1024(hFir.data(), specMinRe.data(), specMinIm.data(), workRe.data(), workIm.data());
        const size_t dst = static_cast<size_t>(t) * kV5NBins;
        for (int k = 0; k < kV5NBins; ++k) {
            hSpecRe[dst + static_cast<size_t>(k)] = specMinRe[static_cast<size_t>(k)];
            hSpecIm[dst + static_cast<size_t>(k)] = specMinIm[static_cast<size_t>(k)];
        }
    }

    const int padRight = kV5NFft - hop - firLen;
    if (padRight < 0) return {};
    std::vector<double> nPad(static_cast<size_t>(firLen + L + padRight), 0.0);
    const int copyN = std::min(L, nWbLen);
    for (int i = 0; i < copyN; ++i) {
        nPad[static_cast<size_t>(firLen + i)] = static_cast<double>(nWb[i]);
    }

    std::vector<double> fade(static_cast<size_t>(hop));
    for (int i = 0; i < hop; ++i) {
        fade[static_cast<size_t>(i)] = 0.5 * (1.0 - std::cos((kPi * static_cast<double>(i)) / static_cast<double>(hop - 1)));
    }

    std::vector<float> wavNoi(static_cast<size_t>(L), 0.0f);
    std::vector<double> nBlk(kV5NFft), nSpecRe(kV5NBins), nSpecIm(kV5NBins);
    constexpr int halfN = kV5NFft / 2;

    for (int m = 0; m < nFr; ++m) {
        const int start = m * hop;
        for (int i = 0; i < kV5NFft; ++i) nBlk[static_cast<size_t>(i)] = nPad[static_cast<size_t>(start + i)];
        rfft1024(nBlk.data(), nSpecRe.data(), nSpecIm.data(), workRe.data(), workIm.data());

        const size_t h0 = static_cast<size_t>(m) * kV5NBins;
        const size_t h1 = static_cast<size_t>(m + 1) * kV5NBins;

        workRe[0] = nSpecRe[0] * hSpecRe[h0];
        workIm[0] = nSpecRe[0] * hSpecRe[h1];
        workRe[halfN] = nSpecRe[halfN] * hSpecRe[h0 + halfN];
        workIm[halfN] = nSpecRe[halfN] * hSpecRe[h1 + halfN];

        for (int k = 1; k < halfN; ++k) {
            const double nr = nSpecRe[static_cast<size_t>(k)];
            const double ni = nSpecIm[static_cast<size_t>(k)];
            const double h0r = hSpecRe[h0 + static_cast<size_t>(k)];
            const double h0i = hSpecIm[h0 + static_cast<size_t>(k)];
            const double ar = nr * h0r - ni * h0i;
            const double ai = nr * h0i + ni * h0r;

            const double h1r = hSpecRe[h1 + static_cast<size_t>(k)];
            const double h1i = hSpecIm[h1 + static_cast<size_t>(k)];
            const double br = nr * h1r - ni * h1i;
            const double bi = nr * h1i + ni * h1r;

            workRe[static_cast<size_t>(k)] = ar - bi;
            workIm[static_cast<size_t>(k)] = ai + br;
            const int conjIdx = kV5NFft - k;
            workRe[static_cast<size_t>(conjIdx)] = ar + bi;
            workIm[static_cast<size_t>(conjIdx)] = br - ai;
        }

        fft1024InPlace(workRe.data(), workIm.data(), true);

        for (int i = 0; i < hop; ++i) {
            const double w = fade[static_cast<size_t>(i)];
            wavNoi[static_cast<size_t>(start + i)] = static_cast<float>(
                workRe[static_cast<size_t>(firLen + i)] * (1.0 - w) +
                workIm[static_cast<size_t>(firLen + i)] * w
            );
        }
    }
    return wavNoi;
}

void applyV5AerodynamicSilenceGate24k(std::vector<float>& wav24k, const float* m33Norm, const float* voiced, int T) {
    const int L = static_cast<int>(wav24k.size());
    if (T <= 0 || L <= 0) return;

    std::vector<float> active50(static_cast<size_t>(T));
    bool anyBelow = false;
    for (int t = 0; t < T; ++t) {
        const double prPa = (static_cast<double>(m33Norm[static_cast<size_t>(t) * 33 + 20]) + 1.0) * 0.5 * 1600.0;
        const double act = std::max(
            clampD((prPa - 5.0) / 55.0, 0.0, 1.0),
            clampD(static_cast<double>(voiced[t]) / 0.35, 0.0, 1.0)
        );
        active50[static_cast<size_t>(t)] = static_cast<float>(act);
        if (act < 0.999) anyBelow = true;
    }

    if (anyBelow) {
        std::vector<float> rep(static_cast<size_t>(L), 0.0f);
        for (int t = 0; t < T; ++t) {
            const float val = active50[static_cast<size_t>(t)];
            const int start = t * kV5HopCtrl;
            if (start >= L) break;
            const int end = std::min(L, start + kV5HopCtrl);
            std::fill(rep.begin() + start, rep.begin() + end, val);
        }

        constexpr int padDil = 120;
        constexpr int winDil = 2 * padDil + 1;
        std::vector<float> dilated(static_cast<size_t>(L), 0.0f);
        std::vector<int> dequeIdx(static_cast<size_t>(L + 2 * padDil), 0);
        int head = 0;
        int tail = 0;
        auto valAt = [&](int pos) -> float {
            return rep[static_cast<size_t>(clampI(pos, 0, L - 1))];
        };
        const int total = L + 2 * padDil;
        for (int p = 0; p < total; ++p) {
            const int samplePos = p - padDil;
            const float v = valAt(samplePos);
            while (tail > head && valAt(dequeIdx[static_cast<size_t>(tail - 1)] - padDil) <= v) {
                --tail;
            }
            dequeIdx[static_cast<size_t>(tail++)] = p;
            const int minP = p - winDil + 1;
            while (dequeIdx[static_cast<size_t>(head)] < minP) {
                ++head;
            }
            if (p >= winDil - 1) {
                dilated[static_cast<size_t>(p - (winDil - 1))] = valAt(dequeIdx[static_cast<size_t>(head)] - padDil);
            }
        }

        if (L >= 432) {
            constexpr int leftPad = 216;
            constexpr int winLen = 432;
            std::vector<float> padded(static_cast<size_t>(L + winLen - 1), dilated.back());
            std::fill(padded.begin(), padded.begin() + leftPad, dilated.front());
            std::copy(dilated.begin(), dilated.end(), padded.begin() + leftPad);

            std::vector<double> prefix(padded.size() + 1, 0.0);
            for (size_t i = 0; i < padded.size(); ++i) {
                prefix[i + 1] = prefix[i] + static_cast<double>(padded[i]);
            }

            const auto& gateKernel = fftTables().hannGate432;
            for (int i = 0; i < L; ++i) {
                const double winSum = prefix[static_cast<size_t>(i + winLen)] - prefix[static_cast<size_t>(i)];
                double g = 0.0;
                if (winSum <= 0.0) {
                    g = 0.0;
                } else if (winSum >= static_cast<double>(winLen) - 1e-9 &&
                           padded[static_cast<size_t>(i)] == 1.0f &&
                           padded[static_cast<size_t>(i + winLen - 1)] == 1.0f) {
                    g = 1.0;
                } else {
                    double acc = 0.0;
                    for (int k = 0; k < winLen; ++k) {
                        acc += static_cast<double>(padded[static_cast<size_t>(i + k)]) * gateKernel[static_cast<size_t>(k)];
                    }
                    g = acc;
                }
                wav24k[static_cast<size_t>(i)] = static_cast<float>(static_cast<double>(wav24k[static_cast<size_t>(i)]) * g);
            }
        } else {
            for (int i = 0; i < L; ++i) {
                wav24k[static_cast<size_t>(i)] *= dilated[static_cast<size_t>(i)];
            }
        }
    }

    for (int i = 0; i < L; ++i) {
        wav24k[static_cast<size_t>(i)] = static_cast<float>(clampD(wav24k[static_cast<size_t>(i)], -1.0, 1.0));
    }
}

std::vector<float> applyMidHighF0HarmonicValleyGuard24k(
    const float* lmV5,
    const float* excLogMag,
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    int frames,
    const V5NsfParams& params
) {
    const size_t total = static_cast<size_t>(kV5NBins) * static_cast<size_t>(std::max(0, frames));
    std::vector<float> out(lmV5, lmV5 + total);
    const double valleyGuardScale = clampD(params.valleyGuardScale, 0.0, 2.0);
    if (frames <= 0 || T <= 0 || valleyGuardScale <= 1e-4) return out;

    bool anyCandidate = false;
    for (int t = 0; t < T; ++t) {
        if (voiced[t] > 0.35f && static_cast<double>(f0Hz[t]) > kMidHighValleyGuardLo) {
            anyCandidate = true;
            break;
        }
    }
    if (!anyCandidate) return out;

    std::vector<double> fSafe(T), vClip(T), asp50(T), dp50(T);
    for (int t = 0; t < T; ++t) {
        fSafe[t] = f0Hz[t] > 1.0f ? static_cast<double>(f0Hz[t]) : 0.0;
        vClip[t] = clampD(voiced[t], 0.0, 1.0);
        asp50[t] = 0.5 * (clampD(m33Norm[static_cast<size_t>(t) * 33 + 30], -1.0, 1.0) + 1.0);
        dp50[t] = 0.5 * (clampD(m33Norm[static_cast<size_t>(t) * 33 + 27], -1.0, 1.0) + 1.0);
    }
    const std::vector<double> f0100 = interp1dAlignFalse(fSafe.data(), T, frames);
    const std::vector<double> v100 = interp1dAlignFalse(vClip.data(), T, frames);
    const std::vector<double> asp100 = interp1dAlignFalse(asp50.data(), T, frames);
    const std::vector<double> dp100 = interp1dAlignFalse(dp50.data(), T, frames);

    std::vector<double> wFrame(static_cast<size_t>(frames), 0.0);
    constexpr double spanHz = kMidHighValleyGuardHi - kMidHighValleyGuardLo > 1.0
        ? kMidHighValleyGuardHi - kMidHighValleyGuardLo
        : 1.0;
    bool anyActive = false;
    for (int f = 0; f < frames; ++f) {
        const size_t idx = static_cast<size_t>(f);
        const double uF0 = clampD((f0100[idx] - kMidHighValleyGuardLo) / spanHz, 0.0, 1.0);
        const double wF0 = 0.5 * (1.0 - std::cos(kPi * uF0));
        const double wV = clampD((v100[idx] - 0.35) / 0.35, 0.0, 1.0);
        const double dpClean = clampD((0.25 - dp100[idx]) / 0.15, 0.0, 1.0);
        const double wClean = params.aspTiltInHarm
            ? (clampD((0.32 - asp100[idx]) / 0.16, 0.0, 1.0) * dpClean)
            : dpClean;
        const double wf = wF0 * wV * wClean;
        wFrame[idx] = wf;
        if (wf > 1e-4) anyActive = true;
    }
    if (!anyActive) return out;

    constexpr double df = static_cast<double>(kV5Sr) / static_cast<double>(kV5NFft);
    std::array<double, kV5NBins> fWeight{};
    for (int k = 0; k < kV5NBins; ++k) {
        fWeight[static_cast<size_t>(k)] = clampD((static_cast<double>(k) * df - 550.0) / 450.0, 0.0, 1.0);
    }

    constexpr int rad = kMidHighValleyGuardRad;
    for (int f = 0; f < frames; ++f) {
        const double wf = wFrame[static_cast<size_t>(f)];
        if (wf <= 1e-4) continue;
        for (int k = 0; k < kV5NBins; ++k) {
            const double fw = fWeight[static_cast<size_t>(k)];
            if (fw <= 0.0) continue;
            const int j0 = k > rad ? k - rad : 0;
            const int j1 = k + rad < kV5NBins ? k + rad : kV5NBins - 1;
            double peak = static_cast<double>(excLogMag[static_cast<size_t>(j0) * frames + f]);
            for (int j = j0 + 1; j <= j1; ++j) {
                const double val = static_cast<double>(excLogMag[static_cast<size_t>(j) * frames + f]);
                if (val > peak) peak = val;
            }
            const size_t idx = static_cast<size_t>(k) * static_cast<size_t>(frames) + static_cast<size_t>(f);
            const double drop = peak - static_cast<double>(excLogMag[idx]);
            if (drop > 1.8) {
                const double valleyW = clampD((drop - 1.8) / 2.2, 0.0, 1.0);
                out[idx] = static_cast<float>(
                    static_cast<double>(lmV5[idx]) - (kMidHighValleyGuardMaxAtten * valleyGuardScale) * valleyW * fw * wf
                );
            }
        }
    }
    return out;
}

void buildLowCreakProbeInputs(
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    std::vector<float>& outProbeM33Norm,
    std::vector<float>& outProbeF0
) {
    std::vector<float> phys(static_cast<size_t>(T) * 33);
    denormalizeM33Flat(m33Norm, T, phys.data());
    outProbeF0.resize(static_cast<size_t>(T));
    for (int t = 0; t < T; ++t) {
        const bool isLow = voiced[t] > 0.15f && f0Hz[t] > 1.0f && static_cast<double>(f0Hz[t]) < kLowF0TimbreHi;
        if (isLow) {
            const size_t base = static_cast<size_t>(t) * 33;
            phys[base + 27] = 0.0f;
            if (phys[base + 25] < 0.85f) phys[base + 25] = 0.85f;
            outProbeF0[static_cast<size_t>(t)] = static_cast<float>(kLowF0ProbeHz);
        } else {
            outProbeF0[static_cast<size_t>(t)] = std::min(f0Hz[t], static_cast<float>(kHighF0XoverLo));
        }
    }
    outProbeM33Norm.resize(static_cast<size_t>(T) * 33);
    normalizeM33Flat(phys.data(), T, outProbeM33Norm.data());
}

std::vector<float> applyLowF0SpeakerEnvelopeAnchor(
    const float* lmV5,
    const float* lmProbe,
    const float* f0Hz,
    const float* voiced,
    int T,
    int frames
) {
    const size_t total = static_cast<size_t>(kV5NBins) * static_cast<size_t>(frames);
    std::vector<float> out(lmV5, lmV5 + total);
    if (T <= 0 || frames <= 0) return out;

    const std::vector<float> envCur = smoothTractEnv2d(lmV5, frames, 22);
    const std::vector<float> envRef = smoothTractEnv2d(lmProbe, frames, 22);
    constexpr double df = static_cast<double>(kV5Sr) / static_cast<double>(kV5NFft);

    std::vector<double> fSafe(T), vClip(T);
    for (int t = 0; t < T; ++t) {
        fSafe[t] = f0Hz[t] > 1.0f ? static_cast<double>(f0Hz[t]) : kLowF0TimbreHi;
        vClip[t] = clampD(voiced[t], 0.0, 1.0);
    }
    const std::vector<double> f0100 = interp1dAlignFalse(fSafe.data(), T, frames);
    const std::vector<double> v100 = interp1dAlignFalse(vClip.data(), T, frames);

    std::vector<int> midBins;
    std::array<double, kV5NBins> fWeight{};
    for (int k = 0; k < kV5NBins; ++k) {
        const double fk = static_cast<double>(k) * df;
        if (fk >= 700.0 && fk <= 4500.0) midBins.push_back(k);
        fWeight[static_cast<size_t>(k)] = clampD((fk - 650.0) / 550.0, 0.0, 1.0);
    }

    for (int t = 0; t < frames; ++t) {
        const double u = clampD((kLowF0TimbreHi - f0100[static_cast<size_t>(t)]) / 25.0, 0.0, 1.0);
        const double loW = 0.5 * (1.0 - std::cos(kPi * u)) * v100[static_cast<size_t>(t)] * 0.78;
        if (loW <= 1e-5) continue;
        double sumMid = 0.0;
        for (int mb : midBins) {
            const size_t idx = static_cast<size_t>(mb) * static_cast<size_t>(frames) + static_cast<size_t>(t);
            sumMid += static_cast<double>(envRef[idx]) - static_cast<double>(envCur[idx]);
        }
        const double meanMid = !midBins.empty() ? sumMid / static_cast<double>(midBins.size()) : 0.0;
        for (int k = 0; k < kV5NBins; ++k) {
            const double fw = fWeight[static_cast<size_t>(k)];
            if (fw <= 0.0) continue;
            const size_t idx = static_cast<size_t>(k) * static_cast<size_t>(frames) + static_cast<size_t>(t);
            const double delta = clampD((static_cast<double>(envRef[idx]) - static_cast<double>(envCur[idx])) - meanMid, -1.6, 1.6);
            out[idx] = static_cast<float>(static_cast<double>(lmV5[idx]) + loW * fw * delta);
        }
    }
    return out;
}

std::vector<float> buildHighF0ModalProbeM33Norm(
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    const V5NsfParams& params
) {
    std::vector<float> phys(static_cast<size_t>(T) * 33);
    denormalizeM33Flat(m33Norm, T, phys.data());
    const std::vector<float> f0Fill = fillUnvoicedF0Smooth(f0Hz, voiced, T, kF0SynthMax);
    for (int t = 0; t < T; ++t) {
        const double u = clampD((static_cast<double>(f0Fill[static_cast<size_t>(t)]) - 540.0) / 160.0, 0.0, 1.0);
        const double pW = 0.5 * (1.0 - std::cos(kPi * u));
        const size_t base = static_cast<size_t>(t) * 33;
        const double asp = static_cast<double>(phys[base + 30]);
        const double ca = static_cast<double>(phys[base + 23]);
        const double caBreath = clampD((ca - 0.045) / 0.025, 0.0, 1.0);
        const double expBreath = params.aspTiltInHarm
            ? (clampD((asp - 0.42) / 0.18, 0.0, 1.0) * caBreath)
            : caBreath;
        const double pw = pW * clampD(voiced[t], 0.0, 1.0) * (1.0 - expBreath);
        if (pw <= 1e-4) continue;
        phys[base + 25] = static_cast<float>((1.0 - pw) * phys[base + 25] + pw * std::max(static_cast<double>(phys[base + 25]), 0.90));
        phys[base + 23] = static_cast<float>((1.0 - pw) * phys[base + 23] + pw * std::min(static_cast<double>(phys[base + 23]), 0.022));
        phys[base + 29] = static_cast<float>((1.0 - pw) * phys[base + 29] + pw * std::min(static_cast<double>(phys[base + 29]), 0.08));
        if (params.aspTiltInHarm) {
            phys[base + 30] = static_cast<float>((1.0 - pw) * phys[base + 30] + pw * std::min(static_cast<double>(phys[base + 30]), 0.032));
        }
        phys[base + 26] = static_cast<float>((1.0 - pw) * phys[base + 26] + pw * std::min(static_cast<double>(phys[base + 26]), 10.0));
        phys[base + 32] = static_cast<float>((1.0 - pw) * phys[base + 32] + pw * std::min(static_cast<double>(phys[base + 32]), 4.0));
    }
    std::vector<float> outNorm(static_cast<size_t>(T) * 33);
    normalizeM33Flat(phys.data(), T, outNorm.data());
    return outNorm;
}

HighF0ConsonantGates computeHighF0ConsonantGates100Hz(
    const float* hFlux100,
    const float* nlmPOut,
    const double* v100,
    int frames
) {
    HighF0ConsonantGates out;
    if (frames <= 0 || hFlux100 == nullptr || nlmPOut == nullptr || v100 == nullptr) return out;
    out.consProt.assign(static_cast<size_t>(frames), 0.0f);
    out.steadyW.assign(static_cast<size_t>(frames), 0.0f);

    std::vector<double> onsetProt(static_cast<size_t>(frames), 0.0);
    std::vector<double> onsetSteady(static_cast<size_t>(frames), 1.0);
    int age = v100[0] >= 0.35 ? 999 : 0;
    for (int f = 0; f < frames; ++f) {
        const size_t fi = static_cast<size_t>(f);
        if (v100[fi] < 0.35) {
            age = 0;
            onsetProt[fi] = 1.0;
            onsetSteady[fi] = 0.0;
        } else {
            const double uP = clampD((static_cast<double>(age) - 1.0) / 3.5, 0.0, 1.0);
            onsetProt[fi] = 0.5 * (1.0 + std::cos(kPi * uP));
            const double uS = clampD((static_cast<double>(age) - 1.0) / 3.0, 0.0, 1.0);
            onsetSteady[fi] = 0.5 * (1.0 - std::cos(kPi * uS));
            if (age < 999) ++age;
        }
    }

    constexpr double df = static_cast<double>(kV5Sr) / static_cast<double>(kV5NFft);
    const int bLo = std::max(1, static_cast<int>(std::ceil(2500.0 / df)));
    const int bHi = std::min(kV5NBins - 1, static_cast<int>(std::floor(9000.0 / df)));
    const int nHf = std::max(1, bHi - bLo + 1);

    for (int f = 0; f < frames; ++f) {
        const size_t fi = static_cast<size_t>(f);
        double fLoc = static_cast<double>(hFlux100[fi]);
        if (f > 0) {
            const double lVal = 0.75 * static_cast<double>(hFlux100[static_cast<size_t>(f - 1)]);
            if (lVal > fLoc) fLoc = lVal;
        }
        if (f + 1 < frames) {
            const double rVal = 0.75 * static_cast<double>(hFlux100[static_cast<size_t>(f + 1)]);
            if (rVal > fLoc) fLoc = rVal;
        }
        const double fluxProt = clampD((fLoc - kHighF0ConsonantFluxLo) / kHighF0ConsonantFluxSpan, 0.0, 1.0);

        double hfMax = -1e9;
        for (int b = bLo; b <= bHi; ++b) {
            const double v = static_cast<double>(nlmPOut[static_cast<size_t>(b) * static_cast<size_t>(frames) + fi]);
            if (v > hfMax) hfMax = v;
        }
        double expSum = 0.0;
        for (int b = bLo; b <= bHi; ++b) {
            const double v = static_cast<double>(nlmPOut[static_cast<size_t>(b) * static_cast<size_t>(frames) + fi]);
            expSum += std::exp(2.0 * (v - hfMax));
        }
        const double hfLogRms = hfMax + 0.5 * std::log(expSum / static_cast<double>(nHf) + 1e-12);
        const double turbProt = clampD((hfLogRms - kHighF0ConsonantTurbLo) / kHighF0ConsonantTurbSpan, 0.0, 1.0);

        const double oralEvent = std::max(fluxProt, turbProt);
        out.consProt[fi] = static_cast<float>(std::max(onsetProt[fi], oralEvent));
        out.steadyW[fi] = static_cast<float>(onsetSteady[fi] * (1.0 - oralEvent));
    }
    return out;
}

std::vector<float> synthesizeTract2VoxV5Post(
    const float* m33Norm,
    const float* voiced,
    const float* f0HzOrNull,
    int T,
    const V5ExcitationStft& excStft,
    const float* logMag,
    const float* deltaCos,
    const float* deltaSin,
    const float* freeCos,
    const float* freeSin,
    const float* noiseLogMag,
    const float* nWb,
    int nWbLen,
    const V5NsfParams& params
) {
    const int F = excStft.frames;
    if (T <= 0 || F < 2 || params.hopCtrl <= 0 || params.hopStft < 2) return {};
    const int64_t l64 = static_cast<int64_t>(T) * static_cast<int64_t>(params.hopCtrl);
    if (l64 <= 0 || l64 > std::numeric_limits<int>::max() / 2 ||
        static_cast<int64_t>(F - 1) * static_cast<int64_t>(params.hopStft) < l64) {
        return {};
    }
    const int L = static_cast<int>(l64);

    const size_t totalBins = static_cast<size_t>(kV5NBins) * static_cast<size_t>(F);
    std::vector<float> lmVec(logMag, logMag + totalBins);
    std::vector<float> nlmVec(noiseLogMag, noiseLogMag + totalBins);

    const double lhVtlnScale = clampD(params.runtimeLhVtlnScale, 0.0, 2.0);
    bool needVtln = false;
    if (lhVtlnScale > 1e-4) {
        for (int t = 0; t < T; ++t) {
            if (std::abs(m33Norm[static_cast<size_t>(t) * 33 + 19]) > 0.15f) {
                needVtln = true;
                break;
            }
        }
    }
    if (needVtln && T >= 1) {
        std::vector<double> alphaT(static_cast<size_t>(F), 1.0);
        const int denom = std::max(F - 1, 1);
        for (int f = 0; f < F; ++f) {
            const int tIdx = clampI(roundHalfToEven((static_cast<double>(f) * (T - 1)) / denom), 0, T - 1);
            const double lh = static_cast<double>(m33Norm[static_cast<size_t>(tIdx) * 33 + 19]);
            const double mag = clampD((std::abs(lh) - 0.15) / 0.85, 0.0, 1.0);
            const double lhEff = (lh >= 0.0 ? 1.0 : -1.0) * mag;
            alphaT[static_cast<size_t>(f)] = std::exp((0.22 * lhVtlnScale) * lhEff);
        }
        lmVec = warpLogMagVtln2d(lmVec.data(), F, alphaT.data(), 22);
        nlmVec = warpLogMagVtln2d(nlmVec.data(), F, alphaT.data(), 0);
    }

    if (f0HzOrNull != nullptr) {
        lmVec = applyMidHighF0HarmonicValleyGuard24k(lmVec.data(), excStft.excLogMag.data(), m33Norm, f0HzOrNull, voiced, T, F, params);
    }
    nlmVec = applyV5NoiseSpikeGuard24k(nlmVec.data(), m33Norm, voiced, T, F);

    std::vector<double> specRe(totalBins), specIm(totalBins);
    for (size_t idx = 0; idx < totalBins; ++idx) {
        const double dUCos = static_cast<double>(deltaCos[idx]);
        const double dUSin = static_cast<double>(deltaSin[idx]);
        const double ec = static_cast<double>(excStft.excUCos[idx]);
        const double es = static_cast<double>(excStft.excUSin[idx]);
        const double rotCos = ec * dUCos - es * dUSin;
        const double rotSin = es * dUCos + ec * dUSin;
        const double outCos = rotCos + static_cast<double>(freeCos[idx]);
        const double outSin = rotSin + static_cast<double>(freeSin[idx]);
        const double outNorm = std::sqrt(outCos * outCos + outSin * outSin + 1e-7);
        const double mag = std::exp(static_cast<double>(lmVec[idx]));
        specRe[idx] = mag * (outCos / outNorm);
        specIm[idx] = mag * (outSin / outNorm);
    }

    const std::vector<float> wavHar = istft100HzCenter(specRe.data(), specIm.data(), F, L);
    const std::vector<float> wavNoi = tdMinphaseFirNoiseFilter(nlmVec.data(), F, nWb, nWbLen, params);

    std::vector<float> wav24k(static_cast<size_t>(L), 0.0f);
    for (int i = 0; i < L; ++i) {
        const double h = i < static_cast<int>(wavHar.size()) ? static_cast<double>(wavHar[static_cast<size_t>(i)]) : 0.0;
        const double n = i < static_cast<int>(wavNoi.size()) ? static_cast<double>(wavNoi[static_cast<size_t>(i)]) : 0.0;
        wav24k[static_cast<size_t>(i)] = static_cast<float>(h + n);
    }
    applyV5AerodynamicSilenceGate24k(wav24k, m33Norm, voiced, T);
    return wav24k;
}

std::vector<float> synthesizeTract2VoxV5WidePost(
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    const V5ExcitationStft& excStft,
    const float* logMag,
    const float* deltaCos,
    const float* deltaSin,
    const float* freeCos,
    const float* freeSin,
    const float* noiseLogMag,
    const float* excHi,
    int excHiLen,
    const float* probeLm,
    const float* probeElm,
    const float* probeNlm,
    const float* nWb,
    int nWbLen,
    const V5NsfParams& params,
    const float* lowCreakProbeLmOrNull
) {
    const int F = excStft.frames;
    if (T <= 0 || F < 2 || params.hopCtrl <= 0 || params.hopStft < 2) return {};
    const int64_t l64 = static_cast<int64_t>(T) * static_cast<int64_t>(params.hopCtrl);
    if (l64 <= 0 || l64 > std::numeric_limits<int>::max() / 2 ||
        static_cast<int64_t>(F - 1) * static_cast<int64_t>(params.hopStft) < l64) {
        return {};
    }
    const int L = static_cast<int>(l64);

    const size_t totalBins = static_cast<size_t>(kV5NBins) * static_cast<size_t>(F);
    std::vector<float> lmV5 = lowCreakProbeLmOrNull != nullptr
        ? applyLowF0SpeakerEnvelopeAnchor(logMag, lowCreakProbeLmOrNull, f0Hz, voiced, T, F)
        : std::vector<float>(logMag, logMag + totalBins);
    std::vector<float> nlmOut(noiseLogMag, noiseLogMag + totalBins);

    const double lhVtlnScale = clampD(params.runtimeLhVtlnScale, 0.0, 2.0);
    std::vector<double> alphaT;
    bool hasAlphaT = false;
    bool needVtln = false;
    if (lhVtlnScale > 1e-4) {
        for (int t = 0; t < T; ++t) {
            if (std::abs(m33Norm[static_cast<size_t>(t) * 33 + 19]) > 0.15f) {
                needVtln = true;
                break;
            }
        }
    }
    if (needVtln && T >= 1) {
        alphaT.resize(static_cast<size_t>(F), 1.0);
        const int denom = std::max(F - 1, 1);
        bool anyWarp = false;
        for (int f = 0; f < F; ++f) {
            const int tIdx = clampI(roundHalfToEven((static_cast<double>(f) * (T - 1)) / denom), 0, T - 1);
            const double lh = static_cast<double>(m33Norm[static_cast<size_t>(tIdx) * 33 + 19]);
            const double mag = clampD((std::abs(lh) - 0.15) / 0.85, 0.0, 1.0);
            const double a = std::exp((0.22 * lhVtlnScale) * (lh >= 0.0 ? 1.0 : -1.0) * mag);
            alphaT[static_cast<size_t>(f)] = a;
            if (std::abs(a - 1.0) > 1e-4) anyWarp = true;
        }
        if (anyWarp) {
            lmV5 = warpLogMagVtln2d(lmV5.data(), F, alphaT.data(), 22);
            nlmOut = warpLogMagVtln2d(nlmOut.data(), F, alphaT.data(), 0);
            hasAlphaT = true;
        }
    }

    lmV5 = applyMidHighF0HarmonicValleyGuard24k(lmV5.data(), excStft.excLogMag.data(), m33Norm, f0Hz, voiced, T, F, params);

    std::vector<double> specRe(totalBins), specIm(totalBins);
    for (size_t idx = 0; idx < totalBins; ++idx) {
        const double ec = static_cast<double>(excStft.excUCos[idx]);
        const double es = static_cast<double>(excStft.excUSin[idx]);
        const double dUCos = static_cast<double>(deltaCos[idx]);
        const double dUSin = static_cast<double>(deltaSin[idx]);
        const double rotCos = ec * dUCos - es * dUSin;
        const double rotSin = es * dUCos + ec * dUSin;
        const double outCos = rotCos + static_cast<double>(freeCos[idx]);
        const double outSin = rotSin + static_cast<double>(freeSin[idx]);
        const double outNorm = std::sqrt(outCos * outCos + outSin * outSin + 1e-7);
        const double mag = std::exp(static_cast<double>(lmV5[idx]));
        specRe[idx] = mag * (outCos / outNorm);
        specIm[idx] = mag * (outSin / outNorm);
    }
    const std::vector<float> wavHarV5 = istft100HzCenter(specRe.data(), specIm.data(), F, L);

    const auto deconv = extractDeconvTractLogH24k(probeLm, probeElm, F, kHighF0ProbeHz);
    std::vector<float> logH = deconv.logH;
    const std::vector<float>& hFlux100 = deconv.hFlux;
    std::vector<float> nlmProbeOut(probeNlm, probeNlm + totalBins);
    if (hasAlphaT) {
        logH = warpLogMagVtln2d(logH.data(), F, alphaT.data(), 0);
        nlmProbeOut = warpLogMagVtln2d(nlmProbeOut.data(), F, alphaT.data(), 0);
    }
    std::vector<double> vClip(T);
    for (int t = 0; t < T; ++t) vClip[t] = clampD(voiced[t], 0.0, 1.0);
    const std::vector<double> v100 = interp1dAlignFalse(vClip.data(), T, F);
    const auto consGates = computeHighF0ConsonantGates100Hz(hFlux100.data(), nlmProbeOut.data(), v100.data(), F);
    logH = applySopranoFormantTuning24k(logH, f0Hz, voiced, T, F, consGates.steadyW.data());
    std::vector<float> wavHarHi = tdMinphaseFirNoiseFilter(logH.data(), F, excHi, excHiLen, params, 4.2, 5.0);
    if (static_cast<int>(wavHarV5.size()) < L || static_cast<int>(wavHarHi.size()) < L) {
        return {};
    }

    std::vector<double> rmsRef100(static_cast<size_t>(F), 0.0);
    constexpr double parsevalDen = static_cast<double>(kV5NFft) * 384.0;
    for (int f = 0; f < F; ++f) {
        double s = 0.0;
        for (int b = 0; b < kV5NBins; ++b) {
            const double w = (b == 0 || b == kV5NBins - 1) ? 1.0 : 2.0;
            const double lm = clampD(static_cast<double>(probeLm[static_cast<size_t>(b) * F + f]), -11.5, 4.5);
            s += w * std::exp(2.0 * lm);
        }
        rmsRef100[static_cast<size_t>(f)] = std::sqrt(s / parsevalDen + 1e-10);
    }
    std::vector<double> rmsRef50(T), rmsV5_50(T), rmsHi50(T), ratios;
    for (int t = 0; t < T; ++t) {
        double rSum = 0.0;
        int rCnt = 0;
        for (int j = 2 * t; j < std::min(F, 2 * t + 3); ++j) {
            rSum += rmsRef100[static_cast<size_t>(j)];
            ++rCnt;
        }
        rmsRef50[t] = rCnt > 0 ? rSum / static_cast<double>(rCnt) : 1e-5;
        double sqV5 = 0.0, sqHi = 0.0;
        const int s0 = t * params.hopCtrl;
        for (int i = 0; i < params.hopCtrl; ++i) {
            const double a = static_cast<double>(wavHarV5[static_cast<size_t>(s0 + i)]);
            const double b = static_cast<double>(wavHarHi[static_cast<size_t>(s0 + i)]);
            sqV5 += a * a;
            sqHi += b * b;
        }
        rmsV5_50[t] = std::sqrt(sqV5 / static_cast<double>(params.hopCtrl) + 1e-10);
        rmsHi50[t] = std::sqrt(sqHi / static_cast<double>(params.hopCtrl) + 1e-10);
        if (voiced[t] > 0.4f && f0Hz[t] >= 420.0f && f0Hz[t] <= 680.0f && rmsRef50[t] > 1e-3 && rmsV5_50[t] > 1e-3) {
            ratios.push_back(rmsV5_50[t] / rmsRef50[t]);
        }
    }
    if (ratios.size() >= 3) {
        std::sort(ratios.begin(), ratios.end());
        const size_t nRat = ratios.size();
        const double med = (nRat % 2 == 1)
            ? ratios[nRat / 2]
            : 0.5 * (ratios[nRat / 2 - 1] + ratios[nRat / 2]);
        const double anchor = clampD(med, 0.55, 2.20);
        for (int t = 0; t < T; ++t) rmsRef50[t] *= anchor;
    }
    std::vector<double> rawGain50(T), smoothGain50(T);
    for (int t = 0; t < T; ++t) {
        const double g = (voiced[t] > 0.25f && rmsHi50[t] > 1e-3) ? rmsRef50[t] / std::max(rmsHi50[t], 1e-3) : 1.0;
        rawGain50[t] = clampD(g, 0.45, 2.80);
    }
    // Edge-aware voiced-interior gain smoothing (1:1 mirror of Python):
    // never bleeds across unvoiced->voiced boundaries or stop release energy steps.
    if (T >= 3) {
        constexpr double k5[5] = {0.1, 0.2, 0.4, 0.2, 0.1};
        std::vector<double> logRef(T);
        for (int t = 0; t < T; ++t) logRef[t] = std::log(std::max(rmsRef50[t], 1e-4));
        constexpr double invGs2 = 1.0 / (kHighF0GainStepSigma * kHighF0GainStepSigma);
        for (int t = 0; t < T; ++t) {
            if (voiced[t] <= 0.25f) {
                smoothGain50[t] = rawGain50[t];
                continue;
            }
            double acc = 0.0;
            double wSum = 0.0;
            const double lr0 = logRef[t];
            for (int d = -2; d <= 2; ++d) {
                const int idx = t + d;
                if (idx < 0 || idx >= T) continue;
                const int step = d > 0 ? 1 : -1;
                bool crossed = false;
                for (int j = t; j != idx;) {
                    j += step;
                    if (voiced[j] <= 0.25f) {
                        crossed = true;
                        break;
                    }
                }
                if (crossed) continue;
                const double dl = logRef[idx] - lr0;
                const double wE = k5[d + 2] * std::exp(-(dl * dl) * invGs2);
                acc += rawGain50[idx] * wE;
                wSum += wE;
            }
            smoothGain50[t] = wSum > 1e-6 ? acc / wSum : rawGain50[t];
        }
    } else {
        smoothGain50 = rawGain50;
    }
    const std::vector<double> gain24k = interp1dAlignFalse(smoothGain50.data(), T, L);
    for (int i = 0; i < L; ++i) {
        wavHarHi[static_cast<size_t>(i)] = static_cast<float>(static_cast<double>(wavHarHi[static_cast<size_t>(i)]) * gain24k[static_cast<size_t>(i)]);
    }

    const std::vector<float> f0Fill = fillUnvoicedF0Smooth(f0Hz, voiced, T, kF0SynthMax);
    std::vector<double> w50(T);
    for (int t = 0; t < T; ++t) {
        const double u = clampD((static_cast<double>(f0Fill[static_cast<size_t>(t)]) - kHighF0XoverLo) / (kHighF0XoverHi - kHighF0XoverLo), 0.0, 1.0);
        w50[t] = 0.5 * (1.0 - std::cos(kPi * u));
    }
    const std::vector<double> w24k = interp1dAlignFalse(w50.data(), T, L);

    std::vector<float> wavHarHiAligned = wavHarHi;
    std::vector<int> xIdx;
    int iPos = 0;
    while (iPos < L) {
        if (w24k[static_cast<size_t>(iPos)] <= 1e-5) {
            ++iPos;
            continue;
        }
        const int sI = iPos;
        while (iPos < L && w24k[static_cast<size_t>(iPos)] > 1e-5) ++iPos;
        const int eI = iPos;
        xIdx.clear();
        for (int idx = std::max(12, sI); idx < std::min(L - 12, eI); ++idx) {
            if (w24k[static_cast<size_t>(idx)] > 0.05 && w24k[static_cast<size_t>(idx)] < 0.95) {
                xIdx.push_back(idx);
            }
        }
        int bestLag = 0;
        if (xIdx.size() >= 48) {
            double normA = 0.0;
            for (int idx : xIdx) {
                const double a = static_cast<double>(wavHarV5[static_cast<size_t>(idx)]);
                normA += a * a;
            }
            normA = std::sqrt(normA) + 1e-9;
            double bestC = -2.0;
            for (int lag = -10; lag <= 10; ++lag) {
                double dot = 0.0;
                double normB = 0.0;
                for (int idx : xIdx) {
                    const double b = static_cast<double>(wavHarHi[static_cast<size_t>(idx + lag)]);
                    dot += static_cast<double>(wavHarV5[static_cast<size_t>(idx)]) * b;
                    normB += b * b;
                }
                const double cval = dot / (normA * (std::sqrt(normB) + 1e-9));
                if (cval > bestC) {
                    bestC = cval;
                    bestLag = lag;
                }
            }
        }
        if (bestLag != 0) {
            for (int idx = sI; idx < eI; ++idx) {
                wavHarHiAligned[static_cast<size_t>(idx)] = wavHarHi[static_cast<size_t>(clampI(idx + bestLag, 0, L - 1))];
            }
        }
    }

    const std::vector<double> w100 = interp1dAlignFalse(w50.data(), T, F);
    std::vector<double> expBreath50(T);
    const double caRange = static_cast<double>(kM33Max[23] - kM33Min[23]);
    const double aspRange = static_cast<double>(kM33Max[30] - kM33Min[30]);
    for (int t = 0; t < T; ++t) {
        const size_t base = static_cast<size_t>(t) * 33;
        const double aspPhys = (static_cast<double>(m33Norm[base + 30]) + 1.0) * 0.5 * aspRange + static_cast<double>(kM33Min[30]);
        const double caPhys = (static_cast<double>(m33Norm[base + 23]) + 1.0) * 0.5 * caRange + static_cast<double>(kM33Min[23]);
        const double legacyBreath = clampD((aspPhys - 0.42) / 0.18, 0.0, 1.0) * clampD((caPhys - 0.045) / 0.025, 0.0, 1.0);
        expBreath50[t] = params.aspTiltInHarm
            ? legacyBreath
            : std::max(legacyBreath, clampD((aspPhys - 0.25) / 0.25, 0.0, 1.0));
    }
    const std::vector<double> f0100 = interp1dAlignFalse(f0Fill.data(), T, F);
    const std::vector<double> expBreath100 = interp1dAlignFalse(expBreath50.data(), T, F);

    std::vector<float> nlmClean(totalBins);
    constexpr double df = static_cast<double>(kV5Sr) / static_cast<double>(kV5NFft);
    for (int f = 0; f < F; ++f) {
        const size_t fi = static_cast<size_t>(f);
        const double bn = w100[fi];
        const double cleanGate = w100[fi] * v100[fi] * (1.0 - expBreath100[fi]);
        const double ft = f0100[fi];
        const double hiDepth = clampD((ft - kHighF0XoverLo) / 780.0, 0.0, 1.0);
        const double baseAtten = 1.35 + 0.80 * hiDepth;
        const double subDen = std::max(0.18 * ft, 80.0);
        const double cp = static_cast<double>(consGates.consProt[fi]);
        for (int b = 0; b < kV5NBins; ++b) {
            const size_t idx = static_cast<size_t>(b) * static_cast<size_t>(F) + fi;
            const double fb = static_cast<double>(b) * df;
            const double subMask = clampD((0.92 * ft - fb) / subDen, 0.0, 1.0);
            const double hfRel = clampD((fb - kHighF0NoiseHfReleaseLoHz) / kHighF0NoiseHfReleaseSpanHz, 0.0, 1.0);
            const double hfKeep = 1.0 - kHighF0NoiseHfReleaseMax * cp * hfRel;
            const double npClean = static_cast<double>(nlmProbeOut[idx]) - cleanGate * (baseAtten * hfKeep + 1.20 * subMask);
            nlmClean[idx] = static_cast<float>((1.0 - bn) * static_cast<double>(nlmOut[idx]) + bn * npClean);
        }
    }

    nlmClean = applyV5NoiseSpikeGuard24k(nlmClean.data(), m33Norm, voiced, T, F);

    const std::vector<float> wavNoi = tdMinphaseFirNoiseFilter(nlmClean.data(), F, nWb, nWbLen, params);
    if (static_cast<int>(wavNoi.size()) < L) return {};
    const std::vector<double> v24k = interp1dAlignFalse(vClip.data(), T, L);

    std::vector<float> wav24k(static_cast<size_t>(L), 0.0f);
    for (int i = 0; i < L; ++i) {
        const size_t idx = static_cast<size_t>(i);
        const double w = w24k[idx];
        const double har = (1.0 - w) * static_cast<double>(wavHarV5[idx]) + w * static_cast<double>(wavHarHiAligned[idx]);
        const double noiScale = 1.0 - (w * v24k[idx]) * (1.0 - std::min(gain24k[idx], 1.0));
        wav24k[idx] = static_cast<float>(har + static_cast<double>(wavNoi[idx]) * noiScale);
    }

    applyV5AerodynamicSilenceGate24k(wav24k, m33Norm, voiced, T);
    return wav24k;
}

std::vector<float> applyV5NoiseSpikeGuard24k(
    const float* nlmV5,
    const float* m33Norm,
    const float* voiced,
    int T,
    int frames
) {
    const size_t total = static_cast<size_t>(kV5NBins) * static_cast<size_t>(std::max(0, frames));
    if (nlmV5 == nullptr || total == 0) return {};
    std::vector<float> origVec(nlmV5, nlmV5 + total);
    if (m33Norm == nullptr || voiced == nullptr || T <= 0 || frames <= 0) {
        return origVec;
    }

    const int F = frames;
    std::vector<uint8_t> isModalVoiced(static_cast<size_t>(F), 0);
    bool anyModalMid = false;
    for (int f = 0; f < F; ++f) {
        const int tIdx = std::min(
            T - 1,
            static_cast<int>((static_cast<int64_t>(f) * static_cast<int64_t>(T)) / static_cast<int64_t>(F))
        );
        const size_t base = static_cast<size_t>(tIdx) * 33;
        const float aspNorm = std::max(-1.0f, std::min(1.0f, m33Norm[base + 30]));
        const float caNorm = std::max(-1.0f, std::min(1.0f, m33Norm[base + 23]));
        const float aspG = 0.5f * (aspNorm + 1.0f);
        const float ca = 0.25f * caNorm;
        if (voiced[tIdx] > 0.5f && aspG < 0.25f && ca < 0.055f) {
            isModalVoiced[static_cast<size_t>(f)] = 1;
            if (f >= 1 && f <= F - 2) anyModalMid = true;
        }
    }

    constexpr int rad = kV5NoiseSpikeRad;
    constexpr int winLen = 2 * rad + 1;
    float win[winLen];
    std::vector<float> nlm1(total);
    bool changed = false;

    for (int f = 0; f < F; ++f) {
        const float cap = isModalVoiced[static_cast<size_t>(f)]
            ? kV5NoiseVoicedFreqCap
            : kV5NoiseAllFreqCap;
        for (int b = 0; b < kV5NBins; ++b) {
            for (int k = 0; k < winLen; ++k) {
                const int bi = clampI(b + k - rad, 0, kV5NBins - 1);
                win[k] = nlmV5[static_cast<size_t>(bi) * static_cast<size_t>(F) + static_cast<size_t>(f)];
            }
            for (int i = 1; i < winLen; ++i) {
                const float key = win[i];
                int j = i - 1;
                while (j >= 0 && win[j] > key) {
                    win[j + 1] = win[j];
                    --j;
                }
                win[j + 1] = key;
            }
            const float med = win[rad];
            const size_t idx = static_cast<size_t>(b) * static_cast<size_t>(F) + static_cast<size_t>(f);
            const float orig = nlmV5[idx];
            const float lim = med + cap;
            const float clamped = (orig < lim) ? orig : lim;
            nlm1[idx] = clamped;
            if (clamped != orig) changed = true;
        }
    }

    std::vector<float> out = std::move(nlm1);
    if (F >= 3 && anyModalMid) {
        std::vector<float> nlm2 = out;
        for (int f = 1; f < F - 1; ++f) {
            if (!isModalVoiced[static_cast<size_t>(f)]) continue;
            for (int b = 0; b < kV5NBins; ++b) {
                const size_t rowOff = static_cast<size_t>(b) * static_cast<size_t>(F);
                const float left = out[rowOff + static_cast<size_t>(f - 1)];
                const float right = out[rowOff + static_cast<size_t>(f + 1)];
                const float nbrMax = (left > right) ? left : right;
                const float lim = nbrMax + kV5NoiseVoicedTimeCap;
                const float cur = out[rowOff + static_cast<size_t>(f)];
                if (cur > lim) {
                    nlm2[rowOff + static_cast<size_t>(f)] = lim;
                    changed = true;
                }
            }
        }
        out = std::move(nlm2);
    }

    const float knee = kV5NoiseSoftKnee;
    const float span = kV5NoiseSoftCap - kV5NoiseSoftKnee;
    for (size_t i = 0; i < total; ++i) {
        const float v = out[i];
        if (v > knee) {
            out[i] = knee + span * std::tanh((v - knee) / span);
            changed = true;
        }
    }

    return changed ? out : origVec;
}

}  // namespace voxfigura

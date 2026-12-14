#include "m33_phonation_morph.h"
#include "v5_vocoder_dsp.h"

#include <algorithm>
#include <cmath>
#include <limits>

namespace voxfigura {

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

double evalCurveAt(const std::vector<MorphKnot>& knots, double t, bool smoothstep) {
    if (knots.empty()) return 0.0;
    if (t <= knots.front().t) return knots.front().v;
    if (t >= knots.back().t) return knots.back().v;
    for (size_t i = 0; i + 1 < knots.size(); ++i) {
        const MorphKnot& a = knots[i];
        const MorphKnot& b = knots[i + 1];
        if (t >= a.t && t <= b.t) {
            const double span = std::max(1e-6, b.t - a.t);
            double u = (t - a.t) / span;
            if (smoothstep) u = 0.5 - 0.5 * std::cos(kPi * u);
            return a.v + (b.v - a.v) * u;
        }
    }
    return knots.back().v;
}

std::vector<double> sampleCurve50Hz(const std::vector<MorphKnot>& rawKnots, int nFrames, bool smoothstep) {
    const int n = std::max(1, nFrames);
    std::vector<double> out(static_cast<size_t>(n), 0.0);
    if (rawKnots.empty()) return out;

    std::vector<MorphKnot> sorted;
    sorted.reserve(rawKnots.size());
    for (const auto& k : rawKnots) {
        sorted.push_back(MorphKnot{clampD(k.t, 0.0, 1.0), clampD(k.v, 0.0, 1.0)});
    }
    std::sort(sorted.begin(), sorted.end(), [](const MorphKnot& a, const MorphKnot& b) { return a.t < b.t; });

    std::vector<MorphKnot> dedup;
    for (const auto& pt : sorted) {
        if (!dedup.empty() && std::abs(pt.t - dedup.back().t) < 1e-6) {
            dedup.back().v = 0.5 * (dedup.back().v + pt.v);
        } else {
            dedup.push_back(pt);
        }
    }
    if (dedup.size() == 1) {
        std::fill(out.begin(), out.end(), dedup[0].v);
        return out;
    }
    for (int i = 0; i < n; ++i) {
        const double u = n > 1 ? static_cast<double>(i) / static_cast<double>(n - 1) : 0.0;
        out[static_cast<size_t>(i)] = clampD(evalCurveAt(dedup, u, smoothstep), 0.0, 1.0);
    }
    return out;
}

std::vector<double> smoothCurveAntiClick(const std::vector<double>& values, double smoothMs, double fps) {
    const int n = static_cast<int>(values.size());
    std::vector<double> out(static_cast<size_t>(n), 0.0);
    if (n <= 2 || smoothMs <= 0.5) {
        for (int i = 0; i < n; ++i) out[static_cast<size_t>(i)] = clampD(values[static_cast<size_t>(i)], 0.0, 1.0);
        return out;
    }
    const double sigmaFrames = std::max(0.35, (smoothMs / 1000.0) * fps * 0.5);
    const int radius = std::min(std::max(1, n - 1), std::max(1, static_cast<int>(std::ceil(3.0 * sigmaFrames))));
    std::vector<double> kernel(static_cast<size_t>(2 * radius + 1), 0.0);
    double sum = 0.0;
    for (int k = -radius; k <= radius; ++k) {
        const double w = std::exp(-0.5 * std::pow(static_cast<double>(k) / sigmaFrames, 2.0));
        kernel[static_cast<size_t>(k + radius)] = w;
        sum += w;
    }
    for (double& w : kernel) w /= sum;
    for (int i = 0; i < n; ++i) {
        double acc = 0.0;
        for (int k = -radius; k <= radius; ++k) {
            const int idx = clampI(i + k, 0, n - 1);
            acc += values[static_cast<size_t>(idx)] * kernel[static_cast<size_t>(k + radius)];
        }
        out[static_cast<size_t>(i)] = clampD(acc, 0.0, 1.0);
    }
    return out;
}

double medianOf(std::vector<double>& vals) {
    vals.erase(std::remove_if(vals.begin(), vals.end(), [](double v) { return !std::isfinite(v); }), vals.end());
    if (vals.empty()) return 0.0;
    std::sort(vals.begin(), vals.end());
    const size_t mid = vals.size() / 2;
    return vals.size() % 2 == 1 ? vals[mid] : 0.5 * (vals[mid - 1] + vals[mid]);
}

void computeM33Gates(
    const float* m33Rows,
    const float* f0Voiced,
    const std::vector<float>& energyGate,
    int n,
    double fps,
    std::vector<double>& outVoicedGate,
    std::vector<double>& outSpeechGate
) {
    std::vector<double> prGate(static_cast<size_t>(n), 0.0);
    std::vector<double> vRaw(static_cast<size_t>(n), 0.0);
    const bool hasEnergyGate = !energyGate.empty();
    const size_t egLen = energyGate.size();
    for (int i = 0; i < n; ++i) {
        const size_t base = static_cast<size_t>(i) * 33;
        double pg = clampD((static_cast<double>(m33Rows[base + 20]) - 80.0) / 220.0, 0.0, 1.0);
        if (hasEnergyGate) {
            const size_t egIdx = static_cast<size_t>(i) < egLen ? static_cast<size_t>(i) : (egLen - 1);
            pg *= clampD(static_cast<double>(energyGate[egIdx]), 0.0, 1.0);
        }
        const double ra = static_cast<double>(m33Rows[base + 25]);
        const double rg = clampD((ra - 0.12) / 0.30, 0.0, 1.0);
        const double raSupport = clampD((ra - 0.02) / 0.16, 0.0, 1.0);
        prGate[static_cast<size_t>(i)] = pg;
        if (f0Voiced != nullptr) {
            const double vf = static_cast<double>(f0Voiced[i]);
            vRaw[static_cast<size_t>(i)] = clampD(pg * (0.75 * vf * raSupport + 0.25 * rg), 0.0, 1.0);
        } else {
            vRaw[static_cast<size_t>(i)] = clampD(pg * rg, 0.0, 1.0);
        }
    }
    outVoicedGate = smoothCurveAntiClick(vRaw, 18.0, fps);
    outSpeechGate = smoothCurveAntiClick(prGate, 18.0, fps);
}

void shiftF0RegisterM33(
    std::vector<float>& f0Hz,
    const std::vector<double>& curve,
    const std::vector<double>& voicedGate,
    bool enableVoicingGate,
    double couplingStrength,
    double targetHz,
    double minLiftSemitones
) {
    const int n = static_cast<int>(f0Hz.size());
    std::vector<uint8_t> voicedMask(static_cast<size_t>(n), 0);
    double maxCurveVoiced = 0.0;
    bool anyVoiced = false;
    for (int i = 0; i < n; ++i) {
        if (voicedGate[static_cast<size_t>(i)] >= 0.5 && curve[static_cast<size_t>(i)] > 1e-4 && f0Hz[static_cast<size_t>(i)] > 1.0f) {
            voicedMask[static_cast<size_t>(i)] = 1;
            anyVoiced = true;
            if (curve[static_cast<size_t>(i)] > maxCurveVoiced) maxCurveVoiced = curve[static_cast<size_t>(i)];
        }
    }
    if (!anyVoiced || couplingStrength <= 0.0) return;

    constexpr double fullWeight = 0.8;
    const double curveThresh = std::min(fullWeight, 0.9 * maxCurveVoiced);
    std::vector<double> refVals;
    for (int i = 0; i < n; ++i) {
        if (voicedMask[static_cast<size_t>(i)] && curve[static_cast<size_t>(i)] >= curveThresh) {
            refVals.push_back(static_cast<double>(f0Hz[static_cast<size_t>(i)]));
        }
    }
    const double referenceHz = medianOf(refVals);
    const bool lowering = targetHz < referenceHz;
    double effectiveTargetHz = std::max(targetHz, 1.0);
    if (!lowering && minLiftSemitones > 0.0) {
        const double adaptiveHz = std::min(referenceHz * std::pow(2.0, minLiftSemitones / 12.0), kF0WideMax * 0.92);
        effectiveTargetHz = std::max(effectiveTargetHz, adaptiveHz);
    }

    std::vector<double> mix(static_cast<size_t>(n), 0.0);
    for (int i = 0; i < n; ++i) {
        double m = std::min(curve[static_cast<size_t>(i)] / fullWeight, 1.0);
        if (enableVoicingGate) m *= std::min(voicedGate[static_cast<size_t>(i)] / 0.75, 1.0);
        mix[static_cast<size_t>(i)] = m;
    }

    const double safeRef = std::max(referenceHz, 1e-3);
    const double safeTarget = std::max(effectiveTargetHz, 1e-3);
    std::vector<double> pitchOctaves(static_cast<size_t>(n), 0.0);
    double lowExc = std::numeric_limits<double>::infinity();
    double highExc = -std::numeric_limits<double>::infinity();
    for (int i = 0; i < n; ++i) {
        const double safeF0 = f0Hz[static_cast<size_t>(i)] > 1.0f ? static_cast<double>(f0Hz[static_cast<size_t>(i)]) : referenceHz;
        const double oct = std::log2(std::max(safeF0, 1e-3) / safeRef);
        pitchOctaves[static_cast<size_t>(i)] = oct;
        if (mix[static_cast<size_t>(i)] > 0.0) {
            if (oct < lowExc) lowExc = oct;
            if (oct > highExc) highExc = oct;
        }
    }

    const double registerShift = std::log2(safeTarget / safeRef);
    const double strength = std::min(couplingStrength, 1.0);
    std::vector<double> appliedOctaves(static_cast<size_t>(n), 0.0);

    if (lowering) {
        const double floorHz = std::min(28.0, std::max(kF0WideMin, safeTarget * 0.80));
        const double footroom = std::log2(std::min(floorHz, safeTarget) / safeTarget);
        const double cScale = (lowExc < footroom && std::abs(lowExc) > 1e-9) ? std::max(0.0, footroom / lowExc) : 1.0;
        for (int i = 0; i < n; ++i) {
            const double shiftOct = std::min(0.0, registerShift + (cScale - 1.0) * pitchOctaves[static_cast<size_t>(i)]);
            appliedOctaves[static_cast<size_t>(i)] = mix[static_cast<size_t>(i)] * strength * shiftOct;
        }
    } else {
        const double headroom = std::log2(kF0SynthMax / safeTarget);
        const double cScale = (highExc > headroom && highExc > 1e-9) ? headroom / highExc : 1.0;
        for (int i = 0; i < n; ++i) {
            const double shiftOct = std::max(0.0, registerShift + (cScale - 1.0) * pitchOctaves[static_cast<size_t>(i)]);
            appliedOctaves[static_cast<size_t>(i)] = mix[static_cast<size_t>(i)] * strength * shiftOct;
        }
    }

    for (int i = 0; i < n; ++i) {
        if (f0Hz[static_cast<size_t>(i)] > 1.0f) {
            f0Hz[static_cast<size_t>(i)] = static_cast<float>(
                static_cast<double>(f0Hz[static_cast<size_t>(i)]) * std::pow(2.0, appliedOctaves[static_cast<size_t>(i)])
            );
        }
    }
}

}  // namespace

M33PhonationMorphResult applyM33PhonationMorph(
    const float* m33PhysIn,
    const float* f0HzIn,
    const float* voicedIn,
    int nFrames,
    const M33PhonationMorphRequest& cfg
) {
    M33PhonationMorphResult res;
    if (nFrames <= 0 || m33PhysIn == nullptr || f0HzIn == nullptr || voicedIn == nullptr) return res;

    const double safeFps = (std::isfinite(cfg.fps) && cfg.fps > 1e-3) ? cfg.fps : 50.0;
    const double safeTimeOffset = std::isfinite(cfg.timeOffsetSec) ? cfg.timeOffsetSec : 0.0;

    res.m33Phys.assign(m33PhysIn, m33PhysIn + static_cast<size_t>(nFrames) * 33);
    res.f0Hz.assign(f0HzIn, f0HzIn + nFrames);
    res.voiced.assign(voicedIn, voicedIn + nFrames);
    for (int i = 0; i < nFrames; ++i) {
        const size_t base = static_cast<size_t>(i) * 33;
        for (int j = 0; j < 33; ++j) {
            const float raw = res.m33Phys[base + j];
            const double val = std::isfinite(raw) ? static_cast<double>(raw) : 0.0;
            res.m33Phys[base + j] = static_cast<float>(clampD(
                val, static_cast<double>(kM33Min[j]), static_cast<double>(kM33Max[j])
            ));
        }
        if (!std::isfinite(res.f0Hz[static_cast<size_t>(i)])) res.f0Hz[static_cast<size_t>(i)] = 0.0f;
        if (!std::isfinite(res.voiced[static_cast<size_t>(i)])) {
            res.voiced[static_cast<size_t>(i)] = 0.0f;
        } else {
            res.voiced[static_cast<size_t>(i)] = static_cast<float>(
                clampD(static_cast<double>(res.voiced[static_cast<size_t>(i)]), 0.0, 1.0)
            );
        }
    }
    const std::vector<float> safePhys = res.m33Phys;

    const double targetPr = cfg.source14[0];
    const double targetLh = cfg.source14[13];
    const double targetRa = cfg.source14[5];

    const std::vector<double> wRaw = sampleCurve50Hz(cfg.knots, nFrames, cfg.interpModeSmoothstep);
    const std::vector<double> wSmooth = smoothCurveAntiClick(wRaw, cfg.smoothMs, safeFps);
    std::vector<double> voicedGate, speechGate;
    computeM33Gates(safePhys.data(), res.voiced.data(), cfg.energyGate, nFrames, safeFps, voicedGate, speechGate);

    std::vector<double> wEff(static_cast<size_t>(nFrames), 0.0);
    res.wEff.resize(static_cast<size_t>(nFrames));
    for (int i = 0; i < nFrames; ++i) {
        const size_t idx = static_cast<size_t>(i);
        const double activeGate = cfg.isVoicelessTarget ? speechGate[idx] : voicedGate[idx];
        wEff[idx] = cfg.enableVoicingGate ? wSmooth[idx] * activeGate : wSmooth[idx];
        res.wEff[idx] = static_cast<float>(wEff[idx]);
    }

    constexpr double modalPr = 1072.0;
    const double prModRatio = cfg.prModulationRatio;
    const double clampedPrMod = clampD(prModRatio, 0.0, 1.0);

    for (int i = 0; i < nFrames; ++i) {
        const size_t base = static_cast<size_t>(i) * 33;
        const double w = wEff[static_cast<size_t>(i)];
        for (int k = 0; k < 12; ++k) {
            const double inV = static_cast<double>(safePhys[base + 21 + k]);
            res.m33Phys[base + 21 + k] = static_cast<float>((1.0 - w) * inV + w * cfg.source14[1 + k]);
        }
        res.m33Phys[base + 19] = static_cast<float>((1.0 - w) * safePhys[base + 19] + w * targetLh);
        if (std::abs(cfg.larynxHyDeltaCm) > 1e-5) {
            res.m33Phys[base + 1] = static_cast<float>(clampD(
                static_cast<double>(safePhys[base + 1]) + w * cfg.larynxHyDeltaCm,
                static_cast<double>(kM33Min[1]),
                static_cast<double>(kM33Max[1])
            ));
        }

        const double srcPr = static_cast<double>(safePhys[base + 20]);
        if (targetPr <= 120.0) {
            const double blendedPr = (1.0 - w * prModRatio) * srcPr + (w * prModRatio) * targetPr;
            res.m33Phys[base + 20] = static_cast<float>(
                srcPr > 5.0 ? clampD(std::min(srcPr, blendedPr), 0.0, 1600.0) : srcPr
            );
        } else {
            const double prRatio = clampD(targetPr / modalPr, 0.15, 1.85);
            const double prScale = 1.0 + w * (prRatio - 1.0) * clampedPrMod;
            res.m33Phys[base + 20] = static_cast<float>(clampD(srcPr * prScale, 0.0, 1600.0));
        }

        if (targetRa <= 0.0) {
            const double wShutoff = clampD(w / 0.35, 0.0, 1.0);
            const double vShutoff = clampD(
                std::max(w, wSmooth[static_cast<size_t>(i)] * (res.voiced[static_cast<size_t>(i)] > 0.1f ? 1.0 : 0.0)) / 0.35,
                0.0,
                1.0
            );
            res.voiced[static_cast<size_t>(i)] = static_cast<float>(
                static_cast<double>(res.voiced[static_cast<size_t>(i)]) * (1.0 - vShutoff)
            );
            res.m33Phys[base + 25] = static_cast<float>((1.0 - wShutoff) * safePhys[base + 25] + wShutoff * targetRa);
        } else if (targetRa <= 0.08) {
            const double unvAtten = clampD(1.0 - w * (1.0 - std::max(0.0, targetRa) / 0.08), 0.0, 1.0);
            res.voiced[static_cast<size_t>(i)] = static_cast<float>(
                static_cast<double>(res.voiced[static_cast<size_t>(i)]) * unvAtten
            );
        }
    }

    const bool useTargetHz = (!cfg.hasExplicitF0Shift) && cfg.hasF0TargetHz && std::isfinite(cfg.f0TargetHz);
    if (cfg.enableF0Coupling && useTargetHz) {
        shiftF0RegisterM33(
            res.f0Hz, wSmooth, voicedGate, cfg.enableVoicingGate,
            cfg.f0CouplingStrength, cfg.f0TargetHz, cfg.f0MinLiftSemitones
        );
    } else if (cfg.enableF0Coupling && std::abs(cfg.f0ShiftSemitones) > 1e-4) {
        const double deltaSt = cfg.f0ShiftSemitones * cfg.f0CouplingStrength;
        if (std::abs(deltaSt) >= 1e-6) {
            for (int i = 0; i < nFrames; ++i) {
                if (res.f0Hz[static_cast<size_t>(i)] > 1.0f) {
                    const double gateW = clampD(
                        cfg.enableVoicingGate ? wSmooth[static_cast<size_t>(i)] * voicedGate[static_cast<size_t>(i)] : wSmooth[static_cast<size_t>(i)],
                        0.0,
                        1.0
                    );
                    res.f0Hz[static_cast<size_t>(i)] = static_cast<float>(clampD(
                        static_cast<double>(res.f0Hz[static_cast<size_t>(i)]) * std::pow(2.0, (gateW * deltaSt) / 12.0),
                        kF0WideMin,
                        kF0SynthMax
                    ));
                }
            }
        }
    }

    if (cfg.supportsCreakIrregularity) {
        const double irreg = clampD(cfg.creakIrregularity, 0.0, 1.0);
        const double irregScale = irreg <= 0.30 ? irreg / 0.30 : 1.0 + ((irreg - 0.30) / 0.70) * 0.65;
        const double dpTarget = clampD(cfg.source14[7] * (0.45 + 0.55 * irregScale), 0.0, 1.0);
        const double flTarget = clampD(cfg.source14[6] * (0.35 + 0.65 * irregScale), 0.0, 100.0);
        const double shimTarget = clampD(std::max(cfg.source14[12], irreg * 35.0), 0.0, 100.0);

        for (int i = 0; i < nFrames; ++i) {
            const size_t base = static_cast<size_t>(i) * 33;
            const double w = wEff[static_cast<size_t>(i)];
            res.m33Phys[base + 27] = static_cast<float>((1.0 - w) * safePhys[base + 27] + w * dpTarget);
            res.m33Phys[base + 26] = static_cast<float>((1.0 - w) * safePhys[base + 26] + w * flTarget);
            res.m33Phys[base + 32] = static_cast<float>((1.0 - w) * safePhys[base + 32] + w * shimTarget);
        }

        if ((cfg.f0JitterRatio > 1e-4 || cfg.prPulseRatio > 1e-4) && irreg > 1e-4) {
            for (int i = 0; i < nFrames; ++i) {
                const double tSec = safeTimeOffset + static_cast<double>(i) / safeFps;
                const double jGate = cfg.enableVoicingGate
                    ? wSmooth[static_cast<size_t>(i)] * std::min(voicedGate[static_cast<size_t>(i)] / 0.75, 1.0)
                    : wSmooth[static_cast<size_t>(i)];
                if (cfg.f0JitterRatio > 1e-4 && res.f0Hz[static_cast<size_t>(i)] > 1.0f) {
                    const double f0Wave =
                        0.50 * std::sin(kTwoPi * 17.3 * tSec + 0.4) +
                        0.32 * std::sin(kTwoPi * 11.1 * tSec + 1.9) +
                        0.18 * std::sin(kTwoPi * 5.7 * tSec + 3.1);
                    const double f0Next = static_cast<double>(res.f0Hz[static_cast<size_t>(i)]) *
                        std::exp(jGate * (cfg.f0JitterRatio * irregScale) * f0Wave);
                    res.f0Hz[static_cast<size_t>(i)] = static_cast<float>(clampD(f0Next, kF0WideMin, kF0SynthMax));
                }
                if (cfg.prPulseRatio > 1e-4) {
                    const double prWave =
                        0.55 * std::sin(kTwoPi * 13.7 * tSec + 1.1) +
                        0.30 * std::sin(kTwoPi * 8.3 * tSec + 2.5) +
                        0.15 * std::sin(kTwoPi * 4.9 * tSec + 0.2);
                    const double prMod = clampD(1.0 + jGate * (cfg.prPulseRatio * irregScale) * prWave, 0.35, 1.35);
                    const size_t base = static_cast<size_t>(i) * 33;
                    res.m33Phys[base + 20] = static_cast<float>(clampD(
                        static_cast<double>(res.m33Phys[base + 20]) * prMod, 0.0, 1600.0
                    ));
                }
            }
        }
    }

    for (int i = 0; i < nFrames; ++i) {
        const size_t base = static_cast<size_t>(i) * 33;
        for (int j = 0; j < 33; ++j) {
            res.m33Phys[base + j] = static_cast<float>(clampD(
                static_cast<double>(res.m33Phys[base + j]),
                static_cast<double>(kM33Min[j]),
                static_cast<double>(kM33Max[j])
            ));
        }
    }

    return res;
}

}  // namespace voxfigura

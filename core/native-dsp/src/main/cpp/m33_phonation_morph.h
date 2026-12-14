#pragma once

#include <array>
#include <vector>

namespace voxfigura {

struct MorphKnot {
    double t = 0.0;
    double v = 0.0;
};

struct M33PhonationMorphRequest {
    std::array<double, 14> source14{};  // [PR, XB, XT, CA, LAG, RA, FL, DP, SKEW, REG, ASP_G, ASP_TILT, SHIM, LH]
    std::vector<MorphKnot> knots;
    bool interpModeSmoothstep = true;
    bool enableVoicingGate = true;
    double smoothMs = 25.0;
    bool enableF0Coupling = false;
    double f0ShiftSemitones = 0.0;
    bool hasExplicitF0Shift = false;
    double f0TargetHz = 0.0;
    bool hasF0TargetHz = false;
    double f0MinLiftSemitones = 0.0;
    double f0CouplingStrength = 1.0;
    double prModulationRatio = 0.65;
    double larynxHyDeltaCm = 0.0;
    bool isVoicelessTarget = false;
    bool supportsCreakIrregularity = false;
    double creakIrregularity = 0.30;
    double f0JitterRatio = 0.0;
    double prPulseRatio = 0.0;
    double fps = 50.0;
    double timeOffsetSec = 0.0;
    std::vector<float> energyGate;
};

struct M33PhonationMorphResult {
    std::vector<float> m33Phys;  // [T * 33]
    std::vector<float> f0Hz;     // [T]
    std::vector<float> voiced;   // [T]
    std::vector<float> wEff;     // [T]
};

/**
 * Exact Float64 mirror of `browser-m33-phonation-morph.ts::applyM33PhonationMorph`.
 */
M33PhonationMorphResult applyM33PhonationMorph(
    const float* m33PhysIn,
    const float* f0HzIn,
    const float* voicedIn,
    int nFrames,
    const M33PhonationMorphRequest& cfg
);

}  // namespace voxfigura

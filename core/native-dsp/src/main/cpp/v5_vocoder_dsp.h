#pragma once

#include <cstdint>
#include <vector>

namespace voxfigura {

constexpr int kV5Sr = 24000;
constexpr int kV5HopCtrl = 480;
constexpr int kV5HopStft = 240;
constexpr int kV5NFft = 1024;
constexpr int kV5NBins = kV5NFft / 2 + 1;  // 513

constexpr double kF0WideMin = 20.0;
constexpr double kF0WideMax = 1200.0;
constexpr double kF0SynthMax = 3200.0;
constexpr double kHighF0XoverLo = 600.0;
constexpr double kHighF0XoverHi = 690.0;
constexpr double kHighF0ProbeHz = 240.0;
constexpr double kHighF0LogHEdgeSigma = 0.42;
constexpr double kHighF0GainStepSigma = 0.65;
constexpr double kHighF0ConsonantFluxLo = 0.35;
constexpr double kHighF0ConsonantFluxSpan = 0.55;
constexpr double kHighF0ConsonantTurbLo = -3.55;
constexpr double kHighF0ConsonantTurbSpan = 1.05;
constexpr double kHighF0NoiseHfReleaseLoHz = 1800.0;
constexpr double kHighF0NoiseHfReleaseSpanHz = 1000.0;
constexpr double kHighF0NoiseHfReleaseMax = 0.88;
constexpr double kLowF0TimbreHi = 80.0;
constexpr double kLowF0ProbeHz = 160.0;
constexpr double kMidHighValleyGuardLo = 360.0;
constexpr double kMidHighValleyGuardHi = 430.0;
constexpr double kMidHighValleyGuardMaxAtten = 2.6;
constexpr int kMidHighValleyGuardRad = 15;

constexpr int kV5NoiseSpikeRad = 3;
constexpr float kV5NoiseVoicedFreqCap = 0.70f;
constexpr float kV5NoiseAllFreqCap = 1.15f;
constexpr float kV5NoiseVoicedTimeCap = 0.70f;
constexpr float kV5NoiseSoftKnee = -0.15f;
constexpr float kV5NoiseSoftCap = 0.20f;

extern const float kM33Min[33];
extern const float kM33Max[33];
extern const float kM33Neutral[33];

struct V5NsfParams {
    int sr = 24000;
    int hopCtrl = 480;
    int hopStft = 240;
    int nFft = 1024;
    int firLen = 384;
    int firTail = 48;
    int nHarmonics = 64;
    double wImpDecay = 0.085;
    double jitFl = 0.018;
    double jitDp = 0.036;
    double jitRescue = 0.048;
    double jitCap = 0.09;
    bool aspTiltInHarm = true;
    double valleyGuardScale = 1.0;
    double runtimeLhVtlnScale = 1.0;
};

struct V5NoisePack {
    std::vector<float> jitRand100Hz;
    std::vector<float> randTable;  // 4096
    std::vector<float> nWb;        // frames50Hz * hopCtrl
};

struct V5ExcitationStft {
    int frames = 0;
    std::vector<float> excLogMag;  // [513 * frames] freq-major
    std::vector<float> excUCos;    // [513 * frames] freq-major
    std::vector<float> excUSin;    // [513 * frames] freq-major
};

struct V5WidebandExc {
    std::vector<float> excBase;
    std::vector<float> excHi;
};

struct HighF0ConsonantGates {
    std::vector<float> consProt;
    std::vector<float> steadyW;
};

void normalizeM33Flat(const float* phys, int frames, float* outNorm);
void denormalizeM33Flat(const float* norm, int frames, float* outPhys);

void rfft1024(const double* input, double* outRe513, double* outIm513, double* workRe1024, double* workIm1024);
void irfft1024(const double* inRe513, const double* inIm513OrNull, double* out1024, double* workRe1024, double* workIm1024);

V5NoisePack generateV5NoisePack(int frames50Hz, uint32_t seed = 20261122u);

std::vector<float> fillUnvoicedF0Smooth(
    const float* f0Hz,
    const float* voiced,
    int T,
    double f0Max = kF0WideMax
);

std::vector<float> synthesizeGlottisNsfV4_24k(
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    const V5NoisePack& noise,
    const V5NsfParams& params = V5NsfParams{}
);

V5WidebandExc synthesizeWidebandGlottisExcV5_24k(
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    const V5NoisePack& noise,
    const V5NsfParams& params = V5NsfParams{}
);

V5ExcitationStft computeExcitationStft100Hz(const float* wav24k, int L);

std::vector<float> istft100HzCenter(
    const double* specRe,
    const double* specIm,
    int frames,
    int outLen
);

std::vector<float> warpLogMagVtln2d(
    const float* lm,
    int frames,
    const double* alphaT,
    int lifter
);

std::vector<float> tdMinphaseFirNoiseFilter(
    const float* noiseLogMag,
    int frames,
    const float* nWb,
    int nWbLen,
    const V5NsfParams& params = V5NsfParams{},
    double lmMax = 2.5,
    double expMax = 3.0
);

void applyV5AerodynamicSilenceGate24k(
    std::vector<float>& wav24k,
    const float* m33Norm,
    const float* voiced,
    int T
);

std::vector<float> applyMidHighF0HarmonicValleyGuard24k(
    const float* lmV5,
    const float* excLogMag,
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    int frames,
    const V5NsfParams& params = V5NsfParams{}
);

std::vector<float> applyV5NoiseSpikeGuard24k(
    const float* nlmV5,
    const float* m33Norm,
    const float* voiced,
    int T,
    int frames
);

void buildLowCreakProbeInputs(
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    std::vector<float>& outProbeM33Norm,
    std::vector<float>& outProbeF0
);

std::vector<float> applyLowF0SpeakerEnvelopeAnchor(
    const float* lmV5,
    const float* lmProbe,
    const float* f0Hz,
    const float* voiced,
    int T,
    int frames
);

std::vector<float> buildHighF0ModalProbeM33Norm(
    const float* m33Norm,
    const float* f0Hz,
    const float* voiced,
    int T,
    const V5NsfParams& params = V5NsfParams{}
);

HighF0ConsonantGates computeHighF0ConsonantGates100Hz(
    const float* hFlux100,
    const float* nlmPOut,
    const double* v100,
    int frames
);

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
    const V5NsfParams& params = V5NsfParams{}
);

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
    const V5NsfParams& params = V5NsfParams{},
    const float* lowCreakProbeLmOrNull = nullptr
);

}  // namespace voxfigura

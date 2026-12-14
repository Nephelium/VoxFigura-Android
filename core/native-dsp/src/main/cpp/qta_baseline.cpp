#include "qta_baseline.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <limits>

namespace voxfigura {

namespace {

constexpr std::array<double, kM33Dim> kM33TauSec = {
    0.026, 0.026, 0.026, 0.026,  // HX, HY, JX, JA
    0.022, 0.013, 0.015, 0.022,  // LP, LD, VS, VO
    0.026, 0.026,                // TCX, TCY
    0.013, 0.013, 0.014, 0.014,  // TTX, TTY, TBX, TBY
    0.015, 0.015, 0.015,         // TS1, TS2, TS3
    0.024, 0.024, 0.022,         // TRX, TRY, LH
    0.006, 0.006, 0.006, 0.006,  // PR, XB, XT, CA
    0.020, 0.006,                // LAG, RA
    0.020, 0.020, 0.020, 0.020,  // FL, DP, SKEW, REG
    0.006, 0.020, 0.020,         // ASP_G, ASP_TILT, SHIM
};

constexpr std::array<double, kM33Dim> kM33ClosureTauSec = {
    0.016, 0.016, 0.012, 0.010,     // HX, HY, JX, JA
    0.014, 0.006, 0.010, 0.014,     // LP, LD, VS, VO
    0.0085, 0.0085,                 // TCX, TCY
    0.006, 0.006, 0.0065, 0.0065,   // TTX, TTY, TBX, TBY
    0.008, 0.008, 0.008,            // TS1, TS2, TS3
    0.014, 0.014, 0.014,            // TRX, TRY, LH
    0.005, 0.005, 0.005, 0.005,     // PR, XB, XT, CA
    0.014, 0.005,                   // LAG, RA
    0.014, 0.014, 0.014, 0.014,     // FL, DP, SKEW, REG
    0.005, 0.014, 0.014,            // ASP_G, ASP_TILT, SHIM
};

constexpr std::array<double, kM33Dim> kM33ExtraAnticipationSec = {
    0.0, 0.0, 0.0, 0.0,
    0.015, 0.0, 0.0, 0.015,  // LP (4), VO (7)
    0.0, 0.0,
    0.0, 0.0, 0.0, 0.0,
    0.0, 0.0, 0.0,
    0.0, 0.0, 0.0,
    0.0, 0.0, 0.0, 0.0,
    0.0, 0.0,
    0.0, 0.0, 0.0, 0.0,
    0.0, 0.0, 0.0,
};

inline double clampDouble(double v, double lo, double hi) {
    if (std::isnan(v)) return lo;
    return v <= lo ? lo : (v >= hi ? hi : v);
}

inline int roundHalfToEvenInt(double x) {
    return static_cast<int>(std::nearbyint(x));
}

void qta3rdOrder1DInto(const double* targets, int length, double dtSec, double tauSec, std::vector<double>& out) {
    if (length <= 0 || targets == nullptr) {
        out.clear();
        return;
    }
    out.resize(static_cast<size_t>(length));
    const double safeTau = std::max(1e-4, tauSec);
    const double lam = 1.0 / safeTau;
    const double lam2 = lam * lam;
    const double stepExp = std::exp(-lam * dtSec);

    double y0 = targets[0];
    double yp0 = 0.0;
    double ypp0 = 0.0;

    int segStart = 0;
    while (segStart < length) {
        int segEnd = segStart + 1;
        while (segEnd < length && std::abs(targets[segEnd] - targets[segEnd - 1]) <= 1e-7) {
            ++segEnd;
        }
        const double targetVal = targets[segStart];
        const double c0 = y0 - targetVal;
        const double c1 = yp0 + lam * c0;
        const double c2 = 0.5 * ypp0 + lam * yp0 + 0.5 * lam2 * c0;

        out[static_cast<size_t>(segStart)] = y0;
        const int segLen = segEnd - segStart;
        for (int idx = segStart + 1; idx < segEnd; ++idx) {
            const double t = static_cast<double>(idx - segStart) * dtSec;
            const double expLt = std::exp(-lam * t);
            out[static_cast<size_t>(idx)] = targetVal + (c0 + c1 * t + c2 * t * t) * expLt;
        }

        const double tEnd = static_cast<double>(segLen) * dtSec;
        const double eEnd = (segLen == 1) ? stepExp : std::exp(-lam * tEnd);
        const double pEnd = c0 + c1 * tEnd + c2 * tEnd * tEnd;
        const double ppEnd = c1 + 2.0 * c2 * tEnd;
        const double pppEnd = 2.0 * c2;

        y0 = targetVal + pEnd * eEnd;
        yp0 = (ppEnd - lam * pEnd) * eEnd;
        ypp0 = (pppEnd - 2.0 * lam * ppEnd + lam2 * pEnd) * eEnd;

        segStart = segEnd;
    }
}

void runGroupedQta200Hz(
    const std::vector<double>& held,
    int n200,
    const std::array<double, kM33Dim>& tauSec,
    std::vector<double>& out200
) {
    constexpr double kDt = 0.005;
    out200.assign(static_cast<size_t>(n200) * kM33Dim, 0.0);
    std::vector<double> colShifted(static_cast<size_t>(n200), 0.0);
    std::vector<double> filtered;

    for (int d = 0; d < kM33Dim; ++d) {
        const double tau = tauSec[static_cast<size_t>(d)];
        const double ant = kM33ExtraAnticipationSec[static_cast<size_t>(d)];
        const int shift = std::max(0, roundHalfToEvenInt((2.5 * tau + ant) / kDt));
        const double tailVal = held[static_cast<size_t>(n200 - 1) * kM33Dim + static_cast<size_t>(d)];
        if (shift <= 0) {
            for (int i = 0; i < n200; ++i) {
                colShifted[static_cast<size_t>(i)] =
                    held[static_cast<size_t>(i) * kM33Dim + static_cast<size_t>(d)];
            }
        } else if (shift < n200) {
            const int copyLen = n200 - shift;
            for (int i = 0; i < copyLen; ++i) {
                colShifted[static_cast<size_t>(i)] =
                    held[static_cast<size_t>(i + shift) * kM33Dim + static_cast<size_t>(d)];
            }
            for (int i = copyLen; i < n200; ++i) {
                colShifted[static_cast<size_t>(i)] = tailVal;
            }
        } else {
            std::fill(colShifted.begin(), colShifted.end(), tailVal);
        }

        qta3rdOrder1DInto(colShifted.data(), n200, kDt, tau, filtered);
        for (int i = 0; i < n200; ++i) {
            out200[static_cast<size_t>(i) * kM33Dim + static_cast<size_t>(d)] =
                filtered[static_cast<size_t>(i)];
        }
    }
}

}  // namespace

std::vector<double> qta3rdOrder1D(const double* targets, int length, double dtSec, double tauSec) {
    std::vector<double> out;
    qta3rdOrder1DInto(targets, length, dtSec, tauSec, out);
    return out;
}

std::vector<float> computeM33QtaBaseline50Hz(
    const float* rawTargets33,
    int n50,
    const uint8_t* isClosure50
) {
    if (n50 <= 0 || rawTargets33 == nullptr ||
        static_cast<size_t>(n50) > static_cast<size_t>(std::numeric_limits<int>::max() / (4 * kM33Dim))) {
        return {};
    }
    if (n50 == 1) {
        std::vector<float> single(kM33Dim);
        for (int d = 0; d < kM33Dim; ++d) {
            single[static_cast<size_t>(d)] = static_cast<float>(
                clampDouble(static_cast<double>(rawTargets33[d]), -1.0, 1.0)
            );
        }
        return single;
    }

    const int n200 = n50 * 4;
    std::vector<double> held(static_cast<size_t>(n200) * kM33Dim, 0.0);
    for (int t = 0; t < n50; ++t) {
        for (int r = 0; r < 4; ++r) {
            const size_t dstRow = static_cast<size_t>(t * 4 + r) * kM33Dim;
            const size_t srcRow = static_cast<size_t>(t) * kM33Dim;
            for (int d = 0; d < kM33Dim; ++d) {
                held[dstRow + static_cast<size_t>(d)] =
                    static_cast<double>(rawTargets33[srcRow + static_cast<size_t>(d)]);
            }
        }
    }

    std::vector<double> out200;
    runGroupedQta200Hz(held, n200, kM33TauSec, out200);

    bool anyClosure = false;
    if (isClosure50 != nullptr) {
        for (int t = 0; t < n50; ++t) {
            if (isClosure50[t] != 0) {
                anyClosure = true;
                break;
            }
        }
    }

    if (anyClosure) {
        std::vector<double> out200Fast;
        runGroupedQta200Hz(held, n200, kM33ClosureTauSec, out200Fast);

        std::vector<double> cl200(static_cast<size_t>(n200), 0.0);
        for (int t = 0; t < n50; ++t) {
            const double val = isClosure50[t] != 0 ? 1.0 : 0.0;
            for (int r = 0; r < 4; ++r) {
                cl200[static_cast<size_t>(t * 4 + r)] = val;
            }
        }
        constexpr double kKern[5] = {0.15, 0.25, 0.20, 0.25, 0.15};
        auto clAt = [&](int idx) -> double {
            const int clamped = idx < 0 ? 0 : (idx >= n200 ? n200 - 1 : idx);
            return cl200[static_cast<size_t>(clamped)];
        };
        for (int i = 0; i < n200; ++i) {
            double conv = 0.0;
            for (int k = -2; k <= 2; ++k) {
                conv += clAt(i + k) * kKern[k + 2];
            }
            const double wCl = clampDouble(std::max(cl200[static_cast<size_t>(i)], conv), 0.0, 1.0);
            if (wCl > 0.0) {
                const size_t base = static_cast<size_t>(i) * kM33Dim;
                for (int d = 0; d < kM33Dim; ++d) {
                    const double slowV = out200[base + static_cast<size_t>(d)];
                    const double fastV = out200Fast[base + static_cast<size_t>(d)];
                    out200[base + static_cast<size_t>(d)] = (1.0 - wCl) * slowV + wCl * fastV;
                }
            }
        }
    }

    std::vector<float> out50(static_cast<size_t>(n50) * kM33Dim, 0.0f);
    for (int t = 0; t < n50; ++t) {
        const size_t srcBase = static_cast<size_t>(1 + t * 4) * kM33Dim;
        const size_t dstBase = static_cast<size_t>(t) * kM33Dim;
        for (int d = 0; d < kM33Dim; ++d) {
            out50[dstBase + static_cast<size_t>(d)] = static_cast<float>(
                clampDouble(out200[srcBase + static_cast<size_t>(d)], -1.0, 1.0)
            );
        }
    }
    return out50;
}

std::vector<float> qtaFilterM33_50to200(
    const float* m33_50hz,
    int n50,
    int targetN200
) {
    if (n50 <= 0 || targetN200 <= 0 || m33_50hz == nullptr) {
        return {};
    }
    if (n50 == 1 || targetN200 <= 1) {
        std::vector<float> rep(static_cast<size_t>(targetN200) * kM33Dim);
        for (int i = 0; i < targetN200; ++i) {
            for (int d = 0; d < kM33Dim; ++d) {
                rep[static_cast<size_t>(i) * kM33Dim + static_cast<size_t>(d)] = m33_50hz[d];
            }
        }
        return rep;
    }

    constexpr double kDt = 0.005;
    std::vector<float> out200(static_cast<size_t>(targetN200) * kM33Dim, 0.0f);
    std::vector<double> colShifted(static_cast<size_t>(targetN200), 0.0);
    std::vector<double> filtered;

    for (int d = 0; d < kM33Dim; ++d) {
        const double tau = clampDouble(0.55 * kM33TauSec[static_cast<size_t>(d)], 0.004, 0.014);
        const double lead = (tau <= 1e-4) ? 0.0 : (3.0 * tau + 0.5 * kDt);
        for (int i = 0; i < targetN200; ++i) {
            const double t200 = (static_cast<double>(i) + 0.5) * kDt + lead;
            // t50[k] = (k + 0.5) * 0.02 => k = t200 * 50.0 - 0.5
            const double coord = clampDouble(t200 * 50.0 - 0.5, 0.0, static_cast<double>(n50 - 1));
            const int i0 = static_cast<int>(std::floor(coord));
            const int i1 = std::min(n50 - 1, i0 + 1);
            const double w = coord - static_cast<double>(i0);
            const double v0 = static_cast<double>(m33_50hz[static_cast<size_t>(i0) * kM33Dim + static_cast<size_t>(d)]);
            const double v1 = static_cast<double>(m33_50hz[static_cast<size_t>(i1) * kM33Dim + static_cast<size_t>(d)]);
            colShifted[static_cast<size_t>(i)] = v0 + (v1 - v0) * w;
        }
        if (tau <= 1e-4) {
            for (int i = 0; i < targetN200; ++i) {
                out200[static_cast<size_t>(i) * kM33Dim + static_cast<size_t>(d)] =
                    static_cast<float>(colShifted[static_cast<size_t>(i)]);
            }
        } else {
            qta3rdOrder1DInto(colShifted.data(), targetN200, kDt, tau, filtered);
            for (int i = 0; i < targetN200; ++i) {
                out200[static_cast<size_t>(i) * kM33Dim + static_cast<size_t>(d)] =
                    static_cast<float>(filtered[static_cast<size_t>(i)]);
            }
        }
    }
    return out200;
}

}  // namespace voxfigura

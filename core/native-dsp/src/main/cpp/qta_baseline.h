#pragma once

#include <cstdint>
#include <vector>

namespace voxfigura {

constexpr int kM33Dim = 33;

/**
 * Exact Float64 3rd-order critically damped Xu Yi qTA filter on a 1-D target sequence.
 * Mirrors `engine/m33_qta_baseline.py::qta_3rd_order_1d` closed-form piecewise-constant solver.
 */
std::vector<double> qta3rdOrder1D(const double* targets, int length, double dtSec, double tauSec);

/**
 * Organ-asynchronous zero-lag 3rd-order critically damped qTA baseline at 50 Hz over `(n50, 33)`.
 * Row-major flat float array -> row-major `(n50, 33)` float32 in [-1, 1].
 * Mirrors `engine/m33_qta_baseline.py::compute_m33_qta_baseline_50hz`.
 */
std::vector<float> computeM33QtaBaseline50Hz(
    const float* rawTargets33,
    int n50,
    const uint8_t* isClosure50 = nullptr
);

/**
 * Physiological 3rd-order critically damped qTA upsampling from 50 Hz `(n50, 33)` to 200 Hz `(targetN200, 33)`.
 * Mirrors `engine/m33_qta_baseline.py::qta_filter_m33_50_to_200`.
 */
std::vector<float> qtaFilterM33_50to200(
    const float* m33_50hz,
    int n50,
    int targetN200
);

}  // namespace voxfigura

// SPDX-License-Identifier: GPL-3.0-or-later
// Multi-instance VTL 2.4 handle pool (handles 1..16) and isolated live TDS synthesis pool.
// Companion to vtl24/geometry_bridge.cpp (left unmodified to preserve upstream SHA-256 lock).
#include "VocalTract.h"
#include "TlModel.h"
#include "Synthesizer.h"
#include "TdsModel.h"
#include "Glottis.h"
#include "GeometricGlottis2019.h"
#include "GeometricGlottis2025.h"
#include "TriangularGlottis.h"
#include "Tube.h"
#include "XmlNode.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#if !defined(_WIN32) && !defined(__declspec)
#define __declspec(x) __attribute__((visibility("default")))
#endif
#define POOL_API extern "C" __declspec(dllexport)

namespace {

constexpr int kMaxHandles = 16;

const int kMeshSurfaces[9] = {
    VocalTract::UPPER_COVER_TWOSIDE,
    VocalTract::LOWER_COVER_TWOSIDE,
    VocalTract::UPPER_TEETH_TWOSIDE,
    VocalTract::LOWER_TEETH_TWOSIDE,
    VocalTract::UPPER_LIP_TWOSIDE,
    VocalTract::LOWER_LIP_TWOSIDE,
    VocalTract::TONGUE,
    VocalTract::UVULA_TWOSIDE,
    VocalTract::EPIGLOTTIS_TWOSIDE,
};

struct VtlInstance {
    std::unique_ptr<VocalTract> tract;
    std::unique_ptr<TlModel> tlModel;
    bool lateralFit = true;
    double larynxOffset = 0.0;
    double uvulaContactLift = 0.0;
};

struct VtlSlot {
    std::recursive_mutex mtx;
    bool inUse = false;
    VtlInstance inst;
};

std::mutex g_poolMutex;
std::array<VtlSlot, kMaxHandles> g_slots;

VtlSlot* slotForHandle(int handle) {
    if (handle < 1 || handle > kMaxHandles) return nullptr;
    return &g_slots[static_cast<size_t>(handle - 1)];
}

double crossXZ(const Point3D& a, const Point3D& b, const Point3D& c) {
    return (b.x - a.x) * (c.z - a.z) - (b.z - a.z) * (c.x - a.x);
}

bool heightInTriangle(const Point3D& p, const Point3D* t, double& height) {
    const double d = crossXZ(t[0], t[1], t[2]);
    if (std::abs(d) < 1e-12) return false;
    const double a = crossXZ(p, t[1], t[2]) / d;
    const double b = crossXZ(t[0], p, t[2]) / d;
    const double c = 1.0 - a - b;
    if (a < -1e-9 || b < -1e-9 || c < -1e-9) return false;
    height = a * t[0].y + b * t[1].y + c * t[2].y;
    return true;
}

double contactLift(const Surface& uvula, const Surface& tongue) {
    double lift = 0.0;
    for (int u = 0; u < uvula.numTriangles; ++u) {
        Point3D a[3];
        for (int k = 0; k < 3; ++k) a[k] = uvula.vertex[uvula.triangle[u].vertex[k]].coord;
        for (int t = 0; t < tongue.numTriangles; ++t) {
            Point3D b[3];
            bool dorsal = true;
            for (int k = 0; k < 3; ++k) {
                const auto& v = tongue.vertex[tongue.triangle[t].vertex[k]];
                b[k] = v.coord;
                if (v.rib >= VocalTract::NUM_DYNAMIC_TONGUE_RIBS) dorsal = false;
            }
            if (!dorsal) continue;
            const double aminX = std::min(a[0].x, std::min(a[1].x, a[2].x));
            const double amaxX = std::max(a[0].x, std::max(a[1].x, a[2].x));
            const double bminX = std::min(b[0].x, std::min(b[1].x, b[2].x));
            const double bmaxX = std::max(b[0].x, std::max(b[1].x, b[2].x));
            const double aminZ = std::min(a[0].z, std::min(a[1].z, a[2].z));
            const double amaxZ = std::max(a[0].z, std::max(a[1].z, a[2].z));
            const double bminZ = std::min(b[0].z, std::min(b[1].z, b[2].z));
            const double bmaxZ = std::max(b[0].z, std::max(b[1].z, b[2].z));
            if (amaxX < bminX - 1e-9 || bmaxX < aminX - 1e-9 || amaxZ < bminZ - 1e-9 || bmaxZ < aminZ - 1e-9) {
                continue;
            }
            double y = 0.0;
            for (int k = 0; k < 3; ++k) {
                if (heightInTriangle(a[k], b, y)) lift = std::max(lift, y - a[k].y);
                if (heightInTriangle(b[k], a, y)) lift = std::max(lift, b[k].y - y);
            }
            for (int i = 0; i < 3; ++i) {
                for (int j = 0; j < 3; ++j) {
                    const auto& p = a[i];
                    const auto& q = a[(i + 1) % 3];
                    const auto& r = b[j];
                    const auto& s = b[(j + 1) % 3];
                    const double dx = q.x - p.x;
                    const double dz = q.z - p.z;
                    const double ex = s.x - r.x;
                    const double ez = s.z - r.z;
                    const double den = dx * ez - dz * ex;
                    if (std::abs(den) < 1e-12) continue;
                    const double uVal = ((r.x - p.x) * ez - (r.z - p.z) * ex) / den;
                    const double vVal = ((r.x - p.x) * dz - (r.z - p.z) * dx) / den;
                    if (uVal >= -1e-9 && uVal <= 1.0 + 1e-9 && vVal >= -1e-9 && vVal <= 1.0 + 1e-9) {
                        lift = std::max(lift, r.y + vVal * (s.y - r.y) - p.y - uVal * (q.y - p.y));
                    }
                }
            }
        }
    }
    return lift;
}

void resolveUvulaContact(VtlInstance& inst) {
    VocalTract* tract = inst.tract.get();
    inst.uvulaContactLift = contactLift(tract->surfaces[VocalTract::UVULA_TWOSIDE], tract->surfaces[VocalTract::TONGUE]);
    if (inst.uvulaContactLift < 1e-10) {
        inst.uvulaContactLift = 0.0;
        return;
    }
    for (int id : {VocalTract::UVULA, VocalTract::UVULA_TWOSIDE}) {
        auto& s = tract->surfaces[id];
        for (int r = 0; r < s.numRibs; ++r) {
            for (int j = 0; j < s.numRibPoints; ++j) {
                auto p = s.getVertex(r, j);
                p.y += inst.uvulaContactLift;
                s.setVertex(r, j, p);
            }
        }
    }
    const int anchor = VocalTract::NUM_LARYNX_RIBS + VocalTract::NUM_PHARYNX_RIBS + 1;
    for (int id : {VocalTract::UPPER_COVER, VocalTract::UPPER_COVER_TWOSIDE}) {
        auto& s = tract->surfaces[id];
        for (int r = anchor; r < anchor + 4; ++r) {
            for (int j = 0; j < s.numRibPoints; ++j) {
                auto p = s.getVertex(r, j);
                const double w = 1.0 - (r - anchor) / 4.0;
                p.y += inst.uvulaContactLift * w;
                s.setVertex(r, j, p);
            }
        }
    }
}

void lipContact(Surface& lip, const Surface& obstacle, bool below) {
    for (int i = 0; i < lip.numVertices; ++i) {
        auto p = lip.vertex[i].coord;
        double bound = below ? 1e30 : -1e30;
        bool found = false;
        for (int j = 0; j < obstacle.numTriangles; ++j) {
            Point3D triangle[3];
            for (int k = 0; k < 3; ++k) triangle[k] = obstacle.vertex[obstacle.triangle[j].vertex[k]].coord;
            double height = 0.0;
            if (heightInTriangle(p, triangle, height)) {
                bound = below ? std::min(bound, height) : std::max(bound, height);
                found = true;
            }
        }
        if (found) {
            p.y = below ? std::min(p.y, bound) : std::max(p.y, bound);
            lip.vertex[i].coord = p;
        }
    }
}

void resolveLipContact(VtlInstance& inst) {
    VocalTract* tract = inst.tract.get();
    const auto* v = tract->m10LipShape;
    const bool upper = std::abs(v[0]) + std::abs(v[1]) > 1e-12;
    const bool lower = std::abs(v[2]) + std::abs(v[3]) > 1e-12;
    if (!upper && !lower) return;
    for (int side = 0; side < 2; ++side) {
        auto& u = tract->surfaces[side ? VocalTract::UPPER_LIP_TWOSIDE : VocalTract::UPPER_LIP];
        auto& l = tract->surfaces[side ? VocalTract::LOWER_LIP_TWOSIDE : VocalTract::LOWER_LIP];
        if (upper) lipContact(u, tract->surfaces[VocalTract::LOWER_TEETH_TWOSIDE], false);
        if (lower) lipContact(l, tract->surfaces[VocalTract::UPPER_TEETH_TWOSIDE], true);
        if (lower) lipContact(l, u, true);
        else if (upper) lipContact(u, l, false);
    }
}

int setSectionsInternal(VocalTract* tract, int count) {
    if (!tract || (count != 33 && count != 65 && count != 129 && count != 257) || count > VocalTract::NUM_CENTERLINE_POINTS) {
        return 2;
    }
    tract->m10SectionCount = count;
    tract->m10SectionExponent = count == 33 ? 5 : count == 65 ? 6 : count == 129 ? 7 : 8;
    return 0;
}

int updateTractGeometryLocked(
    VtlInstance& inst,
    const double* params19,
    double lipWidth,
    double* limited19
) {
    VocalTract* tract = inst.tract.get();
    if (!tract || !params19 || !limited19) return 1;
    if (!std::isfinite(lipWidth) || lipWidth < 0.55 || lipWidth > 1.6) return 2;
    for (int i = 0; i < VocalTract::NUM_PARAMS; ++i) {
        if (!std::isfinite(params19[i])) return 2;
    }

    tract->params[VocalTract::TTX].max = 7.5;
    tract->params[VocalTract::TBX].max = 6.5;
    tract->setParams(const_cast<double*>(params19));
    for (int i = 0; i < VocalTract::NUM_PARAMS; ++i) {
        tract->params[i].limitedX = tract->params[i].x;
    }
    tract->calcSurfaces();

    if (std::abs(inst.larynxOffset) > 1e-12) {
        const int ids[] = {
            VocalTract::UPPER_COVER, VocalTract::LOWER_COVER,
            VocalTract::UPPER_COVER_TWOSIDE, VocalTract::LOWER_COVER_TWOSIDE,
        };
        double bottoms[2]{};
        double tops[2]{};
        for (int k = 0; k < 2; ++k) {
            auto& orig = tract->surfaces[ids[k]];
            bottoms[k] = orig.getVertex(0, orig.numRibPoints - 1).y;
            tops[k] = orig.getVertex(VocalTract::NUM_LARYNX_RIBS - 2, orig.numRibPoints - 1).y;
        }
        for (int which : ids) {
            auto& s = tract->surfaces[which];
            const int origIdx = (which == VocalTract::UPPER_COVER || which == VocalTract::UPPER_COVER_TWOSIDE) ? 0 : 1;
            const double top = tops[origIdx];
            const double bottom = bottoms[origIdx];
            for (int r = 0; r < VocalTract::NUM_LARYNX_RIBS - 2; ++r) {
                for (int j = 0; j < s.numRibPoints; ++j) {
                    auto p = s.getVertex(r, j);
                    const double t = std::max(0.0, std::min(1.0, (top - p.y) / (top - bottom)));
                    p.y += inst.larynxOffset * t * t * (3.0 - 2.0 * t);
                    s.setVertex(r, j, p);
                }
            }
        }
    }

    if (std::abs(lipWidth - 1.0) > 1e-9) {
        const int ids[] = {
            VocalTract::UPPER_LIP, VocalTract::LOWER_LIP,
            VocalTract::UPPER_LIP_TWOSIDE, VocalTract::LOWER_LIP_TWOSIDE,
        };
        for (int which : ids) {
            auto& s = tract->surfaces[which];
            for (int r = 0; r < s.numRibs; ++r) {
                for (int j = 0; j < s.numRibPoints; ++j) {
                    auto p = s.getVertex(r, j);
                    double t = std::max(0.0, std::min(1.0, (p.x - 3.5) / 1.4));
                    t = t * t * (3.0 - 2.0 * t);
                    p.z *= 1.0 + (lipWidth - 1.0) * t;
                    s.setVertex(r, j, p);
                }
            }
        }
    }

    const double lateral = std::max(0.0, std::min(1.0, (-params19[VocalTract::TS3] - 0.15) / 0.85));
    if (inst.lateralFit && lateral > 0.0) {
        auto& s = tract->surfaces[VocalTract::TONGUE];
        for (int r = 0; r < 34; ++r) {
            for (int j = 0; j < s.numRibPoints; ++j) {
                const double front = tract->m10FrontWeight[r];
                const double transverse = std::abs(2.0 * j / (s.numRibPoints - 1) - 1.0);
                const double side = std::max(0.0, (transverse - 0.4) / 0.6);
                const double contact = std::max(0.0, 1.0 - transverse / 0.4);
                auto p = s.getVertex(r, j);
                p.y += lateral * front * (0.08 * contact - 0.6 * side * side);
                s.setVertex(r, j, p);
            }
        }
    }

    resolveUvulaContact(inst);
    resolveLipContact(inst);
    tract->refreshM10Geometry();
    tract->calcCenterLine();
    tract->calcCrossSections();

    for (int i = 0; i < tract->m10SectionCount; ++i) {
        const double* up = tract->m10Upper[i];
        const double* lo = tract->m10Lower[i];
        bool open = false;
        for (int j = 0; j < VocalTract::NUM_PROFILE_SAMPLES; ++j) {
            if (std::abs(up[j]) < 100.0 && std::abs(lo[j]) < 100.0 && up[j] - lo[j] > 0.000001) {
                open = true;
            }
        }
        if (!open) {
            tract->crossSection[i].area = 0.0;
            tract->crossSection[i].circ = 0.0;
        }
    }
    tract->crossSectionsToTubeSections();
    for (int i = 0; i < VocalTract::NUM_PARAMS; ++i) {
        limited19[i] = tract->params[i].limitedX;
    }
    return 0;
}

constexpr int kMaxLiveSlots = 8;

struct LiveSynthInstance {
    VtlInstance geom;
    std::array<std::unique_ptr<Glottis>, 3> glottises;
    Glottis* activeGlottis = nullptr;
    std::unique_ptr<TdsModel> tds;
    std::unique_ptr<Synthesizer> synth;
    Tube curTube;
    bool tubeInit = false;
    long long sampleOffset = 0;
    double peakEma = 0.0;
    double prevGainScale = 1.0;
    double shimmerPhase = 0.0;
    uint32_t shimmerRng = 20261120u;
    double shimmerGain = 1.0;

    void releaseAll() {
        synth.reset();
        tds.reset();
        activeGlottis = nullptr;
        for (auto& g : glottises) g.reset();
        geom.tract.reset();
        geom.tlModel.reset();
        geom.lateralFit = true;
        geom.larynxOffset = 0.0;
        geom.uvulaContactLift = 0.0;
        tubeInit = false;
        sampleOffset = 0;
        peakEma = 0.0;
        prevGainScale = 1.0;
        shimmerPhase = 0.0;
        shimmerRng = 20261120u;
        shimmerGain = 1.0;
    }
};

struct LiveSynthSlot {
    std::mutex mtx;
    bool inUse = false;
    LiveSynthInstance live;
};

std::mutex g_livePoolMutex;
std::array<LiveSynthSlot, kMaxLiveSlots> g_liveSlots;

LiveSynthSlot* liveSlotForHandle(int handle) {
    if (handle < 1 || handle > kMaxLiveSlots) return nullptr;
    return &g_liveSlots[static_cast<size_t>(handle - 1)];
}

double clampVal(double v, double lo, double hi) {
    if (!std::isfinite(v)) return 0.5 * (lo + hi);
    return std::max(lo, std::min(hi, v));
}

double softLimitVal(double x) {
    const double knee = 0.85;
    const double ceiling = 0.96;
    const double ax = std::abs(x);
    if (ax <= knee) return x;
    const double head = ceiling - knee;
    return std::copysign(knee + head * std::tanh((ax - knee) / head), x);
}

}  // namespace

POOL_API int vtl_h_lock(int handle) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return 1;
    slot->mtx.lock();
    return 0;
}

POOL_API int vtl_h_unlock(int handle) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return 1;
    slot->mtx.unlock();
    return 0;
}

POOL_API int vtl_h_open(const char* file, int sections) {
    if (!file) return -1;
    int reservedIdx = -1;
    {
        std::lock_guard<std::mutex> poolLock(g_poolMutex);
        for (int idx = 0; idx < kMaxHandles; ++idx) {
            VtlSlot& slot = g_slots[static_cast<size_t>(idx)];
            if (!slot.inUse) {
                slot.inUse = true;
                reservedIdx = idx;
                break;
            }
        }
    }
    if (reservedIdx < 0) {
        return 0;  // Pool exhausted
    }
    VtlSlot& slot = g_slots[static_cast<size_t>(reservedIdx)];
    auto releaseReservation = [&]() {
        std::lock_guard<std::mutex> poolLock(g_poolMutex);
        std::lock_guard<std::recursive_mutex> slotLock(slot.mtx);
        slot.inst.tract.reset();
        slot.inst.tlModel.reset();
        slot.inUse = false;
    };
    try {
        auto created = std::unique_ptr<VocalTract>(new VocalTract());
        created->readFromXml(file);
        if (setSectionsInternal(created.get(), sections) != 0) {
            releaseReservation();
            return -2;
        }
        created->calculateAll();
        std::lock_guard<std::recursive_mutex> slotLock(slot.mtx);
        slot.inst.tract = std::move(created);
        slot.inst.tlModel.reset();
        slot.inst.lateralFit = true;
        slot.inst.larynxOffset = 0.0;
        slot.inst.uvulaContactLift = 0.0;
        return reservedIdx + 1;
    } catch (...) {
        releaseReservation();
        return -1;
    }
}

POOL_API void vtl_h_close(int handle) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return;
    std::lock_guard<std::mutex> poolLock(g_poolMutex);
    std::lock_guard<std::recursive_mutex> slotLock(slot->mtx);
    slot->inst.tract.reset();
    slot->inst.tlModel.reset();
    slot->inst.lateralFit = true;
    slot->inst.larynxOffset = 0.0;
    slot->inst.uvulaContactLift = 0.0;
    slot->inUse = false;
}

POOL_API int vtl_h_set_sections(int handle, int count) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return 1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    return setSectionsInternal(slot->inst.tract.get(), count);
}

POOL_API int vtl_h_set_manual_root(int handle, int manual) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return 1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract || (manual != 0 && manual != 1)) return 1;
    tract->anatomy.automaticTongueRootCalc = (manual == 0);
    return 0;
}

POOL_API int vtl_h_set_lateral_fit(int handle, int enabled) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return 1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    if (!slot->inst.tract) return 1;
    slot->inst.lateralFit = (enabled != 0);
    return 0;
}

POOL_API int vtl_h_set_controls(
    int handle,
    double larynxOffset,
    double tx,
    double ty,
    double ux,
    double uy,
    double lx,
    double ly
) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return 1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract) return 1;
    if (!std::isfinite(larynxOffset) || larynxOffset < -1.0 || larynxOffset > 1.0) return 2;
    if (!std::isfinite(tx) || !std::isfinite(ty) || tx < -0.5 || tx > 0.5 || ty < -0.8 || ty > 0.8) return 2;
    const double lipVals[] = {ux, uy, lx, ly};
    for (double v : lipVals) {
        if (!std::isfinite(v) || v < -0.8 || v > 0.8) return 2;
    }
    slot->inst.larynxOffset = larynxOffset;
    tract->m10SurfaceX = tx;
    tract->m10SurfaceY = ty;
    for (int i = 0; i < 4; ++i) tract->m10LipShape[i] = lipVals[i];
    return 0;
}

POOL_API int vtl_h_update(int handle, const double* params19, double lipWidth, double* limited19) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return 1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    return updateTractGeometryLocked(slot->inst, params19, lipWidth, limited19);
}

POOL_API int vtl_h_contours(int handle, int* counts9, double* xyOut, int maxDoubles) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return -1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract || !counts9) return -1;

    static const int original[9] = {
        VocalTract::UPPER_COVER, VocalTract::LOWER_COVER,
        VocalTract::UPPER_TEETH, VocalTract::LOWER_TEETH,
        VocalTract::UPPER_LIP, VocalTract::LOWER_LIP,
        VocalTract::TONGUE, VocalTract::UVULA, VocalTract::EPIGLOTTIS,
    };

    int totalPts = 0;
    for (int which = 0; which < 9; ++which) {
        Surface& s = tract->surfaces[original[which]];
        const bool across = (which >= 2 && which <= 5);
        const int n = across ? s.numRibPoints : s.numRibs;
        counts9[which] = n;
        totalPts += n;
    }
    if (!xyOut) return totalPts;
    if (maxDoubles < totalPts * 2) return -2;

    int cursor = 0;
    for (int which = 0; which < 9; ++which) {
        Surface& s = tract->surfaces[original[which]];
        const bool across = (which >= 2 && which <= 5);
        const int n = counts9[which];
        for (int i = 0; i < n; ++i) {
            const auto p = across
                ? s.getVertex(s.numRibs - 1, i)
                : s.getVertex(i, which == 6 ? s.numRibPoints / 2 : s.numRibPoints - 1);
            xyOut[cursor++] = p.x;
            xyOut[cursor++] = p.y;
        }
    }
    return totalPts;
}

POOL_API int vtl_h_mesh_counts(int handle, int which, int* counts4) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot || which < 0 || which >= 9 || !counts4) return 1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract) return 1;
    Surface& s = tract->surfaces[kMeshSurfaces[which]];
    counts4[0] = s.numVertices;
    counts4[1] = s.numTriangles;
    counts4[2] = s.numRibs;
    counts4[3] = s.numRibPoints;
    return 0;
}

POOL_API int vtl_h_mesh(int handle, int which, double* xyz, int* triangles, int* counts4) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot || which < 0 || which >= 9 || !counts4) return 1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract) return 1;
    Surface& s = tract->surfaces[kMeshSurfaces[which]];
    counts4[0] = s.numVertices;
    counts4[1] = s.numTriangles;
    counts4[2] = s.numRibs;
    counts4[3] = s.numRibPoints;
    if (xyz) {
        for (int i = 0; i < s.numVertices; ++i) {
            xyz[3 * i] = s.vertex[i].coord.x;
            xyz[3 * i + 1] = s.vertex[i].coord.y;
            xyz[3 * i + 2] = s.vertex[i].coord.z;
        }
    }
    if (triangles) {
        for (int i = 0; i < s.numTriangles; ++i) {
            for (int j = 0; j < 3; ++j) {
                triangles[3 * i + j] = s.triangle[i].vertex[j];
            }
        }
    }
    return 0;
}

POOL_API int vtl_h_sections(int handle, double* center5, double* rawAreas, double* tubeAreas50) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return -1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract) return -1;
    const int nSec = tract->m10SectionCount;
    if (center5 && rawAreas) {
        for (int i = 0; i < nSec; ++i) {
            const auto& c = tract->centerLine[i];
            center5[5 * i] = c.point.x;
            center5[5 * i + 1] = c.point.y;
            center5[5 * i + 2] = c.pos;
            center5[5 * i + 3] = c.normal.x;
            center5[5 * i + 4] = c.normal.y;
            rawAreas[i] = tract->crossSection[i].area;
        }
    }
    if (tubeAreas50) {
        for (int i = 0; i < VocalTract::NUM_TUBE_SECTIONS; ++i) {
            tubeAreas50[i] = tract->tubeSection[i].area;
        }
    }
    return nSec;
}

POOL_API int vtl_h_profile(int handle, int section, double* upper96, double* lower96) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return -1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract || section < 0 || section >= tract->m10SectionCount || !upper96 || !lower96) return -1;
    for (int j = 0; j < VocalTract::NUM_PROFILE_SAMPLES; ++j) {
        upper96[j] = tract->m10Upper[section][j];
        lower96[j] = tract->m10Lower[section][j];
    }
    return VocalTract::NUM_PROFILE_SAMPLES;
}

POOL_API int vtl_h_tube(int handle, double* lengths50, double* areas50, int* articulators50, double* extras3) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return 1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract) return 1;
    Tube tube;
    tract->getTube(&tube);
    for (int i = 0; i < Tube::NUM_PHARYNX_MOUTH_SECTIONS; ++i) {
        const auto& s = tube.pharynxMouthSections[i];
        if (lengths50) lengths50[i] = s.length_cm;
        if (areas50) areas50[i] = s.area_cm2;
        if (articulators50) articulators50[i] = static_cast<int>(s.articulator);
    }
    if (extras3) {
        extras3[0] = tract->incisorPos_cm;
        extras3[1] = tract->nasalPortArea_cm2;
        extras3[2] = tract->params[VocalTract::TS3].x;
    }
    return 0;
}

POOL_API int vtl_h_nasal(int handle, double* lengths19, double* areas19, double* port2) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot) return -1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract) return -1;
    Tube tube;
    tract->getTube(&tube);
    for (int i = 0; i < Tube::NUM_NOSE_SECTIONS; ++i) {
        if (lengths19) lengths19[i] = tube.noseSections[i].length_cm;
        if (areas19) areas19[i] = tube.noseSections[i].area_cm2;
    }
    if (port2) {
        port2[0] = tract->nasalPortPos_cm;
        port2[1] = tract->nasalPortArea_cm2;
    }
    return Tube::NUM_NOSE_SECTIONS;
}

POOL_API int vtl_h_transfer(int handle, int n, double* mag, double* phase) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot || n < 16 || !mag || !phase) return 1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract) return 1;
    if (!slot->inst.tlModel) {
        slot->inst.tlModel.reset(new TlModel());
    }
    TlModel* model = slot->inst.tlModel.get();
    tract->getTube(&model->tube);
    model->tube.resetGlottisSections(0.0);
    ComplexSignal spectrum;
    model->getSpectrum(TlModel::FLOW_SOURCE_TF, &spectrum, n, Tube::FIRST_PHARYNX_SECTION);
    for (int i = 0; i < n; ++i) {
        mag[i] = spectrum.getMagnitude(i);
        phase[i] = spectrum.getPhase(i);
    }
    return 0;
}

POOL_API int vtl_h_metrics(int handle, double* out7) {
    VtlSlot* slot = slotForHandle(handle);
    if (!slot || !out7) return 1;
    std::lock_guard<std::recursive_mutex> lock(slot->mtx);
    VocalTract* tract = slot->inst.tract.get();
    if (!tract) return 1;
    out7[0] = slot->inst.uvulaContactLift;
    out7[1] = tract->m10BladeRib;
    out7[2] = tract->m10SurfaceRib;
    out7[3] = tract->m10SideRibs[0];
    out7[4] = tract->m10SideRibs[1];
    out7[5] = tract->m10SideRibs[2];
    out7[6] = static_cast<double>(VocalTract::M10_FLOOR_RIB);
    return 0;
}

POOL_API int vtl_live_open(const char* speakerFile) {
    if (!speakerFile) return -1;
    int reservedIdx = -1;
    {
        std::lock_guard<std::mutex> poolLock(g_livePoolMutex);
        for (int idx = 0; idx < kMaxLiveSlots; ++idx) {
            LiveSynthSlot& slot = g_liveSlots[static_cast<size_t>(idx)];
            if (!slot.inUse) {
                slot.inUse = true;
                reservedIdx = idx;
                break;
            }
        }
    }
    if (reservedIdx < 0) {
        return 0;
    }
    LiveSynthSlot& slot = g_liveSlots[static_cast<size_t>(reservedIdx)];
    std::unique_lock<std::mutex> lock(slot.mtx);
    auto releaseLive = [&]() {
        slot.live.releaseAll();
        if (lock.owns_lock()) {
            lock.unlock();
        }
        std::lock_guard<std::mutex> poolLock(g_livePoolMutex);
        slot.inUse = false;
    };
    try {
        slot.live.geom.tract.reset(new VocalTract());
        slot.live.glottises[0].reset(new GeometricGlottis2025());
        slot.live.glottises[1].reset(new GeometricGlottis2019());
        slot.live.glottises[2].reset(new TriangularGlottis());

        int selectedGlottis = 0;
        std::vector<XmlError> xmlErrors;
        std::unique_ptr<XmlNode> rootNode(xmlParseFile(std::string(speakerFile), "speaker", &xmlErrors));
        if (!rootNode) {
            releaseLive();
            return -1;
        }
        XmlNode* gm = rootNode->getChildElement("glottis_models");
        if (gm) {
            for (size_t i = 0; i < gm->childElement.size(); ++i) {
                XmlNode* gn = gm->childElement[i];
                const std::string gType = gn->getAttributeString("type");
                for (size_t j = 0; j < slot.live.glottises.size(); ++j) {
                    if (gType == slot.live.glottises[j]->getName()) {
                        if (gn->getAttributeInt("selected") == 1) {
                            selectedGlottis = static_cast<int>(j);
                        }
                        slot.live.glottises[j]->readFromXml(*gn);
                        for (auto& sp : slot.live.glottises[j]->staticParams) {
                            if (sp.abbr == "jitter" || sp.name == "Jitter") {
                                sp.x = 0.0;
                            }
                        }
                        break;
                    }
                }
            }
        }
        rootNode.reset();

        slot.live.geom.tract->readFromXml(speakerFile);
        setSectionsInternal(slot.live.geom.tract.get(), 65);
        slot.live.geom.tract->calculateAll();
        slot.live.tds.reset(new TdsModel());
        slot.live.synth.reset(new Synthesizer());
        slot.live.activeGlottis = slot.live.glottises[static_cast<size_t>(selectedGlottis)].get();
        slot.live.synth->init(slot.live.activeGlottis, slot.live.geom.tract.get(), slot.live.tds.get());
        slot.live.tubeInit = false;
        slot.live.sampleOffset = 0;
        slot.live.peakEma = 0.0;
        slot.live.prevGainScale = -1.0;
        slot.live.shimmerPhase = 0.0;
        slot.live.shimmerRng = 20261120u;
        slot.live.shimmerGain = 1.0;
        slot.live.geom.lateralFit = true;
        slot.live.geom.larynxOffset = 0.0;
        slot.live.geom.uvulaContactLift = 0.0;
        return reservedIdx + 1;
    } catch (...) {
        releaseLive();
        return -1;
    }
}

POOL_API void vtl_live_close(int liveHandle) {
    LiveSynthSlot* slot = liveSlotForHandle(liveHandle);
    if (!slot) return;
    std::lock_guard<std::mutex> poolLock(g_livePoolMutex);
    std::lock_guard<std::mutex> lock(slot->mtx);
    slot->live.releaseAll();
    slot->inUse = false;
}

POOL_API int vtl_live_pull(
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
) {
    LiveSynthSlot* slot = liveSlotForHandle(liveHandle);
    if (!slot || !params19 || !outPcm) return -1;
    std::lock_guard<std::mutex> lock(slot->mtx);
    LiveSynthInstance& live = slot->live;
    if (!live.geom.tract || !live.synth || !live.activeGlottis) return -1;

    const int nBlocks = std::max(1, std::min(12, blocks));
    constexpr int kBlockSamples = 960;
    const int totalSamples = nBlocks * kBlockSamples;
    if (maxSamples < totalSamples) return -2;

    std::array<double, VocalTract::NUM_PARAMS> safeParams{};
    for (int i = 0; i < VocalTract::NUM_PARAMS; ++i) {
        safeParams[i] = std::isfinite(params19[i]) ? params19[i] : live.geom.tract->params[i].neutral;
    }

    const double safeLipW = clampVal(lipWidth, 0.55, 1.6);
    const double safeLarH = clampVal(larynxHeight, -1.0, 1.0);
    const double safeTx = ts2 ? clampVal(ts2[0], -0.5, 0.5) : 0.0;
    const double safeTy = ts2 ? clampVal(ts2[1], -0.8, 0.8) : 0.0;

    live.geom.tract->anatomy.automaticTongueRootCalc = (manualRoot == 0);
    live.geom.larynxOffset = safeLarH;
    live.geom.tract->m10SurfaceX = safeTx;
    live.geom.tract->m10SurfaceY = safeTy;
    for (int i = 0; i < 4; ++i) {
        live.geom.tract->m10LipShape[i] = ls4 ? clampVal(ls4[i], -0.8, 0.8) : 0.0;
    }

    std::array<double, VocalTract::NUM_PARAMS> limited{};
    const int geomRc = updateTractGeometryLocked(live.geom, safeParams.data(), safeLipW, limited.data());
    if (geomRc != 0) return -3;

    Tube targetTube;
    live.geom.tract->getTube(&targetTube);

    std::array<double, Glottis::MAX_CONTROL_PARAMS> g{};
    const auto& cps = live.activeGlottis->controlParams;
    const int ng = std::min(static_cast<int>(cps.size()), Glottis::MAX_CONTROL_PARAMS);
    for (int k = 0; k < ng; ++k) g[static_cast<size_t>(k)] = cps[static_cast<size_t>(k)].neutral;

    const double clampedPressurePa = std::isfinite(pressurePa) ? clampVal(pressurePa, 0.0, 1600.0) : 0.0;
    const bool voiceless = (hasGlottis8 != 0 && glottis8 && glottis8[4] <= 0.0);
    const double effF0 = voiceless ? 125.0 : (std::isfinite(f0Hz) ? f0Hz : 125.0);
    const double shimmerPct = (hasGlottis8 != 0 && glottis8 && std::isfinite(glottis8[7]))
        ? clampVal(glottis8[7], 0.0, 100.0)
        : 0.0;

    auto findByAbbr = [&](const char* abbr) -> int {
        for (int k = 0; k < ng; ++k) {
            if (cps[static_cast<size_t>(k)].abbr == abbr) return k;
        }
        return -1;
    };

    if (ng > 0) g[0] = effF0;
    if (ng > 1) g[1] = clampedPressurePa * 10.0;
    if (hasGlottis8 != 0 && glottis8) {
        static const char* kSlotAbbrs[7] = {
            "x_bottom", "x_top", "chink_area", "lag", "rel_amp", "pulse_shape", "flutter"
        };
        for (int i = 0; i < 7; ++i) {
            const int idx = findByAbbr(kSlotAbbrs[i]);
            if (idx >= 0 && std::isfinite(glottis8[i])) {
                g[static_cast<size_t>(idx)] = glottis8[i];
            }
        }
    }
    for (int k = 0; k < ng; ++k) {
        g[static_cast<size_t>(k)] = clampVal(
            g[static_cast<size_t>(k)],
            cps[static_cast<size_t>(k)].min,
            cps[static_cast<size_t>(k)].max
        );
    }

    if (resetReq != 0 || !live.tubeInit) {
        live.curTube = targetTube;
        live.tubeInit = true;
        live.synth->reset();
        std::vector<double> dummy;
        live.synth->addChunk(g.data(), &live.curTube, 0, dummy);
        live.sampleOffset = 0;
        live.peakEma = 0.0;
        live.prevGainScale = -1.0;
        live.shimmerPhase = 0.0;
        live.shimmerRng = 20261120u;
        live.shimmerGain = 1.0;
    }

    double tgtNasal = 0.0, tgtInc = 0.0, tgtTs3 = 0.0;
    targetTube.getAuxParams(tgtNasal, tgtInc, tgtTs3);

    std::vector<double> blockAudio;
    std::array<double, kBlockSamples> buf{};

    for (int b = 0; b < nBlocks; ++b) {
        for (int s = 0; s < Tube::NUM_PHARYNX_MOUTH_SECTIONS; ++s) {
            live.curTube.pharynxMouthSections[s].length_cm +=
                0.4 * (targetTube.pharynxMouthSections[s].length_cm - live.curTube.pharynxMouthSections[s].length_cm);
            live.curTube.pharynxMouthSections[s].area_cm2 +=
                0.4 * (targetTube.pharynxMouthSections[s].area_cm2 - live.curTube.pharynxMouthSections[s].area_cm2);
            live.curTube.pharynxMouthSections[s].area_cm2 =
                std::max(Tube::MIN_AREA_CM2, live.curTube.pharynxMouthSections[s].area_cm2);
            live.curTube.pharynxMouthSections[s].volume_cm3 =
                live.curTube.pharynxMouthSections[s].area_cm2 * live.curTube.pharynxMouthSections[s].length_cm;
            live.curTube.pharynxMouthSections[s].articulator = targetTube.pharynxMouthSections[s].articulator;
        }
        double curNasal = 0.0, curInc = 0.0, curTs3 = 0.0;
        live.curTube.getAuxParams(curNasal, curInc, curTs3);
        live.curTube.setAuxParams(
            curNasal + 0.4 * (tgtNasal - curNasal),
            curInc + 0.4 * (tgtInc - curInc),
            curTs3 + 0.4 * (tgtTs3 - curTs3)
        );
        live.curTube.calcPositions();

        blockAudio.clear();
        live.synth->addChunk(g.data(), &live.curTube, kBlockSamples, blockAudio);

        double blkPeak = 0.0;
        for (int i = 0; i < kBlockSamples; ++i) {
            double v = (i < static_cast<int>(blockAudio.size()) && std::isfinite(blockAudio[static_cast<size_t>(i)]))
                ? blockAudio[static_cast<size_t>(i)]
                : 0.0;
            if (shimmerPct > 1e-4 && !voiceless && clampedPressurePa > 0.0) {
                live.shimmerPhase += std::max(20.0, effF0) / 48000.0;
                if (live.shimmerPhase >= 1.0) {
                    live.shimmerPhase -= std::floor(live.shimmerPhase);
                    live.shimmerRng += 0x6d2b79f5u;
                    uint32_t t = (live.shimmerRng ^ (live.shimmerRng >> 15)) * (1u | live.shimmerRng);
                    t = (t + (t ^ (t >> 7)) * (61u | t)) ^ t;
                    const double u = static_cast<double>(t ^ (t >> 14)) / 2147483648.0 - 1.0;
                    live.shimmerGain = clampVal(1.0 + 0.005 * shimmerPct * u, 0.35, 1.65);
                }
                v *= live.shimmerGain;
            } else {
                live.shimmerGain = 1.0;
            }
            const long long globalPos = live.sampleOffset + i;
            double env = 1.0;
            if (globalPos < 2400) {
                const double phase = std::min(1.0, std::max(0.0, static_cast<double>(globalPos) / 2399.0));
                env = 0.5 - 0.5 * std::cos(M_PI * phase);
            }
            v = (clampedPressurePa <= 0.0) ? 0.0 : (std::tanh(v * 4.0 * 0.82) * 0.9 * env);
            buf[static_cast<size_t>(i)] = v;
            blkPeak = std::max(blkPeak, std::abs(v));
        }

        if (clampedPressurePa > 0.0 && peakGain != 0) {
            live.peakEma = (live.peakEma > 0.0) ? std::max(blkPeak, live.peakEma * 0.992) : blkPeak;
            if (live.peakEma > 1e-4) {
                const double targetScale = std::min(2.2, 0.80 / std::max(0.12, live.peakEma));
                const double startScale = (live.prevGainScale > 0.0) ? live.prevGainScale : targetScale;
                for (int i = 0; i < kBlockSamples; ++i) {
                    const double alpha = static_cast<double>(i) / static_cast<double>(std::max(1, kBlockSamples - 1));
                    const double gain = startScale + (targetScale - startScale) * alpha;
                    buf[static_cast<size_t>(i)] = softLimitVal(buf[static_cast<size_t>(i)] * gain);
                }
                live.prevGainScale = targetScale;
            }
        }

        const int outBase = b * kBlockSamples;
        for (int i = 0; i < kBlockSamples; ++i) {
            double v = buf[static_cast<size_t>(i)];
            if (!std::isfinite(v)) v = 0.0;
            outPcm[outBase + i] = static_cast<float>(std::max(-0.98, std::min(0.98, v)));
        }
        live.sampleOffset += kBlockSamples;
    }

    return totalSamples;
}

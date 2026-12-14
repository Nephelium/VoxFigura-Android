cmake_minimum_required(VERSION 3.22.1)
if(POLICY CMP0156)
    cmake_policy(SET CMP0156 NEW)
endif()
project(voxfigura_native LANGUAGES CXX)

add_library(vtl_geo SHARED
    vtl24/geometry_bridge.cpp
    vtl_pool_bridge.cpp
    vtl24/vtl_constants_def.cpp
    vtl24/Geometry.cpp
    vtl24/Surface.cpp
    vtl24/VocalTract.cpp
    vtl24/Tube.cpp
    vtl24/Splines.cpp
    vtl24/XmlNode.cpp
    vtl24/XmlHelper.cpp
    vtl24/Dsp.cpp
    vtl24/Signal.cpp
    vtl24/IirFilter.cpp
    vtl24/Constants.cpp
    vtl24/TlModel.cpp
    vtl24/Matrix2x2.cpp
    vtl24/Synthesizer.cpp
    vtl24/TdsModel.cpp
    vtl24/Glottis.cpp
    vtl24/GeometricGlottis2019.cpp
    vtl24/GeometricGlottis2025.cpp
    vtl24/TriangularGlottis.cpp
    vtl24/LfPulse.cpp
    vtl24/GesturalScore.cpp
    vtl24/TimeFunction.cpp
    vtl24/Sampa.cpp
    vtl24/SegmentSequence.cpp
)

set_target_properties(vtl_geo PROPERTIES
    CXX_STANDARD 14
    CXX_STANDARD_REQUIRED ON
)

target_compile_definitions(vtl_geo PRIVATE
    _USE_MATH_DEFINES
)

target_compile_options(vtl_geo PRIVATE
    -O3
    -ffp-contract=off
    -fvisibility=hidden
    -iquote ${CMAKE_CURRENT_SOURCE_DIR}/vtl24
    -include ${CMAKE_CURRENT_SOURCE_DIR}/vtl24_visibility.h
    -Wno-unused-parameter
    -Wno-sign-compare
    -Wno-reorder
    -Wno-unused-variable
    -Wno-deprecated-declarations
)

# Android 15/16 16 KB page-size alignment
target_link_options(vtl_geo PRIVATE
    "-Wl,-z,max-page-size=16384"
)

add_library(voxfigura_native SHARED
    qta_baseline.cpp
    v5_vocoder_dsp.cpp
    m33_phonation_morph.cpp
    voxfigura_native.cpp
)

set_target_properties(voxfigura_native PROPERTIES
    CXX_STANDARD 17
    CXX_STANDARD_REQUIRED ON
)

target_compile_options(voxfigura_native PRIVATE
    -O3
    -ffp-contract=off
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -Wall
    -Wextra
)

target_link_options(voxfigura_native PRIVATE
    "-Wl,-z,max-page-size=16384"
)

find_library(log-lib log)
target_link_libraries(voxfigura_native vtl_geo ${log-lib})

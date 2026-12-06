#pragma once
#include <cstdint>
#include <vector>

namespace collector {

struct RingMotionResult {
    float dx = 0.0f;      // shift from prev -> curr: curr(x,y) ~= prev(x - dx, y - dy)
    float dy = 0.0f;
    float borderSad = 999.0f;
    float dR = 0.0f;      // mean illumination delta (curr - prev) on clean collar
    float dG = 0.0f;
    float dB = 0.0f;
};

// Mode 1: Erase / Cover (style: 0=Ambient Harmonic Fill, 1=Solid Color, 2=Gaussian Blur Cover)
void applyEraseCover(
    uint8_t* rgb24,
    const uint8_t* binaryMask,
    const uint8_t* featherMask,
    int w, int h,
    int style,
    uint8_t solidR, uint8_t solidG, uint8_t solidB
);

// Mode 2: Mosaic pixelation inside mask
void applyMosaic(
    uint8_t* rgb24,
    const uint8_t* binaryMask,
    const uint8_t* featherMask,
    int w, int h,
    int blockSize
);

// Estimate background translation (dx, dy) & illumination shift from clean border ring around mask
RingMotionResult estimateRingMotion(
    const uint8_t* prevRgb,
    const uint8_t* currRgb,
    const uint8_t* binaryMask,
    int w, int h,
    int maxShift = 18
);

// Borrow real uncovered clean background pixels from motion-aligned history frames.
// Modifies currRgb and in-place clears recovered pixels in effectiveMask.
// Returns remaining hole pixel count.
int temporalBorrowCleanPixels(
    uint8_t* currRgb,
    uint8_t* effectiveMask,
    const std::vector<const uint8_t*>& histRgbs,
    const std::vector<const uint8_t*>& histMasks,
    int w, int h
);

// Harmonic / Poisson boundary color & lighting seam correction + feathered composite.
// Writes seamless result into outRgb (which may alias origRgb).
void harmonicSeamBlend(
    const uint8_t* origRgb,
    const uint8_t* inpaintedRgb,
    const uint8_t* binaryMask,
    const uint8_t* featherMask,
    int w, int h,
    int iterations,
    uint8_t* outRgb
);

// Warp previous inpainted ROI by (dx, dy) + exposure adaptation + harmonic seam lock onto currRgb.
void warpAndAdaptPatch(
    const uint8_t* prevInpaintedRgb,
    uint8_t* currRgb,
    const uint8_t* binaryMask,
    const uint8_t* featherMask,
    int w, int h,
    float dx, float dy,
    float dR, float dG, float dB
);

// Temporally blend newly inpainted MI-GAN keyframe with warped previous frame inside mask
void blendTemporalKeyframe(
    const uint8_t* prevInpaintedRgb,
    uint8_t* newInpaintedRgb,
    const uint8_t* binaryMask,
    int w, int h,
    float dx, float dy,
    float newWeight
);

} // namespace collector

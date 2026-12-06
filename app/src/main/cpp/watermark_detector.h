#pragma once
#include <cstdint>
#include <vector>

namespace collector {

struct DetectedCandidate {
    float normX;
    float normY;
    float normW;
    float normH;
    float confidence;
    int motionType; // 0 = STATIC, 1 = JUMPING, 2 = MOVING
    int seedFrameIdx;
};

struct GradientTemplatePoint {
    int16_t dx;
    int16_t dy;
    float gx;
    float gy;
};

struct GradientTemplate {
    int width = 0;
    int height = 0;
    float normT = 0.0f;
    std::vector<GradientTemplatePoint> points;
};

struct MatchResult {
    int x = 0;
    int y = 0;
    float score = 0.0f;
};

// Auto-detect static watermarks from N grayscale frames (all w x h)
std::vector<DetectedCandidate> detectStaticWatermarks(
    const std::vector<const uint8_t*>& frames,
    int w, int h
);

// Auto-detect moving / corner-hopping watermarks across N grayscale frames
std::vector<DetectedCandidate> detectMovingWatermarks(
    const std::vector<const uint8_t*>& frames,
    int w, int h,
    const std::vector<DetectedCandidate>& existingStatic
);

// Extract a tight pixel-accurate silhouette mask (255 = watermark to remove, 0 = clean background)
// from K aligned RGB24 crops of size (roiW x roiH), restricted inside inner box (bx, by, bw, bh).
void refineWatermarkMask(
    const std::vector<const uint8_t*>& alignedRgbFrames,
    int roiW, int roiH,
    int bx, int by, int bw, int bh,
    int dilatePx,
    uint8_t* outBinaryMask,   // 0 or 255
    uint8_t* outFeatherMask   // 0..255 smooth outer feather
);

// Build sparse signed-gradient template from one or more aligned grayscale patches (pw x ph)
GradientTemplate buildGradientTemplate(
    const std::vector<const uint8_t*>& alignedGrayPatches,
    int pw, int ph,
    int maxPoints = 420
);

// Evaluate gradient NCC score [-1..1] at exact top-left (ox, oy) in frame (imgW x imgH)
float matchTemplateAt(
    const GradientTemplate& tmpl,
    const uint8_t* frameGray,
    int imgW, int imgH,
    int ox, int oy
);

// Coarse-to-fine search for template inside [minX..maxX] x [minY..maxY]
MatchResult searchTemplateInRegion(
    const GradientTemplate& tmpl,
    const uint8_t* frameGray,
    int imgW, int imgH,
    int minX, int minY, int maxX, int maxY,
    int coarseStep = 4
);

// Build 3px feathered alpha mask from binary mask (255 = masked, 0 = clean)
void buildFeatherMask(const uint8_t* binaryMask, int w, int h, int featherRadius, uint8_t* outFeather);

} // namespace collector

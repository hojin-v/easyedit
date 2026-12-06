#pragma once
#include <cstdint>

namespace collector {

struct Yuv420View {
    uint8_t* y;
    uint8_t* u;
    uint8_t* v;
    int width;
    int height;
    int yRowStride;
    int uRowStride;
    int vRowStride;
    int uPixelStride;
    int vPixelStride;
};

// Direct fast YUV420 crop & copy (even-aligned cropX, cropY, cropW, cropH)
void copyCropYuv420(
    const Yuv420View& src,
    const Yuv420View& dst,
    int cropX, int cropY,
    int cropW, int cropH
);

// Extract local ROI from YUV420 into interleaved RGB24 [rw * rh * 3]
void extractYuvRoiToRgb24(
    const Yuv420View& src,
    int rx, int ry, int rw, int rh,
    uint8_t* outRgb24
);

// Write interleaved RGB24 [rw * rh * 3] back into YUV420 ONLY where alphaMask > 0 (0..255).
// Uses smooth alpha blending so unmasked pixels remain bit-for-bit untouched.
void writeRgb24RoiToYuv(
    const Yuv420View& dst,
    int rx, int ry, int rw, int rh,
    const uint8_t* rgb24,
    const uint8_t* alphaMask
);

// Convert interleaved RGB24 [w*h*3] to planar CHW RGB [3 * w * h] for MI-GAN ONNX input
void rgb24ToPlanarChw(const uint8_t* rgb24, int w, int h, uint8_t* outChw);

// Convert planar CHW RGB [3 * w * h] from MI-GAN ONNX output to interleaved RGB24 [w*h*3]
void planarChwToRgb24(const uint8_t* chw, int w, int h, uint8_t* outRgb24);

// Convert ARGB_8888 (Android Bitmap) to RGB24 and vice versa
void rgba8888ToRgb24(const uint8_t* rgba, int w, int h, uint8_t* outRgb24);
void rgb24ToRgba8888(const uint8_t* rgb24, int w, int h, uint8_t* outRgba);

// Fast bilinear downscale of Y-plane (or grayscale) to target size
void downscaleGray(
    const uint8_t* srcY, int srcW, int srcH, int srcRowStride,
    uint8_t* dstGray, int dstW, int dstH
);

// Prepare LaMa 512x512 float32 [1, 4, 512, 512] input tensor directly from arbitrary-size ROI RGB24 + binaryMask.
// Uses bilinear resize for RGB and MAX-pool sampling for mask (zero halo leakage!) and zeroes out masked RGB.
void prepareLama512Input(
    const uint8_t* rgb24,
    const uint8_t* binaryMask,
    int srcW, int srcH,
    float* outTensor4x512x512
);

// Extract LaMa 512x512 float32 [1, 3, 512, 512] output (0..1) and bilinearly resize back to (dstW x dstH) RGB24.
void extractLama512Output(
    const float* inTensor3x512x512,
    int dstW, int dstH,
    uint8_t* outRgb24
);

// Fast binary dilation (in-place safe via internal buffer) on arbitrary mask
void dilateBinaryMask(const uint8_t* srcMask, int w, int h, int radius, uint8_t* dstMask);

} // namespace collector

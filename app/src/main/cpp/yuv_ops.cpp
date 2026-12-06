#include "yuv_ops.h"
#include <algorithm>
#include <cstring>
#include <vector>

namespace collector {

static inline uint8_t clampU8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

void copyCropYuv420(
    const Yuv420View& src,
    const Yuv420View& dst,
    int cropX, int cropY,
    int cropW, int cropH
) {
    // Align crop origin to even coordinates for 4:2:0 chroma alignment
    int cx = cropX & ~1;
    int cy = cropY & ~1;
    int cw = std::min(cropW & ~1, std::min(src.width - cx, dst.width));
    int ch = std::min(cropH & ~1, std::min(src.height - cy, dst.height));
    if (cw <= 0 || ch <= 0) return;

    // Copy Y plane
    for (int y = 0; y < ch; ++y) {
        std::memcpy(
            dst.y + y * dst.yRowStride,
            src.y + (cy + y) * src.yRowStride + cx,
            static_cast<size_t>(cw)
        );
    }

    // Copy U and V planes
    int cHalfX = cx >> 1;
    int cHalfY = cy >> 1;
    int cHalfW = cw >> 1;
    int cHalfH = ch >> 1;

    // Fast path: identical contiguous or semi-planar stride
    if (src.uPixelStride == 1 && dst.uPixelStride == 1 &&
        src.vPixelStride == 1 && dst.vPixelStride == 1) {
        for (int y = 0; y < cHalfH; ++y) {
            std::memcpy(dst.u + y * dst.uRowStride, src.u + (cHalfY + y) * src.uRowStride + cHalfX, cHalfW);
            std::memcpy(dst.v + y * dst.vRowStride, src.v + (cHalfY + y) * src.vRowStride + cHalfX, cHalfW);
        }
    } else if (src.uPixelStride == 2 && dst.uPixelStride == 2 &&
               src.vPixelStride == 2 && dst.vPixelStride == 2 &&
               (src.v - src.u == dst.v - dst.u) &&
               (src.v - src.u == 1 || src.u - src.v == 1)) {
        // Interleaved NV12->NV12 or NV21->NV21 fast memcpy!
        const uint8_t* srcUV = (src.u < src.v) ? src.u : src.v;
        uint8_t* dstUV = (dst.u < dst.v) ? dst.u : dst.v;
        int srcStride = (src.u < src.v) ? src.uRowStride : src.vRowStride;
        int dstStride = (dst.u < dst.v) ? dst.uRowStride : dst.vRowStride;
        for (int y = 0; y < cHalfH; ++y) {
            std::memcpy(
                dstUV + y * dstStride,
                srcUV + (cHalfY + y) * srcStride + cHalfX * 2,
                static_cast<size_t>(cHalfW * 2)
            );
        }
    } else {
        for (int y = 0; y < cHalfH; ++y) {
            const uint8_t* su = src.u + (cHalfY + y) * src.uRowStride + cHalfX * src.uPixelStride;
            const uint8_t* sv = src.v + (cHalfY + y) * src.vRowStride + cHalfX * src.vPixelStride;
            uint8_t* du = dst.u + y * dst.uRowStride;
            uint8_t* dv = dst.v + y * dst.vRowStride;
            for (int x = 0; x < cHalfW; ++x) {
                du[x * dst.uPixelStride] = su[x * src.uPixelStride];
                dv[x * dst.vPixelStride] = sv[x * src.vPixelStride];
            }
        }
    }
}

void extractYuvRoiToRgb24(
    const Yuv420View& src,
    int rx, int ry, int rw, int rh,
    uint8_t* outRgb24
) {
    // BT.709 / standard limited-range YUV -> full-range RGB (matches HD 1080p H.264 accurately)
    for (int y = 0; y < rh; ++y) {
        int sy = std::clamp(ry + y, 0, src.height - 1);
        int cy = sy >> 1;
        const uint8_t* yRow = src.y + sy * src.yRowStride;
        const uint8_t* uRow = src.u + cy * src.uRowStride;
        const uint8_t* vRow = src.v + cy * src.vRowStride;
        uint8_t* dst = outRgb24 + y * rw * 3;
        for (int x = 0; x < rw; ++x) {
            int sx = std::clamp(rx + x, 0, src.width - 1);
            int cx = sx >> 1;
            int Y = static_cast<int>(yRow[sx]) - 16;
            int U = static_cast<int>(uRow[cx * src.uPixelStride]) - 128;
            int V = static_cast<int>(vRow[cx * src.vPixelStride]) - 128;
            if (Y < 0) Y = 0;

            // BT.709 integer coefficients (x1024):
            // R = 1.164*Y + 1.793*V
            // G = 1.164*Y - 0.213*U - 0.533*V
            // B = 1.164*Y + 2.112*U
            int c = 1192 * Y;
            int r = (c + 1836 * V + 512) >> 10;
            int g = (c - 218 * U - 546 * V + 512) >> 10;
            int b = (c + 2163 * U + 512) >> 10;

            dst[x * 3 + 0] = clampU8(r);
            dst[x * 3 + 1] = clampU8(g);
            dst[x * 3 + 2] = clampU8(b);
        }
    }
}

void writeRgb24RoiToYuv(
    const Yuv420View& dst,
    int rx, int ry, int rw, int rh,
    const uint8_t* rgb24,
    const uint8_t* alphaMask
) {
    // Write Y plane with alpha blending where alpha > 0
    for (int y = 0; y < rh; ++y) {
        int dy = ry + y;
        if (dy < 0 || dy >= dst.height) continue;
        uint8_t* yRow = dst.y + dy * dst.yRowStride;
        const uint8_t* srcRow = rgb24 + y * rw * 3;
        const uint8_t* aRow = alphaMask ? (alphaMask + y * rw) : nullptr;

        for (int x = 0; x < rw; ++x) {
            int dx = rx + x;
            if (dx < 0 || dx >= dst.width) continue;
            int a = aRow ? aRow[x] : 255;
            if (a == 0) continue;

            int r = srcRow[x * 3 + 0];
            int g = srcRow[x * 3 + 1];
            int b = srcRow[x * 3 + 2];
            // BT.709 limited-range Y = 16 + 0.183*R + 0.614*G + 0.062*B
            int newY = ((187 * r + 629 * g + 63 * b + 512) >> 10) + 16;
            newY = std::clamp(newY, 16, 235);
            if (a == 255) {
                yRow[dx] = static_cast<uint8_t>(newY);
            } else {
                int oldY = yRow[dx];
                yRow[dx] = static_cast<uint8_t>((oldY * (255 - a) + newY * a + 127) / 255);
            }
        }
    }

    // Write U and V planes (2x2 chroma blocks)
    int startCy = std::max(0, ry >> 1);
    int endCy = std::min((dst.height >> 1) - 1, (ry + rh - 1) >> 1);
    int startCx = std::max(0, rx >> 1);
    int endCx = std::min((dst.width >> 1) - 1, (rx + rw - 1) >> 1);

    for (int cy = startCy; cy <= endCy; ++cy) {
        uint8_t* uRow = dst.u + cy * dst.uRowStride;
        uint8_t* vRow = dst.v + cy * dst.vRowStride;
        for (int cx = startCx; cx <= endCx; ++cx) {
            int rSum = 0, gSum = 0, bSum = 0, aSum = 0, cnt = 0;
            for (int oy = 0; oy < 2; ++oy) {
                int ly = (cy * 2 + oy) - ry;
                if (ly < 0 || ly >= rh) continue;
                for (int ox = 0; ox < 2; ++ox) {
                    int lx = (cx * 2 + ox) - rx;
                    if (lx < 0 || lx >= rw) continue;
                    int idx = ly * rw + lx;
                    int a = alphaMask ? alphaMask[idx] : 255;
                    aSum += a;
                    rSum += rgb24[idx * 3 + 0];
                    gSum += rgb24[idx * 3 + 1];
                    bSum += rgb24[idx * 3 + 2];
                    cnt++;
                }
            }
            if (cnt == 0 || aSum == 0) continue;
            int a = aSum / cnt;
            int r = rSum / cnt;
            int g = gSum / cnt;
            int b = bSum / cnt;

            // BT.709 limited-range U, V:
            // U = 128 - 0.101*R - 0.339*G + 0.439*B
            // V = 128 + 0.439*R - 0.399*G - 0.040*B
            int newU = ((-103 * r - 347 * g + 450 * b + 512) >> 10) + 128;
            int newV = ((450 * r - 409 * g - 41 * b + 512) >> 10) + 128;
            newU = std::clamp(newU, 16, 240);
            newV = std::clamp(newV, 16, 240);

            int uIdx = cx * dst.uPixelStride;
            int vIdx = cx * dst.vPixelStride;
            if (a >= 250) {
                uRow[uIdx] = static_cast<uint8_t>(newU);
                vRow[vIdx] = static_cast<uint8_t>(newV);
            } else {
                uRow[uIdx] = static_cast<uint8_t>((uRow[uIdx] * (255 - a) + newU * a + 127) / 255);
                vRow[vIdx] = static_cast<uint8_t>((vRow[vIdx] * (255 - a) + newV * a + 127) / 255);
            }
        }
    }
}

void rgb24ToPlanarChw(const uint8_t* rgb24, int w, int h, uint8_t* outChw) {
    int n = w * h;
    uint8_t* rPlane = outChw;
    uint8_t* gPlane = outChw + n;
    uint8_t* bPlane = outChw + n * 2;
    for (int i = 0; i < n; ++i) {
        rPlane[i] = rgb24[i * 3 + 0];
        gPlane[i] = rgb24[i * 3 + 1];
        bPlane[i] = rgb24[i * 3 + 2];
    }
}

void planarChwToRgb24(const uint8_t* chw, int w, int h, uint8_t* outRgb24) {
    int n = w * h;
    const uint8_t* rPlane = chw;
    const uint8_t* gPlane = chw + n;
    const uint8_t* bPlane = chw + n * 2;
    for (int i = 0; i < n; ++i) {
        outRgb24[i * 3 + 0] = rPlane[i];
        outRgb24[i * 3 + 1] = gPlane[i];
        outRgb24[i * 3 + 2] = bPlane[i];
    }
}

void rgba8888ToRgb24(const uint8_t* rgba, int w, int h, uint8_t* outRgb24) {
    int n = w * h;
    for (int i = 0; i < n; ++i) {
        outRgb24[i * 3 + 0] = rgba[i * 4 + 0];
        outRgb24[i * 3 + 1] = rgba[i * 4 + 1];
        outRgb24[i * 3 + 2] = rgba[i * 4 + 2];
    }
}

void rgb24ToRgba8888(const uint8_t* rgb24, int w, int h, uint8_t* outRgba) {
    int n = w * h;
    for (int i = 0; i < n; ++i) {
        outRgba[i * 4 + 0] = rgb24[i * 3 + 0];
        outRgba[i * 4 + 1] = rgb24[i * 3 + 1];
        outRgba[i * 4 + 2] = rgb24[i * 3 + 2];
        outRgba[i * 4 + 3] = 255;
    }
}

void downscaleGray(
    const uint8_t* srcY, int srcW, int srcH, int srcRowStride,
    uint8_t* dstGray, int dstW, int dstH
) {
    for (int y = 0; y < dstH; ++y) {
        int sy = (y * srcH) / dstH;
        const uint8_t* row = srcY + sy * srcRowStride;
        uint8_t* out = dstGray + y * dstW;
        for (int x = 0; x < dstW; ++x) {
            int sx = (x * srcW) / dstW;
            out[x] = row[sx];
        }
    }
}

void prepareLama512Input(
    const uint8_t* rgb24,
    const uint8_t* binaryMask,
    int srcW, int srcH,
    float* outTensor4x512x512
) {
    constexpr int T = 512;
    constexpr int PLANE = T * T;
    float* outR = outTensor4x512x512;
    float* outG = outTensor4x512x512 + PLANE;
    float* outB = outTensor4x512x512 + PLANE * 2;
    float* outM = outTensor4x512x512 + PLANE * 3;

    float scaleX = static_cast<float>(srcW) / static_cast<float>(T);
    float scaleY = static_cast<float>(srcH) / static_cast<float>(T);
    constexpr float inv255 = 1.0f / 255.0f;

    for (int y = 0; y < T; ++y) {
        float syF = (y + 0.5f) * scaleY - 0.5f;
        float syClamped = std::clamp(syF, 0.0f, static_cast<float>(srcH - 1));
        int y0 = static_cast<int>(syClamped);
        int y1 = std::min(y0 + 1, srcH - 1);
        float wy = syClamped - y0;

        int my0 = std::clamp(static_cast<int>(y * scaleY), 0, srcH - 1);
        int my1 = std::clamp(static_cast<int>((y + 1) * scaleY), my0, srcH - 1);

        int dstRow = y * T;
        for (int x = 0; x < T; ++x) {
            int mx0 = std::clamp(static_cast<int>(x * scaleX), 0, srcW - 1);
            int mx1 = std::clamp(static_cast<int>((x + 1) * scaleX), mx0, srcW - 1);

            // Max-pool mask check so ZERO watermark edge pixels ever survive downscaling!
            bool masked = false;
            for (int my = my0; my <= my1 && !masked; ++my) {
                const uint8_t* mRow = binaryMask + my * srcW;
                for (int mx = mx0; mx <= mx1; ++mx) {
                    if (mRow[mx] >= 128) {
                        masked = true;
                        break;
                    }
                }
            }

            int dstIdx = dstRow + x;
            if (masked) {
                outR[dstIdx] = 0.0f;
                outG[dstIdx] = 0.0f;
                outB[dstIdx] = 0.0f;
                outM[dstIdx] = 1.0f;
            } else {
                float sxF = (x + 0.5f) * scaleX - 0.5f;
                float sxClamped = std::clamp(sxF, 0.0f, static_cast<float>(srcW - 1));
                int x0 = static_cast<int>(sxClamped);
                int x1 = std::min(x0 + 1, srcW - 1);
                float wx = sxClamped - x0;

                float w00 = (1.0f - wx) * (1.0f - wy);
                float w10 = wx * (1.0f - wy);
                float w01 = (1.0f - wx) * wy;
                float w11 = wx * wy;

                const uint8_t* p00 = rgb24 + (y0 * srcW + x0) * 3;
                const uint8_t* p10 = rgb24 + (y0 * srcW + x1) * 3;
                const uint8_t* p01 = rgb24 + (y1 * srcW + x0) * 3;
                const uint8_t* p11 = rgb24 + (y1 * srcW + x1) * 3;

                outR[dstIdx] = (p00[0] * w00 + p10[0] * w10 + p01[0] * w01 + p11[0] * w11) * inv255;
                outG[dstIdx] = (p00[1] * w00 + p10[1] * w10 + p01[1] * w01 + p11[1] * w11) * inv255;
                outB[dstIdx] = (p00[2] * w00 + p10[2] * w10 + p01[2] * w01 + p11[2] * w11) * inv255;
                outM[dstIdx] = 0.0f;
            }
        }
    }
}

void extractLama512Output(
    const float* inTensor3x512x512,
    int dstW, int dstH,
    uint8_t* outRgb24
) {
    constexpr int T = 512;
    constexpr int PLANE = T * T;
    const float* inR = inTensor3x512x512;
    const float* inG = inTensor3x512x512 + PLANE;
    const float* inB = inTensor3x512x512 + PLANE * 2;

    float scaleX = static_cast<float>(T) / static_cast<float>(dstW);
    float scaleY = static_cast<float>(T) / static_cast<float>(dstH);

    for (int y = 0; y < dstH; ++y) {
        float syF = (y + 0.5f) * scaleY - 0.5f;
        float syClamped = std::clamp(syF, 0.0f, static_cast<float>(T - 1));
        int y0 = static_cast<int>(syClamped);
        int y1 = std::min(y0 + 1, T - 1);
        float wy = syClamped - y0;

        uint8_t* dstRow = outRgb24 + y * dstW * 3;
        for (int x = 0; x < dstW; ++x) {
            float sxF = (x + 0.5f) * scaleX - 0.5f;
            float sxClamped = std::clamp(sxF, 0.0f, static_cast<float>(T - 1));
            int x0 = static_cast<int>(sxClamped);
            int x1 = std::min(x0 + 1, T - 1);
            float wx = sxClamped - x0;

            float w00 = (1.0f - wx) * (1.0f - wy);
            float w10 = wx * (1.0f - wy);
            float w01 = (1.0f - wx) * wy;
            float w11 = wx * wy;

            int i00 = y0 * T + x0;
            int i10 = y0 * T + x1;
            int i01 = y1 * T + x0;
            int i11 = y1 * T + x1;

            float r = (inR[i00] * w00 + inR[i10] * w10 + inR[i01] * w01 + inR[i11] * w11) * 255.0f;
            float g = (inG[i00] * w00 + inG[i10] * w10 + inG[i01] * w01 + inG[i11] * w11) * 255.0f;
            float b = (inB[i00] * w00 + inB[i10] * w10 + inB[i01] * w01 + inB[i11] * w11) * 255.0f;

            dstRow[x * 3 + 0] = clampU8(static_cast<int>(r + 0.5f));
            dstRow[x * 3 + 1] = clampU8(static_cast<int>(g + 0.5f));
            dstRow[x * 3 + 2] = clampU8(static_cast<int>(b + 0.5f));
        }
    }
}

void dilateBinaryMask(const uint8_t* srcMask, int w, int h, int radius, uint8_t* dstMask) {
    int n = w * h;
    if (radius <= 0) {
        if (srcMask != dstMask) std::memcpy(dstMask, srcMask, n);
        return;
    }
    std::vector<uint8_t> tmp(n, 0);
    for (int y = 0; y < h; ++y) {
        int run = 0, row = y * w;
        for (int x = 0; x < std::min(w, radius); ++x) run += (srcMask[row + x] >= 128 ? 1 : 0);
        for (int x = 0; x < w; ++x) {
            if (x + radius < w) run += (srcMask[row + x + radius] >= 128 ? 1 : 0);
            if (x - radius - 1 >= 0) run -= (srcMask[row + x - radius - 1] >= 128 ? 1 : 0);
            tmp[row + x] = run > 0 ? 255 : 0;
        }
    }
    for (int x = 0; x < w; ++x) {
        int run = 0;
        for (int y = 0; y < std::min(h, radius); ++y) run += (tmp[y * w + x] >= 128 ? 1 : 0);
        for (int y = 0; y < h; ++y) {
            if (y + radius < h) run += (tmp[(y + radius) * w + x] >= 128 ? 1 : 0);
            if (y - radius - 1 >= 0) run -= (tmp[(y - radius - 1) * w + x] >= 128 ? 1 : 0);
            dstMask[y * w + x] = run > 0 ? 255 : 0;
        }
    }
}

} // namespace collector

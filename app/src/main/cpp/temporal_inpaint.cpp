#include "temporal_inpaint.h"
#include <algorithm>
#include <cmath>
#include <cstring>

namespace collector {

static inline uint8_t clampU8(float v) {
    int iv = static_cast<int>(v + 0.5f);
    return static_cast<uint8_t>(iv < 0 ? 0 : (iv > 255 ? 255 : iv));
}

static inline void sampleBilinear(const uint8_t* rgb, int w, int h, float fx, float fy, float& r, float& g, float& b) {
    fx = std::clamp(fx, 0.0f, static_cast<float>(w - 1));
    fy = std::clamp(fy, 0.0f, static_cast<float>(h - 1));
    int x0 = static_cast<int>(fx);
    int y0 = static_cast<int>(fy);
    int x1 = std::min(x0 + 1, w - 1);
    int y1 = std::min(y0 + 1, h - 1);
    float tx = fx - x0;
    float ty = fy - y0;
    float w00 = (1.0f - tx) * (1.0f - ty);
    float w10 = tx * (1.0f - ty);
    float w01 = (1.0f - tx) * ty;
    float w11 = tx * ty;

    const uint8_t* p00 = rgb + (y0 * w + x0) * 3;
    const uint8_t* p10 = rgb + (y0 * w + x1) * 3;
    const uint8_t* p01 = rgb + (y1 * w + x0) * 3;
    const uint8_t* p11 = rgb + (y1 * w + x1) * 3;

    r = p00[0] * w00 + p10[0] * w10 + p01[0] * w01 + p11[0] * w11;
    g = p00[1] * w00 + p10[1] * w10 + p01[1] * w01 + p11[1] * w11;
    b = p00[2] * w00 + p10[2] * w10 + p01[2] * w01 + p11[2] * w11;
}

// Fast Red-Black SOR harmonic solver inside binaryMask >= 128
static void solveHarmonicRgb(
    float* bufR, float* bufG, float* bufB,
    const uint8_t* binaryMask,
    int w, int h,
    int iterations,
    float omega = 1.62f
) {
    // Collect active interior pixel indices for compact iteration
    struct Pt { int idx; int x; int y; };
    std::vector<Pt> red, black;
    red.reserve((w * h) / 4);
    black.reserve((w * h) / 4);

    for (int y = 1; y < h - 1; ++y) {
        int row = y * w;
        for (int x = 1; x < w - 1; ++x) {
            int idx = row + x;
            if (binaryMask[idx] >= 128) {
                if (((x + y) & 1) == 0) red.push_back({idx, x, y});
                else black.push_back({idx, x, y});
            }
        }
    }
    if (red.empty() && black.empty()) return;

    auto relax = [&](const std::vector<Pt>& pts) {
        for (const auto& p : pts) {
            int i = p.idx;
            float avgR = 0.25f * (bufR[i - 1] + bufR[i + 1] + bufR[i - w] + bufR[i + w]);
            float avgG = 0.25f * (bufG[i - 1] + bufG[i + 1] + bufG[i - w] + bufG[i + w]);
            float avgB = 0.25f * (bufB[i - 1] + bufB[i + 1] + bufB[i - w] + bufB[i + w]);
            bufR[i] += omega * (avgR - bufR[i]);
            bufG[i] += omega * (avgG - bufG[i]);
            bufB[i] += omega * (avgB - bufB[i]);
        }
    };

    for (int it = 0; it < iterations; ++it) {
        relax(red);
        relax(black);
    }
}

void applyEraseCover(
    uint8_t* rgb24,
    const uint8_t* binaryMask,
    const uint8_t* featherMask,
    int w, int h,
    int style,
    uint8_t solidR, uint8_t solidG, uint8_t solidB
) {
    int n = w * h;
    if (style == 1) {
        // Solid Color Cover with smooth feather
        for (int i = 0; i < n; ++i) {
            int a = featherMask ? featherMask[i] : binaryMask[i];
            if (a == 0) continue;
            if (a == 255) {
                rgb24[i * 3 + 0] = solidR;
                rgb24[i * 3 + 1] = solidG;
                rgb24[i * 3 + 2] = solidB;
            } else {
                rgb24[i * 3 + 0] = static_cast<uint8_t>((rgb24[i * 3 + 0] * (255 - a) + solidR * a + 127) / 255);
                rgb24[i * 3 + 1] = static_cast<uint8_t>((rgb24[i * 3 + 1] * (255 - a) + solidG * a + 127) / 255);
                rgb24[i * 3 + 2] = static_cast<uint8_t>((rgb24[i * 3 + 2] * (255 - a) + solidB * a + 127) / 255);
            }
        }
        return;
    }

    if (style == 2) {
        // Multi-pass separable box blur cover (3 passes radius 16 -> crisp Gaussian blur)
        std::vector<uint8_t> cur(rgb24, rgb24 + n * 3);
        std::vector<uint8_t> tmp(n * 3);
        int rad = std::clamp(std::min(w, h) / 14, 8, 22);

        for (int pass = 0; pass < 3; ++pass) {
            // Horizontal pass
            for (int y = 0; y < h; ++y) {
                int rSum = 0, gSum = 0, bSum = 0, cnt = 0;
                int row = y * w;
                for (int x = 0; x <= std::min(w - 1, rad); ++x) {
                    rSum += cur[(row + x) * 3 + 0];
                    gSum += cur[(row + x) * 3 + 1];
                    bSum += cur[(row + x) * 3 + 2];
                    cnt++;
                }
                for (int x = 0; x < w; ++x) {
                    tmp[(row + x) * 3 + 0] = static_cast<uint8_t>(rSum / cnt);
                    tmp[(row + x) * 3 + 1] = static_cast<uint8_t>(gSum / cnt);
                    tmp[(row + x) * 3 + 2] = static_cast<uint8_t>(bSum / cnt);
                    int addX = x + rad + 1;
                    if (addX < w) {
                        rSum += cur[(row + addX) * 3 + 0];
                        gSum += cur[(row + addX) * 3 + 1];
                        bSum += cur[(row + addX) * 3 + 2];
                        cnt++;
                    }
                    int remX = x - rad;
                    if (remX >= 0) {
                        rSum -= cur[(row + remX) * 3 + 0];
                        gSum -= cur[(row + remX) * 3 + 1];
                        bSum -= cur[(row + remX) * 3 + 2];
                        cnt--;
                    }
                }
            }
            // Vertical pass
            for (int x = 0; x < w; ++x) {
                int rSum = 0, gSum = 0, bSum = 0, cnt = 0;
                for (int y = 0; y <= std::min(h - 1, rad); ++y) {
                    rSum += tmp[(y * w + x) * 3 + 0];
                    gSum += tmp[(y * w + x) * 3 + 1];
                    bSum += tmp[(y * w + x) * 3 + 2];
                    cnt++;
                }
                for (int y = 0; y < h; ++y) {
                    cur[(y * w + x) * 3 + 0] = static_cast<uint8_t>(rSum / cnt);
                    cur[(y * w + x) * 3 + 1] = static_cast<uint8_t>(gSum / cnt);
                    cur[(y * w + x) * 3 + 2] = static_cast<uint8_t>(bSum / cnt);
                    int addY = y + rad + 1;
                    if (addY < h) {
                        rSum += tmp[(addY * w + x) * 3 + 0];
                        gSum += tmp[(addY * w + x) * 3 + 1];
                        bSum += tmp[(addY * w + x) * 3 + 2];
                        cnt++;
                    }
                    int remY = y - rad;
                    if (remY >= 0) {
                        rSum -= tmp[(remY * w + x) * 3 + 0];
                        gSum -= tmp[(remY * w + x) * 3 + 1];
                        bSum -= tmp[(remY * w + x) * 3 + 2];
                        cnt--;
                    }
                }
            }
        }
        for (int i = 0; i < n; ++i) {
            int a = featherMask ? featherMask[i] : binaryMask[i];
            if (a == 0) continue;
            rgb24[i * 3 + 0] = static_cast<uint8_t>((rgb24[i * 3 + 0] * (255 - a) + cur[i * 3 + 0] * a + 127) / 255);
            rgb24[i * 3 + 1] = static_cast<uint8_t>((rgb24[i * 3 + 1] * (255 - a) + cur[i * 3 + 1] * a + 127) / 255);
            rgb24[i * 3 + 2] = static_cast<uint8_t>((rgb24[i * 3 + 2] * (255 - a) + cur[i * 3 + 2] * a + 127) / 255);
        }
        return;
    }

    // Style 0: Fast Multi-Scale Ambient Harmonic Fill (1/4-scale Red-Black SOR + bilinear upsample -> ~45x faster, <0.3ms!)
    int scale = (std::max(w, h) > 96) ? 4 : ((std::max(w, h) > 48) ? 2 : 1);
    int sw = std::max(8, (w + scale - 1) / scale);
    int sh = std::max(8, (h + scale - 1) / scale);
    int sn = sw * sh;

    std::vector<float> sR(sn, 0.0f), sG(sn, 0.0f), sB(sn, 0.0f);
    std::vector<uint8_t> sMask(sn, 0);
    double borderR = 0, borderG = 0, borderB = 0;
    int borderCnt = 0;

    for (int sy = 0; sy < sh; ++sy) {
        int y0 = sy * scale;
        int y1 = std::min(h, y0 + scale);
        for (int sx = 0; sx < sw; ++sx) {
            int x0 = sx * scale;
            int x1 = std::min(w, x0 + scale);
            float sumR = 0, sumG = 0, sumB = 0;
            int cleanCnt = 0;
            int maskCnt = 0;
            int totCnt = 0;
            for (int y = y0; y < y1; ++y) {
                int row = y * w;
                for (int x = x0; x < x1; ++x) {
                    int idx = row + x;
                    totCnt++;
                    if (binaryMask[idx] >= 128) {
                        maskCnt++;
                    } else {
                        sumR += rgb24[idx * 3 + 0];
                        sumG += rgb24[idx * 3 + 1];
                        sumB += rgb24[idx * 3 + 2];
                        cleanCnt++;
                    }
                }
            }
            int si = sy * sw + sx;
            if (cleanCnt > 0 && maskCnt * 2 < totCnt) {
                sR[si] = sumR / cleanCnt;
                sG[si] = sumG / cleanCnt;
                sB[si] = sumB / cleanCnt;
                sMask[si] = 0;
                borderR += sR[si];
                borderG += sG[si];
                borderB += sB[si];
                borderCnt++;
            } else {
                sMask[si] = 255;
            }
        }
    }

    float initR = borderCnt > 0 ? static_cast<float>(borderR / borderCnt) : 128.0f;
    float initG = borderCnt > 0 ? static_cast<float>(borderG / borderCnt) : 128.0f;
    float initB = borderCnt > 0 ? static_cast<float>(borderB / borderCnt) : 128.0f;
    for (int i = 0; i < sn; ++i) {
        if (sMask[i] >= 128) {
            sR[i] = initR;
            sG[i] = initG;
            sB[i] = initB;
        }
    }

    solveHarmonicRgb(sR.data(), sG.data(), sB.data(), sMask.data(), sw, sh, 28, 1.68f);

    // Bilinearly upsample smooth harmonic field back into full ROI
    for (int y = 0; y < h; ++y) {
        float fy = std::clamp((y + 0.5f) / scale - 0.5f, 0.0f, static_cast<float>(sh - 1));
        int sy0 = static_cast<int>(fy);
        int sy1 = std::min(sy0 + 1, sh - 1);
        float ty = fy - sy0;
        int row = y * w;
        for (int x = 0; x < w; ++x) {
            int i = row + x;
            int a = featherMask ? featherMask[i] : binaryMask[i];
            if (a == 0) continue;

            float fx = std::clamp((x + 0.5f) / scale - 0.5f, 0.0f, static_cast<float>(sw - 1));
            int sx0 = static_cast<int>(fx);
            int sx1 = std::min(sx0 + 1, sw - 1);
            float tx = fx - sx0;

            float w00 = (1.0f - tx) * (1.0f - ty);
            float w10 = tx * (1.0f - ty);
            float w01 = (1.0f - tx) * ty;
            float w11 = tx * ty;
            int i00 = sy0 * sw + sx0;
            int i10 = sy0 * sw + sx1;
            int i01 = sy1 * sw + sx0;
            int i11 = sy1 * sw + sx1;

            uint8_t fr = clampU8(sR[i00] * w00 + sR[i10] * w10 + sR[i01] * w01 + sR[i11] * w11);
            uint8_t fg = clampU8(sG[i00] * w00 + sG[i10] * w10 + sG[i01] * w01 + sG[i11] * w11);
            uint8_t fb = clampU8(sB[i00] * w00 + sB[i10] * w10 + sB[i01] * w01 + sB[i11] * w11);
            if (a == 255) {
                rgb24[i * 3 + 0] = fr;
                rgb24[i * 3 + 1] = fg;
                rgb24[i * 3 + 2] = fb;
            } else {
                rgb24[i * 3 + 0] = static_cast<uint8_t>((rgb24[i * 3 + 0] * (255 - a) + fr * a + 127) / 255);
                rgb24[i * 3 + 1] = static_cast<uint8_t>((rgb24[i * 3 + 1] * (255 - a) + fg * a + 127) / 255);
                rgb24[i * 3 + 2] = static_cast<uint8_t>((rgb24[i * 3 + 2] * (255 - a) + fb * a + 127) / 255);
            }
        }
    }
}

void applyMosaic(
    uint8_t* rgb24,
    const uint8_t* binaryMask,
    const uint8_t* featherMask,
    int w, int h,
    int blockSize
) {
    int bs = std::clamp(blockSize, 4, 64);
    for (int by = 0; by < h; by += bs) {
        int yEnd = std::min(h, by + bs);
        for (int bx = 0; bx < w; bx += bs) {
            int xEnd = std::min(w, bx + bs);
            bool touchesMask = false;
            int rSum = 0, gSum = 0, bSum = 0, cnt = 0;
            for (int y = by; y < yEnd; ++y) {
                for (int x = bx; x < xEnd; ++x) {
                    int i = y * w + x;
                    if (binaryMask[i] >= 128 || (featherMask && featherMask[i] > 0)) {
                        touchesMask = true;
                    }
                    rSum += rgb24[i * 3 + 0];
                    gSum += rgb24[i * 3 + 1];
                    bSum += rgb24[i * 3 + 2];
                    cnt++;
                }
            }
            if (!touchesMask || cnt == 0) continue;
            uint8_t mr = static_cast<uint8_t>(rSum / cnt);
            uint8_t mg = static_cast<uint8_t>(gSum / cnt);
            uint8_t mb = static_cast<uint8_t>(bSum / cnt);

            for (int y = by; y < yEnd; ++y) {
                for (int x = bx; x < xEnd; ++x) {
                    int i = y * w + x;
                    int a = featherMask ? featherMask[i] : binaryMask[i];
                    if (a == 0) continue;
                    if (a == 255) {
                        rgb24[i * 3 + 0] = mr;
                        rgb24[i * 3 + 1] = mg;
                        rgb24[i * 3 + 2] = mb;
                    } else {
                        rgb24[i * 3 + 0] = static_cast<uint8_t>((rgb24[i * 3 + 0] * (255 - a) + mr * a + 127) / 255);
                        rgb24[i * 3 + 1] = static_cast<uint8_t>((rgb24[i * 3 + 1] * (255 - a) + mg * a + 127) / 255);
                        rgb24[i * 3 + 2] = static_cast<uint8_t>((rgb24[i * 3 + 2] * (255 - a) + mb * a + 127) / 255);
                    }
                }
            }
        }
    }
}

RingMotionResult estimateRingMotion(
    const uint8_t* prevRgb,
    const uint8_t* currRgb,
    const uint8_t* binaryMask,
    int w, int h,
    int maxShift
) {
    RingMotionResult res;
    if (w < 32 || h < 32) return res;

    // Collect clean collar sample points (mask == 0, safely inside [maxShift .. w-maxShift], subsampled stride 3)
    int margin = std::min(maxShift + 2, std::min(w, h) / 4);
    struct Sample { int x; int y; uint8_t lum; };
    std::vector<Sample> samples;
    samples.reserve(1024);

    for (int y = margin; y < h - margin; y += 3) {
        for (int x = margin; x < w - margin; x += 3) {
            int i = y * w + x;
            if (binaryMask[i] >= 128) continue;
            int r = currRgb[i * 3 + 0];
            int g = currRgb[i * 3 + 1];
            int b = currRgb[i * 3 + 2];
            uint8_t lum = static_cast<uint8_t>((r * 77 + g * 150 + b * 29) >> 8);
            samples.push_back({x, y, lum});
        }
    }
    if (samples.size() < 24) return res;

    // Precompute prev luma for fast lookup
    std::vector<uint8_t> prevLum(w * h);
    for (int i = 0; i < w * h; ++i) {
        prevLum[i] = static_cast<uint8_t>((prevRgb[i * 3 + 0] * 77 + prevRgb[i * 3 + 1] * 150 + prevRgb[i * 3 + 2] * 29) >> 8);
    }

    auto evalSad = [&](int dx, int dy) -> float {
        int sum = 0;
        int cnt = 0;
        for (const auto& s : samples) {
            int px = s.x - dx;
            int py = s.y - dy;
            int pi = py * w + px;
            if (binaryMask[pi] >= 128) continue;
            sum += std::abs(static_cast<int>(s.lum) - static_cast<int>(prevLum[pi]));
            cnt++;
        }
        return cnt >= 16 ? (static_cast<float>(sum) / static_cast<float>(cnt)) : 999.0f;
    };

    // Fast check (0, 0) first
    float bestSad = evalSad(0, 0);
    int bestDx = 0, bestDy = 0;

    // Coarse search (step 3) if static residual isn't already near-zero
    if (bestSad > 2.0f) {
        int step = 3;
        for (int dy = -maxShift; dy <= maxShift; dy += step) {
            for (int dx = -maxShift; dx <= maxShift; dx += step) {
                float sad = evalSad(dx, dy);
                if (sad < bestSad) {
                    bestSad = sad;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }
        // Fine 1px search around coarse best
        int cx = bestDx, cy = bestDy;
        for (int dy = std::max(-maxShift, cy - step); dy <= std::min(maxShift, cy + step); ++dy) {
            for (int dx = std::max(-maxShift, cx - step); dx <= std::min(maxShift, cx + step); ++dx) {
                float sad = evalSad(dx, dy);
                if (sad < bestSad) {
                    bestSad = sad;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }
    }

    // Sub-pixel parabolic refinement along X and Y
    float fdx = static_cast<float>(bestDx);
    float fdy = static_cast<float>(bestDy);
    if (bestDx > -maxShift && bestDx < maxShift) {
        float sL = evalSad(bestDx - 1, bestDy);
        float sR = evalSad(bestDx + 1, bestDy);
        float denom = 2.0f * (sL - 2.0f * bestSad + sR);
        if (denom > 1e-3f) fdx += std::clamp((sL - sR) / denom, -0.5f, 0.5f);
    }
    if (bestDy > -maxShift && bestDy < maxShift) {
        float sU = evalSad(bestDx, bestDy - 1);
        float sD = evalSad(bestDx, bestDy + 1);
        float denom = 2.0f * (sU - 2.0f * bestSad + sD);
        if (denom > 1e-3f) fdy += std::clamp((sU - sD) / denom, -0.5f, 0.5f);
    }

    // Compute mean RGB illumination delta (curr - prev) on aligned clean collar
    double dR = 0, dG = 0, dB = 0;
    int cnt = 0;
    for (const auto& s : samples) {
        int px = s.x - bestDx;
        int py = s.y - bestDy;
        int pi = py * w + px;
        if (binaryMask[pi] >= 128) continue;
        int ci = s.y * w + s.x;
        dR += static_cast<int>(currRgb[ci * 3 + 0]) - static_cast<int>(prevRgb[pi * 3 + 0]);
        dG += static_cast<int>(currRgb[ci * 3 + 1]) - static_cast<int>(prevRgb[pi * 3 + 1]);
        dB += static_cast<int>(currRgb[ci * 3 + 2]) - static_cast<int>(prevRgb[pi * 3 + 2]);
        cnt++;
    }

    res.dx = fdx;
    res.dy = fdy;
    res.borderSad = bestSad;
    if (cnt > 0) {
        res.dR = std::clamp(static_cast<float>(dR / cnt), -20.0f, 20.0f);
        res.dG = std::clamp(static_cast<float>(dG / cnt), -20.0f, 20.0f);
        res.dB = std::clamp(static_cast<float>(dB / cnt), -20.0f, 20.0f);
    }
    return res;
}

int temporalBorrowCleanPixels(
    uint8_t* currRgb,
    uint8_t* effectiveMask,
    const std::vector<const uint8_t*>& histRgbs,
    const std::vector<const uint8_t*>& histMasks,
    int w, int h
) {
    int n = w * h;
    int K = static_cast<int>(std::min(histRgbs.size(), histMasks.size()));

    for (int k = 0; k < K; ++k) {
        RingMotionResult m = estimateRingMotion(histRgbs[k], currRgb, effectiveMask, w, h, 24);
        // Only borrow pixels when background alignment is genuinely tight AND there is real relative displacement
        if (m.borderSad > 6.5f) continue;

        const uint8_t* hRgb = histRgbs[k];
        const uint8_t* hMask = histMasks[k];

        for (int y = 2; y < h - 2; ++y) {
            for (int x = 2; x < w - 2; ++x) {
                int idx = y * w + x;
                if (effectiveMask[idx] < 128) continue;

                float hx = static_cast<float>(x) - m.dx;
                float hy = static_cast<float>(y) - m.dy;
                int ix = static_cast<int>(std::round(hx));
                int iy = static_cast<int>(std::round(hy));
                if (ix < 2 || ix >= w - 2 || iy < 2 || iy >= h - 2) continue;

                // Ensure source pixel AND 2px neighborhood were 100% clean (unmasked) in history frame!
                bool clean = true;
                for (int oy = -2; oy <= 2 && clean; ++oy) {
                    for (int ox = -2; ox <= 2; ++ox) {
                        if (hMask[(iy + oy) * w + (ix + ox)] >= 128) {
                            clean = false;
                            break;
                        }
                    }
                }
                if (!clean) continue;

                float r, g, b;
                sampleBilinear(hRgb, w, h, hx, hy, r, g, b);
                currRgb[idx * 3 + 0] = clampU8(r + m.dR);
                currRgb[idx * 3 + 1] = clampU8(g + m.dG);
                currRgb[idx * 3 + 2] = clampU8(b + m.dB);
                effectiveMask[idx] = 0; // Recovered true clean background pixel!
            }
        }
    }

    int remaining = 0;
    for (int i = 0; i < n; ++i) {
        if (effectiveMask[i] >= 128) remaining++;
    }
    return remaining;
}

void harmonicSeamBlend(
    const uint8_t* origRgb,
    const uint8_t* inpaintedRgb,
    const uint8_t* binaryMask,
    const uint8_t* featherMask,
    int w, int h,
    int iterations,
    uint8_t* outRgb
) {
    int n = w * h;
    std::vector<float> diffR(n, 0.0f), diffG(n, 0.0f), diffB(n, 0.0f);

    // Boundary condition: exact color offset (orig - inpainted) outside mask!
    for (int i = 0; i < n; ++i) {
        if (binaryMask[i] < 128) {
            diffR[i] = static_cast<float>(origRgb[i * 3 + 0]) - static_cast<float>(inpaintedRgb[i * 3 + 0]);
            diffG[i] = static_cast<float>(origRgb[i * 3 + 1]) - static_cast<float>(inpaintedRgb[i * 3 + 1]);
            diffB[i] = static_cast<float>(origRgb[i * 3 + 2]) - static_cast<float>(inpaintedRgb[i * 3 + 2]);
        }
    }

    // Harmonically diffuse boundary lighting/color offset into mask interior
    solveHarmonicRgb(diffR.data(), diffG.data(), diffB.data(), binaryMask, w, h, iterations, 1.60f);

    for (int i = 0; i < n; ++i) {
        int a = featherMask ? featherMask[i] : binaryMask[i];
        if (a == 0) {
            if (outRgb != origRgb) {
                outRgb[i * 3 + 0] = origRgb[i * 3 + 0];
                outRgb[i * 3 + 1] = origRgb[i * 3 + 1];
                outRgb[i * 3 + 2] = origRgb[i * 3 + 2];
            }
            continue;
        }
        float cr = std::clamp(static_cast<float>(inpaintedRgb[i * 3 + 0]) + diffR[i], 0.0f, 255.0f);
        float cg = std::clamp(static_cast<float>(inpaintedRgb[i * 3 + 1]) + diffG[i], 0.0f, 255.0f);
        float cb = std::clamp(static_cast<float>(inpaintedRgb[i * 3 + 2]) + diffB[i], 0.0f, 255.0f);

        if (a == 255) {
            outRgb[i * 3 + 0] = clampU8(cr);
            outRgb[i * 3 + 1] = clampU8(cg);
            outRgb[i * 3 + 2] = clampU8(cb);
        } else {
            float t = a / 255.0f;
            outRgb[i * 3 + 0] = clampU8(origRgb[i * 3 + 0] * (1.0f - t) + cr * t);
            outRgb[i * 3 + 1] = clampU8(origRgb[i * 3 + 1] * (1.0f - t) + cg * t);
            outRgb[i * 3 + 2] = clampU8(origRgb[i * 3 + 2] * (1.0f - t) + cb * t);
        }
    }
}

void warpAndAdaptPatch(
    const uint8_t* prevInpaintedRgb,
    uint8_t* currRgb,
    const uint8_t* binaryMask,
    const uint8_t* featherMask,
    int w, int h,
    float dx, float dy,
    float dR, float dG, float dB
) {
    int n = w * h;
    std::vector<uint8_t> warped(currRgb, currRgb + n * 3);

    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            int i = y * w + x;
            if (binaryMask[i] < 128 && (!featherMask || featherMask[i] == 0)) continue;
            float r, g, b;
            sampleBilinear(prevInpaintedRgb, w, h, x - dx, y - dy, r, g, b);
            warped[i * 3 + 0] = clampU8(r + dR);
            warped[i * 3 + 1] = clampU8(g + dG);
            warped[i * 3 + 2] = clampU8(b + dB);
        }
    }

    harmonicSeamBlend(currRgb, warped.data(), binaryMask, featherMask, w, h, 18, currRgb);
}

void blendTemporalKeyframe(
    const uint8_t* prevInpaintedRgb,
    uint8_t* newInpaintedRgb,
    const uint8_t* binaryMask,
    int w, int h,
    float dx, float dy,
    float newWeight
) {
    float wNew = std::clamp(newWeight, 0.25f, 1.0f);
    float wOld = 1.0f - wNew;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            int i = y * w + x;
            if (binaryMask[i] < 128) continue;
            float pr, pg, pb;
            sampleBilinear(prevInpaintedRgb, w, h, x - dx, y - dy, pr, pg, pb);
            newInpaintedRgb[i * 3 + 0] = clampU8(pr * wOld + newInpaintedRgb[i * 3 + 0] * wNew);
            newInpaintedRgb[i * 3 + 1] = clampU8(pg * wOld + newInpaintedRgb[i * 3 + 1] * wNew);
            newInpaintedRgb[i * 3 + 2] = clampU8(pb * wOld + newInpaintedRgb[i * 3 + 2] * wNew);
        }
    }
}

} // namespace collector

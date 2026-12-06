#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <vector>
#include <cstring>
#include <memory>
#include <mutex>

#include "yuv_ops.h"
#include "watermark_detector.h"
#include "temporal_inpaint.h"

#define LOG_TAG "CollectorNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

using namespace collector;

static Yuv420View makeView(
    JNIEnv* env,
    jobject yBuf, jobject uBuf, jobject vBuf,
    jint w, jint h,
    jint yRowStride, jint uRowStride, jint vRowStride,
    jint uPixelStride, jint vPixelStride
) {
    Yuv420View v{};
    v.y = static_cast<uint8_t*>(env->GetDirectBufferAddress(yBuf));
    v.u = static_cast<uint8_t*>(env->GetDirectBufferAddress(uBuf));
    v.v = static_cast<uint8_t*>(env->GetDirectBufferAddress(vBuf));
    v.width = w;
    v.height = h;
    v.yRowStride = yRowStride;
    v.uRowStride = uRowStride;
    v.vRowStride = vRowStride;
    v.uPixelStride = uPixelStride;
    v.vPixelStride = vPixelStride;
    return v;
}

extern "C" {

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeCopyCropYuv420(
    JNIEnv* env, jobject,
    jobject srcY, jobject srcU, jobject srcV,
    jint srcW, jint srcH, jint srcYStride, jint srcUStride, jint srcVStride, jint srcUPix, jint srcVPix,
    jobject dstY, jobject dstU, jobject dstV,
    jint dstW, jint dstH, jint dstYStride, jint dstUStride, jint dstVStride, jint dstUPix, jint dstVPix,
    jint cropX, jint cropY, jint cropW, jint cropH
) {
    auto s = makeView(env, srcY, srcU, srcV, srcW, srcH, srcYStride, srcUStride, srcVStride, srcUPix, srcVPix);
    auto d = makeView(env, dstY, dstU, dstV, dstW, dstH, dstYStride, dstUStride, dstVStride, dstUPix, dstVPix);
    if (!s.y || !s.u || !s.v || !d.y || !d.u || !d.v) return;
    copyCropYuv420(s, d, cropX, cropY, cropW, cropH);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeExtractYuvRoiToRgb24(
    JNIEnv* env, jobject,
    jobject srcY, jobject srcU, jobject srcV,
    jint srcW, jint srcH, jint srcYStride, jint srcUStride, jint srcVStride, jint srcUPix, jint srcVPix,
    jint rx, jint ry, jint rw, jint rh,
    jbyteArray outRgb24
) {
    auto s = makeView(env, srcY, srcU, srcV, srcW, srcH, srcYStride, srcUStride, srcVStride, srcUPix, srcVPix);
    if (!s.y || !s.u || !s.v) return;
    jbyte* outPtr = env->GetByteArrayElements(outRgb24, nullptr);
    extractYuvRoiToRgb24(s, rx, ry, rw, rh, reinterpret_cast<uint8_t*>(outPtr));
    env->ReleaseByteArrayElements(outRgb24, outPtr, 0);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeWriteRgb24RoiToYuv(
    JNIEnv* env, jobject,
    jobject dstY, jobject dstU, jobject dstV,
    jint dstW, jint dstH, jint dstYStride, jint dstUStride, jint dstVStride, jint dstUPix, jint dstVPix,
    jint rx, jint ry, jint rw, jint rh,
    jbyteArray rgb24,
    jbyteArray featherMask
) {
    auto d = makeView(env, dstY, dstU, dstV, dstW, dstH, dstYStride, dstUStride, dstVStride, dstUPix, dstVPix);
    if (!d.y || !d.u || !d.v) return;
    jbyte* rgbPtr = env->GetByteArrayElements(rgb24, nullptr);
    jbyte* maskPtr = featherMask ? env->GetByteArrayElements(featherMask, nullptr) : nullptr;
    writeRgb24RoiToYuv(
        d, rx, ry, rw, rh,
        reinterpret_cast<const uint8_t*>(rgbPtr),
        reinterpret_cast<const uint8_t*>(maskPtr)
    );
    env->ReleaseByteArrayElements(rgb24, rgbPtr, JNI_ABORT);
    if (maskPtr) env->ReleaseByteArrayElements(featherMask, maskPtr, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeRgb24ToPlanarChw(
    JNIEnv* env, jobject,
    jbyteArray rgb24, jint w, jint h, jobject outDirectChw
) {
    uint8_t* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(outDirectChw));
    if (!dst) return;
    jbyte* src = env->GetByteArrayElements(rgb24, nullptr);
    rgb24ToPlanarChw(reinterpret_cast<const uint8_t*>(src), w, h, dst);
    env->ReleaseByteArrayElements(rgb24, src, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativePlanarChwToRgb24(
    JNIEnv* env, jobject,
    jobject inDirectChw, jint w, jint h, jbyteArray outRgb24
) {
    const uint8_t* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(inDirectChw));
    if (!src) return;
    jbyte* dst = env->GetByteArrayElements(outRgb24, nullptr);
    planarChwToRgb24(src, w, h, reinterpret_cast<uint8_t*>(dst));
    env->ReleaseByteArrayElements(outRgb24, dst, 0);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativePrepareLama512Input(
    JNIEnv* env, jobject,
    jbyteArray rgb24, jbyteArray binaryMask, jint srcW, jint srcH, jobject outDirectFloatBuf
) {
    float* dst = static_cast<float*>(env->GetDirectBufferAddress(outDirectFloatBuf));
    if (!dst) return;
    jbyte* rgb = env->GetByteArrayElements(rgb24, nullptr);
    jbyte* msk = env->GetByteArrayElements(binaryMask, nullptr);
    prepareLama512Input(
        reinterpret_cast<const uint8_t*>(rgb),
        reinterpret_cast<const uint8_t*>(msk),
        srcW, srcH, dst
    );
    env->ReleaseByteArrayElements(rgb24, rgb, JNI_ABORT);
    env->ReleaseByteArrayElements(binaryMask, msk, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeExtractLama512Output(
    JNIEnv* env, jobject,
    jobject inDirectFloatBuf, jint dstW, jint dstH, jbyteArray outRgb24
) {
    const float* src = static_cast<const float*>(env->GetDirectBufferAddress(inDirectFloatBuf));
    if (!src) return;
    jbyte* dst = env->GetByteArrayElements(outRgb24, nullptr);
    extractLama512Output(src, dstW, dstH, reinterpret_cast<uint8_t*>(dst));
    env->ReleaseByteArrayElements(outRgb24, dst, 0);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeDilateBinaryMask(
    JNIEnv* env, jobject,
    jbyteArray srcMask, jint w, jint h, jint radius, jbyteArray dstMask
) {
    jbyte* s = env->GetByteArrayElements(srcMask, nullptr);
    jbyte* d = env->GetByteArrayElements(dstMask, nullptr);
    dilateBinaryMask(reinterpret_cast<const uint8_t*>(s), w, h, radius, reinterpret_cast<uint8_t*>(d));
    env->ReleaseByteArrayElements(srcMask, s, JNI_ABORT);
    env->ReleaseByteArrayElements(dstMask, d, 0);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeDownscaleYPlane(
    JNIEnv* env, jobject,
    jobject srcY, jint srcW, jint srcH, jint srcRowStride,
    jbyteArray dstGray, jint dstW, jint dstH
) {
    const uint8_t* yPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcY));
    if (!yPtr) return;
    jbyte* out = env->GetByteArrayElements(dstGray, nullptr);
    downscaleGray(yPtr, srcW, srcH, srcRowStride, reinterpret_cast<uint8_t*>(out), dstW, dstH);
    env->ReleaseByteArrayElements(dstGray, out, 0);
}

// Writes cleaned ROI RGB24 into a transparent ARGB_8888 overlay bitmap at (rx, ry) with premultiplied alpha from featherMask.
// Non-masked pixels remain transparent (0x00000000) so the crisp 1080p hardware TextureView shows through!
JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeBlitMaskedRoiToOverlay(
    JNIEnv* env, jobject,
    jobject overlayBitmap,
    jint rx, jint ry, jint rw, jint rh,
    jbyteArray rgb24,
    jbyteArray featherMask
) {
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, overlayBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, overlayBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return;

    jbyte* rgbPtr = env->GetByteArrayElements(rgb24, nullptr);
    jbyte* feaPtr = env->GetByteArrayElements(featherMask, nullptr);
    const uint8_t* rgb = reinterpret_cast<const uint8_t*>(rgbPtr);
    const uint8_t* fea = reinterpret_cast<const uint8_t*>(feaPtr);
    uint8_t* base = static_cast<uint8_t*>(pixels);

    int bmpW = static_cast<int>(info.width);
    int bmpH = static_cast<int>(info.height);

    for (int y = 0; y < rh; ++y) {
        int dy = ry + y;
        if (dy < 0 || dy >= bmpH) continue;
        uint8_t* dstRow = base + dy * info.stride;
        for (int x = 0; x < rw; ++x) {
            int dx = rx + x;
            if (dx < 0 || dx >= bmpW) continue;
            int si = y * rw + x;
            int a = fea[si];
            if (a == 0) continue;
            // Android ARGB_8888 Bitmap uses premultiplied RGBA bytes in memory!
            int r = (rgb[si * 3 + 0] * a + 127) / 255;
            int g = (rgb[si * 3 + 1] * a + 127) / 255;
            int b = (rgb[si * 3 + 2] * a + 127) / 255;
            dstRow[dx * 4 + 0] = static_cast<uint8_t>(r);
            dstRow[dx * 4 + 1] = static_cast<uint8_t>(g);
            dstRow[dx * 4 + 2] = static_cast<uint8_t>(b);
            dstRow[dx * 4 + 3] = static_cast<uint8_t>(a);
        }
    }

    env->ReleaseByteArrayElements(rgb24, rgbPtr, JNI_ABORT);
    env->ReleaseByteArrayElements(featherMask, feaPtr, JNI_ABORT);
    AndroidBitmap_unlockPixels(env, overlayBitmap);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeBitmapToRgb24(
    JNIEnv* env, jobject,
    jobject bitmap, jbyteArray outRgb24
) {
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    jbyte* dst = env->GetByteArrayElements(outRgb24, nullptr);
    uint8_t* out = reinterpret_cast<uint8_t*>(dst);
    int w = static_cast<int>(info.width);
    int h = static_cast<int>(info.height);
    if (info.format == ANDROID_BITMAP_FORMAT_RGBA_8888) {
        const uint8_t* base = static_cast<const uint8_t*>(pixels);
        for (int y = 0; y < h; ++y) {
            const uint8_t* row = base + y * info.stride;
            uint8_t* outRow = out + y * w * 3;
            for (int x = 0; x < w; ++x) {
                outRow[x * 3 + 0] = row[x * 4 + 0];
                outRow[x * 3 + 1] = row[x * 4 + 1];
                outRow[x * 3 + 2] = row[x * 4 + 2];
            }
        }
    } else if (info.format == ANDROID_BITMAP_FORMAT_RGB_565) {
        const uint8_t* base = static_cast<const uint8_t*>(pixels);
        for (int y = 0; y < h; ++y) {
            const uint16_t* row = reinterpret_cast<const uint16_t*>(base + y * info.stride);
            uint8_t* outRow = out + y * w * 3;
            for (int x = 0; x < w; ++x) {
                uint16_t p = row[x];
                outRow[x * 3 + 0] = static_cast<uint8_t>(((p >> 11) & 0x1F) * 255 / 31);
                outRow[x * 3 + 1] = static_cast<uint8_t>(((p >> 5) & 0x3F) * 255 / 63);
                outRow[x * 3 + 2] = static_cast<uint8_t>((p & 0x1F) * 255 / 31);
            }
        }
    }
    env->ReleaseByteArrayElements(outRgb24, dst, 0);
    AndroidBitmap_unlockPixels(env, bitmap);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeRgb24ToBitmap(
    JNIEnv* env, jobject,
    jbyteArray rgb24, jobject bitmap
) {
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    jbyte* src = env->GetByteArrayElements(rgb24, nullptr);
    const uint8_t* in = reinterpret_cast<const uint8_t*>(src);
    uint8_t* base = static_cast<uint8_t*>(pixels);
    int w = static_cast<int>(info.width);
    int h = static_cast<int>(info.height);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = base + y * info.stride;
        const uint8_t* inRow = in + y * w * 3;
        for (int x = 0; x < w; ++x) {
            row[x * 4 + 0] = inRow[x * 3 + 0];
            row[x * 4 + 1] = inRow[x * 3 + 1];
            row[x * 4 + 2] = inRow[x * 3 + 2];
            row[x * 4 + 3] = 255;
        }
    }
    env->ReleaseByteArrayElements(rgb24, src, JNI_ABORT);
    AndroidBitmap_unlockPixels(env, bitmap);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeBitmapToGray(
    JNIEnv* env, jobject,
    jobject bitmap, jbyteArray outGray
) {
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    jbyte* dst = env->GetByteArrayElements(outGray, nullptr);
    uint8_t* gray = reinterpret_cast<uint8_t*>(dst);
    int w = static_cast<int>(info.width);
    int h = static_cast<int>(info.height);
    const uint8_t* base = static_cast<const uint8_t*>(pixels);
    if (info.format == ANDROID_BITMAP_FORMAT_RGBA_8888) {
        for (int y = 0; y < h; ++y) {
            const uint8_t* row = base + y * info.stride;
            uint8_t* outRow = gray + y * w;
            for (int x = 0; x < w; ++x) {
                outRow[x] = static_cast<uint8_t>((row[x * 4 + 0] * 77 + row[x * 4 + 1] * 150 + row[x * 4 + 2] * 29) >> 8);
            }
        }
    } else if (info.format == ANDROID_BITMAP_FORMAT_RGB_565) {
        for (int y = 0; y < h; ++y) {
            const uint16_t* row = reinterpret_cast<const uint16_t*>(base + y * info.stride);
            uint8_t* outRow = gray + y * w;
            for (int x = 0; x < w; ++x) {
                uint16_t p = row[x];
                int r = ((p >> 11) & 0x1F) * 255 / 31;
                int g = ((p >> 5) & 0x3F) * 255 / 63;
                int b = (p & 0x1F) * 255 / 31;
                outRow[x] = static_cast<uint8_t>((r * 77 + g * 150 + b * 29) >> 8);
            }
        }
    }
    env->ReleaseByteArrayElements(outGray, dst, 0);
    AndroidBitmap_unlockPixels(env, bitmap);
}

// Returns flattened float array: [normX, normY, normW, normH, confidence, motionType, seedFrameIdx] * count
JNIEXPORT jfloatArray JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeDetectWatermarks(
    JNIEnv* env, jobject,
    jbyteArray packedGrayFrames, jint numFrames, jint w, jint h, jboolean detectMoving
) {
    jbyte* raw = env->GetByteArrayElements(packedGrayFrames, nullptr);
    const uint8_t* base = reinterpret_cast<const uint8_t*>(raw);
    int frameBytes = w * h;
    std::vector<const uint8_t*> ptrs(numFrames);
    for (int i = 0; i < numFrames; ++i) ptrs[i] = base + i * frameBytes;

    auto statics = detectStaticWatermarks(ptrs, w, h);
    std::vector<DetectedCandidate> all = statics;
    if (detectMoving) {
        auto movings = detectMovingWatermarks(ptrs, w, h, statics);
        all.insert(all.end(), movings.begin(), movings.end());
    }

    env->ReleaseByteArrayElements(packedGrayFrames, raw, JNI_ABORT);

    jfloatArray out = env->NewFloatArray(static_cast<jsize>(all.size() * 7));
    std::vector<jfloat> flat;
    flat.reserve(all.size() * 7);
    for (const auto& c : all) {
        flat.push_back(c.normX);
        flat.push_back(c.normY);
        flat.push_back(c.normW);
        flat.push_back(c.normH);
        flat.push_back(c.confidence);
        flat.push_back(static_cast<float>(c.motionType));
        flat.push_back(static_cast<float>(c.seedFrameIdx));
    }
    if (!flat.empty()) {
        env->SetFloatArrayRegion(out, 0, static_cast<jsize>(flat.size()), flat.data());
    }
    return out;
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeRefineWatermarkMask(
    JNIEnv* env, jobject,
    jbyteArray packedRgbFrames, jint numFrames,
    jint roiW, jint roiH,
    jint bx, jint by, jint bw, jint bh,
    jint dilatePx,
    jbyteArray outBinaryMask,
    jbyteArray outFeatherMask
) {
    jbyte* raw = env->GetByteArrayElements(packedRgbFrames, nullptr);
    const uint8_t* base = reinterpret_cast<const uint8_t*>(raw);
    int frameBytes = roiW * roiH * 3;
    std::vector<const uint8_t*> ptrs(numFrames);
    for (int i = 0; i < numFrames; ++i) ptrs[i] = base + i * frameBytes;

    jbyte* binPtr = env->GetByteArrayElements(outBinaryMask, nullptr);
    jbyte* feaPtr = env->GetByteArrayElements(outFeatherMask, nullptr);

    refineWatermarkMask(
        ptrs, roiW, roiH, bx, by, bw, bh, dilatePx,
        reinterpret_cast<uint8_t*>(binPtr),
        reinterpret_cast<uint8_t*>(feaPtr)
    );

    env->ReleaseByteArrayElements(packedRgbFrames, raw, JNI_ABORT);
    env->ReleaseByteArrayElements(outBinaryMask, binPtr, 0);
    env->ReleaseByteArrayElements(outFeatherMask, feaPtr, 0);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeBuildFeatherMask(
    JNIEnv* env, jobject,
    jbyteArray binaryMask, jint w, jint h, jint radius, jbyteArray outFeatherMask
) {
    jbyte* binPtr = env->GetByteArrayElements(binaryMask, nullptr);
    jbyte* feaPtr = env->GetByteArrayElements(outFeatherMask, nullptr);
    buildFeatherMask(reinterpret_cast<const uint8_t*>(binPtr), w, h, radius, reinterpret_cast<uint8_t*>(feaPtr));
    env->ReleaseByteArrayElements(binaryMask, binPtr, JNI_ABORT);
    env->ReleaseByteArrayElements(outFeatherMask, feaPtr, 0);
}

// Handle-based GradientTemplate for ultra-fast presence gating & sparse tracking
JNIEXPORT jlong JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeCreateTemplate(
    JNIEnv* env, jobject,
    jbyteArray packedGrayPatches, jint numPatches, jint pw, jint ph
) {
    jbyte* raw = env->GetByteArrayElements(packedGrayPatches, nullptr);
    const uint8_t* base = reinterpret_cast<const uint8_t*>(raw);
    std::vector<const uint8_t*> ptrs(numPatches);
    for (int i = 0; i < numPatches; ++i) ptrs[i] = base + i * pw * ph;

    auto* tmpl = new GradientTemplate(buildGradientTemplate(ptrs, pw, ph, 420));
    env->ReleaseByteArrayElements(packedGrayPatches, raw, JNI_ABORT);
    return reinterpret_cast<jlong>(tmpl);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeDestroyTemplate(
    JNIEnv*, jobject, jlong handle
) {
    if (handle != 0) {
        delete reinterpret_cast<GradientTemplate*>(handle);
    }
}

JNIEXPORT jfloat JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeMatchTemplateAt(
    JNIEnv* env, jobject,
    jlong handle, jbyteArray frameGray, jint imgW, jint imgH, jint ox, jint oy
) {
    if (handle == 0) return 0.0f;
    auto* tmpl = reinterpret_cast<const GradientTemplate*>(handle);
    jbyte* img = env->GetByteArrayElements(frameGray, nullptr);
    float s = matchTemplateAt(*tmpl, reinterpret_cast<const uint8_t*>(img), imgW, imgH, ox, oy);
    env->ReleaseByteArrayElements(frameGray, img, JNI_ABORT);
    return s;
}

// Returns [bestX, bestY, bestScore]
JNIEXPORT jfloatArray JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeSearchTemplate(
    JNIEnv* env, jobject,
    jlong handle, jbyteArray frameGray, jint imgW, jint imgH,
    jint minX, jint minY, jint maxX, jint maxY, jint coarseStep
) {
    jfloatArray out = env->NewFloatArray(3);
    jfloat vals[3] = {0, 0, -1};
    if (handle != 0) {
        auto* tmpl = reinterpret_cast<const GradientTemplate*>(handle);
        jbyte* img = env->GetByteArrayElements(frameGray, nullptr);
        MatchResult m = searchTemplateInRegion(
            *tmpl, reinterpret_cast<const uint8_t*>(img), imgW, imgH,
            minX, minY, maxX, maxY, coarseStep
        );
        env->ReleaseByteArrayElements(frameGray, img, JNI_ABORT);
        vals[0] = static_cast<float>(m.x);
        vals[1] = static_cast<float>(m.y);
        vals[2] = m.score;
    }
    env->SetFloatArrayRegion(out, 0, 3, vals);
    return out;
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeApplyEraseCover(
    JNIEnv* env, jobject,
    jbyteArray rgb24, jbyteArray binaryMask, jbyteArray featherMask,
    jint w, jint h, jint style, jint solidR, jint solidG, jint solidB
) {
    jbyte* rgb = env->GetByteArrayElements(rgb24, nullptr);
    jbyte* bin = env->GetByteArrayElements(binaryMask, nullptr);
    jbyte* fea = featherMask ? env->GetByteArrayElements(featherMask, nullptr) : nullptr;
    applyEraseCover(
        reinterpret_cast<uint8_t*>(rgb),
        reinterpret_cast<const uint8_t*>(bin),
        reinterpret_cast<const uint8_t*>(fea),
        w, h, style,
        static_cast<uint8_t>(solidR), static_cast<uint8_t>(solidG), static_cast<uint8_t>(solidB)
    );
    env->ReleaseByteArrayElements(rgb24, rgb, 0);
    env->ReleaseByteArrayElements(binaryMask, bin, JNI_ABORT);
    if (fea) env->ReleaseByteArrayElements(featherMask, fea, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeApplyMosaic(
    JNIEnv* env, jobject,
    jbyteArray rgb24, jbyteArray binaryMask, jbyteArray featherMask,
    jint w, jint h, jint blockSize
) {
    jbyte* rgb = env->GetByteArrayElements(rgb24, nullptr);
    jbyte* bin = env->GetByteArrayElements(binaryMask, nullptr);
    jbyte* fea = featherMask ? env->GetByteArrayElements(featherMask, nullptr) : nullptr;
    applyMosaic(
        reinterpret_cast<uint8_t*>(rgb),
        reinterpret_cast<const uint8_t*>(bin),
        reinterpret_cast<const uint8_t*>(fea),
        w, h, blockSize
    );
    env->ReleaseByteArrayElements(rgb24, rgb, 0);
    env->ReleaseByteArrayElements(binaryMask, bin, JNI_ABORT);
    if (fea) env->ReleaseByteArrayElements(featherMask, fea, JNI_ABORT);
}

// Returns [dx, dy, borderSad, dR, dG, dB]
JNIEXPORT jfloatArray JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeEstimateRingMotion(
    JNIEnv* env, jobject,
    jbyteArray prevRgb, jbyteArray currRgb, jbyteArray binaryMask,
    jint w, jint h, jint maxShift
) {
    jbyte* p = env->GetByteArrayElements(prevRgb, nullptr);
    jbyte* c = env->GetByteArrayElements(currRgb, nullptr);
    jbyte* m = env->GetByteArrayElements(binaryMask, nullptr);
    RingMotionResult r = estimateRingMotion(
        reinterpret_cast<const uint8_t*>(p),
        reinterpret_cast<const uint8_t*>(c),
        reinterpret_cast<const uint8_t*>(m),
        w, h, maxShift
    );
    env->ReleaseByteArrayElements(prevRgb, p, JNI_ABORT);
    env->ReleaseByteArrayElements(currRgb, c, JNI_ABORT);
    env->ReleaseByteArrayElements(binaryMask, m, JNI_ABORT);

    jfloatArray out = env->NewFloatArray(6);
    jfloat vals[6] = {r.dx, r.dy, r.borderSad, r.dR, r.dG, r.dB};
    env->SetFloatArrayRegion(out, 0, 6, vals);
    return out;
}

JNIEXPORT jint JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeTemporalBorrowCleanPixels(
    JNIEnv* env, jobject,
    jbyteArray currRgb, jbyteArray effectiveMask,
    jbyteArray packedHistRgbs, jbyteArray packedHistMasks,
    jint numHist, jint w, jint h
) {
    jbyte* cRgb = env->GetByteArrayElements(currRgb, nullptr);
    jbyte* cMask = env->GetByteArrayElements(effectiveMask, nullptr);
    jbyte* hRgbs = env->GetByteArrayElements(packedHistRgbs, nullptr);
    jbyte* hMasks = env->GetByteArrayElements(packedHistMasks, nullptr);

    int rgbBytes = w * h * 3;
    int maskBytes = w * h;
    std::vector<const uint8_t*> rPtrs(numHist), mPtrs(numHist);
    for (int i = 0; i < numHist; ++i) {
        rPtrs[i] = reinterpret_cast<const uint8_t*>(hRgbs) + i * rgbBytes;
        mPtrs[i] = reinterpret_cast<const uint8_t*>(hMasks) + i * maskBytes;
    }

    int rem = temporalBorrowCleanPixels(
        reinterpret_cast<uint8_t*>(cRgb),
        reinterpret_cast<uint8_t*>(cMask),
        rPtrs, mPtrs, w, h
    );

    env->ReleaseByteArrayElements(currRgb, cRgb, 0);
    env->ReleaseByteArrayElements(effectiveMask, cMask, 0);
    env->ReleaseByteArrayElements(packedHistRgbs, hRgbs, JNI_ABORT);
    env->ReleaseByteArrayElements(packedHistMasks, hMasks, JNI_ABORT);
    return rem;
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeHarmonicSeamBlend(
    JNIEnv* env, jobject,
    jbyteArray origRgb, jbyteArray inpaintedRgb,
    jbyteArray binaryMask, jbyteArray featherMask,
    jint w, jint h, jint iterations, jbyteArray outRgb
) {
    jbyte* orig = env->GetByteArrayElements(origRgb, nullptr);
    jbyte* inp = env->GetByteArrayElements(inpaintedRgb, nullptr);
    jbyte* bin = env->GetByteArrayElements(binaryMask, nullptr);
    jbyte* fea = featherMask ? env->GetByteArrayElements(featherMask, nullptr) : nullptr;
    jbyte* out = env->GetByteArrayElements(outRgb, nullptr);

    harmonicSeamBlend(
        reinterpret_cast<const uint8_t*>(orig),
        reinterpret_cast<const uint8_t*>(inp),
        reinterpret_cast<const uint8_t*>(bin),
        reinterpret_cast<const uint8_t*>(fea),
        w, h, iterations,
        reinterpret_cast<uint8_t*>(out)
    );

    env->ReleaseByteArrayElements(origRgb, orig, JNI_ABORT);
    env->ReleaseByteArrayElements(inpaintedRgb, inp, JNI_ABORT);
    env->ReleaseByteArrayElements(binaryMask, bin, JNI_ABORT);
    if (fea) env->ReleaseByteArrayElements(featherMask, fea, JNI_ABORT);
    env->ReleaseByteArrayElements(outRgb, out, 0);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeWarpAndAdaptPatch(
    JNIEnv* env, jobject,
    jbyteArray prevInpaintedRgb, jbyteArray currRgb,
    jbyteArray binaryMask, jbyteArray featherMask,
    jint w, jint h, jfloat dx, jfloat dy, jfloat dR, jfloat dG, jfloat dB
) {
    jbyte* prev = env->GetByteArrayElements(prevInpaintedRgb, nullptr);
    jbyte* curr = env->GetByteArrayElements(currRgb, nullptr);
    jbyte* bin = env->GetByteArrayElements(binaryMask, nullptr);
    jbyte* fea = featherMask ? env->GetByteArrayElements(featherMask, nullptr) : nullptr;

    warpAndAdaptPatch(
        reinterpret_cast<const uint8_t*>(prev),
        reinterpret_cast<uint8_t*>(curr),
        reinterpret_cast<const uint8_t*>(bin),
        reinterpret_cast<const uint8_t*>(fea),
        w, h, dx, dy, dR, dG, dB
    );

    env->ReleaseByteArrayElements(prevInpaintedRgb, prev, JNI_ABORT);
    env->ReleaseByteArrayElements(currRgb, curr, 0);
    env->ReleaseByteArrayElements(binaryMask, bin, JNI_ABORT);
    if (fea) env->ReleaseByteArrayElements(featherMask, fea, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_collector_videoeditor_engine_NativeEngine_nativeBlendTemporalKeyframe(
    JNIEnv* env, jobject,
    jbyteArray prevInpaintedRgb, jbyteArray newInpaintedRgb,
    jbyteArray binaryMask, jint w, jint h,
    jfloat dx, jfloat dy, jfloat newWeight
) {
    jbyte* prev = env->GetByteArrayElements(prevInpaintedRgb, nullptr);
    jbyte* curr = env->GetByteArrayElements(newInpaintedRgb, nullptr);
    jbyte* bin = env->GetByteArrayElements(binaryMask, nullptr);

    blendTemporalKeyframe(
        reinterpret_cast<const uint8_t*>(prev),
        reinterpret_cast<uint8_t*>(curr),
        reinterpret_cast<const uint8_t*>(bin),
        w, h, dx, dy, newWeight
    );

    env->ReleaseByteArrayElements(prevInpaintedRgb, prev, JNI_ABORT);
    env->ReleaseByteArrayElements(newInpaintedRgb, curr, 0);
    env->ReleaseByteArrayElements(binaryMask, bin, JNI_ABORT);
}

} // extern "C"

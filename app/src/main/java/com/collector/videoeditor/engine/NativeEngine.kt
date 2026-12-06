package com.collector.videoeditor.engine

import android.graphics.Bitmap
import java.nio.ByteBuffer

object NativeEngine {
    init {
        System.loadLibrary("collector_native")
    }

    external fun nativeCopyCropYuv420(
        srcY: ByteBuffer, srcU: ByteBuffer, srcV: ByteBuffer,
        srcW: Int, srcH: Int, srcYStride: Int, srcUStride: Int, srcVStride: Int, srcUPix: Int, srcVPix: Int,
        dstY: ByteBuffer, dstU: ByteBuffer, dstV: ByteBuffer,
        dstW: Int, dstH: Int, dstYStride: Int, dstUStride: Int, dstVStride: Int, dstUPix: Int, dstVPix: Int,
        cropX: Int, cropY: Int, cropW: Int, cropH: Int
    )

    external fun nativeExtractYuvRoiToRgb24(
        srcY: ByteBuffer, srcU: ByteBuffer, srcV: ByteBuffer,
        srcW: Int, srcH: Int, srcYStride: Int, srcUStride: Int, srcVStride: Int, srcUPix: Int, srcVPix: Int,
        rx: Int, ry: Int, rw: Int, rh: Int,
        outRgb24: ByteArray
    )

    external fun nativeWriteRgb24RoiToYuv(
        dstY: ByteBuffer, dstU: ByteBuffer, dstV: ByteBuffer,
        dstW: Int, dstH: Int, dstYStride: Int, dstUStride: Int, dstVStride: Int, dstUPix: Int, dstVPix: Int,
        rx: Int, ry: Int, rw: Int, rh: Int,
        rgb24: ByteArray,
        featherMask: ByteArray?
    )

    external fun nativeRgb24ToPlanarChw(rgb24: ByteArray, w: Int, h: Int, outDirectChw: ByteBuffer)
    external fun nativePlanarChwToRgb24(inDirectChw: ByteBuffer, w: Int, h: Int, outRgb24: ByteArray)
    external fun nativePrepareLama512Input(rgb24: ByteArray, binaryMask: ByteArray, srcW: Int, srcH: Int, outDirectFloatBuf: ByteBuffer)
    external fun nativeExtractLama512Output(inDirectFloatBuf: ByteBuffer, dstW: Int, dstH: Int, outRgb24: ByteArray)
    external fun nativeDilateBinaryMask(srcMask: ByteArray, w: Int, h: Int, radius: Int, dstMask: ByteArray)
    external fun nativeDownscaleYPlane(
        srcY: ByteBuffer, srcW: Int, srcH: Int, srcRowStride: Int,
        dstGray: ByteArray, dstW: Int, dstH: Int
    )

    external fun nativeBlitMaskedRoiToOverlay(
        overlayBitmap: Bitmap,
        rx: Int, ry: Int, rw: Int, rh: Int,
        rgb24: ByteArray,
        featherMask: ByteArray
    )

    external fun nativeBitmapToRgb24(bitmap: Bitmap, outRgb24: ByteArray)
    external fun nativeRgb24ToBitmap(rgb24: ByteArray, bitmap: Bitmap)
    external fun nativeBitmapToGray(bitmap: Bitmap, outGray: ByteArray)

    external fun nativeDetectWatermarks(
        packedGrayFrames: ByteArray,
        numFrames: Int,
        w: Int,
        h: Int,
        detectMoving: Boolean
    ): FloatArray

    external fun nativeRefineWatermarkMask(
        packedRgbFrames: ByteArray,
        numFrames: Int,
        roiW: Int,
        roiH: Int,
        bx: Int,
        by: Int,
        bw: Int,
        bh: Int,
        dilatePx: Int,
        outBinaryMask: ByteArray,
        outFeatherMask: ByteArray
    )

    external fun nativeBuildFeatherMask(
        binaryMask: ByteArray,
        w: Int,
        h: Int,
        radius: Int,
        outFeatherMask: ByteArray
    )

    external fun nativeCreateTemplate(
        packedGrayPatches: ByteArray,
        numPatches: Int,
        pw: Int,
        ph: Int
    ): Long

    external fun nativeDestroyTemplate(handle: Long)

    external fun nativeMatchTemplateAt(
        handle: Long,
        frameGray: ByteArray,
        imgW: Int,
        imgH: Int,
        ox: Int,
        oy: Int
    ): Float

    external fun nativeSearchTemplate(
        handle: Long,
        frameGray: ByteArray,
        imgW: Int,
        imgH: Int,
        minX: Int,
        minY: Int,
        maxX: Int,
        maxY: Int,
        coarseStep: Int
    ): FloatArray

    external fun nativeApplyEraseCover(
        rgb24: ByteArray,
        binaryMask: ByteArray,
        featherMask: ByteArray?,
        w: Int,
        h: Int,
        style: Int,
        solidR: Int,
        solidG: Int,
        solidB: Int
    )

    external fun nativeApplyMosaic(
        rgb24: ByteArray,
        binaryMask: ByteArray,
        featherMask: ByteArray?,
        w: Int,
        h: Int,
        blockSize: Int
    )

    external fun nativeEstimateRingMotion(
        prevRgb: ByteArray,
        currRgb: ByteArray,
        binaryMask: ByteArray,
        w: Int,
        h: Int,
        maxShift: Int
    ): FloatArray

    external fun nativeTemporalBorrowCleanPixels(
        currRgb: ByteArray,
        effectiveMask: ByteArray,
        packedHistRgbs: ByteArray,
        packedHistMasks: ByteArray,
        numHist: Int,
        w: Int,
        h: Int
    ): Int

    external fun nativeHarmonicSeamBlend(
        origRgb: ByteArray,
        inpaintedRgb: ByteArray,
        binaryMask: ByteArray,
        featherMask: ByteArray?,
        w: Int,
        h: Int,
        iterations: Int,
        outRgb: ByteArray
    )

    external fun nativeWarpAndAdaptPatch(
        prevInpaintedRgb: ByteArray,
        currRgb: ByteArray,
        binaryMask: ByteArray,
        featherMask: ByteArray?,
        w: Int,
        h: Int,
        dx: Float,
        dy: Float,
        dR: Float,
        dG: Float,
        dB: Float
    )

    external fun nativeBlendTemporalKeyframe(
        prevInpaintedRgb: ByteArray,
        newInpaintedRgb: ByteArray,
        binaryMask: ByteArray,
        w: Int,
        h: Int,
        dx: Float,
        dy: Float,
        newWeight: Float
    )
}

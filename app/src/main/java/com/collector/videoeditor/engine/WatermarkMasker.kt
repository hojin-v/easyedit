package com.collector.videoeditor.engine

import android.media.Image
import com.collector.videoeditor.model.RemovalMode
import com.collector.videoeditor.model.WatermarkTrack
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Ultra-fast, zero-AI native C++ YUV420 fixed-region watermark masker.
 * Touches ONLY the masked ROI pixels on active frames (< 0.5 ms/frame),
 * enabling full hardware-codec export speed on mobile devices!
 */
class WatermarkMasker(
    private val tracks: List<WatermarkTrack>,
    private val frameW: Int,
    private val frameH: Int
) {
    var maskedFramesRun: Int = 0
        private set
    var skippedCleanFrames: Int = 0
        private set

    private data class CachedRoi(
        val roiX: Int,
        val roiY: Int,
        val roiW: Int,
        val roiH: Int,
        val binaryMask: ByteArray,
        val featherMask: ByteArray,
        val roiRgb: ByteArray
    )

    private val roiCache = HashMap<Long, CachedRoi>()

    private fun getRoi(track: WatermarkTrack): CachedRoi = roiCache.getOrPut(track.id) {
        val wmX = (track.normX * frameW).roundToInt().coerceIn(0, (frameW - 8).coerceAtLeast(0))
        val wmY = (track.normY * frameH).roundToInt().coerceIn(0, (frameH - 8).coerceAtLeast(0))
        val wmW = (track.normW * frameW).roundToInt().coerceIn(8, (frameW - wmX).coerceAtLeast(8))
        val wmH = (track.normH * frameH).roundToInt().coerceIn(8, (frameH - wmY).coerceAtLeast(8))

        val pad = max(20, (max(wmW, wmH) * 0.20f).roundToInt()).coerceAtMost(56)
        val rx = ((wmX - pad).coerceAtLeast(0)) and 1.inv()
        val ry = ((wmY - pad).coerceAtLeast(0)) and 1.inv()
        val rRight = min(frameW, wmX + wmW + pad)
        val rBot = min(frameH, wmY + wmH + pad)
        val rw = ((rRight - rx) and 1.inv()).coerceAtLeast(16)
        val rh = ((rBot - ry) and 1.inv()).coerceAtLeast(16)

        val binMask = ByteArray(rw * rh)
        val lx = (wmX - rx).coerceIn(0, rw - 1)
        val ly = (wmY - ry).coerceIn(0, rh - 1)
        val xEnd = min(rw, lx + wmW)
        val yEnd = min(rh, ly + wmH)
        for (y in ly until yEnd) {
            val rowOff = y * rw
            for (x in lx until xEnd) {
                binMask[rowOff + x] = 255.toByte()
            }
        }

        val featherMask = ByteArray(rw * rh)
        NativeEngine.nativeBuildFeatherMask(binMask, rw, rh, 4, featherMask)

        CachedRoi(rx, ry, rw, rh, binMask, featherMask, ByteArray(rw * rh * 3))
    }

    /**
     * Applies all active fixed-region masks directly onto the decoded YUV420 hardware [image] in-place.
     */
    fun processYuvFrameInPlace(image: Image, timeMs: Long) {
        var anyActive = false
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        for (track in tracks) {
            if (track.positionAt(timeMs) == null) continue
            anyActive = true

            val roi = getRoi(track)
            NativeEngine.nativeExtractYuvRoiToRgb24(
                yPlane.buffer, uPlane.buffer, vPlane.buffer,
                image.width, image.height,
                yPlane.rowStride, uPlane.rowStride, vPlane.rowStride,
                uPlane.pixelStride, vPlane.pixelStride,
                roi.roiX, roi.roiY, roi.roiW, roi.roiH,
                roi.roiRgb
            )

            when (track.removalMode) {
                RemovalMode.BLUR_COVER -> {
                    NativeEngine.nativeApplyEraseCover(
                        roi.roiRgb, roi.binaryMask, roi.featherMask,
                        roi.roiW, roi.roiH, 2, 0, 0, 0
                    )
                }
                RemovalMode.AMBIENT_COVER -> {
                    NativeEngine.nativeApplyEraseCover(
                        roi.roiRgb, roi.binaryMask, roi.featherMask,
                        roi.roiW, roi.roiH, 0, 0, 0, 0
                    )
                }
                RemovalMode.SOLID_DARK -> {
                    NativeEngine.nativeApplyEraseCover(
                        roi.roiRgb, roi.binaryMask, roi.featherMask,
                        roi.roiW, roi.roiH, 1, 18, 18, 22
                    )
                }
                RemovalMode.MOSAIC -> {
                    NativeEngine.nativeApplyMosaic(
                        roi.roiRgb, roi.binaryMask, roi.featherMask,
                        roi.roiW, roi.roiH, track.mosaicBlockSize
                    )
                }
            }

            NativeEngine.nativeWriteRgb24RoiToYuv(
                yPlane.buffer, uPlane.buffer, vPlane.buffer,
                image.width, image.height,
                yPlane.rowStride, uPlane.rowStride, vPlane.rowStride,
                uPlane.pixelStride, vPlane.pixelStride,
                roi.roiX, roi.roiY, roi.roiW, roi.roiH,
                roi.roiRgb,
                roi.featherMask
            )
        }

        if (anyActive) maskedFramesRun++ else skippedCleanFrames++
    }
}

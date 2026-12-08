package com.collector.videoeditor

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.collector.videoeditor.engine.VideoExporter
import com.collector.videoeditor.engine.VideoProbe
import com.collector.videoeditor.model.CropRect
import com.collector.videoeditor.model.ExportCodec
import com.collector.videoeditor.model.ExportConfig
import com.collector.videoeditor.model.RemovalMode
import com.collector.videoeditor.model.TimeInterval
import com.collector.videoeditor.model.TimelineSegment
import com.collector.videoeditor.model.WatermarkTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Brand-new real-device edge-case & stress test suite covering untested scenarios:
 *  1. Video-only (silent, 0 audio tracks) — both lossless & GPU crop+watermark
 *  2. 2nd-generation re-edit of an already-exported EasyCut MP4 (with existing ctts v0 + edts/elst)
 *  3. 10 simultaneous masks (> MAX_MASKS=8 overflow guard) + SOLID_DARK + intermittent ON/OFF intervals + odd crop
 *  4. 90°, 180°, and 270° rotated videos + crop + watermark (verifies KEY_ROTATION=0 fix — zero double-rotation!)
 *  5. 5 non-keyframe-aligned ultra-short & mid-GOP cuts across 56 min (verifies tail-audio deferral -> |diff| <= 25ms)
 *  6. Custom bitrate control (1.0 Mbps vs 4.0 Mbps)
 *  7. Mid-export cancellation -> prompt abort, clean file cleanup, zero MediaCodec/EGL leak
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class FreshEdgeCaseSuiteTest {

    companion object {
        private const val TAG = "FRESH_EDGE_SUITE"
        private const val DOWNLOAD_DIR = "/sdcard/Download"
        private const val GALLERY_DIR = "/sdcard/Movies/CollectorEditor"
    }

    private fun appContext() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun keepOutputs(): Boolean =
        InstrumentationRegistry.getArguments().getString("keep_output") == "true"

    private fun auditFrameDir(): File =
        File(appContext().externalCacheDir, "fresh_audit_frames").apply { mkdirs() }

    private fun findZxzccFile(): File {
        val dir = File(DOWNLOAD_DIR)
        val match = dir.listFiles()?.firstOrNull { it.name.contains("zxzcc00", ignoreCase = true) }
        assertTrue("zxzcc00 video must exist in $DOWNLOAD_DIR", match != null && match.exists() && match.canRead())
        return match!!
    }

    @Test
    fun test01_silentVideo_noAudioTrack_losslessAndGpuTranscode() {
        runBlocking {
            val src = findZxzccFile()
            val silentSrc = File(appContext().cacheDir, "silent_src_8s.mp4")
            try {
                createSampleMp4(src, silentSrc, startUs = 1_500_000_000L, durUs = 8_000_000L, rotationDeg = 0, includeAudio = false)
                val info = VideoProbe.probe(appContext(), Uri.fromFile(silentSrc), silentSrc.absolutePath)
                assertFalse("Silent source must have hasAudio == false", info.hasAudio)

                // (a) Lossless splice on silent video
                val segs = listOf(
                    TimelineSegment(1, 0L, 3_000L, keep = true),
                    TimelineSegment(2, 5_000L, info.durationMs, keep = true)
                )
                val resLossless = VideoExporter.export(
                    appContext(), info, segs, CropRect(), emptyList(),
                    ExportConfig(losslessStreamCopy = true, outputFileName = "fresh_silent_lossless.mp4")
                ) {}
                val outL = File(resLossless.outputPath)
                try {
                    val chkL = verifyIntegrity(outL, expectAudio = false, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L, 2_500L))
                    Log.i(TAG, "[Silent Lossless] dur=${resLossless.outputDurationMs}ms, size=${resLossless.outputSizeBytes}, $chkL")
                    assertTrue("Must use stream copy", resLossless.usedStreamCopy)
                    assertEquals("0 audio tracks", false, chkL.hasAudio)
                    assertEquals("0 backward frames", 0, chkL.hwDecodeBackward)
                    assertEquals("0 black thumbs", 0, chkL.blackThumbCount)
                } finally {
                    if (!keepOutputs()) try { outL.delete() } catch (_: Exception) {}
                }

                // (b) GPU crop + watermark on silent video
                val crop = CropRect(0.10f, 0.10f, 0.90f, 0.90f)
                val mask = listOf(
                    WatermarkTrack(1L, "SilentMask", 0.70f, 0.15f, 0.18f, 0.18f, emptyList(), RemovalMode.SOLID_DARK)
                )
                val resGpu = VideoExporter.export(
                    appContext(), info, listOf(TimelineSegment(1, 0L, 4_000L, keep = true)), crop, mask,
                    ExportConfig(losslessStreamCopy = false, outputFileName = "fresh_silent_gpu.mp4")
                ) {}
                val outG = File(resGpu.outputPath)
                try {
                    val chkG = verifyIntegrity(outG, expectAudio = false, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L))
                    Log.i(TAG, "[Silent GPU] ${resGpu.outputWidth}x${resGpu.outputHeight}, dur=${resGpu.outputDurationMs}ms, $chkG")
                    assertFalse("Must transcode", resGpu.usedStreamCopy)
                    assertEquals("0 audio tracks", false, chkG.hasAudio)
                    assertEquals("0 backward frames", 0, chkG.hwDecodeBackward)
                    assertEquals("0 black thumbs", 0, chkG.blackThumbCount)
                } finally {
                    if (!keepOutputs()) try { outG.delete() } catch (_: Exception) {}
                }
            } finally {
                try { silentSrc.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test02_secondGenerationReEdit_editAlreadyExportedMp4() {
        runBlocking {
            val gen1 = File(GALLERY_DIR, "zxzcc_test_multisplice_35s.mp4")
            assertTrue("Gen-1 EasyCut MP4 must exist for 2nd-gen re-edit test", gen1.exists() && gen1.length() > 1_000_000L)

            val info = VideoProbe.probe(appContext(), Uri.fromFile(gen1), gen1.absolutePath)
            // Cut out the middle (12s..20s) from an already-exported EasyCut MP4 (which already has ctts v0 + edts/elst!)
            val segs = listOf(
                TimelineSegment(1, 2_000L, 12_000L, keep = true),
                TimelineSegment(2, 20_000L, 30_000L, keep = true)
            )
            val res = VideoExporter.export(
                appContext(), info, segs, CropRect(), emptyList(),
                ExportConfig(losslessStreamCopy = true, outputFileName = "fresh_gen2_reedit_20s.mp4")
            ) {}
            val outFile = File(res.outputPath)
            try {
                val chk = verifyIntegrity(outFile, expectAudio = true, expectCttsV0 = true, decodeSeekPointsMs = listOf(0L, 8_500L, 15_000L))
                Log.i(TAG, "[Gen2 ReEdit] dur=${res.outputDurationMs}ms, size=${res.outputSizeBytes}, $chk")
                assertTrue("Must use lossless stream copy", res.usedStreamCopy)
                assertEquals("Must maintain ctts v0 on 2nd-gen edit", 0, chk.cttsVersion)
                assertTrue("No overlapping audio stts delta (<1024), got ${chk.minAudioSttsDelta}", chk.minAudioSttsDelta >= 1024L)
                assertTrue("Gen2 A/V diff <= 25ms, got ${chk.avDurDiffMs}ms", abs(chk.avDurDiffMs) <= 25L)
                assertEquals("0 backward frames on Gen2 re-edit", 0, chk.hwDecodeBackward)
                assertTrue("Audio decode OK", chk.hwAudioDecodedFrames > 100)
                assertEquals("0 black thumbs on Gen2 re-edit", 0, chk.blackThumbCount)
            } finally {
                if (!keepOutputs()) try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test03_maxMasksOverflowAndIntermittentToggle_all4Modes_oddCrop() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            // Odd non-16-aligned crop + 10 masks (> MAX_MASKS=8!) with intermittent ON/OFF intervals + all 4 modes incl. SOLID_DARK!
            val oddCrop = CropRect(0.11f, 0.09f, 0.89f, 0.91f)
            val segs = listOf(TimelineSegment(1, 3_060_000L, 3_068_000L, keep = true)) // 8s
            val intervals = listOf(
                TimeInterval(3_060_000L, 3_062_000L), // 0..2s ON
                TimeInterval(3_064_000L, 3_066_000L)  // 4..6s ON (2..4s and 6..8s OFF!)
            )
            val modes = listOf(
                RemovalMode.SOLID_DARK,
                RemovalMode.MOSAIC,
                RemovalMode.BLUR_COVER,
                RemovalMode.AMBIENT_COVER
            )
            val tenMasks = (0 until 10).map { idx ->
                WatermarkTrack(
                    id = 100L + idx,
                    label = "Mask#$idx",
                    normX = 0.14f + (idx % 5) * 0.14f,
                    normY = if (idx < 5) 0.12f else 0.72f,
                    normW = 0.11f,
                    normH = 0.12f,
                    activeIntervals = intervals,
                    removalMode = modes[idx % modes.size],
                    mosaicBlockSize = 16
                )
            }

            val res = VideoExporter.export(
                appContext(), info, segs, oddCrop, tenMasks,
                ExportConfig(losslessStreamCopy = false, outputFileName = "fresh_10masks_toggle_oddcrop_8s.mp4")
            ) {}
            val outFile = File(res.outputPath)
            try {
                val chk = verifyIntegrity(outFile, expectAudio = true, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L, 3_500L))
                Log.i(TAG, "[10Masks+Toggle+OddCrop] ${res.outputWidth}x${res.outputHeight}, masked=${res.maskedFramesRun}f, cleanSkipped=${res.skippedCleanFrames}f, $chk")
                assertTrue("Both masked (~120f) and cleanSkipped (~120f) frames must occur", res.maskedFramesRun in 90..150 && res.skippedCleanFrames in 90..150)
                assertTrue("No overlapping audio stts delta (<1024), got ${chk.minAudioSttsDelta}", chk.minAudioSttsDelta >= 1024L)
                assertTrue("A/V diff <= 25ms, got ${chk.avDurDiffMs}ms", abs(chk.avDurDiffMs) <= 25L)
                assertEquals("0 backward frames", 0, chk.hwDecodeBackward)
                assertEquals("0 black thumbs", 0, chk.blackThumbCount)

                saveFramePng(outFile, 1_000_000L, "fresh_masks_ON_1s.png")
                saveFramePng(outFile, 3_000_000L, "fresh_masks_OFF_3s.png")
            } finally {
                if (!keepOutputs()) try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test04_rotations90_180_270_uprightVisualAndCoordCheck() {
        runBlocking {
            val src = findZxzccFile()
            for (rot in listOf(90, 180, 270)) {
                val rotTemp = File(appContext().cacheDir, "rot_${rot}_src.mp4")
                try {
                    createSampleMp4(src, rotTemp, startUs = 3_060_000_000L, durUs = 4_000_000L, rotationDeg = rot, includeAudio = true)
                    val rotInfo = VideoProbe.probe(appContext(), Uri.fromFile(rotTemp), rotTemp.absolutePath)
                    assertEquals("Probed rotation must match $rot", rot, rotInfo.rotation)

                    // Crop slightly + put a crisp SOLID_DARK box at TOP-LEFT (0.05, 0.05) and MOSAIC at TOP-RIGHT (0.65, 0.05) in display coords!
                    val crop = CropRect(0.05f, 0.05f, 0.95f, 0.95f)
                    val masks = listOf(
                        WatermarkTrack(1L, "TopLeftDark", 0.08f, 0.08f, 0.22f, 0.14f, emptyList(), RemovalMode.SOLID_DARK),
                        WatermarkTrack(2L, "TopRightMosaic", 0.68f, 0.08f, 0.22f, 0.14f, emptyList(), RemovalMode.MOSAIC, 18)
                    )
                    val res = VideoExporter.export(
                        appContext(), rotInfo, listOf(TimelineSegment(1, 0L, rotInfo.durationMs, keep = true)), crop, masks,
                        ExportConfig(losslessStreamCopy = false, outputFileName = "fresh_rot${rot}_crop_wm_4s.mp4")
                    ) {}
                    val outFile = File(res.outputPath)
                    try {
                        val outInfo = VideoProbe.probe(appContext(), Uri.fromFile(outFile), outFile.absolutePath)
                        val chk = verifyIntegrity(outFile, expectAudio = true, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L))
                        Log.i(TAG, "[Rot$rot] display=${outInfo.displayWidth}x${outInfo.displayHeight}, rot=${outInfo.rotation}, $chk")
                        assertEquals("Output rotation must stay $rot", rot, outInfo.rotation)
                        if (rot == 90 || rot == 270) {
                            assertTrue("Rot $rot display must be portrait (W < H)", outInfo.displayWidth < outInfo.displayHeight)
                        } else {
                            assertTrue("Rot 180 display must be landscape (W > H)", outInfo.displayWidth > outInfo.displayHeight)
                        }
                        assertTrue("No overlapping audio stts delta (<1024), got ${chk.minAudioSttsDelta}", chk.minAudioSttsDelta >= 1024L)
                        assertTrue("A/V diff <= 25ms, got ${chk.avDurDiffMs}ms", abs(chk.avDurDiffMs) <= 25L)
                        assertEquals("0 backward frames", 0, chk.hwDecodeBackward)
                        assertEquals("0 black thumbs", 0, chk.blackThumbCount)

                        // Verify pixel brightness inside TOP-LEFT SOLID_DARK box on the CROPPED upright bitmap!
                        // Source mask is (0.08..0.30, 0.08..0.22), crop is (0.05..0.95, 0.05..0.95) ->
                        // inside cropped output, mask sits at (0.033..0.278, 0.033..0.189); sample inner core (0.06..0.24, 0.06..0.16)
                        val bmp = saveFramePng(outFile, 2_000_000L, "fresh_rot${rot}_2s.png")
                        assertTrue("Decoded upright bitmap must not be null", bmp != null)
                        val darkBoxLuma = regionMeanLuma(bmp!!, 0.06f, 0.06f, 0.18f, 0.10f)
                        Log.i(TAG, "[Rot$rot] Top-Left SOLID_DARK inner core mean luma = $darkBoxLuma (expected < 30)")
                        assertTrue("Rot $rot: SOLID_DARK mask MUST land in Display Top-Left! Got luma=$darkBoxLuma", darkBoxLuma in 0..30)
                        bmp.recycle()
                    } finally {
                        if (!keepOutputs()) try { outFile.delete() } catch (_: Exception) {}
                    }
                } finally {
                    try { rotTemp.delete() } catch (_: Exception) {}
                }
            }
        }
    }

    @Test
    fun test05_nonKeyframeUltraShortAnd5Splice_zeroDrift() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            // 5 NON-keyframe-aligned segments including a 0.5s sub-GOP ultra-short clip!
            val segs = listOf(
                TimelineSegment(1, 120_350L, 120_850L, keep = true),     // 0.5s sub-GOP!
                TimelineSegment(2, 720_200L, 724_650L, keep = true),     // 4.45s mid-GOP
                TimelineSegment(3, 1_590_400L, 1_594_750L, keep = true), // 4.35s mid-GOP
                TimelineSegment(4, 2_400_150L, 2_404_800L, keep = true), // 4.65s mid-GOP
                TimelineSegment(5, 3_120_300L, 3_124_900L, keep = true)  // 4.60s mid-GOP
            )
            val res = VideoExporter.export(
                appContext(), info, segs, CropRect(), emptyList(),
                ExportConfig(losslessStreamCopy = true, outputFileName = "fresh_5splice_nonkf_zero_drift.mp4")
            ) {}
            val outFile = File(res.outputPath)
            try {
                val chk = verifyIntegrity(
                    outFile = outFile,
                    expectAudio = true,
                    expectCttsV0 = true,
                    decodeSeekPointsMs = listOf(0L, 4_500L, 9_500L, 14_500L)
                )
                Log.i(TAG, "[5Splice Non-KF] dur=${res.outputDurationMs}ms, elapsed=${res.elapsedMs}ms, $chk")
                assertTrue("Must use lossless stream copy", res.usedStreamCopy)
                assertEquals("Must have ctts v0", 0, chk.cttsVersion)
                assertTrue("No overlapping audio stts delta (<1024), got ${chk.minAudioSttsDelta}", chk.minAudioSttsDelta >= 1024L)
                assertTrue("Zero cumulative drift across 5 non-KF splices (|diff| <= 25ms), got ${chk.avDurDiffMs}ms", abs(chk.avDurDiffMs) <= 25L)
                assertEquals("0 backward frames across all boundaries", 0, chk.hwDecodeBackward)
                assertTrue("Audio HW decode OK", chk.hwAudioDecodedFrames > 100)
                assertEquals("0 black thumbs", 0, chk.blackThumbCount)
            } finally {
                if (!keepOutputs()) try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test06_qualityScaleBitrateControl_lowVsHigh() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)
            val segs = listOf(TimelineSegment(1, 3_060_000L, 3_068_000L, keep = true)) // 8s

            val resLow = VideoExporter.export(
                appContext(), info, segs, CropRect(), emptyList(),
                ExportConfig(
                    losslessStreamCopy = false,
                    matchSourceBitrate = true,
                    qualityScale = 0.45f,
                    outputFileName = "fresh_quality_low_8s.mp4"
                )
            ) {}
            val resHigh = VideoExporter.export(
                appContext(), info, segs, CropRect(), emptyList(),
                ExportConfig(
                    losslessStreamCopy = false,
                    matchSourceBitrate = true,
                    qualityScale = 1.0f,
                    outputFileName = "fresh_quality_high_8s.mp4"
                )
            ) {}
            val fLow = File(resLow.outputPath)
            val fHigh = File(resHigh.outputPath)
            try {
                val ratio = fHigh.length().toDouble() / fLow.length().coerceAtLeast(1L).toDouble()
                Log.i(TAG, "[QualityScale Control] 0.45x=${fLow.length()/1024}KB vs 1.0x=${fHigh.length()/1024}KB (ratio=${"%.2f".format(ratio)}x)")
                assertTrue("1.0x quality file must be > 1.5x larger than 0.45x file, got ${"%.2f".format(ratio)}x", ratio > 1.5)

                val chkL = verifyIntegrity(fLow, expectAudio = true, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L))
                val chkH = verifyIntegrity(fHigh, expectAudio = true, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L))
                assertTrue("Low quality A/V diff <= 25ms, got ${chkL.avDurDiffMs}ms", abs(chkL.avDurDiffMs) <= 25L)
                assertTrue("High quality A/V diff <= 25ms, got ${chkH.avDurDiffMs}ms", abs(chkH.avDurDiffMs) <= 25L)
                assertEquals(0, chkL.blackThumbCount)
                assertEquals(0, chkH.blackThumbCount)
            } finally {
                if (!keepOutputs()) {
                    try { fLow.delete() } catch (_: Exception) {}
                    try { fHigh.delete() } catch (_: Exception) {}
                }
            }
        }
    }

    @Test
    fun test07_midExportCancellation_cleanAbortAndNoCodecLeak() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            val cancelName = "fresh_should_be_cancelled.mp4"
            val segsLong = listOf(TimelineSegment(1, 3_000_000L, 3_040_000L, keep = true)) // 40s GPU transcode
            var caughtCancel = false
            val tStart = System.currentTimeMillis()
            val job = launch {
                try {
                    VideoExporter.export(
                        appContext(), info, segsLong, CropRect(0.1f, 0.1f, 0.9f, 0.9f), emptyList(),
                        ExportConfig(losslessStreamCopy = false, outputFileName = cancelName)
                    ) {}
                } catch (e: CancellationException) {
                    caughtCancel = true
                    throw e
                }
            }
            delay(400L)
            val tCancelReq = System.currentTimeMillis()
            job.cancel()
            job.join()
            val abortElapsedMs = System.currentTimeMillis() - tCancelReq

            val cacheTemp = File(appContext().cacheDir, "export_$cancelName")
            val galleryFile = File(GALLERY_DIR, cancelName)
            Log.i(TAG, "[Cancel] caughtCancel=$caughtCancel, abortMs=${abortElapsedMs}ms, cacheExists=${cacheTemp.exists()}, galleryExists=${galleryFile.exists()}")
            assertTrue("Cancellation must be observed", caughtCancel)
            assertTrue("Must abort promptly (< 3000ms), took ${abortElapsedMs}ms", abortElapsedMs < 3_000L)
            assertFalse("Cancelled temp file must be deleted from cache", cacheTemp.exists())
            assertFalse("Cancelled file must NOT be published to Gallery", galleryFile.exists())

            // Immediately run another GPU export to verify ZERO leaked MediaCodec/EGL resources!
            val recoveryRes = VideoExporter.export(
                appContext(), info, listOf(TimelineSegment(1, 3_060_000L, 3_063_000L, keep = true)),
                CropRect(0.1f, 0.1f, 0.9f, 0.9f), emptyList(),
                ExportConfig(losslessStreamCopy = false, outputFileName = "fresh_post_cancel_recovery_3s.mp4")
            ) {}
            val recFile = File(recoveryRes.outputPath)
            try {
                val chk = verifyIntegrity(recFile, expectAudio = true, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L))
                Log.i(TAG, "[PostCancel Recovery] elapsed=${recoveryRes.elapsedMs}ms, $chk")
                assertTrue("Recovery export must succeed cleanly", recFile.exists() && recFile.length() > 100_000L)
                assertEquals("0 black thumbs", 0, chk.blackThumbCount)
                assertEquals("0 backward frames", 0, chk.hwDecodeBackward)
            } finally {
                if (!keepOutputs()) try { recFile.delete() } catch (_: Exception) {}
            }
        }
    }

    // ---- Helpers ----

    private fun createSampleMp4(src: File, out: File, startUs: Long, durUs: Long, rotationDeg: Int, includeAudio: Boolean) {
        val ex = MediaExtractor()
        val mux = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            ex.setDataSource(src.absolutePath)
            var vIn = -1
            var aIn = -1
            for (i in 0 until ex.trackCount) {
                val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/") && vIn < 0) vIn = i
                if (m.startsWith("audio/") && aIn < 0) aIn = i
            }
            val vOut = mux.addTrack(ex.getTrackFormat(vIn))
            val aOut = if (includeAudio && aIn >= 0) mux.addTrack(ex.getTrackFormat(aIn)) else -1
            if (rotationDeg != 0) mux.setOrientationHint(rotationDeg)
            mux.start()

            val buf = ByteBuffer.allocateDirect(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            ex.selectTrack(vIn)
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var baseUs = -1L
            var lastPts = -1L
            while (true) {
                val ts = ex.sampleTime
                if (ts < 0 || (baseUs >= 0 && ts > baseUs + durUs)) break
                val sz = ex.readSampleData(buf, 0)
                if (sz <= 0) break
                if (baseUs < 0) baseUs = ts
                var outPts = (ts - baseUs).coerceAtLeast(0L)
                if (outPts <= lastPts) outPts = lastPts + 1000L
                lastPts = outPts
                info.set(0, sz, outPts, if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                mux.writeSampleData(vOut, buf, info)
                if (!ex.advance()) break
            }
            ex.unselectTrack(vIn)
            if (aOut >= 0 && baseUs >= 0) {
                ex.selectTrack(aIn)
                ex.seekTo(baseUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var lastA = -1L
                while (true) {
                    val ts = ex.sampleTime
                    if (ts < 0 || ts > baseUs + durUs) break
                    if (ts < baseUs) { if (!ex.advance()) break; continue }
                    val sz = ex.readSampleData(buf, 0)
                    if (sz <= 0) break
                    var outPts = ts - baseUs
                    if (outPts <= lastA) outPts = lastA + 1000L
                    lastA = outPts
                    info.set(0, sz, outPts, 0)
                    mux.writeSampleData(aOut, buf, info)
                    if (!ex.advance()) break
                }
            }
            mux.stop()
        } finally {
            try { mux.release() } catch (_: Exception) {}
            try { ex.release() } catch (_: Exception) {}
        }
    }

    private fun saveFramePng(mediaFile: File, timeUs: Long, fileName: String): Bitmap? {
        val ret = MediaMetadataRetriever()
        return try {
            ret.setDataSource(mediaFile.absolutePath)
            val bmp = ret.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: ret.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            if (bmp != null) {
                val outFile = File(auditFrameDir(), fileName)
                FileOutputStream(outFile).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 90, fos)
                }
                Log.i(TAG, "[FreshPNG] Saved ${outFile.name} (${bmp.width}x${bmp.height}, ${outFile.length() / 1024} KB)")
            }
            bmp
        } finally {
            ret.release()
        }
    }

    private fun regionMeanLuma(bmp: Bitmap, nx: Float, ny: Float, nw: Float, nh: Float): Int {
        val x0 = (bmp.width * nx).toInt().coerceIn(0, bmp.width - 1)
        val y0 = (bmp.height * ny).toInt().coerceIn(0, bmp.height - 1)
        val x1 = (bmp.width * (nx + nw)).toInt().coerceIn(x0 + 1, bmp.width)
        val y1 = (bmp.height * (ny + nh)).toInt().coerceIn(y0 + 1, bmp.height)
        var sum = 0L
        var cnt = 0
        for (y in y0 until y1 step 3) {
            for (x in x0 until x1 step 3) {
                val p = bmp.getPixel(x, y)
                sum += (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                cnt++
            }
        }
        return if (cnt > 0) (sum / cnt).toInt() else -1
    }

    private data class Integrity(
        val videoMime: String,
        val hasAudio: Boolean,
        val videoDurMs: Long,
        val audioDurMs: Long,
        val avDurDiffMs: Long,
        val cttsVersion: Int,
        val minAudioSttsDelta: Long,
        val hwDecodedFrames: Int,
        val hwDecodeBackward: Int,
        val hwAudioDecodedFrames: Int,
        val blackThumbCount: Int
    )

    private fun verifyIntegrity(
        outFile: File,
        expectAudio: Boolean,
        expectCttsV0: Boolean,
        decodeSeekPointsMs: List<Long>
    ): Integrity {
        val cttsVer = if (expectCttsV0) readVideoCttsVersion(outFile) else -1
        val minAudioDelta = if (expectAudio) readMinAudioSttsDelta(outFile) else -1L
        val ex = MediaExtractor()
        var vMime = ""
        var vDurMs = 0L
        var aDurMs = 0L
        var hasAudio = false
        var totalDecoded = 0
        var totalBackward = 0
        var audioDecoded = 0
        try {
            ex.setDataSource(outFile.absolutePath)
            var ov = -1
            var oa = -1
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val m = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (m.startsWith("video/") && ov < 0) {
                    ov = i; vMime = m; vDurMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                }
                if (m.startsWith("audio/") && oa < 0) {
                    oa = i; hasAudio = true; aDurMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                }
            }
            assertTrue("Must have video track", ov >= 0)
            assertEquals("Audio presence mismatch", expectAudio, hasAudio)

            ex.selectTrack(ov)
            val dec = MediaCodec.createDecoderByType(vMime)
            try {
                dec.configure(ex.getTrackFormat(ov), null, null, 0)
                dec.start()
                val info = MediaCodec.BufferInfo()
                for (seekMs in decodeSeekPointsMs) {
                    dec.flush()
                    ex.seekTo(seekMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val pts = ArrayList<Long>()
                    var fed = 0; var eos = false
                    val t0 = System.currentTimeMillis()
                    while (pts.size < 80 && System.currentTimeMillis() - t0 < 6_000L) {
                        if (!eos) {
                            val inIdx = dec.dequeueInputBuffer(5_000L)
                            if (inIdx >= 0) {
                                val sz = ex.readSampleData(dec.getInputBuffer(inIdx)!!, 0)
                                val ts = ex.sampleTime
                                if (sz < 0 || fed >= 110) {
                                    dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true
                                } else {
                                    dec.queueInputBuffer(inIdx, 0, sz, ts, 0); ex.advance(); fed++
                                }
                            }
                        }
                        val outIdx = dec.dequeueOutputBuffer(info, 5_000L)
                        if (outIdx >= 0) {
                            if (info.size > 0) pts.add(info.presentationTimeUs)
                            dec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                    }
                    totalDecoded += pts.size
                    totalBackward += (1 until pts.size).count { pts[it] <= pts[it - 1] }
                }
            } finally {
                try { dec.stop() } catch (_: Exception) {}
                try { dec.release() } catch (_: Exception) {}
            }
            ex.unselectTrack(ov)

            if (oa >= 0) {
                ex.selectTrack(oa)
                ex.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val aFmt = ex.getTrackFormat(oa)
                val aDec = MediaCodec.createDecoderByType(aFmt.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm")
                try {
                    aDec.configure(aFmt, null, null, 0)
                    aDec.start()
                    val aInfo = MediaCodec.BufferInfo()
                    var fed = 0; var eos = false
                    val t0 = System.currentTimeMillis()
                    while (audioDecoded < 120 && System.currentTimeMillis() - t0 < 5_000L) {
                        if (!eos) {
                            val inIdx = aDec.dequeueInputBuffer(5_000L)
                            if (inIdx >= 0) {
                                val sz = ex.readSampleData(aDec.getInputBuffer(inIdx)!!, 0)
                                val ts = ex.sampleTime
                                if (sz < 0 || fed >= 150) {
                                    aDec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true
                                } else {
                                    aDec.queueInputBuffer(inIdx, 0, sz, ts, 0); ex.advance(); fed++
                                }
                            }
                        }
                        val outIdx = aDec.dequeueOutputBuffer(aInfo, 5_000L)
                        if (outIdx >= 0) {
                            if (aInfo.size > 0) audioDecoded++
                            aDec.releaseOutputBuffer(outIdx, false)
                            if ((aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                    }
                } finally {
                    try { aDec.stop() } catch (_: Exception) {}
                    try { aDec.release() } catch (_: Exception) {}
                }
            }
        } finally {
            ex.release()
        }

        var blackCount = 0
        val ret = MediaMetadataRetriever()
        try {
            ret.setDataSource(outFile.absolutePath)
            for (k in 1..5) {
                val bmp = ret.getFrameAtTime((vDurMs * k / 6L) * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                val luma = bmp?.let { regionMeanLuma(it, 0f, 0f, 1f, 1f) } ?: -1
                bmp?.recycle()
                if (luma < 12) blackCount++
            }
        } finally {
            ret.release()
        }

        return Integrity(vMime, hasAudio, vDurMs, aDurMs, aDurMs - vDurMs, cttsVer, minAudioDelta, totalDecoded, totalBackward, audioDecoded, blackCount)
    }

    private fun readVideoCttsVersion(mp4: File): Int {
        RandomAccessFile(mp4, "r").use { raf ->
            val moov = findBox(raf, 0L, raf.length(), "moov") ?: return -1
            var pos = moov.first
            while (pos < moov.second) {
                val (hdr, sz, type) = readBoxHeader(raf, pos, moov.second)
                if (type == "trak") {
                    val mdia = findBox(raf, pos + hdr, pos + sz, "mdia")!!
                    val hdlr = findBox(raf, mdia.first, mdia.second, "hdlr")!!
                    raf.seek(hdlr.first + 8)
                    if (ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII) == "vide") {
                        val stbl = findBox(raf, findBox(raf, mdia.first, mdia.second, "minf")!!.first, mdia.second, "stbl")!!
                        val ctts = findBox(raf, stbl.first, stbl.second, "ctts") ?: return -1
                        raf.seek(ctts.first)
                        return raf.readUnsignedByte()
                    }
                }
                pos += sz
            }
            return -1
        }
    }

    private fun readMinAudioSttsDelta(mp4: File): Long {
        RandomAccessFile(mp4, "r").use { raf ->
            val moov = findBox(raf, 0L, raf.length(), "moov") ?: return -1L
            var pos = moov.first
            while (pos < moov.second) {
                val (hdr, sz, type) = readBoxHeader(raf, pos, moov.second)
                if (type == "trak") {
                    val mdia = findBox(raf, pos + hdr, pos + sz, "mdia")!!
                    val hdlr = findBox(raf, mdia.first, mdia.second, "hdlr")!!
                    raf.seek(hdlr.first + 8)
                    if (ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII) == "soun") {
                        val minf = findBox(raf, mdia.first, mdia.second, "minf")!!
                        val stbl = findBox(raf, minf.first, minf.second, "stbl")!!
                        val stts = findBox(raf, stbl.first, stbl.second, "stts") ?: return -1L
                        raf.seek(stts.first + 4)
                        val count = raf.readInt()
                        var minD = Long.MAX_VALUE
                        for (i in 0 until count) {
                            raf.readInt()
                            val d = raf.readInt().toLong() and 0xFFFFFFFFL
                            if (d < minD) minD = d
                        }
                        return if (minD == Long.MAX_VALUE) -1L else minD
                    }
                }
                pos += sz
            }
            return -1L
        }
    }

    private fun readBoxHeader(raf: RandomAccessFile, pos: Long, end: Long): Triple<Long, Long, String> {
        raf.seek(pos)
        var size = raf.readInt().toLong() and 0xFFFFFFFFL
        val type = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
        var hdr = 8L
        if (size == 1L) { size = raf.readLong(); hdr = 16L } else if (size == 0L) size = end - pos
        return Triple(hdr, size, type)
    }

    private fun findBox(raf: RandomAccessFile, start: Long, end: Long, target: String): Pair<Long, Long>? {
        var pos = start
        while (pos + 8 <= end) {
            val (hdr, sz, type) = readBoxHeader(raf, pos, end)
            if (sz < hdr) break
            if (type == target) return (pos + hdr) to (pos + sz)
            pos += sz
        }
        return null
    }
}

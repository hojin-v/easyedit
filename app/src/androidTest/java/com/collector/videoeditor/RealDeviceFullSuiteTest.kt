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

@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class RealDeviceFullSuiteTest {

    companion object {
        private const val TAG = "ZXZCC_FULL_SUITE"
        private const val DOWNLOAD_DIR = "/sdcard/Download"
        private const val GALLERY_DIR = "/sdcard/Movies/CollectorEditor"
    }

    private fun appContext() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun keepOutputs(): Boolean =
        InstrumentationRegistry.getArguments().getString("keep_output") == "true"

    private fun auditFrameDir(): File =
        File(appContext().externalCacheDir, "audit_frames").apply { mkdirs() }

    private fun findZxzccFile(): File {
        val dir = File(DOWNLOAD_DIR)
        val match = dir.listFiles()?.firstOrNull { it.name.contains("zxzcc00", ignoreCase = true) }
        assertTrue("zxzcc00 video must exist in $DOWNLOAD_DIR", match != null && match.exists() && match.canRead())
        return match!!
    }

    @Test
    fun test01_losslessMultiSegmentSplice_3Segments() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            // 3 segments spliced from early, middle, and late parts of the 56-min MKV (35s total)
            val segs = listOf(
                TimelineSegment(1, 0L, 120_000L, keep = false),
                TimelineSegment(2, 120_000L, 130_000L, keep = true),   // 02:00..02:10 (10s)
                TimelineSegment(3, 130_000L, 1_500_000L, keep = false),
                TimelineSegment(4, 1_500_000L, 1_515_000L, keep = true), // 25:00..25:15 (15s)
                TimelineSegment(5, 1_515_000L, 3_060_000L, keep = false),
                TimelineSegment(6, 3_060_000L, 3_070_000L, keep = true), // 51:00..51:10 (10s)
                TimelineSegment(7, 3_070_000L, info.durationMs, keep = false)
            )
            val cfg = ExportConfig(losslessStreamCopy = true, outputFileName = "zxzcc_test_multisplice_35s.mp4")
            val estBytes = VideoExporter.estimateExactOutputSizeBytes(appContext(), info, segs.filter { it.keep }, CropRect(), false, cfg)

            val res = VideoExporter.export(appContext(), info, segs, CropRect(), emptyList(), cfg) {}
            val outFile = File(res.outputPath)
            try {
                val estErrPct = abs(estBytes - res.outputSizeBytes) * 100.0 / res.outputSizeBytes.coerceAtLeast(1L)
                Log.i(TAG, "[MultiSplice3] size=${res.outputSizeBytes} B (estErr=${"%.2f".format(estErrPct)}%), dur=${res.outputDurationMs}ms, elapsed=${res.elapsedMs}ms, frames=${res.skippedCleanFrames}")

                assertTrue("Must use lossless stream copy", res.usedStreamCopy)
                assertTrue("Duration should be ~35s, got ${res.outputDurationMs}ms", res.outputDurationMs in 33_000L..39_000L)

                val check = verifyOutputVideoIntegrity(
                    outFile = outFile,
                    expectCttsV0 = true,
                    decodeSeekPointsMs = listOf(0L, 8_500L, 23_500L),
                    framesPerSeek = 120
                )
                Log.i(TAG, "[MultiSplice3] Integrity: $check")
                assertEquals("Must have ctts v0", 0, check.cttsVersion)
                assertTrue("No overlapping audio stts delta (<1024), got min=${check.minAudioSttsDelta}", check.minAudioSttsDelta >= 1024L)
                assertTrue("A/V duration diff <= 25ms, got ${check.avDurDiffMs}ms", abs(check.avDurDiffMs) <= 25L)
                assertEquals("0 backward HW decoded frames across all splices", 0, check.hwDecodeBackward)
                assertTrue("Audio HW decode must succeed (>100 frames), got ${check.hwAudioDecodedFrames}", check.hwAudioDecodedFrames > 100)
                assertEquals("0 black thumbnails across all segments", 0, check.blackThumbCount)

                saveFramePng(outFile, 9_500_000L, "09_multisplice_before_10s.png")
                saveFramePng(outFile, 10_500_000L, "10_multisplice_after_10s.png")
            } finally {
                if (!keepOutputs()) try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test02_crop1to1_gpuSmartTranscode() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            // Center 1:1 square crop on 1064x596
            val ratio = info.displayWidth.toFloat() / info.displayHeight.toFloat()
            val normW = 1f / ratio
            val pad = (1f - normW) / 2f
            val crop1to1 = CropRect(pad, 0f, 1f - pad, 1f)

            val segs = listOf(TimelineSegment(1, 1_800_000L, 1_812_000L, keep = true)) // 30:00..30:12 (12s)
            val cfg = ExportConfig(
                losslessStreamCopy = false,
                matchSourceBitrate = true,
                codec = ExportCodec.H264,
                outputFileName = "zxzcc_test_crop_1to1_12s.mp4"
            )
            val estBytes = VideoExporter.estimateOutputSizeBytes(info, segs, crop1to1, false, cfg)

            val res = VideoExporter.export(appContext(), info, segs, crop1to1, emptyList(), cfg) {}
            val outFile = File(res.outputPath)
            try {
                val estDeltaPct = (res.outputSizeBytes - estBytes) * 100.0 / estBytes.coerceAtLeast(1L)
                Log.i(TAG, "[Crop 1:1] ${res.outputWidth}x${res.outputHeight}, size=${res.outputSizeBytes} B (vs est ${"%.1f".format(estDeltaPct)}%), dur=${res.outputDurationMs}ms, elapsed=${res.elapsedMs}ms")

                assertFalse("Crop requires transcode", res.usedStreamCopy)
                assertTrue("Square output width ~596, got ${res.outputWidth}", res.outputWidth in 580..600)
                assertTrue("Square output height ~596, got ${res.outputHeight}", res.outputHeight in 580..600)
                assertTrue("No bloat: size must be < 8MB for 12s cropped, got ${res.outputSizeBytes}", res.outputSizeBytes < 8_000_000L)

                val check = verifyOutputVideoIntegrity(outFile, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L), framesPerSeek = 150)
                Log.i(TAG, "[Crop 1:1] Integrity: $check")
                assertTrue("No overlapping audio stts delta (<1024), got min=${check.minAudioSttsDelta}", check.minAudioSttsDelta >= 1024L)
                assertTrue("A/V duration diff <= 25ms, got ${check.avDurDiffMs}ms", abs(check.avDurDiffMs) <= 25L)
                assertEquals("0 backward HW decoded frames", 0, check.hwDecodeBackward)
                assertTrue("Audio HW decode must succeed", check.hwAudioDecodedFrames > 100)
                assertEquals("0 black thumbnails", 0, check.blackThumbCount)

                saveFramePng(src, 1_805_000_000L, "01_src_30m05s.png")
                saveFramePng(outFile, 5_000_000L, "02_crop_1to1_5s.png")
            } finally {
                if (!keepOutputs()) try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test03_watermarkMasking_multiModeAndSplice() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            // Segment 1 (25:00..25:05): clean (no watermark active -> clean-frame skip!)
            // Segment 2 (51:00..51:10): 3 simultaneous masks (BLUR_COVER + MOSAIC + AMBIENT_COVER)!
            val segs = listOf(
                TimelineSegment(1, 1_500_000L, 1_505_000L, keep = true),
                TimelineSegment(2, 3_060_000L, 3_070_000L, keep = true)
            )
            val activeRange = listOf(TimeInterval(3_060_000L, 3_070_000L))
            val masks = listOf(
                WatermarkTrack(
                    id = 1L, label = "우상단 블러",
                    normX = 0.72f, normY = 0.04f, normW = 0.24f, normH = 0.14f,
                    activeIntervals = activeRange, removalMode = RemovalMode.BLUR_COVER
                ),
                WatermarkTrack(
                    id = 2L, label = "좌상단 모자이크",
                    normX = 0.04f, normY = 0.04f, normW = 0.22f, normH = 0.14f,
                    activeIntervals = activeRange, removalMode = RemovalMode.MOSAIC, mosaicBlockSize = 18
                ),
                WatermarkTrack(
                    id = 3L, label = "우하단 주변색",
                    normX = 0.72f, normY = 0.80f, normW = 0.24f, normH = 0.14f,
                    activeIntervals = activeRange, removalMode = RemovalMode.AMBIENT_COVER
                )
            )
            val cfg = ExportConfig(
                losslessStreamCopy = false,
                matchSourceBitrate = true,
                codec = ExportCodec.H264,
                outputFileName = "zxzcc_test_watermark_splice_15s.mp4"
            )

            val res = VideoExporter.export(appContext(), info, segs, CropRect(), masks, cfg) {}
            val outFile = File(res.outputPath)
            try {
                Log.i(
                    TAG,
                    "[Watermark+Splice] ${res.outputWidth}x${res.outputHeight}, size=${res.outputSizeBytes} B, " +
                        "dur=${res.outputDurationMs}ms, elapsed=${res.elapsedMs}ms, " +
                        "masked=${res.maskedFramesRun}f, cleanSkipped=${res.skippedCleanFrames}f"
                )
                assertFalse("Watermark requires transcode", res.usedStreamCopy)
                assertTrue("Clean segment frames must be skipped (> 100), got ${res.skippedCleanFrames}", res.skippedCleanFrames > 100)
                assertTrue("Active segment frames must be masked (> 250), got ${res.maskedFramesRun}", res.maskedFramesRun > 250)

                val check = verifyOutputVideoIntegrity(outFile, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L, 4_000L), framesPerSeek = 150)
                Log.i(TAG, "[Watermark+Splice] Integrity: $check")
                assertTrue("No overlapping audio stts delta (<1024), got min=${check.minAudioSttsDelta}", check.minAudioSttsDelta >= 1024L)
                assertTrue("A/V duration diff <= 25ms, got ${check.avDurDiffMs}ms", abs(check.avDurDiffMs) <= 25L)
                assertEquals("0 backward HW decoded frames", 0, check.hwDecodeBackward)
                assertTrue("Audio HW decode must succeed", check.hwAudioDecodedFrames > 100)
                assertEquals("0 black thumbnails", 0, check.blackThumbCount)

                saveFramePng(src, 3_065_000_000L, "03_src_51m05s.png")
                saveFramePng(outFile, 10_000_000L, "04_watermark_active_10s.png")
                saveFramePng(outFile, 2_500_000L, "05_watermark_clean_2s.png")
            } finally {
                if (!keepOutputs()) try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test04_hevcSmartTranscode() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            val segs = listOf(TimelineSegment(1, 3_060_000L, 3_070_000L, keep = true)) // 51:00..51:10 (10s)
            val cfg = ExportConfig(
                losslessStreamCopy = false,
                matchSourceBitrate = true,
                codec = ExportCodec.HEVC,
                outputFileName = "zxzcc_test_hevc_10s.mp4"
            )
            val estBytes = VideoExporter.estimateOutputSizeBytes(info, segs, CropRect(), false, cfg)

            val res = VideoExporter.export(appContext(), info, segs, CropRect(), emptyList(), cfg) {}
            val outFile = File(res.outputPath)
            try {
                Log.i(TAG, "[HEVC] ${res.outputWidth}x${res.outputHeight}, size=${res.outputSizeBytes} B (est=$estBytes B), dur=${res.outputDurationMs}ms, elapsed=${res.elapsedMs}ms")

                val check = verifyOutputVideoIntegrity(outFile, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L), framesPerSeek = 150)
                Log.i(TAG, "[HEVC] Integrity: $check")
                assertEquals("Output codec must be HEVC", "video/hevc", check.videoMime)
                assertTrue("No overlapping audio stts delta (<1024), got min=${check.minAudioSttsDelta}", check.minAudioSttsDelta >= 1024L)
                assertTrue("A/V duration diff <= 25ms, got ${check.avDurDiffMs}ms", abs(check.avDurDiffMs) <= 25L)
                assertEquals("0 backward HW decoded frames", 0, check.hwDecodeBackward)
                assertTrue("Audio HW decode must succeed", check.hwAudioDecodedFrames > 100)
                assertEquals("0 black thumbnails", 0, check.blackThumbCount)

                saveFramePng(outFile, 5_000_000L, "06_hevc_5s.png")
            } finally {
                if (!keepOutputs()) try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test05_5SegmentLosslessSplice_zeroCumulativeDrift() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            // 5 segments across the entire 56-min MKV (25s total) -> stresses 4 splice boundaries!
            val segs = listOf(
                TimelineSegment(1, 60_000L, 65_000L, keep = true),       // 01:00..01:05
                TimelineSegment(2, 720_000L, 725_000L, keep = true),     // 12:00..12:05
                TimelineSegment(3, 1_590_000L, 1_595_000L, keep = true), // 26:30..26:35
                TimelineSegment(4, 2_400_000L, 2_405_000L, keep = true), // 40:00..40:05
                TimelineSegment(5, 3_120_000L, 3_125_000L, keep = true)  // 52:00..52:05
            )
            val cfg = ExportConfig(losslessStreamCopy = true, outputFileName = "zxzcc_test_5splice_25s.mp4")
            val res = VideoExporter.export(appContext(), info, segs, CropRect(), emptyList(), cfg) {}
            val outFile = File(res.outputPath)
            try {
                val check = verifyOutputVideoIntegrity(
                    outFile = outFile,
                    expectCttsV0 = true,
                    decodeSeekPointsMs = listOf(0L, 4_000L, 9_000L, 14_000L, 19_000L),
                    framesPerSeek = 90
                )
                Log.i(TAG, "[MultiSplice5] dur=${res.outputDurationMs}ms, elapsed=${res.elapsedMs}ms, Integrity: $check")
                assertTrue("Must use lossless stream copy", res.usedStreamCopy)
                assertEquals("Must have ctts v0", 0, check.cttsVersion)
                assertTrue("No overlapping audio stts delta (<1024), got min=${check.minAudioSttsDelta}", check.minAudioSttsDelta >= 1024L)
                assertTrue("Zero cumulative drift across 5 splices (|diff| <= 25ms), got ${check.avDurDiffMs}ms", abs(check.avDurDiffMs) <= 25L)
                assertEquals("0 backward HW decoded frames across all 4 splice boundaries", 0, check.hwDecodeBackward)
                assertTrue("Audio HW decode must succeed", check.hwAudioDecodedFrames > 100)
                assertEquals("0 black thumbnails", 0, check.blackThumbCount)
            } finally {
                if (!keepOutputs()) try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test06_rotatedPortrait90_cropAndWatermark() {
        runBlocking {
            val src = findZxzccFile()
            val srcInfo = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            // First create a clean 6-second 90-degree-rotated MP4 (simulating portrait phone footage: coded 1064x596, rot=90 -> display 596x1064)
            val rotTemp = File(appContext().cacheDir, "portrait90_src.mp4")
            try {
                createRotatedSampleMp4(src, rotTemp, startUs = 3_060_000_000L, durUs = 6_000_000L, rotationDeg = 90)
                val rotInfo = VideoProbe.probe(appContext(), Uri.fromFile(rotTemp), rotTemp.absolutePath)
                Log.i(TAG, "[Portrait90] Probed src: coded=${rotInfo.width}x${rotInfo.height}, rot=${rotInfo.rotation}, display=${rotInfo.displayWidth}x${rotInfo.displayHeight}")
                assertEquals("Rotated source must probe as 90 deg", 90, rotInfo.rotation)
                assertTrue("Display must be portrait (W < H)", rotInfo.displayWidth < rotInfo.displayHeight)

                // Crop top 80% of portrait display + add top-right MOSAIC mask in display space!
                val crop = CropRect(left = 0.05f, top = 0.05f, right = 0.95f, bottom = 0.85f)
                val masks = listOf(
                    WatermarkTrack(
                        id = 10L, label = "세로 우상단 모자이크",
                        normX = 0.62f, normY = 0.08f, normW = 0.28f, normH = 0.14f,
                        activeIntervals = emptyList(), // entire video
                        removalMode = RemovalMode.MOSAIC, mosaicBlockSize = 18
                    )
                )
                val segs = listOf(TimelineSegment(1, 0L, rotInfo.durationMs, keep = true))
                val cfg = ExportConfig(
                    losslessStreamCopy = false,
                    matchSourceBitrate = true,
                    codec = ExportCodec.H264,
                    outputFileName = "zxzcc_test_portrait90_crop_wm_6s.mp4"
                )
                val res = VideoExporter.export(appContext(), rotInfo, segs, crop, masks, cfg) {}
                val outFile = File(res.outputPath)
                try {
                    val outInfo = VideoProbe.probe(appContext(), Uri.fromFile(outFile), outFile.absolutePath)
                    val check = verifyOutputVideoIntegrity(outFile, expectCttsV0 = false, decodeSeekPointsMs = listOf(0L), framesPerSeek = 120)
                    Log.i(TAG, "[Portrait90] Out: coded=${outInfo.width}x${outInfo.height}, rot=${outInfo.rotation}, display=${outInfo.displayWidth}x${outInfo.displayHeight}, Integrity: $check")
                    assertEquals("Output must keep rotation=90", 90, outInfo.rotation)
                    assertTrue("Output display must stay portrait (W < H)", outInfo.displayWidth < outInfo.displayHeight)
                    assertTrue("No overlapping audio stts delta (<1024), got min=${check.minAudioSttsDelta}", check.minAudioSttsDelta >= 1024L)
                    assertTrue("A/V duration diff <= 25ms, got ${check.avDurDiffMs}ms", abs(check.avDurDiffMs) <= 25L)
                    assertEquals("0 backward HW decoded frames", 0, check.hwDecodeBackward)
                    assertEquals("0 black thumbnails", 0, check.blackThumbCount)

                    saveFramePng(outFile, 3_000_000L, "11_portrait90_crop_watermark.png")
                } finally {
                    if (!keepOutputs()) try { outFile.delete() } catch (_: Exception) {}
                }
            } finally {
                try { rotTemp.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test07_auditFull32MinFixedVideo_allZonesAndSeeks() {
        val fixedFile = File(GALLERY_DIR, "zxzcc_24m28s_fixed.mp4")
        assertTrue("zxzcc_24m28s_fixed.mp4 must exist in $GALLERY_DIR", fixedFile.exists() && fixedFile.length() > 800_000_000L)

        // Check HW decode across 5 widely spaced seek points spanning the ENTIRE 32 minutes!
        val check = verifyOutputVideoIntegrity(
            outFile = fixedFile,
            expectCttsV0 = true,
            decodeSeekPointsMs = listOf(0L, 600_000L, 1_200_000L, 1_581_000L, 1_900_000L),
            framesPerSeek = 90
        )
        Log.i(TAG, "[Full32MinAudit] Integrity across 5 seek zones: $check")
        assertEquals("Must have ctts v0", 0, check.cttsVersion)
        assertTrue("No overlapping audio stts delta (<1024), got min=${check.minAudioSttsDelta}", check.minAudioSttsDelta >= 1024L)
        assertTrue("A/V duration diff <= 10ms across 32 minutes, got ${check.avDurDiffMs}ms", abs(check.avDurDiffMs) <= 10L)
        assertEquals("0 backward HW decoded frames across all 5 zones", 0, check.hwDecodeBackward)
        assertTrue("Audio HW decode must succeed", check.hwAudioDecodedFrames > 100)

        // Sweep thumbnails across the ENTIRE 32 minutes (every 60s = 32 points) + dense sweep in 26:10..28:00 (every 5s = 23 points)
        var blackCount = 0
        var totalChecked = 0
        val ret = MediaMetadataRetriever()
        try {
            ret.setDataSource(fixedFile.absolutePath)
            for (sec in 10..1920 step 60) {
                val bmp = ret.getFrameAtTime(sec * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                val luma = bmp?.let { meanLuma(it) } ?: -1
                bmp?.recycle()
                totalChecked++
                if (luma < 15) {
                    blackCount++
                    Log.e(TAG, "[Full32MinAudit] BLACK FRAME at ${sec}s (luma=$luma)")
                }
            }
            for (sec in 1570..1680 step 5) {
                val bmp = ret.getFrameAtTime(sec * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                val luma = bmp?.let { meanLuma(it) } ?: -1
                bmp?.recycle()
                totalChecked++
                if (luma < 15) {
                    blackCount++
                    Log.e(TAG, "[Full32MinAudit] BLACK FRAME in 26:10..28:00 at ${sec}s (luma=$luma)")
                }
            }
        } finally {
            ret.release()
        }
        Log.i(TAG, "[Full32MinAudit] Swept $totalChecked thumbnails across entire 32m09s: blackCount=$blackCount")
        assertEquals("0 black thumbnails across entire 32 minutes ($totalChecked checked)", 0, blackCount)

        saveFramePng(fixedFile, 1_585_000_000L, "07_24m28s_fixed_26m25s.png")
        saveFramePng(fixedFile, 1_650_000_000L, "08_24m28s_fixed_27m30s.png")
    }

    private fun createRotatedSampleMp4(src: File, out: File, startUs: Long, durUs: Long, rotationDeg: Int) {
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
            val aOut = if (aIn >= 0) mux.addTrack(ex.getTrackFormat(aIn)) else -1
            mux.setOrientationHint(rotationDeg)
            mux.start()

            val buf = ByteBuffer.allocateDirect(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            // Copy video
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
            // Copy audio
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

    private fun saveFramePng(mediaFile: File, timeUs: Long, fileName: String) {
        val ret = MediaMetadataRetriever()
        try {
            ret.setDataSource(mediaFile.absolutePath)
            val bmp = ret.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: ret.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            if (bmp != null) {
                val outFile = File(auditFrameDir(), fileName)
                FileOutputStream(outFile).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 90, fos)
                }
                bmp.recycle()
                Log.i(TAG, "[AuditPNG] Saved ${outFile.name} (${outFile.length() / 1024} KB)")
            }
        } finally {
            ret.release()
        }
    }

    private data class IntegrityReport(
        val videoMime: String,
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

    private fun verifyOutputVideoIntegrity(
        outFile: File,
        expectCttsV0: Boolean,
        decodeSeekPointsMs: List<Long>,
        framesPerSeek: Int
    ): IntegrityReport {
        val cttsVer = if (expectCttsV0) readVideoCttsVersion(outFile) else -1
        val minAudioDelta = readMinAudioSttsDelta(outFile)
        val ex = MediaExtractor()
        var vMime = ""
        var vDurMs = 0L
        var aDurMs = 0L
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
                    ov = i
                    vMime = m
                    vDurMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                }
                if (m.startsWith("audio/") && oa < 0) {
                    oa = i
                    aDurMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                }
            }
            assertTrue("Must have video and audio tracks", ov >= 0 && oa >= 0)

            // 1. Hardware Video MediaCodec decode across ALL requested seek points (including splice boundaries!)
            ex.selectTrack(ov)
            val vFmt = ex.getTrackFormat(ov)
            val dec = MediaCodec.createDecoderByType(vMime)
            try {
                dec.configure(vFmt, null, null, 0)
                dec.start()
                val info = MediaCodec.BufferInfo()
                for (seekMs in decodeSeekPointsMs) {
                    dec.flush()
                    ex.seekTo(seekMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val pts = ArrayList<Long>()
                    var fed = 0
                    var eos = false
                    val t0 = System.currentTimeMillis()
                    while (pts.size < framesPerSeek && System.currentTimeMillis() - t0 < 8_000L) {
                        if (!eos) {
                            val inIdx = dec.dequeueInputBuffer(5_000L)
                            if (inIdx >= 0) {
                                val inBuf = dec.getInputBuffer(inIdx)!!
                                val sz = ex.readSampleData(inBuf, 0)
                                val ts = ex.sampleTime
                                if (sz < 0 || fed >= framesPerSeek + 40) {
                                    dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    eos = true
                                } else {
                                    dec.queueInputBuffer(inIdx, 0, sz, ts, 0)
                                    ex.advance()
                                    fed++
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

            // 2. Real Audio MediaCodec decode test (verifies AAC packets decode cleanly with 0 errors!)
            ex.selectTrack(oa)
            ex.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val aFmt = ex.getTrackFormat(oa)
            val aMime = aFmt.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm"
            val aDec = MediaCodec.createDecoderByType(aMime)
            try {
                aDec.configure(aFmt, null, null, 0)
                aDec.start()
                val aInfo = MediaCodec.BufferInfo()
                var fed = 0
                var eos = false
                val t0 = System.currentTimeMillis()
                while (audioDecoded < 160 && System.currentTimeMillis() - t0 < 5_000L) {
                    if (!eos) {
                        val inIdx = aDec.dequeueInputBuffer(5_000L)
                        if (inIdx >= 0) {
                            val inBuf = aDec.getInputBuffer(inIdx)!!
                            val sz = ex.readSampleData(inBuf, 0)
                            val ts = ex.sampleTime
                            if (sz < 0 || fed >= 180) {
                                aDec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                eos = true
                            } else {
                                aDec.queueInputBuffer(inIdx, 0, sz, ts, 0)
                                ex.advance()
                                fed++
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
        } finally {
            ex.release()
        }

        // Check thumbnails across the entire output duration (7 evenly spaced points)
        var blackCount = 0
        val ret = MediaMetadataRetriever()
        try {
            ret.setDataSource(outFile.absolutePath)
            for (k in 1..7) {
                val tsUs = (vDurMs * k / 8L) * 1000L
                val bmp = ret.getFrameAtTime(tsUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                val luma = bmp?.let { meanLuma(it) } ?: -1
                bmp?.recycle()
                if (luma < 15) blackCount++
            }
        } finally {
            ret.release()
        }

        return IntegrityReport(
            videoMime = vMime,
            videoDurMs = vDurMs,
            audioDurMs = aDurMs,
            avDurDiffMs = aDurMs - vDurMs,
            cttsVersion = cttsVer,
            minAudioSttsDelta = minAudioDelta,
            hwDecodedFrames = totalDecoded,
            hwDecodeBackward = totalBackward,
            hwAudioDecodedFrames = audioDecoded,
            blackThumbCount = blackCount
        )
    }

    private fun readVideoCttsVersion(mp4: File): Int {
        RandomAccessFile(mp4, "r").use { raf ->
            val len = raf.length()
            val moov = findBox(raf, 0L, len, "moov") ?: return -1
            var pos = moov.first
            while (pos < moov.second) {
                val (hdr, sz, type) = readBoxHeader(raf, pos, moov.second)
                if (type == "trak") {
                    val mdia = findBox(raf, pos + hdr, pos + sz, "mdia")!!
                    val hdlr = findBox(raf, mdia.first, mdia.second, "hdlr")!!
                    raf.seek(hdlr.first + 8)
                    val htype = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
                    if (htype == "vide") {
                        val minf = findBox(raf, mdia.first, mdia.second, "minf")!!
                        val stbl = findBox(raf, minf.first, minf.second, "stbl")!!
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
            val len = raf.length()
            val moov = findBox(raf, 0L, len, "moov") ?: return -1L
            var pos = moov.first
            while (pos < moov.second) {
                val (hdr, sz, type) = readBoxHeader(raf, pos, moov.second)
                if (type == "trak") {
                    val mdia = findBox(raf, pos + hdr, pos + sz, "mdia")!!
                    val hdlr = findBox(raf, mdia.first, mdia.second, "hdlr")!!
                    raf.seek(hdlr.first + 8)
                    val htype = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
                    if (htype == "soun") {
                        val minf = findBox(raf, mdia.first, mdia.second, "minf")!!
                        val stbl = findBox(raf, minf.first, minf.second, "stbl")!!
                        val stts = findBox(raf, stbl.first, stbl.second, "stts") ?: return -1L
                        raf.seek(stts.first + 4)
                        val count = raf.readInt()
                        var minDelta = Long.MAX_VALUE
                        for (i in 0 until count) {
                            raf.readInt() // sampleCount
                            val delta = raf.readInt().toLong() and 0xFFFFFFFFL
                            if (delta < minDelta) minDelta = delta
                        }
                        return if (minDelta == Long.MAX_VALUE) -1L else minDelta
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
        if (size == 1L) { size = raf.readLong(); hdr = 16L }
        else if (size == 0L) size = end - pos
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

    private fun meanLuma(bmp: Bitmap): Int {
        var sum = 0L
        var cnt = 0
        val stepX = (bmp.width / 16).coerceAtLeast(1)
        val stepY = (bmp.height / 16).coerceAtLeast(1)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val p = bmp.getPixel(x, y)
                sum += (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                cnt++
                x += stepX
            }
            y += stepY
        }
        return if (cnt > 0) (sum / cnt).toInt() else -1
    }
}

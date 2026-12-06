package com.collector.videoeditor

import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.collector.videoeditor.engine.ThumbnailStripLoader
import com.collector.videoeditor.engine.VideoExporter
import com.collector.videoeditor.engine.VideoProbe
import com.collector.videoeditor.model.CropRect
import com.collector.videoeditor.model.EditedTimelineMapper
import com.collector.videoeditor.model.ExportCodec
import com.collector.videoeditor.model.ExportConfig
import com.collector.videoeditor.model.RemovalMode
import com.collector.videoeditor.model.TimeInterval
import com.collector.videoeditor.model.TimelineSegment
import com.collector.videoeditor.model.WatermarkTrack
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File

@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class EndToEndPipelineTest {

    companion object {
        private const val TAG = "E2E_COLLECTOR"
        private const val SAMPLE_PATH = "/sdcard/Download/261130_162011 - Blake Core - 01.mp4"
    }

    private fun appContext() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun test01_videoProbeAndAntiBloatBitrate() {
        val file = File(SAMPLE_PATH)
        assertTrue("Sample video must exist at $SAMPLE_PATH", file.exists() && file.canRead())

        val info = VideoProbe.probe(appContext(), Uri.fromFile(file), SAMPLE_PATH)
        Log.i(TAG, "Probed: ${info.displayWidth}x${info.displayHeight}, ${info.fps}fps, dur=${info.durationMs}ms, vBps=${info.videoBitrateBps}, size=${info.fileSizeBytes}")

        assertEquals(1920, info.displayWidth)
        assertEquals(1080, info.displayHeight)
        assertTrue("Duration should be > 800s", info.durationMs > 800_000L)
        assertTrue("Has audio", info.hasAudio)

        val crop1to1 = CropRect(0.21875f, 0f, 0.78125f, 1f)
        val fullTarget = VideoExporter.computeTargetBitrateBps(info, CropRect(), ExportConfig())
        val cropTarget = VideoExporter.computeTargetBitrateBps(info, crop1to1, ExportConfig())
        val hevcTarget = VideoExporter.computeTargetBitrateBps(info, CropRect(), ExportConfig(codec = ExportCodec.HEVC))

        assertTrue("Full target must NOT exceed source bitrate", fullTarget <= info.videoBitrateBps)
        assertTrue("Cropped target must be smaller than full target", cropTarget < fullTarget)
        assertTrue("HEVC target must be smaller than H.264 target", hevcTarget < fullTarget)
    }

    @Test
    fun test02_losslessStreamCopySpliceExport() = runBlocking {
        val file = File(SAMPLE_PATH)
        val info = VideoProbe.probe(appContext(), Uri.fromFile(file), SAMPLE_PATH)

        val segs = listOf(
            TimelineSegment(1, 0L, 10_000L, keep = false),
            TimelineSegment(2, 10_000L, 15_000L, keep = true),
            TimelineSegment(3, 15_000L, 70_000L, keep = false),
            TimelineSegment(4, 70_000L, 75_000L, keep = true),
            TimelineSegment(5, 75_000L, info.durationMs, keep = false)
        )

        val res = VideoExporter.export(
            context = appContext(),
            video = info,
            segments = segs,
            crop = CropRect(),
            watermarks = emptyList(),
            config = ExportConfig(losslessStreamCopy = true, outputFileName = "test_splice_lossless.mp4"),
            onProgress = {}
        )
        Log.i(TAG, "StreamCopy Splice Result: $res")

        assertTrue("Must use stream copy", res.usedStreamCopy)
        assertTrue("Output size must be > 1MB", res.outputSizeBytes > 1_000_000L)
        assertTrue("Output size must not bloat: ${res.outputSizeBytes}", res.outputSizeBytes < 25_000_000L)
        assertTrue("Output duration should be >= 9s", res.outputDurationMs >= 9_000L)
        assertTrue("Stream copy should finish fast (<8s), took ${res.elapsedMs}ms", res.elapsedMs < 8_000L)
    }

    @Test
    fun test03_cropAndSmartBitrateExport() = runBlocking {
        val file = File(SAMPLE_PATH)
        val info = VideoProbe.probe(appContext(), Uri.fromFile(file), SAMPLE_PATH)

        val crop1to1 = CropRect(0.21875f, 0f, 0.78125f, 1f)
        val segs = listOf(TimelineSegment(1, 70_000L, 73_000L, keep = true))

        val res = VideoExporter.export(
            context = appContext(),
            video = info,
            segments = segs,
            crop = crop1to1,
            watermarks = emptyList(),
            config = ExportConfig(
                losslessStreamCopy = false,
                matchSourceBitrate = true,
                codec = ExportCodec.H264,
                outputFileName = "test_crop_1to1.mp4"
            ),
            onProgress = {}
        )
        Log.i(TAG, "Crop 1:1 Result: $res")

        assertFalse("Crop requires transcode", res.usedStreamCopy)
        assertTrue("Cropped width should be ~1080, got ${res.outputWidth}", res.outputWidth in 1056..1088)
        assertTrue("Cropped height should be ~1080, got ${res.outputHeight}", res.outputHeight in 1056..1088)
    }

    @Test
    fun test04_fastFixedRegionMaskingExport() = runBlocking {
        val file = File(SAMPLE_PATH)
        val info = VideoProbe.probe(appContext(), Uri.fromFile(file), SAMPLE_PATH)

        val fixedMask = WatermarkTrack(
            id = 1L,
            label = "영역 #1",
            normX = 0.75f,
            normY = 0.04f,
            normW = 0.23f,
            normH = 0.18f,
            activeIntervals = listOf(TimeInterval(56_000L, info.durationMs)),
            removalMode = RemovalMode.AMBIENT_COVER
        )

        val segs = listOf(
            TimelineSegment(1, 10_000L, 11_500L, keep = true),
            TimelineSegment(2, 90_000L, 95_000L, keep = true)
        )

        val res = VideoExporter.export(
            context = appContext(),
            video = info,
            segments = segs,
            crop = CropRect(),
            watermarks = listOf(fixedMask),
            config = ExportConfig(
                losslessStreamCopy = false,
                matchSourceBitrate = true,
                codec = ExportCodec.H264,
                outputFileName = "test_gpu_ambient_mask.mp4"
            ),
            onProgress = {}
        )
        Log.i(TAG, "GPU Fast Ambient Mask Export Result: $res")

        assertEquals(1920, res.outputWidth)
        assertEquals(1080, res.outputHeight)
        assertTrue("Clean intro frames must be skipped (> 50)", res.skippedCleanFrames > 50)
        assertTrue("Active frames must be masked (> 200)", res.maskedFramesRun > 200)
        assertTrue("GPU fixed masking export must be super fast (< 8s), took ${res.elapsedMs}ms", res.elapsedMs < 8_000L)
    }

    @Test
    fun test05_exactZoomedThumbnailsAndTimelineMapper() = runBlocking {
        val segs = listOf(
            TimelineSegment(1, 0L, 10_000L, keep = false),
            TimelineSegment(2, 10_000L, 25_000L, keep = true),
            TimelineSegment(3, 25_000L, 40_000L, keep = false),
            TimelineSegment(4, 40_000L, 50_000L, keep = true)
        )
        assertEquals(25_000L, EditedTimelineMapper.totalKeptDurationMs(segs))
        assertEquals(10_000L, EditedTimelineMapper.editedToSourceMs(segs, 0L))
        assertEquals(20_000L, EditedTimelineMapper.editedToSourceMs(segs, 10_000L))
        assertEquals(45_000L, EditedTimelineMapper.editedToSourceMs(segs, 20_000L))
        assertEquals(15_000L, EditedTimelineMapper.sourceToEditedMs(segs, 30_000L))

        val file = File(SAMPLE_PATH)
        val info = VideoProbe.probe(appContext(), Uri.fromFile(file), SAMPLE_PATH)
        val t0 = System.currentTimeMillis()
        val thumbs = ThumbnailStripLoader.loadRangeThumbnails(
            context = appContext(),
            video = info,
            startMs = 60_000L,
            endMs = 74_000L,
            count = 8,
            thumbW = 120,
            thumbH = 72,
            exactFrames = true
        )
        val dt = System.currentTimeMillis() - t0
        Log.i(TAG, "Exact zoomed thumbnails: ${thumbs.size} tiles in ${dt}ms")
        assertEquals(8, thumbs.size)
        thumbs.forEach { it.recycle() }
    }
}

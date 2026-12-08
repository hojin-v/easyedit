package com.collector.videoeditor

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.collector.videoeditor.engine.VideoExporter
import com.collector.videoeditor.engine.VideoProbe
import com.collector.videoeditor.model.CropRect
import com.collector.videoeditor.model.ExportConfig
import com.collector.videoeditor.model.TimelineSegment
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class RealDeviceZxzccTest {

    companion object {
        private const val TAG = "ZXZCC_REAL_TEST"
        private const val DOWNLOAD_DIR = "/sdcard/Download"
    }

    private fun appContext() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun findZxzccFile(): File {
        val dir = File(DOWNLOAD_DIR)
        val match = dir.listFiles()?.firstOrNull { it.name.contains("zxzcc00", ignoreCase = true) }
        assertTrue("zxzcc00 video must exist in $DOWNLOAD_DIR", match != null && match.exists() && match.canRead())
        return match!!
    }

    @Test
    fun test01_inspectZxzccSourceAndLosslessFrontTrim() = runBlocking {
        val srcFile = findZxzccFile()
        Log.i(TAG, "=== SOURCE FILE: ${srcFile.name} (${srcFile.length()} bytes) ===")

        val probeStart = System.currentTimeMillis()
        val info = VideoProbe.probe(appContext(), Uri.fromFile(srcFile), srcFile.absolutePath)
        val probeMs = System.currentTimeMillis() - probeStart
        Log.i(
            TAG,
            "Probed in ${probeMs}ms: ${info.displayWidth}x${info.displayHeight}, rot=${info.rotation}, " +
                "fps=${info.fps}, dur=${info.durationMs}ms, vMime=${info.videoMime}, " +
                "vBps=${info.videoBitrateBps}, aBps=${info.audioBitrateBps}, hasAudio=${info.hasAudio}, size=${info.fileSizeBytes}"
        )

        // Inspect raw MediaExtractor tracks, CSDs, and first 25 video samples
        val ex = MediaExtractor()
        try {
            ex.setDataSource(srcFile.absolutePath)
            Log.i(TAG, "Track count: ${ex.trackCount}")
            var vTrack = -1
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                Log.i(TAG, "Track #$i format: $fmt")
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/") && vTrack < 0) vTrack = i
                for (csdIdx in 0..3) {
                    val key = "csd-$csdIdx"
                    if (fmt.containsKey(key)) {
                        val bb = fmt.getByteBuffer(key)
                        if (bb != null) {
                            val dup = bb.duplicate()
                            val bytes = ByteArray(minOf(dup.remaining(), 24))
                            dup.get(bytes)
                            Log.i(TAG, "  Track #$i $key (${bb.remaining()}B): ${bytes.joinToString(" ") { "%02X".format(it) }}")
                        }
                    }
                }
            }
            if (vTrack >= 0) {
                ex.selectTrack(vTrack)
                ex.seekTo(30_000_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val buf = ByteBuffer.allocateDirect(512 * 1024)
                val ptsList = ArrayList<Long>()
                for (i in 0 until 25) {
                    val t = ex.sampleTime
                    if (t < 0) break
                    val flags = ex.sampleFlags
                    val sz = ex.readSampleData(buf, 0)
                    val head = ByteArray(minOf(sz.coerceAtLeast(0), 12))
                    buf.position(0)
                    if (head.isNotEmpty()) buf.get(head)
                    ptsList.add(t)
                    Log.i(
                        TAG,
                        "  Src sample #$i @30s: pts=${t}us flags=$flags sz=$sz head=${head.joinToString(" ") { "%02X".format(it) }}"
                    )
                    if (!ex.advance()) break
                }
                val hasOutOfOrder = (1 until ptsList.size).any { ptsList[it] < ptsList[it - 1] }
                Log.i(TAG, "Source has B-frames (out-of-order PTS): $hasOutOfOrder")
            }
        } finally {
            ex.release()
        }

        // Test front-trim: cut first 30 seconds, keep 20 seconds [30s..50s] (fast verification)
        // AND test estimateExactOutputSizeBytes speed + accuracy!
        val segs = listOf(
            TimelineSegment(1, 0L, 30_000L, keep = false),
            TimelineSegment(2, 30_000L, 50_000L, keep = true),
            TimelineSegment(3, 50_000L, info.durationMs, keep = false)
        )
        val cfg = ExportConfig(
            losslessStreamCopy = true,
            outputFileName = "zxzcc_test_front_trim_20s.mp4"
        )

        val tEst0 = System.currentTimeMillis()
        val exactEst = VideoExporter.estimateExactOutputSizeBytes(
            context = appContext(),
            video = info,
            keptSegments = segs.filter { it.keep },
            crop = CropRect(),
            hasActiveWatermarks = false,
            config = cfg
        )
        val estMs = System.currentTimeMillis() - tEst0
        val linearEst = VideoExporter.estimateOutputSizeBytes(
            video = info,
            keptSegments = segs.filter { it.keep },
            crop = CropRect(),
            hasActiveWatermarks = false,
            config = cfg
        )
        Log.i(TAG, "Size estimates (took ${estMs}ms): linear=$linearEst B, exact=$exactEst B")

        val res = VideoExporter.export(
            context = appContext(),
            video = info,
            segments = segs,
            crop = CropRect(),
            watermarks = emptyList(),
            config = cfg,
            onProgress = {}
        )
        val errPct = abs(exactEst - res.outputSizeBytes) * 100.0 / res.outputSizeBytes.coerceAtLeast(1L)
        Log.i(
            TAG,
            "Export result: path=${res.outputPath}, size=${res.outputSizeBytes} B, " +
                "estErr=${"%.2f".format(errPct)}%, dur=${res.outputDurationMs}ms, " +
                "elapsed=${res.elapsedMs}ms, streamCopy=${res.usedStreamCopy}, frames=${res.skippedCleanFrames}"
        )

        assertTrue("Must use stream copy", res.usedStreamCopy)
        assertTrue("Output file must exist", File(res.outputPath).exists())

        // Verify the exported MP4 with Android MediaExtractor + real Hardware MediaCodec Decoder!
        val outEx = MediaExtractor()
        try {
            outEx.setDataSource(res.outputPath)
            var outVTrack = -1
            for (i in 0 until outEx.trackCount) {
                val fmt = outEx.getTrackFormat(i)
                Log.i(TAG, "Output Track #$i format: $fmt")
                if ((fmt.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/") && outVTrack < 0) {
                    outVTrack = i
                }
            }
            assertTrue("Output must have video track", outVTrack >= 0)
            outEx.selectTrack(outVTrack)

            val outPts = ArrayList<Long>()
            while (true) {
                val t = outEx.sampleTime
                if (t < 0) break
                outPts.add(t)
                if (!outEx.advance()) break
            }
            Log.i(TAG, "Output video samples read back: ${outPts.size}")
            for (i in 0 until minOf(20, outPts.size)) {
                Log.i(TAG, "  Out sample #$i: pts=${outPts[i]}us")
            }

            // Check presentation order smoothness (sorted PTS deltas!)
            val sortedPts = outPts.sorted()
            val deltas = (1 until sortedPts.size).map { sortedPts[it] - sortedPts[it - 1] }
            val tinyStutterCount = deltas.count { it in 1L..2_000L } // 1ms clobbered B-frame bug signature!
            val duplicateCount = deltas.count { it == 0L }
            val minDelta = deltas.minOrNull() ?: 0L
            val maxDelta = deltas.maxOrNull() ?: 0L
            val medianDelta = if (deltas.isNotEmpty()) deltas.sorted()[deltas.size / 2] else 0L
            Log.i(
                TAG,
                "Output PTS stats: count=${outPts.size}, minDelta=${minDelta}us, median=${medianDelta}us, " +
                    "maxDelta=${maxDelta}us, tiny(<=2ms)=$tinyStutterCount, duplicates=$duplicateCount"
            )
            assertTrue("Must have > 200 frames, got ${outPts.size}", outPts.size > 200)
            assertTrue("Must have zero 1ms clobbered B-frame PTS, got $tinyStutterCount", tinyStutterCount == 0)

            // Verify real hardware MediaCodec decodes the first 60 frames cleanly with smooth output PTS!
            outEx.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val vFmt = outEx.getTrackFormat(outVTrack)
            val mime = vFmt.getString(MediaFormat.KEY_MIME)!!
            val dec = MediaCodec.createDecoderByType(mime)
            try {
                dec.configure(vFmt, null, null, 0)
                dec.start()
                val decInfo = MediaCodec.BufferInfo()
                val decodedPts = ArrayList<Long>()
                var fed = 0
                var eosSent = false
                val startDec = System.currentTimeMillis()
                while (decodedPts.size < 60 && System.currentTimeMillis() - startDec < 5_000L) {
                    if (!eosSent) {
                        val inIdx = dec.dequeueInputBuffer(5_000L)
                        if (inIdx >= 0) {
                            val inBuf = dec.getInputBuffer(inIdx)!!
                            val sz = outEx.readSampleData(inBuf, 0)
                            val ts = outEx.sampleTime
                            if (sz < 0 || fed >= 80) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                eosSent = true
                            } else {
                                dec.queueInputBuffer(inIdx, 0, sz, ts, 0)
                                outEx.advance()
                                fed++
                            }
                        }
                    }
                    val outIdx = dec.dequeueOutputBuffer(decInfo, 5_000L)
                    if (outIdx >= 0) {
                        if (decInfo.size > 0) decodedPts.add(decInfo.presentationTimeUs)
                        dec.releaseOutputBuffer(outIdx, false)
                        if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
                val decDeltas = (1 until decodedPts.size).map { decodedPts[it] - decodedPts[it - 1] }
                val backwardDec = decDeltas.count { it <= 0L }
                Log.i(
                    TAG,
                    "HW Decoder verified ${decodedPts.size} frames: backward=$backwardDec, " +
                        "min=${decDeltas.minOrNull()}us, max=${decDeltas.maxOrNull()}us, first10=${decodedPts.take(10)}"
                )
                assertTrue("HW decoder must output >= 50 frames, got ${decodedPts.size}", decodedPts.size >= 50)
                assertTrue("HW decoder output PTS must be strictly monotonic (0 backward), got $backwardDec", backwardDec == 0)
            } finally {
                try { dec.stop() } catch (_: Exception) {}
                try { dec.release() } catch (_: Exception) {}
            }
        } finally {
            outEx.release()
            try { File(res.outputPath).delete() } catch (_: Exception) {}
        }
    }

    @Test
    fun test02_full55MinMkvSizeEstimateSpeedAndAccuracy() = runBlocking {
        val srcFile = findZxzccFile()
        val info = VideoProbe.probe(appContext(), Uri.fromFile(srcFile), srcFile.absolutePath)

        // Trim only the first 60s of the 56.6-minute (1.62 GB) MKV -> 55.6 minutes remaining!
        val keptSeg = listOf(TimelineSegment(1, 60_000L, info.durationMs, keep = true))
        val cfg = ExportConfig(losslessStreamCopy = true)

        val t0 = System.currentTimeMillis()
        val estBytes = VideoExporter.estimateExactOutputSizeBytes(
            context = appContext(),
            video = info,
            keptSegments = keptSeg,
            crop = CropRect(),
            hasActiveWatermarks = false,
            config = cfg
        )
        val elapsedMs = System.currentTimeMillis() - t0
        val linearBytes = VideoExporter.estimateOutputSizeBytes(info, keptSeg, CropRect(), false, cfg)
        Log.i(
            TAG,
            "Full 55.6-min MKV estimate took ${elapsedMs}ms: est=${estBytes / 1_048_576}MB " +
                "(linear=${linearBytes / 1_048_576}MB, orig=${info.fileSizeBytes / 1_048_576}MB)"
        )

        assertTrue("55-min MKV size estimation must be fast (< 2000ms), took ${elapsedMs}ms", elapsedMs < 2000L)
        assertTrue("Estimated size should be reasonable (1.0GB..1.8GB), got $estBytes", estBytes in 1_000_000_000L..1_800_000_000L)
    }

    @Test
    fun test03_zxzccTranscodeNonMod16AndBitrateCheck() = runBlocking {
        val srcFile = findZxzccFile()
        val info = VideoProbe.probe(appContext(), Uri.fromFile(srcFile), srcFile.absolutePath)

        val segs = listOf(TimelineSegment(1, 30_000L, 40_000L, keep = true))
        val cfg = ExportConfig(
            losslessStreamCopy = false,
            matchSourceBitrate = true,
            outputFileName = "zxzcc_test_transcode_10s.mp4"
        )
        val estBytes = VideoExporter.estimateOutputSizeBytes(info, segs, CropRect(), false, cfg)

        val res = VideoExporter.export(
            context = appContext(),
            video = info,
            segments = segs,
            crop = CropRect(),
            watermarks = emptyList(),
            config = cfg,
            onProgress = {}
        )
        try {
            val deltaPct = (res.outputSizeBytes - estBytes) * 100.0 / estBytes.coerceAtLeast(1L)
            Log.i(
                TAG,
                "Transcode 10s result: ${res.outputWidth}x${res.outputHeight}, dur=${res.outputDurationMs}ms, " +
                    "est=$estBytes B, actual=${res.outputSizeBytes} B (${"%.1f".format(deltaPct)}%), elapsed=${res.elapsedMs}ms"
            )

            // Verify smooth decoded PTS on hardware decoder
            val outEx = MediaExtractor()
            try {
                outEx.setDataSource(res.outputPath)
                var outVTrack = -1
                for (i in 0 until outEx.trackCount) {
                    val fmt = outEx.getTrackFormat(i)
                    Log.i(TAG, "Transcode output track #$i: $fmt")
                    if ((fmt.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/") && outVTrack < 0) outVTrack = i
                }
                assertTrue("Must have video track", outVTrack >= 0)
                outEx.selectTrack(outVTrack)
                val pts = ArrayList<Long>()
                while (true) {
                    val t = outEx.sampleTime
                    if (t < 0) break
                    pts.add(t)
                    if (!outEx.advance()) break
                }
                val deltas = (1 until pts.size).map { pts[it] - pts[it - 1] }
                val backward = deltas.count { it <= 0L }
                Log.i(
                    TAG,
                    "Transcode output frames=${pts.size}, backward=$backward, " +
                        "minDelta=${deltas.minOrNull()}us, maxDelta=${deltas.maxOrNull()}us"
                )
                assertTrue("Must have >= 280 frames for 10s@30fps, got ${pts.size}", pts.size >= 280)
                assertTrue("Must have 0 backward PTS, got $backward", backward == 0)
            } finally {
                outEx.release()
            }
        } finally {
            try { File(res.outputPath).delete() } catch (_: Exception) {}
        }
    }
}

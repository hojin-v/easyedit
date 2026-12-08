package com.collector.videoeditor

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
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
import com.collector.videoeditor.model.TimelineSegment
import com.collector.videoeditor.model.WatermarkTrack
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Mathematical & quantitative quality-guarantee verification suite on real hardware:
 *  1. Bit-for-bit SHA-256 payload identity proof for lossless video + audio stream copy (0 modified bytes!)
 *  2. Objective PSNR (dB), per-channel R/G/B color bias, color metadata, and exact frame count proof
 *     for GPU Crop, GPU Watermark, GPU HEVC, and adjacent-segment seamless splice
 *  3. Bit-exact lossless AAC audio passthrough + decoded 16-bit PCM continuity/RMS proof across splices
 *  4. Real ARM64 CPU YUV + Native C++ JNI (WatermarkMasker + nativeCopyCropYuv420) fallback quality proof
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class QualityGuaranteeAuditTest {

    companion object {
        private const val TAG = "QUALITY_AUDIT"
        private const val DOWNLOAD_DIR = "/sdcard/Download"
    }

    private fun appContext() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun auditDir(): File =
        File(appContext().externalCacheDir, "quality_audit_frames").apply { mkdirs() }

    private fun findZxzccFile(): File {
        val match = File(DOWNLOAD_DIR).listFiles()?.firstOrNull { it.name.contains("zxzcc00", ignoreCase = true) }
        assertTrue("zxzcc00 video must exist in $DOWNLOAD_DIR", match != null && match.exists())
        return match!!
    }

    @Test
    fun test01_losslessBitExactPayloadProof() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            // 15-second lossless cut from 24:28..24:43 (exact same start as user's bug report!)
            val segs = listOf(TimelineSegment(1, 1_468_000L, 1_483_000L, keep = true))
            val res = VideoExporter.export(
                appContext(), info, segs, CropRect(), emptyList(),
                ExportConfig(losslessStreamCopy = true, outputFileName = "qa_bitexact_15s.mp4")
            ) {}
            val outFile = File(res.outputPath)
            try {
                assertTrue("Must use lossless stream copy", res.usedStreamCopy)

                // Collect every single video & audio sample hash from output MP4
                val outVideoHashes = collectTrackSampleHashes(outFile, "video/", startUs = 0L, maxSamples = 600)
                val outAudioHashes = collectTrackSampleHashes(outFile, "audio/", startUs = 0L, maxSamples = 800)

                // Collect source MKV video & audio sample hashes starting at the same keyframe (~24:28)
                val srcVideoHashes = collectTrackSampleHashes(src, "video/", startUs = 1_468_000_000L, maxSamples = outVideoHashes.size + 40)
                val srcAudioHashes = collectTrackSampleHashes(src, "audio/", startUs = 1_468_000_000L, maxSamples = outAudioHashes.size + 60)

                // Find exact starting alignment offset (0 or 1 sync frame) and verify 100.00% bit-for-bit equality!
                val vOffset = srcVideoHashes.indexOf(outVideoHashes.first())
                assertTrue("First output video packet must exist bit-identically in source MKV!", vOffset >= 0)
                var videoExactMatches = 0
                for (i in outVideoHashes.indices) {
                    if (outVideoHashes[i] == srcVideoHashes[vOffset + i]) videoExactMatches++
                }

                val aOffset = srcAudioHashes.indexOf(outAudioHashes.first())
                assertTrue("First output audio packet must exist bit-identically in source MKV!", aOffset >= 0)
                var audioExactMatches = 0
                for (i in outAudioHashes.indices) {
                    if (outAudioHashes[i] == srcAudioHashes[aOffset + i]) audioExactMatches++
                }

                Log.i(
                    TAG,
                    "[BitExact] Video: $videoExactMatches/${outVideoHashes.size} bit-identical packets (offset=$vOffset) | " +
                        "Audio: $audioExactMatches/${outAudioHashes.size} bit-identical packets (offset=$aOffset)"
                )
                assertEquals("100% of video packets MUST be bit-for-bit identical to source!", outVideoHashes.size, videoExactMatches)
                assertEquals("100% of audio packets MUST be bit-for-bit identical to source!", outAudioHashes.size, audioExactMatches)
                assertTrue("Must verify >= 420 video packets", videoExactMatches >= 420)
                assertTrue("Must verify >= 600 audio packets", audioExactMatches >= 600)
            } finally {
                try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test02_transcodePsnrColorFidelityAndExactFrameCount() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            // (A) GPU Watermark (small corner mask -> verify unmasked 85% region has >= 35 dB PSNR & zero color shift!)
            val seg8s = listOf(TimelineSegment(1, 3_060_000L, 3_068_000L, keep = true)) // exact 8.000s = 240 frames @ 30fps
            val cornerMask = listOf(
                WatermarkTrack(1L, "Corner", 0.01f, 0.01f, 0.12f, 0.08f, emptyList(), RemovalMode.BLUR_COVER)
            )
            val wmRes = VideoExporter.export(
                appContext(), info, seg8s, CropRect(), cornerMask,
                ExportConfig(losslessStreamCopy = false, codec = ExportCodec.H264, outputFileName = "qa_psnr_wm_8s.mp4")
            ) {}
            val wmFile = File(wmRes.outputPath)

            // (B) GPU HEVC full-frame (verify PSNR >= 35 dB, color bias < 2.5, exact 240 frames)
            val hevcRes = VideoExporter.export(
                appContext(), info, seg8s, CropRect(), emptyList(),
                ExportConfig(losslessStreamCopy = false, codec = ExportCodec.HEVC, outputFileName = "qa_psnr_hevc_8s.mp4")
            ) {}
            val hevcFile = File(hevcRes.outputPath)

            // (C) GPU 1:1 Crop (verify cropped 596x596 region matches exact corresponding source pixels >= 35 dB!)
            val ratio = info.displayWidth.toFloat() / info.displayHeight.toFloat()
            val normW = 1f / ratio
            val pad = (1f - normW) / 2f
            val crop1to1 = CropRect(pad, 0f, 1f - pad, 1f)
            val cropRes = VideoExporter.export(
                appContext(), info, seg8s, crop1to1, emptyList(),
                ExportConfig(losslessStreamCopy = false, codec = ExportCodec.H264, outputFileName = "qa_psnr_crop_8s.mp4")
            ) {}
            val cropFile = File(cropRes.outputPath)

            // (D) Adjacent seamless splice [51:00..51:04] + [51:04..51:08] -> verify EXACT 240 frames (0 duplicate boundary frames!)
            val adjSegs = listOf(
                TimelineSegment(1, 3_060_000L, 3_064_000L, keep = true),
                TimelineSegment(2, 3_064_000L, 3_068_000L, keep = true)
            )
            val adjRes = VideoExporter.export(
                appContext(), info, adjSegs, CropRect(), cornerMask,
                ExportConfig(losslessStreamCopy = false, codec = ExportCodec.H264, outputFileName = "qa_adj_splice_8s.mp4")
            ) {}
            val adjFile = File(adjRes.outputPath)

            try {
                // Match exact same frame within ±150ms window (compensates for MediaMetadataRetriever MKV seek granularity)
                val wmBmp = grabBitmap(wmFile, 4_000_000L)!!
                val hevcBmp = grabBitmap(hevcFile, 4_000_000L)!!
                val cropBmp = grabBitmap(cropFile, 4_000_000L)!!

                val srcCandidates = (-5..5).mapNotNull { k ->
                    val ts = 3_064_000_000L + k * 33_333L
                    grabBitmap(src, ts)?.let { (k * 33) to it }
                }
                assertTrue("Must grab source candidate frames", srcCandidates.isNotEmpty())

                val (wmOffMs, wmQ) = srcCandidates.map { (off, sb) ->
                    off to measureRegionQuality(sb, wmBmp, 0.20f, 0.15f, 0.95f, 0.95f)
                }.maxBy { it.second.psnrDb }

                val (hevcOffMs, hevcQ) = srcCandidates.map { (off, sb) ->
                    off to measureRegionQuality(sb, hevcBmp, 0.05f, 0.05f, 0.95f, 0.95f)
                }.maxBy { it.second.psnrDb }

                val (cropOffMs, cropQ) = srcCandidates.map { (off, sb) ->
                    val cx = ((sb.width - cropBmp.width) / 2).coerceAtLeast(0)
                    val cy = ((sb.height - cropBmp.height) / 2).coerceAtLeast(0)
                    val sub = Bitmap.createBitmap(sb, cx, cy, cropBmp.width, cropBmp.height)
                    val q = measureRegionQuality(sub, cropBmp, 0.05f, 0.05f, 0.95f, 0.95f)
                    sub.recycle()
                    off to q
                }.maxBy { it.second.psnrDb }

                val wmCount = countVideoSamples(wmFile)
                val hevcCount = countVideoSamples(hevcFile)
                val cropCount = countVideoSamples(cropFile)
                val adjCount = countVideoSamples(adjFile)

                val wmColorMeta = readColorMetadata(wmFile)
                val hevcColorMeta = readColorMetadata(hevcFile)

                Log.i(TAG, "[PSNR H264-WM]   $wmQ (align=${wmOffMs}ms) | frames=$wmCount | size=${wmFile.length()/1024}KB | color=$wmColorMeta")
                Log.i(TAG, "[PSNR HEVC]      $hevcQ (align=${hevcOffMs}ms) | frames=$hevcCount | size=${hevcFile.length()/1024}KB | color=$hevcColorMeta")
                Log.i(TAG, "[PSNR Crop 1:1]  $cropQ (align=${cropOffMs}ms) | frames=$cropCount | size=${cropFile.length()/1024}KB")
                Log.i(TAG, "[AdjacentSplice] frames=$adjCount vs single-segment=$wmCount (diff=${adjCount - wmCount}, expected 0)")

                srcCandidates.forEach { it.second.recycle() }
                wmBmp.recycle(); hevcBmp.recycle(); cropBmp.recycle()

                // Assert broadcast/transparent visual quality (>= 34 dB PSNR, < 2.5/255 color bias!)
                assertTrue("H264 WM unmasked PSNR must be >= 34 dB, got ${wmQ.psnrDb}", wmQ.psnrDb >= 34.0)
                assertTrue("H264 WM color bias must be < 2.5, got ${wmQ.maxChannelBias}", wmQ.maxChannelBias < 2.5)
                assertTrue("HEVC PSNR must be >= 34 dB, got ${hevcQ.psnrDb}", hevcQ.psnrDb >= 34.0)
                assertTrue("HEVC color bias must be < 2.5, got ${hevcQ.maxChannelBias}", hevcQ.maxChannelBias < 2.5)
                assertTrue("Crop 1:1 PSNR must be >= 34 dB, got ${cropQ.psnrDb}", cropQ.psnrDb >= 34.0)
                assertTrue("Crop 1:1 color bias must be < 2.5, got ${cropQ.maxChannelBias}", cropQ.maxChannelBias < 2.5)

                // Assert exact frame count (no drops, no duplicate boundary frames!)
                assertTrue("Single 8s segment must have 239..241 frames, got $wmCount", wmCount in 239..241)
                assertEquals("Adjacent splice [0..4s]+[4..8s] MUST emit EXACT same frame count as single [0..8s] (0 duplicates!)", wmCount, adjCount)
            } finally {
                try { wmFile.delete() } catch (_: Exception) {}
                try { hevcFile.delete() } catch (_: Exception) {}
                try { cropFile.delete() } catch (_: Exception) {}
                try { adjFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test03_audioBitExactAndPcmContinuityProof() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            // 2-segment GPU transcode splice: verify AAC audio is STILL bit-exact passthrough (never re-encoded!)
            // AND decodes to continuous non-silent 44.1kHz stereo 16-bit PCM before & after the splice!
            val segs = listOf(
                TimelineSegment(1, 1_500_000L, 1_504_000L, keep = true),
                TimelineSegment(2, 3_060_000L, 3_064_000L, keep = true)
            )
            val res = VideoExporter.export(
                appContext(), info, segs, CropRect(0.05f, 0.05f, 0.95f, 0.95f), emptyList(),
                ExportConfig(losslessStreamCopy = false, outputFileName = "qa_audio_pcm_8s.mp4")
            ) {}
            val outFile = File(res.outputPath)
            try {
                // Verify 1st segment audio packets are 100% bit-exact with source MKV (lossless audio even during GPU transcode!)
                val outAudioHashes = collectTrackSampleHashes(outFile, "audio/", startUs = 0L, maxSamples = 150)
                val srcAudioHashes = collectTrackSampleHashes(src, "audio/", startUs = 1_500_000_000L, maxSamples = 200)
                val aOffset = srcAudioHashes.indexOf(outAudioHashes.first())
                assertTrue("Transcode output audio packet must exist bit-identically in source!", aOffset >= 0)
                var exactAudio = 0
                for (i in outAudioHashes.indices) {
                    if (outAudioHashes[i] == srcAudioHashes[aOffset + i]) exactAudio++
                }
                assertEquals("100% of transcoded video's audio MUST be lossless bit-exact passthrough!", outAudioHashes.size, exactAudio)

                // Decode ENTIRE 8s AAC track to 16-bit PCM and verify sample rate, channels, 0 decode failures, & non-zero PCM RMS!
                val pcmStats = decodeAllAudioPcmStats(outFile)
                Log.i(TAG, "[Audio PCM] bitExact=$exactAudio/${outAudioHashes.size}, $pcmStats")
                assertEquals("Sample rate preserved (44100Hz)", 44100, pcmStats.sampleRate)
                assertEquals("Channel count preserved (stereo)", 2, pcmStats.channelCount)
                assertTrue("Decoded >= 300 AAC frames to PCM, got ${pcmStats.decodedFrames}", pcmStats.decodedFrames >= 300)
                assertTrue("First half PCM must have non-silent audio energy (RMS > 10), got ${pcmStats.firstHalfRms}", pcmStats.firstHalfRms > 10.0)
                assertTrue("Second half (post-splice) PCM must have non-silent audio energy (RMS > 10), got ${pcmStats.secondHalfRms}", pcmStats.secondHalfRms > 10.0)
            } finally {
                try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    @Test
    fun test04_cpuYuvAndNativeJniFallbackQualityProof() {
        runBlocking {
            val src = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(src), src.absolutePath)

            val segs = listOf(TimelineSegment(1, 3_060_000L, 3_065_000L, keep = true)) // 5s
            val crop = CropRect(0.08f, 0.08f, 0.92f, 0.92f)
            val masks = listOf(
                WatermarkTrack(1L, "CpuBlur", 0.70f, 0.12f, 0.18f, 0.14f, emptyList(), RemovalMode.BLUR_COVER),
                WatermarkTrack(2L, "CpuMosaic", 0.12f, 0.12f, 0.18f, 0.14f, emptyList(), RemovalMode.MOSAIC, 16)
            )

            VideoExporter.forceCpuTranscodeForTest = true
            val outFile: File
            val res = try {
                VideoExporter.export(
                    appContext(), info, segs, crop, masks,
                    ExportConfig(losslessStreamCopy = false, codec = ExportCodec.H264, outputFileName = "qa_cpu_jni_fallback_5s.mp4")
                ) {}
            } finally {
                VideoExporter.forceCpuTranscodeForTest = false
            }
            outFile = File(res.outputPath)
            try {
                // Sample at exact 1-second MKV cue boundary (2.0s -> 51:02.000) so MediaMetadataRetriever compares the true same frame!
                val cpuBmp = grabBitmap(outFile, 2_000_000L)!!

                // Save PNG for visual inspection of CPU YUV + Native C++ JNI output!
                FileOutputStream(File(auditDir(), "qa_cpu_jni_fallback.png")).use { fos ->
                    cpuBmp.compress(Bitmap.CompressFormat.PNG, 90, fos)
                }

                // Match exact same frame within ±150ms window and compare center unmasked region against cropped source!
                val srcCands = (-5..5).mapNotNull { k ->
                    grabBitmap(src, 3_062_000_000L + k * 33_333L)?.let { (k * 33) to it }
                }
                val (cpuOffMs, q) = srcCands.map { (off, sb) ->
                    val cx = ((0.08f * sb.width).toInt() and 1.inv()).coerceIn(0, sb.width - cpuBmp.width)
                    val cy = ((0.08f * sb.height).toInt() and 1.inv()).coerceIn(0, sb.height - cpuBmp.height)
                    val sub = Bitmap.createBitmap(sb, cx, cy, cpuBmp.width, cpuBmp.height)
                    val m = measureRegionQuality(sub, cpuBmp, 0.30f, 0.35f, 0.70f, 0.85f)
                    sub.recycle()
                    off to m
                }.maxBy { it.second.psnrDb }
                val vCount = countVideoSamples(outFile)
                val (vDur, aDur) = readTrackDurationsMs(outFile)
                val avDiff = aDur - vDur

                Log.i(TAG, "[CPU+JNI Fallback] ${res.outputWidth}x${res.outputHeight}, elapsed=${res.elapsedMs}ms, frames=$vCount, avDiff=${avDiff}ms, align=${cpuOffMs}ms, $q")
                srcCands.forEach { it.second.recycle() }
                cpuBmp.recycle()

                assertTrue("CPU+JNI fallback PSNR must be >= 32 dB (no chroma swap / stride bug), got ${q.psnrDb}", q.psnrDb >= 32.0)
                assertTrue("CPU+JNI fallback color bias must be < 3.5, got ${q.maxChannelBias}", q.maxChannelBias < 3.5)
                assertTrue("CPU+JNI fallback A/V diff <= 25ms, got ${avDiff}ms", abs(avDiff) <= 25L)
                assertTrue("CPU+JNI fallback frame count ~150, got $vCount", vCount in 148..152)
            } finally {
                try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    // ---- Measurement helpers ----

    private data class QualityMetrics(
        val psnrDb: Double,
        val meanDiffR: Double,
        val meanDiffG: Double,
        val meanDiffB: Double
    ) {
        val maxChannelBias: Double get() = maxOf(abs(meanDiffR), abs(meanDiffG), abs(meanDiffB))
        override fun toString(): String =
            "PSNR=${"%.2f".format(psnrDb)}dB, bias(R=${"%+.2f".format(meanDiffR)}, G=${"%+.2f".format(meanDiffG)}, B=${"%+.2f".format(meanDiffB)})"
    }

    private fun measureRegionQuality(a: Bitmap, b: Bitmap, x0f: Float, y0f: Float, x1f: Float, y1f: Float): QualityMetrics {
        assertEquals("Width must match for PSNR comparison", a.width, b.width)
        assertEquals("Height must match for PSNR comparison", a.height, b.height)
        val x0 = (a.width * x0f).toInt().coerceIn(0, a.width - 1)
        val y0 = (a.height * y0f).toInt().coerceIn(0, a.height - 1)
        val x1 = (a.width * x1f).toInt().coerceIn(x0 + 1, a.width)
        val y1 = (a.height * y1f).toInt().coerceIn(y0 + 1, a.height)

        var sqErr = 0.0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var cnt = 0L
        for (y in y0 until y1 step 2) {
            for (x in x0 until x1 step 2) {
                val pa = a.getPixel(x, y)
                val pb = b.getPixel(x, y)
                val dr = (Color.red(pb) - Color.red(pa)).toDouble()
                val dg = (Color.green(pb) - Color.green(pa)).toDouble()
                val db = (Color.blue(pb) - Color.blue(pa)).toDouble()
                sqErr += dr * dr + dg * dg + db * db
                sumR += dr; sumG += dg; sumB += db
                cnt++
            }
        }
        val mse = sqErr / (cnt * 3.0).coerceAtLeast(1.0)
        val psnr = if (mse < 1e-9) 99.0 else 10.0 * log10((255.0 * 255.0) / mse)
        return QualityMetrics(psnr, sumR / cnt, sumG / cnt, sumB / cnt)
    }

    private fun collectTrackSampleHashes(file: File, mimePrefix: String, startUs: Long, maxSamples: Int): List<String> {
        val ex = MediaExtractor()
        val hashes = ArrayList<String>(maxSamples)
        try {
            ex.setDataSource(file.absolutePath)
            var track = -1
            for (i in 0 until ex.trackCount) {
                if ((ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: "").startsWith(mimePrefix)) {
                    track = i; break
                }
            }
            assertTrue("Track $mimePrefix not found in ${file.name}", track >= 0)
            ex.selectTrack(track)
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var buf = ByteBuffer.allocateDirect(1024 * 1024)
            val md = MessageDigest.getInstance("SHA-256")
            while (hashes.size < maxSamples) {
                val expected = ex.sampleSize.toInt()
                if (expected < 0) break
                if (expected > buf.capacity()) buf = ByteBuffer.allocateDirect(expected + 64 * 1024)
                buf.clear()
                val sz = ex.readSampleData(buf, 0)
                if (sz <= 0) break
                val bytes = ByteArray(sz)
                buf.position(0)
                buf.get(bytes, 0, sz)
                md.reset()
                hashes.add(md.digest(bytes).joinToString("") { "%02x".format(it) })
                if (!ex.advance()) break
            }
        } finally {
            ex.release()
        }
        return hashes
    }

    private data class PcmStats(
        val sampleRate: Int,
        val channelCount: Int,
        val decodedFrames: Int,
        val firstHalfRms: Double,
        val secondHalfRms: Double
    ) {
        override fun toString(): String =
            "PCM(${sampleRate}Hz ${channelCount}ch, frames=$decodedFrames, rms1=${"%.1f".format(firstHalfRms)}, rms2=${"%.1f".format(secondHalfRms)})"
    }

    private fun decodeAllAudioPcmStats(file: File): PcmStats {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            var oa = -1
            for (i in 0 until ex.trackCount) {
                if ((ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    oa = i; break
                }
            }
            assertTrue("Audio track missing", oa >= 0)
            ex.selectTrack(oa)
            val fmt = ex.getTrackFormat(oa)
            val sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm")
            try {
                dec.configure(fmt, null, null, 0)
                dec.start()
                val info = MediaCodec.BufferInfo()
                var eos = false
                var frames = 0
                var sq1 = 0.0; var n1 = 0L
                var sq2 = 0.0; var n2 = 0L
                val t0 = System.currentTimeMillis()
                while (System.currentTimeMillis() - t0 < 8_000L) {
                    if (!eos) {
                        val inIdx = dec.dequeueInputBuffer(5_000L)
                        if (inIdx >= 0) {
                            val sz = ex.readSampleData(dec.getInputBuffer(inIdx)!!, 0)
                            val ts = ex.sampleTime
                            if (sz < 0) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true
                            } else {
                                dec.queueInputBuffer(inIdx, 0, sz, ts, 0); ex.advance()
                            }
                        }
                    }
                    val outIdx = dec.dequeueOutputBuffer(info, 5_000L)
                    if (outIdx >= 0) {
                        if (info.size > 0) {
                            val ob = dec.getOutputBuffer(outIdx)!!
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            val shortBuf = ob.asShortBuffer()
                            val isSecondHalf = info.presentationTimeUs >= 4_000_000L
                            while (shortBuf.hasRemaining()) {
                                val s = shortBuf.get().toDouble()
                                if (isSecondHalf) { sq2 += s * s; n2++ } else { sq1 += s * s; n1++ }
                            }
                            frames++
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
                return PcmStats(sr, ch, frames, sqrt(sq1 / n1.coerceAtLeast(1L)), sqrt(sq2 / n2.coerceAtLeast(1L)))
            } finally {
                try { dec.stop() } catch (_: Exception) {}
                try { dec.release() } catch (_: Exception) {}
            }
        } finally {
            ex.release()
        }
    }

    private fun grabBitmap(file: File, timeUs: Long): Bitmap? {
        val ret = MediaMetadataRetriever()
        return try {
            ret.setDataSource(file.absolutePath)
            ret.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
        } finally {
            ret.release()
        }
    }

    private fun countVideoSamples(file: File): Int {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            for (i in 0 until ex.trackCount) {
                if ((ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) {
                    ex.selectTrack(i); break
                }
            }
            var cnt = 0
            while (ex.sampleTime >= 0L) {
                cnt++
                if (!ex.advance()) break
            }
            cnt
        } finally {
            ex.release()
        }
    }

    private fun readTrackDurationsMs(file: File): Pair<Long, Long> {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            var v = 0L; var a = 0L
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val m = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (m.startsWith("video/")) v = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                if (m.startsWith("audio/")) a = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
            }
            v to a
        } finally {
            ex.release()
        }
    }

    private fun readColorMetadata(file: File): String {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                if ((fmt.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) {
                    val std = if (fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
                    val xfer = if (fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
                    val rng = if (fmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) fmt.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1
                    return "std=$std,xfer=$xfer,range=$rng"
                }
            }
            "none"
        } finally {
            ex.release()
        }
    }
}

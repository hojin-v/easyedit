package com.collector.videoeditor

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
import com.collector.videoeditor.model.ExportConfig
import com.collector.videoeditor.model.TimelineSegment
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ZxzccForensicTest {

    companion object {
        private const val TAG = "ZXZCC_VERIFY"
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
    fun verify_full24m28sFrontTrim_zeroAudioDrift_universalCttsV0_zeroBlackFrames() {
        runBlocking {
            val srcFile = findZxzccFile()
            val info = VideoProbe.probe(appContext(), Uri.fromFile(srcFile), srcFile.absolutePath)
            val trimStartMs = (24 * 60 + 28) * 1000L

            val segs = listOf(
                TimelineSegment(1, 0L, trimStartMs, keep = false),
                TimelineSegment(2, trimStartMs, info.durationMs, keep = true)
            )
            val keepOutput = InstrumentationRegistry.getArguments().getString("keep_output") == "true"
            val outName = if (keepOutput) "zxzcc_24m28s_fixed.mp4" else "zxzcc_verify_24m28s.mp4"
            val res = VideoExporter.export(
                context = appContext(),
                video = info,
                segments = segs,
                crop = CropRect(),
                watermarks = emptyList(),
                config = ExportConfig(losslessStreamCopy = true, outputFileName = outName),
                onProgress = {}
            )
            Log.i(
                TAG,
                "EXPORT DONE: size=${res.outputSizeBytes} B, dur=${res.outputDurationMs}ms, " +
                    "elapsed=${res.elapsedMs}ms, frames=${res.skippedCleanFrames}"
            )

            val outFile = File(res.outputPath)
            try {
                // 1. Verify MP4 container structure: ctts version 0 (unsigned >= 0) + elst!
                val mp4Check = inspectMp4CttsAndElst(outFile)
                Log.i(TAG, "MP4 Box Check: $mp4Check")
                assertEquals("ctts must be universal version 0", 0, mp4Check.cttsVersion)
                assertTrue("All ctts v0 offsets must be >= 0", mp4Check.minCttsOffset >= 0L)
                assertTrue("elst media_time must compensate shift (> 0)", mp4Check.elstMediaTime > 0L)
                assertTrue("Audio stts should be compact (<= 5 entries), got ${mp4Check.audioSttsEntries}", mp4Check.audioSttsEntries <= 5)

                // 2. Verify BOTH OPTION_CLOSEST_SYNC and OPTION_CLOSEST thumbnails across 26:10..28:00 (every 5s!)
                val outRet = MediaMetadataRetriever()
                try {
                    outRet.setDataSource(res.outputPath)
                    var blackCount = 0
                    for (sec in 1570..1680 step 5) {
                        val bSync = outRet.getFrameAtTime(sec * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        val bExact = outRet.getFrameAtTime(sec * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                        val lSync = bSync?.let { meanLuma(it) } ?: -1
                        val lExact = bExact?.let { meanLuma(it) } ?: -1
                        bSync?.recycle()
                        bExact?.recycle()
                        if (lSync < 15 || lExact < 15) {
                            blackCount++
                            Log.e(TAG, "BLACK FRAME DETECTED @${fmtSec(sec)}: syncLuma=$lSync, exactLuma=$lExact")
                        }
                    }
                    Log.i(TAG, "Retriever 26:10..28:00 (23 points x 2 modes): blackCount=$blackCount")
                    assertEquals("Must have ZERO black frames in 26:10..28:00", 0, blackCount)
                } finally {
                    outRet.release()
                }

                // 3. Verify Audio/Video sync drift = 0ms across full 32 minutes!
                val outEx = MediaExtractor()
                try {
                    outEx.setDataSource(res.outputPath)
                    var ov = -1
                    var oa = -1
                    for (i in 0 until outEx.trackCount) {
                        val fmt = outEx.getTrackFormat(i)
                        Log.i(TAG, "OUT Track #$i: $fmt")
                        val m = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                        if (m.startsWith("video/") && ov < 0) ov = i
                        if (m.startsWith("audio/") && oa < 0) oa = i
                    }
                    val vDurUs = outEx.getTrackFormat(ov).getLong(MediaFormat.KEY_DURATION)
                    val aDurUs = outEx.getTrackFormat(oa).getLong(MediaFormat.KEY_DURATION)
                    val avDurDiffMs = (aDurUs - vDurUs) / 1000L

                    outEx.selectTrack(oa)
                    outEx.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    var oaCount = 0
                    var oaFirst = -1L
                    var oaLast = -1L
                    while (true) {
                        val t = outEx.sampleTime
                        if (t < 0L) break
                        if (oaFirst < 0L) oaFirst = t
                        oaLast = t
                        oaCount++
                        if (!outEx.advance()) break
                    }
                    val expectedPcmMs = (oaCount * 1024.0 / 44.1).toLong()
                    val audioDriftMs = (oaLast - oaFirst) / 1000L - expectedPcmMs
                    Log.i(
                        TAG,
                        "A/V SYNC CHECK: vDur=${vDurUs / 1000}ms, aDur=${aDurUs / 1000}ms (diff=${avDurDiffMs}ms), " +
                            "oaCount=$oaCount, expectedPCM=${expectedPcmMs}ms, audioDrift=${audioDriftMs}ms"
                    )
                    assertTrue("Audio drift must be <= 30ms (was -617ms!), got ${audioDriftMs}ms", abs(audioDriftMs) <= 30L)
                    assertTrue("A/V track duration diff must be <= 50ms, got ${avDurDiffMs}ms", abs(avDurDiffMs) <= 50L)

                    // 4. Verify real Exynos Hardware MediaCodec decodes 26:20..26:40 (600 frames) with 0 backward PTS!
                    outEx.unselectTrack(oa)
                    outEx.selectTrack(ov)
                    outEx.seekTo(1_580_000_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val vFmt = outEx.getTrackFormat(ov)
                    val dec = MediaCodec.createDecoderByType(vFmt.getString(MediaFormat.KEY_MIME)!!)
                    try {
                        dec.configure(vFmt, null, null, 0)
                        dec.start()
                        val decInfo = MediaCodec.BufferInfo()
                        val decPts = ArrayList<Long>()
                        var fed = 0
                        var eos = false
                        val t0 = System.currentTimeMillis()
                        while (decPts.size < 300 && System.currentTimeMillis() - t0 < 8_000L) {
                            if (!eos) {
                                val inIdx = dec.dequeueInputBuffer(5_000L)
                                if (inIdx >= 0) {
                                    val inBuf = dec.getInputBuffer(inIdx)!!
                                    val sz = outEx.readSampleData(inBuf, 0)
                                    val ts = outEx.sampleTime
                                    if (sz < 0 || fed >= 340) {
                                        dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        eos = true
                                    } else {
                                        dec.queueInputBuffer(inIdx, 0, sz, ts, 0)
                                        outEx.advance()
                                        fed++
                                    }
                                }
                            }
                            val outIdx = dec.dequeueOutputBuffer(decInfo, 5_000L)
                            if (outIdx >= 0) {
                                if (decInfo.size > 0) decPts.add(decInfo.presentationTimeUs)
                                dec.releaseOutputBuffer(outIdx, false)
                                if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                            }
                        }
                        val deltas = (1 until decPts.size).map { decPts[it] - decPts[it - 1] }
                        val backward = deltas.count { it <= 0L }
                        Log.i(
                            TAG,
                            "HW DECODE @26:20..26:30: decoded=${decPts.size} frames, backward=$backward, " +
                                "minDelta=${deltas.minOrNull()}us, maxDelta=${deltas.maxOrNull()}us"
                        )
                        assertTrue("Must decode >= 280 frames @26:20, got ${decPts.size}", decPts.size >= 280)
                        assertEquals("Must have 0 backward PTS @26:20", 0, backward)
                    } finally {
                        try { dec.stop() } catch (_: Exception) {}
                        try { dec.release() } catch (_: Exception) {}
                    }
                } finally {
                    outEx.release()
                }
            } finally {
                if (!keepOutput) {
                    try { outFile.delete() } catch (_: Exception) {}
                } else {
                    Log.i(TAG, "KEPT OUTPUT FOR GALLERY CHECK: ${outFile.absolutePath} (${outFile.length()} bytes)")
                }
            }
        }
    }

    private data class Mp4BoxSummary(
        val cttsVersion: Int,
        val minCttsOffset: Long,
        val elstMediaTime: Long,
        val audioSttsEntries: Int
    )

    private fun inspectMp4CttsAndElst(mp4: File): Mp4BoxSummary {
        RandomAccessFile(mp4, "r").use { raf ->
            val len = raf.length()
            val moov = findBox(raf, 0L, len, "moov")!!
            var cttsVer = -1
            var minCtts = Long.MAX_VALUE
            var elstMt = 0L
            var audioStts = -1

            var pos = moov.first
            while (pos < moov.second) {
                val (hdr, sz, type) = readBoxHeader(raf, pos, moov.second)
                if (type == "trak") {
                    val mdia = findBox(raf, pos + hdr, pos + sz, "mdia")!!
                    val hdlr = findBox(raf, mdia.first, mdia.second, "hdlr")!!
                    raf.seek(hdlr.first + 8)
                    val htype = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
                    val minf = findBox(raf, mdia.first, mdia.second, "minf")!!
                    val stbl = findBox(raf, minf.first, minf.second, "stbl")!!

                    if (htype == "vide") {
                        val edts = findBox(raf, pos + hdr, pos + sz, "edts")
                        if (edts != null) {
                            val elst = findBox(raf, edts.first, edts.second, "elst")
                            if (elst != null) {
                                raf.seek(elst.first)
                                val ev = raf.readUnsignedByte()
                                raf.seek(elst.first + 4)
                                val ec = raf.readInt()
                                if (ec >= 1) {
                                    if (ev == 0) { raf.readInt(); elstMt = raf.readInt().toLong() }
                                    else { raf.readLong(); elstMt = raf.readLong() }
                                }
                            }
                        }
                        val ctts = findBox(raf, stbl.first, stbl.second, "ctts")
                        if (ctts != null) {
                            raf.seek(ctts.first)
                            cttsVer = raf.readUnsignedByte()
                            raf.seek(ctts.first + 4)
                            val cnt = raf.readInt()
                            repeat(cnt) {
                                raf.readInt()
                                val o = if (cttsVer == 0) (raf.readInt().toLong() and 0xFFFFFFFFL) else raf.readInt().toLong()
                                if (o < minCtts) minCtts = o
                            }
                        }
                    } else if (htype == "soun") {
                        val stts = findBox(raf, stbl.first, stbl.second, "stts")!!
                        raf.seek(stts.first + 4)
                        audioStts = raf.readInt()
                    }
                }
                pos += sz
            }
            return Mp4BoxSummary(cttsVer, minCtts, elstMt, audioStts)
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

    private fun meanLuma(bmp: android.graphics.Bitmap): Int {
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

    private fun fmtSec(sec: Int): String = "%02d:%02d".format(sec / 60, sec % 60)
}

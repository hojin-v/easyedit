package com.collector.videoeditor.engine

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.container.Mp4OrientationData
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import com.collector.videoeditor.model.TimelineSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.abs

class LosslessStreamCopyMuxerTest {

    @Test
    fun computeLosslessVideoPtsUs_preservesBFrameNonMonotonicOrder() {
        // 50fps hierarchical B-pyramid from real camera/encoder stream starting at sync frame 3,000,000 us
        val segBaseUs = 3_000_000L
        val segOutOffsetUs = 0L
        val decodeOrderSrcPts = listOf(
            3_000_000L, // I
            3_080_000L, // P
            3_040_000L, // B-ref
            3_020_000L, // B
            3_060_000L, // B
            3_160_000L, // P
            3_120_000L, // B-ref
            3_100_000L, // B
            3_140_000L  // B
        )
        val outPts = decodeOrderSrcPts.map {
            VideoExporter.computeLosslessVideoPtsUs(segOutOffsetUs, it, segBaseUs)
        }
        assertEquals(
            listOf(0L, 80_000L, 40_000L, 20_000L, 60_000L, 160_000L, 120_000L, 100_000L, 140_000L),
            outPts
        )
        // Sorted presentation order must be smooth 20,000us (50fps)
        val sorted = outPts.sorted()
        for (i in 1 until sorted.size) {
            assertEquals(20_000L, sorted[i] - sorted[i - 1])
        }
    }

    @Test
    fun normalizeMuxerFormat_splitsCombinedAvcSpsPps() {
        val sps = byteArrayOf(0x67, 0x64, 0x00, 0x2A, 0xAC.toByte())
        val pps = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
        val sc = byteArrayOf(0, 0, 0, 1)
        val combined = sc + sps + sc + pps

        val fmt = Format.Builder()
            .setSampleMimeType("video/avc")
            .setWidth(1920)
            .setHeight(1080)
            .setInitializationData(listOf(combined))
            .build()

        val normalized = VideoExporter.normalizeMuxerFormat(fmt)
        assertEquals(2, normalized.initializationData.size)
        assertTrue((sc + sps).contentEquals(normalized.initializationData[0]))
        assertTrue((sc + pps).contentEquals(normalized.initializationData[1]))
    }

    @Test
    fun effectiveSegmentEndUs_extendsToEndWhenTrimmingFrontOnly() {
        val seg = TimelineSegment(id = 1L, startMs = 15_000L, endMs = 816_600L, keep = true)
        assertEquals(Long.MAX_VALUE, VideoExporter.effectiveSegmentEndUs(seg, 816_600L))
        assertEquals(Long.MAX_VALUE, VideoExporter.effectiveSegmentEndUs(seg, 816_640L))

        val midSeg = TimelineSegment(id = 2L, startMs = 15_000L, endMs = 60_000L, keep = true)
        assertEquals(60_000_000L, VideoExporter.effectiveSegmentEndUs(midSeg, 816_600L))
    }

    @Test
    fun mp4Muxer_syntheticBFramePyramid_writesAccurateSttsAndCtts() {
        // Standard 1080p50 H.264 High Profile SPS + PPS Annex-B buffers
        val sps = byteArrayOf(
            0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte(),
            0x67.toByte(), 0x64.toByte(), 0x00.toByte(), 0x2A.toByte(),
            0xAC.toByte(), 0xD9.toByte(), 0x40.toByte(), 0x78.toByte(),
            0x02.toByte(), 0x27.toByte(), 0xE5.toByte(), 0xC0.toByte(),
            0x44.toByte(), 0x00.toByte(), 0x00.toByte(), 0x03.toByte(),
            0x00.toByte(), 0x04.toByte(), 0x00.toByte(), 0x00.toByte(),
            0x03.toByte(), 0x01.toByte(), 0x90.toByte(), 0x3C.toByte(),
            0x60.toByte(), 0xC6.toByte(), 0x58.toByte()
        )
        val pps = byteArrayOf(
            0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte(),
            0x68.toByte(), 0xEB.toByte(), 0xE3.toByte(), 0xCB.toByte(),
            0x22.toByte(), 0xC0.toByte()
        )
        val vFmt = Format.Builder()
            .setSampleMimeType("video/avc")
            .setWidth(1920)
            .setHeight(1080)
            .setFrameRate(50f)
            .setInitializationData(listOf(sps, pps))
            .build()

        // Decode-order PTS for 20 frames (50fps hierarchical B-pyramid)
        val decodePtsUs = listOf(
            0L, 80_000L, 40_000L, 20_000L, 60_000L,
            160_000L, 120_000L, 100_000L, 140_000L,
            240_000L, 200_000L, 180_000L, 220_000L,
            320_000L, 280_000L, 260_000L, 300_000L,
            380_000L, 340_000L, 360_000L
        )
        val outFile = File.createTempFile("bframe_synth_", ".mp4")
        try {
            val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(outFile.absolutePath))
                .setSampleBatchingEnabled(true)
                .setSampleCopyingEnabled(true)
                .setAttemptStreamableOutputEnabled(false)
                .build()
            val vTrack = muxer.addTrack(vFmt)
            muxer.addMetadataEntry(Mp4OrientationData(90))

            // Fake Annex-B IDR/non-IDR slices
            val keySlice = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21, 0xA0.toByte())
            val nonKeySlice = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x24, 0x6C, 0x41)

            for ((idx, ptsUs) in decodePtsUs.withIndex()) {
                val payload = if (idx == 0) keySlice else nonKeySlice
                val bb = ByteBuffer.wrap(payload)
                val flags = if (idx == 0) C.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(vTrack, bb, BufferInfo(ptsUs, payload.size, flags))
            }
            muxer.close()

            val parsed = parseVideoTrackTiming(outFile)
            assertTrue("Output MP4 must contain a ctts box for B-frames", parsed.hasCtts)
            assertEquals(decodePtsUs.size, parsed.reconstructedPtsUs.size)
            for (i in decodePtsUs.indices) {
                assertEquals(
                    "Frame #$i PTS mismatch",
                    decodePtsUs[i],
                    parsed.reconstructedPtsUs[i]
                )
            }
            val sortedPts = parsed.reconstructedPtsUs.sorted()
            for (i in 1 until sortedPts.size) {
                assertEquals("Smooth 50fps step expected", 20_000L, sortedPts[i] - sortedPts[i - 1])
            }
        } finally {
            outFile.delete()
        }
    }

    @Test
    fun realSampleMp4_frontTrimStreamCopy_preservesExactBFrameTimingAndMatchesSizeEstimate() {
        val sampleFile = listOf(
            File("261130_162011 - Blake Core - 01.mp4"),
            File("../261130_162011 - Blake Core - 01.mp4")
        ).firstOrNull { it.exists() && it.canRead() }
        Assume.assumeTrue("Local sample MP4 not present (CI environment)", sampleFile != null)

        val src = parseFullMp4VideoAndAudio(sampleFile!!)
        // Trim front: start at sync sample #1 (t = 3.00s), keep 10.0s (cutoff by PTS <= endUs, matching exportStreamCopy!)
        val startIdx = src.videoSyncIndices[1] // 150 -> 3.00s
        val segBaseUs = src.videoPtsUs[startIdx]
        val endUs = segBaseUs + 10_000_000L
        var segMaxPtsUs = segBaseUs

        val outFile = File.createTempFile("real_front_trim_", ".mp4")
        try {
            val vFmt = Format.Builder()
                .setSampleMimeType("video/avc")
                .setWidth(1920)
                .setHeight(1080)
                .setFrameRate(50f)
                .setInitializationData(listOf(src.avcSpsAnnexB, src.avcPpsAnnexB))
                .build()
            val aFmt = Format.Builder()
                .setSampleMimeType("audio/mp4a-latm")
                .setSampleRate(44100)
                .setChannelCount(2)
                .setInitializationData(listOf(src.aacAsc))
                .build()

            val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(outFile.absolutePath))
                .setSampleBatchingEnabled(true)
                .setSampleCopyingEnabled(true)
                .setAttemptStreamableOutputEnabled(false)
                .build()
            val vTrack = muxer.addTrack(vFmt)
            val aTrack = muxer.addTrack(aFmt)

            val expectedVideoPts = ArrayList<Long>()
            var payloadBytes = 0L
            var totalSamples = 0L

            RandomAccessFile(sampleFile, "r").use { raf ->
                val syncSet = src.videoSyncIndices.toHashSet()
                for (i in startIdx until src.videoPtsUs.size) {
                    val ptsUs = src.videoPtsUs[i]
                    if (ptsUs > endUs) break
                    val outPts = VideoExporter.computeLosslessVideoPtsUs(0L, ptsUs, segBaseUs)
                    if (ptsUs > segMaxPtsUs) segMaxPtsUs = ptsUs
                    expectedVideoPts.add(outPts)

                    val avccBytes = ByteArray(src.videoSizes[i])
                    raf.seek(src.videoOffsets[i])
                    raf.readFully(avccBytes)
                    val annexB = avccSampleToAnnexB(avccBytes)

                    val flags = if (i in syncSet) C.BUFFER_FLAG_KEY_FRAME else 0
                    muxer.writeSampleData(vTrack, ByteBuffer.wrap(annexB), BufferInfo(outPts, annexB.size, flags))
                    payloadBytes += avccBytes.size
                    totalSamples++
                }

                val audioEndUs = segMaxPtsUs + 20_000L
                for (i in src.audioPtsUs.indices) {
                    val aPts = src.audioPtsUs[i]
                    if (aPts < segBaseUs) continue
                    if (aPts > audioEndUs) break
                    val aBytes = ByteArray(src.audioSizes[i])
                    raf.seek(src.audioOffsets[i])
                    raf.readFully(aBytes)
                    val outAPts = aPts - segBaseUs
                    muxer.writeSampleData(aTrack, ByteBuffer.wrap(aBytes), BufferInfo(outAPts, aBytes.size, C.BUFFER_FLAG_KEY_FRAME))
                    payloadBytes += aBytes.size
                    totalSamples++
                }
            }
            muxer.close()

            // 1. Verify B-frame timing (ctts + stts) is 100% preserved and chunks are compactly batched!
            val outTiming = parseVideoTrackTiming(outFile)
            assertTrue("Trimmed MP4 must have a ctts box", outTiming.hasCtts)
            assertTrue("Batched MP4 must have compact stco chunks (< 30 for 10s), got ${outTiming.chunkCount}", outTiming.chunkCount in 1..30)
            assertEquals(expectedVideoPts.size, outTiming.reconstructedPtsUs.size)
            for (i in expectedVideoPts.indices) {
                assertEquals("Sample #$i PTS drifted", expectedVideoPts[i], outTiming.reconstructedPtsUs[i])
            }
            val sortedOut = outTiming.reconstructedPtsUs.sorted()
            for (i in 1 until sortedOut.size) {
                assertEquals("Every frame step must be exact 20ms (50fps)", 20_000L, sortedOut[i] - sortedOut[i - 1])
            }

            // 2. Verify exact size estimation accuracy (< 1% error vs actual MP4 file size!)
            val estimatedSize = VideoExporter.estimateMp4TotalSizeFromPayload(payloadBytes, totalSamples)
            val actualSize = outFile.length()
            val relErr = abs(estimatedSize - actualSize).toDouble() / actualSize.toDouble()
            println("Real MP4 front-trim test (batched): frames=${expectedVideoPts.size}, chunks=${outTiming.chunkCount}, estimated=$estimatedSize, actual=$actualSize, err=${"%.3f".format(relErr * 100)}%")
            assertTrue(
                "Estimated size ($estimatedSize) should match actual size ($actualSize) within 1%, err=${"%.3f".format(relErr * 100)}%",
                relErr < 0.01
            )
        } finally {
            outFile.delete()
        }
    }

    @Test
    fun realSampleMp4_multiSegmentSplice_preservesSmoothBFrameTimingAcrossSplice() {
        val sampleFile = listOf(
            File("261130_162011 - Blake Core - 01.mp4"),
            File("../261130_162011 - Blake Core - 01.mp4")
        ).firstOrNull { it.exists() && it.canRead() }
        Assume.assumeTrue("Local sample MP4 not present (CI environment)", sampleFile != null)

        val src = parseFullMp4VideoAndAudio(sampleFile!!)
        val syncSet = src.videoSyncIndices.toHashSet()
        val frameStepUs = 20_000L

        // Two kept segments: sync #1 (3.0s) for 3s + sync #10 (~30s) for 3s
        val segStartIndices = listOf(src.videoSyncIndices[1], src.videoSyncIndices[10])
        val outFile = File.createTempFile("real_multi_splice_", ".mp4")
        try {
            val vFmt = Format.Builder()
                .setSampleMimeType("video/avc")
                .setWidth(1920)
                .setHeight(1080)
                .setFrameRate(50f)
                .setInitializationData(listOf(src.avcSpsAnnexB, src.avcPpsAnnexB))
                .build()
            val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(outFile.absolutePath))
                .setSampleBatchingEnabled(true)
                .setSampleCopyingEnabled(true)
                .setAttemptStreamableOutputEnabled(false)
                .build()
            val vTrack = muxer.addTrack(vFmt)

            val expectedVideoPts = ArrayList<Long>()
            var outVideoOffsetUs = 0L

            RandomAccessFile(sampleFile, "r").use { raf ->
                for (startIdx in segStartIndices) {
                    val segBaseUs = src.videoPtsUs[startIdx]
                    val endUs = segBaseUs + 3_000_000L
                    var segMaxPtsUs = segBaseUs
                    val segOutOffset = outVideoOffsetUs

                    for (i in startIdx until src.videoPtsUs.size) {
                        val ptsUs = src.videoPtsUs[i]
                        if (ptsUs > endUs) break
                        val outPts = VideoExporter.computeLosslessVideoPtsUs(segOutOffset, ptsUs, segBaseUs)
                        if (ptsUs > segMaxPtsUs) segMaxPtsUs = ptsUs
                        expectedVideoPts.add(outPts)

                        val avccBytes = ByteArray(src.videoSizes[i])
                        raf.seek(src.videoOffsets[i])
                        raf.readFully(avccBytes)
                        val annexB = avccSampleToAnnexB(avccBytes)
                        val flags = if (i in syncSet) C.BUFFER_FLAG_KEY_FRAME else 0
                        muxer.writeSampleData(vTrack, ByteBuffer.wrap(annexB), BufferInfo(outPts, annexB.size, flags))
                    }
                    outVideoOffsetUs = segOutOffset + (segMaxPtsUs - segBaseUs) + frameStepUs
                }
            }
            muxer.close()

            val outTiming = parseVideoTrackTiming(outFile)
            assertTrue("Multi-segment output must have ctts box", outTiming.hasCtts)
            assertEquals(expectedVideoPts.size, outTiming.reconstructedPtsUs.size)
            for (i in expectedVideoPts.indices) {
                assertEquals("Sample #$i PTS mismatch", expectedVideoPts[i], outTiming.reconstructedPtsUs[i])
            }
            val sortedOut = outTiming.reconstructedPtsUs.sorted()
            for (i in 1 until sortedOut.size) {
                assertEquals("Smooth 20ms spacing across splice boundary", 20_000L, sortedOut[i] - sortedOut[i - 1])
            }
        } finally {
            outFile.delete()
        }
    }

    @Test
    fun audioPtsStabilizer_eliminatesMkv1msQuantizedAacDriftOver32Minutes() {
        // Simulate 32 minutes (83,075 frames) of 44.1kHz AAC-LC quantized to 1ms like MKV!
        val sampleRate = 44100
        val frameCount = 83_075
        val asc = byteArrayOf(0x12, 0x10) // AAC-LC 44.1kHz stereo -> 1024 samples/frame
        val stabilizer = VideoExporter.AudioPtsStabilizer("audio/mp4a-latm", sampleRate, asc)
        stabilizer.resetForNewSegment()

        var lastOutPts = -1L
        var accumulatedTicks = 0L
        for (i in 0 until frameCount) {
            val trueUs = Math.round(i * 1024.0 * 1_000_000.0 / sampleRate.toDouble())
            val mkvQuantizedUs = (trueUs / 1000L) * 1000L // 1ms MKV quantization (23ms / 24ms)
            val outPts = stabilizer.nextPtsUs(0L, mkvQuantizedUs)
            if (lastOutPts >= 0L) {
                val deltaUs = outPts - lastOutPts
                // Exact HALF_UP scaling used by Media3 Mp4Muxer Boxes.vuFromUs
                val ticks = Math.round(deltaUs * sampleRate.toDouble() / 1_000_000.0)
                assertEquals("Every stabilized AAC frame must map to exact 1024 ticks", 1024L, ticks)
                accumulatedTicks += ticks
            }
            lastOutPts = outPts
        }
        val expectedTotalTicks = (frameCount - 1) * 1024L
        assertEquals("Zero cumulative drift over 32 minutes", expectedTotalTicks, accumulatedTicks)
    }

    @Test
    fun audioPtsStabilizer_multiSegmentSplice_neverProducesZeroOrShortAudioDelta() {
        val sampleRate = 44100
        val asc = byteArrayOf(0x12, 0x10)
        val stabilizer = VideoExporter.AudioPtsStabilizer("audio/mp4a-latm", sampleRate, asc)

        var lastOutPts = -1L
        // Segment 1: runs slightly past 10.000s (e.g. to 10.025s), then Segment 2 starts at segOutOffset=10.000s!
        stabilizer.resetForNewSegment()
        for (i in 0 until 433) {
            val relUs = Math.round(i * 1024.0 * 1_000_000.0 / sampleRate.toDouble())
            val out = stabilizer.nextPtsUs(0L, relUs)
            if (lastOutPts >= 0L) {
                val ticks = Math.round((out - lastOutPts) * sampleRate.toDouble() / 1_000_000.0)
                assertTrue("Seg 1 audio delta must be >= 1024 ticks, got $ticks", ticks >= 1024L)
            }
            lastOutPts = out
        }
        // Segment 2 starts at 10_000_000us (overlapping the trailing audio packet from Seg 1)
        stabilizer.resetForNewSegment()
        for (i in 0 until 200) {
            val relUs = Math.round(i * 1024.0 * 1_000_000.0 / sampleRate.toDouble())
            val out = stabilizer.nextPtsUs(10_000_000L, relUs)
            val ticks = Math.round((out - lastOutPts) * sampleRate.toDouble() / 1_000_000.0)
            assertEquals("Every audio frame across splice boundary must stay >= 1024 ticks (no 0-tick overlap)", 1024L, ticks)
            lastOutPts = out
        }
    }

    @Test
    fun mp4PostProcessor_convertsCttsV1NegativeOffsetsToUniversalCttsV0WithElst() {
        // Standard 1080p50 H.264 High Profile SPS + PPS
        val sps = byteArrayOf(
            0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte(),
            0x67.toByte(), 0x64.toByte(), 0x00.toByte(), 0x2A.toByte(),
            0xAC.toByte(), 0xD9.toByte(), 0x40.toByte(), 0x78.toByte(),
            0x02.toByte(), 0x27.toByte(), 0xE5.toByte(), 0xC0.toByte(),
            0x44.toByte(), 0x00.toByte(), 0x00.toByte(), 0x03.toByte(),
            0x00.toByte(), 0x04.toByte(), 0x00.toByte(), 0x00.toByte(),
            0x03.toByte(), 0x01.toByte(), 0x90.toByte(), 0x3C.toByte(),
            0x60.toByte(), 0xC6.toByte(), 0x58.toByte()
        )
        val pps = byteArrayOf(
            0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte(),
            0x68.toByte(), 0xEB.toByte(), 0xE3.toByte(), 0xCB.toByte(),
            0x22.toByte(), 0xC0.toByte()
        )
        val vFmt = Format.Builder()
            .setSampleMimeType("video/avc")
            .setWidth(1920)
            .setHeight(1080)
            .setFrameRate(30f)
            .setInitializationData(listOf(sps, pps))
            .build()

        // 30fps B-pyramid from zxzcc00 MKV (+134ms, -67ms, -33ms, +66ms)
        val decodePtsUs = listOf(
            0L, 134_000L, 67_000L, 34_000L, 100_000L,
            267_000L, 200_000L, 167_000L, 234_000L
        )
        val outFile = File.createTempFile("ctts_v0_test_", ".mp4")
        try {
            val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(outFile.absolutePath))
                .setSampleBatchingEnabled(true)
                .setSampleCopyingEnabled(true)
                .setAttemptStreamableOutputEnabled(false)
                .build()
            val vTrack = muxer.addTrack(vFmt)
            val keySlice = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21, 0xA0.toByte())
            val nonKeySlice = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x24, 0x6C, 0x41)
            for ((idx, ptsUs) in decodePtsUs.withIndex()) {
                val payload = if (idx == 0) keySlice else nonKeySlice
                muxer.writeSampleData(vTrack, ByteBuffer.wrap(payload), BufferInfo(ptsUs, payload.size, if (idx == 0) C.BUFFER_FLAG_KEY_FRAME else 0))
            }
            muxer.close()

            assertTrue("Post-processor must normalize ctts v1 -> v0", Mp4PostProcessor.normalizeMoovForUniversalCompatibility(outFile))

            val parsed = parseVideoTrackTiming(outFile)
            assertTrue("ctts box must exist", parsed.hasCtts)
            assertEquals("ctts must be converted to universal version 0", 0, parsed.cttsVersion)
            assertTrue("All ctts v0 offsets must be >= 0, min=${parsed.minCttsOffset}", parsed.minCttsOffset >= 0L)
            assertTrue("elst media_time must compensate ctts shift (> 0), got ${parsed.elstMediaTime}", parsed.elstMediaTime > 0L)
            assertEquals(decodePtsUs.size, parsed.reconstructedPtsUs.size)
            for (i in decodePtsUs.indices) {
                assertEquals("Frame #$i PTS after ctts v0 + elst must match exactly", decodePtsUs[i], parsed.reconstructedPtsUs[i])
            }
        } finally {
            outFile.delete()
        }
    }

    // ==================== Minimal ISO-BMFF helpers for verification ====================

    private data class ParsedTrackTiming(
        val timescale: Int,
        val hasCtts: Boolean,
        val cttsVersion: Int,
        val minCttsOffset: Long,
        val elstMediaTime: Long,
        val chunkCount: Int,
        val reconstructedPtsUs: List<Long>
    )

    private fun parseVideoTrackTiming(mp4: File): ParsedTrackTiming {
        RandomAccessFile(mp4, "r").use { raf ->
            val len = raf.length()
            val moov = findBox(raf, 0L, len, "moov")!!
            var pos = moov.first
            while (pos < moov.second) {
                val (hdrLen, size, type) = readBoxHeader(raf, pos, moov.second)
                if (type == "trak") {
                    val edts = findBox(raf, pos + hdrLen, pos + size, "edts")
                    var elstMediaTime = 0L
                    if (edts != null) {
                        val elst = findBox(raf, edts.first, edts.second, "elst")
                        if (elst != null) {
                            raf.seek(elst.first)
                            val ev = raf.readUnsignedByte()
                            raf.seek(elst.first + 4)
                            val ec = raf.readInt()
                            if (ec >= 1) {
                                if (ev == 0) {
                                    raf.readInt()
                                    elstMediaTime = raf.readInt().toLong()
                                } else {
                                    raf.readLong()
                                    elstMediaTime = raf.readLong()
                                }
                            }
                        }
                    }
                    val mdia = findBox(raf, pos + hdrLen, pos + size, "mdia")!!
                    val hdlr = findBox(raf, mdia.first, mdia.second, "hdlr")!!
                    raf.seek(hdlr.first + 8)
                    val hdlrType = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
                    if (hdlrType == "vide") {
                        val mdhd = findBox(raf, mdia.first, mdia.second, "mdhd")!!
                        raf.seek(mdhd.first)
                        val ver = raf.readUnsignedByte()
                        val timescale = if (ver == 0) {
                            raf.seek(mdhd.first + 12)
                            raf.readInt()
                        } else {
                            raf.seek(mdhd.first + 20)
                            raf.readInt()
                        }
                        val minf = findBox(raf, mdia.first, mdia.second, "minf")!!
                        val stbl = findBox(raf, minf.first, minf.second, "stbl")!!

                        val stts = findBox(raf, stbl.first, stbl.second, "stts")!!
                        raf.seek(stts.first + 4)
                        val sttsCnt = raf.readInt()
                        val dtsTicks = ArrayList<Long>()
                        var cur = 0L
                        repeat(sttsCnt) {
                            val c = raf.readInt()
                            val d = raf.readInt().toLong() and 0xFFFFFFFFL
                            repeat(c) {
                                dtsTicks.add(cur)
                                cur += d
                            }
                        }

                        val cttsBox = findBox(raf, stbl.first, stbl.second, "ctts")
                        val cttsTicks = ArrayList<Long>()
                        var cttsVersion = -1
                        var minCttsOffset = 0L
                        if (cttsBox != null) {
                            raf.seek(cttsBox.first)
                            val cVer = raf.readUnsignedByte()
                            cttsVersion = cVer
                            raf.seek(cttsBox.first + 4)
                            val cCnt = raf.readInt()
                            minCttsOffset = Long.MAX_VALUE
                            repeat(cCnt) {
                                val c = raf.readInt()
                                val o = if (cVer == 0) (raf.readInt().toLong() and 0xFFFFFFFFL) else raf.readInt().toLong()
                                if (o < minCttsOffset) minCttsOffset = o
                                repeat(c) { cttsTicks.add(o) }
                            }
                        }

                        val stcoBox = findBox(raf, stbl.first, stbl.second, "stco")
                        val co64Box = findBox(raf, stbl.first, stbl.second, "co64")
                        val chunkCount = when {
                            stcoBox != null -> { raf.seek(stcoBox.first + 4); raf.readInt() }
                            co64Box != null -> { raf.seek(co64Box.first + 4); raf.readInt() }
                            else -> 0
                        }

                        val ptsUs = dtsTicks.indices.map { i ->
                            val cOff = if (i < cttsTicks.size) cttsTicks[i] else 0L
                            val ptsTick = dtsTicks[i] + cOff - elstMediaTime
                            Math.round(ptsTick * 1_000_000.0 / timescale.toDouble())
                        }
                        return ParsedTrackTiming(timescale, cttsBox != null, cttsVersion, minCttsOffset, elstMediaTime, chunkCount, ptsUs)
                    }
                }
                pos += size
            }
            error("No vide track found in ${mp4.name}")
        }
    }

    private data class FullMp4Parsed(
        val avcSpsAnnexB: ByteArray,
        val avcPpsAnnexB: ByteArray,
        val aacAsc: ByteArray,
        val videoPtsUs: List<Long>,
        val videoOffsets: List<Long>,
        val videoSizes: List<Int>,
        val videoSyncIndices: List<Int>,
        val audioPtsUs: List<Long>,
        val audioOffsets: List<Long>,
        val audioSizes: List<Int>
    )

    private fun parseFullMp4VideoAndAudio(mp4: File): FullMp4Parsed {
        RandomAccessFile(mp4, "r").use { raf ->
            val len = raf.length()
            val moov = findBox(raf, 0L, len, "moov")!!
            var sps = ByteArray(0)
            var pps = ByteArray(0)
            var asc = ByteArray(0)
            var vPts = emptyList<Long>()
            var vOff = emptyList<Long>()
            var vSz = emptyList<Int>()
            var vSync = emptyList<Int>()
            var aPts = emptyList<Long>()
            var aOff = emptyList<Long>()
            var aSz = emptyList<Int>()

            var pos = moov.first
            while (pos < moov.second) {
                val (hdrLen, size, type) = readBoxHeader(raf, pos, moov.second)
                if (type == "trak") {
                    val edts = findBox(raf, pos + hdrLen, pos + size, "edts")
                    var elstMediaTime = 0L
                    if (edts != null) {
                        val elst = findBox(raf, edts.first, edts.second, "elst")
                        if (elst != null) {
                            raf.seek(elst.first)
                            val ev = raf.readUnsignedByte()
                            raf.seek(elst.first + 4)
                            val ec = raf.readInt()
                            if (ec >= 1) {
                                if (ev == 0) {
                                    raf.readInt() // segDur
                                    elstMediaTime = raf.readInt().toLong()
                                } else {
                                    raf.readLong()
                                    elstMediaTime = raf.readLong()
                                }
                            }
                        }
                    }

                    val mdia = findBox(raf, pos + hdrLen, pos + size, "mdia")!!
                    val hdlr = findBox(raf, mdia.first, mdia.second, "hdlr")!!
                    raf.seek(hdlr.first + 8)
                    val hdlrType = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)

                    val mdhd = findBox(raf, mdia.first, mdia.second, "mdhd")!!
                    raf.seek(mdhd.first)
                    val mv = raf.readUnsignedByte()
                    val ts = if (mv == 0) {
                        raf.seek(mdhd.first + 12); raf.readInt()
                    } else {
                        raf.seek(mdhd.first + 20); raf.readInt()
                    }

                    val minf = findBox(raf, mdia.first, mdia.second, "minf")!!
                    val stbl = findBox(raf, minf.first, minf.second, "stbl")!!

                    val stts = findBox(raf, stbl.first, stbl.second, "stts")!!
                    raf.seek(stts.first + 4)
                    val sttsCnt = raf.readInt()
                    val dts = ArrayList<Long>()
                    var cur = 0L
                    repeat(sttsCnt) {
                        val c = raf.readInt()
                        val d = raf.readInt().toLong() and 0xFFFFFFFFL
                        repeat(c) { dts.add(cur); cur += d }
                    }

                    val ctts = findBox(raf, stbl.first, stbl.second, "ctts")
                    val cOffs = ArrayList<Long>()
                    if (ctts != null) {
                        raf.seek(ctts.first)
                        val cv = raf.readUnsignedByte()
                        raf.seek(ctts.first + 4)
                        val cc = raf.readInt()
                        repeat(cc) {
                            val c = raf.readInt()
                            val o = if (cv == 0) (raf.readInt().toLong() and 0xFFFFFFFFL) else raf.readInt().toLong()
                            repeat(c) { cOffs.add(o) }
                        }
                    }

                    val stsz = findBox(raf, stbl.first, stbl.second, "stsz")!!
                    raf.seek(stsz.first + 4)
                    val fixedSz = raf.readInt()
                    val sampleCnt = raf.readInt()
                    val sizes = ArrayList<Int>(sampleCnt)
                    if (fixedSz != 0) {
                        repeat(sampleCnt) { sizes.add(fixedSz) }
                    } else {
                        repeat(sampleCnt) { sizes.add(raf.readInt()) }
                    }

                    val stsc = findBox(raf, stbl.first, stbl.second, "stsc")!!
                    raf.seek(stsc.first + 4)
                    val stscCnt = raf.readInt()
                    val stscEntries = ArrayList<Pair<Int, Int>>(stscCnt)
                    repeat(stscCnt) {
                        val firstChunk = raf.readInt()
                        val spc = raf.readInt()
                        raf.readInt() // sdi
                        stscEntries.add(firstChunk to spc)
                    }

                    val stco = findBox(raf, stbl.first, stbl.second, "stco")
                    val co64 = findBox(raf, stbl.first, stbl.second, "co64")
                    val chunkOffsets = ArrayList<Long>()
                    if (stco != null) {
                        raf.seek(stco.first + 4)
                        val cc = raf.readInt()
                        repeat(cc) { chunkOffsets.add(raf.readInt().toLong() and 0xFFFFFFFFL) }
                    } else if (co64 != null) {
                        raf.seek(co64.first + 4)
                        val cc = raf.readInt()
                        repeat(cc) { chunkOffsets.add(raf.readLong()) }
                    }

                    val offsets = ArrayList<Long>(sampleCnt)
                    var sampleIdx = 0
                    for (chunkIdx in chunkOffsets.indices) {
                        val chunk1 = chunkIdx + 1
                        var spc = stscEntries[0].second
                        for (e in stscEntries) {
                            if (e.first <= chunk1) spc = e.second else break
                        }
                        var off = chunkOffsets[chunkIdx]
                        repeat(spc) {
                            if (sampleIdx < sampleCnt) {
                                offsets.add(off)
                                off += sizes[sampleIdx]
                                sampleIdx++
                            }
                        }
                    }

                    val ptsList = dts.indices.map { i ->
                        val cOff = if (i < cOffs.size) cOffs[i] else 0L
                        val raw = dts[i] + cOff - elstMediaTime
                        Math.round(raw * 1_000_000.0 / ts.toDouble())
                    }

                    val stsd = findBox(raf, stbl.first, stbl.second, "stsd")!!
                    if (hdlrType == "vide") {
                        val avc1 = findBox(raf, stsd.first + 8, stsd.second, "avc1")!!
                        val avcC = findBox(raf, avc1.first + 78, avc1.second, "avcC")!!
                        raf.seek(avcC.first + 5)
                        val numSps = raf.readUnsignedByte() and 0x1F
                        val spsLen = raf.readUnsignedShort()
                        val spsRaw = ByteArray(spsLen).also { raf.readFully(it) }
                        // skip any extra SPS
                        repeat(numSps - 1) { raf.skipBytes(raf.readUnsignedShort()) }
                        raf.readUnsignedByte() // numPps
                        val ppsLen = raf.readUnsignedShort()
                        val ppsRaw = ByteArray(ppsLen).also { raf.readFully(it) }
                        val sc = byteArrayOf(0, 0, 0, 1)
                        sps = sc + spsRaw
                        pps = sc + ppsRaw

                        val stss = findBox(raf, stbl.first, stbl.second, "stss")!!
                        raf.seek(stss.first + 4)
                        val scnt = raf.readInt()
                        vSync = List(scnt) { raf.readInt() - 1 }
                        vPts = ptsList
                        vOff = offsets
                        vSz = sizes
                    } else if (hdlrType == "soun") {
                        val mp4a = findBox(raf, stsd.first + 8, stsd.second, "mp4a")!!
                        val esds = findBox(raf, mp4a.first + 28, mp4a.second, "esds")!!
                        val esdsBytes = ByteArray((esds.second - esds.first).toInt())
                        raf.seek(esds.first)
                        raf.readFully(esdsBytes)
                        asc = extractAacAscFromEsds(esdsBytes)
                        aPts = ptsList
                        aOff = offsets
                        aSz = sizes
                    }
                }
                pos += size
            }
            return FullMp4Parsed(sps, pps, asc, vPts, vOff, vSz, vSync, aPts, aOff, aSz)
        }
    }

    private fun extractAacAscFromEsds(esds: ByteArray): ByteArray {
        // Locate DecoderSpecificInfo tag (0x05) inside esds payload (starts after 4-byte version/flags)
        var i = 4
        while (i + 2 < esds.size) {
            val tag = esds[i].toInt() and 0xFF
            i++
            var len = 0
            var b: Int
            do {
                b = esds[i++].toInt() and 0xFF
                len = (len shl 7) or (b and 0x7F)
            } while ((b and 0x80) != 0 && i < esds.size)
            when (tag) {
                0x03 -> i += 3 // ES_ID(2) + flags(1)
                0x04 -> i += 13 // objectType(1) + streamType(1) + bufferSize(3) + maxBr(4) + avgBr(4)
                0x05 -> return esds.copyOfRange(i, (i + len).coerceAtMost(esds.size))
                else -> i += len
            }
        }
        // Fallback standard AAC-LC 44.1kHz stereo
        return byteArrayOf(0x12, 0x10)
    }

    private fun avccSampleToAnnexB(avcc: ByteArray): ByteArray {
        val out = ByteArray(avcc.size)
        var pos = 0
        while (pos + 4 <= avcc.size) {
            val nalLen = ((avcc[pos].toInt() and 0xFF) shl 24) or
                ((avcc[pos + 1].toInt() and 0xFF) shl 16) or
                ((avcc[pos + 2].toInt() and 0xFF) shl 8) or
                (avcc[pos + 3].toInt() and 0xFF)
            out[pos] = 0
            out[pos + 1] = 0
            out[pos + 2] = 0
            out[pos + 3] = 1
            System.arraycopy(avcc, pos + 4, out, pos + 4, nalLen)
            pos += 4 + nalLen
        }
        return out
    }

    private fun readBoxHeader(raf: RandomAccessFile, pos: Long, end: Long): Triple<Long, Long, String> {
        raf.seek(pos)
        var size = raf.readInt().toLong() and 0xFFFFFFFFL
        val type = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
        var hdrLen = 8L
        if (size == 1L) {
            size = raf.readLong()
            hdrLen = 16L
        } else if (size == 0L) {
            size = end - pos
        }
        return Triple(hdrLen, size, type)
    }

    private fun findBox(raf: RandomAccessFile, start: Long, end: Long, target: String): Pair<Long, Long>? {
        var pos = start
        while (pos + 8 <= end) {
            val (hdrLen, size, type) = readBoxHeader(raf, pos, end)
            if (size < hdrLen) break
            if (type == target) return (pos + hdrLen) to (pos + size)
            pos += size
        }
        return null
    }
}

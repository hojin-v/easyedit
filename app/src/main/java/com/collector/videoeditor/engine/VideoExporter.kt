package com.collector.videoeditor.engine

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.collector.videoeditor.model.CropRect
import com.collector.videoeditor.model.ExportCodec
import com.collector.videoeditor.model.ExportConfig
import com.collector.videoeditor.model.ExportProgress
import com.collector.videoeditor.model.ExportResult
import com.collector.videoeditor.model.TimelineSegment
import com.collector.videoeditor.model.VideoInfo
import com.collector.videoeditor.model.WatermarkTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.min
import kotlin.math.pow

/**
 * High-performance Dual-Path Video Exporter:
 * - Path A: Lossless Stream Copy (0% bloat, 0 quality loss, ~1-2s) when only cutting/splicing timeline.
 * - Path B: Hardware MediaCodec Decode -> In-place ROI Watermark Removal (MI-GAN v2 + Temporal Warp)
 *           -> Zero-RGB-roundtrip YUV420 Crop -> Source-Matched Bitrate Hardware Encode + Lossless Audio Splice!
 *
 * Explicitly engineered to prevent Galaxy Gallery's notorious file-size bloat bug.
 */
object VideoExporter {
    private const val TAG = "VideoExporter"

    fun computeTargetBitrateBps(
        video: VideoInfo,
        crop: CropRect,
        config: ExportConfig
    ): Int {
        val srcArea = (video.width.toLong() * video.height.toLong()).coerceAtLeast(1L)
        val pix = displayCropToCodedCrop(crop, video)
        val dstArea = (pix.width.toLong() * pix.height.toLong()).coerceAtLeast(1L)
        val areaRatio = (dstArea.toFloat() / srcArea.toFloat()).coerceIn(0.05f, 1.0f)

        // Perceptual area scaling (area^0.75) * quality factor
        var target = (video.videoBitrateBps * areaRatio.toDouble().pow(0.75) * config.qualityScale).toInt()
        if (config.codec == ExportCodec.HEVC) {
            target = (target * 0.72f).toInt()
        }
        if (config.matchSourceBitrate) {
            // Hard anti-bloat cap: never exceed source bitrate * proportional area!
            val maxAllowed = (video.videoBitrateBps * min(1.0f, areaRatio * 0.96f + 0.02f) * 0.96f).toInt()
            target = target.coerceAtMost(maxAllowed)
        }
        return target.coerceAtLeast(350_000)
    }

    fun estimateOutputSizeBytes(
        video: VideoInfo,
        keptSegments: List<TimelineSegment>,
        crop: CropRect,
        hasActiveWatermarks: Boolean,
        config: ExportConfig
    ): Long {
        val totalOutMs = keptSegments.sumOf { it.durationMs }.coerceAtLeast(100L)
        val durSec = totalOutMs / 1000.0
        val canStreamCopy = config.losslessStreamCopy && crop.isFullFrame() && !hasActiveWatermarks
        if (canStreamCopy && video.durationMs > 0 && video.fileSizeBytes > 0) {
            return (video.fileSizeBytes * (totalOutMs.toDouble() / video.durationMs.toDouble())).toLong()
        }
        val vBps = computeTargetBitrateBps(video, crop, config)
        val aBps = if (video.hasAudio) video.audioBitrateBps else 0
        // +2% MP4 container overhead
        return (((vBps + aBps).toDouble() * durSec / 8.0) * 1.02).toLong()
    }

    /**
     * Converts normalized display-oriented CropRect into coded buffer coordinates (taking rotation into account)
     * and aligns to mod-16 / mod-2 safe hardware encoder dimensions.
     */
    private fun displayCropToCodedCrop(crop: CropRect, video: VideoInfo): com.collector.videoeditor.model.PixelRect {
        val normCoded = when (video.rotation) {
            90 -> CropRect(
                left = crop.top,
                top = 1f - crop.right,
                right = crop.bottom,
                bottom = 1f - crop.left
            )
            180 -> CropRect(
                left = 1f - crop.right,
                top = 1f - crop.bottom,
                right = 1f - crop.left,
                bottom = 1f - crop.top
            )
            270 -> CropRect(
                left = 1f - crop.bottom,
                top = crop.left,
                right = 1f - crop.top,
                bottom = crop.right
            )
            else -> crop
        }
        if (crop.isFullFrame()) {
            return com.collector.videoeditor.model.PixelRect(0, 0, video.width and 1.inv(), video.height and 1.inv())
        }
        val raw = normCoded.toPixelRect(video.width, video.height)
        // Align cropped width & height to even (mod-4 for >32px) so 1080p stays exact 1920x1080!
        val w = if (raw.width >= 32) (raw.width and 3.inv()).coerceAtLeast(32) else (raw.width and 1.inv()).coerceAtLeast(16)
        val h = if (raw.height >= 32) (raw.height and 3.inv()).coerceAtLeast(32) else (raw.height and 1.inv()).coerceAtLeast(16)
        val x = (raw.x and 1.inv()).coerceIn(0, (video.width - w).coerceAtLeast(0))
        val y = (raw.y and 1.inv()).coerceIn(0, (video.height - h).coerceAtLeast(0))
        return com.collector.videoeditor.model.PixelRect(x, y, w, h)
    }

    /**
     * Converts normalized display watermark coordinates into coded buffer coordinates when video is rotated.
     */
    private fun mapTrackToCodedCoords(track: WatermarkTrack, rotation: Int): WatermarkTrack {
        if (rotation == 0) return track
        fun mapPoint(nx: Float, ny: Float, nw: Float, nh: Float): Pair<Float, Float> = when (rotation) {
            90 -> Pair(ny, 1f - nx - nw)
            180 -> Pair(1f - nx - nw, 1f - ny - nh)
            270 -> Pair(1f - ny - nh, nx)
            else -> Pair(nx, ny)
        }
        val (cx, cy) = mapPoint(track.normX, track.normY, track.normW, track.normH)
        val (cw, ch) = if (rotation == 90 || rotation == 270) Pair(track.normH, track.normW) else Pair(track.normW, track.normH)
        return track.copy(
            normX = cx.coerceIn(0f, 0.99f),
            normY = cy.coerceIn(0f, 0.99f),
            normW = cw.coerceIn(0.01f, 1f),
            normH = ch.coerceIn(0.01f, 1f)
        )
    }

    private fun openExtractor(context: Context, video: VideoInfo): MediaExtractor {
        val ex = MediaExtractor()
        if (video.filePath != null && File(video.filePath).canRead()) {
            ex.setDataSource(video.filePath)
        } else {
            ex.setDataSource(context, video.uri, null)
        }
        return ex
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    suspend fun export(
        context: Context,
        video: VideoInfo,
        segments: List<TimelineSegment>,
        crop: CropRect,
        watermarks: List<WatermarkTrack>,
        config: ExportConfig,
        onProgress: (ExportProgress) -> Unit
    ): ExportResult = withContext(Dispatchers.Default) {
        val startWall = System.currentTimeMillis()
        val keptSegments = segments.filter { it.keep && it.durationMs >= 50L }.sortedBy { it.startMs }
        require(keptSegments.isNotEmpty()) { "저장할 구간이 없습니다." }

        val activeWatermarks = watermarks.filter { it.enabled }
        val useStreamCopy = config.losslessStreamCopy && crop.isFullFrame() && activeWatermarks.isEmpty()

        val baseName = config.outputFileName.ifBlank {
            val stem = video.displayName.substringBeforeLast('.').take(40)
            "${stem}_edited_${System.currentTimeMillis() / 1000}"
        }
        val safeName = if (baseName.endsWith(".mp4", ignoreCase = true)) baseName else "$baseName.mp4"
        val tempOutFile = File(context.cacheDir, "export_$safeName")
        if (tempOutFile.exists()) tempOutFile.delete()

        val result = if (useStreamCopy) {
            exportStreamCopy(context, video, keptSegments, tempOutFile, startWall, onProgress)
        } else {
            exportTranscode(
                context, video, keptSegments, crop, activeWatermarks, config, tempOutFile, startWall, onProgress
            )
        }

        // Publish into MediaStore (Movies/CollectorEditor) so Galaxy Gallery immediately sees it!
        val publishedPath = publishToGallery(context, tempOutFile, safeName)
        result.copy(outputPath = publishedPath)
    }

    private suspend fun exportStreamCopy(
        context: Context,
        video: VideoInfo,
        keptSegments: List<TimelineSegment>,
        outFile: File,
        startWall: Long,
        onProgress: (ExportProgress) -> Unit
    ): ExportResult {
        onProgress(ExportProgress(0.05f, "무손실 고속 이어붙이기 준비 중..."))
        val vExtractor = openExtractor(context, video)
        val aExtractor = openExtractor(context, video)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        try {
            val vTrackIdx = findTrackIndex(vExtractor, "video/")
            require(vTrackIdx >= 0) { "비디오 트랙을 찾을 수 없습니다." }
            vExtractor.selectTrack(vTrackIdx)
            val vFormat = vExtractor.getTrackFormat(vTrackIdx)
            val outVideoTrack = muxer.addTrack(vFormat)

            val aTrackIdx = findTrackIndex(aExtractor, "audio/")
            val outAudioTrack = if (aTrackIdx >= 0) {
                aExtractor.selectTrack(aTrackIdx)
                muxer.addTrack(aExtractor.getTrackFormat(aTrackIdx))
            } else -1

            if (video.rotation != 0) muxer.setOrientationHint(video.rotation)
            muxer.start()

            val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            val totalTargetUs = keptSegments.sumOf { it.durationMs } * 1000L

            var outVideoOffsetUs = 0L
            var lastVideoOutPtsUs = -1L
            var totalFrames = 0
            val actualRangesUs = ArrayList<Triple<Long, Long, Long>>() // (actualStartUs, actualEndUs, outOffsetUs)

            for ((segIdx, seg) in keptSegments.withIndex()) {
                coroutineContext.ensureActive()
                val startUs = seg.startMs * 1000L
                val endUs = seg.endMs * 1000L

                vExtractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val firstSampleTime = vExtractor.sampleTime
                if (firstSampleTime < 0) continue

                val segBaseUs = firstSampleTime
                var segMaxPtsUs = segBaseUs
                val segOutOffset = outVideoOffsetUs

                while (true) {
                    coroutineContext.ensureActive()
                    val sampleTime = vExtractor.sampleTime
                    if (sampleTime < 0 || sampleTime > endUs) break
                    val size = vExtractor.readSampleData(buffer, 0)
                    if (size <= 0) break

                    val relUs = (sampleTime - segBaseUs).coerceAtLeast(0L)
                    var outPts = segOutOffset + relUs
                    if (outPts <= lastVideoOutPtsUs) outPts = lastVideoOutPtsUs + 1000L
                    lastVideoOutPtsUs = outPts
                    if (sampleTime > segMaxPtsUs) segMaxPtsUs = sampleTime

                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = outPts
                    info.flags = if ((vExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0

                    muxer.writeSampleData(outVideoTrack, buffer, info)
                    totalFrames++
                    vExtractor.advance()

                    if (totalFrames % 60 == 0) {
                        val frac = ((outPts.toFloat() / totalTargetUs.coerceAtLeast(1L)) * 0.85f).coerceIn(0.05f, 0.85f)
                        onProgress(
                            ExportProgress(
                                fraction = frac,
                                stageLabel = "무손실 고속 저장 중 (구간 ${segIdx + 1}/${keptSegments.size})...",
                                framesProcessed = totalFrames,
                                skippedCleanFrames = totalFrames,
                                elapsedMs = System.currentTimeMillis() - startWall
                            )
                        )
                    }
                }

                actualRangesUs.add(Triple(segBaseUs, segMaxPtsUs, segOutOffset))
                val frameStepUs = (1_000_000L / video.fps).toLong().coerceAtLeast(16_000L)
                outVideoOffsetUs = lastVideoOutPtsUs + frameStepUs
            }

            // Copy spliced audio matching exact video segment boundaries
            if (outAudioTrack >= 0) {
                onProgress(ExportProgress(0.88f, "오디오 무손실 이어붙이는 중...", framesProcessed = totalFrames))
                var lastAudioOutPtsUs = -1L
                for ((segBaseUs, segEndUs, segOutOffset) in actualRangesUs) {
                    aExtractor.seekTo(segBaseUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    while (true) {
                        coroutineContext.ensureActive()
                        val sampleTime = aExtractor.sampleTime
                        if (sampleTime < 0 || sampleTime > segEndUs) break
                        if (sampleTime < segBaseUs) {
                            aExtractor.advance()
                            continue
                        }
                        val size = aExtractor.readSampleData(buffer, 0)
                        if (size <= 0) break

                        var outPts = segOutOffset + (sampleTime - segBaseUs)
                        if (outPts <= lastAudioOutPtsUs) outPts = lastAudioOutPtsUs + 1000L
                        lastAudioOutPtsUs = outPts

                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = outPts
                        info.flags = 0
                        muxer.writeSampleData(outAudioTrack, buffer, info)
                        aExtractor.advance()
                    }
                }
            }

            muxer.stop()
            val elapsed = System.currentTimeMillis() - startWall
            val outSize = outFile.length()
            onProgress(ExportProgress(1f, "저장 완료!", framesProcessed = totalFrames, skippedCleanFrames = totalFrames, elapsedMs = elapsed))

            return ExportResult(
                outputPath = outFile.absolutePath,
                outputSizeBytes = outSize,
                originalSizeBytes = video.fileSizeBytes,
                outputDurationMs = outVideoOffsetUs / 1000L,
                outputWidth = video.displayWidth,
                outputHeight = video.displayHeight,
                elapsedMs = elapsed,
                usedStreamCopy = true,
                maskedFramesRun = 0,
                skippedCleanFrames = totalFrames
            )
        } finally {
            try { muxer.release() } catch (_: Exception) {}
            try { vExtractor.release() } catch (_: Exception) {}
            try { aExtractor.release() } catch (_: Exception) {}
        }
    }

    private suspend fun exportTranscode(
        context: Context,
        video: VideoInfo,
        keptSegments: List<TimelineSegment>,
        crop: CropRect,
        activeWatermarks: List<WatermarkTrack>,
        config: ExportConfig,
        outFile: File,
        startWall: Long,
        onProgress: (ExportProgress) -> Unit
    ): ExportResult {
        val codedCrop = displayCropToCodedCrop(crop, video)
        val outW = codedCrop.width
        val outH = codedCrop.height
        val targetBitrate = computeTargetBitrateBps(video, crop, config)
        val codedTracks = activeWatermarks.map { mapTrackToCodedCoords(it, video.rotation) }

        Log.i(
            TAG,
            "Transcode export: ${video.width}x${video.height} -> crop=(${codedCrop.x},${codedCrop.y},${outW}x${outH}), " +
                "srcBitrate=${video.videoBitrateBps/1000}kbps -> targetBitrate=${targetBitrate/1000}kbps, " +
                "codec=${config.codec.mime}, segments=${keptSegments.size}, watermarks=${codedTracks.size}"
        )

        // Primary path: Zero-CPU-copy GPU Surface-to-Surface Hardware Transcoder (~90-130fps!)
        try {
            return GpuVideoTranscoder.transcode(
                context = context,
                video = video,
                keptSegments = keptSegments,
                codedCrop = codedCrop,
                codedTracks = codedTracks,
                targetBitrate = targetBitrate,
                config = config,
                outFile = outFile,
                startWall = startWall,
                onProgress = onProgress
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (gpuErr: Exception) {
            Log.w(TAG, "GPU Surface transcode unavailable, falling back to CPU YUV path: ${gpuErr.message}")
            if (outFile.exists()) outFile.delete()
        }

        val vExtractor = openExtractor(context, video)
        val aExtractor = openExtractor(context, video)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null

        try {
            val vTrackIdx = findTrackIndex(vExtractor, "video/")
            require(vTrackIdx >= 0) { "비디오 트랙을 찾을 수 없습니다." }
            vExtractor.selectTrack(vTrackIdx)
            val inVideoFormat = vExtractor.getTrackFormat(vTrackIdx)
            val inMime = inVideoFormat.getString(MediaFormat.KEY_MIME) ?: "video/avc"

            val aTrackIdx = findTrackIndex(aExtractor, "audio/")
            val inAudioFormat = if (aTrackIdx >= 0) {
                aExtractor.selectTrack(aTrackIdx)
                aExtractor.getTrackFormat(aTrackIdx)
            } else null

            // Configure Hardware Decoder to YUV420Flexible
            inVideoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            decoder = MediaCodec.createDecoderByType(inMime)
            decoder.configure(inVideoFormat, null, null, 0)
            decoder.start()
            Log.i(TAG, "Export decoder started: $inMime")

            // Configure Hardware Encoder (H.264 High Profile CABAC or HEVC) with strict source-matched bitrate!
            val encMime = config.codec.mime
            val encFormat = MediaFormat.createVideoFormat(encMime, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, video.fps.toInt().coerceIn(15, 60))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                if (encMime == "video/avc") {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
                }
            }
            encoder = try {
                MediaCodec.createEncoderByType(encMime).apply {
                    configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            } catch (e: Exception) {
                Log.w(TAG, "VBR/HEVC config fallback to standard AVC: ${e.message}")
                val fallbackFmt = MediaFormat.createVideoFormat("video/avc", outW, outH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                    setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, video.fps.toInt().coerceIn(15, 60))
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                }
                MediaCodec.createEncoderByType("video/avc").apply {
                    configure(fallbackFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }

            if (video.rotation != 0) muxer.setOrientationHint(video.rotation)
            Log.i(TAG, "Export encoder started: $encMime (${outW}x${outH} @ ${targetBitrate / 1000}kbps)")
            onProgress(
                ExportProgress(
                    fraction = 0.02f,
                    stageLabel = if (codedTracks.isNotEmpty()) "워터마크 가리기 및 인코딩 시작..." else "인코딩 시작...",
                    elapsedMs = System.currentTimeMillis() - startWall
                )
            )

            // Prepare ultra-fast native fixed-region watermark masker if any masks are active
            val masker = if (codedTracks.isNotEmpty()) {
                WatermarkMasker(
                    tracks = codedTracks,
                    frameW = video.width,
                    frameH = video.height
                )
            } else null

            var muxerStarted = false
            var outVideoTrack = -1
            var outAudioTrack = -1
            val encOutInfo = MediaCodec.BufferInfo()
            val decOutInfo = MediaCodec.BufferInfo()

            fun drainEncoder(endOfStream: Boolean) {
                val enc = encoder!!
                while (true) {
                    val outIdx = enc.dequeueOutputBuffer(encOutInfo, if (endOfStream) 10_000L else 0L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                outVideoTrack = muxer.addTrack(enc.outputFormat)
                                if (inAudioFormat != null) {
                                    outAudioTrack = muxer.addTrack(inAudioFormat)
                                }
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            val encodedData = enc.getOutputBuffer(outIdx)
                            if (encodedData != null && encOutInfo.size > 0 &&
                                (encOutInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted
                            ) {
                                encodedData.position(encOutInfo.offset)
                                encodedData.limit(encOutInfo.offset + encOutInfo.size)
                                muxer.writeSampleData(outVideoTrack, encodedData, encOutInfo)
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                            if ((encOutInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break
                            }
                        }
                    }
                }
            }

            val totalTargetUs = keptSegments.sumOf { it.durationMs } * 1000L
            val frameStepUs = (1_000_000L / video.fps).toLong().coerceAtLeast(16_000L)
            var outTimelineOffsetUs = 0L
            var lastOutPtsUs = -1L
            var framesProcessed = 0
            val audioSegmentOffsets = ArrayList<Triple<Long, Long, Long>>() // (segStartUs, segEndUs, outOffsetUs)

            for ((segIdx, seg) in keptSegments.withIndex()) {
                coroutineContext.ensureActive()
                val segStartUs = seg.startMs * 1000L
                val segEndUs = seg.endMs * 1000L
                val segOutOffsetUs = outTimelineOffsetUs
                var segFirstEmittedSrcUs = -1L
                var segLastEmittedSrcUs = segStartUs

                decoder.flush()
                vExtractor.seekTo(segStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

                var inputDone = false
                var segOutputDone = false

                while (!segOutputDone) {
                    coroutineContext.ensureActive()

                    // Feed decoder
                    if (!inputDone) {
                        val inIdx = decoder.dequeueInputBuffer(5_000L)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)!!
                            val sampleSize = vExtractor.readSampleData(inBuf, 0)
                            val sampleTime = vExtractor.sampleTime
                            if (sampleSize < 0 || sampleTime > segEndUs + 250_000L) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, sampleTime, 0)
                                vExtractor.advance()
                            }
                        }
                    }

                    // Pull decoded frame
                    val decOutIdx = decoder.dequeueOutputBuffer(decOutInfo, 5_000L)
                    if (decOutIdx >= 0) {
                        val isEos = (decOutInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val ptsUs = decOutInfo.presentationTimeUs

                        if (!isEos && decOutInfo.size > 0 && ptsUs >= segStartUs && ptsUs <= segEndUs) {
                            val decImg = decoder.getOutputImage(decOutIdx)
                            if (decImg != null) {
                                // 1. Apply fast native fixed-region watermark masking directly on YUV420 ROI!
                                masker?.processYuvFrameInPlace(decImg, ptsUs / 1000L)

                                // 2. Acquire encoder input image (draining encoder if busy to avoid deadlock)
                                var encInIdx = -1
                                while (encInIdx < 0) {
                                    coroutineContext.ensureActive()
                                    drainEncoder(false)
                                    encInIdx = encoder.dequeueInputBuffer(5_000L)
                                }

                                val encImg = encoder.getInputImage(encInIdx)
                                if (encImg != null) {
                                    val sp = decImg.planes
                                    val dp = encImg.planes
                                    NativeEngine.nativeCopyCropYuv420(
                                        sp[0].buffer, sp[1].buffer, sp[2].buffer,
                                        decImg.width, decImg.height,
                                        sp[0].rowStride, sp[1].rowStride, sp[2].rowStride,
                                        sp[1].pixelStride, sp[2].pixelStride,
                                        dp[0].buffer, dp[1].buffer, dp[2].buffer,
                                        encImg.width, encImg.height,
                                        dp[0].rowStride, dp[1].rowStride, dp[2].rowStride,
                                        dp[1].pixelStride, dp[2].pixelStride,
                                        codedCrop.x, codedCrop.y, outW, outH
                                    )
                                    encImg.close()
                                }
                                decImg.close()

                                if (segFirstEmittedSrcUs < 0) segFirstEmittedSrcUs = ptsUs
                                segLastEmittedSrcUs = ptsUs

                                var outPts = segOutOffsetUs + (ptsUs - segFirstEmittedSrcUs).coerceAtLeast(0L)
                                if (outPts <= lastOutPtsUs) outPts = lastOutPtsUs + 1000L
                                lastOutPtsUs = outPts

                                val yuvFrameBytes = (outW * outH * 3) / 2
                                encoder.queueInputBuffer(encInIdx, 0, yuvFrameBytes, outPts, 0)
                                drainEncoder(false)

                                framesProcessed++
                                if (framesProcessed % 10 == 0) {
                                    val frac = ((outPts.toFloat() / totalTargetUs.coerceAtLeast(1L)) * 0.90f).coerceIn(0.02f, 0.90f)
                                    onProgress(
                                        ExportProgress(
                                            fraction = frac,
                                            stageLabel = if (codedTracks.isNotEmpty()) {
                                                "워터마크 가리기 및 인코딩 중 (구간 ${segIdx + 1}/${keptSegments.size})..."
                                            } else {
                                                "편집 및 스마트 압축 중 (구간 ${segIdx + 1}/${keptSegments.size})..."
                                            },
                                            framesProcessed = framesProcessed,
                                            maskedFramesRun = masker?.maskedFramesRun ?: 0,
                                            skippedCleanFrames = masker?.skippedCleanFrames ?: framesProcessed,
                                            elapsedMs = System.currentTimeMillis() - startWall
                                        )
                                    )
                                }
                            }
                        }

                        decoder.releaseOutputBuffer(decOutIdx, false)
                        if (isEos || ptsUs > segEndUs) {
                            segOutputDone = true
                        }
                    } else {
                        drainEncoder(false)
                    }
                }

                if (segFirstEmittedSrcUs >= 0) {
                    audioSegmentOffsets.add(Triple(segFirstEmittedSrcUs, segLastEmittedSrcUs, segOutOffsetUs))
                    outTimelineOffsetUs = lastOutPtsUs + frameStepUs
                }
            }

            // Signal EOS to encoder & drain
            var eosInIdx = -1
            while (eosInIdx < 0) {
                drainEncoder(false)
                eosInIdx = encoder.dequeueInputBuffer(5_000L)
            }
            encoder.queueInputBuffer(eosInIdx, 0, 0, lastOutPtsUs + frameStepUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drainEncoder(true)

            // Copy lossless spliced audio track!
            if (muxerStarted && outAudioTrack >= 0) {
                onProgress(
                    ExportProgress(
                        fraction = 0.93f,
                        stageLabel = "오디오 무손실 합성 중...",
                        framesProcessed = framesProcessed,
                        maskedFramesRun = masker?.maskedFramesRun ?: 0,
                        skippedCleanFrames = masker?.skippedCleanFrames ?: 0,
                        elapsedMs = System.currentTimeMillis() - startWall
                    )
                )
                val aBuf = ByteBuffer.allocate(512 * 1024)
                val aInfo = MediaCodec.BufferInfo()
                var lastAudioPts = -1L

                for ((segStartUs, segEndUs, segOutOffset) in audioSegmentOffsets) {
                    aExtractor.seekTo(segStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    while (true) {
                        coroutineContext.ensureActive()
                        val sampleTime = aExtractor.sampleTime
                        if (sampleTime < 0 || sampleTime > segEndUs) break
                        if (sampleTime < segStartUs) {
                            aExtractor.advance()
                            continue
                        }
                        val sz = aExtractor.readSampleData(aBuf, 0)
                        if (sz <= 0) break
                        var outPts = segOutOffset + (sampleTime - segStartUs)
                        if (outPts <= lastAudioPts) outPts = lastAudioPts + 1000L
                        lastAudioPts = outPts

                        aInfo.offset = 0
                        aInfo.size = sz
                        aInfo.presentationTimeUs = outPts
                        aInfo.flags = 0
                        muxer.writeSampleData(outAudioTrack, aBuf, aInfo)
                        aExtractor.advance()
                    }
                }
            }

            if (muxerStarted) muxer.stop()

            val elapsed = System.currentTimeMillis() - startWall
            val outSize = outFile.length()
            val dispOutW = if (video.rotation == 90 || video.rotation == 270) outH else outW
            val dispOutH = if (video.rotation == 90 || video.rotation == 270) outW else outH

            onProgress(
                ExportProgress(
                    fraction = 1f,
                    stageLabel = "저장 완료!",
                    framesProcessed = framesProcessed,
                    maskedFramesRun = masker?.maskedFramesRun ?: 0,
                    skippedCleanFrames = masker?.skippedCleanFrames ?: 0,
                    elapsedMs = elapsed
                )
            )

            return ExportResult(
                outputPath = outFile.absolutePath,
                outputSizeBytes = outSize,
                originalSizeBytes = video.fileSizeBytes,
                outputDurationMs = outTimelineOffsetUs / 1000L,
                outputWidth = dispOutW,
                outputHeight = dispOutH,
                elapsedMs = elapsed,
                usedStreamCopy = false,
                maskedFramesRun = masker?.maskedFramesRun ?: 0,
                skippedCleanFrames = masker?.skippedCleanFrames ?: 0
            )
        } finally {
            // Separate try/catch blocks so stop() failure NEVER leaks hardware MediaCodec instances!
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
            try { vExtractor.release() } catch (_: Exception) {}
            try { aExtractor.release() } catch (_: Exception) {}
        }
    }

    private fun publishToGallery(context: Context, tempFile: File, fileName: String): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/CollectorEditor")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        tempFile.inputStream().use { inp -> inp.copyTo(out, 65536) }
                    }
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    tempFile.delete()
                    "/sdcard/Movies/CollectorEditor/$fileName"
                } else {
                    tempFile.absolutePath
                }
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "CollectorEditor")
                dir.mkdirs()
                val dst = File(dir, fileName)
                tempFile.copyTo(dst, overwrite = true)
                tempFile.delete()
                dst.absolutePath
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore publish fallback to app external dir: ${e.message}")
            val fallbackDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
            val dst = File(fallbackDir, fileName)
            tempFile.copyTo(dst, overwrite = true)
            tempFile.delete()
            dst.absolutePath
        }
    }
}

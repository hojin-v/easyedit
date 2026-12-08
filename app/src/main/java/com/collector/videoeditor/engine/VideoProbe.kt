package com.collector.videoeditor.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.collector.videoeditor.model.VideoInfo
import java.io.File

object VideoProbe {
    fun probe(context: Context, uri: Uri, filePathHint: String? = null): VideoInfo {
        val retriever = MediaMetadataRetriever()
        val extractor = MediaExtractor()
        try {
            if (filePathHint != null && File(filePathHint).canRead()) {
                retriever.setDataSource(filePathHint)
                extractor.setDataSource(filePathHint)
            } else {
                retriever.setDataSource(context, uri)
                extractor.setDataSource(context, uri, null)
            }

            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            var width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val metaBitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0

            var fps = 0f
            var videoTrackIndex = -1
            var videoBitrate = 0
            var audioBitrate = 0
            var hasAudio = false
            var videoMime = "video/avc"

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrackIndex < 0) {
                    videoTrackIndex = i
                    videoMime = mime
                    if (width == 0 && fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = fmt.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (height == 0 && fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = try {
                            fmt.getFloat(MediaFormat.KEY_FRAME_RATE)
                        } catch (_: Exception) {
                            try { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() } catch (_: Exception) { 0f }
                        }
                    }
                    if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        videoBitrate = fmt.getInteger(MediaFormat.KEY_BIT_RATE)
                    }
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                    if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        audioBitrate = fmt.getInteger(MediaFormat.KEY_BIT_RATE)
                    }
                }
            }

            // Fallback FPS estimation if container omits KEY_FRAME_RATE (prevents encoder rate-control mismatch!)
            if (fps !in 10f..240f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && durationMs > 500L) {
                val frameCount = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() ?: 0L
                if (frameCount > 10L) {
                    fps = (frameCount * 1000.0 / durationMs.toDouble()).toFloat()
                }
            }
            if (fps !in 10f..240f && videoTrackIndex >= 0) {
                fps = estimateFpsFromSamples(extractor, videoTrackIndex)
            }
            if (fps !in 10f..240f) {
                fps = 30f
            }

            // Compute exact file size & display name
            var fileSizeBytes = 0L
            var displayName = "video.mp4"
            if (filePathHint != null && File(filePathHint).exists()) {
                val f = File(filePathHint)
                fileSizeBytes = f.length()
                displayName = f.name
            } else {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0) displayName = c.getString(nameIdx) ?: displayName
                        if (sizeIdx >= 0) fileSizeBytes = c.getLong(sizeIdx)
                    }
                }
                if (fileSizeBytes <= 0L) {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        if (afd.length > 0) fileSizeBytes = afd.length
                    }
                }
            }

            if (audioBitrate <= 0 && hasAudio) {
                audioBitrate = 160_000
            }

            // Derive true video bitrate accurately from actual file size so we NEVER bloat file size or misestimate!
            val totalAvgBps = if (durationMs > 500 && fileSizeBytes > 0) {
                ((fileSizeBytes * 8.0) / (durationMs / 1000.0)).toInt()
            } else {
                metaBitrate
            }
            val derivedVideoBps = (totalAvgBps - audioBitrate).coerceAtLeast(500_000)
            if (videoBitrate <= 0) {
                videoBitrate = derivedVideoBps
            } else if (totalAvgBps > 0 && (videoBitrate > totalAvgBps * 1.15 || videoBitrate < derivedVideoBps * 0.65)) {
                // Guard against inflated or stale container metadata bitrate
                videoBitrate = derivedVideoBps
            }

            return VideoInfo(
                uri = uri,
                filePath = filePathHint,
                displayName = displayName,
                durationMs = durationMs,
                width = width.coerceAtLeast(16),
                height = height.coerceAtLeast(16),
                rotation = rotation,
                fps = fps.coerceIn(10f, 240f),
                videoBitrateBps = videoBitrate,
                audioBitrateBps = audioBitrate,
                fileSizeBytes = fileSizeBytes,
                hasAudio = hasAudio,
                videoMime = videoMime
            )
        } finally {
            try { retriever.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun estimateFpsFromSamples(extractor: MediaExtractor, videoTrackIndex: Int): Float {
        return try {
            extractor.selectTrack(videoTrackIndex)
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val ptsList = ArrayList<Long>(36)
            for (i in 0 until 36) {
                val ts = extractor.sampleTime
                if (ts < 0L) break
                ptsList.add(ts)
                if (!extractor.advance()) break
            }
            if (ptsList.size < 4) return 30f
            // Sort PTS so B-frame reordering does not distort frame delta measurement
            ptsList.sort()
            val spanUs = ptsList.last() - ptsList.first()
            if (spanUs <= 0L) return 30f
            (((ptsList.size - 1) * 1_000_000.0) / spanUs.toDouble()).toFloat()
        } catch (_: Exception) {
            30f
        }
    }
}

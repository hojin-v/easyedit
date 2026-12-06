package com.collector.videoeditor.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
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

            var fps = 30f
            var videoBitrate = 0
            var audioBitrate = 0
            var hasAudio = false
            var videoMime = "video/avc"

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoMime = mime
                    if (width == 0 && fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = fmt.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (height == 0 && fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = try {
                            fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                        } catch (_: Exception) {
                            try { fmt.getFloat(MediaFormat.KEY_FRAME_RATE) } catch (_: Exception) { 30f }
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

            // Derive true video bitrate accurately from actual file size so we NEVER bloat file size on export!
            val totalAvgBps = if (durationMs > 500 && fileSizeBytes > 0) {
                ((fileSizeBytes * 8.0) / (durationMs / 1000.0)).toInt()
            } else {
                metaBitrate
            }
            if (videoBitrate <= 0) {
                videoBitrate = (totalAvgBps - audioBitrate).coerceAtLeast(500_000)
            } else if (totalAvgBps > 0 && videoBitrate > totalAvgBps * 1.15) {
                // Guard against inflated container metadata bitrate
                videoBitrate = (totalAvgBps - audioBitrate).coerceAtLeast(500_000)
            }

            return VideoInfo(
                uri = uri,
                filePath = filePathHint,
                displayName = displayName,
                durationMs = durationMs,
                width = width.coerceAtLeast(16),
                height = height.coerceAtLeast(16),
                rotation = rotation,
                fps = fps.coerceIn(10f, 120f),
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
}

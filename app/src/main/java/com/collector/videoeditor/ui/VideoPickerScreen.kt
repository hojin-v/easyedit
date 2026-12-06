package com.collector.videoeditor.ui

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.collector.videoeditor.BuildConfig
import com.collector.videoeditor.service.BackgroundExportState
import com.collector.videoeditor.ui.theme.EditorColors
import com.collector.videoeditor.update.AppReleaseInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class LocalVideoItem(
    val uri: Uri,
    val filePath: String?,
    val name: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val folder: String
)

@Composable
fun VideoPickerScreen(
    hasPermission: Boolean,
    bgExportState: BackgroundExportState,
    availableUpdate: AppReleaseInfo?,
    onCancelBgExport: () -> Unit,
    onCheckUpdate: () -> Unit,
    onOpenUpdateDialog: () -> Unit,
    onRequestPermission: () -> Unit,
    onPickSystemFile: () -> Unit,
    onVideoSelected: (Uri, String?) -> Unit
) {
    val context = LocalContext.current
    var videos by remember { mutableStateOf<List<LocalVideoItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var refreshKey by remember { mutableIntStateOf(0) }

    LaunchedEffect(hasPermission, refreshKey) {
        loading = true
        videos = withContext(Dispatchers.IO) { scanDeviceVideos(context) }
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(EditorColors.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "EasyEdit",
                    color = EditorColors.TextPrimary,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "v${BuildConfig.VERSION_NAME} · 갱신 ${BuildConfig.BUILD_DATE}",
                    color = EditorColors.TextSecondary,
                    fontSize = 12.sp
                )
            }
            IconButton(onClick = {
                if (availableUpdate != null) onOpenUpdateDialog() else onCheckUpdate()
            }) {
                Icon(
                    Icons.Rounded.SystemUpdate,
                    contentDescription = "업데이트 확인",
                    tint = if (availableUpdate != null) EditorColors.KeepGreen else EditorColors.TextSecondary
                )
            }
            IconButton(onClick = { refreshKey++ }) {
                Icon(Icons.Rounded.Refresh, contentDescription = "새로고침", tint = EditorColors.TextPrimary)
            }
        }

        // Live In-App Update Banner when a newer GitHub Release is available!
        if (availableUpdate != null) {
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(EditorColors.KeepGreen.copy(alpha = 0.14f))
                    .clickable { onOpenUpdateDialog() }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "새 버전 v${availableUpdate.versionName} 업데이트 가능",
                        color = EditorColors.KeepGreen,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "갱신일 ${availableUpdate.updatedDateKo} · 탭하여 설치",
                        color = EditorColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
                Text(
                    text = "설치",
                    color = EditorColors.KeepGreen,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // Live Background Export Status Card (visible when user returns to app while exporting!)
        if (bgExportState.isExporting) {
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(EditorColors.CardDark)
                    .padding(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "백그라운드 저장 중 · ${(bgExportState.progress.fraction * 100).toInt()}%",
                        color = EditorColors.OneUiBlue,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "취소",
                        color = EditorColors.DiscardRed,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { onCancelBgExport() }
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "${bgExportState.videoName} · ${bgExportState.progress.framesProcessed}f (${"%.1f".format(bgExportState.progress.elapsedMs / 1000.0)}초)",
                    color = EditorColors.TextSecondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { bgExportState.progress.fraction },
                    color = EditorColors.OneUiBlue,
                    trackColor = EditorColors.CardElevated,
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // Quick Action Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = onPickSystemFile,
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = EditorColors.OneUiBlue),
                modifier = Modifier.weight(1f).height(48.dp)
            ) {
                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("파일에서 선택", fontWeight = FontWeight.SemiBold)
            }
            if (!hasPermission) {
                OutlinedButton(
                    onClick = onRequestPermission,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.height(48.dp)
                ) {
                    Text("권한 허용", color = EditorColors.OneUiBlue)
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        Text(
            text = "기기의 동영상 (${videos.size})",
            color = EditorColors.TextSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
        Spacer(Modifier.height(10.dp))

        if (loading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = EditorColors.OneUiBlue)
            }
        } else if (videos.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Rounded.VideoLibrary,
                        contentDescription = null,
                        tint = EditorColors.TextMuted,
                        modifier = Modifier.size(56.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = if (hasPermission) "동영상을 찾지 못했습니다.\n'파일에서 선택'을 눌러주세요." else "저장소 권한을 허용하면 Download 폴더의\n동영상을 바로 불러옵니다.",
                        color = EditorColors.TextSecondary,
                        fontSize = 14.sp
                    )
                }
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                items(videos, key = { it.uri.toString() + (it.filePath ?: "") }) { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(EditorColors.CardDark)
                            .clickable { onVideoSelected(item.uri, item.filePath) }
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(52.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(EditorColors.OneUiBlueSoft),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.Movie, contentDescription = null, tint = EditorColors.OneUiBlue, modifier = Modifier.size(28.dp))
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.name,
                                color = EditorColors.TextPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(4.dp))
                            val durStr = if (item.durationMs > 0) formatTimeMs(item.durationMs) + " · " else ""
                            Text(
                                text = "${item.folder} · ${durStr}${formatFileSize(item.sizeBytes)}",
                                color = EditorColors.TextSecondary,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun scanDeviceVideos(context: Context): List<LocalVideoItem> {
    val result = ArrayList<LocalVideoItem>()
    val seenPaths = HashSet<String>()

    // 1. Prioritize /sdcard/Download directly so newly copied videos appear instantly!
    try {
        val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (dlDir != null && dlDir.exists() && dlDir.canRead()) {
            dlDir.listFiles()?.filter { f ->
                f.isFile && (f.name.endsWith(".mp4", true) || f.name.endsWith(".mkv", true) || f.name.endsWith(".mov", true))
            }?.sortedByDescending { it.lastModified() }?.forEach { f ->
                seenPaths.add(f.absolutePath)
                result.add(
                    LocalVideoItem(
                        uri = Uri.fromFile(f),
                        filePath = f.absolutePath,
                        name = f.name,
                        durationMs = 0L,
                        sizeBytes = f.length(),
                        folder = "Download"
                    )
                )
            }
        }
    } catch (_: Exception) {}

    // 2. Query MediaStore for all device videos (including edited outputs in Movies/CollectorEditor!)
    try {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATA,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME
        )
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val dataCol = c.getColumnIndex(MediaStore.Video.Media.DATA)
            val bucketCol = c.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)

            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val name = c.getString(nameCol) ?: "video.mp4"
                val dur = c.getLong(durCol)
                val sz = c.getLong(sizeCol)
                val path = if (dataCol >= 0) c.getString(dataCol) else null
                val folder = if (bucketCol >= 0) c.getString(bucketCol) ?: "갤러리" else "갤러리"

                if (path != null && seenPaths.contains(path)) {
                    // Enrich existing Download entry with MediaStore duration
                    val idx = result.indexOfFirst { it.filePath == path }
                    if (idx >= 0) result[idx] = result[idx].copy(durationMs = dur)
                    continue
                }
                if (path != null) seenPaths.add(path)
                result.add(
                    LocalVideoItem(
                        uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                        filePath = path?.takeIf { File(it).canRead() },
                        name = name,
                        durationMs = dur,
                        sizeBytes = sz,
                        folder = folder
                    )
                )
            }
        }
    } catch (_: Exception) {}

    return result
}

fun formatTimeMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) "%.2f GB".format(mb / 1024.0)
    else if (mb >= 1.0) "%.1f MB".format(mb)
    else "%.0f KB".format(bytes / 1024.0)
}

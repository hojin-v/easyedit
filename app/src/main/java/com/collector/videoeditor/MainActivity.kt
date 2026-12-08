package com.collector.videoeditor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.collector.videoeditor.service.ExportJobManager
import com.collector.videoeditor.ui.EditorScreen
import com.collector.videoeditor.ui.EditorViewModel
import com.collector.videoeditor.ui.VideoPickerScreen
import com.collector.videoeditor.ui.theme.CollectorTheme
import com.collector.videoeditor.ui.theme.EditorColors
import com.collector.videoeditor.update.AppReleaseInfo
import com.collector.videoeditor.update.AppUpdater
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {

    private val viewModel: EditorViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        handleIncomingIntent(intent)

        setContent {
            CollectorTheme {
                val state by viewModel.uiState.collectAsState()
                val bgExportState by ExportJobManager.state.collectAsState()
                val scope = rememberCoroutineScope()

                val readPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.READ_MEDIA_VIDEO
                } else {
                    Manifest.permission.READ_EXTERNAL_STORAGE
                }

                fun checkMediaPermission(): Boolean {
                    if (ContextCompat.checkSelfPermission(this, readPerm) == PackageManager.PERMISSION_GRANTED) {
                        return true
                    }
                    // Android 14-16 (API 34+): user selected "Limited access (selected videos)"
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
                    ) {
                        return true
                    }
                    return false
                }

                var hasPermission by remember { mutableStateOf(checkMediaPermission()) }

                val permLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { results ->
                    hasPermission = results[readPerm] == true ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                            results[Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED] == true) ||
                        checkMediaPermission()
                }

                val docPickerLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        try {
                            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        } catch (_: Exception) {}
                        viewModel.loadVideo(uri, null)
                    }
                }

                // In-App GitHub Auto-Update state
                var availableUpdate by remember { mutableStateOf<AppReleaseInfo?>(null) }
                var showUpdateDialog by remember { mutableStateOf(false) }
                var isDownloadingUpdate by remember { mutableStateOf(false) }
                var downloadProgress by remember { mutableFloatStateOf(0f) }
                var downloadedApk by remember { mutableStateOf<File?>(null) }
                var updateError by remember { mutableStateOf<String?>(null) }

                fun triggerUpdateCheck(manual: Boolean) {
                    scope.launch {
                        val rel = AppUpdater.checkForUpdate()
                        if (rel != null) {
                            availableUpdate = rel
                            showUpdateDialog = true
                        } else if (manual) {
                            Toast.makeText(
                                this@MainActivity,
                                "현재 최신 버전입니다 (v${BuildConfig.VERSION_NAME})",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }

                LaunchedEffect(Unit) {
                    val perms = mutableListOf<String>()
                    if (!hasPermission) {
                        perms.add(readPerm)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            perms.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                        }
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        perms.add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    if (perms.isNotEmpty()) {
                        permLauncher.launch(perms.toTypedArray())
                    }
                    // Silent background check against GitHub Releases (hojin-v/easyedit)
                    triggerUpdateCheck(manual = false)
                }

                when {
                    state.isLoadingVideo -> {
                        Box(
                            modifier = Modifier.fillMaxSize().background(EditorColors.Black),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = EditorColors.OneUiBlue)
                        }
                    }

                    state.video != null -> {
                        EditorScreen(
                            state = state,
                            viewModel = viewModel,
                            onBack = { viewModel.closeVideo() }
                        )
                    }

                    else -> {
                        VideoPickerScreen(
                            hasPermission = hasPermission,
                            bgExportState = bgExportState,
                            availableUpdate = availableUpdate,
                            onCancelBgExport = { ExportJobManager.cancelExport(this@MainActivity) },
                            onCheckUpdate = { triggerUpdateCheck(manual = true) },
                            onOpenUpdateDialog = { showUpdateDialog = true },
                            onRequestPermission = {
                                val req = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                    arrayOf(readPerm, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                                } else {
                                    arrayOf(readPerm)
                                }
                                permLauncher.launch(req)
                            },
                            onPickSystemFile = { docPickerLauncher.launch(arrayOf("video/*")) },
                            onVideoSelected = { uri, path -> viewModel.loadVideo(uri, path) }
                        )
                    }
                }

                // In-App GitHub Update Dialog
                val rel = availableUpdate
                if (showUpdateDialog && rel != null) {
                    AlertDialog(
                        onDismissRequest = { if (!isDownloadingUpdate) showUpdateDialog = false },
                        containerColor = EditorColors.CardDark,
                        title = {
                            Text(
                                text = "새 버전 업데이트 (v${rel.versionName})",
                                color = EditorColors.TextPrimary,
                                fontWeight = FontWeight.Bold,
                                fontSize = 17.sp
                            )
                        },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "현재 v${BuildConfig.VERSION_NAME} → 최신 v${rel.versionName}\n갱신일: ${rel.updatedDateKo}",
                                    color = EditorColors.KeepGreen,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = rel.releaseNotes.take(360),
                                    color = EditorColors.TextSecondary,
                                    fontSize = 12.sp
                                )
                                if (isDownloadingUpdate) {
                                    LinearProgressIndicator(
                                        progress = { downloadProgress },
                                        color = EditorColors.OneUiBlue,
                                        trackColor = EditorColors.CardElevated,
                                        modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(4.dp))
                                    )
                                    Text(
                                        text = "APK 다운로드 중... ${(downloadProgress * 100).toInt()}%",
                                        color = EditorColors.OneUiBlue,
                                        fontSize = 12.sp
                                    )
                                }
                                if (updateError != null) {
                                    Text(text = updateError!!, color = EditorColors.DiscardRed, fontSize = 12.sp)
                                }
                            }
                        },
                        confirmButton = {
                            Button(
                                enabled = !isDownloadingUpdate,
                                colors = ButtonDefaults.buttonColors(containerColor = EditorColors.OneUiBlue),
                                onClick = {
                                    val cached = downloadedApk
                                    if (cached != null && cached.exists()) {
                                        val launched = AppUpdater.launchApkInstall(this@MainActivity, cached)
                                        if (!launched) {
                                            Toast.makeText(
                                                this@MainActivity,
                                                "'출처를 알 수 없는 앱 설치'를 허용한 뒤 다시 설치를 눌러주세요.",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                        return@Button
                                    }
                                    scope.launch {
                                        isDownloadingUpdate = true
                                        downloadProgress = 0f
                                        updateError = null
                                        try {
                                            val apk = AppUpdater.downloadApk(this@MainActivity, rel) { p ->
                                                downloadProgress = p
                                            }
                                            downloadedApk = apk
                                            isDownloadingUpdate = false
                                            val launched = AppUpdater.launchApkInstall(this@MainActivity, apk)
                                            if (!launched) {
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    "'출처를 알 수 없는 앱 설치'를 허용한 뒤 '업데이트 설치'를 다시 눌러주세요.",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        } catch (e: Exception) {
                                            isDownloadingUpdate = false
                                            updateError = "다운로드 실패: ${e.message}"
                                        }
                                    }
                                }
                            ) {
                                Text(
                                    text = if (downloadedApk != null) "지금 설치" else "업데이트 설치",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        },
                        dismissButton = {
                            if (!isDownloadingUpdate) {
                                TextButton(onClick = { showUpdateDialog = false }) {
                                    Text("나중에", color = EditorColors.TextSecondary)
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val pathExtra = intent?.getStringExtra("video_path")
        if (!pathExtra.isNullOrBlank() && File(pathExtra).canRead()) {
            viewModel.loadVideo(Uri.fromFile(File(pathExtra)), pathExtra)
            return
        }
        val dataUri = intent?.data
        if (dataUri != null) {
            val filePath = if (dataUri.scheme == "file") dataUri.path else null
            viewModel.loadVideo(dataUri, filePath)
        }
    }
}

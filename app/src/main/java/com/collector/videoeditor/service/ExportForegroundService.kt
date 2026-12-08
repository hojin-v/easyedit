package com.collector.videoeditor.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.collector.videoeditor.MainActivity
import com.collector.videoeditor.R
import com.collector.videoeditor.engine.VideoExporter
import com.collector.videoeditor.model.CropRect
import com.collector.videoeditor.model.ExportConfig
import com.collector.videoeditor.model.ExportProgress
import com.collector.videoeditor.model.ExportResult
import com.collector.videoeditor.model.TimelineSegment
import com.collector.videoeditor.model.VideoInfo
import com.collector.videoeditor.model.WatermarkTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ExportRequest(
    val video: VideoInfo,
    val segments: List<TimelineSegment>,
    val crop: CropRect,
    val watermarks: List<WatermarkTrack>,
    val config: ExportConfig
)

data class BackgroundExportState(
    val isExporting: Boolean = false,
    val videoName: String = "",
    val progress: ExportProgress = ExportProgress(),
    val result: ExportResult? = null,
    val errorMessage: String? = null
)

/**
 * Process-wide export coordinator so background exports survive Activity destruction / app swipe-away,
 * and re-opening the app seamlessly reattaches to live progress or finished results.
 */
object ExportJobManager {
    private val _state = MutableStateFlow(BackgroundExportState())
    val state: StateFlow<BackgroundExportState> = _state.asStateFlow()

    @Volatile
    internal var pendingRequest: ExportRequest? = null

    fun startExport(context: Context, request: ExportRequest) {
        pendingRequest = request
        _state.value = BackgroundExportState(
            isExporting = true,
            videoName = request.video.displayName,
            progress = ExportProgress(0.01f, "백그라운드 저장 준비 중..."),
            result = null,
            errorMessage = null
        )
        val intent = Intent(context, ExportForegroundService::class.java).apply {
            action = ExportForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun cancelExport(context: Context) {
        val intent = Intent(context, ExportForegroundService::class.java).apply {
            action = ExportForegroundService.ACTION_CANCEL
        }
        try {
            context.startService(intent)
        } catch (_: Exception) {}
    }

    fun clearResult() {
        _state.update {
            if (it.isExporting) it else it.copy(result = null, errorMessage = null)
        }
    }

    internal fun updateProgress(progress: ExportProgress) {
        _state.update { it.copy(isExporting = true, progress = progress) }
    }

    internal fun markComplete(result: ExportResult) {
        _state.update {
            it.copy(
                isExporting = false,
                progress = it.progress.copy(fraction = 1f, stageLabel = "저장 완료!"),
                result = result,
                errorMessage = null
            )
        }
    }

    internal fun markError(message: String) {
        _state.update {
            it.copy(isExporting = false, errorMessage = message)
        }
    }
}

class ExportForegroundService : Service() {
    companion object {
        private const val TAG = "ExportForegroundService"
        const val ACTION_START = "com.collector.videoeditor.action.EXPORT_START"
        const val ACTION_CANCEL = "com.collector.videoeditor.action.EXPORT_CANCEL"

        private const val CHANNEL_PROGRESS = "easyedit_export_progress"
        private const val CHANNEL_COMPLETE = "easyedit_export_complete"
        private const val NOTIF_PROGRESS_ID = 4101
        private const val NOTIF_COMPLETE_ID = 4102
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var activeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifUpdateMs = 0L
    private var lastNotifPct = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                Log.i(TAG, "Cancel export requested")
                activeJob?.cancel()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val req = ExportJobManager.pendingRequest
                if (req == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                ExportJobManager.pendingRequest = null
                startForegroundSafe(buildProgressNotification(req.video.displayName, ExportProgress(0.01f, "저장 준비 중...")))
                launchExport(req)
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundSafe(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_PROGRESS_ID, notification)
        }
    }

    private fun launchExport(req: ExportRequest) {
        activeJob?.cancel()
        lastNotifUpdateMs = 0L
        lastNotifPct = -1

        acquireWakeLock()
        activeJob = serviceScope.launch {
            val nm = getSystemService(NotificationManager::class.java)
            try {
                val result = VideoExporter.export(
                    context = applicationContext,
                    video = req.video,
                    segments = req.segments,
                    crop = req.crop,
                    watermarks = req.watermarks,
                    config = req.config
                ) { prog ->
                    ExportJobManager.updateProgress(prog)
                    val now = System.currentTimeMillis()
                    val pct = (prog.fraction * 100f).toInt().coerceIn(0, 100)
                    // Throttle notification updates smoothly (~350ms or any % change) so Android never drops them
                    if (pct != lastNotifPct || now - lastNotifUpdateMs >= 450L) {
                        lastNotifPct = pct
                        lastNotifUpdateMs = now
                        nm.notify(NOTIF_PROGRESS_ID, buildProgressNotification(req.video.displayName, prog))
                    }
                }
                ExportJobManager.markComplete(result)
                nm.notify(NOTIF_COMPLETE_ID, buildCompletionNotification(req.video.displayName, result))
            } catch (_: CancellationException) {
                ExportJobManager.markError("저장이 취소되었습니다.")
                nm.notify(NOTIF_COMPLETE_ID, buildStatusNotification("저장 취소됨", req.video.displayName))
            } catch (e: Exception) {
                Log.e(TAG, "Background export failed", e)
                val msg = "저장 실패: ${e.message ?: "알 수 없는 오류"}"
                ExportJobManager.markError(msg)
                nm.notify(NOTIF_COMPLETE_ID, buildStatusNotification("저장 실패", "${req.video.displayName} · ${e.message ?: ""}"))
            } finally {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val progChan = NotificationChannel(
                CHANNEL_PROGRESS,
                "동영상 저장 진행률",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "백그라운드에서 실행 중인 동영상 저장 진행 상태를 표시합니다."
                setShowBadge(false)
            }
            val doneChan = NotificationChannel(
                CHANNEL_COMPLETE,
                "동영상 저장 완료",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "동영상 저장 완료 또는 취소 알림을 표시합니다."
            }
            nm.createNotificationChannel(progChan)
            nm.createNotificationChannel(doneChan)
        }
    }

    private fun buildProgressNotification(videoName: String, prog: ExportProgress): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 101, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, ExportForegroundService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPi = PendingIntent.getService(
            this, 102, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pct = (prog.fraction * 100f).toInt().coerceIn(0, 100)
        val etaStr = if (prog.fraction in 0.03f..0.98f && prog.elapsedMs > 1500L) {
            val totalEstMs = (prog.elapsedMs / prog.fraction).toLong()
            val remSec = ((totalEstMs - prog.elapsedMs) / 1000L).coerceAtLeast(1L)
            if (remSec >= 60L) " · 남은 약 ${remSec / 60}분 ${remSec % 60}초"
            else " · 남은 약 ${remSec}초"
        } else ""

        val detail = if (prog.framesProcessed > 0) {
            "${prog.framesProcessed}f · ${formatSec(prog.elapsedMs)}$etaStr"
        } else {
            prog.stageLabel
        }

        return NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification_cut)
            .setContentTitle("동영상 저장 중 · $pct%")
            .setContentText("$videoName · $detail")
            .setSubText(prog.stageLabel)
            .setProgress(1000, (prog.fraction * 1000f).toInt().coerceIn(0, 1000), prog.fraction <= 0.01f)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openPi)
            .addAction(0, "취소", cancelPi)
            .build()
    }

    private fun buildCompletionNotification(videoName: String, res: ExportResult): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 103, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val sizeMb = "%.1f MB".format(res.outputSizeBytes / (1024.0 * 1024.0))
        val sec = "%.1f초".format(res.elapsedMs / 1000.0)
        return NotificationCompat.Builder(this, CHANNEL_COMPLETE)
            .setSmallIcon(R.drawable.ic_notification_cut)
            .setContentTitle("동영상 저장 완료! ($sizeMb)")
            .setContentText("$videoName · $sec 소요 · 갤러리에 저장됨")
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()
    }

    private fun buildStatusNotification(title: String, body: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_COMPLETE)
            .setSmallIcon(R.drawable.ic_notification_cut)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .build()
    }

    private fun formatSec(ms: Long): String {
        val s = ms / 1000L
        return if (s >= 60L) "${s / 60}분 ${s % 60}초" else "${s}초"
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EasyCut:BackgroundExport").apply {
                acquire(2 * 60 * 60 * 1000L) // 2h safety cap
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
        wakeLock = null
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timeout reached (type=$fgsType); cancelling active export safely")
        activeJob?.cancel()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseWakeLock()
        serviceScope.cancel()
    }
}

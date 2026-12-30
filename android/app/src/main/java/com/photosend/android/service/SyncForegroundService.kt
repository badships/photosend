package com.photosend.android.service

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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.photosend.android.MainActivity
import com.photosend.android.R
import com.photosend.android.model.AppContainer
import com.photosend.android.model.AppContainerProvider
import com.photosend.android.model.SyncPhase
import com.photosend.android.model.SyncProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground data-sync service keeping active uploads alive while the screen is locked.
 * Immediately updates a low-importance progress notification and stops itself when finished.
 */
class SyncForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queueLock = Any()
    private val requestQueue = SyncRequestQueue()
    private var runnerJob: Job? = null
    private var progressJob: Job? = null
    private var activeTargetId: String? = null
    private var latestStartId: Int = 0

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val initialNotification = buildNotification(
            title = "PhotoSend 正在同步",
            text = "正在准备同步任务...",
            progress = null,
        )
        promoteToForeground(initialNotification)

        val container = (applicationContext as? AppContainerProvider)?.appContainer
        if (container == null) {
            finishAndStop(startId)
            return START_NOT_STICKY
        }

        val request = parseRequest(intent)
        if (request == null) {
            synchronized(queueLock) {
                if (runnerJob == null && requestQueue.isEmpty) {
                    finishAndStop(startId)
                }
            }
            return START_NOT_STICKY
        }

        synchronized(queueLock) {
            latestStartId = startId
            requestQueue.enqueue(request)
            if (runnerJob == null && !requestQueue.isEmpty) {
                startProgressObserver(container)
                runnerJob = serviceScope.launch {
                    drainRequests(container)
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        progressJob?.cancel()
        runnerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun drainRequests(container: AppContainer) {
        var stopId: Int? = null
        while (true) {
            val next = synchronized(queueLock) {
                val polled = requestQueue.pollNext()
                if (polled == null) {
                    progressJob?.cancel()
                    progressJob = null
                    runnerJob = null
                    activeTargetId = null
                    stopId = latestStartId
                }
                polled
            } ?: break

            try {
                when (next) {
                    is SyncRequest.SingleTarget -> {
                        activeTargetId = next.targetId
                        val targetName = container.targetRepository.getTarget(next.targetId)?.name
                        notifyProgress(
                            title = targetName?.let { "正在同步：$it" } ?: "PhotoSend 正在同步",
                            progress = container.syncCoordinator.progress.value[next.targetId],
                        )
                        container.syncCoordinator.syncTarget(next.targetId)
                    }

                    SyncRequest.AllEligible -> {
                        activeTargetId = null
                        val eligibleTargets = container.targetRepository.targets.value
                            .filter { it.dayOneModeCompleted }
                        for (target in eligibleTargets) {
                            activeTargetId = target.id
                            notifyProgress(
                                title = "正在同步：${target.name}",
                                progress = container.syncCoordinator.progress.value[target.id],
                            )
                            container.syncCoordinator.syncTarget(target.id)
                        }
                    }
                }
            } finally {
                synchronized(queueLock) {
                    requestQueue.finishInFlight()
                    activeTargetId = null
                }
            }
        }

        stopId?.let(::finishAndStop)
    }

    private fun startProgressObserver(container: AppContainer) {
        progressJob?.cancel()
        progressJob = serviceScope.launch {
            container.syncCoordinator.progress.collectLatest { progressMap ->
                val currentId = activeTargetId ?: return@collectLatest
                val progress = progressMap[currentId] ?: return@collectLatest
                val targetName = container.targetRepository.targets.value
                    .firstOrNull { it.id == currentId }
                    ?.name
                notifyProgress(
                    title = targetName?.let { "正在同步：$it" } ?: "PhotoSend 正在同步",
                    progress = progress,
                )
            }
        }
    }

    private fun notifyProgress(title: String, progress: SyncProgress?) {
        val text = formatProgressText(progress)
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(title, text, progress))
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: SyncProgress?,
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)

        val showDeterminate = progress != null &&
            progress.totalCount > 0 &&
            progress.phase in setOf(
                SyncPhase.BASELINING,
                SyncPhase.CHECKING,
                SyncPhase.UPLOADING,
                SyncPhase.COMPLETED,
            )

        if (showDeterminate) {
            val percent = (progress.fraction * 100f).toInt().coerceIn(0, 100)
            builder.setProgress(100, percent, false)
        } else {
            builder.setProgress(0, 0, true)
        }

        return builder.build()
    }

    private fun formatProgressText(progress: SyncProgress?): String {
        if (progress == null) return "正在准备同步任务..."
        val phaseLabel = when (progress.phase) {
            SyncPhase.IDLE -> "准备中"
            SyncPhase.PROBING -> "探测接收端连接"
            SyncPhase.SCANNING -> "扫描相册媒体"
            SyncPhase.BASELINING -> "登记首日基线"
            SyncPhase.CHECKING -> "指纹查重中"
            SyncPhase.UPLOADING -> "上传中"
            SyncPhase.COMPLETED -> "同步完成"
            SyncPhase.FAILED -> "同步失败"
        }

        val parts = mutableListOf(phaseLabel)
        if (progress.totalCount > 0) {
            val displayIndex = progress.currentIndex.coerceIn(0, progress.totalCount)
            val percent = (progress.fraction * 100f).toInt().coerceIn(0, 100)
            parts.add("第 $displayIndex/${progress.totalCount} 项 ($percent%)")
        }
        val filename = progress.currentFilename?.takeIf { it.isNotBlank() }
        if (filename != null) {
            parts.add(filename)
        } else if (!progress.message.isNullOrBlank()) {
            parts.add(progress.message)
        }
        return parts.joinToString(" · ")
    }

    private fun promoteToForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun finishAndStop(startId: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "照片同步进度",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "显示前台同步进度，防止锁屏中断传输"
            setShowBadge(false)
            enableVibration(false)
            enableLights(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun parseRequest(intent: Intent?): SyncRequest? {
        return when (intent?.action) {
            ACTION_SYNC_TARGET -> {
                val targetId = intent.getStringExtra(EXTRA_TARGET_ID)?.takeIf { it.isNotBlank() }
                    ?: return null
                SyncRequest.SingleTarget(targetId)
            }

            ACTION_SYNC_ALL -> SyncRequest.AllEligible
            else -> null
        }
    }

    companion object {
        const val CHANNEL_ID = "photosend_sync_progress"
        const val NOTIFICATION_ID = 1001

        private const val ACTION_SYNC_TARGET = "com.badships.photosend.action.SYNC_TARGET"
        private const val ACTION_SYNC_ALL = "com.badships.photosend.action.SYNC_ALL"
        private const val EXTRA_TARGET_ID = "extra_target_id"

        fun startSyncTarget(context: Context, targetId: String) {
            val intent = Intent(context, SyncForegroundService::class.java).apply {
                action = ACTION_SYNC_TARGET
                putExtra(EXTRA_TARGET_ID, targetId)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startSyncAll(context: Context) {
            val intent = Intent(context, SyncForegroundService::class.java).apply {
                action = ACTION_SYNC_ALL
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}

internal sealed interface SyncRequest {
    data class SingleTarget(val targetId: String) : SyncRequest
    data object AllEligible : SyncRequest
}

/**
 * Pure request-queue state guarded by [SyncForegroundService.queueLock].
 * Deduplicates redundant [SyncRequest.AllEligible] requests while one is in-flight or queued.
 */
internal class SyncRequestQueue {
    private val pending = ArrayDeque<SyncRequest>()
    private var inFlight: SyncRequest? = null

    val isEmpty: Boolean
        get() = pending.isEmpty()

    fun enqueue(request: SyncRequest): Boolean {
        if (request == SyncRequest.AllEligible &&
            (inFlight == SyncRequest.AllEligible || pending.contains(SyncRequest.AllEligible))
        ) {
            return false
        }
        pending.addLast(request)
        return true
    }

    fun pollNext(): SyncRequest? {
        val next = pending.removeFirstOrNull() ?: return null
        inFlight = next
        return next
    }

    fun finishInFlight() {
        inFlight = null
    }
}

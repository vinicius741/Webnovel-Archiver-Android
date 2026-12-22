package com.vinicius741.webnovelarchiver.download

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.vinicius741.webnovelarchiver.R
import com.vinicius741.webnovelarchiver.app.appContainer
import com.vinicius741.webnovelarchiver.app.openAppPendingIntent
import com.vinicius741.webnovelarchiver.feature.browser.CloudflareSolveActivity
import com.vinicius741.webnovelarchiver.navigation.AppRoute
import com.vinicius741.webnovelarchiver.notification.AppNotificationCategory
import com.vinicius741.webnovelarchiver.notification.AppNotificationChannels
import com.vinicius741.webnovelarchiver.notification.NotificationThrottle
import com.vinicius741.webnovelarchiver.source.SourceRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

class DownloadForegroundService : Service() {
    private lateinit var engine: DownloadEngine

    // Main-thread state. Engine progress arrives on IO and is posted here, so foreground entry and
    // exit are serialized with onStartCommand: a start racing a "queue drained" stop must still see
    // whether the service is foreground right now, or Android kills the app for a missed startForeground.
    private var foregroundStarted = false
    private var latestStartId = 0
    private var destroyed = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val throttle = NotificationThrottle()
    private var waitingProgress: DownloadProgress? = null
    private val postWaiting = Runnable { waitingProgress?.takeIf { foregroundStarted }?.let(::postProgress) }

    /** False once the verification prompt is known to be gone, so progress need not cancel it again. */
    private var blockedPromptMayShow = true
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        // Uses the process-wide container so this service shares one AppStorage + network with
        // the activity; queue read-modify-writes serialize on the AppStorage monitor.
        // This is the ONE engine that owns the download process loop (ownsProcessLoop defaults to true);
        // the activity's engine is a control/enqueue handle only, so only this instance ever runs the
        // loop and honors the configured parallel-source cap.
        val container = appContainer
        engine = DownloadEngine(container.repository, container.network, container.downloadPacer, time = container.time)
        engine.onProgress = { progress -> mainHandler.post { if (!destroyed) updateNotification(progress) } }
        // Through the main thread like progress, so posting and cancelling the prompt keep their order.
        engine.onSourceBlocked = { _, url -> mainHandler.post { if (!destroyed) showSourceBlockedNotification(url) } }
        engine.onNoticeMarkerMissing = ::showNoticeMarkerMissingNotification
        AppNotificationChannels.ensureCreated(this)
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        engine.close()
        super.onDestroy()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        latestStartId = startId
        when (intent?.action ?: ACTION_START) {
            ACTION_PREPARE -> {
                startForegroundIfNeeded(
                    DownloadProgress(
                        pending = 1,
                        active = 0,
                        completed = 0,
                        failed = 0,
                        cancelled = 0,
                        paused = 0,
                        total = 1,
                        activeTitle = getString(R.string.download_notif_active),
                    ),
                )
            }
            ACTION_START -> {
                startForegroundIfNeeded(engine.currentProgress())
                engine.start()
            }
            ACTION_PAUSE -> {
                startForegroundIfNeeded(engine.currentProgress())
                launchControl { engine.pauseAll() }
            }
            ACTION_RESUME -> {
                startForegroundIfNeeded(engine.currentProgress())
                launchControl { engine.resumeAll() }
            }
            ACTION_STOP -> {
                // The pause must land before teardown: onDestroy cancels serviceScope, so stopping
                // on main here could kill the write and wedge jobs as "downloading" until restart.
                launchControl {
                    try {
                        engine.pauseAll()
                    } finally {
                        mainHandler.post { if (!destroyed) leaveForegroundAndStop(STOP_FOREGROUND_REMOVE) }
                    }
                }
            }
            ACTION_ABORT_PREPARE -> leaveForegroundAndStop(STOP_FOREGROUND_REMOVE)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Queue controls are suspend repository transactions; run them off onStartCommand's main thread. */
    private val launchControl: (suspend () -> Unit) -> Unit = { block ->
        serviceScope.launch {
            runCatching { block() }.onFailure { error ->
                if (error is CancellationException) throw error
                Timber.w(error, "Download queue control failed")
            }
        }
    }

    /**
     * Android 15+ limits data-sync foreground services while the app is in the background. Persist
     * a resumable queue and relinquish foreground state synchronously during the callback's short
     * grace period so the system does not terminate the process with a timeout exception.
     */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        Timber.w("Download foreground service timed out (startId=%s, type=%s)", startId, fgsType)
        DownloadForegroundServiceTimeoutHandler.handle(
            recoverQueue = engine::recoverAfterForegroundServiceTimeout,
            stopForeground = {
                foregroundStarted = false
                stopForeground(STOP_FOREGROUND_REMOVE)
            },
            stopService = { stopSelf() },
            onRecoveryFailure = { error ->
                Timber.e(error, "Failed to persist download queue during foreground-service timeout")
            },
        )
    }

    /**
     * Leaves the foreground and stops, unless a newer start (such as a Resume sent through
     * startForegroundService) is already queued: stopping then would bring the service down
     * before that start's required startForeground call, which Android punishes with a crash.
     */
    private fun leaveForegroundAndStop(notificationBehavior: Int) {
        stopForeground(notificationBehavior)
        foregroundStarted = false
        stopSelf(latestStartId)
    }

    private fun startForegroundIfNeeded(progress: DownloadProgress) {
        if (foregroundStarted) return
        startForeground(NOTIFICATION_ID, buildNotification(progress))
        foregroundStarted = true
        // A new run: nothing left waiting from the last one may show, and its first real progress shows at once.
        mainHandler.removeCallbacks(postWaiting)
        waitingProgress = null
        throttle.reset()
    }

    /** Posts now or when the throttle allows it; a newer update replaces the one waiting. */
    private fun showProgress(progress: DownloadProgress) {
        mainHandler.removeCallbacks(postWaiting)
        val waitMs = throttle.waitMs(progress.urgentKey())
        if (waitMs == 0L) {
            postProgress(progress)
        } else {
            waitingProgress = progress
            mainHandler.postDelayed(postWaiting, waitMs)
        }
    }

    private fun postProgress(progress: DownloadProgress) {
        waitingProgress = null
        throttle.posted(progress.urgentKey())
        if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(progress))
            }
        }
    }

    private fun updateNotification(progress: DownloadProgress) {
        if (!foregroundStarted) {
            startForegroundIfNeeded(progress)
            return
        }

        showProgress(progress)
        // The manual circuit closed and the blocked job(s) were retried or cleared: drop the
        // verification prompt so it cannot outlive the state it describes. The reverse state —
        // circuit open but only pending jobs (after a retry or a restart into persisted circuit
        // state) — never fires the mid-download blocked callback, so re-surface the prompt here.
        when {
            progress.sourceBlocked == 0 && progress.blockedPending == 0 ->
                if (blockedPromptMayShow) {
                    blockedPromptMayShow = false
                    cancelSourceBlockedNotification()
                }
            progress.sourceBlocked == 0 && progress.blockedPending > 0 ->
                progress.blockedPendingUrl?.let(::showSourceBlockedNotification)
        }
        if (progress.unfinished == 0) leaveForegroundAndStop(STOP_FOREGROUND_DETACH)
    }

    /**
     * Tells the user their queue is paused because a source needs one interactive Cloudflare
     * verification. Tapping it opens the in-app solver; success resumes the queue automatically.
     */
    private fun showSourceBlockedNotification(blockedUrl: String) {
        if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val siteName = SourceRegistry.getProvider(blockedUrl)?.name ?: getString(R.string.download_notif_blocked_unknown_site)
        val body = getString(R.string.download_notif_blocked_body, siteName)
        val solveIntent =
            PendingIntent.getActivity(
                this,
                5,
                Intent(this, CloudflareSolveActivity::class.java)
                    .putExtra(CloudflareSolveActivity.EXTRA_URL, blockedUrl),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val notification =
            NotificationCompat
                .Builder(this, AppNotificationCategory.DOWNLOADS.channelId)
                .setSmallIcon(R.drawable.ic_stat_notification)
                .setContentTitle(getString(R.string.download_notif_blocked_title, siteName))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(solveIntent)
                .setAutoCancel(true)
                // The pending-only block state re-posts this on every progress emission (the
                // circuit stays open across rechecks); never alert more than the first time.
                .setOnlyAlertOnce(true)
                .build()
        blockedPromptMayShow = true
        runCatching {
            NotificationManagerCompat.from(this).notify(SOURCE_BLOCKED_NOTIFICATION_ID, notification)
        }.onFailure { Timber.w(it, "Could not post source-blocked notification") }
    }

    private fun buildNotification(progress: DownloadProgress): Notification {
        val openIntent = openAppPendingIntent(1, AppRoute.Queue)
        val pauseIntent =
            PendingIntent.getService(
                this,
                2,
                Intent(this, DownloadForegroundService::class.java).setAction(ACTION_PAUSE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val resumeIntent =
            PendingIntent.getService(
                this,
                3,
                Intent(this, DownloadForegroundService::class.java).setAction(ACTION_RESUME),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val stopIntent =
            PendingIntent.getService(
                this,
                4,
                Intent(this, DownloadForegroundService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        val title =
            getString(
                when {
                    progress.unfinished > 0 -> R.string.download_notif_active
                    progress.isPaused -> R.string.download_notif_paused
                    else -> R.string.download_notif_done
                },
            )
        val body =
            progress.activeTitle
                ?: if (progress.isPaused) {
                    "Paused ${progress.paused}, completed ${progress.completed}, failed ${progress.failed}"
                } else {
                    "Pending ${progress.pending}, active ${progress.active}, completed ${progress.completed}, failed ${progress.failed}"
                }
        val max = progress.total.coerceAtLeast(1)
        val done = (progress.completed + progress.failed + progress.cancelled).coerceAtMost(max)

        return NotificationCompat
            .Builder(this, AppNotificationCategory.DOWNLOADS.channelId)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openIntent)
            .setOngoing(progress.unfinished > 0)
            .setOnlyAlertOnce(true)
            .setProgress(max, done, progress.total == 0)
            .addAction(0, getString(R.string.download_action_pause), pauseIntent)
            .addAction(0, getString(R.string.download_action_resume), resumeIntent)
            .addAction(0, getString(R.string.download_action_stop), stopIntent)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.vinicius741.webnovelarchiver.download.START"
        const val ACTION_PREPARE = "com.vinicius741.webnovelarchiver.download.PREPARE"
        const val ACTION_ABORT_PREPARE = "com.vinicius741.webnovelarchiver.download.ABORT_PREPARE"
        const val ACTION_PAUSE = "com.vinicius741.webnovelarchiver.download.PAUSE"
        const val ACTION_RESUME = "com.vinicius741.webnovelarchiver.download.RESUME"
        const val ACTION_STOP = "com.vinicius741.webnovelarchiver.download.STOP"

        fun start(context: Context) {
            val intent = Intent(context, DownloadForegroundService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Enter the foreground while the user-initiated queue is still being persisted. */
        fun prepare(context: Context) {
            val intent = Intent(context, DownloadForegroundService::class.java).setAction(ACTION_PREPARE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Starts work on a service already foregrounded by [prepare]. */
        fun startPrepared(context: Context) {
            context.startService(Intent(context, DownloadForegroundService::class.java).setAction(ACTION_START))
        }

        fun abortPrepare(context: Context) {
            context.startService(Intent(context, DownloadForegroundService::class.java).setAction(ACTION_ABORT_PREPARE))
        }
    }
}

// Unique across the app: 1002 and 1005 are the TTS player's and narration's foreground notifications,
// and sharing an id let these alerts replace (or cancel) the player's notification.
private const val SOURCE_BLOCKED_NOTIFICATION_ID = 1007
private const val NOTICE_MARKER_MISSING_NOTIFICATION_ID = 1008

/** What the user should see change at once; the chapter counts and titles can wait a moment. */
private fun DownloadProgress.urgentKey(): List<Any> =
    listOf(unfinished == 0, total, failed, cancelled, paused, sourceBlocked, blockedPending)

private fun Context.cancelSourceBlockedNotification() {
    runCatching { NotificationManagerCompat.from(this).cancel(SOURCE_BLOCKED_NOTIFICATION_ID) }
}

/** The source's markup may have changed; tapping opens the sentence list that now does the cleaning. */
private fun Context.showNoticeMarkerMissingNotification(providerId: String) {
    if (
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
        return
    }
    val siteName = SourceRegistry.getById(providerId)?.name ?: getString(R.string.download_notif_blocked_unknown_site)
    val body = getString(R.string.download_notif_marker_missing_body, siteName)
    val notification =
        NotificationCompat
            .Builder(this, AppNotificationCategory.DOWNLOADS.channelId)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(getString(R.string.download_notif_marker_missing_title, siteName))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openAppPendingIntent(6, AppRoute.CleanupRules))
            .setAutoCancel(true)
            .build()
    runCatching {
        NotificationManagerCompat.from(this).notify(NOTICE_MARKER_MISSING_NOTIFICATION_ID, notification)
    }.onFailure { Timber.w(it, "Could not post notice-marker notification") }
}

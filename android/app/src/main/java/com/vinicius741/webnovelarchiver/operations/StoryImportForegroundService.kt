package com.vinicius741.webnovelarchiver.operations

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.vinicius741.webnovelarchiver.R
import com.vinicius741.webnovelarchiver.app.appContainer
import com.vinicius741.webnovelarchiver.app.openAppPendingIntent
import com.vinicius741.webnovelarchiver.domain.model.StoryImport
import com.vinicius741.webnovelarchiver.domain.model.StoryImportPhase
import com.vinicius741.webnovelarchiver.domain.story.StoryImportPlanning
import com.vinicius741.webnovelarchiver.navigation.AppRoute
import com.vinicius741.webnovelarchiver.notification.AppNotificationCategory
import com.vinicius741.webnovelarchiver.notification.AppNotificationChannels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the process alive while an import from Add story runs, so leaving the app during a long
 * chapter-list read does not let the system end it, and shows where the import is (page, chapters,
 * a wait for the source) in its notification. It owns no import state: it renders [StoryImports]
 * and stops once nothing runs or queues.
 */
class StoryImportForegroundService : Service() {
    private var foregroundStarted = false
    private var latestStartId = 0
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        AppNotificationChannels.ensureCreated(this)
        serviceScope.launch {
            appContainer.storyImports.imports.collect { imports ->
                val shown = shownImport(imports)
                when {
                    shown != null -> updateNotification(imports, shown)
                    foregroundStarted -> stopAfterFinish()
                }
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        latestStartId = startId
        val imports = appContainer.storyImports.imports.value
        val shown = shownImport(imports)
        // startForegroundService demands startForeground even on an immediate stop. Android refuses
        // it once the day's data-sync time is spent; the import then goes on without the service.
        val started = runCatching { startForeground(NOTIFICATION_ID, ongoingNotification(imports, shown)) }
        if (started.isFailure) {
            Timber.w(started.exceptionOrNull(), "Story import service could not enter the foreground")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        foregroundStarted = true
        if (shown == null) stopAfterFinish()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Android 15+ caps data-sync services at six hours a day: let the import go on without the service. */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        Timber.w("Story import foreground service timed out (startId=%s, type=%s)", startId, fgsType)
        stopAfterFinish()
    }

    private fun updateNotification(
        imports: List<StoryImport>,
        shown: StoryImport,
    ) {
        if (!foregroundStarted) return
        // Inlined so lint sees the permission guard.
        if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, ongoingNotification(imports, shown)) }
        }
    }

    private fun stopAfterFinish() {
        foregroundStarted = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Only the latest start: a newer queued startForegroundService must reach its startForeground.
        stopSelf(latestStartId)
    }

    companion object {
        private const val NOTIFICATION_ID = 1009
        private const val ONGOING_REQUEST_CODE = 31

        /** The import the notification follows: a running one before a queued one. */
        private fun shownImport(imports: List<StoryImport>): StoryImport? =
            imports.firstOrNull { it.phase in StoryImportPlanning.activePhases }
                ?: imports.firstOrNull { it.phase == StoryImportPhase.QUEUED }

        /**
         * Started from the UI right before an import runs, while the app is in front (Android 12+
         * refuses background foreground-service starts). A refused start does not stop the import:
         * it runs on the process scope either way, only without the keep-alive.
         */
        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, StoryImportForegroundService::class.java))
            }.onFailure { Timber.w(it, "Could not start the story import service") }
        }
    }

    private fun ongoingNotification(
        imports: List<StoryImport>,
        shown: StoryImport?,
    ): Notification {
        val title = shown?.let { "Adding ${it.title ?: it.sourceName + " story"}" } ?: "Adding stories"
        val clock = DateFormat.getTimeInstance(DateFormat.SHORT)
        val lines =
            listOfNotNull(
                shown?.let(StoryImportPlanning::countsLine),
                shown?.let { StoryImportPlanning.statusLine(it) { time -> clock.format(Date(time)) } },
                (imports.size - 1).takeIf { it > 0 }?.let { "$it more in Add story" },
            )
        val text = lines.joinToString("\n")
        val progress = shown?.let(StoryImportPlanning::progress)
        return NotificationCompat
            .Builder(this, AppNotificationCategory.DOWNLOADS.channelId)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(title)
            .setContentText(lines.firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppPendingIntent(ONGOING_REQUEST_CODE, AppRoute.AddStory))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(PROGRESS_MAX, ((progress ?: 0f) * PROGRESS_MAX).toInt(), progress == null)
            .build()
    }
}

private const val PROGRESS_MAX = 100

// Also the request code of the notification's tap, so it stays clear of the app's small fixed codes.
private const val OUTCOME_NOTIFICATION_ID_BASE = 20_000
private const val OUTCOME_NOTIFICATION_ID_MASK = 0xFFFF

/**
 * Tells the user how an import ended while the app is not on screen: added (tap to open the story),
 * or stopped by a source check or a failure (tap to open Add story, where it can be verified or
 * retried).
 */
internal fun Context.postStoryImportOutcome(event: StoryImportEvent) {
    if (
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
        return
    }
    val name = event.import.title ?: "${event.import.sourceName} story"
    // One a story, so two imports ending while away both stay listed and each opens its own story.
    val id = OUTCOME_NOTIFICATION_ID_BASE + (event.import.id.hashCode() and OUTCOME_NOTIFICATION_ID_MASK)
    val (title, text, intent) =
        when (event) {
            is StoryImportEvent.Added ->
                Triple(
                    "Added $name",
                    chapterCount(event.result.story.chapters.size) + ". Tap to open it.",
                    openAppPendingIntent(id, AppRoute.Details(event.import.id)),
                )
            is StoryImportEvent.NeedsVerification ->
                Triple(
                    "${event.import.sourceName} wants a check",
                    "Adding $name stopped. Open Add story to verify and continue where it stopped.",
                    openAppPendingIntent(id, AppRoute.AddStory),
                )
            is StoryImportEvent.Failed ->
                Triple(
                    "Adding $name failed",
                    (event.import.error ?: "The import failed") + ". Open Add story to retry from where it stopped.",
                    openAppPendingIntent(id, AppRoute.AddStory),
                )
        }
    val notification =
        NotificationCompat
            .Builder(this, AppNotificationCategory.DOWNLOADS.channelId)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(intent)
            .setAutoCancel(true)
            .build()
    runCatching { NotificationManagerCompat.from(this).notify(id, notification) }
        .onFailure { Timber.w(it, "Could not post the story import outcome") }
}

private fun chapterCount(count: Int): String = String.format(Locale.US, "%,d %s", count, if (count == 1) "chapter" else "chapters")

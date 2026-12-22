package com.vinicius741.webnovelarchiver.download

import com.vinicius741.webnovelarchiver.domain.download.DownloadJobPhase
import com.vinicius741.webnovelarchiver.domain.download.DownloadJobTransitions
import com.vinicius741.webnovelarchiver.domain.model.DownloadJob
import com.vinicius741.webnovelarchiver.domain.model.DownloadJobStatus
import com.vinicius741.webnovelarchiver.domain.model.SourceDownloadSettings
import com.vinicius741.webnovelarchiver.source.SourceRegistry
import com.vinicius741.webnovelarchiver.source.local.LocalSourceException
import com.vinicius741.webnovelarchiver.source.network.HttpNetworkException
import com.vinicius741.webnovelarchiver.source.network.NetworkOfflineException
import com.vinicius741.webnovelarchiver.source.network.NetworkParseException
import com.vinicius741.webnovelarchiver.source.network.NetworkTimeoutException
import com.vinicius741.webnovelarchiver.source.network.NetworkTransportException
import com.vinicius741.webnovelarchiver.source.network.RateLimitNetworkException
import com.vinicius741.webnovelarchiver.source.network.SourceAccessBlockedException
import kotlin.random.Random

object DownloadScheduler {
    /** Blocked-source recheck interval: a solved challenge resumes the queue, and the recheck costs one queue read. */
    const val BLOCKED_SOURCE_RECHECK_MILLIS = 60_000L

    fun selectEligibleJobs(
        jobs: List<DownloadJob>,
        now: Long,
        maxParallelSources: Int,
        activeCounts: Map<String, Int>,
        nextAllowedAt: Map<String, Long>,
        lastScheduledSource: String?,
        providerNameForJob: (DownloadJob) -> String?,
        blockedSources: Set<String> = emptySet(),
    ): List<DownloadJob> {
        val activeSources = activeCounts.filterValues { it > 0 }.keys
        val availableSourceSlots = maxParallelSources.coerceAtLeast(1) - activeSources.size
        if (availableSourceSlots <= 0) return emptyList()

        val queuedSourceOrder = linkedSetOf<String>()
        val eligibleBySource = linkedMapOf<String, DownloadJob>()
        jobs.forEach { job ->
            val phase = DownloadJobTransitions.phase(job, now)
            if (phase != DownloadJobPhase.Runnable && phase !is DownloadJobPhase.WaitingForRetry) return@forEach
            val source = providerNameForJob(job) ?: return@forEach
            queuedSourceOrder += source
            if (phase != DownloadJobPhase.Runnable) return@forEach
            // Blocked sources keep jobs pending rather than letting each start, hit the open circuit, and fail terminally.
            if (source in activeSources || source in blockedSources || (nextAllowedAt[source] ?: 0L) > now) return@forEach
            eligibleBySource.putIfAbsent(source, job)
        }
        if (eligibleBySource.isEmpty()) return emptyList()

        // Rotate source order after the last scheduled source so busy sources can't starve others; FIFO within each lane.
        val sourceOrder = queuedSourceOrder.toList()
        val cursorIndex = sourceOrder.indexOf(lastScheduledSource)
        val rotatedOrder =
            if (cursorIndex < 0) {
                sourceOrder
            } else {
                sourceOrder.drop(cursorIndex + 1) + sourceOrder.take(cursorIndex + 1)
            }
        return rotatedOrder.filter(eligibleBySource::containsKey).take(availableSourceSlots).map(eligibleBySource::getValue)
    }

    fun nextWakeUpAt(
        jobs: List<DownloadJob>,
        now: Long,
        nextAllowedAt: Map<String, Long>,
        providerNameForJob: (DownloadJob) -> String?,
    ): Long? {
        var next: Long? = null
        jobs.filter { it.status == DownloadJobStatus.Pending.wire }.forEach { job ->
            val retryAt = (DownloadJobTransitions.phase(job, now) as? DownloadJobPhase.WaitingForRetry)?.atMillis
            val providerAt = providerNameForJob(job)?.let { nextAllowedAt[it] }?.takeIf { it > now }
            listOfNotNull(retryAt, providerAt).forEach { candidate ->
                next = minOf(next ?: candidate, candidate)
            }
        }
        return next
    }

    fun settingsFor(
        providerName: String,
        globalSettings: SourceDownloadSettings,
        sourceSettings: Map<String, SourceDownloadSettings>,
    ): SourceDownloadSettings {
        val provider =
            SourceRegistry.getById(providerName)
                ?: SourceRegistry.all().firstOrNull { it.name == providerName }
        val override = provider?.let { sourceSettings[it.id] } ?: sourceSettings[providerName]
        val minDelay = (override?.delay ?: globalSettings.delay).coerceAtLeast(0)
        val maxDelay = override?.delayMax ?: globalSettings.delayMax
        val requestedConcurrency = override?.concurrency ?: globalSettings.concurrency.coerceAtLeast(1)
        val concurrency =
            provider
                ?.maximumDownloadConcurrency
                ?.let { requestedConcurrency.coerceAtMost(it) }
                ?: requestedConcurrency
        return SourceDownloadSettings(
            concurrency = concurrency,
            delay = minDelay,
            delayMax = maxDelay.coerceAtLeast(minDelay),
        )
    }

    fun randomDelayMillis(
        settings: SourceDownloadSettings,
        random: Random = Random.Default,
    ): Long {
        val minDelay = settings.delay.coerceAtLeast(0)
        val maxDelay = settings.delayMax.coerceAtLeast(minDelay)
        if (minDelay == maxDelay) return minDelay

        val exclusiveUpperBound = maxDelay + 1
        return if (exclusiveUpperBound > maxDelay) {
            random.nextLong(minDelay, exclusiveUpperBound)
        } else {
            minDelay + random.nextLong(maxDelay - minDelay)
        }
    }
}

data class ClassifiedDownloadError(
    val message: String,
    val category: String,
    val code: String,
    val retryable: Boolean,
    val retryAfterMillis: Long? = null,
)

object DownloadErrorClassifier {
    private const val RETRY_BASE_DELAY_MS = 3000L
    private const val RETRY_MAX_DELAY_MS = 60000L

    fun classify(error: Throwable): ClassifiedDownloadError {
        // Checked by type first: its message names the user's files, which the text rules below would misread.
        if (error is LocalSourceException) {
            return ClassifiedDownloadError(error.message ?: "Could not read the local file", "local_file", "LOCAL_FILE", false)
        }
        if (error is SourceAccessBlockedException) {
            return ClassifiedDownloadError(
                error.message ?: "Source blocked automated access",
                DownloadJobTransitions.SOURCE_BLOCKED_CATEGORY,
                "SOURCE_BLOCKED",
                false,
            )
        }
        if (error is RateLimitNetworkException) {
            return ClassifiedDownloadError(
                "HTTP ${error.statusCode}",
                "rate_limit",
                error.statusCode.toString(),
                true,
                error.retryAfterMillis,
            )
        }
        if (error is HttpNetworkException) {
            val retryable = error.statusCode in setOf(408, 500, 502, 503, 504)
            return ClassifiedDownloadError("HTTP ${error.statusCode}", "network", error.statusCode.toString(), retryable)
        }
        if (error is NetworkTimeoutException) {
            return ClassifiedDownloadError(error.message ?: "Network timeout", "network", "TIMEOUT", true)
        }
        if (error is NetworkOfflineException) {
            return ClassifiedDownloadError(error.message ?: "Network unavailable", "network", "OFFLINE", true)
        }
        if (error is NetworkTransportException) {
            return ClassifiedDownloadError(error.message ?: "Network error", "network", "NETWORK_ERROR", true)
        }
        if (error is NetworkParseException) {
            return ClassifiedDownloadError(error.message ?: "Content parse failed", "parse", "CONTENT_TOO_SHORT", true)
        }
        val message = error.message ?: "Download failed"
        val lower = message.lowercase()
        val httpCode =
            Regex("HTTP\\s+(\\d+)")
                .find(message)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
        if (httpCode != null) {
            val rateLimit = httpCode == 403 || httpCode == 429
            val retryableHttp = rateLimit || httpCode in setOf(408, 500, 502, 503, 504)
            return ClassifiedDownloadError("HTTP $httpCode", if (rateLimit) "rate_limit" else "network", httpCode.toString(), retryableHttp)
        }
        return when {
            lower.contains("cancel") || error is kotlinx.coroutines.CancellationException ->
                ClassifiedDownloadError("Cancelled", "cancelled", "CANCELLED", false)
            lower.contains("story not found") ->
                ClassifiedDownloadError(message, "missing_story", "STORY_NOT_FOUND", false)
            lower.contains("unsupported source") || lower.contains("no provider") ->
                ClassifiedDownloadError(message, "missing_provider", "NO_PROVIDER", false)
            lower.contains("no url") ->
                ClassifiedDownloadError(message, "invalid_chapter", "NO_CHAPTER_URL", false)
            lower.contains("empty") ||
                lower.contains("too short") ||
                lower.contains("no downloaded chapters") ||
                lower.contains("content not found") ->
                ClassifiedDownloadError(message, "parse", "CONTENT_TOO_SHORT", true)
            lower.contains("network") || lower.contains("timeout") || lower.contains("failed to fetch") || lower.contains("connection") ->
                ClassifiedDownloadError(message, "network", "NETWORK_ERROR", true)
            else ->
                ClassifiedDownloadError(message, "unknown", error::class.java.simpleName.ifBlank { "UNKNOWN" }, false)
        }
    }

    fun shouldAutoRetry(
        job: DownloadJob,
        error: ClassifiedDownloadError,
    ): Boolean = error.retryable && job.retryCount <= job.maxRetries.coerceAtLeast(0)

    fun retryDelayMs(job: DownloadJob): Long {
        val retryAttempt = job.retryCount.coerceAtLeast(1)
        val multiplier = 1L shl (retryAttempt - 1).coerceIn(0, 10)
        return minOf(RETRY_MAX_DELAY_MS, RETRY_BASE_DELAY_MS * multiplier)
    }

    fun retryDelayMs(
        job: DownloadJob,
        error: ClassifiedDownloadError,
    ): Long = maxOf(retryDelayMs(job), error.retryAfterMillis ?: 0L)
}

object DownloadSourceFailurePlanning {
    /**
     * Opening the manual-verification circuit: in-flight jobs fail as `source_blocked` (the solve
     * flow keys off that category) and pending jobs defer to a recheck. Not
     * [DownloadJobStatus.activeWires] — it includes Pending, which would fail the whole queue.
     */
    fun blockSource(
        jobs: List<DownloadJob>,
        providerName: String,
        message: String?,
        recheckAtMillis: Long,
        providerNameForJob: (DownloadJob) -> String?,
    ): List<DownloadJob> =
        jobs.onEach { job ->
            if (providerNameForJob(job) != providerName) return@onEach
            if (!DownloadJobTransitions.failSourceBlocked(job, message)) DownloadJobTransitions.deferUntil(job, recheckAtMillis)
        }

    fun deferPendingJobs(
        jobs: List<DownloadJob>,
        providerName: String,
        retryAt: Long,
        providerNameForJob: (DownloadJob) -> String?,
    ): List<DownloadJob> =
        jobs.onEach { job ->
            if (providerNameForJob(job) == providerName) DownloadJobTransitions.deferUntil(job, retryAt)
        }
}

data class DownloadProgress(
    val pending: Int,
    val active: Int,
    val completed: Int,
    val failed: Int,
    val cancelled: Int,
    val paused: Int,
    val total: Int,
    val activeTitle: String?,
    /** Jobs failed as source_blocked right now; 0 means the manual circuit is closed or cleared. */
    val sourceBlocked: Int = 0,
    /** Pending jobs held by an open manual circuit (no failed jobs left to key the solve flow off). */
    val blockedPending: Int = 0,
    /** A representative chapter URL for the pending-held blocked source; null when none are held. */
    val blockedPendingUrl: String? = null,
) {
    val unfinished: Int
        get() = pending + active

    /** Nothing is running, but paused chapters are still to come, so the queue is not finished. */
    val isPaused: Boolean
        get() = unfinished == 0 && paused > 0
}

package com.vinicius741.webnovelarchiver.domain.story

import com.vinicius741.webnovelarchiver.domain.model.StoryImport
import com.vinicius741.webnovelarchiver.domain.model.StoryImportPhase
import java.util.Locale

/** What the user can do with an import from its card. */
enum class StoryImportAction {
    PAUSE,
    RESUME,
    VERIFY,
    REMOVE,
}

/** Pure rules for imports from Add story: scheduling, recovery after a restart, and their copy. */
object StoryImportPlanning {
    /** How long a budget wait must be before the import shows it as waiting rather than running. */
    const val VISIBLE_WAIT_MILLIS = 5_000L

    /** Saved chapter-list pages older than this are read again: the source may have changed under them. */
    const val SAVED_PAGES_MAX_AGE_MILLIS = 7L * 24L * 60L * 60L * 1_000L

    val activePhases = setOf(StoryImportPhase.RUNNING, StoryImportPhase.WAITING)

    /** Imports that were running when the process ended come back paused: nothing runs them now. */
    fun afterRestart(imports: List<StoryImport>): List<StoryImport> =
        imports.map { import ->
            if (import.phase in activePhases || import.phase == StoryImportPhase.QUEUED) {
                import.copy(phase = StoryImportPhase.PAUSED, message = "Stopped when the app closed", waitUntil = 0L)
            } else {
                import
            }
        }

    /**
     * The queued imports to start now: the oldest of each source that has none running. Imports from
     * one source share its request budget, so running two at once only makes both slower.
     */
    fun toStart(imports: List<StoryImport>): List<StoryImport> {
        val busySources = imports.filter { it.phase in activePhases }.map { it.sourceId }.toSet()
        return imports
            .filter { it.phase == StoryImportPhase.QUEUED && it.sourceId !in busySources }
            .sortedBy { it.createdAt }
            .distinctBy { it.sourceId }
    }

    /** Pages read out of the pages listed, once the source has said how many there are. */
    fun progress(import: StoryImport): Float? =
        import.pageCount.takeIf { it > 1 }?.let { (import.pagesRead.toFloat() / it).coerceIn(0f, 1f) }

    /** "Page 12 of 49 · 300 of 1,224 chapters", or null before the chapter list was reached. */
    fun countsLine(import: StoryImport): String? {
        val parts = mutableListOf<String>()
        if (import.pageCount > 1) parts += "Page ${import.pagesRead} of ${import.pageCount}"
        if (import.chaptersTotal > 0) {
            parts += "${count(import.chaptersFound)} of ${count(import.chaptersTotal)} chapters"
        } else if (import.chaptersFound > 0) {
            parts += "${count(import.chaptersFound)} chapters found"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** The status line under an import; [clock] formats a time of day. */
    fun statusLine(
        import: StoryImport,
        clock: (Long) -> String,
    ): String =
        when (import.phase) {
            StoryImportPhase.QUEUED -> "Waiting for the ${import.sourceName} import before it"
            StoryImportPhase.RUNNING -> import.message.ifBlank { "Starting..." }
            StoryImportPhase.WAITING ->
                "Pausing for ${import.sourceName}'s request limit until ${clock(import.waitUntil)}, so the site does not block this device"
            StoryImportPhase.PAUSED -> import.message.ifBlank { "Paused" }
            StoryImportPhase.NEEDS_VERIFICATION -> "${import.sourceName} wants a check. Verify, and the import continues where it stopped."
            StoryImportPhase.FAILED -> import.error ?: "The import failed"
        }

    fun actions(import: StoryImport): List<StoryImportAction> =
        when (import.phase) {
            StoryImportPhase.QUEUED, StoryImportPhase.RUNNING, StoryImportPhase.WAITING ->
                listOf(StoryImportAction.PAUSE, StoryImportAction.REMOVE)
            StoryImportPhase.PAUSED, StoryImportPhase.FAILED -> listOf(StoryImportAction.RESUME, StoryImportAction.REMOVE)
            StoryImportPhase.NEEDS_VERIFICATION -> listOf(StoryImportAction.VERIFY, StoryImportAction.RESUME, StoryImportAction.REMOVE)
        }

    /** The label of Resume: a failed import is retried, a paused one resumed. */
    fun resumeLabel(import: StoryImport): String =
        when (import.phase) {
            StoryImportPhase.FAILED, StoryImportPhase.NEEDS_VERIFICATION -> "Retry"
            else -> "Resume"
        }

    /** True when the saved pages of an import updated at [updatedAt] are too old to trust at [now]. */
    fun savedPagesExpired(
        updatedAt: Long,
        now: Long,
    ): Boolean = now - updatedAt > SAVED_PAGES_MAX_AGE_MILLIS

    private fun count(value: Int): String = String.format(Locale.US, "%,d", value)
}

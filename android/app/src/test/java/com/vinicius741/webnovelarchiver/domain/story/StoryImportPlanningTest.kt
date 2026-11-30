package com.vinicius741.webnovelarchiver.domain.story

import com.vinicius741.webnovelarchiver.domain.model.StoryImport
import com.vinicius741.webnovelarchiver.domain.model.StoryImportPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoryImportPlanningTest {
    private fun import(
        id: String,
        phase: StoryImportPhase,
        source: String = "ranobes",
        createdAt: Long = 0L,
    ) = StoryImport(id = id, url = "https://x/$id", sourceId = source, sourceName = "Ranobes", phase = phase, createdAt = createdAt)

    @Test
    fun oneImportRunsPerSourceAndTheOldestQueuedGoesFirst() {
        val imports =
            listOf(
                import("a", StoryImportPhase.QUEUED, createdAt = 2),
                import("b", StoryImportPhase.QUEUED, createdAt = 1),
                import("c", StoryImportPhase.QUEUED, source = "royalroad", createdAt = 3),
                import("d", StoryImportPhase.WAITING, source = "scribblehub"),
                import("e", StoryImportPhase.QUEUED, source = "scribblehub"),
                import("f", StoryImportPhase.PAUSED, source = "ao3"),
            )
        assertEquals(listOf("b", "c"), StoryImportPlanning.toStart(imports).map { it.id })
    }

    @Test
    fun importsStoppedByTheAppClosingComeBackPausedAndTheRestAsTheyWere() {
        val restored =
            StoryImportPlanning.afterRestart(
                listOf(
                    import("a", StoryImportPhase.RUNNING),
                    import("b", StoryImportPhase.WAITING).copy(waitUntil = 99L),
                    import("c", StoryImportPhase.QUEUED),
                    import("d", StoryImportPhase.NEEDS_VERIFICATION),
                    import("e", StoryImportPhase.FAILED),
                ),
            )
        assertEquals(
            listOf(
                StoryImportPhase.PAUSED,
                StoryImportPhase.PAUSED,
                StoryImportPhase.PAUSED,
                StoryImportPhase.NEEDS_VERIFICATION,
                StoryImportPhase.FAILED,
            ),
            restored.map { it.phase },
        )
        assertEquals(0L, restored[1].waitUntil)
    }

    @Test
    fun countsAndProgressFollowThePagesAndChapters() {
        val running = import("a", StoryImportPhase.RUNNING)
        assertNull(StoryImportPlanning.countsLine(running))
        assertNull(StoryImportPlanning.progress(running))

        val reading = running.copy(pagesRead = 12, pageCount = 49, chaptersFound = 300, chaptersTotal = 1224)
        assertEquals("Page 12 of 49 · 300 of 1,224 chapters", StoryImportPlanning.countsLine(reading))
        assertEquals(12f / 49f, StoryImportPlanning.progress(reading)!!, 0.0001f)

        assertNull("a one-page list has no page progress", StoryImportPlanning.progress(reading.copy(pagesRead = 1, pageCount = 1)))
    }

    @Test
    fun theStatusSaysWhenAWaitEndsAndWhatAStoppedImportNeeds() {
        val waiting = import("a", StoryImportPhase.WAITING).copy(waitUntil = 5L)
        assertTrue(StoryImportPlanning.statusLine(waiting) { "14:32" }.contains("until 14:32"))

        val blocked = import("a", StoryImportPhase.NEEDS_VERIFICATION)
        assertEquals(
            listOf(StoryImportAction.VERIFY, StoryImportAction.RESUME, StoryImportAction.REMOVE),
            StoryImportPlanning.actions(blocked),
        )
        assertEquals("Retry", StoryImportPlanning.resumeLabel(blocked))
        assertEquals(listOf(StoryImportAction.PAUSE, StoryImportAction.REMOVE), StoryImportPlanning.actions(waiting))
        assertEquals("Resume", StoryImportPlanning.resumeLabel(import("a", StoryImportPhase.PAUSED)))
        assertEquals("Timeout", StoryImportPlanning.statusLine(import("a", StoryImportPhase.FAILED).copy(error = "Timeout")) { "" })
    }

    @Test
    fun savedPagesExpireAfterAWeek() {
        assertFalse(StoryImportPlanning.savedPagesExpired(updatedAt = 0L, now = StoryImportPlanning.SAVED_PAGES_MAX_AGE_MILLIS))
        assertTrue(StoryImportPlanning.savedPagesExpired(updatedAt = 0L, now = StoryImportPlanning.SAVED_PAGES_MAX_AGE_MILLIS + 1))
    }
}

package com.vinicius741.webnovelarchiver.data.repository

import com.vinicius741.webnovelarchiver.domain.model.Chapter
import com.vinicius741.webnovelarchiver.domain.model.DownloadStatus
import com.vinicius741.webnovelarchiver.domain.model.Story
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StoryMutationsTest {
    @Test
    fun epubCompletionAppliedAfterBookmarkPreservesBothConcurrentChanges() {
        val operationSnapshot = story()
        val afterBookmark = StoryMutations.toggleBookmark(operationSnapshot, "c2")!!

        // EPUB generation started with operationSnapshot, but commits its semantic result to the
        // latest persisted value after the bookmark transaction wins the race.
        val committed = StoryMutations.markEpubGenerated(afterBookmark, listOf("epubs/s/book.epub"))

        assertEquals("c2", committed.lastReadChapterId)
        assertEquals(listOf("epubs/s/book.epub"), committed.epubPaths)
        assertFalse(committed.epubStale!!)
    }

    @Test
    fun cleanupCompletionAppliedAfterDownloadPreservesDownloadedChapter() {
        val operationSnapshot = story().copy(epubStale = false)
        val afterDownload =
            StoryMutations.markChapterDownloaded(
                latest = operationSnapshot,
                chapterId = "c2",
                path = "novels/s/c2.html",
                completedAt = 200L,
            )!!

        val committed = StoryMutations.markCleanupApplied(afterDownload)

        val c2 = committed.chapters.single { it.id == "c2" }
        assertTrue(c2.downloaded)
        assertEquals("novels/s/c2.html", c2.filePath)
        assertEquals(200L, c2.downloadedAt)
        assertEquals(2, committed.downloadedChapters)
        assertEquals(DownloadStatus.completed, committed.status)
        assertTrue(committed.epubStale!!)
    }

    @Test
    fun bookmarkAppliedToLatestSyncResultPreservesSyncMetadataAndChapters() {
        val operationSnapshot = story()
        val synced =
            operationSnapshot.copy(
                title = "Title refreshed by sync",
                chapters =
                    (operationSnapshot.chapters + Chapter(id = "c3", title = "Three"))
                        .toMutableList(),
                totalChapters = 3,
                lastChapterSyncAt = 500L,
            )

        val committed = StoryMutations.toggleBookmark(synced, "c2")!!

        assertEquals("c2", committed.lastReadChapterId)
        assertEquals("Title refreshed by sync", committed.title)
        assertEquals(listOf("c1", "c2", "c3"), committed.chapters.map { it.id })
        assertEquals(500L, committed.lastChapterSyncAt)
    }

    @Test
    fun observableSnapshotDoesNotShareMutableCollections() {
        val persisted = story().copy(tags = mutableListOf("fantasy"))

        val published = StoryMutations.snapshot(persisted)
        persisted.chapters.first().title = "mutated"
        persisted.tags!!.add("new")

        assertNotSame(persisted.chapters, published.chapters)
        assertEquals("One", published.chapters.first().title)
        assertEquals(listOf("fantasy"), published.tags)
    }

    @Test
    fun concurrentSemanticTransactionsPreserveEpubBookmarkCleanupAndDownloadChanges() {
        val epubStore = FakeStoryStore(story())

        runConcurrently(
            { epubStore.update { StoryMutations.toggleBookmark(it, "c2")!! } },
            { epubStore.update { StoryMutations.markEpubGenerated(it, listOf("epubs/s/book.epub")) } },
        )
        val epubCommitted = epubStore.snapshot()
        assertEquals("c2", epubCommitted.lastReadChapterId)
        assertEquals(listOf("epubs/s/book.epub"), epubCommitted.epubPaths)
        assertFalse(epubCommitted.epubStale!!)

        val cleanupStore = FakeStoryStore(story().copy(epubStale = false))
        runConcurrently(
            {
                cleanupStore.update {
                    StoryMutations.markChapterDownloaded(it, "c2", "novels/s/c2.html", 300L)!!
                }
            },
            { cleanupStore.update(StoryMutations::markCleanupApplied) },
        )
        val cleanupCommitted = cleanupStore.snapshot()
        assertTrue(cleanupCommitted.chapters.single { it.id == "c2" }.downloaded)
        assertEquals(2, cleanupCommitted.downloadedChapters)
        assertTrue(cleanupCommitted.epubStale!!)
    }

    private fun runConcurrently(vararg operations: () -> Unit) {
        val ready = CountDownLatch(operations.size)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(operations.size)
        try {
            val futures =
                operations.map { operation ->
                    executor.submit {
                        ready.countDown()
                        check(start.await(5, TimeUnit.SECONDS))
                        operation()
                    }
                }
            check(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    private class FakeStoryStore(
        initial: Story,
    ) {
        private var current = initial

        @Synchronized
        fun update(block: (Story) -> Story) {
            current = block(current)
        }

        @Synchronized
        fun snapshot(): Story = StoryMutations.snapshot(current)
    }

    @Test
    fun setAiDescriptionStoresTextAndSwitchesDisplayToIt() {
        val latest = story().copy(description = "original", aiDescription = "old ai", showAiDescription = false)

        val committed = StoryMutations.setAiDescription(latest, "fresh synopsis")

        assertEquals("fresh synopsis", committed.aiDescription)
        assertEquals("original", committed.description)
        assertTrue(committed.showAiDescription)
    }

    @Test
    fun setShowAiDescriptionTogglesOnlyWhenAnAiDescriptionExists() {
        val withAi = story().copy(aiDescription = "ai", showAiDescription = true)

        assertEquals(false, StoryMutations.setShowAiDescription(withAi, false)?.showAiDescription)
        assertNull(StoryMutations.setShowAiDescription(story(), true))
    }

    @Test
    fun setAiCoverPathSwitchesDisplayToTheGeneratedCover() {
        val latest = story().copy(coverUrl = "https://example/cover.jpg")

        val committed = StoryMutations.setAiCoverPath(latest, "covers/s.png")

        assertEquals("covers/s.png", committed.aiCoverPath)
        assertEquals("https://example/cover.jpg", committed.coverUrl)
        assertTrue(committed.showAiCover)
    }

    @Test
    fun setShowAiCoverTogglesOnlyWhenAnAiCoverExists() {
        val withCover = story().copy(aiCoverPath = "covers/s.png", showAiCover = true)

        assertEquals(false, StoryMutations.setShowAiCover(withCover, false)?.showAiCover)
        assertNull(StoryMutations.setShowAiCover(story(), true))
    }

    @Test
    fun clearAiCoverDropsTheRecordAndResetsThePreference() {
        val latest = story().copy(coverUrl = "https://example/cover.jpg", aiCoverPath = "covers/s.png", showAiCover = true)

        val committed = StoryMutations.clearAiCover(latest)

        assertNull(committed.aiCoverPath)
        assertFalse(committed.showAiCover)
        assertEquals("https://example/cover.jpg", committed.coverUrl)
    }

    @Test
    fun renameKeepsTheTypedTitleAndMarksAnEpubStale() {
        val renamed = StoryMutations.rename(story().copy(epubPath = "epubs/s/book.epub", epubStale = false), "Real Title")

        assertEquals("Real Title", renamed.title)
        assertEquals("Real Title", renamed.customTitle)
        assertTrue(renamed.epubStale!!)
        assertEquals(false, StoryMutations.rename(story().copy(epubStale = false), "Real Title").epubStale)
    }

    private fun story(): Story =
        Story(
            id = "s",
            title = "Story",
            totalChapters = 2,
            downloadedChapters = 1,
            chapters =
                mutableListOf(
                    Chapter(id = "c1", title = "One", downloaded = true, filePath = "novels/s/c1.html"),
                    Chapter(id = "c2", title = "Two"),
                ),
            epubStale = true,
            pendingNewChapterIds = mutableListOf("c2"),
        )
}

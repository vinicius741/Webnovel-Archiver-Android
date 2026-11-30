package com.vinicius741.webnovelarchiver.operations

import com.vinicius741.webnovelarchiver.data.storage.StoryImportStore
import com.vinicius741.webnovelarchiver.domain.model.ChapterInfo
import com.vinicius741.webnovelarchiver.domain.model.NovelMetadata
import com.vinicius741.webnovelarchiver.domain.model.SavedChapterListPage
import com.vinicius741.webnovelarchiver.domain.model.Story
import com.vinicius741.webnovelarchiver.domain.model.StoryImportPhase
import com.vinicius741.webnovelarchiver.domain.story.StoryImportPlanning
import com.vinicius741.webnovelarchiver.source.ChapterListCheckpoint
import com.vinicius741.webnovelarchiver.source.network.SourceAccessBlockedException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoryImportsTest {
    @get:Rule val folder = TemporaryFolder()

    /** A four-page chapter list whose pages arrive only when the test sends them (or a failure). */
    private class Source {
        val pages = Channel<Result<Unit>>(Channel.UNLIMITED)
        val fetched = mutableListOf<Int>()
        var runs = 0

        suspend fun run(progress: (String) -> Unit): ManualStorySyncResult {
            runs += 1
            val checkpoint = requireNotNull(ChapterListCheckpoint.current())
            checkpoint.metadata(NovelMetadata(title = "The Lorem Fox"))
            for (page in 1..PAGES) {
                if (checkpoint.saved(page) == null) {
                    progress("Fetching chapter list page $page of $PAGES")
                    fetched += page
                    pages.receive().getOrThrow()
                    checkpoint.save(SavedChapterListPage(page, PAGES, PAGES * PER_PAGE, chapters(page)))
                }
                checkpoint.pages(page, PAGES, page * PER_PAGE, PAGES * PER_PAGE)
            }
            val story = Story(id = STORY_ID, title = "The Lorem Fox", chapters = MutableList(PAGES * PER_PAGE) { index -> chapter(index) })
            return ManualStorySyncResult(story, SyncDownloadPlan(SyncDownloadAction.NONE, emptyList(), emptyList()))
        }

        private fun chapters(page: Int) = List(PER_PAGE) { ChapterInfo(id = "c$page-$it", title = "Chapter", url = "https://x/$page/$it") }

        private fun chapter(index: Int) =
            com.vinicius741.webnovelarchiver.domain.model
                .Chapter(id = "c$index", title = "Chapter", url = "u$index")
    }

    private fun TestScope.imports(
        source: Source,
        store: StoryImportStore = StoryImportStore(folder.root),
        away: MutableList<StoryImportEvent> = mutableListOf(),
        now: () -> Long = { testScheduler.currentTime },
    ) = StoryImports(
        scope = backgroundScope,
        store = store,
        run = { _, _, _, progress -> source.run(progress) },
        resolve = { url -> StoryImportTarget(STORY_ID, url, "ranobes", "Ranobes") },
        nowMillis = now,
        onAway = { away += it },
    ).apply { appVisible = true }

    private fun testRun(block: suspend TestScope.() -> Unit) = runTest(UnconfinedTestDispatcher(), testBody = block)

    @Test
    fun anImportShowsItsPagesAndChaptersAndEndsAdded() =
        testRun {
            val source = Source()
            val imports = imports(source)
            val events = mutableListOf<StoryImportEvent>()
            backgroundScope.launch { imports.events.toList(events) }

            imports.start("https://ranobes.net/novels/1-fox.html", tabId = "t")
            source.pages.send(Result.success(Unit))
            source.pages.send(Result.success(Unit))

            val running = imports.imports.value.single()
            assertEquals(StoryImportPhase.RUNNING, running.phase)
            assertEquals("The Lorem Fox", running.title)
            assertEquals(2, running.pagesRead)
            assertEquals(4, running.pageCount)
            assertEquals(50, running.chaptersFound)
            assertEquals(100, running.chaptersTotal)
            assertEquals("Fetching chapter list page 3 of 4", running.message)

            repeat(2) { source.pages.send(Result.success(Unit)) }
            advanceUntilIdle()

            assertTrue(imports.imports.value.isEmpty())
            val added = events.single() as StoryImportEvent.Added
            assertEquals("t", added.import.tabId)
            assertTrue("the saved pages go once the story is added", StoryImportStore(folder.root).loadPages(STORY_ID).isEmpty())
        }

    @Test
    fun pausingKeepsThePagesReadAndResumingReadsOnlyTheRest() =
        testRun {
            val source = Source()
            val imports = imports(source)
            imports.start("https://ranobes.net/novels/1-fox.html", tabId = null)
            source.pages.send(Result.success(Unit))
            source.pages.send(Result.success(Unit))

            imports.pause(STORY_ID)
            val paused = imports.imports.value.single()
            assertEquals(StoryImportPhase.PAUSED, paused.phase)
            assertEquals(2, paused.pagesRead)

            imports.resume(STORY_ID)
            repeat(2) { source.pages.send(Result.success(Unit)) }
            advanceUntilIdle()

            assertEquals(listOf(1, 2, 3, 3, 4), source.fetched)
            assertTrue(imports.imports.value.isEmpty())
        }

    @Test
    fun aSourceCheckStopsTheImportForVerificationAndRetryCarriesOn() =
        testRun {
            val source = Source()
            val imports = imports(source)
            val events = mutableListOf<StoryImportEvent>()
            backgroundScope.launch { imports.events.toList(events) }
            imports.start("https://ranobes.net/novels/1-fox.html", tabId = null)
            source.pages.send(Result.success(Unit))
            source.pages.send(Result.failure(SourceAccessBlockedException("https://ranobes.net/chapters/1/page/2/")))

            val blocked = imports.imports.value.single()
            assertEquals(StoryImportPhase.NEEDS_VERIFICATION, blocked.phase)
            assertEquals(1, blocked.pagesRead)
            assertTrue(events.single() is StoryImportEvent.NeedsVerification)

            imports.resume(STORY_ID)
            repeat(3) { source.pages.send(Result.success(Unit)) }
            advanceUntilIdle()
            assertEquals(listOf(1, 2, 2, 3, 4), source.fetched)
            assertTrue(imports.imports.value.isEmpty())
        }

    @Test
    fun anImportRunningWhenTheAppClosedComesBackPausedWithItsPages() =
        testRun {
            val store = StoryImportStore(folder.root)
            val first = imports(Source(), store)
            val source = Source()
            first.start("https://ranobes.net/novels/1-fox.html", tabId = null)

            // A second process reads what the first saved.
            val restarted = imports(source, store)
            restarted.load()
            val restored = restarted.imports.value.single()
            assertEquals(StoryImportPhase.PAUSED, restored.phase)

            restarted.start("https://ranobes.net/novels/1-fox.html", tabId = null)
            assertEquals(
                "starting it again resumes it",
                StoryImportPhase.RUNNING,
                restarted.imports.value
                    .single()
                    .phase,
            )
        }

    @Test
    fun removingForgetsTheImportAndItsPages() =
        testRun {
            val source = Source()
            val store = StoryImportStore(folder.root)
            val imports = imports(source, store)
            imports.start("https://ranobes.net/novels/1-fox.html", tabId = null)
            source.pages.send(Result.success(Unit))
            assertEquals(1, store.loadPages(STORY_ID).size)

            imports.remove(STORY_ID)
            advanceUntilIdle()
            assertTrue(imports.imports.value.isEmpty())
            assertTrue(store.loadPages(STORY_ID).isEmpty())
            assertNull(store.loadImports().firstOrNull())
        }

    @Test
    fun anImportEndingWhileAwayIsNotifiedAndShownOnReturn() =
        testRun {
            val source = Source()
            val away = mutableListOf<StoryImportEvent>()
            val imports = imports(source, away = away)
            val events = mutableListOf<StoryImportEvent>()
            backgroundScope.launch { imports.events.toList(events) }
            imports.start("https://ranobes.net/novels/1-fox.html", tabId = null)
            imports.appVisible = false
            repeat(4) { source.pages.send(Result.success(Unit)) }
            advanceUntilIdle()

            assertTrue(away.single() is StoryImportEvent.Added)
            assertTrue("nothing reaches a screen that is not there", events.isEmpty())
            imports.appVisible = true
            assertTrue(events.single() is StoryImportEvent.Added)
        }

    @Test
    fun startingBeforeTheSavedImportsAreReadKeepsThem() =
        testRun {
            val store = StoryImportStore(folder.root)
            val first = imports(Source(), store)
            first.start("https://ranobes.net/novels/1-fox.html", tabId = null)
            first.pause(STORY_ID)

            val other =
                StoryImports(
                    scope = backgroundScope,
                    store = store,
                    run = { _, _, _, progress -> Source().run(progress) },
                    resolve = { url -> StoryImportTarget("royalroad_2", url, "royalroad", "Royal Road") },
                )
            // No load() first: start() reads the saved imports itself.
            other.start("https://www.royalroad.com/fiction/2", tabId = null)
            assertEquals(setOf(STORY_ID, "royalroad_2"), store.loadImports().map { it.id }.toSet())
        }

    @Test
    fun pagesSavedMoreThanAWeekAgoAreReadAgain() =
        testRun {
            // Not 0: a saved-at time of 0 means no page is saved.
            var now = 1L
            val source = Source()
            val imports = imports(source, now = { now })
            imports.start("https://ranobes.net/novels/1-fox.html", tabId = null)
            source.pages.send(Result.success(Unit))
            imports.pause(STORY_ID)

            now += StoryImportPlanning.SAVED_PAGES_MAX_AGE_MILLIS + 1
            imports.resume(STORY_ID)
            repeat(4) { source.pages.send(Result.success(Unit)) }
            advanceUntilIdle()
            assertEquals(listOf(1, 2, 1, 2, 3, 4), source.fetched)
        }

    private companion object {
        const val STORY_ID = "ranobes_1"
        const val PAGES = 4
        const val PER_PAGE = 25
    }
}

package com.vinicius741.webnovelarchiver.feature.reader

import com.vinicius741.webnovelarchiver.domain.model.Chapter
import com.vinicius741.webnovelarchiver.domain.model.DisplayPreferences
import com.vinicius741.webnovelarchiver.domain.model.RegexCleanupRule
import com.vinicius741.webnovelarchiver.domain.model.Story
import com.vinicius741.webnovelarchiver.domain.model.TtsSession
import com.vinicius741.webnovelarchiver.domain.model.TtsSettings
import com.vinicius741.webnovelarchiver.feature.reader.ReaderContentRenderer.ReaderDocumentColors
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderDocumentPreparerTest {
    @Test
    fun reopeningReusesIllustrationsAndNarrationButRefreshesDisplayAndChecksContentAndRules() =
        runTest {
            val chapter = Chapter(id = "chapter", title = "First")
            val story = Story(id = "story", chapters = mutableListOf(chapter))
            val payload = "AAAA".repeat(10000)
            var reads = 0
            var stamp: String? = "first"
            var rules = emptyList<RegexCleanupRule>()
            var dark = false
            val source =
                object : ReaderDocumentSource by FakeReaderDocumentSource(story) {
                    override fun chapterStamp(chapter: Chapter) = stamp

                    override fun regexRules() = rules

                    override fun displayPreferences() = DisplayPreferences(readerDark = dark)

                    override suspend fun chapterHtml(chapter: Chapter): String? {
                        reads++
                        return stamp?.let { "<img src='data:image/png;base64,$payload'><p>$it text.</p>" }
                    }
                }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val preparer = ReaderDocumentPreparer(source, dispatcher, dispatcher)
            val palette = ReaderDocumentPalette(ReaderDocumentColors("white", "black"), ReaderDocumentColors("black", "white"))

            suspend fun open() = (preparer.prepare(story.id, chapter.id, palette) as ReaderPreparation.Ready).document

            val initial = open()
            dark = true
            val reopened = open()
            assertEquals(1, reads)
            assertSame(initial.annotated, reopened.annotated)
            assertSame(initial.images, reopened.images)
            assertEquals(palette.forcedDark, reopened.colors)
            assertFalse(reopened.webViewHtml.contains(payload))
            val url = Jsoup.parse(reopened.webViewHtml).select("img").attr("src")
            assertEquals(
                30000,
                reopened.images
                    .getValue(url)
                    .bytes.size,
            )
            stamp = "updated"
            assertEquals("updated text.", open().formattedText.trim())
            rules = listOf(RegexCleanupRule(pattern = "updated"))
            open()
            assertEquals(3, reads)
            stamp = null
            assertTrue(open().images.isEmpty())
        }

    @Test
    fun preparesSanitizedAnnotatedCopyAndWebViewPayloadThroughInjectedDispatchers() =
        runTest {
            val chapter = Chapter(id = "chapter-1", title = "First", content = "<p>Hello world.</p><script>bad()</script>")
            val story = Story(id = "story-1", title = "Story", chapters = mutableListOf(chapter))
            val dispatcher = StandardTestDispatcher(testScheduler)
            val preparer =
                ReaderDocumentPreparer(
                    source = FakeReaderDocumentSource(story),
                    ioDispatcher = dispatcher,
                    computationDispatcher = dispatcher,
                )

            val preparation =
                preparer.prepare(
                    story.id,
                    chapter.id,
                    ReaderDocumentPalette(
                        normal = ReaderDocumentColors("#FFFFFF", "#000000"),
                        forcedDark = ReaderDocumentColors("#121212", "#E6E6E6"),
                    ),
                )
            val document = (preparation as? ReaderPreparation.Ready)?.document ?: error("Expected ready document")

            assertEquals(0, document.chapterIndex)
            assertEquals("Hello world.", document.formattedText.trim())
            assertEquals(listOf("Hello world."), document.annotated.chunks)
            assertFalse(document.annotated.annotatedHtml.contains("<script"))
            assertTrue(document.webViewHtml.contains("data-tts-group"))
            assertTrue(document.webViewHtml.contains("#121212"))
        }

    @Test
    fun preservesBreakSeparatedForumParagraphsFromExistingDownloads() =
        runTest {
            val content =
                "Header line one<br>Header line two<br><br>" +
                    "First prose paragraph.<br><br>Second prose paragraph."
            val chapter = Chapter(id = "chapter-1", title = "First", content = content)
            val story = Story(id = "story-1", title = "Story", chapters = mutableListOf(chapter))
            val dispatcher = StandardTestDispatcher(testScheduler)
            val preparer =
                ReaderDocumentPreparer(
                    source = FakeReaderDocumentSource(story),
                    ioDispatcher = dispatcher,
                    computationDispatcher = dispatcher,
                )

            val preparation =
                preparer.prepare(
                    story.id,
                    chapter.id,
                    ReaderDocumentPalette(
                        normal = ReaderDocumentColors("#FFFFFF", "#000000"),
                        forcedDark = ReaderDocumentColors("#121212", "#E6E6E6"),
                    ),
                )
            val document = (preparation as? ReaderPreparation.Ready)?.document ?: error("Expected ready document")
            val paragraphs = Jsoup.parse(document.webViewHtml).select("body > p")

            assertEquals(3, paragraphs.size)
            assertEquals(1, paragraphs[0].select("br").size)
            assertTrue(paragraphs[1].text().contains("First prose paragraph"))
            assertTrue(paragraphs[2].text().contains("Second prose paragraph"))
        }

    @Test
    fun unknownStoryOrChapterReportsMissingInsteadOfNull() =
        runTest {
            val chapter = Chapter(id = "chapter-1", title = "First", content = "<p>Hello world.</p>")
            val story = Story(id = "story-1", title = "Story", chapters = mutableListOf(chapter))
            val dispatcher = StandardTestDispatcher(testScheduler)
            val preparer =
                ReaderDocumentPreparer(
                    source = FakeReaderDocumentSource(story),
                    ioDispatcher = dispatcher,
                    computationDispatcher = dispatcher,
                )
            val palette =
                ReaderDocumentPalette(
                    normal = ReaderDocumentColors("#FFFFFF", "#000000"),
                    forcedDark = ReaderDocumentColors("#121212", "#E6E6E6"),
                )

            val missingStory = preparer.prepare("unknown-story", chapter.id, palette)
            val missingChapter = preparer.prepare(story.id, "unknown-chapter", palette)

            assertTrue(missingStory is ReaderPreparation.Missing)
            assertTrue(missingChapter is ReaderPreparation.Missing)
        }

    @Test
    fun unreadableChapterContentReportsFailedWithTheCause() =
        runTest {
            val chapter = Chapter(id = "chapter-1", title = "First")
            val story = Story(id = "story-1", title = "Story", chapters = mutableListOf(chapter))
            val dispatcher = StandardTestDispatcher(testScheduler)
            val preparer =
                ReaderDocumentPreparer(
                    source =
                        object : ReaderDocumentSource by FakeReaderDocumentSource(story) {
                            override suspend fun chapterHtml(chapter: Chapter): String? = throw java.io.IOException("disk unreadable")
                        },
                    ioDispatcher = dispatcher,
                    computationDispatcher = dispatcher,
                )

            val preparation =
                preparer.prepare(
                    story.id,
                    chapter.id,
                    ReaderDocumentPalette(
                        normal = ReaderDocumentColors("#FFFFFF", "#000000"),
                        forcedDark = ReaderDocumentColors("#121212", "#E6E6E6"),
                    ),
                )

            val failed = preparation as? ReaderPreparation.Failed ?: error("Expected failed preparation")
            assertEquals("disk unreadable", failed.cause.message)
        }

    @Test
    fun readerFrameNamesTheNextDownloadedChapterOrWhyThereIsNone() {
        val story =
            Story(
                id = "story-1",
                title = "Story",
                chapters =
                    mutableListOf(
                        Chapter(id = "c1", title = "One", downloaded = true),
                        Chapter(id = "c2", title = "Two", downloaded = false),
                        Chapter(id = "c3", title = "Three", downloaded = true),
                        Chapter(id = "c4", title = "Four", downloaded = false),
                    ),
            )

        val first = readerFrame(story, 0)
        assertEquals("Story · Chapter 1", first.kicker)
        assertEquals("Three", first.nextChapterTitle)
        assertEquals(null, first.endNote)

        val third = readerFrame(story, 2)
        assertEquals(null, third.nextChapterTitle)
        assertEquals("The next chapter isn't downloaded yet.", third.endNote)

        val last = readerFrame(story, 3)
        assertEquals("Story · Chapter 4", last.kicker)
        assertEquals(null, last.nextChapterTitle)
        assertEquals("You're at the latest chapter.", last.endNote)
    }

    private class FakeReaderDocumentSource(
        private val story: Story,
    ) : ReaderDocumentSource {
        override fun story(id: String): Story? = story.takeIf { it.id == id }

        override suspend fun chapterHtml(chapter: Chapter): String? = chapter.content

        override fun ttsSettings() = TtsSettings()

        override fun regexRules(): List<RegexCleanupRule> = emptyList()

        override fun displayPreferences() = DisplayPreferences(readerDark = true)

        override fun ttsSession(): TtsSession? = null
    }
}

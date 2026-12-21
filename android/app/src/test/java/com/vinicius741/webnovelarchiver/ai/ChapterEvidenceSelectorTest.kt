package com.vinicius741.webnovelarchiver.ai

import com.vinicius741.webnovelarchiver.data.storage.ChapterEvidenceStore
import com.vinicius741.webnovelarchiver.domain.model.AiUsageRecord
import com.vinicius741.webnovelarchiver.domain.model.Chapter
import com.vinicius741.webnovelarchiver.domain.model.Story
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChapterEvidenceSelectorTest {
    private companion object {
        const val MODEL = "typesafe/jev-1.13"
    }

    @get:Rule val temporary = TemporaryFolder()
    private val response = """{"answers":{
      "appearance":{"type":"score","score":3},"premise":{"type":"score","score":1},
      "imagery":{"type":"score","score":2},"temporary":{"type":"noul","noul":0},
      "appearance_p0":{"type":"noul","noul":0.9}},
      "usage":{"input_tokens":400,"output_tokens":20}}"""
    private val weakResponse =
        response.replace(Regex("\"score\":\\d"), "\"score\":0").replace("\"noul\":0.9", "\"noul\":0.1")
    private val premiseResponse = """{"answers":{
      "protagonist":{"type":"score","score":3},"conflict":{"type":"score","score":2},
      "setting":{"type":"score","score":1},"spoiler":{"type":"noul","noul":0.1}},
      "usage":{"input_tokens":400,"output_tokens":20}}"""
    private val weakPremiseResponse = premiseResponse.replace(Regex("\"score\":\\d"), "\"score\":0")
    private val spoilerResponse = premiseResponse.replace("\"noul\":0.1", "\"noul\":0.9")

    /** Concurrent batches make response arrival order racy; answers are keyed to the judged chapter. */
    private fun chapterDispatcher(answer: (Int) -> MockResponse) =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val chapter = Regex("\"chapter_position\":(\\d+)").find(request.body.readUtf8())!!.groupValues[1].toInt()
                return answer(chapter)
            }
        }

    private fun story(chapters: Int) =
        Story(
            id = "s",
            title = "Orchard",
            chapters =
                (0 until chapters)
                    .map { index ->
                        Chapter(
                            id = "c$index",
                            title = "Chapter ${index + 1}",
                            downloaded = true,
                            content = "<p>Chapter ${index + 1}: a copper automaton tends the orchard.</p>",
                        )
                    }.toMutableList(),
        )

    private fun selector(
        server: MockWebServer,
        folder: File,
        recorded: IntArray = IntArray(1),
        readChapter: suspend (Chapter) -> String? = { it.content },
    ) = ChapterEvidenceSelector(
        readChapter = readChapter,
        saveUsage = { recorded[0]++ },
        client = DecisionClient(OpenRouterClient(server.url("/").toString())),
        cache = ChapterEvidenceStore(folder),
    )

    @Test fun `missing downloaded files direct the user to redownload without calling Jev`() =
        runBlocking {
            MockWebServer().use { server ->
                server.dispatcher = chapterDispatcher { MockResponse().setBody(response) }
                val story = Story(chapters = mutableListOf(Chapter(id = "missing", downloaded = true)))
                val failure =
                    runCatching {
                        selector(
                            server,
                            temporary.newFolder(),
                            readChapter = { null },
                        ).select(story, "test", MODEL, 10, CoverEvidencePlanning) {}
                    }.exceptionOrNull()
                assertEquals("Downloaded chapter files are missing; re-download the novel's chapters", failure?.message)
                assertEquals(0, server.requestCount)
            }
        }

    @Test fun `in memory content remains usable when a chapter file is missing`() =
        runBlocking {
            MockWebServer().use { server ->
                server.dispatcher = chapterDispatcher { MockResponse().setBody(response) }
                val story =
                    Story(
                        chapters =
                            mutableListOf(
                                Chapter(id = "missing", downloaded = true),
                                Chapter(id = "fallback", downloaded = true, content = "<p>A copper automaton tends an orchard.</p>"),
                            ),
                    )
                val selected =
                    selector(
                        server,
                        temporary.newFolder(),
                        readChapter = { null },
                    ).select(story, "test", MODEL, 10, CoverEvidencePlanning) {}
                assertEquals(listOf(2), selected.map { it.number })
                assertEquals(1, server.requestCount)
            }
        }

    @Test fun `readable text without useful evidence keeps the manual selection guidance`() =
        runBlocking {
            MockWebServer().use { server ->
                server.dispatcher = chapterDispatcher { MockResponse().setBody(weakResponse) }
                val story = Story(chapters = mutableListOf(Chapter(id = "readable", downloaded = true)))
                val notesOnly = selector(server, temporary.newFolder(), readChapter = { "<p>Author note</p>" })
                val failure = runCatching { notesOnly.select(story, "test", MODEL, 10, CoverEvidencePlanning) {} }.exceptionOrNull()
                assertEquals("No useful cover evidence found. Select context chapters manually in Generation options.", failure?.message)
                assertEquals(1, server.requestCount)
            }
        }

    @Test fun `cover scan judges its minimum chapter count before stopping and keeps the earliest strong chapters`() =
        runBlocking {
            MockWebServer().use { server ->
                server.dispatcher = chapterDispatcher { MockResponse().setBody(response) }
                val selector = selector(server, temporary.newFolder())
                val selected = selector.select(story(80), "test", MODEL, 10, CoverEvidencePlanning) {}
                // Equal scores keep scan order, so the ten opening chapters win; the spread still runs to the minimum.
                assertEquals((1..10).toList(), selected.map { it.number })
                assertEquals(CoverEvidencePlanning.MIN_SCANNED_CHAPTERS, server.requestCount)
            }
        }

    @Test fun `cover selection takes chapters from every part of the book and remembers them`() =
        runBlocking {
            MockWebServer().use { server ->
                server.dispatcher = chapterDispatcher { MockResponse().setBody(response) }
                val folder = temporary.newFolder()
                val store = ChapterEvidenceStore(folder)
                val selection = selector(server, folder).coverSelection(story(80), "test", MODEL, 10, store) {}
                val chosen = selection.chapters.map { it.number }
                // Equal scores keep the ten opening chapters until each later third swaps in one.
                assertEquals(10, chosen.size)
                assertEquals((1..8).toList(), chosen.take(8))
                assertEquals((0 until CoverEvidencePlanning.BOOK_PARTS).toSet(), chosen.map { (it - 1) * 3 / 80 }.toSet())
                assertEquals(chosen.map { it - 1 }, store.selection("s"))
                assertEquals(chosen.map { it - 1 }, ChapterEvidenceStore(folder).selection("s"))
            }
        }

    @Test fun `flagged appearance passages come from every judged chapter in reading order`() =
        runBlocking {
            MockWebServer().use { server ->
                // Only odd chapters describe the protagonist; chapter 3 is otherwise weak and is never chosen.
                server.dispatcher =
                    chapterDispatcher { chapter ->
                        MockResponse().setBody(
                            when {
                                chapter == 3 -> weakResponse.replace("\"noul\":0.1", "\"noul\":0.8")
                                chapter % 2 == 1 -> response
                                else -> response.replace("\"noul\":0.9", "\"noul\":0.2")
                            },
                        )
                    }
                val selection =
                    selector(
                        server,
                        temporary.newFolder(),
                    ).selectWithPassages(story(6), "test", MODEL, 2, CoverEvidencePlanning) {}
                assertEquals(listOf(1, 2), selection.chapters.map { it.number })
                assertEquals(listOf(1, 3, 5), selection.passages.map { it.chapter })
                assertEquals("Chapter 3: a copper automaton tends the orchard.", selection.passages[1].text)
            }
        }

    @Test fun `weak chapters are skipped and scanning continues into later batches`() =
        runBlocking {
            MockWebServer().use { server ->
                // Even chapters carry evidence, odd ones do not: ten useful chapters exist in total.
                server.dispatcher =
                    chapterDispatcher { chapter ->
                        MockResponse().setBody(if (chapter % 2 == 0) response else weakResponse)
                    }
                val selected = selector(server, temporary.newFolder()).select(story(21), "test", MODEL, 10, CoverEvidencePlanning) {}
                assertEquals((2..20 step 2).toList(), selected.map { it.number })
                // A book shorter than the cover scan minimum is judged in full.
                assertEquals(21, server.requestCount)
            }
        }

    @Test fun `OpenRouter cost and served model are recorded exactly and cache reuse adds no receipt`() =
        runBlocking {
            MockWebServer().use { server ->
                val records = mutableListOf<AiUsageRecord>()
                val receipt =
                    response
                        .replace("{\"answers\":", "{\"id\":\"gen-dec-test\",\"model\":\"typesafe/jev-1.13-20260917\",\"answers\":")
                        .replace("\"output_tokens\":20", "\"output_tokens\":20,\"cost\":0.000016800123456789")
                server.enqueue(MockResponse().setBody(receipt))
                val selector =
                    ChapterEvidenceSelector(
                        readChapter = { it.content },
                        saveUsage = { records += it },
                        client = DecisionClient(OpenRouterClient(server.url("/").toString())),
                        cache = ChapterEvidenceStore(temporary.newFolder()),
                    )
                selector.select(story(1), "openrouter-key", MODEL, 1, CoverEvidencePlanning) {}
                val record = records.single()
                assertEquals("cover_selection", record.feature)
                assertEquals("gen-dec-test", record.generationId)
                assertEquals("typesafe/jev-1.13-20260917", record.model)
                assertEquals("0.000016800123456789", record.costUsd)
                assertEquals(400L, record.promptTokens)
                assertEquals(20L, record.completionTokens)
                assertEquals("completed", record.outcome)
                selector.select(story(1), "replacement-openrouter-key", MODEL, 1, CoverEvidencePlanning) {}
                assertEquals(1, records.size)
                assertEquals(1, server.requestCount)
            }
        }

    @Test fun `missing or invalid costs remain unknown even on successful responses`() =
        runBlocking {
            MockWebServer().use { server ->
                val records = mutableListOf<AiUsageRecord>()
                for (cost in listOf("", ",\"cost\":-1", ",\"cost\":\"invalid\"")) {
                    server.enqueue(MockResponse().setBody(response.replace("\"output_tokens\":20", "\"output_tokens\":20$cost")))
                    ChapterEvidenceSelector(
                        readChapter = { it.content },
                        saveUsage = { records += it },
                        client = DecisionClient(OpenRouterClient(server.url("/").toString())),
                        cache = ChapterEvidenceStore(temporary.newFolder()),
                    ).select(story(1), "test", MODEL, 1, CoverEvidencePlanning) {}
                }
                assertTrue(records.all { it.costUsd == null })
                assertTrue(records.all { it.outcome == "completed" })
            }
        }

    @Test fun `cached chapters resume a failed scan without billing again`() =
        runBlocking {
            MockWebServer().use { server ->
                // Target 1 judges one chapter per batch in reading order 1, 2, 3: chapter 1 is weak,
                // chapter 2 fails with 401 on the first scan and succeeds on the retry.
                var chapterTwoRequests = 0
                server.dispatcher =
                    chapterDispatcher { chapter ->
                        when {
                            chapter == 1 -> MockResponse().setBody(weakResponse)
                            chapter == 2 && ++chapterTwoRequests == 1 -> MockResponse().setResponseCode(401)
                            else -> MockResponse().setBody(response)
                        }
                    }
                val story = story(3)
                val folder = temporary.newFolder()
                val recorded = IntArray(1)
                assertTrue(
                    runCatching {
                        selector(server, folder, recorded = recorded).select(story, "test", MODEL, 1, CoverEvidencePlanning) {}
                    }.isFailure,
                )
                assertEquals(2, server.requestCount)
                assertEquals(2, recorded[0])
                val resumed = selector(server, folder, recorded = recorded).select(story, "test", MODEL, 1, CoverEvidencePlanning) {}
                // Chapter 1 was reused from the cache; the failed chapter and the unscanned third billed.
                assertEquals(4, server.requestCount)
                assertEquals(listOf(2), resumed.map { it.number })
                assertEquals(4, recorded[0])
                assertEquals(resumed, selector(server, folder).select(story, "test", MODEL, 1, CoverEvidencePlanning) {})
                assertEquals(4, server.requestCount)
            }
        }

    @Test fun `description scan reads the opening in order and records its own usage feature`() =
        runBlocking {
            MockWebServer().use { server ->
                server.dispatcher = chapterDispatcher { MockResponse().setBody(premiseResponse) }
                val records = mutableListOf<AiUsageRecord>()
                val selected =
                    ChapterEvidenceSelector(
                        readChapter = { it.content },
                        saveUsage = { records += it },
                        client = DecisionClient(OpenRouterClient(server.url("/").toString())),
                        cache = ChapterEvidenceStore(temporary.newFolder()),
                    ).select(story(30), "test", MODEL, 5, DescriptionEvidencePlanning) {}
                assertEquals(listOf(1, 2, 3, 4, 5), selected.map { it.number })
                assertEquals(5, server.requestCount)
                assertTrue(records.all { it.feature == "description_selection" })
            }
        }

    @Test fun `description scan skips chapters without premise and continues in reading order`() =
        runBlocking {
            MockWebServer().use { server ->
                // Chapters 1 and 2 are author notes; the next batch completes the target.
                server.dispatcher =
                    chapterDispatcher { chapter ->
                        MockResponse().setBody(if (chapter <= 2) weakPremiseResponse else premiseResponse)
                    }
                val selected = selector(server, temporary.newFolder()).select(story(30), "test", MODEL, 5, DescriptionEvidencePlanning) {}
                assertEquals(listOf(3, 4, 5, 6, 7), selected.map { it.number })
                assertEquals(10, server.requestCount)
            }
        }

    @Test fun `description scan never keeps spoilers and stops at the opening window`() =
        runBlocking {
            MockWebServer().use { server ->
                server.dispatcher = chapterDispatcher { MockResponse().setBody(spoilerResponse) }
                val failure =
                    runCatching {
                        selector(server, temporary.newFolder()).select(story(40), "test", MODEL, 5, DescriptionEvidencePlanning) {}
                    }.exceptionOrNull()
                assertEquals(DescriptionEvidencePlanning.noEvidenceMessage, failure?.message)
                assertEquals(DescriptionEvidencePlanning.MAX_SCANNED_CHAPTERS, server.requestCount)
            }
        }
}

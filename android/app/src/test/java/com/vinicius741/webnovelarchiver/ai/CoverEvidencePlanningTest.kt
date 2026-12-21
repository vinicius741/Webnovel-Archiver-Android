package com.vinicius741.webnovelarchiver.ai

import com.vinicius741.webnovelarchiver.domain.model.Story
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverEvidencePlanningTest {
    private companion object {
        const val MODEL = "typesafe/jev-1.14"
    }

    @Test fun `scan order reads the opening chapters in order then spreads breadth first across the book`() {
        assertEquals(emptyList<Int>(), CoverEvidencePlanning.scanOrder(0))
        assertEquals(listOf(0), CoverEvidencePlanning.scanOrder(1))
        assertEquals((0 until 10).toList(), CoverEvidencePlanning.scanOrder(10))
        assertEquals((0 until 10).toList() + listOf(10, 12, 11, 13), CoverEvidencePlanning.scanOrder(14))
        val order = CoverEvidencePlanning.scanOrder(40)
        assertEquals((0 until 40).toList(), order.sorted())
        assertEquals((0 until 10).toList() + ChapterEvidencePlanning.spreadOrder(30).map { it + 10 }, order)
        assertEquals(listOf(10, 25, 18, 33), order.subList(10, 14))
    }

    @Test fun `passages pack whole lines up to the size cap and hard split an oversized line`() {
        val text = "First line.\nSecond line.\n\n  \nThird line that is longer."
        assertEquals(listOf("First line.\nSecond line.", "Third line that is longer."), ChapterEvidencePlanning.passages(text, 26))
        assertEquals(listOf("abcde", "fghij", "k"), ChapterEvidencePlanning.passages("abcdefghijk", 5))
        assertTrue(ChapterEvidencePlanning.passages(" \n\n ", 100).isEmpty())
    }

    @Test fun `cover sample sends the whole chapter as passages until the byte budget is spent`() {
        val paragraphs = (1..40).map { "Paragraph $it ".padEnd(700, 'x') }
        val short = CoverEvidencePlanning.sample(3, "Short", paragraphs.take(4).joinToString("\n"))!!
        assertEquals("", short.opening)
        assertEquals(paragraphs.take(4).joinToString("\n"), short.passages.joinToString("\n"))
        assertTrue(short.passages.all { it.length <= CoverEvidencePlanning.PASSAGE_CHARS })
        val long = CoverEvidencePlanning.sample(9, "Long", paragraphs.joinToString("\n"))!!
        assertTrue(long.passages.first().startsWith("Paragraph 1 "))
        assertTrue(long.passages.size in 2 until 20)
        assertNull(CoverEvidencePlanning.sample(4, "Blank", " \n "))
    }

    @Test fun `a worst case cover request stays under the long context switch`() {
        // Multi-byte text, maximal metadata and the longest chapter the budget admits.
        val story =
            Story(
                title = "Ð".repeat(600),
                description = "É".repeat(5_000),
                tags = MutableList(200) { "tag-é-$it" },
            )
        val text = (1..400).joinToString("\n") { "“Quoted” line $it with ünïcödé \\ and \"escapes\" ".repeat(12) }
        val sample = CoverEvidencePlanning.sample(12, "T".repeat(500), text)!!
        val body = CoverEvidencePlanning.request(story, sample, MODEL)
        assertTrue(
            "size ${body.toString().toByteArray().size}",
            body.toString().toByteArray().size <= CoverEvidencePlanning.MAX_REQUEST_BYTES,
        )
        assertEquals(sample.passages.size, body.getAsJsonObject("questions").keySet().count { it.startsWith("appearance_p") })
    }

    @Test fun `assessment keeps passages at or above the threshold and requires every passage answer`() {
        val sample = ChapterEvidencePlanning.ChapterSample(5, "Five", "", "", listOf("Grey eyes.", "The market.", "Tall and lean."))
        val answers =
            """{"answers":{
              "appearance":{"type":"score","score":3},"premise":{"type":"score","score":1},
              "imagery":{"type":"score","score":2},"temporary":{"type":"noul","noul":0},
              "appearance_p0":{"type":"noul","noul":0.92},"appearance_p1":{"type":"noul","noul":0.1},
              "appearance_p2":{"type":"noul","noul":0.5}}}"""
        val assessment =
            CoverEvidencePlanning.assess(
                sample,
                com.google.gson.JsonParser
                    .parseString(answers)
                    .asJsonObject,
            )
        assertTrue(assessment.useful)
        assertEquals(listOf(0 to "Grey eyes.", 2 to "Tall and lean."), assessment.passages.map { it.index to it.text })
        assertTrue(assessment.passages.all { it.chapter == 5 })
        val missing =
            com.google.gson.JsonParser
                .parseString(answers.replace("\"appearance_p2\"", "\"other\""))
                .asJsonObject
        assertTrue(runCatching { CoverEvidencePlanning.assess(sample, missing) }.exceptionOrNull() is java.io.IOException)
    }

    @Test fun `cover requests ask no age questions and treat growing up as lasting`() {
        val sample = ChapterEvidencePlanning.ChapterSample(1, "One", "", "", listOf("Text."))
        val questions = CoverEvidencePlanning.request(Story(title = "T"), sample, MODEL).getAsJsonObject("questions")
        assertEquals(setOf("appearance", "premise", "imagery", "temporary", "appearance_p0"), questions.keySet())
        assertTrue(questions.getAsJsonObject("temporary").toString().contains("growing up"))
    }

    private fun scored(
        chapter: Int,
        utility: Double,
        useful: Boolean = true,
    ) = ChapterEvidencePlanning.ScoredChapter(
        ChapterEvidencePlanning.ChapterSample(chapter, "", "", ""),
        ChapterEvidencePlanning.Assessment(useful, utility),
    )

    private fun choose(
        scored: List<ChapterEvidencePlanning.ScoredChapter>,
        target: Int,
        downloaded: List<Int> = (1..99).toList(),
    ) = CoverEvidencePlanning.chooseChapters(scored, downloaded, target).map { it.sample.chapter }

    @Test fun `chosen chapters are the strongest and a missing third of the book swaps in its best`() {
        // A book its strongest chapters already span keeps exactly those.
        val spanned = (1..8).map { scored(it, 0.9) } + listOf(scored(11, 0.8), scored(50, 0.85), scored(90, 0.85), scored(95, 0.1))
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 50, 90), choose(spanned, 10))
        // A strong opening and a weak rest: each missing third replaces the weakest, latest opening pick.
        val opening = (1..10).map { scored(it, 0.9) }
        val later = listOf(scored(40, 0.3), scored(55, 0.5), scored(70, 0.2), scored(99, 0.1), scored(98, 0.9, useful = false))
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 55, 70), choose(opening + later, 10))
        // A single pick is never swapped away, and a third with no useful chapter is left out.
        assertEquals(listOf(1), choose(opening + later, 1))
        assertEquals(listOf(1, 2, 3), choose(opening, 3))
    }

    @Test fun `the swap drops the weakest pick from any third that keeps another, the later one on a tie`() {
        // Two equally crowded thirds: the weaker middle pick goes, not the strong opening one.
        val uneven = listOf(scored(1, 0.99), scored(2, 0.98), scored(40, 0.6), scored(41, 0.5), scored(80, 0.4))
        assertEquals(listOf(1, 2, 40, 80), choose(uneven, 4))
        // Equal scores across thirds: the latest chapter goes, keeping the introduction.
        val even = listOf(scored(1, 0.9), scored(2, 0.9), scored(40, 0.9), scored(41, 0.9), scored(80, 0.5))
        assertEquals(listOf(1, 2, 40, 80), choose(even, 4))
    }

    @Test fun `thirds count downloaded chapters by position, so gaps and a late start do not skew them`() {
        // Chapters 1-9 and 100 are downloaded: the thirds are 1-4, 5-7 and 8-100, not split by chapter number.
        val gapped = (1..9).map { scored(it, 1.0 - it / 10.0) } + scored(100, 0.05)
        assertEquals(listOf(1, 5, 8), choose(gapped, 3, (1..9).toList() + 100))
        // Downloads start at chapter 51: the first third is 51-84 and the empty middle third is skipped.
        val late = (51..58).map { scored(it, 0.9) } + scored(120, 0.3)
        assertEquals(listOf(51, 52, 53, 54, 120), choose(late, 5, (51..150).toList()))
    }

    @Test fun `nothing is chosen without a useful chapter, a target or downloads`() {
        assertTrue(choose(listOf(scored(98, 0.9, useful = false)), 10).isEmpty())
        assertTrue(choose(listOf(scored(1, 0.9)), 0).isEmpty())
        assertTrue(choose(listOf(scored(1, 0.9)), 10, emptyList()).isEmpty())
        assertTrue(choose(emptyList(), 10).isEmpty())
    }

    @Test fun `sampling takes the opening and a mid chapter window and skips blank text`() {
        val text = (1..600).joinToString("\n\n") { "Paragraph $it contains an important description." }
        val sample = ChapterEvidencePlanning.sample(17, "Later", text)!!
        assertTrue(sample.opening.contains("Paragraph 1"))
        assertTrue(sample.middle.isNotEmpty())
        assertTrue(sample.opening.length <= 2_200 && sample.middle.length <= 2_200)
        val short = ChapterEvidencePlanning.sample(3, "Short", "A copper automaton tends an orchard.")
        assertEquals("A copper automaton tends an orchard.", short!!.opening)
        assertEquals("", short.middle)
        assertNull(ChapterEvidencePlanning.sample(4, "Blank", " \n "))
    }

    @Test fun `sampling handles chapters shorter than two full excerpts`() {
        for (length in listOf(2_200, 2_201, 2_746, 4_399, 4_400)) {
            val text = (0 until length).joinToString("") { (it % 10).toString() }
            val sample = ChapterEvidencePlanning.sample(1, "Boundary", text)!!
            assertEquals(text.take(2_200), sample.opening)
            assertEquals(if (length <= 2_200) "" else text.substring(2_200), sample.middle)
            assertTrue(sample.middle.length <= 2_200)
        }
    }

    @Test fun `state nests novel background and lists passages by index`() {
        val story = Story(title = "Orchard", description = "A machine learns farming", tags = mutableListOf("robots"))
        val state = CoverEvidencePlanning.state(story, ChapterEvidencePlanning.ChapterSample(2, "Two", "", "", listOf("One.", "Two.")))
        assertEquals("Orchard", state.getAsJsonObject("novel").get("title").asString)
        assertEquals("A machine learns farming", state.getAsJsonObject("novel").get("description").asString)
        assertEquals(2, state.get("chapter_position").asInt)
        assertEquals(listOf("One.", "Two."), state.getAsJsonArray("passages").map { it.asString })
        val question = CoverEvidencePlanning.request(state, 2, MODEL).getAsJsonObject("questions").getAsJsonObject("appearance_p1")
        assertTrue(question.get("instructions").asString.startsWith("Does `passages[1]` describe how the novel's main character looks"))
    }

    @Test fun `cache identity changes with evidence metadata model and questions but not credentials`() {
        val sample =
            ChapterEvidencePlanning.ChapterSample(
                1,
                "Opening",
                "",
                "",
                listOf("A copper automaton tends an orchard.", "The orchard hums at dusk."),
            )
        val story = Story(title = "Orchard", description = "A machine learns farming")
        val body = CoverEvidencePlanning.request(story, sample, MODEL)
        val original = ChapterEvidencePlanning.cacheKey(body)
        assertEquals(original, ChapterEvidencePlanning.cacheKey(body.deepCopy()))
        val changed =
            listOf(
                CoverEvidencePlanning.request(story.copy(description = "Changed premise"), sample, MODEL),
                CoverEvidencePlanning.request(story, sample.copy(passages = listOf("New text")), MODEL),
                body.deepCopy().apply { addProperty("model", "new-model") },
                body.deepCopy().apply { getAsJsonObject("questions").remove("appearance") },
            )
        assertTrue(changed.all { ChapterEvidencePlanning.cacheKey(it) != original })
        assertFalse(body.toString().contains("apiKey"))
    }

    @Test fun `useful chapters need visual evidence that is not a temporary scene`() {
        assertTrue(CoverEvidencePlanning.isUseful(CoverEvidencePlanning.Judgments(0.7, 0.0, 0.3, 0.0)))
        assertTrue(CoverEvidencePlanning.isUseful(CoverEvidencePlanning.Judgments(0.0, 0.0, 1.0, 0.5)))
        // Generic mentions (level 1 of 3), premise alone, and likely temporary scenes never qualify.
        assertFalse(CoverEvidencePlanning.isUseful(CoverEvidencePlanning.Judgments(0.6, 0.0, 0.6, 0.0)))
        assertFalse(CoverEvidencePlanning.isUseful(CoverEvidencePlanning.Judgments(0.4, 1.0, 0.4, 0.0)))
        assertFalse(CoverEvidencePlanning.isUseful(CoverEvidencePlanning.Judgments(1.0, 0.0, 1.0, 0.6)))
        assertTrue(
            CoverEvidencePlanning.utility(CoverEvidencePlanning.Judgments(1.0, 1.0, 1.0, 0.0)) >
                CoverEvidencePlanning.utility(CoverEvidencePlanning.Judgments(1.0, 1.0, 1.0, 1.0)),
        )
    }

    @Test fun `choose keeps the strongest chapters within the target in reading order`() {
        fun scored(
            chapter: Int,
            evidence: Double,
            temporary: Double = 0.0,
        ) = ChapterEvidencePlanning.ScoredChapter(
            ChapterEvidencePlanning.ChapterSample(chapter, "Chapter $chapter", "Text $chapter", ""),
            ChapterEvidencePlanning.Assessment(
                useful = true,
                utility = CoverEvidencePlanning.utility(CoverEvidencePlanning.Judgments(evidence, evidence, evidence, temporary)),
            ),
        )
        val useful = (1..25).map { chapter -> scored(chapter, if (chapter % 2 == 0) 1.0 else 0.5) }
        val chosen = ChapterEvidencePlanning.choose(useful, target = 10)
        assertEquals(10, chosen.size)
        assertEquals(chosen.map { it.sample.chapter }, chosen.map { it.sample.chapter }.sorted())
        assertEquals((2..20 step 2).toList(), chosen.map { it.sample.chapter })
        assertTrue(ChapterEvidencePlanning.choose(emptyList(), target = 10).isEmpty())
    }
}

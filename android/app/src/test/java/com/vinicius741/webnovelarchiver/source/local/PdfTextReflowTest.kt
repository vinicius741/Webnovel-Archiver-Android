package com.vinicius741.webnovelarchiver.source.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfTextReflowTest {
    @Test
    fun rebuildsParagraphsAndDropsPageFurniture() {
        val towns = listOf("Ashford", "Brill", "Calder", "Dunmore")
        val pages =
            towns.mapIndexed { index, town ->
                listOf(
                    "The Long Road",
                    if (index == 0) "Chapter 1" else "",
                    "It was a long road that wound through the hills of $town and the trees and",
                    "the rivers, and every travel-",
                    "er from $town knew it well.",
                    "${index + 1}",
                ).joinToString("\n")
            }

        val paragraphs = PdfTextReflow.reflow(pages).split("\n\n")

        assertEquals("Chapter 1", paragraphs.first())
        assertEquals(
            "It was a long road that wound through the hills of Ashford and the trees and the rivers, and every traveler from Ashford knew it well.",
            paragraphs[1],
        )
        assertEquals(5, paragraphs.size)
        assertEquals(false, paragraphs.any { it.contains("The Long Road") || it == "2" })
    }

    @Test
    fun textRepeatedOnEveryPageStaysWhenItIsNotAtThePageEdge() {
        val body = "The clerks moved between the shelves with lamps held low so the old paper would not curl."
        val pages = List(5) { listOf("The Archive", body, "Short line one.", body, "${it + 1}").joinToString("\n") }

        val text = PdfTextReflow.reflow(pages)

        assertEquals(10, Regex("The clerks moved").findAll(text).count())
        assertEquals(false, text.contains("The Archive"))
    }

    @Test
    fun aNumberInsideThePageIsText() {
        val pages = List(4) { listOf("Title", "The war ended in", "1945", "and nobody forgot it.", "${it + 1}").joinToString("\n") }

        assertEquals(4, Regex("\\b1945\\b").findAll(PdfTextReflow.reflow(pages)).count())
    }

    @Test
    fun anIllustrationWaitsForTheParagraphRunningAcrossIt() {
        val pages =
            listOf(
                "A sentence that runs past the end of this page and into",
                "",
                "the next one, where it ends.",
            )

        val paragraphs = PdfTextReflow.reflow(pages, illustrations = setOf(1)).split("\n\n")

        assertEquals(
            listOf(
                "A sentence that runs past the end of this page and into the next one, where it ends.",
                LocalTextChapters.imageMarker(1),
            ),
            paragraphs,
        )
    }

    @Test
    fun anIllustrationAfterAHeadingStaysInItsChapter() {
        val pages = listOf("Chapter 1\nText.", "Chapter 2", "Body text.")

        val paragraphs = PdfTextReflow.reflow(pages, illustrations = setOf(1)).split("\n\n")

        assertEquals(listOf("Chapter 1", "Text.", "Chapter 2", LocalTextChapters.imageMarker(1), "Body text."), paragraphs)
    }

    @Test
    fun withoutIllustrationsTheTextIsUnchanged() {
        val pages = listOf("Chapter 1\nOne line.", "Another line.")

        assertEquals(PdfTextReflow.reflow(pages), PdfTextReflow.reflow(pages, emptySet()))
    }

    @Test
    fun inkShareCountsWhatStandsOutFromThePaper() {
        val greyPaper = IntArray(1000) { 215 }
        val fewLines = IntArray(1000) { if (it < 20) 40 else 230 }
        val picture = IntArray(1000) { if (it % 2 == 0) 90 else 240 }

        assertEquals(0.0, PdfIllustrations.inkShare(greyPaper), 0.0)
        assertTrue(PdfIllustrations.inkShare(fewLines) < PdfIllustrations.MIN_INK_SHARE)
        assertEquals(0.5, PdfIllustrations.inkShare(picture), 0.01)
        assertEquals(setOf(4), PdfIllustrations.pick(mapOf(2 to 0.02, 4 to 0.5)))

        val darkIllustration = IntArray(1000) { if (it < 40) 210 else 25 }
        assertTrue(PdfIllustrations.inkShare(darkIllustration) >= PdfIllustrations.MIN_INK_SHARE)
    }

    @Test
    fun onlyPagesWithLittleTextAfterTheCoverAreCandidates() {
        val prose = "word ".repeat(200)

        assertEquals(listOf(2), PdfIllustrations.candidates(listOf("", prose, "Chapter 4")))
    }
}

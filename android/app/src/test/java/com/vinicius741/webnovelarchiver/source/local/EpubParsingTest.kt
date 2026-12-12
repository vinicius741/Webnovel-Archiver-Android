package com.vinicius741.webnovelarchiver.source.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubParsingTest {
    private val book = EpubParsing.readPackage(EpubFixtures::read)

    private fun plans() = EpubParsing.planChapters(book) { path -> EpubParsing.docInfo(EpubFixtures.entries.getValue(path)) }

    private fun html(index: Int) = EpubParsing.chapterHtml(plans()[index]) { EpubFixtures.entries[it] }

    @Test
    fun readsMetadataSpineTocAndCover() {
        assertEquals("The Small Book", book.metadata.title)
        assertEquals("A. Writer", book.metadata.author)
        assertEquals("A tale.", book.metadata.description)
        assertEquals(listOf("Fantasy"), book.metadata.subjects)
        assertEquals("OEBPS/images/cover.png", book.coverPath)
        assertEquals("OEBPS/text/ch 12.xhtml", book.spine[2])
        assertEquals(listOf("Chapter 1", "Chapter 2", "Chapter 3"), book.toc.map { it.title })
    }

    @Test
    fun plansChaptersFromTheTableOfContents() {
        val plans = plans()

        // The cover and the short title page come before the first entry and are no chapters.
        assertEquals(listOf("Chapter 1", "Chapter 2", "Chapter 3"), plans.map { it.title })
        assertEquals(listOf(EpubSegment("OEBPS/text/ch 12.xhtml", null, "two")), plans[0].segments)
        assertEquals("OEBPS/text/ch 12.xhtml#two", plans[1].key)
        assertEquals(listOf("OEBPS/text/ch3a.xhtml", "OEBPS/text/ch3b.xhtml"), plans[2].segments.map { it.path })
    }

    @Test
    fun chapterHtmlIsCutAtAnchorsAndCleaned() {
        val first = html(0)
        assertTrue(first.contains("One begins."))
        assertFalse(first.contains("Two goes on"))
        assertFalse(first.contains("<a"))
        assertFalse(first.contains("<p></p>"))
        assertFalse(first.contains("alert"))

        val second = html(1)
        assertTrue(second.contains("Two goes on."))
        assertFalse(second.contains("One begins"))

        val third = html(2)
        assertTrue(third.contains("first half") && third.contains("second half"))
        assertFalse(third.contains("<img"))
    }

    @Test
    fun withoutATableOfContentsEveryTextDocumentIsAChapter() {
        val plans =
            EpubParsing.planChapters(book.copy(toc = emptyList())) { path -> EpubParsing.docInfo(EpubFixtures.entries.getValue(path)) }

        assertEquals(listOf("The Small Book", "Chapter 1", "Chapter 3", "Chapter 4"), plans.map { it.title })
    }

    @Test
    fun resolvesRelativePaths() {
        assertEquals("OEBPS/images/a b.png", EpubParsing.resolve("OEBPS/text", "../images/a%20b.png#x"))
        assertEquals("c.xhtml", EpubParsing.resolve("", "./c.xhtml"))
    }

    @Test
    fun anAnchorAtTheTopOfTheNextFileEndsThePreviousChapterThere() {
        val next = "<html><body><h1 id=\"c2\">Chapter 2</h1><p>Two.</p></body></html>"

        assertEquals("", EpubParsing.segmentHtml(next, EpubSegment("ch2.xhtml", null, "c2")))
        assertEquals("", EpubParsing.segmentHtml("<html><body id=\"c2\"><p>Two.</p></body></html>", EpubSegment("ch2.xhtml", null, "c2")))
        assertTrue(EpubParsing.segmentHtml(next, EpubSegment("ch2.xhtml", "c2", null)).contains("Two."))
    }

    @Test
    fun nestedAnchoredSectionsSplitAtEachAnchor() {
        val html =
            "<html><body><section id=\"part1\"><h1>Part 1</h1><p>Opening.</p>" +
                "<section id=\"ch1\"><h2>Chapter 1</h2><p>One.</p></section></section></body></html>"

        val part = EpubParsing.segmentHtml(html, EpubSegment("p.xhtml", "part1", "ch1"))
        val chapter = EpubParsing.segmentHtml(html, EpubSegment("p.xhtml", "ch1", null))

        assertTrue(part.contains("Opening.") && !part.contains("One."))
        assertTrue(chapter.contains("One.") && !chapter.contains("Opening."))
    }

    @Test
    fun picturesAreKeptInsideTheChapter() {
        val html =
            "<p>Before.</p><p><img src=\"../images/a.png\" alt=\"A\"/></p>" +
                "<svg xmlns:xlink=\"http://www.w3.org/1999/xlink\"><image xlink:href=\"../images/b.jpg\"/></svg>" +
                "<img src=\"missing.png\"/><img src=\"https://example.com/remote.png\"/>"
        val bytes = mapOf("OEBPS/images/a.png" to byteArrayOf(1, 2), "OEBPS/images/b.jpg" to byteArrayOf(3))

        val inlined =
            EpubParsing.chapterHtml(
                EpubChapterPlan("One", "c1", listOf(EpubSegment("OEBPS/text/c1.xhtml"))),
                { bytes[it] },
            ) { html }

        assertTrue(inlined.contains("src=\"data:image/png;base64,AQI=\""))
        assertTrue(inlined.contains("src=\"data:image/jpeg;base64,Aw==\""))
        assertFalse(inlined.contains("missing.png") || inlined.contains("example.com") || inlined.contains("<svg"))
    }

    @Test
    fun dropsSvgOversizedEmptyAndProtocolRelativePicturesAndHandlesNestedSvgs() {
        val inlineSvg = "data:image/svg+xml;base64," + "A".repeat(128)
        val oversizedInline = "data:image/png;base64," + "A".repeat((EpubParsing.MAX_IMAGE_BYTES * 4 / 3) + 16)
        val html =
            "<figure><img src=\"../images/a.png\"/><figcaption>Map</figcaption></figure>" +
                "<img src=\"../images/vec.svg\"/><img src=\"$inlineSvg\"/>" +
                "<img src=\"$oversizedInline\"/><img src=\"../images/huge.jpg\"/>" +
                "<img src=\"../images/empty.png\"/><img src=\"//cdn.example.com/remote.png\"/>" +
                "<svg><svg><image xlink:href=\"../images/b.jpg\"/></svg><image href=\"../images/c.png\"/></svg>"
        val bytes =
            mapOf(
                "OEBPS/images/a.png" to byteArrayOf(1, 2),
                "OEBPS/images/b.jpg" to byteArrayOf(3),
                "OEBPS/images/c.png" to byteArrayOf(4),
                "OEBPS/images/vec.svg" to "<svg><script>alert(1)</script></svg>".toByteArray(),
                "OEBPS/images/huge.jpg" to ByteArray(EpubParsing.MAX_IMAGE_BYTES + 1),
                "OEBPS/images/empty.png" to ByteArray(0),
            )

        val inlined =
            EpubParsing.chapterHtml(
                EpubChapterPlan("One", "c1", listOf(EpubSegment("OEBPS/text/c1.xhtml"))),
                { bytes[it] },
            ) { html }

        assertTrue(inlined.contains("<figure>"))
        assertTrue(inlined.contains("<figcaption>Map</figcaption>"))
        assertTrue(inlined.contains("src=\"data:image/png;base64,AQI=\""))
        assertTrue(inlined.contains("src=\"data:image/jpeg;base64,Aw==\""))
        assertTrue(inlined.contains("src=\"data:image/png;base64,BA==\""))
        assertFalse(inlined.contains("svg+xml") || inlined.contains("example.com") || inlined.contains("<svg"))
        assertEquals(3, Regex("<img\\b").findAll(inlined).count())
    }
}

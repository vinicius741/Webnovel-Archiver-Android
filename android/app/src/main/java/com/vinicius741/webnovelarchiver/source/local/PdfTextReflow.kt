package com.vinicius741.webnovelarchiver.source.local

/**
 * Turns the text of a PDF's pages, which is laid out in hard-wrapped lines, back into flowing
 * paragraphs: page numbers and running headers/footers go, hyphenated line breaks join, and a
 * paragraph ends at a blank line or at a short line that closes a sentence. Chapter headings stay
 * on lines of their own so [LocalTextChapters.split] finds them.
 */
object PdfTextReflow {
    private const val SHORT_LINE_RATIO = 0.75
    private const val LINE_LENGTH_PERCENTILE = 0.75
    private const val MIN_PAGES_FOR_RUNNING_LINES = 4
    private const val RUNNING_LINE_SHARE = 0.4
    private const val MAX_RUNNING_LINE_CHARS = 60
    private const val EDGE_LINES = 2

    private val pageNumber =
        Regex("^(?:page\\s*)?[-–—(\\[]?\\s*\\d{1,4}\\s*[-–—)\\]]?(?:\\s*(?:of|/)\\s*\\d{1,4})?$", RegexOption.IGNORE_CASE)
    private val sentenceEnd = Regex("[.!?…:\"'”’)\\]*—]$")

    /**
     * One string of paragraphs separated by blank lines. Each page in [illustrations] adds an
     * [LocalTextChapters.imageMarker] once the paragraph running across it ends. Its text stays, so
     * the book's chapters and their ids are the same with or without pictures.
     */
    fun reflow(
        pages: List<String>,
        illustrations: Set<Int> = emptySet(),
    ): String {
        val pageLines =
            pages.map { page ->
                page
                    .replace("\r\n", "\n")
                    .replace('\r', '\n')
                    .lines()
                    .map { it.replace(' ', ' ').trim() }
            }
        val running = runningLines(pageLines)
        val lines =
            pageLines.flatMapIndexed { index, page ->
                if (index in illustrations) {
                    // A picture page's blank lines would cut the paragraph running across it in two.
                    withoutFurniture(page, running).filter { it.isNotEmpty() } + LocalTextChapters.imageMarker(index)
                } else {
                    withoutFurniture(page, running)
                }
            }
        val typical = typicalLength(lines.filter { LocalTextChapters.markerPage(it) == null })
        val paragraphs = mutableListOf<String>()
        val current = StringBuilder()
        val pictures = mutableListOf<String>()

        fun endParagraph() {
            if (current.isNotBlank()) paragraphs += current.toString().trim()
            current.clear()
            paragraphs += pictures
            pictures.clear()
        }
        lines.forEach { line ->
            when {
                line.isEmpty() -> endParagraph()
                LocalTextChapters.markerPage(line) != null -> {
                    pictures += line
                    if (current.isBlank()) endParagraph()
                }
                LocalTextChapters.headingTitle(line) != null -> {
                    endParagraph()
                    paragraphs += line
                }
                else -> {
                    appendLine(current, line)
                    if (line.length < typical * SHORT_LINE_RATIO && sentenceEnd.containsMatchIn(line)) endParagraph()
                }
            }
        }
        endParagraph()
        return paragraphs.joinToString("\n\n")
    }

    private fun appendLine(
        current: StringBuilder,
        line: String,
    ) {
        val hyphenated = current.length >= 2 && current.last() == '-' && current[current.length - 2].isLetter()
        when {
            current.isEmpty() -> current.append(line)
            hyphenated && line.first().isLowerCase() -> {
                current.setLength(current.length - 1)
                current.append(line)
            }
            else -> current.append(' ').append(line)
        }
    }

    /**
     * A page without its page numbers and running header or footer. Only the lines at a page's top
     * and bottom can be furniture: the same words (or a line that is just "1945") inside the text stay.
     */
    private fun withoutFurniture(
        page: List<String>,
        running: Set<String>,
    ): List<String> {
        val lines = page.toMutableList()
        // A page can open with a header and a number, and close with a footer and a number.
        repeat(EDGE_LINES) {
            val first = lines.indexOfFirst { it.isNotEmpty() }
            if (first >= 0 && isFurniture(lines[first], running)) lines.removeAt(first)
            val last = lines.indexOfLast { it.isNotEmpty() }
            if (last >= 0 && isFurniture(lines[last], running)) lines.removeAt(last)
        }
        return lines
    }

    private fun isFurniture(
        line: String,
        running: Set<String>,
    ): Boolean = pageNumber.matches(line) || line.length <= MAX_RUNNING_LINE_CHARS && runningKey(line) in running

    /** Short lines that open or close many pages (a book title, an author), compared without their digits. */
    private fun runningLines(pages: List<List<String>>): Set<String> {
        if (pages.size < MIN_PAGES_FOR_RUNNING_LINES) return emptySet()
        val edges =
            pages.flatMap { page ->
                val content = page.filter { it.isNotEmpty() && !pageNumber.matches(it) }
                listOfNotNull(content.firstOrNull(), content.lastOrNull())
                    .filter { it.length <= MAX_RUNNING_LINE_CHARS && LocalTextChapters.headingTitle(it) == null }
                    .distinct()
                    .map(::runningKey)
            }
        return edges
            .groupingBy { it }
            .eachCount()
            .filter { (key, count) -> key.isNotBlank() && count >= pages.size * RUNNING_LINE_SHARE }
            .keys
    }

    private fun runningKey(line: String): String = line.replace(Regex("\\d+"), "#").lowercase()

    private fun typicalLength(lines: List<String>): Double {
        val lengths = lines.filter { it.isNotEmpty() }.map { it.length }.sorted()
        if (lengths.isEmpty()) return 0.0
        return lengths[((lengths.size - 1) * LINE_LENGTH_PERCENTILE).toInt()].toDouble()
    }
}

/**
 * Which PDF pages are pictures (a light novel's illustrations, a full-page map): pages with little
 * text and a lot of ink. The cover page is the story's cover already, so it is never one.
 */
object PdfIllustrations {
    /** More letters than this make a page text, whatever else it holds. */
    const val MAX_TEXT_LETTERS = 300

    /** Share of a page's pixels that must differ from its paper; a few lines of text stay far below it. */
    const val MIN_INK_SHARE = 0.12

    /** How far from the paper's brightness (0-255) a pixel must be to count as ink. */
    private const val INK_CONTRAST = 48

    /** Floor for detected paper brightness, so a full-bleed dark illustration still registers as ink. */
    private const val MIN_PAPER_LUMINANCE = 160
    private const val PAPER_PERCENTILE = 0.95
    private const val LUMINANCE_LEVELS = 256

    /** Pages worth rendering to measure their ink. */
    fun candidates(pages: List<String>): List<Int> =
        pages.indices.filter {
            it > 0 &&
                pages[it].count(Char::isLetterOrDigit) <= MAX_TEXT_LETTERS
        }

    fun pick(inkShares: Map<Int, Double>): Set<Int> = inkShares.filterValues { it >= MIN_INK_SHARE }.keys

    /**
     * The share of [luminance] (one 0-255 value per pixel) that is ink: pixels far from the paper,
     * the page's bright end, so a scan's grey paper does not count.
     */
    fun inkShare(luminance: IntArray): Double {
        if (luminance.isEmpty()) return 0.0
        val histogram = IntArray(LUMINANCE_LEVELS)
        luminance.forEach { histogram[it.coerceIn(0, LUMINANCE_LEVELS - 1)]++ }
        val brighter = (luminance.size * (1 - PAPER_PERCENTILE)).toInt()
        var seen = 0
        var paper = LUMINANCE_LEVELS - 1
        while (paper > 0 && seen + histogram[paper] <= brighter) {
            seen += histogram[paper]
            paper--
        }
        val inkBelow = maxOf(paper, MIN_PAPER_LUMINANCE) - INK_CONTRAST
        return luminance.count { it < inkBelow }.toDouble() / luminance.size
    }
}

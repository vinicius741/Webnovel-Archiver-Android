package com.vinicius741.webnovelarchiver.source.local

import kotlin.math.ceil

/** A rectangle on a PDF page, in fractions of the page's width and height from its top-left corner. */
data class PageBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    /** The share of this box's area that lies inside [other]. */
    fun shareInside(other: PageBox): Float {
        val overlapWidth = minOf(right, other.right) - maxOf(left, other.left)
        val overlapHeight = minOf(bottom, other.bottom) - maxOf(top, other.top)
        if (overlapWidth <= 0f || overlapHeight <= 0f || width <= 0f || height <= 0f) return 0f
        return overlapWidth * overlapHeight / (width * height)
    }

    companion object {
        /** A box from its edges listed as left, top, right, bottom, or null unless there are four. */
        fun of(edges: List<Float>): PageBox? = edges.takeIf { it.size == EDGES }?.let { PageBox(it[0], it[1], it[2], it[3]) }

        private const val EDGES = 4
    }
}

/** A picture to show in a chapter: part of a PDF page ([box]), or the whole page when [box] is null. */
data class PagePicture(
    val page: Int,
    val box: PageBox?,
)

/**
 * Finds the pictures on a PDF page (a light novel's illustrations, a map, a drawing beside the text)
 * so a chapter shows just the picture and keeps the page's words as text the reader and TTS use.
 *
 * Pure: it works on a small rendering's brightness, with the page's text lines blanked out. What
 * ink is left forms blocks; a block that is large and solid enough is a picture. Thin rules,
 * ornaments, a scan's dark gutter and stray marks are too small or too sparse to count.
 */
object PdfPictures {
    /** A page with at most this many letters is mostly picture, so its blank lines split no paragraph. */
    const val MAX_LETTERS_WITHOUT_BOXES = 300

    /** A recognized line with at least this share of its box inside a picture was read from the picture. */
    const val INSIDE_PICTURE_SHARE = 0.6f

    /** The page is cut into cells about this many across; a cell is inked when enough of it is ink. */
    private const val GRID_COLUMNS = 60
    private const val MIN_CELL_PX = 2
    private const val CELL_INK_SHARE = 0.12

    /** A picture is at least this share of the page's width and height, and this solid. */
    private const val MIN_WIDTH = 0.15f
    private const val MIN_HEIGHT = 0.08f
    private const val MIN_FILL = 0.25

    /**
     * A row is part of a band of ink when this share of it is ink; a picture has a band at least this
     * share of the page's height, taller than any line of text.
     */
    private const val MIN_ROW_INK_SHARE = 0.03
    private const val MIN_BAND_HEIGHT = 0.06f

    /** Text boxes grow by this share of their height above and below, and this share of the page width. */
    private const val TEXT_PAD_OF_HEIGHT = 0.25f
    private const val TEXT_PAD_X = 0.004f

    /** How far from the paper's brightness (0-255) a pixel must be to count as ink. */
    private const val INK_CONTRAST = 48

    /** Floor for the paper's brightness, so a full-bleed dark illustration still counts as ink. */
    private const val MIN_PAPER_LUMINANCE = 160
    private const val PAPER_PERCENTILE = 0.95
    private const val LUMINANCE_LEVELS = 256

    /**
     * The pictures on a page rendered [width] x [height] pixels, as boxes from top to bottom.
     * [luminance] holds one 0-255 brightness per pixel, row by row. [text] are the boxes of the
     * page's text lines, left out of the search; null when they are not known.
     */
    fun find(
        luminance: IntArray,
        width: Int,
        height: Int,
        text: List<PageBox>?,
    ): List<PageBox> {
        if (width <= 0 || height <= 0 || luminance.size < width * height) return emptyList()
        val original = inkMask(luminance, width * height)
        val ink = if (text.isNullOrEmpty()) original else original.copyOf()
        text?.forEach { box -> blank(ink, width, height, box) }
        val cell = maxOf(MIN_CELL_PX, width / GRID_COLUMNS)
        val grid = Grid(ceil(width.toDouble() / cell).toInt(), ceil(height.toDouble() / cell).toInt())
        val inked = inkedCells(ink, width, height, cell, grid)
        return blocks(inked, grid)
            .mapNotNull { it.toPicture(cell, width, height) }
            .flatMap { trimmed(it, ink, original, width, height) }
            .sortedBy { it.top }
    }

    private fun trimmed(
        box: PageBox,
        ink: BooleanArray,
        original: BooleanArray,
        width: Int,
        height: Int,
    ): List<PageBox> {
        val left = (box.left * width).toInt()
        val right = ceil(box.right * width).toInt().coerceAtMost(width)
        val top = (box.top * height).toInt()
        val bottom = ceil(box.bottom * height).toInt().coerceAtMost(height)
        val minRowInk = maxOf(1, ((right - left) * MIN_ROW_INK_SHARE).toInt())
        val inkedRow = BooleanArray(bottom - top) { offset -> (left until right).count { ink[(top + offset) * width + it] } >= minRowInk }
        val tallRun = (height * MIN_BAND_HEIGHT).toInt()
        val bands = bands(inkedRow).filter { it.last - it.first + 1 >= tallRun }
        val ranges = mutableListOf<IntRange>()
        for (band in bands) {
            val previous = ranges.lastOrNull()
            if (previous != null &&
                (previous.last + 1 until band.first).none { row ->
                    (left until right).count { original[(top + row) * width + it] } < minRowInk
                }
            ) {
                ranges[ranges.lastIndex] = previous.first..band.last
            } else {
                ranges += band
            }
        }
        return ranges.mapNotNull { crop(ink, width, height, left until right, top + it.first..top + it.last) }
    }

    private fun crop(
        ink: BooleanArray,
        width: Int,
        height: Int,
        columns: IntRange,
        rows: IntRange,
    ): PageBox? {
        val inkedColumns = columns.filter { column -> rows.any { row -> ink[row * width + column] } }
        if (inkedColumns.isEmpty()) return null
        val picture =
            PageBox(
                left = inkedColumns.first().toFloat() / width,
                top = rows.first.toFloat() / height,
                right = (inkedColumns.last() + 1).toFloat() / width,
                bottom = (rows.last + 1).toFloat() / height,
            )
        return picture.takeIf { it.width >= MIN_WIDTH && it.height >= MIN_HEIGHT }
    }

    /** The runs of consecutive true rows, as ranges of row offsets. */
    private fun bands(rows: BooleanArray): List<IntRange> {
        val result = mutableListOf<IntRange>()
        var start = -1
        for (row in 0..rows.size) {
            val inked = row < rows.size && rows[row]
            if (inked && start < 0) start = row
            if (!inked && start >= 0) {
                result.add(start until row)
                start = -1
            }
        }
        return result
    }

    /** True when most of [line] lies inside one of [pictures]: text read from the picture itself. */
    fun insidePicture(
        line: PageBox,
        pictures: List<PageBox>,
    ): Boolean = pictures.any { line.shareInside(it) >= INSIDE_PICTURE_SHARE }

    private class Grid(
        val columns: Int,
        val rows: Int,
    )

    private class Block(
        var minColumn: Int,
        var minRow: Int,
        var maxColumn: Int,
        var maxRow: Int,
        var inkedCells: Int,
    ) {
        fun toPicture(
            cell: Int,
            width: Int,
            height: Int,
        ): PageBox? {
            val columns = maxColumn - minColumn + 1
            val rows = maxRow - minRow + 1
            val box =
                PageBox(
                    left = (minColumn * cell).toFloat() / width,
                    top = (minRow * cell).toFloat() / height,
                    right = minOf(1f, ((maxColumn + 1) * cell).toFloat() / width),
                    bottom = minOf(1f, ((maxRow + 1) * cell).toFloat() / height),
                )
            val solid = inkedCells.toDouble() / (columns * rows) >= MIN_FILL
            return box.takeIf { solid && it.width >= MIN_WIDTH && it.height >= MIN_HEIGHT }
        }
    }

    /** Pixels far from the paper, the page's bright end, so a scan's grey paper is not ink. */
    private fun inkMask(
        luminance: IntArray,
        pixels: Int,
    ): BooleanArray {
        val histogram = IntArray(LUMINANCE_LEVELS)
        for (i in 0 until pixels) histogram[luminance[i].coerceIn(0, LUMINANCE_LEVELS - 1)]++
        val brighter = (pixels * (1 - PAPER_PERCENTILE)).toInt()
        var seen = 0
        var paper = LUMINANCE_LEVELS - 1
        while (paper > 0 && seen + histogram[paper] <= brighter) {
            seen += histogram[paper]
            paper--
        }
        val inkBelow = maxOf(paper, MIN_PAPER_LUMINANCE) - INK_CONTRAST
        return BooleanArray(pixels) { luminance[it] < inkBelow }
    }

    private fun blank(
        ink: BooleanArray,
        width: Int,
        height: Int,
        box: PageBox,
    ) {
        val padY = box.height * TEXT_PAD_OF_HEIGHT
        val left = ((box.left - TEXT_PAD_X) * width).toInt().coerceIn(0, width)
        val right = ceil((box.right + TEXT_PAD_X) * width).toInt().coerceIn(0, width)
        val top = ((box.top - padY) * height).toInt().coerceIn(0, height)
        val bottom = ceil((box.bottom + padY) * height).toInt().coerceIn(0, height)
        for (y in top until bottom) {
            val row = y * width
            for (x in left until right) ink[row + x] = false
        }
    }

    private fun inkedCells(
        ink: BooleanArray,
        width: Int,
        height: Int,
        cell: Int,
        grid: Grid,
    ): BooleanArray {
        val counts = IntArray(grid.columns * grid.rows)
        for (y in 0 until height) {
            val row = y * width
            val cellRow = (y / cell) * grid.columns
            for (x in 0 until width) if (ink[row + x]) counts[cellRow + x / cell]++
        }
        return BooleanArray(counts.size) { index ->
            val column = index % grid.columns
            val row = index / grid.columns
            val area = (minOf(width, (column + 1) * cell) - column * cell) * (minOf(height, (row + 1) * cell) - row * cell)
            counts[index] >= CELL_INK_SHARE * area
        }
    }

    /**
     * Groups inked cells that touch once each is grown by one cell, so a picture's thin gaps and a
     * blanked caption inside it do not split it. A block's size and fill count only its inked cells.
     */
    private fun blocks(
        inked: BooleanArray,
        grid: Grid,
    ): List<Block> {
        val grown = grown(inked, grid)
        val seen = BooleanArray(inked.size)
        val result = mutableListOf<Block>()
        val stack = ArrayDeque<Int>()
        for (start in grown.indices) {
            if (!grown[start] || seen[start]) continue
            var block: Block? = null
            seen[start] = true
            stack.addLast(start)
            while (stack.isNotEmpty()) {
                val index = stack.removeLast()
                val column = index % grid.columns
                val row = index / grid.columns
                if (inked[index]) block = block.including(column, row)
                grid.neighbours(column, row, NEIGHBOURS).filter { grown[it] && !seen[it] }.forEach { next ->
                    seen[next] = true
                    stack.addLast(next)
                }
            }
            block?.let(result::add)
        }
        return result
    }

    /** Each inked cell together with the eight cells around it. */
    private fun grown(
        inked: BooleanArray,
        grid: Grid,
    ): BooleanArray {
        val grown = BooleanArray(inked.size)
        inked.indices.filter { inked[it] }.forEach { index ->
            grown[index] = true
            grid.neighbours(index % grid.columns, index / grid.columns, AROUND).forEach { grown[it] = true }
        }
        return grown
    }

    private fun Grid.neighbours(
        column: Int,
        row: Int,
        steps: List<Pair<Int, Int>>,
    ): List<Int> =
        steps.mapNotNull { (dx, dy) ->
            val c = column + dx
            val r = row + dy
            (r * columns + c).takeIf { c in 0 until columns && r in 0 until rows }
        }

    private fun Block?.including(
        column: Int,
        row: Int,
    ): Block =
        this?.apply {
            minColumn = minOf(minColumn, column)
            maxColumn = maxOf(maxColumn, column)
            minRow = minOf(minRow, row)
            maxRow = maxOf(maxRow, row)
            inkedCells++
        } ?: Block(column, row, column, row, 1)

    private val NEIGHBOURS = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
    private val AROUND = (-1..1).flatMap { dy -> (-1..1).map { dx -> dx to dy } }
}

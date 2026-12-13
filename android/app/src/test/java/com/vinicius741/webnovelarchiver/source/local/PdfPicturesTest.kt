package com.vinicius741.webnovelarchiver.source.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfPicturesTest {
    private val width = 300
    private val height = 420

    /** A white page; [ink] paints dark rectangles given in pixels as left, top, right, bottom. */
    private fun page(vararg ink: IntArray): IntArray {
        val pixels = IntArray(width * height) { 245 }
        ink.forEach { edges ->
            for (y in edges[1] until edges[3]) for (x in edges[0] until edges[2]) pixels[y * width + x] = 40
        }
        return pixels
    }

    private fun box(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) = PageBox(left.toFloat() / width, top.toFloat() / height, right.toFloat() / width, bottom.toFloat() / height)

    /** Text lines: thin dark bars 6 px tall every 12 px, as a small rendering of a page of text draws them. */
    private fun textLines(
        top: Int,
        bottom: Int,
    ): List<IntArray> = (top until bottom step 12).map { intArrayOf(30, it, 270, it + 6) }

    @Test
    fun cutsThePictureOutOfAPageOfText() {
        val lines = textLines(20, 140) + textLines(300, 400)
        val pixels = page(*(lines + listOf(intArrayOf(60, 160, 240, 280))).toTypedArray())

        val found = PdfPictures.find(pixels, width, height, lines.map { box(it[0], it[1], it[2], it[3]) })

        assertEquals(1, found.size)
        val picture = found.single()
        // The picture's box, within a cell or so, and none of the text around it.
        assertEquals(60f / width, picture.left, 0.03f)
        assertEquals(240f / width, picture.right, 0.03f)
        assertEquals(160f / height, picture.top, 0.03f)
        assertEquals(280f / height, picture.bottom, 0.03f)
    }

    @Test
    fun withoutTextPositionsTheParagraphsBesideAPictureAreCutOff() {
        val lines = textLines(20, 140) + textLines(290, 400)
        val pixels = page(*(lines + listOf(intArrayOf(60, 150, 240, 280))).toTypedArray())

        val picture = PdfPictures.find(pixels, width, height, null).single()

        assertEquals(60f / width, picture.left, 0.01f)
        assertEquals(240f / width, picture.right, 0.01f)
        assertEquals(150f / height, picture.top, 0.01f)
        assertEquals(280f / height, picture.bottom, 0.01f)
    }

    @Test
    fun withoutTextPositionsAPageOfTextHasNoPictures() {
        assertEquals(emptyList<PageBox>(), PdfPictures.find(page(*textLines(20, 400).toTypedArray()), width, height, null))
    }

    @Test
    fun aPageOfTextHasNoPictures() {
        val lines = textLines(20, 400)

        assertEquals(
            emptyList<PageBox>(),
            PdfPictures.find(page(*lines.toTypedArray()), width, height, lines.map { box(it[0], it[1], it[2], it[3]) }),
        )
    }

    @Test
    fun withoutTextPositionsAFullPageIllustrationIsCroppedToItsInk() {
        val found = PdfPictures.find(page(intArrayOf(25, 30, 275, 390)), width, height, null)

        assertEquals(1, found.size)
        assertTrue(found.single().left > 0.05f && found.single().right < 0.95f)
    }

    @Test
    fun rulesOrnamentsAndAScansGutterAreNotPictures() {
        val rule = intArrayOf(30, 200, 270, 202)
        val ornament = intArrayOf(140, 100, 160, 115)
        val gutter = intArrayOf(0, 0, 8, height)

        assertEquals(emptyList<PageBox>(), PdfPictures.find(page(rule, ornament, gutter), width, height, emptyList()))
    }

    @Test
    fun aLineBetweenNearbyPicturesSurvivesRecognitionAndReflow() {
        val pixels = page(intArrayOf(40, 40, 260, 197), intArrayOf(55, 200, 245, 206), intArrayOf(60, 209, 240, 370))
        val line = box(55, 200, 245, 206)
        for (positions in listOf(null, listOf(line))) {
            val pictures = PdfPictures.find(pixels, width, height, positions)
            assertEquals(2, pictures.size)
            assertTrue(!PdfPictures.insidePicture(line, pictures))
            val text = PdfTextReflow.reflow(listOf("Between them."), mapOf(0 to pictures)) { listOf(line) }
            assertEquals(
                listOf(
                    LocalTextChapters.imageMarker(0, pictures.first()),
                    "Between them.",
                    LocalTextChapters.imageMarker(0, pictures.last()),
                ),
                text.split("\n\n"),
            )
        }
    }

    @Test
    fun aCaptionBlankedInsideAPictureDoesNotSplitIt() {
        val caption = intArrayOf(80, 200, 220, 206)
        val pixels = page(intArrayOf(40, 100, 260, 320))

        val found = PdfPictures.find(pixels, width, height, listOf(box(caption[0], caption[1], caption[2], caption[3])))

        assertEquals(1, found.size)
        assertTrue(PdfPictures.insidePicture(box(caption[0], caption[1], caption[2], caption[3]), found))
    }

    @Test
    fun picturesComeTopToBottomAndDarkArtCounts() {
        val dark = IntArray(width * height) { 245 }
        for (y in 220 until 400) for (x in 20 until 280) dark[y * width + x] = 20
        for (y in 20 until 150) for (x in 50 until 250) dark[y * width + x] = 60

        val found = PdfPictures.find(dark, width, height, emptyList())

        assertEquals(2, found.size)
        assertTrue(found[0].top < found[1].top)
    }
}

package com.vinicius741.webnovelarchiver.source.local

import com.vinicius741.webnovelarchiver.domain.model.PublicationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalNovelReaderTest {
    @get:Rule val temp = TemporaryFolder()

    /** An in-memory folder: a path with a '/' is inside a subfolder. */
    private inner class FakeFiles(
        val files: MutableMap<String, ByteArray>,
    ) : LocalLibraryFiles {
        val savedCovers = mutableListOf<String>()

        override fun setFolder(treeUri: String) = Unit

        override fun folderName() = "Books"

        override fun listRoot(): List<LocalDocument> =
            files.keys
                .map { it.substringBefore('/') to ('/' in it) }
                .distinct()
                .map { (name, folder) -> LocalDocument(name, name, folder, files[name]?.size?.toLong() ?: 0, 1) }

        override fun listChildren(directory: LocalDocument): List<LocalDocument> =
            files
                .filterKeys { it.startsWith("${directory.id}/") }
                .map { (path, bytes) -> LocalDocument(path, path.substringAfter('/'), false, bytes.size.toLong(), modified[path] ?: 1) }

        val modified = mutableMapOf<String, Long>()
        val unreadable = mutableSetOf<String>()

        override fun readBytes(document: LocalDocument): ByteArray {
            if (document.id in unreadable) throw java.io.IOException("read failed")
            return files.getValue(document.id)
        }

        override fun cachedCopy(document: LocalDocument): File = temp.newFile().apply { writeBytes(readBytes(document)) }

        override fun saveCover(
            storyId: String,
            bytes: ByteArray,
            extension: String,
        ) = "file:///covers/$storyId.$extension".also { savedCovers += String(bytes) }
    }

    private companion object {
        val PICTURE = PageBox(0.1f, 0.2f, 0.9f, 0.7f)
    }

    private val noPdf =
        object : PdfPages {
            override val supported = true

            override fun text(file: File) = listOf("Chapter 1\nPdf one is a page of text long enough to count.\n\nChapter 2\nPdf two.")

            override fun firstPageImage(file: File) = "PAGE".toByteArray()

            override fun pictures(
                file: File,
                pages: List<Int>,
                textBoxes: (page: Int) -> List<PageBox>?,
                onPage: (done: Int) -> Unit,
            ) = emptyMap<Int, List<PageBox>>()

            override fun pictureImages(
                file: File,
                pictures: List<PagePicture>,
            ) = pictures.associateWith { "PAGE${it.page}".toByteArray() }

            override fun recognizer(file: File): PdfPageRecognizer = ScanRecognizer(emptyList())
        }

    /** A scan whose page [i] shows [pages][i], one line per text line. Counts the pages it recognized. */
    private class ScanRecognizer(
        val pages: List<String>,
    ) : PdfPageRecognizer {
        val recognized = mutableListOf<Int>()

        override val pageCount get() = pages.size

        override fun recognize(index: Int): List<OcrLine> {
            recognized += index
            return pages[index].lines().mapIndexed { line, text -> OcrLine(text, 100, 100 + line * 40, 900, 130 + line * 40) }
        }

        override fun close() = Unit
    }

    /** A PDF of scanned pages: no text layer, [recognizer] reads the images. */
    private fun scannedPdf(
        recognizer: ScanRecognizer,
        textLayer: Boolean = true,
    ) = object : PdfPages by noPdf {
        override val supported = textLayer

        override fun text(file: File) = recognizer.pages.map { "" }

        override fun recognizer(file: File): PdfPageRecognizer = recognizer
    }

    private val ocrDir by lazy { temp.newFolder("ocr") }

    private fun reader(pdf: PdfPages) = LocalNovelReader(files, pdf, PdfOcrCache(ocrDir))

    private val files =
        FakeFiles(
            mutableMapOf(
                "Saga/Chapter 10.txt" to "Chapter 10\n\nTen.".toByteArray(),
                "Saga/Chapter 2.txt" to "Two.".toByteArray(),
                "Saga/cover.jpg" to "JPG".toByteArray(),
                "Saga/notes.docx" to "skip".toByteArray(),
                "Saga/details.json" to """{"title":"The Saga","author":"Me","genre":"Drama, Quiet","status":"2"}""".toByteArray(),
                "Small Book.epub" to EpubFixtures.zip(),
                "Scan.pdf" to "pdf".toByteArray(),
                "readme.docx" to "skip".toByteArray(),
                "Art Only/cover.png" to "PNG".toByteArray(),
                "Mac Copy/._Book.epub" to "junk".toByteArray(),
            ),
        )
    private val reader by lazy { reader(noPdf) }

    @Test
    fun listsFoldersAndBookFilesInNaturalOrder() {
        val entries = reader.entries()

        assertEquals(listOf("Saga", "Scan.pdf", "Small Book.epub"), entries.map { it.name })
        val saga = entries.first()
        assertEquals(2, saga.books)
        assertEquals(listOf(LocalBookFormat.TEXT), saga.formats)
        assertEquals(LocalSourceUrls.story("Saga"), saga.storyUrl)
    }

    @Test
    fun aFolderNovelReadsItsFilesInOrderWithDetailsAndCover() {
        val novel = reader.novel("Saga")

        assertEquals("The Saga", novel.metadata.title)
        assertEquals("Me", novel.metadata.author)
        assertEquals(listOf("Drama", "Quiet"), novel.metadata.tags)
        assertEquals(PublicationStatus.completed, novel.metadata.publicationStatus)
        assertEquals(listOf("JPG"), files.savedCovers)
        assertEquals(listOf("Chapter 2", "Chapter 10"), novel.chapters.map { it.title })
        val first = requireNotNull(LocalSourceUrls.parse(novel.chapters[0].url))
        assertEquals(LocalAddress("Saga", "Chapter 2.txt"), first)
        assertEquals("<p>Two.</p>", reader.chapterHtml(first))
        assertEquals("<p>Ten.</p>", reader.chapterHtml(requireNotNull(LocalSourceUrls.parse(novel.chapters[1].url))))
    }

    @Test
    fun aBookFileIsANovelOfItsOwn() {
        val novel = reader.novel("Small Book.epub")

        assertEquals("The Small Book", novel.metadata.title)
        assertEquals("A. Writer", novel.metadata.author)
        assertEquals(listOf("PNG"), files.savedCovers)
        assertEquals(listOf("Chapter 1", "Chapter 2", "Chapter 3"), novel.chapters.map { it.title })
        val urls = novel.chapters.map { it.url }
        assertTrue(urls.none { it == LocalSourceUrls.story("Small Book.epub") })
        assertTrue(reader.chapterHtml(requireNotNull(LocalSourceUrls.parse(urls[1]))).contains("Two goes on."))

        val pdf = reader.novel("Scan.pdf")
        assertEquals(listOf("Chapter 1", "Chapter 2"), pdf.chapters.map { it.title })
        assertEquals("<p>Pdf two.</p>", reader.chapterHtml(requireNotNull(LocalSourceUrls.parse(pdf.chapters[1].url))))
    }

    @Test
    fun aRescanFindsNewFilesAndKeepsChapterIds() {
        val before = reader.novel("Saga").chapters
        files.files["Saga/Chapter 11.txt"] = "Eleven.".toByteArray()

        val after = reader.novel("Saga").chapters

        assertEquals(before.map { it.id }, after.take(2).map { it.id })
        assertEquals("Chapter 11", after.last().title)
    }

    @Test(expected = LocalEntryMissingException::class)
    fun aMissingNovelFailsClearly() {
        reader.novel("Gone")
    }

    @Test
    fun aScannedPdfIsRecognizedOnceWithProgress() {
        val scan = ScanRecognizer(listOf("Chapter 1\nScanned one.", "Chapter 2\nScanned two."))
        val statuses = mutableListOf<String>()

        val novel = reader(scannedPdf(scan)).novel("Scan.pdf") { statuses += it }

        assertEquals(listOf("Chapter 1", "Chapter 2"), novel.chapters.map { it.title })
        assertEquals(listOf("Recognizing text in \"Scan.pdf\": page 1 of 2", "Recognizing text in \"Scan.pdf\": page 2 of 2"), statuses)
        assertEquals(listOf(0, 1), scan.recognized)

        // A later rescan or chapter read (a new process: nothing parsed in memory) uses the saved text.
        val again = ScanRecognizer(listOf("", ""))
        val reread = reader(scannedPdf(again))
        assertEquals(novel.chapters.map { it.id }, reread.novel("Scan.pdf").chapters.map { it.id })
        assertEquals("<p>Scanned two.</p>", reread.chapterHtml(requireNotNull(LocalSourceUrls.parse(novel.chapters[1].url))))
        assertEquals(emptyList<Int>(), again.recognized)
    }

    @Test
    fun anInterruptedRecognitionResumesAtTheNextPage() {
        val scan = ScanRecognizer(listOf("Chapter 1\nOne.", "More of one.", "Chapter 2\nTwo."))
        val cancelling = reader(scannedPdf(scan))
        val error =
            runCatching {
                cancelling.novel("Scan.pdf") { status -> if (status.contains("page 2")) throw java.util.concurrent.CancellationException() }
            }.exceptionOrNull()
        assertTrue(error is java.util.concurrent.CancellationException)
        assertEquals(listOf(0), scan.recognized)

        val resumed = ScanRecognizer(scan.pages)
        reader(scannedPdf(resumed)).novel("Scan.pdf")
        assertEquals(listOf(1, 2), resumed.recognized)
    }

    @Test
    fun aScansTextPagesAreReadAndItsImagePagesRecognized() {
        val scan = ScanRecognizer(listOf("Chapter 1\nScanned one.", "unused", "Scanned on.", "Chapter 2\nScanned two."))
        val pdf =
            object : PdfPages by noPdf {
                override fun text(file: File) = listOf("", "Searchable text on this one page, long enough to count as text.", "", "")

                override fun recognizer(file: File): PdfPageRecognizer = scan
            }

        val novel = reader(pdf).novel("Scan.pdf")

        assertEquals(listOf(0, 2, 3), scan.recognized)
        assertTrue(reader(pdf).chapterHtml(requireNotNull(LocalSourceUrls.parse(novel.chapters[0].url))).contains("Searchable text"))
    }

    @Test
    fun aFailedRecognitionFailsTheScanInsteadOfSkippingTheBook() {
        files.files["Saga/Volume 2.pdf"] = "pdf".toByteArray()
        val failing =
            object : PdfPages by noPdf {
                override fun text(file: File) = listOf("")

                override fun recognizer(file: File): PdfPageRecognizer =
                    object : PdfPageRecognizer by ScanRecognizer(listOf("")) {
                        override fun recognize(index: Int): List<OcrLine> = throw LocalSourceException("Text recognition failed on page 1")
                    }
            }

        // Going on without the book would mark its chapters removed from the source.
        assertTrue(runCatching { reader(failing).novel("Saga") }.exceptionOrNull() is LocalSourceException)
    }

    @Test
    fun oldPhonesRecognizeEveryPage() {
        val scan = ScanRecognizer(listOf("Chapter 1\nOld one.", "Chapter 2\nOld two."))

        val novel = reader(scannedPdf(scan, textLayer = false)).novel("Scan.pdf")

        assertEquals(listOf("Chapter 1", "Chapter 2"), novel.chapters.map { it.title })
        assertEquals(listOf(0, 1), scan.recognized)
        assertNull(reader(scannedPdf(scan, textLayer = false)).entries().firstOrNull { it.name == "readme.docx" })
    }

    @Test
    fun aTextPdfsBlankPagesAreNotRecognized() {
        val scan = ScanRecognizer(listOf("Map label", "Map label", "Map label"))
        val pdf =
            object : PdfPages by noPdf {
                override fun text(file: File) =
                    listOf(
                        "Chapter 1\nText one, a whole page of the book's own text, long enough to count.",
                        "",
                        "Chapter 2\nText two, another page of the book's own text, long enough to count.",
                    )

                override fun recognizer(file: File): PdfPageRecognizer = scan
            }

        assertEquals(listOf("Chapter 1", "Chapter 2"), reader(pdf).novel("Scan.pdf").chapters.map { it.title })
        assertEquals(emptyList<Int>(), scan.recognized)
    }

    @Test
    fun aPdfsIllustrationPagesShowInTheirChapterWithoutChangingIds() {
        val pages =
            listOf(
                "Chapter 1\nText one, a whole page of the book's own text, long enough to count.",
                "",
                "Chapter 2\nText two, another page of the book's own text, long enough to count.",
            )
        val plain =
            object : PdfPages by noPdf {
                override fun text(file: File) = pages
            }
        val pictured =
            object : PdfPages by noPdf {
                override fun text(file: File) = pages

                override fun pictures(
                    file: File,
                    pages: List<Int>,
                    textBoxes: (page: Int) -> List<PageBox>?,
                    onPage: (done: Int) -> Unit,
                ) = mapOf(1 to listOf(PICTURE)).filterKeys { it in pages }
            }

        val before = reader(plain).novel("Scan.pdf").chapters
        val after = reader(pictured).novel("Scan.pdf").chapters
        val first = reader(pictured).chapterHtml(requireNotNull(LocalSourceUrls.parse(after[0].url)))
        val second = reader(pictured).chapterHtml(requireNotNull(LocalSourceUrls.parse(after[1].url)))

        assertEquals(before.map { it.id to it.title }, after.map { it.id to it.title })
        assertTrue(first.contains(dataUrl("image/jpeg", "PAGE1".toByteArray())))
        assertTrue(!second.contains("<img"))
    }

    @Test
    fun anImageOnlyPdfStillFailsAsHavingNoTextWithoutScanningInk() {
        var scannedInk = false
        val imageOnly =
            object : PdfPages by noPdf {
                override fun text(file: File) = listOf("", "", "")

                override fun pictures(
                    file: File,
                    pages: List<Int>,
                    textBoxes: (page: Int) -> List<PageBox>?,
                    onPage: (done: Int) -> Unit,
                ): Map<Int, List<PageBox>> {
                    scannedInk = true
                    return mapOf(1 to listOf(PICTURE), 2 to listOf(PICTURE))
                }
            }

        val error = runCatching { reader(imageOnly).novel("Scan.pdf") }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertTrue(!scannedInk)
    }

    @Test
    fun cancellingDuringIllustrationScanPropagatesCancellation() {
        val pdf =
            object : PdfPages by noPdf {
                override fun text(file: File) =
                    listOf(
                        "Chapter 1\nText one, a whole page of the book's own text, long enough to count.",
                        "",
                        "Chapter 2\nText two, another page of the book's own text, long enough to count.",
                    )

                override fun pictures(
                    file: File,
                    pages: List<Int>,
                    textBoxes: (page: Int) -> List<PageBox>?,
                    onPage: (done: Int) -> Unit,
                ): Map<Int, List<PageBox>> {
                    onPage(1)
                    return mapOf(1 to listOf(PICTURE))
                }
            }

        val error =
            runCatching {
                reader(pdf).novel("Scan.pdf") { status ->
                    if (status.contains("Finding pictures")) throw java.util.concurrent.CancellationException()
                }
            }.exceptionOrNull()

        assertTrue(error is java.util.concurrent.CancellationException)
    }

    @Test
    fun pdfChapterRendersMultipleIllustrationsInOneBatchAndSkipsEmptyChapters() {
        val batchedCalls = mutableListOf<List<Int>>()
        val pdf =
            object : PdfPages by noPdf {
                override fun text(file: File) =
                    listOf(
                        "Chapter 1\nText one, a whole page of the book's own text, long enough to count.",
                        "",
                        "",
                        "Chapter 2\nText two, another page of the book's own text, long enough to count.",
                    )

                override fun pictures(
                    file: File,
                    pages: List<Int>,
                    textBoxes: (page: Int) -> List<PageBox>?,
                    onPage: (done: Int) -> Unit,
                ) = mapOf(1 to listOf(PICTURE), 2 to listOf(PICTURE)).filterKeys { it in pages }

                override fun pictureImages(
                    file: File,
                    pictures: List<PagePicture>,
                ): Map<PagePicture, ByteArray> {
                    batchedCalls += pictures.map { it.page }
                    return pictures.associateWith { "PAGE${it.page}".toByteArray() }
                }
            }

        val r = reader(pdf)
        val chapters = r.novel("Scan.pdf").chapters
        val first = r.chapterHtml(requireNotNull(LocalSourceUrls.parse(chapters[0].url)))
        val second = r.chapterHtml(requireNotNull(LocalSourceUrls.parse(chapters[1].url)))

        assertEquals(listOf(listOf(1, 2)), batchedCalls)
        assertTrue(first.contains(dataUrl("image/jpeg", "PAGE1".toByteArray())))
        assertTrue(first.contains(dataUrl("image/jpeg", "PAGE2".toByteArray())))
        assertTrue(!second.contains("<img"))
    }

    @Test
    fun aPicturesTextStaysTextAndOnlyItsBoxIsCutOut() {
        val pages =
            listOf(
                "Chapter 1\nText one, a whole page of the book's own text, long enough to count.",
                "A page of words around a drawing, which the reader and TTS keep as text.",
                "Chapter 2\nText two, another page of the book's own text, long enough to count.",
            )
        val wanted = mutableListOf<PagePicture>()
        val pdf =
            object : PdfPages by noPdf {
                override fun text(file: File) = pages

                override fun textBoxes(file: File) = pages.map { listOf(PageBox(0.1f, 0.1f, 0.9f, 0.15f)) }

                override fun pictures(
                    file: File,
                    pages: List<Int>,
                    textBoxes: (page: Int) -> List<PageBox>?,
                    onPage: (done: Int) -> Unit,
                ) = mapOf(1 to listOf(PICTURE)).filterKeys { it in pages && textBoxes(it) != null }

                override fun pictureImages(
                    file: File,
                    pictures: List<PagePicture>,
                ): Map<PagePicture, ByteArray> {
                    wanted += pictures
                    return pictures.associateWith { "CROP${it.page}".toByteArray() }
                }
            }

        val r = reader(pdf)
        val html = r.chapterHtml(requireNotNull(LocalSourceUrls.parse(r.novel("Scan.pdf").chapters[0].url)))

        assertTrue(html.contains("which the reader and TTS keep as text."))
        assertTrue(html.contains(dataUrl("image/jpeg", "CROP1".toByteArray())))
        assertEquals(1, wanted.size)
        assertEquals(1, wanted[0].page)
        assertEquals(PICTURE.left, requireNotNull(wanted[0].box).left, 0.001f)
        assertEquals(PICTURE.bottom, requireNotNull(wanted[0].box).bottom, 0.001f)
    }

    @Test
    fun aPreviouslyDiscardedLineBetweenPicturesIsRecognizedAgainOnlyOnce() {
        val scan = ScanRecognizer(listOf("Chapter 1\nOpening words.", "Between the drawings."))
        val pdf =
            object : PdfPages by scannedPdf(scan, textLayer = false) {
                override fun recognizer(file: File) =
                    object : PdfPageRecognizer by scan {
                        override fun imageSize(index: Int) = 1000 to 250
                    }

                override fun pictures(
                    file: File,
                    pages: List<Int>,
                    textBoxes: (page: Int) -> List<PageBox>?,
                    onPage: (done: Int) -> Unit,
                ) = mapOf(1 to listOf(PageBox(0f, 0f, 1f, 0.38f), PageBox(0f, 0.55f, 1f, 1f))).filterKeys { it in pages }
            }
        val book = temp.newFile().apply { writeText("pdf") }
        val cache = PdfOcrCache(ocrDir).book(book)
        cache.saveBoxes(1, listOf(PageBox(0.1f, 0.4f, 0.9f, 0.52f)))
        val directory = ocrDir.listFiles()!!.single()
        directory.resolve("0.txt").writeText(scan.pages.first())
        directory.resolve("1.txt").writeText("")
        repeat(2) {
            val importer = reader(pdf)
            val chapter = importer.novel("Scan.pdf").chapters.first()
            val html = importer.chapterHtml(requireNotNull(LocalSourceUrls.parse(chapter.url)))
            val words = html.indexOf("Between the drawings.")
            assertTrue(html.indexOf("<img") in 0 until words && html.lastIndexOf("<img") > words)
        }
        assertEquals(listOf(1), scan.recognized)
    }

    @Test
    fun aScansWordsReadFromInsideAPictureAreLeftOut() {
        // Lines sit 40 px apart in a 1000 x 1000 image; the picture covers the second and third lines.
        val scan =
            object : PdfPageRecognizer by ScanRecognizer(
                listOf(
                    "Chapter 1\nThe first page of the scan has enough words to be read as text.",
                    "Words above the drawing stay.\nXq7 ~~ lI1\nzz ;; Il\nWords below the drawing stay too.",
                ),
            ) {
                override fun imageSize(index: Int) = 1000 to 1000
            }
        val pdf =
            object : PdfPages by noPdf {
                override val supported = false

                override fun recognizer(file: File): PdfPageRecognizer = scan

                override fun pictures(
                    file: File,
                    pages: List<Int>,
                    textBoxes: (page: Int) -> List<PageBox>?,
                    onPage: (done: Int) -> Unit,
                ) = mapOf(1 to listOf(PageBox(0.05f, 0.135f, 0.95f, 0.215f))).filterKeys { it in pages }
            }

        val r = reader(pdf)
        val html = r.chapterHtml(requireNotNull(LocalSourceUrls.parse(r.novel("Scan.pdf").chapters[0].url)))

        assertTrue(html.contains("Words above the drawing stay."))
        assertTrue(html.contains("Words below the drawing stay too."))
        assertTrue(!html.contains("Xq7") && !html.contains("zz ;;"))
        assertTrue(html.contains("<img"))
    }

    @Test
    fun aFolderWithoutBooksIsNotOffered() {
        assertNull(reader.entries().firstOrNull { it.name == "Art Only" })
        assertNull(reader.entries().firstOrNull { it.name == "Mac Copy" })
    }

    @Test
    fun aBookFileIsCompletedUnlessDetailsSayOtherwise() {
        assertEquals(PublicationStatus.completed, reader.novel("Small Book.epub").metadata.publicationStatus)
    }

    @Test
    fun anUnreadableBookIsSkippedButAFailedReadFailsTheScan() {
        files.files["Saga/Chapter 5.pdf"] = "pdf".toByteArray()
        val noText =
            object : PdfPages by noPdf {
                override fun text(file: File) = listOf("")
            }
        val skipping = reader(noText)
        assertEquals(listOf("Chapter 2", "Chapter 10"), skipping.novel("Saga").chapters.map { it.title })

        files.unreadable += "Saga/Chapter 2.txt"
        assertTrue(runCatching { reader(noPdf).novel("Saga") }.exceptionOrNull() is java.io.IOException)
    }

    @Test
    fun anEditedFileIsParsedAgain() {
        reader.novel("Saga")
        files.files["Saga/Chapter 2.txt"] = "Changed.".toByteArray()
        files.modified["Saga/Chapter 2.txt"] = 2

        val first = requireNotNull(LocalSourceUrls.parse(reader.novel("Saga").chapters[0].url))
        assertEquals("<p>Changed.</p>", reader.chapterHtml(first))
    }

    @Test
    fun namesSortNaturallyWithoutTheirExtensions() {
        val names = listOf("Chapter 12.txt", "Chapter 12.5.txt", "Chapter 13.txt", "Vol 1.epub", "Vol 1.5.epub", "chapter 2.txt")

        assertEquals(
            listOf("chapter 2.txt", "Chapter 12.txt", "Chapter 12.5.txt", "Chapter 13.txt", "Vol 1.epub", "Vol 1.5.epub"),
            names.sortedWith(LocalNames.natural),
        )
    }
}

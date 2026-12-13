package com.vinicius741.webnovelarchiver.source.local

import java.io.File
import java.io.IOException

/** A file or folder in the local folder. [id] is opaque to everything but [LocalLibraryFiles]. */
data class LocalDocument(
    val id: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
)

/** A local novel or chapter could not be read. Never retried automatically: a file does not fix itself. */
open class LocalSourceException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** The local folder is not chosen, or the app lost its access to it. */
class LocalFolderUnavailableException(
    message: String = "Choose your local folder again in Add story › Local folder.",
) : LocalSourceException(message)

/** The local folder no longer holds a novel's file or subfolder. */
class LocalEntryMissingException(
    name: String,
) : LocalSourceException("\"$name\" is no longer in your local folder.")

/** Read access to the folder the user chose for local novels (the device implementation uses the Storage Access Framework). */
interface LocalLibraryFiles {
    /** Remembers the folder at [treeUri] (a document tree the user picked) as the local folder. */
    fun setFolder(treeUri: String)

    /** The chosen folder's display name, or null when none is chosen or access was lost. */
    fun folderName(): String?

    /** The local folder's direct children. */
    fun listRoot(): List<LocalDocument>

    fun listChildren(directory: LocalDocument): List<LocalDocument>

    fun readBytes(document: LocalDocument): ByteArray

    /**
     * A local file with [document]'s bytes, for formats that need random access (EPUB, PDF). The
     * copy is reused while the document's size and modification time stay the same.
     */
    fun cachedCopy(document: LocalDocument): File

    /** Saves a novel's cover image and returns a URL the image loader can show. */
    fun saveCover(
        storyId: String,
        bytes: ByteArray,
        extension: String,
    ): String
}

/** Reads a PDF's text page by page, recognizes the text of scanned pages, and renders a cover from its first page. */
interface PdfPages {
    /** False when this device cannot read a PDF's text layer (it needs Android 15); every page is then recognized. */
    val supported: Boolean

    /** Each page's text layer: empty for a scanned page, which is only an image. */
    fun text(file: File): List<String>

    /** The first page as a JPEG, or null when it cannot be rendered. */
    fun firstPageImage(file: File): ByteArray?

    /**
     * Where each page's text-layer lines are, as page boxes: an empty list for a page without text.
     * Empty when the positions cannot be read (before Android 15).
     */
    fun textBoxes(file: File): List<List<PageBox>> = emptyList()

    /**
     * The pictures on each of [pages] (see [PdfPictures.find]), top to bottom; a page without any is
     * left out. [textBoxes] gives a page's text lines to leave out of the search, or null when they
     * are not known. [onPage] runs before each page so long books can report progress or throw to
     * cancel.
     */
    fun pictures(
        file: File,
        pages: List<Int>,
        textBoxes: (page: Int) -> List<PageBox>?,
        onPage: (done: Int) -> Unit = {},
    ): Map<Int, List<PageBox>>

    /** [pictures] as JPEGs sized for reading, leaving out any that cannot be rendered. */
    fun pictureImages(
        file: File,
        pictures: List<PagePicture>,
    ): Map<PagePicture, ByteArray>

    /** Opens [file] to recognize the text printed on its page images (OCR). */
    fun recognizer(file: File): PdfPageRecognizer
}

/** Recognizes the text on a PDF's page images, one page at a time. */
interface PdfPageRecognizer : java.io.Closeable {
    val pageCount: Int

    /** The lines of text found on page [index], in reading order. */
    fun recognize(index: Int): List<OcrLine>

    /** The size in pixels of the image [recognize] reads for page [index], which its line boxes use. */
    fun imageSize(index: Int): Pair<Int, Int>? = null
}

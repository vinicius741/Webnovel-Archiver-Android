package com.vinicius741.webnovelarchiver.source.local

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.RequiresApi
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import kotlin.math.sqrt

/**
 * PDF pages through the platform [PdfRenderer], which reads page text from Android 15 (API 35).
 * Scanned pages are rendered and read by ML Kit's on-device text recognizer (Latin script), whose
 * model ships inside the app: it works offline, without Google Play services, and only changes
 * when the app updates its ML Kit version.
 */
internal object AndroidPdfPages : PdfPages {
    private const val COVER_WIDTH_PX = 600
    private const val COVER_JPEG_QUALITY = 88
    private const val COVER_MAX_HEIGHT_PX = 1200

    /** Illustrations: sharp on a phone held upright, about 150-300 KB each. */
    private const val PICTURE_WIDTH_PX = 1200
    private const val PICTURE_MAX_HEIGHT_PX = 2400
    private const val PICTURE_JPEG_QUALITY = 82

    /** Measuring ink needs only a thumbnail. */
    private const val INK_WIDTH_PX = 200
    private const val INK_MAX_HEIGHT_PX = 400
    private const val LUMA_RED = 299
    private const val LUMA_GREEN = 587
    private const val LUMA_BLUE = 114
    private const val LUMA_SCALE = 1000

    /** About 3 megapixels: a novel page's letters come out 25-35 px tall, well above what ML Kit needs. */
    private const val OCR_PIXELS = 3_000_000.0
    private const val OCR_MAX_SIDE_PX = 4096

    override val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM

    override fun text(file: File): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            throw UnsupportedOperationException("Reading PDF text needs Android 15 or newer.")
        }
        return pageTexts(file)
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun pageTexts(file: File): List<String> =
        OpenPdf(file).use { pdf ->
            (0 until pdf.renderer.pageCount).map { index ->
                pdf.renderer.openPage(index).use { page -> page.textContents.joinToString("\n") { it.text } }
            }
        }

    override fun firstPageImage(file: File): ByteArray? = pageJpeg(file, 0, COVER_WIDTH_PX, COVER_MAX_HEIGHT_PX, COVER_JPEG_QUALITY)

    override fun pageImages(
        file: File,
        pages: List<Int>,
    ): Map<Int, ByteArray> {
        val unique = pages.distinct()
        if (unique.isEmpty()) return emptyMap()
        return withOpenPdf(file, emptyMap()) { pdf ->
            val result = LinkedHashMap<Int, ByteArray>(unique.size)
            unique.filter { it in 0 until pdf.renderer.pageCount }.forEach { index ->
                renderJpegOrNull(pdf.renderer, index, PICTURE_WIDTH_PX, PICTURE_MAX_HEIGHT_PX, PICTURE_JPEG_QUALITY)?.let {
                    result[index] = it
                }
            }
            result
        }
    }

    override fun inkShares(
        file: File,
        pages: List<Int>,
        onPage: (done: Int) -> Unit,
    ): Map<Int, Double> {
        if (pages.isEmpty()) return emptyMap()
        return withOpenPdf(file, emptyMap()) { pdf ->
            val result = LinkedHashMap<Int, Double>(pages.size)
            var done = 0
            pages.filter { it in 0 until pdf.renderer.pageCount }.forEach { index ->
                onPage(++done)
                pageInkShareOrNull(pdf.renderer, index)?.let { result[index] = it }
            }
            result
        }
    }

    private fun pageJpeg(
        file: File,
        index: Int,
        width: Int,
        maxHeight: Int,
        quality: Int,
    ): ByteArray? =
        withOpenPdf(file, null) { pdf ->
            if (index !in 0 until pdf.renderer.pageCount) return@withOpenPdf null
            renderJpegOrNull(pdf.renderer, index, width, maxHeight, quality)
        }

    @Suppress("TooGenericExceptionCaught")
    private inline fun <T> withOpenPdf(
        file: File,
        fallback: T,
        block: (OpenPdf) -> T,
    ): T =
        try {
            OpenPdf(file).use(block)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            fallback
        }

    @Suppress("TooGenericExceptionCaught")
    private fun pageInkShareOrNull(
        renderer: PdfRenderer,
        index: Int,
    ): Double? =
        try {
            val bitmap = render(renderer, index, INK_WIDTH_PX, INK_MAX_HEIGHT_PX)
            try {
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                for (i in pixels.indices) pixels[i] = luminance(pixels[i])
                PdfIllustrations.inkShare(pixels)
            } finally {
                bitmap.recycle()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    @Suppress("TooGenericExceptionCaught")
    private fun renderJpegOrNull(
        renderer: PdfRenderer,
        index: Int,
        width: Int,
        maxHeight: Int,
        quality: Int,
    ): ByteArray? =
        try {
            val bitmap = render(renderer, index, width, maxHeight)
            try {
                encodeJpeg(bitmap, quality)
            } finally {
                bitmap.recycle()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    private fun encodeJpeg(
        bitmap: Bitmap,
        quality: Int,
    ): ByteArray? =
        ByteArrayOutputStream().use { out ->
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                out.toByteArray().takeIf { it.isNotEmpty() }
            } else {
                null
            }
        }

    /** Page [index] on white, [width] pixels wide and keeping its shape up to [maxHeight]. */
    private fun render(
        renderer: PdfRenderer,
        index: Int,
        width: Int,
        maxHeight: Int,
    ): Bitmap =
        renderer.openPage(index).use { page ->
            val pageWidth = page.width.coerceAtLeast(1)
            val pageHeight = page.height.coerceAtLeast(1)
            val scaledHeight = width.toLong() * pageHeight / pageWidth
            val (bitmapWidth, bitmapHeight) =
                if (scaledHeight > maxHeight) {
                    (maxHeight.toLong() * pageWidth / pageHeight).toInt().coerceIn(1, width) to maxHeight
                } else {
                    width to scaledHeight.toInt().coerceAtLeast(1)
                }
            val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
            var rendered = false
            try {
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                rendered = true
            } finally {
                if (!rendered) bitmap.recycle()
            }
            bitmap
        }

    private fun luminance(color: Int): Int =
        (Color.red(color) * LUMA_RED + Color.green(color) * LUMA_GREEN + Color.blue(color) * LUMA_BLUE) / LUMA_SCALE

    override fun recognizer(file: File): PdfPageRecognizer = MlKitPageRecognizer(OpenPdf(file))

    /**
     * An open PDF. A file the renderer cannot open is a fact about the book (damaged, not a PDF, or
     * password-protected), so it is an [IllegalStateException] that skips this book; failing to open
     * the file itself stays an IOException that fails the scan.
     */
    private class OpenPdf(
        file: File,
    ) : Closeable {
        private val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer: PdfRenderer = openRenderer()

        private fun openRenderer(): PdfRenderer {
            var opened: PdfRenderer? = null
            try {
                opened = PdfRenderer(descriptor)
                return opened
            } catch (error: IOException) {
                throw IllegalStateException("This PDF is damaged or is not a PDF.", error)
            } catch (error: SecurityException) {
                throw IllegalStateException("This PDF is password-protected.", error)
            } finally {
                if (opened == null) descriptor.close()
            }
        }

        override fun close() {
            try {
                renderer.close()
            } finally {
                descriptor.close()
            }
        }
    }

    /**
     * Renders one page at a time; the ML Kit client is created only when a page needs recognizing.
     * A page that fails is a [LocalSourceException]: the scan fails rather than going on without the
     * book, which would mark its chapters removed.
     */
    private class MlKitPageRecognizer(
        private val pdf: OpenPdf,
    ) : PdfPageRecognizer {
        private var client: TextRecognizer? = null

        override val pageCount: Int get() = pdf.renderer.pageCount

        override fun recognize(index: Int): List<OcrLine> {
            val bitmap = render(index)
            try {
                val recognizer = client ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { client = it }
                val text =
                    try {
                        Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)))
                    } catch (error: ExecutionException) {
                        throw LocalSourceException("Text recognition failed on page ${index + 1}: ${error.cause?.message}", error)
                    } catch (error: CancellationException) {
                        // ML Kit's task, not the import's coroutine, was cancelled.
                        throw LocalSourceException("Text recognition stopped on page ${index + 1}", error)
                    }
                return text.textBlocks.flatMap { block ->
                    block.lines.map { line ->
                        // A line without a box takes its block's, so it still sorts near its neighbours.
                        val box = line.boundingBox ?: block.boundingBox
                        OcrLine(line.text, box?.left ?: 0, box?.top ?: 0, box?.right ?: 0, box?.bottom ?: 0)
                    }
                }
            } finally {
                bitmap.recycle()
            }
        }

        private fun render(index: Int): Bitmap =
            pdf.renderer.openPage(index).use { page ->
                // Page sizes are in points: about OCR_PIXELS whatever the page's size, keeping its shape.
                val pageWidth = page.width.coerceAtLeast(1)
                val pageHeight = page.height.coerceAtLeast(1)
                val scale =
                    minOf(sqrt(OCR_PIXELS / (pageWidth.toDouble() * pageHeight)), OCR_MAX_SIDE_PX.toDouble() / maxOf(pageWidth, pageHeight))
                val bitmap =
                    Bitmap.createBitmap(
                        (pageWidth * scale).toInt().coerceAtLeast(1),
                        (pageHeight * scale).toInt().coerceAtLeast(1),
                        Bitmap.Config.ARGB_8888,
                    )
                var rendered = false
                try {
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    rendered = true
                } finally {
                    if (!rendered) bitmap.recycle()
                }
                bitmap
            }

        override fun close() {
            try {
                client?.close()
            } finally {
                pdf.close()
            }
        }
    }
}

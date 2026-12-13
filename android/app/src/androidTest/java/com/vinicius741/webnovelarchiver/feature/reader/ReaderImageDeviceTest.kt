package com.vinicius741.webnovelarchiver.feature.reader

import android.graphics.Bitmap
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import com.vinicius741.webnovelarchiver.platform.WebViewSafety
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ReaderImageDeviceTest {
    @Test
    fun readerLoadsChapterImageOffline() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bytes = ByteArrayOutputStream()
        Bitmap.createBitmap(42, 20, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, bytes)
        val image = ReaderImage("image/png", bytes.toByteArray())
        val url = "wna-image://chapter/0"
        lateinit var reader: WebView
        instrumentation.runOnMainSync {
            reader = WebView(instrumentation.targetContext)
            WebViewSafety.applyReaderSettings(reader, enableTtsHighlight = true)
            reader.settings.blockNetworkLoads = true
            attachReaderClient(reader, mapOf(url to image))
            reader.loadDataWithBaseURL(null, "<img src='$url'>", "text/html", "utf-8", null)
        }
        try {
            val results = LinkedBlockingQueue<String>()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var width: String? = null
            while (width != "42" && System.nanoTime() < deadline) {
                instrumentation.runOnMainSync {
                    reader.evaluateJavascript("document.images[0]?.naturalWidth") { results.offer(it) }
                }
                width = results.poll(1, TimeUnit.SECONDS)
                if (width != "42") Thread.sleep(100)
            }
            assertEquals("42", width)
        } finally {
            instrumentation.runOnMainSync { WebViewSafety.destroy(reader) }
        }
    }
}

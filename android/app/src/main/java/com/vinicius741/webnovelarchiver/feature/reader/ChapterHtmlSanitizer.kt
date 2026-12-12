package com.vinicius741.webnovelarchiver.feature.reader

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist
import java.util.Locale

/**
 * Sanitizes downloaded chapter HTML before it is rendered in the reader WebView.
 *
 * The reader now runs with JavaScript enabled (required for TTS paragraph highlighting + tap-to-
 * start). Because chapter HTML comes from an untrusted source (Royal Road / Scribble Hub /
 * SpaceBattles), it is
 * first cleaned through a strict Jsoup [Safelist]: scripts, event handlers (`on*`), inline styles
 * that can carry payloads, `<iframe>`/`<object>`/`<embed>`, and other active content are stripped,
 * while the prose-bearing tags the reader needs (`p`, headings, `blockquote`, `li`, tables, `img`,
 * `figure`, `figcaption`, `a`, `br`, `span`, `div`) are preserved. `data-tts-group`,
 * `data-tts-groups`, and `class` are explicitly allowed so the TTS annotation pass can tag chunks
 * the highlight script reads back.
 *
 * This is a net hardening over the prior JS-off-but-unsanitized render: even with JS off, unsanitized
 * HTML could carry misleading markup; with sanitization, the only script that ever runs in the reader
 * is the one we inject ourselves.
 */
object ChapterHtmlSanitizer {
    private val safelist: Safelist =
        Safelist
            .relaxed()
            // PDF illustrations wrap their <img> in <figure class="wna-illustration">.
            .addTags("figure", "figcaption")
            // Preserve the structural classes the reader CSS + TTS annotation rely on.
            .addAttributes(":all", "class")
            // TTS chunk grouping attribute set by [TtsTextPreparation.prepareTtsAnnotatedHtml].
            .addAttributes(":all", "data-tts-group")
            .addAttributes(":all", "data-tts-groups")
            // `dir`/`lang` keep RTL/translated prose readable; both are inert attributes.
            .addAttributes(":all", "dir")
            .addAttributes(":all", "lang")
            .addProtocols("a", "href", "http", "https", "mailto")
            // Imported books carry their pictures inline; sanitize() restricts `data:` to base64 raster images.
            .addProtocols("img", "src", "data")
            .addEnforcedAttribute("a", "rel", "nofollow noopener")

    private const val MIN_INLINE_IMAGE_CHARS = 1024

    private val allowedDataImageHeaders =
        setOf(
            "data:image/jpeg;base64",
            "data:image/jpg;base64",
            "data:image/png;base64",
            "data:image/gif;base64",
            "data:image/webp;base64",
            "data:image/bmp;base64",
            "data:image/avif;base64",
        )

    /** Cleans [html] of all active content, returning safe body HTML for the reader WebView. */
    fun sanitize(html: String): String {
        if (html.isBlank()) return ""
        return sanitize(Jsoup.parseBodyFragment(html)) { it }
    }

    internal fun sanitize(
        document: Document,
        imageSource: (String) -> String,
    ): String {
        val cleaned = Cleaner(safelist).clean(document)
        // Keep only substantial base64 raster image data: URLs; tiny placeholders (forum smilies) and
        // non-raster types (SVG, HTML) lose their src so alt text shows safely instead.
        cleaned.body().select("img[src]").forEach { img ->
            val src = img.attr("src").trim { it <= ' ' }
            if (src.startsWith("data:", ignoreCase = true)) {
                if (isAllowedInlineImage(src)) img.attr("src", imageSource(src)) else img.removeAttr("src")
            }
        }
        return cleaned.body().html()
    }

    private fun isAllowedInlineImage(src: String): Boolean {
        val comma = src.indexOf(',')
        if (comma <= 0 || comma == src.lastIndex) return false
        if (src.substring(0, comma).lowercase(Locale.ROOT) !in allowedDataImageHeaders) return false
        var payloadChars = 0
        for (index in comma + 1 until src.length) {
            val ch = src[index]
            when {
                isBase64Char(ch) -> payloadChars++
                ch.isWhitespace() -> Unit
                else -> return false
            }
        }
        return payloadChars > 0 && comma + 1 + payloadChars >= MIN_INLINE_IMAGE_CHARS
    }

    private fun isBase64Char(ch: Char): Boolean = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '/' || ch == '='
}

package com.vinicius741.webnovelarchiver.feature.reader

import com.vinicius741.webnovelarchiver.cleanup.HtmlCleanup
import com.vinicius741.webnovelarchiver.cleanup.TtsTextPreparation
import com.vinicius741.webnovelarchiver.data.repository.AppRepository
import com.vinicius741.webnovelarchiver.data.repository.getTtsSession
import com.vinicius741.webnovelarchiver.domain.model.Chapter
import com.vinicius741.webnovelarchiver.domain.model.DisplayPreferences
import com.vinicius741.webnovelarchiver.domain.model.RegexCleanupRule
import com.vinicius741.webnovelarchiver.domain.model.Story
import com.vinicius741.webnovelarchiver.domain.model.TtsSession
import com.vinicius741.webnovelarchiver.domain.model.TtsSettings
import com.vinicius741.webnovelarchiver.feature.reader.ReaderContentRenderer.ReaderDocumentColors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.util.Base64

internal data class ReaderDocumentPalette(
    val normal: ReaderDocumentColors,
    val forcedDark: ReaderDocumentColors,
)

/** Complete immutable-enough Reader payload prepared before a WebView is created on main. */
internal data class ReaderDocument(
    val story: Story,
    val chapter: Chapter,
    val chapterIndex: Int,
    val annotated: TtsTextPreparation.TtsAnnotatedHtml,
    val formattedText: String,
    val display: DisplayPreferences,
    val persistedSession: TtsSession?,
    val colors: ReaderDocumentColors,
    val webViewHtml: String,
    val images: Map<String, ReaderImage>,
)

/**
 * Explicit preparation outcome: missing ids, a read failure, and success are distinct states
 * so the screen can render a message instead of an eternal spinner.
 */
internal sealed interface ReaderPreparation {
    data class Ready(
        val document: ReaderDocument,
    ) : ReaderPreparation

    data object Missing : ReaderPreparation

    data class Failed(
        val cause: Throwable,
    ) : ReaderPreparation
}

internal interface ReaderDocumentSource {
    fun story(id: String): Story?

    /** The downloaded chapter HTML, or null when it is not on disk. */
    suspend fun chapterHtml(chapter: Chapter): String?

    fun chapterStamp(chapter: Chapter): String? = chapter.content

    fun ttsSettings(): TtsSettings

    fun regexRules(): List<RegexCleanupRule>

    fun displayPreferences(): DisplayPreferences

    fun ttsSession(): TtsSession?
}

/** Separates Reader disk access and HTML parsing from the main-thread WebView attachment step. */
internal class ReaderDocumentPreparer(
    private val source: ReaderDocumentSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    @Volatile private var lastBody: ReaderBody? = null

    constructor(
        repository: AppRepository,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : this(RepositoryReaderDocumentSource(repository), ioDispatcher, computationDispatcher)

    suspend fun prepare(
        storyId: String,
        chapterId: String,
        palette: ReaderDocumentPalette,
    ): ReaderPreparation {
        val startedAt = System.nanoTime() / 1_000_000L
        val result =
            prepareInternal(storyId, chapterId, palette)
        com.vinicius741.webnovelarchiver.data.diagnostics.LocalDiagnostics.recordOperation(
            "reader_prepare",
            System.nanoTime() / 1_000_000L - startedAt,
            failed = result is ReaderPreparation.Failed,
        )
        return result
    }

    private suspend fun prepareInternal(
        storyId: String,
        chapterId: String,
        palette: ReaderDocumentPalette,
    ): ReaderPreparation {
        val input =
            try {
                withContext(ioDispatcher) {
                    val story = source.story(storyId) ?: return@withContext null
                    val chapterIndex = story.chapters.indexOfFirst { it.id == chapterId }
                    if (chapterIndex < 0) return@withContext null
                    val chapter = story.chapters[chapterIndex]
                    val rules = source.regexRules().toList()
                    val key = source.chapterStamp(chapter)?.let { ReaderKey(storyId, chapterId, it, rules) }
                    val cached = lastBody?.takeIf { key != null && it.key == key }
                    ReaderDocumentInput(
                        story = story,
                        chapter = chapter,
                        chapterIndex = chapterIndex,
                        body = cached ?: prepareBody(chapter, key, rules),
                        display = source.displayPreferences(),
                        persistedSession = source.ttsSession(),
                    )
                }
            } catch (error: java.io.IOException) {
                return ReaderPreparation.Failed(error)
            } ?: return ReaderPreparation.Missing

        return withContext(computationDispatcher) {
            val annotated = input.body.annotated
            val colors = if (input.display.readerDark) palette.forcedDark else palette.normal
            ReaderPreparation.Ready(
                ReaderDocument(
                    story = input.story,
                    chapter = input.chapter,
                    chapterIndex = input.chapterIndex,
                    annotated = annotated,
                    formattedText = input.body.formattedText,
                    images = input.body.images,
                    display = input.display,
                    persistedSession = input.persistedSession,
                    colors = colors,
                    webViewHtml =
                        readerWebViewHtml(input.story, input.chapter, input.chapterIndex, annotated, input.display.readerFontScale, colors),
                ),
            )
        }
    }

    private suspend fun prepareBody(
        chapter: Chapter,
        key: ReaderKey?,
        rules: List<RegexCleanupRule>,
    ): ReaderBody {
        val content = source.chapterHtml(chapter) ?: chapter.content
        return withContext(computationDispatcher) {
            val document = Jsoup.parseBodyFragment(ReaderContentRenderer.contentOrUndownloadedMessage(content))
            val images = mutableMapOf<String, ReaderImage>()
            val sanitized =
                ChapterHtmlSanitizer.sanitize(document) { src ->
                    val url = "wna-image://chapter/${images.size}"
                    val bytes = runCatching { Base64.getMimeDecoder().decode(src.substringAfter(',')) }.getOrNull()
                    if (bytes != null) images[url] = ReaderImage(src.substringAfter(':').substringBefore(';').lowercase(), bytes)
                    if (bytes == null) "" else url
                }
            val body =
                ReaderBody(
                    key,
                    TtsTextPreparation.prepareTtsAnnotatedHtml(sanitized, rules),
                    HtmlCleanup.htmlToFormattedText(document),
                    images,
                )
            if (key != null && content != null && content.length <= MAX_CACHED_CHARS) lastBody = body
            body
        }
    }

    private companion object {
        const val MAX_CACHED_CHARS = 24 * 1024 * 1024
    }
}

internal class ReaderImage(
    val mimeType: String,
    val bytes: ByteArray,
)

private data class ReaderKey(
    val storyId: String,
    val chapterId: String,
    val stamp: String,
    val rules: List<RegexCleanupRule>,
)

private class ReaderBody(
    val key: ReaderKey?,
    val annotated: TtsTextPreparation.TtsAnnotatedHtml,
    val formattedText: String,
    val images: Map<String, ReaderImage>,
)

/** The page the WebView loads: the annotated chapter with the read-along script, at [fontScale]. */
private fun readerWebViewHtml(
    story: Story,
    chapter: Chapter,
    chapterIndex: Int,
    annotated: TtsTextPreparation.TtsAnnotatedHtml,
    fontScale: Float,
    colors: ReaderDocumentColors,
): String =
    ReaderContentRenderer.document(
        chapter.title,
        annotated.annotatedHtml,
        fontScale,
        colors,
        includeTtsScript = true,
        frame = readerFrame(story, chapterIndex),
    )

/** This document at another text size (the reader settings change it while the page is open). */
internal fun ReaderDocument.withFontScale(fontScale: Float): ReaderDocument =
    copy(
        display = display.copy(readerFontScale = fontScale),
        webViewHtml = readerWebViewHtml(story, chapter, chapterIndex, annotated, fontScale, colors),
    )

/** The kicker above the chapter and what follows it: the next downloaded chapter, or why there is none. */
internal fun readerFrame(
    story: Story,
    chapterIndex: Int,
): ReaderContentRenderer.ReaderFrame {
    val later = story.chapters.drop(chapterIndex + 1)
    val next = later.firstOrNull { it.downloaded }
    return ReaderContentRenderer.ReaderFrame(
        kicker = "${story.title} · Chapter ${chapterIndex + 1}",
        nextChapterTitle = next?.title,
        endNote =
            when {
                later.isEmpty() -> "You're at the latest chapter."
                next == null -> "The next chapter isn't downloaded yet."
                else -> null
            },
    )
}

private data class ReaderDocumentInput(
    val story: Story,
    val chapter: Chapter,
    val chapterIndex: Int,
    val body: ReaderBody,
    val display: DisplayPreferences,
    val persistedSession: TtsSession?,
)

private class RepositoryReaderDocumentSource(
    private val repository: AppRepository,
) : ReaderDocumentSource {
    override fun story(id: String): Story? = repository.story(id)

    override suspend fun chapterHtml(chapter: Chapter): String? = repository.readChapter(chapter)

    override fun chapterStamp(chapter: Chapter): String? = chapter.content ?: repository.chapterTextStamp(chapter)

    override fun ttsSettings(): TtsSettings = repository.ttsSettings.get()

    override fun regexRules(): List<RegexCleanupRule> = repository.regexRules.get()

    override fun displayPreferences(): DisplayPreferences = repository.getDisplayPreferences()

    override fun ttsSession(): TtsSession? = repository.getTtsSession()
}

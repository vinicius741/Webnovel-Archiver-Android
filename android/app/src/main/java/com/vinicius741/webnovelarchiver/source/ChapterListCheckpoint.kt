package com.vinicius741.webnovelarchiver.source

import com.vinicius741.webnovelarchiver.domain.model.NovelMetadata
import com.vinicius741.webnovelarchiver.domain.model.SavedChapterListPage
import com.vinicius741.webnovelarchiver.source.network.NetworkRequestGate
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Lets a long chapter-list walk be watched, paced visibly and resumed. An import installs one in
 * the coroutine context around the sync, so the engine and every provider signature stay as they
 * are; a provider that reads its chapter list page by page (Ranobes) looks it up with [current]
 * and, when present:
 * - reads a page from [saved] instead of fetching it again, and [save]s each page it fetches,
 * - reports its [pages] progress,
 * - sends its page requests through [requestGate], so a long wait for the source's request budget
 *   shows as waiting instead of a frozen status line,
 * - calls [discard] when the pages it holds no longer add up, so the next attempt starts over.
 *
 * Without one (a sync from the story page, Updates), providers behave as before.
 */
class ChapterListCheckpoint(
    private val savedPages: Map<Int, SavedChapterListPage>,
    private val onSave: suspend (SavedChapterListPage) -> Unit,
    private val onPages: (pagesRead: Int, pageCount: Int, chaptersFound: Int, chaptersTotal: Int) -> Unit,
    private val onMetadata: (NovelMetadata) -> Unit,
    private val onDiscard: suspend () -> Unit,
    val requestGate: NetworkRequestGate? = null,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ChapterListCheckpoint> {
        suspend fun current(): ChapterListCheckpoint? = currentCoroutineContext()[Key]
    }

    fun saved(page: Int): SavedChapterListPage? = savedPages[page]

    suspend fun save(page: SavedChapterListPage) = onSave(page)

    fun pages(
        pagesRead: Int,
        pageCount: Int,
        chaptersFound: Int,
        chaptersTotal: Int,
    ) = onPages(pagesRead, pageCount, chaptersFound, chaptersTotal)

    /** The story's title and cover are known: the import card can name it. */
    fun metadata(metadata: NovelMetadata) = onMetadata(metadata)

    suspend fun discard() = onDiscard()
}

package com.vinicius741.webnovelarchiver.domain.model

/** Where an import from Add story stands. */
enum class StoryImportPhase {
    /** Waiting for another import from the same source to finish. */
    QUEUED,

    /** Reading the source. */
    RUNNING,

    /** Holding for the source's request budget before the next page. */
    WAITING,

    /** Stopped by the user, or by the app closing; resumes from the last saved page. */
    PAUSED,

    /** The source showed a check (Cloudflare, or a request lockout) only the user can pass. */
    NEEDS_VERIFICATION,

    /** Failed for another reason; Retry resumes from the last saved page. */
    FAILED,
}

/**
 * One story being added from a link. Persisted, so an import that takes many minutes (a Ranobes
 * novel of thousands of chapters reads its chapter list 25 at a time under a strict request budget)
 * survives leaving the app, pausing, and a source check, and resumes from the last page it saved.
 * [id] is the story id the import will create.
 */
data class StoryImport(
    val id: String,
    val url: String,
    val sourceId: String,
    val sourceName: String,
    val tabId: String? = null,
    val title: String? = null,
    val phase: StoryImportPhase = StoryImportPhase.QUEUED,
    /** The latest status line from the source. */
    val message: String = "",
    /** Chapter-list pages read (saved) so far, and how many the source lists; 0 while unknown. */
    val pagesRead: Int = 0,
    val pageCount: Int = 0,
    /** Chapters found so far, and how many the source says it has; 0 while unknown. */
    val chaptersFound: Int = 0,
    val chaptersTotal: Int = 0,
    /** While [phase] is WAITING: when the next request may go out. */
    val waitUntil: Long = 0L,
    val error: String? = null,
    /** When the first chapter-list page still saved was saved; 0 while none is. */
    val pagesSavedAt: Long = 0L,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/** One page of a paginated chapter list, saved so an interrupted walk resumes after it. */
data class SavedChapterListPage(
    val page: Int,
    val pageCount: Int,
    val totalCount: Int,
    val chapters: List<ChapterInfo>,
)

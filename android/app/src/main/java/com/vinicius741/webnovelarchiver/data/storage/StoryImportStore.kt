package com.vinicius741.webnovelarchiver.data.storage

import com.vinicius741.webnovelarchiver.domain.model.SavedChapterListPage
import com.vinicius741.webnovelarchiver.domain.model.StoryImport
import com.vinicius741.webnovelarchiver.domain.model.StoryImportPhase
import timber.log.Timber
import java.io.File

/**
 * The imports started from Add story (`imports.json`) and the chapter-list pages each has read
 * (`<import id>/page-<n>.json`, one small file a page, so saving a page never rewrites the others).
 * It lives beside the library root, not in it: an import is not library data, a backup never
 * carries it, and a restore that swaps the library root leaves it alone. The store is advisory:
 * a failed read is an empty list and a failed write is logged, never thrown into an import.
 */
class StoryImportStore(
    private val directory: File,
) {
    private val gson = SharedGson.plain
    private val importsFile = File(directory, "imports.json")

    @Synchronized
    fun loadImports(): List<StoryImport> {
        val raw = runCatching { importsFile.takeIf { it.exists() }?.readText() }.getOrNull() ?: return emptyList()
        return runCatching {
            gson
                .fromJson(raw, ImportsDocument::class.java)
                ?.imports
                .orEmpty()
                .mapNotNull { it.readable() }
        }.onFailure { Timber.w(it, "Story imports could not be read") }
            .getOrDefault(emptyList())
    }

    @Synchronized
    fun saveImports(imports: List<StoryImport>) {
        runCatching {
            directory.mkdirs()
            AtomicFileWrites.writeText(importsFile, gson.toJson(ImportsDocument(imports)))
        }.onFailure { Timber.w(it, "Story imports could not be saved") }
    }

    @Synchronized
    fun loadPages(importId: String): Map<Int, SavedChapterListPage> {
        val files = pagesDirectory(importId).listFiles { file -> PAGE_FILE.matches(file.name) }.orEmpty()
        return files
            .mapNotNull { file ->
                runCatching { gson.fromJson(file.readText(), SavedChapterListPage::class.java) }
                    .getOrNull()
                    ?.takeIf { it.isUsable() }
            }.associateBy { it.page }
    }

    @Synchronized
    fun savePage(
        importId: String,
        page: SavedChapterListPage,
    ) {
        runCatching {
            val dir = pagesDirectory(importId).apply { mkdirs() }
            AtomicFileWrites.writeText(File(dir, "page-${page.page}.json"), gson.toJson(page))
        }.onFailure { Timber.w(it, "Chapter list page %d of %s could not be saved", page.page, importId) }
    }

    /** Removes the page folders of imports no longer listed (one removed while its run was saving a page). */
    @Synchronized
    fun deleteOrphanPages(listed: Set<String>) {
        val keep = listed.map(::pagesDirectory).toSet()
        directory.listFiles { file -> file.isDirectory && file !in keep }.orEmpty().forEach { runCatching { it.deleteRecursively() } }
    }

    @Synchronized
    fun deletePages(importId: String) {
        runCatching { pagesDirectory(importId).deleteRecursively() }
    }

    /** Story ids are `<source>_<id>`; anything else a file name cannot hold is replaced. */
    private fun pagesDirectory(importId: String): File = File(directory, importId.replace(Regex("[^A-Za-z0-9_.-]"), "_"))

    private data class ImportsDocument(
        val imports: List<StoryImport>? = null,
        val format: String = "wna-story-imports",
        val version: Int = 1,
    )

    @Suppress("SENSELESS_COMPARISON") // Gson leaves a missing field null despite the Kotlin type.
    private fun SavedChapterListPage.isUsable(): Boolean =
        page >= 1 && pageCount >= page && totalCount >= 0 && chapters != null && chapters.none { it == null || it.url == null }

    /** An import as read, with a missing or unknown phase taken as paused; null when it names nothing. */
    @Suppress("SENSELESS_COMPARISON", "USELESS_ELVIS")
    private fun StoryImport.readable(): StoryImport? {
        if (id.isNullOrBlank() || url.isNullOrBlank() || sourceId.isNullOrBlank()) return null
        return copy(
            phase = phase ?: StoryImportPhase.PAUSED,
            sourceName = sourceName ?: sourceId,
            message = message ?: "",
        )
    }

    private companion object {
        val PAGE_FILE = Regex("""page-\d+\.json""")
    }
}

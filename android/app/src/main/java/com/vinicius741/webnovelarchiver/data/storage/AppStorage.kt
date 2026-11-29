package com.vinicius741.webnovelarchiver.data.storage

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.vinicius741.webnovelarchiver.cleanup.ChapterMarkupCompactor
import com.vinicius741.webnovelarchiver.cleanup.DefaultCleanup
import com.vinicius741.webnovelarchiver.cleanup.RegexRuleCleanup
import com.vinicius741.webnovelarchiver.data.repository.AppRepository
import com.vinicius741.webnovelarchiver.domain.download.DownloadJobTransitions
import com.vinicius741.webnovelarchiver.domain.download.FinishedJobCompaction
import com.vinicius741.webnovelarchiver.domain.metrics.MetricSnapshotPlanning
import com.vinicius741.webnovelarchiver.domain.metrics.PatreonCreatorPlanning
import com.vinicius741.webnovelarchiver.domain.model.AiSettings
import com.vinicius741.webnovelarchiver.domain.model.AppSettings
import com.vinicius741.webnovelarchiver.domain.model.Chapter
import com.vinicius741.webnovelarchiver.domain.model.ChapterFilterSettings
import com.vinicius741.webnovelarchiver.domain.model.DisplayPreferences
import com.vinicius741.webnovelarchiver.domain.model.DownloadJob
import com.vinicius741.webnovelarchiver.domain.model.DownloadJobStatus
import com.vinicius741.webnovelarchiver.domain.model.RegexCleanupRule
import com.vinicius741.webnovelarchiver.domain.model.SourceDownloadSettings
import com.vinicius741.webnovelarchiver.domain.model.Story
import com.vinicius741.webnovelarchiver.domain.model.StoryMetricHistory
import com.vinicius741.webnovelarchiver.domain.model.StoryMetricSnapshot
import com.vinicius741.webnovelarchiver.domain.model.Tab
import com.vinicius741.webnovelarchiver.domain.model.TtsSession
import com.vinicius741.webnovelarchiver.domain.model.TtsSettings
import com.vinicius741.webnovelarchiver.domain.model.TtsStoryPosition
import com.vinicius741.webnovelarchiver.domain.settings.PreferenceNormalization
import com.vinicius741.webnovelarchiver.domain.story.StoryNormalization
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.io.File
import java.lang.reflect.Type

/** Pre-import library/index snapshot used to roll back a failed JSON backup merge. */
internal data class JsonImportSnapshot(
    val index: File,
    val tabs: File,
    val storyDir: File,
    val hadIndex: Boolean,
    val hadTabs: Boolean,
    val preImportStoryFiles: Set<String>,
) {
    val root: File get() = index.parentFile ?: storyDir.parentFile ?: index
}

/**
 * Low-level file-based persistence. All JSON documents are written through [DurableJson] (AtomicFile
 * with a schema/app-version envelope); chapter HTML and EPUBs go through [AtomicFileWrites]
 * (write-temp + fsync + rename). Chapter paths are stored relative to [root] so backups/restores
 * and app data moves stay portable. Full backup restore is transactional (staging root + atomic
 * swap), keeping the previous data intact until the new tree is fully written and verified.
 *
 * Reliability R1 (storage durability) + R1.3 (relative chapter paths) + R7 (hardened restore) live
 * here; higher-level transactional/state-flow APIs live in [AppRepository].
 */
class AppStorage(
    context: Context,
    /** Package version embedded into every durable JSON envelope for future migrations. */
    internal val appVersion: String = appVersionOf(context),
) {
    internal val context: Context = context.applicationContext

    /** Compact: storage documents are parsed at every cold start; readers accept pretty files too. */
    internal val gson: Gson = SharedGson.plain
    internal val root = File(this.context.filesDir, "webnovel_archiver").apply { mkdirs() }
    internal val storyDir = File(root, "stories").apply { mkdirs() }
    internal val metricDir = File(root, "metrics").apply { mkdirs() }
    internal val chapterRoot = File(root, "novels").apply { mkdirs() }
    internal val epubRoot = File(root, "epubs").apply { mkdirs() }
    internal val covers = CoverStore(root, ::safeName)
    internal val characters = CharacterStore(root, ::safeName)
    internal val aiUsage = AiUsageFileStore(root, gson, appVersion)
    internal val backupRoot = File(root, BACKUPS_DIR_NAME).apply { mkdirs() }

    /**
     * Full-restore work directory (input ZIP copy, extraction, staged root). In filesDir, not
     * cacheDir: the extraction is renamed into the live root, and a tree moved out of cacheDir keeps
     * the cache group and setgid bit (Android would count the library as cache), while the system
     * may trim cacheDir mid-restore on a nearly full device. Startup recovery sweeps it.
     */
    internal val restoreRoot = File(this.context.filesDir, RestoreStartupRecovery.RESTORE_WORK_DIR_NAME).apply { mkdirs() }

    init {
        // Retired Chapter polish feature: its polished variants and drafts are unreachable now.
        File(root, RETIRED_CHAPTER_REWRITES_DIR).takeIf(File::exists)?.deleteRecursively()
    }

    /**
     * The ONLY rollback copy of the user's previous library. Durable app files, never cacheDir:
     * the OS may purge cache between swap phases, destroying the recovery path.
     */
    internal val preRestoreSnapshotDir = File(this.context.filesDir, "webnovel_restore_snapshot")
    internal val maintenanceCoordinator = MaintenanceCoordinator()
    val maintenanceState: StateFlow<MaintenanceState> = maintenanceCoordinator.state

    private val _storageHealth = MutableStateFlow(StorageHealthSnapshot())
    val storageHealth: StateFlow<StorageHealthSnapshot> = _storageHealth.asStateFlow()

    /** Backup/restore engine (Reliability R1.2 + R7). Delegated lazily to avoid constructing it for CRUD-only use. */
    private val backupRestore: BackupRestoreCoordinator by lazy { BackupRestoreCoordinator(this) }

    internal val libraryIndex = File(root, "library_index.json")
    private val settingsFile = File(root, "settings.json")
    private val sourceSettingsFile = File(root, "source_download_settings.json")
    private val chapterFilterFile = File(root, "chapter_filter_settings.json")
    private val displayPreferencesFile = File(root, "display_preferences.json")
    private val tabsFile = File(root, "tabs.json")
    private val sentencesFile = File(root, "sentence_removal.json")
    private val regexFile = File(root, "regex_cleanup_rules.json")
    private val queueFile = File(root, "download_queue.json")
    private val ttsFile = File(root, "tts_settings.json")
    private val sessionFile = File(root, "tts_session.json")
    private val ttsPositionsFile = File(root, "tts_positions.json")
    private val aiSettingsFile = File(root, "ai_settings.json")

    /**
     * One cached JSON document: owns read, normalize, atomic write, and the in-memory current
     * value. Every access synchronizes on the owning [AppStorage] (the same monitor the
     * maintenance coordinator and every other document use), writes reuse the shared envelope +
     * health fences, and on-disk bytes are unchanged from the hand-written getters/savers this
     * replaced. The value loads lazily on first access; [reload] refreshes it after a restore or
     * wipe replaced the storage root's contents.
     */
    internal inner class JsonDocument<T : Any>(
        val file: File,
        private val type: Type,
        private val default: () -> T,
        private val normalize: (T) -> T = { it },
        private val beforeWrite: (T) -> T = { it },
    ) {
        private val _state by lazy { MutableStateFlow(loadLocked()) }

        val state: StateFlow<T> get() = _state

        fun get(): T = _state.value

        fun set(value: T) {
            synchronized(this@AppStorage) {
                val normalized = normalize(beforeWrite(value))
                write(file, normalized)
                _state.value = normalized
            }
        }

        fun reload() {
            synchronized(this@AppStorage) { _state.value = loadLocked() }
        }

        private fun loadLocked(): T = normalize(readOfType(file, type) ?: default())
    }

    internal val settingsDoc =
        JsonDocument(settingsFile, typeOf<AppSettings>(), { AppSettings() }, PreferenceNormalization::appSettings)

    internal val sourceDownloadSettingsDoc =
        JsonDocument<Map<String, SourceDownloadSettings>>(
            sourceSettingsFile,
            typeOf<MutableMap<String, SourceDownloadSettings>>(),
            { mutableMapOf() },
            PreferenceNormalization::sourceDownloadSettings,
        )

    internal val chapterFilterSettingsDoc =
        JsonDocument(chapterFilterFile, typeOf<ChapterFilterSettings>(), {
            ChapterFilterSettings()
        }, PreferenceNormalization::chapterFilterSettings)

    internal val displayPreferencesDoc =
        JsonDocument(
            displayPreferencesFile,
            typeOf<DisplayPreferences>(),
            { DisplayPreferences() },
            PreferenceNormalization::displayPreferences,
        )

    internal val tabsDoc =
        JsonDocument<List<Tab>>(tabsFile, typeOf<MutableList<Tab>>(), { mutableListOf() }, beforeWrite = { tabs ->
            tabs.sortedBy { it.order }
        })

    internal val sentencesDoc =
        JsonDocument<List<String>>(sentencesFile, typeOf<MutableList<String>>(), { DefaultCleanup.sentences.toMutableList() })

    internal val regexRulesDoc =
        JsonDocument<List<RegexCleanupRule>>(regexFile, typeOf<MutableList<RegexCleanupRule>>(), {
            mutableListOf()
        }, RegexRuleCleanup::sanitizeRegexRules)

    internal val ttsSettingsDoc = JsonDocument(ttsFile, typeOf<TtsSettings>(), { TtsSettings() }, PreferenceNormalization::ttsSettings)

    internal val aiSettingsDoc = JsonDocument(aiSettingsFile, typeOf<AiSettings>(), { AiSettings() }, PreferenceNormalization::aiSettings)

    /** Per-story listening positions (`storyId → TtsStoryPosition`); same on-disk map as before it was cached. */
    internal val ttsPositionsDoc =
        JsonDocument<Map<String, TtsStoryPosition>>(ttsPositionsFile, typeOf<MutableMap<String, TtsStoryPosition>>(), { mutableMapOf() })

    private inline fun <reified T> typeOf(): Type = object : TypeToken<T>() {}.type

    /** Re-reads every cached document from disk; call after restore/import/clear replaced the root. */
    @Synchronized
    internal fun reloadJsonDocuments() {
        settingsDoc.reload()
        sourceDownloadSettingsDoc.reload()
        chapterFilterSettingsDoc.reload()
        displayPreferencesDoc.reload()
        tabsDoc.reload()
        sentencesDoc.reload()
        regexRulesDoc.reload()
        ttsSettingsDoc.reload()
        aiSettingsDoc.reload()
        ttsPositionsDoc.reload()
    }

    @Synchronized
    fun getLibrary(): MutableList<Story> {
        val ids = readLibraryIdsWithRecovery()
        return ids.mapNotNull { id -> readStory(storyFile(id)) }.toMutableList()
    }

    @Synchronized
    fun saveLibrary(stories: List<Story>) {
        readLibraryIdsWithRecovery()
        ensureHealthyForWrite(libraryIndex)
        stories.forEach { ensureHealthyForWrite(storyFile(it.id)) }
        stories.forEach { saveStoryOnly(it) }
        write(libraryIndex, stories.map { it.id })
    }

    @Synchronized
    fun getStory(id: String): Story? = readStory(storyFile(id))

    @Synchronized
    fun addOrUpdateStory(story: Story) {
        val ids = readLibraryIdsWithRecovery().toMutableList()
        ensureHealthyForWrite(libraryIndex)
        ensureHealthyForWrite(storyFile(story.id))
        var membershipChanged = false
        if (!ids.contains(story.id)) {
            ids.add(story.id)
            story.dateAdded = story.dateAdded ?: System.currentTimeMillis()
            membershipChanged = true
        } else {
            val existing = getStory(story.id)
            story.dateAdded = existing?.dateAdded ?: story.dateAdded
        }
        saveStoryOnly(story)
        // R21: the index only changes when membership changes — an existing-story update must not
        // rewrite it (one whole-library document per save, for nothing).
        if (membershipChanged) write(libraryIndex, ids)
    }

    /**
     * Reads the recorded metric-history for [id]. Returns an empty history when the file is absent
     * (a story that has never been synced since the trend feature shipped, or whose history was
     * deleted with the story).
     */
    @Synchronized
    fun getMetricHistory(id: String): StoryMetricHistory {
        val raw = read<StoryMetricHistory>(metricFile(id)) ?: return StoryMetricHistory(storyId = id)
        // Pin storyId from the lookup key so the returned model is authoritative about which story it
        // belongs to, regardless of what (or whether) the JSON stored for the field.
        return raw.copy(storyId = id)
    }

    /**
     * Appends one [snapshot] to the story's metric history under the storage monitor, applying the
     * same-day coalescing + downsampling retention from [MetricSnapshotPlanning]. The read-modify-
     * write is fully synchronized on this [AppStorage] (the same monitor the sync engine holds while
     * writing the story itself), so two concurrent syncs cannot interleave their history writes.
     */
    @Synchronized
    fun appendMetricSnapshot(
        id: String,
        snapshot: StoryMetricSnapshot,
    ) {
        val existing = getMetricHistory(id).snapshots
        val retained = MetricSnapshotPlanning.appendAndRetain(existing, snapshot)
        write(metricFile(id), StoryMetricHistory(storyId = id, snapshots = retained.toMutableList()))
    }

    /** Removes the Patreon measurements from [id]'s metric history; writes only when it held some. */
    @Synchronized
    fun stripPatreonHistory(id: String) {
        val stripped = PatreonCreatorPlanning.withoutPatreonMeasurements(getMetricHistory(id)) ?: return
        write(metricFile(id), stripped)
    }

    /** Removes the metric history for [id]; a no-op if it never existed. */
    @Synchronized
    fun deleteMetricHistory(id: String) {
        metricFile(id).delete()
    }

    @Synchronized
    fun deleteStory(id: String) {
        val ids = readLibraryIdsWithRecovery().filterNot { it == id }
        ensureHealthyForWrite(libraryIndex)
        ensureHealthyForWrite(storyFile(id))
        write(libraryIndex, ids)
        storyFile(id).delete()
        File(chapterRoot, safeName(id)).deleteRecursively()
        File(epubRoot, safeName(id)).deleteRecursively()
        // The generated cover is per-story too; drop it so it does not outlive the story.
        covers.deleteApplied(id)
        // Pending AI cover drafts (with their preview images) are per-story as well.
        covers.delete(id, keepHistory = false)
        // Found characters and their portraits belong to the novel as well.
        characters.deleteAll(id)
        // Drop the per-story trend history too so its file does not outlive the story.
        metricFile(id).delete()
        saveQueue(getQueue().filterNot { it.storyId == id })
    }

    @Synchronized
    fun clearAll() {
        // Backups survive: the confirm tells the user to make one first, and they live in here.
        root.listFiles()?.filter { it.canonicalPath != backupRoot.canonicalPath }?.forEach { it.deleteRecursively() }
        root.mkdirs()
        storyDir.mkdirs()
        metricDir.mkdirs()
        chapterRoot.mkdirs()
        epubRoot.mkdirs()
        backupRoot.mkdirs()
        // Restore-transaction leftovers live beside the root in filesDir; with a stuck journal a
        // stale snapshot could later be moved over this deliberately wiped library.
        File(context.filesDir, RestoreTransactionJournal.FILE_NAME).delete()
        preRestoreSnapshotDir.deleteRecursively()
        // Health fences are process-local; wipe them so recreated same-named documents can write again.
        _storageHealth.value = StorageHealthSnapshot()
        reloadJsonDocuments()
    }

    fun getTtsSession(): TtsSession? = read(sessionFile)

    fun saveTtsSession(session: TtsSession) = write(sessionFile, session)

    fun clearTtsSession() = maintenanceCoordinator.withStorageAccess(this) { sessionFile.delete() }

    /** Cached ([ttsPositionsDoc]): playback saves a position every few seconds, so it never re-reads the file. */
    fun getTtsStoryPositions(): Map<String, TtsStoryPosition> = ttsPositionsDoc.get()

    @Synchronized
    fun saveTtsStoryPosition(position: TtsStoryPosition) {
        ttsPositionsDoc.set(ttsPositionsDoc.get() + (position.storyId to position.copy()))
    }

    @Synchronized
    fun clearTtsStoryPosition(storyId: String) {
        val positions = ttsPositionsDoc.get()
        if (storyId in positions) ttsPositionsDoc.set(positions - storyId)
    }

    @Synchronized
    fun getQueue(): MutableList<DownloadJob> = readQueueFile() ?: mutableListOf()

    /** The stored queue with finished-job records expanded ([FinishedJobCompaction]); null when absent. */
    private fun readQueueFile(): MutableList<DownloadJob>? = read<MutableList<DownloadJob>>(queueFile)?.let(FinishedJobCompaction::expand)

    /** Stores [jobs] with each story's completed jobs collapsed into one compact record. */
    private fun writeQueueFile(jobs: List<DownloadJob>) = write(queueFile, FinishedJobCompaction.compact(jobs))

    /**
     * Recovers jobs left "downloading" by a killed process back to "pending". The whole
     * read-modify-write is one atomic, [Synchronized] operation: it reads and writes [queueFile]
     * directly instead of calling [getQueue]/[saveQueue], so a concurrent queue writer cannot
     * interleave between the read and the write and lose the recovery.
     */
    @Synchronized
    fun recoverInterruptedDownloads() {
        val jobs: MutableList<DownloadJob> = readQueueFile() ?: return
        var changed = false
        jobs.forEach { job ->
            if (DownloadJobTransitions.recoverInterrupted(job)) changed = true
        }
        if (changed) writeQueueFile(jobs)
    }

    /**
     * One-pass startup library load: reads the index and every story file once, applying the
     * same default coercion [readStory] applies per read, and reports which story documents
     * changed so the caller persists only those instead of rewriting the library.
     */
    internal class StartupLibraryLoad(
        val stories: List<Story>,
        val changedStoryIds: Set<String>,
    )

    @Synchronized
    internal fun loadLibraryForStartup(): StartupLibraryLoad {
        val ids = readLibraryIdsWithRecovery()
        val changed = mutableSetOf<String>()
        val stories =
            ids.mapNotNull { id ->
                val raw = read<Story>(storyFile(id)) ?: return@mapNotNull null
                val coerced = StoryNormalization.coerceDefaults(raw)
                if (coerced.changed) changed.add(id)
                coerced.story
            }
        return StartupLibraryLoad(stories, changed)
    }

    /** Persists only the startup pass's changed story documents; the index is untouched (R20/R21). */
    @Synchronized
    internal fun persistStartupStories(stories: List<Story>) {
        stories.forEach { story ->
            ensureHealthyForWrite(storyFile(story.id))
            saveStoryOnly(story)
        }
    }

    @Synchronized
    fun saveQueue(jobs: List<DownloadJob>) = writeQueueFile(jobs)

    /**
     * Snapshots the library index, every story file, and the tabs file into [dest], returning a
     * [JsonImportSnapshot] that [restoreJsonImportSnapshot] can use to roll a failed JSON import
     * back to its pre-import state. Intended for [BackupRestoreCoordinator.importBackupUri]: a
     * malformed or partial merge must never leave the library in a mixed state. The caller wraps
     * read+merge+write in the same `storage`
     * monitor and only restores on failure.
     */
    @Synchronized
    internal fun snapshotLibraryAndTabs(dest: File): JsonImportSnapshot {
        check(!dest.exists() || dest.deleteRecursively()) { "Could not clear stale JSON import snapshot" }
        check(dest.mkdirs() || dest.isDirectory) { "Could not create JSON import snapshot" }
        val indexSnap = File(dest, "library_index.json")
        val tabsSnap = File(dest, "tabs.json")
        val storySnapDir = File(dest, "stories").apply { mkdirs() }
        var hadIndex = false
        if (libraryIndex.exists()) {
            libraryIndex.copyTo(indexSnap, overwrite = true)
            hadIndex = true
        }
        var hadTabs = false
        if (tabsFile.exists()) {
            tabsFile.copyTo(tabsSnap, overwrite = true)
            hadTabs = true
        }
        val storyFiles = storyDir.listFiles().orEmpty().filter(File::isFile)
        storyFiles.forEach { file ->
            file.copyTo(File(storySnapDir, file.name), overwrite = true)
        }
        return JsonImportSnapshot(
            index = indexSnap,
            tabs = tabsSnap,
            storyDir = storySnapDir,
            hadIndex = hadIndex,
            hadTabs = hadTabs,
            preImportStoryFiles = storyFiles.mapTo(linkedSetOf(), File::getName),
        )
    }

    /**
     * Restores the library index, story files, and tabs captured by [snapshotLibraryAndTabs] back
     * to their pre-import state. Only files that existed at snapshot time are restored; story files
     * created by the failed import are removed so the library does not retain orphaned entries.
     */
    @Synchronized
    internal fun restoreJsonImportSnapshot(snapshot: JsonImportSnapshot): Boolean {
        // Atomic replacement keeps the current live document intact if rollback copying fails.
        return runCatching {
            if (snapshot.hadIndex) {
                replaceAtomically(snapshot.index, libraryIndex)
            } else {
                check(!libraryIndex.exists() || libraryIndex.delete()) { "Could not remove imported library index" }
            }
            if (snapshot.hadTabs) {
                replaceAtomically(snapshot.tabs, tabsFile)
            } else {
                check(!tabsFile.exists() || tabsFile.delete()) { "Could not remove imported tabs" }
            }
            // Restore old artifacts before removing import-created files.
            snapshot.storyDir.listFiles().orEmpty().filter(File::isFile).forEach { snap ->
                replaceAtomically(snap, File(storyDir, snap.name))
            }
            storyDir.listFiles().orEmpty().filter(File::isFile).forEach { current ->
                if (current.name !in snapshot.preImportStoryFiles) {
                    check(current.delete()) { "Could not remove imported story file ${current.name}" }
                }
            }
        }.onFailure {
            Timber.e(it, "JSON import rollback failed; snapshot was preserved for recovery")
        }.isSuccess
    }

    /**
     * Copies [source] onto [target] without first deleting [target]: writes to a sibling temp file,
     * then renames it over [target] (a near-atomic replace on the same filesystem). The live [target]
     * is only clobbered once the new bytes are fully on disk, so a mid-copy failure preserves it.
     */
    private fun replaceAtomically(
        source: File,
        target: File,
    ) {
        AtomicFileWrites.writeAtomically(target) { output ->
            source.inputStream().use { input -> input.copyTo(output) }
        }
        check(target.exists()) { "Could not restore ${target.name}" }
    }

    /** Removes a temporary import snapshot directory once the import has committed successfully. */
    internal fun discardJsonImportSnapshot(snapshot: JsonImportSnapshot) {
        snapshot.root.deleteRecursively()
    }

    /**
     * Atomic read-modify-write of the queue: [transform] runs under the storage monitor so the read
     * and the write cannot be interleaved by another queue writer (e.g. the download process loop).
     * Non-suspending and fast (one small JSON file), so callers on the main thread don't block on a
     * coroutine mutex. [AppRepository] uses this same `storage` monitor for its multi-document RMW
     * (story + queue together) via `synchronized(storage)`, so this method, the repository, and the
     * download engine all share one serialization point — there is no separate transaction mutex;
     * the JVM monitor on this [AppStorage] instance is the real lock.
     */
    @Synchronized
    fun mutateQueueInPlace(transform: (MutableList<DownloadJob>) -> List<DownloadJob>): List<DownloadJob> {
        val current = readQueueFile() ?: mutableListOf()
        val updated = transform(current)
        writeQueueFile(updated)
        return updated
    }

    /**
     * Atomically persists an enqueued [story] (with its status/lastUpdated already mutated by the
     * caller) together with the new [jobs] queue, under one storage monitor acquisition. This is the
     * enqueue equivalent of [mutateQueueInPlace]: the story save + queue save can't be interleaved by
     * a concurrent writer, and no coroutine mutex blocking is involved (Reliability R3 — single-owner
     * without ANR risk from [runBlocking] on the main thread).
     */
    @Synchronized
    fun saveEnqueue(
        story: Story,
        jobs: List<DownloadJob>,
    ) {
        addOrUpdateStory(story)
        writeQueueFile(jobs)
    }

    @Synchronized
    fun saveChapter(
        storyId: String,
        index: Int,
        chapter: Chapter,
        html: String,
    ): String {
        val file = chapterFile(storyId, index, chapter)
        AtomicFileWrites.writeText(file, html)
        return relativize(file)
    }

    /**
     * Copies a chapter file that lives in another story's folder into [storyId]'s folder under a
     * name derived from the chapter id, which index-based download names never use, and returns
     * the new relative path. Null when the source file is missing. An existing file is never
     * overwritten: two ids can sanitize to the same name (`a/b`, `a?b`), so a name already taken
     * by different text gets a numbered suffix, and one holding the same text is reused (a fold
     * re-run after a crash).
     */
    @Synchronized
    fun adoptChapterFile(
        storyId: String,
        chapter: Chapter,
    ): String? {
        val source = resolveChapterPath(chapter.filePath)?.let { File(it) }?.takeIf(File::exists) ?: return null
        val dir = File(chapterRoot, safeName(storyId)).apply { mkdirs() }
        val stem = "kept_${safeName(chapter.id).ifBlank { chapter.url.hashCode().toString() }}"
        val destination =
            generateSequence(0) { it + 1 }
                .map { suffix -> File(dir, if (suffix == 0) "$stem.html" else "${stem}_$suffix.html") }
                .first { candidate -> !candidate.exists() || sameContent(candidate, source) }
        if (source.canonicalPath == destination.canonicalPath || destination.exists()) return relativize(destination)
        // Streamed temp + fsync + rename: a failed copy must not truncate the destination, which a
        // direct copyTo(overwrite = true) could.
        AtomicFileWrites.copyAtomically(source, destination)
        return relativize(destination)
    }

    private fun sameContent(
        a: File,
        b: File,
    ): Boolean =
        a.canonicalPath == b.canonicalPath ||
            (a.isFile && b.isFile && a.length() == b.length() && a.readBytes().contentEquals(b.readBytes()))

    @Synchronized
    fun readChapter(chapter: Chapter): String? {
        chapter.content?.let { return it }
        return resolveChapterPath(chapter.filePath)?.let { File(it).takeIf(File::exists)?.readText() }
    }

    /**
     * Changes whenever the chapter's stored text may have changed (its size and modification time,
     * or its inline content), without reading the file; null when it has no text.
     */
    @Synchronized
    fun chapterTextStamp(chapter: Chapter): String? {
        chapter.content?.let { return "c${it.length}:${it.hashCode()}" }
        val file = resolveChapterPath(chapter.filePath)?.let(::File)?.takeIf(File::isFile) ?: return null
        return "f${file.length()}:${file.lastModified()}:${chapter.filePath}"
    }

    /** File-metadata availability check: no full chapter read just to test for content. */
    @Synchronized
    fun chapterAvailable(chapter: Chapter): Boolean =
        chapter.content != null || resolveChapterPath(chapter.filePath)?.let { File(it).isFile } == true

    /** Replaces an existing downloaded chapter while honoring portable relative storage paths. */
    @Synchronized
    fun overwriteChapter(
        chapter: Chapter,
        html: String,
    ): Boolean {
        val file = resolveChapterPath(chapter.filePath)?.let(::File)?.takeIf(File::exists) ?: return false
        AtomicFileWrites.writeText(file, html)
        return true
    }

    /**
     * Rewrites one chapter file through [compactor] under the storage lock, so a download or cleanup
     * writing the same file cannot interleave. Returns the bytes saved; 0 when nothing changed.
     */
    @Synchronized
    fun compactChapterFile(
        chapter: Chapter,
        compactor: ChapterMarkupCompactor,
    ): Long {
        val file = resolveChapterPath(chapter.filePath)?.let(::File)?.takeIf(File::isFile) ?: return 0
        return ChapterMarkupCompaction.compactFile(file, compactor)
    }

    /** Deletes one chapter file, refusing any path outside this story's chapter directory. */
    @Synchronized
    fun deleteChapterFile(
        storyId: String,
        stored: String?,
    ): Boolean {
        val file = resolveChapterPath(stored)?.let(::File)?.takeIf(File::isFile) ?: return false
        val parent = runCatching { file.canonicalFile.parentFile?.canonicalPath }.getOrNull() ?: return false
        val storyDir = runCatching { File(chapterRoot, safeName(storyId)).canonicalPath }.getOrNull() ?: return false
        return parent == storyDir && file.delete()
    }

    @Synchronized
    fun saveEpub(
        storyId: String,
        filename: String,
        bytes: ByteArray,
    ): File {
        val dir = File(epubRoot, safeName(storyId)).apply { mkdirs() }
        val file = File(dir, filename)
        AtomicFileWrites.writeBytes(file, bytes)
        return file
    }

    /**
     * Streams an EPUB to its final file (S5): [block] writes into an [OutputStream] backed by a temp
     * file, which is fsync'd and renamed into place on success. Lets EpubEngine stream the ZIP
     * chapter-by-chapter instead of building one big [ByteArrayOutputStream] in memory.
     */
    @Synchronized
    fun saveEpubStreamed(
        storyId: String,
        filename: String,
        block: (java.io.OutputStream) -> Unit,
    ): File {
        val dir = File(epubRoot, safeName(storyId)).apply { mkdirs() }
        val file = File(dir, filename)
        AtomicFileWrites.writeAtomically(file) { out -> block(out) }
        return file
    }

    /** Resolve a possibly-relative chapter/epub path to an absolute filesystem path. */
    fun resolveAbsolutePath(
        path: String?,
        checkExists: Boolean = true,
    ): File? {
        if (path.isNullOrBlank()) return null
        val direct = File(path)
        val resolved = if (direct.isAbsolute) direct else File(root, path)
        return resolved.takeIf { !checkExists || it.exists() }
    }

    /**
     * Lists every `.epub` file physically present for [storyId] under its per-story epub directory
     * (`webnovel_archiver/epubs/<safeName(storyId)>/`), oldest first. This is the source of truth for
     * the "Legacy EPUBs" screen: callers compare these absolute paths against [Story.epubPaths] to
     * separate currently-referenced files from orphans left behind by write-only regeneration (see
     * [com.vinicius741.webnovelarchiver.epub.EpubEngine.generate]). Returns an empty list when the
     * directory does not exist (a story that never generated an EPUB), never throws.
     */
    @Synchronized
    fun listEpubs(storyId: String): List<File> =
        File(epubRoot, safeName(storyId))
            .takeIf(File::exists)
            ?.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".epub", ignoreCase = true) }
            ?.sortedBy(File::lastModified)
            .orEmpty()

    /**
     * Deletes a single EPUB file for [storyId] located at [absolutePath]. Used by the Legacy EPUBs
     * screen to reclaim disk space from leftover files. Safety-checked at the storage boundary:
     * the target must be a real `.epub` file whose canonical parent is exactly this story's per-story
     * epub directory, which also defeats path-traversal (the canonical path must start with
     * [epubRoot]'s canonical path). Returns `true` only when the file was actually removed.
     */
    @Synchronized
    fun deleteEpubFile(
        storyId: String,
        absolutePath: String,
    ): Boolean {
        val file = File(absolutePath)
        if (!file.isFile || !file.name.endsWith(".epub", ignoreCase = true)) return false
        val storyEpubDir = File(epubRoot, safeName(storyId))
        // Canonicalize before comparing so `..`/symlink tricks can't escape the per-story directory.
        val canonicalParent = runCatching { file.parentFile?.canonicalPath }.getOrNull() ?: return false
        val canonicalRoot = runCatching { epubRoot.canonicalPath }.getOrNull() ?: return false
        val canonicalStoryDir = runCatching { storyEpubDir.canonicalPath }.getOrNull() ?: return false
        if (canonicalParent != canonicalStoryDir || !canonicalStoryDir.startsWith(canonicalRoot)) return false
        return file.delete()
    }

    // ──────────────────────────────────────────────────────────────────────────────
    // Backup / restore. The full implementation lives in
    // [BackupRestoreCoordinator] so this class stays focused on JSON CRUD + path resolution.
    // ──────────────────────────────────────────────────────────────────────────────

    fun exportFullBackup(onProgress: (String) -> Unit = {}): File = backupRestore.exportFullBackup(onProgress)

    fun importBackupUri(uri: Uri): String = backupRestore.importBackupUri(uri)

    fun importFullBackupUri(uri: Uri): String = backupRestore.importFullBackupUri(uri)

    private fun saveStoryOnly(story: Story) {
        story.totalChapters = story.chapters.size
        story.downloadedChapters = story.chapters.count { it.downloaded }
        write(storyFile(story.id), story)
    }

    private fun storyFile(id: String) = File(storyDir, "${safeName(id)}.json")

    internal fun metricFile(id: String) = File(metricDir, "${safeName(id)}.json")

    private fun chapterFile(
        storyId: String,
        index: Int,
        chapter: Chapter,
    ): File {
        val dir = File(chapterRoot, safeName(storyId)).apply { mkdirs() }
        val filename = "${index.toString().padStart(4, '0')}_${safeName(chapter.title).ifBlank { chapter.id }}.html"
        return File(dir, filename)
    }

    /**
     * Resolve a chapter path that may be either a legacy absolute path or a new relative path under
     * [root]. [readChapter] and [BackupRestoreCoordinator.collectFullBackupChapterFiles] both route
     * through this.
     */
    internal fun resolveChapterPath(stored: String?): String? {
        if (stored.isNullOrBlank()) return null
        val direct = File(stored)
        if (direct.isAbsolute) return stored
        val resolved = File(root, stored)
        return resolved.takeIf(File::exists)?.absolutePath
    }

    /** Read + coerce Gson defaults for a story document. */
    private fun readStory(file: File): Story? {
        val raw = read<Story>(file) ?: return null
        return StoryNormalization.coerceDefaults(raw).story
    }

    internal fun relativize(file: File): String = file.toRelativeString(root)

    private fun <T> readOfType(
        file: File,
        type: Type,
    ): T? = readResult(file) { DurableJson.readAtomicResultOfType<T>(file, gson, type) }

    private inline fun <reified T> read(file: File): T? = readResult(file) { DurableJson.readAtomicResult<T>(file, gson) }

    private fun <T> readResult(
        file: File,
        block: () -> DurableReadResult<T>,
    ): T? =
        maintenanceCoordinator.withStorageAccess(this) {
            when (val result = block()) {
                is DurableReadResult.Present -> {
                    // A successful decode means the document is readable again; drop sticky fences.
                    clearStorageIssues(file)
                    result.value
                }
                DurableReadResult.Absent -> null
                is DurableReadResult.Corrupt -> {
                    recordStorageIssue(
                        file,
                        StorageHealthKind.Corrupt,
                        "Document was quarantined after malformed JSON was detected",
                    )
                    null
                }
                is DurableReadResult.UnsupportedSchema -> {
                    recordStorageIssue(
                        file,
                        StorageHealthKind.UnsupportedSchema,
                        "Schema ${result.foundVersion} is not supported by schema ${result.supportedVersion}",
                    )
                    null
                }
                is DurableReadResult.IoFailure -> {
                    recordStorageIssue(file, StorageHealthKind.IoFailure, result.cause.message ?: "I/O failure")
                    null
                }
            }
        }

    private fun write(
        file: File,
        value: Any,
    ) {
        maintenanceCoordinator.withStorageAccess(this) {
            ensureHealthyForWrite(file)
            DurableJson.writeAtomic(file, gson, DurableJson.envelope(value, appVersion))
            clearStorageIssues(file)
        }
    }

    private fun ensureHealthyForWrite(file: File) {
        val blockedIssue =
            _storageHealth.value.issues.firstOrNull {
                it.document == file.name &&
                    it.kind in setOf(StorageHealthKind.UnsupportedSchema, StorageHealthKind.IoFailure)
            }
        check(blockedIssue == null) {
            "Refusing to overwrite unhealthy ${file.name}: ${blockedIssue?.detail}"
        }
    }

    internal fun recordStorageIssue(
        file: File,
        kind: StorageHealthKind,
        detail: String,
        recoveredStoryCount: Int = 0,
    ) {
        val issue = StorageHealthIssue(file.name, kind, detail, recoveredStoryCount)
        val retained = _storageHealth.value.issues.filterNot { it.document == issue.document && it.kind == issue.kind }
        _storageHealth.value = StorageHealthSnapshot(retained + issue)
    }

    internal fun clearStorageIssues(file: File) {
        val retained = _storageHealth.value.issues.filterNot { it.document == file.name }
        if (retained.size != _storageHealth.value.issues.size) {
            _storageHealth.value = StorageHealthSnapshot(retained)
        }
    }

    internal fun safeName(value: String): String = value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)

    companion object {
        /** Former `AiChapterRewriteStore` tree; also skipped when restoring older full backups. */
        internal const val RETIRED_CHAPTER_REWRITES_DIR = "chapter_rewrites"

        fun appVersionOf(context: Context): String =
            runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull() ?: "unknown"
    }
}

@Synchronized
internal fun AppStorage.readLibraryIdsWithRecovery(): List<String> {
    val result = DurableJson.readAtomicResult<List<String>>(libraryIndex, gson)
    if (result is DurableReadResult.Present) {
        clearStorageIssues(libraryIndex)
        return result.value.filter { it.isNotBlank() }.distinct()
    }

    when (result) {
        is DurableReadResult.Corrupt ->
            recordStorageIssue(libraryIndex, StorageHealthKind.Corrupt, "Library index was corrupt and quarantined")
        is DurableReadResult.UnsupportedSchema ->
            recordStorageIssue(
                libraryIndex,
                StorageHealthKind.UnsupportedSchema,
                "Library index schema ${result.foundVersion} is unsupported",
            )
        is DurableReadResult.IoFailure ->
            recordStorageIssue(libraryIndex, StorageHealthKind.IoFailure, result.cause.message ?: "I/O failure")
        DurableReadResult.Absent -> Unit
        is DurableReadResult.Present -> Unit
    }

    val storyFiles = storyDir.listFiles()?.toList().orEmpty()
    if (storyFiles.none { it.isFile && it.name.endsWith(".json") }) return emptyList()
    val recovery =
        LibraryIndexRecovery.scan(
            files = storyFiles,
            safeName = ::safeName,
            readStory = { file ->
                DurableJson.readAtomicResult<Story>(file, gson, quarantineOnCorruption = false).also { storyResult ->
                    when (storyResult) {
                        is DurableReadResult.Corrupt ->
                            recordStorageIssue(file, StorageHealthKind.Corrupt, "Story document is corrupt and was left untouched")
                        is DurableReadResult.UnsupportedSchema ->
                            recordStorageIssue(file, StorageHealthKind.UnsupportedSchema, "Story schema is unsupported")
                        is DurableReadResult.IoFailure ->
                            recordStorageIssue(file, StorageHealthKind.IoFailure, storyResult.cause.message ?: "I/O failure")
                        is DurableReadResult.Present -> clearStorageIssues(file)
                        DurableReadResult.Absent -> Unit
                    }
                }
            },
        )
    val recoveredIds = recovery.stories.map { it.id }
    // Persist a rebuilt index for recoverable cases so cold starts stop re-scanning. Leave an
    // UnsupportedSchema index untouched so a downgrade cannot clobber a newer on-disk shape.
    if (result !is DurableReadResult.UnsupportedSchema) {
        persistRecoveredLibraryIndex(recoveredIds)
    } else {
        recordStorageIssue(
            libraryIndex,
            StorageHealthKind.LibraryIndexRecovered,
            "Reconstructed an in-memory library index from valid story documents; unsupported index was not rewritten",
            recovery.stories.size,
        )
    }
    return recoveredIds
}

@Synchronized
internal fun AppStorage.persistRecoveredLibraryIndex(ids: List<String>) {
    // Drop sticky IoFailure/Corrupt fences for the index so intentional recovery can rewrite it.
    clearStorageIssues(libraryIndex)
    runCatching {
        maintenanceCoordinator.withStorageAccess(this) {
            DurableJson.writeAtomic(libraryIndex, gson, DurableJson.envelope(ids, appVersion))
        }
        recordStorageIssue(
            libraryIndex,
            StorageHealthKind.LibraryIndexRecovered,
            "Reconstructed and persisted library index from valid story documents",
            ids.size,
        )
    }.onFailure { error ->
        Timber.e(error, "Could not persist recovered library index")
        recordStorageIssue(
            libraryIndex,
            StorageHealthKind.LibraryIndexRecovered,
            "Reconstructed an in-memory library index from valid story documents; persistence failed",
            ids.size,
        )
        recordStorageIssue(libraryIndex, StorageHealthKind.IoFailure, error.message ?: "I/O failure")
    }
}

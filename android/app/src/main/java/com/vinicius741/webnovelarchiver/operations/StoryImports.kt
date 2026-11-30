package com.vinicius741.webnovelarchiver.operations

import com.vinicius741.webnovelarchiver.data.diagnostics.ActivityCategory
import com.vinicius741.webnovelarchiver.data.diagnostics.ActivityLog
import com.vinicius741.webnovelarchiver.data.storage.StoryImportStore
import com.vinicius741.webnovelarchiver.domain.model.StoryImport
import com.vinicius741.webnovelarchiver.domain.model.StoryImportPhase
import com.vinicius741.webnovelarchiver.domain.story.StoryImportPlanning
import com.vinicius741.webnovelarchiver.source.ChapterListCheckpoint
import com.vinicius741.webnovelarchiver.source.SourceRegistry
import com.vinicius741.webnovelarchiver.source.SourceUrlKind
import com.vinicius741.webnovelarchiver.source.network.NetworkRequestGate
import com.vinicius741.webnovelarchiver.source.network.SourceAccessBlockedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The story an import URL names. */
data class StoryImportTarget(
    val storyId: String,
    val url: String,
    val sourceId: String,
    val sourceName: String,
)

/** How an import ended, for the screen the user is on or a notification. */
sealed interface StoryImportEvent {
    val import: StoryImport

    data class Added(
        override val import: StoryImport,
        val result: ManualStorySyncResult,
    ) : StoryImportEvent

    data class NeedsVerification(
        override val import: StoryImport,
    ) : StoryImportEvent

    data class Failed(
        override val import: StoryImport,
    ) : StoryImportEvent
}

/** Why [StoryImports.start] did not add an import. */
sealed interface StoryImportStart {
    data class Started(
        val import: StoryImport,
    ) : StoryImportStart

    /** The story is already being imported; a stopped import was resumed. */
    data class AlreadyImporting(
        val import: StoryImport,
    ) : StoryImportStart

    data object Unsupported : StoryImportStart
}

/**
 * The imports started from Add story, run on the process scope so they outlive the screen and the
 * activity, persisted so they outlive the process, and observable so Add story and the ongoing
 * notification show where each one is: the page of the chapter list, the chapters found, a wait for
 * the source's request budget, a source check. Each import installs a [ChapterListCheckpoint] so a
 * provider that reads its chapter list page by page saves every page; pausing, a source check or the
 * app closing then costs nothing already read, and Resume (or Retry) carries on from the next page.
 *
 * One import runs per source at a time (they would share its request budget); the rest queue.
 */
class StoryImports(
    private val scope: CoroutineScope,
    private val store: StoryImportStore,
    /** Adds or syncs the story; progress may arrive on any thread. */
    private val run: suspend (url: String, tabId: String?, sourceId: String, progress: (String) -> Unit) -> ManualStorySyncResult,
    private val resolve: (String) -> StoryImportTarget? = ::defaultTarget,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    /** Called whenever an import starts running, to keep the process in the foreground. */
    private val onActive: () -> Unit = {},
    /** How an import ended while the app is away (a notification); it is shown again on return. */
    private val onAway: (StoryImportEvent) -> Unit = {},
) {
    private val state = MutableStateFlow<List<StoryImport>>(emptyList())
    private val mutableEvents = MutableSharedFlow<StoryImportEvent>(extraBufferCapacity = EVENT_BUFFER)
    private val jobs = HashMap<String, Job>()
    private val lock = Any()
    private val awayOutcomes = mutableListOf<StoryImportEvent>()
    private var loaded = false

    // One writer, off the caller's thread, always saving the latest list: an older snapshot can
    // never land after a newer one, and a tap never waits for the disk.
    private val persistSignals = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch { for (ignored in persistSignals) store.saveImports(state.value) }
    }

    /** Every import not yet added, oldest first. */
    val imports: StateFlow<List<StoryImport>> = state.asStateFlow()

    val events: SharedFlow<StoryImportEvent> = mutableEvents.asSharedFlow()

    /**
     * True while the app is on screen. How an import ended goes to [events] then; while away it goes
     * to [onAway] and is kept, and [events] gets it once the app is back (the notification may have
     * been refused, and an added story's download prompt waits for the user).
     */
    @Volatile var appVisible: Boolean = false
        set(value) {
            field = value
            if (!value) return
            val held = synchronized(lock) { awayOutcomes.toList().also { awayOutcomes.clear() } }
            held.forEach(mutableEvents::tryEmit)
        }

    /** An outcome the screen could not show after all (it went away first): keep it for the return. */
    fun holdForReturn(event: StoryImportEvent) {
        synchronized(lock) { awayOutcomes += event }
        onAway(event)
    }

    /**
     * Reads the saved imports once; every action does this first, so nothing saved can be overwritten
     * by an import started before the read. Ones that were running when the process ended come back
     * paused, and page folders of imports no longer listed are removed.
     */
    fun load() {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            state.value = StoryImportPlanning.afterRestart(store.loadImports())
        }
        persist()
        val listed = state.value.map { it.id }.toSet()
        scope.launch { store.deleteOrphanPages(listed) }
    }

    fun start(
        url: String,
        tabId: String?,
    ): StoryImportStart {
        load()
        val target = resolve(url.trim()) ?: return StoryImportStart.Unsupported
        val now = nowMillis()
        val import =
            StoryImport(
                id = target.storyId,
                url = target.url,
                sourceId = target.sourceId,
                sourceName = target.sourceName,
                tabId = tabId,
                phase = StoryImportPhase.QUEUED,
                createdAt = now,
                updatedAt = now,
            )
        // Check and add in one step, so two quick starts of one link cannot list it twice.
        val existing =
            synchronized(lock) {
                state.value.firstOrNull { it.id == target.storyId }.also { if (it == null) state.value += import }
            }
        if (existing != null) {
            if (existing.phase !in StoryImportPlanning.activePhases && existing.phase != StoryImportPhase.QUEUED) resume(existing.id)
            return StoryImportStart.AlreadyImporting(existing)
        }
        persist()
        record("import_started", import)
        schedule()
        return StoryImportStart.Started(import)
    }

    /** Stops an import after the page it is reading; what it read stays saved. */
    fun pause(id: String) {
        load()
        val paused =
            change(id) { current ->
                current
                    .takeIf { it.phase in StoryImportPlanning.activePhases || it.phase == StoryImportPhase.QUEUED }
                    ?.copy(phase = StoryImportPhase.PAUSED, message = "Paused", waitUntil = 0L)
            }
        if (paused != null) {
            cancelJob(id)
            record("import_paused", paused)
            // A run cancelled before it started never reaches its finally: hand its source on here.
            schedule()
        }
    }

    /** Queues a stopped import again; it continues from the last page it saved. */
    fun resume(id: String) {
        load()
        val resumed =
            change(id) { current ->
                current
                    .takeIf { it.phase !in StoryImportPlanning.activePhases && it.phase != StoryImportPhase.QUEUED }
                    ?.copy(phase = StoryImportPhase.QUEUED, message = "", error = null, waitUntil = 0L)
            }
        if (resumed != null) {
            record("import_resumed", resumed)
            schedule()
        }
    }

    /** Stops an import and forgets it with every page it read. */
    fun remove(id: String) {
        load()
        val removed = state.value.firstOrNull { it.id == id } ?: return
        mutate { list -> list.filterNot { it.id == id } }
        // The run no longer owns the import, so it saves no page after this delete; adding the same
        // link again starts with none.
        cancelJob(id)
        store.deletePages(id)
        record("import_removed", removed)
        schedule()
    }

    private fun schedule() {
        val starting =
            synchronized(lock) {
                StoryImportPlanning.toStart(state.value).filter { it.id !in jobs }.onEach { import ->
                    jobs[import.id] = scope.launch(start = CoroutineStart.LAZY) { runImport(import) }
                    replace(import.copy(phase = StoryImportPhase.RUNNING, message = "Starting...", updatedAt = nowMillis()))
                }
            }
        if (starting.isEmpty()) return
        persist()
        onActive()
        synchronized(lock) { starting.mapNotNull { jobs[it.id] } }.forEach { it.start() }
    }

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
    private suspend fun runImport(queued: StoryImport) {
        val id = queued.id
        // Every change this run makes checks that it is still the import's run: after a pause and an
        // immediate resume the cancelled run may still be unwinding beside the new one.
        val attempt = Run(id, currentCoroutineContext()[Job])
        try {
            val expired = queued.pagesSavedAt > 0L && StoryImportPlanning.savedPagesExpired(queued.pagesSavedAt, nowMillis())
            if (expired) discardPages(attempt)
            val checkpoint =
                ChapterListCheckpoint(
                    savedPages = if (expired) emptyMap() else store.loadPages(id),
                    onSave = { page ->
                        if (owns(attempt)) {
                            store.savePage(id, page)
                            attempt.active { if (it.pagesSavedAt == 0L) it.copy(pagesSavedAt = nowMillis()) else it }
                        }
                    },
                    onPages = { read, count, found, total ->
                        attempt.active { it.copy(pagesRead = read, pageCount = count, chaptersFound = found, chaptersTotal = total) }
                    },
                    onMetadata = { metadata -> attempt.active { it.copy(title = metadata.title.takeIf(String::isNotBlank) ?: it.title) } },
                    onDiscard = { discardPages(attempt) },
                    requestGate = gate(attempt),
                )
            val result =
                withContext(checkpoint) {
                    run(queued.url, queued.tabId, queued.sourceId) { message -> attempt.active { it.copy(message = message) } }
                }
            finish(attempt, result)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            fail(attempt, error)
        } finally {
            synchronized(lock) { if (jobs[id] === attempt.job) jobs.remove(id) }
            schedule()
        }
    }

    /** One run of one import, identified by its coroutine job. */
    private inner class Run(
        val id: String,
        val job: Job?,
    ) {
        /** Applies a progress change only while this is the import's run and it still runs, so a late callback cannot undo a pause. */
        fun active(transform: (StoryImport) -> StoryImport) {
            // The ownership check runs under the same lock as the change, so a pause and resume in
            // between cannot let this run write over the next one.
            change(id) { current -> current.takeIf { owns(this) && it.phase in StoryImportPlanning.activePhases }?.let(transform) }
        }
    }

    private fun owns(run: Run): Boolean = synchronized(lock) { jobs[run.id] === run.job }

    private fun discardPages(run: Run) {
        if (!owns(run)) return
        store.deletePages(run.id)
        run.active { it.copy(pagesRead = 0, pageCount = 0, chaptersFound = 0, chaptersTotal = 0, pagesSavedAt = 0L) }
    }

    /**
     * Shows a long wait for the source's request budget as waiting, with the time it ends, instead of a
     * status line that stops moving for minutes; pausing during it cancels the wait.
     */
    private fun gate(run: Run) =
        NetworkRequestGate { claim, readyAt ->
            // A loop: another user of the source (downloads, Updates) may take the slot as the wait ends.
            var until = readyAt()
            while (until - nowMillis() > StoryImportPlanning.VISIBLE_WAIT_MILLIS) {
                val waitUntil = until
                run.active { it.copy(phase = StoryImportPhase.WAITING, waitUntil = waitUntil) }
                sleep((until - nowMillis()).coerceAtLeast(0L))
                run.active { it.copy(phase = StoryImportPhase.RUNNING, waitUntil = 0L) }
                until = readyAt()
            }
            claim()
        }

    private fun finish(
        run: Run,
        result: ManualStorySyncResult,
    ) {
        val id = run.id
        val done =
            synchronized(lock) {
                if (!owns(run)) return
                state.value.firstOrNull { it.id == id }?.also { state.value = state.value.filterNot { listed -> listed.id == id } }
            } ?: return
        val added = done.copy(title = result.story.title, chaptersFound = result.story.chapters.size)
        persist()
        store.deletePages(id)
        record("import_finished", added)
        deliver(StoryImportEvent.Added(added, result))
    }

    private fun fail(
        run: Run,
        error: Throwable,
    ) {
        val id = run.id
        val blocked = error is SourceAccessBlockedException
        val failed =
            change(id) { current ->
                current.takeIf { owns(run) && it.phase in StoryImportPlanning.activePhases }?.copy(
                    phase = if (blocked) StoryImportPhase.NEEDS_VERIFICATION else StoryImportPhase.FAILED,
                    error = if (blocked) null else error.message ?: "The import failed",
                    waitUntil = 0L,
                )
            } ?: return
        ActivityLog.record(
            ActivityCategory.SYNC,
            if (blocked) "import_blocked" else "import_failed",
            "storyId" to id,
            "pagesRead" to failed.pagesRead,
            "pageCount" to failed.pageCount,
            "error" to error,
        )
        deliver(if (blocked) StoryImportEvent.NeedsVerification(failed) else StoryImportEvent.Failed(failed))
    }

    private fun deliver(event: StoryImportEvent) {
        if (appVisible) {
            mutableEvents.tryEmit(event)
            return
        }
        synchronized(lock) { awayOutcomes += event }
        onAway(event)
        // The app came back while this was being held: show it now rather than at the next return.
        if (appVisible) appVisible = true
    }

    /** Replaces import [id] with [transform]'s result (null leaves it), saves, and returns the new value. */
    private fun change(
        id: String,
        transform: (StoryImport) -> StoryImport?,
    ): StoryImport? {
        val changed =
            synchronized(lock) {
                val current = state.value.firstOrNull { it.id == id } ?: return null
                transform(current)?.copy(updatedAt = nowMillis())?.also(::replace)
            }
        if (changed != null) persist()
        return changed
    }

    private fun replace(import: StoryImport) {
        state.value = state.value.map { if (it.id == import.id) import else it }
    }

    private fun mutate(transform: (List<StoryImport>) -> List<StoryImport>) {
        synchronized(lock) { state.value = transform(state.value) }
        persist()
    }

    private fun persist() {
        // Nothing is written before the saved imports were read, or the write would lose them.
        if (synchronized(lock) { loaded }) persistSignals.trySend(Unit)
    }

    private fun cancelJob(id: String) {
        synchronized(lock) { jobs.remove(id) }?.cancel()
    }

    private fun record(
        event: String,
        import: StoryImport,
    ) = ActivityLog.record(
        ActivityCategory.SYNC,
        event,
        "storyId" to import.id,
        "title" to import.title,
        "source" to import.sourceId,
        "pagesRead" to import.pagesRead,
        "pageCount" to import.pageCount,
        "chapters" to import.chaptersFound,
    )

    private companion object {
        const val EVENT_BUFFER = 16

        fun defaultTarget(url: String): StoryImportTarget? {
            val match = SourceRegistry.resolve(url, SourceUrlKind.STORY) ?: return null
            val storyId = runCatching { match.provider.getStoryId(match.normalizedUrl) }.getOrNull() ?: return null
            return StoryImportTarget(storyId, match.normalizedUrl, match.provider.id, match.provider.name)
        }
    }
}

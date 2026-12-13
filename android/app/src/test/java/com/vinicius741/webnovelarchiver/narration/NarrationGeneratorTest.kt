package com.vinicius741.webnovelarchiver.narration

import com.vinicius741.webnovelarchiver.tts.TtsPcmClip
import com.vinicius741.webnovelarchiver.tts.TtsWavWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class NarrationGeneratorTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val voice = NarrationVoice("fake-engine", "v1", 1f, "Fake")
    private lateinit var store: NarrationStore
    private lateinit var queue: NarrationQueue
    private val source = FakeSource()
    private val synthesizers = FakeSynthesizers()
    private lateinit var generator: NarrationGenerator

    private class FakeSource : NarrationChapterSource {
        var sentences = listOf("First sentence.", "Second sentence.", "Third sentence.")
        var title: String? = "Chapter One"
        var exists = true
        var generation = 1L
        var free = Long.MAX_VALUE

        /** Runs before a read, so a test can change the text while a chapter is generating. */
        var beforeRead: (Int) -> Unit = {}
        private var reads = 0

        override suspend fun chapter(
            storyId: String,
            chapterId: String,
        ): NarrationChapterText? {
            beforeRead(reads++)
            return if (exists) NarrationChapterText("Story", "Chapter One", sentences, title) else null
        }

        override fun libraryGeneration(): Long = generation

        override fun freeBytes(): Long = free
    }

    private class FakeSynthesizers : NarrationSynthesizerFactory {
        val spoken = mutableListOf<String>()
        var failOn: String? = null
        var unavailable = false
        var onSpeak: (String) -> Unit = {}
        var onOpen: () -> Unit = {}
        var opened = 0
        var refits = 0

        /** Stand-ins for a narration server: where it generates, how many at once, and when it breaks. */
        var where: String? = null
        var inFlight = 1
        var problemOn: String? = null
        var speakDelayMs = 0L

        /** This sentence takes [slowMs] instead, like a long one among short ones. */
        var slowOn: String? = null
        var slowMs = 0L

        /** This sentence waits like one sent to a computer that stopped for memory: until cancelled. */
        var waitOn: String? = null
        val waiting = MutableStateFlow<String?>(null)
        var running = 0
        var maxRunning = 0

        override fun location(voice: NarrationVoice): String? = where

        override suspend fun open(voice: NarrationVoice): NarrationSynthesizer {
            if (unavailable) throw NarrationVoiceUnavailable("Engine missing")
            opened++
            onOpen()
            val openedAt = where
            val openedInFlight = inFlight
            return object : NarrationSynthesizer {
                override val voice = voice
                override val voiceKey = "fake|${voice.voiceId}"
                override val location = openedAt
                override val parallelism = openedInFlight
                override val waitingFor = waiting

                override suspend fun synthesize(
                    text: String,
                    output: File,
                ): TtsPcmClip? {
                    if (text == failOn) return null
                    if (text == problemOn) throw NarrationServerProblem("Can't reach Mac")
                    if (text == waitOn) {
                        waiting.value = "Mac is low on memory and has stopped generating"
                        try {
                            awaitCancellation()
                        } finally {
                            waiting.value = null
                        }
                    }
                    running++
                    maxRunning = maxOf(maxRunning, running)
                    try {
                        val takes = if (text == slowOn) slowMs else speakDelayMs
                        if (takes > 0) delay(takes)
                    } finally {
                        running--
                    }
                    spoken += text
                    onSpeak(text)
                    return TtsWavWriter.pcm16(FloatArray(2_400 + text.length) { 0.5f }, 24_000)
                }

                override suspend fun fitToDevice() {
                    refits++
                }

                override fun close() = Unit
            }
        }
    }

    @Before
    fun setUp() {
        val root = folder.newFolder()
        store = NarrationStore(root).apply { load() }
        queue = NarrationQueue(File(root, "queue.json")).apply { load() }
        generator = NarrationGenerator(store, queue, source, synthesizers)
    }

    private fun enqueue(jobVoice: NarrationVoice = voice): NarrationJob {
        queue.update {
            it.copy(
                jobs =
                    NarrationPlanning.enqueue(
                        it.jobs,
                        listOf(NarrationRequest("s", "c", jobVoice, NarrationOrigin.REGENERATE)),
                        { _, _ -> false },
                        false,
                        0L,
                    ) { "job-${it.jobs.size}" },
            )
        }
        return queue.state.value.jobs
            .last()
    }

    @Test
    fun generatesEverySentenceAndTheTitleThenPublishes() =
        runTest {
            val job = enqueue()
            generator.runJob(job)
            val pack = store.pack("s", "c")
            assertNotNull(pack)
            assertEquals(listOf("Chapter One", "First sentence.", "Second sentence.", "Third sentence."), synthesizers.spoken)
            assertEquals(3, pack!!.index.sentenceDurationsMs.size)
            assertTrue(pack.index.sentenceDurationsMs.all { it in 1..100 })
            assertNotNull(pack.index.titleDurationMs)
            assertTrue(
                queue.state.value.jobs
                    .isEmpty(),
            )
        }

    @Test
    fun aKilledJobResumesAtTheFirstMissingClip() =
        runTest {
            val job = enqueue()
            // Pausing after the second clip stands in for the process dying there.
            synthesizers.onSpeak = { if (it == "First sentence.") queue.update { doc -> doc.copy(paused = true) } }
            generator.runJob(job)
            assertNull(store.pack("s", "c"))
            synthesizers.spoken.clear()
            synthesizers.onSpeak = {}
            queue.update { it.copy(paused = false) }
            val restarted = NarrationGenerator(store, NarrationQueue(File(store.root, "queue.json")).apply { load() }, source, synthesizers)
            restarted.runJob(
                queue.state.value.jobs
                    .single(),
            )
            assertEquals(listOf("Second sentence.", "Third sentence."), synthesizers.spoken)
            assertNotNull(store.pack("s", "c"))
        }

    @Test
    fun textChangedWhileGeneratingIsNotPublished() =
        runTest {
            val job = enqueue()
            source.beforeRead = { read -> if (read == 1) source.sentences = listOf("First sentence.", "A new second sentence.") }
            generator.runJob(job)
            assertNull(store.pack("s", "c"))
            assertNull(
                queue.state.value.jobs
                    .single()
                    .version,
            )
            // The rerun regenerates from the new text and reuses nothing it cannot.
            generator.runJob(
                queue.state.value.jobs
                    .single(),
            )
            assertEquals(listOf("First sentence.", "A new second sentence."), store.pack("s", "c")!!.recipe.sentences)
        }

    @Test
    fun aRestoredLibraryDiscardsTheWork() =
        runTest {
            val job = enqueue()
            source.beforeRead = { read -> if (read == 1) source.generation = 2 }
            generator.runJob(job)
            assertNull(store.pack("s", "c"))
            assertFalse(
                store
                    .chapterDir("s", "c")
                    .listFiles()
                    .orEmpty()
                    .any { it.isDirectory },
            )
        }

    @Test
    fun aRemovedJobIsDroppedWithItsWork() =
        runTest {
            val job = enqueue()
            synthesizers.onSpeak = { if (it == "First sentence.") queue.update { doc -> doc.copy(jobs = emptyList()) } }
            generator.runJob(job)
            assertNull(store.pack("s", "c"))
            assertFalse(
                store
                    .chapterDir("s", "c")
                    .listFiles()
                    .orEmpty()
                    .any { it.isDirectory },
            )
        }

    @Test
    fun regeneratingInTheSameVoiceReusesUnchangedSentences() =
        runTest {
            generator.runJob(enqueue())
            synthesizers.spoken.clear()
            source.sentences = listOf("First sentence.", "Edited second sentence.", "Third sentence.")
            generator.runJob(enqueue())
            assertEquals(listOf("Edited second sentence."), synthesizers.spoken)
            assertEquals("Edited second sentence.", store.pack("s", "c")!!.recipe.sentences[1])
        }

    @Test
    fun reusedClipsAreCopiedAsStoredNotCompressedAgain() =
        runTest {
            val codec = FakeClipCodec()
            store = NarrationStore(folder.newFolder(), codec).apply { load() }
            generator = NarrationGenerator(store, queue, source, synthesizers)
            generator.runJob(enqueue())
            val first = store.pack("s", "c")!!
            assertEquals(NarrationStore.CODEC_AAC, first.index.codec)
            val firstClip = store.clipFile(first.dir, 0).readBytes()
            assertEquals(4, codec.encodes)
            source.sentences = listOf("First sentence.", "Edited second sentence.", "Third sentence.")
            generator.runJob(enqueue())
            val second = store.pack("s", "c")!!
            // Only the edited sentence is compressed; the rest are byte-for-byte copies.
            assertEquals(5, codec.encodes)
            assertArrayEquals(firstClip, store.clipFile(second.dir, 0).readBytes())
            assertEquals(NarrationStore.CODEC_AAC, second.index.codec)
            assertEquals(first.index.sentenceDurationsMs[0], second.index.sentenceDurationsMs[0])
        }

    @Test
    fun aReusedPcmClipFromAnOlderPackIsCompressedOnTheWay() =
        runTest {
            generator.runJob(enqueue())
            val legacy = store.pack("s", "c")!!
            assertEquals(NarrationStore.CODEC_PCM, legacy.index.codec)
            val codec = FakeClipCodec()
            store = NarrationStore(store.root, codec).apply { load() }
            generator = NarrationGenerator(store, queue, source, synthesizers)
            synthesizers.spoken.clear()
            source.sentences = listOf("First sentence.", "Edited second sentence.", "Third sentence.")
            generator.runJob(enqueue())
            assertEquals(listOf("Edited second sentence."), synthesizers.spoken)
            val pack = store.pack("s", "c")!!
            assertEquals(NarrationStore.CODEC_AAC, pack.index.codec)
            assertEquals(4, codec.encodes)
            assertEquals(legacy.index.sentenceDurationsMs[0], pack.index.sentenceDurationsMs[0])
        }

    @Test
    fun anotherVoiceRegeneratesEverything() =
        runTest {
            generator.runJob(enqueue())
            synthesizers.spoken.clear()
            generator.runJob(enqueue(voice.copy(voiceId = "v2", label = "Other")))
            assertEquals(4, synthesizers.spoken.size)
            assertEquals(
                "v2",
                store
                    .pack("s", "c")!!
                    .recipe.voice.voiceId,
            )
        }

    @Test
    fun anUnchangedChapterInTheSameVoiceIsDoneAtOnce() =
        runTest {
            generator.runJob(enqueue())
            val first = store.pack("s", "c")!!.dir
            synthesizers.spoken.clear()
            generator.runJob(enqueue())
            assertTrue(synthesizers.spoken.isEmpty())
            assertEquals(first, store.pack("s", "c")!!.dir)
        }

    @Test
    fun aSentenceThatKeepsFailingFailsTheJobAndKeepsTheRest() =
        runTest {
            synthesizers.failOn = "Second sentence."
            generator.runJob(enqueue())
            val job =
                queue.state.value.jobs
                    .single()
            assertEquals(NarrationJobState.FAILED, job.state)
            assertTrue(job.error!!.contains("Second sentence"))
            assertNull(store.pack("s", "c"))
        }

    @Test
    fun anUnavailableVoiceFailsWithoutSubstituting() =
        runTest {
            synthesizers.unavailable = true
            generator.runJob(enqueue())
            assertEquals(
                "Engine missing",
                queue.state.value.jobs
                    .single()
                    .error,
            )
            assertTrue(synthesizers.spoken.isEmpty())
        }

    @Test
    fun lowStoragePausesTheQueueInsteadOfFailing() =
        runTest {
            source.free = 1L
            generator.runJob(enqueue())
            val document = queue.state.value
            assertTrue(document.paused)
            assertEquals("Not enough storage", document.pauseReason)
            assertEquals(NarrationJobState.QUEUED, document.jobs.single().state)
        }

    @Test
    fun aMissingChapterDropsTheJob() =
        runTest {
            source.exists = false
            generator.runJob(enqueue())
            assertTrue(
                queue.state.value.jobs
                    .isEmpty(),
            )
        }

    @Test
    fun removalDuringTheFinalReadCannotPublish() =
        runTest {
            val job = enqueue()
            source.beforeRead = { read -> if (read == 1) queue.update { it.copy(jobs = emptyList()) } }
            generator.runJob(job)
            assertNull(store.pack("s", "c"))
            assertTrue(
                queue.state.value.jobs
                    .isEmpty(),
            )
            assertTrue(
                store
                    .chapterDir("s", "c")
                    .listFiles()
                    .orEmpty()
                    .none { it.isDirectory },
            )
        }

    @Test
    fun voiceReplacementDuringTheFinalReadKeepsTheNewRequest() =
        runTest {
            val job = enqueue()
            val replacement = voice.copy(voiceId = "v2")
            source.beforeRead = { read -> if (read == 1) enqueue(replacement) }
            generator.runJob(job)
            assertNull(store.pack("s", "c"))
            assertEquals(
                replacement,
                queue.state.value.jobs
                    .single()
                    .voice,
            )
            generator.runJob(
                queue.state.value.jobs
                    .single(),
            )
            assertEquals(replacement, store.pack("s", "c")!!.recipe.voice)
        }

    @Test
    fun pauseDuringTheFinalReadDefersPublicationUntilResume() =
        runTest {
            val job = enqueue()
            source.beforeRead = { read -> if (read == 1) queue.update { it.copy(paused = true) } }
            generator.runJob(job)
            assertNull(store.pack("s", "c"))
            assertEquals(1, queue.state.value.jobs.size)
            synthesizers.spoken.clear()
            queue.update { it.copy(paused = false) }
            generator.runJob(
                queue.state.value.jobs
                    .single(),
            )
            assertTrue(synthesizers.spoken.isEmpty())
            assertNotNull(store.pack("s", "c"))
        }

    @Test
    fun aFailedOldVoiceCannotFailItsReplacement() =
        runTest {
            val job = enqueue()
            val replacement = voice.copy(voiceId = "v2")
            synthesizers.onSpeak = {
                enqueue(replacement)
                error("Old voice failed")
            }
            generator.runJob(job)
            assertEquals(
                replacement,
                queue.state.value.jobs
                    .single()
                    .voice,
            )
            assertEquals(
                NarrationJobState.QUEUED,
                queue.state.value.jobs
                    .single()
                    .state,
            )
        }

    @Test
    fun workWaitsForTheForegroundServiceAndResumesAfterItReturns() =
        runTest {
            enqueue()
            val allowed = MutableStateFlow(false)
            val worker = NarrationGenerator(store, queue, source, synthesizers, generationAllowed = allowed)
            backgroundScope.launch { worker.runLoop() }
            runCurrent()
            assertTrue(synthesizers.spoken.isEmpty())
            synthesizers.onSpeak = { allowed.value = false }
            allowed.value = true
            runCurrent()
            assertEquals(listOf("Chapter One"), synthesizers.spoken)
            assertNull(store.pack("s", "c"))
            assertNull(worker.progress.value)
            synthesizers.onSpeak = {}
            allowed.value = true
            runCurrent()
            assertEquals(listOf("Chapter One", "First sentence.", "Second sentence.", "Third sentence."), synthesizers.spoken)
            assertNotNull(store.pack("s", "c"))
        }

    @Test
    fun progressShowsTheChapterWhileTheVoiceLoadsThenCountsSentences() =
        runTest {
            val seen = mutableListOf<NarrationProgress>()
            synthesizers.onSpeak = { generator.progress.value?.let(seen::add) }
            synthesizers.onOpen = { generator.progress.value?.let(seen::add) }
            generator.runJob(enqueue())
            assertTrue(seen.first().preparing)
            assertEquals("Chapter One", seen.first().chapterTitle)
            assertTrue(seen.drop(1).none { it.preparing })
            assertEquals(listOf(0, 1, 2, 3), seen.drop(1).map { it.done })
            assertTrue(seen.drop(1).all { it.total == 4 && it.chapterEtaMs != null })
        }

    @Test
    fun aLongChapterRefitsTheVoiceWithoutReopeningIt() =
        runTest {
            source.title = null
            source.sentences = (1..90).map { "Sentence $it." }
            generator.runJob(enqueue())
            assertEquals(1, synthesizers.opened)
            assertEquals(2, synthesizers.refits)
            assertNotNull(store.pack("s", "c"))
        }

    @Test
    fun movingAnotherJobFirstSwitchesAtTheNextSentenceAndTheFirstResumesWhereItStopped() =
        runTest {
            val first = enqueue()
            queue.update {
                it.copy(
                    jobs =
                        NarrationPlanning.enqueue(
                            it.jobs,
                            listOf(NarrationRequest("s", "c2", voice, NarrationOrigin.MANUAL)),
                            { _, _ -> false },
                            false,
                            0L,
                        ) { "other" },
                )
            }
            synthesizers.onSpeak =
                { if (it == "First sentence.") queue.update { doc -> doc.copy(jobs = NarrationPlanning.moveToTop(doc.jobs, "other")) } }
            generator.runJob(first)
            assertEquals(listOf("Chapter One", "First sentence."), synthesizers.spoken)
            assertNull(store.pack("s", "c"))
            assertNotNull(
                queue.state.value.jobs
                    .first { it.id == first.id }
                    .version,
            )
            synthesizers.spoken.clear()
            synthesizers.onSpeak = {}
            queue.update { it.copy(jobs = NarrationPlanning.moveToTop(it.jobs, first.id)) }
            generator.runJob(
                queue.state.value.jobs
                    .first(),
            )
            assertEquals(listOf("Second sentence.", "Third sentence."), synthesizers.spoken)
            assertNotNull(store.pack("s", "c"))
        }

    @Test
    fun aServerGeneratesSeveralSentencesAtOnceAndWritesThemInOrder() =
        runTest {
            // Each sentence is longer than the one before, and so is its fake clip: a swapped clip would show.
            source.sentences = (1..12).map { "Sentence ${"x".repeat(it * 10)}." }
            synthesizers.where = "mac"
            synthesizers.inFlight = 4
            synthesizers.speakDelayMs = 50
            generator.runJob(enqueue())
            val pack = store.pack("s", "c")!!
            assertEquals(4, synthesizers.maxRunning)
            assertEquals(13, synthesizers.spoken.size)
            val sizes = source.sentences.indices.map { store.readClip(store.clipFile(pack.dir, it))!!.pcm.size }
            assertEquals(sizes.sorted(), sizes)
            assertEquals(sizes.size, sizes.toSet().size)
        }

    @Test
    fun aLongSentenceDoesNotHoldBackTheSentencesBehindIt() =
        runTest {
            source.title = null
            source.sentences = (1..12).map { "Sentence ${"x".repeat(it * 10)}." }
            synthesizers.where = "mac"
            synthesizers.inFlight = 2
            synthesizers.speakDelayMs = 100
            synthesizers.slowOn = source.sentences.first()
            synthesizers.slowMs = 1_000
            var spokenBeforeTheLongOne = -1
            synthesizers.onSpeak = { if (it == synthesizers.slowOn) spokenBeforeTheLongOne = synthesizers.spoken.size - 1 }
            generator.runJob(enqueue())

            // The other slot kept working while the first sentence generated, as far ahead as is allowed (3 per slot).
            assertEquals(5, spokenBeforeTheLongOne)
            assertEquals(2, synthesizers.maxRunning)
            // 1,000 ms for the long sentence, then the last six two at a time; one pair at a time behind it would take 1,500.
            assertEquals(1_300L, testScheduler.currentTime)
            val pack = store.pack("s", "c")!!
            val sizes = source.sentences.indices.map { store.readClip(store.clipFile(pack.dir, it))!!.pcm.size }
            assertEquals(sizes.sorted(), sizes)
            assertEquals(sizes.size, sizes.toSet().size)
        }

    /** A computer for [NarrationPlacePool]: speaks after [speakMs], and drops off after [dropAfter] sentences. */
    private class PoolPlace(
        override val id: String,
        private val speakMs: Long,
        private val dropAfter: Int = Int.MAX_VALUE,
    ) : NarrationPlace {
        override val name = id
        override val slots = 2
        val spoken = mutableListOf<String>()

        override suspend fun connect(checkMemory: Boolean) {
            if (spoken.size >= dropAfter) throw NarrationServerProblem("Can't reach $id", transient = true)
        }

        override suspend fun synthesize(text: String): TtsPcmClip {
            delay(speakMs)
            if (spoken.size >= dropAfter) throw NarrationServerProblem("Lost the connection to $id", transient = true)
            spoken += text
            return TtsWavWriter.pcm16(FloatArray(2_400 + text.length) { 0.5f }, 24_000)
        }

        override fun close() = Unit
    }

    @Test
    fun computersSharingAChapterWriteItInOrderEvenWhenOneDrops() =
        runTest {
            source.sentences = (1..16).map { "Sentence ${"x".repeat(it * 10)}." }
            val fast = PoolPlace("bazzite", speakMs = 40)
            val slow = PoolPlace("mac", speakMs = 90, dropAfter = 3)
            val pooled =
                object : NarrationSynthesizerFactory {
                    override fun location(voice: NarrationVoice) = "mac,bazzite"

                    override suspend fun open(voice: NarrationVoice): NarrationSynthesizer =
                        NarrationPlacePool.open(voice, "fake|v1", "mac,bazzite", listOf(slow, fast), null, backgroundScope) {
                            testScheduler.currentTime
                        }
                }
            NarrationGenerator(store, queue, source, pooled).runJob(enqueue())

            val pack = store.pack("s", "c")!!
            assertEquals(3, slow.spoken.size)
            assertEquals(14, fast.spoken.size)
            val sizes = source.sentences.indices.map { store.readClip(store.clipFile(pack.dir, it))!!.pcm.size }
            assertEquals(sizes.sorted(), sizes)
            assertEquals(sizes.size, sizes.toSet().size)
            assertFalse(queue.state.value.paused)
        }

    @Test
    fun anUnreachableServerPausesTheQueueAndKeepsTheClips() =
        runTest {
            synthesizers.where = "mac"
            synthesizers.problemOn = "Second sentence."
            val job = enqueue()
            generator.runJob(job)
            val document = queue.state.value
            assertTrue(document.paused)
            assertTrue(document.pausedForServer)
            assertEquals("Can't reach Mac", document.pauseReason)
            assertEquals(NarrationJobState.QUEUED, document.jobs.single().state)
            assertNull(store.pack("s", "c"))
            // Resuming continues from the missing clips.
            synthesizers.problemOn = null
            synthesizers.spoken.clear()
            queue.update { it.copy(paused = false, pauseReason = null, pausedForServer = false) }
            generator.runJob(
                queue.state.value.jobs
                    .single(),
            )
            assertNotNull(store.pack("s", "c"))
            assertFalse(synthesizers.spoken.contains("First sentence."))
        }

    @Test
    fun pausingInterruptsASentenceWaitingOnAStoppedServer() =
        runTest {
            synthesizers.where = "mac"
            synthesizers.waitOn = "Second sentence."
            val job = enqueue()
            val run = launch { generator.runJob(job) }
            runCurrent()
            // The wait shows on the progress, and the chapter neither fails nor finishes.
            assertEquals("Mac is low on memory and has stopped generating", generator.progress.value?.waitingFor)
            assertTrue(run.isActive)
            queue.update { it.copy(paused = true) }
            runCurrent()
            // Pausing took effect during the wait, not after it; the clips so far are kept.
            assertFalse(run.isActive)
            assertEquals(
                NarrationJobState.QUEUED,
                queue.state.value.jobs
                    .single()
                    .state,
            )
            assertNull(store.pack("s", "c"))
            assertNull(synthesizers.waiting.value)
            assertEquals(listOf("Chapter One", "First sentence."), synthesizers.spoken)
        }

    @Test
    fun choosingAnotherPlaceSwitchesAtTheNextSentence() =
        runTest {
            synthesizers.where = "mac"
            synthesizers.onSpeak = { if (it == "First sentence.") synthesizers.where = null }
            generator.runJob(enqueue())
            assertNull(store.pack("s", "c"))
            assertEquals(listOf("Chapter One", "First sentence."), synthesizers.spoken)
            // The rerun reopens on the phone and finishes the rest.
            synthesizers.spoken.clear()
            generator.runJob(
                queue.state.value.jobs
                    .single(),
            )
            assertEquals(listOf("Second sentence.", "Third sentence."), synthesizers.spoken)
            assertEquals(2, synthesizers.opened)
            assertNotNull(store.pack("s", "c"))
        }

    @Test
    fun clipEncodingRunsOffTheDispatchLoopWithoutHoldingAServerSlot() =
        runTest {
            val encodeStarted = CompletableDeferred<Unit>()
            val allowEncodeFinish = CountDownLatch(1)
            val slowCodec =
                object : NarrationClipCodec {
                    override fun supports(sampleRate: Int) = true

                    override fun encode(clip: TtsPcmClip): NarrationEncodedClip {
                        encodeStarted.complete(Unit)
                        allowEncodeFinish.await(5, TimeUnit.SECONDS)
                        return NarrationEncodedClip(
                            NarrationClipFormat.CODEC_AAC_LC,
                            clip.sampleRate,
                            clip.frames,
                            0,
                            byteArrayOf(1),
                            listOf(clip.pcm),
                        )
                    }

                    override fun decode(clip: NarrationEncodedClip) = clip.units.firstOrNull() ?: ByteArray(0)
                }
            val encodedStore = NarrationStore(folder.newFolder("encoded"), slowCodec).apply { load() }
            val encodeExecutor = Executors.newFixedThreadPool(2)
            val encodeDispatcher = encodeExecutor.asCoroutineDispatcher()
            try {
                val secondStarted = CompletableDeferred<Unit>()
                source.title = null
                source.sentences = listOf("First.", "Second.")
                synthesizers.where = "bazzite"
                synthesizers.inFlight = 1
                synthesizers.onSpeak = { if (it == "Second.") secondStarted.complete(Unit) }
                val asyncGenerator = NarrationGenerator(encodedStore, queue, source, synthesizers, encodeContext = encodeDispatcher)
                val job = enqueue()
                val run = launch { asyncGenerator.runJob(job) }
                encodeStarted.await()
                // Even with 1 slot and clip 0 still encoding, clip 1 must already have been dispatched.
                secondStarted.await()
                allowEncodeFinish.countDown()
                run.join()
                assertNotNull(encodedStore.pack("s", "c"))
            } finally {
                allowEncodeFinish.countDown()
                encodeDispatcher.close()
                encodeExecutor.shutdownNow()
            }
        }
}

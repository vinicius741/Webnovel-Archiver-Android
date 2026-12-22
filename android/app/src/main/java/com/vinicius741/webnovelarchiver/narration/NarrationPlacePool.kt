package com.vinicius741.webnovelarchiver.narration

import com.vinicius741.webnovelarchiver.tts.TtsPcmClip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File

/**
 * Where Kokoro chapters generate: [servers] share each chapter's sentences, and with [phoneFallback]
 * this phone takes over while none of them can generate. No servers means this phone alone.
 */
internal data class NarrationPlaces(
    val servers: List<NarrationServer> = emptyList(),
    val phoneFallback: Boolean = false,
) {
    /** Changes whenever the chosen computers, their addresses or tokens, or the fallback change; null on this phone. */
    val locationKey: String?
        get() =
            if (servers.isEmpty()) {
                null
            } else {
                (servers.map { it.locationKey } + listOfNotNull(PHONE_KEY.takeIf { phoneFallback })).joinToString(",")
            }

    private companion object {
        const val PHONE_KEY = "phone"
    }
}

/** What a sentence queued for this phone returns when a computer came back while it waited its turn. */
private object BackToComputers

/** One computer in a [NarrationPlacePool]. */
internal interface NarrationPlace {
    /** The server's id, for its measured speed. */
    val id: String
    val name: String

    /** Sentences it takes at once right now. */
    val slots: Int

    /**
     * Connects (again), and with [checkMemory] also checks it is not stopped for memory. Throws
     * [NarrationServerProblem] while it cannot generate.
     */
    suspend fun connect(checkMemory: Boolean)

    /**
     * Speaks [text]; null when it could not generate this one sentence. Throws [NarrationServerBusy]
     * while it holds back for memory, and [NarrationServerProblem] when it cannot be used.
     */
    suspend fun synthesize(text: String): TtsPcmClip?

    fun close()
}

/**
 * Several computers generating one chapter together. Each sentence goes to whichever computer has a
 * free slot, so the generator sees one synthesizer that runs the sum of their sentences at once and
 * still writes clips in order.
 *
 * A computer that cannot be reached is set aside and its sentence goes to another; it is checked
 * again in the background (after 15 s, then less often) and rejoins when it answers. One short of
 * memory (`503`) is left alone for as long as it asks. With a [phone] fallback, this phone generates
 * while every computer is out, until one is back. Without it, generation waits for one to answer again
 * (the phone changing Wi-Fi, a router restarting), checking every few seconds, and stops with a
 * [NarrationServerProblem] (which pauses the queue) only after [MAX_UNREACHABLE_WAIT_MS], or at once
 * for a problem waiting cannot fix (a wrong token). Computers that all stopped for memory are waited
 * for [MAX_STOPPED_WAIT_MS].
 */
internal class NarrationPlacePool private constructor(
    override val voice: NarrationVoice,
    override val voiceKey: String,
    override val location: String,
    places: List<NarrationPlace>,
    private val phone: (suspend () -> NarrationSynthesizer)?,
    scope: CoroutineScope,
    private val now: () -> Long,
) : NarrationSynthesizer {
    private enum class State {
        /** Generating, or ready to. */
        READY,

        /** Answered `503`: not asked again before [Seat.until]. */
        HELD,

        /** Could not be used; a background probe brings it back. */
        DOWN,
    }

    private class Seat(
        val place: NarrationPlace,
    ) {
        var state = State.READY
        var until = 0L
        var inFlight = 0

        /** Since when the server has said it stopped generating for memory (0 while it has not). */
        var stoppedSince = 0L
        var stopReason: String? = null
        var problem: NarrationServerProblem? = null
        var probe: Job? = null
    }

    private sealed interface Pick {
        data class Take(
            val seat: Seat,
        ) : Pick

        data object Phone : Pick

        data class Wait(
            val ms: Long,
        ) : Pick

        data class Fail(
            val problem: NarrationServerProblem,
        ) : Pick
    }

    private val seats = places.map(::Seat)
    private val lock = Any()

    /** Bumps on every change a waiting sentence may care about (a free slot, a computer back). */
    private val changes = MutableStateFlow(0L)
    private val probes = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val waiting = MutableStateFlow<String?>(null)
    override val waitingFor: StateFlow<String?> = waiting

    private val phoneLock = Mutex()
    private var phoneVoice: NarrationSynthesizer? = null
    private var phoneInFlight = 0
    private var phoneActive = false

    /** Since when no computer can be used. */
    private var allOutSince = 0L

    /** This chapter so far: the computers that generated some of it, whether this phone did, and whether a computer dropped or rejoined. */
    private val usedSeats = HashSet<String>()
    private var usedPhone = false
    private var changedMidChapter = false

    /** The computers generating now, for estimates; null while this phone stands in. */
    override val speedPlace: String?
        get() =
            synchronized(lock) {
                val working = seats.filter { it.state != State.DOWN }
                when {
                    working.isNotEmpty() -> working.joinToString("+") { it.place.id }
                    phoneActive -> null
                    else -> seats.joinToString("+") { it.place.id }
                }
            }

    override val chapterSpeedPlace: String?
        get() =
            synchronized(lock) {
                seats.filter { it.place.id in usedSeats }.takeIf { it.isNotEmpty() }?.joinToString("+") { it.place.id }
            }

    override val chapterSpeedMixed: Boolean
        get() = synchronized(lock) { changedMidChapter || (usedPhone && usedSeats.isNotEmpty()) }

    override fun beginChapter() =
        synchronized(lock) {
            usedSeats.clear()
            usedPhone = false
            changedMidChapter = false
        }

    override val parallelism: Int
        get() = synchronized(lock) { seats.filter { it.state != State.DOWN }.sumOf { it.place.slots } }.coerceAtLeast(1)

    /** The computers generating now, "this phone" while it stands in, or every chosen computer while none can. */
    override val locationName: String
        get() =
            synchronized(lock) {
                val working = seats.filter { it.state != State.DOWN }
                when {
                    working.isNotEmpty() -> working.joinToString(" + ") { it.place.name }
                    phoneActive -> PHONE_NAME
                    else -> seats.joinToString(" + ") { it.place.name }
                }
            }

    override val inferenceThreads: Int? get() = phoneVoice?.inferenceThreads

    override suspend fun fitToDevice() {
        phoneVoice?.fitToDevice()
    }

    override suspend fun synthesize(
        text: String,
        output: File,
    ): TtsPcmClip? {
        while (true) {
            val seat = acquire()
            if (seat == null) {
                val spoken = onPhone(text, output)
                if (spoken === BackToComputers) continue
                return spoken as TtsPcmClip?
            }
            var wait = 0L
            try {
                return seat.place.synthesize(text).also { succeeded(seat) }
            } catch (busy: NarrationServerBusy) {
                wait = held(seat, busy)
            } catch (problem: NarrationServerProblem) {
                Timber.w(problem, "%s set aside; its sentence goes elsewhere", seat.place.name)
                down(seat, problem)
            } finally {
                release(seat)
            }
            // A refusal short of a stop: only this sentence waits, so the computer's other slots keep working.
            if (wait > 0) delay(wait)
        }
    }

    override fun close() {
        probes.cancel()
        seats.forEach { it.place.close() }
        val standIn = synchronized(lock) { phoneVoice.also { phoneVoice = null } }
        standIn?.close()
    }

    /** A free slot on a computer, or null when this phone should generate the sentence. */
    private suspend fun acquire(): Seat? {
        while (true) {
            val seen = changes.value
            when (val pick = synchronized(lock) { pick(now()) }) {
                is Pick.Take -> return pick.seat
                Pick.Phone -> return null
                is Pick.Fail -> throw pick.problem
                is Pick.Wait -> withTimeoutOrNull(pick.ms) { changes.first { it != seen } }
            }
        }
    }

    private fun pick(at: Long): Pick {
        val expired = seats.filter { it.state == State.HELD && it.until <= at }
        if (expired.isNotEmpty()) {
            expired.forEach { it.state = State.READY }
            changed()
        }
        val ready = seats.filter { it.state == State.READY }
        ready.filter { it.inFlight < it.place.slots }.maxByOrNull { it.place.slots - it.inFlight }?.let { seat ->
            seat.inFlight++
            if (phoneActive) {
                phoneActive = false
                changed()
            }
            return Pick.Take(seat)
        }
        if (ready.isNotEmpty()) return Pick.Wait(FULL_WAIT_MS)
        seats.filter { it.state == State.HELD }.minOfOrNull { it.until }?.let { return Pick.Wait((it - at).coerceAtLeast(1L)) }
        // Every computer is out.
        if (phone != null) {
            if (!phoneActive) {
                phoneActive = true
                changed()
            }
            return Pick.Phone
        }
        val problem = failure()
        // Out of reach is often brief (this phone changing Wi-Fi): the probes bring a computer back.
        val waited = at - allOutSince
        if (problem.transient && waited < MAX_UNREACHABLE_WAIT_MS) return Pick.Wait(MAX_UNREACHABLE_WAIT_MS - waited)
        return Pick.Fail(problem)
    }

    /** Whether generation is waiting for any computer to answer again. Call holding [lock]. */
    private fun reconnecting(): Boolean = phone == null && seats.all { it.state == State.DOWN }

    private fun failure(): NarrationServerProblem =
        NarrationServerPlanning.poolFailure(
            seats.map { it.place.name to (it.problem ?: NarrationServerProblem("${it.place.name} is out")) },
        )

    private fun succeeded(seat: Seat) =
        synchronized(lock) {
            usedSeats += seat.place.id
            if (seat.stoppedSince != 0L) {
                seat.stoppedSince = 0L
                seat.stopReason = null
                changed()
            }
        }

    /**
     * The server refused a sentence. Stopped for memory: it gets no sentences until it says, unless it
     * has been stopped too long. Short of a stop (a slot wait that timed out, too many connections): only
     * this sentence waits, for the returned milliseconds, as before several computers.
     */
    private fun held(
        seat: Seat,
        busy: NarrationServerBusy,
    ): Long =
        synchronized(lock) {
            if (!busy.stopped) return@synchronized busy.retryAfterMs
            if (seat.state == State.DOWN) return@synchronized 0L
            val at = now()
            if (seat.stoppedSince == 0L) seat.stoppedSince = at
            seat.stopReason = busy.message
            if (at - seat.stoppedSince >= MAX_STOPPED_WAIT_MS) {
                markDown(seat, NarrationServerProblem("${busy.message}. Resume when it has memory again", cause = busy))
                return@synchronized 0L
            }
            seat.state = State.HELD
            seat.until = maxOf(seat.until, at + busy.retryAfterMs)
            changed()
            0L
        }

    private fun down(
        seat: Seat,
        problem: NarrationServerProblem,
    ) = synchronized(lock) { if (seat.state != State.DOWN) markDown(seat, problem) }

    /** [checkNow] skips the wait before the first probe, for a computer that may still be about to answer. */
    private fun markDown(
        seat: Seat,
        problem: NarrationServerProblem,
        checkNow: Boolean = false,
    ) {
        seat.state = State.DOWN
        seat.problem = problem
        seat.stoppedSince = 0L
        seat.stopReason = null
        changedMidChapter = true
        if (reconnecting()) {
            allOutSince = now()
            // Generation now waits on the probes: all start over, checking every few seconds.
            seats.forEach { out ->
                out.probe?.cancel()
                out.probe = probes.launch { probe(out) }
            }
        } else if (seat.probe?.isActive != true) {
            seat.probe = probes.launch { probe(seat, checkNow) }
        }
        changed()
    }

    /** How long a probe waits before its next check: seconds apart while generation waits on it. Call holding [lock]. */
    private fun probeWait(attempt: Int): Long {
        val shift = attempt.coerceAtMost(MAX_PROBE_DOUBLINGS)
        return if (reconnecting()) {
            (RECONNECT_FIRST_MS shl shift).coerceAtMost(RECONNECT_MAX_MS)
        } else {
            (PROBE_FIRST_MS shl shift).coerceAtMost(PROBE_MAX_MS)
        }
    }

    /** Checks a computer that is out, less and less often, until it can generate again. */
    @Suppress("TooGenericExceptionCaught") // Runs on its own scope: anything a connection throws must not crash the app.
    private suspend fun probe(
        seat: Seat,
        checkNow: Boolean = false,
    ) {
        var attempt = 0
        var waits = !checkNow
        while (true) {
            if (waits) delay(synchronized(lock) { probeWait(attempt++) })
            waits = true
            val problem =
                try {
                    check(seat.place, checkMemory = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.w(error, "Checking %s failed", seat.place.name)
                    NarrationServerProblem("Can't reach ${seat.place.name}", transient = true, cause = error)
                }
            if (problem == null) {
                synchronized(lock) {
                    seat.state = State.READY
                    seat.problem = null
                    // Cleared here, so a drop right after this still starts a new probe.
                    seat.probe = null
                    changedMidChapter = true
                    changed()
                }
                return
            }
            synchronized(lock) {
                seat.problem = problem
                // A problem waiting cannot fix (the token was changed meanwhile) ends the wait.
                if (!problem.transient) changed()
            }
        }
    }

    private fun release(seat: Seat) {
        synchronized(lock) {
            seat.inFlight--
            changed()
        }
        closePhoneIfIdle()
    }

    /**
     * This phone generates while every computer is out, one sentence at a time. A sentence still waiting
     * its turn when a computer comes back returns [BackToComputers] instead, so it is not held up here.
     */
    private suspend fun onPhone(
        text: String,
        output: File,
    ): Any? {
        synchronized(lock) { phoneInFlight++ }
        try {
            return phoneLock.withLock {
                if (synchronized(lock) { seats.any { it.state != State.DOWN } }) return@withLock BackToComputers
                val standIn =
                    phoneVoice ?: try {
                        checkNotNull(phone)().also { opened -> synchronized(lock) { phoneVoice = opened } }
                    } catch (unavailable: NarrationVoiceUnavailable) {
                        // Without a voice here, the computers' problem is the one worth reporting.
                        Timber.w(unavailable, "This phone cannot stand in for the computers")
                        throw synchronized(lock) { failure() }
                    }
                standIn.synthesize(text, output).also { synchronized(lock) { usedPhone = true } }
            }
        } finally {
            synchronized(lock) { phoneInFlight-- }
            closePhoneIfIdle()
        }
    }

    /** Frees this phone's model once a computer is back and the phone has no sentence left. */
    private fun closePhoneIfIdle() {
        val idle =
            synchronized(lock) {
                if (phoneVoice != null && phoneInFlight == 0 && seats.any { it.state != State.DOWN }) {
                    phoneVoice.also { phoneVoice = null }
                } else {
                    null
                }
            }
        idle?.close()
    }

    /** Wakes waiting sentences and refreshes why generation is waiting. Call holding [lock]. */
    private fun changed() {
        changes.update { it + 1 }
        val generating = phoneActive || seats.any { it.state == State.READY && it.stopReason == null }
        waiting.value =
            when {
                generating -> null
                reconnecting() && failure().transient -> NarrationServerPlanning.outOfReach(seats.map { it.place.name })
                else -> seats.firstNotNullOfOrNull { seat -> seat.stopReason?.takeIf { seat.state != State.DOWN } }
            }
    }

    companion object {
        const val PHONE_NAME = "this phone"

        /** How long the computers may all stay stopped for memory before generation pauses (or the phone takes over). */
        const val MAX_STOPPED_WAIT_MS = 15 * 60_000L

        /**
         * How long generation waits for any computer to answer again before it pauses. Long enough for
         * a Wi-Fi change, a router restart or a computer waking; short enough that a phone that left
         * home does not stay awake checking for hours.
         */
        const val MAX_UNREACHABLE_WAIT_MS = 15 * 60_000L
        const val PROBE_FIRST_MS = 15_000L
        const val PROBE_MAX_MS = 5 * 60_000L

        /** The same checks while generation waits on them. */
        const val RECONNECT_FIRST_MS = 3_000L
        const val RECONNECT_MAX_MS = 30_000L
        private const val MAX_PROBE_DOUBLINGS = 10

        /**
         * How long a computer gets to answer a check, on all its addresses together. Checks load no
         * model, so one that accepts the connection and then says nothing is hung; without this limit it
         * holds the check for the three minutes a sentence may take.
         */
        const val CHECK_LIMIT_MS = 15_000L

        /** Once one computer is ready, how long the others get before generation starts without them. */
        const val START_GRACE_MS = 2_000L

        /** Every computer is full: a release wakes the wait sooner. */
        private const val FULL_WAIT_MS = 60_000L

        /**
         * Connects to every place at once and starts soon after the first one answers; the rest are
         * probed in the background and join when they do. When none can be reached, generation waits for one as it does mid-chapter.
         * Throws when none answers for a reason waiting cannot fix and there is no [phone] to fall back on.
         */
        @Suppress("TooGenericExceptionCaught") // Any failure closes the places.
        suspend fun open(
            voice: NarrationVoice,
            voiceKey: String,
            location: String,
            places: List<NarrationPlace>,
            phone: (suspend () -> NarrationSynthesizer)?,
            scope: CoroutineScope,
            now: () -> Long = System::currentTimeMillis,
        ): NarrationPlacePool {
            val checks =
                try {
                    connectAll(places)
                } catch (failure: Throwable) {
                    // Cancelled (a pause) or failed: close the computers that already connected.
                    places.forEach(NarrationPlace::close)
                    throw failure
                }
            val problems = checks.map { it.problem }
            if (phone == null && problems.all { it != null }) {
                val failure =
                    NarrationServerPlanning.poolFailure(
                        places.zip(problems.filterNotNull()).map { (place, problem) ->
                            place.name to
                                problem
                        },
                    )
                if (!failure.transient) {
                    places.forEach(NarrationPlace::close)
                    throw failure
                }
            }
            return NarrationPlacePool(voice, voiceKey, location, places, phone, scope, now).apply {
                synchronized(lock) {
                    seats.zip(checks).forEach { (seat, check) ->
                        check.problem?.let { markDown(seat, it, checkNow = check.unfinished) }
                    }
                }
            }
        }

        private class FirstCheck(
            /** Null when the computer connected. */
            val problem: NarrationServerProblem?,
            /** Generation started before this computer answered. */
            val unfinished: Boolean = false,
        )

        /** Checks every place at once, until all answered or, once one is ready, [START_GRACE_MS] passed. */
        private suspend fun connectAll(places: List<NarrationPlace>): List<FirstCheck> =
            coroutineScope {
                val decided = CompletableDeferred<Unit>()
                val checks =
                    places.map { place ->
                        async { check(place, checkMemory = false).also { if (it == null) decided.complete(Unit) } }
                    }
                launch {
                    checks.joinAll()
                    decided.complete(Unit)
                }
                decided.await()
                withTimeoutOrNull(START_GRACE_MS) { checks.joinAll() }
                places.zip(checks).map { (place, check) ->
                    if (check.isCompleted) {
                        FirstCheck(check.await())
                    } else {
                        check.cancel()
                        FirstCheck(noAnswer(place), unfinished = true)
                    }
                }
            }

        /** Connects [place] within [CHECK_LIMIT_MS]; its problem, or null when it can generate. */
        private suspend fun check(
            place: NarrationPlace,
            checkMemory: Boolean,
        ): NarrationServerProblem? {
            var problem: NarrationServerProblem? = noAnswer(place)
            withTimeoutOrNull(CHECK_LIMIT_MS) {
                problem =
                    try {
                        place.connect(checkMemory)
                        null
                    } catch (failed: NarrationServerProblem) {
                        failed
                    }
            }
            return problem
        }

        private fun noAnswer(place: NarrationPlace) = NarrationServerProblem("${place.name} did not answer in time", transient = true)
    }
}

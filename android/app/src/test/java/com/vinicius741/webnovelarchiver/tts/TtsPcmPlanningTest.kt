package com.vinicius741.webnovelarchiver.tts

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TtsPcmPlanningTest {
    private fun wav(
        pcm: ByteArray,
        sampleRate: Int = 24_000,
        channels: Int = 1,
        bits: Int = 16,
        extraChunk: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()

        fun int32(value: Int) =
            out.write(
                ByteBuffer
                    .allocate(4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(value)
                    .array(),
            )

        fun int16(value: Int) =
            out.write(
                ByteBuffer
                    .allocate(2)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putShort(value.toShort())
                    .array(),
            )
        out.write("RIFF".toByteArray())
        int32(0)
        out.write("WAVE".toByteArray())
        if (extraChunk) {
            out.write("LIST".toByteArray())
            int32(3)
            out.write(byteArrayOf(1, 2, 3, 0))
        }
        out.write("fmt ".toByteArray())
        int32(16)
        int16(1)
        int16(channels)
        int32(sampleRate)
        int32(sampleRate * channels * bits / 8)
        int16(channels * bits / 8)
        int16(bits)
        out.write("data".toByteArray())
        int32(pcm.size)
        out.write(pcm)
        return out.toByteArray()
    }

    private fun samples(vararg values: Int): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { buffer.putShort(it.toShort()) }
        return buffer.array()
    }

    @Test
    fun parsesMonoPcmEvenPastOtherChunks() {
        val pcm = samples(1, 2, 3)
        val clip = assertNotNullClip(TtsPcmPlanning.parseWav(wav(pcm, extraChunk = true)))
        assertEquals(24_000, clip.sampleRate)
        assertArrayEquals(pcm, clip.pcm)
    }

    @Test
    fun rejectsWhatThePlayerCannotPlay() {
        assertNull(TtsPcmPlanning.parseWav(wav(samples(1, 2), channels = 2)))
        assertNull(TtsPcmPlanning.parseWav(wav(samples(1, 2), bits = 8)))
        assertNull(TtsPcmPlanning.parseWav("not a wav file at all".toByteArray()))
        assertNull(TtsPcmPlanning.parseWav(ByteArray(0)))
    }

    @Test
    fun zeroDataLengthFromAStreamingEngineUsesWhatIsThere() {
        val bytes = wav(samples(5, 6))
        // The data chunk's length field sits right before its 4 audio bytes.
        val lengthAt = bytes.size - 8
        for (index in 0 until 4) bytes[lengthAt + index] = 0
        assertEquals(2, assertNotNullClip(TtsPcmPlanning.parseWav(bytes)).frames)
    }

    @Test
    fun trimsLeadAndTailDownToAShortPadding() {
        val rate = 8_000
        val silence = IntArray(rate) { 0 }
        val speech = IntArray(rate) { 10_000 }
        val clip = TtsPcmClip(rate, samples(*silence, *speech, *silence))

        val trimmed = TtsPcmPlanning.trimSilence(clip)

        val paddingFrames = TtsPcmPlanning.msToFrames(15L, rate).toInt()
        assertEquals(rate + paddingFrames * 2, trimmed.frames)
        assertTrue(trimmed.durationMs < clip.durationMs / 2)
    }

    @Test
    fun allSilenceTrimsToNothing() {
        assertEquals(0, TtsPcmPlanning.trimSilence(TtsPcmClip(8_000, samples(0, 1, -1, 0))).frames)
    }

    @Test
    fun fadesAvoidAClickAtTheCut() {
        val rate = 8_000
        val trimmed = TtsPcmPlanning.trimSilence(TtsPcmClip(rate, samples(*IntArray(rate) { 10_000 })))
        val first = ByteBuffer.wrap(trimmed.pcm).order(ByteOrder.LITTLE_ENDIAN).short
        assertEquals(0, first.toInt())
    }

    private fun assertNotNullClip(clip: TtsPcmClip?): TtsPcmClip {
        assertNotNull(clip)
        return clip!!
    }

    private fun speechWithGaps(vararg parts: Pair<Long, Boolean>): TtsPcmClip {
        val out = ByteArrayOutputStream()
        parts.forEach { (ms, loud) ->
            repeat(TtsPcmPlanning.msToFrames(ms, 24_000).toInt()) {
                out.write(if (loud) 0xE8 else 0)
                out.write(if (loud) 0x03 else 0)
            }
        }
        return TtsPcmClip(24_000, out.toByteArray())
    }

    @Test
    fun phraseBreaksFallInTheMiddleOfLongGapsOnly() {
        val clip =
            speechWithGaps(
                100L to true,
                40L to false,
                100L to true,
                120L to false,
                100L to true,
            )
        // The 40 ms gap is a consonant's closure; the 120 ms gap is a phrase. 100+40+100+60 = 300 ms.
        assertEquals(listOf(TtsPcmPlanning.msToFrames(300L, 24_000).toInt()), TtsPcmPlanning.phraseBreaks(clip))
    }

    @Test
    fun silenceAtTheEdgesIsNotAPhraseBreak() {
        val clip = speechWithGaps(200L to false, 100L to true, 200L to false)
        assertTrue(TtsPcmPlanning.phraseBreaks(clip).isEmpty())
    }

    @Test
    fun nextBoundaryIsTheFirstSegmentStartOrContentEndAfterTheHead() {
        val starts = listOf(0L, 1_000L, 2_500L, 4_000L)
        assertEquals(1_000L, TtsPcmPlanning.nextBoundary(starts.size, starts::get, head = 0L, contentEndFrames = -1L))
        assertEquals(2_500L, TtsPcmPlanning.nextBoundary(starts.size, starts::get, head = 1_000L, contentEndFrames = -1L))
        assertNull(TtsPcmPlanning.nextBoundary(starts.size, starts::get, head = 4_000L, contentEndFrames = -1L))
        assertEquals(5_000L, TtsPcmPlanning.nextBoundary(starts.size, starts::get, head = 4_200L, contentEndFrames = 5_000L))
        // Whichever comes first: here the content ends before the next queued segment starts.
        assertEquals(3_000L, TtsPcmPlanning.nextBoundary(starts.size, starts::get, head = 2_600L, contentEndFrames = 3_000L))
        assertNull(TtsPcmPlanning.nextBoundary(0, { 0L }, head = 10L, contentEndFrames = 10L))
    }

    @Test
    fun playingWaitSleepsUntilTheBoundaryWithinTheSpeedScaledCap() {
        fun wait(
            frames: Long?,
            speed: Float,
            bufferMarginMs: Long = 500L,
        ) = TtsPcmPlanning.playingWaitMs(frames, 24_000, speed, minMs = 20L, maxMs = 250L, bufferMarginMs = bufferMarginMs, slackMs = 5L)
        // 2,400 frames at 24 kHz are 100 ms at 1x and 50 ms at 2x.
        assertEquals(105L, wait(2_400L, 1f))
        assertEquals(55L, wait(2_400L, 2f))
        // Far boundaries and none at all wait the cap: 250 ms of real time at most, even when slow.
        assertEquals(250L, wait(240_000L, 1f))
        assertEquals(250L, wait(null, 0.5f))
        // A 2 s buffer's quarter still covers 250 ms at 2x; at 3x it bounds the wait.
        assertEquals(250L, wait(null, 2f))
        assertEquals(166L, wait(null, 3f))
        // A short buffer (before Android 12) shrinks the cap as speed rises.
        assertEquals(125L, wait(null, 1f, bufferMarginMs = 125L))
        assertEquals(62L, wait(null, 2f, bufferMarginMs = 125L))
        // A boundary already reached still waits the minimum, so the loop never spins.
        assertEquals(20L, wait(0L, 1f))
        assertEquals(20L, wait(null, 100f))
        // An unset speed counts as 1x.
        assertEquals(250L, wait(null, 0f))
    }

    @Test
    fun aDeepBufferLetsAPlayingWriterSleepForSeconds() {
        fun wait(speed: Float) =
            TtsPcmPlanning.playingWaitMs(null, 24_000, speed, minMs = 20L, maxMs = 2_500L, bufferMarginMs = 4_000L, slackMs = 5L)
        assertEquals(2_500L, wait(1f))
        assertEquals(2_000L, wait(2f))
        assertEquals(1_333L, wait(3f))
    }

    @Test
    fun extrapolatedPositionMovesWithTheAudioButStopsAtTheSegmentAndTheHorizon() {
        assertEquals(1_000L, TtsPcmPlanning.extrapolateMs(1_000L, 5_000L, 5_200L, 0f, Long.MAX_VALUE, 500L))
        assertEquals(1_400L, TtsPcmPlanning.extrapolateMs(1_000L, 5_000L, 5_200L, 2f, Long.MAX_VALUE, 500L))
        assertEquals(1_300L, TtsPcmPlanning.extrapolateMs(1_000L, 5_000L, 5_200L, 2f, 1_300L, 500L))
        assertEquals(1_500L, TtsPcmPlanning.extrapolateMs(1_000L, 5_000L, 9_000L, 1f, Long.MAX_VALUE, 500L))
        // A clock read before the anchor and a limit behind it never move the position back.
        assertEquals(1_000L, TtsPcmPlanning.extrapolateMs(1_000L, 5_000L, 4_000L, 1f, Long.MAX_VALUE, 500L))
        assertEquals(1_000L, TtsPcmPlanning.extrapolateMs(1_000L, 5_000L, 5_200L, 1f, 900L, 500L))
    }
}

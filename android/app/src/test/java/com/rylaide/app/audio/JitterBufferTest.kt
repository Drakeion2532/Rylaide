// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JitterBufferTest {

    private fun data(n: Int) = byteArrayOf(n.toByte())

    private fun JitterBuffer.takeValue(): Int? = when (val r = take()) {
        is JitterBuffer.Result.Packet -> r.data[0].toInt() and 0xFF
        JitterBuffer.Result.Missing -> -1
        JitterBuffer.Result.Nothing -> null
    }

    @Test
    fun waitsForPrebufferBeforePlaying() {
        val b = JitterBuffer(prebufferFrames = 4)
        for (i in 0..2) b.put(i, data(i))
        assertEquals(null, b.takeValue())
        b.put(3, data(3))
        assertEquals(0, b.takeValue())
    }

    @Test
    fun putsOutOfOrderPacketsBackInOrder() {
        val b = JitterBuffer(prebufferFrames = 4)
        listOf(0, 2, 1, 3).forEach { b.put(it, data(it)) }
        assertEquals(listOf(0, 1, 2, 3), (0..3).map { b.takeValue() })
    }

    @Test
    fun reportsAMissingPacketInTheMiddleOfSpeech() {
        val b = JitterBuffer(prebufferFrames = 4)
        listOf(0, 1, 3, 4).forEach { b.put(it, data(it)) }
        assertEquals(listOf(0, 1, -1, 3, 4), (0..4).map { b.takeValue() })
        assertEquals(1L, b.concealed)
    }

    @Test
    fun handlesSequenceNumberWrapAround() {
        val b = JitterBuffer(prebufferFrames = 4)
        listOf(65534, 65535, 0, 1).forEach { b.put(it, data(it and 0xFF)) }
        assertEquals(listOf(254, 255, 0, 1), (0..3).map { b.takeValue() })
    }

    @Test
    fun dropsPacketsThatArriveTooLate() {
        val b = JitterBuffer(prebufferFrames = 2)
        b.put(0, data(0)); b.put(1, data(1)); b.put(2, data(2))
        b.takeValue(); b.takeValue()   // plays 0 and 1
        b.put(0, data(0))               // 0 again, too late
        assertEquals(1L, b.lateDropped)
    }

    @Test
    fun goesIdleAfterSilenceAndPrebuffersAgain() {
        val b = JitterBuffer(prebufferFrames = 2)
        b.put(0, data(0)); b.put(1, data(1))
        b.takeValue(); b.takeValue()
        repeat(7) { assertEquals(null, b.takeValue()) }   // rider stopped talking
        b.put(5, data(5))
        assertEquals(null, b.takeValue())                  // still prebuffering
        b.put(6, data(6))
        assertEquals(5, b.takeValue())
    }

    @Test
    fun neverHoldsMoreThanTheMaximum() {
        val b = JitterBuffer(prebufferFrames = 2, maxFrames = 5)
        for (i in 0 until 12) b.put(i, data(i))
        assertTrue(b.bufferedFrames <= 5)
    }

    @Test
    fun aBurstOfPacketsIsNotKeptAsPermanentDelay() {
        val b = JitterBuffer(prebufferFrames = 3, maxFrames = 12)
        for (i in 0 until 10) b.put(i, data(i))   // ten arrive at once
        val played = ArrayList<Int>()
        repeat(4) { b.takeValue()?.let { v -> played.add(v) } }
        assertTrue("delay should drain, still buffered ${b.bufferedFrames}", b.bufferedFrames <= 5)
        assertTrue("some frames were skipped", b.skipped >= 2)
        assertEquals("what is played stays in order", played.sorted(), played)
    }

    @Test
    fun steadyFlowIsNeverSkipped() {
        val b = JitterBuffer(prebufferFrames = 3)
        for (i in 0 until 3) b.put(i, data(i))
        for (i in 3 until 200) {
            b.put(i, data(i and 0xFF))
            assertTrue(b.takeValue() != null)
        }
        assertEquals(0L, b.skipped)
        assertEquals(0L, b.concealed)
    }

    @Test
    fun catchUpDoesNotJumpOverAGap() {
        val b = JitterBuffer(prebufferFrames = 3, maxFrames = 12)
        // 0,1,2 then a gap at 3, then 4..9 queued.
        for (i in listOf(0, 1, 2, 4, 5, 6, 7, 8, 9)) b.put(i, data(i))
        val got = (0 until 6).map { b.takeValue() }
        assertTrue("the missing packet 3 is reported, not skipped silently", got.contains(-1))
    }

    @Test
    fun adaptiveBufferStartsShallowThenGrowsWhenPacketsGoMissing() {
        val b = JitterBuffer(prebufferFrames = 2, adaptive = true)
        assertEquals(2, b.prebufferNow)
        for (i in listOf(0, 1, 3, 4)) b.put(i, data(i))
        repeat(5) { b.takeValue() }                      // packet 2 is missing
        assertTrue("grew to ${b.prebufferNow}", b.prebufferNow >= 3)
    }

    @Test
    fun adaptiveBufferShrinksAgainAfterALongCleanStretch() {
        val b = JitterBuffer(prebufferFrames = 2, adaptive = true)
        for (i in listOf(0, 1, 3, 4)) b.put(i, data(i))
        repeat(5) { b.takeValue() }
        val grown = b.prebufferNow
        var seq = 5
        for (i in 0 until 4)  { b.put(seq, data(seq and 0xFF)); seq++ }
        repeat(700) { b.put(seq, data(seq and 0xFF)); seq++; b.takeValue() }
        assertTrue("shrank from $grown to ${b.prebufferNow}", b.prebufferNow < grown)
        assertTrue(b.prebufferNow >= 2)
    }

    @Test
    fun nonAdaptiveBufferNeverChangesDepth() {
        val b = JitterBuffer(prebufferFrames = 3)
        for (i in listOf(0, 1, 2, 4, 5, 6)) b.put(i, data(i))
        repeat(7) { b.takeValue() }
        assertEquals(3, b.prebufferNow)
    }

    @Test
    fun underrunIsFilledSmoothlyThenALatePacketGrowsTheBuffer() {
        val b = JitterBuffer(
            prebufferFrames = 3, adaptive = true, minPrebuffer = 3, maxPrebuffer = 9,
            concealUnderrunFrames = 2
        )
        for (i in 0..2) b.put(i, data(i))
        assertEquals(0, b.takeValue()); assertEquals(1, b.takeValue()); assertEquals(2, b.takeValue())
        // The next packet is late: a smooth fill instead of silence, not counted as lost.
        assertEquals(-1, b.takeValue())
        assertEquals(1L, b.underrunFilled)
        assertEquals(0L, b.concealed)
        // It turns up after all: too late to play, and the buffer grows for next time.
        b.put(3, data(3))
        assertEquals(1L, b.lateDropped)
        assertEquals(4, b.prebufferNow)
        b.put(4, data(4))
        assertEquals(4, b.takeValue())
    }

    @Test
    fun endOfSpeechDoesNotMakeTheBufferGrow() {
        val b = JitterBuffer(
            prebufferFrames = 3, adaptive = true, minPrebuffer = 3, maxPrebuffer = 9,
            concealUnderrunFrames = 2
        )
        repeat(5) { spurt ->
            val base = spurt * 100
            for (i in 0..2) b.put(base + i, data(i))
            repeat(3) { b.take() }
            repeat(10) { b.take() } // silence after the sentence
        }
        assertEquals(3, b.prebufferNow)
        assertEquals(0L, b.lateDropped)
    }

    @Test
    fun packetSizedSettingsSurviveTwoPacketsArrivingTogether() {
        // The settings the voice engine uses for 3-frame packets.
        val b = JitterBuffer(
            prebufferFrames = 3, maxFrames = 18, catchUpExtraFrames = 6,
            adaptive = true, minPrebuffer = 3, maxPrebuffer = 9, concealUnderrunFrames = 2
        )
        for (i in 0..5) b.put(i, data(i)) // two packets at once, as a radio burst delivers them
        for (i in 0..5) assertEquals(i, b.takeValue())
        assertEquals(0L, b.skipped)
    }

    @Test
    fun biggerPacketsRaiseThePrebufferToAWholePacket() {
        val b = JitterBuffer(prebufferFrames = 3, maxFrames = 18, catchUpExtraFrames = 6,
            adaptive = true, minPrebuffer = 3, maxPrebuffer = 9)
        b.fitPacketFrames(5)
        assertEquals(5, b.prebufferNow)
        for (i in 0..3) b.put(i, data(i))
        assertEquals(null, b.takeValue()) // 4 frames are not a whole 5-frame packet yet
        b.put(4, data(4))
        assertEquals(0, b.takeValue())
    }

    @Test
    fun smallerPacketsDoNotShrinkTheLimits() {
        val b = JitterBuffer(prebufferFrames = 3, minPrebuffer = 3, maxPrebuffer = 9, adaptive = true)
        b.fitPacketFrames(5)
        b.fitPacketFrames(3)
        b.fitPacketFrames(1) // the last short packet at the end of a sentence
        assertEquals(5, b.prebufferNow)
    }

    @Test
    fun aWholeBigPacketIsNeverTrimmedAsBacklog() {
        val b = JitterBuffer(prebufferFrames = 3, maxFrames = 8, catchUpExtraFrames = 2,
            adaptive = true, minPrebuffer = 3, maxPrebuffer = 5)
        b.fitPacketFrames(5)
        for (i in 0..9) b.put(i, data(i)) // two 5-frame packets at once
        assertEquals((0..9).toList(), (0..9).map { b.takeValue() })
    }

    // ---- Build 34: old pieces never come back as delay ----

    private fun rideBuffer() = JitterBuffer(
        prebufferFrames = 3, maxFrames = 18, catchUpExtraFrames = 6, adaptive = true,
        minPrebuffer = 3, maxPrebuffer = 9, concealUnderrunFrames = 2, startAnywayTicks = 10
    )

    @Test
    fun aLateLeftoverPiecePlaysSoonInsteadOfWaitingForTheNextSentence() {
        val b = rideBuffer()
        b.put(100, data(100)); b.put(101, data(101)) // 2 frames, less than the prebuffer
        repeat(9) { assertEquals(null, b.takeValue()) }
        assertEquals(100, b.takeValue())             // the 10th tick plays it anyway
        assertEquals(101, b.takeValue())
    }

    @Test
    fun newSpeechThrowsAwayAPieceLeftFromLongAgo() {
        val b = JitterBuffer(prebufferFrames = 3, maxFrames = 18) // no start-anyway: the old way it got stuck
        b.put(100, data(1)); b.put(101, data(2))       // leftover from an earlier sentence
        for (i in 900..902) b.put(i, data(i and 0xFF)) // the rider talks again, 16 s later
        assertEquals(900 and 0xFF, b.takeValue())      // plays the new words, not the old ones
        assertEquals(2L, b.staleDropped)
    }

    @Test
    fun aBigJumpIsSkippedNotFilledWithMadeUpSound() {
        val b = JitterBuffer(prebufferFrames = 2, maxFrames = 8)
        b.put(0, data(0)); b.put(1, data(1))
        assertEquals(0, b.takeValue())
        b.put(500, data(5)); b.put(501, data(6))       // frame numbers run on through a pause
        assertEquals(5, b.takeValue())                 // straight to the new words
        assertEquals(6, b.takeValue())
        assertEquals(0L, b.concealed)
    }

    // ---- Build 35: depth from measured jitter, and waiting for late words ----

    private fun measuredBuffer() = JitterBuffer(
        prebufferFrames = 3, maxFrames = 18, catchUpExtraFrames = 6, adaptive = true,
        minPrebuffer = 3, maxPrebuffer = 9, concealUnderrunFrames = 2, startAnywayTicks = 10, measured = true
    )

    /** Packet of 3 frames starting at [first], arriving at [at] ms. */
    private fun JitterBuffer.packet(first: Int, at: Long) {
        arrived(first, 3, at)
        for (i in 0 until 3) put(first + i, data((first + i) and 0xFF))
    }

    @Test
    fun aSteadyLinkKeepsTheBufferShallow() {
        val b = measuredBuffer()
        // Frames numbered by time: packet n carries frames 3n..3n+2 and is sent when 3n+2 is captured.
        for (n in 0 until 50) b.packet(3 * n, (3 * n + 2) * 20L + 30)
        assertEquals(3, b.prebufferNow)
    }

    @Test
    fun aJitteryLinkMakesItDeeperAndACalmLinkShallowAgain() {
        val b = measuredBuffer()
        for (n in 0 until 40) b.packet(3 * n, (3 * n + 2) * 20L + 30 + (if (n % 2 == 1) 60 else 0))
        assertEquals(6, b.prebufferNow)          // 60 ms of jitter = 3 more frames
        for (n in 40 until 300) b.packet(3 * n, (3 * n + 2) * 20L + 30)
        assertEquals(3, b.prebufferNow)          // the jitter left the 4 s window
    }

    @Test
    fun lateWordsAreWaitedForNotThrownAway() {
        val b = measuredBuffer()
        b.packet(0, 70)
        assertEquals(0, b.takeValue()); assertEquals(1, b.takeValue()); assertEquals(2, b.takeValue())
        repeat(4) { assertEquals(-1, b.takeValue()) } // the next packet is 80 ms late: smooth fill, keep our place
        b.packet(3, 210)
        assertEquals(3, b.takeValue())                 // and the late words still play
        assertEquals(4L, b.stretched)
        assertEquals(0L, b.lateDropped)
    }
}

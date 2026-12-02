// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLevelTest {

    private var now = 100_000L
    private val policy = VoiceLevelPolicy { now }

    private fun step(rtt: Int, low: Boolean = false, skipAt: Long = 0L, linked: Boolean = true) =
        policy.update(linked, rtt, low, skipAt)

    @Test
    fun goodLinkStaysNormal() {
        assertEquals(VoiceLevel.NORMAL, step(80))
        assertEquals(VoiceLevel.NORMAL, step(-1)) // not measured yet
    }

    @Test
    fun slowRoundTripOrBluetoothMeansWeak() {
        assertEquals(VoiceLevel.WEAK, step(350))
        val other = VoiceLevelPolicy { now }
        assertEquals(VoiceLevel.WEAK, other.update(true, 80, true, 0L))
    }

    @Test
    fun verySlowOrSkippedVoiceMeansPoorAtOnce() {
        assertEquals(VoiceLevel.POOR, step(700))
        val other = VoiceLevelPolicy { now }
        assertEquals(VoiceLevel.POOR, other.update(true, 80, false, now - 1_000L))
    }

    @Test
    fun oldSkipNoLongerCounts() {
        assertEquals(VoiceLevel.NORMAL, step(80, skipAt = now - VoiceLevelPolicy.SKIP_RECENT_MS - 1))
    }

    @Test
    fun recoversOneStepAtATimeAfterAGoodStretch() {
        step(700)
        now += 1_000; assertEquals(VoiceLevel.POOR, step(80))
        now += VoiceLevelPolicy.STEP_UP_AFTER_MS - 1; assertEquals(VoiceLevel.POOR, step(80))
        now += 1; assertEquals(VoiceLevel.WEAK, step(80))
        now += 1_000; assertEquals(VoiceLevel.WEAK, step(80))
        now += VoiceLevelPolicy.STEP_UP_AFTER_MS; assertEquals(VoiceLevel.NORMAL, step(80))
    }

    @Test
    fun aBadReadingRestartsTheRecoveryClock() {
        step(700)
        now += 8_000; step(80)
        now += 1_000; step(700) // bad again
        now += 1_000; assertEquals(VoiceLevel.POOR, step(80))
        now += 5_000; assertEquals(VoiceLevel.POOR, step(80))
    }

    @Test
    fun stillSkippingAfterGoingLightStepsDownToMinimal() {
        assertEquals(VoiceLevel.POOR, step(80, skipAt = now))          // first skip: POOR
        now += 1_000; assertEquals(VoiceLevel.POOR, step(80, skipAt = now)) // too soon to judge
        now += 1_500; assertEquals(VoiceLevel.MINIMAL, step(80, skipAt = now))
        now += 3_000; assertEquals(VoiceLevel.MINIMAL, step(80, skipAt = now)) // stays at the floor
    }

    @Test
    fun minimalRecoversOneStepAtATime() {
        step(80, skipAt = now); now += 2_500; step(80, skipAt = now)
        assertEquals(VoiceLevel.MINIMAL, policy.level)
        now += VoiceLevelPolicy.SKIP_RECENT_MS            // skips have stopped
        step(80)
        now += VoiceLevelPolicy.STEP_UP_AFTER_MS; assertEquals(VoiceLevel.POOR, step(80))
    }

    @Test
    fun noOfflineLinkGoesBackToNormal() {
        step(700)
        assertEquals(VoiceLevel.NORMAL, step(700, linked = false))
    }

    @Test
    fun heavierLevelsSendFewerSmallerPackets() {
        val levels = VoiceLevel.values()
        for (i in 1 until levels.size) {
            assertTrue(levels[i].bitrate < levels[i - 1].bitrate)
            assertTrue(levels[i].framesPerPacket > levels[i - 1].framesPerPacket)
        }
        assertTrue(levels.last().framesPerPacket <= VoiceBundle.MAX_FRAMES)
    }

    @Test
    fun encoderAcceptsEveryLevel() {
        val enc = OpusVoiceEncoder()
        val pcm = ShortArray(IntercomAudioEngine.FRAME_SAMPLES) { (Math.sin(it / 5.0) * 8000).toInt().toShort() }
        for (level in VoiceLevel.values()) {
            enc.bitrate = level.bitrate
            repeat(5) { assertTrue(enc.encode(pcm) != null) }
        }
    }
}

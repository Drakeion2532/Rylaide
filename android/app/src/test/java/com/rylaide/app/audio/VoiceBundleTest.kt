// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceBundleTest {
    private fun frame(n: Int, fill: Int) = ByteArray(n) { fill.toByte() }

    @Test fun threeFramesRoundTrip() {
        val frames = listOf(frame(40, 1), frame(38, 2), frame(42, 3))
        val out = VoiceBundle.unpack(VoiceBundle.pack(100, frames))
        assertEquals(listOf(100, 101, 102), out.map { it.first })
        for (i in frames.indices) assertArrayEquals(frames[i], out[i].second)
    }

    @Test fun sequenceWrapsAround() {
        val out = VoiceBundle.unpack(VoiceBundle.pack(0xFFFF, listOf(frame(5, 1), frame(5, 2))))
        assertEquals(listOf(0xFFFF, 0), out.map { it.first })
    }

    @Test fun singleFrameWorks() {
        val out = VoiceBundle.unpack(VoiceBundle.pack(7, listOf(frame(30, 9))))
        assertEquals(1, out.size)
        assertEquals(7, out[0].first)
    }

    @Test fun truncatedPacketIsRejected() {
        val p = VoiceBundle.pack(1, listOf(frame(40, 1), frame(40, 2)))
        assertTrue(VoiceBundle.unpack(p.copyOf(p.size - 1)).isEmpty())
    }

    @Test fun trailingJunkIsRejected() {
        val p = VoiceBundle.pack(1, listOf(frame(10, 1)))
        assertTrue(VoiceBundle.unpack(p + byteArrayOf(0)).isEmpty())
    }

    @Test fun badCountIsRejected() {
        val p = VoiceBundle.pack(1, listOf(frame(10, 1)))
        p[2] = 0
        assertTrue(VoiceBundle.unpack(p).isEmpty())
        p[2] = 99
        assertTrue(VoiceBundle.unpack(p).isEmpty())
    }

    @Test fun tooShortIsRejected() = assertTrue(VoiceBundle.unpack(byteArrayOf(0, 1, 1)).isEmpty())
}

// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointBacklogTest {
    private var now = 0L
    private val b = EndpointBacklog(maxPerRider = 4, expiryMs = 4_000L) { now }
    private val riders = listOf("fast", "slow")

    @Test
    fun everyoneHasRoomUntilNearbyReportsAFinishedSend() {
        repeat(10) { b.sent(it.toLong(), riders) }
        assertEquals(riders, b.withRoom(riders))
        assertFalse(b.reportsSeen)
    }

    @Test
    fun aSlowRiderIsSkippedButTheFastOneStillGetsVoice() {
        for (id in 1L..6L) {
            val to = b.withRoom(riders)
            b.sent(id, to)
            b.finished(id, "fast") // the fast rider takes each packet at once
        }
        assertTrue(b.reportsSeen)
        assertEquals(listOf("fast"), b.withRoom(riders))
        assertEquals(4, b.waiting("slow"))
        assertEquals(0, b.waiting("fast"))
    }

    @Test
    fun thePacketLeavesTheCountOnlyWhenEveryRiderHasIt() {
        b.sent(1, riders); b.finished(1, "fast")
        assertEquals(1, b.waiting("slow"))
        b.finished(1, "slow")
        assertEquals(0, b.waiting("slow"))
    }

    @Test
    fun relayedVoiceGetsAHigherLimit() {
        b.sent(99, listOf("fast")); b.finished(99, "fast") // reports work
        for (id in 1L..5L) b.sent(id, listOf("slow"))
        assertTrue(b.withRoom(listOf("slow")).isEmpty())
        assertEquals(listOf("slow"), b.withRoom(listOf("slow"), limit = 8))
    }

    @Test
    fun aDisconnectedRiderIsForgotten() {
        b.sent(99, listOf("fast")); b.finished(99, "fast")
        for (id in 1L..4L) b.sent(id, riders)
        b.forget("slow")
        assertEquals(4, b.waiting("fast"))
        assertEquals(0, b.waiting("slow"))
    }

    @Test
    fun packetsWithNoReportAreForgottenAfterTheExpiry() {
        b.sent(99, listOf("fast")); b.finished(99, "fast")
        for (id in 1L..4L) b.sent(id, listOf("slow"))
        now += 4_001
        assertEquals(listOf("slow"), b.withRoom(listOf("slow")))
    }
}

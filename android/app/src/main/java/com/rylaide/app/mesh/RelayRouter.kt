// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.mesh

/**
 * Decides what a phone does with a message it just received, so riders who are
 * out of direct range can still be heard through the riders between them.
 *
 *  - A message that is new gets played and passed on to every other phone we
 *    are connected to (never back to the one it came from).
 *  - A message we have already seen (it reached us by another path) is dropped.
 *    The first copy to arrive wins, so two paths also give a second chance when
 *    one path loses a packet.
 *  - A message that has no hops left is played but not passed on.
 *  - Our own messages coming back around a loop are dropped.
 *  - Voice that is more than [lateLimitMs] behind the fastest copy we have seen
 *    from that rider is dropped and not passed on (when [lateLimitMs] > 0). Voice
 *    frames are numbered every 20 ms, talking or not (Build 34), so the number is a
 *    clock: (arrival time - number x 20 ms) is the same for every packet that came
 *    straight through, and bigger by exactly how late a packet is. The smallest value
 *    seen is the fast path. Without this, a piece that went the long way round through
 *    several busy riders was played seconds after the rider had stopped talking.
 *
 * Plain Kotlin with no Android parts, so it can be tested on any computer.
 */
class RelayRouter(
    private val myOrigin: Int,
    private val window: Int = 128,
    /** 0 turns the lateness check off (plain dedup, as before Build 34). */
    private val lateLimitMs: Long = 0L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val FRAME_MS = 20L
        const val LATE_LIMIT_MS = 1_000L
        /** The fastest-path estimate drifts up this much per second, so phone clock drift never piles up. */
        const val RELAX_PER_SECOND_MS = 2.0
        /** This many voice packets in a row from far behind (outside the window) means the rider restarted the app and counts from 0 again: start fresh. */
        const val RESTART_STREAK = 12
    }


    class Decision(val deliver: Boolean, val forward: Boolean) {
        companion object {
            val DROP = Decision(deliver = false, forward = false)
        }
    }

    /** What we have seen from one origin: newest sequence number and a ring of recent ones. */
    private class History(window: Int) {
        var newest = -1L
        val seen = BooleanArray(window)
        var fastest = Double.NaN // smallest (arrival - number x 20 ms) seen, the fast path
        var fastestAt = 0L
        var badStreak = 0
    }

    /** How late this voice packet is compared with the fastest one seen from the same rider. */
    private fun lateness(h: History, number: Long): Double {
        val now = clock()
        val offset = (now - number * FRAME_MS).toDouble()
        if (h.fastest.isNaN()) { h.fastest = offset; h.fastestAt = now; return 0.0 }
        h.fastest += (now - h.fastestAt) / 1000.0 * RELAX_PER_SECOND_MS
        h.fastestAt = now
        if (offset < h.fastest) h.fastest = offset
        return offset - h.fastest
    }

    private fun tooLate(type: Byte, h: History, number: Long): Boolean =
        lateLimitMs > 0 && type == RelayPacket.TYPE_AUDIO && lateness(h, number) > lateLimitMs

    private val histories = HashMap<Long, History>()

    @Synchronized
    fun accept(type: Byte, origin: Int, seq: Int, ttl: Int): Decision {
        if (origin == myOrigin) return Decision.DROP
        val key = (type.toLong() shl 32) or (origin.toLong() and 0xFFFFFFFFL)
        val h = histories.getOrPut(key) { History(window) }

        val candidate: Long
        if (h.newest < 0) {
            candidate = seq.toLong()
            h.newest = candidate
            h.seen[slot(candidate)] = true
            if (lateLimitMs > 0 && type == RelayPacket.TYPE_AUDIO) lateness(h, candidate)
        } else {
            // Work out the real position even when the 16-bit counter wraps around.
            val diff = ((seq - (h.newest and 0xFFFF).toInt()) shl 16) shr 16
            candidate = h.newest + diff
            val timed = lateLimitMs > 0 && type == RelayPacket.TYPE_AUDIO
            if (timed && h.newest - candidate < window && h.seen[slot(candidate)] && candidate <= h.newest) {
                return Decision.DROP // a second copy: not a sign of anything, keep the streak as it is
            }
            if (timed && h.newest - candidate < window && tooLate(type, h, candidate)) {
                return Decision.DROP // stale: it came the long way round
            }
            if (candidate > h.newest) {
                val advance = candidate - h.newest
                if (advance >= window) {
                    h.seen.fill(false)
                } else {
                    for (v in h.newest + 1..candidate) h.seen[slot(v)] = false
                }
                h.newest = candidate
                h.seen[slot(candidate)] = true
            } else if (h.newest - candidate >= window) {
                if (timed && ++h.badStreak >= RESTART_STREAK) { histories.remove(key); return accept(type, origin, seq, ttl) }
                return Decision.DROP // far too old to matter
            } else if (h.seen[slot(candidate)]) {
                return Decision.DROP // already seen by another path
            } else {
                h.seen[slot(candidate)] = true // late but never seen: still useful
            }
        }
        h.badStreak = 0
        return Decision(deliver = true, forward = ttl > 1)
    }

    private fun slot(v: Long): Int = (((v % window) + window) % window).toInt()
}

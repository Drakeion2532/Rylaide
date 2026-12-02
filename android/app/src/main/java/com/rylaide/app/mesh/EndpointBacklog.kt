// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.mesh

/**
 * Voice packets handed to Nearby that have not finished sending, counted per rider.
 *
 * Up to Build 33 there was one count for the whole group, and a packet left it as
 * soon as the FASTEST rider had it. A rider far away or behind a truck could then
 * build up many seconds of old voice while the count said all was well (the Link Lab
 * showed queues of 16 to 23 s in a line of four riders). Now each rider has its own
 * room: a rider whose link is full is skipped for that packet, everyone else still
 * gets it, and nobody's queue grows past [maxPerRider] packets.
 *
 * Pure logic: time comes from [clock], so it can be tested without waiting.
 */
class EndpointBacklog(
    val maxPerRider: Int = 4,
    private val expiryMs: Long = 4_000L,
    private val clock: () -> Long
) {
    private class Entry(val sentAt: Long, val pending: MutableSet<String>)

    private val inFlight = HashMap<Long, Entry>()

    /** True once Nearby has reported at least one finished send (some phones never report). */
    @Volatile var reportsSeen = false
        private set

    private fun expire() {
        val now = clock()
        inFlight.values.removeAll { now - it.sentAt > expiryMs }
    }

    /** Packets still waiting to reach [rider]. */
    @Synchronized fun waiting(rider: String): Int {
        expire()
        return inFlight.values.count { rider in it.pending }
    }

    /**
     * The riders in [riders] that can take another packet. [limit] is higher for voice we
     * pass on for others, so relayed voice is not cut before our own. Until Nearby has
     * reported a finished send there is nothing to count, so everyone has room.
     */
    @Synchronized fun withRoom(riders: Collection<String>, limit: Int = maxPerRider): List<String> {
        if (!reportsSeen) return riders.toList()
        expire()
        return riders.filter { r -> inFlight.values.count { r in it.pending } < limit }
    }

    @Synchronized fun sent(payloadId: Long, riders: Collection<String>) {
        if (riders.isEmpty()) return
        inFlight[payloadId] = Entry(clock(), riders.toMutableSet())
    }

    /** Nearby finished (or failed) sending [payloadId] to [rider]. Returns true if it was one of ours. */
    @Synchronized fun finished(payloadId: Long, rider: String): Boolean {
        val e = inFlight[payloadId] ?: return false
        reportsSeen = true
        e.pending.remove(rider)
        if (e.pending.isEmpty()) inFlight.remove(payloadId)
        return true
    }

    /** The rider disconnected: nothing more will reach them. */
    @Synchronized fun forget(rider: String) {
        val iter = inFlight.values.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            e.pending.remove(rider)
            if (e.pending.isEmpty()) iter.remove()
        }
    }

    /** Every rider dropped: nothing is waiting any more. */
    @Synchronized fun clear() = inFlight.clear()

    /** A new ride starts. */
    @Synchronized fun reset() {
        inFlight.clear()
        reportsSeen = false
    }
}

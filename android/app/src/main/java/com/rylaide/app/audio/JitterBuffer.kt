// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.audio

import java.util.TreeMap

/**
 * Holds incoming voice packets from ONE rider for a few frames before playing
 * them, so small delays on the radio link do not turn into choppy audio.
 *
 * Packets carry a 16-bit sequence number. This buffer puts them back in order,
 * drops ones that arrive too late, and tells the player when a packet is
 * missing so the codec can fill the gap.
 *
 * Playback only starts once [prebufferFrames] packets are waiting (that is the
 * small delay you trade for smoothness). If the rider stops talking and the
 * buffer stays empty, it goes idle and prebuffers again at the next word.
 */
class JitterBuffer(
    private val prebufferFrames: Int = 3,   // 3 x 20 ms = 60 ms
    maxFrames: Int = 8,                      // never hold more than 160 ms, so delay cannot build up
    catchUpExtraFrames: Int = 2,             // above prebuffer + this, play faster to shed the extra delay
    /**
     * Start shallow and only grow when packets actually go missing or arrive late,
     * then shrink again after a long steady stretch. Less delay on a good link,
     * smooth audio on a bad one.
     */
    private val adaptive: Boolean = false,
    minPrebuffer: Int = 2,
    maxPrebuffer: Int = 5,
    /**
     * When the buffer runs dry in the middle of speech, fill up to this many frames
     * with the codec's smooth concealment instead of a hard gap. If the missing packet
     * then turns up, it counts as late and the buffer grows. 0 keeps the old behaviour.
     */
    private val concealUnderrunFrames: Int = 0,
    /**
     * A leftover piece smaller than the prebuffer (often the last words of a sentence that
     * arrived late) used to wait until the rider spoke again, maybe minutes later, and then
     * play first, putting everything after it that far behind. Now it plays after this many
     * 20 ms ticks of waiting. 0 keeps the old behaviour.
     */
    private val startAnywayTicks: Int = 0,
    /**
     * Build 35. Size the buffer from the jitter actually measured over the last few seconds
     * (frames are numbered by time, so arrival time - number x 20 ms shows how late each
     * packet is), and wait briefly for late words instead of filling the gap and then throwing
     * the real words away. Before, every hiccup made the buffer bigger for the rest of the
     * ride. The Link Lab showed more voice on time in every scenario and 20 to 45 ms less delay.
     */
    private val measured: Boolean = false
) {
    companion object {
        const val JITTER_WINDOW_MS = 4_000L
        /** Longest wait for late words in the middle of speech: 8 frames = 160 ms. */
        const val MAX_STRETCH_FRAMES = 8
    }

    sealed class Result {
        class Packet(val data: ByteArray) : Result()
        /** A packet in the middle of speech never arrived: use codec concealment. */
        object Missing : Result()
        /** Nothing to play right now (silence). */
        object Nothing : Result()
    }

    // Limits. fitPacketFrames() widens them when a rider starts sending bigger packets.
    private var maxFrames = maxFrames
    private var catchUpExtraFrames = catchUpExtraFrames
    private var minPrebuffer = minPrebuffer
    private var maxPrebuffer = maxPrebuffer
    private var packetFrames = 0

    private val packets = TreeMap<Long, ByteArray>()
    private var highestSeq = -1L        // highest sequence number seen, unwrapped
    private var nextSeq = -1L           // next sequence number to play
    private var playing = false
    private var emptyStreak = 0
    private var target = prebufferFrames
    private var goodStreak = 0

    /** How many frames the buffer is waiting for before it starts playing right now. */
    @Volatile var prebufferNow = prebufferFrames
        private set

    @Volatile var lateDropped = 0L
        private set
    @Volatile var concealed = 0L
        private set
    @Volatile var bufferedFrames = 0
        private set
    /** Frames filled smoothly because the buffer ran dry for a moment. */
    @Volatile var underrunFilled = 0L
        private set
    /** Frames skipped on purpose to shed delay after a burst of packets. */
    @Volatile var skipped = 0L
        private set
    /** Old pieces thrown away because much newer voice had already arrived. */
    @Volatile var staleDropped = 0L
        private set
    private var waitingTicks = 0
    // Build 35: (arrival time, arrival - frame number x 20 ms) for recent packets
    private val arrivals = ArrayDeque<Pair<Long, Long>>()
    // Own unwrapping for the jitter measurement. The playback counter resets when the buffer
    // goes idle; if it did here, numbers from before and after a wrap would mix in the window.
    private var arrivalHighest = -1L
    private var stretch = 0
    /** Frames spent waiting for late words instead of losing them. */
    @Volatile var stretched = 0L
        private set
    // Frame number where the rider started talking again after a pause (unwrapped), or -1.
    private var resumeAt = -1L

    /**
     * The packet starting at [seq16] is the first after a pause. Frames are numbered through
     * pauses, so the missing numbers before it are silence: skip them instead of counting
     * them as lost (which would make the buffer grow after every pause in a sentence).
     */
    @Synchronized
    fun markResume(seq16: Int) {
        if (highestSeq < 0) return // idle: the next put starts fresh anyway
        resumeAt = unwrap(seq16)
    }

    /**
     * A rider on a weak link sends more frames per packet (see VoiceLevel). Each limit
     * scales with the packet size, so one packet always fits and the buffer can wait for
     * a whole packet before it runs dry. Limits only grow, so a rider whose link keeps
     * changing does not reset them back and forth during a ride.
     */
    @Synchronized
    fun fitPacketFrames(frames: Int) {
        if (frames <= packetFrames) return
        packetFrames = frames
        minPrebuffer = maxOf(minPrebuffer, frames)
        maxPrebuffer = maxOf(maxPrebuffer, frames * 3)
        maxFrames = maxOf(maxFrames, frames * 6)
        catchUpExtraFrames = maxOf(catchUpExtraFrames, frames * 2)
        if (target < minPrebuffer) {
            target = minPrebuffer
            prebufferNow = target
        }
    }

    /**
     * Build 35: a packet of [frames] frames starting at [seq16] arrived at [nowMs].
     * Call before [put]. Sets the buffer depth from the jitter seen over the last few seconds.
     */
    @Synchronized
    fun arrived(seq16: Int, frames: Int, nowMs: Long) {
        if (!measured) return
        // The last frame of a packet is sent right after it is captured, so use it.
        val number = unwrapArrival(seq16) + frames - 1
        arrivals.addLast(nowMs to (nowMs - number * 20L))
        while (arrivals.isNotEmpty() && nowMs - arrivals.first().first > JITTER_WINDOW_MS) arrivals.removeFirst()
        val base = arrivals.minOf { it.second }
        val late = arrivals.map { it.second - base }.sorted()
        val p95 = late[minOf(late.size - 1, (late.size * 0.95).toInt())]
        target = (frames + ((p95 + 19) / 20).toInt()).coerceIn(minPrebuffer, maxPrebuffer)
        prebufferNow = target
    }

    private fun unwrapArrival(seq16: Int): Long {
        if (arrivalHighest < 0) {
            arrivalHighest = seq16.toLong()
            return arrivalHighest
        }
        val diff = (((seq16 - (arrivalHighest and 0xFFFF).toInt()) + 32768) and 0xFFFF) - 32768
        val n = arrivalHighest + diff
        if (n > arrivalHighest) arrivalHighest = n
        return n
    }

    @Synchronized
    fun put(seq16: Int, data: ByteArray) {
        val seq = unwrap(seq16)
        if (playing && seq < nextSeq) {
            lateDropped++
            grow()
            return
        }
        // Anything far older than this packet is from an earlier sentence: never play it.
        while (packets.isNotEmpty() && packets.firstKey() < seq - maxFrames) {
            packets.pollFirstEntry()
            staleDropped++
        }
        packets[seq] = data
        if (packets.size > maxFrames) {
            // Fell behind: jump forward to the newest audio instead of lagging.
            val drop = packets.size - maxFrames
            repeat(drop) { packets.pollFirstEntry() }
            if (playing) nextSeq = packets.firstKey()
        }
        if (!playing && packets.size >= target) startPlaying()
        bufferedFrames = packets.size
    }

    private fun startPlaying() {
        playing = true
        nextSeq = packets.firstKey()
        emptyStreak = 0
        waitingTicks = 0
    }

    @Synchronized
    fun take(): Result {
        if (!playing) {
            if (startAnywayTicks > 0 && packets.isNotEmpty() && ++waitingTicks >= startAnywayTicks) startPlaying()
            else return Result.Nothing
        }
        // A jump far ahead (a long pause, or old pieces dropped): skip to the new voice
        // instead of filling the gap with seconds of made-up sound.
        if (packets.isNotEmpty() && packets.firstKey() - nextSeq > maxFrames) nextSeq = packets.firstKey()
        // Silence before the rider spoke again: go straight to their new words.
        if (resumeAt >= 0 && packets.isNotEmpty() && packets.firstKey() == resumeAt && nextSeq < resumeAt &&
            !packets.containsKey(nextSeq)
        ) {
            nextSeq = resumeAt
        }
        if (resumeAt in 0L until nextSeq) resumeAt = -1L
        val data = packets.remove(nextSeq)
        if (data != null) {
            nextSeq++
            emptyStreak = 0
            goodStreak++
            stretch = 0
            if (!measured && adaptive && goodStreak >= 500 && target > minPrebuffer) { // 10 s of clean audio
                target--
                prebufferNow = target
                goodStreak = 0
            }
            // After a burst (the radio delivers a pile of packets at once) the extra
            // packets would otherwise sit in the queue as permanent delay. While
            // there are too many waiting, drop one per frame played, so the delay
            // drains within a fraction of a second instead of staying for the whole talk.
            val extra = if (measured) maxOf(2, packetFrames) else catchUpExtraFrames
            if (packets.size > target + extra &&
                packets.isNotEmpty() && packets.firstKey() == nextSeq
            ) {
                packets.pollFirstEntry()
                nextSeq++
                skipped++
            }
            bufferedFrames = packets.size
            return Result.Packet(data)
        }
        if (packets.isNotEmpty()) {
            // Later packets are here but this one is not: it was lost.
            nextSeq++
            concealed++
            grow()
            bufferedFrames = packets.size
            return Result.Missing
        }
        // Empty: the rider stopped talking, or the link stalled.
        emptyStreak++
        if (measured && stretch < MAX_STRETCH_FRAMES && emptyStreak <= MAX_STRETCH_FRAMES) {
            // Wait for late words: play a smooth fill but keep our place, so they still play.
            stretch++
            stretched++
            bufferedFrames = 0
            return Result.Missing
        }
        if (emptyStreak <= concealUnderrunFrames) {
            // Most often the next packet is only a little late: a smooth fill sounds far
            // better than a click of silence. Not counted as lost, so the end of every
            // sentence does not make the buffer grow.
            nextSeq++
            underrunFilled++
            bufferedFrames = 0
            return Result.Missing
        }
        if (emptyStreak > 5) {
            playing = false
            resumeAt = -1L
            highestSeq = -1L
            nextSeq = -1L
        }
        bufferedFrames = 0
        return Result.Nothing
    }

    private fun grow() {
        goodStreak = 0
        if (!measured && adaptive && target < maxPrebuffer) {
            target++
            prebufferNow = target
        }
    }

    /** Turns the 16-bit counter (which wraps at 65536) into an ever-growing number. */
    private fun unwrap(seq16: Int): Long {
        if (highestSeq < 0) {
            highestSeq = seq16.toLong()
            return highestSeq
        }
        val diff = (((seq16 - (highestSeq and 0xFFFF).toInt()) + 32768) and 0xFFFF) - 32768
        val seq = highestSeq + diff
        if (seq > highestSeq) highestSeq = seq
        return seq
    }
}

// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.sim

import com.rylaide.app.audio.JitterBuffer
import com.rylaide.app.audio.VoiceBundle
import com.rylaide.app.audio.VoiceLevel
import com.rylaide.app.audio.VoiceLevelPolicy
import com.rylaide.app.mesh.RelayPacket
import com.rylaide.app.mesh.SessionCrypto
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import java.util.Random
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Range and obstacle simulator.
 *
 * Rider A talks to rider B for 60 s over a PRETEND radio link. Everything on
 * the phones is the app's real code: voice level choice, frame packing, the
 * 4-packet backlog guard, ping round trips and the listener's jitter buffer.
 * Only the radio is made up: each payload costs a fixed time plus time per
 * byte, and obstacles add stalls where nothing gets through.
 *
 * The link numbers are guesses shaped by the road tests (the link chokes on
 * many small payloads before it runs out of bytes; stalls of 1 to 4 s were
 * seen behind traffic). They show which build copes better, not real metres.
 *
 * Each scenario runs twice: "fixed" voice (Build 32) and "adaptive" voice
 * (Build 33). The report is printed and written to
 * app/build/sim/range-report.md.
 */
class RangeSimulationTest {

    /** A pretend radio link. [stallEveryMs] 0 means no stalls. */
    class Link(
        val name: String,
        val payloadsPerSec: Double,
        val bytesPerSec: Double,
        val bluetooth: Boolean,
        val stallEveryMs: Int = 0,
        val stallMs: Int = 0,
        /** Optional: different link for part of the ride, as (fromMs, untilMs, link). */
        val phases: List<Triple<Int, Int, Link>> = emptyList()
    ) {
        fun at(t: Int): Link = phases.firstOrNull { t >= it.first && t < it.second }?.third ?: this
    }

    class Result(
        val spokenFrames: Int,
        val heardFrames: Int,
        val gapFrames: Int,
        val skippedPackets: Int,
        val avgDelayMs: Int,
        val worstDelayMs: Int,
        val levelChanges: Int,
        val timeInLevel: Map<VoiceLevel, Int>
    ) {
        val heardPct get() = 100.0 * heardFrames / spokenFrames.coerceAtLeast(1)
    }

    private class Queued(val bytes: Int, val firstSeq: Int, val frames: Int, val isPing: Boolean, val sentAt: Int)

    private companion object {
        const val DURATION_MS = 60_000
        const val FRAME_MS = 20
        const val BASE_LATENCY_MS = 25          // one way, radio + phone, before queueing
        const val MAX_IN_FLIGHT = 4              // same as MeshDiscoveryManager
        const val PING_EVERY_MS = 2_000
        const val CONGESTED_RTT_MS = 1_000
        const val RECOVERED_RTT_MS = 400
        // Bytes added to each voice packet on the way: bundle header, relay header, encryption.
        const val PACKET_OVERHEAD = 3 + RelayPacket.HEADER_SIZE + SessionCrypto.OVERHEAD
    }

    /** Talk 4 s, pause 1 s, repeat, like someone describing the road. */
    private fun talking(t: Int) = t % 5_000 < 4_000

    fun run(link: Link, adaptive: Boolean, seed: Long = 7): Result {
        val rng = Random(seed)
        val policy = VoiceLevelPolicy { nowMs.toLong() }
        var level = VoiceLevel.NORMAL
        var levelChanges = 0
        val timeInLevel = HashMap<VoiceLevel, Int>()

        // Same settings as IntercomAudioEngine.PeerStream.
        val jitter = JitterBuffer(
            prebufferFrames = VoiceBundle.FRAMES_PER_PACKET,
            maxFrames = VoiceBundle.FRAMES_PER_PACKET * 6,
            catchUpExtraFrames = VoiceBundle.FRAMES_PER_PACKET * 2,
            adaptive = true,
            minPrebuffer = VoiceBundle.FRAMES_PER_PACKET,
            maxPrebuffer = VoiceBundle.FRAMES_PER_PACKET * 3,
            concealUnderrunFrames = 2
        )

        val queue = ArrayDeque<Queued>()
        var serviceLeft = 0.0           // ms left on the payload being sent now
        var stalledUntil = 0
        var nextStall = link.stallEveryMs
        val arriving = ArrayList<Pair<Int, Queued>>() // (arrival time, payload)

        val capturedAt = HashMap<Int, Int>() // seq -> capture time
        val bundle = ArrayList<Int>()        // seqs waiting to be packed
        var seq = 0
        var spoken = 0
        var skipped = 0
        var lastSkip = 0L
        val rttWindow = ArrayDeque<Int>()
        var congested = false
        var heard = 0
        var gaps = 0
        var delaySum = 0L
        var delayWorst = 0
        var wasTalkingRecently = 0

        fun avgRtt(): Int = if (rttWindow.isEmpty()) -1 else rttWindow.average().toInt()

        fun flush() {
            if (bundle.isEmpty()) return
            if (queue.size >= MAX_IN_FLIGHT) {
                skipped++
                lastSkip = nowMs.toLong()
            } else {
                val frameBytes = level.bitrate / 400 // bytes in a 20 ms Opus frame
                val bytes = PACKET_OVERHEAD + bundle.size * (1 + frameBytes)
                queue.add(Queued(bytes, bundle[0], bundle.size, false, nowMs))
            }
            bundle.clear()
        }

        nowMs = 0
        while (nowMs < DURATION_MS) {
            val l = link.at(nowMs)
            timeInLevel.merge(level, 1, Int::plus)

            // ---- Radio: obstacles stall the link, then payloads go out one by one ----
            if (l.stallEveryMs > 0 && nowMs >= nextStall) {
                stalledUntil = nowMs + l.stallMs + rng.nextInt(l.stallMs / 2 + 1)
                nextStall = nowMs + l.stallEveryMs + rng.nextInt(l.stallEveryMs / 2 + 1)
            }
            if (nowMs >= stalledUntil && queue.isNotEmpty()) {
                if (serviceLeft <= 0.0) {
                    val q = queue.peek()
                    serviceLeft = 1000.0 / l.payloadsPerSec + q.bytes * 1000.0 / l.bytesPerSec
                }
                serviceLeft -= 1.0
                if (serviceLeft <= 0.0) {
                    val q = queue.poll()
                    arriving.add((nowMs + BASE_LATENCY_MS) to q)
                }
            }

            // ---- Arrivals at rider B ----
            val iter = arriving.iterator()
            while (iter.hasNext()) {
                val (at, q) = iter.next()
                if (at > nowMs) continue
                iter.remove()
                if (q.isPing) {
                    // B's pong goes back over the idle direction: one more payload, no queue.
                    val rtt = (nowMs - q.sentAt) + BASE_LATENCY_MS + (1000.0 / l.payloadsPerSec).toInt()
                    rttWindow.addLast(rtt)
                    while (rttWindow.size > 10) rttWindow.removeFirst()
                    if (!congested && rtt > CONGESTED_RTT_MS) congested = true
                    else if (congested && rtt < RECOVERED_RTT_MS) congested = false
                } else {
                    jitter.fitPacketFrames(q.frames)
                    for (i in 0 until q.frames) {
                        val fs = (q.firstSeq + i) and 0xFFFF
                        jitter.put(fs, byteArrayOf((fs shr 8).toByte(), fs.toByte()))
                    }
                }
            }

            // ---- Every 20 ms: A captures a frame, B plays a frame ----
            if (nowMs % FRAME_MS == 0) {
                if (talking(nowMs)) {
                    val s = seq
                    seq = (seq + 1) and 0xFFFF
                    capturedAt[s] = nowMs
                    spoken++
                    bundle.add(s)
                    if (bundle.size >= level.framesPerPacket) flush()
                    wasTalkingRecently = 10
                } else {
                    flush() // end of a sentence goes out at once, like the real engine
                }

                val before = jitter.concealed + jitter.underrunFilled
                val r = jitter.take()
                if (r is JitterBuffer.Result.Packet) {
                    heard++
                    val fs = ((r.data[0].toInt() and 0xFF) shl 8) or (r.data[1].toInt() and 0xFF)
                    capturedAt.remove(fs)?.let { t ->
                        val d = nowMs - t + 10 // + half a frame of playback
                        delaySum += d
                        if (d > delayWorst) delayWorst = d
                    }
                }
                val missed = (jitter.concealed + jitter.underrunFilled) - before
                if (missed > 0 && wasTalkingRecently > 0) gaps += missed.toInt()
                if (wasTalkingRecently > 0 && !talking(nowMs)) wasTalkingRecently--
            }

            // ---- Ping every 2 s; it waits behind voice like the real one ----
            if (nowMs % PING_EVERY_MS == 0 && nowMs > 0) queue.add(Queued(9, 0, 0, true, nowMs))

            // ---- Once a second, the voice level is re-checked (MeshDiscoveryManager.healthTick) ----
            if (adaptive && nowMs % 1_000 == 0) {
                val rtt = if (congested) Int.MAX_VALUE else avgRtt()
                val next = policy.update(true, rtt, l.bluetooth, lastSkip)
                if (next != level) { level = next; levelChanges++ }
            }
            nowMs++
        }

        val avgDelay = if (heard == 0) 0 else (delaySum / heard).toInt()
        return Result(spoken, heard, gaps, skipped, avgDelay, delayWorst, levelChanges, timeInLevel)
    }

    private var nowMs = 0

    private val scenarios = listOf(
        Link("Open road, 50 m, Wi-Fi link", payloadsPerSec = 80.0, bytesPerSec = 40_000.0, bluetooth = false),
        Link("Long range, link fell back to Bluetooth", payloadsPerSec = 15.0, bytesPerSec = 3_000.0, bluetooth = true),
        Link("Truck between riders (stalls)", payloadsPerSec = 30.0, bytesPerSec = 8_000.0, bluetooth = false,
            stallEveryMs = 5_000, stallMs = 800),
        Link("Edge of range, behind a wall", payloadsPerSec = 11.0, bytesPerSec = 2_200.0, bluetooth = true,
            stallEveryMs = 8_000, stallMs = 1_500),
        Link("Clear, then 20 s behind a building, then clear", payloadsPerSec = 80.0, bytesPerSec = 40_000.0,
            bluetooth = false,
            phases = listOf(Triple(20_000, 40_000,
                Link("blocked", payloadsPerSec = 11.0, bytesPerSec = 2_200.0, bluetooth = true,
                    stallEveryMs = 6_000, stallMs = 1_200))))
    )

    @Test
    fun rangeAndObstacleReport() {
        val sb = StringBuilder()
        sb.append("# Range simulation (pretend radio, real voice code)\n\n")
        sb.append("| Scenario | Build | Voice heard | Gaps (20 ms frames) | Packets skipped | Delay avg / worst | Level changes | Time weak/poor |\n")
        sb.append("|---|---|---|---|---|---|---|---|\n")
        val f = { x: Double -> String.format(Locale.US, "%.1f", x) }
        for (s in scenarios) {
            val fixed = run(s, adaptive = false)
            val adaptive = run(s, adaptive = true)
            for ((label, r) in listOf("32 fixed" to fixed, "33 adaptive" to adaptive)) {
                val weakPoor = ((r.timeInLevel[VoiceLevel.WEAK] ?: 0) + (r.timeInLevel[VoiceLevel.POOR] ?: 0) + (r.timeInLevel[VoiceLevel.MINIMAL] ?: 0)) / 1000
                sb.append("| ${s.name} | $label | ${f(r.heardPct)} % | ${r.gapFrames} | ${r.skippedPackets} | ${r.avgDelayMs} / ${r.worstDelayMs} ms | ${r.levelChanges} | $weakPoor s |\n")
            }
            // Report only: the radio is made up, so a worse number here is a finding to
            // check on real phones, not a reason to block the APK.
        }
        // The one hard rule: on a clear link the voice stays at normal quality.
        val clear = run(scenarios[0], adaptive = true)
        assertTrue("clear link left normal voice", clear.levelChanges == 0)

        val report = sb.toString()
        println(report)
        val out = File("build/sim/range-report.md")
        out.parentFile.mkdirs()
        out.writeText(report)
    }
}

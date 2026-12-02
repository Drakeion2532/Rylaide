// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.audio

/**
 * Packs a few 20 ms Opus frames into one voice packet.
 *
 * The road test (Build 29) showed the offline link backing up for 1 to 4 seconds
 * at a time. Each 20 ms frame was its own Nearby payload, 50 a second, and the
 * link chokes on that many small payloads long before it runs out of bandwidth.
 * Three frames per packet cuts that to about 17 a second for 40 ms more delay.
 *
 * Layout: [seq hi][seq lo][count][len 1][frame 1][len 2][frame 2]...
 * seq is the number of the first frame; the others follow it in order.
 * The top bit of count (Build 34) marks the first packet after a pause. Frame
 * numbers run on through pauses (they are a clock), so the listener must know a
 * gap before this packet was silence, not lost voice.
 */
object VoiceBundle {
    const val FRAMES_PER_PACKET = 3
    const val MAX_FRAMES = 8
    const val MAX_FRAME_BYTES = 255
    private const val SPURT_START = 0x80

    fun pack(firstSeq: Int, frames: List<ByteArray>, afterPause: Boolean = false): ByteArray {
        require(frames.isNotEmpty() && frames.size <= MAX_FRAMES) { "1 to $MAX_FRAMES frames" }
        var size = 3
        for (f in frames) {
            require(f.isNotEmpty() && f.size <= MAX_FRAME_BYTES) { "frame must be 1 to $MAX_FRAME_BYTES bytes" }
            size += 1 + f.size
        }
        val out = ByteArray(size)
        out[0] = (firstSeq shr 8).toByte()
        out[1] = firstSeq.toByte()
        out[2] = (frames.size or (if (afterPause) SPURT_START else 0)).toByte()
        var at = 3
        for (f in frames) {
            out[at++] = f.size.toByte()
            System.arraycopy(f, 0, out, at, f.size)
            at += f.size
        }
        return out
    }

    /** True if [packet] is the first after a pause (the gap before it was silence). */
    fun isAfterPause(packet: ByteArray): Boolean = packet.size >= 3 && (packet[2].toInt() and SPURT_START) != 0

    /** The frames in [packet] as (sequence number, Opus frame), or empty if it is malformed. */
    fun unpack(packet: ByteArray): List<Pair<Int, ByteArray>> {
        if (packet.size < 5) return emptyList()
        val first = ((packet[0].toInt() and 0xFF) shl 8) or (packet[1].toInt() and 0xFF)
        val count = packet[2].toInt() and 0x7F
        if (count < 1 || count > MAX_FRAMES) return emptyList()
        val frames = ArrayList<Pair<Int, ByteArray>>(count)
        var at = 3
        for (i in 0 until count) {
            if (at >= packet.size) return emptyList()
            val len = packet[at++].toInt() and 0xFF
            if (len == 0 || at + len > packet.size) return emptyList()
            frames.add(((first + i) and 0xFFFF) to packet.copyOfRange(at, at + len))
            at += len
        }
        return if (at == packet.size) frames else emptyList()
    }
}

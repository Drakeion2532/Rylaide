// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.audio

/**
 * How heavy the voice we send is. At long range, or with a wall, a truck or a
 * body between the phones, the offline link carries much less. Sending the same
 * 16 kbps in 17 packets a second then backs the link up and voice gets skipped.
 * A lighter level sends fewer, smaller packets: the voice sounds a little
 * flatter but keeps coming through.
 */
enum class VoiceLevel(val bitrate: Int, val framesPerPacket: Int, val label: String) {
    NORMAL(16_000, 3, "normal voice"),
    WEAK(12_000, 4, "weak link: lighter voice (12 kbps)"),
    POOR(8_000, 5, "poor link: light voice (8 kbps)"),
    /**
     * Build 34. Behind a truck the link can fall to Bluetooth with stalls, and the Link Lab
     * showed even POOR is more than it carries (voice heard on time: 31 % at POOR, 55 % here).
     * Only used when voice keeps being skipped after reaching POOR.
     */
    MINIMAL(6_000, 8, "very weak link: minimal voice (6 kbps)")
}

/**
 * Picks the [VoiceLevel] from what the offline link reports. Pure logic: time
 * comes from [clock], so it can be tested without waiting.
 *
 *  - POOR when voice had to be skipped in the last [SKIP_RECENT_MS], or the
 *    average round trip is over [POOR_RTT_MS].
 *  - WEAK when the link is on low bandwidth (Bluetooth) or the round trip is
 *    over [WEAK_RTT_MS].
 *  - MINIMAL when voice is still being skipped [ESCALATE_AFTER_MS] after reaching POOR.
 *  - Gets worse at once, gets better one step at a time and only after
 *    [STEP_UP_AFTER_MS] of better readings, so it does not flap.
 *  - With no offline link at all it goes back to NORMAL (the internet path has room).
 */
class VoiceLevelPolicy(private val clock: () -> Long) {
    companion object {
        const val WEAK_RTT_MS = 300
        const val POOR_RTT_MS = 600
        const val SKIP_RECENT_MS = 5_000L
        const val STEP_UP_AFTER_MS = 10_000L
        const val ESCALATE_AFTER_MS = 2_000L
    }

    var level = VoiceLevel.NORMAL
        private set
    private var betterSince = -1L
    private var levelSince = 0L

    /**
     * [avgRttMs] is -1 when not measured yet. [lastSkipAtMs] is when voice was last
     * skipped because the link was full, or 0 if never (same clock as [clock]).
     */
    fun update(linked: Boolean, avgRttMs: Int, lowBandwidth: Boolean, lastSkipAtMs: Long): VoiceLevel {
        val now = clock()
        if (!linked) {
            level = VoiceLevel.NORMAL
            betterSince = -1L
            return level
        }
        val skippedRecently = lastSkipAtMs > 0 && now - lastSkipAtMs < SKIP_RECENT_MS
        var wanted = when {
            skippedRecently || avgRttMs > POOR_RTT_MS -> VoiceLevel.POOR
            lowBandwidth || avgRttMs > WEAK_RTT_MS -> VoiceLevel.WEAK
            else -> VoiceLevel.NORMAL
        }
        if (skippedRecently && level.ordinal >= VoiceLevel.POOR.ordinal) {
            // Still skipping well after we went light: one step lighter. Otherwise hold.
            wanted = if (lastSkipAtMs > levelSince + ESCALATE_AFTER_MS)
                VoiceLevel.values()[minOf(level.ordinal + 1, VoiceLevel.values().size - 1)]
            else level
        }
        when {
            wanted.ordinal > level.ordinal -> {
                level = wanted
                betterSince = -1L
                levelSince = now
            }
            wanted.ordinal < level.ordinal -> {
                if (betterSince < 0) betterSince = now
                if (now - betterSince >= STEP_UP_AFTER_MS) {
                    level = VoiceLevel.values()[level.ordinal - 1]
                    betterSince = now // the next step up needs its own good stretch
                    levelSince = now
                }
            }
            else -> betterSince = -1L
        }
        return level
    }
}

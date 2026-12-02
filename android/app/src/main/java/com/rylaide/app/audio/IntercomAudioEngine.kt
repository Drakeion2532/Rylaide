// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import java.util.concurrent.ConcurrentHashMap

/**
 * Captures the rider's voice and plays back other riders' voices.
 *
 * Step 2: voice is compressed with Opus (about 16 kbit/s, 16x smaller than the
 * raw audio of Step 1). Each packet is [sequence number: 2 bytes][Opus data].
 * Every remote rider gets their own jitter buffer and decoder, and a mixer adds
 * all talkers together once per 20 ms, so several riders can speak at once.
 *
 * The caller must hold the RECORD_AUDIO permission before calling [start].
 */
class IntercomAudioEngine(
    private val onMicPacket: (ByteArray) -> Unit
) {

    companion object {
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 320 // 20 ms at 16 kHz
        /** Only a very long run of exact zeros counts as a blocked mic on old phones: the phone's own noise filter can output digital silence in a quiet room. */
        const val SILENT_FALLBACK_FRAMES = 500
        private const val PLAYBACK_BUFFER_FRAMES = 3 // 60 ms
        private const val PRE_ROLL_FRAMES = 4 // 80 ms of audio before speech starts
        /** How long after someone else's voice the mic stays held in speaker mode. */
        private const val ECHO_HOLD_NS = 300_000_000L
        /** A played frame louder than this counts as someone talking (for the echo guard). */
        private const val ECHO_PLAY_PEAK = 600
    }

    /**
     * Speaker mode guard. With the phone on speaker the mic hears the other rider's
     * voice and sends it straight back, and two phones in one room feed each other
     * nonstop (the Build 30 test: one phone sent for the whole ride). The phone's echo
     * canceller cannot remove sound from ANOTHER phone. While this is on, the mic does
     * not send while someone else's voice is playing, like a walkie-talkie. With
     * earphones or a headset it is off, so riders can talk over each other.
     */
    @Volatile var speakerEchoGuard: Boolean = false
    @Volatile private var lastRemoteSoundNs = 0L
    /** 20 ms frames the echo guard held back. */
    @Volatile var echoGuardedFrames = 0L
        private set

    /**
     * Set when the mic or the speaker stopped working while running (for example the
     * phone's audio system restarted after a headset change). The app then restarts
     * the audio instead of riding on silently with a dead mic.
     */
    @Volatile var failure: String? = null
        private set

    /** Open mic: when true, speech is sent to the group. */
    @Volatile
    var micOpen: Boolean = false

    val vad = VoiceActivityDetector()

    @Volatile
    private var running = false

    private var recorder: AudioRecord? = null
    private var track: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    @Volatile private var preferredInput: AudioDeviceInfo? = null
    @Volatile private var preferredOutput: AudioDeviceInfo? = null

    private val encoder = OpusVoiceEncoder()
    private val highPass = HighPassFilter()
    private val autoGain = AutoGain()
    /** The app's own wind and background noise reducer (see NoiseSuppressor). */
    val noiseReducer = NoiseSuppressor()

    /**
     * Extra mic sensitivity (1.0 = normal). Applied BEFORE the speech check, so a
     * voice from further away still opens the gate.
     */
    @Volatile var micSensitivity: Double = 1.0

    /** Extra loudness for what you hear (1.0 = normal). A soft limiter stops it from distorting. */
    @Volatile var playbackBoost: Double = 1.0

    /**
     * True when the phone is handing the app a completely silent mic (all zeros for
     * about a second). Android does this when the app is in the background without a
     * foreground service, or when a system privacy switch is off.
     */
    /** The audio session id of the mic we opened, 0 when not running. */
    val recorderSessionId: Int get() = recorder?.audioSessionId ?: 0

    @Volatile var micBlocked: Boolean = false
        private set
    private var zeroFrames = 0

    // ---- delay test (see ToneProbe) ----
    @Volatile private var toneFreq = 0.0
    @Volatile private var toneFramesLeft = 0
    private var tonePhase = 0
    /** System.nanoTime() when the first frame of the latest beep was handed to the link. */
    @Volatile var lastToneSentNs = 0L
        private set
    /** Called on the playback thread when a beep is heard just before it is played: (pitch, nanoTime). */
    @Volatile var onToneHeard: ((Double, Long) -> Unit)? = null
    private var toneHeardActive = false

    /** Sends a short beep through the normal voice path. Safe from any thread. */
    fun injectTone(freq: Double) {
        if (!running || toneFramesLeft > 0) return
        toneFreq = freq
        tonePhase = 0
        toneFramesLeft = ToneProbe.TONE_FRAMES
    }

    /** How much the app is boosting your voice right now (1.0 = no boost). */
    val micBoost: Double get() = autoGain.currentGain

    /** Length of the phone's playback buffer in milliseconds (part of the delay you hear). */
    @Volatile var playbackBufferMs: Int = 0
        private set
    /**
     * Counts every 20 ms mic frame, sent or not, so a frame's number is also its time.
     * Up to Build 33 it only counted frames we sent, so after a pause a listener could not
     * tell new speech from an old piece that came the long way round through other riders
     * (the Link Lab showed one played 16 s late). See RelayRouter.
     */
    private var sendSeq = 0

    private class PeerStream {
        // Voice arrives 3 frames (one packet) at a time, so every setting is counted in
        // whole packets: start after one packet, grow up to three, never hold more than
        // six (360 ms), and only shed delay once two whole packets too many are waiting.
        // Build 31 still used single-frame settings, so one late packet cut the sound.
        val jitter = JitterBuffer(
            prebufferFrames = VoiceBundle.FRAMES_PER_PACKET,
            maxFrames = VoiceBundle.FRAMES_PER_PACKET * 6,
            catchUpExtraFrames = VoiceBundle.FRAMES_PER_PACKET * 2,
            adaptive = true,
            minPrebuffer = VoiceBundle.FRAMES_PER_PACKET,
            maxPrebuffer = VoiceBundle.FRAMES_PER_PACKET * 3,
            concealUnderrunFrames = 2,
            startAnywayTicks = 10, // 200 ms
            measured = true
        )
        val decoder = OpusVoiceDecoder()
        @Volatile var lastHeardMs = 0L
    }
    private val peers = ConcurrentHashMap<String, PeerStream>()

    /**
     * Turns the phone's own noise suppressor on or off. On some phones it
     * removes a voice that is not right next to the mic. Returns false if the
     * phone has none.
     */
    fun setPhoneNoiseSuppressor(on: Boolean): Boolean {
        val ns = noiseSuppressor ?: return false
        ns.enabled = on
        return true
    }

    /** Which built-in phone audio clean-up is switched on, for the test log. */
    val effectsInfo: String
        get() = "phone echo canceller=${echoCanceler != null}, phone noise suppressor=${noiseSuppressor != null}"

    /** Frames the codec had to make up because a packet never arrived. */
    val concealedFrames: Long get() = peers.values.sumOf { it.jitter.concealed }

    /** Packets that arrived too late to play. */
    val lateFrames: Long get() = peers.values.sumOf { it.jitter.lateDropped }

    /** How much audio is waiting to be played, in milliseconds (all riders added). */
    val bufferedMs: Int get() = peers.values.sumOf { it.jitter.bufferedFrames } * 20

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        failure = null
        lastRemoteSoundNs = 0L
        echoGuardedFrames = 0L
        vad.reset()
        peers.clear()
        sendSeq = 0
        lastSentSeq = -1
        bundle.clear()
        highPass.reset()
        autoGain.reset()
        noiseReducer.reset()
        zeroFrames = 0
        micBlocked = false

        val minRecord = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minRecord, FRAME_SAMPLES * 2 * 4)
        )
        recorder = rec

        // Ask the phone to cancel echo and background noise if it can.
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true }
        }
        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = NoiseSuppressor.create(rec.audioSessionId)?.also { it.enabled = true }
        }

        val minTrack = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val tr = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minTrack, FRAME_SAMPLES * 2 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        // Ask for a small buffer: the playback loop keeps it full, so its size
        // is delay the rider hears. The phone may refuse to go lower than its minimum.
        tr.setBufferSizeInFrames(FRAME_SAMPLES * PLAYBACK_BUFFER_FRAMES)
        playbackBufferMs = tr.bufferSizeInFrames * 1000 / SAMPLE_RATE
        track = tr
        applyPreferredDevices()
        tr.play()

        captureThread = Thread({ captureLoop(rec) }, "rylaide-capture").also { it.start() }
        playbackThread = Thread({ playbackLoop(tr) }, "rylaide-playback").also { it.start() }
    }

    /**
     * Pins the mic and speaker to specific devices (for example wired earphones)
     * instead of leaving the choice to the phone. Pass null to let Android choose.
     * Safe to call while running.
     */
    fun setPreferredDevices(input: AudioDeviceInfo?, output: AudioDeviceInfo?) {
        preferredInput = input
        preferredOutput = output
        applyPreferredDevices()
    }

    private fun applyPreferredDevices() {
        recorder?.setPreferredDevice(preferredInput)
        track?.setPreferredDevice(preferredOutput)
    }

    fun stop() {
        if (!running) return
        running = false
        // Stop the mic first: that wakes the capture thread if it is stuck in read() on a
        // dead mic, so it ends before the mic is released underneath it. (The speaker
        // thread finishes its 20 ms write by itself.)
        recorder?.let { try { it.stop() } catch (_: IllegalStateException) { } }
        captureThread?.join(500)
        playbackThread?.join(500)
        captureThread = null
        playbackThread = null

        echoCanceler?.release()
        noiseSuppressor?.release()
        echoCanceler = null
        noiseSuppressor = null

        recorder?.release()
        recorder = null

        track?.let {
            try { it.stop() } catch (_: IllegalStateException) { }
            it.release()
        }
        track = null
        peers.clear()
    }

    /** Stops and starts again with the same settings (used after [failure]). */
    fun restart() {
        stop()
        start()
    }

    /**
     * Called with a voice packet received from another rider. Safe from any
     * thread. [packet] is the 2-byte sequence number followed by Opus data.
     */
    private var lastPruneMs = 0L

    /** [riderKey] is the rider who made the voice, even if it reached us through other riders. */
    fun enqueuePlayback(riderKey: String, packet: ByteArray) {
        if (!running) return
        val frames = VoiceBundle.unpack(packet)
        if (frames.isEmpty()) return
        val stream = peers.getOrPut(riderKey) { PeerStream() }
        val now = System.currentTimeMillis()
        stream.lastHeardMs = now
        // A rider on a weak link sends bigger packets; make room for a whole one.
        stream.jitter.fitPacketFrames(frames.size)
        stream.jitter.arrived(frames[0].first, frames.size, android.os.SystemClock.elapsedRealtime())
        if (VoiceBundle.isAfterPause(packet)) stream.jitter.markResume(frames[0].first)
        for ((seq, opus) in frames) stream.jitter.put(seq, opus)
        if (now - lastPruneMs > 2000) {
            lastPruneMs = now
            peers.entries.removeAll { now - it.value.lastHeardMs > 15000 }
        }
    }

    private fun captureLoop(rec: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buffer = ShortArray(FRAME_SAMPLES)
        // The speech check only notices a word after it has started, so the
        // first syllable would be cut off. Keep the last few quiet frames and
        // send them first when speech begins.
        val preRoll = java.util.ArrayDeque<Pair<Int, ShortArray>>() // (frame number, audio)
        var speaking = false
        try {
            rec.startRecording()
        } catch (t: IllegalStateException) {
            if (running) failure = "the mic could not start"
            return
        }
        while (running) {
            var read = 0
            while (read < FRAME_SAMPLES && running) {
                val n = rec.read(buffer, read, FRAME_SAMPLES - read)
                if (n <= 0) {
                    // Before, this ended the mic silently for the rest of the ride.
                    if (running) failure = "the mic stopped working (code $n)"
                    return
                }
                read += n
            }
            if (!running) return
            val frameSeq = sendSeq
            sendSeq = (sendSeq + 1) and 0xFFFF
            if (toneFramesLeft > 0) {
                // Delay test: replace this mic frame with the next piece of the beep.
                ToneProbe.fill(buffer, toneFreq, tonePhase)
                tonePhase += FRAME_SAMPLES
                val first = toneFramesLeft == ToneProbe.TONE_FRAMES
                sendFrame(buffer, frameSeq)
                if (first) lastToneSentNs = System.nanoTime()
                toneFramesLeft--
                if (toneFramesLeft == 0) flushBundle()
                continue
            }
            var allZero = true
            for (v in buffer) if (v.toInt() != 0) { allZero = false; break }
            zeroFrames = if (allZero) zeroFrames + 1 else 0
            micBlocked = zeroFrames >= SILENT_FALLBACK_FRAMES
            // Always read so the recorder never backs up. Remove wind rumble,
            // then only send when the mic is open and the chunk looks like speech.
            highPass.process(buffer)
            noiseReducer.process(buffer)
            applySensitivity(buffer)
            val echoHeld = speakerEchoGuard && micOpen &&
                System.nanoTime() - lastRemoteSoundNs < ECHO_HOLD_NS
            if (!micOpen || echoHeld) {
                flushBundle()
                speaking = false
                preRoll.clear()
                if (echoHeld) {
                    echoGuardedFrames++
                } else {
                    // Keeps the on-screen level meter live. Not while the guard holds:
                    // the other rider's voice must not teach the gate what "quiet" is.
                    vad.isSpeech(buffer)
                }
                continue
            }
            if (vad.isSpeech(buffer)) {
                if (!speaking) {
                    speaking = true
                    for ((oldSeq, old) in preRoll) sendFrame(old, oldSeq)
                    preRoll.clear()
                }
                autoGain.process(buffer, vad.lastRms, true)
                sendFrame(buffer, frameSeq)
            } else {
                flushBundle()
                speaking = false
                preRoll.addLast(frameSeq to buffer.copyOf())
                while (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
            }
        }
    }

    private fun applySensitivity(samples: ShortArray) {
        val g = micSensitivity
        if (g <= 1.001) return
        for (i in samples.indices) {
            samples[i] = (samples[i] * g).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    // Frames waiting to go out together (see VoiceBundle). Only the capture thread touches these.
    private val bundle = ArrayList<ByteArray>(VoiceBundle.MAX_FRAMES)
    private var bundleFirstSeq = 0
    private var bundleAfterPause = true
    private var lastSentSeq = -1

    /**
     * How heavy our outgoing voice is. The mesh lowers it when the offline link is weak
     * (long range or something in the way), so fewer, smaller packets keep voice coming
     * through instead of being skipped. Read on the capture thread for every frame.
     */
    @Volatile var voiceLevel: VoiceLevel = VoiceLevel.NORMAL

    private fun sendFrame(pcm: ShortArray, seq: Int) {
        val level = voiceLevel
        encoder.bitrate = level.bitrate
        val opus = encoder.encode(pcm) ?: return
        if (opus.isEmpty() || opus.size > VoiceBundle.MAX_FRAME_BYTES) {
            // Never happens at our bitrate; if it did, the frame is skipped and the
            // listener's decoder fills the 20 ms gap.
            flushBundle()
            return
        }
        // A packet holds frames with consecutive numbers only.
        if (bundle.isNotEmpty() && seq != ((bundleFirstSeq + bundle.size) and 0xFFFF)) flushBundle()
        if (bundle.isEmpty()) {
            bundleFirstSeq = seq
            bundleAfterPause = lastSentSeq < 0 || seq != ((lastSentSeq + 1) and 0xFFFF)
        }
        lastSentSeq = seq
        bundle.add(opus)
        if (bundle.size >= level.framesPerPacket) flushBundle()
    }

    /** Sends whatever frames are waiting. Called when a bundle is full and as soon as speech stops. */
    private fun flushBundle() {
        if (bundle.isEmpty()) return
        val packet = VoiceBundle.pack(bundleFirstSeq, bundle, bundleAfterPause)
        bundle.clear()
        onMicPacket(packet)
    }

    /**
     * Every 20 ms: take one frame from each talking rider, add them together
     * and play the result. Writing to the AudioTrack blocks until it has room,
     * which keeps this loop paced at real time.
     */
    private fun playbackLoop(tr: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val mix = IntArray(FRAME_SAMPLES)
        val pcm = ShortArray(FRAME_SAMPLES)
        val out = ShortArray(FRAME_SAMPLES)
        val heard = ShortArray(FRAME_SAMPLES)
        while (running) {
            java.util.Arrays.fill(mix, 0)
            var peak = 0
            for (stream in peers.values) {
                val ok = when (val r = stream.jitter.take()) {
                    is JitterBuffer.Result.Packet -> stream.decoder.decode(r.data, pcm)
                    JitterBuffer.Result.Missing -> stream.decoder.conceal(pcm)
                    JitterBuffer.Result.Nothing -> false
                }
                if (ok) for (i in 0 until FRAME_SAMPLES) {
                    val v = pcm[i].toInt()
                    mix[i] += v
                    if (v > peak) peak = v else if (-v > peak) peak = -v
                }
            }
            if (peak > ECHO_PLAY_PEAK) lastRemoteSoundNs = System.nanoTime()
            val heardCallback = onToneHeard
            if (heardCallback != null) {
                for (i in 0 until FRAME_SAMPLES) heard[i] = mix[i].coerceIn(-32768, 32767).toShort()
                val f = ToneProbe.detect(heard)
                if (f > 0.0 && !toneHeardActive) {
                    toneHeardActive = true
                    heardCallback(f, System.nanoTime())
                } else if (f == 0.0) {
                    toneHeardActive = false
                }
            }
            val boost = playbackBoost
            for (i in 0 until FRAME_SAMPLES) {
                var v = mix[i] * boost
                // Soft limiter: loud peaks are rounded off instead of clipped.
                if (v > 16000.0 || v < -16000.0) v = 32767.0 * Math.tanh(v / 32767.0)
                out[i] = v.coerceIn(-32768.0, 32767.0).toInt().toShort()
            }
            val written = tr.write(out, 0, FRAME_SAMPLES)
            if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                // The speaker went away under us (audio system restart, device change).
                if (running) failure = "the speaker stopped working"
                return
            }
            if (written < 0) Thread.sleep(20) // track not ready: avoid a busy loop
        }
    }
}

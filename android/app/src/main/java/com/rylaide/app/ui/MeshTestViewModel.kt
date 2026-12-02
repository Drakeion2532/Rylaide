// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.ui

import android.app.Application
import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.location.Location
import android.location.LocationManager
import androidx.core.location.LocationListenerCompat
import com.rylaide.app.mesh.GeoMath
import com.rylaide.app.mesh.Position
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.rylaide.app.audio.AudioRouteManager
import com.rylaide.app.audio.IntercomAudioEngine
import com.rylaide.app.mesh.MeshDiscoveryManager
import com.rylaide.app.mesh.SessionState
import com.rylaide.app.service.RideService
import java.util.concurrent.atomic.AtomicLong

/**
 * Holds the Sprint 1 test: mesh link + audio engine. Lives in a ViewModel so
 * rotating the screen does not drop the connection.
 */
class MeshTestViewModel(app: Application) : AndroidViewModel(app), MeshDiscoveryManager.Listener {

    companion object {
        private const val MAX_AUDIO_RESTARTS = 5
        private const val FULL_LOG_LINES = 2000
        /** The free relay for the internet path. A public address, not a key: it only passes on sealed packets. */
        const val DEFAULT_RELAY_URL = "wss://rylaide-relay.shubhanpunde.workers.dev"
    }

    var running by mutableStateOf(false)
        private set
    var status by mutableStateOf("Not started")
        private set
    var peers by mutableStateOf<List<MeshDiscoveryManager.Peer>>(emptyList())
        private set
    var micOpen by mutableStateOf(false)
        private set
    var audioRoute by mutableStateOf("-")
        private set

    val log = mutableStateListOf<String>()

    /**
     * Every line of this ride, oldest first, with the time, for Copy log. The screen only
     * shows the newest 60; Build 31 copied just those 60, so the start of a ride (build,
     * internet status) was missing from the road-test log.
     */
    private val fullLog = ArrayList<String>()
    private val timeFormat = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

    val framesSent = AtomicLong(0)
    val framesReceived = AtomicLong(0)

    private val mesh = MeshDiscoveryManager(app, this)
    private val engine = IntercomAudioEngine { packet ->
        mesh.sendAudio(packet)
        framesSent.incrementAndGet()
    }

    init {
        // Lighter voice when the offline link is weak (long range or something in the way).
        mesh.onVoiceLevelChanged = { engine.voiceLevel = it }
    }

    val currentLevel: Double get() = engine.vad.lastRms
    val concealedFrames: Long get() = engine.concealedFrames
    val lateFrames: Long get() = engine.lateFrames
    val bufferedMs: Int get() = engine.bufferedMs
    /** Riders we can hear right now, including ones reached through other riders. */
    val reachableText: String
        get() {
            val list = mesh.reachable
            if (list.isEmpty()) return "none yet"
            return list.joinToString(", ") {
                if (it.hops == 1) "${it.name} (direct${if (it.weak) ", weak signal" else ""})" else "${it.name} (${it.hops} hops)"
            }
        }
    /** Riders we can hear. hops 1 means direct; weak means their direct signal is fading. */
    val reachableRiders: List<MeshDiscoveryManager.Reach> get() = mesh.reachable
    /** What the voice is set to right now, e.g. "weak link: lighter voice (12 kbps)". */
    val voiceLevelText: String get() = "Voice: " + mesh.voiceLevel.label

    /** Address of the relay server for the internet path, e.g. wss://rylaide-relay.you.workers.dev. Empty = offline only. */
    var relayUrl by mutableStateOf(
        getApplication<Application>().getSharedPreferences("rylaide", Context.MODE_PRIVATE)
            .getString("relayUrl", "").orEmpty().ifBlank { DEFAULT_RELAY_URL }
    )
        private set

    /** Type "off" in the relay field to ride offline only; an empty field goes back to the built-in relay on the next launch. */
    private val relayForStart: String get() = relayUrl.trim().let { if (it.equals("off", ignoreCase = true)) "" else it }

    fun updateRelayUrl(value: String) {
        relayUrl = value
        getApplication<Application>().getSharedPreferences("rylaide", Context.MODE_PRIVATE)
            .edit().putString("relayUrl", value.trim()).apply()
    }

    val internetUp: Boolean get() = mesh.internetUp

    // ---- Distance between riders (GPS) ----

    var distanceLine by mutableStateOf("Distance to riders: waiting for GPS…")
        private set
    var farthestLine by mutableStateOf("")
        private set
    private var farthestLinkedM = 0.0
    private var lastFix: Location? = null

    private val locationListener = object : LocationListenerCompat {
        override fun onLocationChanged(location: Location) {
            // A GPS fix is better than a network one: keep a network fix only if it is clearly sharper.
            val old = lastFix
            if (old != null && location.provider != LocationManager.GPS_PROVIDER &&
                old.provider == LocationManager.GPS_PROVIDER &&
                System.currentTimeMillis() - old.time < 5000 && location.accuracy > old.accuracy
            ) return
            lastFix = location
            mesh.updateMyPosition(Position(location.latitude, location.longitude, location.accuracy.toInt()))
        }
    }
    private var locationOn = false

    private fun startLocation() {
        val ctx = getApplication<Application>()
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            distanceLine = "Distance to riders: needs the Location permission"
            return
        }
        try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (lm.isProviderEnabled(provider)) {
                    lm.requestLocationUpdates(provider, 1000L, 0f, locationListener, Looper.getMainLooper())
                    locationOn = true
                }
            }
            if (!locationOn) distanceLine = "Distance to riders: turn the phone Location switch on"
        } catch (t: Throwable) {
            addLog("GPS could not start: ${t.message}")
        }
    }

    private fun stopLocation() {
        if (!locationOn) return
        try {
            (getApplication<Application>().getSystemService(Context.LOCATION_SERVICE) as LocationManager)
                .removeUpdates(locationListener)
        } catch (_: Throwable) { }
        locationOn = false
        lastFix = null
    }

    /** Called twice a second by the screen. Updates the distance lines and the farthest-with-voice record. */
    fun refreshDistance() {
        val fix = lastFix
        val list = mesh.distances
        distanceLine = when {
            !running -> "Distance to riders: start first"
            fix == null -> "Distance to riders: waiting for this phone's GPS…"
            list.isEmpty() -> "Distance to riders: no GPS heard from other riders yet (this phone ±${fix.accuracy.toInt()} m)"
            else -> "Distance to riders: " + list.joinToString(" · ") {
                "${it.name} ${GeoMath.format(it.meters)} (±${it.accuracyM} m, ${it.ageSec} s ago)"
            }
        }
        if (mesh.connectedCount() > 0 && list.isNotEmpty() && !mesh.congested) {
            val d = list.maxOf { it.meters }
            if (d > farthestLinkedM) farthestLinkedM = d
        }
        farthestLine = if (farthestLinkedM > 0) "Farthest distance while linked: ${GeoMath.format(farthestLinkedM)}" else ""
    }
    val playedText: String get() = "Voice played from: internet ${mesh.playedViaInternet} · offline link ${mesh.playedViaNearby}"
    val sessionState: SessionState get() = mesh.sessionState
    val isEncrypted: Boolean get() = mesh.encrypted
    val encryptionText: String get() = if (!mesh.encrypted) "Encryption: off" else "Encryption: on · forged packets refused: ${mesh.cryptoForged} · repeats dropped: ${mesh.cryptoRepeats}"
    val sessionText: String get() = "Session: ${mesh.sessionState} (offline link ${mesh.offlinePathState}, internet ${mesh.internetPathState})"

    @Volatile private var lastNetwork: Network? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Android reports the current network the moment we start watching. That is
            // not a change: in Build 31 it cancelled the relay connection that was just
            // being opened. Only a real switch (Wi-Fi to mobile data and back) reconnects.
            val before = lastNetwork
            lastNetwork = network
            if (before != null && before != network) mesh.internetReconnect()
        }
    }
    private var networkCallbackSet = false

    val linkRttMs: Int get() = mesh.linkRttMs
    val audioDropped: Int get() = mesh.audioDropped
    val linkRttWorstMs: Int get() = mesh.linkRttWorstMs
    private var thresholdState by mutableStateOf(engine.vad.threshold)
    var vadThreshold: Double
        get() = thresholdState
        set(value) {
            thresholdState = value
            engine.vad.threshold = value
        }

    private var autoLevelState by mutableStateOf(true)
    /** Automatic mic level: the gate follows the background noise and quiet voices get a boost. */
    var autoLevel: Boolean
        get() = autoLevelState
        set(value) {
            autoLevelState = value
            engine.vad.auto = value
        }

    private var phoneNsState by mutableStateOf(true)
    /** The phone's own noise suppressor. Turn it off if your voice only comes through close to the mic. */
    var phoneNoiseSuppressor: Boolean
        get() = phoneNsState
        set(value) {
            phoneNsState = value
            engine.setPhoneNoiseSuppressor(value)
            addLog("Phone noise suppressor: " + if (value) "ON" else "OFF")
        }

    /** 2-phone fast link mode. Both phones must match. Takes effect the next time you tap Start. */
    var fastMode by mutableStateOf(false)
    val linkDrops: Int get() = mesh.drops

    /** The few numbers a range test needs, shown at the top of Diagnostics so nobody has to scroll. */
    val testSummary: String
        get() = mesh.timings.summary(mesh.drops) +
            "\n" + voiceLevelText +
            (if (farthestLine.isNotEmpty()) "\n$farthestLine" else "") +
            "\n" + delayTestText.substringBefore(" One way").substringBefore(" Accuracy") +
            "\n" + internetLine +
            (if (mesh.voiceSkippedBacklog > 0) "\nOffline link busy: skipped ${mesh.voiceSkippedBacklog} voice packets to stay live" else "") +
            (if (mesh.voiceSkippedSlowRider > 0 || mesh.relaySkipped > 0) "\nSlow rider skipped: ${mesh.voiceSkippedSlowRider} of our packets, ${mesh.relaySkipped} passed-on packets (the others still got them)" else "") +
            (if (engine.speakerEchoGuard) "\nSpeaker mode: one person talks at a time (stops echo). Use earphones to talk over each other." else "") +
            (if (audioRestarts > 0) "\nAudio restarted $audioRestarts time(s) after a mic or speaker fault" else "")

    /** One line on the internet path for the test panels. */
    val internetLine: String
        get() = when {
            !mesh.internetEnabled -> "Internet: off for this ride"
            mesh.internetUp -> "Internet: connected"
            mesh.internetProblem.isNotEmpty() -> "Internet: down · ${mesh.internetProblem}"
            else -> "Internet: connecting…"
        }

    private var noiseLevelState by mutableStateOf(com.rylaide.app.audio.NoiseSuppressor.Level.LOW)
    /** Strength of Rylaide's own wind and background noise reducer. Planned as a paid feature later. */
    var noiseLevel: com.rylaide.app.audio.NoiseSuppressor.Level
        get() = noiseLevelState
        set(value) {
            noiseLevelState = value
            engine.noiseReducer.level = value
            addLog("Rylaide noise reducer: ${value.label}")
        }

    var linkType by mutableStateOf(MeshDiscoveryManager.LinkType.STEADY)

    enum class VoiceGate(val label: String) {
        AUTO("Auto"),
        SENSITIVE("Sensitive (picks up quieter voice)"),
        ALWAYS("Always send (nothing is cut off)")
    }
    private var voiceGateState by mutableStateOf(VoiceGate.AUTO)
    /** How easily your voice opens the mic. Use Always send if the other rider misses words. */
    var voiceGate: VoiceGate
        get() = voiceGateState
        set(value) {
            voiceGateState = value
            engine.vad.sensitive = value == VoiceGate.SENSITIVE
            engine.vad.alwaysSend = value == VoiceGate.ALWAYS
            addLog("Voice detection: ${value.label}")
        }

    private var boostState by mutableStateOf(1.0)
    /** Extra loudness of what you hear: 1x, 2x, 3x or 4x. */
    var incomingBoost: Double
        get() = boostState
        set(value) {
            boostState = value
            engine.playbackBoost = value
            addLog("Incoming voice boost: x${"%.0f".format(value)}")
        }

    /** True while the phone is giving the app a silent mic. */
    var micBlocked by mutableStateOf(false)
        private set
    private var lastMicBlocked = false

    /**
     * Asks Android directly whether it is silencing our mic (Android 10 and newer). That is the
     * real signal. A run of zero samples is not: the phone's noise filter can give exact zeros
     * in a quiet room, which falsely looked like a blocked mic in Build 20.
     */
    private fun isMicSilencedByAndroid(): Boolean {
        if (!running) return false
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            return try {
                val am = getApplication<Application>().getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val id = engine.recorderSessionId
                am.activeRecordingConfigurations.any { it.clientAudioSessionId == id && it.isClientSilenced }
            } catch (_: Throwable) { false }
        }
        return engine.micBlocked
    }

    /** Called twice a second by the screen: logs when the mic gets blocked or comes back. */
    fun checkMicBlocked() {
        val now = isMicSilencedByAndroid()
        micBlocked = now
        if (now != lastMicBlocked) {
            lastMicBlocked = now
            addLog(
                if (now) "MIC BLOCKED: the phone is giving us a silent mic. Is the app in the background, or is a privacy switch off?"
                else "Mic is working again"
            )
        }
    }

    /** Called by the screen when the app goes behind another app or the screen turns off. */
    fun noteAppVisible(visible: Boolean) {
        if (running) addLog(if (visible) "App back on screen" else "App went to the background (screen off or another app)")
    }

    /** Rough end-to-end delay, not counting the headset. See the note on the screen. */
    val estimatedDelayMs: Int
        get() {
            val link = if (mesh.linkRttMs > 0) mesh.linkRttMs / 2 else 100
            val jitter = maxOf(engine.bufferedMs, 40)
            // 20 frame + 10 encode + 20 decode, plus 40 for the two frames that wait to be packed with a third.
            return 20 + 10 + 20 + 40 + link + jitter + engine.playbackBufferMs
        }

    // ---- delay test: this phone sends beeps, the other phone answers ----
    var delayTestText by mutableStateOf("Delay test: not run yet")
        private set
    var delayTestRunning by mutableStateOf(false)
        private set
    private val pongLatch = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
    @Volatile private var pongAtNs = 0L

    /** Installed while running: answers a ping with a pong, and notes when a pong arrives. */
    private fun installToneListener() {
        engine.onToneHeard = { freq, atNs ->
            if (freq == com.rylaide.app.audio.ToneProbe.PING_HZ) {
                engine.injectTone(com.rylaide.app.audio.ToneProbe.PONG_HZ)
            } else {
                val latch = pongLatch.get()
                if (latch != null) {
                    pongAtNs = atNs
                    latch.countDown()
                }
            }
        }
    }

    /**
     * Sends 10 beeps through the real voice path and times each answer. The other
     * phone only needs to be running (it answers by itself). Mic must be muted on both.
     */
    fun runDelayTest() {
        if (!running || delayTestRunning) return
        delayTestRunning = true
        delayTestText = "Delay test: running (you will hear beeps)..."
        Thread({
            val trips = ArrayList<Long>()
            val total = 10
            try {
                for (i in 1..total) {
                    if (!running) break
                    val latch = java.util.concurrent.CountDownLatch(1)
                    pongLatch.set(latch)
                    engine.injectTone(com.rylaide.app.audio.ToneProbe.PING_HZ)
                    if (latch.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
                        val rttMs = (pongAtNs - engine.lastToneSentNs) / 1_000_000
                        if (rttMs in 1L..2000L) trips.add(rttMs)
                    }
                    pongLatch.set(null)
                    Thread.sleep(900)
                }
            } finally {
                pongLatch.set(null)
            }
            val s = com.rylaide.app.audio.ToneProbe.summarize(total, trips)
            val text = if (s.answered == 0) {
                "Delay test: no answer. Is the other phone running and linked? Keep both mics muted."
            } else {
                val oneWay = s.medianMs / 2
                "Delay test: ${s.answered} of ${s.sent} answered. Round trip min/median/max ${s.minMs}/${s.medianMs}/${s.maxMs} ms. " +
                    "One way, from encoder to the speaker queue, about $oneWay ms (plus the phone's playback buffer ${engine.playbackBufferMs} ms). " +
                    "Accuracy about plus or minus 30 ms. Does not include the microphone, the headset, or the sound travelling through air."
            }
            mainHandler.post {
                delayTestText = text
                delayTestRunning = false
                addLog(text)
            }
        }, "rylaide-delay-test").start()
    }

    /** True while the reducer thinks it hears wind. */
    val windDetected: Boolean get() = engine.noiseReducer.windDetected

    private var sensitivityState by mutableStateOf(1.0)
    /** Extra mic sensitivity, 1x to 8x. Raise it if you have to hold the mic close to talk. */
    var micSensitivity: Double
        get() = sensitivityState
        set(value) {
            sensitivityState = value
            engine.micSensitivity = value
        }

    /** The level above which your voice is sent right now. */
    val gateLevel: Double get() = engine.vad.effectiveThreshold
    val micBoost: Double get() = engine.micBoost
    val playbackBufferMs: Int get() = engine.playbackBufferMs

    private val routeManager by lazy { AudioRouteManager(getApplication<Application>()) }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = onDevicesChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = onDevicesChanged()
    }

    /**
     * Earphones, a Bluetooth headset or a USB receiver coming or going: follow it,
     * without the rider having to stop and start.
     */
    private fun onDevicesChanged() {
        if (!running) return
        val newRoute = routeManager.detectBestRoute()
        val changed = newRoute.name != audioRoute
        // On Android 12+ this is cheap and also catches a Bluetooth headset that
        // finishes connecting a moment after it appears.
        if (changed || android.os.Build.VERSION.SDK_INT >= 31) {
            audioRoute = routeManager.connectBestAvailableRoute().name
        }
        applyRoute()
        if (changed) {
            addLog("Audio route changed to $audioRoute")
            addLog(routeManager.describeDevices())
            if (audioRoute == "BLUETOOTH_HEADSET") scheduleBluetoothRetry()
        }
    }

    /** Some headsets need a second try before the call link comes up. */
    private fun scheduleBluetoothRetry() {
        mainHandler.postDelayed({
            if (running && audioRoute == "BLUETOOTH_HEADSET" && !routeManager.bluetoothCallReady()) {
                routeManager.connectBestAvailableRoute()
                applyRoute()
                addLog("Bluetooth headset: trying the call link again")
            }
        }, 3000)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun applyRoute() {
        val route = runCatching { com.rylaide.app.audio.AudioRoute.valueOf(audioRoute) }.getOrNull() ?: return
        val (input, output) = routeManager.preferredDevices(route)
        engine.setPreferredDevices(input, output)
        engine.speakerEchoGuard = route == com.rylaide.app.audio.AudioRoute.PHONE_SPEAKER
    }

    // ---- Audio self-repair: a dead mic or speaker is restarted instead of riding on silent ----
    private var audioRestarts = 0
    private val audioWatchdog = object : Runnable {
        override fun run() {
            if (!running) return
            val problem = engine.failure
            if (problem != null) {
                if (audioRestarts < MAX_AUDIO_RESTARTS) {
                    audioRestarts++
                    addLog("Audio problem: $problem. Restarting the audio (#$audioRestarts)…")
                    engine.restart()
                    applyRoute()
                } else if (audioRestarts == MAX_AUDIO_RESTARTS) {
                    audioRestarts++
                    addLog("Audio problem: $problem. Restarting did not help. Tap End ride, then start again.")
                }
            }
            mainHandler.postDelayed(this, 1000)
        }
    }

    /** Call only after the runtime permissions have been granted. */
    private var lastGroupCode = ""

    /**
     * The log as plain text, oldest line first, for pasting into a message. The group
     * code and the relay address are replaced so nothing private is shared by accident.
     */
    fun exportLog(): String {
        val lines = synchronized(fullLog) { fullLog.toList() }
        var text = "Rylaide log (group code and relay address hidden)\n" +
            "$sessionText\n${mesh.timings.summary(mesh.drops)}\n$internetLine\n$delayTestText\n" +
            "Voice packets sent ${framesSent.get()}, received ${framesReceived.get()}\n" +
            "Speaker echo guard held the mic for ${engine.echoGuardedFrames * 20 / 1000} s · audio restarts: $audioRestarts\n\n" +
            lines.joinToString("\n")
        if (lastGroupCode.isNotBlank()) text = text.replace(lastGroupCode, "<code>")
        val relay = relayUrl.trim()
        if (relay.isNotBlank()) text = text.replace(relay, "<relay>")
        return text
    }

    fun start(groupCode: String, name: String) {
        if (running) return
        lastGroupCode = groupCode
        synchronized(fullLog) { fullLog.clear() }
        audioRestarts = 0
        lastNetwork = null
        val context = getApplication<Application>()
        audioRoute = routeManager.connectBestAvailableRoute().name
        framesSent.set(0)
        framesReceived.set(0)
        engine.start()
        installToneListener()
        applyRoute()
        mesh.start(groupCode, name, fastMode, linkType, relayForStart)
        if (relayForStart.isNotBlank()) {
            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.registerDefaultNetworkCallback(networkCallback)
                networkCallbackSet = true
            } catch (t: Throwable) {
                addLog("Network watcher could not start: ${t.message}")
            }
        }
        try {
            RideService.start(context)
            addLog("Ride service started (keeps the mic and link alive in the background)")
        } catch (t: Throwable) {
            addLog("Ride service could not start: ${t.message}")
        }
        running = true
        mainHandler.postDelayed(audioWatchdog, 1000)
        farthestLinkedM = 0.0
        startLocation()
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
        addLog("Started. Audio route: $audioRoute")
        fun granted(p: String) =
            ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        addLog(
            "Build 35, jitter buffer sized from measured jitter + waits for late words, Build 34 per-rider backlog limit + stale voice dropped + frames numbered by time + minimal voice level + jitter buffer never replays old voice, Build 33 lighter voice on a weak link + weak-signal warning per rider, speaker echo guard + jitter buffer sized for 3-frame packets + voice handled off the screen thread + smarter backlog guards + audio self-repair + full copied log + Wi-Fi low-latency lock, voice sent 3 frames per packet + faster backlog guard + internet status shown + built-in relay address + ride test panel on the ride screen + test summary at top + copy log + shared engine + staggered reconnect + delay test beeps + real Home and ride screens + encryption + hidden group code + transport layer + session state + internet path + offline link, backlog guard + ride service + road fixes, relay through other riders + steady link type + noise levels + link mode switch + link delay readout + wind and noise reducer + auto device switching (Android ${android.os.Build.VERSION.SDK_INT}). Permissions: " +
                "coarse=${granted(Manifest.permission.ACCESS_COARSE_LOCATION)} " +
                "fine=${granted(Manifest.permission.ACCESS_FINE_LOCATION)} " +
                "mic=${granted(Manifest.permission.RECORD_AUDIO)}"
        )
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        val locationOn = androidx.core.location.LocationManagerCompat.isLocationEnabled(locationManager)
        addLog("Audio: ${engine.effectsInfo}")
        addLog("Playback buffer: ${engine.playbackBufferMs} ms (part of the delay you hear)")
        addLog(routeManager.describeDevices())
        addLog("Phone Location switch: " + if (locationOn) "ON" else "OFF - turn it on, Nearby needs it")
        val bluetoothOn = android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
        addLog("Bluetooth: " + if (bluetoothOn) "ON" else "OFF - turn it on")
    }

    fun stop() {
        if (!running) return
        engine.micOpen = false
        micOpen = false
        engine.onToneHeard = null
        engine.stop()
        mesh.stop()
        stopLocation()
        if (networkCallbackSet) {
            try {
                (getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .unregisterNetworkCallback(networkCallback)
            } catch (_: Throwable) { }
            networkCallbackSet = false
        }
        RideService.stop(getApplication<Application>())
        val audioManager = getApplication<Application>().getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        mainHandler.removeCallbacksAndMessages(null)
        routeManager.release()
        running = false
        status = "Stopped"
        addLog("Stopped")
    }

    fun setMic(open: Boolean) {
        micOpen = open
        engine.micOpen = open
    }

    private fun addLog(line: String) {
        log.add(0, line)
        while (log.size > 60) log.removeAt(log.size - 1)
        synchronized(fullLog) {
            fullLog.add(timeFormat.format(java.util.Date()) + "  " + line)
            if (fullLog.size > FULL_LOG_LINES) fullLog.subList(0, fullLog.size - FULL_LOG_LINES).clear()
        }
    }

    // ---- MeshDiscoveryManager.Listener (onStatus and onPeersChanged on the main thread, onAudioFrame on the network thread) ----

    override fun onStatus(message: String) {
        status = message
        addLog(message)
    }

    override fun onPeersChanged(peers: List<MeshDiscoveryManager.Peer>) {
        this.peers = peers
    }

    override fun onAudioFrame(fromEndpointId: String, packet: ByteArray) {
        framesReceived.incrementAndGet()
        engine.enqueuePlayback(fromEndpointId, packet)
    }

    override fun onCleared() {
        stop()
        super.onCleared()
    }
}

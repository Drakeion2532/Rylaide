// Copyright (c) 2026 Shubhan Punde · https://github.com/Drakeion2532/Rylaide · All rights reserved · sp2532-19f472e3b826
package com.rylaide.app.mesh

/** A way to carry voice over the internet. Two exist: WebSocket ([InternetLink]) and plain UDP ([UdpLink]). */
interface InternetPath {
    interface Listener {
        fun onInternetState(up: Boolean)
        fun onInternetMessage(bytes: ByteArray)
    }

    val up: Boolean
    /** Plain-words reason the path is not up (empty while up or before the first try). */
    val lastProblem: String get() = ""
    fun start(serverUrl: String, room: String)
    fun stop()
    fun reconnectNow()
    fun send(bytes: ByteArray): Boolean
}

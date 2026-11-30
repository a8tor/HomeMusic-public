package com.eddyizm.tempus.equalizer

import android.media.AudioRouting

internal data class OutputState(
    val devices: List<OutputRoute> = emptyList(),
    val selected: OutputRoute? = null,
    val confirmed: Boolean = false,
    val remote: Boolean = false
)

/** Main-thread reconciliation. The service owns the independent AudioDeviceCallback. */
internal class RouteWatcher(private val audio: RouteIo, private val onChanged: (OutputState) -> Unit) {
    data class Port(val id: Int, val type: Int, val route: OutputRoute?, val externalMedia: Boolean)

    interface RouteIo {
        fun now(): Long
        fun postAtTime(task: Runnable, time: Long)
        fun cancel(task: Runnable)
        fun outputs(): List<Port>
        fun actualPort(track: AudioRouting): Int?
        fun likelyPort(): Int?
        fun observe(track: AudioRouting, changed: () -> Unit): () -> Unit
    }

    private class Window(val started: Long, val previous: Port?) {
        val deadline = started + PROBES.last()
        var readyAt = started + PROBES.first()
        var topologyChanged = false
    }

    private var ports: List<Port> = emptyList()
    private var source: AudioRouting? = null
    private var stopListening: (() -> Unit)? = null
    private var sourceGeneration = 0L
    private var playing = false
    private var remote = false
    private var closed = false
    private var state = OutputState()
    private var selectedPort: Port? = null
    private var confirmed = false
    private var window: Window? = null
    private var nextRead: Runnable? = null

    fun watch(track: AudioRouting?, isPlaying: Boolean, isRemote: Boolean) {
        if (closed || (source === track && playing == isPlaying && remote == isRemote)) return
        detach()
        source = track
        playing = isPlaying
        remote = isRemote
        // A current prediction can prepare DSP gains until the new track reports its route.
        confirmed = false
        if (track != null && playing && !remote) {
            val token = sourceGeneration
            stopListening = audio.observe(track) {
                if (!closed && token == sourceGeneration) routingSignal()
            }
        }
        refresh(sourceChanged = true)
    }

    /** Called for both topology callbacks and explicit requests for a fresh snapshot. */
    fun refresh() = refresh(sourceChanged = false)

    private fun refresh(sourceChanged: Boolean) {
        if (closed) return
        val previous = selectedPort
        val topologyChanged = captureOutputs()
        if (remote) {
            finish(null)
            return
        }
        if (topologyChanged || sourceChanged || window == null) {
            startOrExtend(previous, topologyChanged)
        }
    }

    private fun routingSignal() {
        val previous = selectedPort
        if (captureOutputs()) {
            startOrExtend(previous, topologyChanged = true)
        } else {
            val current = window
            if (current == null) startOrExtend(previous, topologyChanged = false)
            else if (audio.now() >= current.readyAt) reconcile(current)
        }
    }

    private fun captureOutputs(): Boolean {
        val current = audio.outputs()
        val changed = current.size != ports.size || current.zip(ports).any { (new, old) ->
            new.id != old.id || new.type != old.type || new.route?.routeKey != old.route?.routeKey
        }
        val selected = selectedPort
        ports = current
        // Withdraw a removed port immediately, even if the track still reports it.
        publish(ports.firstOrNull { it.id == selected?.id && it.type == selected.type && it.route != null })
        return changed
    }

    private fun startOrExtend(previous: Port?, topologyChanged: Boolean) {
        val now = audio.now()
        val current = window ?: Window(now, previous).also { window = it }
        current.topologyChanged = current.topologyChanged || topologyChanged
        // Trailing debounce on meaningful changes, with a fixed deadline for this burst.
        current.readyAt = minOf(now + PROBES.first(), current.deadline)
        schedule(current, current.readyAt)
    }

    private fun schedule(current: Window, time: Long) {
        nextRead?.let(audio::cancel)
        val task = object : Runnable {
            override fun run() {
                if (closed || window !== current || nextRead !== this) return
                val previous = selectedPort
                if (captureOutputs() && audio.now() < current.deadline) {
                    startOrExtend(previous, topologyChanged = true)
                } else reconcile(current)
            }
        }
        nextRead = task
        audio.postAtTime(task, time)
    }

    private fun reconcile(current: Window) {
        val id = if (playing) source?.let(audio::actualPort) else audio.likelyPort()
        val port = ports.firstOrNull { it.id == id && it.route != null }
        val now = audio.now()
        val unchanged = port != null && port.id == current.previous?.id &&
            port.route?.routeKey == current.previous.route?.routeKey
        if (now < current.deadline && (port == null || (current.topologyChanged && unchanged))) {
            schedule(current, PROBES.first { current.started + it > now } + current.started)
            return
        }
        finish(port ?: if (playing) null else fallbackPort())
    }

    private fun fallbackPort(): Port? {
        val external = ports.filter { it.externalMedia }
        if (external.isEmpty()) return ports.firstOrNull { it.route?.category == "speaker" }
        val first = external.first()
        val route = first.route ?: return null
        // Treat several media profiles as one physical output only with a common address.
        return first.takeIf { external.size == 1 || (route.deviceKey != null &&
            external.all { it.route?.routeKey == route.routeKey }) }
    }

    private fun finish(port: Port?) {
        cancelWindow()
        confirmed = playing && port != null
        publish(port)
    }

    private fun publish(port: Port?) {
        selectedPort = port.takeUnless { remote }
        if (selectedPort == null) confirmed = false
        val routes = ports.mapNotNull { it.route }.distinctBy { it.routeKey }
        val updated = OutputState(routes, selectedPort?.route, confirmed, remote)
        if (updated == state) return
        state = updated
        onChanged(updated)
    }

    private fun detach() {
        sourceGeneration++
        stopListening?.invoke()
        stopListening = null
    }

    private fun cancelWindow() {
        window = null
        nextRead?.let(audio::cancel)
        nextRead = null
    }

    fun release() {
        closed = true
        cancelWindow()
        detach()
        source = null
    }

    private companion object {
        val PROBES = longArrayOf(150, 400, 800, 1500)
    }
}

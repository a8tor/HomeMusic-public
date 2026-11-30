package com.eddyizm.tempus.equalizer

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log

/** Platform reads and callbacks stay on the service's main handler. */
internal class AndroidRouteIo(
    private val context: Context,
    private val audio: AudioManager,
    private val handler: Handler,
    private val mediaAttributes: AudioAttributes
) : RouteWatcher.RouteIo {
    override fun now(): Long = SystemClock.uptimeMillis()

    override fun postAtTime(task: Runnable, time: Long) { handler.postAtTime(task, time) }

    override fun cancel(task: Runnable) { handler.removeCallbacks(task) }

    override fun outputs(): List<RouteWatcher.Port> = guarded("read outputs") {
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }.map { device ->
            val type = device.type
            val media = type !in NON_MEDIA_PORTS
            val route = if (media) OutputRoute.fromDevice(context, device) else null
            RouteWatcher.Port(device.id, type, route, media && route?.category != "speaker")
        }.sortedBy { it.id }
    }.orEmpty()

    override fun actualPort(track: AudioRouting): Int? = guarded("read track route") {
        if (Build.VERSION.SDK_INT >= 36) track.routedDevices.singleOrNull()?.id else track.routedDevice?.id
    }

    override fun likelyPort(): Int? = if (Build.VERSION.SDK_INT >= 33) guarded("predict media output") {
        audio.getAudioDevicesForAttributes(mediaAttributes).singleOrNull()?.id
    } else null

    override fun observe(track: AudioRouting, changed: () -> Unit): () -> Unit {
        val listener = AudioRouting.OnRoutingChangedListener { if (it === track) changed() }
        guarded("listen to track route") { track.addOnRoutingChangedListener(listener, handler) }
        return { guarded("remove track listener") { track.removeOnRoutingChangedListener(listener) } }
    }

    private inline fun <T> guarded(operation: String, read: () -> T): T? = try {
        read()
    } catch (e: Exception) {
        Log.w("EqRouteWatcher", "Cannot $operation", e)
        null
    }

    private companion object {
        val NON_MEDIA_PORTS = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_TELEPHONY,
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX)
    }
}

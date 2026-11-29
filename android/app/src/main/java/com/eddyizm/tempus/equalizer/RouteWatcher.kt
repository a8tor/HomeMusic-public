package com.eddyizm.tempus.equalizer

import android.content.Context
import android.media.AudioRouting
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread

@MainThread
internal class RouteWatcher(
    private val context: Context,
    private val onRouteChanged: (OutputRoute?) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var routing: AudioRouting? = null
    private var hasRoute = false
    private var lastKey: String? = null
    private val readRoute = Runnable {
        val source = routing ?: return@Runnable
        val route = try {
            // An AudioTrack which has not started playing can report no routed device yet.
            val device = source.routedDevice ?: return@Runnable
            OutputRoute.fromDevice(context, device)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read audio route", e)
            null
        }
        if (!hasRoute || route?.routeKey != lastKey) {
            hasRoute = true
            lastKey = route?.routeKey
            onRouteChanged(route)
        }
    }
    private val listener = AudioRouting.OnRoutingChangedListener { source ->
        if (source === routing) refresh()
    }

    fun watch(source: AudioRouting?) {
        if (routing === source) return
        release()
        routing = source
        try {
            source?.addOnRoutingChangedListener(listener, main)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot observe audio route", e)
        }
        refresh()
    }

    fun refresh() {
        main.removeCallbacks(readRoute)
        if (routing != null) main.postDelayed(readRoute, DEBOUNCE_MS)
    }

    fun release() {
        main.removeCallbacks(readRoute)
        val old = routing
        routing = null
        hasRoute = false
        lastKey = null
        try {
            old?.removeOnRoutingChangedListener(listener)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot remove audio route listener", e)
        }
    }

    private companion object {
        const val TAG = "EqRouteWatcher"
        const val DEBOUNCE_MS = 300L
    }
}

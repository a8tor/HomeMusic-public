package com.eddyizm.tempus.equalizer

import android.media.AudioDeviceInfo
import android.media.AudioRouting
import android.os.Handler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteWatcherTest {
    private val speaker = RouteWatcher.Port(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        OutputRoute("speaker", null, null), externalMedia = false)
    private val headset = RouteWatcher.Port(2, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        OutputRoute("wired", null, null), externalMedia = true)
    private val audio = FakeAudio(listOf(speaker))
    private val states = mutableListOf<OutputState>()
    private val watcher = RouteWatcher(audio) { states.add(it) }
    private val state get() = states.last()
    private val track = FakeTrack()

    @Test
    fun playingUsesSnapshotAndActualRouteForConnectAndDisconnect() {
        audio.actual = speaker.id
        watcher.watch(track, isPlaying = true, isRemote = false)
        audio.advance(150)
        assertEquals(speaker.route, state.selected)

        audio.snapshot = listOf(speaker, headset)
        watcher.refresh()
        assertTrue(headset.route in state.devices)
        audio.advance(150)
        assertEquals(speaker.route, state.selected)
        audio.actual = headset.id
        audio.signal()
        assertEquals(headset.route, state.selected)
        assertTrue(state.confirmed)

        audio.snapshot = listOf(speaker)
        watcher.refresh()
        assertNull(state.selected)
        audio.advance(150)
        assertNull(state.selected) // The track still reports the removed port.
        audio.actual = speaker.id
        audio.advance(250)
        assertEquals(speaker.route, state.selected)
        assertTrue(state.confirmed)
    }

    @Test
    fun routeSignalBeforeDeviceCallbackIsValidatedAgainstTheSnapshot() {
        audio.actual = speaker.id
        watcher.watch(track, isPlaying = true, isRemote = false)
        audio.advance(150)
        audio.actual = headset.id
        audio.signal()
        audio.advance(150)
        assertEquals(speaker.route, state.selected)

        audio.snapshot = listOf(speaker, headset)
        watcher.refresh()
        audio.advance(149)
        assertEquals(speaker.route, state.selected)
        audio.advance(1)
        assertEquals(headset.route, state.selected)
    }

    @Test
    fun idlePredictionPreparesGainsAndNoisyPauseCanReturnToSpeaker() {
        audio.hint = speaker.id
        watcher.refresh()
        audio.advance(150)
        assertEquals(speaker.route, state.selected)
        assertFalse(state.confirmed)

        audio.snapshot = listOf(speaker, headset)
        watcher.refresh()
        audio.advance(150)
        assertEquals(speaker.route, state.selected)
        audio.hint = headset.id
        audio.advance(250)
        assertEquals(headset.route, state.selected)
        assertFalse(state.confirmed)
        audio.actual = headset.id
        watcher.watch(track, isPlaying = true, isRemote = false)
        assertEquals(headset.route, state.selected)
        audio.advance(150)
        assertTrue(state.confirmed)

        watcher.watch(null, isPlaying = false, isRemote = false)
        assertFalse(state.confirmed)
        audio.snapshot = listOf(speaker)
        watcher.refresh()
        audio.advance(150)
        assertNull(state.selected) // Old hint is no longer backed by a port.
        audio.advance(1350)
        assertEquals(speaker.route, state.selected)
        assertFalse(state.confirmed)
    }

    @Test
    fun topologyBurstsDoNotExtendTheDeadlineAndLateRoutingStillWorks() {
        audio.actual = speaker.id
        watcher.watch(track, isPlaying = true, isRemote = false)
        audio.advance(150)
        audio.snapshot = listOf(speaker, headset)
        watcher.refresh()
        audio.actual = null
        repeat(10) { step ->
            audio.advance(140)
            audio.snapshot = if (step % 2 == 0) listOf(speaker) else listOf(speaker, headset)
            watcher.refresh()
            watcher.refresh()
        }
        audio.advance(100)
        assertNull(state.selected)
        assertEquals(0, audio.pendingReads)
        audio.actual = headset.id
        audio.signal()
        audio.advance(150)
        assertEquals(headset.route, state.selected)
    }

    @Test
    fun unchangedActualRouteAtDeadlineDoesNotPublishAgain() {
        audio.actual = speaker.id
        watcher.watch(track, isPlaying = true, isRemote = false)
        audio.advance(150)
        audio.snapshot = listOf(speaker, headset)
        watcher.refresh()
        val count = states.size
        audio.advance(1500)
        assertEquals(0, audio.pendingReads)
        assertEquals(count, states.size)
        assertEquals(speaker.route, state.selected)
    }

    @Test
    fun staleListenersTrackReplacementRemoteAndDestroy() {
        audio.actual = speaker.id
        watcher.watch(track, isPlaying = true, isRemote = false)
        audio.advance(150)
        val stale = audio.signal
        watcher.watch(FakeTrack(), isPlaying = true, isRemote = false)
        assertEquals(1, audio.detached)
        audio.advance(150)
        stale()
        assertEquals(0, audio.pendingReads)
        watcher.watch(null, isPlaying = false, isRemote = true)
        assertNull(state.selected)
        assertTrue(state.remote)
        assertEquals(0, audio.pendingReads)
        watcher.watch(track, isPlaying = true, isRemote = false)
        assertEquals(1, audio.pendingReads)
        val beforeClose = states.size
        watcher.release()
        stale()
        watcher.refresh()
        audio.advance(1500)
        assertEquals(0, audio.pendingReads)
        assertEquals(beforeClose, states.size)
    }

    @Test
    fun ambiguousOrUnsupportedMediaOutputDoesNotDefaultToSpeaker() {
        val unsupported = RouteWatcher.Port(3, AudioDeviceInfo.TYPE_HDMI, null, externalMedia = true)
        audio.snapshot = listOf(speaker, headset, unsupported)
        watcher.refresh()
        audio.advance(1500)
        assertNull(state.selected)
        audio.hint = headset.id
        watcher.refresh()
        audio.advance(150)
        assertEquals(headset.route, state.selected)
    }

    private class FakeAudio(var snapshot: List<RouteWatcher.Port>) : RouteWatcher.RouteIo {
        private var clock = 0L
        private val scheduled = mutableMapOf<Runnable, Long>()
        val pendingReads get() = scheduled.size
        var actual: Int? = null
        var hint: Int? = null
        var signal: () -> Unit = {}
        var detached = 0

        override fun now() = clock
        override fun postAtTime(task: Runnable, time: Long) { scheduled[task] = time }
        override fun cancel(task: Runnable) { scheduled.remove(task) }
        override fun outputs() = snapshot
        override fun actualPort(track: AudioRouting) = actual
        override fun likelyPort() = hint
        override fun observe(track: AudioRouting, changed: () -> Unit): () -> Unit {
            signal = changed
            return { detached++ }
        }

        fun advance(milliseconds: Long) {
            val until = clock + milliseconds
            while (true) {
                val (task, time) = scheduled.minByOrNull { it.value } ?: break
                if (time > until) break
                clock = time
                scheduled.remove(task)
                task.run()
            }
            clock = until
        }
    }

    private class FakeTrack : AudioRouting {
        override fun getRoutedDevice(): AudioDeviceInfo? = null
        override fun getPreferredDevice(): AudioDeviceInfo? = null
        override fun setPreferredDevice(deviceInfo: AudioDeviceInfo?): Boolean = false
        override fun addOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener, handler: Handler?) = Unit
        override fun removeOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener) = Unit
    }
}

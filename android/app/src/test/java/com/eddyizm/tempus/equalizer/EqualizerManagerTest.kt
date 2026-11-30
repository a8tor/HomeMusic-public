package com.eddyizm.tempus.equalizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EqualizerManagerTest {
    private val backend = RecordingBackend()
    private val manager = EqualizerManager(backend)
    private val codec = RouteKeyCodec.fromId("a1234567")
    private val speaker = OutputRoute("speaker", null, null)
    private val headset = OutputRoute("wired", null, null)
    private val builtIn = EqPreset(1, "Speaker", bands(1f), "", "")
    private val wired = EqPreset(2, "Headphones", bands(3f), "", "")
    private val presets = listOf(builtIn, wired)
    private val bindings = mapOf(binding(speaker, builtIn), binding(headset, wired))

    @Test
    fun attachReceivesPreparedCurveAndRepeatedEffectiveSettingsDoNotWrite() {
        manager.useSettings(EqSettings(true, bands(0f), 7))
        manager.applyOutputRoute(speaker, codec, bindings, presets)
        assertEquals(emptyList<String>(), backend.writes)
        assertTrue(manager.attach(1))
        assertEquals(builtIn.bands.map { it.gainDb }, backend.attachedGains)

        backend.writes.clear()
        manager.applyOutputRoute(speaker.copy(label = "Renamed"), codec, bindings, presets)
        manager.useSettings(EqSettings(true, bands(0f), 8))
        manager.applyOutputRoute(headset, codec, bindings, listOf(builtIn, wired.copy(bands = builtIn.bands)))
        assertEquals(wired.id, manager.outputPreset?.id)
        assertEquals(emptyList<String>(), backend.writes)

        manager.applyOutputRoute(headset, codec, bindings, presets)
        manager.applyOutputRoute(headset, codec, bindings, presets)
        assertEquals(10, backend.writes.size)
        assertEquals(bands(0f).map { it.gainDb }, manager.getBandGains())

        backend.writes.clear()
        assertTrue(manager.attach(2))
        assertEquals(listOf("attach:2:true"), backend.writes)
        assertEquals(wired.bands.map { it.gainDb }, backend.attachedGains)
    }

    @Test
    fun disabledEffectUsesLatestGainsAfterEnableAndMissingBindingReturnsToGlobal() {
        manager.useSettings(EqSettings(false, bands(-1f), 7))
        manager.attach(1)
        manager.applyOutputRoute(headset, codec, bindings, presets)
        assertFalse(backend.enabled)
        manager.applyOutputRoute(headset, codec, bindings, listOf(builtIn))
        assertNull(manager.outputPreset)
        assertTrue(manager.setEnabled(true))
        assertEquals(bands(-1f).map { it.gainDb }, backend.gains.values.toList())
        assertTrue(backend.enabled)
    }

    @Test
    fun backendFailureDoesNotMarkDesiredCurveAsApplied() {
        manager.useSettings(EqSettings(true, bands(0f), null))
        manager.attach(1)
        backend.rejectGain = true
        manager.applyOutputRoute(headset, codec, bindings, presets)
        assertTrue(manager.effectFailed)
        assertFalse(manager.isAvailable)
        backend.rejectGain = false
        assertTrue(manager.attach(2))
        assertFalse(manager.effectFailed)
        assertEquals(wired.bands.map { it.gainDb }, backend.attachedGains)
    }

    private fun bands(gain: Float) = EqualizerManager.BAND_FREQUENCIES_HZ.map { EqBand(it, gain) }

    private fun binding(route: OutputRoute, preset: EqPreset): Pair<String, EqRoutePreset> {
        val key = codec.bindingKey(route)
        return key to EqRoutePreset(key, null, preset.id, preset.name)
    }

    private class RecordingBackend : EqualizerBackend {
        override var isAvailable = false
            private set
        var enabled = false
            private set
        var rejectGain = false
        val writes = mutableListOf<String>()
        val gains = linkedMapOf<Int, Float>()
        var attachedGains = emptyList<Float>()
            private set

        override fun attach(audioSessionId: Int, frequenciesHz: List<Int>, gainsDb: List<Float>, enabled: Boolean): Boolean {
            writes += "attach:$audioSessionId:$enabled"
            attachedGains = gainsDb
            gains.clear()
            gains.putAll(frequenciesHz.zip(gainsDb))
            this.enabled = enabled
            isAvailable = true
            return true
        }

        override fun setBandGain(freqHz: Int, gainDb: Float): Boolean {
            writes += "band:$freqHz"
            if (rejectGain) {
                release()
                return false
            }
            gains[freqHz] = gainDb
            return true
        }

        override fun setEnabled(enabled: Boolean): Boolean {
            writes += "enabled:$enabled"
            this.enabled = enabled
            return true
        }

        override fun release() { isAvailable = false }
    }
}

package com.eddyizm.tempus.equalizer

import android.os.Build
import com.eddyizm.tempus.util.Preferences
import kotlin.math.roundToInt

class EqualizerManager internal constructor(private val backend: EqualizerBackend?) {
    constructor() : this(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) DynamicsProcessingBackend() else null)

    private var syncedSettings: EqSettings? = null
    internal var outputPreset: EqPreset? = null
        private set
    internal var effectFailed = false
        private set
    private data class EffectState(val gains: List<Float>, val enabled: Boolean)
    private var applied: EffectState? = null
    val isAvailable: Boolean get() = backend?.isAvailable == true
    val isEnabled: Boolean get() = syncedSettings?.enabled ?: Preferences.isEqualizerEnabled()
    val bandFrequencies: List<Int> get() = BAND_FREQUENCIES_HZ

    fun attach(audioSessionId: Int): Boolean {
        val desired = desiredState()
        val success = backend?.attach(audioSessionId, bandFrequencies, desired.gains, desired.enabled) == true
        applied = desired.takeIf { success }
        effectFailed = backend != null && audioSessionId > 0 && !success
        return success
    }

    fun release() {
        applied = null
        effectFailed = false
        backend?.release()
    }

    // Keep the existing millibel format at the Preferences boundary only.
    fun getBandGains(): List<Float> = syncedSettings?.bands?.map { it.gainDb } ?: readBandGains()

    internal fun useSettings(settings: EqSettings?, apply: Boolean = true) {
        syncedSettings = settings
        if (apply) applyEffectiveSettings()
    }

    internal fun applyOutputRoute(
        route: OutputRoute?, codec: RouteKeyCodec, bindings: Map<String, EqRoutePreset>, presets: List<EqPreset>,
        apply: Boolean = true
    ) {
        outputPreset = resolveOutputPreset(route, codec, bindings, presets)
        if (apply) applyEffectiveSettings()
    }

    private fun desiredState() = EffectState(outputPreset?.bands?.map { it.gainDb } ?: getBandGains(), isEnabled)

    private fun applyEffectiveSettings(desired: EffectState = desiredState()): Boolean {
        val effect = backend?.takeIf { it.isAvailable } ?: return false
        val previous = applied
        if (previous == desired) return true
        if (!desired.enabled && previous?.enabled != false && !effect.setEnabled(false)) return effectError()
        for ((index, frequency) in bandFrequencies.withIndex()) {
            val gain = desired.gains[index]
            if (gain != previous?.gains?.get(index) && !effect.setBandGain(frequency, gain)) return effectError()
        }
        if (desired.enabled && previous?.enabled != true && !effect.setEnabled(true)) return effectError()
        applied = desired
        effectFailed = false
        return true
    }

    private fun effectError(): Boolean {
        applied = null
        effectFailed = true
        return false
    }

    internal fun captureBands(): List<EqBand> = bandFrequencies.zip(getBandGains(), ::EqBand)

    fun setBandGain(freqHz: Int, gainDb: Float): Boolean {
        val index = bandFrequencies.indexOf(freqHz)
        if (index < 0 || !gainDb.isFinite()) return false
        val gain = (gainDb.coerceIn(BAND_GAIN_RANGE_DB) * 100).roundToInt() / 100f
        if (!isAvailable) return false
        val gains = getBandGains().toMutableList()
        gains[index] = gain
        return changeBandGains(gains)
    }

    fun resetBandGains(): Boolean = changeBandGains(List(bandFrequencies.size) { 0f })

    private fun changeBandGains(gains: List<Float>): Boolean {
        if (!isAvailable) return false
        if (outputPreset == null && !applyEffectiveSettings(EffectState(gains, isEnabled))) return false
        saveBandGains(gains)
        return true
    }

    fun setEnabled(enabled: Boolean): Boolean {
        if (backend == null || effectFailed) return false
        if (isAvailable && !applyEffectiveSettings(desiredState().copy(enabled = enabled))) return false
        val settings = syncedSettings
        if (settings != null) syncedSettings = settings.copy(enabled = enabled)
        else Preferences.setEqualizerEnabled(enabled)
        return true
    }

    private fun saveBandGains(gains: List<Float>) {
        val settings = syncedSettings
        if (settings != null) syncedSettings = settings.copy(bands = bandFrequencies.zip(gains, ::EqBand), activePresetId = null)
        else Preferences.setEqualizerBandLevels(ShortArray(gains.size) { (gains[it] * 100).roundToInt().toShort() })
    }

    companion object {
        val BAND_FREQUENCIES_HZ = listOf(60, 170, 310, 600, 1000, 3000, 6000, 12000, 14000, 16000)
        val BAND_GAIN_RANGE_DB = -15f..15f

        internal fun resolveOutputPreset(
            route: OutputRoute?, codec: RouteKeyCodec, bindings: Map<String, EqRoutePreset>, presets: List<EqPreset>
        ): EqPreset? = route?.let {
            sequenceOf(codec.scoped(it), codec.scoped(it.copy(deviceKey = null)))
                .filterNotNull().distinct().firstNotNullOfOrNull { key ->
                    bindings[key]?.let { binding -> presets.firstOrNull { preset -> preset.id == binding.presetId } }
                }
        }

        fun readBandGains(): List<Float> =
            Preferences.getEqualizerBandLevels(BAND_FREQUENCIES_HZ.size.toShort())
                .map { (it / 100f).coerceIn(BAND_GAIN_RANGE_DB) }
    }
}
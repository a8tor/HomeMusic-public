package com.eddyizm.tempus.equalizer

import android.os.Build
import com.eddyizm.tempus.util.Preferences
import kotlin.math.roundToInt

class EqualizerManager {
    private val backend: EqualizerBackend? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        DynamicsProcessingBackend()
    } else {
        null
    }

    private var syncedSettings: EqSettings? = null
    val isAvailable: Boolean get() = backend?.isAvailable == true
    val isEnabled: Boolean get() = syncedSettings?.enabled ?: Preferences.isEqualizerEnabled()
    val bandFrequencies: List<Int> get() = BAND_FREQUENCIES_HZ

    fun attach(audioSessionId: Int): Boolean =
        backend?.attach(audioSessionId, bandFrequencies, getBandGains(), isEnabled) == true

    fun release() {
        backend?.release()
    }

    // Keep the existing millibel format at the Preferences boundary only.
    fun getBandGains(): List<Float> = syncedSettings?.bands?.map { it.gainDb } ?: readBandGains()

    internal fun useSettings(settings: EqSettings?) {
        syncedSettings = settings
        if (!isAvailable) return
        bandFrequencies.zip(getBandGains()).forEach { (frequency, gain) ->
            if (backend?.setBandGain(frequency, gain) != true) return
        }
        backend?.setEnabled(isEnabled)
    }

    internal fun captureBands(): List<EqBand> = bandFrequencies.zip(getBandGains(), ::EqBand)

    fun setBandGain(freqHz: Int, gainDb: Float): Boolean {
        val index = bandFrequencies.indexOf(freqHz)
        if (index < 0 || !gainDb.isFinite()) return false
        val gain = (gainDb.coerceIn(BAND_GAIN_RANGE_DB) * 100).roundToInt() / 100f
        if (backend?.setBandGain(freqHz, gain) != true) return false
        val gains = getBandGains().toMutableList()
        gains[index] = gain
        saveBandGains(gains)
        return true
    }

    fun resetBandGains(): Boolean {
        for (frequency in bandFrequencies) {
            if (backend?.setBandGain(frequency, 0f) != true) return false
        }
        saveBandGains(List(bandFrequencies.size) { 0f })
        return true
    }

    fun setEnabled(enabled: Boolean): Boolean {
        if (backend?.setEnabled(enabled) != true) return false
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

        fun readBandGains(): List<Float> =
            Preferences.getEqualizerBandLevels(BAND_FREQUENCIES_HZ.size.toShort())
                .map { (it / 100f).coerceIn(BAND_GAIN_RANGE_DB) }
    }
}
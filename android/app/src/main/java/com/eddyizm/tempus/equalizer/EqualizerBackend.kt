package com.eddyizm.tempus.equalizer

interface EqualizerBackend {
    val isAvailable: Boolean

    /** Frequencies and gains are paired by index, in ascending frequency order. */
    fun attach(audioSessionId: Int, frequenciesHz: List<Int>, gainsDb: List<Float>, enabled: Boolean): Boolean
    fun release()
    fun setEnabled(enabled: Boolean): Boolean
    fun setBandGain(freqHz: Int, gainDb: Float): Boolean
}
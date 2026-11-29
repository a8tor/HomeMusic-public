package com.eddyizm.tempus.equalizer

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlin.math.abs

@RequiresApi(Build.VERSION_CODES.P)
class DynamicsProcessingBackend : EqualizerBackend {
    private var effect: DynamicsProcessing? = null
    private var frequenciesHz: List<Int> = emptyList()

    override val isAvailable: Boolean get() = effect != null

    override fun attach(
        audioSessionId: Int,
        frequenciesHz: List<Int>,
        gainsDb: List<Float>,
        enabled: Boolean
    ): Boolean {
        release()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || audioSessionId <= 0) return false
        if (frequenciesHz.size != 10 || gainsDb.size != frequenciesHz.size) return false

        return withEffectCleanup {
            val bandCount = frequenciesHz.size
            val preEq = DynamicsProcessing.Eq(true, true, bandCount)
            frequenciesHz.forEachIndexed { index, frequency ->
                preEq.setBand(index, DynamicsProcessing.EqBand(true, frequency.toFloat(), gainsDb[index]))
            }
            // The framework adapts the config's channel count to the actual audio session.
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true, bandCount, // pre-EQ
                false, 0, // multiband compressor
                false, 0, // post-EQ
                false // limiter
            ).setPreEqAllChannelsTo(preEq).build()

            val processing = DynamicsProcessing(0, audioSessionId, config)
            effect = processing
            check(processing.hasControl()) { "No control of the dynamics effect" }
            check(processing.setEnabled(false) == AudioEffect.SUCCESS) { "Cannot bypass the effect" }
            val channelCount = processing.channelCount
            check(channelCount > 0) { "No effect channels" }
            for (channel in 0 until channelCount) {
                val configuredEq = processing.getPreEqByChannelIndex(channel)
                check(configuredEq.isInUse && configuredEq.isEnabled && configuredEq.bandCount == bandCount)
                frequenciesHz.forEachIndexed { index, frequency ->
                    val band = configuredEq.getBand(index)
                    check(band.isEnabled && band.cutoffFrequency == frequency.toFloat() &&
                        abs(band.gain - gainsDb[index]) < 0.001f) { "Cannot configure band $index on channel $channel" }
                }
            }
            check(processing.setEnabled(enabled) == AudioEffect.SUCCESS) { "Cannot set effect state" }
            this.frequenciesHz = frequenciesHz.toList()
        }
    }

    override fun setBandGain(freqHz: Int, gainDb: Float): Boolean {
        val processing = effect ?: return false
        val index = frequenciesHz.indexOf(freqHz)
        if (index < 0 || !gainDb.isFinite()) return false
        return withEffectCleanup {
            processing.setPreEqBandAllChannelsTo(index, DynamicsProcessing.EqBand(true, freqHz.toFloat(), gainDb))
        }
    }

    override fun setEnabled(enabled: Boolean): Boolean {
        val processing = effect ?: return false
        return withEffectCleanup {
            check(processing.setEnabled(enabled) == AudioEffect.SUCCESS) { "Cannot set effect state" }
        }
    }

    override fun release() {
        val previous = effect
        effect = null
        frequenciesHz = emptyList()
        try {
            previous?.release()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Cannot release dynamics effect", e)
        }
    }

    // Includes UnsupportedOperationException and IllegalArgumentException from the framework.
    private inline fun withEffectCleanup(operation: () -> Unit): Boolean = try {
        operation()
        true
    } catch (e: RuntimeException) {
        Log.w(TAG, "Dynamics effect unavailable", e)
        release()
        false
    }

    private companion object {
        const val TAG = "DynamicsEq"
    }
}

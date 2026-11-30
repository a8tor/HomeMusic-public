package com.eddyizm.tempus.equalizer

import kotlin.math.roundToInt

/** Sound tab selection and displayed curve, independent of Hub's active preset and route overrides. */
internal class PresetEditState(val selected: EqPreset?, val currentBands: List<EqBand>, busy: Boolean) {
    val isDirty: Boolean = selected?.let { preset ->
        preset.bands.size != currentBands.size || preset.bands.indices.any { index ->
            val saved = preset.bands[index]
            val current = currentBands[index]
            saved.freqHz != current.freqHz || sliderProgress(saved.gainDb) != sliderProgress(current.gainDb)
        }
    } ?: false
    val canManage = selected != null && !busy
    val canSave = canManage && isDirty

    companion object {
        const val STEPS_PER_DB = 100
        fun sliderProgress(gainDb: Float): Int =
            ((gainDb - EqualizerManager.BAND_GAIN_RANGE_DB.start) * STEPS_PER_DB).roundToInt()
    }
}

package com.eddyizm.tempus.equalizer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetEditStateTest {
    private val bands = EqualizerManager.BAND_FREQUENCIES_HZ.map { EqBand(it, 0f) }
    private val preset = EqPreset(1, "Preset", bands, "", "")

    @Test
    fun globalBandsCannotOverwriteRenameOrDeleteAPreset() {
        val state = PresetEditState(null, editedBands(3f), busy = false)
        assertFalse(state.isDirty)
        assertFalse(state.canSave)
        assertFalse(state.canManage)
    }

    @Test
    fun matchingSliderPositionsAllowOnlyMetadataActions() {
        val state = PresetEditState(preset, editedBands(0.001f), busy = false)
        assertFalse(state.isDirty)
        assertFalse(state.canSave)
        assertTrue(state.canManage)
    }

    @Test
    fun changedBandAllowsSavingAndRevertingDisablesIt() {
        val edited = editedBands(-0.01f)
        val state = PresetEditState(preset, edited, busy = false)
        assertTrue(state.isDirty)
        assertTrue(state.canSave)
        assertFalse(PresetEditState(preset, bands, busy = false).canSave)
        assertFalse(PresetEditState(preset.copy(bands = edited), edited, busy = false).canSave)
    }

    @Test
    fun pendingSavePreventsDuplicateWritesAndFailureAllowsRetry() {
        val edited = editedBands(2f)
        val saving = PresetEditState(preset, edited, busy = true)
        assertTrue(saving.isDirty)
        assertFalse(saving.canSave)
        assertFalse(saving.canManage)
        assertTrue(PresetEditState(preset, edited, busy = false).canSave)
    }

    private fun editedBands(gain: Float) = listOf(bands.first().copy(gainDb = gain)) + bands.drop(1)
}

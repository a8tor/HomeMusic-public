package com.eddyizm.tempus.equalizer

import com.google.gson.annotations.SerializedName

internal data class EqBand(
    @SerializedName("freq_hz") val freqHz: Int,
    @SerializedName("gain_db") val gainDb: Float
)

internal data class EqPreset(
    @SerializedName("id") val id: Long,
    @SerializedName("name") val name: String,
    @SerializedName("bands") val bands: List<EqBand>,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("updated_at") val updatedAt: String
)

internal data class EqSettings(
    @SerializedName("enabled") val enabled: Boolean,
    @SerializedName("bands") val bands: List<EqBand>,
    @SerializedName("active_preset_id") val activePresetId: Long?
)

internal data class EqPresetUpdate(
    @SerializedName("name") val name: String? = null,
    @SerializedName("bands") val bands: List<EqBand>? = null
)

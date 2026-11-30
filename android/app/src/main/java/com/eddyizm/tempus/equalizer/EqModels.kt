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

internal data class EqRoutePreset(
    @SerializedName("route_key") val routeKey: String,
    @SerializedName("route_label") val routeLabel: String?,
    @SerializedName("preset_id") val presetId: Long,
    @SerializedName("preset_name") val presetName: String
) {
    fun validated(): EqRoutePreset {
        require(validRouteKey(routeKey) && presetId > 0 && presetName.isNotBlank())
        require(routeLabel == null || (routeLabel.isNotBlank() && routeLabel.length <= 128))
        return copy(routeKey = normalizeRouteKey(routeKey))
    }
}

internal data class EqRoutePresetList(@SerializedName("items") val items: List<EqRoutePreset>) {
    fun validated(keep: (String) -> Boolean): Map<String, EqRoutePreset> = buildMap {
        for (item in items) {
            val key = item.routeKey
            if (validRouteKey(key) && !keep(normalizeRouteKey(key))) continue
            val validated = item.validated()
            require(put(validated.routeKey, validated) == null)
        }
    }
}

internal data class EqRoutePresetUpdate(
    @SerializedName("preset_id") val presetId: Long,
    @SerializedName("route_label") val routeLabel: String?
)

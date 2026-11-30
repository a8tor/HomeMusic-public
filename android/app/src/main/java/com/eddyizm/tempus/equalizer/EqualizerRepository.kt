package com.eddyizm.tempus.equalizer

import androidx.annotation.WorkerThread
import com.eddyizm.tempus.homemusic.HubClient
import com.eddyizm.tempus.homemusic.HubException
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Call
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException

@WorkerThread
internal class EqualizerRepository {
    fun load(account: String): Pair<List<EqPreset>, EqSettings> = session(account) { api ->
        val presets = api.presets().body().onEach { validate(it.bands) }
        val settings = api.settings().body().also { validate(it.bands) }
        presets to settings
    }

    fun saveBands(account: String, bands: List<EqBand>) = update(account, JsonObject().apply {
        add("bands", HubClient.gson.toJsonTree(bands))
        add("active_preset_id", JsonNull.INSTANCE)
    })

    fun setEnabled(account: String, enabled: Boolean) = update(account, JsonObject().apply {
        addProperty("enabled", enabled)
    })

    fun applyPreset(account: String, id: Long) = update(account, JsonObject().apply {
        addProperty("active_preset_id", id)
    })

    private fun update(account: String, body: JsonObject) = session(account) { api ->
        // The tree's string form preserves an explicit null, unlike Gson's default writer.
        api.updateSettings(body.toString().toRequestBody("application/json".toMediaType()))
            .body().also { validate(it.bands) }
    }

    fun createPreset(account: String, name: String, bands: List<EqBand>) = session(account) { api ->
        api.createPreset(EqPresetUpdate(name, bands)).body().also { validate(it.bands) }
    }

    fun renamePreset(account: String, id: Long, name: String) = session(account) { api ->
        api.updatePreset(id, EqPresetUpdate(name = name)).body().also { validate(it.bands) }
    }

    fun deletePreset(account: String, id: Long) = session(account) { api ->
        api.deletePreset(id).checkedBody()
        Unit
    }

    fun loadRoutePresets(account: String, codec: RouteKeyCodec) = session(account) { api ->
        readRoutePresets(api, codec)
    }

    fun copyRoutePreset(account: String, codec: RouteKeyCodec, key: String, update: EqRoutePresetUpdate) =
        session(account) { api ->
            // Do not replace an assignment added since the device screen last loaded.
            readRoutePresets(api, codec)[key] ?: storeRoutePreset(api, key, update)
        }

    private fun readRoutePresets(api: EqualizerApi, codec: RouteKeyCodec) =
        api.routePresets(codec.phoneId).body().validated(codec::visible)

    fun putRoutePreset(account: String, routeKey: String, update: EqRoutePresetUpdate) = session(account) { api ->
        storeRoutePreset(api, routeKey, update)
    }

    private fun storeRoutePreset(api: EqualizerApi, routeKey: String, update: EqRoutePresetUpdate) =
        api.putRoutePreset(routeKey, update).body().validated().also {
            require(it.routeKey == routeKey && it.presetId == update.presetId)
        }

    fun deleteRoutePreset(account: String, routeKey: String) = session(account) { api ->
        api.deleteRoutePreset(routeKey).checkedBody()
        Unit
    }

    private fun <T> session(account: String, operation: (EqualizerApi) -> T): T =
        HubClient.withAccountTransport(account) { base, transport ->
            val api = Retrofit.Builder().baseUrl(base).callFactory(transport)
                .addConverterFactory(GsonConverterFactory.create(HubClient.gson))
                .build().create(EqualizerApi::class.java)
            operation(api)
        }

    private fun <T> Call<T>.body(): T = checkedBody() ?: throw IOException("Empty Hub EQ response")

    private fun <T> Call<T>.checkedBody(): T? {
        val response = execute()
        if (!response.isSuccessful) {
            val detail = response.errorBody()?.use { body ->
                runCatching { HubClient.gson.fromJson(body.charStream(), JsonObject::class.java)
                    ?.get("detail")?.takeIf { it.isJsonPrimitive }?.asString }.getOrNull()
            }
            throw HubException(detail ?: "Hub EQ HTTP ${response.code()}", response.code())
        }
        return response.body()
    }

    private fun validate(bands: List<EqBand>) {
        if (bands.map { it.freqHz } != EqualizerManager.BAND_FREQUENCIES_HZ ||
            bands.any { it.gainDb !in EqualizerManager.BAND_GAIN_RANGE_DB }) {
            throw IOException("Invalid Hub EQ bands")
        }
    }
}

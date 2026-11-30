package com.eddyizm.tempus.equalizer

import okhttp3.RequestBody
import retrofit2.Call
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

internal interface EqualizerApi {
    @GET("api/equalizer/presets")
    fun presets(): Call<List<EqPreset>>

    @POST("api/equalizer/presets")
    fun createPreset(@Body body: EqPresetUpdate): Call<EqPreset>

    @PUT("api/equalizer/presets/{id}")
    fun updatePreset(@Path("id") id: Long, @Body body: EqPresetUpdate): Call<EqPreset>

    @DELETE("api/equalizer/presets/{id}")
    fun deletePreset(@Path("id") id: Long): Call<Void>

    @GET("api/equalizer/settings")
    fun settings(): Call<EqSettings>

    @PUT("api/equalizer/settings")
    fun updateSettings(@Body body: RequestBody): Call<EqSettings>

    @GET("api/equalizer/route-presets")
    fun routePresets(@Query("phone_id") phoneId: String?): Call<EqRoutePresetList>

    @PUT("api/equalizer/route-presets/{route_key}")
    fun putRoutePreset(@Path("route_key") routeKey: String, @Body body: EqRoutePresetUpdate): Call<EqRoutePreset>

    @DELETE("api/equalizer/route-presets/{route_key}")
    fun deleteRoutePreset(@Path("route_key") routeKey: String): Call<Void>
}

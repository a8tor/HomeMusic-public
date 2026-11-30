package com.eddyizm.tempus.equalizer

import com.google.gson.Gson
import com.google.gson.JsonParser
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class EqualizerApiTest {
    private val gson = Gson()
    private val api = Retrofit.Builder().baseUrl("https://example.test/")
        .addConverterFactory(GsonConverterFactory.create(gson))
        .build().create(EqualizerApi::class.java)

    @Test
    fun updatesPresetBandsWithoutSendingNameOrActivePresetId() {
        val bands = EqualizerManager.BAND_FREQUENCIES_HZ.map { EqBand(it, 2.5f) }
        val request = api.updatePreset(7, EqPresetUpdate(bands = bands)).request()
        val buffer = Buffer()
        requireNotNull(request.body).writeTo(buffer)
        val payload = JsonParser.parseString(buffer.readUtf8()).asJsonObject
        assertEquals("PUT", request.method)
        assertEquals("/api/equalizer/presets/7", request.url.encodedPath)
        assertEquals(setOf("bands"), payload.keySet())
        assertEquals(gson.toJsonTree(bands), payload.getAsJsonArray("bands"))
    }

    @Test
    fun loadsLegacyWithoutQueryAndSendsValidIdAsPhoneId() {
        val legacy = RouteKeyCodec.fromId("")
        val scoped = RouteKeyCodec.fromId("AB1234CD")
        val withoutId = api.routePresets(legacy.phoneId).request()
        assertEquals("GET", withoutId.method)
        assertEquals("/api/equalizer/route-presets", withoutId.url.encodedPath)
        assertNull(withoutId.url.query)
        assertEquals("phone_id=ab1234cd", api.routePresets(scoped.phoneId).request().url.query)
    }

    @Test
    fun legacyKeyUsesSameEndpointForSaveAndRemove() {
        val legacy = RouteKeyCodec.fromId(null)
        val key = legacy.bindingKey(OutputRoute("speaker", null, null))
        val save = api.putRoutePreset(key, EqRoutePresetUpdate(1, null)).request()
        val remove = api.deleteRoutePreset(key).request()
        assertEquals("PUT", save.method)
        assertEquals("DELETE", remove.method)
        assertEquals("/api/equalizer/route-presets/speaker", save.url.encodedPath)
        assertEquals(save.url, remove.url)
    }

    @Test
    fun parsesSnakeCaseItemsAndFiltersV2KeysByPhone() {
        val items = gson.fromJson("""
            {"items":[
              {"route_key":"bluetooth:aa:bb:cc:dd:ee:ff","route_label":"Headset","preset_id":7,"preset_name":"Speaker"},
              {"route_key":"v2:AB1234CD:speaker","route_label":null,"preset_id":7,"preset_name":"Speaker"},
              {"route_key":"v2:ab1234ce:speaker","route_label":null,"preset_id":7,"preset_name":"Speaker"}
            ]}
        """.trimIndent(), EqRoutePresetList::class.java)
        val legacy = RouteKeyCodec.fromId(null)
        val scoped = RouteKeyCodec.fromId("AB1234CD")
        val unscoped = items.validated(legacy::visible)
        val legacyKey = "bluetooth:AA:BB:CC:DD:EE:FF"
        assertEquals(setOf(legacyKey), unscoped.keys)
        assertEquals(EqRoutePreset(legacyKey, "Headset", 7, "Speaker"), unscoped[legacyKey])
        assertEquals(setOf(legacyKey, "v2:ab1234cd:speaker"), items.validated(scoped::visible).keys)
        assertEquals("v2:ab1234cd:$legacyKey", scoped.copyTarget(legacyKey, true))
        assertNull(scoped.copyTarget(legacyKey, false))
    }

    @Test
    fun emptyItemsIsSuccessButInvalidVisibleItemIsNot() {
        val keep = RouteKeyCodec.fromId(null)::visible
        val empty = gson.fromJson("""{"items":[]}""", EqRoutePresetList::class.java)
        assertEquals(emptyMap<String, EqRoutePreset>(), empty.validated(keep))
        val invalid = gson.fromJson("""
            {"items":[{"route_key":"speaker","preset_id":0,"preset_name":"Speaker"}]}
        """.trimIndent(), EqRoutePresetList::class.java)
        assertThrows(IllegalArgumentException::class.java) { invalid.validated(keep) }
    }
}

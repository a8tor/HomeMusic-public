package com.eddyizm.tempus.equalizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteKeyCodecTest {
    private val phone = RouteKeyCodec.fromId("AB1234CD")
    private val other = RouteKeyCodec.fromId("AB1234CE")
    private val speaker = OutputRoute("speaker", null, null)
    private val headset = OutputRoute.fromKey("bluetooth:aa:bb:cc:dd:ee:ff")!!

    @Test
    fun normalizesAndFiltersKeys() {
        assertEquals("v2:ab1234cd:bluetooth:AA:BB:CC:DD:EE:FF", phone.scoped(headset))
        assertEquals(phone.scoped(headset), normalizeRouteKey("v2:AB1234CD:bluetooth:aa:bb:cc:dd:ee:ff"))
        assertTrue(phone.visible(phone.scoped(speaker)!!))
        assertFalse(phone.visible(other.scoped(speaker)!!))
        assertTrue(phone.visible("speaker"))
        val max = "v2:${"a".repeat(64)}:bluetooth:${"x".repeat(113)}"
        assertEquals(191, max.length)
        assertTrue(validRouteKey(max))
        assertFalse(validRouteKey(max + "x"))
    }

    @Test
    fun missingIdOrPermissionDoesNotCreateAnAlternativeKey() {
        for (id in listOf(null, "", "invalid")) assertNull(RouteKeyCodec.fromId(id).scoped(speaker))
        assertNull(phone.copyTarget(headset.routeKey, false))
        assertNull(phone.copyTarget("wired:unknown", true))
        assertNull(phone.copyTarget("bluetooth:02:00:00:00:00:00", true))
        assertEquals("v2:ab1234cd:bluetooth", phone.copyTarget("bluetooth", false))
    }

    @Test
    fun resolvesExactThenLocalCategoryThenGlobalIncludingAfterUnplug() {
        val exact = preset(1)
        val category = preset(2)
        val builtIn = preset(3)
        val presets = listOf(exact, category, builtIn)
        val exactKey = phone.scoped(headset)!!
        val categoryKey = phone.scoped(headset.copy(deviceKey = null))!!
        val speakerKey = phone.scoped(speaker)!!
        val routes = listOf(binding(exactKey, exact), binding(categoryKey, category), binding(speakerKey, builtIn),
            binding("speaker", exact), binding(other.scoped(speaker)!!, exact)).associateBy { it.routeKey }
        assertEquals(exact, EqualizerManager.resolveOutputPreset(headset, phone, routes, presets))
        assertEquals(category, EqualizerManager.resolveOutputPreset(headset, phone, routes, presets - exact))
        assertEquals(builtIn, EqualizerManager.resolveOutputPreset(speaker, phone, routes, presets))
        assertNull(EqualizerManager.resolveOutputPreset(speaker, phone, routes - speakerKey, presets))
        assertNull(EqualizerManager.resolveOutputPreset(null, phone, routes, presets))
    }

    private fun preset(id: Long) = EqPreset(id, "Preset $id", emptyList(), "", "")
    private fun binding(key: String, preset: EqPreset) = EqRoutePreset(key, null, preset.id, preset.name)
}

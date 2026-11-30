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
        assertEquals("v2:ab1234cd:bluetooth:AA:BB:CC:DD:EE:FF", phone.bindingKey(headset))
        assertEquals(phone.bindingKey(headset), normalizeRouteKey("v2:AB1234CD:bluetooth:aa:bb:cc:dd:ee:ff"))
        assertTrue(phone.visible(phone.bindingKey(speaker)))
        assertFalse(phone.visible(other.bindingKey(speaker)))
        assertTrue(phone.visible("speaker"))
        assertNull(phone.localPart("speaker"))
        assertEquals("v2:ab1234cd:speaker", phone.copyTarget("speaker", false))
        val max = "v2:${"a".repeat(64)}:bluetooth:${"x".repeat(113)}"
        assertEquals(191, max.length)
        assertTrue(validRouteKey(max))
        assertFalse(validRouteKey(max + "x"))
    }

    @Test
    fun missingOrInvalidIdUsesEditableLegacyKeysWithoutCopying() {
        for (id in listOf(null, "", "abcdefg0", "a".repeat(7), "a".repeat(65))) {
            val codec = RouteKeyCodec.fromId(id)
            assertNull(codec.phoneId)
            assertEquals("speaker", codec.bindingKey(speaker))
            assertEquals(headset.routeKey, codec.bindingKey(headset))
            assertEquals(speaker, codec.localPart(codec.bindingKey(speaker))?.let(OutputRoute::fromKey))
            assertEquals(headset, codec.localPart(codec.bindingKey(headset))?.let(OutputRoute::fromKey))
            assertTrue(codec.visible("speaker"))
            assertFalse(codec.visible(phone.bindingKey(speaker)))
            assertNull(codec.localPart(phone.bindingKey(speaker)))
            assertNull(codec.copyTarget("speaker", true))
        }
    }

    @Test
    fun copiesOnlySupportedLegacyRoutesWithPermission() {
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
        val exactKey = phone.bindingKey(headset)
        val categoryKey = phone.bindingKey(headset.copy(deviceKey = null))
        val speakerKey = phone.bindingKey(speaker)
        val routes = listOf(binding(exactKey, exact), binding(categoryKey, category), binding(speakerKey, builtIn),
            binding("speaker", exact), binding(other.bindingKey(speaker), exact)).associateBy { it.routeKey }
        assertEquals(exact, EqualizerManager.resolveOutputPreset(headset, phone, routes, presets))
        assertEquals(category, EqualizerManager.resolveOutputPreset(headset, phone, routes, presets - exact))
        assertEquals(builtIn, EqualizerManager.resolveOutputPreset(speaker, phone, routes, presets))
        assertNull(EqualizerManager.resolveOutputPreset(speaker, phone, routes - speakerKey, presets))
        assertNull(EqualizerManager.resolveOutputPreset(null, phone, routes, presets))
    }

    @Test
    fun fallbackResolvesLegacyDeviceThenTypeThenGlobal() {
        val codec = RouteKeyCodec.fromId(null)
        val exact = preset(1)
        val category = preset(2)
        val presets = listOf(exact, category)
        val routes = listOf(binding(headset.routeKey, exact), binding("bluetooth", category),
            binding(phone.bindingKey(headset), exact)).associateBy { it.routeKey }
        assertEquals(exact, EqualizerManager.resolveOutputPreset(headset, codec, routes, presets))
        assertEquals(category, EqualizerManager.resolveOutputPreset(headset, codec, routes - headset.routeKey, presets))
        assertNull(EqualizerManager.resolveOutputPreset(headset, codec, routes, emptyList()))
        assertNull(EqualizerManager.resolveOutputPreset(headset, codec, routes - headset.routeKey - "bluetooth", presets))
    }

    private fun preset(id: Long) = EqPreset(id, "Preset $id", emptyList(), "", "")
    private fun binding(key: String, preset: EqPreset) = EqRoutePreset(key, null, preset.id, preset.name)
}

package com.eddyizm.tempus.equalizer

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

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
    fun retriesAndroidIdAfterResolverFailureAndKeepsSuccessfulScope() {
        val context = mock<Context>()
        val resolver = mock<ContentResolver>()
        whenever(context.contentResolver).thenThrow(IllegalStateException("resolver unavailable")).thenReturn(resolver)
        mockStatic(Settings.Secure::class.java).use { secure ->
            secure.`when`<String> { Settings.Secure.getString(resolver, Settings.Secure.ANDROID_ID) }
                .thenReturn("AB1234CD")
            val reader = RouteKeyCodec.Reader { RouteKeyCodec.from(context) }
            assertFalse(reader.retry())
            assertNull(reader.current.phoneId)
            assertEquals("speaker", reader.current.bindingKey(speaker))
            assertTrue(reader.retry())
            assertEquals(phone.bindingKey(headset), reader.current.bindingKey(headset))
            assertFalse(reader.retry())
            secure.verify { Settings.Secure.getString(resolver, Settings.Secure.ANDROID_ID) }
        }
    }

    @Test
    fun deniedOrFailedPermissionStillAllowsCategoryKey() {
        val context = mock<Context>()
        whenever(context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT))
            .thenReturn(PackageManager.PERMISSION_DENIED)
            .thenThrow(SecurityException("permission check failed"))
            .thenReturn(PackageManager.PERMISSION_GRANTED)
        repeat(2) {
            val canRead = OutputRoute.canReadBluetoothAddress(context, Build.VERSION_CODES.S)
            assertFalse(canRead)
            assertNull(phone.copyTarget(headset.routeKey, canRead))
            assertEquals("v2:ab1234cd:bluetooth", phone.copyTarget("bluetooth", canRead))
        }
        assertTrue(OutputRoute.canReadBluetoothAddress(context, Build.VERSION_CODES.S))
    }

    @Test
    fun noContextFallsBackWithoutThrowing() {
        assertFalse(OutputRoute.canReadBluetoothAddress(null, Build.VERSION_CODES.S))
        assertEquals("bluetooth", RouteKeyCodec.from(null).bindingKey(OutputRoute("bluetooth", null, null)))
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

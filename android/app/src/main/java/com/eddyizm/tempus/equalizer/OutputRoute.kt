package com.eddyizm.tempus.equalizer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.os.Build
import java.util.Locale

data class OutputRoute(val category: String, val deviceKey: String?, val label: String?) {
    val routeKey: String
        get() = deviceKey?.let { normalizeRouteKey("$category:$it") } ?: category

    companion object {
        internal fun fromDevice(context: Context, device: AudioDeviceInfo): OutputRoute? {
            val category = categoryForType(device.type) ?: return null
            val address = if (category == "bluetooth" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    if (canReadBluetoothAddress(context)) {
                        device.address?.uppercase(Locale.ROOT)?.takeIf {
                            BLUETOOTH_MAC.matches(it) && it != "02:00:00:00:00:00"
                        }
                    } else null
                } catch (_: Exception) {
                    null
                }
            } else null
            val label = runCatching { device.productName?.toString() }.getOrNull()
                ?.take(128)?.takeIf { it.isNotBlank() }
            return OutputRoute(category, address, label)
        }

        internal fun canReadBluetoothAddress(context: Context?, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
            if (context == null) return false
            if (sdkInt < Build.VERSION_CODES.S) return true
            return try {
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            } catch (_: RuntimeException) {
                // Platform permission checks can fail; continue with a category-only route.
                false
            }
        }

        internal fun categoryForType(type: Int): String? = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "speaker"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST, 34 /* TYPE_BLE_CENTRAL */ -> "bluetooth"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_USB_HEADSET -> "usb"
            else -> null
        }

        internal fun fromKey(key: String): OutputRoute? {
            if (!LEGACY_ROUTE_KEY.matches(key)) return null
            val normalized = normalizeRouteKey(key)
            val category = normalized.substringBefore(':')
            val detail = normalized.substringAfter(':', "").ifEmpty { null }
            if (detail != null && (category != "bluetooth" || !BLUETOOTH_MAC.matches(detail) ||
                    detail == "02:00:00:00:00:00")) return null
            return OutputRoute(category, detail, null)
        }
    }
}

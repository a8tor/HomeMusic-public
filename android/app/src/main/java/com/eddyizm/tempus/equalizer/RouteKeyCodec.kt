package com.eddyizm.tempus.equalizer

import android.content.Context
import android.provider.Settings
import android.util.Log
import java.util.Locale

internal class RouteKeyCodec private constructor(val phoneId: String?) {
    private val prefix = phoneId?.let { "v2:$it:" }

    fun bindingKey(route: OutputRoute): String = prefix?.plus(route.routeKey) ?: route.routeKey

    fun localPart(key: String): String? = when {
        prefix == null -> key.takeUnless { it.startsWith("v2:") }
        key.startsWith(prefix) -> key.removePrefix(prefix)
        else -> null
    }

    fun visible(key: String): Boolean = !key.startsWith("v2:") || localPart(key) != null

    fun copyTarget(legacy: String, canReadBluetooth: Boolean): String? {
        if (prefix == null) return null
        val route = OutputRoute.fromKey(legacy) ?: return null
        if (route.deviceKey != null && !canReadBluetooth) return null
        return bindingKey(route)
    }

    /** Holds a consistent route scope between explicit refreshes; only success stops retries. */
    internal class Reader(private val read: () -> RouteKeyCodec) {
        var current = fromId(null)
            private set

        fun retry(): Boolean {
            if (current.phoneId != null) return false
            val codec = read()
            if (codec.phoneId == null) return false
            current = codec
            return true
        }
    }

    companion object {
        private const val TAG = "RouteKeyCodec"
        private val PHONE_ID = Regex("[0-9a-f-]{8,64}")

        fun from(context: Context?): RouteKeyCodec {
            val id = try {
                context?.let { Settings.Secure.getString(it.contentResolver, Settings.Secure.ANDROID_ID) }
            } catch (e: Exception) {
                Log.w(TAG, "ANDROID_ID read=error length=unavailable valid=false exception=${e.javaClass.simpleName}; using legacy EQ routes")
                return fromId(null)
            }
            return fromId(id).also { codec ->
                if (codec.phoneId == null) {
                    val status = when {
                        id == null -> "missing"
                        id.isEmpty() -> "empty"
                        else -> "invalid_format"
                    }
                    Log.w(TAG, "ANDROID_ID read=$status length=${id?.length} valid=false; using legacy EQ routes")
                }
            }
        }

        internal fun fromId(id: String?): RouteKeyCodec =
            RouteKeyCodec(id?.lowercase(Locale.ROOT)?.takeIf(PHONE_ID::matches))
    }
}

private const val LOCAL_KEY = "(?:speaker|wired|bluetooth|usb)(?::[A-Za-z0-9:._-]{1,120})?"
private val ROUTE_KEY = Regex("(?:v2:[0-9A-Fa-f-]{8,64}:)?$LOCAL_KEY")
internal val LEGACY_ROUTE_KEY = Regex(LOCAL_KEY)
internal val BLUETOOTH_MAC = Regex("(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
internal fun validRouteKey(key: String): Boolean = key.length <= 191 && ROUTE_KEY.matches(key)

internal fun normalizeRouteKey(key: String): String {
    val parts = if (key.startsWith("v2:")) key.split(':', limit = 3) else null
    val prefix = parts?.let { "v2:${it[1].lowercase(Locale.ROOT)}:" }.orEmpty()
    val local = parts?.get(2) ?: key
    val detail = local.substringAfter(':', "")
    return prefix + if (local.startsWith("bluetooth:") && BLUETOOTH_MAC.matches(detail)) {
        "bluetooth:${detail.uppercase(Locale.ROOT)}"
    } else local
}

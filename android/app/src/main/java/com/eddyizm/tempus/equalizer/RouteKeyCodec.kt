package com.eddyizm.tempus.equalizer

import android.content.Context
import android.provider.Settings
import java.util.Locale

internal class RouteKeyCodec private constructor(val phoneId: String?) {
    private val prefix = phoneId?.let { "v2:$it:" }

    fun scoped(route: OutputRoute): String? = prefix?.plus(route.routeKey)

    fun localPart(key: String): String? = prefix?.takeIf { key.startsWith(it) }?.let(key::removePrefix)

    fun visible(key: String): Boolean = !key.startsWith("v2:") || localPart(key) != null

    fun copyTarget(legacy: String, canReadBluetooth: Boolean): String? {
        val route = OutputRoute.fromKey(legacy) ?: return null
        if (route.deviceKey != null && !canReadBluetooth) return null
        return scoped(route)
    }

    companion object {
        private val PHONE_ID = Regex("[0-9a-f-]{8,64}")
        fun from(context: Context): RouteKeyCodec = fromId(runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull())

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

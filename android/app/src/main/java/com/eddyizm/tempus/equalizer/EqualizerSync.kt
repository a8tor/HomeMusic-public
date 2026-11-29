package com.eddyizm.tempus.equalizer

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread
import com.eddyizm.tempus.App
import com.eddyizm.tempus.homemusic.CatalogFavorites
import com.eddyizm.tempus.homemusic.HubClient
import com.eddyizm.tempus.homemusic.HubConfig
import com.eddyizm.tempus.util.Preferences
import com.google.gson.annotations.SerializedName
import java.util.concurrent.Executors

/** Main-thread state; all requests run serially on a worker, in user action order. */
@MainThread
internal class EqualizerSync(val manager: EqualizerManager, private val onChanged: () -> Unit) {
    private data class Cache(
        @SerializedName("presets") val presets: List<EqPreset>,
        @SerializedName("settings") val settings: EqSettings
    )

    private class RouteMutation(val value: EqRoutePreset?)

    private val main = Handler(Looper.getMainLooper())
    private val repository = EqualizerRepository()
    private var account: String? = null
    private var cache: Cache? = null
    private var confirmedRoutes = emptyMap<String, EqRoutePreset>()
    private val pendingRoutes = mutableMapOf<String, RouteMutation>()
    var routePresets: Map<String, EqRoutePreset> = emptyMap()
        private set
    private var active = false
    private var generation = 0L
    private var curveRevision = 0L
    private var enabledRevision = 0L
    private val flush = Runnable { flushBands() }
    private var pendingBands: List<EqBand>? = null
    private val accountChanged = Runnable { if (active) refreshAccount() }
    private val accountListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in ACCOUNT_KEYS) {
            main.removeCallbacks(accountChanged)
            main.post(accountChanged)
        }
    }

    val presets: List<EqPreset> get() = cache?.presets.orEmpty()
    val activePresetId: Long? get() = cache?.settings?.activePresetId
    val canManagePresets: Boolean get() = account != null
    val sessionToken: Long get() = generation

    fun isCurrentSession(token: Long): Boolean =
        active && token == generation && account != null && account == CatalogFavorites.currentAccount()

    fun start() {
        active = true
        if (HubConfig.isEnabled()) {
            App.getInstance().preferences.registerOnSharedPreferenceChangeListener(accountListener)
            refreshAccount()
        }
    }

    fun close() {
        flushBands()
        active = false
        App.getInstance().preferences.unregisterOnSharedPreferenceChangeListener(accountListener)
        main.removeCallbacks(accountChanged)
    }

    private fun refreshAccount() {
        val current = CatalogFavorites.currentAccount()
        if (current == account) return
        main.removeCallbacks(flush)
        pendingBands = null
        account = current
        generation++
        pendingRoutes.clear()
        confirmedRoutes = current?.let(::readRouteCache).orEmpty()
        routePresets = confirmedRoutes
        cache = current?.let { key ->
            readCache(key) ?: Cache(emptyList(), EqSettings(Preferences.isEqualizerEnabled(),
                EqualizerManager.BAND_FREQUENCIES_HZ.map { EqBand(it, 0f) }, null))
        }
        manager.useSettings(cache?.settings)
        onChanged()
        val curveAtLoad = curveRevision
        val enabledAtLoad = enabledRevision
        request("load", repository::load) { (presets, settings) ->
            val local = checkNotNull(cache).settings
            val loaded = if (curveRevision == curveAtLoad) settings else local
            val merged = loaded.copy(enabled = if (enabledRevision == enabledAtLoad) settings.enabled else local.enabled)
            manager.useSettings(merged)
            store(Cache(presets, merged))
        }
        request("load route presets", repository::loadRoutePresets) {
            confirmedRoutes = it
            storeRoutes()
        }
    }

    private fun readRouteCache(key: String): Map<String, EqRoutePreset> = runCatching {
        val json = App.getInstance().preferences.getString("$ROUTE_CACHE_KEY_PREFIX$key", null)
            ?: return@runCatching emptyMap()
        requireNotNull(HubClient.gson.fromJson(json, EqRoutePresetList::class.java)).validated()
    }.onFailure { Log.w(TAG, "Cannot read EQ route cache", it) }.getOrDefault(emptyMap())

    fun setRoutePreset(routeKey: String, presetId: Long, routeLabel: String?) {
        if (!isCurrentSession(generation) || !ROUTE_KEY.matches(routeKey) || presetId <= 0) return
        val preset = presets.firstOrNull { it.id == presetId } ?: return
        val key = normalizeRouteKey(routeKey)
        val label = routeLabel?.take(128)?.takeIf { it.isNotBlank() }
        val optimistic = EqRoutePreset(key, label, presetId, preset.name)
        mutateRoute(key, optimistic) { repository.putRoutePreset(it, key, EqRoutePresetUpdate(presetId, label)) }
    }

    fun deleteRoutePreset(routeKey: String) {
        if (!isCurrentSession(generation) || !ROUTE_KEY.matches(routeKey)) return
        val key = normalizeRouteKey(routeKey)
        mutateRoute(key, null) {
            repository.deleteRoutePreset(it, key)
            null
        }
    }

    private fun mutateRoute(key: String, optimistic: EqRoutePreset?, call: (String) -> EqRoutePreset?) {
        val mutation = RouteMutation(optimistic)
        pendingRoutes[key] = mutation
        storeRoutes()
        request("update route preset", { account ->
            runCatching { call(account) }.onFailure { Log.w(TAG, "EQ route mutation failed", it) }
        }) { result ->
            result.onSuccess { remote ->
                confirmedRoutes = if (remote == null) confirmedRoutes - key else confirmedRoutes + (key to remote)
            }
            if (pendingRoutes[key] === mutation) pendingRoutes.remove(key)
            storeRoutes()
        }
    }

    private fun storeRoutes() {
        val key = account ?: return
        if (key != CatalogFavorites.currentAccount()) return
        routePresets = confirmedRoutes.toMutableMap().apply {
            for ((route, mutation) in pendingRoutes) {
                val value = mutation.value
                if (value == null) remove(route) else put(route, value)
            }
        }
        App.getInstance().preferences.edit().putString("$ROUTE_CACHE_KEY_PREFIX$key",
            HubClient.gson.toJson(EqRoutePresetList(routePresets.values.toList()))).apply()
        onChanged()
    }

    private fun readCache(key: String): Cache? = runCatching {
        val json = App.getInstance().preferences.getString("$CACHE_KEY_PREFIX$key", null)
            ?: return@runCatching null
        val cached = requireNotNull(HubClient.gson.fromJson(json, Cache::class.java))
        val settings = requireNotNull(cached.settings)
        validateCachedBands(settings.bands)
        val presets: List<*> = requireNotNull(cached.presets)
        for (entry in presets) {
            require(entry is EqPreset)
            requireNotNull(entry.name)
            requireNotNull(entry.createdAt)
            requireNotNull(entry.updatedAt)
            validateCachedBands(entry.bands)
        }
        cached
    }.onFailure { Log.w(TAG, "Cannot read EQ cache", it) }.getOrNull()

    private fun validateCachedBands(bands: List<*>?) {
        val frequencies = EqualizerManager.BAND_FREQUENCIES_HZ
        require(bands != null && bands.size == frequencies.size)
        bands.forEachIndexed { index, band ->
            require(band is EqBand && band.freqHz == frequencies[index] &&
                band.gainDb in EqualizerManager.BAND_GAIN_RANGE_DB)
        }
    }

    fun setBandGain(frequency: Int, gain: Float) {
        if (manager.setBandGain(frequency, gain)) bandsChanged() else onChanged()
    }

    fun reset() {
        if (manager.resetBandGains()) bandsChanged() else onChanged()
    }

    private fun bandsChanged() {
        val local = cache ?: return
        curveRevision++
        val bands = manager.captureBands()
        pendingBands = bands
        main.removeCallbacks(flush)
        main.postDelayed(flush, 500L)
        store(local.copy(settings = local.settings.copy(bands = bands, activePresetId = null)),
            notify = local.settings.activePresetId != null)
    }

    private fun flushBands() {
        main.removeCallbacks(flush)
        val bands = pendingBands ?: return
        pendingBands = null
        request("save bands", { repository.saveBands(it, bands) })
    }

    fun setEnabled(enabled: Boolean) {
        if (!manager.setEnabled(enabled)) {
            onChanged()
            return
        }
        val local = cache ?: return
        enabledRevision++
        store(local.copy(settings = local.settings.copy(enabled = enabled)))
        request("set enabled", { repository.setEnabled(it, enabled) })
    }

    fun applyPreset(id: Long) {
        if (!manager.isAvailable) return
        val local = cache ?: return
        val preset = presets.firstOrNull { it.id == id } ?: return
        main.removeCallbacks(flush)
        pendingBands = null
        val revision = ++curveRevision
        val settings = local.settings.copy(bands = preset.bands, activePresetId = id)
        manager.useSettings(settings)
        store(local.copy(settings = settings))
        request("apply preset", { repository.applyPreset(it, id) }) { remote ->
            if (curveRevision == revision) {
                val latest = checkNotNull(cache)
                val applied = latest.settings.copy(bands = remote.bands, activePresetId = remote.activePresetId)
                if (applied != latest.settings) {
                    manager.useSettings(applied)
                    store(latest.copy(settings = applied))
                }
            }
        }
    }

    fun createPreset(name: String) {
        val bands = manager.captureBands()
        request("create preset", { repository.createPreset(it, name, bands) }, ::upsertPreset)
    }

    fun renamePreset(id: Long, name: String) =
        request("rename preset", { repository.renamePreset(it, id, name) }, ::upsertPreset)

    private fun upsertPreset(preset: EqPreset) {
        val local = checkNotNull(cache)
        store(local.copy(presets = (local.presets.filterNot { it.id == preset.id } + preset).sortedBy { it.name }))
    }

    fun deletePreset(id: Long) = request("delete preset", { repository.deletePreset(it, id) }) {
        val local = checkNotNull(cache)
        val settings = if (local.settings.activePresetId == id) local.settings.copy(activePresetId = null) else local.settings
        store(Cache(local.presets.filterNot { it.id == id }, settings))
    }

    private fun store(value: Cache, notify: Boolean = true) {
        val key = account ?: return
        if (key != CatalogFavorites.currentAccount()) return
        cache = value
        App.getInstance().preferences.edit()
            .putString("$CACHE_KEY_PREFIX$key", HubClient.gson.toJson(value)).apply()
        if (notify) onChanged()
    }

    private fun <T> request(label: String, call: (String) -> T, receive: ((T) -> Unit)? = null) {
        val key = account ?: return
        val requestGeneration = generation
        worker.execute {
            try {
                val result = call(key)
                if (receive != null) main.post {
                    if (active && requestGeneration == generation && key == CatalogFavorites.currentAccount()) receive(result)
                }
            } catch (e: Exception) {
                Log.w(TAG, "EQ sync: $label failed", e)
            }
        }
    }

    private companion object {
        const val TAG = "EqualizerSync"
        // The unversioned 1.0.6 cache may contain obfuscated field names; never read it.
        const val CACHE_KEY_PREFIX = "equalizer_hub_cache_v1:"
        const val ROUTE_CACHE_KEY_PREFIX = "equalizer_route_cache_v1:"
        val ACCOUNT_KEYS = setOf("server", "user", "password", "homemusic_selected_music_server",
            HubConfig.PREF_HUB_URL, HubConfig.PREF_HUB_LOCAL_URL)
        // Process-scoped: a write from a closing service precedes the next service's load.
        val worker = Executors.newSingleThreadExecutor()
    }
}

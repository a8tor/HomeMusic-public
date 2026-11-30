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
import com.eddyizm.tempus.homemusic.HubException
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
    private val routeKeyReader = RouteKeyCodec.Reader { RouteKeyCodec.from(App.getContext()) }
    val routeKeys: RouteKeyCodec get() = routeKeyReader.current
    var loadingRoutes = false
        private set
    var routeLoadFailed = false
        private set
    var presetLoadFailed = false
        private set
    var loadingPresets = false
        private set
    var failedRoute: String? = null
        private set
    var routeWriteVersion = 0L
        private set
    private var retryMutation: (() -> Unit)? = null
    fun isRoutePending(key: String) = key in pendingRoutes
    val appliedRoutes: Map<String, EqRoutePreset>
        get() = if (isCurrentSession(generation)) confirmedRoutes else emptyMap()
    private var cache: Cache? = null
    private var confirmedRoutes = emptyMap<String, EqRoutePreset>()
    private val pendingRoutes = mutableMapOf<String, RouteMutation>()
    var routePresets: Map<String, EqRoutePreset> = emptyMap()
        private set
    private var active = false
    private var generation = 0L
    // Manual edits clear Hub's active preset, but must not clear the editing target in Sound.
    private var editingPresetId: Long? = null
    private var savingPresetId: Long? = null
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

    val presets: List<EqPreset> get() = if (canManagePresets) cache?.presets.orEmpty() else emptyList()
    private val selectedPresetId: Long? get() = cache?.settings?.activePresetId ?: editingPresetId

    fun presetEditState(): PresetEditState {
        val selected = presets.firstOrNull { it.id == selectedPresetId }
        return PresetEditState(selected, manager.captureBands(), loadingPresets || savingPresetId != null)
    }
    val canManagePresets: Boolean get() = isCurrentSession(generation)
    val sessionToken: Long get() = generation

    fun isCurrentSession(token: Long): Boolean =
        active && token == generation && account != null && account == CatalogFavorites.currentAccount()

    fun start() {
        active = true
        if (HubConfig.isEnabled()) {
            routeKeyReader.retry()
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
        editingPresetId = null
        savingPresetId = null
        pendingRoutes.clear()
        failedRoute = null
        retryMutation = null
        routeLoadFailed = false
        presetLoadFailed = false
        loadingRoutes = current != null
        loadingPresets = current != null
        confirmedRoutes = current?.let(::readRouteCache).orEmpty()
        routePresets = confirmedRoutes
        cache = current?.let { key ->
            readCache(key) ?: Cache(emptyList(), EqSettings(Preferences.isEqualizerEnabled(),
                EqualizerManager.BAND_FREQUENCIES_HZ.map { EqBand(it, 0f) }, null))
        }
        manager.useSettings(cache?.settings, apply = false)
        onChanged()
        if (current == null) return
        loadPresets()
        loadRoutes()
    }

    /** Keep the codec stable across each load/write; retry when the screen is opened again. */
    fun refreshRouteIdentity() {
        if (!isCurrentSession(generation) || loadingRoutes || pendingRoutes.isNotEmpty()) return
        if (routeKeyReader.retry()) loadRoutes()
    }

    fun retryLoads() {
        if (!isCurrentSession(generation)) return
        refreshRouteIdentity()
        if (presetLoadFailed && !loadingPresets) loadPresets()
        if (routeLoadFailed && !loadingRoutes) loadRoutes()
    }

    private fun loadPresets() {
        loadingPresets = true
        presetLoadFailed = false
        onChanged()
        val curveAtLoad = curveRevision
        val enabledAtLoad = enabledRevision
        request("load", { runCatching { repository.load(it) } }) { result ->
            loadingPresets = false
            presetLoadFailed = result.isFailure
            result.onSuccess { (presets, settings) ->
                val local = checkNotNull(cache).settings
                val loaded = if (curveRevision == curveAtLoad) settings else local
                val merged = loaded.copy(enabled = if (enabledRevision == enabledAtLoad) settings.enabled else local.enabled)
                if (presets.none { it.id == editingPresetId }) editingPresetId = null
                manager.useSettings(merged, apply = false)
                store(Cache(presets, merged), notify = false)
            }
            onChanged()
        }
    }

    private fun loadRoutes() {
        loadingRoutes = true
        routeLoadFailed = false
        onChanged()
        val codec = routeKeys
        request("load route presets", { account ->
            runCatching { repository.loadRoutePresets(account, codec) }.onFailure { failure ->
                val reason = (failure as? HubException)?.code?.takeIf { it > 0 }?.let { "HTTP $it" }
                    ?: failure.javaClass.simpleName
                Log.w(TAG, "EQ route load failed ($reason)")
            }
        }) { result ->
            loadingRoutes = false
            routeLoadFailed = result.isFailure
            result.onSuccess { confirmedRoutes = it }
            storeRoutes(persist = result.isSuccess)
        }
    }

    private fun routeCacheKey(account: String) = "$ROUTE_CACHE_KEY_PREFIX${routeKeys.phoneId.orEmpty()}:$account"

    private fun readRouteCache(key: String): Map<String, EqRoutePreset> = runCatching {
        val prefs = App.getInstance().preferences
        val scoped = prefs.getString(routeCacheKey(key), null)
        val json = scoped ?: prefs.getString("$LEGACY_ROUTE_CACHE_KEY_PREFIX$key", null)
            ?: return@runCatching emptyMap()
        requireNotNull(HubClient.gson.fromJson(json, EqRoutePresetList::class.java)).validated {
            routeKeys.visible(it) && (scoped != null || !it.startsWith("v2:"))
        }
    }.onFailure { Log.w(TAG, "Cannot read EQ route cache", it) }.getOrDefault(emptyMap())

    fun copyLegacy(legacyKey: String) {
        val codec = routeKeys
        val target = codec.copyTarget(legacyKey, OutputRoute.canReadBluetoothAddress(App.getContext())) ?: return
        if (!editable(target) || target in confirmedRoutes) return
        val source = confirmedRoutes[legacyKey] ?: return
        val optimistic = source.copy(routeKey = target)
        mutateRoute(target, optimistic, { copyLegacy(legacyKey) }) { account ->
            repository.copyRoutePreset(account, codec, target, EqRoutePresetUpdate(source.presetId, source.routeLabel))
        }
    }

    private fun editable(key: String): Boolean {
        if (!isCurrentSession(generation) || loadingRoutes || key in pendingRoutes) return false
        val route = routeKeys.localPart(key)?.let(OutputRoute::fromKey) ?: return false
        return route.deviceKey == null || OutputRoute.canReadBluetoothAddress(App.getContext())
    }

    fun setRoutePreset(key: String, presetId: Long, routeLabel: String?) {
        writeRoute(key, presetId, routeLabel) { setRoutePreset(key, presetId, routeLabel) }
    }

    private fun writeRoute(key: String, presetId: Long, routeLabel: String?, retry: () -> Unit) {
        if (!editable(key)) return
        val preset = presets.firstOrNull { it.id == presetId } ?: return
        val label = routeLabel?.take(128)?.takeIf { it.isNotBlank() }
        if (confirmedRoutes[key]?.let { it.presetId == presetId && it.routeLabel == label } == true) return
        val optimistic = EqRoutePreset(key, label, presetId, preset.name)
        mutateRoute(key, optimistic, retry) { repository.putRoutePreset(it, key, EqRoutePresetUpdate(presetId, label)) }
    }

    fun deleteRoutePreset(key: String) {
        if (!editable(key) || key !in confirmedRoutes) return
        mutateRoute(key, null, { deleteRoutePreset(key) }) {
            repository.deleteRoutePreset(it, key)
            null
        }
    }

    fun retryRouteMutation() { retryMutation?.invoke() }

    private fun mutateRoute(key: String, optimistic: EqRoutePreset?, retry: () -> Unit, call: (String) -> EqRoutePreset?) {
        val mutation = RouteMutation(optimistic)
        failedRoute = null
        retryMutation = null
        pendingRoutes[key] = mutation
        storeRoutes(persist = false)
        request("update route preset", { account ->
            runCatching { call(account) }.onFailure { Log.w(TAG, "EQ route mutation failed (${it.javaClass.simpleName})") }
        }) { result ->
            result.onSuccess { remote ->
                confirmedRoutes = if (remote == null) confirmedRoutes - key else confirmedRoutes + (key to remote)
            }
            result.onFailure {
                failedRoute = key
                retryMutation = retry
            }
            if (pendingRoutes[key] === mutation) pendingRoutes.remove(key)
            routeWriteVersion++
            storeRoutes(persist = result.isSuccess)
        }
    }

    private fun storeRoutes(persist: Boolean) {
        val key = account ?: return
        if (key != CatalogFavorites.currentAccount()) return
        routePresets = confirmedRoutes.toMutableMap().apply {
            for ((route, mutation) in pendingRoutes) {
                val value = mutation.value
                if (value == null) remove(route) else put(route, value)
            }
        }
        if (persist) App.getInstance().preferences.edit().putString(routeCacheKey(key),
            HubClient.gson.toJson(EqRoutePresetList(confirmedRoutes.values.toList()))).apply()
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
        editingPresetId = selectedPresetId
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
        if (!canManagePresets || !manager.isAvailable) return
        val local = cache ?: return
        val preset = presets.firstOrNull { it.id == id } ?: return
        main.removeCallbacks(flush)
        pendingBands = null
        val revision = ++curveRevision
        editingPresetId = id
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

    fun createPreset(name: String, completed: (Boolean) -> Unit = {}) {
        if (!canManagePresets) return
        val bands = manager.captureBands()
        request("create preset", { runCatching { repository.createPreset(it, name, bands) } }) { result ->
            result.onSuccess(::upsertPreset)
            completed(result.isSuccess)
        }
    }

    fun savePresetChanges(completed: (Boolean) -> Unit) {
        val state = presetEditState()
        val id = state.selected?.id ?: return
        if (!state.canSave) return
        val revision = curveRevision
        savingPresetId = id
        onChanged()
        request("update preset bands", { account ->
            runCatching {
                repository.updatePreset(account, id, EqPresetUpdate(bands = state.currentBands)).also {
                    check(it.id == id && it.bands == state.currentBands)
                }
            }.onFailure { Log.w(TAG, "EQ preset bands update failed", it) }
        }) { result ->
            savingPresetId = null
            // Hub clears active_preset_id on a changed preset. Never overwrite a newer selection.
            result.onSuccess { upsertPreset(it, clearActive = curveRevision == revision) }
            if (result.isFailure) onChanged()
            completed(result.isSuccess)
        }
    }

    fun renamePreset(id: Long, name: String) {
        if (!canEditSelectedPreset(id)) return
        request("rename preset", { repository.updatePreset(it, id, EqPresetUpdate(name = name)) }) { upsertPreset(it) }
    }

    private fun canEditSelectedPreset(id: Long) = presetEditState().let { it.canManage && it.selected?.id == id }

    private fun upsertPreset(preset: EqPreset, clearActive: Boolean = false) {
        val local = checkNotNull(cache)
        val settings = if (clearActive && local.settings.activePresetId == preset.id) {
            editingPresetId = preset.id
            local.settings.copy(activePresetId = null)
        } else local.settings
        store(Cache((local.presets.filterNot { it.id == preset.id } + preset).sortedBy { it.name }, settings))
    }

    fun deletePreset(id: Long) {
        if (!canEditSelectedPreset(id)) return
        request("delete preset", { repository.deletePreset(it, id) }) {
            val local = checkNotNull(cache)
            val settings = if (local.settings.activePresetId == id) local.settings.copy(activePresetId = null) else local.settings
            if (editingPresetId == id) editingPresetId = null
            store(Cache(local.presets.filterNot { it.id == id }, settings))
        }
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
        const val LEGACY_ROUTE_CACHE_KEY_PREFIX = "equalizer_route_cache_v1:"
        const val ROUTE_CACHE_KEY_PREFIX = "equalizer_route_cache_v2:"
        val ACCOUNT_KEYS = setOf("server", "user", "password", "homemusic_selected_music_server",
            HubConfig.PREF_HUB_URL, HubConfig.PREF_HUB_LOCAL_URL)
        // Process-scoped: a write from a closing service precedes the next service's load.
        val worker = Executors.newSingleThreadExecutor()
    }
}

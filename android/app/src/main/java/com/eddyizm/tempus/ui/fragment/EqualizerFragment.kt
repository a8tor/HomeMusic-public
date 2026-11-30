package com.eddyizm.tempus.ui.fragment

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.Toast
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.media3.common.util.UnstableApi
import com.eddyizm.tempus.R
import com.eddyizm.tempus.equalizer.EqPreset
import com.eddyizm.tempus.equalizer.OutputState
import com.eddyizm.tempus.equalizer.EqualizerManager
import com.eddyizm.tempus.equalizer.EqualizerSync
import com.eddyizm.tempus.equalizer.PresetEditState.Companion.STEPS_PER_DB
import com.eddyizm.tempus.equalizer.PresetEditState.Companion.sliderProgress
import com.eddyizm.tempus.equalizer.OutputRoute
import com.eddyizm.tempus.service.BaseMediaService
import com.eddyizm.tempus.service.MediaService
import com.eddyizm.tempus.ui.activity.MainActivity
import com.eddyizm.tempus.util.Preferences
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.NumberFormat
import kotlin.math.roundToInt

@UnstableApi
class EqualizerFragment : Fragment(R.layout.fragment_equalizer) {
    private var equalizerBinder: BaseMediaService.LocalBinder? = null
    private var equalizerSync: EqualizerSync? = null
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        equalizerBinder?.refreshEqualizerOutputRoute()
        if (view != null) refreshControls()
    }
    private var renderedPresets: List<EqPreset>? = null
    private val presetButtons = mutableMapOf<Long, RadioButton>()
    private lateinit var presetsContainer: LinearLayout
    private lateinit var savePresetButton: Button
    private lateinit var saveChangesButton: Button
    private lateinit var renamePresetButton: Button
    private lateinit var deletePresetButton: Button
    private lateinit var presetActions: View
    private lateinit var presetSelection: TextView
    private lateinit var presetDirty: TextView
    private data class Target(val key: String, val route: OutputRoute, val title: String,
                              val sync: EqualizerSync, val token: Long)
    private data class DeviceItem(val id: String, val text: String, val actionLabel: String? = null,
                                  val heading: Boolean = false, val action: (() -> Unit)? = null)
    private val rows = mutableMapOf<String, TextView>()
    private var sheet: BottomSheetDialog? = null
    private var selectedTarget: Target? = null
    private var draftTarget: Target? = null
    private lateinit var tabs: TabLayout
    private lateinit var sound: View
    private lateinit var devices: LinearLayout
    private lateinit var overrideMessage: TextView
    private var tabIndex = 0
    private var seenRouteWrite = 0L
    private var serviceBound = false
    private lateinit var eqSwitch: Switch
    private lateinit var resetButton: Button
    private lateinit var unavailableMessage: TextView
    private val bandSeekBars = mutableListOf<SeekBar>()
    private val gainFormat = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }
    private val minGainDb = EqualizerManager.BAND_GAIN_RANGE_DB.start
    private val maxGainDb = EqualizerManager.BAND_GAIN_RANGE_DB.endInclusive

    private val equalizerUpdatedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BaseMediaService.ACTION_EQUALIZER_UPDATED) refreshControls()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val binder = service as BaseMediaService.LocalBinder
            equalizerBinder = binder
            equalizerSync = binder.getEqualizerSync().also { seenRouteWrite = it.routeWriteVersion }
            equalizerSync?.refreshRouteIdentity()
            binder.refreshEqualizerOutputRoute()
            refreshControls()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            equalizerBinder = null
            equalizerSync = null
            refreshControls()
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            requireContext(), equalizerUpdatedReceiver,
            IntentFilter(BaseMediaService.ACTION_EQUALIZER_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        val intent = Intent(requireContext(), MediaService::class.java)
            .setAction(BaseMediaService.ACTION_BIND_EQUALIZER)
        serviceBound = requireActivity().bindService(intent, connection, Context.BIND_AUTO_CREATE)
        refreshControls()
    }

    override fun onResume() {
        super.onResume()
        equalizerBinder?.refreshEqualizerOutputRoute()
        refreshControls()
    }

    override fun onStop() {
        requireContext().unregisterReceiver(equalizerUpdatedReceiver)
        if (serviceBound) requireActivity().unbindService(connection)
        serviceBound = false
        equalizerBinder = null
        equalizerSync = null
        sheet?.dismiss()
        draftTarget = null
        (requireActivity() as MainActivity).setBottomSheetVisibility(true)
        super.onStop()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<MaterialToolbar>(R.id.equalizer_toolbar).setNavigationOnClickListener {
            (requireActivity() as MainActivity).navController.navigateUp()
        }
        eqSwitch = view.findViewById(R.id.equalizer_switch)
        eqSwitch.isSaveEnabled = false // Preferences is the source of truth for the checked state.
        resetButton = view.findViewById(R.id.equalizer_reset_button)
        presetsContainer = view.findViewById(R.id.eq_presets_container)
        savePresetButton = view.findViewById(R.id.equalizer_save_preset_button)
        saveChangesButton = view.findViewById(R.id.eq_save_changes)
        renamePresetButton = view.findViewById(R.id.eq_rename_preset)
        deletePresetButton = view.findViewById(R.id.eq_delete_preset)
        presetActions = view.findViewById(R.id.eq_preset_actions)
        presetSelection = view.findViewById(R.id.eq_preset_selection)
        presetDirty = view.findViewById(R.id.eq_preset_dirty)
        sound = view.findViewById(R.id.eq_sound)
        devices = view.findViewById(R.id.eq_devices)
        overrideMessage = view.findViewById(R.id.eq_override)
        unavailableMessage = view.findViewById(R.id.eq_status)
        tabs = view.findViewById(R.id.eq_tabs)
        tabs.addTab(tabs.newTab().setText(R.string.eq_sound))
        tabs.addTab(tabs.newTab().setText(R.string.eq_devices))
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                tabIndex = tab.position
                updateTab()
                view.findViewById<ScrollView>(R.id.eq_scroll_view).scrollTo(0, 0)
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        tabIndex = savedInstanceState?.getInt(SELECTED_TAB) ?: tabIndex
        tabs.getTabAt(tabIndex)?.select()
        updateTab()
        savePresetButton.setOnClickListener {
            val sync = equalizerSync ?: return@setOnClickListener
            promptName(sync) { name -> createPreset(sync, name) }
        }
        saveChangesButton.setOnClickListener {
            val sync = equalizerSync ?: return@setOnClickListener
            sync.savePresetChanges completed@{ success ->
                if (view !== this.view || equalizerSync !== sync) return@completed
                val message = if (success) R.string.eq_preset_changes_saved else R.string.eq_preset_changes_error
                Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
            }
            refreshPresetActions(sync)
        }
        renamePresetButton.setOnClickListener {
            val sync = equalizerSync ?: return@setOnClickListener
            val preset = sync.presetEditState().takeIf { it.canManage }?.selected ?: return@setOnClickListener
            promptName(sync, preset.name) { name -> sync.renamePreset(preset.id, name) }
        }
        deletePresetButton.setOnClickListener {
            val sync = equalizerSync ?: return@setOnClickListener
            val preset = sync.presetEditState().takeIf { it.canManage }?.selected ?: return@setOnClickListener
            confirmDeletePreset(sync, preset)
        }
        val container = view.findViewById<LinearLayout>(R.id.eq_bands_container)
        EqualizerManager.BAND_FREQUENCIES_HZ.forEach { frequency ->
            addBandSlider(container, frequency)
        }
        resetButton.setOnClickListener {
            equalizerSync?.reset()
            refreshControls()
        }
        refreshControls()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(SELECTED_TAB, tabIndex)
        super.onSaveInstanceState(outState)
    }

    private fun updateTab() {
        sound.isVisible = tabIndex == 0
        devices.isVisible = tabIndex == 1
    }

    override fun onDestroyView() {
        sheet?.dismiss()
        rows.clear()
        bandSeekBars.clear()
        presetButtons.clear()
        renderedPresets = null
        super.onDestroyView()
    }

    private fun refreshControls() {
        val sync = equalizerSync
        val manager = sync?.manager
        val available = manager?.isAvailable == true
        val enabled = manager?.isEnabled ?: Preferences.isEqualizerEnabled()
        val gains = manager?.getBandGains() ?: EqualizerManager.readBandGains()
        val oldAndroid = Build.VERSION.SDK_INT < Build.VERSION_CODES.P
        val state = equalizerBinder?.getEqualizerOutputState() ?: OutputState()
        val status = when {
            oldAndroid -> R.string.eq_old_android
            manager?.effectFailed == true -> R.string.eq_effect_error
            !enabled -> R.string.eq_off
            else -> null
        }
        unavailableMessage.isVisible = status != null
        status?.let(unavailableMessage::setText)
        val override = manager?.outputPreset?.takeIf { enabled && available && state.confirmed }
        overrideMessage.isVisible = override != null
        if (override != null) overrideMessage.text = getString(R.string.eq_override, override.name)

        eqSwitch.setOnCheckedChangeListener(null)
        eqSwitch.isChecked = enabled
        eqSwitch.isEnabled = manager != null && !oldAndroid && !manager.effectFailed
        eqSwitch.setOnCheckedChangeListener { _, checked ->
            sync?.setEnabled(checked)
            refreshControls()
        }
        resetButton.isEnabled = available
        bandSeekBars.forEachIndexed { index, slider ->
            slider.isEnabled = available && enabled
            slider.progress = sliderProgress(gains[index])
        }
        refreshPresets(sync, available)
        selectedTarget?.let { if (!valid(it)) sheet?.dismiss() }
        draftTarget?.let { if (!valid(it)) draftTarget = null }
        refreshDevices(sync, state)
        if (sync != null && sync.routeWriteVersion != seenRouteWrite) {
            seenRouteWrite = sync.routeWriteVersion
            val message = if (sync.failedRoute == null) R.string.eq_assignment_saved else R.string.eq_save_error
            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshPresets(sync: EqualizerSync?, available: Boolean) {
        presetActions.isVisible = sync?.canManagePresets == true
        val presets = sync?.presets.orEmpty()
        if (renderedPresets != presets) {
            renderedPresets = presets
            presetsContainer.removeAllViews()
            presetButtons.clear()
            for (preset in presets) {
                val select = RadioButton(requireContext()).apply {
                    text = preset.name
                    minimumHeight = dp(48)
                    setOnClickListener {
                        equalizerSync?.applyPreset(preset.id)
                        refreshControls()
                    }
                }
                presetButtons[preset.id] = select
                presetsContainer.addView(select, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, WRAP_CONTENT))
            }
        }
        for (button in presetButtons.values) button.isEnabled = available
        refreshPresetActions(sync)
    }

    private fun refreshPresetActions(sync: EqualizerSync?) {
        val state = sync?.presetEditState()
        val selected = state?.selected
        val selection = if (selected == null) getString(R.string.eq_global)
            else getString(R.string.eq_selected_preset, selected.name)
        if (presetSelection.text.toString() != selection) presetSelection.text = selection
        presetDirty.isVisible = state?.isDirty == true
        saveChangesButton.isEnabled = state?.canSave == true
        renamePresetButton.isEnabled = state?.canManage == true
        deletePresetButton.isEnabled = state?.canManage == true
        for ((id, button) in presetButtons) button.isChecked = id == selected?.id
    }

    private fun categoryName(category: String) = getString(when (category) {
        "wired" -> R.string.equalizer_route_wired
        "bluetooth" -> R.string.equalizer_route_bluetooth
        "usb" -> R.string.equalizer_route_usb
        else -> R.string.equalizer_route_speaker
    })

    private fun safeLabel(label: String?): String? = label?.trim()?.takeIf {
        it.isNotEmpty() && !it.startsWith("v2:", ignoreCase = true) && !ADDRESS_LABEL.containsMatchIn(it)
    }

    private fun routeTitle(route: OutputRoute): String = when {
        route.category == "speaker" -> categoryName(route.category)
        else -> safeLabel(route.label) ?: if (route.deviceKey != null) getString(R.string.eq_bt_device)
            else categoryName(route.category)
    }

    private fun refreshDevices(sync: EqualizerSync?, state: OutputState) {
        val items = mutableListOf<DeviceItem>()
        fun note(res: Int, heading: Boolean = false) { items += DeviceItem("note:$res", getString(res), heading = heading) }
        fun action(id: String, res: Int, run: () -> Unit) { items += DeviceItem(id, getString(res), action = run) }
        note(R.string.eq_phone, heading = true)
        if (Build.VERSION.SDK_INT < 28) {
            renderDevices(items)
            return
        }
        val canRead = OutputRoute.canReadBluetoothAddress(context)
        val token = sync?.sessionToken
        val signedIn = sync != null && token != null && sync.isCurrentSession(token)
        val bindings = if (signedIn) sync.routePresets else emptyMap()
        val codec = sync?.routeKeys
        val loading = sync == null || sync.loadingRoutes || (sync.loadingPresets && sync.presets.isEmpty())
        if (sync != null && !signedIn) note(R.string.eq_sign_in)
        if (loading) note(R.string.eq_loading)
        if (sync?.routeLoadFailed == true || sync?.presetLoadFailed == true) {
            if (sync.routeLoadFailed) note(R.string.eq_load_error)
            if (sync.presetLoadFailed) note(R.string.eq_preset_load_error)
            action("retry-load", R.string.eq_retry, sync::retryLoads)
        }
        if (signedIn && !loading && !sync.routeLoadFailed &&
            bindings.keys.none { codec?.localPart(it)?.let(OutputRoute::fromKey) != null }) {
            note(R.string.eq_no_assignments)
        }
        if (signedIn && codec?.phoneId == null) note(R.string.eq_legacy_mode)
        if (sync?.failedRoute != null) {
            note(R.string.eq_save_error)
            action("retry-save", R.string.eq_retry, sync::retryRouteMutation)
        }
        val selected = state.selected?.takeIf { canRead || it.deviceKey == null }
        if (selected == null && !state.remote) note(R.string.eq_unknown)
        val connected = (listOfNotNull(selected) + state.devices.filter { canRead || it.deviceKey == null } +
            OutputRoute("speaker", null, null)).distinctBy { it.routeKey }
        val connectedKeys = connected.mapTo(mutableSetOf()) { it.routeKey }
        val connectedActual = state.devices.mapTo(mutableSetOf()) { it.routeKey }
        val saved = bindings.values.mapNotNull { binding ->
            val part = codec?.localPart(binding.routeKey) ?: return@mapNotNull null
            OutputRoute.fromKey(part)?.takeIf { route ->
                part !in connectedKeys && if (route.deviceKey != null) canRead else connected.none { it.category == route.category }
            }?.let { route -> if (route.deviceKey != null) route.copy(label = binding.routeLabel) else route }
        }
        val allNamed = connected + saved
        val totals = allNamed.groupingBy(::routeTitle).eachCount()
        val used = mutableMapOf<String, Int>()
        fun named(route: OutputRoute): String {
            val title = routeTitle(route)
            if (totals[title] == 1 || title !in totals) return title
            val number = (used[title] ?: 0) + 1
            used[title] = number
            return getString(R.string.eq_numbered_device, title, categoryName(route.category), number)
        }
        fun row(route: OutputRoute, status: Int? = null) {
            val key = codec?.bindingKey(route)
            val title = named(route)
            val binding = bindings[key]
            val own = binding?.let { rule -> sync?.presets?.firstOrNull { it.id == rule.presetId }?.name }
            val fallback = if (route.deviceKey != null) bindings[codec?.bindingKey(route.copy(deviceKey = null))]
                ?.let { rule -> sync?.presets?.firstOrNull { it.id == rule.presetId }?.name } else null
            val pending = key != null && sync?.isRoutePending(key) == true
            val summary = when {
                pending -> getString(R.string.eq_saving)
                own != null -> getString(R.string.eq_preset, own)
                signedIn && key != null -> getString(R.string.eq_assign)
                else -> getString(R.string.eq_global)
            }
            val headline = status?.let { getString(R.string.eq_row, title, getString(it)) } ?: title
            val scope = if (codec?.phoneId != null && route.deviceKey == null && route.category != "speaker") {
                getString(R.string.eq_scope)
            } else null
            val inherited = fallback?.takeIf { !pending && own == null }?.let { getString(R.string.eq_by_type, it) }
            val text = listOfNotNull(headline, summary, inherited, scope).joinToString("\n")
            val tap = if (signedIn && key != null && !pending && !loading) {
                { openSheet(Target(key, route, title, sync, token)) }
            } else null
            val description = if (tap == null) null else if (binding == null) getString(R.string.eq_assign)
                else getString(R.string.eq_change_for, title)
            items += DeviceItem("route:${route.routeKey}", text, description, action = tap)
        }
        connected.forEach {
            row(it, when {
                it.routeKey == selected?.routeKey -> if (state.confirmed) R.string.eq_in_use else R.string.eq_likely
                it.category != "speaker" && it.routeKey in connectedActual -> R.string.eq_connected
                else -> null
            })
        }
        if (saved.isNotEmpty()) {
            note(R.string.eq_saved, heading = true)
            saved.forEach { row(it, R.string.eq_disconnected) }
        }
        val displayedKeys = connectedKeys + saved.map { it.routeKey }
        val typeRules = CATEGORIES.filterNot(displayedKeys::contains)
        if (typeRules.isNotEmpty()) {
            note(R.string.eq_types, heading = true)
            typeRules.forEach { row(OutputRoute(it, null, null)) }
        }
        if (!canRead && signedIn) {
            note(R.string.eq_bt_hint)
            action("bluetooth-permission", R.string.equalizer_route_bluetooth_permission) {
                bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (signedIn && codec?.phoneId != null) {
            val legacy = bindings.values.mapNotNull { binding ->
                val target = codec.copyTarget(binding.routeKey, canRead) ?: return@mapNotNull null
                val route = OutputRoute.fromKey(binding.routeKey)?.copy(label = binding.routeLabel) ?: return@mapNotNull null
                if (!sync.isRoutePending(target) && bindings[target]?.presetId == binding.presetId) return@mapNotNull null
                Triple(binding, target, route)
            }
            if (legacy.isNotEmpty()) {
                note(R.string.eq_legacy, heading = true)
                note(R.string.eq_legacy_hint)
                legacy.forEach { (binding, target, route) ->
                    val current = bindings[target]
                    val title = routeTitle(route)
                    val pending = sync.isRoutePending(target)
                    val text = listOf(title, getString(R.string.eq_preset, current?.presetName ?: binding.presetName),
                        getString(when {
                            pending -> R.string.eq_saving
                            current != null -> R.string.eq_exists
                            else -> R.string.eq_copy
                        })).joinToString("\n")
                    val tap: (() -> Unit)? = if (pending || loading) null else ({
                        if (valid(Target(target, route, title, sync, token))) {
                            if (current == null) sync.copyLegacy(binding.routeKey)
                            else openSheet(Target(target, route.copy(label = current.routeLabel), title, sync, token))
                        }
                    })
                    items += DeviceItem("legacy:${binding.routeKey}", text, action = tap)
                }
            }
        }
        renderDevices(items)
    }

    private fun renderDevices(items: List<DeviceItem>) {
        val wanted = items.mapTo(mutableSetOf()) { it.id }
        for (id in rows.keys.toList()) if (id !in wanted) devices.removeView(rows.remove(id))
        val selectable = TypedValue().also {
            requireContext().theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
        }.resourceId
        items.forEachIndexed { index, item ->
            val row = rows.getOrPut(item.id) { TextView(requireContext(), null, 0, R.style.BodyMedium) }
            if (row.text.toString() != item.text) row.text = item.text
            ViewCompat.setAccessibilityHeading(row, item.heading)
            row.setPadding(dp(4), dp(if (item.heading) 16 else 8), dp(4), dp(8))
            row.minimumHeight = if (item.action != null) dp(48) else 0
            val background = if (item.action != null) selectable else 0
            if (row.getTag(R.id.eq_devices) != background) {
                row.setBackgroundResource(background)
                row.setTag(R.id.eq_devices, background)
            }
            row.setOnClickListener(item.action?.let { run -> View.OnClickListener { run() } })
            row.isClickable = item.action != null
            row.isFocusable = item.action != null
            row.contentDescription = item.actionLabel?.let { getString(R.string.eq_row, item.text, it) }
            if (devices.indexOfChild(row) != index) {
                val focused = row.hasFocus()
                if (row.parent != null) devices.removeView(row)
                devices.addView(row, index)
                if (focused) row.requestFocus()
            }
        }
    }

    private fun valid(target: Target): Boolean = view != null && equalizerSync === target.sync &&
        target.sync.isCurrentSession(target.token) &&
        (target.route.deviceKey == null || OutputRoute.canReadBluetoothAddress(context))

    private fun openSheet(target: Target) {
        if (!valid(target)) return
        sheet?.dismiss()
        val context = requireContext()
        val sync = target.sync
        val current = sync.routePresets[target.key]
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(24))
        }
        val dialog = BottomSheetDialog(context)
        val heading = TextView(context, null, 0, R.style.BodyMedium).apply {
            text = target.title
            isFocusableInTouchMode = true
            ViewCompat.setAccessibilityHeading(this, true)
            ViewCompat.setAccessibilityPaneTitle(body, target.title)
        }
        body.addView(heading)
        fun message(res: Int) { body.addView(TextView(context).apply { setText(res) }) }
        fun button(res: Int, action: () -> Unit) {
            body.addView(Button(context).apply {
                setText(res)
                minimumHeight = dp(48)
                setOnClickListener { if (valid(target)) action() }
            })
        }
        when {
            sync.routeKeys.phoneId == null -> message(R.string.eq_legacy_scope)
            target.route.deviceKey == null && target.route.category != "speaker" -> message(R.string.eq_scope)
        }
        when {
            sync.presets.isNotEmpty() -> sync.presets.forEach { preset ->
                body.addView(RadioButton(context).apply {
                    text = preset.name
                    minimumHeight = dp(48)
                    isChecked = current?.presetId == preset.id
                    setOnClickListener {
                        if (valid(target) && current?.presetId != preset.id) {
                            sync.setRoutePreset(target.key, preset.id, safeLabel(target.route.label) ?: safeLabel(current?.routeLabel))
                        }
                        dialog.dismiss()
                    }
                })
            }
            sync.loadingPresets -> message(R.string.eq_loading)
            sync.presetLoadFailed -> {
                message(R.string.eq_preset_load_error)
                button(R.string.eq_retry) { dialog.dismiss(); sync.retryLoads() }
            }
            else -> {
                message(R.string.eq_no_presets)
                button(R.string.eq_create) {
                    draftTarget = target
                    dialog.dismiss()
                    tabs.getTabAt(0)?.select()
                    savePresetButton.requestFocus()
                }
            }
        }
        if (current != null) button(R.string.equalizer_route_remove) {
            sync.deleteRoutePreset(target.key)
            dialog.dismiss()
        }
        dialog.setContentView(ScrollView(context).apply { addView(body) })
        selectedTarget = target
        sheet = dialog
        dialog.setOnDismissListener {
            if (sheet === dialog) {
                selectedTarget = null
                sheet = null
                if (tabIndex == 1) rows["route:${target.route.routeKey}"]?.requestFocus()
            }
        }
        dialog.show()
        heading.requestFocus()
    }

    private fun createPreset(sync: EqualizerSync, name: String) {
        val draft = draftTarget
        sync.createPreset(name) completed@{ success ->
            if (view == null || equalizerSync !== sync) return@completed
            if (!success) {
                Toast.makeText(requireContext(), R.string.eq_create_error, Toast.LENGTH_SHORT).show()
            } else if (draft != null && draftTarget === draft && valid(draft)) {
                draftTarget = null
                tabs.getTabAt(1)?.select()
                openSheet(draft)
            }
        }
    }

    private fun confirmDeletePreset(sync: EqualizerSync, preset: EqPreset) {
        val token = sync.sessionToken
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.equalizer_preset_delete_title)
            .setMessage(getString(R.string.equalizer_preset_delete_confirm, preset.name))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.equalizer_preset_delete) { _, _ ->
                if (equalizerSync === sync && sync.isCurrentSession(token)) sync.deletePreset(preset.id)
            }
            .show()
    }

    private fun promptName(sync: EqualizerSync, initialName: String = "", submit: (String) -> Unit) {
        val token = sync.sessionToken
        val field = EditText(requireContext()).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(InputFilter.LengthFilter(128))
            setSingleLine(true)
            setHint(R.string.equalizer_preset_name)
            setText(initialName)
            setSelection(length())
        }
        val container = LinearLayout(requireContext()).apply {
            setPadding(dp(24), 0, dp(24), 0)
            addView(field, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        val title = if (initialName.isEmpty()) R.string.equalizer_preset_save else R.string.equalizer_preset_rename
        val dialog = MaterialAlertDialogBuilder(requireContext()).setTitle(title).setView(container)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok, null).show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = field.text.toString().trim()
            if (name.isEmpty()) {
                field.error = getString(R.string.equalizer_preset_name_required)
            } else {
                if (equalizerSync === sync && sync.isCurrentSession(token)) submit(name)
                dialog.dismiss()
            }
        }
    }

    private fun addBandSlider(container: LinearLayout, frequency: Int) {
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val frequencyLabel = TextView(requireContext(), null, 0, R.style.LabelSmall).apply {
            text = if (frequency >= 1000) {
                getString(R.string.equalizer_frequency_khz, frequency / 1000)
            } else {
                getString(R.string.equalizer_frequency_hz, frequency)
            }
        }
        val gainLabel = TextView(requireContext(), null, 0, R.style.LabelSmall).apply {
            gravity = Gravity.END
            text = formatGain(0f)
        }
        val slider = SeekBar(requireContext()).apply {
            contentDescription = frequencyLabel.text
            max = sliderProgress(maxGainDb)
            keyProgressIncrement = STEPS_PER_DB
            progress = sliderProgress(0f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    val gain = (progress + (minGainDb * STEPS_PER_DB).roundToInt()) / STEPS_PER_DB.toFloat()
                    gainLabel.text = formatGain(gain)
                    if (fromUser) {
                        val sync = equalizerSync ?: return
                        sync.setBandGain(frequency, gain)
                        refreshPresetActions(sync)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        }
        bandSeekBars.add(slider)
        row.addView(frequencyLabel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 2f))
        row.addView(slider, LinearLayout.LayoutParams(0, WRAP_CONTENT, 6f))
        row.addView(gainLabel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 2.5f))
        container.addView(row)
    }

    private fun formatGain(gainDb: Float): String =
        getString(R.string.equalizer_gain_db, (if (gainDb > 0f) "+" else "") + gainFormat.format(gainDb))

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val SELECTED_TAB = "eq_selected_tab"
        val CATEGORIES = listOf("speaker", "wired", "bluetooth", "usb")
        val ADDRESS_LABEL = Regex("(?i)[0-9a-f]{2}(?:[:_.-][0-9a-f]{2}){5}|[0-9a-f]{12,}|(?:[0-9a-f]{8}-[0-9a-f-]{27,})")
    }
}

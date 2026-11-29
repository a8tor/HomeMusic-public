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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.media3.common.util.UnstableApi
import com.eddyizm.tempus.R
import com.eddyizm.tempus.equalizer.EqPreset
import com.eddyizm.tempus.equalizer.EqualizerManager
import com.eddyizm.tempus.equalizer.EqualizerSync
import com.eddyizm.tempus.equalizer.OutputRoute
import com.eddyizm.tempus.service.BaseMediaService
import com.eddyizm.tempus.service.MediaService
import com.eddyizm.tempus.ui.activity.MainActivity
import com.eddyizm.tempus.util.Preferences
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.NumberFormat
import kotlin.math.roundToInt

@UnstableApi
class EqualizerFragment : Fragment(R.layout.fragment_equalizer) {
    private var equalizerBinder: BaseMediaService.LocalBinder? = null
    private var equalizerSync: EqualizerSync? = null
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) equalizerBinder?.refreshEqualizerOutputRoute()
    }
    private var renderedPresets: List<EqPreset>? = null
    private val presetButtons = mutableMapOf<Long, RadioButton>()
    private lateinit var presetsContainer: LinearLayout
    private lateinit var savePresetButton: Button
    private lateinit var routePresetsButton: Button
    private var serviceBound = false
    private var showUnavailable = false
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
            equalizerSync = binder.getEqualizerSync()
            binder.refreshEqualizerOutputRoute()
            showUnavailable = true
            refreshControls()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            equalizerBinder = null
            equalizerSync = null
            showUnavailable = true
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
        showUnavailable = !serviceBound
        refreshControls()
    }

    override fun onStop() {
        requireContext().unregisterReceiver(equalizerUpdatedReceiver)
        if (serviceBound) requireActivity().unbindService(connection)
        serviceBound = false
        equalizerBinder = null
        equalizerSync = null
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
        routePresetsButton = view.findViewById(R.id.equalizer_route_presets_button)
        routePresetsButton.setOnClickListener { showRoutePresets() }
        savePresetButton.setOnClickListener {
            val sync = equalizerSync ?: return@setOnClickListener
            promptName(sync) { name -> sync.createPreset(name) }
        }
        val container = view.findViewById<LinearLayout>(R.id.eq_bands_container)
        unavailableMessage = TextView(requireContext(), null, 0, R.style.BodyMedium).apply {
            setPadding(0, 0, 0, dp(16))
        }
        container.addView(unavailableMessage)
        EqualizerManager.BAND_FREQUENCIES_HZ.forEach { frequency ->
            addBandSlider(container, frequency)
        }
        resetButton.setOnClickListener {
            equalizerSync?.reset()
            refreshControls()
        }
        refreshControls()
    }

    override fun onDestroyView() {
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
        unavailableMessage.setText(
            if (oldAndroid) R.string.equalizer_unavailable_android_version else R.string.equalizer_unavailable_device
        )
        unavailableMessage.visibility = if (oldAndroid || (showUnavailable && !available)) View.VISIBLE else View.GONE

        eqSwitch.setOnCheckedChangeListener(null)
        eqSwitch.isChecked = enabled
        eqSwitch.isEnabled = available
        eqSwitch.setOnCheckedChangeListener { _, checked ->
            sync?.setEnabled(checked)
            refreshControls()
        }
        resetButton.isEnabled = available
        bandSeekBars.forEachIndexed { index, slider ->
            slider.isEnabled = available && enabled
            slider.progress = toProgress(gains[index])
        }
        refreshPresets(sync, available)
    }

    private fun refreshPresets(sync: EqualizerSync?, available: Boolean) {
        val canManage = sync?.canManagePresets == true
        savePresetButton.visibility = if (canManage) View.VISIBLE else View.GONE
        routePresetsButton.visibility = if (canManage && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) View.VISIBLE else View.GONE
        val presets = sync?.presets.orEmpty()
        if (renderedPresets != presets) {
            renderedPresets = presets
            presetsContainer.removeAllViews()
            presetButtons.clear()
            for (preset in presets) {
                val row = LinearLayout(requireContext()).apply { gravity = Gravity.CENTER_VERTICAL }
                val select = RadioButton(requireContext()).apply {
                    text = preset.name
                    setOnClickListener {
                        equalizerSync?.applyPreset(preset.id)
                        refreshControls()
                    }
                }
                presetButtons[preset.id] = select
                row.addView(select, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                row.addView(Button(requireContext()).apply {
                    setText(R.string.equalizer_preset_edit)
                    contentDescription = getString(R.string.equalizer_preset_manage, preset.name)
                    setOnClickListener { managePreset(preset) }
                })
                presetsContainer.addView(row)
            }
        }
        for ((id, button) in presetButtons) {
            button.isEnabled = available
            button.isChecked = id == sync?.activePresetId
        }
    }

    private fun showRoutePresets() {
        val sync = equalizerSync ?: return
        val token = sync.sessionToken
        val current = equalizerBinder?.getEqualizerOutputRoute()
        val routes = linkedMapOf(
            "speaker" to getString(R.string.equalizer_route_speaker),
            "wired" to getString(R.string.equalizer_route_wired),
            "bluetooth" to getString(R.string.equalizer_route_bluetooth),
            "usb" to getString(R.string.equalizer_route_usb)
        )
        val canReadAddress = OutputRoute.canReadBluetoothAddress(requireContext())
        sync.routePresets.values.forEach {
            if (it.routeKey !in routes && (canReadAddress || !it.routeKey.startsWith("bluetooth:"))) {
                routes[it.routeKey] = it.routeLabel ?: it.routeKey
            }
        }
        if (current?.deviceKey != null && canReadAddress) routes[current.routeKey] = current.label ?: current.routeKey
        val keys = routes.keys.toList()
        val labels = routes.map { (key, label) ->
            val binding = sync.routePresets[key]
            val presetName = binding?.let { sync.presets.firstOrNull { preset -> preset.id == it.presetId }?.name ?: it.presetName }
            if (presetName != null) getString(R.string.equalizer_route_binding_summary, label, presetName) else label
        }.toMutableList()
        if (!canReadAddress) labels += getString(R.string.equalizer_route_bluetooth_permission)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.equalizer_route_presets)
            .setNegativeButton(android.R.string.cancel, null)
            .setItems(labels.toTypedArray()) { _, index ->
                if (equalizerSync !== sync || !sync.isCurrentSession(token)) return@setItems
                if (index == keys.size) bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                else {
                    val key = keys[index]
                    editRoutePreset(sync, key, routes.getValue(key), current?.takeIf { it.routeKey == key && it.deviceKey != null }?.label)
                }
            }.show()
    }

    private fun editRoutePreset(sync: EqualizerSync, key: String, title: String, label: String?) {
        val token = sync.sessionToken
        val presets = sync.presets
        val current = sync.routePresets[key]
        val options = listOf(getString(R.string.equalizer_route_remove)) + presets.map { it.name }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setNegativeButton(android.R.string.cancel, null)
            .setItems(options.toTypedArray()) { _, index ->
                if (equalizerSync !== sync || !sync.isCurrentSession(token)) return@setItems
                if (index == 0) {
                    if (current != null) sync.deleteRoutePreset(key)
                } else sync.setRoutePreset(key, presets[index - 1].id, label ?: current?.routeLabel)
            }.show()
    }

    private fun managePreset(preset: EqPreset) {
        val sync = equalizerSync ?: return
        val token = sync.sessionToken
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(preset.name)
            .setItems(arrayOf(getString(R.string.equalizer_preset_rename), getString(R.string.equalizer_preset_delete))) { _, which ->
                if (equalizerSync !== sync || !sync.isCurrentSession(token)) return@setItems
                if (which == 0) {
                    promptName(sync, preset.name) { name -> sync.renamePreset(preset.id, name) }
                } else {
                    MaterialAlertDialogBuilder(requireContext())
                        .setMessage(getString(R.string.equalizer_preset_delete_confirm, preset.name))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.equalizer_preset_delete) { _, _ ->
                            if (equalizerSync === sync && sync.isCurrentSession(token)) sync.deletePreset(preset.id)
                        }
                        .show()
                }
            }.show()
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
            max = toProgress(maxGainDb)
            keyProgressIncrement = STEPS_PER_DB
            progress = toProgress(0f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    val gain = (progress + (minGainDb * STEPS_PER_DB).roundToInt()) / STEPS_PER_DB.toFloat()
                    gainLabel.text = formatGain(gain)
                    if (fromUser) equalizerSync?.setBandGain(frequency, gain)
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

    private fun toProgress(gainDb: Float): Int = ((gainDb - minGainDb) * STEPS_PER_DB).roundToInt()

    private fun formatGain(gainDb: Float): String =
        getString(R.string.equalizer_gain_db, (if (gainDb > 0f) "+" else "") + gainFormat.format(gainDb))

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val STEPS_PER_DB = 100
    }
}

package com.limelight.applecast.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.limelight.R
import com.limelight.applecast.data.AppleCastSettings
import com.limelight.applecast.data.AppleCastSettingsStore
import com.limelight.applecast.data.DisplayScaleMode
import com.limelight.applecast.data.OrientationLock
import com.limelight.applecast.data.VideoCodecOption

class SettingsActivity : AppCompatActivity() {
    private lateinit var settingsStore: AppleCastSettingsStore
    private lateinit var manualHostsContainer: LinearLayout
    private val manualHosts = mutableListOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        settingsStore = AppleCastSettingsStore(this)
        val settings = settingsStore.load()
        manualHosts.addAll(settings.manualHosts)

        val spinnerScaleMode: Spinner = findViewById(R.id.spinnerScaleMode)
        val spinnerOrientation: Spinner = findViewById(R.id.spinnerOrientation)
        val switchKeepScreenOn: SwitchMaterial = findViewById(R.id.switchKeepScreenOn)

        val txtBitrateLabel: TextView = findViewById(R.id.txtBitrateLabel)
        val sliderBitrate: Slider = findViewById(R.id.sliderBitrate)
        val spinnerCodec: Spinner = findViewById(R.id.spinnerCodec)
        val switchLowLatency: SwitchMaterial = findViewById(R.id.switchLowLatency)

        val switchAudio: SwitchMaterial = findViewById(R.id.switchAudio)
        val switchUseOpusAudio: SwitchMaterial = findViewById(R.id.switchUseOpusAudio)

        val switchAutoConnect: SwitchMaterial = findViewById(R.id.switchAutoConnect)
        val switchMdns: SwitchMaterial = findViewById(R.id.switchMdns)
        val switchSubnetFallback: SwitchMaterial = findViewById(R.id.switchSubnetFallback)
        val switchVpnSubnetFallback: SwitchMaterial = findViewById(R.id.switchVpnSubnetFallback)
        val editTailscaleTailnet: TextInputEditText = findViewById(R.id.editTailscaleTailnet)
        val editTailscaleApiKey: TextInputEditText = findViewById(R.id.editTailscaleApiKey)
        val editNetbirdUrl: TextInputEditText = findViewById(R.id.editNetbirdUrl)
        val editNetbirdToken: TextInputEditText = findViewById(R.id.editNetbirdToken)
        manualHostsContainer = findViewById(R.id.manualHostsContainer)
        val editNewManualHost: EditText = findViewById(R.id.editNewManualHost)
        val btnAddManualHost: MaterialButton = findViewById(R.id.btnAddManualHost)

        val switchStatsOverlay: SwitchMaterial = findViewById(R.id.switchStatsOverlay)

        // Spinners
        spinnerScaleMode.adapter = simpleAdapter(DisplayScaleMode.values().map { it.label })
        spinnerScaleMode.setSelection(settings.scaleMode.ordinal)

        spinnerOrientation.adapter = simpleAdapter(OrientationLock.values().map { it.label })
        spinnerOrientation.setSelection(settings.orientationLock.ordinal)

        spinnerCodec.adapter = simpleAdapter(VideoCodecOption.values().map { it.label })
        spinnerCodec.setSelection(settings.codec.ordinal)

        // Slider
        sliderBitrate.value = settings.bitrateMbps.toFloat().coerceIn(5f, 100f)
        txtBitrateLabel.text = getString(R.string.label_bitrate, settings.bitrateMbps)
        sliderBitrate.addOnChangeListener { _, value, _ ->
            txtBitrateLabel.text = getString(R.string.label_bitrate, value.toInt())
        }

        // Toggles & Text inputs
        switchKeepScreenOn.isChecked = settings.keepScreenOn
        switchLowLatency.isChecked = settings.lowLatencyDecoder
        switchAudio.isChecked = settings.enableAudio
        switchUseOpusAudio.isChecked = settings.useOpusAudio
        switchAutoConnect.isChecked = settings.autoConnect
        switchMdns.isChecked = settings.enableMdns
        switchSubnetFallback.isChecked = settings.enableSubnetFallback
        switchVpnSubnetFallback.isChecked = settings.enableVpnSubnetFallback
        editTailscaleTailnet.setText(settings.tailscaleTailnet)
        editTailscaleApiKey.setText(settings.tailscaleApiKey)
        editNetbirdUrl.setText(settings.netbirdBaseUrl)
        editNetbirdToken.setText(settings.netbirdToken)
        switchStatsOverlay.isChecked = settings.showStatsOverlay

        renderManualHosts()

        btnAddManualHost.setOnClickListener {
            val cleaned = AppleCastSettingsStore.sanitizeHostAddress(editNewManualHost.text?.toString().orEmpty())
            if (cleaned.isEmpty()) {
                Toast.makeText(this, R.string.manual_host_invalid, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (manualHosts.any { it.equals(cleaned, ignoreCase = true) }) {
                Toast.makeText(this, R.string.manual_host_duplicate, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            manualHosts.add(cleaned)
            editNewManualHost.text?.clear()
            renderManualHosts()
        }

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        findViewById<MaterialButton>(R.id.btnSaveSettings).setOnClickListener {
            val updated = settings.copy(
                scaleMode = DisplayScaleMode.values()[spinnerScaleMode.selectedItemPosition],
                orientationLock = OrientationLock.values()[spinnerOrientation.selectedItemPosition],
                keepScreenOn = switchKeepScreenOn.isChecked,
                bitrateMbps = sliderBitrate.value.toInt().coerceIn(5, 100),
                codec = VideoCodecOption.values()[spinnerCodec.selectedItemPosition],
                lowLatencyDecoder = switchLowLatency.isChecked,
                enableAudio = switchAudio.isChecked,
                useOpusAudio = switchUseOpusAudio.isChecked,
                autoConnect = switchAutoConnect.isChecked,
                enableMdns = switchMdns.isChecked,
                enableSubnetFallback = switchSubnetFallback.isChecked,
                enableVpnSubnetFallback = switchVpnSubnetFallback.isChecked,
                tailscaleTailnet = editTailscaleTailnet.text?.toString()?.trim().orEmpty().ifEmpty { "-" },
                tailscaleApiKey = editTailscaleApiKey.text?.toString()?.trim().orEmpty(),
                netbirdBaseUrl = editNetbirdUrl.text?.toString()?.trim().orEmpty()
                    .ifEmpty { AppleCastSettings.DEFAULT_NETBIRD_URL },
                netbirdToken = editNetbirdToken.text?.toString()?.trim().orEmpty(),
                manualHosts = manualHosts.toList(),
                showStatsOverlay = switchStatsOverlay.isChecked
            )
            val secretsOk = settingsStore.save(updated)
            val toastMsg = if (secretsOk) R.string.settings_saved else R.string.settings_secret_save_failed
            Toast.makeText(this, toastMsg, if (secretsOk) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun renderManualHosts() {
        manualHostsContainer.removeAllViews()
        if (manualHosts.isEmpty()) {
            val empty = TextView(this).apply {
                text = getString(R.string.label_no_manual_hosts)
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_secondary))
                textSize = 12f
                setPadding(0, 6, 0, 6)
            }
            manualHostsContainer.addView(empty)
            return
        }

        val inflater = LayoutInflater.from(this)
        manualHosts.forEachIndexed { index, addr ->
            val row = inflater.inflate(R.layout.item_manual_host, manualHostsContainer, false)
            row.findViewById<TextView>(R.id.txtManualAddress).text = addr
            row.findViewById<ImageButton>(R.id.btnEditManual).setOnClickListener {
                showEditManualHostDialog(index, addr)
            }
            row.findViewById<ImageButton>(R.id.btnDeleteManual).setOnClickListener {
                manualHosts.removeAt(index)
                renderManualHosts()
            }
            manualHostsContainer.addView(row)
        }
    }

    private fun showEditManualHostDialog(index: Int, currentAddress: String) {
        val input = EditText(this).apply {
            hint = getString(R.string.add_manual_host_hint)
            setSingleLine(true)
            setPadding(48, 32, 48, 32)
            setText(currentAddress)
            setSelection(currentAddress.length)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.edit_manual_host_title)
            .setView(input)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val cleaned = AppleCastSettingsStore.sanitizeHostAddress(input.text?.toString().orEmpty())
                if (cleaned.isEmpty()) {
                    Toast.makeText(this, R.string.manual_host_invalid, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val dup = manualHosts.withIndex().any { (i, existing) ->
                    i != index && existing.equals(cleaned, ignoreCase = true)
                }
                if (dup) {
                    Toast.makeText(this, R.string.manual_host_duplicate, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                manualHosts[index] = cleaned
                renderManualHosts()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun simpleAdapter(items: List<String>): ArrayAdapter<String> {
        return ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
    }
}

package com.limelight.applecast.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.limelight.R
import com.limelight.applecast.data.AppleCastSettings
import com.limelight.applecast.data.AppleCastSettingsStore
import com.limelight.applecast.discovery.AppleCastDiscoveryRepository
import com.limelight.applecast.discovery.AppleCastHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var settingsStore: AppleCastSettingsStore
    private lateinit var discoveryRepo: AppleCastDiscoveryRepository
    private lateinit var hostAdapter: HostAdapter

    private lateinit var progressScan: ProgressBar
    private lateinit var txtScanStatus: TextView
    private lateinit var rvHosts: RecyclerView
    private lateinit var emptyView: View
    private lateinit var autoConnectBanner: LinearLayout
    private lateinit var txtAutoConnect: TextView
    private lateinit var manualSection: LinearLayout
    private lateinit var manualListContainer: LinearLayout

    private var currentSettings: AppleCastSettings = AppleCastSettings()
    private var latestHostCount = 0
    private var latestStatusMessage = ""
    private var autoConnectCancelled = false
    private var autoConnectTriggered = false
    private var autoConnectJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        settingsStore = AppleCastSettingsStore(this)
        currentSettings = settingsStore.load()
        discoveryRepo = AppleCastDiscoveryRepository(this)

        progressScan = findViewById(R.id.progressScan)
        txtScanStatus = findViewById(R.id.txtScanStatus)
        rvHosts = findViewById(R.id.rvHosts)
        emptyView = findViewById(R.id.emptyView)
        autoConnectBanner = findViewById(R.id.autoConnectBanner)
        txtAutoConnect = findViewById(R.id.txtAutoConnect)
        manualSection = findViewById(R.id.manualSection)
        manualListContainer = findViewById(R.id.manualListContainer)

        hostAdapter = HostAdapter { host -> connectToHost(host) }
        rvHosts.layoutManager = LinearLayoutManager(this)
        rvHosts.adapter = hostAdapter

        findViewById<MaterialButton>(R.id.btnRefresh).setOnClickListener {
            currentSettings = settingsStore.load()
            renderManualHosts()
            updateScanStatusText()
            discoveryRepo.triggerRefresh(currentSettings)
        }

        findViewById<MaterialButton>(R.id.btnAddHost).setOnClickListener {
            showManualHostDialog(existingAddress = null)
        }

        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener {
            cancelAutoConnect()
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<MaterialButton>(R.id.btnCancelAutoConnect).setOnClickListener {
            cancelAutoConnect()
        }

        if (intent?.getBooleanExtra(EXTRA_SKIP_AUTO_CONNECT, false) == true) {
            autoConnectCancelled = true
        }

        renderManualHosts()
        updateScanStatusText()

        // Warm up MediaCodecHelper offscreen on IO thread (no UI flash)
        lifecycleScope.launch(Dispatchers.IO) {
            GlRendererProbe.getOrFetchAndInit(this@MainActivity)
        }

        observeDiscovery()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_SKIP_AUTO_CONNECT, false)) {
            autoConnectCancelled = true
            cancelAutoConnect()
        }
    }

    override fun onResume() {
        super.onResume()
        currentSettings = settingsStore.load()
        renderManualHosts()
        discoveryRepo.start(currentSettings)
    }

    override fun onPause() {
        super.onPause()
        cancelAutoConnect()
        discoveryRepo.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        discoveryRepo.release()
    }

    private fun observeDiscovery() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    discoveryRepo.hosts.collect { hosts ->
                        latestHostCount = hosts.size
                        hostAdapter.submitList(hosts)
                        emptyView.visibility = if (hosts.isEmpty()) View.VISIBLE else View.GONE
                        rvHosts.visibility = if (hosts.isEmpty()) View.GONE else View.VISIBLE
                        updateScanStatusText()
                        maybeAutoConnect(hosts)
                    }
                }
                launch {
                    discoveryRepo.isScanning.collect { scanning ->
                        progressScan.visibility = if (scanning) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    discoveryRepo.statusMessage.collect { msg ->
                        latestStatusMessage = msg
                        updateScanStatusText()
                    }
                }
            }
        }
    }

    private fun updateScanStatusText() {
        val base = if (latestHostCount > 0) {
            getString(R.string.scanning_diana_count, latestHostCount)
        } else {
            getString(R.string.scanning_diana)
        }
        txtScanStatus.text = if (latestStatusMessage.isNotBlank()) {
            "$base • $latestStatusMessage"
        } else {
            base
        }
    }

    private fun renderManualHosts() {
        val list = currentSettings.manualHosts
        manualListContainer.removeAllViews()
        if (list.isEmpty()) {
            manualSection.visibility = View.GONE
            return
        }

        manualSection.visibility = View.VISIBLE
        val inflater = LayoutInflater.from(this)
        for (addr in list) {
            val row = inflater.inflate(R.layout.item_manual_host, manualListContainer, false)
            row.findViewById<TextView>(R.id.txtManualAddress).text = addr
            row.findViewById<ImageButton>(R.id.btnEditManual).setOnClickListener {
                showManualHostDialog(existingAddress = addr)
            }
            row.findViewById<ImageButton>(R.id.btnDeleteManual).setOnClickListener {
                confirmDeleteManualHost(addr)
            }
            manualListContainer.addView(row)
        }
    }

    private fun showManualHostDialog(existingAddress: String?) {
        val isEdit = existingAddress != null
        val input = EditText(this).apply {
            hint = getString(R.string.add_manual_host_hint)
            setSingleLine(true)
            setPadding(48, 32, 48, 32)
            if (existingAddress != null) {
                setText(existingAddress)
                setSelection(existingAddress.length)
            }
        }

        AlertDialog.Builder(this)
            .setTitle(if (isEdit) R.string.edit_manual_host_title else R.string.add_manual_host_title)
            .setView(input)
            .setPositiveButton(if (isEdit) R.string.btn_save else R.string.btn_add) { _, _ ->
                val raw = input.text?.toString().orEmpty()
                val cleaned = AppleCastSettingsStore.sanitizeHostAddress(raw)
                if (cleaned.isEmpty()) {
                    Toast.makeText(this, R.string.manual_host_invalid, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (isEdit && existingAddress != null) {
                    if (cleaned.equals(existingAddress, ignoreCase = true)) return@setPositiveButton
                    val saved = settingsStore.updateManualHost(existingAddress, cleaned)
                    if (saved == null) {
                        Toast.makeText(this, R.string.manual_host_duplicate, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    currentSettings = settingsStore.load()
                    renderManualHosts()
                    discoveryRepo.forgetAddress(existingAddress, currentSettings)
                    discoveryRepo.triggerRefresh(currentSettings)
                    Toast.makeText(this, getString(R.string.manual_host_updated, saved), Toast.LENGTH_SHORT).show()
                } else {
                    val added = settingsStore.addManualHost(cleaned)
                    if (added == null) {
                        Toast.makeText(this, R.string.manual_host_duplicate, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    currentSettings = settingsStore.load()
                    renderManualHosts()
                    discoveryRepo.triggerRefresh(currentSettings)
                    Toast.makeText(this, getString(R.string.manual_host_added, added), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun confirmDeleteManualHost(address: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.btn_delete)
            .setMessage(address)
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                settingsStore.removeManualHost(address)
                currentSettings = settingsStore.load()
                renderManualHosts()
                discoveryRepo.forgetAddress(address, currentSettings)
                Toast.makeText(this, getString(R.string.manual_host_removed, address), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun maybeAutoConnect(hosts: List<AppleCastHost>) {
        if (!currentSettings.autoConnect || autoConnectCancelled || autoConnectTriggered || hosts.isEmpty()) {
            return
        }
        val preferred = hosts.firstOrNull {
            currentSettings.lastHostId.isNotBlank() && it.id == currentSettings.lastHostId && !it.activeClient
        } ?: hosts.firstOrNull { !it.activeClient } ?: hosts.first()

        autoConnectTriggered = true
        autoConnectBanner.visibility = View.VISIBLE
        txtAutoConnect.text = getString(
            R.string.auto_connect_banner,
            preferred.name,
            preferred.routeType.badgeLabel
        )

        autoConnectJob?.cancel()
        autoConnectJob = lifecycleScope.launch {
            delay(1500)
            if (!autoConnectCancelled) {
                autoConnectBanner.visibility = View.GONE
                connectToHost(preferred)
            }
        }
    }

    private fun cancelAutoConnect() {
        autoConnectCancelled = true
        autoConnectJob?.cancel()
        autoConnectJob = null
        autoConnectBanner.visibility = View.GONE
    }

    private fun connectToHost(host: AppleCastHost) {
        cancelAutoConnect()
        settingsStore.recordLastConnected(host.id, host.address)

        val intent = Intent(this, AppleCastStreamActivity::class.java).apply {
            putExtra(AppleCastStreamActivity.EXTRA_HOST_ID, host.id)
            putExtra(AppleCastStreamActivity.EXTRA_HOST_NAME, host.name)
            putExtra(AppleCastStreamActivity.EXTRA_HOST_IP, host.address)
            putExtra(AppleCastStreamActivity.EXTRA_ROUTE_LABEL, host.routeType.badgeLabel)
            putExtra(AppleCastStreamActivity.EXTRA_HOST_WIDTH, host.width)
            putExtra(AppleCastStreamActivity.EXTRA_HOST_HEIGHT, host.height)
            putExtra(AppleCastStreamActivity.EXTRA_HOST_FPS, host.fps)
            putExtra(AppleCastStreamActivity.EXTRA_HOST_CODEC, host.codec)
            putExtra(AppleCastStreamActivity.EXTRA_VIDEO_PORT, host.videoPort)
            putExtra(AppleCastStreamActivity.EXTRA_AUDIO_PORT, host.audioPort)
            putExtra(AppleCastStreamActivity.EXTRA_CONTROL_PORT, host.controlPort)
            putExtra(AppleCastStreamActivity.EXTRA_HAS_AUDIO, host.hasAudio)
            putExtra(AppleCastStreamActivity.EXTRA_INITIAL_RTT_MS, host.rttMs)
        }
        startActivity(intent)
    }

    companion object {
        const val EXTRA_SKIP_AUTO_CONNECT = "skip_auto_connect"
    }
}

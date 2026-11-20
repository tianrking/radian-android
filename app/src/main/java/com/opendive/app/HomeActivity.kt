package com.opendive.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.opendive.app.databinding.ActivityHomeBinding
import com.opendive.app.databinding.DialogHardwareSelectorBinding
import com.opendive.app.databinding.ItemHardwareProfileBinding
import com.opendive.app.databinding.ItemMediaGridBinding
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class HomeActivity : AppCompatActivity() {

    private enum class Filter { ALL, PHOTO, VIDEO }

    private lateinit var binding: ActivityHomeBinding
    private lateinit var wifiBinder: WifiNetworkBinder
    private val thumbExecutor = Executors.newFixedThreadPool(2)
    private val galleryItems = ArrayList<File>()
    private lateinit var galleryAdapter: HomeMediaAdapter
    private var currentFilter = Filter.ALL

    private var updatingRemoteAiSwitch = false
    private var cfgBitrateKbps = 1500
    private var cfgGop = 15
    private var cfgIspPreset = "normal"
    private var cfgAiModel = ""
    private var remoteModels = emptyMap<String, DeviceModel>()
    private var remoteModelHost: String? = null
    private var remoteCapabilities: DeviceCapabilities? = null
    private var remoteControlsKnown = false
    private var cfgAiIntervalMs = 33
    private var cfgAiConfPct = 35
    private var bitrateTiers = HardwareProfiles.ALL.first().bitrateTiersKbps

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        wifiBinder = WifiNetworkBinder(this)
        val prefs = getSharedPreferences("licheecam_prefs", MODE_PRIVATE)
        val activeProfile = HardwareProfiles.byId(prefs.getString("hardware_id", null))
        val savedIp = prefs.getString("board_ip", activeProfile.defaultIp) ?: activeProfile.defaultIp
        applyHardwareProfile(activeProfile)
        binding.etSettingsIp.setText(savedIp)
        cfgGop = prefs.getInt("cfg_gop", 15)
        cfgAiIntervalMs = prefs.getInt("cfg_ai_interval", 33)
        cfgAiConfPct = prefs.getInt("ai_conf_percent", 35).coerceIn(15, 85)

        binding.btnSwitchHardware.setOnClickListener { showHardwareSelector() }

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_device -> selectTab(0)
                R.id.nav_gallery -> selectTab(1)
                R.id.nav_settings -> selectTab(2)
            }
            true
        }
        binding.cardLocalStorage.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_gallery
        }

        binding.btnEnterCamera.setOnClickListener {
            val intent = Intent(this, CameraActivity::class.java)
            intent.putExtra("auto_start", true)
            startActivity(intent)
        }
        binding.btnWifiSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        }
        binding.btnScanDevices.setOnClickListener { scanLanForCameras() }

        galleryAdapter = HomeMediaAdapter()
        binding.homeGalleryRv.layoutManager = GridLayoutManager(this, 2)
        binding.homeGalleryRv.adapter = galleryAdapter
        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            when (checkedIds.firstOrNull()) {
                R.id.chipPhoto -> setFilter(Filter.PHOTO)
                R.id.chipVideo -> setFilter(Filter.VIDEO)
                else -> setFilter(Filter.ALL)
            }
        }

        setupSettingsControls(prefs)

        updateHeroSub(savedIp)
        selectTab(0)
    }

    override fun onResume() {
        super.onResume()
        val prefs = getSharedPreferences("licheecam_prefs", MODE_PRIVATE)
        val ip = prefs.getString("board_ip", selectedProfile().defaultIp) ?: selectedProfile().defaultIp
        binding.etSettingsIp.setText(ip)
        updateHeroSub(ip)
        refreshStorageSummary()
        refreshSettingsStorageBreakdown()
        reloadGallery()
        probeDeviceStatus()
        if (binding.pageSettings.visibility == View.VISIBLE) {
            syncBoardConfigInSettings()
        }
    }

    private fun applyHardwareProfile(profile: HardwareProfile) {
        binding.tvHeroChip.text = profile.chipSpec
        binding.tvHeroTitle.text = profile.name
        binding.tvHeroFeatures.text = profile.featureTags.take(3).joinToString(" · ")
        binding.tvSpecVideoTitle.text = profile.maxResLabel
        binding.tvSpecVideoSub.text = profile.sensorSpec.substringBefore("·").trim() + " · H.264 over UDP"
        bitrateTiers = profile.bitrateTiersKbps
        val buttons = listOf(binding.btnCfgBitrate800, binding.btnCfgBitrate1500, binding.btnCfgBitrate2500)
        for ((button, bitrate) in buttons.zip(bitrateTiers.toList())) {
            button.text = "${bitrate}k"
            button.setOnClickListener { setRemoteBitrate(bitrate) }
        }
    }

    private fun selectedProfile(): HardwareProfile = HardwareProfiles.byId(
        getSharedPreferences("licheecam_prefs", MODE_PRIVATE).getString("hardware_id", null)
    )

    private fun showHardwareSelector() {
        val dialog = BottomSheetDialog(this)
        val sheetBinding = DialogHardwareSelectorBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        val prefs = getSharedPreferences("licheecam_prefs", MODE_PRIVATE)
        val currentId = HardwareProfiles.byId(prefs.getString("hardware_id", null)).id

        sheetBinding.rvHardwareProfiles.layoutManager = LinearLayoutManager(this)
        sheetBinding.rvHardwareProfiles.adapter = HardwareProfileAdapter(currentId) { chosen ->
            prefs.edit()
                .putString("hardware_id", chosen.id)
                .putString("board_ip", chosen.defaultIp)
                .apply()
            applyHardwareProfile(chosen)
            binding.etSettingsIp.setText(chosen.defaultIp)
            updateHeroSub(chosen.defaultIp)
            probeDeviceStatus()
            dialog.dismiss()
            Toast.makeText(this, "Hardware profile: ${chosen.name}", Toast.LENGTH_SHORT).show()
        }
        dialog.show()
    }

    private inner class HardwareProfileAdapter(
        private val activeId: String,
        private val onSelect: (HardwareProfile) -> Unit
    ) : RecyclerView.Adapter<HardwareProfileAdapter.PVH>() {

        inner class PVH(val b: ItemHardwareProfileBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PVH {
            return PVH(ItemHardwareProfileBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        }

        override fun getItemCount(): Int = HardwareProfiles.ALL.size

        override fun onBindViewHolder(holder: PVH, position: Int) {
            val p = HardwareProfiles.ALL[position]
            val isActive = (p.id == activeId)
            val accentColor = Color.parseColor(p.accentColorHex)

            holder.b.tvTierBadge.text = p.tierBadge
            holder.b.tvTierBadge.setTextColor(accentColor)
            holder.b.tvActiveBadge.visibility = if (isActive) View.VISIBLE else View.GONE
            holder.b.tvResBadge.text = p.maxResLabel
            holder.b.tvProfileName.text = p.name
            holder.b.tvBoardName.text = p.boardName
            holder.b.tvChipSpec.text = p.chipSpec
            holder.b.tvChipSpec.setTextColor(accentColor)
            holder.b.tvSensorSpec.text = p.sensorSpec

            holder.b.cardProfile.strokeColor = if (isActive) accentColor else Color.parseColor("#24FFFFFF")
            holder.b.cardProfile.strokeWidth = if (isActive) 4 else 2

            val tagViews = listOf(holder.b.tvTag1, holder.b.tvTag2, holder.b.tvTag3, holder.b.tvTag4)
            tagViews.forEachIndexed { idx, tv ->
                val tag = p.featureTags.getOrNull(idx)
                if (tag != null) {
                    tv.visibility = View.VISIBLE
                    tv.text = tag
                } else {
                    tv.visibility = View.GONE
                }
            }

            holder.b.cardProfile.setOnClickListener { onSelect(p) }
        }
    }

    private fun updateHeroSub(ip: String) {
        val profile = selectedProfile()
        val mode = if (ip == profile.defaultIp) "Hotspot ${profile.defaultSsid}" else "Local network"
        binding.tvHeroSub.text = "Camera: $ip · $mode"
    }

    private fun selectTab(idx: Int) {
        binding.pageDevice.visibility = if (idx == 0) View.VISIBLE else View.GONE
        binding.pageGallery.visibility = if (idx == 1) View.VISIBLE else View.GONE
        binding.pageSettings.visibility = if (idx == 2) View.VISIBLE else View.GONE
        if (idx == 1) reloadGallery()
        if (idx == 2) {
            refreshSettingsStorageBreakdown()
            syncBoardConfigInSettings()
        }
    }

    private fun currentBoardIp(): String {
        return binding.etSettingsIp.text.toString().trim().ifEmpty { selectedProfile().defaultIp }
    }

    private fun setupSettingsControls(prefs: SharedPreferences) {
        binding.btnSetAp.setOnClickListener { binding.etSettingsIp.setText(selectedProfile().defaultIp) }
        binding.btnSetUsb.setOnClickListener { binding.etSettingsIp.setText("10.252.187.1") }
        binding.btnSetLan.setOnClickListener { binding.etSettingsIp.setText("192.168.31.62") }
        binding.etSettingsIp.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val ip = s?.toString()?.trim().orEmpty()
                if (ip.isNotEmpty()) {
                    prefs.edit().putString("board_ip", ip).apply()
                    updateHeroSub(ip)
                }
            }
        })

        val switchBindings = listOf(
            Triple(binding.switchDefaultGrid, "default_grid", false),
            Triple(binding.switchDefaultFill, "default_fill", false),
            Triple(binding.switchDefaultHud, "default_hud", false),
            Triple(binding.switchDefaultHist, "default_histogram", false),
            Triple(binding.switchDefaultHorizon, "default_horizon", false),
            Triple(binding.switchDefaultWatermark, "default_watermark", true)
        )
        for ((sw, key, defVal) in switchBindings) {
            sw.isChecked = prefs.getBoolean(key, defVal)
            sw.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(key, checked).apply()
            }
        }

        binding.btnSyncBoardConfig.setOnClickListener { syncBoardConfigInSettings(showToast = true) }

        binding.btnCfgGop15.setOnClickListener { setRemoteGop(prefs, 15) }
        binding.btnCfgGop30.setOnClickListener { setRemoteGop(prefs, 30) }
        binding.btnCfgGop60.setOnClickListener { setRemoteGop(prefs, 60) }

        binding.btnCfgIspNormal.setOnClickListener { setRemoteIspPreset("normal", "0 0 0 0 0", "Original") }
        binding.btnCfgIspAqua.setOnClickListener { setRemoteIspPreset("aqua", "1 0 0 0 0", "Underwater") }
        binding.btnCfgIspDehaze.setOnClickListener { setRemoteIspPreset("dehaze", "0 1 0 0 0", "Dehaze") }
        binding.btnCfgIspLowlight.setOnClickListener { setRemoteIspPreset("night", "0 0 1 0 0", "Low-light NR") }

        binding.switchRemoteAi.setOnCheckedChangeListener { _, checked ->
            if (updatingRemoteAiSwitch) return@setOnCheckedChangeListener
            sendRemoteCommand(if (checked) "AI ON" else "AI OFF", if (checked) "Camera AI enabled" else "Camera AI disabled")
        }

        binding.btnChooseRemoteAiModel.setOnClickListener {
            if (remoteModelHost == currentBoardIp()) {
                showCameraModelPicker(this, remoteModels, cfgAiModel, ::setRemoteAiModel)
            }
        }

        binding.btnCfgAiFast.setOnClickListener { setRemoteAiInterval(prefs, 33, "Performance (15 fps)") }
        binding.btnCfgAiBalanced.setOnClickListener { setRemoteAiInterval(prefs, 100, "Balanced (10 fps)") }
        binding.btnCfgAiEco.setOnClickListener { setRemoteAiInterval(prefs, 200, "Eco (5 fps)") }

        binding.seekCfgAiConf.progress = (cfgAiConfPct - 15).coerceIn(0, 70)
        binding.tvCfgAiConfLabel.text = "AI confidence: ${cfgAiConfPct}%"
        binding.seekCfgAiConf.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                cfgAiConfPct = (15 + progress).coerceIn(15, 85)
                binding.tvCfgAiConfLabel.text = "AI confidence: ${cfgAiConfPct}%"
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {
                prefs.edit().putInt("ai_conf_percent", cfgAiConfPct).apply()
                val cmd = String.format(Locale.US, "AI THRESH %.2f 0.45", cfgAiConfPct / 100f)
                sendRemoteCommand(cmd, "AI confidence set to ${cfgAiConfPct}%")
            }
        })

        binding.btnPullHighlights.setOnClickListener { pullBoardHighlightsDialog() }
        binding.btnClearHighlights.setOnClickListener {
            sendRemoteCommand("HIGHLIGHT_CLEAR", "Camera highlights cleared")
        }

        binding.btnRunDiag.setOnClickListener { runDiagnostics() }
        binding.btnSendIdrNow.setOnClickListener { sendRemoteCommand("IDR", "Keyframe requested", afterSync = false) }
        binding.btnCopyDiag.setOnClickListener {
            val report = binding.tvDiagResult.text?.toString().orEmpty()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OpenDive_Diagnostics", report))
            Toast.makeText(this, "Diagnostics copied", Toast.LENGTH_SHORT).show()
        }

        binding.btnBatchExportMedia.setOnClickListener { batchExportAllMedia() }
        binding.btnResetSettings.setOnClickListener { resetDefaultSettings(prefs) }
        binding.btnClearMedia.setOnClickListener { confirmClearAll() }

        updateSettingsButtonStates()
    }

    private fun setRemoteBitrate(kbps: Int) {
        cfgBitrateKbps = kbps
        updateSettingsButtonStates()
        sendRemoteCommand("BITRATE $kbps", "Camera bitrate set to $kbps kbps")
    }

    private fun setRemoteGop(prefs: SharedPreferences, gop: Int) {
        cfgGop = gop
        prefs.edit().putInt("cfg_gop", gop).apply()
        updateSettingsButtonStates()
        sendRemoteCommand("GOP $gop", "Keyframe interval set to $gop")
    }

    private fun setRemoteIspPreset(preset: String, enhanceArgs: String, labelCn: String) {
        cfgIspPreset = preset
        updateSettingsButtonStates()
        val ip = currentBoardIp()
        Thread {
            val res = sendBoardUdpCmd(ip, "ENHANCE $enhanceArgs")
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (res.first) "Camera image preset: $labelCn" else "Camera did not respond ($ip)",
                    Toast.LENGTH_SHORT
                ).show()
                if (res.first) syncBoardConfigInSettings()
            }
        }.start()
    }

    private fun setRemoteAiModel(model: String) {
        if (remoteModelHost != currentBoardIp() || model !in remoteModels) return
        sendRemoteCommand("AI MODEL $model", "Camera model: $model")
    }

    private fun setRemoteAiInterval(prefs: SharedPreferences, intervalMs: Int, labelCn: String) {
        cfgAiIntervalMs = intervalMs
        prefs.edit().putInt("cfg_ai_interval", intervalMs).apply()
        updateSettingsButtonStates()
        sendRemoteCommand("AI INTERVAL $intervalMs", "AI performance preset: $labelCn")
    }

    private fun sendRemoteCommand(cmd: String, toastMsg: String? = null, afterSync: Boolean = true) {
        val ip = currentBoardIp()
        Thread {
            val res = sendBoardUdpCmd(ip, cmd)
            runOnUiThread {
                if (toastMsg != null) {
                    val msg = when {
                        !res.first -> "Command timed out ($ip:8556)"
                        res.third.startsWith("ERR") -> "Camera rejected $cmd (${res.third})"
                        else -> toastMsg
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                if (res.first && afterSync) syncBoardConfigInSettings()
            }
        }.start()
    }

    private fun highlightButtonGroup(pairs: List<Pair<MaterialButton, Boolean>>) {
        val activeBg = ColorStateList.valueOf(Color.parseColor("#2F81F7"))
        val inactiveBg = ColorStateList.valueOf(Color.parseColor("#1A212E"))
        for ((btn, selected) in pairs) {
            btn.backgroundTintList = if (selected) activeBg else inactiveBg
            btn.setTextColor(if (selected) Color.WHITE else Color.parseColor("#8B949E"))
        }
    }

    private fun updateSettingsButtonStates() {
        highlightButtonGroup(
            listOf(
                binding.btnCfgBitrate800 to (cfgBitrateKbps == bitrateTiers[0]),
                binding.btnCfgBitrate1500 to (cfgBitrateKbps == bitrateTiers[1]),
                binding.btnCfgBitrate2500 to (cfgBitrateKbps == bitrateTiers[2])
            )
        )
        highlightButtonGroup(
            listOf(
                binding.btnCfgGop15 to (cfgGop <= 20),
                binding.btnCfgGop30 to (cfgGop in 21..45),
                binding.btnCfgGop60 to (cfgGop > 45)
            )
        )
        highlightButtonGroup(
            listOf(
                binding.btnCfgIspNormal to (cfgIspPreset == "normal"),
                binding.btnCfgIspAqua to (cfgIspPreset == "aqua"),
                binding.btnCfgIspDehaze to (cfgIspPreset == "dehaze"),
                binding.btnCfgIspLowlight to (cfgIspPreset == "night")
            )
        )
        binding.btnChooseRemoteAiModel.text = remoteModels[cfgAiModel]?.description ?: "Choose camera model"
        highlightButtonGroup(
            listOf(
                binding.btnCfgAiFast to (cfgAiIntervalMs <= 50),
                binding.btnCfgAiBalanced to (cfgAiIntervalMs in 51..140),
                binding.btnCfgAiEco to (cfgAiIntervalMs > 140)
            )
        )
    }

    private fun syncBoardConfigInSettings(showToast: Boolean = false) {
        val ip = currentBoardIp()
        Thread {
            val cfgRes = sendBoardUdpCmd(ip, "GET_CONFIG", timeoutMs = 800)
            val caps = if (cfgRes.first) DeviceCapabilities.parse(sendBoardUdpCmd(ip, "GET_CAPS").third) else null
            val legacy = if (cfgRes.first && caps == null)
                DeviceCapabilities.legacyInventory(sendBoardUdpCmd(ip, "AI LIST").third) else null
            val telem = if (cfgRes.first && caps?.supports("telemetry") != false) {
                sendBoardUdpCmd(ip, "TELEM", timeoutMs = 500).third
            } else ""
            runOnUiThread {
                if (ip != currentBoardIp()) return@runOnUiThread
                remoteModels = caps?.models ?: legacy?.first.orEmpty().associateWith(DeviceModel::legacy)
                remoteModelHost = ip
                applyRemoteControls(caps, cfgRes.first && (caps != null || legacy != null))
                if (!cfgRes.first || !cfgRes.third.startsWith("{")) {
                    binding.tvBoardConfigSummary.text = "Camera offline ($ip:8556) · Local settings only"
                    binding.tvBoardConfigSummary.setTextColor(Color.parseColor("#FF9F0A"))
                    if (showToast) {
                        Toast.makeText(this, "Camera offline $ip:8556", Toast.LENGTH_SHORT).show()
                    }
                    return@runOnUiThread
                }
                try {
                    val obj = JSONObject(cfgRes.third)
                    val streaming = obj.optInt("streaming", 0) == 1
                    val fps = obj.optDouble("fps", 0.0)
                    cfgBitrateKbps = obj.optInt("bitrate", cfgBitrateKbps)
                    cfgGop = obj.optInt("gop", cfgGop)
                    val aiOn = obj.optInt("ai_enabled", 0) == 1
                    val model = obj.optString("model", cfgAiModel)
                    if (model.isNotEmpty()) cfgAiModel = model
                    val confPct = (obj.optDouble("conf", cfgAiConfPct / 100.0) * 100.0).toInt().coerceIn(15, 85)
                    cfgAiConfPct = confPct
                    val inferMs = obj.optDouble("infer_ms", 0.0)
                    val aiFps = obj.optDouble("ai_fps", 0.0)
                    val mode = obj.optString("mode", "ai")
                    cfgIspPreset = obj.optString("isp_preset", "normal")
                    val hlCount = obj.optInt("highlights", 0)

                    updatingRemoteAiSwitch = true
                    binding.switchRemoteAi.isChecked = aiOn
                    updatingRemoteAiSwitch = false
                    binding.seekCfgAiConf.progress = (confPct - 15).coerceIn(0, 70)
                    binding.tvCfgAiConfLabel.text = "AI confidence: ${confPct}%"
                    if (mode == "eco") cfgAiIntervalMs = 200 else if (mode == "ai" && cfgAiIntervalMs > 140) cfgAiIntervalMs = 33

                    updateSettingsButtonStates()

                    binding.tvBoardConfigSummary.text = buildString {
                        appendLine("Status: ${if (streaming) "Streaming" else "Idle"} (${String.format(Locale.US, "%.1f", fps)}fps) | Bitrate: ${cfgBitrateKbps}k | GOP: $cfgGop")
                        if (caps?.models?.isEmpty() != true) {
                            appendLine("AI: ${if (aiOn) "ON" else "OFF"} ($cfgAiModel · ${String.format(Locale.US, "%.1fms/%.1ffps", inferMs, aiFps)})")
                        }
                        if (caps?.supports("isp_preset") != false) appendLine("ISP: $cfgIspPreset")
                        if (caps?.supports("highlights") != false) appendLine("Highlights: $hlCount")
                        if (telem.startsWith("OK ")) append("Telemetry: ${telem.removePrefix("OK ")}")
                    }
                    binding.tvBoardConfigSummary.setTextColor(Color.parseColor("#30D158"))
                    if (showToast) {
                        Toast.makeText(this, "Camera configuration synced (${cfgRes.second}ms)", Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Exception) {
                    binding.tvBoardConfigSummary.text = "Unexpected camera response: ${cfgRes.third}"
                    binding.tvBoardConfigSummary.setTextColor(Color.parseColor("#FF9F0A"))
                }
            }
        }.start()
    }

    private fun applyRemoteControls(caps: DeviceCapabilities?, connected: Boolean) {
        remoteCapabilities = caps
        remoteControlsKnown = connected
        val groups = mapOf(
            "bitrate" to listOf(binding.btnCfgBitrate800, binding.btnCfgBitrate1500, binding.btnCfgBitrate2500),
            "gop" to listOf(binding.btnCfgGop15, binding.btnCfgGop30, binding.btnCfgGop60),
            "enhance" to listOf(binding.btnCfgIspNormal, binding.btnCfgIspAqua,
                binding.btnCfgIspDehaze, binding.btnCfgIspLowlight),
            "highlights" to listOf(binding.btnPullHighlights, binding.btnClearHighlights),
            "idr" to listOf(binding.btnSendIdrNow)
        )
        for ((control, views) in groups) {
            views.forEach { it.isEnabled = connected && caps?.supports(control) != false }
        }
        val hasModels = remoteModels.isNotEmpty()
        binding.switchRemoteAi.isEnabled = hasModels && caps?.supportsAi("power") != false
        binding.seekCfgAiConf.isEnabled = hasModels && caps?.supportsAi("threshold") != false
        binding.btnChooseRemoteAiModel.isEnabled = hasModels && caps?.supportsAi("select") != false
        listOf(binding.btnCfgAiFast, binding.btnCfgAiBalanced, binding.btnCfgAiEco).forEach {
            it.isEnabled = hasModels && caps?.supportsAi("interval") != false
        }
    }

    private fun pullBoardHighlightsDialog() {
        val ip = currentBoardIp()
        Thread {
            val res = sendBoardUdpCmd(ip, "HIGHLIGHTS", timeoutMs = 900)
            runOnUiThread {
                if (!res.first || !res.third.startsWith("{")) {
                    Toast.makeText(this, "Unable to fetch camera highlights", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val msg = try {
                    val obj = JSONObject(res.third)
                    val arr = obj.optJSONArray("items")
                    val cnt = obj.optInt("count", 0)
                    if (arr == null || arr.length() == 0) {
                        "No camera highlights yet. The camera saves highlights when a detection reaches 55% confidence."
                    } else {
                        buildString {
                            appendLine("Camera highlights ($cnt)\n")
                            for (i in 0 until arr.length()) {
                                val item = arr.getJSONObject(i)
                                val sec = item.optLong("ts", 0L) / 1000.0
                                val label = item.optString("label", "target")
                                val score = (item.optDouble("score", 0.0) * 100).toInt()
                                appendLine(String.format(Locale.US, "• %.1fs  [%s] confidence %d%%", sec, label, score))
                            }
                        }
                    }
                } catch (_: Exception) {
                    res.third
                }
                AlertDialog.Builder(this)
                    .setTitle("Camera AI highlights")
                    .setMessage(msg)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }.start()
    }

    private fun refreshSettingsStorageBreakdown() {
        val dir = MediaStoreHelper.getMediaDir(this)
        val allFiles = dir.listFiles()?.filter { it.isFile }.orEmpty()
        val photos = allFiles.filter { it.name.endsWith(".jpg", ignoreCase = true) }
        val videos = allFiles.filter { it.name.endsWith(".mp4", ignoreCase = true) }
        val highlights = allFiles.filter { it.name.endsWith(".highlights.json", ignoreCase = true) }
        val photoBytes = photos.sumOf { it.length() }
        val videoBytes = videos.sumOf { it.length() }
        val totalBytes = photoBytes + videoBytes + highlights.sumOf { it.length() }
        binding.tvSettingsStorageBreakdown.text = buildString {
            appendLine("Photos: ${photos.size} (${MediaStoreHelper.formatSize(photoBytes)}) · Videos: ${videos.size} (${MediaStoreHelper.formatSize(videoBytes)})")
            append("AI highlights: ${highlights.size} · Total: ${MediaStoreHelper.formatSize(totalBytes)}")
        }
    }

    private fun batchExportAllMedia() {
        val files = MediaStoreHelper.listMediaFiles(this)
        if (files.isEmpty()) {
            Toast.makeText(this, "No local media to export", Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnBatchExportMedia.isEnabled = false
        binding.btnBatchExportMedia.text = "Exporting (0/${files.size})..."
        Thread {
            var okCount = 0
            files.forEachIndexed { index, file ->
                if (MediaStoreHelper.exportToSystemGallery(this, file)) {
                    okCount++
                }
                runOnUiThread {
                    binding.btnBatchExportMedia.text = "Exporting (${index + 1}/${files.size})..."
                }
            }
            runOnUiThread {
                binding.btnBatchExportMedia.isEnabled = true
                binding.btnBatchExportMedia.text = "Export all media"
                Toast.makeText(
                    this,
                    "Exported $okCount of ${files.size} items to DCIM/OpenDive",
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    private fun resetDefaultSettings(prefs: SharedPreferences) {
        AlertDialog.Builder(this)
            .setTitle("Reset settings")
            .setMessage("Reset local preferences and apply 1500 kbps, GOP 30 and the default image preset?")
            .setPositiveButton("Reset") { _, _ ->
                prefs.edit()
                    .putBoolean("default_grid", false)
                    .putBoolean("default_fill", false)
                    .putBoolean("default_hud", false)
                    .putBoolean("default_histogram", false)
                    .putBoolean("default_horizon", false)
                    .putBoolean("default_watermark", true)
                    .putInt("ai_conf_percent", 35)
                    .putInt("cfg_gop", 15)
                    .putInt("cfg_ai_interval", 33)
                    .apply()

                binding.switchDefaultGrid.isChecked = false
                binding.switchDefaultFill.isChecked = false
                binding.switchDefaultHud.isChecked = false
                binding.switchDefaultHist.isChecked = false
                binding.switchDefaultHorizon.isChecked = false
                binding.switchDefaultWatermark.isChecked = true

                cfgBitrateKbps = 1500
                cfgGop = 30
                cfgIspPreset = "normal"
                cfgAiIntervalMs = 33
                cfgAiConfPct = 35
                binding.seekCfgAiConf.progress = 20
                binding.tvCfgAiConfLabel.text = "AI confidence: 35%"
                updateSettingsButtonStates()

                val ip = currentBoardIp()
                val commands = if (remoteControlsKnown && remoteModelHost == ip) {
                    listOf("bitrate" to "BITRATE 1500", "gop" to "GOP 30",
                        "enhance" to "ENHANCE 0 0 0 0 0", "isp_preset" to "ISP PRESET normal")
                        .filter { (control, _) -> remoteCapabilities?.supports(control) != false }
                } else emptyList()
                Thread {
                    val applied = commands.map { (_, command) -> sendBoardUdpCmd(ip, command) }
                        .count { it.first && it.third.startsWith("OK") }
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            if (applied > 0) "Local defaults restored · $applied camera settings applied"
                            else "Local defaults restored",
                            Toast.LENGTH_SHORT
                        ).show()
                        if (applied > 0) syncBoardConfigInSettings()
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setFilter(f: Filter) {
        currentFilter = f
        reloadGallery()
    }

    private fun refreshStorageSummary() {
        val files = MediaStoreHelper.listMediaFiles(this)
        val totalBytes = files.sumOf { it.length() }
        binding.tvStorageCount.text = resources.getQuantityString(R.plurals.media_items, files.size, files.size)
        binding.tvStorageSize.text = "${MediaStoreHelper.formatSize(totalBytes)} · Browse →"
    }

    private fun reloadGallery() {
        val all = MediaStoreHelper.listMediaFiles(this)
        galleryItems.clear()
        for (f in all) {
            when (currentFilter) {
                Filter.ALL -> galleryItems.add(f)
                Filter.PHOTO -> if (f.name.endsWith(".jpg", true)) galleryItems.add(f)
                Filter.VIDEO -> if (f.name.endsWith(".mp4", true)) galleryItems.add(f)
            }
        }
        galleryAdapter.notifyDataSetChanged()
        binding.tvHomeGalleryEmpty.visibility = if (galleryItems.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun scanLanForCameras() {
        binding.btnScanDevices.isEnabled = false
        binding.btnScanDevices.text = "Scanning…"
        val preferredIp = currentBoardIp()
        Thread {
            val found = discoverCapabilities()
            val candidates = linkedSetOf(preferredIp, "192.168.88.1", "10.42.0.1")
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val wifiNet = wifiBinder.findWifiNetwork()
            if (found.isEmpty() && wifiNet != null) {
                val lp = cm.getLinkProperties(wifiNet)
                val ipv4 = lp?.linkAddresses?.firstOrNull { it.address is Inet4Address && it.prefixLength == 24 }
                val host = ipv4?.address?.hostAddress
                if (host != null) {
                    val prefix = host.substringBeforeLast('.')
                    for (i in 1..254) candidates.add("$prefix.$i")
                }
            }

            val legacy = Collections.synchronizedList(ArrayList<String>())
            val pool = Executors.newFixedThreadPool(32)
            for (ip in candidates - found.keys) {
                pool.execute {
                    val res = pingBoardUdp(ip, timeoutMs = 260)
                    if (res.first) {
                        legacy.add(ip)
                    }
                }
            }
            pool.shutdown()
            try {
                pool.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
            val legacySnapshot = synchronized(legacy) { legacy.toList() }
            val addresses = (found.keys + legacySnapshot).sorted()

            runOnUiThread {
                binding.btnScanDevices.isEnabled = true
                binding.btnScanDevices.text = "Scan network"
                if (addresses.isEmpty()) {
                    Toast.makeText(this, "No camera found. Check your Wi-Fi connection.", Toast.LENGTH_SHORT).show()
                } else {
                    val labels = addresses.map { ip ->
                        found[ip]?.let { "${it.board} · $ip" } ?: ip
                    }.toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("Cameras found (${addresses.size})")
                        .setItems(labels) { _, which ->
                            val chosenIp = addresses[which]
                            getSharedPreferences("licheecam_prefs", MODE_PRIVATE)
                                .edit().putString("board_ip", chosenIp).apply()
                            binding.etSettingsIp.setText(chosenIp)
                            updateHeroSub(chosenIp)
                            probeDeviceStatus()
                            Toast.makeText(this, "Camera address set to $chosenIp", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        }.start()
    }

    private fun discoverCapabilities(): Map<String, DeviceCapabilities> {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = wifiBinder.findWifiNetwork() ?: return emptyMap()
        val link = cm.getLinkProperties(network)?.linkAddresses?.firstOrNull {
            it.address is Inet4Address && it.prefixLength in 1..30
        } ?: return emptyMap()
        val broadcast = link.address.address.mapIndexed { index, byte ->
            val hostBits = (8 * (index + 1) - link.prefixLength).coerceIn(0, 8)
            (byte.toInt() or ((1 shl hostBits) - 1)).toByte()
        }.toByteArray()
        val found = LinkedHashMap<String, DeviceCapabilities>()
        try {
            DatagramSocket(null).use { socket ->
                network.bindSocket(socket)
                socket.bind(InetSocketAddress(link.address, 0))
                socket.broadcast = true
                val query = "GET_CAPS".toByteArray()
                socket.send(DatagramPacket(query, query.size, InetAddress.getByAddress(broadcast), 8556))
                val response = DatagramPacket(ByteArray(8192), 8192)
                val deadline = android.os.SystemClock.elapsedRealtime() + 650
                while (true) {
                    val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                    if (remaining <= 0) break
                    socket.soTimeout = remaining.toInt()
                    response.length = response.data.size
                    socket.receive(response)
                    if (response.port != 8556) continue
                    val ip = response.address.hostAddress ?: continue
                    val reply = String(response.data, 0, response.length, Charsets.UTF_8)
                    DeviceCapabilities.parse(reply)?.let { found[ip] = it }
                }
            }
        } catch (_: SocketTimeoutException) {
            // The discovery window ended.
        } catch (_: java.io.IOException) {
            // Unicast discovery remains usable if this network blocks broadcast.
        }
        return found
    }

    private fun probeDeviceStatus() {
        val ip = currentBoardIp()
        binding.tvTopConnBadge.text = "● Checking…"
        binding.tvTopConnBadge.setTextColor(Color.parseColor("#FF9F0A"))

        Thread {
            val capsResult = sendBoardUdpCmd(ip, "GET_CAPS")
            val caps = DeviceCapabilities.parse(capsResult.third)
            val result = if (caps != null) capsResult else pingBoardUdp(ip, timeoutMs = 800)
            runOnUiThread {
                if (ip != currentBoardIp()) return@runOnUiThread
                if (result.first) {
                    caps?.let {
                        HardwareProfiles.fromCapabilities(it)?.let { profile ->
                            getSharedPreferences("licheecam_prefs", MODE_PRIVATE).edit()
                                .putString("hardware_id", profile.id).apply()
                            applyHardwareProfile(profile)
                            updateHeroSub(ip)
                        }
                        binding.tvSpecVideoTitle.text = it.preview
                        binding.tvSpecVideoSub.text = "${it.sensor} · H.264 over UDP"
                    }
                    remoteModels = caps?.models.orEmpty()
                    remoteModelHost = ip
                    applyRemoteControls(caps, caps != null)
                    binding.tvTopConnBadge.text = "● Online · ${result.second}ms"
                    binding.tvTopConnBadge.setTextColor(Color.parseColor("#30D158"))
                } else {
                    binding.tvTopConnBadge.text = "● Offline"
                    binding.tvTopConnBadge.setTextColor(Color.parseColor("#FF3B30"))
                }
            }
        }.start()
    }

    private fun runDiagnostics() {
        val ip = currentBoardIp()
        binding.btnRunDiag.isEnabled = false
        binding.tvDiagResult.text = "Running five latency probes ($ip:8556)…"
        Thread {
            val hasWifi = wifiBinder.findWifiNetwork() != null
            val rtts = ArrayList<Long>(5)
            var lastConfig = ""
            for (i in 0 until 5) {
                val res = sendBoardUdpCmd(ip, "GET_CONFIG", timeoutMs = 600)
                if (res.first) {
                    rtts.add(res.second)
                    lastConfig = res.third
                }
            }
            val telem = sendBoardUdpCmd(ip, "TELEM", timeoutMs = 500)
            val report = buildString {
                val netMode = if (hasWifi) "Wi-Fi available" else "No Wi-Fi detected"
                appendLine("Network route: $netMode")
                appendLine("Control endpoint: $ip:8556 (five probes)")
                if (rtts.isEmpty()) {
                    appendLine("Responses: 0/5 (timed out)")
                } else {
                    val minR = rtts.minOrNull() ?: 0L
                    val maxR = rtts.maxOrNull() ?: 0L
                    val avgR = rtts.average()
                    val jitter = maxR - minR
                    appendLine(
                        String.format(
                            Locale.US,
                            "RTT: %d/5 replies · min %d ms / avg %.1f ms / max %d ms (jitter %d ms)",
                            rtts.size, minR, avgR, maxR, jitter
                        )
                    )
                    if (lastConfig.startsWith("{")) {
                        try {
                            val obj = JSONObject(lastConfig)
                            appendLine(
                                String.format(
                                    Locale.US,
                                    "Encoder: stream=%d · %.1ffps · %dkbps · isp=%s",
                                    obj.optInt("streaming", 0),
                                    obj.optDouble("fps", 0.0),
                                    obj.optInt("bitrate", 0),
                                    obj.optString("isp_preset", "normal")
                                )
                            )
                            appendLine(
                                String.format(
                                    Locale.US,
                                    "AI status: en=%d · model=%s · %.1fms (%.1ffps) · hl=%d",
                                    obj.optInt("ai_enabled", 0),
                                    obj.optString("model", "-"),
                                    obj.optDouble("infer_ms", 0.0),
                                    obj.optDouble("ai_fps", 0.0),
                                    obj.optInt("highlights", 0)
                                )
                            )
                        } catch (_: Exception) {
                            appendLine("GET_CONFIG: $lastConfig")
                        }
                    }
                    if (telem.first) {
                        append("Telemetry: ${telem.third}")
                    } else {
                        append("Telemetry: unavailable or timed out")
                    }
                }
            }
            runOnUiThread {
                binding.btnRunDiag.isEnabled = true
                binding.tvDiagResult.text = report
            }
        }.start()
    }

    private fun pingBoardUdp(ip: String, timeoutMs: Int): Triple<Boolean, Long, String> {
        val reply = sendBoardUdpCmd(ip, "STATUS", timeoutMs)
        if (!reply.first) return reply
        return try {
            if (JSONObject(reply.third).has("streaming")) reply else Triple(false, -1L, "")
        } catch (_: org.json.JSONException) {
            Triple(false, -1L, "")
        }
    }

    private fun sendBoardUdpCmd(ip: String, cmd: String, timeoutMs: Int = 800): Triple<Boolean, Long, String> {
        val endpoint = CameraEndpoint.parse(ip) ?: return Triple(false, -1L, "")
        var sock: DatagramSocket? = null
        return try {
            val camera = InetAddress.getByName(endpoint.host)
            sock = wifiBinder.openCameraSocket(camera).apply {
                soTimeout = timeoutMs
                connect(camera, endpoint.controlPort)
            }
            val t0 = System.currentTimeMillis()
            val out = cmd.toByteArray(Charsets.UTF_8)
            sock.send(DatagramPacket(out, out.size))
            val buf = ByteArray(8192)
            val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val text = String(resp.data, 0, resp.length, Charsets.UTF_8).trim()
            Triple(true, rtt, text)
        } catch (_: Exception) {
            Triple(false, -1L, "")
        } finally {
            try { sock?.close() } catch (_: Exception) {}
        }
    }

    private fun confirmClearAll() {
        AlertDialog.Builder(this)
            .setTitle("Clear local gallery")
            .setMessage("Delete all locally saved photos, videos and highlight indexes?")
            .setPositiveButton("Clear") { _, _ ->
                MediaStoreHelper.getMediaDir(this).listFiles()?.forEach {
                    if (it.isFile) it.delete()
                }
                refreshStorageSummary()
                refreshSettingsStorageBreakdown()
                reloadGallery()
                Toast.makeText(this, "Local media and highlight indexes cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        thumbExecutor.shutdownNow()
        super.onDestroy()
    }

    inner class HomeMediaAdapter : RecyclerView.Adapter<HomeMediaAdapter.VH>() {
        private val dateFmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)

        inner class VH(val b: ItemMediaGridBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            return VH(ItemMediaGridBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        }

        override fun getItemCount(): Int = galleryItems.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val file = galleryItems[position]
            val isVideo = file.name.endsWith(".mp4", ignoreCase = true)
            holder.b.tvTypeBadge.text = if (isVideo) "MP4" else "JPG"
            holder.b.tvTypeBadge.setTextColor(
                if (isVideo) Color.parseColor("#FF3B30") else Color.parseColor("#00B4D8")
            )
            holder.b.tvName.text = file.name
            holder.b.tvMeta.text = "${MediaStoreHelper.formatSize(file.length())} · ${dateFmt.format(Date(file.lastModified()))}"

            holder.b.ivThumb.setImageDrawable(null)
            holder.b.ivThumb.tag = file.absolutePath
            thumbExecutor.execute {
                val bmp = try {
                    if (isVideo) {
                        val mmr = MediaMetadataRetriever()
                        mmr.setDataSource(file.absolutePath)
                        val f = mmr.getFrameAtTime(0)
                        mmr.release()
                        f
                    } else {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                        BitmapFactory.decodeFile(file.absolutePath, opts)
                    }
                } catch (_: Exception) {
                    null
                }
                holder.b.ivThumb.post {
                    if (holder.b.ivThumb.tag == file.absolutePath && bmp != null) {
                        holder.b.ivThumb.setImageBitmap(bmp)
                    }
                }
            }

            holder.b.root.setOnClickListener {
                val i = Intent(this@HomeActivity, MediaViewerActivity::class.java)
                i.putExtra("file_path", file.absolutePath)
                startActivity(i)
            }

            holder.b.btnDelete.setOnClickListener {
                AlertDialog.Builder(this@HomeActivity)
                    .setTitle("Delete file")
                    .setMessage("Delete ${file.name}?")
                    .setPositiveButton("Delete") { _, _ ->
                        if (file.exists()) file.delete()
                        refreshStorageSummary()
                        reloadGallery()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }
}

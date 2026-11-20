package com.opendive.app

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.View
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.opendive.app.clip.ClipPanel
import com.opendive.app.clip.ClipSearchController
import com.opendive.app.databinding.ActivityCameraBinding
import org.json.JSONObject
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.atan2

class CameraActivity : AppCompatActivity(), OpenDiveStreamClient.Listener, SurfaceHolder.Callback, SensorEventListener {

    private enum class CaptureMode { PHOTO, BURST, TIMER, VIDEO }

    private lateinit var binding: ActivityCameraBinding
    private lateinit var streamClient: OpenDiveStreamClient
    private lateinit var clipController: ClipSearchController
    private lateinit var clipPanel: ClipPanel
    private val uiHandler = Handler(Looper.getMainLooper())

    private var videoWidth = 1280
    private var videoHeight = 720
    private var recStartMs = 0L
    private var hudVisible = true
    private var fillScreen = false
    private var captureMode = CaptureMode.PHOTO
    private var zoomScale = 1.0f
    private lateinit var scaleDetector: ScaleGestureDetector
    private var sensorManager: SensorManager? = null
    private var horizonEnabled = false
    private var timerRunning = false
    private var splitEnabled = false
    private var diveHudEnabled = false
    private var simDiveEnabled = false
    private var simDiveTick = 0

    private var ispParams = IspParams()
    private var enhanceFlags = EnhanceFlags()

    private var aiEnabled = false
    private var aiModel = ""
    private var lastAiHudUpdateMs: Long? = null
    private var connectionGeneration = 0
    private var modelSelectionPending = false
    private var modelInventory = emptyMap<String, DeviceModel>()
    private var clipEmbeddingModel: String? = null
    private var aiPowerPending = false
    private var clipFilter = "all"
    private var aiPowerMode = "ai"
    private var aiConfPercent = 35
    private var aiFlipMode = 0 // 0=Default, 1=FlipX, 2=FlipY, 3=FlipXY
    private var updatingAiSwitch = false

    private var panX = 0f
    private var panY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var movedDuringTouch = false

    private var histogramEnabled = false
    private var waterLocked = false
    private var unlockStartMs = 0L
    private var quickSliderMode = 0 // 0=NONE, 1=WB, 2=EV

    private val histogramRunnable = object : Runnable {
        override fun run() {
            if (!histogramEnabled) return
            if (streamClient.isRunning() && binding.surfaceView.holder.surface.isValid) {
                val bmp = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
                try {
                    PixelCopy.request(binding.surfaceView, bmp, { res ->
                        if (res == PixelCopy.SUCCESS) {
                            binding.histogramView.updateFromBitmap(bmp)
                        }
                        bmp.recycle()
                    }, uiHandler)
                } catch (_: Exception) {
                    bmp.recycle()
                }
            }
            uiHandler.postDelayed(this, 450L)
        }
    }

    private val unlockProgressRunnable = object : Runnable {
        override fun run() {
            if (!waterLocked) return
            val elapsed = System.currentTimeMillis() - unlockStartMs
            val pct = ((elapsed * 100L) / 1500L).toInt().coerceIn(0, 100)
            binding.pbUnlockProgress.progress = pct
            if (elapsed >= 1500L) {
                unlockWaterLock()
            } else {
                uiHandler.postDelayed(this, 40L)
            }
        }
    }

    private val telemRunnable = object : Runnable {
        override fun run() {
            if (!diveHudEnabled) return
            if (simDiveEnabled) {
                simDiveTick++
                val depth = (8.5f + 4.2f * kotlin.math.sin(simDiveTick * 0.15f)).coerceAtLeast(0.5f)
                val vz = 0.6f * kotlin.math.cos(simDiveTick * 0.15f)
                binding.diveHudView.updateTelemetry(
                    DiveTelemetry(
                        depthM = depth,
                        tempC = 24.8f - depth * 0.08f,
                        maxDepthM = 18.4f,
                        diveSec = simDiveTick,
                        vzMps = vz
                    )
                )
            } else if (streamClient.isRunning()) {
                streamClient.queryDiveTelemetry { t ->
                    if (t != null) binding.diveHudView.updateTelemetry(t)
                }
            }
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (streamClient.isRecording()) {
                val sec = ((System.currentTimeMillis() - recStartMs) / 1000L).toInt()
                binding.tvRecBadge.text = String.format(Locale.US, "● REC %02d:%02d", sec / 60, sec % 60)
                uiHandler.postDelayed(this, 500L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enableImmersiveSystemBars()

        streamClient = OpenDiveStreamClient(this, this)
        binding.surfaceView.holder.addCallback(this)

        clipController = ClipSearchController(this, streamClient, object : ClipSearchController.Listener {
            override fun onClipChanged() = refreshClipUi()
        })
        clipPanel = ClipPanel(binding.clipPanel, clipController) { hideClipPanel() }
        binding.aiOverlay.clipRenderer.colorOf = { id -> clipController.colorOf(id) }
        binding.aiOverlay.clipRenderer.userLabelOf = { id ->
            clipController.store.prompts.firstOrNull { it.id == id }?.label
        }
        binding.btnClipEdit.setOnClickListener { showClipPanel() }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.clipPanel.root.visibility == View.VISIBLE) {
                    hideClipPanel()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        refreshClipUi()

        binding.videoContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            fitVideoSurface()
        }

        val prefs = getSharedPreferences("licheecam_prefs", MODE_PRIVATE)
        val activeProfile = HardwareProfiles.byId(prefs.getString("hardware_id", null))
        val savedIp = prefs.getString("board_ip", activeProfile.defaultIp) ?: activeProfile.defaultIp
        binding.etBoardIp.setText(savedIp)

        val defaultGrid = prefs.getBoolean("default_grid", false)
        val defaultFill = prefs.getBoolean("default_fill", false)
        horizonEnabled = prefs.getBoolean("default_horizon", false)
        diveHudEnabled = prefs.getBoolean("default_hud", false)
        histogramEnabled = prefs.getBoolean("default_histogram", false)
        aiConfPercent = prefs.getInt("ai_conf_percent", 35).coerceIn(15, 85)

        binding.switchGrid.isChecked = defaultGrid
        binding.gridOverlay.mode = if (defaultGrid) GridOverlayView.Mode.GRID_CROSSHAIR else GridOverlayView.Mode.NONE
        binding.switchHorizon.isChecked = horizonEnabled
        binding.horizonView.visibility = if (horizonEnabled) View.VISIBLE else View.GONE
        binding.switchFillScreen.isChecked = defaultFill
        fillScreen = defaultFill

        binding.diveHudView.visibility = if (diveHudEnabled) View.VISIBLE else View.GONE
        binding.btnDiveHud.setTextColor(
            if (diveHudEnabled) Color.parseColor("#30D158") else Color.parseColor("#8B949E")
        )
        if (diveHudEnabled) uiHandler.post(telemRunnable)

        binding.histogramView.visibility = if (histogramEnabled) View.VISIBLE else View.GONE
        binding.btnHistogram.setTextColor(
            if (histogramEnabled) Color.parseColor("#00B4D8") else Color.parseColor("#8B949E")
        )
        if (histogramEnabled) uiHandler.post(histogramRunnable)

        binding.seekAiConf.progress = (aiConfPercent - 15).coerceIn(0, 70)
        binding.tvAiConfLabel.text = "AI confidence: ${aiConfPercent}%"

        sensorManager = getSystemService(SENSOR_SERVICE) as? SensorManager

        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                applyZoom((zoomScale * detector.scaleFactor).coerceIn(1.0f, 3.0f))
                return true
            }
        })

        binding.btnBackHome.setOnClickListener {
            finish()
        }

        binding.btnPresetAp.setOnClickListener { binding.etBoardIp.setText(activeProfile.defaultIp) }
        binding.btnPresetLan.setOnClickListener { binding.etBoardIp.setText("192.168.31.62") }

        applyBitrateProfile(activeProfile)

        binding.btnHistogram.setOnClickListener {
            histogramEnabled = !histogramEnabled
            binding.histogramView.visibility = if (histogramEnabled) View.VISIBLE else View.GONE
            binding.btnHistogram.setTextColor(
                if (histogramEnabled) Color.parseColor("#00B4D8") else Color.parseColor("#8B949E")
            )
            uiHandler.removeCallbacks(histogramRunnable)
            if (histogramEnabled) uiHandler.post(histogramRunnable)
        }

        binding.btnWaterLock.setOnClickListener {
            lockWaterLock()
        }

        binding.waterLockOverlay.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    unlockStartMs = System.currentTimeMillis()
                    binding.pbUnlockProgress.progress = 0
                    uiHandler.removeCallbacks(unlockProgressRunnable)
                    uiHandler.post(unlockProgressRunnable)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    uiHandler.removeCallbacks(unlockProgressRunnable)
                    binding.pbUnlockProgress.progress = 0
                    true
                }
                else -> true
            }
        }

        binding.tvPillWb.setOnClickListener { toggleQuickSlider(1) }
        binding.tvPillEv.setOnClickListener { toggleQuickSlider(2) }
        binding.tvPillShutter.setOnClickListener { showShutterPicker() }
        binding.tvPillIso.setOnClickListener { showIsoPicker() }
        binding.tvPillAqua.setOnClickListener {
            val nextAqua = !enhanceFlags.aquaColor
            binding.switchAquaColor.isChecked = nextAqua
            enhanceFlags = enhanceFlags.copy(aquaColor = nextAqua)
            streamClient.sendEnhanceFlags(enhanceFlags)
            updateExposureStrip()
        }

        binding.seekQuickParam.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (quickSliderMode == 1) {
                    val wb = if (progress == 0) 0 else 2800 + (progress - 1) * 100
                    ispParams = ispParams.copy(wbK = wb)
                    binding.seekWb.progress = progress
                    binding.tvQuickSliderTitle.text = if (wb == 0) "White balance: Auto" else "White balance: ${wb}K"
                    updateExposureStrip()
                } else if (quickSliderMode == 2) {
                    val evX10 = progress - 20
                    ispParams = ispParams.copy(evX10 = evX10)
                    binding.seekEv.progress = progress
                    binding.tvQuickSliderTitle.text = String.format(Locale.US, "Exposure compensation: %+.1f", evX10 / 10f)
                    updateExposureStrip()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                streamClient.sendIspParams(ispParams)
            }
        })

        binding.btnAiMode.setOnClickListener {
            if (binding.clipPanel.root.visibility == View.VISIBLE) hideClipPanel()
            binding.settingsCard.visibility = View.GONE
            binding.quickSliderCard.visibility = View.GONE
            binding.aiControlCard.visibility =
                if (binding.aiControlCard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        aiFlipMode = prefs.getInt("ai_flip_mode", 0)
        applyAiFlipMode(aiFlipMode)

        binding.switchAiMaster.setOnCheckedChangeListener { _, isChecked ->
            if (updatingAiSwitch) return@setOnCheckedChangeListener
            requestAiPower(isChecked, aiPowerMode)
        }

        binding.btnChooseAiModel.setOnClickListener {
            showCameraModelPicker(this, modelInventory, aiModel, ::selectAiModel)
        }
        binding.btnModelCatalog.setOnClickListener {
            val generation = connectionGeneration
            streamClient.queryModelCatalog { items ->
                if (generation != connectionGeneration) return@queryModelCatalog
                if (items == null) {
                    Toast.makeText(this, "Camera model catalog is unavailable.", Toast.LENGTH_SHORT).show()
                    return@queryModelCatalog
                }
                val rows = items.map {
                    val state = if (it.installed) "Ready" else "Setup required"
                    "${it.model.description} · ${it.kind} · $state"
                }
                AlertDialog.Builder(this).setTitle("Camera model catalog")
                    .setItems(rows.toTypedArray(), null)
                    .setPositiveButton(android.R.string.ok, null).show()
            }
        }
        for ((btn, filter) in clipFilterButtonPairs()) {
            btn.setOnClickListener { selectClipFilter(filter) }
        }

        binding.btnAiSpeedFast.setOnClickListener { selectAiPowerMode("ai") }
        binding.btnAiSpeedEco.setOnClickListener { selectAiPowerMode("eco") }

        binding.seekAiConf.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                aiConfPercent = 15 + progress
                binding.tvAiConfLabel.text = "AI confidence: ${aiConfPercent}%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                if (streamClient.isRunning()) {
                    streamClient.setAiThreshold(aiConfPercent / 100f, 0.45f)
                }
            }
        })

        binding.btnFlipNone.setOnClickListener { setAndSaveFlipMode(0) }
        binding.btnFlipX.setOnClickListener { setAndSaveFlipMode(1) }
        binding.btnFlipY.setOnClickListener { setAndSaveFlipMode(2) }
        binding.btnFlipXY.setOnClickListener { setAndSaveFlipMode(3) }

        updateAiUiState()

        binding.btnSplitCompare.setOnClickListener {
            splitEnabled = !splitEnabled
            binding.splitCompareView.visibility = if (splitEnabled) View.VISIBLE else View.GONE
            binding.btnSplitCompare.setTextColor(
                if (splitEnabled) Color.parseColor("#00B4D8") else Color.parseColor("#8B949E")
            )
        }

        binding.btnDiveHud.setOnClickListener {
            diveHudEnabled = !diveHudEnabled
            binding.diveHudView.visibility = if (diveHudEnabled) View.VISIBLE else View.GONE
            binding.btnDiveHud.setTextColor(
                if (diveHudEnabled) Color.parseColor("#30D158") else Color.parseColor("#8B949E")
            )
            uiHandler.removeCallbacks(telemRunnable)
            if (diveHudEnabled) uiHandler.post(telemRunnable)
        }

        binding.btnPresetWide.setOnClickListener { applyPreset(ScenePreset.WIDE) }
        binding.btnPresetMacro.setOnClickListener { applyPreset(ScenePreset.MACRO) }
        binding.btnPresetNight.setOnClickListener { applyPreset(ScenePreset.NIGHT) }
        binding.btnPresetTl.setOnClickListener { applyPreset(ScenePreset.TIMELAPSE) }

        binding.seekWb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val wb = if (progress == 0) 0 else 2800 + (progress - 1) * 100
                binding.tvWbLabel.text = if (wb == 0) "White balance: Auto" else "White balance: ${wb}K"
                if (fromUser) {
                    ispParams = ispParams.copy(wbK = wb)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                streamClient.sendIspParams(ispParams)
                updateExposureStrip()
            }
        })

        binding.seekEv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val evX10 = progress - 20
                binding.tvEvLabel.text = String.format(Locale.US, "Exposure compensation: %+.1f", evX10 / 10f)
                if (fromUser) {
                    ispParams = ispParams.copy(evX10 = evX10)
                    updateExposureStrip()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                streamClient.sendIspParams(ispParams)
                updateExposureStrip()
            }
        })

        binding.btnShutterLimit.setOnClickListener { showShutterPicker() }
        binding.btnIsoLimit.setOnClickListener { showIsoPicker() }

        val onEnhanceChanged = { _: View, _: Boolean ->
            enhanceFlags = EnhanceFlags(
                aquaColor = binding.switchAquaColor.isChecked,
                dehaze = binding.switchDehaze.isChecked,
                dnr3d = binding.switchDnr3d.isChecked,
                eis = binding.switchEis.isChecked,
                horizonLock = binding.switchEis.isChecked
            )
            streamClient.sendEnhanceFlags(enhanceFlags)
            updateExposureStrip()
        }
        binding.switchAquaColor.setOnCheckedChangeListener(onEnhanceChanged)
        binding.switchDehaze.setOnCheckedChangeListener(onEnhanceChanged)
        binding.switchDnr3d.setOnCheckedChangeListener(onEnhanceChanged)
        binding.switchEis.setOnCheckedChangeListener(onEnhanceChanged)

        binding.switchSimDive.setOnCheckedChangeListener { _, isChecked ->
            simDiveEnabled = isChecked
            if (isChecked && !diveHudEnabled) {
                binding.btnDiveHud.performClick()
            }
        }

        binding.btnModeCycle.setOnClickListener {
            if (streamClient.isRecording()) {
                Toast.makeText(this, "Stop recording first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val modes = CaptureMode.entries
            val next = modes[(modes.indexOf(captureMode) + 1) % modes.size]
            setCaptureMode(next)
        }

        binding.btnZoomToggle.setOnClickListener {
            val next = when {
                zoomScale < 1.4f -> 1.5f
                zoomScale < 1.9f -> 2.0f
                else -> 1.0f
            }
            applyZoom(next)
        }

        binding.btnShutter.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            v.animate().scaleX(0.88f).scaleY(0.88f).setDuration(70).withEndAction {
                v.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
            }.start()

            if (!streamClient.isRunning()) {
                Toast.makeText(this, "Connecting to camera preview…", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            when (captureMode) {
                CaptureMode.PHOTO -> takePhoto(silent = false)
                CaptureMode.BURST -> takeBurst()
                CaptureMode.TIMER -> startTimerShot()
                CaptureMode.VIDEO -> toggleRecording()
            }
        }

        binding.btnGallery.setOnClickListener {
            startActivity(Intent(this, GalleryActivity::class.java))
        }

        binding.btnSettings.setOnClickListener {
            binding.aiControlCard.visibility = View.GONE
            binding.quickSliderCard.visibility = View.GONE
            binding.settingsCard.visibility =
                if (binding.settingsCard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        binding.switchGrid.setOnCheckedChangeListener { _, isChecked ->
            binding.gridOverlay.mode = if (isChecked) GridOverlayView.Mode.GRID_CROSSHAIR else GridOverlayView.Mode.NONE
            prefs.edit().putBoolean("default_grid", isChecked).apply()
        }

        binding.switchHorizon.setOnCheckedChangeListener { _, isChecked ->
            horizonEnabled = isChecked
            binding.horizonView.visibility = if (isChecked) View.VISIBLE else View.GONE
            prefs.edit().putBoolean("default_horizon", isChecked).apply()
            updateSensorRegistration()
        }

        binding.switchFillScreen.setOnCheckedChangeListener { _, isChecked ->
            fillScreen = isChecked
            prefs.edit().putBoolean("default_fill", isChecked).apply()
            fitVideoSurface()
        }

        binding.videoContainer.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = event.getPointerId(0)
                    lastTouchX = event.x
                    lastTouchY = event.y
                    movedDuringTouch = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!scaleDetector.isInProgress && zoomScale > 1.01f) {
                        val idx = event.findPointerIndex(activePointerId)
                        if (idx >= 0) {
                            val x = event.getX(idx)
                            val y = event.getY(idx)
                            val dx = x - lastTouchX
                            val dy = y - lastTouchY
                            if (kotlin.math.abs(dx) > 3f || kotlin.math.abs(dy) > 3f) {
                                movedDuringTouch = true
                            }
                            applyPan(panX + dx, panY + dy)
                            lastTouchX = x
                            lastTouchY = y
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (!movedDuringTouch && !scaleDetector.isInProgress) {
                        onViewportTapped()
                    }
                }
            }
            true
        }

        setCaptureMode(CaptureMode.PHOTO)
        updateExposureStrip()
        refreshLatestThumb()

        binding.videoContainer.post { startStreaming() }
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveSystemBars()
        refreshLatestThumb()
        updateSensorRegistration()
    }

    override fun onPause() {
        super.onPause()
        sensorManager?.unregisterListener(this)
    }

    private fun updateSensorRegistration() {
        val sm = sensorManager ?: return
        sm.unregisterListener(this)
        if (horizonEnabled) {
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { acc ->
                sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_UI)
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !horizonEnabled) return
        val x = event.values[0]
        val y = event.values[1]
        val deg = Math.toDegrees(atan2(y.toDouble(), x.toDouble())).toFloat()
        binding.horizonView.rollDeg = deg
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun enableImmersiveSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun onViewportTapped() {
        if (binding.clipPanel.root.visibility == View.VISIBLE) {
            hideClipPanel()
            return
        }
        if (binding.settingsCard.visibility == View.VISIBLE ||
            binding.aiControlCard.visibility == View.VISIBLE ||
            binding.quickSliderCard.visibility == View.VISIBLE
        ) {
            binding.settingsCard.visibility = View.GONE
            binding.aiControlCard.visibility = View.GONE
            binding.quickSliderCard.visibility = View.GONE
            quickSliderMode = 0
            return
        }
        hudVisible = !hudVisible
        val vis = if (hudVisible) View.VISIBLE else View.GONE
        binding.hudBar.visibility = vis
        binding.rightDock.visibility = vis
        binding.exposureStrip.visibility = vis
    }

    private fun lockWaterLock() {
        waterLocked = true
        binding.settingsCard.visibility = View.GONE
        binding.aiControlCard.visibility = View.GONE
        binding.quickSliderCard.visibility = View.GONE
        binding.pbUnlockProgress.progress = 0
        binding.waterLockOverlay.visibility = View.VISIBLE
        Toast.makeText(this, "Touch lock enabled. Hold for 1.5 seconds to unlock.", Toast.LENGTH_SHORT).show()
    }

    private fun unlockWaterLock() {
        waterLocked = false
        uiHandler.removeCallbacks(unlockProgressRunnable)
        binding.pbUnlockProgress.progress = 0
        binding.waterLockOverlay.visibility = View.GONE
        binding.waterLockOverlay.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Toast.makeText(this, "Touch lock disabled", Toast.LENGTH_SHORT).show()
    }

    private fun toggleQuickSlider(mode: Int) {
        if (quickSliderMode == mode && binding.quickSliderCard.visibility == View.VISIBLE) {
            binding.quickSliderCard.visibility = View.GONE
            quickSliderMode = 0
            return
        }
        quickSliderMode = mode
        binding.settingsCard.visibility = View.GONE
        binding.aiControlCard.visibility = View.GONE
        binding.quickSliderCard.visibility = View.VISIBLE
        if (mode == 1) {
            binding.seekQuickParam.max = 53
            val p = if (ispParams.wbK == 0) 0 else ((ispParams.wbK - 2800) / 100 + 1).coerceIn(0, 53)
            binding.seekQuickParam.progress = p
            binding.tvQuickSliderTitle.text = if (ispParams.wbK == 0) "White balance: Auto" else "White balance: ${ispParams.wbK}K"
        } else {
            binding.seekQuickParam.max = 40
            binding.seekQuickParam.progress = (ispParams.evX10 + 20).coerceIn(0, 40)
            binding.tvQuickSliderTitle.text = String.format(Locale.US, "Exposure compensation: %+.1f", ispParams.evX10 / 10f)
        }
    }

    private fun updateExposureStrip() {
        binding.tvPillRes.text = if (videoHeight >= 2000) "4K" else "${videoHeight}p"
        binding.tvPillWb.text = if (ispParams.wbK == 0) "WB Auto" else "WB ${ispParams.wbK}K"
        binding.tvPillEv.text = String.format(Locale.US, "EV %+.1f", ispParams.evX10 / 10f)
        val denom = (1_000_000 / ispParams.shutterUs.coerceAtLeast(1000)).coerceAtLeast(1)
        binding.tvPillShutter.text = "S ≤1/${denom}"
        binding.tvPillIso.text = "ISO ≤${ispParams.isoMax}"
        val aquaOn = enhanceFlags.aquaColor
        binding.tvPillAqua.text = if (aquaOn) "Aqua ON" else "Aqua OFF"
        binding.tvPillAqua.setTextColor(
            Color.parseColor(if (aquaOn) "#30D158" else "#8B949E")
        )
    }

    private fun applyPreset(preset: ScenePreset) {
        ispParams = IspParams(preset.wbK, preset.evX10, preset.shutterUs, preset.isoMax)
        binding.seekWb.progress = if (preset.wbK == 0) 0 else ((preset.wbK - 2800) / 100 + 1).coerceIn(0, 53)
        binding.seekEv.progress = (preset.evX10 + 20).coerceIn(0, 40)
        binding.btnShutterLimit.text = "Shutter: 1/${(1_000_000 / preset.shutterUs)}s"
        binding.btnIsoLimit.text = "Max ISO: ${preset.isoMax}"
        streamClient.sendPreset(preset)
        streamClient.sendIspParams(ispParams)
        updateExposureStrip()
        Toast.makeText(this, "Preset: ${preset.label}", Toast.LENGTH_SHORT).show()
    }

    private fun showShutterPicker() {
        val labels = arrayOf("1/30s (Low light)", "1/60s (Standard)", "1/120s (Action)", "1/250s (Fast)", "1/500s (Freeze motion)")
        val vals = intArrayOf(33333, 16667, 8333, 4000, 2000)
        AlertDialog.Builder(this)
            .setTitle("Choose a shutter limit")
            .setItems(labels) { _, w ->
                ispParams = ispParams.copy(shutterUs = vals[w])
                binding.btnShutterLimit.text = "Shutter: ${labels[w].substringBefore(" ")}"
                streamClient.sendIspParams(ispParams)
                updateExposureStrip()
            }
            .show()
    }

    private fun showIsoPicker() {
        val vals = intArrayOf(400, 800, 1600, 3200, 6400)
        val labels = vals.map { "ISO $it" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose an ISO limit")
            .setItems(labels) { _, w ->
                ispParams = ispParams.copy(isoMax = vals[w])
                binding.btnIsoLimit.text = "Max ISO: ${vals[w]}"
                streamClient.sendIspParams(ispParams)
                updateExposureStrip()
            }
            .show()
    }

    private fun clipFilterButtonPairs(): List<Pair<MaterialButton, String>> = listOf(
        binding.btnClipFilterAll to "all",
        binding.btnClipFilterUnderwater to "underwater",
        binding.btnClipFilterDaily to "daily"
    )

    private fun selectAiModel(model: String) {
        if (!streamClient.isRunning() || modelSelectionPending || aiPowerPending || model !in modelInventory) return
        modelSelectionPending = true
        val generation = connectionGeneration
        streamClient.setAiModel(model) { reply ->
            if (generation != connectionGeneration) return@setAiModel
            modelSelectionPending = false
            if (reply != "OK AI MODEL $model") {
                Toast.makeText(this, "The camera could not select this model.", Toast.LENGTH_SHORT).show()
                return@setAiModel
            }
            aiModel = model
            binding.aiOverlay.clear()
            updateAiUiState()
            if (!aiEnabled && streamClient.supportsAi("power")) requestAiPower(true, aiPowerMode)
            if (modelInventory[model]?.task == "open_vocab_search") {
                syncClipFilterFromBoard()
                // The camera only knows whether it can report regions once the model is loaded.
                clipController.onConnected(aiModel == clipEmbeddingModel)
            }
        }
    }

    private fun setModelInventory(inventory: Map<String, DeviceModel>) {
        modelInventory = inventory
        if (aiModel !in inventory) aiModel = inventory.keys.firstOrNull().orEmpty()
        updateAiUiState()
    }

    // ---------------------------------------------------------------- Scene search (open-vocabulary search)

    private fun showClipPanel() {
        binding.aiControlCard.visibility = View.GONE
        binding.settingsCard.visibility = View.GONE
        binding.quickSliderCard.visibility = View.GONE
        quickSliderMode = 0
        val panel = binding.clipPanel.root
        if (panel.visibility == View.VISIBLE) return
        clipPanel.onShown()
        panel.animate().cancel()
        panel.alpha = 0f
        panel.translationX = 36f * resources.displayMetrics.density
        panel.visibility = View.VISIBLE
        panel.animate().alpha(1f).translationX(0f).setDuration(180L)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    private fun hideClipPanel() {
        val panel = binding.clipPanel.root
        if (panel.visibility != View.VISIBLE) return
        clipPanel.onHidden()
        panel.animate().cancel()
        panel.animate().alpha(0f).translationX(36f * resources.displayMetrics.density).setDuration(140L)
            .withEndAction { panel.visibility = View.GONE }.start()
    }

    /** Brings the AI card, the editor and the overlay in line with the search settings. */
    private fun refreshClipUi() {
        val store = clipController.store
        val state = clipController.syncState
        val unsupported = state == ClipSearchController.SyncState.UNSUPPORTED
        val bank = store.useBuiltInBank || unsupported

        binding.aiOverlay.clipRenderer.showRegions = store.showRegions && clipController.cameraHasRegions
        binding.aiOverlay.clipRenderer.activeCount = if (bank) 0 else store.prompts.size
        binding.aiOverlay.clipRenderer.useBuiltInBank = bank
        binding.aiOverlay.invalidate()

        binding.clipBankFilters.visibility = if (bank) View.VISIBLE else View.GONE
        binding.tvClipPromptHint.visibility = if (bank) View.VISIBLE else View.GONE
        binding.tvClipPromptHint.text = if (unsupported) "Custom terms are unavailable on this camera." else "Using the camera vocabulary"
        val termCount = store.prompts.size
        val names = store.prompts.take(4).joinToString(", ") { it.label }
        binding.tvClipSummary.text = when {
            bank -> "Camera vocabulary"
            termCount == 0 -> "No search terms yet"
            else -> resources.getQuantityString(
                R.plurals.searching_terms, termCount, termCount, if (termCount > 4) "$names…" else names
            )
        }
        if (::clipPanel.isInitialized) clipPanel.render()
    }

    private fun selectClipFilter(filter: String) {
        if (!streamClient.supportsAi("clip_presets")) return
        clipFilter = filter
        updateAiUiState()
        if (streamClient.isRunning()) {
            streamClient.setClipFilter(filter)
        }
    }

    private fun syncClipFilterFromBoard() {
        if (!streamClient.supportsAi("clip_presets")) return
        streamClient.queryClipPrompts { raw ->
            if (raw.isNullOrEmpty() || !raw.startsWith("{")) return@queryClipPrompts
            try {
                val f = JSONObject(raw).optString("filter", "all").trim().lowercase(Locale.US)
                val normalized = if (f.isEmpty()) "all" else f
                if (normalized != clipFilter) {
                    clipFilter = normalized
                    updateAiUiState()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun selectAiPowerMode(mode: String) {
        requestAiPower(true, mode)
    }

    private fun requestAiPower(enabled: Boolean, mode: String) {
        if (!streamClient.isRunning() || aiPowerPending || !streamClient.supportsAi("power")) return
        aiPowerPending = true
        updateAiUiState()
        val generation = connectionGeneration
        streamClient.setEdgeAi(enabled, mode) { reply ->
            if (generation != connectionGeneration) return@setEdgeAi
            aiPowerPending = false
            if (reply?.startsWith("OK ") == true) {
                aiEnabled = enabled
                aiPowerMode = mode
                if (!enabled) binding.aiOverlay.clear()
            } else {
                Toast.makeText(this, "Camera AI command failed.", Toast.LENGTH_SHORT).show()
            }
            updateAiUiState()
        }
    }

    private fun setAndSaveFlipMode(mode: Int) {
        aiFlipMode = mode
        getSharedPreferences("licheecam_prefs", MODE_PRIVATE)
            .edit().putInt("ai_flip_mode", mode).apply()
        applyAiFlipMode(mode)
        updateAiUiState()
    }

    private fun applyAiFlipMode(mode: Int) {
        binding.aiOverlay.mirrorX = (mode == 1 || mode == 3)
        binding.aiOverlay.flipY = (mode == 2 || mode == 3)
    }

    private fun updateAiUiState() {
        lastAiHudUpdateMs = null
        val hasAi = modelInventory.isNotEmpty()
        binding.btnAiMode.isEnabled = hasAi || streamClient.hasModelCatalog()
        binding.btnModelCatalog.visibility = if (streamClient.hasModelCatalog()) View.VISIBLE else View.GONE
        val canPower = hasAi && streamClient.supportsAi("power") && !aiPowerPending
        binding.switchAiMaster.isEnabled = canPower
        binding.btnChooseAiModel.isEnabled = hasAi && streamClient.supportsAi("select") && !aiPowerPending
        binding.btnChooseAiModel.text = modelInventory[aiModel]?.description ?: "Choose model"
        val hasThreshold = hasAi && streamClient.supportsAi("threshold")
        binding.seekAiConf.visibility = if (hasThreshold) View.VISIBLE else View.GONE
        binding.tvAiConfLabel.visibility = binding.seekAiConf.visibility
        val hasModes = hasAi && streamClient.supportsAi("mode")
        binding.layoutAiPerformance.visibility = if (hasModes) View.VISIBLE else View.GONE
        binding.tvAiPerformance.visibility = binding.layoutAiPerformance.visibility
        binding.btnAiSpeedFast.isEnabled = canPower && hasModes
        binding.btnAiSpeedEco.isEnabled = binding.btnAiSpeedFast.isEnabled
        updatingAiSwitch = true
        binding.switchAiMaster.isChecked = aiEnabled
        updatingAiSwitch = false

        val activeBg = ColorStateList.valueOf(Color.parseColor("#2F81F7"))
        val inactiveBg = ColorStateList.valueOf(Color.parseColor("#1A212E"))

        val isClip = modelInventory[aiModel]?.task == "open_vocab_search"
        binding.clipFilterSection.visibility = if (isClip) View.VISIBLE else View.GONE
        val canUseClipPresets = streamClient.supportsAi("clip_presets")
        for ((btn, f) in clipFilterButtonPairs()) {
            btn.isEnabled = canUseClipPresets
            val selected = (clipFilter == f)
            btn.backgroundTintList = if (selected) activeBg else inactiveBg
            btn.setTextColor(if (selected) Color.WHITE else Color.parseColor("#8B949E"))
        }

        val fastSel = (aiPowerMode == "ai")
        binding.btnAiSpeedFast.backgroundTintList = if (fastSel) activeBg else inactiveBg
        binding.btnAiSpeedFast.setTextColor(if (fastSel) Color.WHITE else Color.parseColor("#8B949E"))
        binding.btnAiSpeedEco.backgroundTintList = if (!fastSel) activeBg else inactiveBg
        binding.btnAiSpeedEco.setTextColor(if (!fastSel) Color.WHITE else Color.parseColor("#8B949E"))

        val flipBtns = listOf(binding.btnFlipNone, binding.btnFlipX, binding.btnFlipY, binding.btnFlipXY)
        flipBtns.forEachIndexed { idx, btn ->
            val sel = (aiFlipMode == idx)
            btn.backgroundTintList = if (sel) activeBg else inactiveBg
            btn.setTextColor(if (sel) Color.WHITE else Color.parseColor("#8B949E"))
        }

        val modelName = modelInventory[aiModel]?.description ?: aiModel
        val speedName = if (fastSel) "Performance" else "Eco"

        if (aiEnabled) {
            binding.tvAiPanelStatus.text = if (hasModes) "Active · $modelName · $speedName" else "Active · $modelName"
            binding.tvAiPanelStatus.setTextColor(Color.parseColor("#30D158"))
            val shortModel = modelInventory[aiModel]?.label ?: aiModel
            binding.btnAiMode.text = "AI: $shortModel"
            binding.btnAiMode.setTextColor(Color.parseColor("#30D158"))
        } else {
            binding.tvAiPanelStatus.text = "Off · $modelName"
            binding.tvAiPanelStatus.setTextColor(Color.parseColor("#8B949E"))
            binding.btnAiMode.text = "AI: Off"
            binding.btnAiMode.setTextColor(Color.parseColor("#8B949E"))
        }
    }

    private fun syncBoardAiConfig(generation: Int) {
        streamClient.getBoardConfig { raw ->
            if (generation != connectionGeneration) return@getBoardConfig
            if (raw.isNullOrEmpty() || !raw.startsWith("{")) return@getBoardConfig
            try {
                val obj = JSONObject(raw)
                aiEnabled = obj.optInt("ai_enabled", 0) == 1
                val m = obj.optString("model", aiModel)
                if (m.isNotEmpty()) aiModel = m
                val mode = obj.optString("mode", aiPowerMode)
                if (mode == "ai" || mode == "eco") aiPowerMode = mode
                val conf = obj.optDouble("conf", aiConfPercent / 100.0)
                aiConfPercent = (conf * 100.0).toInt().coerceIn(15, 85)
                binding.seekAiConf.progress = (aiConfPercent - 15).coerceIn(0, 70)
                binding.tvAiConfLabel.text = "AI confidence: ${aiConfPercent}%"
                val ispPreset = obj.optString("isp_preset", "normal")
                val aqua = (ispPreset == "aqua")
                if (enhanceFlags.aquaColor != aqua) {
                    enhanceFlags = enhanceFlags.copy(aquaColor = aqua)
                    binding.switchAquaColor.isChecked = aqua
                }
                if (!aiEnabled) binding.aiOverlay.clear()
                updateAiUiState()
                updateExposureStrip()
                if (modelInventory[aiModel]?.task == "open_vocab_search") syncClipFilterFromBoard()
            } catch (_: Exception) {
            }
        }
        streamClient.queryCapabilities { caps, legacyReply ->
            if (generation != connectionGeneration) return@queryCapabilities
            if (caps != null) {
                streamClient.useCapabilities(caps)
                applyDeviceControls(caps)
                HardwareProfiles.fromCapabilities(caps)?.let { applyBitrateProfile(it) }
                setModelInventory(caps.models)
                val entries = resources.getQuantityString(R.plurals.camera_model_entries, caps.models.size, caps.models.size)
                val deviceInfo = listOf(caps.soc, caps.runtime.uppercase(), "Radian 1.${caps.minor}")
                    .filter { it.isNotBlank() }.joinToString(" · ")
                binding.tvRadianCapabilities.text = "$deviceInfo\n${caps.preview} · $entries"
                binding.tvRadianCapabilities.visibility = View.VISIBLE
                clipEmbeddingModel = caps.clipEmbeddingModel
                clipController.onConnected(aiModel == clipEmbeddingModel)
            } else {
                streamClient.queryAiModels { models, current ->
                    if (generation != connectionGeneration) return@queryAiModels
                    if (current != null && models?.contains(current) == true) aiModel = current
                    setModelInventory(models.orEmpty().associateWith(DeviceModel::legacy))
                    clipEmbeddingModel = "clip".takeIf { legacyReply && models?.contains(it) == true }
                    clipController.onConnected(aiModel == clipEmbeddingModel)
                }
            }
        }
    }

    private fun applyZoom(scale: Float) {
        zoomScale = scale
        binding.surfaceView.scaleX = zoomScale
        binding.surfaceView.scaleY = zoomScale
        binding.aiOverlay.scaleX = zoomScale
        binding.aiOverlay.scaleY = zoomScale
        if (zoomScale <= 1.01f) {
            applyPan(0f, 0f)
        } else {
            applyPan(panX, panY)
        }
        binding.btnZoomToggle.text = String.format(Locale.US, "%.1fx", zoomScale)
    }

    private fun applyPan(x: Float, y: Float) {
        val maxDx = ((zoomScale - 1f) * binding.surfaceView.width / 2f).coerceAtLeast(0f)
        val maxDy = ((zoomScale - 1f) * binding.surfaceView.height / 2f).coerceAtLeast(0f)
        panX = x.coerceIn(-maxDx, maxDx)
        panY = y.coerceIn(-maxDy, maxDy)
        binding.surfaceView.translationX = panX
        binding.surfaceView.translationY = panY
        binding.aiOverlay.translationX = panX
        binding.aiOverlay.translationY = panY
    }

    private fun applyBitrateProfile(profile: HardwareProfile) {
        val buttons = listOf(binding.btnBitrateLow, binding.btnBitrateMed, binding.btnBitrateHigh)
        for ((button, bitrate) in buttons.zip(profile.bitrateTiersKbps.toList())) {
            button.text = "${bitrate}k"
            button.setOnClickListener { changeBitrate(bitrate) }
        }
    }

    private fun applyDeviceControls(caps: DeviceCapabilities?) {
        val groups = mapOf(
            "bitrate" to listOf(binding.btnBitrateLow, binding.btnBitrateMed, binding.btnBitrateHigh),
            "isp" to listOf(binding.tvPillWb, binding.tvPillEv, binding.tvPillShutter, binding.tvPillIso,
                binding.seekWb, binding.seekEv, binding.btnShutterLimit, binding.btnIsoLimit),
            "scene_preset" to listOf(binding.btnPresetWide, binding.btnPresetMacro, binding.btnPresetNight,
                binding.btnPresetTl),
            "enhance" to listOf(binding.tvPillAqua, binding.switchAquaColor, binding.switchDehaze,
                binding.switchDnr3d, binding.switchEis)
        )
        for ((control, views) in groups) {
            views.forEach { it.isEnabled = caps?.supports(control) != false }
        }
    }

    private fun changeBitrate(kbps: Int) {
        if (!streamClient.isRunning()) {
            Toast.makeText(this, "Start video before changing bitrate.", Toast.LENGTH_SHORT).show()
            return
        }
        streamClient.setBitrate(kbps)
        Toast.makeText(this, "Camera bitrate: $kbps kbps", Toast.LENGTH_SHORT).show()
    }

    private fun setCaptureMode(mode: CaptureMode) {
        if (streamClient.isRecording()) return
        captureMode = mode
        binding.btnModeCycle.text = when (mode) {
            CaptureMode.PHOTO -> "📷 Photo"
            CaptureMode.BURST -> "⚡ Burst"
            CaptureMode.TIMER -> "⏱ 3s timer"
            CaptureMode.VIDEO -> "🎬 Video"
        }
        binding.btnModeCycle.setTextColor(
            when (mode) {
                CaptureMode.PHOTO -> Color.WHITE
                CaptureMode.BURST -> Color.parseColor("#00B4D8")
                CaptureMode.TIMER -> Color.parseColor("#FF9F0A")
                CaptureMode.VIDEO -> Color.parseColor("#FF3B30")
            }
        )
        binding.shutterInner.setBackgroundResource(
            if (mode == CaptureMode.VIDEO) R.drawable.bg_shutter_rec_idle else R.drawable.bg_shutter_photo
        )
    }

    private fun refreshLatestThumb() {
        val latest = MediaStoreHelper.listMediaFiles(this).firstOrNull()
        if (latest == null) {
            binding.ivLatestThumb.setImageDrawable(null)
            binding.tvGalleryEmpty.visibility = View.VISIBLE
            return
        }
        binding.tvGalleryEmpty.visibility = View.GONE
        val isVideo = latest.name.endsWith(".mp4", ignoreCase = true)
        Thread {
            val bmp = try {
                if (isVideo) {
                    val mmr = MediaMetadataRetriever()
                    mmr.setDataSource(latest.absolutePath)
                    val f = mmr.getFrameAtTime(0)
                    mmr.release()
                    f
                } else {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                    BitmapFactory.decodeFile(latest.absolutePath, opts)
                }
            } catch (_: Exception) {
                null
            }
            if (bmp != null) {
                runOnUiThread { binding.ivLatestThumb.setImageBitmap(bmp) }
            }
        }.start()
    }

    private fun fitVideoSurface() {
        val cw = binding.videoContainer.width
        val ch = binding.videoContainer.height
        if (cw <= 0 || ch <= 0 || videoWidth <= 0 || videoHeight <= 0) return

        val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()
        val containerRatio = cw.toFloat() / ch.toFloat()

        val targetW: Int
        val targetH: Int
        if (fillScreen) {
            if (containerRatio > videoRatio) {
                targetW = cw
                targetH = (cw / videoRatio).toInt()
            } else {
                targetH = ch
                targetW = (ch * videoRatio).toInt()
            }
        } else {
            if (containerRatio > videoRatio) {
                targetH = ch
                targetW = (ch * videoRatio).toInt()
            } else {
                targetW = cw
                targetH = (cw / videoRatio).toInt()
            }
        }

        val lp = binding.surfaceView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            binding.surfaceView.layoutParams = lp
            binding.aiOverlay.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
            binding.gridOverlay.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
            binding.horizonView.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
        }
    }

    private fun triggerShutterFlash() {
        binding.flashOverlay.alpha = 0.75f
        binding.flashOverlay.animate().alpha(0f).setDuration(140).start()
    }

    private fun startTimerShot() {
        if (timerRunning) return
        timerRunning = true
        binding.tvCountdown.visibility = View.VISIBLE
        binding.tvCountdown.text = "3"
        uiHandler.postDelayed({
            if (streamClient.isRunning()) binding.tvCountdown.text = "2"
        }, 1000L)
        uiHandler.postDelayed({
            if (streamClient.isRunning()) binding.tvCountdown.text = "1"
        }, 2000L)
        uiHandler.postDelayed({
            binding.tvCountdown.visibility = View.GONE
            timerRunning = false
            if (streamClient.isRunning()) takePhoto(silent = false)
        }, 3000L)
    }

    private fun takeBurst() {
        Toast.makeText(this, "Capturing 3 photos…", Toast.LENGTH_SHORT).show()
        takePhoto(silent = true)
        uiHandler.postDelayed({ takePhoto(silent = true) }, 220L)
        uiHandler.postDelayed({ takePhoto(silent = false) }, 440L)
    }

    private fun takePhoto(silent: Boolean = false) {
        if (!streamClient.isRunning() || !binding.surfaceView.holder.surface.isValid) return
        triggerShutterFlash()
        val w = videoWidth.coerceAtLeast(1)
        val h = videoHeight.coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val applyWatermark = getSharedPreferences("licheecam_prefs", MODE_PRIVATE)
            .getBoolean("default_watermark", true)
        val applyAqua = applyWatermark && enhanceFlags.aquaColor
        val applySplit = applyWatermark && splitEnabled
        val splitRatio = binding.splitCompareView.splitRatio
        val drawHud = applyWatermark && diveHudEnabled && binding.diveHudView.width > 0 && binding.diveHudView.height > 0
        val hudBmp = if (drawHud) {
            Bitmap.createBitmap(binding.diveHudView.width, binding.diveHudView.height, Bitmap.Config.ARGB_8888).also {
                val hc = Canvas(it)
                binding.diveHudView.draw(hc)
            }
        } else null

        PixelCopy.request(binding.surfaceView, bmp, { result ->
            if (result == PixelCopy.SUCCESS) {
                val file = MediaStoreHelper.newPhotoFile(this)
                Thread {
                    try {
                        if (applyAqua || applySplit || hudBmp != null) {
                            val c = Canvas(bmp)
                            if (applyAqua || applySplit) {
                                val copy = bmp.copy(Bitmap.Config.ARGB_8888, false)
                                val cm = ColorMatrix(
                                    floatArrayOf(
                                        1.22f, 0f, 0f, 0f, 12f,
                                        0f, 1.02f, 0f, 0f, 0f,
                                        0f, 0f, 0.90f, 0f, -6f,
                                        0f, 0f, 0f, 1f, 0f
                                    )
                                )
                                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                    colorFilter = ColorMatrixColorFilter(cm)
                                }
                                c.save()
                                if (applySplit) {
                                    c.clipRect(w * splitRatio, 0f, w.toFloat(), h.toFloat())
                                }
                                c.drawBitmap(copy, 0f, 0f, p)
                                c.restore()
                                copy.recycle()
                            }
                            if (hudBmp != null) {
                                val targetW = (w * 0.30f).coerceAtMost(hudBmp.width.toFloat())
                                val targetH = targetW * hudBmp.height / hudBmp.width.toFloat()
                                val dst = android.graphics.RectF(24f, h - targetH - 24f, 24f + targetW, h - 24f)
                                c.drawBitmap(hudBmp, null, dst, null)
                                hudBmp.recycle()
                            }
                        }
                        FileOutputStream(file).use { out ->
                            bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                        }
                        runOnUiThread {
                            if (!silent) {
                                Toast.makeText(this, "Photo saved", Toast.LENGTH_SHORT).show()
                            }
                            refreshLatestThumb()
                        }
                    } catch (e: Exception) {
                        hudBmp?.recycle()
                        runOnUiThread {
                            Toast.makeText(this, "Could not save: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    } finally {
                        bmp.recycle()
                    }
                }.start()
            } else {
                bmp.recycle()
                hudBmp?.recycle()
                if (!silent) Toast.makeText(this, "Capture failed ($result)", Toast.LENGTH_SHORT).show()
            }
        }, uiHandler)
    }

    private fun toggleRecording() {
        if (!streamClient.isRunning()) return
        if (streamClient.isRecording()) {
            stopRecordingUi()
        } else {
            val file = MediaStoreHelper.newVideoFile(this)
            streamClient.startRecording(file)
            recStartMs = System.currentTimeMillis()
            binding.tvRecBadge.visibility = View.VISIBLE
            binding.tvRecBadge.text = "● REC 00:00"
            val pulse = AlphaAnimation(1.0f, 0.35f).apply {
                duration = 650
                repeatMode = Animation.REVERSE
                repeatCount = Animation.INFINITE
            }
            binding.tvRecBadge.startAnimation(pulse)
            binding.shutterInner.setBackgroundResource(R.drawable.bg_shutter_rec_active)
            uiHandler.post(recTimerRunnable)
        }
    }

    private fun stopRecordingUi() {
        uiHandler.removeCallbacks(recTimerRunnable)
        binding.tvRecBadge.clearAnimation()
        binding.tvRecBadge.visibility = View.GONE
        binding.shutterInner.setBackgroundResource(
            if (captureMode == CaptureMode.VIDEO) R.drawable.bg_shutter_rec_idle else R.drawable.bg_shutter_photo
        )
        val saved = streamClient.stopRecording()
        if (saved != null && saved.exists()) {
            Toast.makeText(this, "Recording saved: ${saved.name}", Toast.LENGTH_SHORT).show()
            refreshLatestThumb()
        }
    }

    private fun startStreaming() {
        ++connectionGeneration
        modelSelectionPending = false
        binding.tvRadianCapabilities.visibility = View.GONE
        applyDeviceControls(null)
        clipEmbeddingModel = null
        setModelInventory(emptyMap())
        val prefs = getSharedPreferences("licheecam_prefs", MODE_PRIVATE)
        val profile = HardwareProfiles.byId(prefs.getString("hardware_id", null))
        val ip = binding.etBoardIp.text.toString().trim().ifEmpty { profile.defaultIp }
        prefs
            .edit()
            .putString("board_ip", ip)
            .apply()

        binding.settingsCard.visibility = View.GONE
        binding.aiControlCard.visibility = View.GONE
        fitVideoSurface()
        binding.surfaceView.keepScreenOn = true
        binding.tvPlaceholder.visibility = View.GONE
        binding.etBoardIp.isEnabled = false

        streamClient.start(ip)
    }

    private fun stopStreaming() {
        ++connectionGeneration
        modelSelectionPending = false
        if (streamClient.isRecording()) {
            stopRecordingUi()
        }
        streamClient.stop()
        binding.aiOverlay.clear()
        clipController.onDisconnected()
        binding.surfaceView.keepScreenOn = false
        binding.tvPlaceholder.visibility = View.VISIBLE
        binding.etBoardIp.isEnabled = true
    }

    private var previousStreamState = OpenDiveStreamClient.State.IDLE

    override fun onStatsUpdated(stats: OpenDiveStreamClient.Stats) {
        binding.tvStatus.text = stats.message
        if (stats.state == OpenDiveStreamClient.State.PLAYING) {
            binding.tvPlaceholder.visibility = View.GONE
            if (previousStreamState != stats.state && streamClient.isRunning()) {
                modelSelectionPending = false
                aiPowerPending = false
                syncBoardAiConfig(++connectionGeneration)
            }
        } else if (previousStreamState == OpenDiveStreamClient.State.PLAYING) {
            binding.aiOverlay.clear()
        }
        previousStreamState = stats.state
        binding.tvMetrics.text = String.format(
            Locale.US,
            "%dx%d · %.1f fps · %.1f Mbps\nLost %d · Queue drops %d",
            videoWidth,
            videoHeight,
            stats.fps,
            stats.bitrateKbps / 1000f,
            stats.lostPackets,
            stats.previewDrops
        )

        val dotRes = when (stats.state) {
            OpenDiveStreamClient.State.PLAYING -> android.R.drawable.presence_online
            OpenDiveStreamClient.State.CONNECTING -> android.R.drawable.presence_away
            OpenDiveStreamClient.State.ERROR -> android.R.drawable.presence_busy
            OpenDiveStreamClient.State.IDLE -> android.R.drawable.presence_offline
        }
        binding.statusDot.setImageResource(dotRes)
        binding.signalBars.level = when (stats.state) {
            OpenDiveStreamClient.State.PLAYING -> when {
                stats.fps >= 24f && stats.lostPackets == 0L -> 4
                stats.fps >= 18f -> 3
                stats.fps >= 10f -> 2
                else -> 1
            }
            OpenDiveStreamClient.State.CONNECTING -> 1
            else -> 0
        }
    }

    override fun onAiDetections(result: AiFrameResult) {
        if (!aiEnabled) {
            binding.aiOverlay.clear()
            return
        }
        if (result.model != aiModel) return
        binding.aiOverlay.updateDetections(result)
        val now = SystemClock.uptimeMillis()
        val lastUpdate = lastAiHudUpdateMs
        if (lastUpdate != null && now - lastUpdate < 250) return
        lastAiHudUpdateMs = now
        val shortModel = result.modelLabel
        val label = String.format(
            Locale.US,
            "AI:%s %.0fms",
            shortModel,
            result.inferMs
        )
        if (binding.btnAiMode.text != label) binding.btnAiMode.text = label
    }

    override fun onVideoSizeChanged(width: Int, height: Int) {
        if (width > 0 && height > 0 && (width != videoWidth || height != videoHeight)) {
            videoWidth = width
            videoHeight = height
            fitVideoSurface()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        binding.videoContainer.post { fitVideoSurface() }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        streamClient.setSurface(holder.surface)
        fitVideoSurface()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        streamClient.setSurface(holder.surface)
        fitVideoSurface()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        streamClient.setSurface(null)
    }

    override fun onStop() {
        super.onStop()
        if (streamClient.isRunning()) {
            stopStreaming()
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(recTimerRunnable)
        uiHandler.removeCallbacks(telemRunnable)
        uiHandler.removeCallbacks(histogramRunnable)
        uiHandler.removeCallbacks(unlockProgressRunnable)
        uiHandler.removeCallbacksAndMessages(null)
        clipController.release()
        streamClient.stop()
        super.onDestroy()
    }
}

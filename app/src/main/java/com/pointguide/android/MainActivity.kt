package com.pointguide.android

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : Activity(), FrameSink, QuanlanStimulatorClient.Listener {
    private lateinit var sourceSpinner: Spinner
    private lateinit var presetSpinner: Spinner
    private lateinit var classSpinner: Spinner
    private lateinit var btnStart: Button
    private lateinit var btnRoi: Button
    private lateinit var btnClear: Button
    private lateinit var btnDiag: Button
    private lateinit var btnHand: Button
    private lateinit var btnFullscreen: Button
    private lateinit var btnStim: Button
    private lateinit var btnImport: Button
    private lateinit var btnGlassesMode: Button
    private lateinit var btnLead: Button
    private lateinit var topControls: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var stimStatusText: TextView
    private lateinit var guideHeader: TextView
    private lateinit var previewView: OverlayPreviewView
    private lateinit var phospheneView: PhospheneOutputView

    private lateinit var uvcSource: UvcCameraSource
    private lateinit var phoneSource: PhoneCameraSource
    private lateinit var eyeSource: EyeCameraSource
    private lateinit var stimulatorClient: QuanlanStimulatorClient
    private lateinit var displayManager: DisplayManager
    private lateinit var config: GuideConfig
    private lateinit var renderer: PhospheneRenderer
    private lateinit var controller: GuidePipelineController

    private var presentation: PhosphenePresentation? = null
    private var running = false
    private var fullscreen = false
    private var useGlassesCamera = true
    private var handGuidance = true
    private var stimEnabled = false
    private var glassesPresentationMode = false
    private var stimSummary = "刺激器未启动"
    private var glassesDisplayName: String? = null
    private var activeBitmap: android.graphics.Bitmap? = null
    private var handLeadOffset = 0.04
    private var activePresetKey = ""
    private var importedConfig: GuideConfig? = null
    private lateinit var presetEntries: MutableList<Pair<String, String>>
    private lateinit var presetAdapter: ArrayAdapter<String>
    private lateinit var targetAdapter: ArrayAdapter<String>
    private var spinnerDetections: List<Detection> = emptyList()
    private var lastTargetSpinnerItems: List<String> = emptyList()
    private var targetSpinnerHasClearItem = false
    private var updatingTargetSpinner = false

    private val leadOffsetSteps = listOf(0.0, 0.02, 0.04, 0.06, 0.08, 0.10)

    private val presetFiles = listOf(
        "16 点 (8×2)" to "epilepsy_16_8x2.json",
        "50 点" to "simulation_50.json",
        "36 点" to "simulation.json",
    )

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && !running && hasAnyGlassesCamera()) {
                statusText.text = "检测到眼镜/USB摄像头接入，点击“开始”即可采集"
            } else if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED && useGlassesCamera && running) {
                val detached = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                val eye = eyeSource.deviceName
                if ((eye != null && detached?.deviceName == eye) || !hasAnyGlassesCamera()) {
                    stopCapture("眼镜/USB摄像头已断开")
                }
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = syncPresentationDisplay()
        override fun onDisplayRemoved(displayId: Int) = syncPresentationDisplay()
        override fun onDisplayChanged(displayId: Int) = syncPresentationDisplay()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        if (Build.VERSION.SDK_INT >= 30) {
            findViewById<View>(R.id.root_layout).setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left + 12, bars.top + 8, bars.right + 12, bars.bottom + 8)
                insets
            }
        }

        sourceSpinner = findViewById(R.id.source_spinner)
        presetSpinner = findViewById(R.id.preset_spinner)
        classSpinner = findViewById(R.id.class_spinner)
        btnStart = findViewById(R.id.btn_start)
        btnRoi = findViewById(R.id.btn_roi)
        btnClear = findViewById(R.id.btn_clear)
        btnDiag = findViewById(R.id.btn_diag)
        btnHand = findViewById(R.id.btn_hand)
        btnFullscreen = findViewById(R.id.btn_fullscreen)
        btnStim = findViewById(R.id.btn_stim)
        btnImport = findViewById(R.id.btn_import)
        btnGlassesMode = findViewById(R.id.btn_glasses_mode)
        btnLead = findViewById(R.id.btn_lead)
        topControls = findViewById(R.id.top_controls)
        statusText = findViewById(R.id.status_text)
        stimStatusText = findViewById(R.id.stim_status_text)
        guideHeader = findViewById(R.id.guide_header)
        previewView = findViewById(R.id.preview_view)
        phospheneView = findViewById(R.id.phosphene_view)

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        handLeadOffset = prefs.getFloat(KEY_HAND_LEAD_OFFSET, 0.04f).toDouble().coerceIn(0.0, 0.15)
        importedConfig = loadPersistedImportedConfig()
        val savedPresetKey = prefs.getString(KEY_SELECTED_PRESET, null)

        val initOk = NativeEngine.nativeInit(assets, useVulkan = false)
        val initialPair = resolveInitialConfig(savedPresetKey)
        activePresetKey = initialPair.first
        config = initialPair.second.copy(handGuidance = handGuidance)
        renderer = PhospheneRenderer(config)
        phospheneView.bind(config, renderer)
        controller = GuidePipelineController(this, config, ::renderSnapshot).also {
            it.setHandLeadOffset(handLeadOffset)
        }

        uvcSource = UvcCameraSource(this, this)
        phoneSource = PhoneCameraSource(this, this)
        eyeSource = EyeCameraSource(this, this, ::clearCaptureOutput)
        stimulatorClient = QuanlanStimulatorClient(this)
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))

        setupSpinners()
        setupButtons()
        updateHandButtonUi()
        updateLeadButtonUi()
        updateStimButtonUi()
        updateGlassesModeUi()
        syncPresentationDisplay()

        ContextCompat.registerReceiver(
            this,
            usbReceiver,
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        val hasGlassesCam = hasAnyGlassesCamera()
        statusText.text = if (!initOk) {
            "NCNN 模型加载失败！"
        } else if (hasGlassesCam) {
            "模型就绪 · 已识别眼镜摄像头（点击“开始”）"
        } else {
            "模型就绪 · 未检测到眼镜摄像头，可切换“手机后置”测试"
        }
    }

    private fun hasAnyGlassesCamera(): Boolean {
        if (uvcSource.findVideoDevices().isNotEmpty()) return true
        val mgr = getSystemService(CameraManager::class.java)
        return PhoneCameraSource.findExternalCameraId(mgr) != null
    }

    private fun loadAssetConfig(assetName: String): GuideConfig {
        val text = assets.open(assetName).bufferedReader().use { it.readText() }
        return ConfigLoader.parse(text)
    }

    private fun importedConfigFile(): File = File(filesDir, IMPORTED_CONFIG_FILE)

    private fun loadPersistedImportedConfig(): GuideConfig? {
        val file = importedConfigFile()
        if (!file.isFile) return null
        return runCatching { ConfigLoader.parseAny(file.readText()) }.getOrNull()
    }

    private fun resolveInitialConfig(savedKey: String?): Pair<String, GuideConfig> {
        if (savedKey == PRESET_KEY_IMPORTED) {
            importedConfig?.let { return PRESET_KEY_IMPORTED to it }
        }
        val matched = presetFiles.firstOrNull { it.second == savedKey } ?: presetFiles[0]
        return matched.second to loadAssetConfig(matched.second)
    }

    private fun rebuildPresetEntries() {
        presetEntries = presetFiles.toMutableList()
        importedConfig?.let { cfg ->
            val label = "导入: ${cfg.name.ifBlank { "自定义" }}"
            presetEntries.add(label to PRESET_KEY_IMPORTED)
        }
        if (::presetAdapter.isInitialized) {
            presetAdapter.clear()
            presetAdapter.addAll(presetEntries.map { it.first })
            presetAdapter.notifyDataSetChanged()
        }
    }

    private fun saveSelectedPreset(key: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_SELECTED_PRESET, key)
            .apply()
    }

    private fun applyNewConfig(newCfg: GuideConfig) {
        config = newCfg.copy(handGuidance = handGuidance)
        renderer.rebuild(config)
        phospheneView.bind(config, renderer)
        presentation?.bind(config, renderer)
        controller.updateConfig(config)
        guideHeader.text = "${config.points.size} POINTS | OFF"
    }

    private fun syncPresentationDisplay() {
        val displays = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        val extDisplay: Display? = displays.firstOrNull()
        if (extDisplay == null) {
            presentation?.dismiss()
            presentation = null
            glassesDisplayName = null
            updateStimStatusLine()
            return
        }
        glassesDisplayName = extDisplay.name
        if (!glassesPresentationMode) {
            presentation?.dismiss()
            presentation = null
            updateStimStatusLine()
            return
        }
        val cur = presentation
        if (cur != null && cur.display.displayId == extDisplay.displayId && cur.isShowing) {
            updateStimStatusLine()
            return
        }
        cur?.dismiss()
        presentation = runCatching {
            PhosphenePresentation(this, extDisplay, config, renderer).also {
                it.show()
                it.setDiagnosticLayout(phospheneView.showDiagnosticLayout)
            }
        }.getOrNull()
        updateStimStatusLine()
    }

    private fun setupSpinners() {
        val sources = listOf("眼镜相机", "手机后置")
        sourceSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, sources)
        sourceSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val wantGlasses = (pos == 0)
                if (wantGlasses != useGlassesCamera) {
                    useGlassesCamera = wantGlasses
                    if (running) {
                        stopCapture("切换摄像头…")
                        startCapture()
                    }
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        rebuildPresetEntries()
        presetAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            presetEntries.map { it.first }.toMutableList(),
        )
        presetSpinner.adapter = presetAdapter
        val initialPresetIdx = presetEntries.indexOfFirst { it.second == activePresetKey }.coerceAtLeast(0)
        presetSpinner.setSelection(initialPresetIdx, false)
        presetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val entry = presetEntries.getOrNull(pos) ?: return
                val key = entry.second
                if (key == activePresetKey) return
                val nextCfg = if (key == PRESET_KEY_IMPORTED) {
                    importedConfig ?: return
                } else {
                    loadAssetConfig(key)
                }
                activePresetKey = key
                saveSelectedPreset(key)
                applyNewConfig(nextCfg)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        targetAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            mutableListOf("启动后选目标"),
        )
        classSpinner.adapter = targetAdapter
        resetTargetSpinner(runningNow = false)
        classSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (updatingTargetSpinner || !running || pos <= 0) return
                if (pos <= spinnerDetections.size) {
                    val det = spinnerDetections[pos - 1]
                    controller.selectDetection(det)
                    statusText.text = "已锁定：${CocoClasses.display(det.label)}"
                } else if (targetSpinnerHasClearItem && pos == spinnerDetections.size + 1) {
                    controller.clearSelection()
                    phospheneView.updateGuide(GuideResult())
                    presentation?.updateGuide(GuideResult())
                    stimulatorClient.stopStimulation()
                    statusText.text = "已清除锁定目标"
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun resetTargetSpinner(runningNow: Boolean) {
        spinnerDetections = emptyList()
        targetSpinnerHasClearItem = false
        val label = if (runningNow) "搜索目标中…" else "启动后选目标"
        applyTargetSpinnerItems(listOf(label), enabled = false, alpha = if (runningNow) 0.65f else 0.5f)
    }

    private fun syncTargetSpinner(s: UiSnapshot) {
        val isTracking = s.target.status == "tracking"
        val dets = s.detections
        spinnerDetections = dets
        if (!isTracking && dets.isEmpty()) {
            targetSpinnerHasClearItem = false
            applyTargetSpinnerItems(listOf("搜索目标中…"), enabled = false, alpha = 0.65f)
            return
        }
        val items = ArrayList<String>(dets.size + 2)
        if (isTracking) {
            val lockedName = if (s.target.label.isNotEmpty()) CocoClasses.display(s.target.label) else "目标"
            items.add("已锁定: $lockedName")
        } else {
            items.add("选择目标 (${dets.size})")
        }
        dets.forEachIndexed { idx, det ->
            items.add("${idx + 1}. ${CocoClasses.display(det.label)}")
        }
        targetSpinnerHasClearItem = isTracking
        if (isTracking) {
            items.add("取消锁定")
        }
        applyTargetSpinnerItems(items, enabled = true, alpha = 1.0f)
    }

    private fun applyTargetSpinnerItems(items: List<String>, enabled: Boolean, alpha: Float) {
        classSpinner.isEnabled = enabled
        classSpinner.alpha = alpha
        if (items == lastTargetSpinnerItems) return
        lastTargetSpinnerItems = items
        updatingTargetSpinner = true
        try {
            targetAdapter.clear()
            targetAdapter.addAll(items)
            targetAdapter.notifyDataSetChanged()
            classSpinner.setSelection(0, false)
        } finally {
            updatingTargetSpinner = false
        }
    }

    private fun setupButtons() {
        btnStart.setOnClickListener {
            if (running) stopCapture("已停止采集") else startCapture()
        }

        btnRoi.setOnClickListener {
            val next = !previewView.roiMode
            previewView.roiMode = next
            setButtonTint(btnRoi, if (next) "#2E6A52" else "#26323B")
            statusText.text = if (next) "框选模式：在画面上拖动框选目标" else "点击黄色候选框即可锁定目标"
        }

        btnClear.setOnClickListener {
            controller.clearSelection()
            previewView.roiMode = false
            setButtonTint(btnRoi, "#26323B")
            phospheneView.updateGuide(GuideResult())
            presentation?.updateGuide(GuideResult())
            stimulatorClient.stopStimulation()
            statusText.text = "已清除锁定目标"
        }

        btnDiag.setOnClickListener {
            val next = !phospheneView.showDiagnosticLayout
            phospheneView.showDiagnosticLayout = next
            presentation?.setDiagnosticLayout(next)
            setButtonTint(btnDiag, if (next) "#2E6A52" else "#26323B")
        }

        btnHand.setOnClickListener {
            handGuidance = !handGuidance
            controller.setHandGuidance(handGuidance)
            updateHandButtonUi()
            statusText.text = if (handGuidance) "已开启手部闪烁引导（MediaPipe Hands）" else "已关闭手部引导（仅单点目标）"
        }

        btnFullscreen.setOnClickListener {
            toggleFullscreen(true)
        }

        phospheneView.setOnClickListener {
            if (fullscreen) toggleFullscreen(false)
        }

        btnStim.setOnClickListener {
            stimEnabled = !stimEnabled
            if (stimEnabled) {
                stimulatorClient.start()
            } else {
                stimulatorClient.stop()
            }
            updateStimButtonUi()
        }

        btnImport.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_IMPORT_CONFIG)
        }

        btnGlassesMode.setOnClickListener {
            glassesPresentationMode = !glassesPresentationMode
            updateGlassesModeUi()
            syncPresentationDisplay()
            statusText.text = if (glassesPresentationMode) {
                "眼镜副屏：纯黑光点模式（手机保留控制预览）"
            } else {
                "眼镜副屏：镜像模式（眼镜同步显示手机画面）"
            }
        }

        btnLead.setOnClickListener {
            val curIdx = leadOffsetSteps.indices.minByOrNull { abs(leadOffsetSteps[it] - handLeadOffset) } ?: 0
            val nextIdx = (curIdx + 1) % leadOffsetSteps.size
            handLeadOffset = leadOffsetSteps[nextIdx]
            controller.setHandLeadOffset(handLeadOffset)
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putFloat(KEY_HAND_LEAD_OFFSET, handLeadOffset.toFloat())
                .apply()
            updateLeadButtonUi()
            statusText.text = "手部前伸偏移已调整为 ${(handLeadOffset * 100).roundToInt()}%"
        }

        previewView.onDetectionTapped = { det ->
            controller.selectDetection(det)
            statusText.text = "已锁定：${CocoClasses.display(det.label)}"
        }

        previewView.onRoiSelected = { box ->
            controller.selectManualBox(box)
            previewView.roiMode = false
            setButtonTint(btnRoi, "#26323B")
            statusText.text = "已框选锁定目标，正在跟踪…"
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_IMPORT_CONFIG && resultCode == RESULT_OK) {
            val uri: Uri = data?.data ?: return
            runCatching {
                val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: error("无法读取文件内容")
                val imported = ConfigLoader.parseAny(text)
                importedConfigFile().writeText(text)
                importedConfig = imported
                activePresetKey = PRESET_KEY_IMPORTED
                saveSelectedPreset(PRESET_KEY_IMPORTED)
                rebuildPresetEntries()
                val idx = presetEntries.indexOfFirst { it.second == PRESET_KEY_IMPORTED }
                if (idx >= 0) presetSpinner.setSelection(idx, false)
                applyNewConfig(imported)
                statusText.text = "已导入并保存配置：${imported.name.ifBlank { "自定义" }} (${imported.points.size} 点)"
            }.onFailure { e ->
                statusText.text = "导入配置失败：${e.message}"
            }
        }
    }

    private fun setButtonTint(btn: Button, hex: String) {
        btn.backgroundTintList = ColorStateList.valueOf(Color.parseColor(hex))
    }

    private fun updateHandButtonUi() {
        setButtonTint(btnHand, if (handGuidance) "#2E6A52" else "#26323B")
        btnHand.text = if (handGuidance) "手导" else "手导关"
    }

    private fun updateLeadButtonUi() {
        val pct = (handLeadOffset * 100).roundToInt()
        setButtonTint(btnLead, if (pct > 0) "#2E6A52" else "#26323B")
        btnLead.text = "前伸: ${pct}%"
    }

    private fun updateStimButtonUi() {
        setButtonTint(btnStim, if (stimEnabled) "#2E6A52" else "#26323B")
        btnStim.text = if (stimEnabled) "刺激器: 开" else "刺激器: 关"
    }

    private fun updateGlassesModeUi() {
        setButtonTint(btnGlassesMode, if (glassesPresentationMode) "#2E6A52" else "#26323B")
        btnGlassesMode.text = if (glassesPresentationMode) "眼镜: 黑底" else "眼镜: 镜像"
    }

    private fun updateStimStatusLine() {
        val glassesText = glassesDisplayName?.let { "眼镜副屏: $it" } ?: "眼镜副屏: 未连接"
        stimStatusText.text = "$stimSummary | $glassesText"
    }

    private fun toggleFullscreen(enter: Boolean) {
        fullscreen = enter
        val vis = if (enter) View.GONE else View.VISIBLE
        topControls.visibility = vis
        previewView.visibility = vis
        guideHeader.visibility = vis
        if (enter) {
            statusText.text = "全屏黑底单点输出（轻触屏幕退出）"
        }
    }

    private fun startCapture() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1001)
            return
        }
        running = true
        resetTargetSpinner(runningNow = true)
        btnStart.text = "停止"
        setButtonTint(btnStart, "#7D2C2C")
        val rot = when (displayRotation()) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        if (useGlassesCamera) {
            val uvcDevices = uvcSource.findVideoDevices()
            val eye = uvcDevices.firstOrNull(EyeUvcStream::matches)
            if (eye != null) {
                eyeSource.start(eye)
                return
            }
            val mgr = getSystemService(CameraManager::class.java)
            val extId = PhoneCameraSource.findExternalCameraId(mgr)
            if (extId != null) {
                android.util.Log.i("PointGuide", "Starting external glasses Camera2 id=$extId")
                phoneSource.start(rot, preferExternal = true)
            } else {
                val genericUvc = uvcDevices.firstOrNull { it.vendorId != XREAL_VENDOR_ID }
                if (genericUvc != null) {
                    android.util.Log.i("PointGuide", "Starting UVC device=${genericUvc.productName} (${genericUvc.deviceName})")
                    uvcSource.start(genericUvc)
                } else {
                    stopCapture("眼镜外置相机未就绪（请佩戴/唤醒眼镜，或切到“手机后置”）")
                }
            }
        } else {
            android.util.Log.i("PointGuide", "Starting phone back Camera2")
            phoneSource.start(rot, preferExternal = false)
        }
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        if (Build.VERSION.SDK_INT >= 30) display?.rotation ?: Surface.ROTATION_0
        else windowManager.defaultDisplay.rotation

    private fun stopCapture(reason: String) {
        running = false
        eyeSource.stop()
        uvcSource.stop()
        phoneSource.stop()
        clearCaptureOutput()
        btnStart.text = "开始"
        setButtonTint(btnStart, "#215B44")
        statusText.text = reason
    }

    private fun clearCaptureOutput() {
        controller.invalidateCapture()
        resetTargetSpinner(runningNow = running)
        stimulatorClient.stopStimulation()
        phospheneView.updateGuide(GuideResult())
        presentation?.updateGuide(GuideResult())
        previewView.setSnapshot(null)
        activeBitmap?.let(controller::returnBitmap)
        activeBitmap = null
        guideHeader.text = "${config.points.size} POINTS | OFF"
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startCapture()
        } else {
            statusText.text = "需要授予摄像头权限才能启动采集"
        }
    }

    override fun onFrame(frame: RgbaFrame, timestampMs: Double) {
        controller.submitFrame(frame, timestampMs)
    }

    override fun onStatus(message: String) {
        runOnUiThread { statusText.text = message }
    }

    override fun onError(message: String) {
        runOnUiThread { stopCapture(message) }
    }

    override fun onStimulatorStatus(connected: Boolean, summary: String) {
        runOnUiThread {
            stimSummary = summary
            updateStimStatusLine()
        }
    }

    override fun onStimulatorError(message: String) {
        runOnUiThread {
            stimSummary = message
            updateStimStatusLine()
        }
    }

    private fun renderSnapshot(s: UiSnapshot) {
        if (!running) {
            controller.returnBitmap(s.bitmap)
            return
        }
        val old = activeBitmap
        activeBitmap = s.bitmap
        previewView.setSnapshot(s)
        syncTargetSpinner(s)
        val extraHandId = if (s.hand.box != null && s.hand.blinkOn && !s.hand.aligned) s.hand.pointId else null
        phospheneView.updateGuide(s.guide, extraHandId)
        presentation?.updateGuide(s.guide, extraHandId)

        if (stimEnabled && stimulatorClient.isConnected) {
            val activeIds = listOfNotNull(s.guide.pointId, extraHandId).distinct()
            val pulses = activeIds.mapNotNull { pid ->
                config.points.firstOrNull { it.id == pid && it.enabled }?.let { pt ->
                    StimPulse(
                        channelId0Based = pt.channelId,
                        currentMa = pt.currentMa,
                        frequencyHz = pt.frequencyHz,
                        pulseWidthUs = pt.pulseWidthUs,
                        durationSec = pt.durationSec,
                    )
                }
            }
            stimulatorClient.updateActivePulses(pulses)
        }

        var pt = s.guide.pointId ?: "OFF (${s.guide.reason})"
        if (s.hand.box != null) {
            pt = when {
                s.hand.aligned -> "$pt + 手部重合"
                s.hand.blinkOn && s.hand.pointId != null -> "$pt + 手:${s.hand.pointId}(闪)"
                else -> "$pt + 手追踪"
            }
        }
        val fpsText = if (s.fps > 0.1) " | ${"%.1f".format(s.fps)} fps" else ""
        guideHeader.text = "${config.points.size} POINTS | $pt | ${"%.0f".format(s.processMs)} ms$fpsText"
        val targetInfo = when (s.target.status) {
            "tracking" -> "锁定 ${CocoClasses.display(s.target.label)} (${s.target.source})"
            "ambiguous" -> "发现 ${s.detections.size} 个目标，点击黄框锁定"
            "lost" -> "目标丢失，光点熄灭"
            else -> "搜索目标中…"
        }
        if (!fullscreen) {
            statusText.text = targetInfo
        }
        if (old != null && old !== s.bitmap && !old.isRecycled) {
            controller.returnBitmap(old)
        }
    }

    override fun onDestroy() {
        stopCapture("退出")
        eyeSource.release()
        stimulatorClient.stop()
        presentation?.dismiss()
        presentation = null
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        runCatching { unregisterReceiver(usbReceiver) }
        controller.release()
        renderer.release()
        NativeEngine.nativeRelease()
        super.onDestroy()
    }

    companion object {
        private const val REQ_IMPORT_CONFIG = 2001
        private const val PREFS_NAME = "pointguide_prefs"
        private const val KEY_HAND_LEAD_OFFSET = "hand_lead_offset"
        private const val KEY_SELECTED_PRESET = "selected_preset"
        private const val PRESET_KEY_IMPORTED = "__imported__"
        private const val IMPORTED_CONFIG_FILE = "imported_config.txt"
        private const val XREAL_VENDOR_ID = 0x3318
    }
}

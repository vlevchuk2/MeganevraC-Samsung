package com.meganevra.dragonfly

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.content.ContentValues
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.widget.ArrayAdapter
import android.widget.Spinner
import org.json.JSONArray
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Process
import android.os.SystemClock
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Stage 2 Native CameraX -> C Core (dragonfly_core.c) Live FOV & 360° Panorama Engine.
 * Zero WebView overhead: YUV_420_888 DirectByteBuffers are processed directly in C.
 */
class NativeCameraPanoView(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val getImuJson: () -> String,
    private val processYuvNative: (
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        w: Int, h: Int, yStride: Int, uvStride: Int, uvPixStride: Int,
        rotDeg: Int, outBmp: Bitmap, flags: Int
    ) -> IntArray,
    private val panoResetNative: () -> Unit,
    private val panoCaptureNative: (
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        w: Int, h: Int, yStride: Int, uvStride: Int, uvPixStride: Int,
        rotDeg: Int, yawDeg: Float, pitchDeg: Float
    ) -> Int,
    private val panoAssembleNative: (outBmp: Bitmap, applyDragonfly: Int) -> IntArray,
    private val onSavePngBitmap: (filename: String, bmp: Bitmap) -> Unit,
    private val onRequestCameraPermission: () -> Unit,
    private val onToggleVoice: () -> Boolean,
    private val onSpeakAssist: (String) -> Unit,
    private val onNightModeChanged: (Boolean) -> Unit,
    private val onLogTrace: (tag: String, action: String, detail: String) -> Unit,
    private val getModulesMask: () -> Int = { 0x07 },
    private val getRotAccCounts: () -> Pair<Int, Int> = { 0 to 0 },
    private val onExportDebugBundle: () -> Unit = {}
) {

    val rootView: FrameLayout
    private val canvasView: FovRenderView
    private val tvTelemetry: TextView
    private val tvPanoStatus: TextView
    private val tvVoiceEngine: TextView
    private val chkVoiceTts: CheckBox
    private val ivPanoPreview: ImageView
    private val btnPanoRec: Button
    private val btnPanoConvert: Button
    private val btnBwNow: Button
    private val btnVoice: Button
    private val btnTorch: Button
    private val btnNight: Button
    private val topHud: LinearLayout
    private val bottomPanel: LinearLayout
    private val strobeRow: LinearLayout
    private val tvStrobeHz: TextView
    private val sbStrobeHz: SeekBar
    private val chkAutoBw: CheckBox
    private val chkLptcFfi: CheckBox
    private val chkUv: CheckBox
    private val chkNativeLowRes: CheckBox
    private val btnRecVideo: Button

    @Volatile
    private var nativeLowResPreview = false
    @Volatile
    private var videoRecording = false
    private val videoRecLock = Any()
    private var videoCodec: MediaCodec? = null
    private var videoMuxer: MediaMuxer? = null
    private var videoInputSurface: Surface? = null
    private var videoTrackIndex = -1
    private var videoMuxerStarted = false
    private var videoStartNs = 0L
    private var recCodedW = 0
    private var recCodedH = 0
    private var recEncodeErrors = 0
    private var recLastEncodeError = ""
    private var recModulesSnapshot = JSONObject()
    private var recThermalSnapshot = "NONE"

    private var currentModeIndex = 1
    private var currentPreviewW = 360
    private var currentPreviewH = 640
    private val analysisW = 240
    private val analysisH = 150
    private var lastAnalysisNs = 0L

    private val qaLock = Any()
    private val trialsLog = mutableListOf<JSONObject>()
    private val windowSamplesLog = mutableListOf<JSONObject>()
    private val recordingsLog = mutableListOf<JSONObject>()

    private var activeTrialId: String? = null
    private var trialStartUtcMs = 0L
    private var trialRotStart = 0
    private var trialAccStart = 0
    private var trialFrames = 0
    private var trialFfiHoldFrames = 0
    private var trialSNonzeroFrames = 0
    private var trialLNonzeroFrames = 0
    private var trialPitchMin = 0f
    private var trialPitchMax = 0f
    private var trialRollMin = 0f
    private var trialRollMax = 0f
    private var trialDtMsSum = 0.0
    private var trialDtMsMax = 0.0
    private var trialDtMsCount = 0
    private var trialFpsSum = 0.0
    private var trialFpsCount = 0
    private var trialMinFps = 0.0
    private var trialModeIndex = 1
    private var trialPreviewW = 360
    private var trialPreviewH = 640
    private var trialModules = JSONObject()

    private var winFrames = 0
    private var winSMax = 0
    private var winLMax = 0
    private var winFfiHold = 0
    private var winPitchLast = 0f
    private var winRollLast = 0f
    private var winDtMsLast = 0.0
    private var winFpsSum = 0.0
    private var winFpsCount = 0

    private lateinit var spnQaTrial: Spinner
    private lateinit var btnQaToggle: Button
    private lateinit var btnQaExport: Button
    private lateinit var tvQaStatus: TextView
    private val qaTrialIds = arrayOf(
        "static_ffi_mode0", "static_ffi_mode1", "static_ffi_mode2",
        "stmd_mode0", "stmd_mode1",
        "tilt_fallback", "tab_isolation",
        "lgmd_pan", "lgmd_loom",
        "flicker_reject", "lgmd_biophys_fps_dip", "self_motion_pan",
        "record_240x150", "record_480x800"
    )
    private var videoOutFile: File? = null
    private var videoRecW = 0
    private var videoRecH = 0
    private val videoBufferInfo = MediaCodec.BufferInfo()

    private val camBitmapLock = Any()
    @Volatile
    private var camBitmap = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
    private val panoBitmap = Bitmap.createBitmap(1440, 480, Bitmap.Config.ARGB_8888)
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    enum class TorchMode { OFF, TORCH, STROBE }
    enum class NightModePref { AUTO, NIGHT, DAY }

    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val backFlashCameraId: String? by lazy {
        try {
            cameraManager.cameraIdList.firstOrNull { id ->
                val ch = cameraManager.getCameraCharacteristics(id)
                ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                    (ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true)
            } ?: cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (_: Exception) {
            null
        }
    }
    private val strobeThread = HandlerThread("MeganevraStrobe", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val strobeHandler = Handler(strobeThread.looper)
    private val strobeExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val torchInFlight = AtomicBoolean(false)
    private var nextStrobeUptimeMs = 0L
    private var torchMode = TorchMode.OFF
    private var strobeHz = 4
    private var strobeStateOn = false
    private var nightPref = NightModePref.AUTO
    @Volatile
    private var isNightRedActive = false
    @Volatile
    private var ambientLux = 999f
    private var lowLumaStreak = 0
    private var highLumaStreak = 0
    private var isActive = false
    private var panoRecording = false
    @Volatile
    private var panoConverting = false
    private var lastPanoYaw = -999f
    @Volatile
    private var lastPanoCaptureMs = 0L
    private var lastAutoBwMs = 0L
    private var yFallback: ByteBuffer? = null
    private var uFallback: ByteBuffer? = null
    private var vFallback: ByteBuffer? = null

    @Volatile
    private var latestDetections = IntArray(17)

    @Volatile
    private var latestPitch = 0f

    @Volatile
    private var latestRoll = 0f

    @Volatile
    private var latestYaw = 0f

    init {
        val dp = context.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).roundToInt()

        rootView = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#020617"))
            visibility = View.GONE
        }

        canvasView = FovRenderView(context)
        rootView.addView(canvasView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Top HUD Strip
        topHud = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(10), px(8), px(10), px(8))
            background = GradientDrawable().apply {
                setColor(Color.argb(185, 15, 23, 42))
                cornerRadius = px(10).toFloat()
            }
        }
        tvTelemetry = TextView(context).apply {
            text = "C-CORE CAM • IMU: -- | FFI: OK"
            setTextColor(Color.parseColor("#38bdf8"))
            textSize = 11f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        tvVoiceEngine = TextView(context).apply {
            text = "AI Голос: Android SpeechRecognizer (Offline) + Android TTS (Offline)"
            setTextColor(Color.parseColor("#94a3b8"))
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
        }
        topHud.addView(tvTelemetry)
        topHud.addView(tvVoiceEngine)

        rootView.addView(topHud, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ).apply { setMargins(px(8), px(8), px(8), 0) })

        // Bottom Controls + Panorama Strip
        bottomPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(10), px(8), px(10), px(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(205, 15, 23, 42))
                cornerRadius = px(12).toFloat()
            }
        }

        ivPanoPreview = ImageView(context).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        bottomPanel.addView(ivPanoPreview, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, px(90)
        ).apply { bottomMargin = px(6) })

        tvPanoStatus = TextView(context).apply {
            text = "360° Панорама (C Core): готова до запису"
            setTextColor(Color.parseColor("#fbbf24"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
        }
        bottomPanel.addView(tvPanoStatus)

        val chkRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chkUv = CheckBox(context).apply {
            text = "УФ"; isChecked = true; textSize = 11f; setTextColor(Color.WHITE)
        }
        chkLptcFfi = CheckBox(context).apply {
            text = "LPTC/FFI"; isChecked = true; textSize = 11f; setTextColor(Color.parseColor("#34d399"))
        }
        chkAutoBw = CheckBox(context).apply {
            text = "Авто Ч/Б"; isChecked = false; textSize = 10.5f; setTextColor(Color.WHITE)
        }
        chkVoiceTts = CheckBox(context).apply {
            text = "TTS"; isChecked = true; textSize = 10.5f; setTextColor(Color.parseColor("#38bdf8"))
        }
        chkNativeLowRes = CheckBox(context).apply {
            text = context.getString(R.string.cam_chk_native_lowres)
            isChecked = false
            textSize = 10f
            setTextColor(Color.parseColor("#fbbf24"))
            setOnCheckedChangeListener { _, checked ->
                nativeLowResPreview = checked
                canvasView.invalidate()
                onLogTrace("NativeCameraX", "native_lowres_preview", checked.toString())
            }
        }
        fun makeSmallBtn(title: String, bg: String, fg: String) = Button(context).apply {
            text = title
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.parseColor(fg))
            setPadding(px(6), px(2), px(6), px(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bg))
                cornerRadius = px(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = px(4)
            }
        }
        btnTorch = makeSmallBtn("Ліхтар: OFF", "#334155", "#f8fafc")
        btnNight = makeSmallBtn("Ніч: АВТО", "#1e293b", "#e2e8f0")
        chkRow.addView(chkUv)
        chkRow.addView(chkLptcFfi)
        chkRow.addView(chkAutoBw)
        chkRow.addView(chkVoiceTts)
        chkRow.addView(chkNativeLowRes)
        chkRow.addView(btnTorch)
        chkRow.addView(btnNight)
        bottomPanel.addView(chkRow)

        strobeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, px(2), 0, px(4))
        }
        tvStrobeHz = TextView(context).apply {
            text = "Строб: 4 Hz"
            setTextColor(Color.parseColor("#fbbf24"))
            textSize = 11f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(0, 0, px(8), 0)
        }
        sbStrobeHz = SeekBar(context).apply {
            max = 24 // 1..25 Hz
            progress = strobeHz - 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    strobeHz = progress + 1
                    tvStrobeHz.text = "Строб: $strobeHz Hz"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    onLogTrace("NativeTorch", "strobe_hz", "$strobeHz")
                }
            })
        }
        strobeRow.addView(tvStrobeHz)
        strobeRow.addView(sbStrobeHz)
        bottomPanel.addView(strobeRow)

        val qaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(2), 0, px(4))
        }
        spnQaTrial = Spinner(context).apply {
            val adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, qaTrialIds).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            this.adapter = adapter
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f)
        }
        btnQaToggle = Button(context).apply {
            text = context.getString(R.string.qa_btn_start)
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(px(6), px(4), px(6), px(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0284c7"))
                cornerRadius = px(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                marginStart = px(4)
            }
            setOnClickListener {
                val running = synchronized(qaLock) { activeTrialId != null }
                if (running) {
                    stopPhase0Trial()
                } else {
                    val sel = spnQaTrial.selectedItem?.toString() ?: "static_ffi_mode0"
                    startPhase0Trial(sel)
                }
            }
        }
        btnQaExport = Button(context).apply {
            text = context.getString(R.string.qa_btn_export)
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.parseColor("#020617"))
            setPadding(px(6), px(4), px(6), px(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#34d399"))
                cornerRadius = px(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply {
                marginStart = px(4)
            }
            setOnClickListener { onExportDebugBundle() }
        }
        qaRow.addView(spnQaTrial)
        qaRow.addView(btnQaToggle)
        qaRow.addView(btnQaExport)
        bottomPanel.addView(qaRow)

        tvQaStatus = TextView(context).apply {
            text = context.getString(R.string.qa_status_idle, qaTrialIds[0])
            setTextColor(Color.parseColor("#7dd3fc"))
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, px(2))
        }
        bottomPanel.addView(tvQaStatus)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(4), 0, 0)
        }
        fun makeBtn(title: String, bg: String, fg: String) = Button(context).apply {
            text = title
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.parseColor(fg))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bg))
                cornerRadius = px(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = px(6)
            }
        }
        btnPanoRec = makeBtn("Запис 360°", "#f59e0b", "#020617")
        btnPanoConvert = makeBtn("Конверт", "#10b981", "#020617")
        btnBwNow = makeBtn("Ч/Б Фото", "#334155", "#f8fafc")
        btnRecVideo = makeBtn(context.getString(R.string.cam_btn_rec_video), "#dc2626", "#f8fafc")
        btnVoice = makeBtn("Голос: OFF", "#1e293b", "#e2e8f0")
        btnRow.addView(btnPanoRec)
        btnRow.addView(btnPanoConvert)
        btnRow.addView(btnBwNow)
        btnRow.addView(btnRecVideo)
        btnRow.addView(btnVoice)
        bottomPanel.addView(btnRow)

        rootView.addView(bottomPanel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply { setMargins(px(8), 0, px(8), px(8)) })

        btnPanoRec.setOnClickListener {
            if (!panoRecording) {
                panoResetNative()
                lastPanoYaw = -999f
                panoRecording = true
                ivPanoPreview.visibility = View.GONE
                btnPanoRec.text = "Стоп 360°"
                tvPanoStatus.text = "360° Панорама: обертайте камеру..."
                onLogTrace("NativePanoC", "start_recording", "1440x480")
            } else {
                panoRecording = false
                btnPanoRec.text = "Запис 360° (C)"
                tvPanoStatus.text = "360° Панорама: пауза (натисніть Конвертувати)"
                onLogTrace("NativePanoC", "stop_recording", "paused")
            }
        }

        btnPanoConvert.setOnClickListener {
            if (panoConverting) return@setOnClickListener
            panoRecording = false
            panoConverting = true
            btnPanoRec.text = "Запис 360°"
            btnPanoConvert.isEnabled = false
            ivPanoPreview.setImageDrawable(null)
            ivPanoPreview.visibility = View.GONE
            tvPanoStatus.text = "Зшивання 360° (C Core)..."
            thread(name = "MeganevraPanoAssemble") {
                val stats = panoAssembleNative(panoBitmap, 1)
                rootView.post {
                    panoConverting = false
                    btnPanoConvert.isEnabled = true
                    ivPanoPreview.setImageBitmap(panoBitmap)
                    ivPanoPreview.visibility = View.VISIBLE
                    tvPanoStatus.text = "Готово (C): ${stats[0]} кадрів, ${stats[1]}% покриття"
                    onSavePngBitmap("meganevra_pano_c_${System.currentTimeMillis()}.png", panoBitmap)
                    onLogTrace("NativePanoC", "assemble_and_save", "frames=${stats[0]},cov=${stats[1]}%")
                }
            }
        }

        btnBwNow.setOnClickListener {
            saveBwSnapshot("MANUAL", latestDetections[1], latestDetections[2])
        }

        btnRecVideo.setOnClickListener {
            if (!videoRecording) {
                startProcessedVideoRecording()
            } else {
                stopProcessedVideoRecording()
            }
        }

        btnVoice.setOnClickListener {
            val active = onToggleVoice()
            setVoiceListeningUi(active)
        }

        btnTorch.setOnClickListener {
            val next = when (torchMode) {
                TorchMode.OFF -> TorchMode.TORCH
                TorchMode.TORCH -> TorchMode.STROBE
                TorchMode.STROBE -> TorchMode.OFF
            }
            setTorchMode(next)
        }

        btnNight.setOnClickListener {
            nightPref = when (nightPref) {
                NightModePref.AUTO -> NightModePref.NIGHT
                NightModePref.NIGHT -> NightModePref.DAY
                NightModePref.DAY -> NightModePref.AUTO
            }
            evaluateNightMode(latestDetections.getOrElse(15) { 128 }, forceEval = true)
            onLogTrace("NativeNightMode", "pref_changed", nightPref.name)
        }
    }

    fun updateVoiceEngineStatus(statusText: String) {
        rootView.post {
            tvVoiceEngine.text = statusText
        }
    }

    fun setVoiceListeningUi(active: Boolean) {
        rootView.post {
            btnVoice.text = if (active) "Голос: ON" else "Голос: OFF"
            (btnVoice.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (active) "#0284c7" else "#1e293b")
            )
        }
    }

    fun handleVoiceCommand(rawText: String, keyword: String): Boolean {
        val norm = rawText.lowercase().trim()
        if (norm.isBlank()) return false
        val hasStop = norm.contains("стоп") || norm.contains("пауза") || norm.contains("stop")
        val hasConvert = norm.contains("конверт") || norm.contains("зшит") || norm.contains("convert")
        val hasPhoto = norm.contains("фото") || norm.contains("знімок") || norm.contains("ч/б") || norm.contains("photo") || norm.contains("snap")
        val hasStart = norm.contains("запис") || norm.contains("старт") || norm.contains("панорам") || norm.contains("start") || norm.contains("record")
        val hasAuto = norm.contains("авто") || norm.contains("auto")
        val hasStrobe = norm.contains("строб") || norm.contains("strobe")
        val hasTorch = norm.contains("ліхтар") || norm.contains("світло") || norm.contains("torch") || norm.contains("flash")
        val hasNight = norm.contains("ніч") || norm.contains("night")
        val hasDay = norm.contains("день") || norm.contains("day")

        var handled = false
        when {
            hasStop && panoRecording -> {
                btnPanoRec.performClick()
                onSpeakAssist("Панораму зупинено")
                handled = true
            }
            hasConvert -> {
                btnPanoConvert.performClick()
                onSpeakAssist("Конвертую панораму")
                handled = true
            }
            hasPhoto -> {
                btnBwNow.performClick()
                onSpeakAssist("Чорно-біле фото збережено")
                handled = true
            }
            hasStart && !panoRecording -> {
                btnPanoRec.performClick()
                onSpeakAssist("Запис панорами")
                handled = true
            }
            hasStrobe -> {
                setTorchMode(TorchMode.STROBE)
                onSpeakAssist("Стробоскоп увімкнено")
                handled = true
            }
            hasTorch -> {
                val next = if (torchMode == TorchMode.OFF) TorchMode.TORCH else TorchMode.OFF
                setTorchMode(next)
                onSpeakAssist(if (next == TorchMode.TORCH) "Ліхтарик увімкнено" else "Ліхтарик вимкнено")
                handled = true
            }
            hasNight -> {
                nightPref = NightModePref.NIGHT
                evaluateNightMode(128, forceEval = true)
                onSpeakAssist("Нічний червоний режим")
                handled = true
            }
            hasDay -> {
                nightPref = NightModePref.DAY
                evaluateNightMode(128, forceEval = true)
                onSpeakAssist("Денний режим")
                handled = true
            }
            hasAuto -> {
                chkAutoBw.isChecked = !chkAutoBw.isChecked
                onSpeakAssist(if (chkAutoBw.isChecked) "Авто фото увімкнено" else "Авто фото вимкнено")
                handled = true
            }
            keyword.isNotBlank() && norm.contains(keyword.lowercase()) -> {
                onSpeakAssist("Слухаю")
                handled = true
            }
        }
        if (handled) {
            onLogTrace("NativeVoiceAI", "command_executed", norm.take(64))
        }
        return handled
    }

    private fun ensureDirectBuffer(src: ByteBuffer, slot: Int): ByteBuffer {
        if (src.isDirect) return src
        val dup = src.duplicate()
        dup.rewind()
        val needed = dup.remaining()
        val cached = when (slot) {
            0 -> yFallback
            1 -> uFallback
            else -> vFallback
        }
        val direct: ByteBuffer = if (cached != null && cached.capacity() >= needed) {
            cached
        } else {
            ByteBuffer.allocateDirect(needed).also {
                when (slot) {
                    0 -> yFallback = it
                    1 -> uFallback = it
                    else -> vFallback = it
                }
            }
        }
        direct.clear()
        direct.put(dup)
        direct.flip()
        return direct
    }

    private val strobeRunnable = object : Runnable {
        override fun run() {
            if (!isActive || torchMode != TorchMode.STROBE) return
            val hz = strobeHz.coerceIn(1, 25)
            val halfPeriodMs = (500.0 / hz).roundToLong().coerceAtLeast(2L)
            val now = SystemClock.uptimeMillis()
            if (nextStrobeUptimeMs <= 0L || now - nextStrobeUptimeMs > halfPeriodMs * 2L) {
                nextStrobeUptimeMs = now + halfPeriodMs
            } else {
                nextStrobeUptimeMs += halfPeriodMs
            }
            strobeHandler.postAtTime(this, nextStrobeUptimeMs)

            val camId = backFlashCameraId ?: return
            if (torchInFlight.compareAndSet(false, true)) {
                try {
                    strobeStateOn = !strobeStateOn
                    cameraManager.setTorchMode(camId, strobeStateOn)
                } catch (_: Exception) {
                } finally {
                    torchInFlight.set(false)
                }
            }
        }
    }

    fun setTorchMode(mode: TorchMode) {
        val prevMode = torchMode
        strobeHandler.removeCallbacks(strobeRunnable)
        nextStrobeUptimeMs = 0L
        torchInFlight.set(false)
        torchMode = mode
        strobeStateOn = false
        val cam = boundCamera
        val hasFlash = (cam?.cameraInfo?.hasFlashUnit() == true) || (backFlashCameraId != null)
        if (mode != TorchMode.OFF && !hasFlash) {
            torchMode = TorchMode.OFF
            Toast.makeText(context, "Спалах на цій камері недоступний", Toast.LENGTH_SHORT).show()
        }
        when (torchMode) {
            TorchMode.OFF -> {
                strobeHandler.post {
                    try { backFlashCameraId?.let { cameraManager.setTorchMode(it, false) } } catch (_: Exception) {}
                }
                if (prevMode == TorchMode.STROBE && isActive) {
                    startCameraIfPermitted()
                } else {
                    try { cam?.cameraControl?.enableTorch(false) } catch (_: Exception) {}
                }
                btnTorch.text = "Ліхтар: OFF"
                strobeRow.visibility = View.GONE
            }
            TorchMode.TORCH -> {
                strobeHandler.post {
                    try { backFlashCameraId?.let { cameraManager.setTorchMode(it, false) } } catch (_: Exception) {}
                }
                if (prevMode == TorchMode.STROBE && isActive) {
                    startCameraIfPermitted()
                } else {
                    try { cam?.cameraControl?.enableTorch(true) } catch (_: Exception) {}
                }
                btnTorch.text = "Ліхтар: СВІТЛО"
                strobeRow.visibility = View.GONE
            }
            TorchMode.STROBE -> {
                // Release CameraX session so CameraManager.setTorchMode runs at 25+ Hz without CAMERA_IN_USE
                boundCamera = null
                try { cameraProvider?.unbindAll() } catch (_: Exception) {}
                btnTorch.text = "Ліхтар: СТРОБ"
                strobeRow.visibility = View.VISIBLE
                tvPanoStatus.text = "СТРОБ $strobeHz Hz (Direct Torch — камера на паузі)"
                strobeHandler.postDelayed(strobeRunnable, 60L)
            }
        }
        onLogTrace("NativeTorch", "mode_changed", torchMode.name)
    }

    fun updateAmbientLux(lux: Float) {
        ambientLux = lux
        if (nightPref == NightModePref.AUTO) {
            evaluateNightMode(latestDetections.getOrElse(15) { 128 }, forceEval = false)
        }
    }

    private fun evaluateNightMode(camMeanLuma: Int, forceEval: Boolean) {
        val targetNight = when (nightPref) {
            NightModePref.NIGHT -> true
            NightModePref.DAY -> false
            NightModePref.AUTO -> {
                val luxDark = ambientLux < 12f
                val luxBright = ambientLux > 28f
                if (camMeanLuma < 45) lowLumaStreak++ else lowLumaStreak = 0
                if (camMeanLuma > 75) highLumaStreak++ else highLumaStreak = 0
                when {
                    luxDark || lowLumaStreak >= 8 -> true
                    luxBright && highLumaStreak >= 5 -> false
                    luxBright && !isActive -> false
                    else -> isNightRedActive
                }
            }
        }
        if (forceEval) {
            btnNight.text = when (nightPref) {
                NightModePref.AUTO -> if (targetNight) "Ніч: АВТО*" else "Ніч: АВТО"
                NightModePref.NIGHT -> "НІЧ (ЧЕРВ)"
                NightModePref.DAY -> "ДЕНЬ"
            }
        }
        if (targetNight != isNightRedActive || forceEval) {
            isNightRedActive = targetNight
            applyNightPalette(targetNight)
            onNightModeChanged(targetNight)
        }
    }

    fun applyNightPalette(night: Boolean) {
        rootView.post {
            rootView.setBackgroundColor(Color.parseColor(if (night) "#090000" else "#020617"))
            (topHud.background as? GradientDrawable)?.setColor(
                if (night) Color.argb(215, 28, 0, 0) else Color.argb(185, 15, 23, 42)
            )
            (bottomPanel.background as? GradientDrawable)?.setColor(
                if (night) Color.argb(225, 24, 0, 0) else Color.argb(205, 15, 23, 42)
            )
            tvTelemetry.setTextColor(Color.parseColor(if (night) "#ff4d4d" else "#38bdf8"))
            tvPanoStatus.setTextColor(Color.parseColor(if (night) "#ff6b6b" else "#fbbf24"))
            tvStrobeHz.setTextColor(Color.parseColor(if (night) "#ff6b6b" else "#fbbf24"))
            btnNight.text = when (nightPref) {
                NightModePref.AUTO -> if (night) "Ніч: АВТО*" else "Ніч: АВТО"
                NightModePref.NIGHT -> "НІЧ (ЧЕРВ)"
                NightModePref.DAY -> "ДЕНЬ"
            }
            canvasView.setNightRed(night)
        }
    }

    fun applyVideoConfig(cfg8: FloatArray) {
        if (cfg8.size < 2) return
        val preset = cfg8[0].roundToInt().coerceIn(0, 2)
        val step = cfg8[1].roundToInt().coerceIn(1, 6)
        val (tw, th) = when (preset) {
            0 -> 240 to 150
            2 -> 480 to 800
            else -> 360 to 640
        }
        val changed = (currentModeIndex != preset || currentPreviewW != tw || currentPreviewH != th)
        currentModeIndex = preset
        currentPreviewW = tw
        currentPreviewH = th
        if (changed) {
            onLogTrace("NativeCameraX", "resolution_changed", "mode_index=$preset,preview=${tw}x${th},analysis=${analysisW}x${analysisH}")
        }
        synchronized(camBitmapLock) {
            if (camBitmap.width != tw || camBitmap.height != th) {
                camBitmap = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            }
        }
        canvasView.setBilinearFilter(step == 1)
    }

    fun setVisible(visible: Boolean) {
        isActive = visible
        rootView.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            startCameraIfPermitted()
        } else {
            stopCamera()
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun startCameraIfPermitted(retryCount: Int = 0) {
        if (!isActive || torchMode == TorchMode.STROBE) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onRequestCameraPermission()
            return
        }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                if (!isActive || torchMode == TorchMode.STROBE) return@addListener
                val provider = future.get()
                cameraProvider = provider
                val resSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1280, 960),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()
                val analysisBuilder = ImageAnalysis.Builder()
                    .setResolutionSelector(resSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)

                // Lock fixed 30 FPS & continuous video AF when supported to prevent low-light 15 FPS drops
                try {
                    val camId = backFlashCameraId ?: cameraManager.cameraIdList.firstOrNull { id ->
                        cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                    }
                    val ranges = camId?.let {
                        cameraManager.getCameraCharacteristics(it).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    }
                    val fixed30 = ranges?.filter { it.lower == it.upper && it.upper <= 30 }?.maxByOrNull { it.upper }
                    val ext = Camera2Interop.Extender(analysisBuilder)
                    if (fixed30 != null) {
                        ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fixed30)
                    }
                    ext.setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    )
                } catch (e: Exception) {
                onLogTrace("NativeVideoRec", "encode_error", e.message ?: "err")
            }

                val analysis = analysisBuilder.build()

                analysis.setAnalyzer(cameraExecutor) { image ->
                    processFrame(image)
                }

                provider.unbindAll()
                val cam = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                boundCamera = cam
                if (torchMode == TorchMode.TORCH) {
                    try { cam.cameraControl.enableTorch(true) } catch (_: Exception) {}
                }
                onLogTrace("NativeCameraX", "camera_started", "YUV_420_888 -> C")
            } catch (e: Exception) {
                onLogTrace("NativeCameraX", "camera_error", "${e.message ?: "error"} (retry=$retryCount)")
                if (retryCount < 3 && isActive && torchMode != TorchMode.STROBE) {
                    rootView.postDelayed({ startCameraIfPermitted(retryCount + 1) }, 280L)
                }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun stopCamera() {
        if (videoRecording) stopProcessedVideoRecording()
        setTorchMode(TorchMode.OFF)
        boundCamera = null
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {}
    }

    private fun processFrame(image: ImageProxy) {
        try {
            if (!isActive || image.planes.size < 3) return
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]
            val yBuf = ensureDirectBuffer(yPlane.buffer, 0)
            val uBuf = ensureDirectBuffer(uPlane.buffer, 1)
            val vBuf = ensureDirectBuffer(vPlane.buffer, 2)

            var flags = 2 or 4 or 8 or 32 // Mosaic + Motion + Ocelli + LGMD
            if (chkUv.isChecked) flags = flags or 1
            if (chkLptcFfi.isChecked) flags = flags or 16
            if (isNightRedActive) flags = flags or 64

            val res = synchronized(camBitmapLock) {
                processYuvNative(
                    yBuf, uBuf, vBuf,
                    image.width, image.height,
                    yPlane.rowStride, uPlane.rowStride, uPlane.pixelStride,
                    image.imageInfo.rotationDegrees,
                    camBitmap,
                    flags
                )
            }
            latestDetections = res
            if (videoRecording) {
                encodeProcessedVideoFrame(res)
            }

            val imu = try { JSONObject(getImuJson()) } catch (_: Exception) { JSONObject() }
            val yaw = imu.optDouble("yaw", 0.0).toFloat()
            val pitch = imu.optDouble("pitch", 0.0).toFloat()
            val roll = imu.optDouble("roll", 0.0).toFloat()
            latestYaw = yaw
            latestPitch = pitch
            latestRoll = roll

            if (panoRecording && !panoConverting) {
                val nowPano = SystemClock.uptimeMillis()
                val yawDiff = abs(((yaw - lastPanoYaw + 540f) % 360f) - 180f)
                if (lastPanoYaw < -500f || (yawDiff >= 4.5f && nowPano - lastPanoCaptureMs >= 65L)) {
                    val cov = panoCaptureNative(
                        yBuf, uBuf, vBuf,
                        image.width, image.height,
                        yPlane.rowStride, uPlane.rowStride, uPlane.pixelStride,
                        image.imageInfo.rotationDegrees,
                        yaw, pitch
                    )
                    lastPanoYaw = yaw
                    lastPanoCaptureMs = nowPano
                    rootView.post {
                        tvPanoStatus.text = "Запис 360° (C): $cov% • Az:${yaw.roundToInt()}°"
                    }
                }
            }

            val nowNs = System.nanoTime()
            val dtMs = if (lastAnalysisNs > 0L) {
                ((nowNs - lastAnalysisNs) / 1_000_000.0).coerceIn(1.0, 1000.0)
            } else 0.0
            val instFps = if (dtMs > 1.0) (1000.0 / dtMs).coerceIn(1.0, 240.0) else 0.0
            lastAnalysisNs = nowNs

            val ffiHold = res[0] == 1
            val stmdCnt = res[1]
            val lgmdCnt = res[2]

            recordAnalysisSample(ffiHold, stmdCnt, lgmdCnt, pitch, roll, dtMs, instFps)

            if (chkVoiceTts.isChecked && lgmdCnt > 0) {
                onSpeakAssist("Увага, швидке зближення попереду")
            }
            if (chkAutoBw.isChecked && (lgmdCnt > 0 || stmdCnt > 0)) {
                val now = System.currentTimeMillis()
                if (now - lastAutoBwMs > 3500L) {
                    lastAutoBwMs = now
                    val reason = if (lgmdCnt > 0) "LGMD" else "STMD"
                    rootView.post { saveBwSnapshot(reason, stmdCnt, lgmdCnt) }
                }
            }

            val meanLuma = res.getOrElse(15) { 128 }
            rootView.post {
                if (nightPref == NightModePref.AUTO) {
                    evaluateNightMode(meanLuma, forceEval = false)
                }
                tvTelemetry.text = String.format(
                    "C-CORE • G:%.2f A:%.1f M:%.0fµT | P:%.0f° | S:%d L:%d | %s",
                    imu.optDouble("gyroMag", 0.0),
                    imu.optDouble("accMag", 0.0),
                    imu.optDouble("magNorm", 0.0),
                    pitch, stmdCnt, lgmdCnt,
                    if (!chkLptcFfi.isChecked) "FFI:OFF" else if (ffiHold) "FFI:HOLD" else "FFI:OK"
                )
                canvasView.invalidate()
            }
        } finally {
            image.close()
        }
    }

    private fun startProcessedVideoRecording() {
        val (w, h) = synchronized(camBitmapLock) {
            (camBitmap.width and 1.inv()) to (camBitmap.height and 1.inv())
        }
        if (w < 64 || h < 64) return
        synchronized(videoRecLock) {
            if (videoRecording) return
            try {
                val outDir = File(context.cacheDir, "logs").apply { mkdirs() }
                val outFile = File(outDir, "meganevra_proc_${w}x${h}_${System.currentTimeMillis()}.mp4")
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, (w * h * 6).coerceAtLeast(600_000))
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surf = codec.createInputSurface()
                val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                codec.start()

                videoCodec = codec
                videoMuxer = muxer
                videoInputSurface = surf
                videoOutFile = outFile
                videoRecW = w
                videoRecH = h
                recCodedW = 0
                recCodedH = 0
                recEncodeErrors = 0
                recLastEncodeError = ""
                recModulesSnapshot = getActiveModulesJson()
                recThermalSnapshot = HardwareSiliconProfiler.getCurrentThermalStatusName(context)
                videoTrackIndex = -1
                videoMuxerStarted = false
                videoStartNs = System.nanoTime()
                videoRecording = true

                rootView.post {
                    btnRecVideo.text = context.getString(R.string.cam_btn_stop_video)
                    (btnRecVideo.background as? GradientDrawable)?.setColor(Color.parseColor("#991b1b"))
                    tvPanoStatus.text = context.getString(R.string.cam_status_video_rec, w, h)
                }
                onLogTrace("NativeVideoRec", "start_lowres_rec", "${w}x${h}")
            } catch (e: Exception) {
                videoRecording = false
                rootView.post {
                    Toast.makeText(context, context.getString(R.string.cam_toast_video_err, e.message ?: "err"), Toast.LENGTH_SHORT).show()
                }
                onLogTrace("NativeVideoRec", "start_error", e.message ?: "err")
            }
        }
    }

    private fun drainVideoEncoderLocked(endOfStream: Boolean) {
        val codec = videoCodec ?: return
        val muxer = videoMuxer ?: return
        if (endOfStream) {
            try { codec.signalEndOfInputStream() } catch (_: Exception) {}
        }
        val deadlineNs = if (endOfStream) System.nanoTime() + 1_500_000_000L else 0L
        while (true) {
            if (endOfStream && System.nanoTime() > deadlineNs) {
                onLogTrace("NativeVideoRec", "eos_timeout", "1500ms")
                break
            }
            val outIdx = codec.dequeueOutputBuffer(videoBufferInfo, if (endOfStream) 10_000L else 0L)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
                continue
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!videoMuxerStarted) {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_WIDTH)) recCodedW = outFmt.getInteger(MediaFormat.KEY_WIDTH)
                    if (outFmt.containsKey(MediaFormat.KEY_HEIGHT)) recCodedH = outFmt.getInteger(MediaFormat.KEY_HEIGHT)
                    videoTrackIndex = muxer.addTrack(outFmt)
                    muxer.start()
                    videoMuxerStarted = true
                }
            } else if (outIdx >= 0) {
                val buf = codec.getOutputBuffer(outIdx)
                if (buf != null && videoBufferInfo.size > 0 && videoMuxerStarted &&
                    (videoBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                ) {
                    buf.position(videoBufferInfo.offset)
                    buf.limit(videoBufferInfo.offset + videoBufferInfo.size)
                    muxer.writeSampleData(videoTrackIndex, buf, videoBufferInfo)
                }
                codec.releaseOutputBuffer(outIdx, false)
                if ((videoBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        }
    }

    private fun encodeProcessedVideoFrame(res: IntArray) {
        synchronized(videoRecLock) {
            if (!videoRecording) return
            val surf = videoInputSurface ?: return
            try {
                val canvas = surf.lockHardwareCanvas()
                try {
                    val w = videoRecW.toFloat()
                    val h = videoRecH.toFloat()
                    val dst = RectF(0f, 0f, w, h)
                    synchronized(camBitmapLock) {
                        canvas.drawBitmap(camBitmap, null, dst, Paint().apply { isFilterBitmap = false })
                    }
                    val gridCols = if (res.size > 16 && res[16] == 24) 24 else 12
                    val gridRows = if (gridCols == 24) 16 else 8
                    val cw = w / gridCols.toFloat()
                    val ch = h / gridRows.toFloat()
                    val scaleTxt = (w / 360f).coerceIn(0.65f, 1.3f)
                    val sPaint = Paint().apply {
                        color = Color.parseColor("#fbbf24")
                        style = Paint.Style.STROKE
                        strokeWidth = 2f * scaleTxt
                    }
                    val lPaint = Paint().apply {
                        color = Color.parseColor("#f43f5e")
                        style = Paint.Style.STROKE
                        strokeWidth = 2.5f * scaleTxt
                    }
                    val tPaint = Paint().apply {
                        color = Color.parseColor("#fbbf24")
                        textSize = 11f * scaleTxt
                        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                        isAntiAlias = true
                    }
                    val ltPaint = Paint(tPaint).apply { color = Color.parseColor("#f43f5e") }
                    val stmdCount = res[1].coerceIn(0, 4)
                    for (k in 0 until stmdCount) {
                        val idx = res[3 + k * 2]
                        if (idx < 0) continue
                        val gx = idx % gridCols
                        val gy = idx / gridCols
                        val l = gx * cw + 2f
                        val t = gy * ch + 2f
                        canvas.drawRect(l, t, l + cw - 4f, t + ch - 4f, sPaint)
                        canvas.drawText("S#${k + 1}", l + 2f, (t - 2f).coerceAtLeast(10f), tPaint)
                    }
                    val lgmdCount = res[2].coerceIn(0, 2)
                    for (k in 0 until lgmdCount) {
                        val idx = res[11 + k * 2]
                        if (idx < 0) continue
                        val gx = idx % gridCols
                        val gy = idx / gridCols
                        val l = gx * cw
                        val t = gy * ch
                        canvas.drawRect(l, t, l + cw, t + ch, lPaint)
                        canvas.drawText("LGMD", l + 2f, (t + ch + 10f).coerceAtMost(h - 4f), ltPaint)
                    }
                    val hudBg = Paint().apply { color = Color.argb(170, 15, 23, 42) }
                    val hudH = 16f * scaleTxt
                    canvas.drawRect(0f, 0f, w, hudH, hudBg)
                    val ffiStr = if (!chkLptcFfi.isChecked) "OFF" else if (res[0] == 1) "HOLD" else "OK"
                    canvas.drawText(
                        "S:${res[1]} L:${res[2]} FFI:$ffiStr P:${latestPitch.roundToInt()}° ${videoRecW}x${videoRecH}",
                        4f, hudH - 4f * scaleTxt,
                        Paint(tPaint).apply { color = Color.parseColor("#38bdf8"); textSize = 9.5f * scaleTxt }
                    )
                } finally {
                    surf.unlockCanvasAndPost(canvas)
                }
                drainVideoEncoderLocked(false)
            } catch (e: Exception) {
                recEncodeErrors++
                recLastEncodeError = e.message ?: "encode_error"
                onLogTrace("NativeVideoRec", "encode_error", recLastEncodeError)
            }
        }
    }

    private fun stopProcessedVideoRecording() {
        val stopTapUtcMs = System.currentTimeMillis()
        var outFile: File? = null
        var w = 0
        var h = 0
        var cW = 0
        var cH = 0
        var errCnt = 0
        var lastErr = ""
        var modsSnap = JSONObject()
        var thermSnap = "NONE"
        synchronized(videoRecLock) {
            if (!videoRecording) return
            videoRecording = false
            outFile = videoOutFile
            w = videoRecW
            h = videoRecH
            try { drainVideoEncoderLocked(true) } catch (e: Exception) {
                recEncodeErrors++
                recLastEncodeError = e.message ?: "drain_error"
                onLogTrace("NativeVideoRec", "encode_error", recLastEncodeError)
            }
            cW = if (recCodedW > 0) recCodedW else w
            cH = if (recCodedH > 0) recCodedH else h
            errCnt = recEncodeErrors
            lastErr = recLastEncodeError
            modsSnap = recModulesSnapshot
            thermSnap = HardwareSiliconProfiler.getCurrentThermalStatusName(context)
            try { videoCodec?.stop() } catch (_: Exception) {}
            try { videoCodec?.release() } catch (_: Exception) {}
            try { if (videoMuxerStarted) videoMuxer?.stop() } catch (_: Exception) {}
            try { videoMuxer?.release() } catch (_: Exception) {}
            try { videoInputSurface?.release() } catch (_: Exception) {}
            videoCodec = null
            videoMuxer = null
            videoInputSurface = null
            videoOutFile = null
            videoMuxerStarted = false
        }
        rootView.post {
            btnRecVideo.text = context.getString(R.string.cam_btn_rec_video)
            (btnRecVideo.background as? GradientDrawable)?.setColor(Color.parseColor("#dc2626"))
            tvPanoStatus.text = "360° Панорама (C Core): готова до запису"
        }
        val f = outFile ?: return
        if (!f.exists() || f.length() == 0L) return
        thread(name = "MeganevraSaveMp4") {
            try {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                    put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MeganevraLogs")
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        f.inputStream().use { it.copyTo(out) }
                    }
                }
                rootView.post {
                    Toast.makeText(context, context.getString(R.string.cam_toast_video_saved, w, h, f.name), Toast.LENGTH_LONG).show()
                }
                val durMs = (System.nanoTime() - videoStartNs) / 1_000_000L
                val sz = f.length()
                val decodeOk = verifyMp4Decodable(f)
                val savedUtcMs = System.currentTimeMillis()
                val drainMs = (savedUtcMs - stopTapUtcMs).coerceAtLeast(0L)
                f.delete()
                val recObj = JSONObject().apply {
                    put("file", f.name)
                    put("preview_w", w)
                    put("preview_h", h)
                    put("coded_w", cW)
                    put("coded_h", cH)
                    put("bytes", sz)
                    put("dur_ms", durMs)
                    put("stop_tap_utc_ms", stopTapUtcMs)
                    put("saved_utc_ms", savedUtcMs)
                    put("drain_ms", drainMs)
                    put("encode_error_count", errCnt)
                    put("last_encode_error", lastErr)
                    put("decode_ok", decodeOk)
                    put("thermal_status", thermSnap)
                    put("modules", modsSnap)
                }
                synchronized(qaLock) { recordingsLog.add(recObj) }
                onLogTrace("NativeVideoRec", "saved_mp4", "${f.name},${sz}B,${durMs}ms,drain=${drainMs}ms,coded=${cW}x${cH},decode_ok=$decodeOk,err=$errCnt")
            } catch (e: Exception) {
                rootView.post {
                    Toast.makeText(context, context.getString(R.string.cam_toast_video_err, e.message ?: "err"), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun saveBwSnapshot(reason: String, stmdCnt: Int, lgmdCnt: Int) {
        val w = 640
        val h = 400
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val grayPaint = Paint().apply {
            colorFilter = android.graphics.ColorMatrixColorFilter(
                android.graphics.ColorMatrix().apply { setSaturation(0f) }
            )
            isFilterBitmap = false
        }
        c.drawBitmap(camBitmap, null, Rect(0, 0, w, h), grayPaint)
        val barPaint = Paint().apply { color = Color.argb(190, 0, 0, 0) }
        c.drawRect(0f, (h - 26).toFloat(), w.toFloat(), h.toFloat(), barPaint)
        val txtPaint = Paint().apply {
            color = Color.WHITE
            textSize = 15f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            isAntiAlias = true
        }
        c.drawText(
            "MEGANEVRA BW C-CORE • $reason • S:$stmdCnt L:$lgmdCnt • P:${latestPitch.roundToInt()}°",
            10f, (h - 8).toFloat(), txtPaint
        )
        onSavePngBitmap("meganevra_bw_c_${System.currentTimeMillis()}.png", out)
    }

    fun shutdown() {
        stopCamera()
        strobeHandler.removeCallbacks(strobeRunnable)
        strobeThread.quitSafely()
        strobeExecutor.shutdown()
        cameraExecutor.shutdown()
    }

    private inner class FovRenderView(ctx: Context) : View(ctx) {
        fun setNightRed(night: Boolean) {
            stmdPaint.color = Color.parseColor(if (night) "#ff6b6b" else "#fbbf24")
            txtPaint.color = Color.parseColor(if (night) "#ff6b6b" else "#fbbf24")
            lgmdPaint.color = Color.parseColor(if (night) "#ff1f1f" else "#f43f5e")
            lgmdTxtPaint.color = Color.parseColor(if (night) "#ff1f1f" else "#f43f5e")
            invalidate()
        }
        fun setBilinearFilter(enable: Boolean) {
            bmpPaint.isFilterBitmap = enable
            postInvalidate()
        }
        private val bmpPaint = Paint().apply { isFilterBitmap = true }
        private val stmdPaint = Paint().apply {
            color = Color.parseColor("#fbbf24")
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val lgmdPaint = Paint().apply {
            color = Color.parseColor("#f43f5e")
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        private val txtPaint = Paint().apply {
            color = Color.parseColor("#fbbf24")
            textSize = 26f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            isAntiAlias = true
        }
        private val lgmdTxtPaint = Paint().apply {
            color = Color.parseColor("#f43f5e")
            textSize = 26f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            isAntiAlias = true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val dst = RectF()
            val prevFilter = bmpPaint.isFilterBitmap
            synchronized(camBitmapLock) {
                if (nativeLowResPreview) {
                    val bw = camBitmap.width.toFloat().coerceAtMost(width.toFloat())
                    val bh = camBitmap.height.toFloat().coerceAtMost(height.toFloat())
                    val left = (width - bw) * 0.5f
                    val top = (height - bh) * 0.5f
                    dst.set(left, top, left + bw, top + bh)
                    bmpPaint.isFilterBitmap = false
                } else {
                    dst.set(0f, 0f, width.toFloat(), height.toFloat())
                }
                canvas.drawBitmap(camBitmap, null, dst, bmpPaint)
            }
            bmpPaint.isFilterBitmap = prevFilter

            val res = latestDetections
            val gridCols = if (res.size > 16 && res[16] == 24) 24 else 12
            val gridRows = if (gridCols == 24) 16 else 8
            val cw = dst.width() / gridCols.toFloat()
            val ch = dst.height() / gridRows.toFloat()
            val stmdCount = res[1].coerceIn(0, 4)
            for (k in 0 until stmdCount) {
                val idx = res[3 + k * 2]
                if (idx < 0) continue
                val gx = idx % gridCols
                val gy = idx / gridCols
                val l = dst.left + gx * cw + 4f
                val t = dst.top + gy * ch + 4f
                canvas.drawRect(l, t, l + cw - 8f, t + ch - 8f, stmdPaint)
                canvas.drawText("STMD#${k + 1}", l + 4f, (t - 6f).coerceAtLeast(dst.top + 20f), txtPaint)
            }
            val lgmdCount = res[2].coerceIn(0, 2)
            for (k in 0 until lgmdCount) {
                val idx = res[11 + k * 2]
                if (idx < 0) continue
                val gx = idx % gridCols
                val gy = idx / gridCols
                val l = dst.left + gx * cw
                val t = dst.top + gy * ch
                canvas.drawRect(l, t, l + cw, t + ch, lgmdPaint)
                canvas.drawText("LGMD LOOM", l + 4f, (t + ch + 24f).coerceAtMost(dst.bottom - 8f), lgmdTxtPaint)
            }
        }
    }

    private fun verifyMp4Decodable(file: File): Boolean {
        val ext = MediaExtractor()
        return try {
            ext.setDataSource(file.absolutePath)
            var hasVideo = false
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    ext.selectTrack(i)
                    hasVideo = ext.sampleTime >= 0L
                    break
                }
            }
            hasVideo
        } catch (_: Exception) {
            false
        } finally {
            try { ext.release() } catch (_: Exception) {}
        }
    }

    fun getActiveModulesJson(): JSONObject {
        val mask = getModulesMask()
        return JSONObject().apply {
            put("modules_mask", mask)
            put("modules_mask_max", "0x7F")
            put("LPTC", chkLptcFfi.isChecked)
            put("FFI", chkLptcFfi.isChecked)
            put("STMD", (mask and 1) != 0)
            put("MOD_ESTMD_ONOFF", (mask and 1) != 0)
            put("MOD_FINE_GRID_24X16", (mask and 2) != 0)
            put("MOD_LGMD_BILATERAL", (mask and 4) != 0)
            put("MOD_LGMD_BIOPHYS", (mask and 8) != 0)
        }
    }

    fun startPhase0Trial(trialId: String) {
        val (rotNow, accNow) = getRotAccCounts()
        val nowMs = System.currentTimeMillis()
        val mods = getActiveModulesJson()
        val allowed = HardwareSiliconProfiler.isAllowedPhase0Device()
        onLogTrace("Phase0QA", "device_gate", if (allowed) "PASS" else "NOT-RUN")
        synchronized(qaLock) {
            activeTrialId = trialId
            trialStartUtcMs = nowMs
            trialRotStart = rotNow
            trialAccStart = accNow
            trialFrames = 0
            trialFfiHoldFrames = 0
            trialSNonzeroFrames = 0
            trialLNonzeroFrames = 0
            trialPitchMin = latestPitch
            trialPitchMax = latestPitch
            trialRollMin = latestRoll
            trialRollMax = latestRoll
            trialDtMsSum = 0.0
            trialDtMsMax = 0.0
            trialDtMsCount = 0
            trialFpsSum = 0.0
            trialFpsCount = 0
            trialMinFps = 0.0
            trialModeIndex = currentModeIndex
            trialPreviewW = currentPreviewW
            trialPreviewH = currentPreviewH
            trialModules = mods
            winFrames = 0
            winSMax = 0
            winLMax = 0
            winFfiHold = 0
            winPitchLast = latestPitch
            winRollLast = latestRoll
            winDtMsLast = 0.0
            winFpsSum = 0.0
            winFpsCount = 0
        }
        onLogTrace("Phase0QA", "trial_begin", "id=$trialId,mode_index=$currentModeIndex,preview=${currentPreviewW}x${currentPreviewH},analysis=${analysisW}x${analysisH}")
        rootView.post {
            btnQaToggle.text = context.getString(R.string.qa_btn_stop)
            (btnQaToggle.background as? GradientDrawable)?.setColor(Color.parseColor("#dc2626"))
            tvQaStatus.text = context.getString(R.string.qa_status_running, trialId, 0)
        }
    }

    fun stopPhase0Trial() {
        val (rotEnd, accEnd) = getRotAccCounts()
        val endMs = System.currentTimeMillis()
        val thermal = HardwareSiliconProfiler.getCurrentThermalStatusName(context)
        val obj: JSONObject?
        val tId: String
        val outcomeStr: String
        synchronized(qaLock) {
            val id = activeTrialId ?: return
            tId = id
            activeTrialId = null
            if (winFrames > 0) {
                val avgWinFps = if (winFpsCount > 0) winFpsSum / winFpsCount else 0.0
                windowSamplesLog.add(JSONObject().apply {
                    put("t_end_utc_ms", endMs)
                    put("trial_id", id)
                    put("analysis_w", analysisW)
                    put("analysis_h", analysisH)
                    put("s_max", winSMax)
                    put("l_max", winLMax)
                    put("ffi_hold_frames", winFfiHold)
                    put("pitch_deg", java.lang.String.format(java.util.Locale.US, "%.2f", winPitchLast).toDouble())
                    put("roll_deg", java.lang.String.format(java.util.Locale.US, "%.2f", winRollLast).toDouble())
                    put("dt_ms", java.lang.String.format(java.util.Locale.US, "%.2f", winDtMsLast).toDouble())
                    put("fps", java.lang.String.format(java.util.Locale.US, "%.2f", avgWinFps).toDouble())
                    put("thermal_status", thermal)
                })
                if (windowSamplesLog.size > 600) windowSamplesLog.removeAt(0)
                winFrames = 0
            }
            val avgFps = if (trialFpsCount > 0) trialFpsSum / trialFpsCount else 0.0
            val minFps = if (trialFpsCount > 0) trialMinFps else 0.0
            val rotDelta = rotEnd - trialRotStart
            val accDelta = accEnd - trialAccStart
            val avgDtMs = if (trialDtMsCount > 0) trialDtMsSum / trialDtMsCount else 0.0
            val ffiHoldRatio = if (trialFrames > 0) trialFfiHoldFrames.toDouble() / trialFrames.toDouble() else 0.0
            val allowedDev = HardwareSiliconProfiler.isAllowedPhase0Device()
            outcomeStr = when {
                !allowedDev -> "NOT-RUN"
                trialFrames <= 0 && !id.startsWith("record_") -> "NOT-RUN"
                id.startsWith("static_ffi") -> if (trialFrames >= 100 && trialFfiHoldFrames == 0 && trialSNonzeroFrames == 0) "PASS" else "FAIL"
                id.startsWith("stmd_") -> if (trialSNonzeroFrames * 10 >= 8 * trialFrames) "PASS" else "FAIL"
                id == "tilt_fallback" -> if (rotDelta > 0) "NOT-RUN" else if (accDelta > 0 && (trialPitchMax - trialPitchMin) >= 50f) "PASS" else "FAIL"
                id == "lgmd_pan" -> if (trialLNonzeroFrames == 0 && thermal == "NONE") "PASS" else "FAIL"
                id == "lgmd_loom" -> if (trialLNonzeroFrames >= 1 && thermal == "NONE") "PASS" else "FAIL"
                id == "flicker_reject" -> if (trialFrames >= 60 && trialSNonzeroFrames * 20 <= trialFrames) "PASS" else "FAIL"
                id == "lgmd_biophys_fps_dip" -> if (trialLNonzeroFrames >= 1 && thermal == "NONE" && trialDtMsCount > 0) "PASS" else "FAIL"
                id == "self_motion_pan" -> "RECORDED"
                else -> "RECORDED"
            }
            obj = JSONObject().apply {
                put("id", id)
                put("mode_index", trialModeIndex)
                put("preview_w", trialPreviewW)
                put("preview_h", trialPreviewH)
                put("analysis_w", analysisW)
                put("analysis_h", analysisH)
                put("modules", trialModules)
                put("t_start_utc_ms", trialStartUtcMs)
                put("t_end_utc_ms", endMs)
                put("rot_events_start", trialRotStart)
                put("rot_events_end", rotEnd)
                put("rot_events_delta", rotDelta)
                put("acc_events_start", trialAccStart)
                put("acc_events_end", accEnd)
                put("acc_events_delta", accDelta)
                put("pitch_deg_min", java.lang.String.format(java.util.Locale.US, "%.2f", trialPitchMin).toDouble())
                put("pitch_deg_max", java.lang.String.format(java.util.Locale.US, "%.2f", trialPitchMax).toDouble())
                put("roll_deg_min", java.lang.String.format(java.util.Locale.US, "%.2f", trialRollMin).toDouble())
                put("roll_deg_max", java.lang.String.format(java.util.Locale.US, "%.2f", trialRollMax).toDouble())
                put("thermal_status", thermal)
                put("frames", trialFrames)
                put("ffi_hold_frames", trialFfiHoldFrames)
                put("ffi_hold_ratio", java.lang.String.format(java.util.Locale.US, "%.4f", ffiHoldRatio).toDouble())
                put("s_nonzero_frames", trialSNonzeroFrames)
                put("l_nonzero_frames", trialLNonzeroFrames)
                put("dt_ms_avg", java.lang.String.format(java.util.Locale.US, "%.2f", avgDtMs).toDouble())
                put("dt_ms_max", java.lang.String.format(java.util.Locale.US, "%.2f", trialDtMsMax).toDouble())
                put("avg_fps", java.lang.String.format(java.util.Locale.US, "%.2f", avgFps).toDouble())
                put("min_fps", java.lang.String.format(java.util.Locale.US, "%.2f", minFps).toDouble())
                put("clock", "analysis_pass")
                put("outcome", outcomeStr)
            }
            trialsLog.add(obj)
        }
        onLogTrace("Phase0QA", "trial_end", "id=$tId,outcome=$outcomeStr,frames=$trialFrames")
        rootView.post {
            btnQaToggle.text = context.getString(R.string.qa_btn_start)
            (btnQaToggle.background as? GradientDrawable)?.setColor(Color.parseColor("#0284c7"))
            tvQaStatus.text = context.getString(R.string.qa_status_done, tId, outcomeStr)
        }
    }

    private fun recordAnalysisSample(ffiHold: Boolean, stmdCnt: Int, lgmdCnt: Int, pitchDeg: Float, rollDeg: Float, dtMs: Double, instFps: Double) {
        val nowMs = System.currentTimeMillis()
        val thermal = HardwareSiliconProfiler.getCurrentThermalStatusName(context)
        var postFrames = -1
        var postTrialId = ""
        synchronized(qaLock) {
            val tId = activeTrialId ?: "unspecified"
            if (activeTrialId != null) {
                if (trialFrames == 0) {
                    trialPitchMin = pitchDeg
                    trialPitchMax = pitchDeg
                    trialRollMin = rollDeg
                    trialRollMax = rollDeg
                } else {
                    if (pitchDeg < trialPitchMin) trialPitchMin = pitchDeg
                    if (pitchDeg > trialPitchMax) trialPitchMax = pitchDeg
                    if (rollDeg < trialRollMin) trialRollMin = rollDeg
                    if (rollDeg > trialRollMax) trialRollMax = rollDeg
                }
                trialFrames++
                if (ffiHold) trialFfiHoldFrames++
                if (stmdCnt > 0) trialSNonzeroFrames++
                if (lgmdCnt > 0) trialLNonzeroFrames++
                if (dtMs > 0.0) {
                    trialDtMsSum += dtMs
                    trialDtMsCount++
                    if (dtMs > trialDtMsMax) trialDtMsMax = dtMs
                }
                if (instFps > 0.0) {
                    trialFpsSum += instFps
                    trialFpsCount++
                    if (trialMinFps == 0.0 || instFps < trialMinFps) trialMinFps = instFps
                }
                if (trialFrames % 15 == 0) {
                    postFrames = trialFrames
                    postTrialId = tId
                }
            }
            winFrames++
            if (stmdCnt > winSMax) winSMax = stmdCnt
            if (lgmdCnt > winLMax) winLMax = lgmdCnt
            if (ffiHold) winFfiHold++
            winPitchLast = pitchDeg
            winRollLast = rollDeg
            if (dtMs > 0.0) winDtMsLast = dtMs
            if (instFps > 0.0) {
                winFpsSum += instFps
                winFpsCount++
            }
            if (winFrames >= 10) {
                val avgWinFps = if (winFpsCount > 0) winFpsSum / winFpsCount else 0.0
                windowSamplesLog.add(JSONObject().apply {
                    put("t_end_utc_ms", nowMs)
                    put("trial_id", tId)
                    put("analysis_w", analysisW)
                    put("analysis_h", analysisH)
                    put("s_max", winSMax)
                    put("l_max", winLMax)
                    put("ffi_hold_frames", winFfiHold)
                    put("pitch_deg", java.lang.String.format(java.util.Locale.US, "%.2f", winPitchLast).toDouble())
                    put("roll_deg", java.lang.String.format(java.util.Locale.US, "%.2f", winRollLast).toDouble())
                    put("dt_ms", java.lang.String.format(java.util.Locale.US, "%.2f", winDtMsLast).toDouble())
                    put("fps", java.lang.String.format(java.util.Locale.US, "%.2f", avgWinFps).toDouble())
                    put("thermal_status", thermal)
                })
                if (windowSamplesLog.size > 600) windowSamplesLog.removeAt(0)
                winFrames = 0
                winSMax = 0
                winLMax = 0
                winFfiHold = 0
                winFpsSum = 0.0
                winFpsCount = 0
            }
        }
        if (postFrames > 0) {
            rootView.post {
                tvQaStatus.text = context.getString(R.string.qa_status_running, postTrialId, postFrames)
            }
        }
    }

    fun getPhase0TrialsJson(): JSONArray = synchronized(qaLock) {
        JSONArray().apply { trialsLog.forEach { put(it) } }
    }

    fun getPhase0WindowSamplesJson(): JSONArray = synchronized(qaLock) {
        JSONArray().apply { windowSamplesLog.forEach { put(it) } }
    }

    fun getPhase0RecordingsJson(): JSONArray = synchronized(qaLock) {
        JSONArray().apply { recordingsLog.forEach { put(it) } }
    }
}

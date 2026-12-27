package com.meganevra.dragonfly

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.*
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        init {
            System.loadLibrary("dragonfly_core")
        }
        private const val TRUSTED_PREFIX = "https://appassets.androidplatform.net/assets/"
        private const val TRUSTED_HOST = "appassets.androidplatform.net"
        private const val MOTION_GRID_SIZE = 96
        private const val MOTION_RESULT_SIZE = 15
        private const val MAX_MOTION_CELL_HITS = 36_000
        private const val MAX_UI_EVENTS = 500
        private const val MAX_DEBUG_TRACE = 500
        private const val APP_VERSION = "2.6.2"
        private const val APP_VERSION_CODE = 31
    }

    private lateinit var webView: WebView
    private lateinit var sensorManager: SensorManager
    private lateinit var assistSpeaker: OfflineAssistSpeaker
    private lateinit var voiceCommander: OfflineVoiceCommander
    private lateinit var rootLayout: LinearLayout
    private lateinit var topBar: LinearLayout
    private var gyroValues = floatArrayOf(0f, 0f, 0f)
    private var magValues = floatArrayOf(0f, 0f, 0f)
    private var linAccValues = floatArrayOf(0f, 0f, 0f)
    private var rotVectorValues = floatArrayOf(0f, 0f, 0f, 1f)
    private var imuOrientationDeg = floatArrayOf(0f, 0f, 0f) // yaw, pitch, roll
    private var gravityEst = floatArrayOf(0f, 0f, 0f)
    private var hasGravityEst = false
    private var gyroCount = 0
    private var magCount = 0
    private var accCount = 0
    private var rotCount = 0
    private var lastImuTsMs = 0L
    @Volatile private var activeTabId = "hw_test"
    private var pendingPermissionRequest: PermissionRequest? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingVoiceTraining = false
    private var voiceShouldResumeOnForeground = false
    private lateinit var nativeHwLogger: NativeHwTestLogger
    private lateinit var nativeCameraPanoView: NativeCameraPanoView
    private lateinit var nativeTuningView: NativeTuningView

    private val imagePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        fileChooserCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        fileChooserCallback = null
    }

    @Volatile
    private var isTrustedOriginLoaded = false

    private val uiEvents = CopyOnWriteArrayList<JSONObject>()
    private val debugTrace = CopyOnWriteArrayList<JSONObject>()
    private val prefs by lazy { getSharedPreferences("meganevra_connector", MODE_PRIVATE) }

    private fun isTrustedOrigin(uri: Uri?): Boolean =
        uri != null &&
            uri.scheme == "https" &&
            uri.host == TRUSTED_HOST &&
            uri.port == -1 &&
            uri.userInfo == null

    private fun isTrustedAssetUri(uri: Uri?): Boolean =
        isTrustedOrigin(uri) && uri?.encodedPath?.startsWith("/assets/") == true

    private fun isHardOfflineMode(): Boolean = prefs.getBoolean("hard_offline", false)
    private fun isFlagSecureEnabled(): Boolean = prefs.getBoolean("flag_secure", false)
    private fun getSavedVoiceKeyword(): String = prefs.getString("voice_keyword", "бабка") ?: "бабка"

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        recordDebugTrace("MainActivity", "camera_permission_result", "granted=$granted")
        if (granted) {
            pendingPermissionRequest?.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
            if (::nativeCameraPanoView.isInitialized && nativeCameraPanoView.rootView.visibility == View.VISIBLE) {
                nativeCameraPanoView.startCameraIfPermitted()
            }
        } else {
            pendingPermissionRequest?.deny()
        }
        pendingPermissionRequest = null
    }

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        recordDebugTrace("OfflineVoiceCommander", "audio_permission_result", "granted=$granted")
        if (granted) {
            voiceCommander.start(pendingVoiceTraining)
            if (::nativeCameraPanoView.isInitialized) {
                nativeCameraPanoView.setVoiceListeningUi(true)
            }
        } else {
            voiceShouldResumeOnForeground = false
            if (::nativeCameraPanoView.isInitialized) {
                nativeCameraPanoView.setVoiceListeningUi(false)
            }
            if (::webView.isInitialized) {
                webView.evaluateJavascript("window.__meganevraVoicePermissionDenied?.()", null)
            }
            if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                AlertDialog.Builder(this)
                    .setTitle("Дозвіл на мікрофон")
                    .setMessage("Android заблокував повторний запит мікрофона. Відкрийте Налаштування додатку та увімкніть дозвіл «Мікрофон».")
                    .setPositiveButton("Налаштування") { _, _ ->
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", packageName, null)
                        })
                    }
                    .setNegativeButton("Скасувати", null)
                    .show()
            } else {
                Toast.makeText(this, "Потрібен дозвіл на мікрофон для голосового керування", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun recordDebugTrace(module: String, event: String, detail: String = "") {
        if (debugTrace.size >= MAX_DEBUG_TRACE) {
            try { debugTrace.removeAt(0) } catch (_: Exception) {}
        }
        val obj = JSONObject().apply {
            put("ts_ms", System.currentTimeMillis())
            put("module", OfflineSecurityPolicy.sanitizePromptOrText(module, 48))
            put("event", OfflineSecurityPolicy.sanitizePromptOrText(event, 64))
            if (detail.isNotBlank()) {
                put("detail", OfflineSecurityPolicy.sanitizePromptOrText(detail, 240))
            }
        }
        debugTrace.add(obj)
    }

    private fun recordNativeUiEvent(source: String, action: String, target: String, detail: String = "") {
        if (uiEvents.size >= MAX_UI_EVENTS) {
            try {
                uiEvents.removeAt(0)
            } catch (_: Exception) {}
        }
        val obj = JSONObject().apply {
            put("ts_ms", System.currentTimeMillis())
            put("source", source)
            put("action", action)
            put("target", target)
            if (detail.isNotBlank()) put("detail", detail)
        }
        uiEvents.add(obj)
    }

    private fun dispatchVoiceTranscriptToJs(rawText: String, isTraining: Boolean) {
        recordDebugTrace("OfflineVoiceCommander", if (isTraining) "training_sample" else "voice_transcript", rawText)
        val escaped = JSONObject.quote(rawText)
        runOnUiThread {
            val handledNative = !isTraining &&
                ::nativeCameraPanoView.isInitialized &&
                nativeCameraPanoView.rootView.visibility == View.VISIBLE &&
                nativeCameraPanoView.handleVoiceCommand(rawText, getSavedVoiceKeyword())
            if (!handledNative && isTrustedOriginLoaded) {
                webView.evaluateJavascript(
                    "if(window.__meganevraOnVoiceTranscript){window.__meganevraOnVoiceTranscript($escaped, $isTraining);}",
                    null
                )
            }
        }
    }

    private fun buildDebugBundleJson(extraJsPayload: String = ""): JSONObject {
        val eventsArr = JSONArray().apply { uiEvents.forEach { put(it) } }
        val traceArr = JSONArray().apply { debugTrace.forEach { put(it) } }
        val securityState = JSONObject().apply {
            put("filter_touches_when_obscured", rootLayout.filterTouchesWhenObscured)
            put("accessibility_data_sensitive", true)
            put("flag_secure", isFlagSecureEnabled())
            put("hard_offline_mode", isHardOfflineMode())
            put("sustained_performance_mode", true)
            put("keep_screen_on", true)
        }
        val socName = HardwareSiliconProfiler.getSocName()
        val allowedDev = HardwareSiliconProfiler.isAllowedPhase0Device()
        val trialsArr = if (::nativeCameraPanoView.isInitialized) nativeCameraPanoView.getPhase0TrialsJson() else JSONArray()
        val winArr = if (::nativeCameraPanoView.isInitialized) nativeCameraPanoView.getPhase0WindowSamplesJson() else JSONArray()
        val recArr = if (::nativeCameraPanoView.isInitialized) nativeCameraPanoView.getPhase0RecordingsJson() else JSONArray()

        val missingGates = JSONArray()
        if (Build.MODEL.isBlank()) missingGates.put("device.model")
        if (socName.isBlank()) missingGates.put("device.soc")
        var hasValidTrial = false
        for (i in 0 until trialsArr.length()) {
            val t = trialsArr.optJSONObject(i) ?: continue
            if (t.optInt("frames", 0) > 0 && t.optString("clock") == "analysis_pass") {
                hasValidTrial = true
                break
            }
        }
        if (!hasValidTrial) missingGates.put("trials[frames>0,clock=analysis_pass]")
        for (i in 0 until recArr.length()) {
            val r = recArr.optJSONObject(i) ?: continue
            if (!r.has("drain_ms") || !r.has("encode_error_count")) {
                missingGates.put("recordings[drain_ms,encode_error_count]")
                break
            }
        }
        val bundleComplete = missingGates.length() == 0
        val jsPayloadBytes = extraJsPayload.toByteArray(Charsets.UTF_8).size
        val jsPayloadStatus = if (extraJsPayload.isBlank()) "empty" else "merged"

        return JSONObject().apply {
            put("schema", "meganevra.phase0/1")
            put("core_patches", JSONObject().apply {
                put("module_mask_max", "0x7F")
                put("estmd_flicker_corr_gate", true)
                put("biophys_live_dt_ms", true)
            })
            put("app_version", APP_VERSION)
            put("version_code", APP_VERSION_CODE)
            put("timestamp_utc_ms", System.currentTimeMillis())
            put("device", JSONObject().apply {
                put("manufacturer", Build.MANUFACTURER)
                put("model", Build.MODEL)
                put("soc", socName)
                put("android_sdk", Build.VERSION.SDK_INT)
                put("allowed_phase0_target", allowedDev)
            })
            put("export", JSONObject().apply {
                put("js_payload_status", jsPayloadStatus)
                put("js_payload_bytes", jsPayloadBytes)
                put("bundle_complete", bundleComplete)
                put("missing_gates", missingGates)
            })
            put("trials", trialsArr)
            put("window_samples", winArr)
            put("recordings", recArr)
            put("silicon_and_thermal", HardwareSiliconProfiler.getSiliconTelemetryJson(this@MainActivity, isHardOfflineMode()))
            put("security_hardening_state", securityState)
            put("security_audit_log", OfflineSecurityPolicy.getAuditLogJsonArray())
            put("tts_assist_debug", assistSpeaker.getDebugStateJson())
            put("voice_commander_debug", voiceCommander.getDebugStateJson().apply {
                put("trained_keyword", getSavedVoiceKeyword())
            })
            put("native_sensors", JSONObject().apply {
                put("gyro_events", gyroCount)
                put("mag_events", magCount)
                put("acc_events", accCount)
                put("rot_events", rotCount)
                put("gyro_rad_s", JSONArray(gyroValues.toList()))
                put("mag_uT", JSONArray(magValues.toList()))
                put("lin_acc_m_s2", JSONArray(linAccValues.toList()))
                put("imu_orientation_deg", JSONArray(imuOrientationDeg.toList()))
            })
            if (extraJsPayload.isNotBlank()) {
                try {
                    put("js_module_debug", JSONObject(extraJsPayload))
                } catch (_: Exception) {
                    put("js_module_debug_raw", OfflineSecurityPolicy.sanitizePromptOrText(extraJsPayload, 512))
                }
            }
            put("debug_trace", traceArr)
            put("user_interactions", eventsArr)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        assistSpeaker = OfflineAssistSpeaker(this)
        voiceCommander = OfflineVoiceCommander(
            this,
            onTranscript = { text, isTrain -> dispatchVoiceTranscriptToJs(text, isTrain) },
            onStateChanged = { active, detail ->
                recordDebugTrace("OfflineVoiceCommander", "state_changed", "active=$active,detail=$detail")
                if (::nativeCameraPanoView.isInitialized) {
                    nativeCameraPanoView.updateVoiceEngineStatus(
                        "AI Голос: $detail | TTS: uk-UA"
                    )
                }
            }
        )

        voiceCommander.setHardOffline(isHardOfflineMode())
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        HardwareSiliconProfiler.setSustainedPerformance(window, true)
        recordDebugTrace("HardwareSiliconProfiler", "sustained_performance_init", "enabled=true")

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
        }

        OfflineSecurityPolicy.applyWindowHardening(
            rootLayout,
            window,
            isFlagSecureEnabled()
        )
        recordDebugTrace(
            "OfflineSecurityPolicy",
            "window_hardening_applied",
            "flagSecure=${isFlagSecureEnabled()},hardOffline=${isHardOfflineMode()}"
        )

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 10, 12, 10)
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        val btn3d = Button(this).apply {
            text = "3D FOV"
            textSize = 10f
            setOnClickListener {
                recordNativeUiEvent("native_topbar", "navigate", "btn3d", "dragonfly_fov_3d.html")
                recordDebugTrace("Navigation", "show_3d_fov", "dragonfly_fov_3d.html")
                activeTabId = "3d_fov_html"
                nativeHwLogger.setVisible(false)
                nativeCameraPanoView.setVisible(false)
                nativeTuningView.setVisible(false)
                webView.onResume()
                if (isTrustedOriginLoaded) {
                    webView.evaluateJavascript("window.__meganevraPaused = false;", null)
                }
                webView.visibility = View.VISIBLE
                if (webView.url == null) webView.loadUrl("${TRUSTED_PREFIX}dragonfly_fov_3d.html")
            }
        }
        fun releaseWebViewCamera(): Boolean {
            val wasWebVisible = webView.visibility == View.VISIBLE
            if (isTrustedOriginLoaded) {
                webView.evaluateJavascript(
                    "(function(){try{window.__meganevraPaused=true;if(window.__meganevraStopHtmlCamera){window.__meganevraStopHtmlCamera();}if(window.camStream){window.camStream.getTracks().forEach(function(t){t.stop();});window.camStream=null;}document.querySelectorAll('video').forEach(function(v){if(v.srcObject){v.srcObject.getTracks().forEach(function(t){t.stop();});v.srcObject=null;}});}catch(e){}})();",
                    null
                )
            }
            webView.onPause()
            return wasWebVisible
        }
        val btnCamPano = Button(this).apply {
            text = "Камера"
            textSize = 10f
            setOnClickListener {
                recordNativeUiEvent("native_topbar", "navigate", "btnCamPano", "NativeCameraPanoView")
                recordDebugTrace("Navigation", "show_native_cam_pano", "NativeCameraPanoView")
                val wasWeb = releaseWebViewCamera()
                webView.visibility = View.GONE
                activeTabId = "c_core_cam"
                nativeHwLogger.setVisible(false)
                nativeTuningView.setVisible(false)
                if (wasWeb) {
                    webView.postDelayed({ nativeCameraPanoView.setVisible(true) }, 180L)
                } else {
                    nativeCameraPanoView.setVisible(true)
                }
            }
        }
        val btnTuning = Button(this).apply {
            text = "Тюнінг"
            textSize = 10f
            setOnClickListener {
                recordNativeUiEvent("native_topbar", "navigate", "btnTuning", "NativeTuningView")
                recordDebugTrace("Navigation", "show_native_tuning", "NativeTuningView")
                releaseWebViewCamera()
                webView.visibility = View.GONE
                activeTabId = "tuning"
                nativeHwLogger.setVisible(false)
                nativeCameraPanoView.setVisible(false)
                nativeTuningView.setVisible(true)
            }
        }
        val btnTest = Button(this).apply {
            text = "Тест"
            textSize = 10f
            setOnClickListener {
                recordNativeUiEvent("native_topbar", "navigate", "btnTest", "NativeHwTestLogger")
                recordDebugTrace("Navigation", "show_native_hw_logger", "NativeHwTestLogger")
                releaseWebViewCamera()
                webView.visibility = View.GONE
                activeTabId = "hw_test"
                nativeCameraPanoView.setVisible(false)
                nativeTuningView.setVisible(false)
                nativeHwLogger.setVisible(true)
            }
        }
        val btnConnector = Button(this).apply {
            text = "Офлайн"
            textSize = 10f
            setOnClickListener {
                recordNativeUiEvent("native_topbar", "open_dialog", "btnConnector")
                showConnectorDialog()
            }
        }

        val lpBtn = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = 4
        }
        topBar.addView(btn3d, lpBtn)
        topBar.addView(btnCamPano, lpBtn)
        topBar.addView(btnTuning, lpBtn)
        topBar.addView(btnTest, lpBtn)
        topBar.addView(btnConnector, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        webView = WebView(this).apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            filterTouchesWhenObscured = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (!isTrustedAssetUri(uri)) {
                    OfflineSecurityPolicy.recordAudit("webview_blocked_url", uri.toString())
                    recordDebugTrace("WebViewSecurity", "blocked_untrusted_request", uri.toString())
                    return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), null)
                }
                return assetLoader.shouldInterceptRequest(uri)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return !isTrustedAssetUri(request.url)
            }

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                return !isTrustedAssetUri(Uri.parse(url))
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                isTrustedOriginLoaded = isTrustedAssetUri(url?.let(Uri::parse))
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isTrustedOriginLoaded = isTrustedAssetUri(url?.let(Uri::parse))
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (!isTrustedOriginLoaded) {
                    filePathCallback?.onReceiveValue(null)
                    return false
                }
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                imagePickerLauncher.launch("image/*")
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    if (!isTrustedOriginLoaded || !isTrustedOrigin(request.origin)) {
                        request.deny()
                        return@runOnUiThread
                    }
                    if (request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
                        if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                            == PackageManager.PERMISSION_GRANTED
                        ) {
                            request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                        } else {
                            pendingPermissionRequest = request
                            cameraPermLauncher.launch(Manifest.permission.CAMERA)
                        }
                    } else {
                        request.deny()
                    }
                }
            }
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        rootLayout.addView(topBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        nativeHwLogger = NativeHwTestLogger(
            context = this,
            getImuJson = { nativeGetImuJson() },
            getSiliconJson = { HardwareSiliconProfiler.getSiliconTelemetryJson(this, isHardOfflineMode()) },
            getUiEventCount = { uiEvents.size },
            onExportJson = { json -> saveAndShareJson("meganevra_hw_${System.currentTimeMillis()}.json", json, false) },
            onPushGitHub = { json -> uploadToGitHub("meganevra_hw_${System.currentTimeMillis()}.json", json) },
            onSendDrive = { json -> saveAndShareJson("meganevra_hw_${System.currentTimeMillis()}.json", json, true) },
            onExportDebug = { exportDebugBundle("") },
            onLogTrace = { tag, act, det -> recordDebugTrace(tag, act, det) }
        )
        nativeCameraPanoView = NativeCameraPanoView(
            context = this,
            lifecycleOwner = this,
            getImuJson = { nativeGetImuJson() },
            processYuvNative = { y, u, v, w, h, ys, uvs, uvps, rot, bmp, flags ->
                nativeProcessCameraYuv(y, u, v, w, h, ys, uvs, uvps, rot, bmp, flags)
            },
            panoResetNative = { nativePanoReset() },
            panoCaptureNative = { y, u, v, w, h, ys, uvs, uvps, rot, yaw, pitch ->
                nativePanoCaptureYuvFrame(y, u, v, w, h, ys, uvs, uvps, rot, yaw, pitch)
            },
            panoAssembleNative = { bmp, applyDragonfly ->
                nativePanoAssembleAndConvert(bmp, applyDragonfly)
            },
            onSavePngBitmap = { fname, bmp -> saveBitmapPng(fname, bmp) },
            onRequestCameraPermission = { cameraPermLauncher.launch(Manifest.permission.CAMERA) },
            onToggleVoice = {
                if (voiceCommander.isListening) {
                    voiceShouldResumeOnForeground = false
                    voiceCommander.stop()
                    false
                } else {
                    pendingVoiceTraining = false
                    voiceShouldResumeOnForeground = true
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED
                    ) {
                        voiceCommander.start(false)
                        true
                    } else {
                        audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        false
                    }
                }
            },
            onSpeakAssist = { msg -> assistSpeaker.speakRateLimited(msg, tabId = activeTabId) },
            onNightModeChanged = { night -> applyGlobalNightTheme(night) },
            onLogTrace = { tag, act, det -> recordDebugTrace(tag, act, det) },
            getModulesMask = { nativeGetDetectorModules() },
            getRotAccCounts = { rotCount to accCount },
            onExportDebugBundle = { exportDebugBundle() }
        )
        prefs.getString("detector_params_v1", null)?.let { csv ->
            val parsed = csv.split(',').mapNotNull { it.toFloatOrNull() }
            if (parsed.size == 12) nativeSetDetectorParams(parsed.toFloatArray())
        }
        val savedModules = prefs.getInt("detector_modules_v1", 0x07)
        nativeSetDetectorModules(savedModules)
        prefs.getString("video_cfg_v1", null)?.let { csv ->
            val parsed = csv.split(',').mapNotNull { it.toFloatOrNull() }
            if (parsed.size == 8) {
                val arr = parsed.toFloatArray()
                nativeSetVideoConfig(arr)
                nativeCameraPanoView.applyVideoConfig(arr)
            }
        }
        nativeTuningView = NativeTuningView(
            context = this,
            getParamsNative = { nativeGetDetectorParams() },
            setParamsNative = { arr -> nativeSetDetectorParams(arr) },
            onPersistParams = { arr ->
                prefs.edit().putString("detector_params_v1", arr.joinToString(",")).apply()
            },
            getModulesNative = { nativeGetDetectorModules() },
            setModulesNative = { mask -> nativeSetDetectorModules(mask) },
            onPersistModules = { mask ->
                prefs.edit().putInt("detector_modules_v1", mask).apply()
            },
            getVideoConfigNative = { nativeGetVideoConfig() },
            setVideoConfigNative = { arr -> nativeSetVideoConfig(arr) },
            onPersistVideoConfig = { arr ->
                prefs.edit().putString("video_cfg_v1", arr.joinToString(",")).apply()
            },
            onVideoConfigApplied = { arr -> nativeCameraPanoView.applyVideoConfig(arr) },
            getVoiceKeyword = { getSavedVoiceKeyword() },
            setVoiceKeyword = { kw ->
                val clean = OfflineSecurityPolicy.sanitizePromptOrText(kw, 48).lowercase().ifBlank { "бабка" }
                prefs.edit().putString("voice_keyword", clean).apply()
                recordDebugTrace("OfflineVoiceCommander", "keyword_saved", clean)
            },
            onExportDebug = { exportDebugBundle() },
            onLogTrace = { tag, act, det -> recordDebugTrace(tag, act, det) }
        )
        val contentContainer = FrameLayout(this).apply {
            addView(webView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            addView(nativeCameraPanoView.rootView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            addView(nativeTuningView.rootView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            addView(nativeHwLogger.rootView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        rootLayout.addView(contentContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        setContentView(rootLayout)
        recordNativeUiEvent("app_lifecycle", "launch", "MainActivity", "v$APP_VERSION")
        recordDebugTrace("MainActivity", "app_launch", "v$APP_VERSION")
        webView.visibility = View.GONE
        nativeHwLogger.setVisible(true)
        webView.loadUrl("${TRUSTED_PREFIX}dragonfly_fov_3d.html")
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && isTrustedOriginLoaded) {
            recordNativeUiEvent("hardware_key", "volume_down_assist", "BoxAssist")
            recordDebugTrace("OfflineAssistSpeaker", "volume_down_triggered", "BoxAssist")
            webView.evaluateJavascript(
                "if(window.__meganevraVolumeAssist){window.__meganevraVolumeAssist();}else{'fallback';}"
            ) { res ->
                if (res == "\"fallback\"" || res == "null") {
                    val silicon = HardwareSiliconProfiler.getSiliconTelemetryJson(this, isHardOfflineMode())
                    assistSpeaker.speakImmediate(
                        "Система готова. Температура ${silicon.optString("thermal_status", "OK")}."
                    )
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun applyGlobalNightTheme(night: Boolean) {
        runOnUiThread {
            rootLayout.setBackgroundColor(Color.parseColor(if (night) "#090000" else "#0B1120"))
            topBar.setBackgroundColor(Color.parseColor(if (night) "#1A0000" else "#0F172A"))
            for (i in 0 until topBar.childCount) {
                (topBar.getChildAt(i) as? Button)?.setTextColor(
                    Color.parseColor(if (night) "#FF4D4D" else "#F8FAFC")
                )
            }
            if (::nativeTuningView.isInitialized) {
                nativeTuningView.rootView.setBackgroundColor(Color.parseColor(if (night) "#090000" else "#0B1120"))
            }
            if (::nativeHwLogger.isInitialized) {
                nativeHwLogger.rootView.setBackgroundColor(Color.parseColor(if (night) "#090000" else "#0B1120"))
            }
            recordDebugTrace("NightTheme", "applied", "nightRed=$night")
        }
    }

    private fun showConnectorDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 8)
        }
        val chkHardOffline = CheckBox(this).apply {
            text = "Жорсткий офлайн-режим (блокувати мережу)"
            isChecked = isHardOfflineMode()
        }
        val chkFlagSecure = CheckBox(this).apply {
            text = "FLAG_SECURE (блокувати скріншоти)"
            isChecked = isFlagSecureEnabled()
        }
        val repoInput = EditText(this).apply {
            hint = "owner/repo (напр. vlevchuk2/Meganevra)"
            setText(prefs.getString("gh_repo", "vlevchuk2/Meganevra"))
        }
        val tokenInput = EditText(this).apply {
            hint = "GitHub Token (ghp_...)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("gh_token", ""))
        }
        layout.addView(chkHardOffline)
        layout.addView(chkFlagSecure)
        layout.addView(repoInput)
        layout.addView(tokenInput)

        AlertDialog.Builder(this)
            .setTitle("Безпека та GitHub Конектор")
            .setMessage("Захист від клікджекінгу активний. Токен зберігається лише локально.")
            .setView(layout)
            .setPositiveButton("Зберегти") { _, _ ->
                val repoVal = repoInput.text.toString().trim().ifBlank { "vlevchuk2/Meganevra" }
                val hardOff = chkHardOffline.isChecked
                val flagSec = chkFlagSecure.isChecked
                prefs.edit()
                    .putBoolean("hard_offline", hardOff)
                    .putBoolean("flag_secure", flagSec)
                    .putString("gh_repo", repoVal)
                    .putString("gh_token", tokenInput.text.toString().trim())
                    .apply()
                voiceCommander.setHardOffline(hardOff)
                OfflineSecurityPolicy.applyWindowHardening(rootLayout, window, flagSec)
                OfflineSecurityPolicy.recordAudit("security_settings_saved", "hardOffline=$hardOff,flagSecure=$flagSec")
                recordDebugTrace("OfflineSecurityPolicy", "settings_updated", "hardOffline=$hardOff,flagSecure=$flagSec")
                recordNativeUiEvent("native_dialog", "save_connector", "gh_connector", "offline=$hardOff")
                Toast.makeText(this, "Налаштування збережено (Офлайн: $hardOff)", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        val linAcc = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        linAcc?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        if (voiceShouldResumeOnForeground &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            voiceCommander.start(pendingVoiceTraining)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
        assistSpeaker.stop()
        voiceShouldResumeOnForeground = voiceShouldResumeOnForeground || voiceCommander.isListening
        voiceCommander.stop()
        if (::nativeCameraPanoView.isInitialized) {
            nativeCameraPanoView.setVoiceListeningUi(false)
        }
        nativeResetMotionGrid()
    }

    override fun onDestroy() {
        if (::nativeCameraPanoView.isInitialized) {
            nativeCameraPanoView.shutdown()
        }
        voiceCommander.stop()
        assistSpeaker.shutdown()
        super.onDestroy()
    }

    private external fun nativeUpdateGyro(gx: Float, gy: Float, gz: Float, tsMs: Long)
    private external fun nativeUpdateMag(mx: Float, my: Float, mz: Float, tsMs: Long)
    private external fun nativeUpdateLinAcc(ax: Float, ay: Float, az: Float, tsMs: Long)
    private external fun nativeUpdateRotVec(x: Float, y: Float, z: Float, w: Float, tsMs: Long)
    private external fun nativeUpdateAccPitchRoll(pitchDeg: Float, rollDeg: Float, tsMs: Long)
    private external fun nativeGetImuJson(): String
    private external fun nativeProcessMotionGrid(cellHits96: IntArray, useLptcFfi: Int, useLgmd: Int): IntArray
    private external fun nativeResetMotionGrid()
    private external fun nativeProcessCameraYuv(
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        srcW: Int, srcH: Int, yStride: Int, uvStride: Int, uvPixStride: Int,
        rotDeg: Int, outBitmap: Bitmap, flags: Int
    ): IntArray
    private external fun nativePanoReset()
    private external fun nativePanoCaptureYuvFrame(
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        srcW: Int, srcH: Int, yStride: Int, uvStride: Int, uvPixStride: Int,
        rotDeg: Int, yawDeg: Float, pitchDeg: Float
    ): Int
    private external fun nativePanoAssembleAndConvert(outBitmap: Bitmap, applyDragonfly: Int): IntArray
    private external fun nativeSetDetectorParams(params12: FloatArray)
    private external fun nativeGetDetectorParams(): FloatArray
    private external fun nativeSetVideoConfig(cfg8: FloatArray)
    private external fun nativeGetVideoConfig(): FloatArray
    private external fun nativeSetDetectorModules(mask: Int)
    private external fun nativeGetDetectorModules(): Int

    override fun onSensorChanged(event: SensorEvent) {
        lastImuTsMs = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                gyroValues = event.values.clone()
                gyroCount++
                nativeUpdateGyro(gyroValues[0], gyroValues[1], gyroValues[2], lastImuTsMs)
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                magValues = event.values.clone()
                magCount++
                nativeUpdateMag(magValues[0], magValues[1], magValues[2], lastImuTsMs)
            }
            Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_ACCELEROMETER -> {
                if (event.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION) {
                    linAccValues = event.values.clone()
                } else {
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    if (!hasGravityEst) {
                        gravityEst[0] = ax
                        gravityEst[1] = ay
                        gravityEst[2] = az
                        hasGravityEst = true
                    } else {
                        gravityEst[0] = 0.85f * gravityEst[0] + 0.15f * ax
                        gravityEst[1] = 0.85f * gravityEst[1] + 0.15f * ay
                        gravityEst[2] = 0.85f * gravityEst[2] + 0.15f * az
                    }
                    linAccValues[0] = ax - gravityEst[0]
                    linAccValues[1] = ay - gravityEst[1]
                    linAccValues[2] = az - gravityEst[2]
                    if (rotCount == 0) {
                        val gx = gravityEst[0].toDouble()
                        val gy = gravityEst[1].toDouble()
                        val gz = gravityEst[2].toDouble()
                        val gNorm = kotlin.math.sqrt(gx * gx + gy * gy + gz * gz)
                        if (gNorm > 1.0) {
                            val horiz = kotlin.math.sqrt(gx * gx + gz * gz)
                            val pitchDeg = Math.toDegrees(kotlin.math.atan2(-gy, horiz)).toFloat().coerceIn(-85f, 85f)
                            val rollDeg = Math.toDegrees(kotlin.math.atan2(-gx, gz)).toFloat().coerceIn(-85f, 85f)
                            imuOrientationDeg[1] = pitchDeg
                            imuOrientationDeg[2] = rollDeg
                            nativeUpdateAccPitchRoll(pitchDeg, rollDeg, lastImuTsMs)
                        }
                    }
                }
                accCount++
                nativeUpdateLinAcc(linAccValues[0], linAccValues[1], linAccValues[2], lastImuTsMs)
            }
            Sensor.TYPE_LIGHT -> {
                if (::nativeCameraPanoView.isInitialized && event.values.isNotEmpty()) {
                    nativeCameraPanoView.updateAmbientLux(event.values[0])
                }
            }
            Sensor.TYPE_ROTATION_VECTOR -> {
                rotVectorValues = event.values.clone()
                rotCount++
                val rotMat = FloatArray(9)
                val orient = FloatArray(3)
                SensorManager.getRotationMatrixFromVector(rotMat, rotVectorValues)
                SensorManager.getOrientation(rotMat, orient)
                val yawDeg = ((Math.toDegrees(orient[0].toDouble()) + 360.0) % 360.0).toFloat()
                val pitchDeg = Math.toDegrees(orient[1].toDouble()).toFloat()
                val rollDeg = Math.toDegrees(orient[2].toDouble()).toFloat()
                imuOrientationDeg[0] = yawDeg
                imuOrientationDeg[1] = pitchDeg.coerceIn(-85f, 85f)
                imuOrientationDeg[2] = rollDeg.coerceIn(-85f, 85f)
                val wVal = if (rotVectorValues.size >= 4) rotVectorValues[3] else 1f
                nativeUpdateRotVec(rotVectorValues[0], rotVectorValues[1], rotVectorValues[2], wVal, lastImuTsMs)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun exportDebugBundle(extraJsPayload: String = "") {
        val status = if (extraJsPayload.isBlank()) "empty" else "merged"
        recordDebugTrace("DebugExport", "export_bundle_triggered", "js_payload_status=$status,jsPayloadLen=${extraJsPayload.length}")
        val obj = buildDebugBundleJson(extraJsPayload)
        val expObj = obj.optJSONObject("export")
        val complete = expObj?.optBoolean("bundle_complete", false) ?: false
        if (!complete) {
            val missing = expObj?.optJSONArray("missing_gates")?.toString() ?: "unknown"
            Toast.makeText(this, getString(R.string.qa_toast_incomplete, missing), Toast.LENGTH_LONG).show()
        }
        saveAndShareJson("meganevra_v${APP_VERSION_CODE}_debug_${System.currentTimeMillis()}.json", obj.toString(2), false)
    }

    private fun writeLogFile(filename: String, jsonContent: String): File {
        val safeFilename = OfflineSecurityPolicy.sanitizePromptOrText(filename, 120)
            .replace(Regex("[^A-Za-z0-9_.-]"), "_")
            .ifBlank { "meganevra_log.json" }
        val content = jsonContent.toByteArray(Charsets.UTF_8)
        val cacheDir = File(cacheDir, "logs").apply { mkdirs() }
        val cacheFile = File(cacheDir, safeFilename).apply { writeBytes(content) }
        try {
            writeDownloadsFile(safeFilename, "application/json", content)
        } catch (e: Exception) {
            recordDebugTrace("FileExport", "downloads_write_failed", e.message ?: "error")
        }
        return cacheFile
    }

    private fun writeDownloadsFile(filename: String, mimeType: String, bytes: ByteArray): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, filename)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MeganevraLogs")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw java.io.IOException("Не вдалося створити файл у Downloads/MeganevraLogs")
        try {
            val output = contentResolver.openOutputStream(uri)
                ?: throw java.io.IOException("Не вдалося відкрити файл у Downloads/MeganevraLogs")
            output.use { it.write(bytes) }
            return uri
        } catch (error: Exception) {
            try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            throw error
        }
    }

    private fun saveBitmapPng(filename: String, bmp: Bitmap) {
        val safeName = filename.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(120)
            .ifBlank { "meganevra_c_${System.currentTimeMillis()}.png" }
        val copyBmp = bmp.copy(Bitmap.Config.ARGB_8888, false) ?: bmp
        thread(name = "MeganevraPngSave") {
            try {
                val baos = ByteArrayOutputStream()
                copyBmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                val bytes = baos.toByteArray()
                recordDebugTrace("NativeBitmapExport", "save_bitmap_png", "file=$safeName,bytes=${bytes.size}")
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, "image/png")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MeganevraLogs")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                }
                if (safeName.contains("pano")) {
                    val cDir = File(cacheDir, "logs").apply { mkdirs() }
                    val cFile = File(cDir, safeName).apply { writeBytes(bytes) }
                    val shareUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", cFile)
                    runOnUiThread {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "image/png"
                            putExtra(Intent.EXTRA_STREAM, shareUri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(intent, "Експорт 360° панорами (C-Core)"))
                        Toast.makeText(this, "360° панорама: Downloads/MeganevraLogs/$safeName", Toast.LENGTH_LONG).show()
                    }
                } else {
                    runOnUiThread {
                        Toast.makeText(this, "Ч/Б фото: $safeName", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Помилка збереження PNG: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun saveAndShareJson(filename: String, jsonContent: String, preferDrive: Boolean) {
        try {
            val outFile = writeLogFile(filename, jsonContent)
            val shareUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", outFile)

            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, shareUri)
                putExtra(Intent.EXTRA_SUBJECT, filename)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (preferDrive) {
                    setPackage("com.google.android.apps.docs")
                }
            }
            try {
                if (preferDrive) {
                    startActivity(shareIntent)
                } else {
                    startActivity(Intent.createChooser(shareIntent, "Експорт логу Meganevra"))
                }
            } catch (_: Exception) {
                shareIntent.setPackage(null)
                startActivity(Intent.createChooser(shareIntent, "Експорт логу Meganevra"))
            }
            Toast.makeText(this, "Збережено в Downloads/MeganevraLogs/$filename", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Помилка експорту: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun uploadToGitHub(filename: String, jsonContent: String) {
        if (isHardOfflineMode()) {
            OfflineSecurityPolicy.recordAudit("network_blocked", "GitHub upload blocked by hard_offline=true")
            recordDebugTrace("OfflineSecurityPolicy", "github_upload_blocked", filename)
            runOnUiThread {
                Toast.makeText(this, "Жорсткий офлайн-режим: мережу заблоковано", Toast.LENGTH_LONG).show()
            }
            return
        }
        val token = prefs.getString("gh_token", "") ?: ""
        val repo = prefs.getString("gh_repo", "vlevchuk2/Meganevra") ?: "vlevchuk2/Meganevra"
        val safeFilename = filename.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(120)
            .ifBlank { "meganevra_log.json" }
        if (!Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(repo)) {
            runOnUiThread {
                Toast.makeText(this, "Неправильний формат репозиторію: очікується owner/repo", Toast.LENGTH_LONG).show()
                showConnectorDialog()
            }
            return
        }
        if (token.isBlank()) {
            runOnUiThread {
                Toast.makeText(this, "Спочатку введіть GitHub Token у меню «Офлайн / GH»", Toast.LENGTH_LONG).show()
                showConnectorDialog()
            }
            return
        }
        thread {
            try {
                val apiUrl = URL("https://api.github.com/repos/$repo/contents/logs/$safeFilename")
                val conn = (apiUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    doOutput = true
                }
                val b64 = Base64.getEncoder().encodeToString(jsonContent.toByteArray(Charsets.UTF_8))
                val payload = JSONObject().apply {
                    put("message", "Add A35 hardware test log (v$APP_VERSION): $safeFilename")
                    put("content", b64)
                    put("branch", "main")
                }.toString()
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                recordDebugTrace("GitHubUpload", "http_response", "code=$code,file=$safeFilename")
                runOnUiThread {
                    if (code in 200..299) {
                        Toast.makeText(this, "Лог завантажено в $repo/logs/$safeFilename", Toast.LENGTH_LONG).show()
                    } else {
                        val err = conn.errorStream?.bufferedReader()?.readText()?.take(140) ?: "HTTP $code"
                        Toast.makeText(this, "GitHub помилка: $err", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                recordDebugTrace("GitHubUpload", "network_error", e.message ?: "unknown")
                runOnUiThread {
                    Toast.makeText(this, "Мережева помилка GitHub: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun exportAndShareLog(filename: String, jsonContent: String) {
            if (!isTrustedOriginLoaded) return
            runOnUiThread {
                saveAndShareJson(filename.ifBlank { "meganevra_hw_log.json" }, jsonContent, false)
            }
        }

        @JavascriptInterface
        fun exportDebugLog(extraJsPayload: String) {
            if (!isTrustedOriginLoaded) return
            runOnUiThread {
                exportDebugBundle(extraJsPayload)
            }
        }

        @JavascriptInterface
        fun getDebugBundleJson(): String {
            if (!isTrustedOriginLoaded) return "{}"
            return buildDebugBundleJson().toString()
        }

        @JavascriptInterface
        fun logDebugTrace(module: String, event: String, detail: String) {
            if (!isTrustedOriginLoaded) return
            recordDebugTrace(module, event, detail)
        }

        @JavascriptInterface
        fun startVoiceControl(trainingMode: Boolean) {
            if (!isTrustedOriginLoaded) return
            runOnUiThread {
                pendingVoiceTraining = trainingMode
                voiceShouldResumeOnForeground = true
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    voiceCommander.start(trainingMode)
                } else {
                    audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }

        @JavascriptInterface
        fun stopVoiceControl() {
            if (!isTrustedOriginLoaded) return
            runOnUiThread {
                voiceShouldResumeOnForeground = false
                voiceCommander.stop()
            }
        }

        @JavascriptInterface
        fun resetMotionGridNative() {
            if (!isTrustedOriginLoaded) return
            nativeResetMotionGrid()
        }

        @JavascriptInterface
        fun getVoiceKeyword(): String {
            if (!isTrustedOriginLoaded) return "бабка"
            return getSavedVoiceKeyword()
        }

        @JavascriptInterface
        fun setVoiceKeyword(keyword: String) {
            if (!isTrustedOriginLoaded) return
            val clean = OfflineSecurityPolicy.sanitizePromptOrText(keyword, 48).lowercase().ifBlank { "бабка" }
            prefs.edit().putString("voice_keyword", clean).apply()
            recordDebugTrace("OfflineVoiceCommander", "keyword_saved", clean)
        }

        @JavascriptInterface
        fun sendToGoogleDrive(filename: String, jsonContent: String) {
            if (!isTrustedOriginLoaded) return
            runOnUiThread {
                saveAndShareJson(filename.ifBlank { "meganevra_hw_log.json" }, jsonContent, true)
            }
        }

        @JavascriptInterface
        fun pushLogToGitHub(filename: String, jsonContent: String) {
            if (!isTrustedOriginLoaded) return
            val fname = filename.ifBlank { "meganevra_hw_log_${System.currentTimeMillis()}.json" }
            try {
                writeLogFile(fname, jsonContent)
                uploadToGitHub(fname, jsonContent)
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Помилка збереження логу: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun getNativeSensorsJson(): String {
            if (!isTrustedOriginLoaded) return "{}"
            return JSONObject().apply {
                put("gyro_events", gyroCount)
                put("mag_events", magCount)
                put("gyro_rad_s", JSONArray(gyroValues.toList()))
                put("mag_uT", JSONArray(magValues.toList()))
            }.toString()
        }

        @JavascriptInterface
        fun getImuStreamJson(): String =
            if (isTrustedOriginLoaded) nativeGetImuJson() else "{}"

        @JavascriptInterface
        fun processMotionGridNative(csvHits: String, useLptcFfi: Boolean, useLgmd: Boolean): String {
            if (!isTrustedOriginLoaded) return IntArray(MOTION_RESULT_SIZE).joinToString(",")
            val parts = csvHits.split(',', limit = MOTION_GRID_SIZE + 1)
            if (parts.size != MOTION_GRID_SIZE) return IntArray(MOTION_RESULT_SIZE).joinToString(",")
            val hits = IntArray(MOTION_GRID_SIZE)
            for (i in parts.indices) {
                val value = parts[i].toIntOrNull() ?: return IntArray(MOTION_RESULT_SIZE).joinToString(",")
                if (value !in 0..MAX_MOTION_CELL_HITS) return IntArray(MOTION_RESULT_SIZE).joinToString(",")
                hits[i] = value
            }
            return nativeProcessMotionGrid(hits, if (useLptcFfi) 1 else 0, if (useLgmd) 1 else 0).joinToString(",")
        }

        @JavascriptInterface
        fun getSiliconTelemetryJson(): String {
            if (!isTrustedOriginLoaded) return "{}"
            return HardwareSiliconProfiler.getSiliconTelemetryJson(this@MainActivity, isHardOfflineMode()).toString()
        }

        @JavascriptInterface
        fun isHardOffline(): Boolean {
            if (!isTrustedOriginLoaded) return true
            return isHardOfflineMode()
        }

        @JavascriptInterface
        fun setHardOffline(enabled: Boolean) {
            if (!isTrustedOriginLoaded) return
            prefs.edit().putBoolean("hard_offline", enabled).apply()
            OfflineSecurityPolicy.recordAudit("hard_offline_toggled", "enabled=$enabled")
            recordDebugTrace("OfflineSecurityPolicy", "js_set_hard_offline", "enabled=$enabled")
            recordNativeUiEvent("js_bridge", "toggle_hard_offline", "hard_offline", enabled.toString())
        }

        @JavascriptInterface
        fun getAuditLogJson(): String {
            if (!isTrustedOriginLoaded) return "[]"
            return OfflineSecurityPolicy.getAuditLogJsonArray().toString()
        }

        @JavascriptInterface
        fun speakAssist(text: String) {
            if (!isTrustedOriginLoaded) return
            val spoken = assistSpeaker.speakRateLimited(text)
            if (spoken) recordDebugTrace("OfflineAssistSpeaker", "speak_rate_limited", text)
        }

        @JavascriptInterface
        fun speakAssistImmediate(text: String) {
            if (!isTrustedOriginLoaded) return
            val spoken = assistSpeaker.speakImmediate(text)
            recordDebugTrace("OfflineAssistSpeaker", "speak_immediate", "spoken=$spoken,text=$text")
        }

        @JavascriptInterface
        fun logUiEvent(eventJson: String) {
            if (!isTrustedOriginLoaded) return
            try {
                val obj = JSONObject(eventJson)
                if (!obj.has("ts_ms")) obj.put("ts_ms", System.currentTimeMillis())
                if (uiEvents.size >= MAX_UI_EVENTS) {
                    try { uiEvents.removeAt(0) } catch (_: Exception) {}
                }
                uiEvents.add(obj)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun saveBwPngSilent(filename: String, base64DataUrl: String) {
            if (!isTrustedOriginLoaded) return
            val safeName = filename.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(120)
                .ifBlank { "meganevra_bw_${System.currentTimeMillis()}.png" }
            val rawB64 = base64DataUrl.substringAfter("base64,", base64DataUrl)
            val bytes = try {
                Base64.getDecoder().decode(rawB64)
            } catch (_: Exception) {
                return
            }
            recordDebugTrace("AutoBwPhoto", "save_bw_png_silent", "file=$safeName,bytes=${bytes.size}")
            runOnUiThread {
                try {
                    val cv = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, "image/png")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MeganevraLogs")
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    }
                    Toast.makeText(this@MainActivity, "Ч/Б фото: $safeName", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun savePngBase64(filename: String, base64DataUrl: String) {
            if (!isTrustedOriginLoaded) return
            val safeName = filename.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(120)
                .ifBlank { "meganevra_pano_360.png" }
            val rawB64 = base64DataUrl.substringAfter("base64,", base64DataUrl)
            val bytes = try {
                Base64.getDecoder().decode(rawB64)
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Помилка декодування PNG", Toast.LENGTH_SHORT).show()
                }
                return
            }
            recordDebugTrace("PanoramaExport", "save_png_base64", "file=$safeName,bytes=${bytes.size}")
            runOnUiThread {
                try {
                    val cv = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, "image/png")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MeganevraLogs")
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    }
                    val cacheDir = File(cacheDir, "logs").apply { mkdirs() }
                    val cacheFile = File(cacheDir, safeName).apply { writeBytes(bytes) }
                    val shareUri = FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", cacheFile)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, shareUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Експорт 360° зору бабки"))
                    Toast.makeText(this@MainActivity, "Збережено PNG: Downloads/MeganevraLogs/$safeName", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Помилка збереження PNG: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun getSessionEventsJson(): String {
            if (!isTrustedOriginLoaded) return "[]"
            val arr = JSONArray()
            uiEvents.forEach { arr.put(it) }
            return arr.toString()
        }
    }
}

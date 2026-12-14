package com.meganevra.dragonfly

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * 100% Native Android Hardware Test & Telemetry Logger (replaces dragonfly_hw_test_logger.html).
 * Zero WebView/JS overhead: reads directly from native C core, SensorManager, CameraManager, and HardwareSiliconProfiler.
 */
class NativeHwTestLogger(
    private val context: Context,
    private val getImuJson: () -> String,
    private val getSiliconJson: () -> JSONObject,
    private val getUiEventCount: () -> Int,
    private val onExportJson: (String) -> Unit,
    private val onPushGitHub: (String) -> Unit,
    private val onSendDrive: (String) -> Unit,
    private val onExportDebug: () -> Unit,
    private val onLogTrace: (tag: String, action: String, detail: String) -> Unit
) {

    val rootView: ScrollView
    private val tvUiBadge: TextView
    private val tvDisplayInfo: TextView
    private lateinit var tvFpsInfo: TextView
    private val tvImuInfo: TextView
    private val tvCamInfo: TextView
    private val tvSiliconInfo: TextView
    private val tvJsonPreview: TextView
    private val btnRunTest: Button
    private val btnExportJson: Button
    private val btnPushGh: Button
    private val btnSendDrive: Button

    private val handler = Handler(Looper.getMainLooper())
    private var isVisible = false
    private var benchRunning = false
    private var benchStartNs = 0L
    private var lastFrameNs = 0L
    private val frameDurationsMs = mutableListOf<Double>()
    private var lastGeneratedJson = ""

    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (!isVisible) return
            updateLiveTelemetry()
            handler.postDelayed(this, 300)
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!benchRunning) return
            if (lastFrameNs > 0L) {
                frameDurationsMs.add((frameTimeNanos - lastFrameNs) / 1_000_000.0)
            }
            lastFrameNs = frameTimeNanos
            val elapsedMs = (frameTimeNanos - benchStartNs) / 1_000_000.0
            if (elapsedMs < 5000.0) {
                val secLeft = ((5000.0 - elapsedMs) / 1000.0).coerceAtLeast(0.0)
                tvFpsInfo.text = String.format("Тест... %.1f с (%d кадрів)", secLeft, frameDurationsMs.size)
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                finishBenchmark()
            }
        }
    }

    init {
        val dp = context.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).roundToInt()

        fun makeCard(): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0f172a"))
                cornerRadius = px(12).toFloat()
                setStroke(px(1), Color.parseColor("#334155"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(10) }
        }

        fun makeLabel(text: String, colorHex: String, bold: Boolean = false, mono: Boolean = false): TextView =
            TextView(context).apply {
                this.text = text
                setTextColor(Color.parseColor(colorHex))
                textSize = 12f
                typeface = when {
                    mono && bold -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    mono -> Typeface.MONOSPACE
                    bold -> Typeface.DEFAULT_BOLD
                    else -> Typeface.DEFAULT
                }
            }

        fun makeBtn(title: String, bgHex: String, fgHex: String): Button = Button(context).apply {
            text = title
            textSize = 11f
            setTextColor(Color.parseColor(fgHex))
            isAllCaps = false
            setPadding(px(10), px(6), px(10), px(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = px(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = px(6)
            }
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0b1120"))
            setPadding(px(12), px(10), px(12), px(16))
        }

        // Header Card
        val headerCard = makeCard()
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(makeLabel("v2.3.7 • Native Zero-WebView Telemetry", "#34d399", bold = true, mono = true))
        titleCol.addView(makeLabel("Тест заліза та сенсорів (Kotlin + C Core)", "#f1f5f9", bold = true).apply { textSize = 15f })
        tvUiBadge = makeLabel("Дій: 0", "#38bdf8", bold = true, mono = true)
        headerRow.addView(titleCol)
        headerRow.addView(tvUiBadge)
        headerCard.addView(headerRow)

        val btnRow1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(8), 0, 0)
        }
        btnRunTest = makeBtn("Тест (5 с)", "#0ea5e9", "#020617")
        btnExportJson = makeBtn("Експорт JSON", "#10b981", "#020617").apply { isEnabled = false; alpha = 0.45f }
        btnPushGh = makeBtn("В GitHub", "#8b5cf6", "#020617").apply { isEnabled = false; alpha = 0.45f }
        btnRow1.addView(btnRunTest)
        btnRow1.addView(btnExportJson)
        btnRow1.addView(btnPushGh)
        headerCard.addView(btnRow1)

        val btnRow2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(6), 0, 0)
        }
        btnSendDrive = makeBtn("Google Диск", "#fbbf24", "#020617").apply { isEnabled = false; alpha = 0.45f }
        val btnDebug = makeBtn("Debug Експорт", "#e11d48", "#ffffff")
        btnRow2.addView(btnSendDrive)
        btnRow2.addView(btnDebug)
        headerCard.addView(btnRow2)
        container.addView(headerCard)

        // Card 1: Display & FPS
        val gpuCard = makeCard()
        gpuCard.addView(makeLabel("1. Дисплей та Frame Pacing (Choreographer)", "#38bdf8", bold = true))
        val dm = context.resources.displayMetrics
        tvDisplayInfo = makeLabel("Екран: ${dm.widthPixels}x${dm.heightPixels} (density=${dm.density})", "#cbd5e1", mono = true)
        tvFpsInfo = makeLabel("FPS: Натисніть «Тест (5 с)»", "#34d399", bold = true, mono = true)
        gpuCard.addView(tvDisplayInfo)
        gpuCard.addView(tvFpsInfo)
        container.addView(gpuCard)

        // Card 2: Native C IMU & Camera2
        val sensorCard = makeCard()
        sensorCard.addView(makeLabel("2. Нативний потік IMU (C Core) та Камера", "#fbbf24", bold = true))
        tvImuInfo = makeLabel("IMU: очікування...", "#e2e8f0", mono = true)
        tvCamInfo = makeLabel(readCameraHardwareSummary(), "#cbd5e1", mono = true)
        sensorCard.addView(tvImuInfo)
        sensorCard.addView(tvCamInfo)
        container.addView(sensorCard)

        // Card 3: SoC & Thermal
        val silCard = makeCard()
        silCard.addView(makeLabel("3. SoC, Пам'ять та Термопрофіль", "#a78bfa", bold = true))
        tvSiliconInfo = makeLabel("SoC: завантаження...", "#e2e8f0", mono = true)
        silCard.addView(tvSiliconInfo)
        container.addView(silCard)

        // Card 4: JSON Preview
        val jsonCard = makeCard()
        jsonCard.addView(makeLabel("4. Згенерований JSON-звіт", "#94a3b8", bold = true))
        tvJsonPreview = makeLabel("Звіт з'явиться після 5-секундного тесту.", "#cbd5e1", mono = true).apply { textSize = 10f }
        jsonCard.addView(tvJsonPreview)
        container.addView(jsonCard)

        rootView = ScrollView(context).apply {
            visibility = View.GONE
            addView(container)
        }

        btnRunTest.setOnClickListener { startBenchmark() }
        btnExportJson.setOnClickListener { if (lastGeneratedJson.isNotBlank()) onExportJson(lastGeneratedJson) }
        btnPushGh.setOnClickListener { if (lastGeneratedJson.isNotBlank()) onPushGitHub(lastGeneratedJson) }
        btnSendDrive.setOnClickListener { if (lastGeneratedJson.isNotBlank()) onSendDrive(lastGeneratedJson) }
        btnDebug.setOnClickListener { onExportDebug() }
    }

    fun setVisible(visible: Boolean) {
        isVisible = visible
        rootView.visibility = if (visible) View.VISIBLE else View.GONE
        handler.removeCallbacks(refreshRunnable)
        if (visible) {
            updateLiveTelemetry()
            handler.postDelayed(refreshRunnable, 300)
        } else {
            benchRunning = false
        }
    }

    private fun readCameraHardwareSummary(): String {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = cm.cameraIdList
            val details = ids.take(3).mapNotNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "Back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                    else -> "Ext"
                }
                val level = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                "cam$id($facing,L$level)"
            }
            "Камери [${ids.size}]: ${details.joinToString(", ")}"
        } catch (e: Exception) {
            "Камери: недоступно (${e.message})"
        }
    }

    private fun updateLiveTelemetry() {
        tvUiBadge.text = "Дій: ${getUiEventCount()}"
        try {
            val imu = JSONObject(getImuJson())
            tvImuInfo.text = String.format(
                "G:%.2f rad/s | A:%.2f m/s² | M:%.1f µT\nP:%.1f° R:%.1f° Az:%.1f°\nEvents G:%d M:%d A:%d R:%d",
                imu.optDouble("gyroMag", 0.0),
                imu.optDouble("accMag", 0.0),
                imu.optDouble("magNorm", 0.0),
                imu.optDouble("pitch", 0.0),
                imu.optDouble("roll", 0.0),
                imu.optDouble("yaw", 0.0),
                imu.optInt("gyroCount", 0),
                imu.optInt("magCount", 0),
                imu.optInt("accCount", 0),
                imu.optInt("rotCount", 0)
            )
        } catch (_: Exception) {}

        try {
            val sil = getSiliconJson()
            tvSiliconInfo.text = sil.optString("distilled_summary", sil.toString(2))
        } catch (_: Exception) {}
    }

    private fun startBenchmark() {
        if (benchRunning) return
        benchRunning = true
        frameDurationsMs.clear()
        benchStartNs = System.nanoTime()
        lastFrameNs = 0L
        btnRunTest.isEnabled = false
        onLogTrace("NativeHwBench", "start_5s_bench", "Choreographer+C_IMU")
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun finishBenchmark() {
        benchRunning = false
        btnRunTest.isEnabled = true
        val sorted = frameDurationsMs.sorted()
        val avgMs = if (sorted.isNotEmpty()) sorted.average() else 16.67
        val avgFps = if (avgMs > 0) 1000.0 / avgMs else 0.0
        val p95Ms = if (sorted.isNotEmpty()) sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.lastIndex)] else 16.67
        tvFpsInfo.text = String.format("Avg: %.1f FPS (%.2f ms) | p95: %.2f ms", avgFps, avgMs, p95Ms)

        val report = JSONObject().apply {
            put("app_version", "2.3.7")
            put("mode", "native_zero_webview_logger")
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android_sdk", Build.VERSION.SDK_INT)
            put("avg_fps", String.format("%.2f", avgFps).toDouble())
            put("p95_frame_ms", String.format("%.2f", p95Ms).toDouble())
            put("frames_sampled", sorted.size)
            put("imu_snapshot", JSONObject(getImuJson()))
            put("silicon_and_thermal", getSiliconJson())
            put("camera_summary", tvCamInfo.text.toString())
        }
        lastGeneratedJson = report.toString(2)
        tvJsonPreview.text = lastGeneratedJson
        listOf(btnExportJson, btnPushGh, btnSendDrive).forEach {
            it.isEnabled = true
            it.alpha = 1f
        }
        onLogTrace("NativeHwBench", "finish_5s_bench", "avgFps=${String.format("%.1f", avgFps)}")
    }
}

package com.meganevra.dragonfly

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Real-time tuning screen with two subtabs:
 *  1) Core STMD / LGMD / LPTC-FFI detector parameters
 *  2) Fine-Tune Video & Legacy Optics (resolution, mosaic step, grid, dorsal tint, sharpen, tone, horizon)
 * All UI strings are loaded from res/values/strings.xml.
 */
class NativeTuningView(
    private val context: Context,
    private val getParamsNative: () -> FloatArray,
    private val setParamsNative: (FloatArray) -> Unit,
    private val onPersistParams: (FloatArray) -> Unit,
    private val getModulesNative: () -> Int,
    private val setModulesNative: (Int) -> Unit,
    private val onPersistModules: (Int) -> Unit,
    private val getVideoConfigNative: () -> FloatArray,
    private val setVideoConfigNative: (FloatArray) -> Unit,
    private val onPersistVideoConfig: (FloatArray) -> Unit,
    private val onVideoConfigApplied: (FloatArray) -> Unit,
    private val getVoiceKeyword: () -> String,
    private val setVoiceKeyword: (String) -> Unit,
    private val onExportDebug: () -> Unit,
    private val onLogTrace: (tag: String, action: String, detail: String) -> Unit
) {

    val rootView: ScrollView
    private val coreSeekBars = mutableListOf<SeekBar>()
    private val coreValueLabels = mutableListOf<TextView>()
    private val currentParams = FloatArray(12)
    private var currentModulesMask = 0x07
    private val moduleCheckBoxes = mutableListOf<Pair<Int, CheckBox>>()

    private val videoSeekBars = mutableListOf<SeekBar>()
    private val videoValueLabels = mutableListOf<TextView>()
    private val currentVideoCfg = FloatArray(8)

    private enum class SubTab { CORE, VIDEO }
    private var activeSubTab = SubTab.CORE

    private data class ParamSpec(
        val idx: Int,
        val titleRes: Int,
        val min: Float,
        val max: Float,
        val step: Float,
        val def: Float,
        val unitRes: Int,
        val decimals: Int
    )

    private val coreSpecs = listOf(
        ParamSpec(0, R.string.param_luma_diff, 8f, 90f, 1f, 32f, R.string.unit_luma, 0),
        ParamSpec(1, R.string.param_stmd_hits, 1f, 20f, 1f, 3f, R.string.unit_omm, 0),
        ParamSpec(2, R.string.param_stmd_score_norm, 1f, 30f, 0.5f, 4.0f, R.string.unit_pts, 1),
        ParamSpec(3, R.string.param_stmd_score_ffi, 1f, 35f, 0.5f, 7.0f, R.string.unit_pts, 1),
        ParamSpec(4, R.string.param_lgmd_omm_norm, 2f, 35f, 1f, 6f, R.string.unit_omm, 0),
        ParamSpec(5, R.string.param_lgmd_growth_norm, 1f, 25f, 1f, 4f, R.string.unit_plus_omm, 0),
        ParamSpec(6, R.string.param_lgmd_omm_ffi, 3f, 40f, 1f, 11f, R.string.unit_omm, 0),
        ParamSpec(7, R.string.param_lgmd_growth_ffi, 1f, 30f, 1f, 6f, R.string.unit_plus_omm, 0),
        ParamSpec(8, R.string.param_lgmd_streak, 1f, 6f, 1f, 2f, R.string.unit_frames, 0),
        ParamSpec(9, R.string.param_ffi_gyro, 0.05f, 2.00f, 0.05f, 0.25f, R.string.unit_rad_s, 2),
        ParamSpec(10, R.string.param_ffi_acc, 0.20f, 5.00f, 0.05f, 1.05f, R.string.unit_ms2, 2),
        ParamSpec(11, R.string.param_uv_feather, 1f, 48f, 1f, 16f, R.string.unit_px, 0)
    )

    private val videoSpecs = listOf(
        ParamSpec(0, R.string.vparam_res_preset, 0f, 2f, 1f, 1f, R.string.unit_preset, 0),
        ParamSpec(1, R.string.vparam_mosaic_step, 1f, 6f, 1f, 1f, R.string.unit_px, 0),
        ParamSpec(2, R.string.vparam_grid_alpha, 0f, 1.0f, 0.05f, 0.22f, R.string.unit_x, 2),
        ParamSpec(3, R.string.vparam_dorsal_tint, 0f, 1.0f, 0.05f, 0.55f, R.string.unit_x, 2),
        ParamSpec(4, R.string.vparam_sharpen, 0f, 1.5f, 0.05f, 0.45f, R.string.unit_x, 2),
        ParamSpec(5, R.string.vparam_luma_gain, 0.5f, 2.0f, 0.05f, 1.05f, R.string.unit_x, 2),
        ParamSpec(6, R.string.vparam_contrast, 0.5f, 2.0f, 0.05f, 1.08f, R.string.unit_x, 2),
        ParamSpec(7, R.string.vparam_ocelli_horizon, 0f, 1f, 1f, 1f, R.string.unit_flag, 0)
    )

    init {
        val dp = context.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).roundToInt()

        rootView = ScrollView(context).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
            visibility = View.GONE
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(12), px(14), px(20))
        }
        rootView.addView(container)

        // Subtab switcher row
        val subTabRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, px(10))
        }
        val btnTabCore = Button(context).apply {
            text = context.getString(R.string.tuning_tab_core)
            textSize = 11f
            isAllCaps = false
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, px(36), 1f).apply { marginEnd = px(6) }
        }
        val btnTabVideo = Button(context).apply {
            text = context.getString(R.string.tuning_tab_video)
            textSize = 11f
            isAllCaps = false
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, px(36), 1f)
        }
        subTabRow.addView(btnTabCore)
        subTabRow.addView(btnTabVideo)
        container.addView(subTabRow)

        val corePanel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val videoPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        container.addView(corePanel)
        container.addView(videoPanel)

        fun updateSubTabStyles() {
            val isCore = activeSubTab == SubTab.CORE
            corePanel.visibility = if (isCore) View.VISIBLE else View.GONE
            videoPanel.visibility = if (isCore) View.GONE else View.VISIBLE

            btnTabCore.setTextColor(Color.parseColor(if (isCore) "#020617" else "#cbd5e1"))
            btnTabCore.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isCore) "#38bdf8" else "#1e293b"))
                cornerRadius = px(8).toFloat()
            }
            btnTabVideo.setTextColor(Color.parseColor(if (!isCore) "#020617" else "#cbd5e1"))
            btnTabVideo.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (!isCore) "#10b981" else "#1e293b"))
                cornerRadius = px(8).toFloat()
            }
        }

        btnTabCore.setOnClickListener {
            activeSubTab = SubTab.CORE
            updateSubTabStyles()
            onLogTrace("NativeTuning", "subtab", "CORE")
        }
        btnTabVideo.setOnClickListener {
            activeSubTab = SubTab.VIDEO
            updateSubTabStyles()
            onLogTrace("NativeTuning", "subtab", "VIDEO")
        }
        updateSubTabStyles()

        // ================= CORE SUBTAB =================
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(8))
        }
        val titleTv = TextView(context).apply {
            text = context.getString(R.string.tuning_title_core)
            setTextColor(Color.parseColor("#38bdf8"))
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnResetCore = Button(context).apply {
            text = context.getString(R.string.tuning_btn_reset)
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.parseColor("#020617"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#fbbf24"))
                cornerRadius = px(8).toFloat()
            }
            setOnClickListener {
                val defs = FloatArray(12) { coreSpecs[it].def }
                applyAndSyncCore(defs)
                currentModulesMask = 0x07
                setModulesNative(currentModulesMask)
                onPersistModules(currentModulesMask)
                moduleCheckBoxes.forEach { (bit, cb) -> cb.isChecked = (currentModulesMask and bit) != 0 }
                onLogTrace("NativeTuning", "reset_defaults", "12_params_and_modules")
            }
        }
        headerRow.addView(titleTv)
        headerRow.addView(btnResetCore)
        corePanel.addView(headerRow)

        val subtitleTv = TextView(context).apply {
            text = context.getString(R.string.tuning_subtitle)
            setTextColor(Color.parseColor("#94a3b8"))
            textSize = 11f
            setPadding(0, 0, 0, px(10))
        }
        corePanel.addView(subtitleTv)

        val utilRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(10))
        }
        val kwInput = EditText(context).apply {
            hint = context.getString(R.string.tuning_hint_keyword)
            setText(getVoiceKeyword())
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748b"))
            textSize = 12f
            setBackgroundColor(Color.parseColor("#1e293b"))
            setPadding(px(8), px(6), px(8), px(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = px(6)
            }
        }
        val btnSaveKw = Button(context).apply {
            text = context.getString(R.string.tuning_btn_save_keyword)
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.parseColor("#020617"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#38bdf8"))
                cornerRadius = px(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = px(6)
            }
            setOnClickListener {
                val kw = kwInput.text.toString().trim()
                setVoiceKeyword(kw)
                Toast.makeText(
                    context,
                    context.getString(R.string.tuning_toast_keyword, getVoiceKeyword()),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        val btnDebug = Button(context).apply {
            text = context.getString(R.string.tuning_btn_debug)
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#334155"))
                cornerRadius = px(8).toFloat()
            }
            setOnClickListener { onExportDebug() }
        }
        utilRow.addView(kwInput)
        utilRow.addView(btnSaveKw)
        utilRow.addView(btnDebug)
        corePanel.addView(utilRow)

        currentModulesMask = getModulesNative()
        val modCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(10), px(8), px(10), px(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = px(10).toFloat()
                setStroke(1, Color.parseColor("#1E293B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(10) }
        }
        val modHeader = TextView(context).apply {
            text = context.getString(R.string.tuning_modules_title)
            setTextColor(Color.parseColor("#38bdf8"))
            textSize = 12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0, 0, 0, px(4))
        }
        modCard.addView(modHeader)
        val modSpecs = listOf(
            1 to R.string.mod_estmd_onoff,
            2 to R.string.mod_fine_grid,
            4 to R.string.mod_lgmd_bilateral,
            8 to R.string.mod_lgmd_biophys
        )
        modSpecs.forEach { (bit, titleRes) ->
            val cb = CheckBox(context).apply {
                text = context.getString(titleRes)
                textSize = 11.5f
                setTextColor(Color.parseColor("#e2e8f0"))
                isChecked = (currentModulesMask and bit) != 0
                setOnCheckedChangeListener { _, checked ->
                    currentModulesMask = if (checked) (currentModulesMask or bit) else (currentModulesMask and bit.inv())
                    setModulesNative(currentModulesMask)
                    onPersistModules(currentModulesMask)
                    val modName = when (bit) {
                        1 -> "MOD_ESTMD_ONOFF"
                        2 -> "MOD_FINE_GRID_24X16"
                        4 -> "MOD_LGMD_BILATERAL"
                        8 -> "MOD_LGMD_BIOPHYS"
                        else -> "MOD_BIT_$bit"
                    }
                    onLogTrace("NativeTuning", "module_toggled", "$modName=$checked")
                }
            }
            moduleCheckBoxes.add(bit to cb)
            modCard.addView(cb)
        }
        corePanel.addView(modCard)

        val initialCore = getParamsNative()
        for (i in 0 until 12) {
            currentParams[i] = if (i < initialCore.size) initialCore[i] else coreSpecs[i].def
        }
        buildSliderCards(corePanel, coreSpecs, currentParams, coreSeekBars, coreValueLabels, px(10), px(8)) {
            setParamsNative(currentParams)
            onPersistParams(currentParams.copyOf())
        }

        // ================= FINE-TUNE VIDEO SUBTAB =================
        val vHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(8))
        }
        val vTitleTv = TextView(context).apply {
            text = context.getString(R.string.tuning_title_video)
            setTextColor(Color.parseColor("#10b981"))
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnResetVideo = Button(context).apply {
            text = context.getString(R.string.tuning_btn_reset)
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.parseColor("#020617"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#fbbf24"))
                cornerRadius = px(8).toFloat()
            }
            setOnClickListener {
                val defs = FloatArray(8) { videoSpecs[it].def }
                applyAndSyncVideo(defs)
                onLogTrace("NativeTuning", "reset_video_defaults", "8_params")
            }
        }
        vHeaderRow.addView(vTitleTv)
        vHeaderRow.addView(btnResetVideo)
        videoPanel.addView(vHeaderRow)

        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, px(10))
        }
        fun makePresetBtn(strRes: Int, bgHex: String, cfg: FloatArray) = Button(context).apply {
            text = context.getString(strRes)
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.parseColor("#020617"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = px(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, px(34), 1f).apply { marginEnd = px(4) }
            setOnClickListener {
                applyAndSyncVideo(cfg)
                onLogTrace("NativeTuning", "video_preset", context.getString(strRes))
            }
        }
        presetRow.addView(makePresetBtn(R.string.video_preset_legacy_crisp, "#38bdf8", floatArrayOf(1f, 1f, 0.22f, 0.55f, 0.45f, 1.05f, 1.08f, 1f)))
        presetRow.addView(makePresetBtn(R.string.video_preset_mosaic, "#fbbf24", floatArrayOf(1f, 4f, 0.30f, 0.60f, 0.25f, 1.00f, 1.05f, 1f)))
        presetRow.addView(makePresetBtn(R.string.video_preset_raw_hd, "#10b981", floatArrayOf(2f, 1f, 0.0f, 0.0f, 0.20f, 1.00f, 1.00f, 0f)))
        videoPanel.addView(presetRow)

        val initialVideo = getVideoConfigNative()
        for (i in 0 until 8) {
            currentVideoCfg[i] = if (i < initialVideo.size) initialVideo[i] else videoSpecs[i].def
        }
        buildSliderCards(videoPanel, videoSpecs, currentVideoCfg, videoSeekBars, videoValueLabels, px(10), px(8)) {
            setVideoConfigNative(currentVideoCfg)
            onVideoConfigApplied(currentVideoCfg.copyOf())
            onPersistVideoConfig(currentVideoCfg.copyOf())
        }
    }

    private fun buildSliderCards(
        parent: LinearLayout,
        specs: List<ParamSpec>,
        backing: FloatArray,
        seekList: MutableList<SeekBar>,
        labelList: MutableList<TextView>,
        padH: Int,
        padV: Int,
        onChanged: () -> Unit
    ) {
        specs.forEach { spec ->
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padH, padV, padH, padV)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#0F172A"))
                    cornerRadius = padH.toFloat()
                    setStroke(1, Color.parseColor("#1E293B"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = padV }
            }

            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val lblTitle = TextView(context).apply {
                text = context.getString(spec.titleRes)
                setTextColor(Color.parseColor("#e2e8f0"))
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val lblVal = TextView(context).apply {
                text = formatVal(backing[spec.idx], spec)
                setTextColor(Color.parseColor("#38bdf8"))
                textSize = 12f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            }
            topRow.addView(lblTitle)
            topRow.addView(lblVal)
            card.addView(topRow)

            val steps = ((spec.max - spec.min) / spec.step).roundToInt().coerceAtLeast(1)
            val sb = SeekBar(context).apply {
                max = steps
                progress = ((backing[spec.idx] - spec.min) / spec.step).roundToInt().coerceIn(0, steps)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val v = (spec.min + progress * spec.step).coerceIn(spec.min, spec.max)
                        backing[spec.idx] = v
                        lblVal.text = formatVal(v, spec)
                        if (fromUser) {
                            onChanged()
                        }
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        if (spec.titleRes == R.string.vparam_res_preset) {
                            val modeIdx = backing[spec.idx].roundToInt().coerceIn(0, 2)
                            val (pw, ph) = when (modeIdx) {
                                0 -> 240 to 150
                                2 -> 480 to 800
                                else -> 360 to 640
                            }
                            onLogTrace("NativeTuning", "resolution_changed", "mode_index=$modeIdx,preview=${pw}x${ph},analysis=240x150")
                        } else {
                            onLogTrace("NativeTuning", "param_${spec.idx}", formatVal(backing[spec.idx], spec))
                        }
                    }
                })
            }
            card.addView(sb)
            parent.addView(card)

            seekList.add(sb)
            labelList.add(lblVal)
        }
    }

    private fun applyAndSyncCore(vals: FloatArray) {
        for (i in 0 until 12) {
            currentParams[i] = vals[i]
            val spec = coreSpecs[i]
            val steps = ((spec.max - spec.min) / spec.step).roundToInt().coerceAtLeast(1)
            coreSeekBars[i].progress = ((vals[i] - spec.min) / spec.step).roundToInt().coerceIn(0, steps)
            coreValueLabels[i].text = formatVal(vals[i], spec)
        }
        setParamsNative(currentParams)
        onPersistParams(currentParams.copyOf())
    }

    private fun applyAndSyncVideo(vals: FloatArray) {
        for (i in 0 until 8) {
            currentVideoCfg[i] = vals[i]
            val spec = videoSpecs[i]
            val steps = ((spec.max - spec.min) / spec.step).roundToInt().coerceAtLeast(1)
            videoSeekBars[i].progress = ((vals[i] - spec.min) / spec.step).roundToInt().coerceIn(0, steps)
            videoValueLabels[i].text = formatVal(vals[i], spec)
        }
        setVideoConfigNative(currentVideoCfg)
        onVideoConfigApplied(currentVideoCfg.copyOf())
        onPersistVideoConfig(currentVideoCfg.copyOf())
    }

    private fun formatVal(v: Float, spec: ParamSpec): String {
        val unit = context.getString(spec.unitRes)
        return if (spec.decimals == 0) {
            "${v.roundToInt()} $unit"
        } else {
            String.format("%.${spec.decimals}f %s", v, unit)
        }
    }

    fun setVisible(visible: Boolean) {
        rootView.visibility = if (visible) View.VISIBLE else View.GONE
    }
}

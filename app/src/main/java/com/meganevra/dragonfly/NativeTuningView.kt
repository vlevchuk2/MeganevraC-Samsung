package com.meganevra.dragonfly

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Real-time fine-tuning screen for STMD, LGMD, LPTC/FFI ego-motion gates,
 * and dorsal UV horizon feathering in dragonfly_core.c.
 */
class NativeTuningView(
    private val context: Context,
    private val getParamsNative: () -> FloatArray,
    private val setParamsNative: (FloatArray) -> Unit,
    private val onPersistParams: (FloatArray) -> Unit,
    private val getVoiceKeyword: () -> String,
    private val setVoiceKeyword: (String) -> Unit,
    private val onExportDebug: () -> Unit,
    private val onLogTrace: (tag: String, action: String, detail: String) -> Unit
) {

    val rootView: ScrollView
    private val seekBars = mutableListOf<SeekBar>()
    private val valueLabels = mutableListOf<TextView>()
    private val currentParams = FloatArray(12)

    private data class ParamSpec(
        val idx: Int,
        val title: String,
        val min: Float,
        val max: Float,
        val step: Float,
        val def: Float,
        val unit: String,
        val decimals: Int
    )

    private val specs = listOf(
        ParamSpec(0, "Поріг різниці Y (Luma Diff)", 8f, 90f, 1f, 32f, "luma", 0),
        ParamSpec(1, "STMD Мін. оматидіїв (Hits)", 1f, 20f, 1f, 3f, "omm", 0),
        ParamSpec(2, "STMD Мін. бал (Normal)", 1f, 30f, 0.5f, 4.0f, "pts", 1),
        ParamSpec(3, "STMD Мін. бал (FFI:HOLD)", 1f, 35f, 0.5f, 7.0f, "pts", 1),
        ParamSpec(4, "LGMD Мін. оматидіїв (Normal)", 2f, 35f, 1f, 6f, "omm", 0),
        ParamSpec(5, "LGMD Мін. ріст (Normal)", 1f, 25f, 1f, 4f, "+omm", 0),
        ParamSpec(6, "LGMD Мін. оматидіїв (FFI:HOLD)", 3f, 40f, 1f, 11f, "omm", 0),
        ParamSpec(7, "LGMD Мін. ріст (FFI:HOLD)", 1f, 30f, 1f, 6f, "+omm", 0),
        ParamSpec(8, "LGMD Підтвердження (кадрів)", 1f, 6f, 1f, 2f, "frames", 0),
        ParamSpec(9, "FFI Поріг Гіроскопа", 0.05f, 2.00f, 0.05f, 0.25f, "rad/s", 2),
        ParamSpec(10, "FFI Поріг Акселерометра", 0.20f, 5.00f, 0.05f, 1.05f, "m/s²", 2),
        ParamSpec(11, "Згладжування горизонту УФ", 1f, 48f, 1f, 16f, "px", 0)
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

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(10))
        }
        val titleTv = TextView(context).apply {
            text = "Тюнінг STMD / LGMD / УФ (C Core)"
            setTextColor(Color.parseColor("#38bdf8"))
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnReset = Button(context).apply {
            text = "Скинути"
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.parseColor("#020617"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#fbbf24"))
                cornerRadius = px(8).toFloat()
            }
            setOnClickListener {
                val defs = FloatArray(12) { specs[it].def }
                applyAndSync(defs)
                onLogTrace("NativeTuning", "reset_defaults", "12_params")
            }
        }
        headerRow.addView(titleTv)
        headerRow.addView(btnReset)
        container.addView(headerRow)

        val subtitleTv = TextView(context).apply {
            text = "Зміни миттєво застосовуються в dragonfly_core.c без перезапуску камери."
            setTextColor(Color.parseColor("#94a3b8"))
            textSize = 11f
            setPadding(0, 0, 0, px(10))
        }
        container.addView(subtitleTv)

        val utilRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(10))
        }
        val kwInput = EditText(context).apply {
            hint = "Ключове слово (бабка)"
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
            text = "Зберегти слово"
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
                Toast.makeText(context, "Ключове слово: ${getVoiceKeyword()}", Toast.LENGTH_SHORT).show()
            }
        }
        val btnDebug = Button(context).apply {
            text = "Debug Лог"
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
        container.addView(utilRow)

        val initial = getParamsNative()
        for (i in 0 until 12) {
            currentParams[i] = if (i < initial.size) initial[i] else specs[i].def
        }

        specs.forEach { spec ->
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(10), px(8), px(10), px(8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#0F172A"))
                    cornerRadius = px(10).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(8) }
            }

            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val lbl = TextView(context).apply {
                text = spec.title
                setTextColor(Color.WHITE)
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valTv = TextView(context).apply {
                text = formatVal(spec, currentParams[spec.idx])
                setTextColor(Color.parseColor("#34d399"))
                textSize = 12f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            }
            topRow.addView(lbl)
            topRow.addView(valTv)
            card.addView(topRow)

            val steps = ((spec.max - spec.min) / spec.step).roundToInt().coerceAtLeast(1)
            val sb = SeekBar(context).apply {
                max = steps
                progress = ((currentParams[spec.idx] - spec.min) / spec.step).roundToInt().coerceIn(0, steps)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val v = spec.min + progress * spec.step
                        currentParams[spec.idx] = v
                        valTv.text = formatVal(spec, v)
                        setParamsNative(currentParams.copyOf())
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        onPersistParams(currentParams.copyOf())
                        onLogTrace("NativeTuning", "param_changed", "idx=${spec.idx},val=${currentParams[spec.idx]}")
                    }
                })
            }
            card.addView(sb)
            seekBars.add(sb)
            valueLabels.add(valTv)
            container.addView(card)
        }
    }

    private fun formatVal(spec: ParamSpec, v: Float): String {
        val num = when (spec.decimals) {
            0 -> v.roundToInt().toString()
            1 -> String.format("%.1f", v)
            else -> String.format("%.2f", v)
        }
        return "$num ${spec.unit}"
    }

    fun applyAndSync(vals: FloatArray) {
        for (i in 0 until minOf(12, vals.size)) {
            currentParams[i] = vals[i]
            val spec = specs[i]
            val steps = ((spec.max - spec.min) / spec.step).roundToInt().coerceAtLeast(1)
            seekBars[i].progress = ((vals[i] - spec.min) / spec.step).roundToInt().coerceIn(0, steps)
            valueLabels[i].text = formatVal(spec, vals[i])
        }
        setParamsNative(currentParams.copyOf())
        onPersistParams(currentParams.copyOf())
    }

    fun setVisible(visible: Boolean) {
        rootView.visibility = if (visible) View.VISIBLE else View.GONE
    }
}

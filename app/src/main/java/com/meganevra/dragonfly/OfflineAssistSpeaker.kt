package com.meganevra.dragonfly

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * 100% offline spoken camera assistance inspired by jegly/Box (Box Assist).
 * Uses the on-device Android TextToSpeech engine with rate-limiting for live alerts,
 * immediate speech for hardware volume-button triggers, and debug state telemetry.
 */
class OfflineAssistSpeaker(context: Context) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    @Volatile
    private var isReady = false
    @Volatile
    private var lastSpokenAtMs = 0L
    @Volatile
    private var activeLocaleTag = "uninitialized"
    @Volatile
    private var initStatusCode = -1
    private val spokenCount = AtomicInteger(0)

    override fun onInit(status: Int) {
        initStatusCode = status
        if (status == TextToSpeech.SUCCESS) {
            val engine = tts ?: return
            val ukLocale = Locale("uk", "UA")
            val res = engine.setLanguage(ukLocale)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.US)
                activeLocaleTag = "en-US"
            } else {
                activeLocaleTag = "uk-UA"
            }
            engine.setSpeechRate(1.08f)
            isReady = true
            OfflineSecurityPolicy.recordAudit("tts_init_ok", "locale=$activeLocaleTag")
        } else {
            OfflineSecurityPolicy.recordAudit("tts_init_failed", "status=$status")
        }
    }

    fun speakRateLimited(rawText: String, minIntervalMs: Long = 2800L, tabId: String = "unknown"): Boolean {
        val now = System.currentTimeMillis()
        if (!isReady || now - lastSpokenAtMs < minIntervalMs) return false
        val clean = OfflineSecurityPolicy.sanitizePromptOrText(rawText, 180)
        if (clean.isBlank()) return false
        lastSpokenAtMs = now
        spokenCount.incrementAndGet()
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS, "false")
        }
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, params, "meganevra_assist_${now}")
        OfflineSecurityPolicy.recordAudit("tts_assist_spoken", "tab_id=$tabId," + clean)
        return true
    }

    fun speakImmediate(rawText: String): Boolean {
        return speakRateLimited(rawText, 0L)
    }

    fun getDebugStateJson(): JSONObject {
        return JSONObject().apply {
            put("is_ready", isReady)
            put("init_status_code", initStatusCode)
            put("active_locale", activeLocaleTag)
            put("spoken_count", spokenCount.get())
            put("last_spoken_at_ms", lastSpokenAtMs)
            put("offline_synthesis_forced", true)
        }
    }

    fun stop() {
        tts?.stop()
    }

    fun shutdown() {
        isReady = false
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}

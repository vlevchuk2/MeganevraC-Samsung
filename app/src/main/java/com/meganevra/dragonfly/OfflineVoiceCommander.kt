package com.meganevra.dragonfly

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONObject
import java.util.Locale

class OfflineVoiceCommander(
    context: Context,
    private val onTranscript: (rawText: String, isTraining: Boolean) -> Unit,
    private val onStateChanged: (active: Boolean, detail: String) -> Unit
) {

    private var recognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var generation = 0L
    private var pendingRestart: Runnable? = null
    private var preferOffline = true
    private var hardOfflineMode = false
    private var activeLanguage = "uk-UA"

    fun setHardOffline(hard: Boolean) {
        hardOfflineMode = hard
        if (hard) preferOffline = true
    }

    @Volatile
    var isListening = false
        private set

    @Volatile
    var isTrainingMode = false
        private set

    private val applicationContext = context.applicationContext

    private fun createIntent(): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, activeLanguage)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, activeLanguage)
            if (preferOffline || hardOfflineMode) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
    }

    fun start(training: Boolean = false) {
        mainHandler.post {
            if (isListening && isTrainingMode == training) return@post
            cancelPendingRestart()
            generation++
            destroyRecognizer()

            if (!SpeechRecognizer.isRecognitionAvailable(applicationContext)) {
                isListening = false
                isTrainingMode = false
                onStateChanged(false, "SpeechRecognizer unavailable")
                return@post
            }

            isTrainingMode = training
            isListening = true
            activeLanguage = "uk-UA"
            preferOffline = true
            onStateChanged(true, if (training) "training" else "listening:$activeLanguage:offline=$preferOffline")
            startCycle(generation)
        }
    }

    fun stop() {
        mainHandler.post {
            generation++
            isListening = false
            isTrainingMode = false
            cancelPendingRestart()
            destroyRecognizer()
            onStateChanged(false, "stopped")
        }
    }

    private fun startCycle(expectedGeneration: Long) {
        if (!isCurrentGeneration(expectedGeneration)) return
        destroyRecognizer()

        val sr = try {
            SpeechRecognizer.createSpeechRecognizer(applicationContext)
        } catch (e: RuntimeException) {
            onStateChanged(true, "create_error:${e.message ?: e.javaClass.simpleName}")
            scheduleRestart(expectedGeneration, RESTART_DELAY_MS)
            return
        }
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onError(error: Int) {
                if (!isCurrentCycle(expectedGeneration, sr)) return
                recognizer = null
                destroyRecognizer(sr)
                if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                ) {
                    if (preferOffline && !hardOfflineMode) {
                        preferOffline = false
                        onStateChanged(true, "fallback_hybrid:$activeLanguage")
                        scheduleRestart(expectedGeneration, 350L)
                        return
                    }
                    if (activeLanguage == "uk-UA") {
                        activeLanguage = "en-US"
                        preferOffline = hardOfflineMode
                        onStateChanged(true, "fallback_lang:$activeLanguage:offline=$preferOffline")
                        scheduleRestart(expectedGeneration, 350L)
                        return
                    }
                }
                onStateChanged(true, "recognition_error:$error:$activeLanguage")
                val delay = if (error == 11 || error == 12) 8000L else RESTART_DELAY_MS
                scheduleRestart(expectedGeneration, delay)
            }

            override fun onResults(results: Bundle?) {
                if (!isCurrentCycle(expectedGeneration, sr)) return
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val best = matches?.firstOrNull()?.let {
                    OfflineSecurityPolicy.sanitizePromptOrText(it, MAX_TRANSCRIPT_LENGTH)
                        .lowercase(Locale.ROOT)
                } ?: ""
                if (best.isNotBlank()) {
                    onTranscript(best, isTrainingMode)
                }
                if (!isCurrentCycle(expectedGeneration, sr)) return
                recognizer = null
                destroyRecognizer(sr)
                scheduleRestart(expectedGeneration, RESULTS_DELAY_MS)
            }
        })

        try {
            sr.startListening(createIntent())
        } catch (e: RuntimeException) {
            if (isCurrentCycle(expectedGeneration, sr)) {
                recognizer = null
                destroyRecognizer(sr)
                onStateChanged(true, "start_error:${e.message ?: e.javaClass.simpleName}")
                scheduleRestart(expectedGeneration, RESTART_DELAY_MS)
            }
        }
    }

    private fun isCurrentGeneration(expectedGeneration: Long): Boolean =
        isListening && generation == expectedGeneration

    private fun isCurrentCycle(expectedGeneration: Long, candidate: SpeechRecognizer): Boolean =
        isCurrentGeneration(expectedGeneration) && recognizer === candidate

    private fun scheduleRestart(expectedGeneration: Long, delayMs: Long) {
        cancelPendingRestart()
        val restart = Runnable {
            pendingRestart = null
            if (isCurrentGeneration(expectedGeneration)) startCycle(expectedGeneration)
        }
        pendingRestart = restart
        mainHandler.postDelayed(restart, delayMs)
    }

    private fun cancelPendingRestart() {
        pendingRestart?.let { mainHandler.removeCallbacks(it) }
        pendingRestart = null
    }

    private fun destroyRecognizer(instance: SpeechRecognizer? = recognizer) {
        if (instance == null) return
        if (recognizer === instance) recognizer = null
        try {
            instance.cancel()
        } catch (_: IllegalStateException) {
        }
        try {
            instance.destroy()
        } catch (_: IllegalStateException) {
        }
    }

    fun getDebugStateJson(): JSONObject {
        return JSONObject().apply {
            put("is_listening", isListening)
            put("is_training_mode", isTrainingMode)
            put("recognition_available", SpeechRecognizer.isRecognitionAvailable(applicationContext))
            put("prefer_offline", preferOffline)
        put("active_language", activeLanguage)
        put("hard_offline", hardOfflineMode)
        }
    }

    private companion object {
        const val MAX_TRANSCRIPT_LENGTH = 120
        const val RESTART_DELAY_MS = 450L
        const val RESULTS_DELAY_MS = 350L
    }
}

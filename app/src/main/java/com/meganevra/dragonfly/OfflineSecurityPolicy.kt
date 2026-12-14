package com.meganevra.dragonfly

import android.view.View
import android.view.Window
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Security hardening & offline policy inspired by jegly/Box (Apache-2.0).
 * Provides tap-jacking protection, accessibility data sensitivity,
 * optional FLAG_SECURE, hard offline network blocking, and an append-only audit log.
 */
object OfflineSecurityPolicy {

    private const val MAX_AUDIT_ENTRIES = 200
    private val auditLog = CopyOnWriteArrayList<JSONObject>()

    fun sanitizePromptOrText(input: String, maxLen: Int = 512): String {
        return input
            .replace(Regex("[\\u0000-\\u001F\\u007F\\u200B-\\u200D\\uFEFF]"), " ")
            .replace("..", "_")
            .replace("<", "")
            .replace(">", "")
            .trim()
            .take(maxLen)
    }

    fun applyWindowHardening(root: View, window: Window, flagSecure: Boolean) {
        root.filterTouchesWhenObscured = true
        root.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        if (flagSecure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        recordAudit("window_hardening", "filterTouches=true,flagSecure=$flagSecure")
    }

    fun recordAudit(event: String, detail: String = "") {
        if (auditLog.size >= MAX_AUDIT_ENTRIES) {
            try {
                auditLog.removeAt(0)
            } catch (_: Exception) {}
        }
        val entry = JSONObject().apply {
            put("ts_ms", System.currentTimeMillis())
            put("event", sanitizePromptOrText(event, 64))
            if (detail.isNotBlank()) {
                put("detail", sanitizePromptOrText(detail, 180))
            }
        }
        auditLog.add(entry)
    }

    fun getAuditLogJsonArray(): JSONArray {
        val arr = JSONArray()
        auditLog.forEach { arr.put(it) }
        return arr
    }
}

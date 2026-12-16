package com.meganevra.dragonfly

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.view.Window
import org.json.JSONArray
import org.json.JSONObject

/**
 * Hardware silicon profiler & thermal throttling guard inspired by
 * local-ai-mobile (Apache-2.0) and jegly/Box sustained performance mode.
 */
object HardwareSiliconProfiler {

    private fun thermalStatusName(status: Int): String {
        return when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN($status)"
        }
    }

    fun getCurrentThermalStatusName(context: Context): String {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return thermalStatusName(powerManager.currentThermalStatus)
    }

    fun getSocName(): String = Build.SOC_MODEL.ifBlank { Build.HARDWARE }

    fun isAllowedPhase0Device(): Boolean {
        val model = Build.MODEL
        val soc = getSocName()
        return (model == "SM-A075F" && soc == "MT6789") ||
               (model == "SM-A336B" && soc == "s5e8825")
    }

    fun setSustainedPerformance(window: Window, enabled: Boolean) {
        try {
            window.setSustainedPerformanceMode(enabled)
        } catch (_: Exception) {}
    }

    fun getSiliconTelemetryJson(context: Context, hardOffline: Boolean): JSONObject {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)

        val thermalStatus = powerManager.currentThermalStatus
        val thermalLabel = thermalStatusName(thermalStatus)
        val shouldThrottle = thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val availRamMb = memInfo.availMem / (1024L * 1024L)
        val cores = Runtime.getRuntime().availableProcessors()
        val soc = Build.SOC_MODEL.ifBlank { Build.HARDWARE }

        val distilledSummary = "SoC=$soc | Cores=$cores | RAM=${availRamMb}/${totalRamMb}MB | Thermal=$thermalLabel | Throttle=$shouldThrottle | Offline=$hardOffline"
            .take(300)

        return JSONObject().apply {
            put("soc_model", soc)
            put("hardware", Build.HARDWARE)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            put("cpu_cores", cores)
            put("total_ram_mb", totalRamMb)
            put("avail_ram_mb", availRamMb)
            put("low_memory", memInfo.lowMemory)
            put("thermal_status_code", thermalStatus)
            put("thermal_status", thermalLabel)
            put("should_throttle", shouldThrottle)
            put("hard_offline_mode", hardOffline)
            put("distilled_summary", distilledSummary)
        }
    }
}

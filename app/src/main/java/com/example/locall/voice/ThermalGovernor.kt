package com.example.locall.voice

import android.content.Context
import android.os.Build
import android.os.PowerManager


object ThermalGovernor {


    fun decodeThreads(context: Context): Int = decodeThreadsFor(status(context))

    fun status(context: Context): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return PowerManager.THERMAL_STATUS_NONE
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.currentThermalStatus
    }

    /**
     * Thermal headroom forecast: 0.0 = cool, 1.0 = throttling imminent. Returns [Float.NaN]
     * below API 30, when the device doesn't support it, or if polled too frequently.
     */
    fun headroom(context: Context, forecastSeconds: Int = 10): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return Float.NaN
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return runCatching { pm.getThermalHeadroom(forecastSeconds) }.getOrDefault(Float.NaN)
    }

    /**
     * Production decode thread count. Cool cap is 3 (not 4): measured on the 8 Elite, 3 threads costs
     * ~17% less CPU-work per token for ~9% slower decode at equal peak temperature — an efficiency
     * choice. Keep in step with `suggested_decode_threads` in cpu_topology.cpp.
     */
    fun decodeThreadsFor(status: Int): Int = when {
        status >= PowerManager.THERMAL_STATUS_SEVERE -> 1
        status == PowerManager.THERMAL_STATUS_MODERATE -> 2
        else -> 3
    }

    fun statusName(status: Int): String = when (status) {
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

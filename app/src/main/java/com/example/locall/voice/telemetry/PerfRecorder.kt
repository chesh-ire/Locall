package com.example.locall.voice.telemetry

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Passive field-performance recorder. Every production inference already funnels through
 * [com.example.locall.voice.PerfTrace.end]; that calls [record], which snapshots cheap device context
 * (battery, charging, screen) and inserts a row off the inference thread. Testers never have to run
 * a benchmark — just use the app, then hit "Export" in Perf Lab → Field.
 *
 * Cost per inference: one sticky-broadcast read + one Room insert on Dispatchers.IO. No network.
 */
object PerfRecorder {

    private const val TAG = "PerfRecorder"
    private const val PREFS = "perf_recorder"
    private const val KEY_ENABLED = "enabled"
    const val MAX_ROWS = 5000
    private const val TRIM_EVERY = 100

    private var appContext: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sinceTrim = AtomicInteger()

    @Volatile
    var enabled: Boolean = true
        private set

    fun attach(context: Context) {
        if (appContext != null) return
        val app = context.applicationContext
        appContext = app
        enabled = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(context: Context, on: Boolean) {
        attach(context)
        enabled = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, on).apply()
    }

    /** Raw values from PerfTrace; context (battery/screen) is sampled here. */
    fun record(
        tag: String,
        wallMs: Long,
        queueMs: Long,
        cpuMs: Long,
        decodeThreads: Int,
        metricsCsv: String?,
        thermalStart: Int,
        thermalEnd: Int,
        headroomStart: Float,
        headroomEnd: Float,
    ) {
        val ctx = appContext ?: return
        if (!enabled) return
        val p = metricsCsv?.split(',').orEmpty()
        fun d(i: Int) = p.getOrNull(i)?.trim()?.toDoubleOrNull() ?: 0.0
        val now = System.currentTimeMillis()
        scope.launch {
            try {
                val battery = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
                val tempTenths = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                    ?: Int.MIN_VALUE
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                val dao = TelemetryDatabase.get(ctx).dao()
                dao.insert(
                    PerfEventEntity(
                        tsMs = now,
                        tag = tag,
                        wallMs = wallMs,
                        queueMs = queueMs,
                        cpuMs = cpuMs,
                        parallelism = if (wallMs > 0) cpuMs.toDouble() / wallMs else 0.0,
                        decodeThreads = decodeThreads,
                        promptTokens = d(0).toInt(),
                        generatedTokens = d(1).toInt(),
                        prefillMs = d(2),
                        decodeMs = d(3),
                        rssKb = d(4).toLong(),
                        thermalStart = thermalStart,
                        thermalEnd = thermalEnd,
                        headroomStart = headroomStart,
                        headroomEnd = headroomEnd,
                        batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else -1,
                        charging = plugged != 0,
                        screenOn = pm.isInteractive,
                        batteryTempC = if (tempTenths == Int.MIN_VALUE) Float.NaN else tempTenths / 10f,
                    ),
                )
                if (sinceTrim.incrementAndGet() >= TRIM_EVERY) {
                    sinceTrim.set(0)
                    dao.trimTo(MAX_ROWS)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "record failed", t) // telemetry must never break inference
            }
        }
    }
}

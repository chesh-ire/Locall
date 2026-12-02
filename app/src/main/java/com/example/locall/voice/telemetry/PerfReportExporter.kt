package com.example.locall.voice.telemetry

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.example.locall.voice.ThermalGovernor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Builds a self-contained JSON report (device profile + per-tag summary + every recorded event) and
 * hands it to the Android share sheet. Contains no user content — see [PerfEventEntity].
 */
object PerfReportExporter {

    const val SCHEMA_VERSION = 1
    private const val MODEL = "Llama-3.2-1B-Instruct-Q4_K_M"

    data class Summary(
        val count: Int,
        val firstTs: Long?,
        val byTag: List<TagStats>,
    )

    data class TagStats(
        val tag: String,
        val n: Int,
        val medianWallMs: Long,
        val medianPrefillTokPerSec: Double,
        val medianDecodeTokPerSec: Double,
        val hotPct: Int, // % of calls ending at thermal ≥ MODERATE
    )

    suspend fun summary(context: Context): Summary {
        val dao = TelemetryDatabase.get(context).dao()
        val events = dao.all()
        return Summary(events.size, events.firstOrNull()?.tsMs, tagStats(events))
    }

    suspend fun clear(context: Context) = TelemetryDatabase.get(context).dao().clear()

    /** Writes the report into cache and returns a share Intent (chooser), or null if nothing recorded. */
    suspend fun buildShareIntent(context: Context): Intent? {
        val events = TelemetryDatabase.get(context).dao().all()
        if (events.isEmpty()) return null
        val json = JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("installId", installId(context))
            put("device", deviceInfo(context))
            put("summary", JSONArray().apply {
                tagStats(events).forEach { s ->
                    put(JSONObject().apply {
                        put("tag", s.tag); put("n", s.n)
                        put("medianWallMs", s.medianWallMs)
                        put("medianPrefillTokPerSec", s.medianPrefillTokPerSec)
                        put("medianDecodeTokPerSec", s.medianDecodeTokPerSec)
                        put("hotPct", s.hotPct)
                    })
                }
            })
            put("events", JSONArray().apply { events.forEach { put(it.toJson()) } })
        }

        val dir = File(context.cacheDir, "perf_export").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // keep only the latest export
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val safeModel = Build.MODEL.replace(Regex("[^A-Za-z0-9]+"), "_")
        val file = File(dir, "locall-perf-$safeModel-$stamp.json")
        file.writeText(json.toString(1))

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "LocaLL perf report – ${Build.MANUFACTURER} ${Build.MODEL}")
            putExtra(
                Intent.EXTRA_TEXT,
                "LocaLL performance report: ${events.size} inferences from ${Build.MANUFACTURER} ${Build.MODEL}.",
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share perf report")
    }

    private fun deviceInfo(context: Context): JSONObject = JSONObject().apply {
        put("manufacturer", Build.MANUFACTURER)
        put("model", Build.MODEL)
        put("device", Build.DEVICE)
        put("board", Build.BOARD)
        put("hardware", Build.HARDWARE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            put("socManufacturer", Build.SOC_MANUFACTURER)
            put("socModel", Build.SOC_MODEL)
        }
        put("sdkInt", Build.VERSION.SDK_INT)
        put("release", Build.VERSION.RELEASE)
        put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
        put("cores", Runtime.getRuntime().availableProcessors())
        put("coreMaxFreqKhz", JSONArray(coreMaxFreqs()))
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        put("totalRamMb", mi.totalMem / (1024 * 1024))
        put("lowRamDevice", am.isLowRamDevice)
        val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
        put("appVersion", pkg.versionName)
        put("appVersionCode", if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else @Suppress("DEPRECATION") pkg.versionCode.toLong())
        put("llmModel", MODEL)
    }

    /** Per-core cpuinfo_max_freq; reveals big.LITTLE layout. -1 where unreadable. */
    private fun coreMaxFreqs(): List<Long> = (0 until Runtime.getRuntime().availableProcessors()).map { i ->
        runCatching {
            File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
        }.getOrDefault(-1L)
    }

    /** Random, app-scoped ID so multiple exports from one tester can be grouped. Not tied to the person. */
    private fun installId(context: Context): String {
        val prefs = context.getSharedPreferences("perf_recorder", Context.MODE_PRIVATE)
        return prefs.getString("install_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("install_id", it).apply()
        }
    }

    private fun tagStats(events: List<PerfEventEntity>): List<TagStats> =
        events.groupBy { it.tag }.map { (tag, es) ->
            TagStats(
                tag = tag,
                n = es.size,
                medianWallMs = median(es.map { it.wallMs.toDouble() }).toLong(),
                medianPrefillTokPerSec = round1(median(es.filter { it.prefillMs > 0 }
                    .map { it.promptTokens / (it.prefillMs / 1000.0) })),
                medianDecodeTokPerSec = round1(median(es.filter { it.decodeMs > 0 && it.generatedTokens > 0 }
                    .map { it.generatedTokens / (it.decodeMs / 1000.0) })),
                hotPct = es.count { it.thermalEnd >= android.os.PowerManager.THERMAL_STATUS_MODERATE } * 100 / es.size,
            )
        }.sortedByDescending { it.n }

    private fun median(xs: List<Double>): Double {
        if (xs.isEmpty()) return 0.0
        val s = xs.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
    }

    private fun round1(v: Double) = Math.round(v * 10) / 10.0

    private fun PerfEventEntity.toJson() = JSONObject().apply {
        put("ts", tsMs); put("tag", tag)
        put("wallMs", wallMs); put("queueMs", queueMs); put("cpuMs", cpuMs)
        put("par", round1(parallelism)); put("decodeThreads", decodeThreads)
        put("promptTok", promptTokens); put("genTok", generatedTokens)
        put("prefillMs", round1(prefillMs)); put("decodeMs", round1(decodeMs))
        put("rssMb", rssKb / 1024)
        put("thermalStart", ThermalGovernor.statusName(thermalStart))
        put("thermalEnd", ThermalGovernor.statusName(thermalEnd))
        // JSONObject rejects NaN — emit null instead.
        put("headroomStart", if (headroomStart.isNaN()) JSONObject.NULL else headroomStart.toDouble())
        put("headroomEnd", if (headroomEnd.isNaN()) JSONObject.NULL else headroomEnd.toDouble())
        put("batteryPct", batteryPct); put("charging", charging); put("screenOn", screenOn)
        put("batteryTempC", if (batteryTempC.isNaN()) JSONObject.NULL else batteryTempC.toDouble())
    }
}

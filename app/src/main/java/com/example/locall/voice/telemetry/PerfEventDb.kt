package com.example.locall.voice.telemetry

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * One production inference, recorded passively from [com.example.locall.voice.PerfTrace.end].
 *
 * NUMBERS ONLY — never prompt text, transcripts, email/notification content. [tag] is the
 * developer-chosen call-site label (e.g. "json", "text.stream"), not user content.
 */
@Entity(tableName = "perf_event")
data class PerfEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tsMs: Long,               // wall-clock time of completion
    val tag: String,
    val wallMs: Long,
    val queueMs: Long,
    val cpuMs: Long,
    val parallelism: Double,      // cpu/wall ≈ cores busy
    val decodeThreads: Int,       // 0 = auto
    val promptTokens: Int,
    val generatedTokens: Int,
    val prefillMs: Double,
    val decodeMs: Double,
    val rssKb: Long,
    val thermalStart: Int,        // PowerManager.THERMAL_STATUS_*
    val thermalEnd: Int,
    val headroomStart: Float,     // NaN when unavailable
    val headroomEnd: Float,
    val batteryPct: Int,          // -1 unknown
    val charging: Boolean,
    val screenOn: Boolean,
    val batteryTempC: Float,      // NaN unknown
)

@Dao
interface PerfEventDao {
    @Insert
    suspend fun insert(e: PerfEventEntity)

    @Query("SELECT * FROM perf_event ORDER BY tsMs ASC")
    suspend fun all(): List<PerfEventEntity>

    @Query("SELECT COUNT(*) FROM perf_event")
    suspend fun count(): Int

    @Query("SELECT MIN(tsMs) FROM perf_event")
    suspend fun firstTs(): Long?

    /** Keep the table bounded: drop everything but the newest [keep] rows. */
    @Query("DELETE FROM perf_event WHERE id NOT IN (SELECT id FROM perf_event ORDER BY id DESC LIMIT :keep)")
    suspend fun trimTo(keep: Int)

    @Query("DELETE FROM perf_event")
    suspend fun clear()
}

@Database(entities = [PerfEventEntity::class], version = 1, exportSchema = false)
abstract class TelemetryDatabase : RoomDatabase() {
    abstract fun dao(): PerfEventDao

    companion object {
        @Volatile private var instance: TelemetryDatabase? = null

        fun get(context: Context): TelemetryDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext, TelemetryDatabase::class.java, "telemetry.db",
                ).fallbackToDestructiveMigration(true).build().also { instance = it }
            }
    }
}

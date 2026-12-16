package io.github.qymartin.crosssync.fitness

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import io.github.qymartin.crosssync.healthconnect.HealthConnectSink
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.reflect.KClass

/**
 * Reads calories, weight, body fat and sleep from Health Connect.
 *
 * Only one device is worn at a time, so when several apps hold the same kind of data for a day,
 * the others are copies or fallback estimates (e.g. basal-only calories). So per day, one app is
 * used, never summed across apps: the app with the highest calorie total, and for sleep the app
 * with the longest total sleep. Weight and body fat are averaged over all readings of the day.
 */
class HealthConnectFitnessReader(context: Context) : FitnessReader {
    private val ctx = context.applicationContext
    private val client by lazy { HealthConnectClient.getOrCreate(ctx) }
    private val zone: ZoneId get() = ZoneId.systemDefault()

    override fun requiredPermissions(): Set<String> = setOf(
        HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(WeightRecord::class),
        HealthPermission.getReadPermission(BodyFatRecord::class),
        HealthPermission.getReadPermission(SleepSessionRecord::class),
        // Without this, Health Connect only returns the last 30 days.
        READ_HISTORY,
    )

    override suspend fun missingPermissions(): Set<String> {
        if (!HealthConnectSink.isAvailable(ctx)) return setOf(HealthConnectSink.UNAVAILABLE)
        return requiredPermissions() - client.permissionController.getGrantedPermissions()
    }

    override suspend fun read(from: LocalDate, to: LocalDate): Map<LocalDate, DayStats> {
        // Start a day early so a night that ends on `from` is included.
        val start = from.minusDays(1).atStartOfDay(zone).toInstant()
        val end = to.plusDays(1).atStartOfDay(zone).toInstant()
        val inRange = { d: LocalDate -> !d.isBefore(from) && !d.isAfter(to) }

        val calories = caloriesByDay(readAll(TotalCaloriesBurnedRecord::class, start, end))

        val weight = readAll(WeightRecord::class, start, end)
            .groupBy({ dateOf(it.time, it.zoneOffset) }, { it.weight.inKilograms })
            .mapValues { it.value.average() }

        val fat = readAll(BodyFatRecord::class, start, end)
            .groupBy({ dateOf(it.time, it.zoneOffset) }, { it.percentage.value })
            .mapValues { it.value.average() }

        val nights = readAll(SleepSessionRecord::class, start, end)
            .groupBy { dateOf(it.endTime, it.endZoneOffset) to it.metadata.dataOrigin.packageName }
            .entries.groupBy({ it.key.first }, { sleepOf(it.value) })
            .mapValues { (_, perApp) -> perApp.maxBy { it.total ?: 0.0 } }

        val dates = (calories.keys + weight.keys + fat.keys + nights.keys).filter(inRange).toSortedSet()
        return dates.associateWith { d ->
            val n = nights[d]
            DayStats(calories[d], weight[d], fat[d], n?.total, n?.light, n?.deep, n?.rem)
        }.filterValues { !it.isEmpty() }
    }

    /**
     * Calories per day. This app's own records (written by Sync) are Garmin's official daily
     * totals, so on days that have one it is used as is, and its day is read from its record id
     * ("garmin-total_calories-YYYY-MM-DD"), not from its start time: after a time zone change
     * neighbouring days overlap and a start time can fall on the wrong date.
     * Days without one: each app's records are summed and the app with the highest total is used.
     */
    private fun caloriesByDay(records: List<TotalCaloriesBurnedRecord>): Map<LocalDate, Double> {
        val (own, others) = records.partition { it.metadata.dataOrigin.packageName == ctx.packageName }
        val official = own.mapNotNull { r ->
            val d = OWN_CALORIES_ID.matchEntire(r.metadata.clientRecordId ?: "")?.groupValues?.get(1)
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            d?.let { it to r.energy.inKilocalories }
        }.toMap()
        val fallback = (others + own.filter { OWN_CALORIES_ID.matchEntire(it.metadata.clientRecordId ?: "") == null })
            .groupBy({ dateOf(it.startTime, it.startZoneOffset) to it.metadata.dataOrigin.packageName }, { it.energy.inKilocalories })
            .entries.groupBy({ it.key.first }, { it.value.sum() })
            .mapValues { (_, perApp) -> perApp.max() }
        return fallback + official
    }

    private data class Night(val total: Double?, val light: Double?, val deep: Double?, val rem: Double?)

    /** Total sleep = light + deep + REM (+ unstaged "asleep"); awake time is not counted. */
    private fun sleepOf(sessions: List<SleepSessionRecord>): Night {
        var light = 0.0; var deep = 0.0; var rem = 0.0; var other = 0.0
        sessions.forEach { s ->
            if (s.stages.isEmpty()) {
                other += Duration.between(s.startTime, s.endTime).toMinutes()
            } else s.stages.forEach { st ->
                val m = Duration.between(st.startTime, st.endTime).toMinutes().toDouble()
                when (st.stage) {
                    SleepSessionRecord.STAGE_TYPE_LIGHT -> light += m
                    SleepSessionRecord.STAGE_TYPE_DEEP -> deep += m
                    SleepSessionRecord.STAGE_TYPE_REM -> rem += m
                    SleepSessionRecord.STAGE_TYPE_SLEEPING -> other += m
                    else -> Unit // awake, out of bed, unknown
                }
            }
        }
        val total = light + deep + rem + other
        if (total <= 0) return Night(null, null, null, null)
        val staged = light + deep + rem > 0
        return Night(
            total,
            if (staged) light / total * 100 else null,
            if (staged) deep / total * 100 else null,
            if (staged) rem / total * 100 else null,
        )
    }

    private fun dateOf(t: Instant, offset: ZoneOffset?): LocalDate =
        t.atOffset(offset ?: zone.rules.getOffset(t)).toLocalDate()

    private suspend fun <T : Record> readAll(type: KClass<T>, start: Instant, end: Instant): List<T> {
        val out = mutableListOf<T>()
        var token: String? = null
        do {
            val resp = client.readRecords(
                ReadRecordsRequest(
                    recordType = type,
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                    pageSize = 5000,
                    pageToken = token,
                )
            )
            out += resp.records
            token = resp.pageToken
        } while (token != null)
        return out
    }

    companion object {
        /** Id of a daily total written by Sync; group 1 is the Garmin calendar date. */
        private val OWN_CALORIES_ID = Regex(".+-total_calories-(\\d{4}-\\d{2}-\\d{2})")
        const val READ_HISTORY = "android.permission.health.READ_HEALTH_DATA_HISTORY"
    }
}

package org.mindtime.app.core

import java.time.LocalDate
import java.time.ZoneId

/** Records which monitoring measurements are permitted and identifies disabled features (NFR-03). */
data class PermissionState(
    val usageAccess: Boolean,
    val enforcementAccess: Boolean,
    val microphone: Boolean,
    val lightSensorAvailable: Boolean,
    val soundWarningEnabled: Boolean,
    val brightnessWarningEnabled: Boolean
) {
    fun disabledFeatures(): List<String> = buildList {
        if (!usageAccess) add("Usage tracking (Usage Access denied)")
        if (!enforcementAccess) add("App blocking enforcement (Accessibility access missing)")
        if (soundWarningEnabled && !microphone) add("Sound-level warnings (Microphone permission denied)")
        if (brightnessWarningEnabled && !lightSensorAvailable) add("Brightness warnings (Light sensor unavailable)")
    }
}

data class WarningSignal(val kind: String, val message: String)

/** Evaluates continuous-scrolling and optional environmental warnings (FR-05, NFR-03). */
class Monitor(
    var scrollThresholdMinutes: Int = 20,
    var maxAmbientLux: Float = 15f,
    var maxSoundDb: Double = 75.0
) {
    fun evaluateWarnings(
        continuousScrollMs: Long,
        ambientLux: Float?,
        soundDb: Double?,
        permissions: PermissionState
    ): List<WarningSignal> {
        val signals = mutableListOf<WarningSignal>()
        if (scrollThresholdMinutes > 0 && continuousScrollMs >= scrollThresholdMinutes * 60_000L) {
            val mins = continuousScrollMs / 60_000L
            signals.add(WarningSignal("SCROLL", "Continuous use reached $mins min. Consider taking a short break."))
        }
        if (permissions.brightnessWarningEnabled && permissions.lightSensorAvailable && ambientLux != null && ambientLux < maxAmbientLux) {
            signals.add(WarningSignal("BRIGHTNESS", "Low ambient light (${ambientLux.toInt()} lux). Increase room lighting or rest your eyes."))
        }
        if (permissions.soundWarningEnabled && permissions.microphone && soundDb != null && soundDb > maxSoundDb) {
            signals.add(WarningSignal("SOUND", "High ambient sound level (${soundDb.toInt()} dB) detected."))
        }
        return signals
    }
}

data class SleepEstimate(
    val date: LocalDate,
    val startTime: Long?,
    val endTime: Long?,
    val durationMs: Long?,
    val available: Boolean,
    val label: String
)

object SleepEstimator {
    private const val MIN_SLEEP_GAP_MS = 2 * 3_600_000L

    /**
     * Estimates overnight inactivity from the last evening activity (19:00 previous day..04:00 wakeDate)
     * to the first morning pickup (04:00..12:00 wakeDate). Missing observations return "Unavailable" (FR-06, AC-06).
     */
    fun estimate(allActiveSpans: List<Span>, wakeDate: LocalDate, zone: ZoneId): SleepEstimate {
        val merged = Intervals.merge(allActiveSpans)
        if (merged.isEmpty()) {
            return SleepEstimate(wakeDate, null, null, null, false, "Unavailable (no overnight observations)")
        }
        val eveningStart = wakeDate.minusDays(1).atTime(19, 0).atZone(zone).toInstant().toEpochMilli()
        val splitPoint = wakeDate.atTime(4, 0).atZone(zone).toInstant().toEpochMilli()
        val morningEnd = wakeDate.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

        val eveningLastEnd = Intervals.clip(merged, eveningStart, splitPoint).maxOfOrNull { it.end }
        val morningFirstStart = Intervals.clip(merged, splitPoint, morningEnd).minOfOrNull { it.start }

        if (eveningLastEnd == null || morningFirstStart == null) {
            return SleepEstimate(wakeDate, null, null, null, false, "Unavailable (insufficient overnight activity data)")
        }
        val gap = morningFirstStart - eveningLastEnd
        if (gap < MIN_SLEEP_GAP_MS) {
            return SleepEstimate(wakeDate, null, null, null, false, "Unavailable (no sustained overnight gap)")
        }
        val hours = gap / 3_600_000L
        val mins = (gap % 3_600_000L) / 60_000L
        return SleepEstimate(
            date = wakeDate,
            startTime = eveningLastEnd,
            endTime = morningFirstStart,
            durationMs = gap,
            available = true,
            label = "${hours}h ${mins}m overnight inactivity"
        )
    }
}

data class DailyUsageReport(
    val date: LocalDate,
    val perAppMs: Map<String, Long>,
    val totalMs: Long,
    val lastSyncTime: Long
)

data class WeeklyReport(
    val endDate: LocalDate,
    val dailyTotalsMs: Map<LocalDate, Long>,
    val totalMs: Long,
    val sleepEstimate: SleepEstimate,
    val lastSyncTime: Long
)

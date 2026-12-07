package org.mindtime.app.core

import java.time.Instant
import java.time.ZoneId

data class Span(val start: Long, val end: Long)

object Intervals {
    fun merge(spans: List<Span>): List<Span> {
        val result = mutableListOf<Span>()
        spans.filter { it.end > it.start }.sortedBy { it.start }.forEach { next ->
            val previous = result.lastOrNull()
            if (previous != null && next.start <= previous.end) {
                result[result.lastIndex] = Span(previous.start, maxOf(previous.end, next.end))
            } else result.add(next)
        }
        return result
    }

    fun clip(spans: List<Span>, start: Long, end: Long) =
        merge(spans.map { Span(maxOf(it.start, start), minOf(it.end, end)) })

    fun subtract(spans: List<Span>, excluded: List<Span>): List<Span> {
        var result = merge(spans)
        merge(excluded).forEach { cut ->
            result = result.flatMap { span ->
                if (cut.end <= span.start || cut.start >= span.end) listOf(span)
                else listOf(
                    Span(span.start, minOf(span.end, cut.start)),
                    Span(maxOf(span.start, cut.end), span.end)
                ).filter { it.end > it.start }
            }
        }
        return result
    }

    fun duration(spans: List<Span>) = merge(spans).sumOf { it.end - it.start }
}

fun dayStart(now: Long, zone: ZoneId): Long = Instant.ofEpochMilli(now).atZone(zone)
    .toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()

fun observationSpan(lastWall: Long, now: Long, lastElapsed: Long, elapsed: Long): Span? {
    val wallDelta = now - lastWall
    val elapsedDelta = elapsed - lastElapsed
    return if (wallDelta in 1..5_000 && kotlin.math.abs(wallDelta - elapsedDelta) < 1_000)
        Span(lastWall, now) else null
}

enum class EventKind { RESUME, PAUSE, SCREEN_OFF, SCREEN_ON, LOCK, UNLOCK, SHUTDOWN, STARTUP }
data class AppEvent(val time: Long, val kind: EventKind, val pkg: String = "")

data class MultiAppReplay(
    val perAppSpans: Map<String, List<Span>>,
    val allActiveSpans: List<Span>,
    val foreground: String?,
    val hasEvents: Boolean
)

/** Replays Android usage events into merged per-app foreground intervals without double-counting. */
object AppUsageReplay {
    fun replayPerApp(
        events: List<AppEvent>,
        start: Long,
        now: Long,
        excludedPackages: Set<String> = emptySet()
    ): MultiAppReplay {
        var foreground: String? = null
        var interactive = true
        var unlocked = true
        var cursor = events.minOfOrNull { it.time } ?: start
        val rawPerApp = linkedMapOf<String, MutableList<Span>>()
        val allActive = mutableListOf<Span>()

        fun recordActive(from: Long, to: Long) {
            if (to <= from) return
            val clippedStart = maxOf(from, start)
            if (to <= clippedStart) return
            val pkg = foreground
            if (pkg != null && interactive && unlocked) {
                allActive.add(Span(clippedStart, to))
                if (pkg !in excludedPackages) {
                    rawPerApp.getOrPut(pkg) { mutableListOf() }.add(Span(clippedStart, to))
                }
            }
        }

        events.filter { it.time <= now }.sortedBy { it.time }.forEach { event ->
            recordActive(cursor, event.time)
            when (event.kind) {
                EventKind.RESUME -> foreground = event.pkg.takeIf { it.isNotBlank() }
                EventKind.PAUSE -> if (foreground == event.pkg) foreground = null
                EventKind.SCREEN_OFF -> interactive = false
                EventKind.SCREEN_ON -> interactive = true
                EventKind.LOCK -> unlocked = false
                EventKind.UNLOCK -> unlocked = true
                EventKind.SHUTDOWN, EventKind.STARTUP -> {
                    foreground = null; interactive = false; unlocked = false
                }
            }
            cursor = event.time
        }
        recordActive(cursor, now)

        val mergedPerApp = rawPerApp.mapValues { (_, list) -> Intervals.clip(list, start, now) }
            .filterValues { it.isNotEmpty() }
        return MultiAppReplay(
            perAppSpans = mergedPerApp,
            allActiveSpans = Intervals.clip(allActive, start, now),
            foreground = foreground.takeIf { interactive && unlocked },
            hasEvents = events.isNotEmpty()
        )
    }
}

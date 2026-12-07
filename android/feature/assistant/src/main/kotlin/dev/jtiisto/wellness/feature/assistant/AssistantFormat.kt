package dev.jtiisto.wellness.feature.assistant

import dev.jtiisto.wellness.core.data.sync.DebugLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Display-only timestamp and elapsed-clock formatters for the Assistant module.
 *
 * Like `AnalysisFormat`, these format human-facing Assistant record timestamps
 * (`created_at`, `started_at`, `completed_at`, `updated_at`) — never sync
 * tokens, which Assistant does not have. Nothing in this object throws.
 */
object AssistantFormat {

    /** `18:30` (24-hour tabular time for turn eyebrows: `YOU · 18:30`). */
    fun formatTurnTime(iso: String?, zone: ZoneId, debugLog: DebugLog? = null): String {
        if (iso.isNullOrBlank()) return ""
        val formatted = timeOrNull { TURN_TIME_FORMATTER.format(Instant.parse(iso).atZone(zone)) }
        if (formatted == null) debugLog?.log(TAG, "unparseable turn timestamp")
        return formatted.orEmpty()
    }

    /** `Jan 15, 2030, 6:40 PM` (History list row timestamp). */
    fun formatTimestamp(iso: String?, zone: ZoneId, debugLog: DebugLog? = null): String {
        if (iso.isNullOrBlank()) return ""
        val formatted = timeOrNull { HISTORY_FORMATTER.format(Instant.parse(iso).atZone(zone)) }
        if (formatted == null) debugLog?.log(TAG, "unparseable history timestamp")
        return formatted.orEmpty()
    }

    /** Non-negative whole seconds elapsed between [startedAt] and [nowMillis]. */
    fun elapsedSeconds(startedAt: String?, nowMillis: Long, debugLog: DebugLog? = null): Long {
        if (startedAt.isNullOrBlank()) return 0L
        val started = timeOrNull { Instant.parse(startedAt).toEpochMilli() }
        if (started == null) {
            debugLog?.log(TAG, "unparseable started_at")
            return 0L
        }
        return ((nowMillis - started) / MILLIS_PER_SECOND).coerceAtLeast(0L)
    }

    /** `45s`, `2m 5s`. */
    fun formatElapsed(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        if (safe < SECONDS_PER_MINUTE) return "${safe}s"
        return "${safe / SECONDS_PER_MINUTE}m ${safe % SECONDS_PER_MINUTE}s"
    }

    /**
     * Discrete 1-second formatted elapsed clock stream (`0s`, `1s`, …, `2m 5s`),
     * kept in pure JVM code so virtual-time unit tests cover the ticker loop.
     */
    fun elapsedClockFlow(
        startedAt: String?,
        nowMillis: () -> Long = System::currentTimeMillis,
        tickMs: Long = MILLIS_PER_SECOND,
        debugLog: DebugLog? = null,
    ): Flow<String> = flow {
        val interval = tickMs.coerceAtLeast(1L)
        while (true) {
            emit(formatElapsed(elapsedSeconds(startedAt, nowMillis(), debugLog)))
            delay(interval)
        }
    }

    private inline fun <T> timeOrNull(block: () -> T): T? = try {
        block()
    } catch (_: DateTimeException) {
        null
    } catch (_: ArithmeticException) {
        null
    }

    private const val TAG = "assistant"
    private const val MILLIS_PER_SECOND = 1_000L
    private const val SECONDS_PER_MINUTE = 60L

    private val TURN_TIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    private val HISTORY_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM d, yyyy, h:mm a", Locale.US)
}

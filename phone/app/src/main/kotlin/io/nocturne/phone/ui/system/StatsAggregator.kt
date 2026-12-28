package io.nocturne.phone.ui.system

import io.nocturne.phone.data.stats.StatsEvent
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Stats aggregator (pure JVM).
 *
 * Reads the local-only `stats/phone-<deviceid>.jsonl` produced by
 * StatsWriter and rolls it up into the shape the System / Stats screen
 * renders: hero counts, top-played list, and a 7d × 24h heatmap.
 *
 * Spec discipline (docs/jsonl-spec.md §8): malformed lines are silently
 * skipped; the screen never shows an error toast for a parse failure.
 *
 * The `zone` parameter exists so unit tests can pin to UTC and skip CI tz
 * variability; production callers omit it and get the device's local zone.
 */
data class TopPlayedRow(
    val trackId: String,
    val playCount: Int,
    val lastPlayedMs: Long,
)

data class StatsView(
    val playCount: Int,
    val skipCount: Int,
    val totalListenedMs: Long,
    val uniqueTrackCount: Int,
    val topPlayed: List<TopPlayedRow>,
    val perTrackPlays: Map<String, Int>,
    val perTrackListenedMs: Map<String, Long>,
    val heatmap: Array<LongArray>,        // [day 0..6][hour 0..23]; day 6 = today('s weekday)
    val heatmapNormalized: Array<FloatArray>,
    val windowStartMs: Long,
    /** Weekday of each heatmap row; the last row is today. */
    val heatmapDays: List<DayOfWeek> = emptyList(),
    /**
     * trackId -> max ev.ts observed for that track. Already computed inside
     * [StatsAggregator.aggregate]; exposed for the Tracks-tab "recently
     * listened" sort mode.
     */
    val perTrackLastTs: Map<String, Long> = emptyMap(),
    /** trackId -> recent quick skips, for the Tracks-tab "most" sort. */
    val perTrackQuickSkips: Map<String, Int> = emptyMap(),
) {
    companion object {
        fun empty(windowStartMs: Long = 0L): StatsView = StatsView(
            playCount = 0,
            skipCount = 0,
            totalListenedMs = 0L,
            uniqueTrackCount = 0,
            topPlayed = emptyList(),
            perTrackPlays = emptyMap(),
            perTrackListenedMs = emptyMap(),
            heatmap = Array(7) { LongArray(24) },
            heatmapNormalized = Array(7) { FloatArray(24) },
            windowStartMs = windowStartMs,
            perTrackLastTs = emptyMap(),
        )
    }
}

object StatsAggregator {
    // Lenient parser — future spec additions (extra fields) must not crash
    // the screen. Contrast with JsonlFileWriter's strict default Json
    // instance (writer is the source of truth, reader is forgiving).
    private val json = Json { ignoreUnknownKeys = true }

    const val WEEK_MS = 7L * 24L * 60L * 60L * 1000L
    const val MONTH_MS = 30L * 24L * 60L * 60L * 1000L
    const val YEAR_MS = 365L * 24L * 60L * 60L * 1000L

    private const val FUTURE_TOLERANCE_MS = 86_400_000L  // 1 day

    // A quick skip: left after 1-30 s heard. Under a second is flicking past
    // to another song. Skips are forgotten after 90 days, and those before
    // 2026-11-09 never count: many plays were lost then, but no skips. A skip
    // in a vibe mix means "wrong mood" and never counts either.
    // The desktop's top_played bucket uses the same rule (resolver.c).
    private val QUICK_SKIP_MS = 1_000L until 30_000L
    const val QUICK_SKIP_WINDOW_MS = 90L * 24L * 60L * 60L * 1000L
    private const val QUICK_SKIPS_SINCE_MS = 1_794_182_400_000L

    fun aggregate(
        lines: Iterator<String>,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        windowMs: Long = WEEK_MS,
        /**
         * When true, skip the `ev.ts < windowStartMs` filter — every event is
         * counted regardless of age. The future-cutoff sanity guard
         * (`ev.ts > nowMs + 1d`) still applies. Used by the Tracks-tab
         * "most listened" / "recently listened" sort modes where the user wants their full play history, not a
         * 7d/30d/1y window.
         */
        allTime: Boolean = false,
        /** Old track id -> id of the same song in today's catalog (TrackHistory). */
        currentIds: Map<String, String> = emptyMap(),
    ): StatsView {
        val windowStartMs = if (allTime) Long.MIN_VALUE else nowMs - windowMs
        val today: LocalDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()

        val perTrack = HashMap<String, IntArray>()       // count
        val perTrackMs = HashMap<String, Long>()         // listened ms per track
        val perTrackLastTs = HashMap<String, Long>()     // last seen ts
        val quickSkips = HashMap<String, Int>()
        val quickSkipsSince = maxOf(QUICK_SKIPS_SINCE_MS, nowMs - QUICK_SKIP_WINDOW_MS)
        val unique = HashSet<String>()
        var playCount = 0
        var skipCount = 0
        var totalListenedMs = 0L
        val heatmap = Array(7) { LongArray(24) }

        val futureCutoff = nowMs + FUTURE_TOLERANCE_MS

        while (lines.hasNext()) {
            val raw = lines.next().trim()
            if (raw.isEmpty()) continue
            val ev: StatsEvent = try {
                json.decodeFromString(StatsEvent.serializer(), raw)
            } catch (_: SerializationException) {
                continue
            } catch (_: IllegalArgumentException) {
                // kotlinx.serialization can also throw IAE for malformed input.
                continue
            }
            if (ev.ts < windowStartMs || ev.ts > futureCutoff) continue
            val track = currentIds[ev.track] ?: ev.track
            when (ev.kind) {
                "play", "skip" -> {
                    if (ev.kind == "play") {
                        playCount += 1
                        unique.add(track)
                        val cnt = perTrack.getOrPut(track) { IntArray(1) }
                        cnt[0] += 1
                        val prevTs = perTrackLastTs[track] ?: Long.MIN_VALUE
                        if (ev.ts > prevTs) perTrackLastTs[track] = ev.ts
                    } else {
                        skipCount += 1
                        if (ev.playedMs in QUICK_SKIP_MS && ev.ts >= quickSkipsSince && ev.mix != StatsEvent.MIX_VIBE) {
                            quickSkips[track] = (quickSkips[track] ?: 0) + 1
                        }
                    }
                    // Time counts for skips too: it was listened to.
                    totalListenedMs += ev.playedMs
                    perTrackMs[track] = (perTrackMs[track] ?: 0L) + ev.playedMs
                    // The week shows its seven dates; longer windows add up every
                    // Monday, every Tuesday, and so on.
                    val ldt = Instant.ofEpochMilli(ev.ts).atZone(zone).toLocalDateTime()
                    val playedDate = ldt.toLocalDate()
                    val daysFromNow = (today.toEpochDay() - playedDate.toEpochDay()).toInt()
                    val rowsBack = if (windowMs > WEEK_MS) Math.floorMod(daysFromNow, 7) else daysFromNow
                    if (rowsBack in 0..6) {
                        val dayIdx = 6 - rowsBack
                        val hourIdx = ldt.hour.coerceIn(0, 23)
                        heatmap[dayIdx][hourIdx] += ev.playedMs
                    }
                }
                else -> {
                    // ignore (per spec)
                }
            }
        }

        // Build topPlayed: sort by (count desc, lastTs desc), take 10.
        val topPlayed: List<TopPlayedRow> = perTrack.entries
            .map { (id, cnt) -> TopPlayedRow(id, cnt[0], perTrackLastTs[id] ?: 0L) }
            .sortedWith(
                compareByDescending<TopPlayedRow> { it.playCount }
                    .thenByDescending { it.lastPlayedMs },
            )
            .take(10)

        // Normalize heatmap.
        var maxCell = 0L
        for (d in 0..6) for (h in 0..23) if (heatmap[d][h] > maxCell) maxCell = heatmap[d][h]
        val heatmapNormalized = Array(7) { FloatArray(24) }
        if (maxCell > 0L) {
            val divisor = maxCell.toFloat()
            for (d in 0..6) for (h in 0..23) {
                heatmapNormalized[d][h] = heatmap[d][h].toFloat() / divisor
            }
        }

        val perTrackPlays: Map<String, Int> =
            perTrack.entries.associate { (id, cnt) -> id to cnt[0] }
        return StatsView(
            playCount = playCount,
            skipCount = skipCount,
            totalListenedMs = totalListenedMs,
            uniqueTrackCount = unique.size,
            topPlayed = topPlayed,
            perTrackPlays = perTrackPlays,
            perTrackListenedMs = perTrackMs,
            heatmap = heatmap,
            heatmapNormalized = heatmapNormalized,
            windowStartMs = windowStartMs,
            heatmapDays = (6L downTo 0L).map { today.minusDays(it).dayOfWeek },
            perTrackLastTs = perTrackLastTs.toMap(),
            perTrackQuickSkips = quickSkips,
        )
    }

    /** Convenience overload for production callers that don't override the zone. */
    fun aggregate(lines: Iterator<String>, nowMs: Long): StatsView =
        aggregate(lines, nowMs, ZoneId.systemDefault())
}

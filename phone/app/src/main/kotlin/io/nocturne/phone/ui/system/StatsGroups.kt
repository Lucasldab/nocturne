package io.nocturne.phone.ui.system

import io.nocturne.phone.data.catalog.accentFold

/**
 * Top-N row for artists / genres on the Stats screen. Spellings that differ
 * only in case or accents share a row, under the most-played spelling.
 */
data class TopGroupRow(
    val label: String,
    val plays: Int,
    val listenedMs: Long,
)

private val guestCredit =
    Regex("""(?<=\S)\s+[(\[]?(?:feat\.|ft\.|feat|ft|featuring|w/)\s+\S.*$""", RegexOption.IGNORE_CASE)

/** "Unprocessed feat. Tim Henson" -> "Unprocessed". Joint credits ("A & B", "A, B") are kept. */
fun mainArtist(name: String): String = name.trim().replace(guestCredit, "")

/** Group per-track totals by [label]; tracks whose label is null or blank are left out. */
fun topGroups(
    plays: Map<String, Int>,
    listenedMs: Map<String, Long>,
    limit: Int = 10,
    label: (String) -> String?,
): List<TopGroupRow> =
    (plays.keys + listenedMs.keys)
        .mapNotNull { id ->
            label(id)?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { TopGroupRow(it, plays[id] ?: 0, listenedMs[id] ?: 0L) }
        }
        .groupBy { accentFold(it.label) }
        .values
        .map { rows ->
            val spelling = rows.groupBy { it.label }
                .maxByOrNull { (_, r) -> r.sumOf { it.plays } }!!.key
            TopGroupRow(spelling, rows.sumOf { it.plays }, rows.sumOf { it.listenedMs })
        }
        .sortedWith(compareByDescending<TopGroupRow> { it.listenedMs }.thenByDescending { it.plays })
        .take(limit)

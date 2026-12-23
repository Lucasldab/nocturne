package io.nocturne.phone.ui.search

import io.nocturne.phone.data.catalog.accentFold

private val FTS_FORBIDDEN_CHARS = Regex("[\"*\\-+:()]")
private val WS_RUN = Regex("\\s+")

/**
 * Build an FTS4 MATCH query from raw user input.
 *
 *  1. Accent-fold (so `café` matches the indexed `cafe` searchBlob).
 *  2. Strip FTS reserved characters; garbage input would otherwise raise a
 *     SQLite syntax error. The words and/or/not/near stay: FTS4 reads them as
 *     operators only in upper case, and step 1 lowercases.
 *  3. Collapse whitespace, split into tokens, join with implicit AND.
 *  4. Append `*` to the LAST token for prefix-match typeahead.
 *
 * Returns null when the input is blank, all-whitespace, or yields nothing
 * after the strip — the caller treats null as "no query".
 */
fun buildFtsQuery(rawInput: String): String? {
    val cleaned = normalizeSearchInput(rawInput) ?: return null
    val tokens = cleaned.split(' ')
    val tail = tokens.last() + "*"
    return (tokens.dropLast(1) + tail).joinToString(" ")
}

/** Steps 1-3 of [buildFtsQuery]: the folded, operator-free words, or null. */
fun normalizeSearchInput(rawInput: String): String? {
    val folded = accentFold(rawInput)
    if (folded.isBlank()) return null
    return folded
        .replace(FTS_FORBIDDEN_CHARS, " ")
        .replace(WS_RUN, " ")
        .trim()
        .ifEmpty { null }
}

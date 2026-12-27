package io.nocturne.phone.player

import kotlin.random.Random

/**
 * Plays often-skipped songs later in a shuffled queue. They always stay in it,
 * and may still come early: a skip can just mean "not in the mood".
 */
object SkipShuffle {
    private const val MIN_SKIPS = 2

    /**
     * How strongly to hold a song back, 0 (not at all) to 4 (only ever
     * skipped): one step per quarter of its recent encounters that were quick
     * skips. A single skip never counts.
     */
    fun delay(plays: Int, quickSkips: Int): Int =
        if (quickSkips < MIN_SKIPS) 0 else 4 * quickSkips / (plays + quickSkips)

    /**
     * [order] (list indices in play order) with the delayed songs after
     * [current] moved back, or null if nothing changes. A song with delay n
     * draws n more random places and takes the latest one; the others keep
     * their order.
     */
    fun reorder(order: List<Int>, current: Int, random: Random, delayOf: (Int) -> Int): List<Int>? {
        val at = order.indexOf(current)
        if (at < 0) return null
        val upcoming = order.subList(at + 1, order.size)
        val later = upcoming
            .mapIndexed { i, index ->
                var place = (i + 0.5) / upcoming.size
                repeat(delayOf(index)) { place = maxOf(place, random.nextDouble()) }
                index to place
            }
            .sortedBy { it.second }
            .map { it.first }
        return (order.subList(0, at + 1) + later).takeIf { it != order }
    }
}

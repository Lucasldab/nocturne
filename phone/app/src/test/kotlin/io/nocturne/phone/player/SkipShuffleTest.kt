package io.nocturne.phone.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SkipShuffleTest {
    @Test
    fun delay_needs_two_skips_and_grows_with_the_share_skipped() {
        assertEquals(0, SkipShuffle.delay(plays = 0, quickSkips = 0))
        assertEquals("one skip is a mood", 0, SkipShuffle.delay(plays = 0, quickSkips = 1))
        assertEquals("mostly played", 0, SkipShuffle.delay(plays = 10, quickSkips = 2))
        assertEquals(1, SkipShuffle.delay(plays = 4, quickSkips = 2))
        assertEquals(2, SkipShuffle.delay(plays = 5, quickSkips = 5))
        assertEquals("only ever skipped", 4, SkipShuffle.delay(plays = 0, quickSkips = 2))
    }

    @Test
    fun skipped_songs_come_later_on_average_and_stay_in_the_queue() {
        var total = 0
        for (seed in 1..500) {
            val order = (0 until 100).shuffled(Random(seed))
            val out = SkipShuffle.reorder(order, order.first(), Random(seed + 1000)) { if (it == 7) 4 else 0 }
                ?: order
            assertEquals(order.sorted(), out.sorted())
            assertEquals(order.first(), out.first())
            total += out.indexOf(7)
        }
        assertTrue("mean position ${total / 500}", total / 500 in 75..90)
    }

    @Test
    fun songs_without_a_delay_keep_their_order() {
        val order = (0 until 50).shuffled(Random(3))
        val out = SkipShuffle.reorder(order, order.first(), Random(4)) { if (it < 10) 3 else 0 }!!
        assertEquals(order.filter { it >= 10 }, out.filter { it >= 10 })
    }

    @Test
    fun songs_already_played_and_the_current_one_do_not_move() {
        val order = listOf(3, 0, 4, 1, 2, 5)
        for (seed in 1..50) {
            val out = SkipShuffle.reorder(order, 4, Random(seed)) { if (it in setOf(3, 4, 1)) 4 else 0 }
                ?: order
            assertEquals(listOf(3, 0, 4), out.take(3))
        }
    }

    @Test
    fun nothing_to_delay_means_no_change() {
        assertEquals(null, SkipShuffle.reorder(listOf(1, 0, 2), 1, Random(1)) { 0 })
        assertEquals(null, SkipShuffle.reorder(emptyList(), 0, Random(1)) { 4 })
        assertEquals("current unknown", null, SkipShuffle.reorder(listOf(1, 0), 9, Random(1)) { 4 })
    }
}

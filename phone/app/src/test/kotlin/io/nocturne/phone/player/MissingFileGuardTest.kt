package io.nocturne.phone.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MissingFileGuardTest {
    @Test fun givesUpAfterOneRoundOfTheQueue() {
        val guard = MissingFileGuard()
        assertEquals(listOf(true, true, false), List(3) { guard.shouldSkip(3) })
    }

    @Test fun aPlayableSongStartsTheCountAgain() {
        val guard = MissingFileGuard()
        guard.shouldSkip(3)
        guard.shouldSkip(3)
        guard.onPlayable()
        assertTrue(guard.shouldSkip(3))
    }

    @Test fun aSingleItemQueueHasNothingToSkipTo() {
        assertFalse(MissingFileGuard().shouldSkip(1))
    }

    @Test fun pressingPlayAfterGivingUpTriesAgain() {
        val guard = MissingFileGuard()
        repeat(2) { guard.shouldSkip(2) }
        assertTrue(guard.shouldSkip(2))
    }
}

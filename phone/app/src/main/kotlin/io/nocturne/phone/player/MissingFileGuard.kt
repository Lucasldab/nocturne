package io.nocturne.phone.player

/**
 * Stops the "file not on the phone, skip to the next" cascade once it has
 * gone round the whole queue without finding one playable song. The cascade
 * wraps at the end of the queue, so without this an unreadable music folder
 * kept it skipping forever. Main thread only.
 */
class MissingFileGuard {
    private var missesInARow = 0

    /** Note a missing file. True if it is still worth trying the next song. */
    fun shouldSkip(queueSize: Int): Boolean {
        missesInARow++
        if (missesInARow < queueSize) return true
        missesInARow = 0 // pressing play again gets a fresh round
        return false
    }

    /** A song loaded, so the queue is not all missing. */
    fun onPlayable() {
        missesInARow = 0
    }
}

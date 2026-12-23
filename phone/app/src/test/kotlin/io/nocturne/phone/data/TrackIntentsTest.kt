package io.nocturne.phone.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.nocturne.phone.data.db.MIGRATION_2_3
import io.nocturne.phone.data.db.NocturneDatabase
import io.nocturne.phone.data.db.entity.PinEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class TrackIntentsTest {
    private lateinit var db: NocturneDatabase
    private lateinit var intents: TrackIntents

    /** Every side effect in order: "drain[<unsynced rows>]" or "<unit> <id> <action>". */
    private val log = mutableListOf<String>()
    private var clock = 1_000L
    private var storageDown = false

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, NocturneDatabase::class.java)
            .addMigrations(MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        val dao = db.pinDao()
        intents = TrackIntents(
            pinDao = dao,
            drainPins = {
                val rows = dao.unsyncedList()
                log += "drain" + rows.map { "${it.id}=${it.pinned}" }
                rows.forEach { dao.markSynced(it.id, it.pinnedAt) }
            },
            emitAction = { unit, id, action ->
                log += "$unit $id $action"
                !storageDown
            },
            albumTracks = { albumId -> if (albumId == "al") listOf("a1", "a2") else emptyList() },
            onActionLost = { log += "lost" },
            now = { clock++ },
        )
    }

    @After
    fun tearDown() { db.close() }

    private suspend fun row(id: String): PinEntity? =
        db.pinDao().flowAllPinned().first().firstOrNull { it.id == id }

    private suspend fun pinned(id: String): Boolean = row(id)?.pinned == true

    @Test
    fun pinWritesRowThenDrains() = runBlocking {
        intents.pin("t1")
        assertEquals(listOf("drain[t1=true]"), log)
        assertTrue(pinned("t1"))
    }

    @Test
    fun togglePinOnThenOffUnsyncsTheTrack() = runBlocking {
        assertTrue(intents.togglePin("t1"))
        assertFalse(intents.togglePin("t1"))
        assertEquals(listOf("drain[t1=true]", "drain[t1=false]", "track t1 unsync"), log)
        assertFalse(pinned("t1"))
    }

    @Test
    fun togglePinRepinsATombstone() = runBlocking {
        intents.pin("t1")
        intents.unpin("t1")
        log.clear()
        assertTrue(intents.togglePin("t1"))
        assertEquals(listOf("drain[t1=true]"), log)
    }

    @Test
    fun albumUnpinWritesNoAction() = runBlocking {
        intents.togglePin("al", TrackIntents.ALBUM)
        intents.togglePin("al", TrackIntents.ALBUM)
        assertEquals(listOf("drain[al=true]", "drain[al=false]"), log)
    }

    @Test
    fun unsyncTombstonesDrainsThenEmits() = runBlocking {
        intents.pin("t1")
        log.clear()
        intents.unsync("t1")
        assertEquals(listOf("drain[t1=false]", "track t1 unsync"), log)
        assertFalse(pinned("t1"))
    }

    @Test
    fun unsyncOfAnUnpinnedTrackCreatesNoRow() = runBlocking {
        intents.unsync("t1")
        assertEquals(listOf("drain[]", "track t1 unsync"), log)
        assertNull(row("t1"))
    }

    @Test
    fun unsyncAlbumUnpinsAndUnsyncsEachOfItsSongs() = runBlocking {
        intents.pin("a1")
        intents.pin("other")
        log.clear()
        intents.unsync("al", TrackIntents.ALBUM)
        assertEquals(listOf("drain[a1=false]", "track a1 unsync", "track a2 unsync"), log)
        assertTrue(pinned("other"))
    }

    @Test
    fun aFailedActionIsReportedOnce() = runBlocking {
        storageDown = true
        intents.didntLike("al", TrackIntents.ALBUM)
        assertEquals(listOf("track a1 delete", "track a2 delete", "lost"), log)
    }

    @Test
    fun didntLikeOnlyEmitsDelete() = runBlocking {
        intents.pin("t1")
        log.clear()
        intents.didntLike("t1")
        intents.didntLike("al", TrackIntents.ALBUM)
        assertEquals(listOf("track t1 delete", "track a1 delete", "track a2 delete"), log)
        assertTrue(pinned("t1"))
    }
}

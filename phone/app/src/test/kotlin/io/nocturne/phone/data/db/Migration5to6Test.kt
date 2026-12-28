package io.nocturne.phone.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class Migration5to6Test {

    private val DB_NAME = "migration-5-6-test.db"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        NocturneDatabase::class.java,
    )

    @Test
    fun migrate5to6_dropsLikes_keepsPinsAndDownloads() {
        helper.createDatabase(DB_NAME, 5).use { db ->
            db.execSQL("INSERT INTO pins (id, unit, pinnedAt, synced, pinned) VALUES ('p1', 'track', 17, 1, 1), ('p2', 'track', 18, 0, 0)")
            db.execSQL("INSERT INTO likes (id, unit, liked, likedAt, synced) VALUES ('l1', 'track', 1, 19, 0)")
            db.execSQL("INSERT INTO downloads (id, query, requestedAt, state, synced, statusUpdatedAt) VALUES ('d1', 'a - b', 20, 'pending', 0, 0)")
        }
        helper.runMigrationsAndValidate(DB_NAME, 6, true, MIGRATION_5_6).use { db ->
            db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='likes'").use { c ->
                check(c.count == 0) { "likes table still there" }
            }
            db.query("SELECT id, pinnedAt, synced, pinned FROM pins ORDER BY id").use { c ->
                val rows = buildList {
                    while (c.moveToNext()) add(listOf(c.getString(0), c.getLong(1), c.getInt(2), c.getInt(3)))
                }
                check(rows == listOf(listOf("p1", 17L, 1, 1), listOf("p2", 18L, 0, 0))) { "pins changed: $rows" }
            }
            db.query("SELECT query, state FROM downloads WHERE id = 'd1'").use { c ->
                check(c.moveToFirst() && c.getString(0) == "a - b" && c.getString(1) == "pending") { "download lost" }
            }
        }
    }
}

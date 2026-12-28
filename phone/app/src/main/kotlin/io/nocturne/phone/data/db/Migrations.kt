package io.nocturne.phone.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v=2 -> v=3: introduce the `pins` table.
 *
 * From here on migrations are explicit, not destructive: pins are
 * user-generated state and must survive a schema bump.
 */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `pins` (
                `id` TEXT NOT NULL,
                `unit` TEXT NOT NULL,
                `pinnedAt` INTEGER NOT NULL,
                `synced` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
    }
}

/**
 * v=3 -> v=4: single atomic migration adding
 *   (a) `pinned` column to existing `pins` table — unpin tombstone support
 *   (b) new `likes` table (dropped again in v=6)
 *
 * Why a single migration: atomic schema bump means one migration test
 * instead of two; LWW semantics align with the spec (row presence + column
 * flip vs row absence).
 *
 * Existing pins rows default `pinned = 1` (true) — they were pinned at the
 * time of the row insert; the new column merely makes that explicit.
 *
 * Existing pin rows that were already `synced = 1` stay synced (no re-emit).
 * Future unpin actions flip `pinned = 0` AND reset `synced = 0` so the
 * PinsWriter drains the tombstone.
 */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(database: SupportSQLiteDatabase) {
        // (a) Pins: add the pinned column, default 1 for existing rows.
        database.execSQL(
            "ALTER TABLE pins ADD COLUMN pinned INTEGER NOT NULL DEFAULT 1",
        )

        // (b) Likes: new table. Composite PK so
        // the same id can appear once for unit='track' and once for unit='album'
        // (e.g. user likes both an album and one of its tracks).
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `likes` (
                `id` TEXT NOT NULL,
                `unit` TEXT NOT NULL,
                `liked` INTEGER NOT NULL,
                `likedAt` INTEGER NOT NULL,
                `synced` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`id`, `unit`)
            )
            """.trimIndent(),
        )
    }
}

/**
 * v=4 -> v=5: introduce the `downloads` request log.
 *
 * One row per `$ download` submit. State machine matches DownloadEntity:
 * pending → queued (drained to JSONL) → running → done / error
 * (echoed from desktop status JSONL).
 */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `downloads` (
                `id` TEXT NOT NULL,
                `query` TEXT NOT NULL,
                `requestedAt` INTEGER NOT NULL,
                `state` TEXT NOT NULL DEFAULT 'pending',
                `message` TEXT,
                `synced` INTEGER NOT NULL DEFAULT 0,
                `statusUpdatedAt` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
    }
}

/**
 * v=5 -> v=6: drop the `likes` table. The app never had a like button that
 * stayed; pins do that job. Every other table is left alone.
 */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("DROP TABLE IF EXISTS `likes`")
    }
}

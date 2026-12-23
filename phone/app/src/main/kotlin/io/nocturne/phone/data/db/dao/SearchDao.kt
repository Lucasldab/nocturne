package io.nocturne.phone.data.db.dao

import kotlinx.coroutines.flow.Flow
import androidx.room.Dao
import androidx.room.Query
import io.nocturne.phone.data.db.entity.TrackEntity

@Dao
interface SearchDao {
    /**
     * FTS4 typeahead. Caller is responsible for:
     * - accent-folding the query (use the same `accentFold` as
     *   CatalogImporter).
     * - appending `*` for prefix match (e.g. "cafe*").
     * - stripping or escaping FTS operators on hostile input.
     */
    @Query(
        """
        SELECT tracks.* FROM tracks
        JOIN track_fts ON tracks.rowid = track_fts.rowid
        WHERE track_fts MATCH :ftsQuery
        LIMIT :limit
        """,
    )
    suspend fun typeahead(ftsQuery: String, limit: Int = 50): List<TrackEntity>

    /** [typeahead] that emits again when tracks change (a download finishes). */
    @Query(
        """
        SELECT tracks.* FROM tracks
        JOIN track_fts ON tracks.rowid = track_fts.rowid
        WHERE track_fts MATCH :ftsQuery
        LIMIT :limit
        """,
    )
    fun typeaheadFlow(ftsQuery: String, limit: Int): Flow<List<TrackEntity>>
}

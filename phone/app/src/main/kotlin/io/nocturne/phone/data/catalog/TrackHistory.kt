package io.nocturne.phone.data.catalog

import android.content.Context
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * `track-history.json`: names of played tracks that have left the catalog.
 *
 * A track id is the hash of the file, so a re-download or retag gives a song a
 * new id and the plays logged under the old one lose their name. The server
 * remembers every id it has published (config/bin/nocturne-track-history) and
 * lists the played ones here; `now` is the same song's id in today's catalog.
 */
@Serializable
data class HistoryTrackJson(
    val id: String,
    val title: String? = null,
    val artist: List<String> = emptyList(),
    val album: String? = null,
    @SerialName("album_artist") val albumArtist: List<String> = emptyList(),
    val genre: List<String> = emptyList(),
    val now: String? = null,
)

@Serializable
private data class TrackHistoryJson(val v: Int, val tracks: List<HistoryTrackJson> = emptyList())

class TrackHistory private constructor(tracks: List<HistoryTrackJson>) {
    val byId: Map<String, HistoryTrackJson> = tracks.associateBy { it.id }
    val currentIds: Map<String, String> =
        tracks.mapNotNull { t -> t.now?.let { t.id to it } }.toMap()

    companion object {
        const val FILE_NAME = "track-history.json"
        private val json = Json { ignoreUnknownKeys = true }
        val EMPTY = TrackHistory(emptyList())

        /** Optional data: a missing, half-synced or newer file reads as empty. */
        fun parse(text: String): TrackHistory =
            runCatching { json.decodeFromString(TrackHistoryJson.serializer(), text) }
                .getOrNull()
                ?.takeIf { it.v == 1 }
                ?.let { TrackHistory(it.tracks) }
                ?: EMPTY

        /** Blocking SAF I/O: call from a background dispatcher. */
        fun load(ctx: Context, metaTreeUri: String): TrackHistory = runCatching {
            val f = MetaFiles.find(ctx, metaTreeUri, FILE_NAME) ?: return EMPTY
            ctx.contentResolver.openInputStream(f.uri)?.bufferedReader()?.use { parse(it.readText()) }
        }.getOrNull() ?: EMPTY
    }
}

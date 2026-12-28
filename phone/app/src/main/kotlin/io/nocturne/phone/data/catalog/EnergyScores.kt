package io.nocturne.phone.data.catalog

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * `energy.json`: each track's place in the library from 0 (calmest) to 100
 * (heaviest), measured on the desktop (config/bin/nocturne-energy). Null means
 * a track under a minute, usually an intro or interlude.
 */
class EnergyScores(private val places: Map<String, Int?>) {
    /** Null for a short track and for one that is not scored yet. */
    fun of(trackId: String): Int? = places[trackId]

    fun isShort(trackId: String): Boolean = trackId in places && places[trackId] == null

    companion object {
        const val FILE_NAME = "energy.json"
        private val json = Json { ignoreUnknownKeys = true }
        val EMPTY = EnergyScores(emptyMap())

        /** Optional data: a missing, half-synced or newer file reads as empty. */
        fun parse(text: String): EnergyScores =
            runCatching { json.decodeFromString(EnergyJson.serializer(), text) }
                .getOrNull()
                ?.takeIf { it.v == 1 }
                ?.let { EnergyScores(it.tracks) }
                ?: EMPTY

        /** Blocking SAF I/O: call from a background dispatcher. */
        fun load(ctx: Context, metaTreeUri: String): EnergyScores = runCatching {
            val f = MetaFiles.find(ctx, metaTreeUri, FILE_NAME) ?: return EMPTY
            ctx.contentResolver.openInputStream(f.uri)?.bufferedReader()?.use { parse(it.readText()) }
        }.getOrNull() ?: EMPTY
    }
}

@Serializable
private data class EnergyJson(val v: Int, val tracks: Map<String, Int?> = emptyMap())

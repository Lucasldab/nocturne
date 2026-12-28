package io.nocturne.phone.ui.browser

import io.nocturne.phone.data.catalog.GenreFamilies
import io.nocturne.phone.data.db.entity.TrackEntity

data class GenreCount(val name: String, val onPhone: Int, val total: Int)

data class GenreGroup(val family: String, val genres: List<GenreCount>) {
    val onPhone: Int get() = genres.sumOf { it.onPhone }
    val total: Int get() = genres.sumOf { it.total }
}

/** What one genre page lists: a genre, or a whole family of them. */
data class GenrePage(val name: String, val family: Boolean) {
    fun has(genre: String?): Boolean =
        genre != null && (if (family) GenreFamilies.of(genre) else genre).equals(name, ignoreCase = true)
}

/** The genre a song is filed under: its first one. */
val TrackEntity.mainGenre: String?
    get() = genre.firstOrNull { it.isNotBlank() }?.trim()

object GenreGroups {
    /** Families and their genres, the ones with most songs on the phone first. */
    fun <T> of(songs: List<T>, genre: (T) -> String?, onPhone: (T) -> Boolean): List<GenreGroup> =
        songs.filter { genre(it) != null }
            .groupBy { genre(it)!!.lowercase() }
            .values
            .map { same -> GenreCount(genre(same.first())!!, same.count(onPhone), same.size) }
            .sortedWith(compareByDescending<GenreCount> { it.onPhone }.thenByDescending { it.total }.thenBy { it.name })
            .groupBy { GenreFamilies.of(it.name) }
            .map { (family, genres) -> GenreGroup(family, genres) }
            .sortedWith(compareByDescending<GenreGroup> { it.onPhone }.thenByDescending { it.total })

    fun of(tracks: List<TrackEntity>): List<GenreGroup> = of(tracks, { it.mainGenre }, { it.isResident })
}

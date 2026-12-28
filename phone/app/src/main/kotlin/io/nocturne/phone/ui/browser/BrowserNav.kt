package io.nocturne.phone.ui.browser

import android.net.Uri

/**
 * String routes for Navigation Compose 2.9. Detail routes encode the row id as a path parameter so
 * the destination handler can resolve the entity from Room without holding it
 * in the back stack.
 */
object Routes {
    const val HOME = "home"
    const val TRACKS = "tracks"
    const val LIBRARY = "library"

    const val ALBUM_DETAIL_PATTERN = "album/{albumId}"
    fun albumDetail(albumId: String) = "album/$albumId"

    const val ARTIST_DETAIL_PATTERN = "artist/{artistId}"
    fun artistDetail(artistId: String) = "artist/$artistId"

    const val GENRE_DETAIL_PATTERN = "genre/{name}?family={family}"
    fun genreDetail(page: GenrePage) = "genre/${Uri.encode(page.name)}?family=${page.family}"

    const val NOW_PLAYING = "now-playing"
}

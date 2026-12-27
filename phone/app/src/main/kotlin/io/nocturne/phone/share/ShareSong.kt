package io.nocturne.phone.share

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import java.net.URLEncoder

/**
 * What a friend receives: the song's name and a YouTube search for it, which
 * opens without an account. A search, not an exact video, because the app has
 * no INTERNET permission to look one up.
 */
fun shareText(artist: String, title: String): String {
    val parts = listOf(artist, title).filter { it.isNotBlank() }
    val query = URLEncoder.encode(parts.joinToString(" "), "UTF-8")
    return parts.joinToString(" – ") + "\nhttps://www.youtube.com/results?search_query=$query"
}

/** Share sheet for a song, without nocturne's own "download" target. */
fun shareIntent(context: Context, artist: String, title: String): Intent {
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, shareText(artist, title))
    return Intent.createChooser(send, null).putExtra(
        Intent.EXTRA_EXCLUDE_COMPONENTS,
        arrayOf(ComponentName(context, ShareReceiverActivity::class.java)),
    )
}

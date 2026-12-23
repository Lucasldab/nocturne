package io.nocturne.phone.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream

/**
 * Scale embedded album art to a Binder-IPC-safe size before exposing it via MediaMetadata.artworkData.
 *
 * 300x300 / JPEG q=85 fits well under the ~1 MB Binder transaction limit
 * (typical output ~30-60 KB) and covers both the NowPlayingScreen art square
 * and MiniPlayer thumbnails.
 *
 * Pure utility: no lifecycle, no Android Context -- just BitmapFactory +
 * Bitmap + ByteArrayOutputStream.
 */
object ArtworkLoader {

    private const val TARGET_PX = 300
    private const val JPEG_QUALITY = 85

    private fun isJpeg(b: ByteArray): Boolean =
        b.size > 2 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()

    /**
     * Decode raw album art bytes (any format BitmapFactory supports -- JPEG,
     * PNG, WebP), scale to 300x300, re-encode as JPEG q=85. Returns null on
     * unparseable input or empty bytes.
     *
     * A JPEG that is already 300x300 comes back untouched (same array).
     * JPEG is lossy, so re-encoding our own output gives new bytes each time,
     * and PlaybackService, which republishes whenever the bytes changed, would
     * never stop.
     */
    fun scaleTo300(rawBytes: ByteArray?): ByteArray? {
        if (rawBytes == null || rawBytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        if (isJpeg(rawBytes) && bounds.outWidth == TARGET_PX && bounds.outHeight == TARGET_PX) {
            return rawBytes
        }
        val source = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
        return try {
            val scaled = source.scale(TARGET_PX, TARGET_PX)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            // Free the intermediate bitmap if it was a new allocation.
            if (scaled !== source) scaled.recycle()
            out.toByteArray()
        } finally {
            source.recycle()
        }
    }
}

package io.nocturne.phone.share

import android.content.ComponentName
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@Suppress("DEPRECATION")
class ShareIntentTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun opens_the_share_sheet_with_the_song_as_plain_text() {
        val chooser = shareIntent(context, artist = "Deftones", title = "Sextape")
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals(shareText("Deftones", "Sextape"), send.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test
    fun does_not_offer_nocturnes_own_download_target() {
        val chooser = shareIntent(context, artist = "Deftones", title = "Sextape")
        val excluded = chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS)!!
        assertEquals(
            listOf(ComponentName(context, ShareReceiverActivity::class.java)),
            excluded.toList(),
        )
    }
}

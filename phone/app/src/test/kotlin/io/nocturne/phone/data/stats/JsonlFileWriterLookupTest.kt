package io.nocturne.phone.data.stats

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import io.nocturne.phone.data.prefs.SyncPrefs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class JsonlFileWriterLookupTest {

    /** A documents provider that cannot list anything, as when it has just died. */
    class Broken : ContentProvider() {
        override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? {
            listings++
            return null
        }
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            creates++
            return null
        }
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
    }

    @Test fun aFailedListingReportsFailureAndCreatesNothing() = runBlocking {
        Robolectric.buildContentProvider(Broken::class.java).create("test.docs")
        val context: Context = ApplicationProvider.getApplicationContext()
        val ok = JsonlFileWriter(context, SyncPrefs(context)).appendLine(
            treeUri = DocumentsContract.buildTreeDocumentUri("test.docs", "primary:meta"),
            relativePath = "stats/phone-x.jsonl",
            event = StatsEvent(v = 1, ts = 1L, kind = "play", track = "t", playedMs = 1L, durationMs = 2L),
            serializer = StatsEvent.serializer(),
        )
        assertFalse(ok)
        assertEquals(1, listings)
        assertEquals(0, creates)
    }

    private companion object {
        var listings = 0
        var creates = 0
    }
}

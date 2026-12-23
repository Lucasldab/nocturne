package io.nocturne.phone.player

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class UnstableContentDataSourceTest {

    class Songs : ContentProvider() {
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = when (uri.lastPathSegment) {
            "song" -> ParcelFileDescriptor.open(
                File(context!!.filesDir, "song"), ParcelFileDescriptor.MODE_READ_ONLY)
            "denied" -> throw SecurityException("no grant")
            "not-a-child" -> throw IllegalArgumentException("Failed to determine if child")
            else -> throw FileNotFoundException(uri.toString())
        }
        override fun onCreate() = true
        override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val bytes = ByteArray(10_000) { (it * 7).toByte() }

    @Before fun setUp() {
        File(context.filesDir, "song").writeBytes(bytes)
        Robolectric.buildContentProvider(Songs::class.java).create("test.songs")
    }

    private fun source() = UnstableContentDataSource(context.contentResolver)
    private fun uri(name: String): Uri = Uri.parse("content://test.songs/$name")

    private fun readAll(spec: DataSpec): Pair<Long, ByteArray> {
        val source = source()
        val length = source.open(spec)
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(777)
        while (true) {
            val n = source.read(buffer, 0, buffer.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buffer, 0, n)
        }
        source.close()
        return length to out.toByteArray()
    }

    @Test fun readsTheWholeFile() {
        val (length, read) = readAll(DataSpec(uri("song")))
        assertEquals(bytes.size.toLong(), length)
        assertArrayEquals(bytes, read)
    }

    @Test fun readsARangeAsSeekingDoes() {
        val (length, read) = readAll(DataSpec(uri("song"), 4_000, 1_500))
        assertEquals(1_500L, length)
        assertArrayEquals(bytes.copyOfRange(4_000, 5_500), read)
    }

    private fun failure(spec: DataSpec): Int {
        val source = source()
        val e = assertThrows(DataSourceException::class.java) { source.open(spec) }
        source.close()
        return e.reason
    }

    @Test fun aMissingFileIsReportedAsMissing() {
        assertEquals(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, failure(DataSpec(uri("gone"))))
        assertEquals(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, failure(DataSpec(uri("not-a-child"))))
    }

    @Test fun aLostGrantIsNotAMissingFile() {
        assertEquals(PlaybackException.ERROR_CODE_IO_NO_PERMISSION, failure(DataSpec(uri("denied"))))
    }

    @Test fun seekingPastTheEndIsOutOfRange() {
        assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            failure(DataSpec(uri("song"), 20_000, C.LENGTH_UNSET.toLong())))
    }
}

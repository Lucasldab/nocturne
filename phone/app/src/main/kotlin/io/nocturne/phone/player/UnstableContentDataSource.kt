package io.nocturne.phone.player

import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.RemoteException
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.EOFException
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Reads content:// audio without tying this process to the provider's.
 *
 * Media3's own ContentDataSource goes through ContentResolver, which keeps a
 * STABLE provider reference for as long as the file is open, i.e. while a
 * song plays. Android kills every process holding one when the provider dies,
 * and com.android.externalstorage is often killed for memory: nocturne died
 * with it 8 times (reason DEPENDENCY DIED, seen 2026-12-23), stopping the
 * music. An unstable client carries no such tie, and the descriptor it
 * returns stays readable after the provider is gone.
 */
@OptIn(UnstableApi::class)
class UnstableContentDataSource(
    private val resolver: ContentResolver,
) : BaseDataSource(/* isNetwork = */ false) {

    class Factory(private val resolver: ContentResolver) : DataSource.Factory {
        override fun createDataSource(): DataSource = UnstableContentDataSource(resolver)
    }

    private var uri: Uri? = null
    private var descriptor: AssetFileDescriptor? = null
    private var stream: FileInputStream? = null
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        try {
            val afd = openDescriptor(dataSpec.uri)
            descriptor = afd
            val input = FileInputStream(afd.fileDescriptor)
            stream = input
            val length = if (afd.length != AssetFileDescriptor.UNKNOWN_LENGTH) {
                afd.length
            } else {
                input.channel.size() - afd.startOffset
            }
            if (dataSpec.position > length) {
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            input.channel.position(afd.startOffset + dataSpec.position)
            remaining = length - dataSpec.position
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                remaining = minOf(remaining, dataSpec.length)
            }
        } catch (e: DataSourceException) {
            throw e
        } catch (e: IOException) {
            throw DataSourceException(e, errorCode(e))
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    private fun openDescriptor(uri: Uri): AssetFileDescriptor {
        val client: ContentProviderClient = resolver.acquireUnstableContentProviderClient(uri)
            ?: throw IOException("no provider for $uri")
        return client.use {
            try {
                it.openAssetFile(uri, "r")
            } catch (e: RemoteException) {
                // The provider died mid-call; ExoPlayer retries the load.
                throw IOException("provider died opening $uri", e)
            } catch (e: SecurityException) {
                throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_NO_PERMISSION)
            } catch (e: IllegalArgumentException) {
                // ExternalStorageProvider's answer for a file that is not there.
                throw FileNotFoundException("$uri: ${e.message}")
            }
        } ?: throw FileNotFoundException("no file for $uri")
    }

    private fun errorCode(e: IOException): Int =
        if (e is FileNotFoundException) PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
        else PlaybackException.ERROR_CODE_IO_UNSPECIFIED

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val read = try {
            checkNotNull(stream).read(buffer, offset, minOf(remaining, length.toLong()).toInt())
        } catch (e: IOException) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        if (read == -1) {
            // Shorter than it was when opened: replaced or truncated underneath us.
            throw DataSourceException(EOFException(), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try {
            stream?.close()
            descriptor?.close()
        } catch (e: IOException) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        } finally {
            stream = null
            descriptor = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

package io.nocturne.phone.data.stats

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import android.util.Log
import io.nocturne.phone.data.prefs.SyncPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.FileOutputStream
import java.io.IOException

/**
 * Single shared SAF append+fsync writer.
 *
 * StatsWriter / LikesWriter / PinsWriter are thin per-kind wrappers around
 * this class. Sharing one implementation eliminates byte-shape divergence.
 *
 * Spec discipline (docs/jsonl-spec.md §5, §6):
 *   - One JSON object per line, terminated by exactly one "\n" (LF). Hardcoded
 *     here as `"\n"`; never use the JVM platform line separator (CRLF
 *     would silently break the spec).
 *   - Open SAF with mode "wa" (append). Fall back to "rw" + seek-to-end on
 *     IllegalArgumentException (some providers don't support "wa").
 *   - Call android.system.Os.fsync(fileDescriptor) per event before returning.
 *     (ParcelFileDescriptor#sync() is not a public API on compileSdk 36; Os.fsync
 *     is the supported equivalent and what the JSONL spec §6 requires.)
 *   - On IOException: log and return false. Caller queues for retry; the spec
 *     accepts event loss under storage failure (§12).
 *
 * `Json` default config — no prettyPrint, no encodeDefaults, no naming
 * strategy.
 *
 * Updates SyncPrefs.lastStatsSyncAt on every successful fsync.
 */
class JsonlFileWriter(
    private val context: Context,
    private val syncPrefs: SyncPrefs,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val json = Json
    private val mutex = Mutex()

    /**
     * Append a single JSONL line and fsync. Returns true on success.
     *
     * @param treeUri the user-granted SAF tree URI (must be SyncPrefs.metaTreeUri)
     * @param relativePath path under the tree, e.g. "stats/phone-a1b2c3d4.jsonl"
     */
    suspend fun <T : Any> appendLine(
        treeUri: Uri,
        relativePath: String,
        event: T,
        serializer: KSerializer<T>,
    ): Boolean = withContext(Dispatchers.IO) {
        val bytes = (json.encodeToString(serializer, event) + "\n").toByteArray(Charsets.UTF_8) // LF only
        // One append at a time, so two first writes can't both create the file.
        val ok = mutex.withLock {
            try {
                writeAndFsync(resolveOrCreateFile(treeUri, relativePath), bytes)
                true
            } catch (e: Exception) {
                // IOException: storage. ErrnoException: fsync. SecurityException:
                // folder grant gone. IllegalArgumentException: the provider's
                // "no such file". None may take playback down with it.
                if (e is CancellationException) throw e
                Log.w("JsonlFileWriter", "append failed for $relativePath: $e")
                false
            }
        }
        if (ok) runCatching { syncPrefs.setLastStatsSyncAt(nowMs()) }
        ok
    }

    private fun writeAndFsync(fileUri: Uri, bytes: ByteArray) {
        try {
            val pfdWa: ParcelFileDescriptor? = context.contentResolver.openFileDescriptor(fileUri, "wa")
            if (pfdWa != null) {
                try {
                    FileOutputStream(pfdWa.fileDescriptor).use { fos -> fos.write(bytes) }
                    Os.fsync(pfdWa.fileDescriptor)
                } finally {
                    pfdWa.close()
                }
                return
            }
        } catch (_: IllegalArgumentException) {
            // Fallback: provider doesn't support "wa". Open "rw", seek to end, write, fsync.
        }
        val pfdRw: ParcelFileDescriptor =
            context.contentResolver.openFileDescriptor(fileUri, "rw")
                ?: throw IOException("no descriptor for $fileUri")
        try {
            FileOutputStream(pfdRw.fileDescriptor).use { fos ->
                val ch = fos.channel
                ch.position(ch.size())
                fos.write(bytes)
            }
            Os.fsync(pfdRw.fileDescriptor)
        } finally {
            pfdRw.close()
        }
    }

    /**
     * Resolve the file at `relativePath` under the SAF `treeUri`, creating any
     * missing directories along the way. Throws when a lookup fails: only a
     * listing that worked and lacks the name may create, or a provider hiccup
     * would leave a second "stats (1)" that nothing reads.
     */
    private fun resolveOrCreateFile(treeUri: Uri, relativePath: String): Uri {
        val parts = relativePath.split("/")
        var docId = DocumentsContract.getTreeDocumentId(treeUri)
        parts.forEachIndexed { i, name ->
            docId = findChild(treeUri, docId, name) ?: run {
                val mime = if (i < parts.lastIndex) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                val created = DocumentsContract.createDocument(context.contentResolver, parent, mime, name)
                    ?: throw IOException("could not create $name")
                DocumentsContract.getDocumentId(created)
            }
        }
        return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
    }

    private fun findChild(treeUri: Uri, parentId: String, name: String): String? {
        val cursor = context.contentResolver.query(
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId),
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            ),
            null, null, null,
        ) ?: throw IOException("could not list $parentId")
        return cursor.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name) return@use c.getString(0)
            null
        }
    }
}

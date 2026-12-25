package com.jeerovan.comfer.notes

import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException
import java.util.UUID

/** Large user-initiated copies are streamed to clipboard readers. No plaintext file
 * is created. A new copy or process termination drops the previous selection. */
class NoteSelectionProvider : ContentProvider() {
    companion object {
        @Volatile private var selection: Pair<Uri, String>? = null

        internal fun clearSelection() { selection = null }

        internal fun clip(context: Context, text: String): ClipData {
            if (text.length <= 64 * 1024) {
                selection = null
                return ClipData.newPlainText(null, text)
            }
            val uri = Uri.Builder().scheme("content").authority(context.packageName + ".note-selection")
                .appendPath(UUID.randomUUID().toString()).build()
            selection = uri to text
            return ClipData(null, arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN), ClipData.Item(uri))
        }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = if (selection?.first == uri) "text/plain" else null
    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? =
        if (getType(uri) != null && ClipDescription.compareMimeTypes("text/plain", mimeTypeFilter)) arrayOf("text/plain") else null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val (current, text) = selection ?: throw FileNotFoundException()
        if (uri != current || mode != "r") throw FileNotFoundException()
        return openPipeHelper(uri, "text/plain", null, text) { pipe, _, _, _, value ->
            // A reader may cancel while the pipe is still being written.
            try { ParcelFileDescriptor.AutoCloseOutputStream(pipe).bufferedWriter().use { it.write(value) } }
            catch (_: java.io.IOException) {}
        }
    }
    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor {
        if (getStreamTypes(uri, mimeTypeFilter) == null) throw FileNotFoundException()
        return AssetFileDescriptor(openFile(uri, "r"), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}

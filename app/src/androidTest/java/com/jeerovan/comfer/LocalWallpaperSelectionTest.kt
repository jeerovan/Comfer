package com.jeerovan.comfer

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.utils.CommonUtil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

// Wrap an in-process provider so DocumentFile performs real metadata lookups
// without reading user files or registering a provider in the launcher.
@SdkSuppress(minSdkVersion = 29)
class LocalWallpaperSelectionTest {
    private val tree = DocumentsContract.buildTreeDocumentUri("comfer.test.wallpapers", "root")
    private fun file(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    @Test fun sortReadsEachFileNameOnlyOnce() = runBlocking {
        val files = (0 until 100).associate { "file-$it" to "${it * 37 % 100}.jpg" }
        val provider = Images(files)
        assertEquals(file("file-0"), next(provider, null))
        assertEquals("Name queries during one wallpaper selection", files.size, provider.nameReads)
    }

    @Test fun keepsNameOrderTiesAndWraparoundAndSkipsNonImages() = runBlocking {
        val provider = Images(linkedMapOf(
            "first" to "z.png", "text" to "0.txt", "other" to "a.WeBp",
            "tie" to "a.WeBp", "upper" to "B.JPG", "missing" to null,
        ))
        assertEquals(file("upper"), next(provider, null))
        assertEquals(file("other"), next(provider, file("upper")))
        assertEquals(file("tie"), next(provider, file("other")))
        assertEquals(file("first"), next(provider, file("tie")))
        assertEquals(file("upper"), next(provider, file("first")))
        assertEquals(file("upper"), next(provider, file("removed")))
        assertEquals(null, next(Images(mapOf("text" to "test.txt")), null))
    }

    private suspend fun next(provider: Images, current: Uri?): Uri? {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val context = object : ContextWrapper(app) {
            private val resolver = ContentResolver.wrap(provider)
            override fun getContentResolver() = resolver
            override fun checkCallingOrSelfUriPermission(uri: Uri, modeFlags: Int) = PackageManager.PERMISSION_GRANTED
        }
        return CommonUtil.getNextWallpaperImageUri(context, tree, current)
    }

    private class Images(val files: Map<String, String?>) : ContentProvider() {
        var nameReads = 0
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
            val cursor = MatrixCursor(requireNotNull(projection))
            if (uri.lastPathSegment == "children") {
                files.keys.forEach { cursor.addRow(arrayOf(it)) }
            } else {
                val id = DocumentsContract.getDocumentId(uri)
                cursor.addRow(projection.map {
                    when (it) {
                        Document.COLUMN_DISPLAY_NAME -> {
                            nameReads++
                            files[id]
                        }
                        Document.COLUMN_MIME_TYPE -> if (id == "root") Document.MIME_TYPE_DIR else "image/jpeg"
                        else -> error("Unexpected column $it")
                    }
                })
            }
            return cursor
        }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri = error("Read only")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("Read only")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("Read only")
    }
}

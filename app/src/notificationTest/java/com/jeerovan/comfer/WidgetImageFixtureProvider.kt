package com.jeerovan.comfer

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.File
import java.io.FileNotFoundException

/** Separate process so the first URI can block ActivityThread.acquireProvider, as in 7437. */
class WidgetImageFixtureProvider : ContentProvider() {
    private val dir get() = File(requireNotNull(context).cacheDir, "widget-image-test")

    private fun pauseIfRequested(stage: String) {
        val hold = File(dir, "hold-$stage")
        if (!hold.exists()) return
        File(dir, "entered-$stage").createNewFile()
        val deadline = SystemClock.elapsedRealtime() + 3_000
        while (hold.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10)
        if (hold.exists()) File(dir, "expired-$stage").createNewFile()
    }

    override fun onCreate(): Boolean {
        pauseIfRequested("acquire")
        return true
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r" || uri.path !in setOf("/first", "/late")) throw FileNotFoundException()
        if (uri.path == "/late") pauseIfRequested("read")
        return ParcelFileDescriptor.open(File(dir, "image.png"), ParcelFileDescriptor.MODE_READ_ONLY).also {
            if (uri.path == "/late") File(dir, "served-late").createNewFile()
        }
    }

    override fun getType(uri: Uri) = "image/png"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

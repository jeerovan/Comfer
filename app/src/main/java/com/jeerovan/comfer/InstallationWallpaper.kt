package com.jeerovan.comfer

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import org.json.JSONObject

/**
 * Android keeps its own copy after the launcher moves an owner's files.
 * This ledger stays on the installation, outside both the account archives
 * and the cloud layout. A path, image digest or current OS ID alone is not
 * proof of a Comfer write. Only record IDs returned by setBitmap.
 */
internal object InstallationWallpaper {
    private const val HOME = WallpaperManager.FLAG_SYSTEM
    private const val LOCK = WallpaperManager.FLAG_LOCK

    private fun ledger(context: Context) =
        AtomicFile(File(context.noBackupFilesDir, "launcher-wallpaper.json"))

    private fun read(file: AtomicFile): JSONObject = try {
        JSONObject(file.readFully().toString(Charsets.UTF_8))
    } catch (_: FileNotFoundException) {
        JSONObject()
    }

    private fun write(file: AtomicFile, value: JSONObject) {
        val stream = file.startWrite()
        try {
            stream.write(value.toString().toByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    // All callers run under the wallpaper coordinator after startup.
    fun apply(context: Context, bitmap: Bitmap, flags: Int): Boolean {
        val file = ledger(context)
        val state = read(file)
        val owner = LauncherHomes.active(context)
        check(state.optString("owner", owner) == owner)
        val id = WallpaperManager.getInstance(context).setBitmap(bitmap, null, true, flags)
        if (id <= 0) return false
        if (flags and HOME != 0) state.put("home", id)
        if (flags and LOCK != 0) state.put("lock", id)
        write(file, state.put("owner", owner))
        return true
    }

    /** After archive recovery, before startup releases Home, workers or sync.
     * Keep the previous ledger until all steps succeed. A retry must compare
     * Android's current IDs again, even after a partially completed reset. */
    suspend fun activate(context: Context) {
        val file = ledger(context)
        val state = read(file)
        val owner = LauncherHomes.active(context)
        if (state.optString("owner", LauncherHomes.INITIAL) == owner) return
        val manager = WallpaperManager.getInstance(context)
        val home = state.optInt("home")
        val lock = state.optInt("lock")
        if (home > 0 && manager.getWallpaperId(HOME) == home) manager.clear(HOME)
        if (lock > 0 && manager.getWallpaperId(LOCK) == lock) manager.clear(LOCK)

        // A returning owner may have the exact same path in their archive.
        // Their old applied marker describes a different Android desktop.
        PreferenceManager.patchHome(context, emptyMap(), setOf(PreferenceManager.APPLIED_WALLPAPER_IMAGE))
        write(file, JSONObject().put("owner", owner))
    }
}

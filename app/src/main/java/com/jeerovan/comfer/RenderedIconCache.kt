package com.jeerovan.comfer

import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.res.Resources
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/** Only these immutable display snapshots may bypass the generic Drawables' owned-copy path. */
internal class LauncherIconBitmap(resources: Resources, bitmap: Bitmap) : BitmapDrawable(resources, bitmap)

internal fun launcherBitmapEdge(dp: Int, density: Float): Int =
    (ceil(dp * density / 32f).toInt().coerceIn(1, 16)) * 32

internal fun iconApkStamp(app: ApplicationInfo): String =
    (listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()).joinToString("|") { "$it@${File(it).lastModified()}" }

internal data class RenderedIconKey(val pkg: String, val profile: Int, val signature: String)

internal class IconAppearance(context: Context, val pack: String?, themed: Boolean, colors: WallpaperThemeColors, light: Boolean) {
    private val config = context.resources.configuration
    private val packStamp = pack?.let {
        try { iconApkStamp(context.packageManager.getApplicationInfo(it, 0)) }
        catch (_: android.content.pm.PackageManager.NameNotFoundException) { null }
    }
    private val qualifiers = listOf(Build.FINGERPRINT, config.locales.toLanguageTags(), config.densityDpi,
        config.uiMode, config.orientation, config.screenLayout, config.screenWidthDp, config.screenHeightDp,
        config.smallestScreenWidthDp, config.mcc, config.mnc, config.touchscreen, config.keyboard,
        config.navigation, if (Build.VERSION.SDK_INT >= 26) config.colorMode else 0,
        light, themed, if (themed) colors else null, pack, packStamp).joinToString("|")

    fun key(info: LauncherActivityInfo, serial: Long, edge: Int): RenderedIconKey {
        val component = info.componentName
        return RenderedIconKey(component.packageName, info.user.hashCode(),
            "$qualifiers|$serial|${component.flattenToString()}|${iconApkStamp(info.applicationInfo)}|$edge")
    }
}

internal fun AppInfo.renderIcon(edge: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        fun draw(layer: Drawable?, factor: Float) {
            if (layer == null) return
            synchronized(layer) {
                val saved = Rect(layer.bounds)
                val checkpoint = canvas.save()
                try {
                    val w = layer.intrinsicWidth.coerceAtLeast(1)
                    val h = layer.intrinsicHeight.coerceAtLeast(1)
                    val inset = edge * (1f - factor) / 2f
                    canvas.translate(inset, inset)
                    canvas.scale(edge * factor / w, edge * factor / h)
                    layer.setBounds(0, 0, w, h)
                    layer.draw(canvas)
                } finally {
                    layer.bounds = saved
                    canvas.restoreToCount(checkpoint)
                }
            }
        }
        draw(background, 1f)
        draw(foreground ?: icon, scale)
        bitmap.prepareToDraw()
        return bitmap
    } catch (failure: Throwable) {
        bitmap.recycle()
        throw failure
    }
}

internal enum class IconRefreshStatus { Idle, Refreshing, Complete, Failed }

internal object RenderedIconCache {
    private const val MAX_DISK_BYTES = 24L * 1024 * 1024
    private data class MemoryEntry(val signature: String, val bitmap: Bitmap)
    private val memory = object : LruCache<Pair<String, Int>, MemoryEntry>(4 * 1024 * 1024) {
        override fun sizeOf(key: Pair<String, Int>, value: MemoryEntry) = value.bitmap.allocationByteCount
    }
    private val lock = Mutex()
    private val failures = AtomicLong()
    private var refreshStartFailures = 0L

    fun reportFailure() { failures.incrementAndGet() }
    private var database: Store? = null
    private var revision = 0L
    private val manualEpoch = MutableStateFlow(0L)
    val requests = manualEpoch.asStateFlow()
    private val status = MutableStateFlow(IconRefreshStatus.Idle)
    val refreshStatus = status.asStateFlow()
    internal val diskHits = AtomicLong()
    internal val renders = AtomicLong()

    private class Store(context: Context) : SQLiteOpenHelper(context,
        File(context.cacheDir, "launcher-icons-v1.db").absolutePath, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE icons (pkg TEXT NOT NULL, profile INTEGER NOT NULL, signature TEXT NOT NULL, art BLOB NOT NULL, used INTEGER NOT NULL, PRIMARY KEY(pkg,profile))")
            db.execSQL("CREATE INDEX icon_age ON icons(used)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS icons")
            onCreate(db)
        }
    }

    private fun db(context: Context): SQLiteDatabase =
        (database ?: Store(context.applicationContext).also { database = it }).writableDatabase

    // The database is disposable. Disk-full or unavailable storage must still yield usable artwork.
    private inline fun <T> disk(action: () -> T): T? =
        try { action() } catch (_: SQLiteException) { reportFailure(); null }

    suspend fun obtain(context: Context, key: RenderedIconKey, edge: Int, load: suspend () -> Bitmap?): Bitmap? =
        withContext(Dispatchers.IO) {
            val slot = key.pkg to key.profile
            var stamp: Long
            val bytes = lock.withLock {
                memory.get(slot)?.takeIf { it.signature == key.signature }?.let { return@withContext it.bitmap }
                stamp = revision
                disk {
                    val store = db(context)
                    val args = arrayOf(key.pkg, key.profile.toString(), key.signature)
                    store.rawQuery("SELECT art,used FROM icons WHERE pkg=? AND profile=? AND signature=?", args).use {
                        if (!it.moveToFirst()) return@disk null
                        val data = it.getBlob(0)
                        val now = System.currentTimeMillis()
                        if (now - it.getLong(1) > 3600000L) {
                            store.execSQL("UPDATE icons SET used=? WHERE pkg=? AND profile=?", arrayOf(now,key.pkg,key.profile))
                        }
                        data
                    }
                }
            }
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (bytes != null) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                if (options.outWidth == edge && options.outHeight == edge) {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { decoded ->
                        lock.withLock { if (revision == stamp) memory.put(slot, MemoryEntry(key.signature, decoded)) }
                        diskHits.incrementAndGet()
                        return@withContext decoded
                    }
                }
            }
            val bitmap = load() ?: return@withContext null
            renders.incrementAndGet()
            val data = ByteArrayOutputStream().use {
                if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) it.toByteArray() else null
            }
            if (data == null) reportFailure()
            lock.withLock {
                if (stamp == revision) {
                    memory.put(slot, MemoryEntry(key.signature, bitmap))
                    if (data != null) disk {
                        val store = db(context)
                        val row = ContentValues().apply {
                            put("pkg", key.pkg); put("profile", key.profile); put("signature", key.signature)
                            put("art", data); put("used", System.currentTimeMillis())
                        }
                        store.beginTransaction()
                        try {
                            store.replaceOrThrow("icons", null, row)
                            var bytesUsed = store.compileStatement("SELECT COALESCE(SUM(length(art)),0) FROM icons").use { it.simpleQueryForLong() }
                            while (bytesUsed > MAX_DISK_BYTES) {
                                store.rawQuery("SELECT rowid,length(art) FROM icons ORDER BY used,rowid LIMIT 1", null).use {
                                    if (it.moveToFirst()) {
                                        bytesUsed -= it.getLong(1)
                                        store.delete("icons","rowid=?",arrayOf(it.getLong(0).toString()))
                                    } else bytesUsed = 0
                                }
                            }
                            store.setTransactionSuccessful()
                        } finally { store.endTransaction() }
                    }
                }
            }
            bitmap
        }

    suspend fun remove(context: Context, packages: Set<String>, profile: Int?) = withContext(Dispatchers.IO) {
        lock.withLock {
            revision++
            memory.snapshot().keys.filter { it.first in packages && (profile == null || it.second == profile) }.forEach(memory::remove)
            disk { for (pkg in packages) {
                if (profile == null) db(context).delete("icons", "pkg=?", arrayOf(pkg))
                else db(context).delete("icons", "pkg=? AND profile=?", arrayOf(pkg, profile.toString()))
            } }
        }
        Unit
    }

    suspend fun reconcile(context: Context, inventory: Collection<LauncherActivityInfo>) = withContext(Dispatchers.IO) {
        val present = inventory.mapTo(HashSet()) { it.componentName.packageName to it.user.hashCode() }
        lock.withLock {
            val staleMemory = memory.snapshot().keys.filter { it !in present }
            staleMemory.forEach(memory::remove)
            val removed = disk {
                val store = db(context)
                val ids = store.rawQuery("SELECT rowid,pkg,profile FROM icons", null).use { cursor ->
                    buildList { while (cursor.moveToNext()) if (cursor.getString(1) to cursor.getInt(2) !in present) add(cursor.getLong(0)) }
                }
                ids.forEach { store.delete("icons","rowid=?",arrayOf(it.toString())) }
                ids.isNotEmpty()
            }
            if (staleMemory.isNotEmpty() || removed == true) revision++
        }
    }

    fun releaseMemory() = memory.evictAll()

    suspend fun invalidatePack(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            revision++
            memory.evictAll()
            disk { db(context).delete("icons", null, null) }
        }
        Unit
    }

    val hasInventoryObserver get() = manualEpoch.subscriptionCount.value > 0

    suspend fun startRefresh(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (status.value == IconRefreshStatus.Refreshing) return@withLock
            revision++
            memory.evictAll()
            AppIconCache.clearCache()
            IconPackManager.invalidate()
            try {
                db(context).delete("icons", null, null)
                refreshStartFailures = failures.get()
                status.value = IconRefreshStatus.Refreshing
                manualEpoch.value++
            } catch (_: SQLiteException) { status.value = IconRefreshStatus.Failed }
        }
    }

    suspend fun finished(epoch: Long, success: Boolean) {
        lock.withLock {
            if (epoch == manualEpoch.value && status.value == IconRefreshStatus.Refreshing)
                status.value = if (success && failures.get() == refreshStartFailures) IconRefreshStatus.Complete else IconRefreshStatus.Failed
        }
    }
}

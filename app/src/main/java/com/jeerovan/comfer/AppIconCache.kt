package com.jeerovan.comfer

import android.content.pm.LauncherActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import androidx.annotation.RequiresApi

object AppIconCache {
    private const val CACHE_SIZE_KIB = 8 * 1024
    private const val QUICK_LIMIT_KIB = CACHE_SIZE_KIB / 2

    data class Key(
        val packageName: String,
        val componentName: String,
        val userHash: Int,
        val apkPath: String? = null,
        val splitPaths: List<String> = emptyList(),
    ) {
        companion object {
            fun from(info: LauncherActivityInfo): Key {
                val component = info.componentName
                val app = info.applicationInfo
                return Key(component.packageName, component.flattenToString(), info.user.hashCode(),
                    app.sourceDir, app.splitSourceDirs?.toList().orEmpty())
            }
        }
    }

    private data class Entry(val state: Drawable.ConstantState, val sizeKib: Int)

    private class IconLru(capacity: Int) : LruCache<Key, Entry>(capacity) {
        // LauncherApps callbacks run on Main. Index only resident keys so invalidating one
        // package never has to copy the LRU or hash unrelated components and split paths.
        // All mutations (including resize and eviction) hold AppIconCache's monitor.
        private val byPackage = HashMap<String, MutableSet<Key>>()

        override fun sizeOf(key: Key, value: Entry) = value.sizeKib

        fun store(key: Key, entry: Entry) {
            byPackage.getOrPut(key.packageName) { HashSet() }.add(key)
            put(key, entry)
        }

        override fun entryRemoved(evicted: Boolean, key: Key, oldValue: Entry, newValue: Entry?) {
            if (newValue != null) return // Replacement keeps the same key.
            val keys = byPackage[key.packageName] ?: return
            keys.remove(key)
            if (keys.isEmpty()) byPackage.remove(key.packageName)
        }

        fun removeProfile(packageName: String, userHash: Int) {
            // Copy only matches before remove() calls entryRemoved on this same index.
            byPackage[packageName]?.filter { it.userHash == userHash }?.forEach { remove(it) }
        }

        fun packages(): Set<String> = byPackage.keys.toSet()
    }

    private val quick = IconLru(QUICK_LIMIT_KIB)
    private val other = IconLru(CACHE_SIZE_KIB)
    private var quickKeys: Set<Key> = emptySet()
    private var configuration: Configuration? = null
    private var revision = 0L
    private var packageSequence = 0

    // Scheduling hints only. The actual lookup still checks the component, user,
    // APK paths and current configuration. Quick's separate tier is already protected.
    @Synchronized
    internal fun drawerPackagesInCache(): Set<String> =
        other.packages()

    @Synchronized
    internal fun preferQuick(keys: List<Key>) {
        val preferred = keys.take(MAX_QUICK_APPS).toSet()
        if (preferred == quickKeys) return
        quickKeys = preferred
        quick.snapshot().keys.filter { it !in preferred }.forEach(quick::remove)
        // Promote an already-cached drawer icon when the user moves it to Quick.
        preferred.forEach { key ->
            other.get(key)?.takeIf { it.sizeKib <= QUICK_LIMIT_KIB }?.let {
                other.remove(key)
                quick.store(key, it)
            }
        }
        other.resize(CACHE_SIZE_KIB - quick.size())
    }

    // A Home task can be destroyed while the process and cache survive. Reconcile
    // changes missed between LauncherApps callbacks before reusing personal Quick icons.
    // The caller serializes these checks on the package-manager dispatcher.
    @RequiresApi(Build.VERSION_CODES.R)
    internal fun reconcilePackages(manager: PackageManager, userHash: Int) {
        val changes = try {
            manager.getChangedPackages(packageSequence)
        } catch (_: RuntimeException) {
            clearCache()
            packageSequence = 0
            return
        } ?: return
        synchronized(this) {
            removePackages(changes.packageNames.toSet(), userHash)
            packageSequence = changes.sequenceNumber
        }
    }

    private fun checkConfiguration(resources: Resources) {
        if (configuration != resources.configuration) {
            if (configuration != null) clearCache()
            configuration = Configuration(resources.configuration)
        }
    }

    private fun cachedEntry(key: Key, resources: Resources): Entry? {
        checkConfiguration(resources)
        return quick.get(key) ?: other.get(key)
    }

    internal fun getIcon(key: Key, resources: Resources): Drawable? {
        val entry = synchronized(this) { cachedEntry(key, resources) }
        return entry?.state?.newDrawable(resources)
    }

    internal fun getOrLoad(key: Key, resources: Resources, load: () -> Drawable): Drawable {
        val observedRevision: Long
        val entry = synchronized(this) {
            val cached = cachedEntry(key, resources)
            observedRevision = revision
            cached
        }
        if (entry != null) return entry.state.newDrawable(resources)

        // Framework loading can hold Android's ResourcesManager monitor for hundreds
        // of milliseconds. Never hold our cache lock across this call.
        val icon = load()
        val state = icon.constantState ?: return icon
        val loaded = Entry(state, estimateSizeKib(icon))
        synchronized(this) {
            if (revision == observedRevision) put(key, loaded)
        }
        return icon
    }

    private fun put(key: Key, entry: Entry) {
        if (key in quickKeys && entry.sizeKib <= QUICK_LIMIT_KIB) {
            other.remove(key)
            quick.store(key, entry)
            other.resize(CACHE_SIZE_KIB - quick.size())
        } else if (entry.sizeKib <= other.maxSize()) {
            other.store(key, entry)
        }
    }

    @Synchronized
    fun clearCache() {
        revision++
        quick.evictAll()
        other.evictAll()
        other.resize(CACHE_SIZE_KIB)
    }

    @Synchronized
    fun removePackage(packageName: String, userHash: Int) {
        removePackages(setOf(packageName), userHash)
    }

    private fun removePackages(packages: Set<String>, userHash: Int) {
        revision++
        for (packageName in packages) {
            quick.removeProfile(packageName, userHash)
            other.removeProfile(packageName, userHash)
        }
        other.resize(CACHE_SIZE_KIB - quick.size())
    }

    private fun estimateSizeKib(drawable: Drawable?): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && drawable is AdaptiveIconDrawable) {
            return estimateSizeKib(drawable.background) + estimateSizeKib(drawable.foreground)
        }
        val bytes = when (drawable) {
            null -> 0L
            is BitmapDrawable -> drawable.bitmap.allocationByteCount.toLong()
            else -> {
                val pixels = drawable.intrinsicWidth.coerceAtLeast(1).toLong() *
                    drawable.intrinsicHeight.coerceAtLeast(1)
                pixels.coerceAtMost(CACHE_SIZE_KIB * 256L + 1) * 4
            }
        }
        return ((bytes + 1023) / 1024).toInt().coerceAtLeast(1)
    }
}

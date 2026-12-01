package com.jeerovan.comfer

import android.content.ComponentName
import android.content.Context
import android.content.res.Resources
import android.graphics.drawable.Drawable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.util.concurrent.atomic.AtomicReference

object IconPackManager {

    // Encapsulate state immutably to prevent race conditions during reads
    private data class IconPackState(
        val packageName: String,
        val resources: Resources,
        val appFilterMap: Map<String, String>
    )

    private val currentState = AtomicReference<IconPackState?>(null)

    private var generation = 0L

    // Only publication is synchronized; parsing an icon pack must never block readers.
    suspend fun loadIconPack(context: Context, packageName: String) = withContext(Dispatchers.IO) {
        val request = synchronized(this@IconPackManager) {
            if (isLoaded(packageName)) return@withContext
            ++generation
        }

        try {
            val pm = context.packageManager
            // BINDER CALL: Moved off Main thread
            val res = pm.getResourcesForApplication(packageName)
            val appFilterId = res.getIdentifier("appfilter", "xml", packageName)

            // Parse into a local map first, so we don't mutate state while others are reading
            val newMap = mutableMapOf<String, String>()

            if (appFilterId != 0) {
                res.getXml(appFilterId).use { xpp ->
                    var eventType = xpp.eventType
                    while (eventType != XmlPullParser.END_DOCUMENT) {
                        if (eventType == XmlPullParser.START_TAG && xpp.name == "item") {
                            val component = xpp.getAttributeValue(null, "component")
                            val drawableName = xpp.getAttributeValue(null, "drawable")
                            if (component != null && drawableName != null) {
                                newMap[component] = drawableName
                            }
                        }
                        eventType = xpp.next()
                    }
                }
            }

            // Atomically swap the state. Background threads reading icons instantly see the new map.
            synchronized(this@IconPackManager) {
                if (generation != request) return@withContext
                currentState.set(IconPackState(packageName, res, newMap))
            }

            withContext(Dispatchers.Main) {
                PreferenceManager.increaseAppListVersion(context)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun isLoaded(packageName: String) = currentState.get()?.packageName == packageName

    @Synchronized
    fun invalidate(): Boolean {
        generation++
        return currentState.getAndSet(null) != null
    }

    fun unloadIconPack(context: Context) {
        if (!invalidate()) return
        PreferenceManager.increaseAppListVersion(context)
    }

    suspend fun getCustomIcon(context: Context, componentName: ComponentName, expectedPackage: String? = null): Drawable? = withContext(Dispatchers.IO) {
        val state = currentState.get() ?: return@withContext null
        if (expectedPackage != null && state.packageName != expectedPackage) return@withContext null

        val componentKey = "ComponentInfo{${componentName.packageName}/${componentName.className}}"
        val drawableName = state.appFilterMap[componentKey] ?: return@withContext null

        try {
            val resId = state.resources.getIdentifier(drawableName, "drawable", state.packageName)
            if (resId != 0) state.resources.getDrawable(resId, null) else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}

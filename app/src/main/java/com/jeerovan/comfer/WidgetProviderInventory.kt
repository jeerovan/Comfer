package com.jeerovan.comfer

import android.appwidget.AppWidgetProviderInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/** Subscribe before the first inventory read so a package change cannot fall between them. */
internal fun widgetPackageUpdates(context: Context) = callbackFlow {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { trySend(Unit) }
    }
    try {
        ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: RuntimeException) {
        Log.w("WidgetHost", "Package listener unavailable", error)
        trySend(Unit) // Still refresh this time and retry registration on resume.
        close()
        return@callbackFlow
    }
    trySend(Unit)
    awaitClose {
        try { context.unregisterReceiver(receiver) }
        catch (error: RuntimeException) { Log.w("WidgetHost", "Package listener cleanup failed", error) }
    }
}.conflate().flowOn(Dispatchers.IO)

/** The full service snapshot is used to restore and reconcile bound widgets on resume. */
class WidgetProviderInventory(
    val providers: List<AppWidgetProviderInfo>,
    private val loadLabel: (String) -> String,
) {
    /** Only the picker needs other packages' label resources. */
    internal suspend fun loadPickerGroups(): List<WidgetProviderGroup>? = withContext(Dispatchers.IO) {
        try {
            var labelsOutOfMemory = false
            providers.filterNot {
                WidgetInflationGuard.isKnownUnsafe(it.provider.flattenToShortString())
            }.groupBy { it.provider.packageName }.map { (packageName, entries) ->
                currentCoroutineContext().ensureActive()
                val label = if (labelsOutOfMemory) packageName else try {
                    loadLabel(packageName)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: OutOfMemoryError) {
                    labelsOutOfMemory = true
                    packageName
                } catch (_: Exception) {
                    packageName
                }
                WidgetProviderGroup(label, packageName, entries)
            }
        } catch (_: OutOfMemoryError) {
            null
        }
    }
}

internal suspend fun readWidgetResultProvider(
    success: Boolean,
    id: Int,
    lookup: (Int) -> AppWidgetProviderInfo?,
): AppWidgetProviderInfo? {
    if (!success || id <= 0) return null
    return withContext(Dispatchers.IO) { lookup(id) }
}

/** A failed query must never look like confirmation that a bound widget was removed. */
internal fun readWidgetProviderInventory(
    queryProviders: () -> List<AppWidgetProviderInfo>,
    loadLabel: (String) -> String,
): WidgetProviderInventory? = try {
    val providers = queryProviders()
    if (providers.any { it.provider == null }) null else WidgetProviderInventory(providers, loadLabel)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: OutOfMemoryError) {
    null
} catch (_: Exception) {
    null
}

package com.jeerovan.comfer

import android.appwidget.AppWidgetProviderInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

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

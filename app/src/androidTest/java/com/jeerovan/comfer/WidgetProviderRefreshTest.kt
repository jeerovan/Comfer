package com.jeerovan.comfer

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class WidgetProviderRefreshTest {
    private fun provider(name: String) = AppWidgetProviderInfo().apply {
        provider = ComponentName(name, "$name.Widget")
    }

    @Test fun restoringWidgetInventoryDoesNotOpenPickerLabelResources() = runBlocking {
        val installed = listOf(provider("example.clock"))
        var reads = 0
        val inventory = readWidgetProviderInventory({ installed }) {
            reads++
            "Clock"
        }!!
        assertEquals(installed, inventory.providers)
        assertEquals("Closed picker must not open app label resources", 0, reads)
        assertEquals("Clock", inventory.loadPickerGroups()!!.single().appName)
        assertEquals(1, reads)
    }

    @Test fun failedLabelKeepsProvidersAndStopsFurtherResourceLoads() = runBlocking {
        val providers = listOf(provider("example.one"), provider("example.two"))
        var calls = 0
        val result = readWidgetProviderInventory({ providers }) {
            calls++
            throw OutOfMemoryError("controlled loadLabel failure")
        }!!
        assertEquals(providers, result.providers)
        assertEquals(listOf("example.one", "example.two"), result.loadPickerGroups()!!.map { it.appName })
        assertEquals("No repeated resource allocations after the first OOM", 1, calls)
        val recovered = readWidgetProviderInventory({ providers }) { "Healthy label" }!!
        assertEquals(listOf("Healthy label", "Healthy label"), recovered.loadPickerGroups()!!.map { it.appName })
    }

    @Test fun unavailableInventoryDiffersFromConfirmedEmptyAndCancellationPropagates() = runBlocking {
        for (failure in listOf(OutOfMemoryError("query"), SecurityException("query"))) {
            assertNull(readWidgetProviderInventory({ throw failure }) { it })
        }
        assertNull(readWidgetProviderInventory({ listOf(AppWidgetProviderInfo()) }) { it })
        assertTrue(readWidgetProviderInventory({ emptyList() }) { it }!!.providers.isEmpty())
        for (atQuery in listOf(true, false)) {
            try {
                readWidgetProviderInventory(
                    { if (atQuery) throw CancellationException("query") else listOf(provider("example.one")) },
                    { throw CancellationException("label") },
                )?.loadPickerGroups()
                fail("Cancellation must propagate")
            } catch (_: CancellationException) { }
        }
    }

    @Test fun pickerPolicyDoesNotEraseSavedProviderInventoryAndMetadataFailureKeepsGroup() = runBlocking {
        val providers = listOf(provider("com.hihonor.gallery"), provider("example.safe"))
        val result = readWidgetProviderInventory({ providers }) { throw SecurityException("metadata") }!!
        assertEquals(providers, result.providers)
        val groups = result.loadPickerGroups()!!
        assertEquals(listOf("example.safe"), groups.map { it.packageName })
        assertEquals("example.safe", groups.single().appName)
    }

    @Test fun labelAllocationFailureDoesNotEscapeProviderDiscovery() = runBlocking {
        val base = ApplicationProvider.getApplicationContext<Context>()
        check(base.packageName.endsWith(".notificationtest"))
        assertTrue("Use real installed providers, not an empty fixture",
            AppWidgetManager.getInstance(base).installedProviders.any {
                !WidgetInflationGuard.isKnownUnsafe(it.provider.flattenToShortString())
            })
        var labelCalls = 0
        val context = object : ContextWrapper(base) {
            override fun getPackageManager(): PackageManager {
                labelCalls++
                throw OutOfMemoryError("controlled provider metadata allocation failure")
            }
        }
        val inventory = getWidgetProviderInventory(context)
        assertNotNull("Service discovery must preserve its provider list", inventory)
        assertNotNull("A label failure must not lose picker groups", inventory!!.loadPickerGroups())
        assertTrue("The actual label loading path must execute", labelCalls > 0)
    }
}

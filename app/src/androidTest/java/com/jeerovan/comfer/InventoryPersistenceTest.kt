package com.jeerovan.comfer

import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.ComferDatabase
import com.jeerovan.comfer.data.ComferRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class InventoryPersistenceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val database get() = ComferDatabase.get(context).openHelper.writableDatabase
    private val listNames = setOf("quick", "primary", "all_apps")

    // Room replaces these TEXT-primary-key rows on save. Their SQLite rowids expose rewrites
    // even when the ordered JSON and every visible app are identical.
    private fun rows(): Map<String, Pair<Long, String>> = buildMap {
        database.query("SELECT id, rowid, packagesJson FROM app_lists").use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                if (id in listNames) put(id, cursor.getLong(1) to cursor.getString(2))
            }
        }
    }

    private fun await(label: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 60_000
        while (!ready()) {
            assertTrue(label, SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50)
        }
    }

    private fun openHome(block: () -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppInfoViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppInfoViewModel::class.java] }
            await("Home inventory did not load") {
                model.uiState.value.let { it.quickApps.isNotEmpty() || it.primaryApps.isNotEmpty() || it.restApps.isNotEmpty() } &&
                    PerformanceTrace.appRefreshStats().active == 0
            }
            block()
        }
    }

    private fun assertUnchanged(original: Map<String, Pair<Long, String>>) {
        val current = rows()
        assertTrue("Saved package order changed", original.mapValues { it.value.second } == current.mapValues { it.value.second })
        assertEquals("Unchanged placement rows were replaced",
            original.mapValues { it.value.first }, current.mapValues { it.value.first })
    }

    @Test fun newHomeKeepsUnchangedPlacementRows() {
        openHome { assertEquals(listNames, rows().keys) }
        val original = rows()
        openHome { assertUnchanged(original) }
    }

    @Test fun reopeningHomeWithDefaultIconsKeepsTheAppListVersion() {
        val originalPack = PreferenceManager.getIconPack(context)
        try {
            PreferenceManager.setIconPack(context, null)
            openHome { }
            val version = PreferenceManager.getAppListVersion(context)
            openHome {
                assertEquals("No icon pack or placement changed", version, PreferenceManager.getAppListVersion(context))
            }
        } finally {
            PreferenceManager.setIconPack(context, originalPack)
        }
    }

    @Test fun packageChangeStillInvalidatesIconsWithoutRewritingPlacement() {
        val manager = context.packageManager
        val component = ComponentName(context, LanguageUpdateActivity::class.java)
        val previous = manager.getComponentEnabledSetting(component)
        val changed = if (previous == PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        val key = AppIconCache.Key(context.packageName, "inventory-test-icon", Process.myUserHandle().hashCode())
        openHome {
            val original = rows()
            val initial = PerformanceTrace.appRefreshStats().total
            AppIconCache.getOrLoad(key, context.resources) { ColorDrawable(Color.BLUE) }
            try {
                assertNotNull(AppIconCache.getIcon(key, context.resources))
                manager.setComponentEnabledSetting(component, changed, PackageManager.DONT_KILL_APP)
                await("Real package callback and inventory refresh did not finish") {
                    AppIconCache.getIcon(key, context.resources) == null &&
                        PerformanceTrace.appRefreshStats().let { it.total > initial && it.active == 0 }
                }
                assertUnchanged(original)
            } finally {
                manager.setComponentEnabledSetting(component, previous, PackageManager.DONT_KILL_APP)
            }
        }
    }

    @Test fun homeRepairsMissingPlacementAndReconcilesAChangedInventory() = runBlocking {
        openHome { assertEquals(listNames, rows().keys) }
        val saved = rows()
        val inventory = requireNotNull(AppInfoManager.getAppPackageNames(context, "all_apps"))
        val discovered = inventory.last()
        val removed = "com.jeerovan.invalid.removed"
        val order = inventory.dropLast(1).reversed()
        try {
            ComferDatabase.get(context).appListDao().delete("quick")
            AppInfoManager.saveAppPackageNames(context, "primary", order + removed)
            AppInfoManager.saveAppPackageNames(context, "all_apps", inventory - discovered + removed)
            openHome {}
            assertTrue(listOf(discovered) == AppInfoManager.getAppPackageNames(context, "quick"))
            assertTrue(order == AppInfoManager.getAppPackageNames(context, "primary"))
            assertTrue(inventory.toSet() == AppInfoManager.getAppPackageNames(context, "all_apps")?.toSet())
            val repaired = rows()
            openHome { assertUnchanged(repaired) }
        } finally {
            saved.forEach { (name, row) -> ComferRepository.saveAppList(context, name, row.second) }
        }
    }

    @Test fun homeRebuildsItsInventoryWithoutReplacingSavedPlacements() = runBlocking {
        openHome { }
        val saved = rows()
        val folder = FolderData("folder_layout_inventory_test", "Inventory test", emptyList())
        check(folder.id !in AppInfoManager.getFolders(context))
        val savedLayout = PreferenceManager.getQuickAppsLayout(context)
        try {
            AppInfoManager.saveFolders(context, mapOf(folder.id to folder))
            val primary = listOf(folder.id)
            AppInfoManager.saveAppPackageLists(context, mapOf("quick" to emptyList(), "primary" to primary))
            PreferenceManager.setQuickAppsLayout(context, "linear")
            for (emptyRow in listOf(false, true)) {
                if (emptyRow) AppInfoManager.saveAppPackageNames(context, "all_apps", emptyList())
                else ComferDatabase.get(context).appListDao().delete("all_apps")
                openHome { }
                assertEquals("Home filled an intentionally empty Quick list", emptyList<String>(),
                    AppInfoManager.getAppPackageNames(context, "quick"))
                assertEquals(primary, AppInfoManager.getAppPackageNames(context, "primary"))
                assertEquals("linear", PreferenceManager.getQuickAppsLayout(context))
                assertTrue(AppInfoManager.getAppPackageNames(context, "all_apps").orEmpty().isNotEmpty())
            }
        } finally {
            AppInfoManager.deleteFolder(context, folder.id)
            saved.forEach { (name, row) -> ComferRepository.saveAppList(context, name, row.second) }
            PreferenceManager.setQuickAppsLayout(context, savedLayout)
        }
    }

    @Test fun interruptedListBatchCanBeRetriedWithoutPartialPlacement() = runBlocking {
        val dao = ComferDatabase.get(context).appListDao()
        val changes = linkedMapOf("r23_fixture_first" to listOf("first"), "r23_fixture_last" to listOf("last"))
        assertTrue(changes.keys.all { dao.get(it) == null })
        try {
            database.execSQL("""CREATE TRIGGER r23_interrupt BEFORE INSERT ON app_lists
                WHEN NEW.id = 'r23_fixture_last' BEGIN SELECT RAISE(ABORT, 'test interruption'); END""")
            try {
                AppInfoManager.saveAppPackageLists(context, changes)
                fail("Expected test interruption")
            } catch (expected: android.database.sqlite.SQLiteException) {
                assertTrue(expected.message.orEmpty().contains("test interruption"))
            } finally { database.execSQL("DROP TRIGGER r23_interrupt") }
            assertTrue("Earlier placement survived a failed batch", changes.keys.all { dao.get(it) == null })
            AppInfoManager.saveAppPackageLists(context, changes)
            changes.forEach { (name, packages) -> assertEquals(packages, AppInfoManager.getAppPackageNames(context, name)) }
        } finally { changes.keys.forEach { dao.delete(it) } }
    }
}

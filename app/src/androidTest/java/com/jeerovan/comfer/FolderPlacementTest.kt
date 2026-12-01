package com.jeerovan.comfer

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.ComferDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FolderPlacementTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = "folder_placement_regression"
    private val quick = AppInfoManager.QUICK_APPS_LIST_NAME
    private val primary = AppInfoManager.PRIMARY_APPS_LIST_NAME
    private val ghost = AppInfoManager.REST_APPS_LIST_NAME

    private fun await(label: String, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 25_000
        while (!check()) {
            assertTrue(label, SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(60)
        }
    }

    private fun setTestLanguage(tags: String): String {
        var previous = ""
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.onActivity {
                previous = AppCompatDelegate.getApplicationLocales().toLanguageTags()
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tags))
            }
        }
        return previous
    }

    private fun manage(block: (AppInfoViewModel) -> Unit) {
        ActivityScenario.launch(ManageAppListActivity::class.java).use { scenario ->
            lateinit var model: AppInfoViewModel
            scenario.onActivity {
                model = ViewModelProvider(it)[AppInfoViewModel::class.java]
                val language = android.content.res.Resources.getSystem().configuration.locales[0].language
                assertEquals(language, it.resources.configuration.locales[0].language)
            }
            await("Manage App List did not load the folder") { folder in model.uiState.value.folderApps && model.uiState.value.restApps.isNotEmpty() }
            block(model)
        }
    }

    private fun withFolder(block: (List<String>) -> Unit) = runBlocking {
        check(context.packageName.endsWith(".notificationtest"))
        StartupCoordinator.awaitReady()
        val dao = ComferDatabase.get(context).appListDao()
        val inventory = AppInfoManager.ALL_APPS_LIST_NAME
        val old = listOf(quick, primary, ghost, inventory).associateWith { dao.get(it) }
        val oldSort = PreferenceManager.getAlphabeticalOrder(context)
        check(folder !in AppInfoManager.getFolders(context))
        val oldLocale = setTestLanguage("")
        try {
            val launcher = context.getSystemService(android.content.pm.LauncherApps::class.java)
            val users = context.getSystemService(android.os.UserManager::class.java).userProfiles
            val packages = users.flatMap { launcher.getActivityList(null, it) }.map { it.componentName.packageName }.distinct()
            val members = packages.take(6)
            assertEquals(6, members.size)
            // A previously saved folder with three Ghost members, two Primary, one Quick.
            AppInfoManager.saveFolders(context, mapOf(folder to FolderData(folder, "Placement fixture", members)))
            AppInfoManager.saveAppPackageLists(context, mapOf(quick to listOf(folder, members[0]), primary to members.subList(1, 3), inventory to packages, ghost to emptyList()))
            PreferenceManager.setAlphabeticalOrder(context, false)
            block(members)
        } finally {
            AppInfoManager.deleteFolder(context, folder)
            old.forEach { (key, row) -> if (row == null) dao.delete(key) else dao.upsert(row) }
            PreferenceManager.setAlphabeticalOrder(context, oldSort)
            setTestLanguage(oldLocale)
        }
    }

    @Test fun savedFolderShowsEveryMemberAfterGhostToPrimaryToQuick() = withFolder { members ->
        val child = members.last()
        manage { model ->
            fun children() = model.uiState.value.folderApps.getValue(folder).map { it.packageName }
            assertEquals("Opening the saved folder must resolve all six members", members, children())
            fun move(from: String, to: String, button: Int) {
                val state = model.uiState.value
                val app = (if (from == ghost) state.restApps else state.primaryApps).first { it.packageName == child }
                tap(bounds(app.label))
                tap(bounds(context.getString(button), enabledButton = true))
                await("Promotion to $to did not finish") {
                    val updated = model.uiState.value
                    (if (to == quick) updated.quickApps else updated.primaryApps).any { it.packageName == child }
                }
            }
            fun assertDisplaySize(app: AppInfo, extraDp: Int) {
                val bitmap = (app.foreground as android.graphics.drawable.BitmapDrawable).bitmap
                val px = (PreferenceManager.getIconSize(context) + extraDp) * context.resources.displayMetrics.density
                assertTrue("Moved app must use its current display size", bitmap.width >= px.coerceAtMost(512f) && bitmap.width < px + 32)
            }
            move(ghost, primary, R.string.button_to_move_app_to_primary_app_list)
            val extra = if (PreferenceManager.getAppDrawerLayout(context) == "circular") 30 else 0
            assertDisplaySize(model.uiState.value.primaryApps.first { it.packageName == child }, extra)
            move(primary, quick, R.string.button_to_move_app_to_quick_app_list)
            assertTrue(model.uiState.value.quickApps.any { it.packageName == child })
            assertDisplaySize(model.uiState.value.quickApps.first { it.packageName == child }, 0)
            assertFalse(model.uiState.value.restApps.any { it.packageName == child })
        }
        manage { model ->
            assertEquals(members, model.uiState.value.folderApps.getValue(folder).map { it.packageName })
            assertTrue(model.uiState.value.quickApps.any { it.packageName == child })
        }
    }

    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation

    private fun bounds(label: String, enabledButton: Boolean = false): Rect {
        var found: Rect? = null
        fun visit(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser && node.contentDescription?.toString() == label) {
                var target: AccessibilityNodeInfo? = node
                if (enabledButton) while (target != null && !target.isClickable) target = target.parent
                if (target != null && target.isEnabled) {
                    val rect = Rect()
                    target.getBoundsInScreen(rect)
                    if (!rect.isEmpty) found = rect
                }
            }
            for (index in 0 until node.childCount) node.getChild(index)?.let { visit(it) }
        }
        await("Visible control missing in Manage App List: $label") {
            val root = automation.rootInActiveWindow
            if (root?.packageName == context.packageName) visit(root)
            found != null
        }
        return checkNotNull(found)
    }

    private fun touch(down: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
    }

    private fun tap(rect: Rect) {
        val now = SystemClock.uptimeMillis()
        touch(now, MotionEvent.ACTION_DOWN, rect.exactCenterX(), rect.exactCenterY())
        touch(now, MotionEvent.ACTION_UP, rect.exactCenterX(), rect.exactCenterY())
    }

    private fun drag(start: Rect, end: Rect) {
        val now = SystemClock.uptimeMillis()
        val x = start.exactCenterX()
        val y = start.exactCenterY()
        touch(now, MotionEvent.ACTION_DOWN, x, y)
        try {
            SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 150)
            for (step in 1..20) {
                touch(now, MotionEvent.ACTION_MOVE, x, y + (end.exactCenterY() - y) * step / 20f)
                SystemClock.sleep(16)
            }
        } finally { touch(now, MotionEvent.ACTION_UP, x, end.exactCenterY()) }
    }

    @Test fun ghostDragOrderSurvivesReloadAndAlphabeticalMode() = withFolder { _ ->
        lateinit var order: List<String>
        manage { model ->
            val apps = model.uiState.value.restApps.map { it.packageName }
            val first = apps.first()
            order = apps.toMutableList().apply { add(2, removeAt(0)) }
            val entries = model.uiState.value.restApps
            drag(bounds(entries.first().label), bounds(entries[2].label))
            val afterDrag = model.uiState.value.restApps.map { it.packageName }
            assertEquals("Ghost drag destination", 2, afterDrag.indexOf(first))
            await("Manual Ghost order was not saved") {
                runBlocking { AppInfoManager.getAppPackageNames(context, ghost) } == order
            }
        }
        PreferenceManager.setAlphabeticalOrder(context, true)
        manage { model ->
            val state = model.uiState.value
            val lists = listOf(ghost to state.restApps, primary to state.primaryApps, quick to state.quickApps)
            for ((list, entries) in lists) {
                val expected = entries.sortedBy { it.label }.take(2)
                val rows = expected.map { bounds(it.label) }
                assertTrue("Alphabetical display order in $list", rows[0].bottom <= rows[1].top)
                drag(rows[0], rows[1])
            }
            assertEquals(state.quickApps, model.uiState.value.quickApps)
            assertEquals(state.primaryApps, model.uiState.value.primaryApps)
            assertEquals(state.restApps, model.uiState.value.restApps)
            assertEquals(order, runBlocking { AppInfoManager.getAppPackageNames(context, ghost) })
        }
        PreferenceManager.setAlphabeticalOrder(context, false)
        manage { assertEquals(order, it.uiState.value.restApps.map { app -> app.packageName }) }
    }

    @Test fun editingFolderKeepsUnavailableMembersAndExistingPlacements() = withFolder { members ->
        val unavailable = "example.unavailable.folder.member"
        val saved = listOf(unavailable) + members
        runBlocking { AppInfoManager.saveFolders(context, mapOf(folder to FolderData(folder, "Placement fixture", saved))) }
        manage { model ->
            fun stored() = runBlocking { AppInfoManager.getFolders(context).getValue(folder).packages }
            val removing = members.first()
            val ghostChild = members.last()
            model.moveAppsFromFolder(quick, folder, setOf(removing, ghostChild, folder))
            await("Folder removal did not preserve the other saved entries") {
                stored() == saved.filterNot { it == removing || it == ghostChild } &&
                    model.uiState.value.primaryApps.any { it.packageName == ghostChild }
            }
            assertTrue("Removing a shortcut from a folder keeps its Quick placement",
                model.uiState.value.quickApps.any { it.packageName == removing })
            model.moveAppsToFolder(quick, folder, setOf(removing, folder))
            await("Folder addition must keep the unavailable member and return the added app to Ghost") {
                stored() == listOf(removing) + saved.filterNot { it == removing || it == ghostChild } &&
                    model.uiState.value.restApps.any { it.packageName == removing }
            }
        }
    }
}

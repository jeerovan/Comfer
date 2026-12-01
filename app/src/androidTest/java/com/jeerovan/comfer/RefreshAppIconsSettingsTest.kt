package com.jeerovan.comfer

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class RefreshAppIconsSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<SettingsActivity>()

    @Test fun refreshingFromSettingsRebuildsIconsAndPreservesSavedPlacement() {
        val context = compose.activity
        check(context.packageName.endsWith(".notificationtest"))
        fun placement() = runBlocking {
            listOf(AppInfoManager.QUICK_APPS_LIST_NAME, AppInfoManager.PRIMARY_APPS_LIST_NAME,
                AppInfoManager.REST_APPS_LIST_NAME).map { AppInfoManager.getAppPackageNames(context, it) } to
                AppInfoManager.getFolders(context)
        }
        val list = compose.onNodeWithTag("settings-list")
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("settings-list").fetchSemanticsNodes().isNotEmpty() }
        list.performScrollToNode(hasTestTag("settings-category-ICONS"))
        compose.onNodeWithTag("settings-category-ICONS").performClick()
        val refresh = context.getString(R.string.refresh_app_icons)
        list.performScrollToNode(hasText(refresh))
        val before = placement()
        val renders = RenderedIconCache.renders.get()
        compose.onNodeWithText(refresh).assertIsDisplayed().performClick()
        compose.waitUntil(60_000) { RenderedIconCache.refreshStatus.value in
            setOf(IconRefreshStatus.Complete, IconRefreshStatus.Failed) }
        compose.onNodeWithText(context.getString(R.string.app_icons_refreshed)).assertIsDisplayed()
        assertTrue(RenderedIconCache.renders.get() > renders)
        val after = placement()
        before.first.forEachIndexed { i, saved -> if (saved != null) assertEquals(saved, after.first[i]) }
        assertEquals(before.second, after.second)
    }
}

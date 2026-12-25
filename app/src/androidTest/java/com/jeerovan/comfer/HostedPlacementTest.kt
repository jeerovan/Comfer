package com.jeerovan.comfer

import android.net.ConnectivityManager
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.ComferDatabase
import com.jeerovan.comfer.data.ComferRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Continue the hosted two-launcher fixture without supplying the sync wake. */
class HostedPlacementTest {
    @Test fun offlineFolderMove() = runBlocking<Unit> {
        val phase = InstrumentationRegistry.getArguments().getString("movePhase")
        assumeTrue(phase in listOf("move", "check"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ComferApp
        check(app.packageName == "com.jeerovan.comfer.privacyqa" && BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val dao = ComferDatabase.get(app).placementDao()
        val folder = "folder_homeqa"
        val original = requireNotNull(dao.current())
        check(ComferRepository.getFolder(app, folder)?.title == "Home QA")
        val net = app.getSystemService(ConnectivityManager::class.java)
        if (phase == "move") {
            check(net.activeNetwork == null)
            check(original.placement().primary == listOf(folder) && original.edit == null)
            val store = ViewModelStore()
            try {
                lateinit var model: AppInfoViewModel
                instrumentation.runOnMainSync {
                    model = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory.getInstance(app))[AppInfoViewModel::class.java]
                }
                withTimeout(30000) {
                    while (model.uiState.value.primaryApps.none { it.packageName == folder } ||
                        PerformanceTrace.appRefreshStats().active != 0) delay(100)
                }
                check(model.performMoveAppsToList("primary", "quick", setOf(folder)) == AppMoveResult.MOVED)
                val pending = requireNotNull(dao.current())
                check(pending.edit != null && pending.revision == original.revision && net.activeNetwork == null)
                check(pending.placement().quick == listOf(folder))
                File(app.cacheDir, "offline-home-queued").writeText("ready")
                withTimeout(100000) {
                    while (dao.current()?.edit != null) delay(200)
                }
                check(net.activeNetwork != null && dao.current()?.revision != original.revision)
            } finally { instrumentation.runOnMainSync { store.clear() } }
        }
        val row = requireNotNull(dao.current())
        check(row.edit == null && row.placement().quick == listOf(folder))
        check(row.placement().primary.isEmpty())
        check(AppInfoManager.getAppPackageNames(app, "quick") == listOf(folder))
        check(AppInfoManager.getAppPackageNames(app, "primary").isNullOrEmpty())
        check(PreferenceManager.snapshotForBackup()["clock_size"] == "119")
        val image = android.graphics.BitmapFactory.decodeFile(requireNotNull(PreferenceManager.getBackgroundImagePath(app)))
        check(image.width == 128 && image.height == 128 && image.getPixel(10, 10) == 0xff656565.toInt())
        image.recycle()
    }
}

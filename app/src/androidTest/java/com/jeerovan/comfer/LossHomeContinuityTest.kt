package com.jeerovan.comfer

import android.app.WallpaperManager
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.ComferRepository
import com.jeerovan.comfer.tasks.TaskDatabase
import com.jeerovan.comfer.tasks.TaskOrderIntent
import com.jeerovan.comfer.utils.CommonUtil
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Run on a disposable emulator with qaHomeRole and restoreWidgetFixture enabled.
 * Between stages use real Android Home. Complete the pending widget from Home
 * before reporting. No server or account credentials are required. */
class LossHomeContinuityTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ComferApp
    private val provider get() = ComponentName(app.packageName, "com.jeerovan.comfer.RestoreFixtureProvider")
    private val folder = FolderData("folder_134", "Travel", listOf("com.google.android.apps.maps", "com.android.chrome"))
    private val quick = listOf("com.android.settings", folder.id, "com.google.android.apps.photos")
    private val image get() = File(app.filesDir, "local-continuity.image")
    private val probe get() = File(app.noBackupFilesDir, "continuity-test.json")
    private val wallpaper get() = WallpaperManager.getInstance(app)
    private val origin = "https://continuity.invalid"
    private val watchId = "continuity-installation"
    private val slot = "comfer.enrollment.v1." + "5".repeat(64)
    private val receipt get() = EnrollmentCrypto.hex(EnrollmentCrypto.tuple(slot, watchId))
    private val attachment get() = File(app.noBackupFilesDir, "journal-media/continuity-test")

    private suspend fun seed() {
        check(!probe.exists() && !UnassignedLoss.recorded(app, receipt))
        check(PlayBillingAccount(app).localOwner() == null)
        check(LauncherHomes.active(app) == LauncherHomes.INITIAL)
        check(ComferRepository.snapshot(app).widgetPlacements.isEmpty())
        val inventory = requireNotNull(AppInfoManager.getAppPackageNames(app, "all_apps"))
        check(inventory.containsAll(folder.packages + quick.filter { it != folder.id }))
        AppInfoManager.saveFolders(app, mapOf(folder.id to folder))
        AppInfoManager.saveAppPackageLists(app, mapOf(
            "quick" to quick, "primary" to listOf("com.android.vending"),
            "Rest" to inventory.filter { it !in quick && it != "com.android.vending" }
        ))
        val restored = LauncherLayout.capture(ComferRepository.snapshot(app), mapOf(
            "quick_apps_layout" to "linear", "custom_widgets" to "true"
        ), "", "fixture").copy(widgets = listOf(
            LauncherLayout.Placement("a".repeat(64), "widgets_center",
                provider.packageName, provider.className, 0, 1, 5, 3)
        ))
        LauncherLayoutActivation.install(app, "$slot.layout.$watchId",
            LauncherLayoutExchange.Staged(UUID.randomUUID().toString(), restored, false), null) {}
        val bitmap = Bitmap.createBitmap(240, 480, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xff245b64.toInt())
            image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        PreferenceManager.setBackgroundImagePath(app, image.absolutePath)
        check(CommonUtil.setWallpaper(app))
        TaskDatabase.get(app).dao().orderIntent(TaskOrderIntent("continuity", "", false, "remove", 1, "[]"))
        attachment.parentFile!!.mkdirs()
        attachment.writeText("synthetic")
    }

    private suspend fun verifyHome(): Int {
        check(PreferenceManager.getQuickAppsLayout(app) == "linear") { "Layout changed" }
        check(AppInfoManager.getAppPackageNames(app, "quick") == quick) { "Quick order changed" }
        check(AppInfoManager.getFolders(app)[folder.id] == folder) { "Folder changed" }
        check(PreferenceManager.getBackgroundImagePath(app) == image.absolutePath && image.isFile) { "Wallpaper path" }
        val pixels = requireNotNull(BitmapFactory.decodeFile(image.path))
        try { check(pixels.getPixel(0, 0) == 0xff245b64.toInt()) } finally { pixels.recycle() }
        check(PreferenceManager.getBoolean(app, "custom_widgets", false))
        val page = checkNotNull(ComferRepository.getWidgetPlacement(app, "widgets_center"))
        val row = Json.decodeFromString<List<PersistableBoundWidget>>(page.widgetsJson).single()
        check(row.widgetId > 0 && !row.pending && row.gridX == 0 && row.gridY == 1 &&
            row.spanX == 5 && row.spanY == 3 && row.portableId == "a".repeat(64)) { "Widget placement changed" }
        val host = app.widgetHostManager
        check(host.mainHost.appWidgetIds.toList() == listOf(row.widgetId)) { "Host lost binding" }
        check(host.appWidgetManager.getAppWidgetInfo(row.widgetId)?.provider == provider)
        return row.widgetId
    }

    @Test fun lossKeepsHome() = runBlocking<Unit> {
        val stage = InstrumentationRegistry.getArguments().getString("continuity")
        assumeTrue(stage in listOf("seed", "report", "verify"))
        check(BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC &&
            app.packageName == "com.jeerovan.comfer.privacyqa" && Build.HARDWARE.startsWith("ranchu"))
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        val grant = BillingSessionFile(app, slot, slot)
        val packet = File(app.noBackupFilesDir, "$slot.layout.wallpaper.upload")
        when (stage) {
            "seed" -> seed()
            "report" -> {
                val widget = verifyHome()
                val background = wallpaper.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
                check(background > 0 && !probe.exists() && attachment.exists())
                check(TaskDatabase.get(app).dao().orderIntents().any { it.listId == "continuity" })
                probe.writeText(JSONObject().put("widget", widget).put("wallpaper", background).toString())
                check(grant.read() == null)
                grant.write(JSONObject().put("id", watchId).put("active", true))
                packet.writeText("synthetic")
                val scope = EnrollmentScope("owner", "account", "generation", null)
                InstallationLossWatch.remember(app, origin, scope, slot, watchId, EnrollmentCrypto.fresh())
                var stops = 0
                val transport: BillingHttp = { url, body, token, _ ->
                    check(url == "$origin/v1/devices/loss-status" && token == null)
                    check(body?.getString("deviceId") == watchId)
                    JSONObject().put("version", 1).put("challenge", checkNotNull(body).getString("challenge"))
                        .put("reportedLost", true)
                }
                check(InstallationLossWatch.check(app, origin, transport) { stops++ })
                check(stops == 1 && UnassignedLoss.recorded(app, receipt) && !UnassignedLoss.completed(app, receipt))
            }
            "verify" -> {
                check(UnassignedLoss.completed(app, receipt))
                check(!attachment.exists() && !packet.exists() && grant.read() == null)
                check(TaskDatabase.get(app).dao().orderIntents().none { it.listId == "continuity" })
                val before = JSONObject(probe.readText())
                check(verifyHome() == before.getInt("widget"))
                check(wallpaper.getWallpaperId(WallpaperManager.FLAG_SYSTEM) == before.getInt("wallpaper"))
            }
        }
    }
}

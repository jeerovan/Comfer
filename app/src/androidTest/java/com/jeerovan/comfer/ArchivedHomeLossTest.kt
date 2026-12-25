package com.jeerovan.comfer

import android.app.WallpaperManager
import android.content.ComponentName
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.ComferRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** After LossHomeContinuityTest, re-use its real Home and Android widget.
 * Run each phase separately on the offline disposable emulator. */
class ArchivedHomeLossTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ComferApp
    private val origin = "https://continuity.invalid"
    private val slot = "comfer.enrollment.v1." + "6".repeat(64)
    private val id = "archive-test-device"
    private val receipt get() = EnrollmentCrypto.hex(EnrollmentCrypto.tuple(slot, id))
    private val baseline get() = File(app.noBackupFilesDir, "archive-test-baseline")
    private val marker get() = File(app.noBackupFilesDir, "journal-media/archive-test")
    private fun auth(subject: String) = PlayBillingAccount(app) { url, _, _, _ ->
        when {
            url.endsWith("/sign-in/email-otp") -> JSONObject()
                .put("user", JSONObject().put("emailVerified", true).put("id", subject))
                .put("sessionCredential", "synthetic")
            url.endsWith("/sign-out") -> JSONObject().put("success", true)
            else -> error("Unexpected test auth route")
        }
    }

    private suspend fun switchTo(subject: String) {
        val account = auth(subject)
        account.signOut()
        try {
            account.signIn("home@example.invalid", "000000")
            error("Expected cold owner switch")
        } catch (_: HomeSwitchPending) {
            check(account.localOwner() == null)
        }
    }

    private suspend fun snapshot(): String {
        val room = ComferRepository.snapshot(app)
        val widget = room.widgetPlacements.single()
        val row = Json.decodeFromString<List<PersistableBoundWidget>>(widget.widgetsJson).single()
        val host = app.widgetHostManager
        check(!row.pending && row.widgetId > 0 && host.mainHost.appWidgetIds.single() == row.widgetId)
        check(host.appWidgetManager.getAppWidgetInfo(row.widgetId)?.provider ==
            ComponentName(app.packageName, "com.jeerovan.comfer.RestoreFixtureProvider"))
        val path = checkNotNull(PreferenceManager.getBackgroundImagePath(app))
        check(File(path).isFile && PreferenceManager.getAppliedWallpaperImage(app) == path)
        check(PreferenceManager.getQuickAppsLayout(app) == "linear")
        return Json.encodeToString(LauncherAppPlacement.capture(room)) + "|" + widget.slot + "|" + widget.widgetsJson
    }

    @Test fun inactiveLoss() = runBlocking<Unit> {
        val stage = InstrumentationRegistry.getArguments().getString("continuity")
        assumeTrue(stage in listOf("archive", "inactive", "return", "restored"))
        check(BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC &&
            app.packageName == "com.jeerovan.comfer.privacyqa" && Build.HARDWARE.startsWith("ranchu"))
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        val grant = BillingSessionFile(app, slot, slot)
        val account = auth("first")
        when (stage) {
            "archive" -> {
                check(!baseline.exists() && !UnassignedLoss.recorded(app, receipt))
                check(account.localOwner() == null && LauncherHomes.active(app) == LauncherHomes.INITIAL)
                val before = snapshot()
                // Retire the prior fixture's completed watch without another network call.
                InstallationLossWatch.check(app, origin, { _, _, _, _ -> error("Unexpected poll") }) {
                    error("Unexpected repeat loss")
                }
                account.signIn("home@example.invalid", "000000")
                check(account.localOwner()?.first == "first")
                baseline.writeText(before)
                marker.parentFile!!.mkdirs()
                marker.writeText("first")
                grant.write(JSONObject().put("id", id).put("active", true))
                InstallationLossWatch.remember(app, origin, EnrollmentScope("first", "account", "gen", null),
                    slot, id, EnrollmentCrypto.fresh())
                switchTo("second")
            }
            "inactive" -> {
                check(account.localOwner()?.first == "second")
                check(!marker.exists() && ComferRepository.snapshot(app).widgetPlacements.isEmpty())
                check(PreferenceManager.getQuickAppsLayout(app) == "circular")
                val archived = checkNotNull(LauncherHomes.inactiveHome(app, LauncherHomes.INITIAL))
                check(File(archived, "private/journal-media/archive-test").readText() == "first")
                marker.parentFile!!.mkdirs()
                marker.writeText("second")
                var stops = 0
                val transport: BillingHttp = { url, body, token, _ ->
                    check(url == "$origin/v1/devices/loss-status" && token == null)
                    check(body?.getString("deviceId") == id)
                    JSONObject().put("version", 1).put("challenge", checkNotNull(body).getString("challenge"))
                        .put("reportedLost", true)
                }
                check(InstallationLossWatch.check(app, origin, transport) { stops++ })
                check(stops == 1 && UnassignedLoss.recorded(app, receipt) && !UnassignedLoss.completed(app, receipt))
            }
            "return" -> {
                check(UnassignedLoss.completed(app, receipt) && grant.read() == null)
                check(account.localOwner()?.first == "second" && marker.readText() == "second")
                check(PreferenceManager.getQuickAppsLayout(app) == "circular")
                val archived = checkNotNull(LauncherHomes.inactiveHome(app, LauncherHomes.INITIAL))
                check(!File(archived, "private/journal-media/archive-test").exists())
                switchTo("first")
            }
            "restored" -> {
                check(account.localOwner()?.first == "first" && !marker.exists())
                check(LauncherHomes.active(app) == LauncherHomes.INITIAL)
                check(snapshot() == baseline.readText())
                val system = WallpaperManager.getInstance(app)
                withTimeout(15000) {
                    while (system.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)?.primaryColor?.toArgb()
                        != 0xff245b64.toInt()) delay(200)
                }
            }
        }
    }
}

package com.jeerovan.comfer

import android.app.WallpaperManager
import android.graphics.Bitmap
import com.jeerovan.comfer.utils.CommonUtil
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.AppFolderEntity
import com.jeerovan.comfer.data.ComferRepository
import com.jeerovan.comfer.tasks.TaskDatabase
import com.jeerovan.comfer.tasks.TaskOrderIntent
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Run the three stages in separate instrumentation processes on the same disposable install. */
class OwnerHomeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val setting = stringPreferencesKey("owner-test-layout")
    private val photo get() = File(context.noBackupFilesDir, "journal-media/owner-test")
    private fun account(subject: String) = PlayBillingAccount(context) { url, _, _, _ ->
        when {
            url.endsWith("/sign-in/email-otp") -> JSONObject()
                .put("user", JSONObject().put("emailVerified", true).put("id", subject))
                .put("sessionCredential","synthetic")
            url.endsWith("/sign-out") -> JSONObject().put("success", true)
            else -> error("Unexpected request")
        }
    }

    private suspend fun customize(name: String) {
        context.settingsDataStore.edit {
            it[setting] = name
            it[stringPreferencesKey("quick_apps_layout")] = "linear"
        }
        TaskDatabase.get(context).dao().orderIntent(TaskOrderIntent("home", "", false, name, 1, "[]"))
        ComferRepository.saveFolders(context, listOf(AppFolderEntity("folder", name, "[]")))
        ComferRepository.saveAppList(context,"owner-test",name)
        ComferRepository.saveWidgetPlacement(context,"owner-test",name)
        photo.parentFile!!.mkdirs()
        photo.writeText(name)
    }

    private suspend fun assertHome(name: String?) {
        val settings = context.settingsDataStore.data.first()
        assertEquals(name, settings[setting])
        if (name != null) assertEquals("linear", settings[stringPreferencesKey("quick_apps_layout")])
        assertEquals(name, TaskDatabase.get(context).dao().orderIntents().singleOrNull { it.listId == "home" }?.mutation)
        assertEquals(name, ComferRepository.getFolder(context,"folder")?.title)
        assertEquals(name, ComferRepository.getAppList(context,"owner-test")?.packagesJson)
        assertEquals(name, ComferRepository.getWidgetPlacement(context,"owner-test")?.widgetsJson)
        assertEquals(name, photo.takeIf { it.exists() }?.readText())
    }

    // Two instrumentation launches, so the second exercises ComferApp.attachBaseContext.
    @Test fun remoteResetKeepsHome() = runBlocking<Unit> {
        check(context.packageName == "com.jeerovan.comfer.privacyqa")
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        val origin = "https://reset.invalid"
        val slot = "comfer.enrollment.v1." + "e".repeat(64)
        val grant = BillingSessionFile(context,slot,slot)
        val device = "reset-fixture-v2"
        val packets = listOf("note.photo.upload","order.reader","protected-feed.$device","layout.wallpaper.upload")
            .map { File(context.noBackupFilesDir,"$slot.$it") }
        val unrelated = File(context.noBackupFilesDir,"comfer.enrollment.v1." + "c".repeat(64) + ".order.reader")
        val digest = EnrollmentCrypto.hex(EnrollmentCrypto.tuple(slot,device))
        val marker = File(context.noBackupFilesDir,"removed-workspace.$slot")
        val databases = listOf(com.jeerovan.comfer.notes.NotesDatabase.get(context),
            com.jeerovan.comfer.journals.JournalDatabase.get(context),TaskDatabase.get(context))
        when (InstrumentationRegistry.getArguments().getString("stage")) {
            "seed" -> {
                customize("local")
                packets.forEach { it.writeText("fixture") }
                unrelated.writeText("keep")
                assertHome("local")
                databases.forEach {
                    it.openHelper.writableDatabase.execSQL("CREATE TABLE IF NOT EXISTS retired_canary (id INTEGER)")
                }
                grant.write(JSONObject().put("active",true).put("id",device).put("ownerSigningSeed","synthetic"))
                val scope = EnrollmentScope("fixture","account","generation",null)
                InstallationLossWatch.remember(context,origin,scope,slot,device,EnrollmentCrypto.fresh())
                WorkspaceRemoval.block(context,slot,device)
                check(marker.exists())
                var stops = 0
                var receipt = "bad"
                val transport: BillingHttp = { url, body, bearer, headers ->
                    check(url == "$origin/v1/devices/loss-status" && bearer == null)
                    check(headers.getValue("Authorization").startsWith("Comfer-Loss "))
                    check(body?.getString("deviceId") == device)
                    JSONObject().put("version",1).put("challenge",checkNotNull(body).getString("challenge"))
                        .put("reportedLost",false).put("resetDigest",receipt)
                }
                assertTrue(runCatching { InstallationLossWatch.check(context,origin,transport) { stops++ } }.isFailure)
                assertFalse(UnassignedLoss.recorded(context,digest))
                receipt = "a".repeat(64)
                // Ordinary removal creates a new inactive registration candidate.
                // A different ACTIVE grant must remain immune to a delayed reply.
                grant.write(JSONObject().put("id","replacement").put("active",true))
                InstallationLossWatch.check(context,origin,transport) { stops++ }
                assertEquals(0,stops)
                assertFalse(UnassignedLoss.recorded(context,digest))
                grant.write(JSONObject().put("id","candidate").put("active",false))
                assertTrue(InstallationLossWatch.check(context,origin,transport) { stops++ })
                assertEquals(1,stops)
                assertTrue(UnassignedLoss.recorded(context,digest))
                assertFalse(checkNotNull(grant.read()).has("ownerSigningSeed"))
            }
            "verify" -> {
                assertTrue(UnassignedLoss.completed(context,digest))
                assertFalse(marker.exists())
                packets.forEach { assertFalse("Retired packet remained: " + it.name.removePrefix(slot),it.exists()) }
                assertEquals("keep",unrelated.readText())
                assertFalse(WorkspaceRemoval.locked)
                databases.forEach {
                    it.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE name='retired_canary'")
                        .use { rows -> assertFalse(rows.moveToFirst()) }
                }
                assertFalse(photo.exists())
                assertTrue(TaskDatabase.get(context).dao().orderIntents().none { it.listId == "home" })
                assertEquals("local",context.settingsDataStore.data.first()[setting])
                assertEquals("local",ComferRepository.getFolder(context,"folder")?.title)
                assertEquals("local",ComferRepository.getAppList(context,"owner-test")?.packagesJson)
                assertEquals("local",ComferRepository.getWidgetPlacement(context,"owner-test")?.widgetsJson)
                val offline: BillingHttp = { _,_,_,_ -> error("No network needed to finish cleanup") }
                InstallationLossWatch.check(context,origin,offline)
                assertNull(grant.read())
                assertFalse(InstallationLossWatch.check(context,origin,offline))
            }
            else -> error("Supply seed or verify")
        }
    }

    @Test fun resetConsent() = runBlocking<Unit> {
        check(context.packageName == "com.jeerovan.comfer.privacyqa")
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        customize("initiator")
        val initial = java.util.UUID.randomUUID().toString()
        val workspace = java.util.UUID.randomUUID().toString()
        var generation = initial
        var requestId: String? = null
        var accepted = 0
        var wrongOwner = false
        var login = 0
        fun user() = JSONObject().put("id",if(wrongOwner) "different" else "fixture")
            .put("emailVerified",true).put("email","fixture@example.invalid")
        val transport: BillingHttp = { url, body, bearer, headers ->
            val result = JSONObject().put("version",1)
            when {
                url.endsWith("/sign-in/email-otp") -> {
                    if(body?.optString("otp")=="999999") throw BillingResponse(400,"INVALID_OTP")
                    result.put("user",user()).put("sessionCredential","synthetic-" + ++login)
                }
                url.endsWith("/get-session") -> result.put("user",user()).put("session",JSONObject()
                    .put("userId",user().getString("id")).put("expiresAt",java.time.Instant.now().plusSeconds(300).toString()))
                url.endsWith("/token") -> {
                    val claims=JSONObject().put("sub","fixture").put("exp",java.time.Instant.now().epochSecond+300)
                    result.put("token","t."+EnrollmentCrypto.encode(claims.toString().toByteArray())+"."+login)
                }
                url.endsWith("/sign-out") -> result.put("success",true)
                url.endsWith("/send-verification-otp") -> result
                url.endsWith("/enrollment/prepare") -> {
                    assertEquals("1",headers["x-comfer-reset-version"])
                    result.put("accountId",workspace).put("generation",generation).put("resetAvailable",true)
                        .put("root", if (generation==initial) JSONObject().put("ownershipPublicKey","fixture") else JSONObject.NULL)
                }
                url.endsWith("/sync/reset/prepare") -> {
                    requestId=checkNotNull(body).getString("requestId")
                    result.put("generation",initial).put("state","verify_email")
                        .put("resetDigest",EnrollmentCrypto.hex(checkNotNull(requestId).toByteArray()))
                }
                url.endsWith("/sync/reset/confirm") -> {
                    check(checkNotNull(body).getBoolean("confirm") && body.getString("requestId")==requestId)
                    check(login>1 && checkNotNull(bearer).endsWith(".$login"))
                    accepted++
                    generation=java.util.UUID.randomUUID().toString()
                    throw java.io.IOException("simulated lost acknowledgement")
                }
                else -> error("Unexpected request")
            }
        }
        val session=object: BillingRecordStore {
            var saved: JSONObject?=null
            override fun read()=saved
            override fun write(value: JSONObject) {saved=value}
            override fun clear() {saved=null}
        }
        val signedIn=PlayBillingAccount(session,transport)
        signedIn.signIn("fixture@example.invalid","000000")
        val primary=signedIn.localOwner()
        val client=LauncherEnrollment(context,signedIn)
        val (scope,stage)=client.prepare()
        assertEquals(EnrollmentStep.Recover,stage)
        assertNotNull(scope.resetOwner)
        client.requestResetCode(scope){ true }
        assertTrue(runCatching { client.confirmReset(scope,"999999"){true} }.exceptionOrNull() is BillingResponse)
        wrongOwner=true
        assertTrue(runCatching { client.confirmReset(scope,"000000"){true} }.isFailure)
        wrongOwner=false
        assertEquals(0,accepted)
        assertTrue(runCatching { client.confirmReset(scope,"000000"){true} }.exceptionOrNull() is java.io.IOException)
        assertEquals(1,accepted)
        assertEquals(primary,signedIn.localOwner())
        check(session.saved?.getString("credential")=="synthetic-1")
        val (fresh,step)=LauncherEnrollment(context,signedIn).prepare()
        assertEquals(EnrollmentStep.New,step)
        assertNull(fresh.resetOwner)
        assertEquals(1,accepted)
        assertHome("initiator")
    }

    private suspend fun switchTo(subject: String) {
        val next = account(subject)
        next.signOut()
        try { next.signIn("same@example.invalid", "000000"); fail("Expected a cold switch") }
        catch (_: HomeSwitchPending) { }
        assertNull("A new session must never see the outgoing Home", next.localOwner())
    }

    /** Disposable default launcher only. Auth is simulated, wallpaper and
     * process startup are real. The host supplies only Android wallpaper IDs. */
    @Test fun wallpaperSwitch() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val stage = args.getString("wallpaperStage")
        org.junit.Assume.assumeTrue(stage != null)
        check(BuildConfig.DEBUG && context.packageName.endsWith(".privacyqa"))
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(CommonUtil.isDefaultLauncher(context))
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        val system = WallpaperManager.getInstance(context)
        fun homeId() = system.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
        fun lockId() = system.getWallpaperId(WallpaperManager.FLAG_LOCK)
        val image = File(context.filesDir, "local-owner-test.image")
        @androidx.annotation.RequiresApi(27)
        suspend fun color(surface: Int): Int = withTimeout(15_000) {
            var colors = system.getWallpaperColors(surface)
            while (colors == null) {
                kotlinx.coroutines.delay(150)
                colors = system.getWallpaperColors(surface)
            }
            colors.primaryColor.toArgb()
        }
        if (stage == "control") {
            check(android.os.Build.VERSION.SDK_INT >= 27)
            // A platform-only comparison for releases which reassign the Home
            // ID when an independent lock wallpaper is removed.
            val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
            try {
                bmp.eraseColor(0xff343434.toInt())
                system.setBitmap(bmp, null, false, WallpaperManager.FLAG_LOCK)
                bmp.eraseColor(0xff828282.toInt())
                val original = system.setBitmap(bmp, null, false, WallpaperManager.FLAG_SYSTEM)
                check(homeId() == original && lockId() > 0)
                val before = color(WallpaperManager.FLAG_SYSTEM)
                assertNotEquals(before, color(WallpaperManager.FLAG_LOCK))
                system.clear(WallpaperManager.FLAG_LOCK)
                assertTrue(lockId() < 0)
                assertEquals(before, color(WallpaperManager.FLAG_SYSTEM))
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putInt("beforeId", original)
                    putInt("afterId", homeId())
                    putInt("unchangedColor", before)
                })
            } finally { bmp.recycle() }
            return@runBlocking
        }
        when (stage) {
            "apply", "shared", "externalHome", "externalLock", "externalBoth", "same" -> {
                check(account("a").localOwner() == null)
                account("a").signIn("same@example.invalid", "000000")
                val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(0xff343434.toInt())
                    image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { bitmap.recycle() }
                PreferenceManager.setBackgroundImagePath(context, image.absolutePath)
                PreferenceManager.setWallpaperOnLockScreen(context, true)
                check(CommonUtil.setWallpaper(context))
                check(homeId() > 0)
                if (stage != "shared") {
                    check(CommonUtil.setLockScreenWallpaper(context))
                    check(lockId() > 0 && lockId() != homeId())
                }
                // Simulate the Android chooser outside Comfer's write path.
                if (stage.startsWith("external")) {
                    val other = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                    try {
                        other.eraseColor(0xff828282.toInt())
                        if (stage != "externalLock") {
                            val id = system.setBitmap(other, null, false, WallpaperManager.FLAG_SYSTEM)
                            check(id > 0 && homeId() == id)
                        }
                        if (stage != "externalHome") {
                            val id = system.setBitmap(other, null, false, WallpaperManager.FLAG_LOCK)
                            check(id > 0 && lockId() == id)
                        }
                    } finally { other.recycle() }
                }
                withTimeout(10_000) {
                    context.settingsDataStore.data.first {
                        it[stringPreferencesKey(PreferenceManager.APPLIED_WALLPAPER_IMAGE)] == image.absolutePath
                    }
                }
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putInt("homeId", homeId())
                    putInt("lockId", lockId())
                })
                if (stage == "same") {
                    account("a").signOut()
                    account("a").signIn("same@example.invalid", "000000")
                } else switchTo("b")
            }
            "second" -> {
                val scenario = args.getString("scenario")
                val home = args.getString("homeId")!!.toInt()
                val lock = args.getString("lockId")!!.toInt()
                if (scenario == "same") {
                    assertEquals("a", account("a").localOwner()?.first)
                    assertEquals(home, homeId())
                    assertEquals(lock, lockId())
                    return@runBlocking
                }
                assertEquals("b", account("b").localOwner()?.first)
                assertFalse(image.exists())
                assertNull(PreferenceManager.getBackgroundImagePath(context))
                if (scenario == "externalHome" || scenario == "externalBoth") {
                    // Android 37.1 reassigns the Home ID on clear(LOCK), even
                    // without a Home write. Verify the solid image itself.
                    if (android.os.Build.VERSION.SDK_INT >= 27)
                        assertEquals(0xff828282.toInt(), color(WallpaperManager.FLAG_SYSTEM))
                    if (scenario == "externalBoth" || android.os.Build.VERSION.SDK_INT < 27)
                        assertEquals(home, homeId())
                } else assertNotEquals("Previous Home still visible", home, homeId())
                if (scenario == "externalLock" || scenario == "externalBoth") {
                    assertEquals("Independent lock changed", lock, lockId())
                    if (android.os.Build.VERSION.SDK_INT >= 27)
                        assertEquals(0xff828282.toInt(), color(WallpaperManager.FLAG_LOCK))
                } else {
                    if (lock > 0) assertNotEquals("Previous lock image still visible", lock, lockId())
                    assertNotEquals("Previous Home migrated to lock", home, lockId())
                }
                if (scenario == "apply") switchTo("a")
            }
            "return" -> {
                assertEquals("a", account("a").localOwner()?.first)
                check(image.isFile)
                assertEquals(image.absolutePath, PreferenceManager.getBackgroundImagePath(context))
                assertEquals(image.absolutePath, PreferenceManager.getAppliedWallpaperImage(context))
                assertTrue(homeId() > 0)
                if (android.os.Build.VERSION.SDK_INT >= 27)
                    assertEquals(0xff343434.toInt(), color(WallpaperManager.FLAG_SYSTEM))
            }
            else -> error("Unknown wallpaper stage")
        }
    }

    @Test fun ownerHome() = runBlocking {
        check(context.packageName.endsWith(".privacyqa"))
        withTimeout(20_000) { StartupCoordinator.awaitReady() }
        when (InstrumentationRegistry.getArguments().getString("stage")) {
            "first" -> {
                customize("A")
                val original = account("a")
                original.signIn("same@example.invalid","000000")
                assertEquals("a",original.localOwner()?.first)
                assertHome("A")
                val slot = "comfer.enrollment.v1." + "1".repeat(64)
                BillingSessionFile(context,slot,slot).write(JSONObject().put("id","old").put("active",true))
                WorkspaceRemoval.block(context,slot,"old")
                assertTrue(WorkspaceRemoval.locked)
                switchTo("b")
            }
            "second" -> {
                assertEquals("b",account("b").localOwner()?.first)
                assertFalse(WorkspaceRemoval.locked)
                assertEquals("circular", PreferenceManager.getQuickAppsLayout(context))
                assertHome(null)
                customize("B")
                switchTo("a")
            }
            "return" -> {
                assertEquals("a",account("a").localOwner()?.first)
                assertTrue(WorkspaceRemoval.locked)
                assertHome("A")
                switchTo("b")
            }
            "again" -> {
                assertEquals("b",account("b").localOwner()?.first)
                assertFalse(WorkspaceRemoval.locked)
                assertHome("B")
                assertTrue(UnassignedLoss.record(context, "b".repeat(64), LauncherHomes.INITIAL))
            }
            "inactiveLoss" -> {
                assertTrue(UnassignedLoss.completed(context, "b".repeat(64)))
                assertHome("B")
                val previous = checkNotNull(LauncherHomes.inactiveHome(context, LauncherHomes.INITIAL))
                assertFalse(File(previous, "private/journal-media/owner-test").exists())
                assertFalse(File(previous, "private/tasks.db").exists())
            }
            "seed" -> {
                assertNull(account("a").localOwner())
                customize("A")
            }
            "liveFirst", "liveReturn" -> {
                assertNotNull(account("a").localOwner())
                assertFalse(AppInfoManager.getAppPackageNames(context, AppInfoManager.QUICK_APPS_LIST_NAME).isNullOrEmpty())
                assertEquals("linear", PreferenceManager.getQuickAppsLayout(context))
                assertHome("A")
            }
            "liveSecond" -> {
                assertNotNull(account("b").localOwner())
                assertFalse(AppInfoManager.getAppPackageNames(context, AppInfoManager.QUICK_APPS_LIST_NAME).isNullOrEmpty())
                assertEquals("circular", PreferenceManager.getQuickAppsLayout(context))
                assertHome(null)
                customize("B")
            }
            else -> error("Missing stage")
        }
    }
}

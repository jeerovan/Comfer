package com.jeerovan.comfer

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.AppListEntity
import com.jeerovan.comfer.data.ComferRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID

/** Run the two phases in separate processes. Only the peer and identity are synthetic. */
class LauncherLayoutRestartTest {
    @Test fun interruptedHome() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val phase = InstrumentationRegistry.getArguments().getString("layoutPhase")
        assumeTrue(app.packageName == "com.jeerovan.comfer.privacyqa" && BuildConfig.COMFER_LAYOUT_SYNC &&
            phase in listOf("interrupt", "resume", "committed"))
        StartupCoordinator.awaitReady()
        val marker = File(app.cacheDir, "activation-probe")
        val db = com.jeerovan.comfer.data.ComferDatabase.get(app)
        val afterReset = InstrumentationRegistry.getArguments().getString("layoutAfterReset") == "true"
        val oldSlot = "comfer.enrollment.v1." + "b".repeat(64)
        val oldDevice = "11111111-1111-4111-8111-111111111111"
        val retired = if (afterReset) "$oldSlot.layout.$oldDevice" else null
        val name = "quick_apps_layout"
        fun pref(key: String) = PreferenceManager.snapshotForBackup()[key]
        suspend fun pinned() = com.jeerovan.comfer.notifications.NotificationPreferences.withBackupAccess(app) {
            export().pinned
        }
        val packages = listOf("com.example.first", "com.example.second")
        val png = java.io.ByteArrayOutputStream().also {
            android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        if (phase == "committed") {
            check(marker.exists() && db.placementDao().current()?.scope == "fixture")
            assertEquals("linear", pref(name))
            assertNull(pref("top_bar_visible"))
            assertEquals(setOf(packages.last()), pinned())
            assertEquals(packages.takeLast(1), AppInfoManager.getAppPackageNames(app, "quick"))
            assertEquals(packages.take(1), AppInfoManager.getAppPackageNames(app, "primary"))
            assertTrue(PreferenceManager.getAutoWallpapers(app))
            WallpaperWorkCoordinator.runExclusive {
                com.jeerovan.comfer.utils.CommonUtil.refreshWallpaper(app)
            }
            assertArrayEquals(png, File(requireNotNull(pref("background_image"))).readBytes())
            assertEquals("local", pref("dummy_name"))
            return@runBlocking
        }
        if (phase == "interrupt") {
            check(!marker.exists())
            ComferRepository.saveAppLists(app, listOf(
                AppListEntity("all_apps", """["com.example.first","com.example.second"]"""),
                AppListEntity("quick", """["com.example.first"]"""),
                AppListEntity("primary", """["com.example.second"]""")
            ))
            PreferenceManager.replaceSnapshot(app, PreferenceManager.snapshotForBackup() +
                mapOf(name to "circular", "top_bar_visible" to "false", "dummy_name" to "local"))
        } else {
            check(marker.exists())
            check(!File(marker.readText()).exists())
        }
        if (retired != null && phase == "interrupt") {
            // The real receipt writer has separate coverage. Supply the result of
            // cold startup here so this case can interrupt activation itself.
            val digest = EnrollmentCrypto.hex(EnrollmentCrypto.tuple(oldSlot, oldDevice))
            val file = File(app.noBackupFilesDir, "reported-installations/$digest.done")
            file.parentFile!!.mkdirs()
            check(!file.exists())
            check(!UnassignedLoss.retiredPlacement(app, retired))
            file.writeText(LauncherHomes.active(app))
            check(!UnassignedLoss.retiredPlacement(app, retired))
            val reset = JSONObject().put("home", "unrelated").put("resetSlot", oldSlot)
            file.writeText(reset.toString())
            check(!UnassignedLoss.retiredPlacement(app, retired))
            file.writeText(reset.put("home", LauncherHomes.active(app)).toString())
            check(!UnassignedLoss.retiredPlacement(app, retired + "2"))
            LauncherPlacementStore.activate(app, retired, UUID.randomUUID().toString(),
                LauncherAppPlacement.capture(ComferRepository.snapshot(app)))
        }
        check(db.placementDao().current()?.scope == retired)
        if (retired != null) check(UnassignedLoss.retiredPlacement(app, retired))
        assertEquals("circular", pref(name))
        assertEquals("false", pref("top_bar_visible"))
        assertEquals("local", pref("dummy_name"))
        assertTrue(pinned().isEmpty())
        assertEquals(packages.take(1), AppInfoManager.getAppPackageNames(app, "quick"))
        val room = ComferRepository.snapshot(app)
        val device = UUID.randomUUID().toString()
        val scope = EnrollmentScope("owner", UUID.randomUUID().toString(), UUID.randomUUID().toString(), null)
        val layout = LauncherLayout.capture(room, mapOf(name to "linear", "auto_wallpaper" to "true"), "", device)
        val home = layout.copy(apps = layout.apps.copy(quick = packages.takeLast(1), primary = packages.take(1)),
            notifications = layout.notifications.copy(pinned = setOf(packages.last())),
            wallpaper = LauncherWallpaper.seal(scope, png) { _, _ -> })
        val staged = LauncherLayoutExchange.Staged(UUID.randomUUID().toString(), home, false)
        LauncherLayoutActivation.install(app, "fixture", staged, png, retired) {
            if (phase == "interrupt" && pref(name) == "linear") {
                val asset = File(requireNotNull(pref("background_image")))
                check(asset.isFile)
                marker.writeText(asset.absolutePath)
                android.os.Process.killProcess(android.os.Process.myPid())
                error("process survived")
            }
        }
        check(phase == "resume")
    }

    @Test fun signedFirstHome() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val phase = InstrumentationRegistry.getArguments().getString("layoutPhase")
        assumeTrue(app.packageName == "com.jeerovan.comfer.privacyqa" && phase in listOf("seed", "retry", "quick", "quickRetry", "adopt"))
        StartupCoordinator.awaitReady()
        val folder = File(app.cacheDir, "layout-peer")
        check(folder.isDirectory || folder.mkdir())
        val context = object : android.content.ContextWrapper(app) {
            override fun getNoBackupFilesDir() = folder
        }
        val remote = File(folder, "fixture")
        val state = if (phase == "seed" || phase == "quick" || phase == "adopt") {
            check(!remote.exists())
            JSONObject().put("accountId", UUID.randomUUID().toString()).put("generation", UUID.randomUUID().toString())
        } else JSONObject(remote.readText())
        val owner = "fixture-" + state.getString("accountId")
        val session = object : BillingRecordStore {
            override fun read() = JSONObject().put("owner", owner).put("credential", "fixture")
            override fun write(value: JSONObject) = Unit
            override fun clear() = Unit
        }
        val http: BillingHttp = { url, body, _, headers ->
            val reply = JSONObject().put("version", 1)
            when {
                url.endsWith("/get-session") -> reply.put("user", JSONObject().put("id", owner).put("emailVerified", true))
                    .put("session", JSONObject().put("userId", owner).put("expiresAt", Instant.now().plusSeconds(300).toString()))
                url.endsWith("/token") -> {
                    val claims = JSONObject().put("sub", owner).put("exp", Instant.now().epochSecond + 300)
                    val part = Base64.encodeToString(claims.toString().toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
                    reply.put("token", "fixture.$part.fixture")
                }
                url.endsWith("/prepare") -> reply.put("accountId", state.get("accountId"))
                    .put("generation", state.get("generation")).put("root", JSONObject.NULL)
                url.endsWith("/root") || url.endsWith("/enrollment/devices") -> {
                    val device = body!!.getJSONObject("device")
                    assertTrue(headers.containsKey("x-comfer-ownership"))
                    assertEquals(device.getString("id"), headers["x-comfer-device"])
                    if (url.endsWith("/root")) state.put("device", device.get("id"))
                    else {
                        assertEquals(state.get("device"), device.get("id"))
                        assertEquals("android", device.getJSONObject("profile").getString("platform"))
                        assertTrue(device.getBoolean("launcherLayout"))
                        state.put("allowed", true)
                    }
                    reply.put("accountId", state.get("accountId")).put("generation", state.get("generation"))
                        .put("deviceId", state.get("device"))
                }
                url.endsWith("/sync/layout") -> {
                    assertEquals(state.get("device"), headers["x-comfer-device"])
                    assertTrue(headers.containsKey("x-comfer-signature"))
                    if (!state.optBoolean("allowed")) throw BillingResponse(403, "layout_access_denied")
                    assertEquals(state.get("generation"), body!!.get("generation"))
                    if (phase == "adopt") {
                        check(!body.has("operationId") && body.isNull("revision"))
                        reply.put("revision", state.get("head")).put("manifest", state.get("box"))
                    } else if (phase == "quick" || phase == "quickRetry") {
                        when {
                            !body.has("operationId") -> {
                                check(!state.has("first"))
                                reply.put("revision", JSONObject.NULL).put("manifest", JSONObject.NULL)
                            }
                            body.isNull("revision") -> {
                                check(!state.has("first"))
                                state.put("first", body.get("operationId"))
                                reply.put("accepted", state.get("first")).put("revision", state.get("first"))
                            }
                            else -> {
                                assertEquals(state.get("first"), body.get("revision"))
                                val digest = EnrollmentCrypto.hex(body.toString().toByteArray())
                                if (phase == "quick") {
                                    assertFalse(body.toString().contains(MISSING))
                                    remote.writeText(state.put("digest", digest).toString())
                                    throw IOException("lost Quick acknowledgement")
                                }
                                assertEquals(state.get("digest"), digest)
                                state.put("last", body.get("operationId"))
                                reply.put("accepted", state.get("last")).put("revision", state.get("last"))
                            }
                        }
                    } else if (!body.has("operationId")) {
                        assertTrue(body.isNull("revision"))
                        check(phase == "seed")
                        reply.put("revision", JSONObject.NULL).put("manifest", JSONObject.NULL)
                    } else {
                        val digest = EnrollmentCrypto.hex(body.toString().toByteArray())
                        if (phase == "seed") {
                            check(!body.toString().contains("layout.fixture"))
                            remote.writeText(state.put("digest", digest).toString())
                            throw IOException("dropped acknowledgement")
                        }
                        assertEquals(state.get("digest"), digest)
                        reply.put("accepted", body.get("operationId")).put("revision", body.get("operationId"))
                    }
                }
                else -> error("Unexpected request")
            }
        }
        val account = PlayBillingAccount(session, http)
        val enrollment = LauncherEnrollment(context, account)
        if (phase == "adopt") {
            val (scope, step) = enrollment.prepare()
            assertEquals(EnrollmentStep.New, step)
            enrollment.acknowledge(scope, enrollment.newWords(scope))
            enrollment.registerReviewed(scope)
            // A validated network arrived before the first inventory scan.
            enrollment.syncActivatedPlacement()
            check(!state.has("allowed"))
            ComferRepository.saveAppLists(app, listOf(
                AppListEntity("all_apps", """["com.example.first","com.example.second"]"""),
                AppListEntity("quick", """["com.example.first"]"""),
                AppListEntity("primary", """["com.example.second"]""")
            ))
            val local = LauncherLayout.capture(ComferRepository.snapshot(app), mapOf("clock_size" to "123"), "", "first")
            val home = local.copy(apps = local.apps.copy(quick = local.apps.primary, primary = local.apps.quick))
            val slot = "comfer.enrollment.v1." + EnrollmentCrypto.hex(EnrollmentCrypto.tuple(
                account.origin, account.issuer, owner, scope.account, scope.generation))
            val master = EnrollmentCrypto.decode(requireNotNull(BillingSessionFile(context, slot, slot).read()).getString("master"), 32)
            val revision = UUID.randomUUID().toString()
            try {
                state.put("head", revision).put("box", EnrollmentCrypto.sealLayout(scope, revision, home, master))
            } finally { master.fill(0) }
            enrollment.syncActivatedPlacement()
            assertEquals(revision, com.jeerovan.comfer.data.ComferDatabase.get(app).placementDao().current()?.revision)
            assertEquals("123", PreferenceManager.snapshotForBackup()["clock_size"])
            assertEquals(home.apps.quick, AppInfoManager.getAppPackageNames(app, "quick"))
            assertEquals(home.apps.primary, AppInfoManager.getAppPackageNames(app, "primary"))
            assertTrue(state.getBoolean("allowed"))
            return@runBlocking
        }
        if (phase == "quick" || phase == "quickRetry") {
            quickTransfer(app, enrollment, phase, state)
        } else if (phase == "seed") {
            val (scope, step) = enrollment.prepare()
            assertEquals(EnrollmentStep.New, step)
            enrollment.acknowledge(scope, enrollment.newWords(scope))
            enrollment.registerReviewed(scope)
            ComferRepository.saveAppLists(app, listOf(
                AppListEntity("all_apps", """["layout.fixture"]"""), AppListEntity("quick", "[]"),
                AppListEntity("primary", """["layout.fixture"]""")
            ))
            try {
                enrollment.stageLauncherLayout()
                fail("expected lost response")
            } catch (e: IOException) { assertEquals("dropped acknowledgement", e.message) }
            check(remote.exists())
        } else {
            ComferRepository.saveAppList(app, "primary", "[]")
            val result = enrollment.stageLauncherLayout()
            assertTrue(result.seeded)
            assertEquals(listOf("layout.fixture"), result.home.apps.primary)
            assertTrue(result.home.apps.quick.isEmpty())
            assertEquals("[]", ComferRepository.snapshot(app).appLists.single { it.id == "primary" }.packagesJson)
        }
    }

    private companion object { const val MISSING = "com.example.comfer.absent" }

    private suspend fun quickTransfer(app: android.content.Context, enrollment: LauncherEnrollment,
                                      phase: String, state: JSONObject) {
        val db = com.jeerovan.comfer.data.ComferDatabase.get(app)
        if (phase == "quick") {
            check(db.placementDao().current() == null)
            val local = LauncherAppPlacement.capture(ComferRepository.snapshot(app))
            check(local.quick.size == 8 && local.primary.size > 1 && MISSING !in local.inventory)
            val source = local.copy(inventory = local.inventory + MISSING,
                quick = local.quick.take(2) + MISSING + local.quick.drop(3),
                primary = local.primary + local.quick[2])
            // Seed the first phone's full inventory, then let the real package
            // scan project that baseline onto this phone's seven visible slots.
            ComferRepository.saveAppLists(app, source.project(source.inventory).appLists)
            val (scope, step) = enrollment.prepare()
            assertEquals(EnrollmentStep.New, step)
            enrollment.acknowledge(scope, enrollment.newWords(scope))
            enrollment.registerReviewed(scope)
            assertEquals(source, enrollment.stageLauncherLayout().home.apps)
            val store = androidx.lifecycle.ViewModelStore()
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            lateinit var model: AppInfoViewModel
            try {
                instrumentation.runOnMainSync {
                    model = androidx.lifecycle.ViewModelProvider(store,
                        androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.getInstance(app.applicationContext as ComferApp)
                    )[AppInfoViewModel::class.java]
                }
                kotlinx.coroutines.withTimeout(30000) {
                    while (model.uiState.value.quickApps.size != 7 || model.uiState.value.primaryApps.size < 2 ||
                        PerformanceTrace.appRefreshStats().active != 0) kotlinx.coroutines.delay(100)
                }
                val target = model.uiState.value.primaryApps.first().packageName
                state.put("target", target)
                check(db.placementDao().current()?.edit == null)
                assertEquals(AppMoveResult.MOVED, model.performMoveAppsToList("primary", "quick", setOf(target)))
                val row = requireNotNull(db.placementDao().current())
                check(row.edit != null)
                assertEquals(null, LauncherPlacementStore.pending(app, "foreign"))
                assertEquals(8, row.placement().quick.size)
                assertEquals(target, row.placement().quick.first())
                assertEquals(MISSING, row.placement().primary.first())
                assertFalse(MISSING in AppInfoManager.getAppPackageNames(app, "primary").orEmpty())
                assertEquals(AppMoveResult.QUICK_FULL, model.performMoveAppsToList("primary", "quick",
                    setOf(model.uiState.value.primaryApps.first().packageName)))
                assertEquals(row, db.placementDao().current())
                try {
                    enrollment.syncActivatedPlacement()
                    fail("expected lost Quick acknowledgement")
                } catch (e: IOException) { assertEquals("lost Quick acknowledgement", e.message) }
                assertEquals(row, db.placementDao().current())
            } finally { instrumentation.runOnMainSync { store.clear() } }
        } else {
            val pending = requireNotNull(db.placementDao().current())
            check(pending.edit != null)
            enrollment.syncActivatedPlacement()
            val accepted = requireNotNull(db.placementDao().current())
            assertEquals(null, accepted.edit)
            assertEquals(state.get("last"), accepted.revision)
            val apps = accepted.placement()
            assertEquals(state.get("target"), apps.quick.first())
            assertEquals(8, apps.quick.size)
            assertEquals(MISSING, apps.primary.first())
            // A newly available package resolves from the same saved order.
            LauncherPlacementStore.refresh(app, apps.inventory.toSet())
            assertEquals(apps.quick, AppInfoManager.getAppPackageNames(app, "quick"))
            assertEquals(apps.primary, AppInfoManager.getAppPackageNames(app, "primary"))
            assertEquals(accepted, db.placementDao().current())
        }
    }

    @Test fun wallpaperTransferUsesPrivateSourceAndEncryptedCache() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(app.packageName == "com.jeerovan.comfer.privacyqa")
        val root = File(app.cacheDir, "image-" + UUID.randomUUID()).apply { mkdirs() }
        val context = object : android.content.ContextWrapper(app) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(root, "private").apply { mkdirs() }
        }
        val scope = EnrollmentScope("synthetic", UUID.randomUUID().toString(), UUID.randomUUID().toString(), null)
        val source = File(context.filesDir, "local-fixture.image")
        val bitmap = android.graphics.Bitmap.createBitmap(32, 24, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            source.outputStream().use { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        val original = source.readBytes()
        val prefs = mapOf("background_image" to source.absolutePath)
        var remote = byteArrayOf()
        var uploads = 0
        var downloads = 0
        var descriptor: JSONObject? = null
        val slots = listOf("layout-test-" + UUID.randomUUID(), "layout-test-" + UUID.randomUUID())
        fun transfers(slot: String) = LauncherNotePayloads(context, slot, scope, {}, { path, request ->
            when (path) {
                "objects/leases" -> {
                    if (request.getString("direction") == "upload") {
                        assertEquals("launcher-wallpaper", request.getString("purpose"))
                        descriptor = JSONObject(request.toString())
                    }
                    JSONObject(requireNotNull(descriptor).toString())
                        .put("direction", request.get("direction")).put("leaseId", request.get("leaseId"))
                        .put("state", if (remote.isEmpty()) "staging" else "finalized")
                        .put("uploadedParts", org.json.JSONArray()).put("partBytes", 5242880).put("partCount", 1)
                }
                "objects/finalize" -> {
                    assertEquals(EnrollmentCrypto.hex(remote), requireNotNull(descriptor).getString("ciphertextSha256"))
                    JSONObject(requireNotNull(descriptor).toString()).put("finalized", true)
                }
                else -> error("Unexpected route")
            }
        }, { _, _, _ -> downloads++; remote.copyOf() }, { lease, number, content ->
            uploads++
            remote = content.copyOf()
            JSONObject().put("uploaded", true).put("leaseId", lease).put("partNumber", number)
                .put("ciphertextPartSha256", EnrollmentCrypto.hex(content))
        }, "launcher-wallpaper")
        try {
            val writer = transfers(slots.first())
            val ref = requireNotNull(LauncherWallpaper.capture(context, scope, prefs, writer))
            assertTrue(source.delete())
            assertThrows(Exception::class.java) { LauncherWallpaper.capture(context, scope, prefs, writer) }
            val outside = File(root, "local-other.image").also { it.writeBytes(original) }
            assertThrows(Exception::class.java) {
                LauncherWallpaper.capture(context, scope, mapOf("background_image" to outside.path), writer)
            }
            writer.upload(ref.descriptor())
            transfers(slots.first()).upload(ref.descriptor())
            assertEquals(1, uploads)
            assertFalse(remote.contentEquals(original))
            writer.acknowledged(ref.descriptor(), false)
            repeat(2) {
                val receiver = transfers(slots.last())
                assertArrayEquals(original, ref.readVerified(scope, receiver))
            }
            assertEquals(1, downloads)
            assertTrue(context.noBackupFilesDir.listFiles()!!.none { it.readBytes().contentEquals(original) })
        } finally {
            root.deleteRecursively()
            val keys = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            slots.forEach { if (keys.containsAlias(it)) keys.deleteEntry(it) }
        }
    }
}

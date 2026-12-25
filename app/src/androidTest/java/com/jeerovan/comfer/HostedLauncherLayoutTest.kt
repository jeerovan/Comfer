package com.jeerovan.comfer

import android.graphics.Bitmap
import android.net.LocalServerSocket
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.AppFolderEntity
import com.jeerovan.comfer.data.AppListEntity
import com.jeerovan.comfer.data.ComferDatabase
import com.jeerovan.comfer.data.ComferRepository
import com.jeerovan.comfer.journals.JournalDatabase
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/** Synthetic account only. Leave automatic sync to the real Application.
 * The host never sends credentials as instrumentation arguments. */
class HostedLauncherLayoutTest {
    private val slot = "widgets_center"
    private val fixture = PersistableBoundWidget(
        0, "com.jeerovan.comfer.privacyqa", "com.jeerovan.comfer.RestoreFixtureProvider",
        0, 0, 3, 3, pending = true
    )

    // Prepare the source only. Android must bind and configure it via the real Home UI.
    @Test fun prepareWidget() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("homeWidget") == "prepare")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(app.packageName == fixture.providerPackage && BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        check(PlayBillingAccount(app).localOwner() == null)
        check(ComferDatabase.get(app).placementDao().current() == null)
        check(ComferRepository.snapshot(app).widgetPlacements.isEmpty())
        PreferenceManager.replaceSnapshot(app, PreferenceManager.snapshotForBackup() + ("custom_widgets" to "true"))
        check(PreferenceManager.getBoolean(app, "custom_widgets", false))
    }

    private suspend fun checkWidget(app: android.content.Context, bound: Boolean) {
        check(PreferenceManager.getBoolean(app, "custom_widgets", false))
        val page = ComferRepository.snapshot(app).widgetPlacements.single()
        check(page.slot == slot)
        val row = Json.decodeFromString<List<PersistableBoundWidget>>(page.widgetsJson).single()
        check(row.copy(widgetId = 0, portableId = null, pending = true) == fixture)
        val target = InstrumentationRegistry.getArguments().getString("homePhase") in listOf("target", "resume")
        if (target) check(row.portableId?.matches(Regex("[0-9a-f]{64}")) == true)
        val host = (app as ComferApp).widgetHostManager
        check(android.os.Build.VERSION.SDK_INT >= 26)
        if (bound) {
            check(!row.pending && row.widgetId > 0)
            check(host.mainHost.appWidgetIds.toList() == listOf(row.widgetId))
            check(host.appWidgetManager.getAppWidgetInfo(row.widgetId)?.provider ==
                android.content.ComponentName(fixture.providerPackage, fixture.providerClass))
        } else {
            check(row.pending && row.widgetId == 0 && host.mainHost.appWidgetIds.isEmpty())
        }
    }

    @Test fun widgetPreflight() = runBlocking<Unit> {
        val mode = InstrumentationRegistry.getArguments().getString("homeWidget")
        assumeTrue(mode in listOf("sourceReady", "targetReady", "release"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ComferApp
        check(app.packageName == fixture.providerPackage && BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        check(PlayBillingAccount(app).localOwner() == null)
        check(ComferDatabase.get(app).placementDao().current() == null)
        if (mode == "release") {
            // Clearing app data on Android 10 may leave QA IDs in the system host.
            check(ComferRepository.snapshot(app).widgetPlacements.isEmpty())
            check(android.os.Build.VERSION.SDK_INT >= 26)
            val host = app.widgetHostManager
            val component = android.content.ComponentName(fixture.providerPackage, fixture.providerClass)
            host.mainHost.appWidgetIds.forEach { id ->
                check(host.appWidgetManager.getAppWidgetInfo(id)?.provider == component)
                host.mainHost.deleteAppWidgetId(id)
            }
            check(host.mainHost.appWidgetIds.isEmpty())
        } else {
            check("com.android.settings" in requireNotNull(AppInfoManager.getAppPackageNames(app, "all_apps")))
            if (mode == "sourceReady") checkWidget(app, true)
            else check(ComferRepository.snapshot(app).widgetPlacements.isEmpty())
        }
    }

    @Test fun systemWallpaper() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("homeWidget") == "system")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(app.packageName == fixture.providerPackage && BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        check(android.os.Build.VERSION.SDK_INT >= 27)
        check(com.jeerovan.comfer.utils.CommonUtil.isDefaultLauncher(app))
        val image = requireNotNull(PreferenceManager.getBackgroundImagePath(app))
        check(PreferenceManager.getAppliedWallpaperImage(app) == image)
        val manager = android.app.WallpaperManager.getInstance(app)
        val flag = android.app.WallpaperManager.FLAG_SYSTEM
        check(manager.getWallpaperId(flag) > 0)
        val color = requireNotNull(manager.getWallpaperColors(flag)).primaryColor.toArgb()
        check(listOf(android.graphics.Color.red(color), android.graphics.Color.green(color),
            android.graphics.Color.blue(color)).all { it in 96..106 })
    }

    /** Seed only the elapsed interval. A separate normal startup must schedule the worker. */
    @Test fun elapsedFolderInterval() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(app.packageName == "com.jeerovan.comfer.privacyqa" && BuildConfig.COMFER_LAYOUT_SYNC &&
            InstrumentationRegistry.getArguments().getString("homePhase") == "elapsedFolder")
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        check(PreferenceManager.getAutoWallpapers(app))
        check(PreferenceManager.getWallpaperFrequency(app) == "Hourly")
        check(PreferenceManager.getWallpaperDirectory(app) != null)
        check(LauncherWallpaper.selection(app) == null)
        val previous = requireNotNull(PreferenceManager.getBackgroundImagePath(app))
        val due = System.currentTimeMillis() - java.util.concurrent.TimeUnit.MINUTES.toMillis(61)
        PreferenceManager.setLong(app, PreferenceManager.WALLPAPER_LAST_SUCCESS, due)
        withTimeout(15000) {
            while (preferencesToSnapshot(app.settingsDataStore.data.first())["wallpaper_last_success"] !=
                due.toString()) delay(100)
        }
        check(PreferenceManager.getBackgroundImagePath(app) == previous)
    }

    @Test fun ongoingHome() = runBlocking<Unit> {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val action = InstrumentationRegistry.getArguments().getString("homePhase")
        assumeTrue(action in listOf("resetClock", "offlineClock", "moveFolder", "merged", "wallpaper", "receivedImage"))
        val app = instrument.targetContext.applicationContext as ComferApp
        check(BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC && app.packageName == fixture.providerPackage)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val dao = ComferDatabase.get(app).placementDao()
        val before = requireNotNull(dao.current())
        check(ComferRepository.getFolder(app, "folder_homeqa")?.title == "Home QA")
        val network = app.getSystemService(android.net.ConnectivityManager::class.java)
        val store = androidx.lifecycle.ViewModelStore()
        val models = androidx.lifecycle.ViewModelProvider(store,
            androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.getInstance(app))
        suspend fun clock() = preferencesToSnapshot(app.settingsDataStore.data.first())["clock_size"]
        try {
            when (action) {
                "resetClock", "offlineClock" -> {
                    val reset = action == "resetClock"
                    check(network.activeNetwork == null)
                    check(clock() == if (reset) "147" else "119")
                    val desired = if (reset) 119 else 147
                    lateinit var settings: SettingsViewModel
                    instrument.runOnMainSync {
                        settings = models[SettingsViewModel::class.java]
                        settings.setClockSize(desired)
                    }
                    withTimeout(15000) { while (clock() != desired.toString()) delay(100) }
                    check(network.activeNetwork == null)
                    check(dao.current() == before)
                    return@runBlocking
                }
                "moveFolder" -> {
                    check(before.placement().primary == listOf("folder_homeqa"))
                    lateinit var model: AppInfoViewModel
                    instrument.runOnMainSync { model = models[AppInfoViewModel::class.java] }
                    withTimeout(30000) {
                        while (model.uiState.value.primaryApps.none { it.packageName == "folder_homeqa" } ||
                            PerformanceTrace.appRefreshStats().active != 0) delay(100)
                    }
                    check(model.performMoveAppsToList("primary", "quick", setOf("folder_homeqa")) == AppMoveResult.MOVED)
                    withTimeout(90000) {
                        while (dao.current()?.edit != null || dao.current()?.revision == before.revision) delay(200)
                    }
                    check(clock() == "119")
                }
                "wallpaper" -> {
                    // Private files stand in for two directory selections. Use the same
                    // selection boundary as MainViewModel. Never mark the rotation manual.
                    check(network.activeNetwork == null)
                    WallpaperWorkCoordinator.runExclusive {
                        for (color in listOf(0xff393939.toInt(), 0xff878787.toInt())) {
                            val source = File(app.filesDir, "local-" + UUID.randomUUID() + ".image")
                            val image = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                            image.eraseColor(color)
                            source.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                            image.recycle()
                            PreferenceManager.setBackgroundImagePath(app, source.absolutePath)
                            if (color == 0xff393939.toInt()) LauncherWallpaper.rememberSelection(app)
                        }
                    }
                    withTimeout(15000) {
                        while (preferencesToSnapshot(app.settingsDataStore.data.first())["background_image"] !=
                            PreferenceManager.snapshotForBackup()["background_image"]) delay(100)
                    }
                    check(LauncherWallpaper.selection(app) != null)
                    return@runBlocking
                }
                else -> withTimeout(90000) {
                    while (dao.current()?.placement()?.quick != listOf("folder_homeqa") || clock() != "147") delay(200)
                }
            }
            check(dao.current()?.edit == null)
            check(AppInfoManager.getAppPackageNames(app, "quick") == listOf("folder_homeqa"))
            checkWidget(app, true)
            val expected = if (action == "receivedImage") 0xff393939.toInt() else 0xff656565.toInt()
            val image = android.graphics.BitmapFactory.decodeFile(requireNotNull(
                PreferenceManager.snapshotForBackup()["background_image"]))
            check(image.getPixel(10, 10) == expected)
            image.recycle()
        } finally { instrument.runOnMainSync { store.clear() } }
    }

    @Test fun heldUpload() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("homePhase") == "held" &&
            app.packageName == "com.jeerovan.comfer.privacyqa" && BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val account = PlayBillingAccount(app)
        val service = LauncherEnrollment(app, account)
        val error = runCatching { service.syncActivatedPlacement() }.exceptionOrNull()
        check(error is BillingResponse && error.status == 403 && error.reason == "media_not_enabled")
        check(ComferDatabase.get(app).placementDao().current() == null)
    }

    // All packages except the regular launcher are present on both QA phones.
    private val commonQuick = listOf(
        "com.android.chrome", "com.android.vending", "com.google.android.apps.docs",
        "com.google.android.apps.maps", "com.google.android.gm",
        "com.google.android.googlequicksearchbox", "com.google.android.youtube",
    )
    private val missingApp = "com.jeerovan.comfer"
    private val fullQuick = commonQuick.toMutableList().apply { add(2, missingApp) }

    @Test fun quickCapacity() = runBlocking<Unit> {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val phase = InstrumentationRegistry.getArguments().getString("homePhase")
        assumeTrue(phase in listOf("fill", "displaced", "returned"))
        val app = instrument.targetContext.applicationContext as ComferApp
        check(app.packageName == fixture.providerPackage && BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val dao = ComferDatabase.get(app).placementDao()
        val before = requireNotNull(dao.current())
        val expected = listOf("folder_homeqa") + commonQuick
        val store = androidx.lifecycle.ViewModelStore()
        try {
            lateinit var model: AppInfoViewModel
            instrument.runOnMainSync {
                model = androidx.lifecycle.ViewModelProvider(store,
                    androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.getInstance(app)
                )[AppInfoViewModel::class.java]
            }
            if (phase == "fill") {
                check(before.placement().quick == fullQuick && before.edit == null)
                withTimeout(30000) {
                    while (model.uiState.value.quickApps.map { it.packageName } != commonQuick ||
                        model.uiState.value.primaryApps.none { it.packageName == "folder_homeqa" } ||
                        PerformanceTrace.appRefreshStats().active != 0) delay(150)
                }
                check(model.performMoveAppsToList("primary", "quick", setOf("folder_homeqa")) == AppMoveResult.MOVED)
                withTimeout(90000) {
                    while (dao.current()?.edit != null || dao.current()?.revision == before.revision) delay(250)
                }
            }
            val cloud = requireNotNull(dao.current())
            check(cloud.edit == null && cloud.placement().quick == expected)
            check(cloud.placement().primary.first() == missingApp)
            withTimeout(30000) {
                while (model.uiState.value.quickApps.map { it.packageName } != expected ||
                    (phase != "fill" && model.uiState.value.primaryApps.firstOrNull()?.packageName != missingApp) ||
                    PerformanceTrace.appRefreshStats().active != 0) delay(150)
            }
            check(model.uiState.value.primaryApps.count { it.packageName == missingApp } ==
                if (phase == "fill") 0 else 1)
            check(ComferRepository.getFolder(app, "folder_homeqa")?.title == "Home QA")
            check(PreferenceManager.snapshotForBackup()["clock_size"] == "119")
            check(dao.current() == cloud)
        } finally { instrument.runOnMainSync { store.clear() } }
    }

    /** The source is an upgraded v64 installation. No target-side fixture writes. */
    private suspend fun verifyLegacyRestore(app: android.content.Context) {
        val placement = requireNotNull(ComferDatabase.get(app).placementDao().current())
        val source = placement.placement()
        check(placement.edit == null)
        check(source.quick == listOf("com.android.camera2", "com.google.android.apps.messaging",
            "com.google.android.apps.photos", "com.google.android.dialer", "com.google.android.gm",
            "com.google.android.youtube", "com.android.chrome"))
        val inventory = requireNotNull(AppInfoManager.getAppPackageNames(app, "all_apps"))
        check(AppInfoManager.getAppPackageNames(app, "quick") == source.quick.filter { it in inventory })
        val folder = source.folders.single()
        check(source.primary.first() == folder.id && folder.title == "Legacy64")
        check(folder.members == listOf("com.google.android.apps.maps", "com.android.settings"))
        val snapshot = ComferRepository.snapshot(app)
        val restored = snapshot.folders.single()
        check(restored.id == folder.id && restored.title == folder.title)
        check(Json.decodeFromString<List<String>>(restored.packagesJson) == folder.members)
        check(PreferenceManager.getQuickAppsLayout(app) == "linear")
        check(File(requireNotNull(PreferenceManager.getBackgroundImagePath(app))).length() > 0)
        check(PreferenceManager.getBoolean(app, "custom_widgets", false))
        val page = snapshot.widgetPlacements.single()
        val widget = Json.decodeFromString<List<PersistableBoundWidget>>(page.widgetsJson).single()
        check(page.slot == "widgets_center" && widget.providerPackage == "com.android.chrome")
        check(widget.providerClass.endsWith("QuickActionSearchWidgetProviderDino"))
        check(widget.gridX == 0 && widget.gridY == 0 && widget.spanX == 3 && widget.spanY == 3)
        check(widget.pending && widget.widgetId <= 0 && widget.portableId?.length == 64)
    }

    // Opt in only for a disposable pair. Bind the operator's one-shot
    // confirmation to the verified account, reporting grant and other grant.
    @Test fun reportSourceLost() = runBlocking<Unit> {
        val confirmation = InstrumentationRegistry.getArguments().getString("homeLossPair")
        assumeTrue(confirmation != null)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC && android.os.Build.HARDWARE.startsWith("ranchu"))
        check(app.packageName == fixture.providerPackage &&
            PlayBillingAccount.serviceOrigin == "https://comfer-beta.tojeevansingh.workers.dev")
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val client = LauncherEnrollment(app, PlayBillingAccount(app))
        val (scope, step) = client.prepare()
        check(step == EnrollmentStep.Linked && scope.canReport)
        val devices = client.devices(scope)
        val here = devices.single { it.current }.id
        val source = devices.single { !it.current }.id
        val pair = "home-loss:${scope.account}:$here:$source"
        check(confirmation == EnrollmentCrypto.hex(pair.toByteArray()))
        client.removeDevice(scope, source, lost = true)
        check(scope.reported == source)
    }

    @Test fun enrollment() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val phase = InstrumentationRegistry.getArguments().getString("homePhase")
        val owner = InstrumentationRegistry.getArguments().getString("homeOwner")
        val switching = phase == "switch" && owner in setOf("A", "B")
        val adopting = phase == "adopt" && owner == "B"
        // A Flutter workspace has a root and a Journal but has never published Home.
        val flutterFirst = phase == "flutterFirst"
        val flutterRevision = when (phase) {
            "flutterFirst", "flutterRead" -> 1L
            "flutterReturn" -> 2L
            else -> null
        }
        val autoRestore = InstrumentationRegistry.getArguments().getString("homeAuto") == "true"
        val legacy = phase == "legacyReceiver"
        assumeTrue(legacy || phase == "legacyRead" || switching || adopting || flutterRevision != null ||
            phase in listOf("source", "target", "verify", "resume", "reported"))
        check(app.packageName == "com.jeerovan.comfer.privacyqa" && BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val account = PlayBillingAccount(app)
        val enrollment = LauncherEnrollment(app, account)
        val db = ComferDatabase.get(app)
        val source = phase == "source" || flutterFirst
        val capacity = InstrumentationRegistry.getArguments().getString("quickCapacity") == "true"
        val widget = InstrumentationRegistry.getArguments().getString("homeWidget")
        if (widget != null) {
            check(widget in listOf("pending", "bound"))
            if (source) checkWidget(app, true)
            if (phase == "target") check(ComferRepository.snapshot(app).widgetPlacements.isEmpty())
        }
        val expectedClock = if (owner == "B") "141" else "119"
        val folder = if (owner == "B") "folder_peerqa" else "folder_homeqa"
        val title = if (owner == "B") "Peer QA" else "Home QA"
        val gray = if (owner == "B") 172 else 101
        val color = android.graphics.Color.rgb(gray, gray, gray)
        val primary = "primary"
        val quick = "quick"
        val setting = "com.android.settings"
        val key = "clock_size"
        if (source || phase == "target") {
            check(account.localOwner() == null && db.placementDao().current() == null)
            val apps = requireNotNull(AppInfoManager.getAppPackageNames(app, "all_apps"))
            check(setting in apps)
            if (capacity) {
                check(apps.containsAll(commonQuick)) { "Common inventory" }
                check((missingApp in apps) == source) { "Missing inventory" }
            }
            val before = PreferenceManager.snapshotForBackup().toMutableMap()
            before[key] = if (source) expectedClock else "75"
            before["dummy_name"] = if (source) "first" else "second"
            before["auto_wallpaper"] = (source && autoRestore).toString()
            if (source && autoRestore) {
                before["wallpaper_last_success"] = System.currentTimeMillis().toString()
                before.remove("wallpaper_last_period")
            }
            if (source) {
                val file = File(app.filesDir, "local-homeqa.image")
                file.outputStream().use { stream ->
                    val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(color)
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
                    bitmap.recycle()
                }
                before["background_image"] = file.absolutePath
                ComferRepository.saveFolders(app, listOf(AppFolderEntity(folder, title,"[\"$setting\"]")))
            }
            PreferenceManager.replaceSnapshot(app, before)
            ComferRepository.saveAppLists(app, listOf(
                AppListEntity(quick, if (source && capacity) Json.encodeToString(fullQuick) else if (source) "[]" else "[\"$setting\"]"),
                AppListEntity(primary, if (source) "[\"$folder\"]" else "[]")))
        }
        if (legacy) {
            check(account.localOwner() == null && db.placementDao().current() == null)
            check(ComferRepository.snapshot(app).widgetPlacements.isEmpty())
            check("com.android.settings" in requireNotNull(AppInfoManager.getAppPackageNames(app, "all_apps")))
        }
        if (legacy || source || phase == "target" || adopting || switching) {
            if (switching) {
                check(account.localOwner() != null && enrollment.creationScope() != null)
                account.signOut()
                check(account.localOwner() == null)
            } else if (adopting) {
                check(account.localOwner() != null && enrollment.creationScope() == null)
                check(db.placementDao().current() == null)
                check(setting in requireNotNull(AppInfoManager.getAppPackageNames(app, "all_apps")))
            }
            val socketName = "comfer-qa-" + UUID.randomUUID()
            val marker = File(app.cacheDir, "home-bridge")
            LocalServerSocket(socketName).use { server ->
                try {
                    marker.writeText(socketName)
                    server.accept().use { peer ->
                        check(peer.peerCredentials.uid == 2000)
                        peer.soTimeout = 150000
                        val input = peer.inputStream.bufferedReader()
                        val output = peer.outputStream.bufferedWriter()
                        fun ask(command: String): String {
                            output.write(command)
                            output.newLine()
                            output.flush()
                            return requireNotNull(input.readLine())
                        }
                        val email = ask("identity")
                        check(email.matches(Regex("[a-z0-9._-]+[+]comfer-home-[a-z0-9]+@gmail[.]com")))
                        if (adopting) {
                            check(ask("owner " + account.billingId()) == "ok")
                        } else {
                            account.send(email)
                            try {
                                account.signIn(email, ask("otp"))
                                check(!switching)
                            } catch (pending: HomeSwitchPending) {
                                check(switching && account.localOwner() == null)
                                // Stop here to exercise a cold restart after verified sign-in.
                                check(ask("enrolled") == "ok")
                                return@runBlocking
                            }
                        }
                        if (flutterFirst || legacy || (autoRestore && phase == "target")) check(ask("owner " + account.billingId()) == "ok")
                        val createRoot = phase == "source"
                        if (createRoot) check(ask("cover " + account.billingId()) == "ok")
                        val (scope, step) = enrollment.prepare()
                        check(scope.covered && step == if (createRoot) EnrollmentStep.New else EnrollmentStep.Recover)
                        val words = if (createRoot) enrollment.newWords(scope).also {
                            check(ask("remember $it") == "ok")
                        } else ask("recover")
                        enrollment.acknowledge(scope, words)
                        enrollment.registerReviewed(scope)
                        check(ask("enrolled") == "ok")
                    }
                } finally { marker.delete() }
            }
        }
        if (phase == "reported") {
            check(account.localOwner() == null && enrollment.creationScope() == null)
            val receipts = File(app.noBackupFilesDir, "reported-installations")
            check(checkNotNull(receipts.listFiles()).any { it.extension == "done" })
        } else {
            withTimeout(90000) {
                while (db.placementDao().current() == null) delay(250)
            }
            if (legacy || phase == "legacyRead") {
                verifyLegacyRestore(app)
                return@runBlocking
            }
            val row = requireNotNull(db.placementDao().current())
            check(row.edit == null && row.placement().quick == if (capacity) fullQuick else emptyList<String>())
        }
        check(AppInfoManager.getAppPackageNames(app, primary) == listOf(folder))
        val visible = if (!capacity) emptyList() else if (source) fullQuick else commonQuick
        check(AppInfoManager.getAppPackageNames(app, quick) == visible)
        check(ComferRepository.getFolder(app, folder)?.title == title)
        val prefs = PreferenceManager.snapshotForBackup()
        check(prefs[key] == expectedClock)
        if (autoRestore) {
            check(PreferenceManager.getAutoWallpapers(app))
            check(PreferenceManager.getWallpaperDirectory(app) == null)
        }
        if (phase != "verify" && phase != "reported" && !adopting) {
            check(prefs["dummy_name"] == if (source || flutterRevision != null) "first" else "second")
        }
        val image = android.graphics.BitmapFactory.decodeFile(requireNotNull(prefs["background_image"]))
        check(image.width == 128 && image.height == 128 && image.getPixel(10, 10) == color)
        image.recycle()
        if (widget != null) checkWidget(app, widget == "bound")
        if (flutterRevision != null) {
            val journal = JournalDatabase.get(app)
            val expected = if (flutterRevision == 1L) "Confirmed Journal beta fixture" else "Confirmed after Home"
            withTimeout(90000) {
                while (journal.dao().exportEntries().singleOrNull()?.text != expected) delay(300)
            }
            val entry = journal.dao().exportEntries().single()
            check(journal.rowQueries().links(entry.id).single().cloudRevision == flutterRevision)
            val digest = EnrollmentCrypto.hex(entry.id.toString().toByteArray())
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("journalFingerprint", digest)
            })
        }
    }
}

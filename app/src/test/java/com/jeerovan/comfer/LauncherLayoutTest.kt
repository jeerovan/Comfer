package com.jeerovan.comfer

import com.jeerovan.comfer.data.*
import com.jeerovan.comfer.notifications.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class LauncherLayoutTest {
    private fun uuid() = UUID.randomUUID().toString()
    private val account = EnrollmentScope("owner", uuid(), uuid(), null)
    private val master = EnrollmentCrypto.fresh()
    private val snapshot = RoomDataSnapshot(
        listOf(
            AppListEntity("all_apps", """["com.mail","com.maps","com.books","com.news"]"""),
            AppListEntity("quick", "[]"),
            AppListEntity("primary", """["folder_1","com.books"]"""),
            AppListEntity("Rest", """["com.news"]"""),
        ),
        listOf(AppFolderEntity("folder_1", "Work", """["com.maps","com.mail"]""")),
        emptyList(), emptyList(), emptyList()
    )

    @Test fun restoreOnlyInstalledAppsPreservingCloudPlacementAndEmptyQuick() {
        val apps = LauncherAppPlacement.capture(snapshot)
        val local = apps.project(listOf("com.books","com.maps","com.extra"))
        assertEquals("[]", local.appLists.single { it.id == "quick" }.packagesJson)
        assertEquals("""["folder_1","com.books"]""", local.appLists.single { it.id == "primary" }.packagesJson)
        assertEquals("""["com.maps"]""", local.folders.single().packagesJson)
        assertEquals("""["com.maps","com.extra"]""", local.appLists.single { it.id == "Rest" }.packagesJson)
        val restored = apps.project(listOf("com.books","com.maps","com.mail","com.extra","com.news"))
        assertEquals(snapshot.folders, restored.folders)
        assertEquals("""["com.news","com.maps","com.mail","com.extra"]""", restored.appLists.single { it.id == "Rest" }.packagesJson)
        assertEquals("Work",restored.folders.single().title)
    }

    @Test fun settingsAndWidgetCaptureExcludesLocalCredentialsAndHostIds() {
        val source = snapshot.copy(widgetPlacements=listOf(WidgetPlacementEntity("widgets_center",
            """[{"widgetId":12345,"providerPackage":"test.app","providerClass":"test.Clock","gridX":0,"gridY":2,"spanX":3,"spanY":1}]""")))
        val prefs = mapOf("quick_apps_layout" to "linear","show_weather_widget" to "true",
            "clock_size" to "120","dummy_name" to "LOCAL","weather_latitude" to "LOCAL",
            "wallpaper_uri" to "LOCAL","unrecognized" to "LOCAL")
        val home=LauncherLayout.capture(source,prefs,"en-US","device")
        val plain=home.encode()
        assertFalse(plain.contains("LOCAL"))
        assertFalse(plain.contains("12345"))
        assertEquals("linear",home.settings["quick_apps_layout"])
        assertEquals("120",home.settings["clock_size"])
        assertTrue(home.settings.containsKey("top_bar_visible"))
        assertNull(home.settings["top_bar_visible"])
        assertEquals("test.Clock",home.widgets.single().providerClass)
        assertEquals(home,LauncherLayout.capture(source,prefs,"en-US","device"))
        val operation=uuid()
        val box=EnrollmentCrypto.sealLayout(account,operation,home,master)
        assertFalse(box.toString().contains("com.maps"))
        assertFalse(box.toString().contains("Work"))
        assertEquals(home,EnrollmentCrypto.openLayout(account,operation,box,master))
        assertThrows(Exception::class.java) { EnrollmentCrypto.openLayout(account,uuid(),box,master) }
        assertThrows(Exception::class.java) { EnrollmentCrypto.openLayout(account.copy(generation=uuid()),operation,box,master) }
        assertThrows(Exception::class.java) { EnrollmentCrypto.openLayout(account.copy(account=uuid()),operation,box,master) }
        assertThrows(Exception::class.java) { EnrollmentCrypto.openLabels(account,operation,box,master) }
    }

    private class Disk : BillingRecordStore {
        var stored: String? = null
        override fun read() = stored?.let(::JSONObject)
        override fun write(value: JSONObject) { stored = value.toString() }
        override fun clear() { stored = null }
    }

    private fun home() = LauncherLayout.capture(snapshot, emptyMap(), "", "phone")
    private fun emptyHead() = JSONObject("""{"version":1,"revision":null,"manifest":null}""")

    @Test fun failureOrIncompleteCloudReadCannotSeedDefaults() {
        val disk = Disk()
        for (invalid in listOf("{}", """{"version":1,"revision":null}""",
            """{"version":1,"revision":null,"manifest":null,"conflict":true}""")) {
            var calls = 0
            assertThrows(Exception::class.java) {
                LauncherLayoutExchange(account, master, disk) { calls++; JSONObject(invalid) }
                    .join { fail("must not capture"); home() }
            }
            assertEquals(1, calls)
            assertNull(disk.read())
        }
    }

    @Test fun lostReplyReplaysSameCiphertextAcrossRestartAndAdoptsNewerHead() {
        val disk = Disk()
        var packet = ""
        val first = LauncherLayoutExchange(account, master, disk) { request ->
            if (!request.has("operationId")) emptyHead() else {
                packet = request.toString()
                assertTrue(disk.stored!!.contains(request.getString("operationId")))
                throw java.io.IOException("reply lost")
            }
        }
        assertThrows(java.io.IOException::class.java) { first.join { home() } }
        assertFalse(disk.stored!!.contains("com.maps"))
        val newer = home().copy(locale = "es")
        val op = uuid()
        val next = LauncherLayoutExchange(account, master, disk) { request ->
            assertEquals(packet, request.toString())
            emptyHead().put("revision", op).put("accepted", request.getString("operationId"))
                .put("manifest", EnrollmentCrypto.sealLayout(account, op, newer, master))
        }.join { error("must not recapture") }
        assertEquals(newer, next.home)
        assertFalse(next.seeded)
        assertEquals(op, next.revision)
        assertFalse(disk.stored!!.contains("com.maps"))
        val resumed = LauncherLayoutExchange(account, master, disk) { request ->
            assertEquals(op, request.getString("revision"))
            assertFalse(request.has("operationId"))
            JSONObject().put("version", 1).put("revision", op).put("unchanged", true)
        }.join { error("must not reseed") }
        assertEquals(next, resumed)
    }

    @Test fun concurrentFirstSeederAdoptsWinnerAndRejectsCorruptWinner() {
        val winner = home().copy(locale = "fr")
        val op = uuid()
        val disk = Disk()
        val conflict = emptyHead().put("revision", op).put("conflict", true)
        val exchange = LauncherLayoutExchange(account, master, disk) { request ->
            if (!request.has("operationId")) emptyHead() else conflict
        }
        conflict.put("manifest", EnrollmentCrypto.sealLayout(account, uuid(), winner, master))
        assertThrows(Exception::class.java) { exchange.join { home() } }
        conflict.put("manifest", EnrollmentCrypto.sealLayout(account, op, winner, master))
        val result = exchange.join { error("must not replace pending write") }
        assertEquals(winner, result.home)
        assertFalse(result.seeded)
    }

    @Test fun existingCloudHomeSkipsLocalCaptureEvenForCustomizedDevice() {
        val op = uuid()
        val cloud = home().copy(locale = "de")
        val result = LauncherLayoutExchange(account, master, Disk()) { request ->
            assertFalse(request.has("operationId"))
            emptyHead().put("revision", op).put("manifest", EnrollmentCrypto.sealLayout(account, op, cloud, master))
        }.join { error("read only") }
        assertEquals(cloud, result.home)
        assertFalse(result.seeded)
    }

    @Test fun offlineClockEditMergesFolderMoveAndSurvivesLostReplyAndRestartBeforeApply() {
        val disk = Disk()
        val initial = home()
        val local = initial.copy(settings = initial.settings + ("clock_size" to "112"))
        val moved = initial.copy(apps = initial.apps.copy(quick = listOf("folder_1"), primary = listOf("com.books")))
        val remote = uuid()
        val original = uuid()
        var calls = 0
        var pending = ""
        fun connect() = LauncherLayoutExchange(account, master, disk) { body ->
            val op = body.optString("operationId")
            when (++calls) {
                1 -> emptyHead().put("revision", original)
                    .put("manifest", EnrollmentCrypto.sealLayout(account, original, initial, master))
                2 -> emptyHead().put("revision", remote).put("conflict", true)
                    .put("manifest", EnrollmentCrypto.sealLayout(account, remote, moved, master))
                3 -> {
                    assertEquals(remote, body.getString("revision"))
                    pending = body.toString()
                    throw java.io.IOException("lost acknowledgement")
                }
                4 -> {
                    assertEquals(pending, body.toString())
                    JSONObject().put("version", 1).put("accepted", op).put("revision", op)
                }
                else -> error("An unapplied revision must not be sent again")
            }
        }
        connect().join { error("cloud already exists") }
        assertThrows(java.io.IOException::class.java) {
            connect().reconcile(original, null) { LauncherLayoutExchange.Local(local) }
        }
        val resumed = requireNotNull(connect().reconcile(original, null) { error("replay first") })
        assertEquals(local, resumed.local.home)
        assertEquals(local.copy(apps = moved.apps), resumed.result.home)
        assertEquals(resumed, connect().reconcile(original, null) { error("install staged first") })
        assertEquals(4, calls)
    }

    @Test fun remoteResizePreservesBindingAndOtherPhoneAdditionWhileRemovingDeletedSlots() {
        val slot = "widgets_center"
        val existing = PersistableBoundWidget(27, "example", "Weather", 1, 1, 2, 3)
        val deleted = existing.copy(widgetId = 28, providerClass = "Gone", gridX = 3)
        val localRows = listOf(WidgetPlacementEntity(slot, kotlinx.serialization.json.Json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(PersistableBoundWidget.serializer()), listOf(existing, deleted))))
        val base = LauncherLayout.capture(snapshot.copy(widgetPlacements = localRows), emptyMap(), "", "phone")
        val addition = base.widgets.first().copy(id = "e".repeat(64), providerClass = "Notes", gridY = 5)
        val resized = base.widgets.first().copy(spanX = 4)
        val remote = base.copy(widgets = listOf(resized))
        val desired = base.copy(widgets = base.widgets + addition).rebase(base, remote)
        assertEquals(listOf(resized, addition), desired.widgets)
        val result = desired.widgetRows(localRows, "phone")
        val widgets = kotlinx.serialization.json.Json.decodeFromString<List<PersistableBoundWidget>>(result.single().widgetsJson)
        assertEquals(27, widgets.first().widgetId)
        assertFalse(widgets.first().pending)
        assertEquals(4, widgets.first().spanX)
        assertTrue(widgets.last().pending)
        assertEquals(0, widgets.last().widgetId)
        assertEquals(desired.widgets, LauncherLayout.capture(snapshot.copy(widgetPlacements = result), emptyMap(), "", "phone").widgets)
    }

    @Test fun localFolderMoveAndDeletionKeepMissingPackagesInCloud() {
        val saved = home().apps
        val projection = saved.project(listOf("com.maps","com.books","com.extra"))
        val local = LauncherAppPlacement.capture(snapshot.copy(appLists = projection.appLists, folders = projection.folders))
        val moved = local.copy(quick = listOf("folder_1"), primary = listOf("com.books"))
        val updated = saved.recordPlacementEdit(local, moved)
        assertEquals(listOf("folder_1"), updated.quick)
        assertEquals(saved.folders, updated.folders)
        assertEquals(saved.rest, updated.rest)
        assertEquals(saved.inventory, updated.inventory)
        val deleted = moved.copy(quick = emptyList(), folders = emptyList())
        val final = updated.recordPlacementEdit(moved, deleted)
        assertTrue(final.folders.isEmpty())
        assertTrue(final.quick.isEmpty())
        assertEquals(listOf("com.books"), final.primary)
        assertEquals(saved, saved.recordPlacementEdit(local, local))
        assertThrows(Exception::class.java) {
            saved.recordPlacementEdit(local, moved.copy(inventory = local.inventory + "just.installed"))
        }
    }

    @Test fun deliberateReorderLeavesUnavailableItemsInTheirSlots() {
        val saved = home().apps.copy(primary = listOf("com.books","com.mail","folder_1"))
        val projection = saved.project(listOf("com.books", "com.maps"))
        val local = LauncherAppPlacement.capture(snapshot.copy(appLists = projection.appLists, folders = projection.folders))
        val changed = saved.recordPlacementEdit(local, local.copy(primary = local.primary.reversed()))
        assertEquals(listOf("folder_1","com.mail","com.books"), changed.primary)
    }

    @Test fun rebaseResetsOnlyEditedSettingsAndPreservesDisjointCloudChanges() {
        val original = LauncherLayout.capture(snapshot, mapOf("clock_size" to "120"), "", "test")
        val edited = original.copy(settings = original.settings + ("clock_size" to null))
        val remote = original.copy(locale = "ja", settings = original.settings +
            mapOf("clock_size" to "145", "icon_size" to "64"),
            apps = original.apps.copy(primary = original.apps.primary.reversed()))
        val result = edited.rebase(original, remote)
        assertEquals(remote.copy(settings = remote.settings + ("clock_size" to null)), result)
        assertThrows(Exception::class.java) { original.copy(settings = original.settings - "clock_size") }
        assertThrows(Exception::class.java) { original.copy(settings = original.settings + ("future" to "1")) }
        assertThrows(Exception::class.java) { original.copy(settings = original.settings + ("clock_size" to "large")) }
        assertThrows(Exception::class.java) { original.copy(version = 2) }
    }

    @Test fun staleEditRebasesBeforeRestartAndPendingReplayUsesNewBase() {
        val original = home()
        val disk = Disk()
        val originalId = uuid()
        val remoteId = uuid()
        val remote = original.copy(locale = "hi", settings = original.settings + ("clock_size" to "110"))
        val local = original.copy(settings = original.settings + ("clock_size" to "123"))
        val expected = local.copy(locale = "hi")
        fun head(id: String, value: LauncherLayout) = emptyHead().put("revision", id)
            .put("manifest", EnrollmentCrypto.sealLayout(account, id, value, master))
        var dropped = ""
        var calls = 0
        val exchange = LauncherLayoutExchange(account, master, disk) { body ->
            when (++calls) {
                1 -> head(originalId, original)
                2 -> {
                    assertEquals(originalId, body.getString("revision"))
                    head(remoteId, remote).put("conflict", true)
                }
                else -> {
                    assertEquals(remoteId, body.getString("revision"))
                    dropped = body.toString()
                    throw java.io.IOException("reply lost")
                }
            }
        }
        val applied = exchange.join { error("already present") }
        assertThrows(java.io.IOException::class.java) { exchange.update(applied, local) }
        assertEquals(3, calls)
        val result = LauncherLayoutExchange(account, master, disk) { body ->
            assertEquals(dropped, body.toString())
            val op = body.getString("operationId")
            JSONObject().put("version", 1).put("revision", op).put("accepted", op)
        }.join { error("no recapture") }
        assertEquals(expected, result.home)
        assertFalse(result.seeded)
        assertThrows(Exception::class.java) { exchange.update(applied, local) }
        assertEquals(3, calls)
    }

    @Test fun wallpaperCiphertextIsFinalizedBeforePublishAndBoundToTheManifest() {
        val disk = Disk()
        val bytes = "synthetic wallpaper".toByteArray()
        var cipher = byteArrayOf()
        val wall = LauncherWallpaper.seal(account, bytes) { _, data -> cipher = data.copyOf() }
        assertFalse(cipher.contentEquals(bytes))
        assertArrayEquals(bytes, wall.open(account, cipher))
        assertThrows(Exception::class.java) { wall.open(account.copy(generation = uuid()), cipher) }
        assertThrows(Exception::class.java) { wall.open(account, cipher.reversedArray()) }
        val selected = home().copy(wallpaper = wall)
        var uploads = 0
        var published = 0
        val transport = LauncherLayoutExchange(account, master, disk, upload = {
            assertEquals(wall, it)
            if (++uploads == 1) throw java.io.IOException("upload interrupted")
        }) { request ->
            if (request.has("operationId")) {
                assertEquals(2, uploads)
                assertEquals(wall.id, request.getString("wallpaperObject"))
                assertFalse(request.toString().contains(wall.key))
                published++
                JSONObject().put("version", 1).put("accepted", request.get("operationId"))
                    .put("revision", request.get("operationId"))
            } else emptyHead()
        }
        assertThrows(java.io.IOException::class.java) { transport.join { selected } }
        assertEquals(0, published)
        assertFalse(disk.stored!!.contains(wall.key))
        val staged = transport.join { error("must resume") }
        assertEquals(selected, staged.home)
        assertEquals(1, published)
        val wrong = LauncherLayoutExchange(account, master, Disk()) { request ->
            assertFalse(request.has("operationId"))
            val op = uuid()
            emptyHead().put("revision", op).put("manifest", EnrollmentCrypto.sealLayout(account, op, selected, master))
                .put("wallpaperObject", uuid())
        }
        assertThrows(Exception::class.java) { wrong.join { error("no fallback") } }
    }

    @Test fun restoredWallpaperLastsUntilTheNextLocalRotation() = kotlinx.coroutines.runBlocking {
        val selected = home().copy(wallpaper = LauncherWallpaper.seal(account, byteArrayOf(1, 2, 3)) { _, _ -> })
        val now = 1_800_000_000_000L
        val prefs = selected.restoredPreferences(mapOf("wallpaper_last_success" to "1",
            "wallpaper_last_period" to "old-folder", "wallpaper_widget_backdrop" to "-1"),
            "/received.image", restoredAt = now)
        assertFalse(prefs.containsKey("wallpaper_widget_backdrop"))
        val hour = java.util.concurrent.TimeUnit.HOURS.toMillis(1)
        val schedule = wallpaperSchedule(now)
        suspend fun checkRotation(at: Long, frequency: String, expected: Boolean, manual: Boolean = false) {
            var fetched = false
            runScheduledImageWork(
                enabled = true, manualChange = manual, frequency = frequency,
                lastSuccess = prefs["wallpaper_last_success"]?.toLong() ?: 0L, now = at,
                hasPendingImage = false, fetch = { fetched = true; true },
                download = { true }, recordSuccess = {}, schedule = wallpaperSchedule(at),
                lastPeriod = prefs["wallpaper_last_period"],
            )
            assertEquals("$frequency manual=$manual at $at", expected, fetched)
        }
        checkRotation(now, "Hourly", false)
        checkRotation(now, "Daily", false)
        checkRotation(now, "Daily", true, manual = true)
        checkRotation(now + hour, "Hourly", true)
        checkRotation(schedule.nextChange, "Daily", true)
    }

    @Test fun rotationCannotReplaceSavedWallpaperDuringAnotherEdit() {
        fun wall() = LauncherWallpaper.seal(account, byteArrayOf(1, 2, 3)) { _, _ -> }
        val original = home().copy(wallpaper = wall())
        val rotation = home().copy(wallpaper = wall(), locale = "ur")
        val edited = rotation.forPublication(original, manualWallpaper = false)
        assertEquals(original.wallpaper, edited.wallpaper)
        assertEquals("ur", edited.locale)
        val latest = original.copy(wallpaper = wall())
        assertEquals(latest.wallpaper, edited.rebase(original, latest).wallpaper)
        assertEquals(rotation.wallpaper, rotation.forPublication(original, manualWallpaper = true).rebase(original, latest).wallpaper)
        assertNull(home().forPublication(original, manualWallpaper = true).wallpaper)
    }

    @Test fun notificationSettingsHaveNoLocalHistoryOrCollectionCursor() {
        val configuration = NotificationConfiguration(setup = true, generation = 91825,
            pinned = setOf("com.mail"), protectedApps = setOf("com.bank"),
            historyEnabled = true, historySince = 91423776, historyDays = 30,
            quietSchedule = QuietSchedule(enabled = true, startMinute = 1200))
        val original = home().copy(notifications = configuration.toSettingsBackup())
        val plain = original.encode()
        assertFalse(plain.contains("historySince"))
        assertFalse(plain.contains("91423776"))
        assertFalse(plain.contains("91825"))
        val op = uuid()
        val encrypted = EnrollmentCrypto.sealLayout(account, op, original, master)
        assertFalse(encrypted.toString().contains("com.bank"))
        val restored = EnrollmentCrypto.openLayout(account, op, encrypted, master)
        assertEquals(original, restored)
        val local = restored.notifications.toConfiguration(114L)
        assertTrue(local.paused)
        assertEquals(114L, local.historySince)
        assertEquals(configuration.quietSchedule, local.quietSchedule)
        assertEquals(configuration.pinned, local.pinned)
        assertThrows(Exception::class.java) {
            original.copy(notifications = original.notifications.copy(historyDays = 900))
        }
        val latest = original.copy(notifications = original.notifications.copy(chronological = true))
        val edited = original.copy(notifications = original.notifications.copy(pinned = emptySet()))
        val result = edited.rebase(original, latest)
        assertTrue(result.notifications.chronological)
        assertTrue(result.notifications.pinned.isEmpty())
    }

    @Test fun fillingQuickOnPhoneMissingOneAppMovesItToPrimaryOnBothPhones() {
        val visible = (1..7).map { "app.$it" }
        val all = visible + listOf("missing.app", "new.app", "other.app")
        val saved = LauncherAppPlacement(all, visible.take(2) + "missing.app" + visible.drop(2),
            listOf("new.app", "other.app"), emptyList(), emptyList())
        fun projected(apps: LauncherAppPlacement, installed: List<String>): LauncherAppPlacement {
            val rows = apps.project(installed)
            return LauncherAppPlacement.capture(snapshot.copy(appLists = rows.appLists, folders = rows.folders))
        }
        val local = projected(saved, all - "missing.app")
        val moved = local.copy(quick = listOf("new.app") + visible, primary = listOf("other.app"))
        val updated = saved.recordPlacementEdit(local, moved)
        assertEquals(moved.quick, updated.quick)
        assertEquals(listOf("missing.app", "other.app"), updated.primary)
        assertEquals(moved, projected(updated, all - "missing.app"))
        val op = uuid()
        val packet = EnrollmentCrypto.sealLayout(account, op, home().copy(apps = updated), master)
        val received = EnrollmentCrypto.openLayout(account, op, packet, master).apps
        assertEquals(updated, projected(received, all))
        assertEquals(updated, projected(updated, all))
    }

    @Test fun replayedQuickMoveDoesNotUndoASecondPhoneAfterAnInterruptedAcknowledgement() {
        val disk = Disk()
        val original = home()
        val edit = uuid()
        val newer = home().copy(apps = home().apps.copy(primary = home().apps.primary.reversed()))
        val newerId = uuid()
        var calls = 0
        val exchange = LauncherLayoutExchange(account, master, disk) { packet ->
            when (++calls) {
                1 -> emptyHead()
                2 -> JSONObject().put("version", 1).put("revision", packet.get("operationId"))
                    .put("accepted", packet.get("operationId"))
                3 -> throw java.io.IOException("ack lost")
                4 -> emptyHead().put("revision", newerId).put("accepted", packet.get("operationId"))
                    .put("manifest", EnrollmentCrypto.sealLayout(account, newerId, newer, master))
                else -> error("duplicate upload")
            }
        }
        val seed = exchange.join { original }
        val moved = original.apps.copy(quick = listOf("com.books"), primary = listOf("folder_1"))
        assertThrows(java.io.IOException::class.java) { exchange.publishPlacement(edit, moved) }
        assertEquals(newer, exchange.publishPlacement(edit, moved).home)
        assertEquals(newerId, exchange.publishPlacement(edit, moved).revision)
        assertEquals(4, calls)
        assertNotEquals(seed.revision, newerId)
    }

    @Test fun secondLauncherReceivesQuickOverflowWithoutWritingOrActivatingUnrelatedSettings() {
        val visible = (1..7).map { "app.$it" }
        val inventory = visible + listOf("missing.app", "new.app", "other.app")
        val base = home().copy(apps = LauncherAppPlacement(inventory, visible + "missing.app",
            listOf("new.app","other.app"), emptyList(), emptyList()))
        val first = uuid()
        val next = uuid()
        val phone = Disk()
        var head = first
        var value = base
        val reader = LauncherLayoutExchange(account, master, phone) { body ->
            assertFalse(body.has("operationId"))
            if (body.opt("revision") == head)
                JSONObject().put("version",1).put("revision",head).put("unchanged",true)
            else emptyHead().put("revision",head).put("manifest",EnrollmentCrypto.sealLayout(account,head,value,master))
        }
        reader.join { error("cannot seed") }
        assertNull(reader.refreshPlacement(first))
        val local = base.apps.copy(inventory = inventory - "missing.app", quick = visible)
        val moved = local.copy(quick = listOf("new.app") + visible, primary = listOf("other.app"))
        val updated = base.apps.recordPlacementEdit(local, moved)
        value = base.copy(apps = updated, locale = "de")
        head = uuid()
        assertNull(reader.refreshPlacement(first))
        assertEquals(first, phone.read()!!.getString("revision"))
        value = base.copy(apps = updated)
        head = next
        val received = requireNotNull(reader.refreshPlacement(first))
        assertEquals(moved.quick, received.home.apps.quick)
        assertEquals(listOf("missing.app", "other.app"), received.home.apps.primary)
        assertNull(reader.refreshPlacement(next))
    }

    @Test fun keepEarlierMissingSlotsUntilRoomIsNeededAndNeverDisplaceFolders() {
        val installed = (1..7).map { "p.$it" }
        val folder = LauncherAppPlacement.Folder("folder_2", "Tools", listOf("p.1"))
        val quick = listOf("p.1", "folder_2", "p.2", "p.3", "p.4")
        val items = listOf("p.5", "p.6", "p.7")
        val local = LauncherAppPlacement(installed, quick, items, emptyList(), listOf(folder))
        val original = local.copy(inventory = installed + listOf("away.1", "away.2"),
            quick = listOf("away.1") + quick + "away.2")
        fun move(n: Int) = local.copy(quick = items.take(n) + quick, primary = items.drop(n))
        val one = original.recordPlacementEdit(local, move(1))
        assertEquals(8, one.quick.size)
        assertTrue(one.quick.containsAll(listOf("away.1","away.2")))
        val two = original.recordPlacementEdit(local, move(2))
        assertEquals(8, two.quick.size)
        assertTrue("away.1" in two.quick)
        assertEquals(listOf("away.2","p.7"), two.primary)
        val all = original.recordPlacementEdit(local, move(3))
        assertEquals(move(3).quick, all.quick)
        assertEquals(listOf("away.1", "away.2"), all.primary)
        assertEquals(listOf(folder), all.folders)
    }

    @Test fun joiningHomeReplacesOnlyPortableValuesAndDropsStaleImageReferences() {
        val home = LauncherLayout.capture(snapshot, mapOf("clock_size" to "120"), "", "phone")
        val previous = mapOf("clock_size" to "80", "top_bar_visible" to "false",
            "background_image" to "/old.jpg", "wallpaper_uri" to "content://old",
            "wallpaper_light_bg" to "42", "applied_wallpaper_image" to "/old.jpg",
            "wallpaper_directory" to "content://local", "dummy_name" to "private")
        assertEquals(mapOf("clock_size" to "120", "wallpaper_directory" to "content://local",
            "dummy_name" to "private"), home.restoredPreferences(previous, null))
        assertThrows(IllegalArgumentException::class.java) { home.restoredPreferences(previous, "/old.jpg") }
    }

    @Test fun restoredWidgetsReserveTheirSlotsWithoutCopyingAndroidIds() {
        val home = LauncherLayout.capture(snapshot, emptyMap(), "", "sender").copy(widgets = listOf(
            LauncherLayout.Placement("a".repeat(64), "widgets_center", "pkg", "Clock", 1, 2, 3, 4),
            LauncherLayout.Placement("b".repeat(64), "widgets_center", "pkg", "Clock", 5, 2, 3, 4),
            LauncherLayout.Placement("c".repeat(64), "widgets_prefs_right", "pkg", "Weather", 2, 1, 2, 2)
        ))
        val rows = home.pendingWidgetRows()
        assertEquals(2, rows.size)
        val clock = org.json.JSONArray(rows.single { it.slot == "widgets_center" }.widgetsJson)
        assertEquals(2, clock.length())
        assertEquals(0, clock.getJSONObject(0).getInt("widgetId"))
        assertTrue(clock.getJSONObject(0).getBoolean("pending"))
        val received = LauncherLayout.capture(snapshot.copy(widgetPlacements = rows), emptyMap(), "", "recipient")
        assertEquals(home.widgets, received.widgets)
    }

    @Test fun restoredWidgetFitsTheReceivingGridWithoutChangingItsSharedPosition() {
        val source = PersistableBoundWidget(0, "pkg", "Clock", 7, 6, 5, 3, "a".repeat(64), true)
        val second = source.copy(portableId = "b".repeat(64), gridX = 0, gridY = 0)
        val small = fitRestoredWidgets(listOf(source, second), 4, 5)
        assertEquals(0, small.first().gridX)
        assertEquals(2, small.first().gridY)
        assertEquals(4, small.first().spanX)
        assertTrue(small.last().gridY + small.last().spanY <= small.first().gridY)
        assertEquals(source, fitRestoredWidgets(listOf(source), 12, 10).single())
    }
}

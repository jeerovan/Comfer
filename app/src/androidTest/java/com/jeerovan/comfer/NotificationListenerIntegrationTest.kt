package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.test.filters.SdkSuppress
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.jeerovan.comfer.notifications.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*

/** Requires both notification-fixtures debug APKs. Exercises the OS listener across packages. */
class NotificationListenerIntegrationTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var originalAccess = ""
    private var originallyGranted = false
    private lateinit var originalConfiguration: NotificationConfiguration
    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
    }
    private fun await(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertTrue("Timed out waiting for notification listener", condition())
    }
    private fun post(app: String, id: Int, extras: String = "") {
        // Keep fixture delivery independent of a congested OEM background broadcast queue.
        shell("am broadcast --receiver-foreground -n com.jeerovan.fixtures.$app/com.jeerovan.fixtures.FixtureReceiver --ei id $id $extras")
    }
    private fun fixtures() = MyNotificationListenerService.snapshot.value.items.filter { it.app.startsWith("com.jeerovan.fixtures.") }
    @Before fun setup() {
        NotificationPreferences.initialize(context)
        originalConfiguration = NotificationPreferences.state.value
        runBlocking { NotificationPreferences.update { it.copy(historyEnabled = false, rules = emptyList(), protectedApps = emptySet()) } }
        originallyGranted = MyNotificationListenerService.hasAccess(context)
        originalAccess = shell("settings get secure enabled_notification_listeners").trim().takeUnless { it == "null" }.orEmpty()
        val component = "${context.packageName}/com.jeerovan.comfer.MyNotificationListenerService"
        val access = (originalAccess.split(':').filter { it.isNotBlank() } + component).distinct().joinToString(":")
        if (android.os.Build.VERSION.SDK_INT >= 27) shell("cmd notification allow_listener $component")
        else {
            // API 24 can retain dead system-server bindings after an APK update.
            // Toggle only this component, preserving other listeners and restoring the grant below.
            if (originallyGranted) {
                val remaining = originalAccess.split(':').filter { it.isNotBlank() && it != component }.joinToString(":")
                if (remaining.isEmpty()) shell("settings delete secure enabled_notification_listeners")
                else shell("settings put secure enabled_notification_listeners $remaining")
                Thread.sleep(500) // allow the asynchronous secure-setting observer to unbind
            }
            shell("settings put secure enabled_notification_listeners $access")
        }
        // An APK update/instrumentation restart can leave an already-granted listener unbound.
        // Rewriting the same API-24 secure setting does not notify Android of a change.
        MyNotificationListenerService.refresh(context)
        await { MyNotificationListenerService.snapshot.value.health == ListenerHealth.CONNECTED }
        post("mail", 1, "--es operation clear"); post("chat", 1, "--es operation clear")
        await { fixtures().isEmpty() }
    }
    @After fun cleanup() {
        post("mail", 1, "--es operation clear"); post("chat", 1, "--es operation clear")
        runBlocking { NotificationPreferences.update { originalConfiguration } }
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            val operation = if (originallyGranted) "allow_listener" else "disallow_listener"
            shell("cmd notification $operation ${context.packageName}/com.jeerovan.comfer.MyNotificationListenerService")
        } else if (originalAccess.isEmpty()) shell("settings delete secure enabled_notification_listeners")
        else shell("settings put secure enabled_notification_listeners $originalAccess")
    }

    @Test @SdkSuppress(minSdkVersion = 26)
    fun homeRowPreservesPostedArtworkAcrossGlassOpacityAndNotificationUpdates() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val channel = "icon-artwork-${System.nanoTime()}"
        val title = "Artwork${System.nanoTime()}"
        val id = 70418
        val blue = android.graphics.Color.rgb(33, 97, 185)
        val green = android.graphics.Color.rgb(20, 146, 71)
        manager.createNotificationChannel(android.app.NotificationChannel(channel, title,
            android.app.NotificationManager.IMPORTANCE_LOW))
        fun postArtwork(background: Int) {
            val bitmap = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(background)
            android.graphics.Canvas(bitmap).drawRect(16f, 16f, 32f, 32f,
                android.graphics.Paint().apply { color = android.graphics.Color.WHITE })
            manager.notify(id, android.app.Notification.Builder(context, channel)
                .setSmallIcon(android.graphics.drawable.Icon.createWithBitmap(bitmap)).setContentTitle(title).build())
        }
        fun colorCount(color: Int): Int {
            val pixels = compose.onNodeWithTag("artwork-row").captureToImage().toPixelMap()
            return (0 until pixels.height).sumOf { y ->
                (0 until pixels.width).count { x -> pixels[x, y].toArgb() == color }
            }
        }
        var glass by mutableStateOf(false)
        var opacity by mutableStateOf(1f)
        try {
            postArtwork(blue)
            await { MyNotificationListenerService.snapshot.value.items.any { it.title == title } }
            val item = MyNotificationListenerService.snapshot.value.items.first { it.title == title }
            runBlocking { NotificationPreferences.update { it.copy(pinned = setOf(item.appId)) } }
            compose.setContent { MaterialTheme {
                androidx.compose.foundation.layout.Box(
                    androidx.compose.ui.Modifier.background(Color.Black).testTag("artwork-row")) {
                    NotificationHomeEntry(48.dp, true, color = Color.White.copy(alpha = opacity),
                        glass = glass, maxVisibleIcons = 1)
                }
            } }
            compose.waitUntil(5000) { colorCount(blue) > 100 }
            assertTrue("Posted icon logo is visible", colorCount(android.graphics.Color.WHITE) > 20)
            compose.runOnIdle { glass = true }
            // A listener refresh can replace the icon while appearance changes.
            // Await the painted result now that resource loading is asynchronous.
            compose.waitUntil(5000) { colorCount(blue) > 100 }
            assertTrue("Glass preserves posted artwork", colorCount(blue) > 100)
            compose.runOnIdle { opacity = 0f }
            compose.waitUntil(5000) { colorCount(blue) == 0 }
            assertEquals("User opacity still hides artwork", 0, colorCount(blue))
            compose.runOnIdle { opacity = 1f }
            compose.waitUntil(5000) { colorCount(blue) > 100 }
            assertTrue("Restoring opacity restores artwork", colorCount(blue) > 100)
            postArtwork(green)
            await { MyNotificationListenerService.snapshot.value.items.any { it.key == item.key && it.revision != item.revision } }
            compose.waitUntil(5000) { colorCount(green) > 100 && colorCount(blue) == 0 }
        } finally {
            manager.cancel(id)
            manager.deleteNotificationChannel(channel)
        }
    }
    @Test @SdkSuppress(minSdkVersion = 26)
    fun resourceIconLoadingDoesNotBlockHomeOrRestoreAnObsoleteIcon() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val channel = "icon-resource-${System.nanoTime()}"
        val title = "Resource${System.nanoTime()}"
        val id = 70419
        val mainReads = java.util.concurrent.atomic.AtomicInteger()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val returned = java.util.concurrent.CountDownLatch(1)
        val blockedOnce = java.util.concurrent.atomic.AtomicBoolean()
        val green = android.graphics.Color.rgb(20, 146, 71)
        var clicks by mutableStateOf(0)
        val guarded = object : android.content.ContextWrapper(context) {
            override fun getTheme(): android.content.res.Resources.Theme {
                // Icon can retain its Resources instance across reads. Theme lookup
                // still crosses Context while loading this resource-backed drawable.
                // Compose's own resources and the listener remain untouched.
                if (Thread.currentThread().stackTrace.any { it.className == "android.graphics.drawable.Icon" && it.methodName == "loadDrawableInner" }) {
                    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) mainReads.incrementAndGet()
                    else if (blockedOnce.compareAndSet(false, true)) {
                        entered.countDown()
                        check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
                        returned.countDown()
                    }
                }
                return super.getTheme()
            }
        }
        fun greenPixels(): Int {
            val pixels = compose.onNodeWithTag("resource-row").captureToImage().toPixelMap()
            return (0 until pixels.height).sumOf { y ->
                (0 until pixels.width).count { x -> pixels[x, y].toArgb() == green }
            }
        }
        manager.createNotificationChannel(android.app.NotificationChannel(channel, title, android.app.NotificationManager.IMPORTANCE_LOW))
        try {
            manager.notify(id, android.app.Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.outline_notifications_unread_24).setContentTitle(title).build())
            await { MyNotificationListenerService.snapshot.value.items.any { it.title == title } }
            val item = MyNotificationListenerService.snapshot.value.items.first { it.title == title }
            runBlocking { NotificationPreferences.update { it.copy(pinned = setOf(item.appId)) } }
            compose.setContent { MaterialTheme {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalContext provides guarded) {
                    androidx.compose.foundation.layout.Column {
                        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.background(Color.Black).testTag("resource-row")) {
                            NotificationHomeEntry(48.dp, true, color = Color.White, maxVisibleIcons = 1)
                        }
                        androidx.compose.material3.Button(onClick = { clicks++ }, modifier = androidx.compose.ui.Modifier.testTag("responsive-control")) {
                            androidx.compose.material3.Text("Clicks $clicks")
                        }
                    }
                }
            } }
            compose.waitUntil(5_000) { mainReads.get() > 0 || entered.count == 0L }
            assertEquals("Posted icon resources must not load on the UI thread", 0, mainReads.get())
            compose.onNodeWithTag("responsive-control").performClick()
            compose.onNodeWithText("Clicks 1").assertIsDisplayed()
            assertEquals("Original icon load is still blocked", 1L, returned.count)

            // A newer notification must render even while the old resource call is
            // stuck. Releasing the obsolete request must not put its artwork back.
            val bitmap = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888).apply {
                eraseColor(green)
                // A two-color logo is artwork; a single-color glyph is correctly
                // tinted white by the existing renderer and cannot prove green pixels.
                android.graphics.Canvas(this).drawRect(16f, 16f, 32f, 32f,
                    android.graphics.Paint().apply { color = android.graphics.Color.WHITE })
            }
            manager.notify(id, android.app.Notification.Builder(context, channel)
                .setSmallIcon(android.graphics.drawable.Icon.createWithBitmap(bitmap)).setContentTitle(title).build())
            await { MyNotificationListenerService.snapshot.value.items.any { it.key == item.key && it.revision != item.revision } }
            compose.waitUntil(8_000) { greenPixels() > 100 }
            release.countDown()
            assertTrue(returned.await(5, java.util.concurrent.TimeUnit.SECONDS))
            compose.waitForIdle()
            assertTrue("Obsolete resource result cannot replace the latest icon", greenPixels() > 100)
        } finally {
            release.countDown()
            manager.cancel(id)
            manager.deleteNotificationChannel(channel)
        }
    }

    @Test @SdkSuppress(minSdkVersion = 26)
    fun progressRefreshKeepsCurrentArtworkAndNeighborVisible() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val channel = "progress-artwork-${System.nanoTime()}"
        val id = 70422
        val loading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delayLoads = java.util.concurrent.atomic.AtomicBoolean()
        val guarded = object : android.content.ContextWrapper(context) {
            override fun getTheme(): android.content.res.Resources.Theme {
                if (delayLoads.get() && android.os.Looper.myLooper() != android.os.Looper.getMainLooper() &&
                    Thread.currentThread().stackTrace.any { it.className == "android.graphics.drawable.Icon" &&
                        it.methodName == "loadDrawableInner" }) {
                    loading.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
                return super.getTheme()
            }
        }
        fun frame(): List<IntArray> {
            val pixels = compose.onNodeWithTag("progress-row").captureToImage().toPixelMap()
            val slot = with(compose.density) { 56.dp.roundToPx() }
            return (0..1).map { i ->
                val start = (pixels.width - 2 * slot) / 2 + i * slot
                IntArray(slot * pixels.height) { pixels[start + it % slot, it / slot].toArgb() }
            }
        }
        fun painted(slot: IntArray) = slot.count { it != android.graphics.Color.MAGENTA } > 100
        fun progress(value: Int, icon: Int) {
            manager.notify(id, android.app.Notification.Builder(context, channel)
                .setSmallIcon(icon).setContentTitle(channel).setOngoing(true)
                .setProgress(100, value, false).build())
        }
        manager.createNotificationChannel(android.app.NotificationChannel(channel, channel,
            android.app.NotificationManager.IMPORTANCE_LOW))
        try {
            post("mail", 70423)
            await { fixtures().any { it.app.endsWith(".mail") } }
            val mail = fixtures().first { it.app.endsWith(".mail") }
            progress(10, R.drawable.notification_task_complete_24)
            val snapshot = MyNotificationListenerService.snapshot
            await { snapshot.value.items.any { it.title == channel } }
            val download = snapshot.value.items.first { it.title == channel }
            runBlocking { NotificationPreferences.update { it.copy(pinned = setOf(mail.appId, download.appId)) } }
            compose.setContent { MaterialTheme {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalContext provides guarded) {
                    androidx.compose.foundation.layout.Box {
                        NotificationHomeEntry(48.dp, true, color = Color.White, maxVisibleIcons = 2,
                            // Two 56 dp slots plus row padding, independent of any other live apps.
                            modifier = androidx.compose.ui.Modifier.width(120.dp).background(Color.Magenta).testTag("progress-row"))
                    }
                }
            } }
            compose.waitUntil(8_000) { frame().all(::painted) }
            val before = frame()
            delayLoads.set(true)
            progress(50, R.drawable.outline_notifications_unread_24)
            await { snapshot.value.items.any { it.key == download.key && it.progress == 50 } }
            compose.waitUntil(5_000) { loading.count == 0L }
            val during = frame()
            assertEquals("Both icons must stay painted during a progress update", 2, during.count(::painted))
            before.indices.forEach { assertArrayEquals("Slot $it changed while loading", before[it], during[it]) }
            release.countDown()
            compose.waitUntil(8_000) {
                val after = frame()
                after.all(::painted) && before.indices.count { !before[it].contentEquals(after[it]) } == 1
            }
        } finally {
            release.countDown()
            manager.cancel(id)
            manager.deleteNotificationChannel(channel)
        }
    }

    @Test @SdkSuppress(minSdkVersion = 26)
    fun groupedHomeRowKeepsChildArtworkWhenNewerSummaryArrives() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val channel = "group-artwork-${System.nanoTime()}"
        val group = channel
        val blue = android.graphics.Color.rgb(33, 97, 185)
        val green = android.graphics.Color.rgb(20, 146, 71)
        val red = android.graphics.Color.rgb(180, 30, 40)
        val childId = 70420
        val summaryId = 70421
        manager.createNotificationChannel(android.app.NotificationChannel(channel, channel,
            android.app.NotificationManager.IMPORTANCE_LOW))
        fun postIcon(id: Int, color: Int, summary: Boolean) {
            val bitmap = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888).apply {
                eraseColor(color)
                android.graphics.Canvas(this).drawRect(16f, 16f, 32f, 32f,
                    android.graphics.Paint().apply { this.color = android.graphics.Color.WHITE })
            }
            manager.notify(id, android.app.Notification.Builder(context, channel)
                .setSmallIcon(android.graphics.drawable.Icon.createWithBitmap(bitmap))
                .setContentTitle(channel).setGroup(group).setGroupSummary(summary).build())
        }
        fun count(color: Int): Int {
            val pixels = compose.onNodeWithTag("group-artwork-row").captureToImage().toPixelMap()
            return (0 until pixels.height).sumOf { y ->
                (0 until pixels.width).count { x -> pixels[x, y].toArgb() == color }
            }
        }
        try {
            postIcon(childId, blue, false)
            await { MyNotificationListenerService.snapshot.value.items.any { it.title == channel && !it.summary } }
            val child = MyNotificationListenerService.snapshot.value.items.first { it.title == channel && !it.summary }
            // Post only after the child is observed, ensuring the summary is newer.
            postIcon(summaryId, red, true)
            await { MyNotificationListenerService.snapshot.value.items.count { it.title == channel } == 2 }
            runBlocking { NotificationPreferences.update { it.copy(pinned = setOf(child.appId)) } }
            compose.setContent { MaterialTheme {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.background(Color.Black).testTag("group-artwork-row")) {
                    NotificationHomeEntry(48.dp, true, color = Color.White, maxVisibleIcons = 1)
                }
            } }
            compose.waitUntil(8_000) { count(blue) > 100 }
            assertEquals("Summary artwork must not replace child artwork", 0, count(red))
            postIcon(childId, green, false)
            await { MyNotificationListenerService.snapshot.value.items.any { it.key == child.key && it.revision != child.revision } }
            compose.waitUntil(8_000) { count(green) > 100 && count(blue) == 0 }
            postIcon(summaryId, red, true)
            val beforeRefresh = MyNotificationListenerService.snapshot.value.lastSync
            MyNotificationListenerService.refresh(context, force = true)
            await { MyNotificationListenerService.snapshot.value.lastSync != beforeRefresh }
            compose.waitUntil(8_000) { count(green) > 100 }
            assertEquals(0, count(red))
            manager.cancel(summaryId)
            // Android removes grouped children with their summary. Verify the OS
            // result as well as the row instead of assuming the child survives.
            await { manager.activeNotifications.none { it.id == summaryId || it.id == childId } }
            await { MyNotificationListenerService.snapshot.value.items.none { it.title == channel } }
            compose.waitUntil(8_000) { count(green) == 0 && count(red) == 0 }
        } finally {
            manager.cancel(childId)
            manager.cancel(summaryId)
            manager.deleteNotificationChannel(channel)
        }
    }

    @Test fun badgeConsumerSkipsContentUpdatesAndKeepsTheLastChild() {
        val mail = "com.jeerovan.fixtures.mail"
        val chat = "com.jeerovan.fixtures.chat"
        val live = MyNotificationListenerService.activeNotifications
        var access by mutableStateOf(true)
        var packages = emptyList<String>()
        var commits = 0
        compose.setContent {
            val badges = rememberNotificationBadgePackages(access)
            androidx.compose.runtime.SideEffect {
                packages = badges
                commits++
            }
        }
        fun waitForApps(vararg expected: String) {
            compose.waitUntil(8_000) {
                packages.filter { it == mail || it == chat }.toSet() == expected.toSet()
            }
        }
        post("mail", 1)
        waitForApps(mail)
        post("chat", 1)
        waitForApps(mail, chat)
        val before = compose.runOnIdle { commits }
        repeat(3) { revision ->
            val prior = live.value.first { it.packageName == mail }
            post("mail", 1, "--es title Revision$revision")
            await { live.value.any { it.key == prior.key && it !== prior } }
            compose.waitForIdle()
        }
        compose.runOnIdle {
            assertEquals("Payload-only updates recomposed the badge consumer", before, commits)
        }

        post("mail", 2)
        await { live.value.count { it.packageName == mail } >= 2 }
        post("mail", 1, "--es operation remove")
        await { live.value.count { it.packageName == mail } == 1 }
        compose.runOnIdle {
            assertEquals("Child count changed the parent badge", before, commits)
            assertTrue(mail in packages)
            access = false
        }
        compose.waitUntil(8_000) { packages.isEmpty() }
        post("mail", 2, "--es operation remove")
        await { live.value.none { it.packageName == mail } }
        compose.runOnIdle { access = true }
        waitForApps(chat)
        post("chat", 1, "--es operation remove")
        waitForApps()
    }

    @Test fun replacementCallbackInvalidatesAPendingDismissalBeforeParsing() = runBlocking {
        post("mail", 123, "--es title PendingDismiss")
        await { fixtures().any { it.title == "PendingDismiss" } }
        val item = fixtures().single { it.title == "PendingDismiss" }
        val session = MyNotificationListenerService.snapshot.value.sessionId
        val service = MyNotificationListenerService::class.java.getDeclaredField("connectedService")
            .apply { isAccessible = true }.get(null) as MyNotificationListenerService
        val replacement = service.getActiveNotifications(arrayOf(item.key)).single().clone()
        val release = CountDownLatch(1)
        // Deliver the callback before Main can resume the read. Keep the old revision in
        // the ledger until the action returns, as with a pending slow notification update.
        replacement.notification.extras.putCharSequence(android.app.Notification.EXTRA_TITLE,
            object : CharSequence by "Replacement" {
                override fun toString(): String {
                    check(release.await(10, TimeUnit.SECONDS))
                    return "Replacement"
                }
            })
        try {
            val outcome = withContext(Dispatchers.Main) {
                val pending = async(start = CoroutineStart.UNDISPATCHED) {
                    MyNotificationListenerService.act(item.key, item.revision, "dismiss", session)
                }
                assertFalse("Notification validation must yield Main", pending.isCompleted)
                service.onNotificationPosted(replacement)
                pending.await()
            }
            assertEquals("changed", outcome)
            assertTrue(service.getActiveNotifications(arrayOf(item.key)).isNotEmpty())
        } finally {
            release.countDown()
        }
        post("mail", 123, "--es title UpdatedDismiss")
        await { fixtures().any { it.title == "UpdatedDismiss" } }
        val fresh = fixtures().single { it.title == "UpdatedDismiss" }
        assertEquals("requested", MyNotificationListenerService.act(fresh.key, fresh.revision, "dismiss", session))
        await { fixtures().none { it.key == item.key } }
    }

    @Test @SdkSuppress(minSdkVersion = 26)
    fun cancellingTheCallerDuringValidationSkipsTheSnooze() = runBlocking {
        post("chat", 124, "--es title PendingSnooze")
        await { fixtures().any { it.title == "PendingSnooze" } }
        val item = fixtures().single { it.title == "PendingSnooze" }
        val session = MyNotificationListenerService.snapshot.value.sessionId
        withContext(Dispatchers.Main) {
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                MyNotificationListenerService.act(item.key, item.revision, "snooze", session)
            }
            assertFalse("Snooze must yield during validation", pending.isCompleted)
            pending.cancel()
            pending.join()
            assertTrue(pending.isCancelled)
        }
        assertEquals("requested", MyNotificationListenerService.act(item.key, item.revision, "dismiss", session))
        await { fixtures().none { it.key == item.key } }
    }

    @Test @SdkSuppress(minSdkVersion = 26)
    fun emptyMiuiServicePostStaysInAndroidButOutOfTheLiveInbox() {
        val service = MyNotificationListenerService::class.java.getDeclaredField("connectedService")
            .apply { isAccessible = true }.get(null) as MyNotificationListenerService
        val marker = service.activeNotifications.firstOrNull {
            it.packageName == "com.miui.notification" && it.id == 1 && it.tag == null &&
                it.notification.channelId == "notification_center" && it.isOngoing &&
                it.notification.contentIntent == null && it.notification.extras.keySet().all { key ->
                    key == "android.appInfo" || key == "android.reduced.images"
                }
        }
        Assume.assumeNotNull(marker)
        val key = requireNotNull(marker).key
        post("mail", 128, "--es kind empty")
        await { fixtures().any { it.app.endsWith(".mail") && !it.previewAvailable } }
        val blank = fixtures().single { it.app.endsWith(".mail") }
        fun checkRows() {
            val items = MyNotificationListenerService.snapshot.value.items
            assertTrue("Android still owns the service notification", service.getActiveNotifications(arrayOf(key)).isNotEmpty())
            assertFalse("MIUI service placeholder leaked into the inbox", items.any { it.key == key })
            assertFalse(MyNotificationListenerService.activeNotifications.value.any { it.key == key })
            assertTrue(items.any { it.key == blank.key })
            assertTrue(MyNotificationListenerService.activeNotifications.value.any { it.key == blank.key })
        }
        checkRows()
        post("mail", 128, "--es title VisibleUpdate")
        await { fixtures().any { it.key == blank.key && it.title == "VisibleUpdate" } }
        checkRows()
        post("mail", 128, "--es operation remove")
        await { fixtures().none { it.key == blank.key } }
        assertFalse(MyNotificationListenerService.snapshot.value.items.any { it.key == key })
    }

    @Test fun groupsAcrossAppsUpdatesAndDismissal() = runBlocking {
        post("mail", 1, "--es group mail --es title First")
        post("mail", 2, "--es group mail --es title Second")
        post("mail", 3, "--es group mail --es kind summary")
        post("chat", 1, "--es title Chat")
        await { fixtures().size == 4 }
        assertEquals(3, notificationChildren(fixtures()).size)
        assertEquals(2, notificationChildren(fixtures()).map { it.appId }.distinct().size)
        val before = fixtures().first { it.title == "First" }
        post("mail", 1, "--es group mail --es title Updated")
        await { fixtures().any { it.title == "Updated" } }
        assertEquals("changed", MyNotificationListenerService.act(before.key, before.revision, "dismiss", MyNotificationListenerService.snapshot.value.sessionId))
        val current = fixtures().first { it.title == "Updated" }
        assertEquals("requested", MyNotificationListenerService.act(current.key, current.revision, "dismiss", MyNotificationListenerService.snapshot.value.sessionId))
        await { fixtures().none { it.key == current.key } }
        assertTrue(fixtures().any { it.title == "Second" })
        assertTrue(fixtures().any { it.title == "Chat" })
    }
    @Test fun ongoingCannotBeDismissedAndApi24SnoozeIsUnavailable() = runBlocking {
        post("mail", 4, "--es kind ongoing --es title Protected")
        await { fixtures().any { it.title == "Protected" } }
        val item = fixtures().first { it.title == "Protected" }
        assertEquals("protected", MyNotificationListenerService.act(item.key, item.revision, "dismiss", MyNotificationListenerService.snapshot.value.sessionId))
        if (android.os.Build.VERSION.SDK_INT < 26) assertEquals("unavailable", MyNotificationListenerService.act(item.key, item.revision, "snooze", MyNotificationListenerService.snapshot.value.sessionId))
    }
    @Test fun priorityIsLocalAndContentNeverEntersConfiguration() = runBlocking {
        post("chat", 8, "--es title PrivateSentinel")
        await { fixtures().any { it.title == "PrivateSentinel" } }
        val item = fixtures().first { it.title == "PrivateSentinel" }
        assertTrue(NotificationPreferences.update { it.copy(pinned = setOf(item.appId)) })
        assertTrue(item.appId in NotificationPreferences.state.value.pinned)
        assertTrue(fixtures().any { it.key == item.key })
        assertFalse(context.getSharedPreferences("notification_configuration", 0).getString("config", "")!!.contains("PrivateSentinel"))
    }

    @Test @SdkSuppress(minSdkVersion = 26)
    fun homeStateReleasesFullNotificationAfterReconciliation() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val channel = "retention-test"
        val id = 70419
        val title = "Retention${System.nanoTime()}"
        manager.createNotificationChannel(android.app.NotificationChannel(
            channel, "Retention test", android.app.NotificationManager.IMPORTANCE_LOW
        ))
        try {
            val extras = android.os.Bundle().apply { putByteArray("unused", ByteArray(96 * 1024)) }
            manager.notify(id, android.app.Notification.Builder(context, channel)
                .setContentTitle(title)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setCustomContentView(android.widget.RemoteViews("android", android.R.layout.simple_list_item_1))
                .addExtras(extras)
                .build())
            await { MyNotificationListenerService.snapshot.value.items.any { it.title == title } }
            val item = MyNotificationListenerService.snapshot.value.items.first { it.title == title }
            await { MyNotificationListenerService.activeNotifications.value.any { it.key == item.key } }
            val retained = MyNotificationListenerService.activeNotifications.value.single { it.key == item.key }
            assertEquals(context.packageName, retained.packageName)
            assertNotNull(retained.smallIcon)
            assertFalse("Home should not retain Android's entire notification payload",
                android.service.notification.StatusBarNotification::class.java.isInstance(retained))
            assertFalse("An icon entry must not wrap the original payload",
                retained.javaClass.declaredFields.any {
                    it.type == android.service.notification.StatusBarNotification::class.java ||
                        it.type == android.app.Notification::class.java
                })
        } finally {
            manager.cancel(id)
            manager.deleteNotificationChannel(channel)
        }
    }

    @Test fun burstReconcilesToLatestRecordAndAccessLossClearsLiveData() {
        post("chat", 9, "--ei updates 100 --es title Burst")
        await { fixtures().any { it.title == "Burst" } }
        // Android rate-limits source updates; its rejected posts are not listener events.
        Thread.sleep(2500)
        post("chat", 9, "--es title Burst --es text StableFinal")
        await { fixtures().any { it.title == "Burst" && it.text == "StableFinal" } }
        assertEquals(1, notificationChildren(fixtures()).size)
        val previousItem = fixtures().single()
        val previousSession = MyNotificationListenerService.snapshot.value.sessionId
        val component = "${context.packageName}/com.jeerovan.comfer.MyNotificationListenerService"
        val remaining = originalAccess.split(':').filter { it.isNotBlank() && it != component }.joinToString(":")
        if (android.os.Build.VERSION.SDK_INT >= 27) shell("cmd notification disallow_listener $component")
        else if (remaining.isEmpty()) shell("settings delete secure enabled_notification_listeners")
        else shell("settings put secure enabled_notification_listeners $remaining")
        await { MyNotificationListenerService.snapshot.value.items.isEmpty() && MyNotificationListenerService.snapshot.value.health != ListenerHealth.CONNECTED }
        if (android.os.Build.VERSION.SDK_INT >= 27) shell("cmd notification allow_listener $component")
        else shell("settings put secure enabled_notification_listeners ${(originalAccess.split(':').filter { it.isNotBlank() } + component).distinct().joinToString(":")}")
        await { MyNotificationListenerService.snapshot.value.health == ListenerHealth.CONNECTED && fixtures().any { it.key == previousItem.key } }
        assertEquals("unavailable", runBlocking {
            MyNotificationListenerService.act(previousItem.key, previousItem.revision, "dismiss", previousSession)
        })
    }

    @Test @SdkSuppress(minSdkVersion = 27)
    fun revokingAccessClearsLiveDataWhilePostedContentIsStillLoading() {
        post("chat", 19, "--ei updates 100 --es title Burst")
        await { fixtures().any { it.title == "Burst" } }
        val previous = fixtures().first { it.title == "Burst" }
        val session = MyNotificationListenerService.snapshot.value.sessionId
        val service = MyNotificationListenerService::class.java.getDeclaredField("connectedService")
            .apply { isAccessible = true }.get(null) as MyNotificationListenerService
        val delayed = service.getActiveNotifications(arrayOf(previous.key)).single().clone()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Android parcels real notification text. Deliver a controlled slow read at the
        // same callback boundary, on the listener that Android bound for this test.
        delayed.notification.extras.putCharSequence(android.app.Notification.EXTRA_TITLE,
            object : CharSequence by "Delayed" {
                override fun toString(): String {
                    entered.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                    return "Delayed"
                }
            })
        val component = "${context.packageName}/com.jeerovan.comfer.MyNotificationListenerService"
        try {
            instrumentation.runOnMainSync { service.onNotificationPosted(delayed) }
            assertTrue("Worker reached the pending notification read", entered.await(5, TimeUnit.SECONDS))
            shell("cmd notification disallow_listener $component")
            val deadline = android.os.SystemClock.elapsedRealtime() + 2000
            while (MyNotificationListenerService.snapshot.value.items.isNotEmpty() &&
                android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(20)
            assertTrue("Revocation must clear the inbox before the pending read finishes",
                MyNotificationListenerService.snapshot.value.items.isEmpty())
            assertTrue(MyNotificationListenerService.activeNotifications.value.isEmpty())
        } finally {
            release.countDown()
        }
        shell("cmd notification allow_listener $component")
        await { MyNotificationListenerService.snapshot.value.sessionId != session && fixtures().any { it.key == previous.key } }
        assertEquals("Burst", fixtures().single { it.key == previous.key }.title)
        assertEquals("unavailable", runBlocking { MyNotificationListenerService.act(previous.key, previous.revision, "dismiss", session) })
    }

    @androidx.annotation.RequiresApi(26)
    private suspend fun monitorFallback(app: String, onLaunch: () -> Unit, checkOutcome: suspend () -> Unit) {
        val launches = java.util.concurrent.atomic.AtomicInteger()
        val monitor = object : android.app.Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: android.content.Intent): android.app.Instrumentation.ActivityResult? {
                if (intent.component?.packageName == app) {
                    launches.incrementAndGet()
                    onLaunch()
                }
                return null
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            checkOutcome()
            assertEquals("Fallback should launch exactly once", 1, launches.get())
        } finally {
            instrumentation.removeMonitor(monitor)
            if (launches.get() > 0) shell("input keyevent 4")
        }
    }

    @Test @SdkSuppress(minSdkVersion = 26)
    fun expiredOpenLeavesMainResponsiveDuringFallbackLaunch() = runBlocking {
        post("mail", 125, "--es kind expired --es title PendingFallback")
        await { fixtures().any { it.title == "PendingFallback" } }
        val item = fixtures().single { it.title == "PendingFallback" }
        val responsive = java.util.concurrent.atomic.AtomicBoolean()
        monitorFallback(item.app, onLaunch = {
            // Hold the real launch at the framework boundary until Main handles another
            // message, capped at one second.
            val heartbeat = CountDownLatch(1)
            android.os.Handler(android.os.Looper.getMainLooper()).post { heartbeat.countDown() }
            responsive.set(heartbeat.await(1, TimeUnit.SECONDS))
        }) {
            assertEquals("app_open_requested", MyNotificationListenerService.act(item.key, item.revision, "open", MyNotificationListenerService.snapshot.value.sessionId))
            await { fixtures().none { it.key == item.key } }
            assertTrue("Main stalled during fallback launch", responsive.get())
        }
    }

    @Test @SdkSuppress(minSdkVersion = 26)
    fun callerCancellationAfterFallbackStartsStillDismissesOnce() = runBlocking {
        post("mail", 126, "--es kind expired --es title CommittedFallback")
        await { fixtures().any { it.title == "CommittedFallback" } }
        val item = fixtures().single { it.title == "CommittedFallback" }
        val session = MyNotificationListenerService.snapshot.value.sessionId
        val request = async(start = CoroutineStart.LAZY) {
            MyNotificationListenerService.act(item.key, item.revision, "open", session)
        }
        monitorFallback(item.app, onLaunch = { request.cancel() }) {
            request.join()
            assertTrue(request.isCancelled)
            await { fixtures().none { it.key == item.key } }
        }
    }

    @Test @SdkSuppress(minSdkVersion = 27)
    fun disconnectDuringFallbackDoesNotWaitForLaunchOrDismissOnRebind() = runBlocking {
        post("mail", 127, "--es kind expired --es title DisconnectFallback")
        await { fixtures().any { it.title == "DisconnectFallback" } }
        val item = fixtures().single { it.title == "DisconnectFallback" }
        val session = MyNotificationListenerService.snapshot.value.sessionId
        val component = "${context.packageName}/com.jeerovan.comfer.MyNotificationListenerService"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            monitorFallback(item.app, onLaunch = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }) {
                val request = async(Dispatchers.Default) {
                    MyNotificationListenerService.act(item.key, item.revision, "open", session)
                }
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    shell("cmd notification disallow_listener $component")
                    kotlinx.coroutines.withTimeout(3_000) {
                        while (MyNotificationListenerService.snapshot.value.items.isNotEmpty()) kotlinx.coroutines.delay(20)
                    }
                    assertFalse(request.isCompleted)
                    assertTrue(MyNotificationListenerService.activeNotifications.value.isEmpty())
                } finally {
                    release.countDown()
                }
                assertEquals("opened_dismiss_failed", request.await())
            }
        } finally {
            shell("cmd notification allow_listener $component")
        }
        await { MyNotificationListenerService.snapshot.value.sessionId != session && fixtures().any { it.key == item.key } }
        assertEquals("unavailable", MyNotificationListenerService.act(item.key, item.revision, "dismiss", session))
    }

    @Test fun expiredOpenFallsBackToAppThenDismissesNotification() = runBlocking {
        post("mail", 12, "--es kind expired --es title Expired")
        await { fixtures().any { it.title == "Expired" } }
        val item = fixtures().first { it.title == "Expired" }
        assertEquals("app_open_requested", MyNotificationListenerService.act(item.key, item.revision, "open", MyNotificationListenerService.snapshot.value.sessionId))
        shell("input keyevent 4")
        await { fixtures().none { it.key == item.key } }
    }

    @Test fun successfulOpenDismissesAndRetainsEligibleHistory() = runBlocking {
        NotificationHistory.initialize(context)
        val title = "SavedOpen${System.nanoTime()}"
        NotificationPreferences.update { it.copy(historyEnabled = true, historySince = System.currentTimeMillis(), historyExcludedApps = emptySet()) }
        try {
            post("mail", 46, "--es title $title --es text SavedBody")
            await { fixtures().any { it.title == title } && NotificationHistory.records.value.any { it.title == title } }
            val item = fixtures().first { it.title == title }
            val copy = NotificationHistory.records.value.first { it.title == title }
            assertTrue(savedNotificationsMatching(listOf(copy), "", MyNotificationListenerService.snapshot.value.items).isEmpty())
            assertEquals("requested", MyNotificationListenerService.act(item.key, item.revision, "open", MyNotificationListenerService.snapshot.value.sessionId))
            await { fixtures().none { it.key == item.key } }
            assertTrue(savedNotificationsMatching(NotificationHistory.records.value, "", MyNotificationListenerService.snapshot.value.items).any { it.id == copy.id })
            shell("input keyevent 4")
            Unit
        } finally {
            NotificationHistory.refresh()
            NotificationHistory.records.value.filter { it.title == title }.forEach { NotificationHistory.delete(it.id) }
        }
    }

    @Test fun savedCopyOpensFixtureAndRemainsAfterReturn() = runBlocking {
        NotificationHistory.initialize(context)
        val title = "SavedLaunch${System.nanoTime()}"
        NotificationPreferences.update { it.copy(historyEnabled = true, historySince = System.currentTimeMillis(), chronological = true, historyExcludedApps = emptySet()) }
        fun fixtureVisible() = shell("dumpsys activity activities").lineSequence().any {
            ("mResumedActivity:" in it || "topResumedActivity=" in it) &&
                "com.jeerovan.fixtures.mail/" in it && "FixtureActivity" in it
        }
        try {
            post("mail", 49, "--es title $title --es text SavedBody")
            await { fixtures().any { it.title == title } && NotificationHistory.records.value.any { it.title == title } }
            val copy = NotificationHistory.records.value.first { it.title == title }
            post("mail", 49, "--es operation clear")
            await { fixtures().none { it.title == title } }
            androidx.test.core.app.ActivityScenario.launch(NotificationInboxActivity::class.java).use {
                compose.onNodeWithTag("saved-tab").performClick()
                val tag = "saved-copy:${copy.id}"
                val list = compose.onNodeWithTag("notification-inbox-list")
                list.performScrollToNode(hasTestTag(tag))
                compose.onNodeWithTag(tag).performClick()
                compose.waitUntil(15_000) { fixtureVisible() }
                shell("input keyevent 4")
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("saved-tab").fetchSemanticsNodes().isNotEmpty() }
                list.performScrollToNode(hasTestTag(tag))
                compose.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled()
                assertTrue(NotificationHistory.records.value.contains(copy))
            }
        } finally {
            if (fixtureVisible()) shell("input keyevent 4")
            NotificationHistory.records.value.filter { it.title == title }.forEach { NotificationHistory.delete(it.id) }
        }
    }

    @Test fun historyMoreActionsOpensSavedRuleEditorAndReturnsToSelection() = runBlocking {
        NotificationHistory.initialize(context)
        val title = "HistoryRule${System.nanoTime()}"
        NotificationPreferences.update { it.copy(historyEnabled = true, historySince = System.currentTimeMillis(), historyExcludedApps = emptySet()) }
        try {
            post("mail", 48, "--es title $title --es text SavedRuleBody")
            await { fixtures().any { it.title == title } && NotificationHistory.records.value.any { it.title == title } }
            val item = fixtures().first { it.title == title }
            MyNotificationListenerService.act(item.key, item.revision, "dismiss", MyNotificationListenerService.snapshot.value.sessionId)
            await { fixtures().none { it.key == item.key } }
            val copy = NotificationHistory.records.value.first { it.title == title }
            compose.setContent { MaterialTheme { NotificationInbox(onBack = {}) } }
            compose.onNodeWithTag("saved-tab").performClick()
            val list = compose.onNodeWithTag("notification-inbox-list")
            list.performScrollToNode(hasTestTag("saved-search"))
            compose.onNodeWithTag("saved-search").performTextInput(title)
            shell("input keyevent 4") // close keyboard
            list.performScrollToNode(hasTestTag("saved-copy:${copy.id}"))
            compose.onNodeWithTag("saved-copy:${copy.id}").performTouchInput { longClick() }
            compose.onNodeWithText("More actions").performClick()
            compose.onNodeWithTag("notification-app-actions").assertExists()
            list.performScrollToNode(hasText(context.getString(R.string.notification_protect)))
            compose.onNodeWithText(context.getString(R.string.notification_protect)).assertExists()
            list.performScrollToNode(hasText(context.getString(R.string.notification_sound_settings)))
            compose.onNodeWithText(context.getString(R.string.notification_sound_settings)).assertExists()
            list.performScrollToNode(hasText("Create content rule"))
            compose.onNodeWithText("Create content rule").performClick()
            list.performScrollToNode(hasText("Saved notification reference"))
            compose.onNodeWithText("Saved notification reference").assertIsDisplayed()
            shell("input keyevent 4")
            compose.waitForIdle()
            compose.onNodeWithText("Create content rule").assertExists()
            shell("input keyevent 4")
            compose.waitForIdle()
            compose.onNodeWithTag("saved-select:${copy.id}").assertIsOn()
            compose.onNodeWithTag("saved-selected-actions").assertIsDisplayed()
            compose.onNodeWithText("More actions").performClick()
            list.performScrollToNode(hasText(context.getString(R.string.notification_protect)))
            compose.onNodeWithText(context.getString(R.string.notification_protect)).performClick()
            compose.waitUntil(5000) { NotificationHistory.records.value.none { it.id == copy.id } }
            compose.onNodeWithTag("notification-app-actions").assertExists()
            list.performScrollToNode(hasText(context.getString(R.string.notification_unprotect)))
            compose.onNodeWithText(context.getString(R.string.notification_unprotect)).assertIsEnabled().performClick()
            compose.waitUntil(5000) { copy.appId !in NotificationPreferences.state.value.protectedApps }
            list.performScrollToNode(hasText("Create content rule"))
            compose.onNodeWithText("Create content rule").assertIsNotEnabled()
            list.performScrollToNode(hasText(context.getString(R.string.notification_sound_settings)))
            compose.onNodeWithText(context.getString(R.string.notification_sound_settings)).assertIsEnabled()
        } finally {
            NotificationHistory.refresh()
            NotificationHistory.records.value.filter { it.title == title }.forEach { NotificationHistory.delete(it.id) }
        }
        Unit
    }

    @Test fun failedOpenLeavesNotificationActive() = runBlocking {
        post("mail", 45, "--es kind expired --es title FailedOpen")
        await { fixtures().any { it.title == "FailedOpen" } }
        val item = fixtures().first { it.title == "FailedOpen" }
        post("mail", 0, "--es operation disable-launch")
        try {
            await { context.packageManager.getLaunchIntentForPackage(item.app) == null }
            assertEquals("unavailable", MyNotificationListenerService.act(item.key, item.revision, "open", MyNotificationListenerService.snapshot.value.sessionId))
            assertTrue(fixtures().any { it.key == item.key })
        } finally { post("mail", 0, "--es operation enable-launch") }
    }

    @Test fun openingProtectedNotificationLeavesItActive() = runBlocking {
        post("mail", 44, "--es kind ongoing --es title ProtectedOpen")
        await { fixtures().any { it.title == "ProtectedOpen" } }
        val item = fixtures().first { it.title == "ProtectedOpen" }
        assertTrue(MyNotificationListenerService.act(item.key, item.revision, "open", MyNotificationListenerService.snapshot.value.sessionId) in setOf("requested", "app_open_requested"))
        shell("input keyevent 4")
        assertTrue(fixtures().any { it.key == item.key })
    }

    @Test fun nativeSnoozeRemovesCurrentLiveItemWhenSupported() = runBlocking {
        if (android.os.Build.VERSION.SDK_INT < 26) return@runBlocking
        val id = (System.nanoTime() % Int.MAX_VALUE).toInt()
        post("chat", id, "--es title Snooze")
        await { fixtures().any { it.title == "Snooze" } }
        val item = fixtures().first { it.title == "Snooze" }
        assertEquals("requested", MyNotificationListenerService.act(item.key, item.revision, "snooze", MyNotificationListenerService.snapshot.value.sessionId))
        await { fixtures().none { it.key == item.key } }
        post("chat", id, "--es operation remove")
    }

    @Test fun longPressSelectsAndMultipleSelectionFiltersQuickActions() {
        post("mail", 23, "--es title GestureFixture")
        post("mail", 25, "--es title ProtectedFixture --es kind ongoing")
        await { fixtures().any { it.title == "GestureFixture" } && fixtures().any { it.title == "ProtectedFixture" } }
        val item = fixtures().first { it.title == "GestureFixture" }
        val protected = fixtures().first { it.title == "ProtectedFixture" }
        compose.setContent { MaterialTheme { NotificationInbox(onBack = {}, initialApp = item.appId) } }
        compose.onNodeWithTag("notification-inbox-list").performScrollToNode(hasText("GestureFixture"))
        val beforeSelection = compose.onNodeWithText("GestureFixture").getUnclippedBoundsInRoot()
        compose.onNodeWithText("GestureFixture").performTouchInput { longClick() }
        val afterSelection = compose.onNodeWithText("GestureFixture").getUnclippedBoundsInRoot()
        assertEquals(beforeSelection.left.value, afterSelection.left.value, .1f)
        assertEquals(beforeSelection.right.value, afterSelection.right.value, .1f)
        compose.onNodeWithTag("notification-selected-actions").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertDoesNotExist()
        compose.onNodeWithTag("notification-select-${item.key}", useUnmergedTree = true).assertIsOn()
        compose.onNodeWithText("More actions").assertIsDisplayed()
        compose.onNodeWithText("More actions").assertIsDisplayed()
        compose.onNodeWithTag("notification-inbox-list").performScrollToNode(hasText("ProtectedFixture"))
        compose.onNodeWithTag("notification-select-${protected.key}", useUnmergedTree = true).assertIsOff().performClick()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithTag("notification-select-${protected.key}", useUnmergedTree = true).assertIsOn()
        compose.onNodeWithText("More actions").assertDoesNotExist()
        compose.onNodeWithText("Snooze").assertDoesNotExist()
        compose.onNodeWithText("Dismiss selected").assertDoesNotExist()
        compose.onNodeWithTag("notification-select-${protected.key}", useUnmergedTree = true).performClick()
        compose.onNodeWithText("Cancel").assertDoesNotExist()
        compose.onNodeWithTag("notification-inbox-list").performScrollToNode(hasText("GestureFixture"))
        compose.onNodeWithTag("notification-select-${item.key}", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("notification-selected-actions").assertDoesNotExist()
        compose.onNodeWithTag("notification-select-${item.key}", useUnmergedTree = true).assertDoesNotExist()
        assertTrue(fixtures().any { it.key == item.key })
    }

    @Test fun freshSelectionClearsOldChangeWarningBeforeMoreActions() {
        post("mail", 47, "--es title SelectionOriginal --es text OriginalBody")
        await { fixtures().any { it.title == "SelectionOriginal" } }
        val item = fixtures().first { it.title == "SelectionOriginal" }
        compose.setContent { MaterialTheme { NotificationInbox(onBack = {}, initialApp = item.appId) } }
        val list = compose.onNodeWithTag("notification-inbox-list")
        list.performScrollToNode(hasText("SelectionOriginal"))
        compose.onNodeWithText("SelectionOriginal").performTouchInput { longClick() }
        compose.onNodeWithText("More actions").performClick()
        compose.onNodeWithTag("notification-app-actions").assertExists()
        compose.onNodeWithText("Create content rule").assertExists()
        post("mail", 47, "--es title SelectionUpdated --es text UpdatedBody")
        await { fixtures().any { it.title == "SelectionUpdated" } }
        val warning = context.getString(R.string.notification_changed)
        list.performScrollToNode(hasText(warning))
        compose.onNodeWithText(warning).assertIsDisplayed()
        compose.onNodeWithText("Create content rule").assertDoesNotExist()
        list.performScrollToNode(hasText("SelectionUpdated"))
        compose.onNodeWithText("SelectionUpdated").performTouchInput { longClick() }
        compose.onNodeWithText("More actions").performClick()
        compose.onNodeWithText(warning).assertDoesNotExist()
        compose.onNodeWithTag("notification-app-actions").assertExists()
        compose.onNodeWithText("Create content rule").assertExists()
        assertTrue(fixtures().any { it.title == "SelectionUpdated" })
    }

    @Test fun groupsUseCaretsAndCanCollapseWithoutLosingChildren() {
        runBlocking { NotificationPreferences.update { it.copy(chronological = false) } }
        post("mail", 27, "--es title GroupOne --es group g")
        post("mail", 28, "--es title GroupTwo --es group g")
        post("mail", 29, "--es kind summary --es group g")
        await { fixtures().size == 3 }
        val appId = fixtures().first().appId
        compose.setContent { MaterialTheme { NotificationInbox(onBack = {}, initialApp = appId) } }
        val header = "app-header:$appId"
        compose.onNodeWithTag("notification-inbox-list").performScrollToNode(hasTestTag(header))
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Fixture Mail").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Fixture Mail").assertIsDisplayed()
        compose.onNodeWithText("Collapse").assertDoesNotExist()
        compose.onNodeWithContentDescription("Collapse", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("group-expand:$appId").performClick()
        compose.onNodeWithText("GroupOne").assertDoesNotExist()
        compose.onNodeWithText("GroupTwo").assertDoesNotExist()
        compose.onNodeWithTag("group-expand:$appId").performClick()
        compose.onNodeWithTag("notification-inbox-list").performScrollToNode(hasText("GroupOne"))
        compose.onNodeWithText("GroupOne").assertIsDisplayed()
        assertEquals(3, fixtures().size)
    }

    @Test fun groupTitleSelectsCollapsedChildrenWithoutChangingExpansionOrOtherGroups() {
        post("mail", 40, "--es title SelectMailOne")
        post("mail", 41, "--es title SelectMailTwo")
        post("chat", 42, "--es title SelectChat")
        await { notificationChildren(fixtures()).size == 3 }
        runBlocking { NotificationPreferences.update { it.copy(chronological = false) } }
        val mail = fixtures().first { it.title == "SelectMailOne" }
        val chat = fixtures().first { it.title == "SelectChat" }
        compose.setContent { MaterialTheme { NotificationInbox(onBack = {}) } }
        val list = compose.onNodeWithTag("notification-inbox-list")
        list.performScrollToNode(hasText(mail.title))
        compose.onNodeWithText(mail.title).performTouchInput { longClick() }
        list.performScrollToNode(hasTestTag("group-expand:${mail.appId}"))
        compose.onNodeWithTag("group-expand:${mail.appId}").performClick()
        compose.onNodeWithText("SelectMailTwo").assertDoesNotExist()
        val mailGroup = compose.onNodeWithTag("group-select:${mail.appId}")
        mailGroup.performClick()
        list.performScrollToNode(hasTestTag("group-select:${mail.appId}"))
        compose.onNodeWithTag("group-select:${mail.appId}").assertIsOn()
        compose.onNodeWithText("SelectMailTwo").assertDoesNotExist()
        list.performScrollToNode(hasText(chat.title))
        compose.onNodeWithText(chat.title).performClick()
        list.performScrollToNode(hasTestTag("group-select:${mail.appId}"))
        compose.onNodeWithTag("group-select:${mail.appId}").performClick()
        list.performScrollToNode(hasTestTag("group-select:${mail.appId}"))
        compose.onNodeWithTag("group-select:${mail.appId}").assertIsOff()
        compose.onNodeWithText("More actions").assertIsDisplayed() // Chat remains selected.
        list.performScrollToNode(hasTestTag("group-select:${chat.appId}"))
        compose.onNodeWithTag("group-select:${chat.appId}").assertIsOn().performClick()
        compose.onNodeWithTag("notification-selected-actions").assertDoesNotExist()
        assertEquals(3, notificationChildren(fixtures()).size)
    }

    @Test fun ownedFocusRuleExpiresAfterElapsedDeadline() = runBlocking {
        val runtime = context.getSharedPreferences("notification_quiet_runtime", 0)
        org.junit.Assume.assumeTrue(runtime.getString("rule_id", null) == null)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val hadAccess = manager.isNotificationPolicyAccessGranted
        if (!hadAccess && android.os.Build.VERSION.SDK_INT >= 27) shell("cmd notification allow_dnd ${context.packageName}")
        val previousFilter = manager.currentInterruptionFilter
        try {
            NotificationPreferences.update { it.copy(paused = false, quietSchedule = QuietSchedule()) }
            assertTrue(NotificationQuietHours.focus(context, 1))
            await { manager.currentInterruptionFilter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL }
            assertTrue(runtime.edit().putLong("focus_elapsed", android.os.SystemClock.elapsedRealtime() - 1000).commit())
            assertTrue(NotificationQuietHours.reconcile(context))
            await { manager.currentInterruptionFilter == previousFilter }
            assertEquals(QuietHealth.OFF, NotificationQuietHours.state.value.health)
        } finally {
            NotificationQuietHours.reset(context)
            if (!hadAccess && android.os.Build.VERSION.SDK_INT >= 27) shell("cmd notification disallow_dnd ${context.packageName}")
        }
    }

    @Test fun focusCleanupPreservesOverlappingRule() = runBlocking {
        val runtime = context.getSharedPreferences("notification_quiet_runtime", 0)
        org.junit.Assume.assumeTrue("Do not disrupt an existing configured focus rule", runtime.getString("rule_id", null) == null)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val hadPolicyAccess = manager.isNotificationPolicyAccessGranted
        if (!hadPolicyAccess && android.os.Build.VERSION.SDK_INT >= 27) shell("cmd notification allow_dnd ${context.packageName}")
        assertTrue("Notification policy access is required for this emulator test", manager.isNotificationPolicyAccessGranted)
        val originalRules = manager.automaticZenRules.keys
        val originalFilter = manager.currentInterruptionFilter
        val unrelatedUri = android.net.Uri.parse("condition://${context.packageName}/test-preserved")
        val unrelated = manager.addAutomaticZenRule(android.app.AutomaticZenRule(
            "Unrelated test rule", android.content.ComponentName(context, ComferQuietConditionProvider::class.java),
            unrelatedUri, android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY, true,
        ))
        val before = originalRules + unrelated
        try {
            val condition = android.service.notification.Condition(unrelatedUri, "Unrelated test rule", android.service.notification.Condition.STATE_TRUE)
            if (android.os.Build.VERSION.SDK_INT >= 29) manager.setAutomaticZenRuleState(unrelated, condition)
            else {
                await { ComferQuietConditionProvider.instance != null }
                ComferQuietConditionProvider.instance!!.notifyCondition(condition)
            }
            await { manager.currentInterruptionFilter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL }
            val previousFilter = manager.currentInterruptionFilter
            NotificationPreferences.update { it.copy(paused = false, quietSchedule = QuietSchedule()) }
            assertTrue(NotificationQuietHours.focus(context, 1))
            await { manager.currentInterruptionFilter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL }
            val id = runtime.getString("rule_id", null)!!
            assertTrue(manager.automaticZenRules.keys.containsAll(before))
            assertTrue(manager.getAutomaticZenRule(id).isEnabled)
            // Simulate process recovery after a missed timer boundary, without waiting a minute.
            assertTrue(runtime.edit().putLong("focus_until", System.currentTimeMillis() - 1000)
                .putLong("focus_elapsed", android.os.SystemClock.elapsedRealtime() - 1000).commit())
            assertTrue(NotificationQuietHours.reconcile(context))
            await { NotificationQuietHours.state.value.health == QuietHealth.OFF && manager.currentInterruptionFilter == previousFilter }
            assertTrue(NotificationQuietHours.reset(context))
            assertEquals(before, manager.automaticZenRules.keys)
        } finally {
            NotificationQuietHours.reset(context)
            manager.removeAutomaticZenRule(unrelated)
            await { manager.currentInterruptionFilter == originalFilter }
            if (!hadPolicyAccess && android.os.Build.VERSION.SDK_INT >= 27) shell("cmd notification disallow_dnd ${context.packageName}")
        }
    }
}

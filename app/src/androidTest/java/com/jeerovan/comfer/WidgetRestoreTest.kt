package com.jeerovan.comfer

import android.appwidget.AppWidgetManager
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.ComferRepository
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** Run in the isolated QA package across real cold starts. Android, rather
 * than the fixture, must provide all binding and configuration results. */
class WidgetRestoreTest {
    @Test fun releaseDisposableDinoBindings() = runBlocking<Unit> {
        val ids = InstrumentationRegistry.getArguments().getString("discardDinoIds")
        assumeTrue(!ids.isNullOrBlank())
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ComferApp
        check(app.packageName == "com.jeerovan.comfer.privacyqa" && BuildConfig.DEBUG)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        check(ComferRepository.snapshot(app).widgetPlacements.all {
            Json.decodeFromString<List<PersistableBoundWidget>>(it.widgetsJson).isEmpty()
        })
        val manager = AppWidgetManager.getInstance(app)
        val hosts = with(app.widgetHostManager) { listOf(mainHost, leftHost, rightHost) }
        check(android.os.Build.VERSION.SDK_INT >= 26)
        val targets = ids!!.split(",").map { value ->
            val id = value.toInt()
            val host = hosts.single { id in it.appWidgetIds }
            val component = requireNotNull(manager.getAppWidgetInfo(id)).provider
            check(component.packageName == "com.android.chrome" && component.className.endsWith("ProviderDino"))
            host to id
        }
        targets.forEach { (host, id) ->
            host.deleteAppWidgetId(id)
            check(id !in host.appWidgetIds)
        }
    }

    @Test fun resetFixtureOverride() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("widgetPhase") == "cleanup")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(app.packageName == "com.jeerovan.comfer.privacyqa" && BuildConfig.DEBUG)
        val provider = android.content.ComponentName(app.packageName, "com.jeerovan.comfer.RestoreFixtureProvider")
        val manager = app.packageManager
        manager.setComponentEnabledSetting(provider, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            android.content.pm.PackageManager.DONT_KILL_APP)
        check(manager.getComponentEnabledSetting(provider) == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
    }

    @Test fun restoredPage() = runBlocking<Unit> {
        val phase = InstrumentationRegistry.getArguments().getString("widgetPhase")
        assumeTrue(phase in listOf("install", "cancel", "bound", "available", "dismissed", "configured", "interrupted", "resumed", "sides"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ComferApp
        check(app.packageName == "com.jeerovan.comfer.privacyqa" && BuildConfig.COMFER_LAYOUT_SYNC)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val manager = AppWidgetManager.getInstance(app)
        val provider = manager.installedProviders.single {
            it.provider.packageName == "com.android.chrome" && it.provider.className.endsWith("ProviderDino")
        }.provider
        val center = "widgets_center"
        val left = "widgets_prefs_left"
        val right = "widgets_prefs_right"
        val late = android.content.ComponentName(app.packageName, "com.jeerovan.comfer.RestoreFixtureProvider")
        if (phase == "available") {
            // Update the fixture APK in place with -PrestoreWidgetFixture=true.
            // Enabling a receiver alone does not refresh every OEM widget service.
            withTimeout(15000) {
                while (manager.installedProviders.none { it.provider == late }) kotlinx.coroutines.delay(200)
            }
        }
        val incoming = listOf(
            LauncherLayout.Placement("a".repeat(64), center, provider.packageName, provider.className, 0, 1, 4, 3),
            LauncherLayout.Placement("b".repeat(64), center, late.packageName, late.className, 4, 1, 5, 3),
            LauncherLayout.Placement("c".repeat(64), left, provider.packageName, provider.className, 1, 3, 4, 3),
            LauncherLayout.Placement("d".repeat(64), right, provider.packageName, provider.className, 1, 2, 4, 3)
        )
        if (phase == "install") {
            val layout = LauncherLayout.capture(ComferRepository.snapshot(app), mapOf(
                "custom_widgets" to "true", "left_swipe_widgets" to "true", "right_swipe_widgets" to "true"
            ), "", "fixture").copy(widgets = incoming)
            LauncherLayoutActivation.install(app, "synthetic-widget-home",
                LauncherLayoutExchange.Staged(UUID.randomUUID().toString(), layout, false), null) {}
        }
        val room = ComferRepository.snapshot(app)
        check(LauncherLayout.capture(room, emptyMap(), "", "new-device").widgets == incoming)
        val entries = room.widgetPlacements.associate { row ->
            row.slot to Json.decodeFromString<List<PersistableBoundWidget>>(row.widgetsJson)
        }
        val rows = entries.getValue(center)
        val ready = phase !in listOf("cancel", "install", "sides", "interrupted", "resumed")
        check(rows.size == 2)
        if (phase == "configured") {
            val id = rows.last().widgetId
            check(!rows.last().pending && id > 0 && manager.getAppWidgetInfo(id)?.provider == late)
            check(manager.getAppWidgetIds(late).toList() == listOf(id))
        } else {
            check(rows.last().pending && rows.last().widgetId == 0)
            check(manager.getAppWidgetIds(late).isEmpty())
        }
        check(rows.first().pending == !ready)
        if (ready) {
            val id = rows.first().widgetId
            check(id > 0 && manager.getAppWidgetInfo(id)?.provider == provider)
            if (android.os.Build.VERSION.SDK_INT >= 26) check(app.widgetHostManager.mainHost.appWidgetIds.count { it == id } == 1)
        } else check(rows.first().widgetId == 0)
        val sideRows = listOf(entries.getValue(left).single(), entries.getValue(right).single())
        val hosts = app.widgetHostManager
        if (phase == "sides") {
            check(android.os.Build.VERSION.SDK_INT >= 26)
            sideRows.zip(listOf(hosts.leftHost, hosts.rightHost)).forEach { (widget, host) ->
                check(!widget.pending && widget.widgetId > 0)
                check(host.appWidgetIds.toList() == listOf(widget.widgetId))
                check(manager.getAppWidgetInfo(widget.widgetId)?.provider == provider)
            }
        } else {
            check(sideRows.all { it.pending })
            if (phase == "resumed") {
                check(sideRows.all { it.widgetId == 0 }) { "Unbound ID remained after Home resumed" }
                check(android.os.Build.VERSION.SDK_INT >= 26)
                check(hosts.leftHost.appWidgetIds.isEmpty() && hosts.rightHost.appWidgetIds.isEmpty())
            }
            if (phase == "interrupted") {
                val pending = sideRows.single { it.widgetId > 0 }
                check(manager.getAppWidgetInfo(pending.widgetId) == null)
            }
        }
    }
}

package com.jeerovan.comfer

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.room.withTransaction
import com.jeerovan.comfer.data.ComferDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Only a tap starts this non-exported activity. The provider, page and
 * coordinates come from the activated Home, never from a result intent. */
class WidgetRestoreActivity : ComponentActivity() {
    private val slot by lazy { requireNotNull(intent.getStringExtra("slot")) }
    private val portableId by lazy { requireNotNull(intent.getStringExtra("placement")) }
    private val hosts get() = (application as ComferApp).widgetHostManager
    private val manager get() = hosts.appWidgetManager
    private val host: AppWidgetHost get() = when (slot) {
        "widgets_center" -> hosts.mainHost
        "widgets_prefs_left" -> hosts.leftHost
        "widgets_prefs_right" -> hosts.rightHost
        else -> error("Unknown widget page")
    }
    private var localId = 0
    private var waiting = 0
    private var scope: String? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        activeSetups.incrementAndGet()
        localId = state?.getInt("allocated") ?: 0
        waiting = state?.getInt("waiting") ?: 0
        scope = state?.getString("scope")
        if (waiting == 0) runStep { begin() }
    }

    override fun onDestroy() {
        activeSetups.decrementAndGet()
        super.onDestroy()
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putInt("allocated", localId)
        out.putInt("waiting", waiting)
        out.putString("scope", scope)
        super.onSaveInstanceState(out)
    }

    private fun runStep(action: suspend () -> Unit) {
        lifecycleScope.launch {
            try {
                StartupCoordinator.awaitReady()
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The next tap can resume the same row after an interrupted dialog.
                Toast.makeText(this@WidgetRestoreActivity, R.string.could_not_load_widget, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    /** Compare both the active workspace and the allocation. An old result
     * cannot complete a different widget or append a second copy. */
    private suspend fun placement(
        change: ((PersistableBoundWidget) -> PersistableBoundWidget)? = null,
    ): PersistableBoundWidget {
        val db = ComferDatabase.get(this)
        return db.withTransaction {
            val active = requireNotNull(db.placementDao().current()).scope
            if (scope == null) scope = active
            check(scope == active)
            val page = requireNotNull(db.widgetPlacementDao().get(slot))
            val rows = Json.decodeFromString<List<PersistableBoundWidget>>(page.widgetsJson)
            val row = rows.single { it.portableId == portableId }
            if (change == null) return@withTransaction row
            check(row.widgetId == localId)
            val updated = change(row)
            db.widgetPlacementDao().upsert(page.copy(widgetsJson = Json.encodeToString(
                rows.map { if (it.portableId == portableId) updated else it }
            )))
            updated
        }
    }

    private suspend fun begin() {
        val row = placement()
        val component = ComponentName(row.providerPackage, row.providerClass)
        val provider = manager.installedProviders.firstOrNull { it.provider == component }
        if (provider == null || WidgetInflationGuard.isKnownUnsafe(component.flattenToShortString())) {
            Toast.makeText(this, if (provider == null) R.string.ui_app_not_found
                else R.string.widget_provider_unsupported, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        localId = row.widgetId
        val existing = if (localId > 0) manager.getAppWidgetInfo(localId) else null
        if (existing != null) {
            check(existing.provider == component)
            if (row.pending) configure(existing) else finish()
            return
        }
        // An interrupted permission dialog may leave an unbound allocation.
        if (localId > 0 && row.pending) host.deleteAppWidgetId(localId)
        val fresh = host.allocateAppWidgetId()
        try {
            withContext(NonCancellable) {
                placement { it.copy(widgetId = fresh, pending = true) }
                localId = fresh
            }
        } catch (failure: Exception) {
            if (localId != fresh) host.deleteAppWidgetId(fresh)
            throw failure
        }
        if (manager.bindAppWidgetIdIfAllowed(fresh, component)) {
            configure(provider)
        } else {
            waiting = BIND
            startActivityForResult(Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, fresh)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, component), BIND)
        }
    }

    private suspend fun configure(info: AppWidgetProviderInfo) {
        if (info.configure == null) {
            complete()
        } else {
            waiting = CONFIGURE
            host.startAppWidgetConfigureActivityForResult(this, localId, 0, CONFIGURE, null)
        }
    }

    private suspend fun complete() {
        val info = requireNotNull(manager.getAppWidgetInfo(localId))
        placement { row ->
            check(row.pending && info.provider == ComponentName(row.providerPackage, row.providerClass))
            row.copy(pending = false)
        }
        finish()
    }

    @Deprecated("Android widget host uses request codes")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != waiting || localId <= 0 || waiting == 0) return
        waiting = 0
        runStep {
            val row = placement()
            check(row.pending && row.widgetId == localId)
            if (resultCode != Activity.RESULT_OK) {
                host.deleteAppWidgetId(localId)
                placement { it.copy(widgetId = 0) }
                Toast.makeText(this@WidgetRestoreActivity, R.string.widget_binding_cancelled, Toast.LENGTH_SHORT).show()
                finish()
            } else {
                check((data?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, localId) ?: localId) == localId)
                val provider = requireNotNull(manager.getAppWidgetInfo(localId))
                check(provider.provider == ComponentName(row.providerPackage, row.providerClass))
                if (requestCode == BIND) configure(provider) else complete()
            }
        }
    }

    companion object {
        private val activeSetups = java.util.concurrent.atomic.AtomicInteger()

        // Android 10 can fail accessibility queries for the entire launcher
        // while a host owns an allocation without a provider. Reclaim it on
        // return to Home, even if the user never taps this placeholder again.
        internal suspend fun reclaimInterruptedBindings(app: ComferApp): Boolean {
            if (activeSetups.get() != 0) return false
            val db = ComferDatabase.get(app)
            val hosts = app.widgetHostManager
            return db.withTransaction {
                val dao = db.widgetPlacementDao()
                for (page in dao.getAll()) {
                    val host = when (page.slot) {
                        "widgets_center" -> hosts.mainHost
                        "widgets_prefs_left" -> hosts.leftHost
                        "widgets_prefs_right" -> hosts.rightHost
                        else -> continue
                    }
                    val rows = Json.decodeFromString<List<PersistableBoundWidget>>(page.widgetsJson)
                    val updated = rows.map { row ->
                        if (!row.pending || row.portableId == null || row.widgetId <= 0 ||
                            activeSetups.get() != 0 ||
                            hosts.appWidgetManager.getAppWidgetInfo(row.widgetId) != null
                        ) return@map row
                        host.deleteAppWidgetId(row.widgetId)
                        row.copy(widgetId = 0)
                    }
                    if (updated != rows) {
                        dao.upsert(page.copy(widgetsJson = Json.encodeToString(updated)))
                    }
                }
                activeSetups.get() == 0
            }
        }

        private const val BIND = 301
        private const val CONFIGURE = 302
        internal fun open(context: Context, slot: String, id: String) {
            context.startActivity(Intent(context, WidgetRestoreActivity::class.java)
                .putExtra("slot", slot).putExtra("placement", id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
    }
}

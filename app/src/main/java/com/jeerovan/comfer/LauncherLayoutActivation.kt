package com.jeerovan.comfer

import android.content.Context
import androidx.room.withTransaction
import com.jeerovan.comfer.data.ComferDatabase
import com.jeerovan.comfer.notifications.NotificationPreferences
import com.jeerovan.comfer.notifications.NotificationQuietHours
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Room's active revision is the commit record for an incoming Home. The
 * encrypted undo file belongs to this installation's current Home only. */
internal object LauncherLayoutActivation {
    const val LOCAL_LOCALE = "local_home_locale"
    const val PENDING_LOCALE = "pending_home_locale"
    val changes = MutableStateFlow(0L)
    private fun journal(context: Context): BillingSessionFile {
        val name = "home-activation." + LauncherHomes.active(context)
        return BillingSessionFile(context, name, name)
    }

    private suspend fun NotificationPreferences.BackupAccess.finish(
        context: Context, disk: BillingSessionFile, record: JSONObject,
    ) {
        val active = ComferDatabase.get(context).placementDao().current()
        if (active?.scope != record.getString("scope") || active.revision != record.getString("revision")) {
            val before = record.getJSONObject("previous")
            val values = before.keys().asSequence().associateWith(before::getString)
            val keys = record.optJSONArray("keys")
            if (keys == null) PreferenceManager.patchHome(context, values)
            else PreferenceManager.patchHome(context, values, (0 until keys.length()).map(keys::getString).toSet())
            rollback(record.getString("notifications"))
            if (record.has("asset")) {
                val file = File(context.filesDir, record.getString("asset"))
                check(!file.exists() || file.delete())
            }
        } else {
            (record.opt("selection") as? String)?.let { LauncherWallpaper.acknowledgeSelection(context, it) }
            val retired = record.optJSONArray("retired")
            if (retired != null && retired.length() > 0) {
                val hosts = (context.applicationContext as ComferApp).widgetHostManager
                for (i in 0 until retired.length()) {
                    val item = retired.getJSONObject(i)
                    val host = when (item.getString("slot")) {
                        "widgets_center" -> hosts.mainHost
                        "widgets_prefs_left" -> hosts.leftHost
                        "widgets_prefs_right" -> hosts.rightHost
                        else -> continue
                    }
                    host.deleteAppWidgetId(item.getInt("id"))
                }
            }
        }
        disk.clear()
    }

    suspend fun recover(context: Context) {
        val disk = journal(context)
        val record = disk.read() ?: return
        NotificationPreferences.withBackupAccess(context) { finish(context, disk, record) }
        NotificationQuietHours.reconcile(context)
    }

    suspend fun install(context: Context, scope: String, staged: LauncherLayoutExchange.Staged,
                        image: ByteArray?, retiredScope: String? = null, verify: () -> Unit) {
        val home = staged.home
        require(!staged.seeded && (image == null) == (home.wallpaper == null))
        val placements = home.pendingWidgetRows()
        val db = ComferDatabase.get(context)
        WallpaperWorkCoordinator.runExclusive {
            NotificationPreferences.withBackupAccess(context) {
                val disk = journal(context)
                disk.read()?.let { finish(context, disk, it) }
                check(db.placementDao().current()?.scope == retiredScope)
                verify()
                val before = localPreferences(context)
                val file = image?.let { File(context.filesDir, "local-" + UUID.randomUUID() + ".image") }
                val record = JSONObject().put("scope", scope).put("revision", staged.revision)
                    .put("asset", file?.name).put("notifications", snapshot())
                    .put("previous", JSONObject(before.filterKeys { it in LauncherLayout.restoredKeys || it == PENDING_LOCALE || it == LOCAL_LOCALE }))
                disk.write(record)
                check(disk.read()?.getString("revision") == staged.revision)
                try {
                    if (file != null) {
                        check(file.createNewFile())
                        file.outputStream().use { output -> output.write(requireNotNull(image)); output.fd.sync() }
                    }
                    val values = home.restoredPreferences(before, file?.absolutePath) + mapOf(PENDING_LOCALE to home.locale, LOCAL_LOCALE to home.locale)
                    db.withTransaction {
                        check(db.placementDao().current()?.scope == retiredScope)
                        verify()
                        if (retiredScope != null) db.placementDao().clear()
                        LauncherPlacementStore.activate(context, scope, staged.revision, home.apps)
                        db.widgetPlacementDao().deleteAll()
                        db.widgetPlacementDao().upsertAll(placements)
                        PreferenceManager.patchHome(context, values)
                        restore(home.notifications)
                        verify()
                    }
                } finally {
                    withContext(NonCancellable) { finish(context, disk, record) }
                }
            }
        }
        PreferenceManager.increaseAppListVersion(context)
        LauncherPlacementStore.changes.value++
        changes.value++
        NotificationQuietHours.reconcile(context)
    }


    internal fun localPreferences(context: Context) = PreferenceManager.snapshotForBackup().let { prefs ->
        PreferenceManager.getString(context, LOCAL_LOCALE, null)?.let { prefs + (LOCAL_LOCALE to it) } ?: prefs
    }

    /** Apply only the downloaded differences. A second edit made in flight
     * remains local and is compared with the new revision on the next pass. */
    suspend fun applyChange(context: Context, scope: String, device: String, revision: String,
                            change: LauncherLayoutExchange.Change, image: ByteArray?, verify: () -> Unit) {
        val db = ComferDatabase.get(context)
        val result = change.result
        val observed = change.local.home
        val home = result.home
        var refresh = false
        var again = false
        WallpaperWorkCoordinator.runExclusive {
            NotificationPreferences.withBackupAccess(context) {
                val disk = journal(context)
                disk.read()?.let { finish(context, disk, it) }
                verify()
                val before = localPreferences(context)
                val selection = LauncherWallpaper.selection(context)
                val applyImage = selection == change.local.imageEdit && observed.wallpaper != home.wallpaper
                if (applyImage) check((image == null) == (home.wallpaper == null))
                val file = if (applyImage && image != null)
                    File(context.filesDir, "local-" + UUID.randomUUID() + ".image") else null
                val locale = before[LOCAL_LOCALE] ?: observed.locale
                val changedKeys = home.settings.keys.filterTo(mutableSetOf()) {
                    observed.settings[it] != home.settings[it] && observed.settings[it] == before[it]
                }
                if (applyImage) changedKeys.addAll(LauncherLayout.restoredKeys - LauncherLayout.keys)
                val notify = export().let { current ->
                    // Pause and notification access remain device decisions.
                    val live = observed.copy(notifications = current.copy(paused = observed.notifications.paused))
                    live.rebase(observed, home).notifications.copy(paused = current.paused)
                }
                val updateNotifications = notify != export()
                val updateLocale = locale == observed.locale && locale != home.locale
                if (updateLocale) changedKeys.add(LOCAL_LOCALE)
                refresh = changedKeys.isNotEmpty() || updateNotifications
                if (refresh) changedKeys.add(PENDING_LOCALE)
                val record = JSONObject().put("scope", scope).put("revision", result.revision)
                    .put("selection", change.local.imageEdit).put("asset", file?.name)
                    .put("notifications", snapshot()).put("keys", org.json.JSONArray(changedKeys))
                    .put("previous", JSONObject(before.filterKeys { it in changedKeys }))
                try {
                    db.withTransaction {
                        val current = requireNotNull(db.placementDao().current())
                        check(current.scope == scope && current.revision == revision)
                        val widgets = db.widgetPlacementDao().getAll()
                        val local = LauncherLayout.capture(com.jeerovan.comfer.data.ComferRepository.snapshot(context),
                            before, locale, device).copy(apps = current.placement())
                        val merged = local.rebase(observed, home)
                        val replaceWidgets = merged.widgets != local.widgets
                        val rows = if (replaceWidgets) merged.widgetRows(widgets, device) else widgets
                        if (replaceWidgets) {
                            fun ids(page: com.jeerovan.comfer.data.WidgetPlacementEntity) =
                                kotlinx.serialization.json.Json.decodeFromString<List<PersistableBoundWidget>>(page.widgetsJson)
                                    .map { it.widgetId }.filter { it > 0 }
                            val kept = rows.flatMap(::ids).toSet()
                            val retired = org.json.JSONArray()
                            for (page in widgets) for (id in ids(page) - kept)
                                retired.put(JSONObject().put("slot", page.slot).put("id", id))
                            record.put("retired", retired)
                        }
                        verify()
                        disk.write(record)
                        check(disk.read()?.getString("revision") == result.revision)
                        if (file != null) {
                            check(file.createNewFile())
                            file.outputStream().use { output -> output.write(requireNotNull(image)); output.fd.sync() }
                        }
                        if (current.edit == change.appEdit) {
                            LauncherPlacementStore.acknowledge(context, current, result)
                        } else {
                            db.placementDao().save(current.copy(revision = result.revision))
                        }
                        if (replaceWidgets) {
                            db.widgetPlacementDao().deleteAll()
                            db.widgetPlacementDao().upsertAll(rows)
                        }
                        if (changedKeys.isNotEmpty()) {
                            val lang = if (updateLocale) home.locale else locale
                            val values = if (applyImage) home.restoredPreferences(before, file?.absolutePath)
                                else home.settings.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()
                            PreferenceManager.patchHome(context, values + mapOf(PENDING_LOCALE to lang, LOCAL_LOCALE to lang),
                                changedKeys, observed.settings)
                        }
                        if (updateNotifications) applySynced(notify)
                        again = current.edit != change.appEdit || local.widgets != observed.widgets ||
                            local.settings != observed.settings || locale != observed.locale ||
                            selection != change.local.imageEdit
                        refresh = refresh || replaceWidgets
                        verify()
                    }
                } finally {
                    withContext(NonCancellable) { disk.read()?.let { finish(context, disk, it) } }
                }
            }
        }
        if (refresh) {
            changes.value++
            NotificationQuietHours.reconcile(context)
        }
        if (again) (context.applicationContext as? ComferApp)?.requestHomeEditSync()
    }
}

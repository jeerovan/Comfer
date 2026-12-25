package com.jeerovan.comfer

import android.content.Context
import androidx.room.withTransaction
import com.jeerovan.comfer.data.ComferDatabase
import com.jeerovan.comfer.data.LauncherPlacementEntity
import com.jeerovan.comfer.data.RoomDataSnapshot
import com.jeerovan.comfer.notes.canonicalNoteId
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** Distinguish a deliberate Home edit from an inventory refresh. The portable
 * order and the local projection commit together, including while offline. */
internal object LauncherPlacementStore {
    private suspend fun local(db: ComferDatabase) = LauncherAppPlacement.capture(
        RoomDataSnapshot(db.appListDao().getAll(), db.appFolderDao().getAll(), emptyList(), emptyList(), emptyList())
    )

    private suspend fun apply(db: ComferDatabase, source: LauncherAppPlacement, installed: Collection<String>) {
        val rows = source.project(installed)
        db.appListDao().upsertAll(rows.appLists)
        db.appFolderDao().deleteAll()
        db.appFolderDao().upsertAll(rows.folders)
    }

    /** Only for an accepted seed or the activation transaction, never a download alone. */
    suspend fun activate(context: Context, scope: String, revision: String, source: LauncherAppPlacement) {
        require(scope.isNotBlank() && canonicalNoteId(revision))
        val db = ComferDatabase.get(context)
        db.withTransaction {
            val old = db.placementDao().current()
            check(old == null || (old.scope == scope && old.edit == null))
            val inventory = db.appListDao().get(AppInfoManager.ALL_APPS_LIST_NAME)
            apply(db, source, Json.decodeFromString<List<String>>(requireNotNull(inventory).packagesJson))
            db.placementDao().save(LauncherPlacementEntity(scope = scope, revision = revision,
                placementJson = Json.encodeToString(source)))
        }
    }

    suspend fun refresh(context: Context, installed: Set<String>) {
        if (installed.isEmpty()) return
        val db = ComferDatabase.get(context)
        db.withTransaction {
            val saved = db.placementDao().current() ?: return@withTransaction
            val existing = db.appListDao().get(AppInfoManager.ALL_APPS_LIST_NAME)
            if (existing == null || Json.decodeFromString<List<String>>(existing.packagesJson).toSet() != installed)
                apply(db, saved.placement(), installed)
        }
    }

    suspend fun record(context: Context, write: suspend () -> Unit) {
        val db = ComferDatabase.get(context)
        val changed = db.withTransaction {
            val saved = db.placementDao().current()
            val before = saved?.let { local(db) }
            write()
            if (saved == null || before == null) return@withTransaction false
            val original = saved.placement()
            val edited = original.recordPlacementEdit(before, local(db))
            if (edited == original) return@withTransaction false
            db.placementDao().save(saved.copy(placementJson = Json.encodeToString(edited),
                edit = UUID.randomUUID().toString()))
            true
        }
        if (changed) (context.applicationContext as? ComferApp)?.requestPlacementSync()
    }

    /** A late reply must never clear a second offline move. */
    suspend fun acknowledge(context: Context, sent: LauncherPlacementEntity, accepted: LauncherLayoutExchange.Staged) {
        val db = ComferDatabase.get(context)
        val replaced = db.withTransaction {
            if (db.placementDao().current() != sent) return@withTransaction false
            val source = accepted.home.apps
            val changed = source != sent.placement()
            if (changed) apply(db, source, local(db).inventory)
            db.placementDao().save(sent.copy(revision = accepted.revision,
                placementJson = Json.encodeToString(source), edit = null))
            changed
        }
        if (replaced) {
            PreferenceManager.increaseAppListVersion(context)
            changes.value++
        }
    }

    // Only the first launcher's own unchanged seed is already applied.
    // Downloaded layouts must wait for cross-store activation.
    suspend fun acceptSeed(context: Context, scope: String, seed: LauncherLayoutExchange.Staged,
                           retiredScope: String? = null) {
        if (!seed.seeded) return
        val db = ComferDatabase.get(context)
        db.withTransaction {
            val current = db.placementDao().current()
            if (current?.scope != retiredScope) return@withTransaction
            if (current != null) {
                // Keep hidden packages and local edits made during the upload. A new
                // edit ID schedules reconciliation without replaying the retired ID.
                val changed = current.placement() != seed.home.apps
                db.placementDao().save(current.copy(scope = scope, revision = seed.revision,
                    edit = if (changed) UUID.randomUUID().toString() else null))
                return@withTransaction
            }
            if (local(db) != seed.home.apps) {
                if (BuildConfig.DEBUG) android.util.Log.d("HomeSync", "Local placement changed during seed")
                return@withTransaction
            }
            db.placementDao().save(LauncherPlacementEntity(scope = scope, revision = seed.revision,
                    placementJson = Json.encodeToString(seed.home.apps)))
        }
    }

    val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)

    suspend fun pending(context: Context, scope: String): LauncherPlacementEntity? =
        ComferDatabase.get(context).placementDao().current()?.takeIf { it.scope == scope && it.edit != null }
}

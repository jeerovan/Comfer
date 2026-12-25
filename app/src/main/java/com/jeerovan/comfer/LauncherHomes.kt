package com.jeerovan.comfer

import android.content.Context
import android.util.AtomicFile
import com.jeerovan.comfer.data.COMFER_DATABASE_NAME
import com.jeerovan.comfer.tasks.TaskStorage
import org.json.JSONObject
import java.io.File

internal class HomeSwitchPending : Exception()

/** One live set of Room/DataStore files per launcher process. An owner switch
 * is committed before the first store opens, never underneath live DAOs or workers.
 * Enrollment grants, signed queues and loss watches already use account slots. */
internal object LauncherHomes {
    const val INITIAL = "initial"
    private const val HANDOFF = "comfer.home.handoff"
    private val digest = Regex("[a-f0-9]{64}")
    private fun archive(context: Context, key: String): File {
        require(key == INITIAL || digest.matches(key))
        return File(context.noBackupFilesDir, "launcher-homes/$key")
    }

    private fun index(context: Context) = AtomicFile(File(context.noBackupFilesDir, "launcher-home.json"))
    private fun metadata(context: Context): JSONObject {
        val bytes = try { index(context).readFully() }
            catch (_: java.io.FileNotFoundException) { return JSONObject().put("active", INITIAL) }
        return JSONObject(String(bytes, Charsets.UTF_8))
    }
    @Synchronized private fun save(context: Context, data: JSONObject) {
        val out = index(context)
        val stream = out.startWrite()
        try {
            stream.write(data.toString().toByteArray())
            out.finishWrite(stream)
        } catch (e: Exception) {
            out.failWrite(stream)
            throw e
        }
        check(metadata(context).toString() == data.toString())
    }

    @Synchronized fun active(context: Context) = metadata(context).getString("active")

    fun belongsTo(context: Context, account: PlayBillingAccount, owner: String): Boolean {
        if (handoff(context).read() != null) return false
        val data = synchronized(this) { metadata(context) }
        val key = EnrollmentCrypto.hex(EnrollmentCrypto.tuple(account.origin, account.issuer, owner))
        return when (data.getString("active")) {
            INITIAL -> if (data.has("first")) key == data.getString("first")
                else InstallationLossWatch.canClaimInitial(context, account, owner)
            else -> data.getString("active") == key
        }
    }

    fun inactiveHome(context: Context, key: String): File? =
        if (key == active(context)) null else archive(context, key)

    private fun handoff(context: Context) = BillingSessionFile(context, HANDOFF, HANDOFF)

    // Called only with the subject from a verified reply or an existing saved session.
    // A signed-out upgrade may have only the signed loss watch to identify its first owner.
    fun select(context: Context, account: PlayBillingAccount, previous: String?, next: JSONObject?) {
        val pending = handoff(context)
        if (pending.read() != null) throw HomeSwitchPending()
        val data = metadata(context)
        val from = data.getString("active")
        fun fingerprint(owner: String) = EnrollmentCrypto.hex(
            EnrollmentCrypto.tuple(account.origin, account.issuer, owner))
        val subject = if (from == INITIAL && previous != null) previous else next?.getString("owner") ?: return
        if (!data.has("first") && ((from == INITIAL && previous != null) ||
                InstallationLossWatch.canClaimInitial(context, account, subject))) {
            data.put("first", fingerprint(subject))
            save(context, data)
        }
        if (next == null) return
        val key = fingerprint(next.getString("owner"))
        val to = if (key == data.optString("first")) INITIAL else key
        if (from == to) return
        pending.write(JSONObject().put("from",from).put("to",to).put("session",next))
        throw HomeSwitchPending()
    }

    fun activatePending(context: Context) {
        val pending = handoff(context)
        val move = pending.read() ?: return
        val from = move.getString("from")
        val to = move.getString("to")
        check(from != to)
        if (!move.optBoolean("detached")) {
            check(active(context) == from)
            WorkspaceRemoval.cancelReminders(context)
            transfer(context, archive(context, from), saving = true)
            // A crash before this checkpoint can only resume saving. After it,
            // we only restore. Never move incoming files into the outgoing Home.
            pending.write(move.put("detached", true))
            check(pending.read()?.optBoolean("detached") == true)
        }
        transfer(context, archive(context, to), saving = false)
        save(context, metadata(context).put("active", to))
        val session = BillingSessionFile(context)
        val next = move.getJSONObject("session")
        session.write(next)
        check(session.read()?.getString("owner") == next.getString("owner"))
        pending.clear()
        check(pending.read() == null)
    }

    private fun transfer(context: Context, home: File, saving: Boolean) {
        // Keep paths relative. Each rename is on the same private volume, including
        // large photo directories. A retry sees only files that remain at source.
        fun move(root: File, group: String, belongs: (String) -> Boolean) {
            val stored = File(home, group)
            val source = if (saving) root else stored
            val target = if (saving) stored else root
            if (!source.exists()) return
            for (file in checkNotNull(source.listFiles())) {
                if (!belongs(file.name)) continue
                check(target.isDirectory || target.mkdirs())
                val dest = File(target, file.name)
                check(!dest.exists() && file.renameTo(dest))
            }
        }
        move(context.getDatabasePath(COMFER_DATABASE_NAME).parentFile!!, "databases") {
            it == COMFER_DATABASE_NAME || it.startsWith("$COMFER_DATABASE_NAME-")
        }
        val prefs = listOf(LEGACY_SETTINGS_PREFS, LEGACY_APP_INFO_PREFS, "spatial_wallpapers",
            "notification_configuration", "notification_quiet_runtime", "journal-privacy",
            "widget_inflation_health") + LEGACY_WIDGET_SLOTS
        move(File(context.dataDir, "shared_prefs"), "preferences") {
            it.removeSuffix(".bak").removeSuffix(".xml") in prefs
        }
        move(context.filesDir, "files") {
            it.startsWith("backup_restore_journal.json") ||
                it.startsWith("local-") && it.endsWith(".image") ||
                it.startsWith("comfer_") && it.endsWith(".jpg")
        }
        move(File(context.filesDir, "datastore"), "settings") {
            it.startsWith("$SETTINGS_DATASTORE_NAME.preferences_pb") || it.startsWith("wallpaper_settings.preferences_pb")
        }
        val privateStores = listOf("notes.db", TaskStorage.DATABASE, TaskStorage.STAGE,
            TaskStorage.WRAPPED_KEY, "journals.db", "protected-content.key", "notes-export-state",
            "task-reminder-inbox.json", "notification-history", "journal-media", "journal-export-",
            "removed-workspace.", "local-spatial", "cloud-spatial", "wallpaper-preload")
        move(context.noBackupFilesDir, "private") { name -> privateStores.any { name.startsWith(it) } }
    }
}

package com.jeerovan.comfer

import android.content.Context
import com.jeerovan.comfer.tasks.TaskStorage
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream

/** Only the signed local membership path may call record. No path comes from the server. */
internal object UnassignedLoss {
    private fun journal(context: Context) = File(context.noBackupFilesDir, "reported-installations")
    private val digestPattern = Regex("[a-f0-9]{64}")

    fun completed(context: Context,digest: String) = File(journal(context), "$digest.done").exists()

    fun recorded(context: Context, digest: String) = completed(context,digest) || File(journal(context), "$digest.pending").exists()

    @Synchronized
    fun record(context: Context, digest: String, home: String = LauncherHomes.active(context),
               resetSlot: String? = null, lossSlot: String? = null, clearSession: Boolean = false): Boolean {
        require(digestPattern.matches(digest))
        val receipts = journal(context)
        check(receipts.isDirectory || receipts.mkdirs())
        if (File(receipts, "$digest.done").exists()) return false
        val marker = File(receipts, "$digest.pending")
        val staging = File(receipts, "$digest.tmp")
        require(resetSlot == null || lossSlot == null)
        val slot = resetSlot ?: lossSlot
        val payload = if (slot == null) home else {
            require(validSlot(slot))
            org.json.JSONObject().put("home",home)
                .put(if(resetSlot==null) "lossSlot" else "resetSlot",slot)
                .put("clearSession",lossSlot!=null && clearSession).toString()
        }
        FileOutputStream(staging).use { it.write(payload.toByteArray()); it.fd.sync() }
        check(staging.renameTo(marker))
        return true
    }

    // A .done file for a lost device is not permission to reuse its Home.
    // Only a reset of this exact enrollment, device and local Home qualifies.
    fun retiredPlacement(context: Context, scope: String): Boolean {
        val slot = scope.substringBefore(".layout.")
        val id = scope.substringAfter(".layout.", "")
        if (!validSlot(slot) || id.isEmpty()) return false
        val digest = EnrollmentCrypto.hex(EnrollmentCrypto.tuple(slot, id))
        val receipt = File(journal(context), "$digest.done")
        if (!receipt.isFile) return false
        val data = receipt.readText()
        if (!data.startsWith("{")) return false
        val reset = org.json.JSONObject(data)
        return reset.optString("resetSlot") == slot && reset.getString("home") == LauncherHomes.active(context)
    }

    private fun validSlot(slot: String) = slot.startsWith("comfer.enrollment.v1.") &&
        digestPattern.matches(slot.removePrefix("comfer.enrollment.v1."))

    // Runs in attachBaseContext, before content providers, WorkManager or Room open files.
    fun detachPending(context: Context) {
        val receipts = journal(context)
        if (!receipts.exists()) return
        for (marker in checkNotNull(receipts.listFiles())) {
            if (marker.extension != "pending" || !digestPattern.matches(marker.nameWithoutExtension)) continue
            val bin = File(receipts, marker.nameWithoutExtension + ".detached")
            check(bin.isDirectory || bin.mkdir())
            fun detach(file: File, group: String) {
                if (file.exists()) check(file.renameTo(File(bin, "$group-" + file.name)))
            }
            // An older zero-byte marker refers to the live, pre-switch workspace.
            val raw = marker.readText()
            val reset = if (raw.startsWith("{")) org.json.JSONObject(raw) else null
            val home = reset?.getString("home") ?: raw
            val archived = home.takeIf { it.isNotEmpty() }?.let { LauncherHomes.inactiveHome(context, it) }
            val local = archived?.let { File(it, "private") } ?: context.noBackupFilesDir
            val files = archived?.let { File(it, "files") } ?: context.filesDir
            // A prior ordinary removal may still lock this generation. Leave
            // Home, widget bindings, wallpapers and all other owners alone.
            if (reset != null) {
                val slot = if(reset.has("lossSlot")) reset.getString("lossSlot") else reset.getString("resetSlot")
                check(validSlot(slot))
                if (reset.has("lossSlot") && reset.optBoolean("clearSession")) {
                    for (suffix in listOf("",".bak",".new"))
                        detach(File(context.noBackupFilesDir,"comfer-billing.session"+suffix),"session")
                }
                detach(File(local, "removed-workspace.$slot"), "removal")
                // Grants and transfer packets are global files scoped to the
                // old generation, even if its module databases are archived.
                // Detach before startup so a second online poll is unnecessary.
                val prefixes = listOf("note.", "order.", "protected-feed.", "layout.").map { "$slot.$it" }
                for (file in checkNotNull(context.noBackupFilesDir.listFiles())) {
                    if (file.name == slot || file.name == "$slot.bak" || file.name == "$slot.new" ||
                        prefixes.any { file.name.startsWith(it) }) detach(file, "enrollment")
                }
            }
            for (name in listOf("notes.db", TaskStorage.DATABASE, TaskStorage.STAGE, "journals.db")) {
                for (suffix in listOf("", "-wal", "-shm", "-journal")) detach(File(local, name + suffix), "db")
            }
            for (suffix in listOf("", ".new", ".bak")) {
                detach(File(local, TaskStorage.WRAPPED_KEY + suffix), "tasks")
                detach(File(local, "notes-export-state" + suffix), "notes")
                detach(File(local, "task-reminder-inbox.json" + suffix), "tasks")
                // Recovery could otherwise repopulate all three modules from the old snapshot.
                detach(File(files, "backup_restore_journal.json" + suffix), "restore")
            }
            detach(File(local, "journal-media"), "media")
            if (local.exists()) checkNotNull(local.listFiles()).filter { it.name.startsWith("journal-export-") }
                .forEach { detach(it, "export") }
            if (archived == null) checkNotNull(context.cacheDir.listFiles()).filter {
                it.name.endsWith(".zip") && (it.name.startsWith("notes-import-") || it.name.startsWith("comfer_restore_"))
            }.forEach { detach(it, "import") }
            // The wrapped Notes/Journal root belongs to this Home. The legacy
            // Keystore alias may also protect a different archived Home.
            // Discard only this copy, including interrupted AtomicFile writes.
            check(local.isDirectory || local.mkdirs())
            for (suffix in listOf("", ".bak", ".new")) {
                val key = File(local, "protected-content.key$suffix")
                if (key.exists()) check(key.delete())
            }
            // Use a fresh wrapping alias on the next credential prompt. The
            // stable receipt makes replay safe and the key prefix follows Home
            // switches. Never treat an unexplained missing key as a reset.
            val scope = File(local, "protected-content.key.scope")
            val staging = File(local, "protected-content.key.scope.tmp")
            FileOutputStream(staging).use {
                it.write(marker.nameWithoutExtension.toByteArray(Charsets.US_ASCII))
                it.fd.sync()
            }
            check(staging.renameTo(scope))
            check(marker.renameTo(File(receipts, marker.nameWithoutExtension + ".done")))
        }
    }

    // Old media can be large. The paths are already detached and writers have restarted.
    // A crash during removal leaves the detached directory for the next startup.
    fun purgeDetached(context: Context) {
        val receipts = journal(context)
        if (!receipts.exists()) return
        fun erase(file: File) {
            if (OsConstants.S_ISDIR(Os.lstat(file.path).st_mode)) checkNotNull(file.listFiles()).forEach(::erase)
            check(file.delete())
        }
        checkNotNull(receipts.listFiles()).filter {
            it.extension == "detached" && digestPattern.matches(it.nameWithoutExtension) &&
                File(receipts, it.nameWithoutExtension + ".done").exists()
        }.forEach(::erase)
    }
}

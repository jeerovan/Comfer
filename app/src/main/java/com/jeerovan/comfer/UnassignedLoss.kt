package com.jeerovan.comfer

import android.content.Context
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
    fun record(context: Context, digest: String): Boolean {
        require(digestPattern.matches(digest))
        val receipts = journal(context)
        check(receipts.isDirectory || receipts.mkdirs())
        if (File(receipts, "$digest.done").exists()) return false
        FileOutputStream(File(receipts, "$digest.pending")).use { it.fd.sync() }
        return true
    }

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
            val local = context.noBackupFilesDir
            for (name in listOf("notes.db", "tasks.db", "journals.db")) {
                for (suffix in listOf("", "-wal", "-shm", "-journal")) detach(File(local, name + suffix), "db")
            }
            for (suffix in listOf("", ".new", ".bak")) {
                detach(File(local, "notes-export-state" + suffix), "notes")
                detach(File(local, "task-reminder-inbox.json" + suffix), "tasks")
                // Recovery could otherwise repopulate all three modules from the old snapshot.
                detach(File(context.filesDir, "backup_restore_journal.json" + suffix), "restore")
            }
            detach(File(local, "journal-media"), "media")
            checkNotNull(local.listFiles()).filter { it.name.startsWith("journal-export-") }
                .forEach { detach(it, "export") }
            checkNotNull(context.cacheDir.listFiles()).filter {
                it.name.endsWith(".zip") && (it.name.startsWith("notes-import-") || it.name.startsWith("comfer_restore_"))
            }.forEach { detach(it, "import") }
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

package com.jeerovan.comfer

import android.app.NotificationManager
import android.content.Context
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import com.jeerovan.comfer.tasks.TaskReminders
import java.io.File

/** Only the active owner’s marker is in the live workspace. Only the original owner, root and
 * generation may reopen it. Home and account setup must remain usable. */
internal object WorkspaceRemoval {
    private const val prefix = "removed-workspace."
    private var marker by mutableStateOf<String?>(null)

    @Synchronized fun initialize(context: Context) {
        marker = requireNotNull(context.noBackupFilesDir.list()).firstOrNull { it.startsWith(prefix) }
    }
    val locked get() = marker != null

    @Synchronized fun block(context: Context, slot: String, id: String) {
        // An old response cannot lock a newly enrolled grant.
        val local = BillingSessionFile(context,slot,slot).read() ?: return
        if (local.optString("id") != id || !local.optBoolean("active")) return
        val name = prefix + slot
        if (locked) return
        marker = name
        val path = File(context.noBackupFilesDir,name)
        check(path.createNewFile() || path.isFile)
        com.jeerovan.comfer.notes.NoteSelectionProvider.clearSelection()
        cancelReminders(context)
    }

    fun cancelReminders(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications.filter { it.tag == "tasks-summary" || it.tag?.startsWith("task:") == true }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    @Synchronized fun requireScope(slot: String) {
        check(marker == null || marker == prefix + slot)
    }

    @Synchronized fun resume(context: Context, slot: String, id: String) {
        if (marker != prefix + slot) return
        val grant = BillingSessionFile(context,slot,slot).read() ?: return
        if (grant.optString("id") != id || !grant.optBoolean("active")) return
        check(File(context.noBackupFilesDir,prefix + slot).delete())
        marker = null
        TaskReminders.request(context)
    }

    @Composable fun Notice(close: () -> Unit) {
        AlertDialog(onDismissRequest=close,
            title={ Text(stringResource(R.string.sync_removed_title)) },
            text={ Text(stringResource(R.string.sync_removed_help)) },
            confirmButton={ TextButton(onClick=close) { Text(stringResource(android.R.string.ok)) } })
    }
}

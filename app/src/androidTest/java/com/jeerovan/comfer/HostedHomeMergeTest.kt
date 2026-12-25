package com.jeerovan.comfer

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.ComferDatabase
import com.jeerovan.comfer.journals.JournalDatabase
import com.jeerovan.comfer.journals.JournalStore
import com.jeerovan.comfer.notes.NoteContent
import com.jeerovan.comfer.notes.NotesDatabase
import com.jeerovan.comfer.notes.NotesStore
import com.jeerovan.comfer.tasks.TaskDatabase
import com.jeerovan.comfer.tasks.TaskItem
import com.jeerovan.comfer.tasks.TaskStore
import com.jeerovan.comfer.tasks.saveTask
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Between phases, enroll through HostedLauncherLayoutTest and let Home sync.
 * The observation phase must never drive a refresh or supply a missing owner. */
class HostedHomeMergeTest {
    @Test fun entries() = runBlocking<Unit> {
        val phase = InstrumentationRegistry.getArguments().getString("homePhase")
        assumeTrue(phase in setOf("seedA", "seedB", "localA", "merged", "ownerA", "ownerB", "empty", "reported"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        check(BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC &&
            app.packageName == "com.jeerovan.comfer.privacyqa")
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val account = PlayBillingAccount(app)
        val notes = NotesStore(NotesDatabase.get(app))
        notes.initialize()
        val journals = JournalDatabase.get(app)
        val tasks = TaskDatabase.get(app).dao()
        val merged = phase == "merged"
        if (phase == "reported") {
            check(android.os.Build.HARDWARE.startsWith("ranchu"))
            val receipts = java.io.File(app.noBackupFilesDir, "reported-installations")
            val done = checkNotNull(receipts.listFiles()).single { it.extension == "done" }
            check(org.json.JSONObject(done.readText()).has("lossSlot"))
            check(account.localOwner() == null && LauncherEnrollment(app, account).creationScope() == null)
            check(notes.snapshot().notes.isEmpty() && tasks.tasks().isEmpty() &&
                journals.dao().exportEntries().isEmpty())
            return@runBlocking
        }
        if (phase == "empty") {
            check(account.localOwner() != null && LauncherEnrollment(app, account).creationScope() == null)
            check(ComferDatabase.get(app).placementDao().current() == null)
            check(PreferenceManager.getBackgroundImagePath(app) == null)
            check(PreferenceManager.snapshotForBackup()["clock_size"] !in setOf("119", "141"))
            check(com.jeerovan.comfer.data.ComferRepository.snapshot(app).folders.isEmpty())
            check(notes.snapshot().notes.isEmpty() && tasks.tasks().isEmpty() &&
                journals.dao().exportEntries().isEmpty())
            return@runBlocking
        }
        val observing = merged || phase == "ownerA" || phase == "ownerB"
        val expected = if (merged) listOf("A", "B") else listOf(requireNotNull(phase).takeLast(1))
        if (phase == "localA") {
            check(account.localOwner() != null && !WorkspaceRemoval.locked)
        } else if (!observing) {
            check(account.localOwner() == null)
            check(ComferDatabase.get(app).placementDao().current() == null)
            check(notes.snapshot().notes.isEmpty() && tasks.tasks().isEmpty() &&
                journals.dao().exportEntries().isEmpty())
            val tag = expected.single()
            val draft = notes.newDraft(NoteContent(title = "Home note $tag"))
            notes.finishDraft(notes.commit(draft))
            TaskStore.change(app) { snapshot ->
                snapshot.saveTask(TaskItem(listId = snapshot.lists.single().id, title = "Home task $tag"))
            }
            JournalStore(journals).apply {
                submit(saveDraft(ensureDraft().copy(text = "Home journal $tag")))
            }
        }
        val savedNotes = notes.snapshot().notes
        val savedTasks = tasks.tasks()
        val savedJournals = journals.dao().exportEntries()
        check(savedNotes.size == expected.size && savedNotes.none { it.deletedAt != null }) { "Note count" }
        check(savedTasks.size == expected.size) { "Task count" }
        check(savedJournals.size == expected.size) { "Journal count" }
        val scope = LauncherEnrollment(app, account).creationScope()
        check(observing == (scope != null))
        for (tag in expected) {
            val note = savedNotes.single { it.content.title == "Home note $tag" }
            val task = savedTasks.single { it.title == "Home task $tag" }
            val entry = savedJournals.single { it.text == "Home journal $tag" }
            if (scope != null) {
                val replica = tasks.replicaState().single()
                check(replica.packet == null && tasks.replicaHeads(replica.scope).singleOrNull {
                    it.kind == "task" && it.logicalId == task.id
                }?.revision == 1L) { "Task receipt" }
                check(notes.dao.syncHead(scope, note.id)?.cloudRevision == 1L) { "Note receipt" }
                check(journals.rowQueries().links(entry.id).singleOrNull()?.cloudRevision == 1L) { "Journal receipt" }
            }
            val digest = EnrollmentCrypto.hex("${note.id}:${task.id}:${entry.id}".toByteArray())
            instrumentation.sendStatus(2, Bundle().apply { putString("identity$tag", digest) })
        }
        if (observing) {
            check(!WorkspaceRemoval.locked)
            check(requireNotNull(ComferDatabase.get(app).placementDao().current()).edit == null)
            val peer = phase == "ownerB"
            check(PreferenceManager.snapshotForBackup()["clock_size"] == if (peer) "141" else "119")
            check(AppInfoManager.getAppPackageNames(app, "primary") == listOf(if (peer) "folder_peerqa" else "folder_homeqa"))
            check(AppInfoManager.getAppPackageNames(app, "quick") == emptyList<String>())
            if (!merged) {
                val folder = com.jeerovan.comfer.data.ComferRepository.snapshot(app).folders.single()
                check(folder.title == if (peer) "Peer QA" else "Home QA")
                val path = requireNotNull(PreferenceManager.getBackgroundImagePath(app))
                val bitmap = requireNotNull(android.graphics.BitmapFactory.decodeFile(path))
                val gray = if (peer) 172 else 101
                check(bitmap.getPixel(10, 10) == android.graphics.Color.rgb(gray, gray, gray))
                bitmap.recycle()
                if (com.jeerovan.comfer.utils.CommonUtil.isDefaultLauncher(app)) {
                    check(PreferenceManager.getAppliedWallpaperImage(app) == path)
                    val manager = android.app.WallpaperManager.getInstance(app)
                    check(android.os.Build.VERSION.SDK_INT >= 27)
                    val colors = requireNotNull(manager.getWallpaperColors(android.app.WallpaperManager.FLAG_SYSTEM))
                    check(kotlin.math.abs(android.graphics.Color.red(colors.primaryColor.toArgb()) - gray) <= 5)
                }
            }
        }
    }
}

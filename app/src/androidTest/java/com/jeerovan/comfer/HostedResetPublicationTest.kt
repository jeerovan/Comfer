package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.journals.JournalDatabase
import com.jeerovan.comfer.journals.JournalStore
import com.jeerovan.comfer.notes.NotesDatabase
import com.jeerovan.comfer.notes.NotesStore
import com.jeerovan.comfer.tasks.TaskDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The initiator of a disposable hosted reset has no old device grant.
 * Register only when both its original three IDs and the QA account match.
 * Leave publication to normal startup. */
class HostedResetPublicationTest {
    @Test fun retained() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val stage = args.getString("resetPublication")
        assumeTrue(stage == "register" || stage == "observe")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC && app.packageName == "com.jeerovan.comfer.privacyqa")
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        val account = PlayBillingAccount(app)
        val client = LauncherEnrollment(app, account)
        check(account.localOwner() != null && !WorkspaceRemoval.locked)
        val notes = NotesStore(NotesDatabase.get(app))
        notes.initialize()
        val tasks = TaskDatabase.get(app).dao()
        val journals = JournalDatabase.get(app)
        val note = notes.snapshot().notes.single()
        val task = tasks.tasks().single()
        val journal = journals.dao().exportEntries().single()
        check(note.deletedAt == null && note.content.title == "Home note A")
        check(task.title == "Home task A" && journal.text == "Home journal A")
        val ids = EnrollmentCrypto.hex("${note.id}:${task.id}:${journal.id}".toByteArray())
        check(ids == args.getString("expectedRecords"))
        val privateText = "Private QA draft after reset"
        if (stage == "register") {
            val (scope,step) = client.prepare()
            check(EnrollmentCrypto.hex(scope.account.toByteArray()) == args.getString("expectedQa"))
            check(scope.covered && scope.root == null && step == EnrollmentStep.New && client.creationScope() == null)
            val store = JournalStore(journals)
            check(journals.dao().draft()?.text.orEmpty().let { it.isEmpty() || it == privateText })
            store.saveDraft(store.ensureDraft().copy(text = privateText))
            client.acknowledge(scope, client.newWords(scope))
            client.registerReviewed(scope)
            check(client.creationScope() != null)
        } else {
            val scope = requireNotNull(client.creationScope())
            val replica = tasks.replicaState().single()
            check(replica.packet == null && tasks.replicaHeads(replica.scope).singleOrNull {
                it.kind == "task" && it.logicalId == task.id
            }?.revision == 1L)
            check(notes.dao.syncHead(scope,note.id)?.cloudRevision == 1L)
            check(journals.rowQueries().links(journal.id).singleOrNull()?.cloudRevision == 1L)
        }
        check(journals.dao().draft()?.text == privateText)
    }
}

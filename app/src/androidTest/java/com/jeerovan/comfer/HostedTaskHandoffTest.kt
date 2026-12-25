package com.jeerovan.comfer

import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.LocalServerSocket
import com.jeerovan.comfer.journals.JournalStore
import com.jeerovan.comfer.tasks.saveTask
import java.io.ByteArrayOutputStream
import java.io.IOException
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.journals.JournalDatabase
import com.jeerovan.comfer.journals.JournalMedia
import com.jeerovan.comfer.notes.NotesDatabase
import com.jeerovan.comfer.notes.NotesStore
import com.jeerovan.comfer.tasks.TaskDatabase
import com.jeerovan.comfer.tasks.TaskStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Host-managed synthetic identity only. Never pass OTP or recovery words as arguments. */
class HostedTaskHandoffTest {
    /** Run after the returning-owner scenario. The host cold-starts only
     * MainActivity between stages and checks the encrypted server revision
     * before the receipt stage starts another process. */
    @Test fun homeNote() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val stage = args.getString("homeStage")
        assumeTrue(stage in listOf("edit", "receipt"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(BuildConfig.DEBUG && context.packageName == "com.jeerovan.comfer.privacyqa")
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val account = PlayBillingAccount(context)
        val slot = requireNotNull(LauncherEnrollment(context, account).creationScope())
        check(!WorkspaceRemoval.locked)
        val notes = NotesStore(NotesDatabase.get(context))
        notes.initialize()
        val note = notes.snapshot().notes.single()
        val revision = notes.dao.syncHead(slot, note.id)?.cloudRevision
        val network = context.getSystemService(ConnectivityManager::class.java)
        check(network.activeNetwork == null)
        if (stage == "edit") {
            check(revision == 2L && note.content.title == "Phone note")
            val draft = notes.beginEdit(note)
            val edited = note.copy(content = note.content.copy(title = "Home pending"))
            notes.finishDraft(notes.commit(notes.saveDraft(draft.copy(note = edited))))
            check(notes.snapshot().notes.single().content.title == "Home pending")
        } else {
            check(revision == 3L && note.content.title == "Home pending")
            check(notes.drafts().isEmpty())
        }
        check(network.activeNetwork == null)
    }

    @Test fun retainedTask() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("taskHandoff")
        val interruptUpload = phase == "interruptUpload"
        val afterUpload = phase == "receiptSaved"
        val visible = phase == "visibleHome"
        val returning = visible || interruptUpload || afterUpload || phase == "receiptPending" ||
            phase in listOf("baseline", "offline", "revoked", "resume", "otherOwner")
        assumeTrue(returning || phase in listOf("join", "remove", "receive"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val kind = args.getString("handoffKind", "task")
        val enabled = when (kind) {
            "journal" -> BuildConfig.COMFER_JOURNAL_SYNC && BuildConfig.COMFER_JOURNAL_READER
            "note" -> true
            "task" -> BuildConfig.COMFER_TASK_SYNC
            else -> false
        }
        check(BuildConfig.DEBUG && enabled &&
            context.packageName == "com.jeerovan.comfer.privacyqa")
        val expected = UUID.fromString(args.getString("qaAccount")).toString()
        val record = UUID.fromString(args.getString("qaTask")).toString()
        val desktop = UUID.fromString(args.getString("qaDesktop")).toString()
        var interrupted = false
        val account = if (phase != "revoked") PlayBillingAccount(context)
        else PlayBillingAccount(context) { url, body, token, headers ->
            val reply = billingHttps(url, body, token, headers)
            if (url.endsWith("/enrollment/devices") && reply?.optInt("version") == 1) {
                interrupted = true
                throw IOException("Lost accepted QA registration")
            }
            reply
        }
        check(account.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        val service = LauncherEnrollment(context, account)
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        if (returning) {
            check(BuildConfig.COMFER_TASK_SYNC && BuildConfig.COMFER_JOURNAL_SYNC)
            val journal = UUID.fromString(args.getString("qaJournal")).toString()
            val noteId = UUID.fromString(args.getString("qaNote")).toString()
            if (phase == "otherOwner") {
                check(account.localOwner() != null && !WorkspaceRemoval.locked)
                check(service.creationScope() == null)
                val notes = NotesStore(NotesDatabase.get(context))
                notes.initialize()
                check(notes.snapshot().notes.isEmpty() && notes.drafts().isEmpty())
                val tasks = TaskDatabase.get(context).dao()
                check(tasks.tasks().isEmpty() && tasks.replicaState().isEmpty())
                val entries = JournalDatabase.get(context).dao()
                check(entries.exportEntries().isEmpty() && entries.draft() == null)
                check(PreferenceManager.getQuickAppsLayout(context) == "circular")
                return@runBlocking
            }
            if (interruptUpload) {
                // This TEMP trigger belongs only to the QA process. Prevent the
                // accepted operation from being cleared until process death.
                // Registration, network dispatch and replay use normal code.
                val db = TaskDatabase.get(context)
                check(db.dao().replicaState().single().packet == null)
                check(context.getSystemService(ConnectivityManager::class.java).activeNetwork != null)
                db.openHelper.writableDatabase.execSQL("""
                    CREATE TEMP TRIGGER qa_interrupt_receipt BEFORE INSERT ON task_replica_state
                    WHEN NEW.packet IS NULL AND EXISTS (
                        SELECT 1 FROM task_replica_state WHERE scope=NEW.scope AND packet IS NOT NULL
                    )
                    BEGIN SELECT RAISE(ABORT, 'QA receipt interrupted'); END
                """.trimIndent())
            }
            if (phase == "resume" || interruptUpload) {
                check(WorkspaceRemoval.locked)
                val (scope, step) = service.prepare()
                check(scope.account == expected && step == EnrollmentStep.Billing)
                service.registerReviewed(scope)
                check(!WorkspaceRemoval.locked)
            }
            if (phase != "revoked") {
                val tasks = TaskDatabase.get(context).dao()
                val journals = JournalDatabase.get(context)
                val notes = NotesStore(NotesDatabase.get(context))
                notes.initialize()
                val slot = requireNotNull(service.creationScope())
                val network = context.getSystemService(ConnectivityManager::class.java)
                if (visible) {
                    // Read only after the host disconnects the launcher. Opening
                    // a module online would itself trigger a new sync request.
                    check(network.activeNetwork == null)
                    val expectedRevision = requireNotNull(args.getString("qaRevision")).toLong()
                    require(expectedRevision >= 2)
                    val replica = tasks.replicaState().single()
                    val task = tasks.replicaHeads(replica.scope).single { it.kind == "task" && it.logicalId == record }
                    val head = notes.dao.syncHead(slot, noteId)?.cloudRevision
                    val journalHead = journals.rowQueries().links(journal).single().cloudRevision
                    check(listOf(head, task.revision, journalHead).all { it == expectedRevision }) {
                        "Home revisions $head ${task.revision} $journalHead"
                    }
                    val note = notes.snapshot().notes.single()
                    val entry = journals.dao().exportEntries().single()
                    check(note.id == noteId && note.deletedAt == null)
                    check(listOf(note.content.title, note.content.text).filter { it.isNotEmpty() }
                        .joinToString("\n") == "Desktop note $expectedRevision")
                    check(tasks.tasks().single().title == "Desktop task $expectedRevision")
                    check(entry.id == journal && entry.text == "Desktop entry $expectedRevision")
                    if (args.getString("qaNoteDigest") != null || args.getString("qaPhotoDigest") != null) {
                        val image = note.content.images.single()
                        check(image.offset == 4)
                        check(EnrollmentCrypto.hex(Base64.decode(image.jpeg, Base64.NO_WRAP)) ==
                            requireNotNull(args.getString("qaNoteDigest"))) { "Foreground Note photo changed" }
                        val bytes = JournalMedia(context).read(requireNotNull(entry.image))
                        check(EnrollmentCrypto.hex(bytes) == requireNotNull(args.getString("qaPhotoDigest"))) {
                            "Foreground Journal photo changed"
                        }
                        check(journals.dao().draft()?.text == "Phone private draft")
                    }
                    check(replica.packet == null && network.activeNetwork == null)
                    return@runBlocking
                }
                if (afterUpload || phase == "receiptPending") check(network.activeNetwork == null)
                if (interruptUpload || phase == "receiptPending") {
                    val proof = File(context.cacheDir, "returning-packet")
                    val packet = withTimeout(90000) {
                        var frozen = tasks.replicaState().single().packet
                        while (frozen == null) {
                            delay(100)
                            frozen = tasks.replicaState().single().packet
                        }
                        requireNotNull(frozen)
                    }
                    val operation = org.json.JSONObject(packet).getString("operationId")
                    val digest = EnrollmentCrypto.hex(operation.toByteArray()) + " " +
                        EnrollmentCrypto.hex(packet.toByteArray())
                    val replica = tasks.replicaState().single()
                    val head = tasks.replicaHeads(replica.scope).single { it.kind == "task" && it.logicalId == record }
                    check(head.revision == 1L && tasks.authoredEdit(record) != null)
                    check(tasks.tasks().single().title == "Phone task")
                    if (interruptUpload) {
                        proof.writeText(digest)
                        // Host waits for the matching server commit before stopping us.
                        delay(120000)
                        error("Expected a host interruption")
                    }
                    check(network.activeNetwork == null && proof.readText() == digest)
                    check(journals.dao().draft()?.text == "Phone private draft")
                    return@runBlocking
                }
                val target = if (phase == "resume" || afterUpload) 2L else 1L
                withTimeout(155000) {
                    while (true) {
                        val replica = tasks.replicaState().singleOrNull()
                        val head = replica?.let { tasks.replicaHeads(it.scope) }?.singleOrNull {
                            it.kind == "task" && it.logicalId == record
                        }
                        if (head?.revision == target && replica.packet == null &&
                            notes.dao.syncHead(slot, noteId)?.cloudRevision == target &&
                            journals.rowQueries().links(journal).singleOrNull()?.cloudRevision == target) break
                        check(!afterUpload) { "Missing durable receipt on offline restart" }
                        delay(300)
                    }
                }
                val task = tasks.tasks().single()
                val entry = journals.dao().exportEntries().single()
                check(entry.id == journal)
                val note = notes.snapshot().notes.single()
                check(note.id == noteId && note.deletedAt == null)
                val text = listOf(note.content.title, note.content.text).filter { it.isNotEmpty() }.joinToString("\n")
                check(text == if (target == 2L) "Phone note" else "First note")
                if (target == 2L) {
                    check(task.title == "Phone task" && entry.text == "Phone entry")
                    check(tasks.authoredEdit(task.id) == null)
                    check(journals.dao().draft()?.text == "Phone private draft")
                    check(JournalMedia(context).read(requireNotNull(entry.image)).isNotEmpty())
                    return@runBlocking
                }
                check(task.title == "First task" && entry.text == "First entry")
                if (phase == "offline") {
                    check(network.activeNetwork == null)
                    val draft = notes.beginEdit(note)
                    val updated = note.copy(content = note.content.copy(title = "Phone note", text = ""))
                    val committed = notes.commit(notes.saveDraft(draft.copy(note = updated)))
                    notes.finishDraft(committed)
                    TaskStore.change(context) { it.saveTask(task.copy(title = "Phone task")) }
                    val authored = requireNotNull(tasks.authoredEdit(task.id))
                    val bitmap = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(android.graphics.Color.GRAY)
                    val bytes = ByteArrayOutputStream().use { out ->
                        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out))
                        out.toByteArray()
                    }
                    bitmap.recycle()
                    val image = "${UUID.randomUUID()}.jpg"
                    JournalMedia(context).write(image, bytes, protected = false)
                    val store = JournalStore(journals)
                    val saved = store.saveEdit(entry, "Phone entry", image)
                    store.saveDraft(store.ensureDraft().copy(text = "Phone private draft"))
                    check(network.activeNetwork == null)
                    File(context.cacheDir,"returning-proof").writeText(
                        "${authored.utcMicros} ${saved.updatedAt} ${EnrollmentCrypto.hex(bytes)} ${committed.note.updatedAt}"
                    )
                }
                return@runBlocking
            }
        }
        if (phase == "join") {
            check(account.localOwner() == null)
            val notes = NotesStore(NotesDatabase.get(context))
            notes.initialize()
            check(notes.snapshot().notes.isEmpty())
            check(JournalDatabase.get(context).dao().exportEntries().isEmpty())
            check(TaskStore.snapshot(context).tasks.all {
                it.id == "ce82d838-3481-4e5b-a104-d0281c5ae560" && it.title == "Offline storage fixture"
            })
        }
        if (phase == "join" || phase == "revoked") {
            val socketName = "comfer-qa-" + UUID.randomUUID()
            val rendezvous = File(context.cacheDir, "task-handoff-bridge")
            LocalServerSocket(socketName).use { server ->
                try {
                    rendezvous.writeText(socketName)
                    server.accept().use { peer ->
                        check(peer.peerCredentials.uid == 2000)
                        peer.soTimeout = 150000
                        val input = peer.inputStream.bufferedReader()
                        val output = peer.outputStream.bufferedWriter()
                        fun ask(command: String): String {
                            output.write(command)
                            output.newLine()
                            output.flush()
                            return requireNotNull(input.readLine())
                        }
                        if (phase == "join") {
                            val email = ask("identity")
                            check(email.matches(Regex("[a-z0-9._-]+[+]comfer-jbind-[a-z0-9]+@gmail[.]com")))
                            account.send(email)
                            account.signIn(email, ask("otp"))
                        }
                        val (scope, step) = service.prepare()
                        check(scope.account == expected && scope.covered && step == EnrollmentStep.Recover)
                        service.acknowledge(scope, ask("recover"))
                        if (phase == "join") service.registerReviewed(scope)
                        else {
                            check(WorkspaceRemoval.locked)
                            val error = runCatching { service.registerReviewed(scope) }.exceptionOrNull()
                            check(interrupted && error is IOException && WorkspaceRemoval.locked)
                        }
                    }
                } finally { rendezvous.delete() }
            }
            return@runBlocking
        }

        // Observe the application cold-start transfer without requesting sync.
        val revision = if (phase == "remove") 1L else 2L
        val expectedText = if (revision == 1L) "Handoff first" else "Handoff later"
        val digest = (args.getString("qaPhotoDigest") ?: args.getString("qaNoteDigest"))?.takeIf { phase == "receive" }
        if (digest != null) require(digest.matches(Regex("[a-f0-9]{64}")))
        if (kind == "note") {
            val notes = NotesStore(NotesDatabase.get(context))
            notes.initialize()
            val slot = requireNotNull(service.creationScope())
            val component = context.packageName + "/com.jeerovan.comfer.notes.NotesActivity"
            // MIUI requires an explicit foreground launch. The activity requests sync.
            val launch = InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("am start -W -n $component")
            android.os.ParcelFileDescriptor.AutoCloseInputStream(launch).use {
                check(it.readBytes().decodeToString().contains("Status: ok"))
            }
            withTimeout(115000) {
                while (notes.dao.syncHead(slot, record)?.cloudRevision != revision) delay(300)
            }
            val row = notes.snapshot().notes.single()
            check(row.id == record && row.deletedAt == null)
            check(listOf(row.content.title, row.content.text).filter { it.isNotEmpty() }
                .joinToString("\n") == expectedText)
            if (digest != null) {
                val image = row.content.images.single()
                check(image.offset == 4)
                val bytes = Base64.decode(image.jpeg, Base64.NO_WRAP)
                check(EnrollmentCrypto.hex(bytes) == digest)
            } else {
                check(row.content.images.isEmpty())
            }
        } else if (kind == "journal") {
            val journals = JournalDatabase.get(context)
            withTimeout(115000) {
                while (journals.rowQueries().links(record).singleOrNull()?.cloudRevision != revision) delay(300)
            }
            val entry = journals.dao().exportEntries().single()
            check(entry.id == record && entry.text == expectedText && entry.deletedAt == null)
            if (digest != null) {
                val bytes = JournalMedia(context).read(requireNotNull(entry.image))
                check(EnrollmentCrypto.hex(bytes) == digest)
            } else {
                check(entry.image == null)
            }
        } else withTimeout(115000) {
            val dao = TaskDatabase.get(context).dao()
            while (true) {
                val replica = dao.replicaState().singleOrNull()
                val head = replica?.let { dao.replicaHeads(it.scope) }?.singleOrNull {
                    it.kind == "task" && it.logicalId == record
                }
                if (head != null && head.revision == revision && replica.packet == null) {
                    val row = dao.tasks().single { it.id == head.localId }
                    check(row.title == expectedText)
                    check(dao.tasks().count { it.title.startsWith("Handoff ") } == 1)
                    break
                }
                delay(300)
            }
        }
        val (scope, step) = service.prepare()
        check(scope.account == expected && step == EnrollmentStep.Linked && scope.ownerProof == true)
        val other = service.devices(scope).single { !it.current }
        if (phase == "remove") {
            check(other.id == desktop)
            service.removeDevice(scope, desktop)
            check(service.devices(scope).single().current)
        } else check(other.id != desktop)
    }
}

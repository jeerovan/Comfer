package com.jeerovan.comfer

import android.net.ConnectivityManager
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.notes.Note
import com.jeerovan.comfer.notes.NotesDatabase
import com.jeerovan.comfer.notes.NotesStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Companion to linux_live_note_actions_test. Only a disposable, enrolled beta launcher. */
class HostedNoteActionsTest {
    @Test fun reconcile() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("noteAction")
        assumeTrue(phase != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && context.packageName == "com.jeerovan.comfer.privacyqa")
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val account = PlayBillingAccount(context)
        check(account.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        val service = LauncherEnrollment(context, account)
        val slot = requireNotNull(service.creationScope())
        val store = NotesStore(NotesDatabase.get(context))
        store.initialize()
        fun Note.label() = content.text.ifBlank { content.title }
        suspend fun rows() = store.snapshot().notes.sortedBy { it.order }
        val initial = listOf("Aearly", "Alate", "Bearly", "Blate", "Checkpoint")
        val afterA = listOf("Alate edit", "Bearly", "Blate", "Checkpoint")
        val afterB = listOf("Alate edit", "Blate edit", "Checkpoint")
        val phone = listOf("Checkpoint", "Blate edit", "Alate edit", "AndroidCheckpoint")
        val desktop = phone.drop(1) + phone.first()
        val network = context.getSystemService(ConnectivityManager::class.java)
        if (phase == "deleteA" || phase == "deleteB") {
            check(network.activeNetwork == null)
            val group = phase.last()
            check(rows().map { it.label() }.sorted() == (if (group == 'A') initial else afterA).sorted())
            for (suffix in listOf("early", "late")) {
                val item = rows().single { it.label() == "$group$suffix" }
                val binned = store.mutate(item.id, item.revision) {
                    it.copy(deletedAt = System.currentTimeMillis())
                }
                store.purge(binned)
            }
            check(store.dao.purges(slot).size == 2 && network.activeNetwork == null)
            return@runBlocking
        }
        val expected = when (phase) {
            "initial" -> initial
            "publishA" -> initial.drop(2)
            "verifyA" -> afterA
            "publishB", "verifyB" -> afterB
            "phoneOrder", "publishOrder" -> phone
            "desktopOrder", "restartOrder" -> desktop
            else -> error("Unknown phase")
        }
        if (phase == "phoneOrder") {
            check(network.activeNetwork == null)
            val before = rows()
            check(before.map { it.label() }.sorted() == phone.sorted())
            check(before.map { it.label() } != phone)
            store.reorder(phone.map { title -> before.single { it.label() == title } })
            check(rows().map { it.label() } == phone && network.activeNetwork == null)
            return@runBlocking
        }
        if (phase == "initial") coroutineScope {
            // Home and a foreground reader can both observe the initial empty merge slot.
            val home = async { service.syncNotesFromHome() }
            val foreground = async { LauncherEnrollment(context, account).syncEnrolledNotes(store) }
            home.await()
            foreground.await()
            checkNotNull(store.dao.mergeState(slot))
        }
        val ordered = phase in setOf("publishOrder", "desktopOrder", "restartOrder")
        withTimeout(145000) {
            while (true) {
                // For the cold restart inspect durable local order before any network request.
                if (phase != "restartOrder") service.syncEnrolledNotes(store)
                val notes = rows()
                val labels = notes.map { it.label() }
                val match = if (ordered) labels == expected else labels.sorted() == expected.sorted()
                if (match && notes.all { it.deletedAt == null &&
                        (store.dao.syncHead(slot, it.id)?.cloudRevision ?: 0) > 0 } &&
                    store.dao.purges(slot).isEmpty()) break
                check(phase != "restartOrder") { "Order changed on restart" }
                delay(1200)
            }
        }
    }
}


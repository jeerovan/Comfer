package com.jeerovan.comfer.journals

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.R
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class JournalConfirmationTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun recoveredEntryWaitsThroughCancelAndReopenUntilExplicitSave() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val db = JournalDatabase.get(context)
        val store = JournalStore(db)
        val draft = JournalDraft(key = "qa:" + UUID.randomUUID())
        val session = UUID.randomUUID().toString()
        val text = "QA recovered " + draft.entryId.take(8)
        val held = runBlocking {
            store.dao.putDraft(draft)
            store.speech(draft, session, 0, text, "ending", true, true)!!
        }
        assertNull(runBlocking { store.cloudRevision(held.id) })
        val save = context.getString(R.string.journal_save)
        val cancel = context.getString(R.string.journal_cancel)
        try {
            ActivityScenario.launch(JournalActivity::class.java).use { scenario ->
                fun open() {
                    ui.waitUntil(30000) { ui.onAllNodesWithText(held.text).fetchSemanticsNodes().isNotEmpty() }
                    ui.onNodeWithText(held.text).performClick()
                    ui.waitUntil(10000) { ui.onAllNodesWithTag("journal-edit").fetchSemanticsNodes().isNotEmpty() }
                }
                open()
                ui.onNodeWithContentDescription(cancel).performClick()
                ui.waitUntil(10000) { ui.onAllNodesWithTag("journal-edit").fetchSemanticsNodes().isEmpty() }
                assertEquals(held, runBlocking { store.dao.entry(held.id) })
                assertNull(runBlocking { store.cloudRevision(held.id) })
                scenario.recreate()
                open()
                ui.onNodeWithContentDescription(save).performClick()
                ui.waitUntil(10000) { ui.onAllNodesWithTag("journal-edit").fetchSemanticsNodes().isEmpty() }
                val confirmed = runBlocking { store.dao.entry(held.id)!! }
                assertNull("Save must release the recovered entry even without a text change", confirmed.needsReview)
                assertEquals(held.copy(needsReview = null, updatedAt = confirmed.updatedAt, revision = held.revision + 1), confirmed)
                runBlocking {
                    val ready = store.cloudRevision(held.id)!!
                    assertEquals(confirmed, ready.entry)
                    assertEquals(confirmed.revision, ready.localChange!!.revision)
                    store.speech(draft, session, 0, "Late callback", "", true, false)
                    assertEquals(ready, store.cloudRevision(held.id))
                }
            }
        } finally {
            runBlocking {
                store.dao.entry(held.id)?.let { store.dao.update(it.copy(deletedAt = 1)); store.dao.purge(it.id, it.revision) }
                store.dao.removeDraft(draft.key)
            }
        }
    }
    @Test fun interruptedEntryAndPhotoBecomeOneRetryableRevision() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val path = java.io.File(context.cacheDir, "qa-confirm-${UUID.randomUUID()}.db")
        var db = JournalDatabase.open(context, path.absolutePath)
        try {
            var store = JournalStore(db)
            val draft = store.saveDraft(store.ensureDraft().copy(image = "fixture-photo.jpg"))
            val session = UUID.randomUUID().toString()
            val live = store.speech(draft, session, 0, "Known", "ending", false, false)!!
            assertNull(store.cloudRevision(live.id))
            val held = store.speech(draft, session, 0, "Known ending", "", true, true)!!
            assertNull(store.cloudRevision(held.id))
            assertEquals(held, store.speech(draft, session, 0, "Late final", "", true, false))
            assertNull(db.rawDao().localChange(held.id))
            db.close()
            db = JournalDatabase.open(context, path.absolutePath)
            store = JournalStore(db)
            assertNull(store.cloudRevision(held.id))
            try { store.saveEdit(live, live.text, null); fail("Stale Save") } catch (_: JournalConflict) {}
            assertNull(store.cloudRevision(held.id))
            db.openHelper.writableDatabase.execSQL("CREATE TEMP TRIGGER fail_confirmation BEFORE INSERT ON journal_local_changes BEGIN SELECT RAISE(ABORT,'injected'); END")
            try { store.saveEdit(held, held.text, held.image); fail("Expected storage failure") }
            catch (_: android.database.sqlite.SQLiteException) {}
            assertEquals(held, store.dao.entry(held.id))
            assertNull(store.cloudRevision(held.id))
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_confirmation")
            val confirmed = store.saveEdit(held, "Confirmed ending", held.image)
            val revision = store.cloudRevision(held.id)!!
            assertEquals("Confirmed ending", revision.entry.text)
            assertEquals(draft.image, revision.entry.image)
            assertEquals(held.createdAt, revision.entry.createdAt)
            assertEquals(held.day, revision.entry.day)
            assertEquals(confirmed.updatedAt, revision.localChange!!.editedAtMillis)
            assertEquals(confirmed, store.saveEdit(confirmed, confirmed.text, confirmed.image))
            db.close()
            db = JournalDatabase.open(context, path.absolutePath)
            store = JournalStore(db)
            assertEquals(revision, store.cloudRevision(held.id))
            val next = store.ensureDraft()
            val finished = store.speech(next, UUID.randomUUID().toString(), 0, "Ordinary final", "", true, false)!!
            assertEquals(finished, store.cloudRevision(finished.id)!!.entry)
        } finally {
            db.close()
            context.deleteDatabase(path.absolutePath)
        }
    }

}

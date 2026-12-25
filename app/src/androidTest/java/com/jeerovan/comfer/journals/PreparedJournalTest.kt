package com.jeerovan.comfer.journals

import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.EnrollmentCrypto
import com.jeerovan.comfer.EnrollmentScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class PreparedJournalTest {
    @Test fun rollbackAndNewerEditPreserveOnlyTheirOwnEncryptedParts() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "journal-outbox-${UUID.randomUUID()}.db")
        val db = JournalDatabase.open(context, file.absolutePath)
        val scope = EnrollmentScope("qa-owner", UUID.randomUUID().toString(), UUID.randomUUID().toString(), null)
        val master = EnrollmentCrypto.fresh()
        val identity = EnrollmentCrypto.fresh()
        try {
            val store = JournalStore(db)
            val entry = store.submit(store.saveDraft(store.ensureDraft().copy(text = "a".repeat(400_000))))
            val rows = db.rawDao()
            val change = requireNotNull(rows.localChange(entry.id))
            val source = JournalCloudRevision(entry, change)
            db.withTransaction { PreparedJournal.save(db, "qa-slot", scope, source, 0, master, identity) }
            val copy = requireNotNull(PreparedJournal.read(db, "qa-slot", entry.id))
            val opened = EnrollmentCrypto.openJournalRevision(scope, copy.header.getJSONObject("member"),
                change.mutationId, 0, master, identity, readPayload = { requireNotNull(copy.text) })
            assertEquals(entry.text, opened.document.getString("text"))
            assertNull(PreparedJournal.read(db, "another-account", entry.id))
            val edit = change.copy(revision = change.revision + 1, mutationId = UUID.randomUUID().toString())
            suspend fun replace() {
                rows.recordChange(edit)
                PreparedJournal.save(db, "qa-slot", scope, JournalCloudRevision(entry.copy(text = "Next",
                    revision = edit.revision), edit), 1, master, identity)
            }
            try {
                db.withTransaction { replace(); throw java.io.IOException("Interrupted save") }
            } catch (_: java.io.IOException) {}
            assertEquals(change.mutationId, PreparedJournal.read(db, "qa-slot", entry.id)?.header?.getString("mutation"))
            db.withTransaction { replace() }
            rows.clearUploadParts("qa-slot", entry.id, change.mutationId)
            val next = requireNotNull(PreparedJournal.read(db, "qa-slot", entry.id))
            assertEquals(edit.mutationId, next.header.getString("mutation"))
            assertNull(next.text)
            assertTrue(rows.uploadParts("qa-slot", entry.id, change.mutationId, "text").isEmpty())
        } finally { master.fill(0); identity.fill(0); db.close(); context.deleteDatabase(file.absolutePath) }
    }
}

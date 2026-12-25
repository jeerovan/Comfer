package com.jeerovan.comfer

import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.journals.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class JournalIncomingStoreTest {
    private val scope = "qa"
    private val id = UUID.randomUUID().toString()
    private val mutation = UUID.randomUUID().toString()
    private fun document(text: String, micros: Long) = JSONObject().put("id", id).put("text", text)
        .put("day", 20000).put("sourceZone", "Asia/Kolkata").put("createdUtcMillis", 1000)
        .put("edit", JSONObject().put("id", mutation).put("utcMicros", micros))

    private fun withStore(block: suspend (JournalStore) -> Unit) = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val path = File(context.cacheDir,"journal-incoming-${UUID.randomUUID()}.db")
        val db = JournalDatabase.open(context,path.absolutePath)
        try { block(JournalStore(db)) } finally { db.close(); context.deleteDatabase(path.absolutePath) }
    }

    @Test fun remoteUpdateWaitsForTheOpenDraftAndCanBeRetriedAfterCancel() = withStore { store ->
        store.db.withTransaction { store.receivePut(scope,1,document("First",1000)) { null } }
        val first = requireNotNull(store.dao.entry(id))
        val draft = store.saveDraft(store.beginEdit(first).copy(text = "Unconfirmed"))
        val remote = document("Second",2000)
        val result = runCatching { store.db.withTransaction { store.receivePut(scope,2,remote) { null } } }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals(draft,store.dao.draft(draft.key))
        assertEquals(first,store.dao.entry(id))
        assertEquals(1L,store.db.rawDao().links(id).single().cloudRevision)
        store.discardDraft(draft.key)
        store.db.withTransaction { store.receivePut(scope,2,remote) { null } }
        assertEquals("Second",store.dao.entry(id)?.text)
        assertEquals(2L,store.db.rawDao().links(id).single().cloudRevision)
    }

    @Test fun openingForViewingProtectsTheActiveEditorButDoesNotStallAfterRestart() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val path = File(context.cacheDir,"journal-viewing-${UUID.randomUUID()}.db")
        var db = JournalDatabase.open(context,path.absolutePath)
        try {
            var store = JournalStore(db)
            db.withTransaction { store.receivePut(scope,1,document("First",1000)) { null } }
            val first = requireNotNull(store.dao.entry(id))
            val viewing = store.beginEdit(first)
            val remote = document("Second",2000)
            val live = runCatching { db.withTransaction { JournalStore(db).receivePut(scope,2,remote) { null } } }
            assertTrue(live.exceptionOrNull() is IllegalStateException)
            assertEquals(viewing,store.dao.draft(viewing.key))
            db.close()
            db = JournalDatabase.open(context,path.absolutePath)
            store = JournalStore(db)
            db.withTransaction { store.receivePut(scope,2,remote) { null } }
            assertEquals("Second",store.dao.entry(id)?.text)
            assertNull(store.dao.draft(viewing.key))
            assertEquals(2L,db.rawDao().links(id).single().cloudRevision)
        } finally { db.close(); context.deleteDatabase(path.absolutePath) }
    }

    @Test fun newerPurgeRebasesButANewerRemoteEditRestoresTheEntry() = withStore { store ->
        store.db.withTransaction { store.receivePut(scope,1,document("First",1000)) { null } }
        val archived = store.delete(requireNotNull(store.dao.entry(id)))
        assertEquals(1,store.dao.purge(id,archived.revision))
        val rows = store.db.rawDao()
        val purge = requireNotNull(rows.pendingPurge(scope,id))
        store.db.withTransaction { store.receivePut(scope,2,document("Earlier",purge.utcMicros-1)) { null } }
        assertNull(store.dao.entry(id))
        assertEquals(purge.copy(cloudRevision=2),rows.pendingPurge(scope,id))
        store.db.withTransaction { store.receivePut(scope,3,document("Later",purge.utcMicros+1)) { null } }
        assertNull(rows.pendingPurge(scope,id))
        assertEquals("Later",store.dao.entry(id)?.text)
        assertEquals(3L,rows.links(id).single().cloudRevision)
    }

    @Test fun firstMergeStagesOnlyConfirmedUnassignedEntriesAndResumesOnce() = withStore { store ->
        val rows = store.db.rawDao()
        val original = JournalEntry(id = id, text = "Saved before sign-in", updatedAt = 500L)
        store.dao.insert(original)
        val foreign = original.copy(id = UUID.randomUUID().toString())
        store.dao.insert(foreign)
        rows.rememberCreation(JournalCreationScope(foreign.id, "other-owner"))
        val draft = store.saveDraft(store.beginEdit(original).copy(text = "Still editing"))
        store.stageUnassigned(scope) {}
        assertTrue(rows.capturedMerges(scope).isEmpty())
        store.discardDraft(draft.key)
        repeat(2) { store.stageUnassigned(scope) {} }
        val capture = rows.capturedMerges(scope).single()
        assertEquals(original.id, capture.copyId)
        assertEquals(JournalCloudRevision(original, null), store.frozenMerge(capture))
        assertEquals("other-owner", rows.creationOwner(foreign.id))
        // Another independent head arrived between bootstrap and publication.
        store.db.withTransaction { store.receivePut(scope, 1, document("Cloud", 1000)) { null } }
        val remapped = rows.capturedMerges(scope).single()
        assertNotEquals(id, remapped.copyId)
        assertEquals(original.copy(id = remapped.copyId), store.frozenMerge(remapped).entry)
        assertEquals("Cloud", store.dao.entry(id)?.text)
    }

    @Test fun historicalCollisionKeepsBothOnReplay() = withStore { store ->
        val original = JournalEntry(id = id, text = "Independent", updatedAt = 500L)
        store.dao.insert(original)
        repeat(2) {
            store.db.withTransaction { store.receivePut(scope, 1, document("Remote", 1000)) { null } }
        }
        assertEquals("Remote", store.dao.entry(id)?.text)
        val copyId = store.db.rawDao().exportEntries().single { it.id != id }.id
        assertEquals(original.copy(id = copyId), store.dao.entry(copyId))
        assertNull(store.db.rawDao().localChange(copyId))
        assertEquals(1L, store.db.rawDao().links(id).single().cloudRevision)
    }

    @Test fun acknowledgedCollisionKeepsTheNewerLocalEditAtThePublishedCopyId() = withStore { store ->
        val child = UUID.randomUUID().toString()
        val row = JournalEntry(id = id, text = "Edited after upload", revision = 3)
        val change = JournalLocalChange(id, row.revision, mutation, 3000)
        val rows = store.db.rawDao()
        store.dao.insert(row)
        rows.recordChange(change)
        rows.rememberCreation(JournalCreationScope(id, scope))
        store.db.withTransaction {
            store.materializeCollision(scope, id, child, baseline = 2, accepted = true)
            store.receivePut(scope, 1, document("Independent", 1000)) { null }
        }
        assertEquals("Independent", store.dao.entry(id)?.text)
        assertEquals(row.copy(id = child), store.dao.entry(child))
        assertEquals(change.copy(entryId = child), rows.localChange(child))
        assertEquals(JournalSyncLink(scope, child, 1, 2), rows.changedLinked(scope).single())
        assertTrue(rows.capturedMerges(scope).isEmpty())
    }

    @Test fun receiptOrderedBeforeParentDoesNotCreateAnotherHistoricalCopy() = withStore { store ->
        val child = UUID.randomUUID().toString()
        val row = JournalEntry(id = id, text = "Earlier local entry", revision = 2)
        store.dao.insert(row)
        val rows = store.db.rawDao()
        rows.rememberCreation(JournalCreationScope(id, scope))
        store.db.withTransaction {
            store.materializeCollision(scope, id, child, row.revision, accepted = true)
            store.receivePut(scope, 1, document(row.text, 1000).put("id", child)) { null }
            store.materializeCollision(scope, id, child, row.revision, accepted = true)
            store.receivePut(scope, 1, document("Independent", 2000)) { null }
        }
        assertEquals(row.copy(id = child), store.dao.entry(child))
        assertEquals(setOf(id, child), rows.exportEntries().map { it.id }.toSet())
        assertTrue(rows.changedLinked(scope).isEmpty())
    }

    @Test fun independentLocalEntryIsPreservedWhenTheRemoteIdentityCollides() = withStore { store ->
        val draft = store.saveDraft(JournalDraft(key = "qa", entryId = id, text = "Independent"))
        val local = store.submit(draft)
        store.db.rawDao().rememberCreation(JournalCreationScope(id, "different-owner"))
        val result = runCatching {
            store.db.withTransaction { store.receivePut(scope,1,document("Remote",1000)) { null } }
        }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals(local,store.dao.entry(id))
        assertTrue(store.db.rawDao().links(id).isEmpty())
    }
}

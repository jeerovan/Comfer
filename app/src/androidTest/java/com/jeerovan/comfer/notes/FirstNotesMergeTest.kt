package com.jeerovan.comfer.notes

import com.jeerovan.comfer.*
import org.json.JSONArray
import org.json.JSONObject
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class FirstNotesMergeTest {
    @Test fun replacementRestartsDiscoveryWithoutDroppingMergeSafety() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "replacement-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, NotesDatabase::class.java, name).build()
        var db = open()
        try {
            val store = NotesStore(db, NotesStorageTest.TestCipher())
            val row = NoteMergeRow("scope","old",byteArrayOf(1),byteArrayOf(2),"last",true)
            store.dao.startMerge(row)
            assertEquals(0,store.dao.replaceMergeDevice("other","old","new"))
            assertEquals(1,store.dao.replaceMergeDevice("scope","old","new"))
            db.close()
            db = open()
            val after = NotesStore(db, NotesStorageTest.TestCipher())
            assertEquals(0,after.dao.replaceMergeDevice("scope","old","late"))
            val current = requireNotNull(after.dao.mergeState(row.scope))
            assertEquals("new",current.device)
            assertFalse(current.discoveryReady)
            assertNull(current.discoveryCursor)
            assertArrayEquals(row.safety,current.safety)
            assertArrayEquals(row.members,current.members)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun newNotesLeadManualOrderAndEditsKeepTheirSlot() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "manual-insert-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, NotesDatabase::class.java, name).build()
        val cipher = NotesStorageTest.TestCipher()
        var db = open()
        try {
            var store = NotesStore(db, cipher)
            store.initialize()
            suspend fun create(title: String): Note {
                val saved = store.commit(store.newDraft(NoteContent(title = title)))
                store.finishDraft(saved)
                return saved.note
            }
            val older = create("A")
            val second = create("Z")
            assertEquals(listOf("Z","A"),store.snapshot().notes.sortedBy { it.order }.map { it.content.title })
            store.reorder(listOf(older,second))
            // Seed the old writer's explicit preference. The current writer only emits manual.
            val legacy = cipher.seal("""{"sort":"title","grid":true}""".toByteArray(),"Comfer Notes 1:settings:1:0",false)
            store.dao.putState(requireNotNull(store.dao.state()).copy(payload=legacy,rankFloor=null))
            db.close()
            db = open()
            store = NotesStore(db,cipher)
            assertEquals("manual",store.preferences().sort)
            assertTrue(store.preferences().grid)
            create("Middle")
            val draft = store.beginEdit(requireNotNull(store.note(second.id)))
            val changed = store.saveDraft(draft.copy(note=draft.note.copy(content=NoteContent(title="Edited"))))
            store.finishDraft(store.commit(changed))
            assertEquals(listOf("Middle","A","Edited"),store.snapshot().notes.sortedBy { it.order }.map { it.content.title })
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun authenticatedPeerOrderMovesOnlySharedSlotsAndSurvivesRestart() = verifyPeerOrder(false)
    @Test fun peerOrderResolvesTiedRanksWithoutMovingLocalOnlyNote() = verifyPeerOrder(true)
    private fun verifyPeerOrder(tied: Boolean) = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "peer-order-${UUID.randomUUID()}.db"
        fun open() = androidx.room.Room.databaseBuilder(context, NotesDatabase::class.java, name).build()
        val cipher = NotesStorageTest.TestCipher()
        var db = open()
        try {
            var store = NotesStore(db, cipher)
            store.initialize()
            val saved = store.commit(store.newDraft(NoteContent(title = "Device only")))
            store.finishDraft(saved)
            val slot = saved.note.order
            val left = Note(id="00000000-0000-4000-8000-000000000001", content = NoteContent(title = "A"), order = if (tied) slot else slot-1)
            val right = Note(id="ffffffff-ffff-4fff-bfff-ffffffffffff", content = NoteContent(title = "B"), order = if (tied) slot else slot+1)
            val stamp = NoteEdit.now()
            val scope = EnrollmentScope("subject", "account", "generation", null)
            val initial = NoteMergeRow("order-scope", "device", null, null, null, true)
            store.dao.startMerge(initial)
            val cursor = UUID.randomUUID().toString()
            store.discoverNotes(initial, cursor, listOf(MergeNoteHead(left,stamp,1), MergeNoteHead(right,stamp,1)))
            val previous = requireNotNull(store.dao.mergeState(initial.scope))
            val next = UUID.randomUUID().toString()
            val operation = UUID.randomUUID().toString()
            val key = ByteArray(32) { it.toByte() }
            val member = EnrollmentCrypto.newNoteOrderMember(scope, "notes:unpinned", listOf(right.id,left.id),
                operation, 0, key, NoteEdit.now()).put("revision","1")
            val reply = JSONObject().put("version",1).put("hasMore",false).put("cursor",next)
                .put("groups",JSONArray().put(JSONObject().put("operationId",operation).put("members",JSONArray().put(member))))
            val reader = LauncherNoteSnapshot(scope, key, key) { _,_ -> error("Unexpected snapshot") }
            discoverPublishedNotes(store, previous, scope, reader, { _,_ -> error("Unexpected network call") },
                { action -> runBlocking { action() } }, Result.success(reply))
            db.close()
            db = open()
            store = NotesStore(db,cipher)
            val rows = store.snapshot().notes.sortedWith(compareBy<Note> { it.order }.thenBy { it.id })
            assertEquals(listOf("B","Device only","A"),rows.map { it.content.title })
            assertEquals(next,store.dao.mergeState(initial.scope)?.discoveryCursor)
            assertNull(store.pendingOrder("notes:unpinned"))
            for (row in rows.filter { it.id!=saved.note.id }) assertEquals(stamp,store.authoredEdit(row))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun linkedNoteAndPinGroupAdvanceTogetherAcrossRestart() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "linked-pin-${UUID.randomUUID()}.db"
        val cipher = NotesStorageTest.TestCipher()
        fun open() = Room.databaseBuilder(context, NotesDatabase::class.java, name).build()
        var db = open()
        try {
            var store = NotesStore(db, cipher)
            store.initialize()
            val first = Note(id = UUID.randomUUID().toString(), content = NoteContent(title = "First"), order = 0)
            val second = Note(id = UUID.randomUUID().toString(), content = NoteContent(title = "Second"), order = 1, pinned = true)
            val scope = EnrollmentScope("subject", "account", "generation", null)
            val initial = NoteMergeRow("paired-pin", "device", null, null, null, true)
            val stamp = NoteEdit.now()
            store.dao.startMerge(initial)
            store.discoverNotes(initial, "before", listOf(MergeNoteHead(first, stamp, 1), MergeNoteHead(second, stamp, 1)))
            val operation = UUID.randomUUID().toString()
            val key = ByteArray(32) { it.toByte() }
            val updated = first.copy(pinned = true, content = NoteContent(title = "Edited on peer"))
            val edit = NoteEdit.now()
            val content = EnrollmentCrypto.updatedNoteMember(scope, updated, edit, operation, 1, key, key).put("revision", "2")
            val pinned = EnrollmentCrypto.newNoteOrderMember(scope, "notes:pinned", listOf(second.id, first.id),
                operation, 0, key, edit).put("revision", "1")
            val cursor = UUID.randomUUID().toString()
            val group = JSONObject().put("operationId", operation).put("members", JSONArray().put(content).put(pinned))
            val reply = JSONObject().put("version", 1).put("hasMore", false).put("cursor", cursor).put("groups", JSONArray().put(group))
            val reader = LauncherNoteSnapshot(scope, key, key) { _,_ -> error("Unexpected snapshot") }
            discoverPublishedNotes(store, requireNotNull(store.dao.mergeState(initial.scope)), scope, reader,
                { _,_ -> error("Unexpected network call") }, { action -> runBlocking { action() } }, Result.success(reply))
            db.close()
            db = open()
            store = NotesStore(db, cipher)
            val rows = store.snapshot().notes.sortedBy { it.order }
            assertEquals(listOf("Second", "Edited on peer"), rows.map { it.content.title })
            assertTrue(rows.all { it.pinned })
            assertEquals(2L, store.dao.syncHead(initial.scope, first.id)?.cloudRevision)
            assertEquals(cursor, store.dao.mergeState(initial.scope)?.discoveryCursor)
            assertNull(store.pendingOrder("notes:pinned"))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun reorderKeepsContentTimeAndPersistsAnIndependentDrag() = runBlocking<Unit> {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="drag-${UUID.randomUUID()}.db"
        val cipher=NotesStorageTest.TestCipher()
        fun open()=Room.databaseBuilder(context,NotesDatabase::class.java,name).build()
        var db=open()
        try {
            var store=NotesStore(db,cipher)
            store.initialize()
            val notes=listOf("One","Two").map { title ->
                val draft=store.commit(store.newDraft(NoteContent(title=title)))
                store.finishDraft(draft)
                draft.note
            }.sortedWith(compareBy<Note>{it.order}.thenBy{it.id})
            val stamps=notes.associate { it.id to store.authoredEdit(it) }
            val stamp=NoteEdit.now()
            store.reorder(notes.reversed(),stamp)
            db.close();db=open();store=NotesStore(db,cipher)
            val saved=store.snapshot().notes.sortedBy { it.order }
            assertEquals(notes.reversed().map { it.id },saved.map { it.id })
            for(note in saved) {
                assertEquals(notes.single { it.id==note.id }.updatedAt,note.updatedAt)
                assertEquals(stamps[note.id],store.authoredEdit(note))
            }
            val drag=requireNotNull(store.pendingOrder("notes:unpinned"))
            assertEquals(stamp,drag.edit)
            assertEquals(saved.map { it.id },drag.members)
            assertNull(store.pendingOrder("notes:pinned"))
            store.reorder(saved,NoteEdit.now())
            assertEquals(drag,store.pendingOrder("notes:unpinned"))
        } finally {db.close();context.deleteDatabase(name)}
    }

    @Test fun undatedManualOrderOnlyWinsWhenThereIsNoSharedOrder() = runBlocking<Unit> {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        for (hasSharedOrder in listOf(false,true)) {
            val name="order-${UUID.randomUUID()}.db"
            val cipher=NotesStorageTest.TestCipher()
            fun open()=Room.databaseBuilder(context,NotesDatabase::class.java,name).build()
            var db=open()
            try {
                var store=NotesStore(db,cipher)
                store.initialize()
                val saved=listOf("A","B","C").map { title ->
                    val draft=store.commit(store.newDraft(NoteContent(title=title)))
                    store.finishDraft(draft)
                    draft.note
                }
                store.reorder(saved.reversed())
                // Historical builds only retained note positions.
                store.dao.clearOrderIntents()
                store.preferences(store.preferences().copy(sort="manual"))
                val heads=saved.mapIndexed { index,n -> MergeNoteHead(n.copy(order=index.toLong()),NoteEdit.now(),1) }
                val desired=listOf(saved[1],saved[0],saved[2]).map { it.id }
                val orders=if(hasSharedOrder) mapOf("notes:unpinned" to desired) else emptyMap()
                store.acceptNoteMerge("scope","device",store.mergeSource("scope"),heads,emptySet(),sharedOrders=orders)
                db.close()
                db=open()
                store=NotesStore(db,cipher)
                val expected=if(hasSharedOrder) listOf("B","A","C") else listOf("C","B","A")
                assertEquals(expected,store.snapshot().notes.sortedBy { it.order }.map { it.content.title })
                store.verifyNoteMerge("scope","device",heads.associateBy { it.note.id })
                assertNull(store.dao.mergeState("scope")?.safety)
                val first=heads.first().note
                val synced=first.copy(content=first.content.copy(text="Later text"))
                store.applyPublishedNotes("scope",listOf(PublishedNoteChange(first,2,synced,NoteEdit.now())))
                db.close()
                db=open()
                store=NotesStore(db,cipher)
                val afterEdit=store.snapshot().notes.sortedWith(compareBy<Note> { it.order }.thenBy { it.id })
                assertEquals("Later text",afterEdit.single { it.id==first.id }.content.text)
                assertEquals(expected,afterEdit.map { it.content.title })
                assertEquals(afterEdit.size,afterEdit.map { it.order }.distinct().size)
            } finally {db.close();context.deleteDatabase(name)}
        }
    }

    @Test fun anUncommittedDraftSurvivesACloudTombstoneAtItsOldIdentity() = runBlocking<Unit> {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        try {
            val store=NotesStore(db,NotesStorageTest.TestCipher())
            store.initialize()
            val draft=store.newDraft(NoteContent(text="Never committed"))
            store.acceptNoteMerge("scope","device",store.mergeSource("scope"),emptyList(),setOf(draft.note.id))
            val moved=store.drafts().single()
            assertEquals(draft.id,moved.id)
            assertNotEquals(draft.note.id,moved.note.id)
            assertEquals(draft.note.content,moved.note.content)
            assertTrue(store.snapshot().notes.isEmpty())
            assertTrue(store.dao.newPublications("scope").isEmpty())
            assertEquals("Never committed",store.commit(moved).note.content.text)
        } finally { db.close() }
    }

    @Test fun noteAtTheInlineLimitIsRetainedForDeferredPublication() = runBlocking<Unit> {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        try {
            val store=NotesStore(db,NotesStorageTest.TestCipher())
            store.initialize()
            val original=store.commit(store.newDraft(NoteContent(text="a".repeat(256*1024))))
            store.finishDraft(original)
            val source = store.mergeSource("scope")
            assertTrue(source.notes.isEmpty())
            assertEquals(setOf(original.note.id), source.heldPhotos.keys)
            store.acceptNoteMerge("scope", "device", source, emptyList(), emptySet())
            store.verifyNoteMerge("scope", "device", emptyMap())
            assertEquals(listOf(original.note.id), store.dao.newPublications("scope"))
            assertTrue(store.note(original.note.id)?.content == original.note.content)
        } finally { db.close() }
    }


    @Test fun confirmingTheReviewedNotesKeepsBothInOrderAndRetainsDraftAfterRestart() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "merge-${UUID.randomUUID()}.db"
        val cipher = NotesStorageTest.TestCipher()
        fun open() = Room.databaseBuilder(context, NotesDatabase::class.java, name).build()
        var db = open()
        try {
            var store = NotesStore(db, cipher)
            store.initialize()
            val saved = store.commit(store.newDraft(NoteContent(title="Weekend", text="Local")))
            val id = saved.note.id
            val local = store.mergeSource("fixture")
            val remote = saved.note.copy(content=NoteContent(title="Weekend",text="Cloud"),order=7)
            val edit = NoteEdit(1000000, UUID.randomUUID().toString())
            val head = MergeNoteHead(remote,edit,3)
            assertEquals("Local", store.note(id)!!.content.text)
            assertTrue(store.dao.newPublications("fixture").isEmpty())
            val changed = store.saveDraft(saved.copy(note=saved.note.copy(content=NoteContent(text="Unfinished"))))
            try {
                store.acceptNoteMerge("fixture","device",local,listOf(head), emptySet())
                fail("Approval from before a local draft change must expire")
            } catch (_: NotesConflict) {}
            assertEquals("Local",store.note(id)!!.content.text)
            store.acceptNoteMerge("fixture","device",store.mergeSource("fixture"),listOf(head),emptySet())
            db.close()
            db=open()
            store=NotesStore(db,cipher)
            val merged=store.snapshot().notes.sortedBy { it.order }
            assertEquals(listOf("Cloud","Local"),merged.map { it.content.text })
            assertEquals(id,merged.first().id)
            assertNotEquals(id,merged.last().id)
            val draft=store.drafts().single()
            assertEquals(changed.note.content,draft.note.content)
            assertEquals(merged.last().id,draft.note.id)
            assertEquals(listOf(merged.last().id),store.dao.newPublications("fixture"))
            assertNotNull(store.dao.mergeState("fixture")!!.safety)
        } finally { db.close();context.deleteDatabase(name) }
    }
}

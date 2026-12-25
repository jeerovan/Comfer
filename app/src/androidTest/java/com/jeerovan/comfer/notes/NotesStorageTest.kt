package com.jeerovan.comfer.notes

import androidx.room.Room
import com.jeerovan.comfer.EnrollmentScope
import com.jeerovan.comfer.EnrollmentCrypto
import com.jeerovan.comfer.syncNoteLabels
import org.json.JSONObject
import org.json.JSONArray
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

class NotesStorageTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: NotesDatabase
    private lateinit var store: NotesStore
    private lateinit var crypto: TestCipher
    class TestCipher : NotesCipher {
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var failNote = false
        var upgradeRequired = false
        var sealsUntilFailure = Int.MAX_VALUE
        override fun needsSessionUpgrade(bytes: ByteArray, protected: Boolean) = upgradeRequired && protected
        override fun seal(bytes: ByteArray, identity: String, protected: Boolean): ByteArray {
            check(sealsUntilFailure-- > 0) { "Injected upgrade failure" }
            if(failNote && identity.contains(":note:")) throw java.io.IOException("Injected full storage")
            if(protected) NotesSession.requireUnlocked()
            val c=Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE,key); c.updateAAD(identity.toByteArray())
            return c.iv + c.doFinal(bytes)
        }
        override fun open(bytes: ByteArray, identity: String, protected: Boolean): ByteArray {
            if(protected) NotesSession.requireUnlocked()
            val c=Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,bytes.copyOfRange(0,12)));c.updateAAD(identity.toByteArray())
            return c.doFinal(bytes.copyOfRange(12,bytes.size))
        }
    }
    @Before fun setup() = runBlocking {
        db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        crypto=TestCipher();store=NotesStore(db,crypto);store.initialize()
    }
    @After fun close() { db.close();NotesSession.lock() }
    private suspend fun saved(text:String):NoteDraft = store.commit(store.saveDraft(store.newDraft().let { it.copy(note=it.note.copy(content=NoteContent(text=text))) }))
    @Test fun textEditKeepsLabelThatArrivedAfterOpeningTheEditor() = runBlocking {
        val draft=saved("Train")
        val work=NoteLabel(name="Work",tag=true)
        store.saveLabel(work)
        store.prepareLabels()
        val edit=NoteEdit.now()
        store.applyLabels(JSONArray().put(JSONObject().put("label",work.id)
            .put("item",draft.note.id).put("assigned",true)
            .put("utcMicros",edit.utcMicros).put("id",edit.id)))
        assertEquals(setOf(work.id),store.note(draft.note.id)!!.tags)
        val typed=draft.copy(note=draft.note.copy(content=NoteContent(text="Edited")))
        val result=store.commit(store.saveDraft(typed))
        assertEquals("Edited",result.note.content.text)
        assertEquals(setOf(work.id),result.note.tags)
        assertEquals(setOf(work.id),store.note(draft.note.id)!!.tags)
    }
    @Test fun lateLinksSurviveCommitAndAnExplicitToggleOfAnotherLabel() = runBlocking {
        val first=saved("Train")
        val work=NoteLabel(name="Work",tag=true)
        val travel=NoteLabel(name="Travel",tag=true)
        store.saveLabel(work)
        store.saveLabel(travel)
        store.prepareLabels()
        val typing=first.copy(note=first.note.copy(content=NoteContent(text="Later")))
        val saved=store.saveDraft(typing,editorBase=first.note)
        val edit=NoteEdit.now()
        store.applyLabels(JSONArray().put(JSONObject().put("label",work.id)
            .put("item",first.note.id).put("assigned",true)
            .put("utcMicros",edit.utcMicros).put("id",edit.id)))
        val committed=store.commit(saved)
        assertEquals(setOf(work.id),committed.note.tags)
        val stale=committed.note.copy(tags=emptySet())
        val added=store.saveDraft(committed.copy(note=stale.copy(tags=setOf(travel.id))),editorBase=stale)
        val result=store.commit(added)
        assertEquals(setOf(work.id,travel.id),result.note.tags)
        val removed=store.saveDraft(result.copy(note=result.note.copy(tags=setOf(work.id))),editorBase=result.note)
        assertEquals(setOf(work.id),store.commit(removed).note.tags)
        assertEquals("Later",store.note(first.note.id)!!.content.text)
    }
    @Test fun lockedLabelPacketAdvancesOnceAndProjectsOnNormalUnlock() {
        val scope=EnrollmentScope("labels","00000000-0000-4000-8000-000000000001","00000000-0000-4000-8000-000000000002",null)
        val key=ByteArray(32)
        val note=runBlocking {
            val draft=saved("Train")
            store.prepareLabels()
            NotesSession.authorize()
            store.preferences(store.preferences().copy(moduleLocked=true))
            NotesSession.lock()
            draft.note
        }
        val work=NoteLabel(name="Work",tag=true)
        fun edit() = NoteEdit.now().let {
            JSONObject().put("label",work.id).put("id",it.id).put("utcMicros",it.utcMicros)
        }
        val changes=JSONArray().put(edit().put("name",work.name).put("tag",true))
            .put(edit().put("item",note.id).put("assigned",true))
        val op=java.util.UUID.randomUUID().toString()
        val group=JSONObject().put("operationId",op)
            .put("envelope",EnrollmentCrypto.sealLabels(scope,op,changes,key))
        var calls=0
        repeat(2) {
            syncNoteLabels(store,"s",scope,key,JSONObject().put("labelCursor",op),{runBlocking { it() }}) {
                calls++
                JSONObject().put("version",1).put("cursor",op)
                    .put("groups",JSONArray().put(group)).put("hasMore",false)
            }
        }
        assertEquals(1,calls)
        runBlocking {
            assertFalse(NotesSession.unlocked())
            assertNotNull(store.dao.labelAction("project"))
            NotesSession.authorize()
            store.prepareLabels()
            assertEquals(setOf(work.id),store.note(note.id)!!.tags)
            assertEquals(setOf(work.id),store.drafts().single().note.tags)
            assertNull(store.dao.labelAction("project"))
        }
    }
    @Test fun retryLabelCreationAndDeleteWhileAnOfflineEditorStillHasTravel() {
        val scope=EnrollmentScope("labels","00000000-0000-4000-8000-000000000001","00000000-0000-4000-8000-000000000002",null)
        val travel=NoteLabel(name="Travel",tag=true)
        val key=ByteArray(32)
        val draft=runBlocking {
            store.saveLabel(travel)
            val initial=saved("Train")
            val d=store.commit(store.saveDraft(initial.copy(note=initial.note.copy(tags=setOf(travel.id)))))
            store.dao.putSyncHead(NoteSyncHead("s",d.note.id,1,byteArrayOf()))
            d
        }
        fun sync(cursor:Any,send:(JSONObject)->JSONObject) =
            syncNoteLabels(store,"s",scope,key,JSONObject().put("labelCursor",cursor),{ runBlocking { it() } },send)
        var frozen=""
        try {
            sync(JSONObject.NULL){ frozen=it.toString();throw java.io.IOException("lost reply") }
            fail()
        } catch(_:java.io.IOException){}
        assertTrue(frozen.isNotEmpty() && !frozen.contains("Travel"))
        runBlocking {
            val snapshot=NotesBackup.local(db)
            db.dao().clearLabelActions()
            NotesBackup.restoreLocal(db,snapshot)
        }
        store=NotesStore(db,crypto)
        sync(JSONObject.NULL){packet->
            assertEquals(frozen,packet.toString())
            val op=packet.getString("operationId")
            val changes=EnrollmentCrypto.openLabels(scope,op,packet.getJSONObject("envelope"),key)
            assertEquals(2,changes.length())
            assertEquals(draft.note.id,changes.getJSONObject(1).getString("item"))
            JSONObject().put("version",1).put("cursor",op).put("accepted",op)
                .put("groups",JSONArray().put(packet)).put("hasMore",false)
        }
        val op=java.util.UUID.randomUUID().toString()
        val edit=NoteEdit.now()
        val remove=JSONObject().put("label",travel.id).put("name",JSONObject.NULL).put("tag",true)
            .put("utcMicros",edit.utcMicros).put("id",edit.id)
        val group=JSONObject().put("operationId",op)
            .put("envelope",EnrollmentCrypto.sealLabels(scope,op,JSONArray().put(remove),key))
        sync(op){ request->
            assertFalse(request.has("operationId"))
            JSONObject().put("version",1).put("cursor",op)
                .put("groups",JSONArray().put(group)).put("hasMore",false)
        }
        runBlocking {
            val stale=draft.copy(note=draft.note.copy(content=NoteContent(text="Later text")))
            val result=store.commit(store.saveDraft(stale))
            assertEquals("Later text",result.note.content.text)
            assertTrue(result.note.tags.isEmpty())
            assertFalse(store.labels().any{it.id==travel.id})
        }
        sync(op){ error("Unchanged label state must not make a request") }
    }
    @Test fun exchangeSyntheticLabelPacketWithCompanion() {
        val input=context.cacheDir.resolve("qa-flutter-label.json")
        org.junit.Assume.assumeTrue(input.isFile)
        val scope=EnrollmentScope("labels","00000000-0000-4000-8000-000000000001","00000000-0000-4000-8000-000000000002",null)
        val key=ByteArray(32)
        val id="00000000-0000-4000-8000-000000000040"
        val packet=JSONObject(input.readText())
        val op=packet.getString("operationId")
        runBlocking {
            val source=store.newDraft()
            val original=store.commit(store.saveDraft(source.copy(note=source.note.copy(content=NoteContent(text="Train")))))
            store.finishDraft(original)
            val snapshot=store.snapshot()
            store.replace(snapshot.copy(notes=listOf(original.note.copy(id=id))))
            store=NotesStore(db,crypto)
            store.initialize()
        }
        syncNoteLabels(store,"s",scope,key,JSONObject().put("labelCursor",op),{runBlocking { it() } }) {
            JSONObject().put("version",1).put("cursor",op).put("groups",JSONArray().put(packet)).put("hasMore",false)
        }
        runBlocking {
            val label=store.labels().single { it.name=="Travel" }
            val work=store.labels().single { it.name=="Work" }
            assertEquals(setOf(label.id,work.id),store.note(id)!!.tags)
            store.removeLabel(label.id)
        }
        syncNoteLabels(store,"s",scope,key,JSONObject().put("labelCursor",op),{runBlocking { it() } }) { body ->
            val next=body.getString("operationId")
            context.cacheDir.resolve("qa-android-label.json").writeText(body.toString())
            JSONObject().put("version",1).put("cursor",next).put("accepted",next)
                .put("groups",JSONArray().put(body)).put("hasMore",false)
        }
    }
    @Test fun labelReceivedBeforeItsNoteSurvivesLaterTextDiscovery() = runBlocking {
        val merge=NoteMergeRow("labels","peer",null,null)
        store.dao.startMerge(merge)
        val note=Note(content=NoteContent(text="Train"))
        val label=NoteLabel(name="Work",tag=true)
        store.prepareLabels()
        fun edit()=JSONObject().put("label",label.id).put("id",NoteEdit.now().id).put("utcMicros",12)
        store.applyLabels(JSONArray()
            .put(edit().put("name",label.name).put("tag",true))
            .put(edit().put("item",note.id).put("assigned",true)))
        store.discoverNotes(merge,"next",listOf(MergeNoteHead(note,NoteEdit.now(),1)))
        assertEquals(setOf(label.id),store.note(note.id)!!.tags)
        val updated=note.copy(content=NoteContent(text="Later"))
        store.discoverNotes(store.dao.mergeState("labels")!!,"last",listOf(MergeNoteHead(updated,NoteEdit.now(),2)))
        assertEquals("Later",store.note(note.id)!!.content.text)
        assertEquals(setOf(label.id),store.note(note.id)!!.tags)
    }
    @Test fun firstMergeAcceptsAnExistingLabeledNoteWithoutDroppingMembership() = runBlocking {
        val travel=NoteLabel(name="Travel",tag=true)
        val book=NoteLabel(name="Trips")
        store.saveLabel(travel)
        store.saveLabel(book)
        val original=saved("Train")
        store.finishDraft(original)
        store.mutate(original.note.id,original.note.revision) {
            it.copy(tags=setOf(travel.id),notebook=book.id)
        }
        val captured=NotesStore(db,crypto).mergeSource("labels").notes.single()
        assertEquals(setOf(travel.id),captured.tags)
        assertEquals(book.id,captured.notebook)
    }
    @Test fun rejectedProtectedCreationKeepsOneCopyAcrossAReceiptRacingWithUnlock() = runBlocking {
        val scope="owner"
        NotesSession.authorize()
        store.preferences(store.preferences().copy(moduleLocked=true))
        for(receiptBeforeUnlock in listOf(true,false)) {
            val fresh=store.newDraft(creationScope=scope)
            val saved=store.commit(store.saveDraft(fresh.copy(note=fresh.note.copy(content=NoteContent(text="First")))),creationScope=scope)
            val id=saved.note.id
            val original=requireNotNull(store.freezeProtectedPublication(scope,id) { _,_,_ -> "original" })
            val latest=store.commit(store.saveDraft(saved.copy(note=saved.note.copy(content=NoteContent(text="Later")))))
            store.freezeProtectedPublication(scope,id) { _,_,_ -> "latest" }
            val working=store.saveDraft(latest.copy(note=latest.note.copy(content=NoteContent(text="Working draft"))))
            NotesSession.lock()
            assertTrue(store.retargetRejectedProtectedCreation(scope,original) { _,packet ->
                assertEquals("latest",packet.following?.body)
                "retry"
            })
            val next=requireNotNull(store.preparedProtectedNote(scope,id))
            val copy=requireNotNull(next.collisionCopy).id
            assertFalse(store.retargetRejectedProtectedCreation(scope,original) { _,_ -> error("Double allocation") })
            if(receiptBeforeUnlock) store.acknowledgePreparedNote(scope,next,1)
            NotesSession.authorize()
            assertEquals(copy,store.materializeProtectedCopy(scope,id))
            assertNull(store.note(id))
            assertEquals(latest.note.copy(id=copy),store.note(copy))
            assertEquals("Working draft",store.drafts().single { it.id==working.id }.note.content.text)
            store.acknowledgePreparedNote(scope,next,1)
            store.acknowledgePreparedNote(scope,next,1)
            assertEquals(1L,store.dao.syncHead(scope,copy)?.cloudRevision)
            assertNull(store.preparedProtectedNote(scope,copy))
            assertNull(store.freezeProtectedPublication(scope,copy) { _,_,_ -> error("Echo after receipt") })
        }
    }

    @Test fun protectedDiscoveryKeepsIndependentCreationAndItsWorkingDraftAcrossReplay() = runBlocking {
        NotesSession.authorize()
        store.preferences(store.preferences().copy(moduleLocked=true))
        val local=saved("Original on Android")
        val original=local.note
        val working=store.saveDraft(local.copy(note=original.copy(content=NoteContent(text="Still typing"))))
        val scope="workspace"
        val peer=original.copy(content=NoteContent(text="Original on Mac"))
        val stamp=NoteEdit.now()
        val incoming=NoteDiscovery(scope,"wire",1,java.util.UUID.randomUUID().toString(),"member")
        store.adoptProtectedNote(scope,original.id)
        store.receiveDiscovery(incoming)
        store.applyDiscovery(incoming,peer,stamp)
        store.applyDiscovery(incoming,peer,stamp)
        assertEquals("Original on Mac",store.note(original.id)?.content?.text)
        val copy=store.dao.allSyncHeads().single { it.cloudRevision==0L }
        assertNotEquals(original.id,copy.noteId)
        assertEquals(original.copy(id=copy.noteId),store.note(copy.noteId))
        val recovered=store.drafts().single { it.id==working.id }
        assertEquals(copy.noteId,recovered.note.id)
        assertEquals("Still typing",recovered.note.content.text)
        assertNull(store.dao.discovery(scope,"wire"))
    }

    @Test fun firstAuthorizedAdoptionPreservesHistoricalSaveAndDoesNotClaimOtherAccountsOrDrafts() = runBlocking {
        NotesSession.authorize()
        store.preferences(store.preferences().copy(moduleLocked = true))
        val legacy = saved("Saved before cloud sync").note
        val row = requireNotNull(store.dao.note(legacy.id))
        store.dao.put(row.copy(authoredEdit = null)) // Play-era rows predate authored edit stamps.
        val other = saved("Already belongs to another workspace").note
        store.dao.putSyncHead(NoteSyncHead("other", other.id, 2, byteArrayOf()))
        val draft = store.newDraft(NoteContent(text = "Still a draft"))
        assertEquals(listOf(legacy.id), store.dao.unassignedProtectedNotes())
        NotesSession.lock()
        try {
            store.adoptProtectedNote("enrolled", legacy.id)
            fail("Adoption read a protected row before its first unlock")
        } catch (_: NotesLocked) {}
        assertNull(store.dao.syncHead("enrolled", legacy.id))
        NotesSession.authorize()
        store.adoptProtectedNote("enrolled", other.id)
        store.adoptProtectedNote("enrolled", draft.note.id)
        store.adoptProtectedNote("enrolled", legacy.id)
        val stamp = requireNotNull(store.authoredEdit(legacy))
        store.adoptProtectedNote("enrolled", legacy.id)
        assertEquals(stamp, store.authoredEdit(legacy))
        assertEquals(legacy.updatedAt * 1000, stamp.utcMicros)
        assertEquals(legacy, store.note(legacy.id))
        assertEquals(listOf(legacy.id), store.dao.protectedNotesWithoutPacket("enrolled"))
        assertEquals(listOf("other"), store.dao.headsFor(other.id).map { it.scope })
        assertTrue(store.dao.headsFor(draft.note.id).isEmpty())
    }

    @Test fun sessionKeyUpgradePreservesContentAndRollsBackPartialFailure() = runBlocking {
        NotesSession.authorize()
        store.preferences(store.preferences().copy(moduleLocked = true))
        val first = saved("First protected content")
        val second = saved("Second protected content")
        val beforeRows = db.dao().page()
        val beforeDrafts = store.drafts()
        crypto.upgradeRequired = true
        crypto.sealsUntilFailure = 1
        try { store.upgradeProtectedContent(); fail("Partial upgrade committed") } catch (_: IllegalStateException) { }
        beforeRows.forEach { assertArrayEquals(it.payload, db.dao().note(it.id)!!.payload) }
        assertEquals(beforeDrafts, store.drafts())
        crypto.sealsUntilFailure = Int.MAX_VALUE
        store.upgradeProtectedContent()
        assertEquals(first.note, store.note(first.note.id))
        assertEquals(second.note, store.note(second.note.id))
        assertEquals(beforeDrafts, store.drafts())
        beforeRows.forEach { assertFalse(it.payload.contentEquals(db.dao().note(it.id)!!.payload)) }
    }
    @Test fun durableLongUnicodeDraftAndCommittedStateSurviveNewStore() = runBlocking {
        val text="हिन्दी 中文 <literal> 👩🏽‍💻\n".repeat(6000)
        val draft=saved(text)
        val reopened=NotesStore(db,crypto)
        assertEquals(text,reopened.note(draft.note.id)!!.content.text)
        assertEquals(draft,reopened.drafts().single())
        assertFalse(db.dao().note(draft.note.id)!!.payload.toString(Charsets.UTF_8).contains("literal"))
        store.finishDraft(draft);assertTrue(store.drafts().isEmpty())
    }
    @Test fun draftAboveTheOldOneMegabyteLimitPersistsBeforeCommit() = runBlocking {
        val first=saved("keep this version")
        val input=first.copy(note=first.note.copy(content=NoteContent(text="x".repeat(1_000_001))))
        val draft = store.saveDraft(input)
        assertEquals("keep this version", store.note(first.note.id)!!.content.text)
        assertTrue(store.drafts().single().note.content.text == input.note.content.text)
        store.commit(draft)
        assertTrue(store.note(first.note.id)!!.content.text == input.note.content.text)
    }
    @Test fun failedCommitRetainsDraftAndOldNote() = runBlocking {
        val first=saved("old")
        val next=store.saveDraft(first.copy(note=first.note.copy(content=NoteContent(text="new"))))
        crypto.failNote=true
        try { store.commit(next);fail() } catch(_:java.io.IOException) { }
        assertEquals("old",store.note(first.note.id)!!.content.text)
        assertEquals("new",store.drafts().single().note.content.text)
        crypto.failNote=false
        assertEquals("new",store.commit(next).note.content.text)
    }
    @Test fun staleWritesAndDatasetReplacementCannotOverwriteNewerEdits() = runBlocking {
        val first=saved("initial")
        val second=store.saveDraft(first.copy(note=first.note.copy(content=NoteContent(text="newer"))))
        try {store.saveDraft(first);fail()} catch(_:NotesConflict){}
        store.mutate(first.note.id,first.note.revision) { it.copy(pinned=true) }
        try {store.commit(second);fail()} catch(_:NotesConflict){}
        assertEquals("newer",store.drafts().single().note.content.text)
        val snapshot=store.snapshot();store.replace(snapshot)
        try {store.commit(second);fail()} catch(_:NotesConflict){}
        assertEquals(snapshot.notes,NotesStore(db,crypto).snapshot().notes)
    }
    @Test fun emptyCaptureAndLegacyChecklistPreserveContent() = runBlocking {
        val empty=store.newDraft();val committed=store.commit(empty)
        assertNull(store.note(empty.note.id));store.finishDraft(committed)
        val content=NoteContent(checklist=true,items=listOf(NoteItem(text="first"),NoteItem(text="second")))
        val checked=content.copy(items=content.items.map { it.copy(checked=true) })
        assertEquals("[x] first\n[x] second",checked.asText().text)
        val note=saved("placeholder")
        val updated=store.mutate(note.note.id,note.note.revision){it.copy(content=checked)}
        assertNull(updated.deletedAt);assertFalse(updated.archived)
        val migrated = requireNotNull(NotesStore(db,crypto).note(updated.id))
        assertEquals(checked.items.map { it.id }, migrated.content.marks.map { it.value })
        assertEquals("[x] first\n[x] second", migrated.content.text)
        assertEquals(updated.updatedAt, migrated.updatedAt)
        assertEquals(updated.revision, migrated.revision)
        assertTrue(migrated.hasSupportedSyncContent())
        val before = NoteFormatting.canvas(migrated.content)
        val after = "🚆 Trip" + before.replaceFirst("[x]", "[ ]")
        val shifted = NoteFormatting.rebase(migrated.content.marks,before,"🚆 Trip"+before)
        val toggled = NoteFormatting.rebase(shifted,"🚆 Trip"+before,after)
        assertEquals(checked.items.map { it.id }, toggled.map { it.value })
        assertEquals(listOf("[ ]","[x]"),toggled.map { after.substring(it.start,it.end) })
    }
    @Test fun batchFailureRollsBackAndUndoProtectsLaterEdits() = runBlocking {
        val a=saved("a").note;val b=saved("b").note
        store.mutate(b.id,b.revision){it.copy(pinned=true)}
        try {store.batch(listOf(a,b)){it.copy(deletedAt=1)};fail()}catch(_:NotesConflict){}
        assertNull(store.note(a.id)!!.deletedAt)
        val after=store.batch(listOf(a)){it.copy(deletedAt=1)}
        store.mutate(a.id,after.single().revision){it.copy(pinned=true)}
        try {store.undo(listOf(a),after);fail()}catch(_:NotesConflict){}
        assertTrue(store.note(a.id)!!.pinned)
    }
    @Test fun privateCopyUsesProtectedStorageFromItsFirstWrite() = runBlocking {
        NotesSession.authorize()
        val copy=store.newDraft(NoteContent(text="private copied draft"),protected=true)
        assertTrue(db.dao().draft(copy.id)!!.protected)
        NotesSession.lock()
        assertTrue(store.drafts().isEmpty())
        try{store.snapshot();fail()}catch(_:NotesLocked){}
    }
    @Test fun protectedDraftAndContentUnavailableAfterRelock() = runBlocking {
        val draft=saved("private fixture")
        NotesSession.authorize()
        val protected=store.saveDraft(draft.copy(note=draft.note.copy(protected=true)))
        store.commit(protected)
        NotesSession.lock()
        assertTrue(store.drafts().isEmpty())
        try {store.note(draft.note.id);fail()}catch(_:NotesLocked){}
        try {store.snapshot();fail()}catch(_:NotesLocked){}
        NotesSession.authorize();assertEquals("private fixture",store.note(draft.note.id)!!.content.text)
    }
    @Test fun ciphertextRejectsRowSubstitution() = runBlocking {
        val first=saved("first");val second=saved("second")
        val a=db.dao().note(first.note.id)!!;val b=db.dao().note(second.note.id)!!
        db.dao().put(b.copy(payload=a.payload))
        try {store.note(second.note.id);fail()}catch(_:java.security.GeneralSecurityException){}
        assertEquals("first",store.note(first.note.id)!!.content.text)
    }
    @Test fun moduleLockReencryptsExistingNotesAndDraftsAtomically() = runBlocking {
        val first=saved("module fixture")
        NotesSession.authorize();store.preferences(store.preferences().copy(moduleLocked=true))
        assertTrue(db.dao().note(first.note.id)!!.protected)
        assertTrue(db.dao().drafts().single().protected)
        NotesSession.lock()
        try {store.note(first.note.id);fail()}catch(_:NotesLocked){}
        NotesSession.authorize();store.preferences(store.preferences().copy(moduleLocked=false))
        assertFalse(db.dao().note(first.note.id)!!.protected)
        assertEquals("module fixture",store.note(first.note.id)!!.content.text)
    }
    @Test fun failedModuleLockRollsBackPolicyAndPayloads() = runBlocking {
        val first=saved("keep accessible")
        NotesSession.authorize();crypto.failNote=true
        try {store.preferences(store.preferences().copy(moduleLocked=true));fail()}catch(_:java.io.IOException){}
        crypto.failNote=false;NotesSession.lock()
        assertFalse(store.preferences().moduleLocked)
        assertEquals("keep accessible",store.note(first.note.id)!!.content.text)
    }
    @Test fun binRetainsUntilSevenDayBoundary() = runBlocking {
        val first=saved("seven day fixture");store.finishDraft(first)
        val deletedAt=1000L
        store.mutate(first.note.id,first.note.revision){it.copy(deletedAt=deletedAt)}
        val expiry=deletedAt+7L*24*60*60*1000
        store.cleanup(expiry-1);assertNotNull(store.note(first.note.id))
        store.cleanup(expiry);assertNull(store.note(first.note.id))
    }
    @Test fun legacyItemProtectionBecomesReversibleModuleProtection() = runBlocking {
        NotesSession.authorize()
        val draft=store.newDraft(NoteContent(text="legacy private"),protected=true)
        val saved=store.commit(draft)
        val originalEdit = requireNotNull(store.authoredEdit(saved.note))
        store.normalizeLegacyProtection()
        assertEquals(originalEdit,store.authoredEdit(requireNotNull(store.note(saved.note.id))))
        assertTrue(store.preferences().moduleLocked)
        assertFalse(store.note(saved.note.id)!!.protected)
        assertFalse(store.drafts().single().note.protected)
        assertTrue(db.dao().note(saved.note.id)!!.protected)
        NotesSession.lock()
        try{store.note(saved.note.id);fail()}catch(_:NotesLocked){}
        NotesSession.authorize()
        store.preferences(store.preferences().copy(moduleLocked=false))
        NotesSession.lock()
        assertEquals("legacy private",store.note(saved.note.id)!!.content.text)
        assertFalse(db.dao().note(saved.note.id)!!.protected)
    }
    @Test fun trashExpirySkipsActiveDraftAndNotebookDeletionKeepsNotes() = runBlocking {
        val first=saved("notebook fixture");store.finishDraft(first)
        val notebook=NoteLabel(name="Work");store.saveLabel(notebook)
        val moved=store.mutate(first.note.id,first.note.revision){it.copy(notebook=notebook.id)}
        store.removeLabel(notebook.id)
        val fallback=store.note(first.note.id)!!;assertEquals(Note.INBOX,fallback.notebook)
        val draft=store.beginEdit(fallback)
        val deleted=store.mutate(fallback.id,fallback.revision){it.copy(deletedAt=1)}
        store.cleanup(31L*24*60*60*1000)
        assertNotNull(store.note(first.note.id))
        db.dao().deleteDraft(draft.id)
        store.cleanup(31L*24*60*60*1000)
        assertNull(store.note(first.note.id))
    }
    @Test fun replacementBackupRecoversAfterDeviceKeyLossAndUsesFreshKeys() = runBlocking {
        val original=NotesSnapshot(notes=listOf(Note(content=NoteContent(text="recoverable synthetic note"))))
        val real=NotesStore(db,KeystoreNotesCipher());real.replace(original,rotateKey=true)
        val oldGeneration=db.dao().state()!!.keyGeneration
        val portable=NotesBackup.pack(NotesStore(db,KeystoreNotesCipher()).snapshot(),null)
        java.security.KeyStore.getInstance("AndroidKeyStore").apply{load(null);deleteEntry("comfer.notes.local.v2.$oldGeneration")}
        try{NotesStore(db,KeystoreNotesCipher()).snapshot();fail()}catch(_:IllegalStateException){}
        val restored=NotesBackup.unpack(portable.first,null,portable.second)
        NotesStore(db,KeystoreNotesCipher()).replace(restored,rotateKey=true)
        assertNotEquals(oldGeneration,db.dao().state()!!.keyGeneration)
        assertEquals(original,NotesStore(db,KeystoreNotesCipher()).snapshot())
    }
    @Test fun realKeystoreRoundTripAndMissingKeyDoNotUsePlaintext() {
        val c=KeystoreNotesCipher();val bytes="synthetic Notes".toByteArray()
        val encrypted=c.seal(bytes,"fixture",false)
        assertArrayEquals(bytes,c.open(encrypted,"fixture",false))
        assertFalse(encrypted.toString(Charsets.UTF_8).contains("synthetic"))
        NotesSession.lock()
        try {c.seal(bytes,"fixture",true);fail()}catch(_:NotesLocked){}
    }
}

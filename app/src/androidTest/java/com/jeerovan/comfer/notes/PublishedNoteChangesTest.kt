package com.jeerovan.comfer.notes

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class PublishedNoteChangesTest {
    @Test fun firstPublicationSurvivesRestartAndBelongsOnlyToTheCreatingWorkspace() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "initial-note-publication-test.db"
        context.deleteDatabase(name)
        fun open() = Room.databaseBuilder(context,NotesDatabase::class.java,name).build()
        val cipher = NotesStorageTest.TestCipher()
        var db = open()
        try {
            var store = NotesStore(db,cipher)
            store.initialize()
            suspend fun create(start:String?, end:String?):Note {
                val draft = store.newDraft(creationScope=start)
                val typed = store.saveDraft(draft.copy(note=draft.note.copy(content=NoteContent(title="same title"))))
                val saved = store.commit(typed,creationScope=end)
                store.finishDraft(saved)
                return saved.note
            }
            create(null,"owner")
            create("other","owner")
            val first = create("owner","owner")
            val second = create("owner","owner")
            db.close(); db=open(); store=NotesStore(db,cipher)
            assertEquals(setOf(first.id,second.id),db.dao().newPublications("owner").toSet())
            assertEquals(emptyList<String>(),db.dao().newPublications("other"))
            val frozen = requireNotNull(store.freezeNewPublication("owner",first.id) { _,_ -> "first-body" })
            val recovered = store.freezeNewPublication("owner",first.id) { _,_ -> error("must reuse the frozen body") }
            assertEquals(frozen.body,recovered?.body)
            store.acknowledgePublishedNote("owner",frozen,1)
            assertEquals(listOf(second.id),db.dao().newPublications("owner"))
            assertEquals(1L,db.dao().syncHead("owner",first.id)?.cloudRevision)
        } finally { db.close();context.deleteDatabase(name) }
    }

    @Test fun laterLocalTypingSurvivesLostReceiptEvenAfterDeviceClockMovesBack() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        try {
            val store = NotesStore(db,NotesStorageTest.TestCipher())
            store.initialize()
            val first = store.commit(store.newDraft(NoteContent(text="first")))
            store.finishDraft(first)
            val base = PublishedNoteChange(first.note,1,first.note)
            store.applyPublishedNotes("owner",listOf(base))
            suspend fun type(note:Note,text:String,micros:Long):Note {
                val draft = store.beginEdit(note)
                val edit = NoteEdit(micros,java.util.UUID.randomUUID().toString())
                val saved = store.commit(store.saveDraft(draft.copy(note=note.copy(content=NoteContent(text=text))),edit))
                store.finishDraft(saved)
                return saved.note
            }
            val a = type(first.note,"accepted but response lost",9000000)
            val stamp = requireNotNull(store.authoredEdit(a))
            val operation = java.util.UUID.randomUUID().toString()
            store.reconcilePublishedNotes("owner",listOf(base)) { _,_,_ ->
                org.json.JSONObject().put("operationId",operation).toString()
            }
            val b = type(a,"typed after first upload",8000000)
            val accepted = base.copy(revision=2,remote=a,edit=stamp,operation=operation)
            val next = store.reconcilePublishedNotes("owner",listOf(accepted)) { note,_,revision ->
                assertEquals(2L,revision);note.content.text
            }
            assertEquals(b.content.text,next.single().body)
            assertEquals(b,store.note(b.id))
        } finally { db.close() }
    }
    @Test fun receiptForEarlierEditKeepsLaterTypingPendingAndFreezesRetries() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, NotesDatabase::class.java).build()
        try {
            val store = NotesStore(db,NotesStorageTest.TestCipher())
            store.initialize()
            val first = store.commit(store.newDraft(NoteContent(text="original")))
            store.finishDraft(first)
            val accepted = PublishedNoteChange(first.note,1,first.note)
            store.applyPublishedNotes("owner",listOf(accepted))
            suspend fun type(note:Note,text:String):Note {
                val draft = store.beginEdit(note)
                val saved = store.commit(store.saveDraft(draft.copy(note=note.copy(content=NoteContent(text=text)))))
                store.finishDraft(saved)
                return saved.note
            }
            val a = type(first.note,"first edit")
            val upload = store.reconcilePublishedNotes("owner",listOf(accepted)) { n,_,_ -> n.content.text }.single()
            val stampA = requireNotNull(store.authoredEdit(a))
            val b = type(a,"second edit")
            assertEquals(upload.body,store.reconcilePublishedNotes("owner",listOf(accepted)) { _,_,_ -> error("refroze a pending upload") }.single().body)
            store.acknowledgePublishedNote("owner",upload,2)
            val next = accepted.copy(revision=2,remote=a,edit=stampA)
            assertEquals("second edit", store.reconcilePublishedNotes("owner",listOf(next)) { n,_,base ->
                assertEquals(2L,base); n.content.text
            }.single().body)
            assertEquals(b,store.note(b.id))
        } finally { db.close() }
    }
    @Test fun signedHeadPreservesOpenDraftsAndIndependentLocalEdits() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, NotesDatabase::class.java).build()
        try {
            val store = NotesStore(db, NotesStorageTest.TestCipher())
            store.initialize()
            val first = store.commit(store.newDraft(NoteContent(text="original")))
            val change = PublishedNoteChange(first.note, 2, first.note.copy(content=NoteContent(text="remote")))
            val editor=NoteEditorClaim()
            store.openEditorDraft(first.id,editor)
            store.applyPublishedNotes("owner", listOf(change))
            assertEquals(first.note, store.note(first.note.id))
            editor.release()
            store.finishDraft(first)
            store.applyPublishedNotes("owner", listOf(change))
            val remote = store.note(first.note.id)!!
            assertEquals("remote", remote.content.text)
            store.applyPublishedNotes("owner", listOf(change))
            assertEquals(remote, store.note(first.note.id))
            val local = store.mutate(remote.id,remote.revision) { it.copy(content=NoteContent(text="local")) }
            store.applyPublishedNotes("owner",listOf(change.copy(revision=3)))
            assertEquals(local,store.note(local.id))
            assertEquals(2L,db.dao().syncHead("owner",local.id)!!.cloudRevision)
        } finally {
            db.close()
        }
    }
    @Test fun parkedDraftFollowsReceivedHeadOnlyWhileItStillMatchesTheSavedNote() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        try {
            val store=NotesStore(db,NotesStorageTest.TestCipher())
            store.initialize()
            val first=store.commit(store.newDraft(NoteContent(text="saved")))
            val second=first.note.copy(content=NoteContent(text="from desktop"))
            store.applyPublishedNotes("owner",listOf(PublishedNoteChange(first.note,2,second)))
            val parked=store.drafts().single()
            assertEquals(store.note(first.note.id),parked.note)
            assertEquals("from desktop",parked.note.content.text)
            val dirty=store.saveDraft(parked.copy(note=parked.note.copy(content=NoteContent(text="unfinished"))))
            store.applyPublishedNotes("owner",listOf(PublishedNoteChange(parked.note,3,second.copy(content=NoteContent(text="new head")))))
            assertEquals(dirty,store.drafts().single())
            assertEquals("from desktop",store.note(first.note.id)?.content?.text)
        } finally { db.close() }
    }

}

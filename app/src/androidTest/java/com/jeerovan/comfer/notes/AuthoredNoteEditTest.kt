package com.jeerovan.comfer.notes

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AuthoredNoteEditTest {
    @Test fun savedTimeSurvivesReopenAndCompetesWithPreciseOfflineEdits() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "legacy-saved-time-fixture.db"
        fun open() = Room.databaseBuilder(context, NotesDatabase::class.java, name).build()
        val cipher = NotesStorageTest.TestCipher()
        var db = open()
        try {
            var store = NotesStore(db, cipher)
            store.initialize()
            val old = Note(content=NoteContent(text="from older launcher"), createdAt=1200, updatedAt=3456, revision=7)
            store.replace(NotesSnapshot(notes=listOf(old)))
            store = NotesStore(db, cipher)
            val saved = requireNotNull(store.publicationEdit(old))
            assertEquals(3456000L, saved.utcMicros)
            db.close()
            db = open()
            store = NotesStore(db, cipher)
            assertEquals(saved, store.publicationEdit(old))
            assertEquals(old, store.note(old.id))
            store.applyPublishedNotes("fixture", listOf(PublishedNoteChange(old,1,old,saved)))
            val local = NoteEdit(3456001L, java.util.UUID.randomUUID().toString())
            val draft = store.beginEdit(old)
            val typed = store.saveDraft(draft.copy(note=old.copy(content=NoteContent(text="later typed edit"))),local)
            val committed = store.commit(typed)
            store.finishDraft(committed)
            val upload = store.reconcilePublishedNotes("fixture", listOf(PublishedNoteChange(old,2,old,saved))) { note,stamp,base ->
                assertEquals(2L,base)
                assertEquals(local,stamp)
                note.content.text
            }.single()
            assertEquals("later typed edit",upload.body)
            store.acknowledgePublishedNote("fixture", upload, 3)
            val current = requireNotNull(store.note(old.id))
            val earlier = NoteEdit(3455999L, java.util.UUID.randomUUID().toString())
            val next = store.beginEdit(current)
            val offline = store.commit(store.saveDraft(next.copy(note=current.copy(content=NoteContent(text="earlier typed edit"))),earlier))
            store.finishDraft(offline)
            val remaining = store.reconcilePublishedNotes("fixture", listOf(PublishedNoteChange(old,4,old,saved))) { _,_,_ ->
                error("Earlier edit must not replace a later historical save")
            }
            assertTrue(remaining.isEmpty())
            val winner = requireNotNull(store.note(old.id))
            assertEquals(old.content, winner.content)
            assertEquals(saved, store.authoredEdit(winner))
            assertThrows(NotesConflict::class.java) { runBlocking { store.publicationEdit(old) } }
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun delayedCommitKeepsTheInputTimeAndMutationAfterReopening() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "authored-edit-fixture.db"
        val cipher = NotesStorageTest.TestCipher()
        fun open() = Room.databaseBuilder(context, NotesDatabase::class.java,name).build()
        var db = open()
        try {
            var store = NotesStore(db,cipher)
            store.initialize()
            val initial = store.newDraft()
            val input = initial.copy(note=initial.note.copy(content=NoteContent(text="offline")))
            val authored = NoteEdit(10050000001L,"8d2cde15-df7f-4d59-9204-988a269cda32")
            store.saveDraft(input,authored)
            db.close()
            db = open()
            store = NotesStore(db,cipher)
            val recovered = store.drafts().single()
            val selection = store.saveDraft(recovered.copy(selectionStart=1,selectionEnd=1))
            val saved = store.commit(selection)
            assertEquals(authored.utcMicros / 1000,saved.note.updatedAt)
            assertEquals(authored,store.authoredEdit(saved.note))
            val newer = store.saveDraft(saved.copy(note=saved.note.copy(content=NoteContent(text="new edit"))))
            val latest = store.commit(newer)
            assertNotEquals(authored.id,store.authoredEdit(latest.note)!!.id)
            assertNull(store.authoredEdit(saved.note))
        } finally { db.close(); context.deleteDatabase(name) }
    }
}

package com.jeerovan.comfer.notes

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class LargePhotoNoteTest {
    @Test fun longFormattedTextAndIndependentDraftSurviveRestartAndShrink() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "large-text-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, NotesDatabase::class.java, name).build()
        var db = open()
        try {
            var store = NotesStore(db)
            store.initialize()
            val body = "ä📝abcd".repeat(280_000)
            val content = NoteContent(title = "Long note", text = body, marks = listOf(NoteMark(12, 22, "bold")))
            val created = store.commit(store.newDraft(content))
            store.finishDraft(created)
            val draft = store.beginEdit(created.note)
            val changed = content.copy(text = body + " offline")
            store.saveDraft(draft.copy(note = draft.note.copy(content = changed)))
            val recovery = NotesBackup.local(db)
            NotesBackup.restoreLocal(db, recovery)
            db.close()
            db = open()
            store = NotesStore(db)
            assertEquals(content, store.note(created.note.id)?.content)
            val recovered = store.drafts().single()
            assertEquals(changed, recovered.note.content)
            assertEquals(content, store.snapshot().notes.single().content)
            val short = NoteContent(text = "Short again")
            val trimmed = store.saveDraft(recovered.copy(note = recovered.note.copy(content = short)))
            store.finishDraft(store.commit(trimmed))
            assertEquals(short, store.note(created.note.id)?.content)
            assertTrue(store.drafts().isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun firstSyncQueuesLargeTextAndPreservesUnpublishedDraft() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, NotesDatabase::class.java).build()
        try {
            val store = NotesStore(db)
            store.initialize()
            val body = "local before enrollment ".repeat(60_000)
            val saved = store.commit(store.newDraft(NoteContent(text=body)))
            store.finishDraft(saved)
            val working = store.newDraft(NoteContent(text=body+"unsaved"))
            val source = store.mergeSource("scope")
            store.acceptNoteMerge("scope","device",source,emptyList(),emptySet())
            store.verifyNoteMerge("scope","device",emptyMap())
            assertEquals(listOf(saved.note.id), store.dao.newPublications("scope"))
            assertTrue(store.note(saved.note.id)?.content?.text == body)
            assertTrue(store.drafts().single { it.id==working.id }.note.content.text == body+"unsaved")
        } finally { db.close() }
    }

    @Test fun eightMiBOfTextCanCommitAndOneMoreByteStaysInTheDraft() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, NotesDatabase::class.java).build()
        try {
            val store = NotesStore(db)
            store.initialize()
            val text = "é".repeat(4 * 1024 * 1024)
            val atLimit = NoteContent(text = text)
            val committed = store.commit(store.newDraft(atLimit))
            val extra = store.saveDraft(committed.copy(note = committed.note.copy(content = atLimit.copy(text = text + "a"))))
            try {
                store.commit(extra)
                fail("One more UTF-8 byte should exceed the limit")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("8 MiB"))
            }
            assertTrue(store.note(committed.note.id)?.content?.text == text)
            assertTrue(store.drafts().single().note.content.text == text + "a")
        } finally { db.close() }
    }

    @Test fun previouslyEmbeddedPhotoOpensAndMovesOutOfTheRowOnNextSave() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, NotesDatabase::class.java).build()
        try {
            val cipher = KeystoreNotesCipher()
            val store = NotesStore(db, cipher)
            store.initialize()
            val bitmap = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
            val stream = java.io.ByteArrayOutputStream()
            try { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, stream)) } finally { bitmap.recycle() }
            val image = NoteImage(jpeg = android.util.Base64.encodeToString(stream.toByteArray(), android.util.Base64.NO_WRAP),
                width = 4, height = 4, offset = 2)
            val note = Note(content = NoteContent(text = "Legacy", images = listOf(image)), revision = 5)
            val oldPayload = cipher.seal(Json { encodeDefaults = true }.encodeToString(note).toByteArray(), "Comfer Notes 1:note:${note.id}:5", false)
            db.dao().put(NoteRow(note.id, oldPayload, false, 5, Note.INBOX, null))
            assertEquals(note, store.note(note.id))
            val editing = store.beginEdit(note)
            val changed = store.saveDraft(editing.copy(note = note.copy(content = note.content.copy(title = "Edited"))))
            store.finishDraft(store.commit(changed))
            assertEquals(listOf(image), store.note(note.id)?.content?.images)
            assertEquals(1, db.dao().notePhotoIds(note.id).size)
        } finally { db.close() }
    }

    @Test fun largeNoteAndIndependentDraftKeepPhotosAcrossRestart() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "large-photo-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, NotesDatabase::class.java, name).build()
        var db = open()
        try {
            var store = NotesStore(db)
            store.initialize()
            val edge = 512
            val random = java.util.Random(13)
            val images = (1..4).map { i ->
                val pixels = IntArray(edge * edge) { random.nextInt() or android.graphics.Color.BLACK }
                val bitmap = android.graphics.Bitmap.createBitmap(pixels, edge, edge, android.graphics.Bitmap.Config.ARGB_8888)
                val output = java.io.ByteArrayOutputStream()
                try { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, output)) } finally { bitmap.recycle() }
                NoteImage(jpeg = android.util.Base64.encodeToString(output.toByteArray(), android.util.Base64.NO_WRAP),
                    width = edge, height = edge, offset = i + 1)
            }
            assertTrue(images.sumOf { it.jpeg.length } > 1_000_000)
            val original = NoteContent(text = "🪴 garden", images = images)
            val saved = store.commit(store.newDraft(original))
            val changed = original.copy(images = images.drop(1))
            val draft = store.saveDraft(saved.copy(note = saved.note.copy(content = changed)))
            val localBackup = NotesBackup.local(db)
            assertEquals(7, localBackup.photos.size)
            NotesBackup.restoreLocal(db, localBackup)
            db.close()
            db = open()
            store = NotesStore(db)
            assertEquals(original, store.note(saved.note.id)?.content)
            assertEquals(changed, store.drafts().single().note.content)
            assertTrue(requireNotNull(store.dao.note(saved.note.id)).payload.size < 10_000)
            assertTrue(requireNotNull(store.dao.draft(draft.id)).payload.size < 10_000)
            store.finishDraft(store.commit(store.drafts().single()))
            assertEquals(changed, store.note(saved.note.id)?.content)
            assertTrue(store.drafts().isEmpty())
            assertTrue(store.dao.draftPhotoIds(draft.id).isEmpty())
            assertEquals(3, store.dao.notePhotoIds(saved.note.id).size)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}

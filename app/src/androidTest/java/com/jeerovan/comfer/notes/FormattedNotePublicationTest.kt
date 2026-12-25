package com.jeerovan.comfer.notes

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FormattedNotePublicationTest {
    @Test fun legacyChecklistPublishesAtFirstMergeWithoutOpeningTheEditor() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(ctx, NotesDatabase::class.java).build()
        try {
            val crypto = NotesStorageTest.TestCipher()
            val old = NotesStore(db, crypto)
            old.initialize()
            val local = old.commit(old.newDraft(NoteContent(title = "Shopping")))
            old.finishDraft(local)
            val legacy = NoteContent(title = "Shopping", checklist = true, items = listOf(
                NoteItem("first", "Milk"), NoteItem("second", "Bread", true)
            ))
            val before = old.mutate(local.note.id, local.note.revision) { it.copy(content = legacy) }
            val store = NotesStore(db, crypto)
            store.initialize()
            val source = store.mergeSource("owner")
            assertTrue(before.id in source.heldPhotos)
            store.acceptNoteMerge("owner", "device", source, emptyList(), emptySet())
            assertNull(store.freezeNewPublication("owner", before.id) { _, _ -> error("Early upload") })
            val packet = store.freezeNewPublication("owner", before.id, allowFormatting = true) { note, _ ->
                assertEquals(listOf("first", "second"), note.content.marks.map { it.value })
                assertEquals("[ ] Milk\n[x] Bread", note.content.text)
                assertEquals(before.updatedAt, note.updatedAt)
                "frozen"
            }
            assertNotNull(packet)
        } finally { db.close() }
    }

    @Test fun independentFormattedNoteSurvivesBootstrapWhileAReaderIsOld() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(ctx, NotesDatabase::class.java).build()
        try {
            val store = NotesStore(db,NotesStorageTest.TestCipher())
            store.initialize()
            val ink = NoteContent(title="ink", marks=listOf(NoteMark(0,3,"color","blue")))
            val local = store.commit(store.newDraft(ink))
            store.finishDraft(local)
            val source = store.mergeSource("owner")
            assertTrue(local.note.id in source.heldPhotos)
            store.acceptNoteMerge("owner","device",source,emptyList(),emptySet())
            assertNull(store.freezeNewPublication("owner",local.note.id) { _,_ -> error("Early upload") })
            val upload = store.freezeNewPublication("owner",local.note.id,allowFormatting=true) { note,_ ->
                assertEquals(ink,note.content)
                "frozen"
            }
            assertNotNull(upload)
            assertEquals(ink,store.note(local.note.id)?.content)
        } finally { db.close() }
    }
}

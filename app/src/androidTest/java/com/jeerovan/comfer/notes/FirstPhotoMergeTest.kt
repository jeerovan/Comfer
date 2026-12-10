package com.jeerovan.comfer.notes

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class FirstPhotoMergeTest {
    @Test fun photoCreatedAfterEnrollmentBeforeFirstSyncDoesNotBlockTheMerge() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, NotesDatabase::class.java).build()
        try {
            val store = NotesStore(db, NotesStorageTest.TestCipher())
            store.initialize()
            val draft = store.newDraft(creationScope = "scope")
            val content = NoteContent(text = "Photo", images = listOf(NoteImage(jpeg = "/9j/", width = 1, height = 1)))
            val edited = store.saveDraft(draft.copy(note = draft.note.copy(content = content)))
            val photo = store.commit(edited, creationScope = "scope").note
            val source = store.mergeSource("scope")
            store.acceptNoteMerge("scope", "device", source, emptyList(), emptySet())
            store.verifyNoteMerge("scope", "device", emptyMap())
            assertNull(store.dao.mergeState("scope")?.safety)
            assertEquals(photo, store.note(photo.id))
            assertEquals(listOf(photo.id), store.dao.newPublications("scope"))
            assertNull(store.freezeNewPublication("scope", photo.id) { _, _ -> error("Photo was published") })
        } finally {
            db.close()
        }
    }

    @Test fun samePhotoDeduplicatesAcrossDifferentAttachmentIdsAndRebasesCleanDraft() =
        checkPositionedCollision(samePosition = true)

    @Test fun differentPhotoPositionKeepsBothSavedNotesAndWorkingDraft() =
        checkPositionedCollision(samePosition = false)

    @Test fun unfinishedDraftKeepsBothEvenWhenSavedPhotosMatch() =
        checkPositionedCollision(samePosition = true, unfinished = true)

    private fun checkPositionedCollision(samePosition: Boolean, unfinished: Boolean = false) = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, NotesDatabase::class.java).build()
        try {
            val store = NotesStore(db, NotesStorageTest.TestCipher())
            store.initialize()
            val image = NoteImage(jpeg = "/9j/", width = 1, height = 1, offset = 3)
            val content = NoteContent(text = "one two", images = listOf(image))
            val local = store.commit(store.newDraft(content))
            val draftContent = if (unfinished) content.copy(text = "one two unfinished") else content
            val draft = store.saveDraft(local.copy(note = local.note.copy(content = draftContent)))
            val cloudImage = image.copy(id = UUID.randomUUID().toString(), offset = if (samePosition) 3 else 4)
            val peer = MergeNoteHead(local.note.copy(content = content.copy(images = listOf(cloudImage))), NoteEdit.now(), 1)

            store.acceptNoteMerge("scope", "device", store.mergeSource("scope"), listOf(peer), emptySet())
            store.verifyNoteMerge("scope", "device", mapOf(peer.note.id to peer))
            val saved = store.snapshot().notes
            val reuse = samePosition && !unfinished
            assertEquals(if (reuse) 1 else 2, saved.size)
            assertEquals(peer.note.content, store.note(peer.note.id)?.content)
            val recovered = store.drafts().single { it.id == draft.id }
            val expectedDraft = if (reuse) peer.note.content else draftContent
            assertEquals(expectedDraft, recovered.note.content)
            if (reuse) {
                assertEquals(peer.note.id, recovered.note.id)
                assertEquals(store.note(peer.note.id)?.revision, recovered.baseRevision)
            } else {
                assertNotEquals(peer.note.id, recovered.note.id)
                assertEquals(content, store.note(recovered.note.id)?.content)
            }
            assertEquals(expectedDraft, store.commit(recovered).note.content)
        } finally {
            db.close()
        }
    }

    @Test fun photoStaysEditableAcrossFirstMergeAndCloudCollision() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "first-photo-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, NotesDatabase::class.java, name).build()
        val cipher = NotesStorageTest.TestCipher()
        var db = open()
        try {
            var store = NotesStore(db, cipher)
            store.initialize()
            val plain = store.commit(store.newDraft(NoteContent(title = "Plain sibling")))
            store.finishDraft(plain)
            val image = NoteImage(jpeg = "/9j/", width = 1, height = 1, offset = 3)
            val local = NoteContent(text = "before and after", images = listOf(image))
            val saved = store.commit(store.newDraft(local))
            val draft = store.saveDraft(saved.copy(note = saved.note.copy(content = local.copy(title = "Still typing"))))
            val peer = MergeNoteHead(saved.note.copy(content = NoteContent(title = "Cloud")), NoteEdit.now(), 1)

            store.acceptNoteMerge("scope", "device", store.mergeSource("scope"), listOf(peer), emptySet())
            db.close()
            db = open()
            store = NotesStore(db, cipher)
            assertEquals("Cloud", store.note(peer.note.id)?.content?.title)
            val photo = store.snapshot().notes.single { it.content.images.isNotEmpty() }
            assertEquals(local, photo.content)
            assertNotEquals(peer.note.id, photo.id)
            assertEquals(setOf(plain.note.id, peer.note.id), store.pendingMergeMembers("scope", "device")?.toSet())
            assertNull(store.freezeNewPublication("scope", photo.id) { _, _ -> error("Photo was published") })
            val further = store.saveDraft(draft.copy(note = draft.note.copy(content = draft.note.content.copy(title = "Finished"))))
            assertEquals(photo.id, further.note.id)
            assertEquals(listOf(image), store.commit(further).note.content.images)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}

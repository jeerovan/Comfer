package com.jeerovan.comfer.notes

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtectedNoteConflictStoreTest {
    @Test fun remoteWinnerWaitsForViewingAndACommitStillBeingPreparedIsRetained() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        val store=NotesStore(db,NotesStorageTest.TestCipher())
        val owner="workspace"
        fun stamp(time:Long)=NoteEdit(time,java.util.UUID.randomUUID().toString())
        try {
            store.initialize()
            NotesSession.authorize()
            store.preferences(store.preferences().copy(moduleLocked=true))
            val draft=store.newDraft(creationScope=owner)
            suspend fun type(base:NoteDraft,text:String,time:Long)=store.commit(store.saveDraft(
                base.copy(note=base.note.copy(content=NoteContent(text=text))),stamp(time)),creationScope=owner)
            val original=type(draft,"Original",10)
            val id=original.note.id
            val created=requireNotNull(store.freezeProtectedPublication(owner,id) { _,_,_ -> "create" })
            store.acknowledgePreparedNote(owner,created,1)
            val first=type(original,"First typing",20)
            store.freezeProtectedPublication(owner,id) { _,_,_ -> "first edit" }
            val next=type(first,"More typing",30)
            val peer=NoteDelivery(owner,id,2,"remote-operation","sealed member")
            store.receiveProtectedNotes(listOf(peer))
            NotesSession.lock()
            assertEquals(false,store.resolveProtectedUpdate(owner,id) { _,_ -> ProtectedNoteDecision.Peer })
            assertEquals("first edit",store.preparedProtectedNote(owner,id)?.body)
            NotesSession.authorize()
            store.freezeProtectedPublication(owner,id) { _,_,_ -> "latest edit" }
            store.finishDraft(next)
            NotesSession.lock()
            assertEquals(true,store.resolveProtectedUpdate(owner,id) { packet,delivery ->
                assertEquals("latest edit",packet.following?.body)
                assertEquals(peer,delivery)
                ProtectedNoteDecision.Peer
            })
            assertEquals(null,store.preparedProtectedNote(owner,id))
            assertEquals(peer,store.dao.delivery(owner,id))
            NotesSession.authorize()
            store.applyNoteDelivery(peer,original.note.copy(content=NoteContent(text="Latest peer")),stamp(40))
            assertEquals("Latest peer",store.note(id)?.content?.text)
            assertEquals(2L,store.dao.syncHead(owner,id)?.cloudRevision)
            assertEquals(null,store.dao.delivery(owner,id))
            assertEquals(null,store.freezeProtectedPublication(owner,id) { _,_,_ -> error("Echo upload") })
        } finally { NotesSession.lock();db.close() }
    }

}

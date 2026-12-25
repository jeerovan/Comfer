package com.jeerovan.comfer

import com.jeerovan.comfer.notes.*
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LauncherProtectedNoteConflictTest {
    private fun id()=UUID.randomUUID().toString()
    private val scope=EnrollmentScope("subject",id(),id(),null)
    private val master=ByteArray(32) { it.toByte() }
    private val identity=ByteArray(32) { (it+1).toByte() }
    private val note=Note(content=NoteContent(text="Original"))
    private fun body(text:String,edit:NoteEdit,base:Long):JSONObject {
        val op=id()
        val member=EnrollmentCrypto.updatedNoteMember(scope,note.copy(content=NoteContent(text=text)),edit,op,base,master,identity)
        return JSONObject().put("operationId",op).put("members",JSONArray().put(member))
    }
    private fun delivery(body:JSONObject,revision:Long)=NoteDelivery("workspace",note.id,revision,
        body.getString("operationId"),body.getJSONArray("members").getJSONObject(0).toString())
    private fun stamp(time:Long)=NoteEdit(time,id())

    @Test fun largeConfirmedEditFreezesAndRebasesWithoutLosingItsAuthoredTime() {
        val blobs = mutableMapOf<String,ByteArray>()
        fun stage(bytes: ByteArray) = id().also { blobs[it]=bytes.copyOf() }
        fun read(box: JSONObject) = blobs.getValue(box.getString("payloadObject"))
        val edited = note.copy(content=NoteContent(text="A".repeat(300_000)))
        val latest = stamp(40)
        val saved = protectedPublication(scope,edited,latest,1,master,identity,emptyMap(),::stage)
        assertNotNull("A confirmed protected edit must be ready before the view closes",saved)
        val frozen = JSONObject(saved!!)
        assertEquals(1,frozen.getInt("notePayloadVersion"))
        val peer = delivery(body("Peer",stamp(20),1),2)
        val packet = PublishedUpload(note.id,1,byteArrayOf(1),saved)
        val decision = resolveProtectedNoteConflict(scope,packet,peer,master,identity,::read,::stage)
        assertTrue(decision is ProtectedNoteDecision.Local)
        val next = JSONObject((decision as ProtectedNoteDecision.Local).body)
        val member = next.getJSONArray("members").getJSONObject(0)
        assertEquals(1,next.getInt("notePayloadVersion"))
        assertFalse(next.has("notePhotoVersion"))
        val decoded = EnrollmentCrypto.openAuthoredNote(scope,member.getString("id"),
            next.getString("operationId"),2,member.getJSONObject("envelope"),master,identity,readPayload=::read)
        assertTrue(decoded.note.content.text == edited.content.text)
        assertEquals(latest,decoded.edit)
    }

    @Test fun newerUnsentTypingRebasesWithTheOriginalAuthoredTime() {
        val earliest=body("First",stamp(10),1)
        val finalEdit=stamp(30)
        val local=PublishedUpload(note.id,1,byteArrayOf(1),earliest.toString(),following=
            FollowingNoteEdit(byteArrayOf(2),body("Final",finalEdit,2).toString(),null))
        val peer=delivery(body("Peer",stamp(20),1),2)
        val decision=resolveProtectedNoteConflict(scope,local,peer,master,identity) as ProtectedNoteDecision.Local
        val next=JSONObject(decision.body)
        val member=next.getJSONArray("members").getJSONObject(0)
        assertEquals("2",member.getString("baseRevision"))
        assertNotEquals(earliest.getString("operationId"),next.getString("operationId"))
        val decoded=EnrollmentCrypto.openAuthoredNote(scope,member.getString("id"),next.getString("operationId"),2,
            member.getJSONObject("envelope"),master,identity)
        assertEquals("Final",decoded.note.content.text)
        assertEquals(finalEdit,decoded.edit)
    }
    @Test fun laterPeerWinsAndOwnMissingReceiptDoesNotDiscardFollowingTyping() {
        val initial=body("First",stamp(10),1)
        val local=PublishedUpload(note.id,1,byteArrayOf(1),initial.toString(),following=
            FollowingNoteEdit(byteArrayOf(2),body("Next",stamp(20),2).toString(),null))
        assertEquals(ProtectedNoteDecision.Peer,resolveProtectedNoteConflict(scope,local,
            delivery(body("Newest",stamp(30),1),2),master,identity))
        assertEquals(ProtectedNoteDecision.Receipt,resolveProtectedNoteConflict(scope,local,
            delivery(initial,2),master,identity))
    }
    @Test fun laterPhotoEditRebasesWithItsOwnAttachmentPositionsAndTimestamp() {
        val photo=NoteImage(jpeg="/9j/",width=1,height=1,offset=3)
        val descriptor=EnrollmentCrypto.sealPhoto(scope,byteArrayOf(7,8),master).getJSONObject("descriptor")
        val localEdit=stamp(30)
        val op=id()
        val member=EnrollmentCrypto.photoMember(scope,note.copy(content=NoteContent(text="Photograph",images=listOf(photo))),
            localEdit,op,1,master,identity,listOf(descriptor))
        val local=PublishedUpload(note.id,1,byteArrayOf(1),JSONObject().put("operationId",op)
            .put("members",JSONArray().put(member)).toString())
        val peer=delivery(body("Older text",stamp(20),1),2)
        val result=resolveProtectedNoteConflict(scope,local,peer,master,identity)
        assertTrue("Later photo edit should rebase while locked",result is ProtectedNoteDecision.Local)
        val next=JSONObject((result as ProtectedNoteDecision.Local).body)
        val sent=next.getJSONArray("members").getJSONObject(0)
        assertEquals(2,next.getInt("notePhotoVersion"))
        assertEquals(listOf(descriptor.getString("objectId")),List(sent.getJSONArray("objects").length()){sent.getJSONArray("objects").getString(it)})
        val opened=EnrollmentCrypto.openAuthoredNote(scope,sent.getString("id"),next.getString("operationId"),2,
            sent.getJSONObject("envelope"),master,identity,readPhoto={ stored ->
                assertEquals(descriptor.toString(),stored.toString())
                photo.copy(offset=null)
            })
        assertEquals(localEdit,opened.edit)
        assertEquals("Photograph",opened.note.content.text)
        assertEquals(listOf(photo),opened.note.content.images)
        assertEquals(ProtectedNoteDecision.Peer,resolveProtectedNoteConflict(scope,local,
            delivery(body("Later text, image removed",stamp(40),1),2),master,identity))
    }

    @Test fun equalStampDoesNotCoalesceDifferentPhotosOrAnUnverifiedObjectList() {
        val time=stamp(30)
        fun packet(value:Byte):JSONObject {
            val op=id()
            val descriptor=EnrollmentCrypto.sealPhoto(scope,byteArrayOf(value),master).getJSONObject("descriptor")
            val image=NoteImage(jpeg="/9j/",width=1,height=1,offset=1)
            val withPhoto=note.copy(content=NoteContent(text="Identical caption",images=listOf(image)))
            val member=EnrollmentCrypto.photoMember(scope,withPhoto,time,op,1,master,identity,listOf(descriptor))
            return JSONObject().put("operationId",op).put("members",JSONArray().put(member))
        }
        val first=packet(1)
        val local=PublishedUpload(note.id,1,byteArrayOf(1),first.toString())
        val other=packet(2)
        assertNull(resolveProtectedNoteConflict(scope,local,delivery(other,2),master,identity))
        other.getJSONArray("members").getJSONObject(0).remove("objects")
        assertNull(resolveProtectedNoteConflict(scope,local,delivery(other,2),master,identity))
        assertEquals(ProtectedNoteDecision.Receipt,resolveProtectedNoteConflict(scope,local,delivery(first,2),master,identity))
    }

    @Test fun independentFirstUploadReidentifiesOnlyTheCopyAndKeepsItsLatestAuthoredEdit() {
        val initial=body("First",stamp(10),1)
        val time=stamp(30)
        val following=body("Latest confirmed typing",time,1)
        val target=id()
        val packet=PublishedUpload(note.id,0,byteArrayOf(1),initial.toString(),
            following=FollowingNoteEdit(byteArrayOf(2),following.toString(),null))
        val result=JSONObject(requireNotNull(protectedCreationCopy(scope,packet,target,master,identity)))
        val member=result.getJSONArray("members").getJSONObject(0)
        assertEquals("0",member.getString("baseRevision"))
        assertEquals(EnrollmentCrypto.noteIdentity(identity,target),member.getString("id"))
        val copy=EnrollmentCrypto.openAuthoredNote(scope,member.getString("id"),result.getString("operationId"),0,
            member.getJSONObject("envelope"),master,identity)
        assertEquals(target,copy.note.id)
        assertEquals("Latest confirmed typing",copy.note.content.text)
        assertEquals(time,copy.edit)
        assertNotEquals(note.id,copy.note.id)
    }

}

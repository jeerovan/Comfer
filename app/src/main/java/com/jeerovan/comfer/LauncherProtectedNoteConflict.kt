package com.jeerovan.comfer

import com.jeerovan.comfer.notes.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Compare the authored edits inside the two authenticated sync envelopes; viewing keys stay closed. */
internal fun resolveProtectedNoteConflict(scope:EnrollmentScope, packet:PublishedUpload, peer:NoteDelivery,
    master:ByteArray, identity:ByteArray, readLocal:((JSONObject)->ByteArray)?=null,
    storePayload:((ByteArray)->String)?=null, readRemote:((JSONObject)->ByteArray)?=null):ProtectedNoteDecision? {
    if (packet.base<=0 || peer.revision<=packet.base || packet.noteId!=peer.noteId) return null
    val wire=EnrollmentCrypto.noteIdentity(identity,peer.noteId)
    val remote=EnrollmentCrypto.openProtectedRevision(scope,wire,JSONObject(peer.member),peer.operation,
        peer.revision-1,master,identity,readRemote) ?: return null
    val first=JSONObject(packet.body)
    if(peer.revision==packet.base+1 && peer.operation==first.getString("operationId"))
        return ProtectedNoteDecision.Receipt
    val latest=packet.following
    val body=if(latest==null) first else JSONObject(latest.body)
    val member=body.getJSONArray("members").getJSONObject(0)
    val local=EnrollmentCrypto.openProtectedRevision(scope,wire,member,body.getString("operationId"),
        member.getString("baseRevision").toLong(),master,identity,readLocal) ?: return null
    if(remote.authored.edit.isLaterThan(local.authored.edit)) return ProtectedNoteDecision.Peer
    if(remote.authored.edit==local.authored.edit) {
        val json=kotlinx.serialization.json.Json
        return if(json.parseToJsonElement(remote.document.toString())==json.parseToJsonElement(local.document.toString()))
            ProtectedNoteDecision.Peer else null
    }
    val operation=UUID.randomUUID().toString()
    val rebased=EnrollmentCrypto.rebaseProtectedRevision(scope,wire,local,operation,peer.revision,master,storePayload=storePayload)
    val next=JSONObject().put("version",1).put("generation",scope.generation).put("operationId",operation)
        .put("noteOrderVersion",2).put("members",JSONArray().put(rebased))
    if(rebased.getJSONObject("envelope").has("payloadObject")) next.put("notePayloadVersion",1)
    if(local.objects.isNotEmpty()) next.put("notePhotoVersion",2)
    if(local.authored.note.content.hasChecklistIds || remote.authored.note.content.hasChecklistIds)
        next.put("noteFormatVersion",2)
    else if(local.document.has("marks") || remote.document.has("marks")) next.put("noteFormatVersion",1)
    return ProtectedNoteDecision.Local(next.toString())
}

/** Preserve the most recent already-prepared edit, including immutable photo references. */
internal fun protectedCreationCopy(scope:EnrollmentScope,packet:PublishedUpload,target:String,
    master:ByteArray,identity:ByteArray, readLocal:((JSONObject)->ByteArray)?=null,
    storePayload:((ByteArray)->String)?=null):String? {
    require(packet.base==0L && canonicalNoteId(target))
    val source=packet.collisionCopy?.id ?: packet.noteId
    val input=JSONObject(packet.following?.body ?: packet.body)
    val member=input.getJSONArray("members").getJSONObject(0)
    val original=EnrollmentCrypto.openProtectedRevision(scope,EnrollmentCrypto.noteIdentity(identity,source),member,
        input.getString("operationId"),member.getString("baseRevision").toLong(),master,identity,readLocal) ?: return null
    val operation=UUID.randomUUID().toString()
    val copy=EnrollmentCrypto.rebaseProtectedRevision(scope,EnrollmentCrypto.noteIdentity(identity,target),original,
        operation,0,master,target,storePayload)
    if(copy.getJSONObject("envelope").has("payloadObject")) input.put("notePayloadVersion",1)
    return input.put("operationId",operation).put("members",JSONArray().put(copy)).toString()
}

internal fun protectedPublication(scope: EnrollmentScope, note: Note, edit: NoteEdit, base: Long,
    master: ByteArray, identity: ByteArray, staged: Map<String,Pair<String,JSONObject>>,
    storePayload: ((ByteArray) -> String)? = null): String? {
    val operation = UUID.randomUUID().toString()
    val member = try {
        if(note.content.images.isNotEmpty()) {
            val descriptors=note.content.images.map { image ->
                staged[image.id]?.takeIf { it.first==image.jpeg }?.second ?: return null
            }
            EnrollmentCrypto.photoMember(scope,note,edit,operation,base,master,identity,descriptors,storePayload)
        } else if(base==0L) EnrollmentCrypto.newNoteMember(scope,note,edit.id,operation,master,identity,edit,storePayload)
        else EnrollmentCrypto.updatedNoteMember(scope,note,edit,operation,base,master,identity,storePayload)
    } catch (_: PlainNoteTooLarge) { return null }
    return JSONObject().put("version",1).put("generation",scope.generation).put("operationId",operation)
        .put("noteOrderVersion",2).put("members",JSONArray().put(member)).apply {
            if(member.getJSONObject("envelope").has("payloadObject")) put("notePayloadVersion",1)
            if(note.content.images.isNotEmpty()) put("notePhotoVersion",2)
            if(note.content.marks.isNotEmpty()) put("noteFormatVersion",if(note.content.hasChecklistIds) 2 else 1)
        }.toString()
}

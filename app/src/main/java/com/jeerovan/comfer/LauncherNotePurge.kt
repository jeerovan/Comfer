package com.jeerovan.comfer

import com.jeerovan.comfer.notes.*
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal fun noteReceiptMember(members:JSONArray):JSONObject {
    check(members.length() in 1..3)
    val seen=mutableSetOf<String>()
    for(i in 1 until members.length()) {
        val row=members.getJSONObject(i)
        val group=row.getString("id")
        check(row.getString("kind")=="note-order" && group in setOf("notes:pinned","notes:unpinned") &&
            seen.add(group) && row.getString("revision").toLong()>0)
    }
    return members.getJSONObject(0).also { check(it.getString("kind")=="note") }
}

/** Replay the durable operation under the same account and device checks as editor writes. */
internal suspend fun syncNotePurges(notes:NotesStore, slot:String, scope:EnrollmentScope, identity:ByteArray,
    request:(String,JSONObject)->JSONObject, verified:(suspend ()->Unit)->Unit, acknowledged:(String,String)->Unit = { _,_ -> }) {
    val queue = notes.dao.purges(slot)
    // A first upload may have reached the Worker before the user deleted the
    // local note. Only the receipt for that exact creation proves ownership.
    // Store and query its ID without sending deleted content again.
    val confirmed = mutableSetOf<String>()
    for (batch in queue.filter { it.base==0L }.chunked(128)) {
        val byOperation=batch.associateBy { requireNotNull(it.creation) }
        val query=JSONObject().put("version",1).put("generation",scope.generation)
            .put("operationIds",JSONArray(byOperation.keys.toList()))
        val reply=request("sync/receipts",query)
        check(reply.getInt("version")==1)
        val receipts=reply.getJSONArray("receipts")
        for (i in 0 until receipts.length()) {
            val receipt=receipts.getJSONObject(i)
            val creation=receipt.getString("operationId")
            val item=byOperation.getValue(creation)
            val members=receipt.getJSONArray("members")
            val member=noteReceiptMember(members)
            check(member.getString("kind")=="note" && member.getString("revision")=="1" &&
                member.getString("id")==EnrollmentCrypto.noteIdentity(identity,item.noteId) && confirmed.add(creation))
        }
    }
    for (initial in queue) {
        var purge = initial
        val wire = EnrollmentCrypto.noteIdentity(identity,purge.noteId)
        fun base() = JSONObject().put("version",1).put("generation",scope.generation)
        fun finish() = verified { notes.dao.finishPurge(slot,purge.noteId,purge.operation); acknowledged(wire,purge.operation) }
        fun advance(revision:Long) {
            val next=UUID.randomUUID().toString()
            verified { check(notes.dao.advancePurge(slot,purge.noteId,purge.operation,revision,next)==1) }
            purge=purge.copy(base=revision,operation=next,creation=null)
        }
        fun submit(body:JSONObject, expected:Long) {
            val reply=request("sync/operations",body)
            check(reply.getInt("version")==1 && reply.getString("operationId")==body.getString("operationId"))
            val members=reply.getJSONArray("members")
            check(members.length()==1)
            val accepted=members.getJSONObject(0)
            check(accepted.getString("kind")=="note" && accepted.getString("id")==wire &&
                accepted.getString("revision")==expected.toString())
        }
        if (purge.expiredBinTime!=null && !notes.expiryStillMatches(purge)) {
            finish()
            continue
        }
        if (purge.base==0L) {
            if (purge.creation !in confirmed) continue
            advance(1)
        }
        for (attempt in 0..1) {
            val member=JSONObject().put("kind","note").put("id",wire).put("baseRevision",purge.base.toString())
                .put("action","delete").put("parents",JSONArray())
            val body=base().put("operationId",purge.operation).put("members",JSONArray().put(member))
            try {
                submit(body,Math.addExact(purge.base,1))
                if (purge.expiredBinTime==null) finish()
                else verified { notes.finishExpiry(purge,Math.addExact(purge.base,1)); acknowledged(wire,purge.operation) }
                break
            } catch(e:BillingResponse) {
                if (e.requiresNotesUpgrade) return
                if (e.status==409 && e.reason in setOf("bin_waiting_for_devices","note_format_waiting_for_devices")) break
                if (e.status!=409 || e.reason!="stale_revision") throw e
            }
            if (purge.expiredBinTime!=null) {
                // Reconcile the newer head through normal sync. Never rebase a timer-driven delete.
                finish()
                break
            }
            val ids=JSONArray().put(JSONObject().put("kind","note").put("id",wire))
            val result=request("sync/state",base().put("identities",ids))
            check(result.getInt("version")==1 && result.getString("generation")==scope.generation)
            val entities=result.getJSONArray("entities")
            check(entities.length()==1)
            val head=entities.getJSONObject(0)
            check(head.getString("kind")=="note" && head.getString("id")==wire &&
                canonicalNoteId(head.getString("operationId")))
            val revision=head.getString("revision").toLong()
            check(revision>purge.base)
            if (head.getString("action")=="delete") {
                check(!head.has("envelope"))
                finish()
                break
            }
            check(head.getString("action")=="put" && head.has("envelope"))
            advance(revision)
        }
    }
}

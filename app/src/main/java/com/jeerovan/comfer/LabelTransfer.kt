package com.jeerovan.comfer

import androidx.room.withTransaction
import com.jeerovan.comfer.notes.NotesStore
import com.jeerovan.comfer.notes.canonicalNoteId
import org.json.JSONObject
import java.util.UUID

/** The ordinary Notes feed supplies a high water mark. An unchanged collection
 * needs no extra authenticated call. Never hold Room over the network. */
internal fun syncNoteLabels(notes:NotesStore,slot:String,scope:EnrollmentScope,master:ByteArray,
    hint:JSONObject,verified:(suspend ()->Unit)->Unit,exchange:(JSONObject)->JSONObject) {
    val ledger=notes.labelLedger
    val progress="cursor:$slot"
    val packet="packet:$slot"
    var more=false
    var target=if(hint.isNull("labelCursor")) null else hint.getString("labelCursor")
    while(true) {
        var outgoing:JSONObject?=null
        verified {
            notes.db.withTransaction {
                notes.prepareLabels()
                if(notes.dao.labelAction("initialized")==null) return@withTransaction
                val cursor=ledger.read(progress)?.getString("cursor")
                val frozen=ledger.read(packet)
                if(frozen!=null) {
                    check(frozen.getString("generation")==scope.generation &&
                        frozen.get("cursor")== (cursor ?: JSONObject.NULL))
                    outgoing=frozen
                    return@withTransaction
                }
                val changes=ledger.pending(slot)
                if(changes.length()==0 && !more && cursor==target) return@withTransaction
                val body=JSONObject().put("version",1).put("generation",scope.generation)
                    .put("cursor",cursor ?: JSONObject.NULL)
                if(changes.length()>0) {
                    val op=UUID.randomUUID().toString()
                    body.put("operationId",op).put("envelope",EnrollmentCrypto.sealLabels(scope,op,changes,master))
                    ledger.put(packet,body)
                }
                outgoing=body
            }
        }
        val body=outgoing ?: return
        val result=exchange(body)
        val groups=result.getJSONArray("groups")
        require(result.getInt("version")==1 && groups.length()<=1 &&
            result.optString("accepted","")==body.optString("operationId",""))
        more=result.getBoolean("hasMore")
        if(groups.length()==0) {
            require(!more && !body.has("operationId") && result.get("cursor")==body.get("cursor"))
            return
        }
        val next=result.getString("cursor")
        val group=groups.getJSONObject(0)
        require(canonicalNoteId(next) && next!=body.optString("cursor") && group.getString("operationId")==next)
        val edits=EnrollmentCrypto.openLabels(scope,next,group.getJSONObject("envelope"),master)
        verified {
            notes.db.withTransaction {
                if(body.has("operationId")) {
                    val op=body.getString("operationId")
                    check(ledger.read(packet)?.getString("operationId")==op)
                    ledger.accepted(EnrollmentCrypto.openLabels(scope,op,body.getJSONObject("envelope"),master))
                    notes.dao.forgetLabelAction(packet)
                }
                notes.applyLabels(edits)
                ledger.put(progress,JSONObject().put("cursor",next))
            }
        }
        if(!more) target=next
    }
}

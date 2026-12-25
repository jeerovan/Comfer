package com.jeerovan.comfer

import com.jeerovan.comfer.notes.NoteDiscovery
import com.jeerovan.comfer.notes.NoteDelivery
import com.jeerovan.comfer.notes.canonicalNoteId
import org.json.JSONArray
import org.json.JSONObject

internal fun protectedNoteUploadReady(schema:Int?, positionedReady:Boolean, formatReady:Boolean, checklistReady:Boolean=false):Boolean = when(schema) {
    1 -> true
    5 -> positionedReady
    7 -> formatReady
    9 -> positionedReady && formatReady
    11 -> formatReady && checklistReady
    13 -> positionedReady && formatReady && checklistReady
    else -> false
}

internal fun isInlineProtectedText(member:JSONObject):Boolean {
    val envelope=member.optJSONObject("envelope") ?: return false
    return envelope.optInt("schemaVersion") in setOf(1,7,11) && !envelope.has("payloadObject") &&
        (!member.has("objects") || member.optJSONArray("objects")?.length()==0)
}

/** Read already-associated protected notes without opening the viewing store. */
internal fun pullProtectedNoteHeads(scope:EnrollmentScope,slot:String,ids:List<String>,identity:ByteArray,
    journal:BillingRecordStore,initialCursor:String?,request:(String,JSONObject)->JSONObject,
    withObjectPins:Boolean=false, discover:((NoteDiscovery,String?)->Unit)?=null,
    save:(List<NoteDelivery>,(() -> Unit)?)->Unit) {
    val byWire=ids.associateBy { EnrollmentCrypto.noteIdentity(identity,it) }
    val cohort=if(withObjectPins) "module-discovery-with-objects-v4" else if(discover!=null) "module-discovery-v1" else EnrollmentCrypto.hex(ids.joinToString("/").toByteArray())
    val previous=journal.read()?.takeIf { it.getString("cohort")==cohort }
    fun base()=JSONObject().put("version",1).put("generation",scope.generation)
    fun delivery(member:JSONObject,op:String):NoteDelivery? {
        if(member.getString("kind")!="note") return null
        val wire=member.getString("id")
        require(canonicalNoteId(op))
        val revision=member.getString("revision").toLong()
        require(revision>0)
        val id=byWire[wire]
        // A known row still needs its encrypted attachments before its feed cursor advances.
        val hasObjects = (member.optJSONArray("objects")?.length() ?: 0) > 0 ||
            member.optJSONObject("envelope")?.has("payloadObject") == true
        if(id==null || (withObjectPins && hasObjects)) {
            discover?.invoke(NoteDiscovery(slot,wire,revision,op,member.toString()),id)
        }
        if(id==null) return null
        return NoteDelivery(slot,id,revision,op,member.toString())
    }
    fun state(wires:List<String>) {
        val body=base().put("identities",JSONArray(wires.map { JSONObject().put("kind","note").put("id",it) }))
        val reply=try { request("sync/state",body) } catch(e:BillingResponse) {
            if(e.status!=413 || wires.size<=1) throw e
            val half=wires.size/2
            state(wires.take(half));state(wires.drop(half));return
        }
        check(reply.getInt("version")==1 && reply.getString("generation")==scope.generation)
        val entities=reply.getJSONArray("entities")
        check(entities.length()==wires.size)
        val rows=wires.mapIndexedNotNull { index,wire ->
            val member=entities.getJSONObject(index)
            check(member.getString("kind")=="note" && member.getString("id")==wire)
            if(!member.has("state")) delivery(member,member.getString("operationId"))
            else { check(member.getString("state")=="missing" && member.getString("revision")=="0");null }
        }
        if(rows.isNotEmpty()) save(rows,null)
    }
    fun snapshot() { byWire.keys.chunked(32).forEach(::state) }
    var cursor=if(previous==null) initialCursor else if(previous.isNull("cursor")) null else previous.getString("cursor")
    var baselineNeeded=previous==null
    fun bootstrap():String? {
        val watermark=readNoteSnapshot(scope,request) { member ->
            delivery(member,member.getString("operationId"))?.let { save(listOf(it),null) }
        }
        save(emptyList()) { journal.write(JSONObject().put("cohort",cohort).put("cursor",watermark ?: JSONObject.NULL)) }
        return watermark
    }
    if(discover!=null && baselineNeeded) {
        cursor=bootstrap()
        baselineNeeded=false
    }
    val seen=mutableSetOf<String?>()
    while(true) {
        check(seen.add(cursor))
        val reply=try { request("sync/feed",base().put("cursor",cursor ?: JSONObject.NULL)) }
        catch(e:BillingResponse) {
            if(e.status!=409 || e.reason!="bootstrap_required") throw e
            if(discover!=null) { bootstrap();return }
            if(cursor!=null && null !in seen) { cursor=null;baselineNeeded=true;continue }
            snapshot();save(emptyList(),journal::clear);return
        }
        check(reply.getInt("version")==1 && reply.has("cursor"))
        val next=if(reply.isNull("cursor")) null else reply.getString("cursor")
        val groups=reply.getJSONArray("groups")
        val more=reply.getBoolean("hasMore")
        val rows=mutableListOf<NoteDelivery>()
        if(groups.length()==0) check(next==cursor && !more)
        else {
            check(groups.length()==1 && next!=null && canonicalNoteId(next) && next !in seen)
            val group=groups.getJSONObject(0)
            val members=group.getJSONArray("members")
            for(i in 0 until members.length()) delivery(members.getJSONObject(i),group.getString("operationId"))?.let(rows::add)
        }
        if(baselineNeeded) snapshot()
        if(baselineNeeded || next!=cursor) save(rows) {
            journal.write(JSONObject().put("cohort",cohort).put("cursor",next ?: JSONObject.NULL))
        }
        if(!more) return
        baselineNeeded=false;cursor=next
    }
}

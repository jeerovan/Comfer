package com.jeerovan.comfer

import com.jeerovan.comfer.notes.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One sync pass. Group heads are authenticated and cached only for this pass. */
internal class LauncherNoteOrderWriter(
    private val scope: EnrollmentScope,
    private val master: ByteArray,
    private val identity: ByteArray,
    private val request: (String,JSONObject)->JSONObject,
    private val storage: (String)->BillingRecordStore,
    private val known: (Note?)->Map<String,List<String>>,
    private val pending: ()->Map<String,NoteGroupOrder>,
    private val accept: (Map<String,NoteGroupOrder>)->Unit,
    private val guard: ()->Unit,
    private val readPayload: ((JSONObject)->ByteArray)? = null,
) {
    private data class Head(val revision:Long,val order:NoteGroupOrder)
    private val groups=listOf("notes:pinned","notes:unpinned")
    private val reader=LauncherNoteSnapshot(scope,master,identity,request).also { it.readPayload=readPayload }
    private var cachedHeads:Map<String,Head>?=null
    private val observedNotes=mutableMapOf<String,Pair<Long,Note?>>()
    fun observed(wire:String,revision:Long,note:Note?) { observedNotes[wire]=revision to note }
    private fun base()=JSONObject().put("version",1).put("generation",scope.generation).put("noteOrderVersion",2)
    private fun group(note:Note?)=note?.takeIf { it.deletedAt==null }?.let { if(it.pinned) groups[0] else groups[1] }

    private fun state(ids:List<Pair<String,String>>):List<JSONObject> {
        val query=base().put("identities",JSONArray(ids.map { (kind,id)->JSONObject().put("kind",kind).put("id",id) }))
        val reply=request("sync/state",query)
        check(reply.getInt("version")==1 && reply.getString("generation")==scope.generation)
        val entries=reply.getJSONArray("entities")
        check(entries.length()==ids.size)
        return ids.mapIndexed { i,(kind,id)->entries.getJSONObject(i).also {
            check(it.getString("id")==id && it.getString("kind")==kind)
            if (it.has("state")) check(it.getString("state")=="missing" && it.getString("revision")=="0" &&
                !it.has("action") && !it.has("envelope"))
        } }
    }

    private fun heads():Map<String,Head> = cachedHeads ?: buildMap {
        for (entry in state(groups.map { "note-order" to it })) {
            if (!entry.has("state")) {
                put(entry.getString("id"),Head(entry.getString("revision").toLong(),reader.openOrder(entry,entry.getString("operationId"))))
            }
        }
    }.also { cachedHeads=it }

    /** A legacy feed may already have advanced past order changes it could not see. */
    fun currentOrders():Map<String,NoteGroupOrder> = heads().mapValues { it.value.order }

    fun restoreCurrentOrders() {
        cachedHeads=null
        val current=currentOrders()
        if(current.isNotEmpty()) accept(current)
    }

    private fun previous(wire:String,rev:Long):Note? {
        if(rev==0L) return null
        observedNotes[wire]?.takeIf { it.first==rev }?.let { return it.second }
        val entry=state(listOf("note" to wire)).single()
        if (entry.getString("revision")!=rev.toString() || entry.optString("action")!="put")
            throw BillingResponse(409,"stale_revision")
        return reader.openHead(entry,metadataOnly=true).note.also { observed(wire,rev,it) }
    }

    private fun orderMember(group:String,head:Head?,ids:List<String>,edit:NoteEdit?,op:String)=
        EnrollmentCrypto.newNoteOrderMember(scope,group,ids,op,head?.revision ?: 0,master,edit)

    private fun prepareContent(original:JSONObject, creationPlacement:(()->List<String>)?):JSONObject {
        val op=original.getString("operationId")
        val body=JSONObject(original.toString()).put("noteOrderVersion",2)
        val members=body.getJSONArray("members")
        check(members.length()==1)
        val member=members.getJSONObject(0)
        val wire=member.getString("id")
        val base=member.getString("baseRevision").toLong()
        val next=if(member.getString("action")=="delete") null else
            EnrollmentCrypto.openAuthoredNote(scope,wire,op,base,member.getJSONObject("envelope"),master,identity,metadataOnly=true,readPayload=readPayload).note
        val prior=previous(wire,base)
        if (prior?.content?.marks?.isNotEmpty()==true || next?.content?.marks?.isNotEmpty()==true)
            body.put("noteFormatVersion",if (prior?.content?.hasChecklistIds==true || next?.content?.hasChecklistIds==true) 2 else 1)
        val from=group(prior)
        val to=group(next)
        if (from==to) return body
        val shared=heads()
        if (shared.isEmpty()) return body
        val id=requireNotNull(next ?: prior).id
        val visible=if(creationPlacement==null) known(next) else {
            check(to!=null)
            val accepted=shared[to]?.order?.members.orEmpty().toHashSet()
            mapOf(to to creationPlacement().filter { it==id || it in accepted })
        }
        for (g in listOfNotNull(from,to).distinct()) {
            val head=shared[g]
            val local=visible[g].orEmpty()
            val ids=(head?.order?.members.orEmpty()+local).distinct().toMutableList()
            ids.remove(id)
            if(g==to) {
                val occupied=ids.toHashSet()
                val anchor=local.dropWhile { it!=id }.drop(1).firstOrNull { it in occupied }
                ids.add(when { local.firstOrNull()==id -> 0; anchor!=null -> ids.indexOf(anchor); else -> ids.size },id)
            }
            members.put(orderMember(g,head,ids,head?.order?.edit,op))
        }
        return body
    }

    private fun send(body:JSONObject):JSONObject {
        guard()
        val reply=request("sync/operations",body)
        val sent=body.getJSONArray("members")
        val received=reply.getJSONArray("members")
        check(reply.getInt("version")==1 && reply.getString("operationId")==body.getString("operationId") &&
            received.length()==sent.length())
        for(i in 0 until sent.length()) {
            val member=sent.getJSONObject(i)
            val ack=received.getJSONObject(i)
            check(ack.getString("kind")==member.getString("kind") && ack.getString("id")==member.getString("id") &&
                ack.getString("revision")==Math.addExact(member.getString("baseRevision").toLong(),1L).toString())
        }
        guard()
        return reply
    }

    // A pre-upgrade packet can already have a receipt for its exact bytes.
    fun content(original:JSONObject, creationPlacement:(()->List<String>)?=null):JSONObject {
        val member=original.getJSONArray("members").getJSONObject(0)
        val wire=member.getString("id")
        val op=original.getString("operationId")
        require(canonicalNoteId(op))
        val journal=storage("member."+wire)
        val previous=journal.read()?.takeIf { it.getString("operationId")==op }
        if (previous==null && !original.has("noteOrderVersion")) {
            try { return send(original) } catch(e:BillingResponse) { if (!e.requiresNotesUpgrade) throw e }
        }
        var frozen=previous
        for (attempt in 0..1) {
            val body=frozen ?: prepareContent(original,creationPlacement).also { guard();journal.write(it) }
            try {
                val reply=send(body)
                if(body.getJSONArray("members").length()>1) cachedHeads=null
                // Keep the packet until the local source acknowledges this exact operation.
                return JSONObject(reply.toString()).put("members",JSONArray().put(reply.getJSONArray("members").getJSONObject(0)))
            } catch(e:BillingResponse) {
                if(e.status==409 && e.reason=="operation_id_reused" && original.has("noteOrderVersion")) {
                    // An older Worker may already have accepted the fieldless packet.
                    return send(JSONObject(original.toString()).apply { remove("noteOrderVersion") })
                }
                if(e.status!=409 || e.reason !in setOf("stale_revision","note_order_required","dated_order_required")) throw e
                guard()
                journal.clear()
                cachedHeads=null
                frozen=null
                if(e.reason=="stale_revision") {
                    val actual=state(listOf("note" to wire)).single()
                    if(actual.getString("revision")!=member.getString("baseRevision")) throw e
                }
                if(attempt==1) throw BillingResponse(409,"order_changed_during_sync")
            }
        }
        error("Unreachable")
    }

    fun acknowledged(wire:String,op:String) {
        val file=storage("member."+wire)
        if(file.read()?.optString("operationId")==op) file.clear()
    }

    fun drags(ready:()->Boolean) {
        val journal=storage("drag")
        var packet=journal.read()
        var replaying=packet!=null
        cachedHeads=null
        if(packet==null && pending().isEmpty()) return
        if(packet==null && !ready()) return
        for (attempt in 0..2) {
            if(packet==null) {
                val intents=pending()
                if(intents.isEmpty()) return
                val remote=heads()
                val visible=known(null)
                val op=UUID.randomUUID().toString()
                val members=JSONArray()
                val adopted=mutableMapOf<String,NoteGroupOrder>()
                for ((g,local) in intents) {
                    val head=remote[g]
                    if(head!=null && local.edit?.isLaterThan(head.order.edit)!=true) {
                        adopted[g]=head.order
                        continue
                    }
                    val allowed=visible[g].orEmpty()
                    val allowedIds=allowed.toHashSet()
                    val ordered=local.members.filter { it in allowedIds }
                    if(ordered.isEmpty()) continue
                    val movable=ordered.toHashSet()
                    val iterator=ordered.iterator()
                    val combined=(head?.order?.members.orEmpty()+allowed).distinct()
                    val ids=combined.map { if(it in movable) iterator.next() else it }
                    members.put(orderMember(g,head,ids,local.edit,op))
                }
                if(adopted.isNotEmpty()) accept(adopted)
                if(members.length()==0) return
                packet=base().put("operationId",op).put("members",members)
                guard()
                journal.write(packet)
            }
            val body=requireNotNull(packet)
            val reply=try { send(body) } catch(e:BillingResponse) {
                if(e.status!=409 || e.reason !in setOf("stale_revision","dated_order_required","order_waiting_for_devices")) throw e
                guard()
                journal.clear();cachedHeads=null;packet=null;replaying=false
                if(e.reason=="order_waiting_for_devices") return
                continue
            }
            val op=body.getString("operationId")
            val members=body.getJSONArray("members")
            val accepted=(0 until members.length()).associate { i ->
                val sent=JSONObject(members.getJSONObject(i).toString())
                    .put("revision",reply.getJSONArray("members").getJSONObject(i).getString("revision"))
                sent.getString("id") to reader.openOrder(sent,op)
            }
            if(replaying) restoreCurrentOrders() else accept(accepted)
            replaying=false
            journal.clear();cachedHeads=null;packet=null
        }
    }
}

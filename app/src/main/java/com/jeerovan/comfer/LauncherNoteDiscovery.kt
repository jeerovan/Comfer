package com.jeerovan.comfer

import com.jeerovan.comfer.notes.*
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.isEmptyNoteFeed(cursor: String?): Boolean =
    getInt("version") == 1 && has("cursor") &&
        (if (isNull("cursor")) null else getString("cursor")) == cursor &&
        getJSONArray("groups").length() == 0 && !getBoolean("hasMore")

/** A discovery cursor covers remote identities. Ordinary reconciliation still owns linked edits and upload receipts. */
internal suspend fun discoverPublishedNotes(notes: NotesStore, initial: NoteMergeRow, scope: EnrollmentScope,
    reader: LauncherNoteSnapshot, request: (String,JSONObject)->JSONObject, verified: (suspend ()->Unit)->Unit,
    firstFeed: Result<JSONObject>? = null): Boolean {
    var prefetched = firstFeed
    var position=initial
    val seen=mutableSetOf<String?>()
    var bootstrapped=false
    fun base()=JSONObject().put("version",1).put("generation",scope.generation)
    fun apply(next:String?, heads:List<MergeNoteHead>, removed:Map<String,Long> = emptyMap(),
              orders:Map<String,NoteGroupOrder> = emptyMap(), deletions:Map<String,Pair<NoteEdit,String>> = emptyMap()) {
        verified { notes.discoverNotes(position,next,heads,removed,orders,deletions) }
        position=position.copy(discoveryReady=true,discoveryCursor=next)
    }
    fun bootstrap() {
        val snapshot=reader.snapshot()
        apply(snapshot.cursor,snapshot.live,orders=snapshot.orders)
        prefetched=null
        bootstrapped=true
    }
    if (!position.discoveryReady) bootstrap()
    while (true) {
        val cursor=position.discoveryCursor
        check(seen.add(cursor))
        val first = prefetched
        prefetched = null
        val reply=try { first?.getOrThrow() ?: request("sync/feed",base().put("cursor",cursor ?: JSONObject.NULL)) }
        catch (e:BillingResponse) {
            if (e.status!=409 || e.reason!="bootstrap_required" || bootstrapped) throw e
            bootstrap()
            seen.clear()
            continue
        }
        check(reply.getInt("version")==1 && reply.has("cursor"))
        val groups=reply.getJSONArray("groups")
        val more=reply.getBoolean("hasMore")
        val next=if(reply.isNull("cursor")) null else reply.getString("cursor")
        if(groups.length()==0) {
            check(!more && cursor==next)
            return !bootstrapped && seen.size == 1
        }
        check(groups.length()==1 && next!=null && canonicalNoteId(next) && next !in seen)
        val group=groups.getJSONObject(0)
        val operation=group.getString("operationId")
        check(canonicalNoteId(operation))
        val members=group.getJSONArray("members")
        check(members.length() in 1..128)
        val wires=mutableSetOf<String>()
        val orders=mutableMapOf<String,NoteGroupOrder>()
        val candidates=mutableListOf<String>()
        val linkedChanges=mutableListOf<MergeNoteHead>()
        val tombstones=mutableMapOf<String,Long>()
        val markers=mutableMapOf<String,Pair<NoteEdit,String>>()
        for (i in 0 until members.length()) {
            val member=members.getJSONObject(i)
            val wire=member.getString("id")
            if (member.getString("kind")=="note-order") {
                check(orders.put(wire,reader.openOrder(member,operation))==null)
                continue
            }
            check(member.getString("kind")=="note" && wires.add(wire))
            when (member.getString("action")) {
                "put" -> {
                    val remote=reader.openHead(JSONObject(member.toString()).put("operationId",operation))
                    val revision=notes.dao.syncHead(initial.scope,remote.note.id)?.cloudRevision ?: 0
                    if (revision==0L) candidates.add(wire)
                    else if (revision<remote.revision) linkedChanges+=remote
                }
                "delete" -> {
                    val revision=member.getString("revision").toLong()
                    check(!member.has("envelope") && revision>1)
                    reader.openDeletion(member,operation)?.let { markers[wire]=it }
                    tombstones[wire]=revision
                }
                else -> error("Unsupported note change")
            }
        }
        // A creation in history may since have been edited or purged. Import its current head.
        fun current(ids:List<String>):List<MergeNoteHead> {
            if(ids.isEmpty()) return emptyList()
            val query=base().put("identities",JSONArray(ids.map { JSONObject().put("kind","note").put("id",it) }))
            val state=try { request("sync/state",query) } catch (e:BillingResponse) {
                if(e.status!=413 || ids.size==1) throw e
                val half=ids.size/2
                return current(ids.take(half))+current(ids.drop(half))
            }
            check(state.getInt("version")==1 && state.getString("generation")==scope.generation)
            val entities=state.getJSONArray("entities")
            check(entities.length()==ids.size)
            return ids.mapIndexedNotNull { index,id ->
                val head=entities.getJSONObject(index)
                check(head.getString("id")==id && head.getString("kind")=="note")
                if(head.getString("action")=="delete") {
                    check(!head.has("envelope") && head.getString("revision").toLong()>1)
                    null
                } else reader.openHead(head)
            }
        }
        val removed=if (tombstones.isEmpty()) emptyMap() else notes.dao.allSyncHeads()
            .filter { it.scope==initial.scope && it.cloudRevision>0 }
            .mapNotNull { head -> tombstones[reader.wireId(head.noteId)]?.let { head.noteId to it } }.toMap()
        apply(next,current(candidates)+linkedChanges,removed,orders,
            removed.keys.mapNotNull { id -> markers[reader.wireId(id)]?.let { id to it } }.toMap())
        if(!more) return false
    }
}

package com.jeerovan.comfer

import com.jeerovan.comfer.notes.*
import org.json.JSONObject
import java.util.UUID

internal data class LauncherNotesReview(
    val slot:String, val device:String, val owner:Pair<String,Long>, val source:NotesMergeSource,
    val heads:List<MergeNoteHead>, val deletedLocalIds:Set<String>, val watermark:String?, val orders:Map<String,NoteGroupOrder> = emptyMap(),
) {
    val titleMatches:Int
        get() {
            fun title(note:Note) = note.content.title.ifBlank { note.content.text.substringBefore('\n') }.trim().lowercase()
            val local=source.notes.groupBy(::title)
            return heads.count { (note) -> title(note).let { it.isNotEmpty() && local[it].orEmpty().any { other -> other.id!=note.id } } }
        }
}

internal class NotesMergeAlreadyAccepted(val verified:Boolean):IllegalStateException()

internal class LauncherNoteSnapshot(
    private val scope:EnrollmentScope, private val master:ByteArray, private val identity:ByteArray,
    private val request:(String,JSONObject)->JSONObject,
) {
    var readPayload: ((JSONObject)->ByteArray)? = null
    var readPhoto: ((JSONObject)->NoteImage)? = null
        private set
    fun withPhotos(loader:(JSONObject)->NoteImage, payload:((JSONObject)->ByteArray)?=null) = apply { readPhoto=loader; readPayload=payload }

    fun wireId(noteId:String):String = EnrollmentCrypto.noteIdentity(identity,noteId)

    fun openDeletion(entry:JSONObject,operation:String):Pair<NoteEdit,String>? {
        if (!entry.has("deletion")) return null
        val marker=EnrollmentCrypto.openTaskDeletion(scope,entry,operation,entry.getLong("revision")-1,master,identity,"note")
        val time=marker.getJSONObject("edit")
        return NoteEdit(time.getLong("utcMicros"),time.getString("id")) to marker.getString("replacementId")
    }

    fun openOrder(entry: JSONObject, operation: String): NoteGroupOrder {
        require(entry.getString("kind") == "note-order" && entry.getString("action") == "put")
        val group = entry.getString("id")
        val revision = entry.getString("revision").toLong()
        require(revision > 0 && revision.toString() == entry.getString("revision"))
        return EnrollmentCrypto.openNoteOrderDocument(scope, group, operation, revision - 1,
            entry.getJSONObject("envelope"), master)
    }

    fun openHead(entry:JSONObject,metadataOnly:Boolean=false):MergeNoteHead {
        require(entry.getString("kind")=="note" && entry.getString("action")=="put")
        val rev=entry.getString("revision").toLong()
        require(rev>0)
        val remote=EnrollmentCrypto.openAuthoredNote(scope,entry.getString("id"),entry.getString("operationId"),
            rev-1,entry.getJSONObject("envelope"),master,identity,readPhoto,metadataOnly,readPayload)
        return MergeNoteHead(remote.note,remote.edit,rev)
    }

    fun review(slot:String,device:String,owner:Pair<String,Long>,source:NotesMergeSource):LauncherNotesReview {
        val locals=(source.notes.map { it.id } + source.heldPhotos.keys + source.drafts.map { it.note.id }).associateBy { EnrollmentCrypto.noteIdentity(identity,it) }
        val snapshot=snapshot(locals)
        return LauncherNotesReview(slot,device,owner,source,snapshot.live,snapshot.deleted,snapshot.cursor,snapshot.orders)
    }

    data class Snapshot(val live:List<MergeNoteHead>, val deleted:Set<String>, val cursor:String?, val orders:Map<String,NoteGroupOrder>)
    fun snapshot(local: Map<String,String> = emptyMap()):Snapshot {
        val live=mutableListOf<MergeNoteHead>()
        val orders=mutableMapOf<String,NoteGroupOrder>()
        val deleted=mutableSetOf<String>()
        val watermark=readNoteSnapshot(scope,request) { entry ->
            val wire=entry.getString("id")
            if (entry.getString("kind")=="note-order") orders[wire]=openOrder(entry,entry.getString("operationId"))
            else {
                require(live.size+deleted.size<10000)
                when(entry.getString("action")) {
                    "put" -> live+=openHead(entry)
                    "delete" -> {
                        require(entry.getString("revision").toLong()>1 && !entry.has("envelope"))
                        local[wire]?.let(deleted::add)
                    }
                    else -> error("Unknown note action")
                }
            }
        }
        return Snapshot(live,deleted,watermark,orders)
    }
}

/** Walk encrypted members without requiring access to the viewing store. */
internal fun readNoteSnapshot(scope: EnrollmentScope, request: (String, JSONObject) -> JSONObject,
    consume: (JSONObject) -> Unit): String? {
    val id=UUID.randomUUID().toString()
    var readerVersion=2
    fun page(action:String, cursor:String?=null):JSONObject {
        val body=JSONObject().put("version",1).put("generation",scope.generation).put("bootstrapId",id)
        if(cursor!=null) body.put("cursor",cursor)
        if(action=="page") body.put("limit",100)
        if (readerVersion>0) body.put("noteOrderVersion",readerVersion)
        return request("sync/bootstrap/$action",body).also {
            check(it.getInt("version")==1 && it.getString("generation")==scope.generation && it.getString("bootstrapId")==id)
        }
    }
    fun start(): JSONObject {
        while (true) {
            try { return page("start") } catch (e:BillingResponse) {
                // Old Workers can reject the field or only understand undated order.
                readerVersion = when {
                    readerVersion>0 && e.status==400 && e.reason=="invalid_request" -> 0
                    readerVersion==2 && e.status==426 && e.reason=="unsupported_note_order" -> 1
                    else -> throw e
                }
            }
        }
    }
    var cursor=start().getString("cursor")
    require(canonicalNoteId(cursor))
    val cursors=mutableSetOf(cursor)
    val seen=mutableSetOf<String>()
    var noteCount=0
    var bytes=0L
    while(true) {
        val response=page("page",cursor)
        val entries=response.getJSONArray("entries")
        val next=response.getString("nextCursor")
        val done=response.getBoolean("complete")
        require(entries.length()<=100 && canonicalNoteId(next))
        if(entries.length()==0) require(done && seen.isEmpty() && next==cursor)
        else require(cursors.add(next))
        for(i in 0 until entries.length()) {
            val entry=entries.getJSONObject(i)
            val wire=entry.getString("id")
            val kind=entry.getString("kind")
            require(seen.add("$kind/$wire") && canonicalNoteId(entry.getString("operationId")))
            bytes+=entry.toString().toByteArray().size
            if(bytes>12L*1024*1024 || seen.size>10002) throw UnsupportedNotesMerge()
            if (kind=="note-order") require(readerVersion>0)
            else require(kind=="note" && ++noteCount<=10000)
            consume(entry)
        }
        cursor=next
        if(done) break
    }
    val completed=page("complete",cursor)
    check(completed.has("cursor"))
    val watermark=if(completed.isNull("cursor")) null else completed.getString("cursor").also { require(canonicalNoteId(it)) }
    return watermark
}

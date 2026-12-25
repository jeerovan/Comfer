package com.jeerovan.comfer

import com.jeerovan.comfer.notes.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class LauncherNoteOrderWriterTest {
    @Test fun lostReplyReplaysTheSameOrderAndExcludesLocalOnlyNotes() {
        fun id()=UUID.randomUUID().toString()
        val scope=EnrollmentScope("subject",id(),id(),null)
        val key=ByteArray(32){ it.toByte() }
        val a=id();val b=id();val group="notes:unpinned"
        val stamp=NoteEdit(1700000000123456L,id())
        var pending:NoteGroupOrder?=NoteGroupOrder(listOf(b,id(),a),stamp)
        var result:NoteGroupOrder?=null
        var file:String?=null
        val sent=mutableListOf<String>()
        val journal=object:BillingRecordStore {
            override fun read()=file?.let(::JSONObject)
            override fun write(value:JSONObject){file=value.toString()}
            override fun clear(){file=null}
        }
        var head:JSONObject?=null
        fun writer()=LauncherNoteOrderWriter(scope,key,key,{path,body ->
            val reply=JSONObject().put("version",1).put("generation",scope.generation)
            when(path) {
                "sync/state" -> {
                    val ids=body.getJSONArray("identities")
                    reply.put("entities",JSONArray((0 until ids.length()).map { i ->
                        val entity=JSONObject(ids.getJSONObject(i).toString())
                        if(entity.getString("id")==group && head!=null) head!! else entity.put("revision","0").put("state","missing")
                    }))
                }
                "sync/operations" -> {
                    sent+=body.toString()
                    val op=body.getString("operationId")
                    val member=body.getJSONArray("members").getJSONObject(0)
                    head=JSONObject(member.toString()).put("revision","1").put("operationId",op)
                    if(sent.size==1) throw IOException("Lost reply")
                    reply.put("operationId",op).put("members",JSONArray().put(JSONObject()
                        .put("kind","note-order").put("id",group).put("revision","1")))
                }
                else -> error("Unexpected request")
            }
        },{journal},{mapOf(group to listOf(a,b))},{pending?.let { mapOf(group to it) }.orEmpty()},
            { result=it[group];pending=null },{})
        try { writer().drags { true };fail("Expected lost reply") } catch(_:IOException) {}
        assertNotNull(pending)
        writer().drags { true }
        assertEquals(2,sent.size)
        assertEquals(sent.first(),sent.last())
        assertEquals(NoteGroupOrder(listOf(b,a),stamp),result)
        assertNull(file)
    }
    @Test fun concurrentGroupUpdateRebasesCreationAndKeepsUnknownPeerMember() = checkConcurrentCreation(false)
    @Test fun lockedCreationUsesSavedPlacementAndExcludesUnpublishedSiblings() = checkConcurrentCreation(true)

    private fun checkConcurrentCreation(locked:Boolean) {
        fun id()=UUID.randomUUID().toString()
        val scope=EnrollmentScope("subject",id(),id(),null)
        val key=ByteArray(32){ it.toByte() }
        val group="notes:unpinned"
        val prior=id();val other=id()
        val note=Note(content=NoteContent(title="New note"))
        val drag=NoteEdit(1700000000123456L,id())
        val op=id()
        val original=JSONObject().put("version",1).put("generation",scope.generation).put("operationId",op)
            .put("noteOrderVersion",2).put("members",JSONArray().put(EnrollmentCrypto.newNoteMember(
                scope,note,id(),op,key,key)))
        var version=1L
        val writes=mutableListOf<JSONObject>()
        var saved:JSONObject?=null
        val writer=LauncherNoteOrderWriter(scope,key,key,{path,body ->
            val response=JSONObject().put("version",1).put("generation",scope.generation)
            if(path=="sync/state") {
                val ids=body.getJSONArray("identities")
                response.put("entities",JSONArray((0 until ids.length()).map { i ->
                    val entity=ids.getJSONObject(i)
                    if(entity.getString("id")==group) {
                        val action=id()
                        EnrollmentCrypto.newNoteOrderMember(scope,group,
                            if(version==1L) listOf(prior) else listOf(other,prior),action,version-1,key,drag)
                            .put("revision",version.toString()).put("operationId",action)
                    } else JSONObject(entity.toString()).put("revision","0").put("state","missing")
                }))
            } else {
                assertEquals("sync/operations",path)
                val items=body.getJSONArray("members")
                writes+=JSONObject(body.toString())
                if(writes.size==1) {
                    version=2
                    throw BillingResponse(409,"stale_revision")
                }
                response.put("operationId",op).put("members",JSONArray((0 until items.length()).map { i ->
                    val m=items.getJSONObject(i)
                    JSONObject().put("kind",m.getString("kind")).put("id",m.getString("id"))
                        .put("revision",(m.getString("baseRevision").toLong()+1).toString())
                }))
            }
        },{ object:BillingRecordStore {
            override fun read()=saved
            override fun write(value:JSONObject){saved=value}
            override fun clear(){saved=null}
         } },{
            check(!locked) { "Locked replay read the view store" }
            mapOf(group to listOf(note.id,prior))
        },{emptyMap()},{},{})
        val unpublished=id()
        val reply=if(locked) writer.content(original) { listOf(unpublished,note.id,prior) } else writer.content(original)
        assertEquals(2,writes.size)
        val members=writes.last().getJSONArray("members")
        assertEquals(2,members.length())
        assertEquals(op,writes.last().getString("operationId"))
        val content=members.getJSONObject(0)
        assertEquals(note.id,EnrollmentCrypto.openAuthoredNote(scope,content.getString("id"),op,0,
            content.getJSONObject("envelope"),key,key).note.id)
        val order=members.getJSONObject(1)
        assertEquals("2",order.getString("baseRevision"))
        val doc=EnrollmentCrypto.openNoteOrderDocument(scope,group,op,2,order.getJSONObject("envelope"),key)
        assertEquals(listOf(note.id,other,prior),doc.members)
        assertEquals(drag,doc.edit)
        assertEquals(1,reply.getJSONArray("members").length())
        writer.acknowledged(content.getString("id"),op)
        assertNull(saved)
    }
    @Test fun rejectedOlderDragAdoptsLaterRemoteEditWithoutSendingItAgain() {
        fun id()=UUID.randomUUID().toString()
        val scope=EnrollmentScope("subject",id(),id(),null)
        val key=ByteArray(32){ it.toByte() }
        val a=id();val b=id();val c=id();val group="notes:unpinned"
        val old=NoteEdit(1000000L,id());val local=NoteEdit(2000000L,id());val later=NoteEdit(3000000L,id())
        var pending:NoteGroupOrder?=NoteGroupOrder(listOf(b,a,c),local)
        var saved:JSONObject?=null
        var pushes=0
        var adopted:NoteGroupOrder?=null
        val writer=LauncherNoteOrderWriter(scope,key,key,{path,body->
            when(path) {
                "sync/state" -> {
                    val op=id()
                    val ids=body.getJSONArray("identities")
                    val head=EnrollmentCrypto.newNoteOrderMember(scope,group,
                        if(pushes==0) listOf(a,b,c) else listOf(c,a,b),op,pushes.toLong(),key,if(pushes==0) old else later)
                        .put("revision",(pushes+1).toString()).put("operationId",op)
                    JSONObject().put("version",1).put("generation",scope.generation).put("entities",JSONArray(
                        (0 until ids.length()).map { i ->
                            val q=ids.getJSONObject(i)
                            if(q.getString("id")==group) head else JSONObject(q.toString()).put("state","missing").put("revision","0")
                        }))
                }
                "sync/operations" -> { pushes++;throw BillingResponse(409,"stale_revision") }
                else -> error(path)
            }
        },{object:BillingRecordStore{
            override fun read()=saved
            override fun write(value:JSONObject){saved=value}
            override fun clear(){saved=null}
        }},{mapOf(group to listOf(b,a,c))},{pending?.let { mapOf(group to it) }.orEmpty()},
            {adopted=it[group];pending=null},{})
        writer.drags { true }
        assertEquals(1,pushes)
        assertNull(saved)
        assertEquals(NoteGroupOrder(listOf(c,a,b),later),adopted)
    }
}

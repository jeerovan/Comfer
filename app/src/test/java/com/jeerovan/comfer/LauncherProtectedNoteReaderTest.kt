package com.jeerovan.comfer

import com.jeerovan.comfer.notes.NoteDelivery
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class LauncherProtectedNoteReaderTest {
    @Test fun formattedTextWaitsOnlyForTheFormattingReaders() {
        for (positioned in listOf(false,true)) for (formatted in listOf(false,true)) {
            assertEquals(formatted,protectedNoteUploadReady(7,positioned,formatted))
            assertEquals(positioned && formatted,protectedNoteUploadReady(9,positioned,formatted))
            assertFalse(protectedNoteUploadReady(11,positioned,formatted))
            assertEquals(formatted,protectedNoteUploadReady(11,positioned,formatted,true))
            assertEquals(positioned && formatted,protectedNoteUploadReady(13,positioned,formatted,true))
            assertEquals(positioned,protectedNoteUploadReady(5,positioned,formatted))
            assertTrue(protectedNoteUploadReady(1,positioned,formatted))
            assertFalse(protectedNoteUploadReady(8,positioned,formatted))
        }
    }

    @Test fun inlineFormattingCanOpenOnlyWhenTheNoteNeedsNoExternalObjects() {
        val envelope=JSONObject().put("schemaVersion",7)
        val member=JSONObject().put("envelope",envelope)
        assertTrue(isInlineProtectedText(member))
        envelope.put("schemaVersion",11)
        assertTrue(isInlineProtectedText(member))
        member.put("objects",JSONArray())
        assertTrue(isInlineProtectedText(member))
        member.getJSONArray("objects").put(UUID.randomUUID().toString())
        assertFalse(isInlineProtectedText(member))
        member.remove("objects")
        envelope.put("payloadObject",JSONObject())
        assertFalse(isInlineProtectedText(member))
        envelope.remove("payloadObject")
        envelope.put("schemaVersion",9)
        assertFalse(isInlineProtectedText(member))
    }

    @Test fun retryKeepsTheOldCursorAndAnUnchangedReconnectNeedsOnlyOneRequest() {
        fun id()=UUID.randomUUID().toString()
        val scope=EnrollmentScope("qa",id(),id(),null)
        val source=id()
        val key=ByteArray(32)
        val wire=EnrollmentCrypto.noteIdentity(key,source)
        val op=id()
        val cursor=id()
        var checkpoint:JSONObject?=null
        val storage=object:BillingRecordStore {
            override fun read()=checkpoint
            override fun write(value:JSONObject) { checkpoint=value }
            override fun clear() { checkpoint=null }
        }
        val paths=mutableListOf<String>()
        val deliveries=mutableMapOf<String,NoteDelivery>()
        var interrupt=true
        fun receive()=pullProtectedNoteHeads(scope,"workspace",listOf(source),key,storage,null,{path,body ->
            paths+=path
            val member=JSONObject().put("kind","note").put("id",wire).put("revision","4").put("action","put")
                .put("envelope",JSONObject().put("ciphertext","test ciphertext"))
            val reply=JSONObject().put("version",1)
            when(path) {
                "sync/state" -> reply.put("generation",scope.generation).put("entities",JSONArray().put(member.put("operationId",op)))
                "sync/feed" -> {
                    val groups=JSONArray()
                    if(body.isNull("cursor")) groups.put(JSONObject().put("operationId",op).put("members",JSONArray().put(member)))
                    reply.put("groups",groups).put("cursor",cursor).put("hasMore",false)
                }
                else -> error("Unexpected endpoint")
            }
        }) { rows,advance ->
            for (row in rows) deliveries[row.noteId]=row
            if(advance!=null && interrupt) throw IOException("Interrupted before cursor commit")
            advance?.invoke()
        }
        try { receive();fail("Expected simulated interruption") } catch(_:IOException) {}
        assertNull(checkpoint)
        interrupt=false
        receive()
        assertEquals(cursor,checkpoint?.getString("cursor"))
        assertEquals(4L,deliveries.getValue(source).revision)
        assertEquals(op,deliveries.getValue(source).operation)
        paths.clear()
        receive()
        assertEquals(listOf("sync/feed"),paths)
        assertEquals(1,deliveries.size)
    }
    @Test fun oldObjectCheckpointNeedsANewSnapshotBeforeEncryptedBodiesAreSafe() {
        fun id()=UUID.randomUUID().toString()
        val scope=EnrollmentScope("qa",id(),id(),null)
        val source=id()
        val wire=EnrollmentCrypto.noteIdentity(ByteArray(32),source)
        val body=id()
        val member=JSONObject().put("kind","note").put("id",wire).put("revision","2")
            .put("operationId",id()).put("action","put").put("objects",JSONArray().put(body))
            .put("envelope",JSONObject().put("schemaVersion",11).put("payloadObject",body))
        val previous=id()
        val next=id()
        var saved=JSONObject().put("cohort","module-discovery-with-objects-v3").put("cursor",previous)
        val storage=object:BillingRecordStore {
            override fun read()=saved
            override fun write(value:JSONObject) { saved=value }
            override fun clear() { error("Unexpected clear") }
        }
        var attempts=0
        fun receive()=pullProtectedNoteHeads(scope,"scope",listOf(source),ByteArray(32),storage,null,{ path,request ->
            val reply=JSONObject().put("version",1).put("generation",scope.generation)
            if(request.has("bootstrapId")) reply.put("bootstrapId",request.getString("bootstrapId"))
            when(path) {
                "sync/bootstrap/start" -> reply.put("cursor",previous)
                "sync/bootstrap/page" -> reply.put("entries",JSONArray().put(member)).put("nextCursor",next).put("complete",true)
                "sync/bootstrap/complete" -> reply.put("cursor",next)
                "sync/feed" -> reply.put("cursor",request.get("cursor")).put("hasMore",false).put("groups",JSONArray())
                else -> error("Unexpected endpoint")
            }
        },withObjectPins=true,discover={ incoming,linkedId ->
            assertEquals(source,linkedId)
            assertEquals(body,JSONObject(incoming.member).getJSONObject("envelope").getString("payloadObject"))
            if(++attempts==1) throw IOException("interrupted body")
        }) { _,advance -> advance?.invoke() }
        assertThrows(IOException::class.java) { receive() }
        assertEquals(previous,saved.getString("cursor"))
        receive()
        assertEquals(next,saved.getString("cursor"))
        receive()
        assertEquals(2,attempts)
    }

    @Test fun knownPhotoUpdateStagesItsObjectsBeforeCommittingTheFeedCursor() {
        fun id()=UUID.randomUUID().toString()
        val scope=EnrollmentScope("qa",id(),id(),null)
        val source=id()
        val wire=EnrollmentCrypto.noteIdentity(ByteArray(32),source)
        val op=id()
        val photo=id()
        val cursor=id()
        val previous=id()
        val member=JSONObject().put("kind","note").put("id",wire).put("revision","4").put("action","put")
            .put("envelope",JSONObject().put("schemaVersion",5)).put("objects",JSONArray().put(photo))
        var data=JSONObject().put("cohort","module-discovery-with-objects-v2").put("cursor",previous)
        val storage=object:BillingRecordStore {
            override fun read()=data
            override fun write(value:JSONObject) { data=value }
            override fun clear() { error("Unexpected clear") }
        }
        var staged=false
        fun receive()=pullProtectedNoteHeads(scope,"scope",listOf(source),ByteArray(32),storage,null,{ path,body ->
            val reply=JSONObject().put("version",1).put("generation",scope.generation)
            if(body.has("bootstrapId")) reply.put("bootstrapId",body.getString("bootstrapId"))
            when(path) {
                "sync/bootstrap/start" -> reply.put("cursor",previous)
                "sync/bootstrap/page" -> reply.put("entries",JSONArray()).put("nextCursor",previous).put("complete",true)
                "sync/bootstrap/complete" -> reply.put("cursor",previous)
                "sync/feed" -> reply.put("cursor",cursor).put("hasMore",false).put("groups",JSONArray().put(
                    JSONObject().put("operationId",op).put("members",JSONArray().put(member))))
                else -> error("Unexpected endpoint")
            }
        },withObjectPins=true,discover={ incoming,linkedId ->
            assertEquals(source,linkedId)
            assertEquals(photo,JSONObject(incoming.member).getJSONArray("objects").getString(0))
            staged=true
        }) { rows,advance ->
            if(rows.isNotEmpty()) assertTrue("The known photo update advanced without its object",staged)
            advance?.invoke()
        }
        receive()
        assertTrue(staged)
        assertEquals(cursor,data.getString("cursor"))
    }

    @Test fun emptyProtectedModuleRetriesUnseenFeedDeliveryBeforeAdvancing() {
        fun uuid() = UUID.randomUUID().toString()
        val scope = EnrollmentScope("qa", uuid(), uuid(), null)
        val first = uuid()
        val watermark = uuid()
        val change = uuid()
        val op = uuid()
        val wire = EnrollmentCrypto.noteIdentity(ByteArray(32), uuid())
        val calls = mutableListOf<String>()
        val saved = mutableListOf<Long>()
        var interrupt = true
        var cursorRecord: JSONObject? = null
        val journal = object : BillingRecordStore {
            override fun read() = cursorRecord
            override fun write(value: JSONObject) { cursorRecord = value }
            override fun clear() { cursorRecord = null }
        }
        fun read() = pullProtectedNoteHeads(scope, "test", emptyList(), ByteArray(32),
            journal, null, { path, body ->
                calls += path
                val reply = JSONObject().put("version", 1).put("generation", scope.generation)
                if (body.has("bootstrapId")) reply.put("bootstrapId", body.getString("bootstrapId"))
                when (path) {
                    "sync/bootstrap/start" -> reply.put("cursor", first)
                    "sync/bootstrap/page" -> reply.put("entries", JSONArray()).put("nextCursor", first).put("complete", true)
                    "sync/bootstrap/complete" -> reply.put("cursor", watermark)
                    "sync/feed" -> {
                        val groups = JSONArray()
                        if (body.getString("cursor") == watermark) {
                            val member = JSONObject().put("kind","note").put("id",wire).put("revision","1")
                                .put("action","put").put("envelope",JSONObject().put("ciphertext","test"))
                            groups.put(JSONObject().put("operationId",op).put("members",JSONArray().put(member)))
                        }
                        reply.put("cursor", change).put("groups", groups).put("hasMore", false)
                    }
                    else -> error("Unexpected request")
                }
            }, discover = { row,linkedId ->
                assertNull(linkedId)
                assertEquals(wire,row.wireId)
                assertEquals(op,row.operation)
                if (interrupt) throw IOException("Interrupted discovery write")
                saved += row.revision
            }) { rows, checkpoint ->
                assertTrue(rows.isEmpty())
                checkpoint?.invoke()
            }
        try { read();fail("Expected a failed delivery") } catch (_: IOException) {}
        assertEquals(watermark, cursorRecord?.getString("cursor"))
        interrupt = false
        calls.clear()
        read()
        read()
        assertEquals(listOf("sync/feed","sync/feed"), calls)
        assertEquals(listOf(1L), saved)
        assertEquals(change, cursorRecord?.getString("cursor"))
    }

}

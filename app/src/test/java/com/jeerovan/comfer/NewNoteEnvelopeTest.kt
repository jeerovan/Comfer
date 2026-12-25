package com.jeerovan.comfer

import com.jeerovan.comfer.notes.Note
import com.jeerovan.comfer.notes.NoteContent
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NewNoteEnvelopeTest {
    @Test fun frozenSnapshotReadsOrderAndWatermarkFromTheSameView() {
        fun id() = java.util.UUID.randomUUID().toString()
        val scope = EnrollmentScope("fixture","account","generation",null)
        val key = ByteArray(32) { it.toByte() }
        val group = "notes:unpinned"
        val members = listOf(id(),id())
        val edit = com.jeerovan.comfer.notes.NoteEdit(1700000000123456L,id())
        val operation = id()
        val entry = EnrollmentCrypto.newNoteOrderMember(scope,group,members,operation,1,key,edit)
            .put("operationId",operation).put("revision","2")
        val start = id()
        val end = id()
        val watermark = id()
        val calls = mutableListOf<String>()
        val reader = LauncherNoteSnapshot(scope,key,key) { path, body ->
            assertEquals(2,body.optInt("noteOrderVersion"))
            calls += path
            val reply = JSONObject().put("version",1).put("generation",scope.generation)
                .put("bootstrapId",body.getString("bootstrapId"))
            when(path) {
                "sync/bootstrap/start" -> reply.put("cursor",start)
                "sync/bootstrap/page" -> {
                    assertEquals(start,body.getString("cursor"))
                    reply.put("nextCursor",end).put("complete",true).put("entries",JSONArray().put(entry))
                }
                "sync/bootstrap/complete" -> {
                    assertEquals(end,body.getString("cursor"))
                    reply.put("cursor",watermark)
                }
                else -> error("Unexpected read outside the frozen view")
            }
        }
        val snapshot=reader.snapshot()
        assertEquals(watermark,snapshot.cursor)
        assertEquals(com.jeerovan.comfer.notes.NoteGroupOrder(members,edit),snapshot.orders[group])
        assertEquals(3,calls.size)
    }

    @Test fun offlineDragRetainsItsAuthoredTimeAndIdentityAfterRebasing() {
        val scope = EnrollmentScope("fixture", "account", "generation", null)
        val key = ByteArray(32) { it.toByte() }
        val group = "notes:unpinned"
        val members = listOf("00000000-0000-4000-8000-000000000001")
        val edit = com.jeerovan.comfer.notes.NoteEdit(1700000000123456L, "00000000-0000-4000-8000-000000000002")
        for (base in listOf(1L, 2L)) {
            val operation = java.util.UUID.randomUUID().toString()
            val member = EnrollmentCrypto.newNoteOrderMember(scope, group, members, operation, base, key, edit)
            val envelope = member.getJSONObject("envelope")
            assertEquals(2, envelope.getInt("schemaVersion"))
            val opened = EnrollmentCrypto.openNoteOrderDocument(scope, group, operation, base, envelope, key)
            assertEquals(members, opened.members)
            assertEquals(edit, opened.edit)
        }
    }

    @Test fun noteOrderAuthenticatesGroupSequenceAndBase() {
        val account = "00000000-0000-4000-8000-000000000001"
        val generation = "00000000-0000-4000-8000-000000000002"
        val operation = "00000000-0000-4000-8000-000000000003"
        val scope = EnrollmentScope("fixture",account,generation,null)
        val group = "notes:unpinned"
        val ids = listOf("00000000-0000-4000-8000-000000000005","00000000-0000-4000-8000-000000000004")
        val master = ByteArray(32) { it.toByte() }
        val box = EnrollmentCrypto.newNoteOrderMember(scope,group,ids,operation,1,master).getJSONObject("envelope")
        assertEquals(ids,EnrollmentCrypto.openNoteOrder(scope,group,operation,1,box,master))
        assertThrows(Exception::class.java) { EnrollmentCrypto.openNoteOrder(scope,"notes:pinned",operation,1,box,master) }
        assertThrows(Exception::class.java) { EnrollmentCrypto.openNoteOrder(scope,group,operation,0,box,master) }
        assertThrows(Exception::class.java) { EnrollmentCrypto.newNoteOrderMember(scope,group,ids+ids,operation,1,master) }
        val flutterBox = requireNotNull(javaClass.getResource("/flutter-note-order-v1.json"))
            .openStream().bufferedReader().use { JSONObject(it.readText()).getJSONObject("envelope") }
        assertEquals(ids,EnrollmentCrypto.openNoteOrder(scope,group,operation,1,flutterBox,master))
        val empty = EnrollmentCrypto.newNoteOrderMember(scope,group,emptyList(),operation,1,master).getJSONObject("envelope")
        assertEquals(emptyList<String>(),EnrollmentCrypto.openNoteOrder(scope,group,operation,1,empty,master))
        System.getenv("COMFER_SYNTHETIC_ORDER_VECTOR")?.let { path ->
            File(path).writeText(JSONObject().put("account",account).put("generation",generation)
                .put("operationId",operation).put("group",group).put("members",JSONArray(ids))
                .put("envelope",box).toString(2) + "\n")
        }
    }

    @Test fun legacyCommittedNoteRetainsOriginalSavedTimeAcrossRetries() {
        val scope = EnrollmentScope("fixture", "account", "generation", null)
        val note = Note(content = NoteContent(text = "Historical"), revision = 7, createdAt = 1234, updatedAt = 987654321)
        val master = ByteArray(32) { it.toByte() }
        val identity = ByteArray(32) { (31-it).toByte() }
        val mutation = java.util.UUID.randomUUID().toString()
        fun roundTrip(source: Note, stamp: com.jeerovan.comfer.notes.NoteEdit? = null): com.jeerovan.comfer.notes.NoteEdit {
            val op = java.util.UUID.randomUUID().toString()
            val member = EnrollmentCrypto.newNoteMember(scope, source, mutation, op, master, identity, stamp)
            return EnrollmentCrypto.openAuthoredNote(scope, member.getString("id"), op, 0,
                member.getJSONObject("envelope"), master, identity).edit
        }
        val legacy = com.jeerovan.comfer.notes.NoteEdit(987654321000, mutation)
        assertEquals(legacy, roundTrip(note))
        assertEquals(legacy, roundTrip(note))
        val precise = com.jeerovan.comfer.notes.NoteEdit(987654321987, java.util.UUID.randomUUID().toString())
        assertEquals(precise, roundTrip(note, precise))
        assertThrows(IllegalArgumentException::class.java) { roundTrip(note.copy(updatedAt = -1)) }
        assertThrows(ArithmeticException::class.java) { roundTrip(note.copy(updatedAt = Long.MAX_VALUE)) }
    }

    @Test fun binIsAnAuthenticatedUpdateOfTheSameNote() {
        val scope=EnrollmentScope("fixture","account","generation",null)
        val master=ByteArray(32){it.toByte()}
        val identity=ByteArray(32){(32+it).toByte()}
        val note=Note(content=NoteContent(title="Bin contract"),deletedAt=10000)
        val op=java.util.UUID.randomUUID().toString()
        val stamp=com.jeerovan.comfer.notes.NoteEdit(10000123L,java.util.UUID.randomUUID().toString())
        val member=EnrollmentCrypto.updatedNoteMember(scope,note,stamp,op,1,master,identity)
        val box=member.getJSONObject("envelope")
        assertEquals(2,box.getInt("schemaVersion"))
        val wire=member.getString("id")
        val opened=EnrollmentCrypto.openAuthoredNote(scope,wire,op,1,box,master,identity)
        assertEquals(note.id,opened.note.id)
        assertEquals(note.deletedAt,opened.note.deletedAt)
        assertEquals(stamp,opened.edit)
        assertThrows(Exception::class.java) {
            EnrollmentCrypto.openAuthoredNote(scope,wire,op,1,JSONObject(box.toString()).put("schemaVersion",1),master,identity)
        }
        val restored=EnrollmentCrypto.updatedNoteMember(scope,note.copy(deletedAt=null),stamp,op,2,master,identity)
        assertEquals(1,restored.getJSONObject("envelope").getInt("schemaVersion"))
        assertEquals(wire,restored.getString("id"))
    }

    @Test fun updatedNoteUsesItsAcceptedBaseAndPreservesAuthoredPrecision() {
        val scope = EnrollmentScope("fixture","account","generation",null)
        val note = Note(content=NoteContent(text="edited"),revision=8)
        val edit = com.jeerovan.comfer.notes.NoteEdit(10000000007L,java.util.UUID.randomUUID().toString())
        val op = java.util.UUID.randomUUID().toString()
        val master = ByteArray(32) { it.toByte() }
        val identity = ByteArray(32) { (31-it).toByte() }
        val member = EnrollmentCrypto.updatedNoteMember(scope,note,edit,op,3,master,identity)
        assertEquals("3",member.getString("baseRevision"))
        val opened = EnrollmentCrypto.openAuthoredNote(scope,member.getString("id"),op,3,member.getJSONObject("envelope"),master,identity)
        assertEquals(edit,opened.edit)
        assertEquals("edited",opened.note.content.text)
        assertThrows(Exception::class.java) {
            EnrollmentCrypto.openAuthoredNote(scope,member.getString("id"),op,2,member.getJSONObject("envelope"),master,identity)
        }
    }
    @Test fun externalNoteUsesAuthenticatedCiphertextAndLogicalIdentity() {
        fun uuid() = java.util.UUID.randomUUID().toString()
        val scope = EnrollmentScope("fixture",uuid(),uuid(),null)
        val master = ByteArray(32) { it.toByte() }
        val identity = ByteArray(32) { (it+32).toByte() }
        val operation = uuid()
        val objectId = uuid()
        val body = "é".repeat(4*1024*1024)
        val note = Note(content=NoteContent(text=body))
        lateinit var bytes: ByteArray
        val member = EnrollmentCrypto.newNoteMember(scope,note,uuid(),operation,master,identity,storePayload={
            bytes=it; objectId
        })
        val box=member.getJSONObject("envelope")
        assertFalse(box.has("ciphertext"))
        assertEquals(objectId,member.getJSONArray("objects").getString(0))
        assertEquals(bytes.size.toString(),box.getString("ciphertextSize"))
        val wire=member.getString("id")
        fun read(op:String) = EnrollmentCrypto.openAuthoredNote(scope,wire,op,0,box,master,identity,readPayload={ bytes })
        assertTrue(read(operation).note.content.text==body)
        assertThrows(Exception::class.java) { read(uuid()) }
        System.getenv("COMFER_EXTERNAL_NOTE_VECTOR")?.let { path ->
            File(path,"ciphertext").writeBytes(bytes)
            File(path,"envelope.json").writeText(JSONObject().put("account",scope.account).put("generation",scope.generation)
                .put("operation",operation).put("wire",wire).put("envelope",box).toString())
        }
        bytes[0]=(bytes[0].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) { read(operation) }
    }

    @Test fun freezesPlainNotesAndRejectsUnsupportedContent() {
        val scope = EnrollmentScope("fixture", "00000000-0000-4000-8000-000000000001",
            "00000000-0000-4000-8000-000000000002", null)
        val op = "00000000-0000-4000-8000-000000000003"
        val mutation = "00000000-0000-4000-8000-000000000005"
        val note = Note(id = "00000000-0000-4000-8000-000000000004",
            content = NoteContent(title = "買い物", text = "milk 🥛"), createdAt = 1000)
        // Public synthetic keys shared with Flutter's contract test.
        fun freeze(n: Note) = EnrollmentCrypto.newNoteMember(scope, n, mutation, op,
            ByteArray(32) { it.toByte() }, ByteArray(32) { (32 + it).toByte() })
        val first = freeze(note)
        val decoded = EnrollmentCrypto.openPlainNote(scope, first.getString("id"), op, 0,
            first.getJSONObject("envelope"), ByteArray(32) { it.toByte() }, ByteArray(32) { (32 + it).toByte() })
        assertEquals(note, decoded)
        assertThrows(Exception::class.java) {
            EnrollmentCrypto.openPlainNote(scope, first.getString("id"), op, 1,
                first.getJSONObject("envelope"), ByteArray(32) { it.toByte() }, ByteArray(32) { (32 + it).toByte() })
        }
        val second = freeze(note)
        assertEquals(first.getString("id"), second.getString("id"))
        assertNotEquals(note.id, first.getString("id"))
        assertNotEquals(first.getJSONObject("envelope").getString("ciphertext"),
            second.getJSONObject("envelope").getString("ciphertext"))
        // A caller that has already opened a protected source sends ordinary note content.
        // The recipient applies its own local viewing policy.
        val fromProtected = freeze(note.copy(protected = true))
        assertEquals(note, EnrollmentCrypto.openPlainNote(scope, fromProtected.getString("id"), op, 0,
            fromProtected.getJSONObject("envelope"), ByteArray(32) { it.toByte() }, ByteArray(32) { (32 + it).toByte() }))
        assertThrows(IllegalArgumentException::class.java) { freeze(note.copy(content = NoteContent(checklist = true))) }
        System.getenv("COMFER_SYNTHETIC_NOTE_VECTOR")?.let { path ->
            val member = JSONObject().put("action", "put").put("kind", "note").put("id", first.getString("id"))
                .put("revision", "1").put("envelope", first.getJSONObject("envelope"))
            File(path).writeText(JSONObject().put("operationId", op)
                .put("members", JSONArray().put(member)).toString(2) + "\n")
        }
    }
}

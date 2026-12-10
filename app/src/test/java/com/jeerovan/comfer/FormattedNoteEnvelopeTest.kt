package com.jeerovan.comfer

import com.jeerovan.comfer.notes.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class FormattedNoteEnvelopeTest {
    @Test fun keepsUtf16FormattingAcrossExternalEncryptionAndTheBin() {
        fun uuid() = UUID.randomUUID().toString()
        val master = ByteArray(32) { it.toByte() }
        val identity = ByteArray(32) { (it + 32).toByte() }
        val scope = EnrollmentScope("fixture",uuid(),uuid(),null)
        val body = "📝" + "é".repeat(200000)
        val marks = listOf(NoteMark(0,5,"paragraph","heading"), NoteMark(6,8,"color","blue"),
            NoteMark(16380,16400,"bold"))
        val note = Note(content = NoteContent(title="Title",text=body,marks=marks),createdAt=1000)
        for (n in listOf(note, note.copy(deletedAt=2000))) {
            val operation=uuid()
            lateinit var bytes: ByteArray
            val member=EnrollmentCrypto.newNoteMember(scope,n,uuid(),operation,master,identity,storePayload={
                bytes=it; uuid()
            })
            val box=member.getJSONObject("envelope")
            assertEquals(if(n.deletedAt==null) 7 else 8, box.getInt("schemaVersion"))
            val wire=member.getString("id")
            val opened=EnrollmentCrypto.openAuthoredNote(scope,wire,operation,0,box,master,identity,readPayload={bytes})
            assertEquals(n,opened.note)
            if (n.deletedAt==null) System.getenv("COMFER_FORMAT_NOTE_VECTOR")?.let {
                File(it,"formatted.bin").writeBytes(bytes)
                File(it,"formatted.json").writeText(JSONObject().put("account",scope.account)
                    .put("generation",scope.generation).put("operation",operation)
                    .put("wire",wire).put("envelope",box).toString())
            }
        }
    }
    @Test fun opensTheFormattedEditReturnedByFlutter() {
        val dir = System.getenv("COMFER_FORMAT_NOTE_VECTOR")
        org.junit.Assume.assumeTrue(dir != null && File(dir,"returned.json").isFile)
        val header = JSONObject(File(dir,"returned.json").readText())
        val scope = EnrollmentScope("fixture",header.getString("account"),header.getString("generation"),null)
        val note = EnrollmentCrypto.openAuthoredNote(scope,header.getString("wire"),header.getString("operation"),1,
            header.getJSONObject("envelope"),ByteArray(32) { it.toByte() },ByteArray(32) { (it+32).toByte() },
            readPayload={ File(dir,"returned.bin").readBytes() })
        assertEquals("📝"+"é".repeat(200000)+"!",note.note.content.text)
        assertEquals(listOf(NoteMark(0,5,"paragraph","heading"),NoteMark(6,8,"color","blue"),
            NoteMark(16380,16400,"bold")),note.note.content.marks)
        assertEquals(2000000L,note.edit.utcMicros)
    }

}

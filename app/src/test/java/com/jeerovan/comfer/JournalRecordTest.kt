package com.jeerovan.comfer

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class JournalRecordTest {
    @Test fun externalTextRetainsItsDayAndEightMiBOfUnicode() {
        val scope = EnrollmentScope("test", "fixture", "generation", null)
        val id = "ebdbadb1-0c90-4893-9cb9-371d3e57490f"
        val objectId = "641a717e-d613-4402-ba84-e63d21ef895a"
        val key = ByteArray(32) { it.toByte() }
        val full = "é".repeat(4 * 1024 * 1024)
        val document = JSONObject().put("id", id).put("version",1).put("day",20513)
            .put("createdUtcMillis",7).put("text", full)
            .put("edit", JSONObject().put("id",id).put("utcMicros",7000))
        lateinit var ciphertext: ByteArray
        val local = EnrollmentCrypto.journalTextMember(scope, document, id, 0, key, key) {
            ciphertext = it
            objectId
        }
        val folder = System.getenv("COMFER_LARGE_JOURNAL_VECTOR_DIR")?.let { java.io.File(it) }
        val input = folder?.let { JSONObject(java.io.File(it, "flutter.json").readText()) } ?: local
        val bytes = folder?.let { java.io.File(it, "flutter.bin").readBytes() } ?: ciphertext
        val opened = EnrollmentCrypto.openJournalText(scope, input, id, 0, key, key) { bytes }
        check(opened.getString("text") == full)
        assertEquals(20513, opened.getInt("day"))
        assertEquals(7L, opened.getLong("createdUtcMillis"))
        assertThrows(Exception::class.java) {
            EnrollmentCrypto.openJournalText(scope, input, id, 0, key, key) { bytes.copyOf(bytes.size-1) }
        }
        opened.put("text",full+"x")
        assertThrows(IllegalArgumentException::class.java) {
            EnrollmentCrypto.journalTextMember(scope, opened, id, 1, key, key) { error("Oversized entry reached transfer") }
        }
        if (folder != null) {
            val replyOp = "f91b4a35-4bbb-424a-8417-30fc6199b516"
            opened.put("text","Ω".repeat(4 * 1024 * 1024))
                .put("edit",JSONObject().put("id",replyOp).put("utcMicros",8000))
            val reply = EnrollmentCrypto.journalTextMember(scope, opened, replyOp, 1, key, key) {
                java.io.File(folder,"android.bin").writeBytes(it)
                "7a0c4017-939d-4db1-afdb-6b3a5f2ae2ac"
            }
            java.io.File(folder,"android.json").writeText(reply.toString())
        }
    }

    @Test fun flutterEntryKeepsItsUtcInstantAndAssignedDay() {
        val fixture = requireNotNull(javaClass.getResource("/flutter-journal-text-v1.json"))
            .openStream().bufferedReader().use { JSONObject(it.readText()) }
        val master = ByteArray(32) { it.toByte() }
        val identity = ByteArray(32) { (31-it).toByte() }
        val scope = EnrollmentScope("fixture", "synthetic-account", "qa", null)
        val op = fixture.getString("operation")
        val member = fixture.getJSONObject("member")
        val photoMember = JSONObject(member.toString()).put("objects",
            org.json.JSONArray().put("641a717e-d613-4402-ba84-e63d21ef895a"))
        assertThrows(IllegalArgumentException::class.java) {
            EnrollmentCrypto.openJournalText(scope, photoMember, op, 0, master, identity)
        }
        val doc = EnrollmentCrypto.openJournalText(scope, member, op, 0, master, identity)
        assertEquals("Offline edit", doc.getString("text"))
        assertEquals(20513, doc.getInt("day"))
        assertEquals(Instant.parse("2026-03-01T00:15:00Z").toEpochMilli(), doc.getLong("createdUtcMillis"))
        val edit = doc.getJSONObject("edit")
        assertEquals(op, edit.getString("id"))
        assertEquals(Instant.parse("2026-03-03T23:06:14Z").epochSecond * 1_000_000 + 188712,
            edit.getLong("utcMicros"))
        val replyOp = "a546e779-c212-46c1-bb35-1d63e427ae52"
        val replyEdit = JSONObject().put("id", replyOp).put("utcMicros", 1772661600000001L)
        val reply = JSONObject(doc.toString()).put("text", "Edited on Android")
            .put("sourceZone", "Asia/Kolkata").put("edit", replyEdit)
        val packet = EnrollmentCrypto.journalTextMember(scope, reply, replyOp, 1, master, identity)
        assertEquals("Asia/Kolkata", EnrollmentCrypto.openJournalText(scope, packet, replyOp, 1, master, identity).getString("sourceZone"))
        System.getenv("COMFER_SYNTHETIC_JOURNAL_VECTOR")?.let { path ->
            java.io.File(path).writeText(JSONObject().put("operation", replyOp).put("member", packet).toString())
        }
        assertThrows(Exception::class.java) {
            EnrollmentCrypto.openJournalText(scope, member, op, 1, master, identity)
        }
    }
}

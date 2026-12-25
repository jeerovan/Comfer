package com.jeerovan.comfer.journals

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.withTransaction
import com.jeerovan.comfer.EnrollmentCrypto
import com.jeerovan.comfer.EnrollmentScope
import com.jeerovan.comfer.LauncherNotePayloads
import org.json.JSONObject
import java.util.UUID

/** Replacing a confirmed change also replaces its unsent copy. Already-sent packets
 * retain their separate immutable operation IDs until the server acknowledges them. */
@Entity(tableName = "journal_upload_parts", primaryKeys = ["entryId", "kind", "part"],
    foreignKeys = [ForeignKey(entity = JournalLocalChange::class, parentColumns = ["entryId"],
        childColumns = ["entryId"], onDelete = ForeignKey.CASCADE)])
data class JournalUploadPart(val entryId: String, val kind: String, val part: Int,
    val scope: String, val mutation: String, val bytes: ByteArray)

internal class PreparedJournal(val header: JSONObject, val text: ByteArray?, val photo: ByteArray?) {
    companion object {
        private const val CHUNK = 192 * 1024

        suspend fun save(db: JournalDatabase, slot: String, scope: EnrollmentScope, source: JournalCloudRevision,
                         base: Long, master: ByteArray, identity: ByteArray) {
            val change = requireNotNull(source.localChange)
            val operation = change.mutationId
            val header = JSONObject().put("operation", operation).put("mutation", operation)
                .put("localRevision", change.revision)
            var text: ByteArray? = null
            var photo: ByteArray? = null
            val member = EnrollmentCrypto.journalMember(scope, source, operation, operation, base, master, identity,
                preparePhoto = { name ->
                    val image = JournalMedia(requireNotNull(db.storageContext)).read(name)
                    val box = try { EnrollmentCrypto.sealJournalPhoto(scope, image, master) } finally { image.fill(0) }
                    val d = box.getJSONObject("descriptor")
                    photo = EnrollmentCrypto.decode(box.getString("bytes"), d.getInt("size"))
                    header.put("photo", JSONObject().put("payloadObject", d.getString("objectId"))
                        .put("ciphertextSize", d.getInt("size").toString()).put("ciphertextSha256", d.getString("sha256")))
                    d
                }, storePayload = { bytes -> text = bytes; UUID.randomUUID().toString() })
            header.put("member", member)
            suspend fun parts(kind: String, bytes: ByteArray) {
                for (start in bytes.indices step CHUNK) {
                    db.rawDao().putUploadPart(JournalUploadPart(change.entryId, kind, start / CHUNK, slot, operation,
                        bytes.copyOfRange(start, minOf(start + CHUNK, bytes.size))))
                }
            }
            // Called in the authored change transaction. Only ciphertext and public transfer metadata go to disk.
            parts("header", header.toString().toByteArray())
            text?.let { parts("text", it) }
            photo?.let { parts("photo", it) }
        }

        suspend fun read(db: JournalDatabase, slot: String, id: String): PreparedJournal? = db.withTransaction {
            val change = db.rawDao().localChange(id) ?: return@withTransaction null
            suspend fun bytes(kind: String): ByteArray? {
                val parts = db.rawDao().uploadParts(slot, id, change.mutationId, kind)
                if (parts.isEmpty()) return null
                val result = ByteArray(parts.sumOf { it.size })
                var offset = 0
                for (part in parts) { part.copyInto(result, offset); offset += part.size }
                return result
            }
            val header = bytes("header") ?: return@withTransaction null
            val record = JSONObject(String(header, Charsets.UTF_8))
            check(record.getLong("localRevision") == change.revision && record.getString("mutation") == change.mutationId)
            PreparedJournal(record, bytes("text"), bytes("photo"))
        }
    }

    fun stage(scope: EnrollmentScope, id: String, base: Long, master: ByteArray, identity: ByteArray,
              texts: LauncherNotePayloads, photos: LauncherNotePayloads): JSONObject {
        val c = EnrollmentCrypto
        val member = header.getJSONObject("member")
        val priorBase = member.getLong("baseRevision")
        check(member.getString("id") == c.taskIdentity(identity, "journal", id))
        val envelope = member.getJSONObject("envelope")
        fun stageObject(bytes: ByteArray?, descriptor: JSONObject?, transfer: LauncherNotePayloads) {
            if (descriptor == null) { check(bytes == null); return }
            requireNotNull(bytes)
            check(bytes.size == descriptor.getInt("ciphertextSize") && c.hex(bytes) == descriptor.getString("ciphertextSha256"))
            transfer.stageObject(bytes, descriptor.getString("payloadObject"))
        }
        stageObject(photo, header.optJSONObject("photo"), photos)
        if (priorBase == base) {
            stageObject(text, envelope.takeIf { it.has("payloadObject") }, texts)
        } else {
            // An earlier in-flight edit advanced this item's cloud revision after this Save.
            val opened = c.openJournalRevision(scope, member, header.getString("operation"), priorBase, master,
                identity, photo = photo, readPayload = { requireNotNull(text) })
            try {
                val op = UUID.randomUUID().toString()
                header.put("member", c.encodeJournal(scope, opened.document, op, base, master, identity, texts::stage))
                header.put("operation", op)
            } finally { opened.photo?.fill(0) }
        }
        return header
    }
}

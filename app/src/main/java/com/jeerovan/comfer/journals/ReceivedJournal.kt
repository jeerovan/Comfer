package com.jeerovan.comfer.journals

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import org.json.JSONObject

/** The receive cursor commits with these rows. A queued sequence has not yet
 * been applied to the local protected view. No viewing key is stored here. */
@Entity(tableName = "journal_inbox", indices = [Index(value = ["scope","wireId","revision"], unique = true)])
data class JournalDelivery(@PrimaryKey(autoGenerate = true) val sequence: Long = 0,
    val scope: String, val wireId: String, val revision: Long, val operation: String, val member: String)

@Entity(tableName = "journal_inbox_parts", primaryKeys = ["sequence","kind","part"],
    foreignKeys = [ForeignKey(entity = JournalDelivery::class, parentColumns = ["sequence"],
        childColumns = ["sequence"], onDelete = ForeignKey.CASCADE)])
data class JournalDeliveryPart(val sequence: Long, val kind: String, val part: Int, val bytes: ByteArray)

internal suspend fun JournalRowQueries.queueDelivery(slot: String, member: JSONObject, operation: String,
                                                      text: ByteArray?, photo: ByteArray?) {
    val wire = member.getString("id")
    val revision = member.getLong("revision")
    val existing = deliveryOperation(slot, wire, revision)
    if (existing != null) {
        check(existing == operation)
        return
    }
    val sequence = insertDelivery(JournalDelivery(scope = slot, wireId = wire, revision = revision,
        operation = operation, member = member.toString()))
    suspend fun write(kind: String, bytes: ByteArray?) {
        if (bytes == null) return
        val chunk = 192 * 1024
        for (start in bytes.indices step chunk)
            insertDeliveryPart(JournalDeliveryPart(sequence, kind, start / chunk, bytes.copyOfRange(start, minOf(start + chunk, bytes.size))))
    }
    write("text", text)
    write("photo", photo)
}

internal suspend fun JournalRowQueries.deliveryBytes(sequence: Long, kind: String): ByteArray? {
    val parts = deliveryParts(sequence, kind)
    if (parts.isEmpty()) return null
    val bytes = ByteArray(parts.sumOf { it.size })
    var offset = 0
    for (part in parts) { part.copyInto(bytes, offset); offset += part.size }
    return bytes
}

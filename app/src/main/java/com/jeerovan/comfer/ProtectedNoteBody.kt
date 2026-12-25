package com.jeerovan.comfer

import android.content.Context
import android.util.AtomicFile
import androidx.room.withTransaction
import com.jeerovan.comfer.notes.PublishedUpload
import java.io.File
import java.util.UUID
import com.jeerovan.comfer.notes.NoteDiscovery
import com.jeerovan.comfer.notes.NoteDiscoveryPhoto
import com.jeerovan.comfer.notes.NotesStore
import com.jeerovan.comfer.notes.NotesSession
import com.jeerovan.comfer.notes.NoteImage
import com.jeerovan.comfer.notes.canonicalNoteId
import org.json.JSONObject

/**
 * An ordinary download cache retains only the last object. A locked device
 * instead needs every body until the next viewing unlock. Keep bounded rows
 * in the existing Room inbox so replacement, loss and deletion cascade with
 * the exact discovery. The reserved keys cannot collide with a photo UUID.
 */
internal class ProtectedNoteBody(private val row: NoteDiscovery, box: JSONObject) {
    private val id = box.getString("payloadObject")
    private val size = box.getString("ciphertextSize").toInt()
    private val digest = box.getString("ciphertextSha256")
    private val chunk = 256 * 1024

    init {
        require(canonicalNoteId(id) && size in 16..64*1024*1024)
        require(digest.matches(Regex("[0-9a-f]{64}")))
    }

    private fun key(offset: Int) = "body:$id:$offset"

    suspend fun save(store: NotesStore, bytes: ByteArray) {
        require(bytes.size == size && EnrollmentCrypto.hex(bytes) == digest)
        store.db.withTransaction {
            check(store.dao.discovery(row.scope, row.wireId) == row)
            for (offset in 0 until size step chunk) {
                val part = bytes.copyOfRange(offset, minOf(size, offset + chunk))
                store.dao.putDiscoveryPhoto(NoteDiscoveryPhoto(
                    row.scope, row.wireId, key(offset), row.revision, part
                ))
            }
        }
    }

    suspend fun load(store: NotesStore): ByteArray? = store.db.withTransaction {
        if (store.dao.discovery(row.scope, row.wireId) != row) return@withTransaction null
        var bytes: ByteArray? = null
        for (offset in 0 until size step chunk) {
            val part = store.dao.discoveryPhoto(row.scope, row.wireId, row.revision, key(offset))
                ?: return@withTransaction null
            if (part.size != minOf(chunk, size - offset)) return@withTransaction null
            if (bytes == null) bytes = ByteArray(size)
            part.copyInto(bytes, offset)
        }
        bytes?.takeIf { EnrollmentCrypto.hex(it) == digest }
    }
}


/** Network reads run outside the session guard. Recheck the enrollment before every write. */
internal fun stageProtectedDiscovery(
    notes: NotesStore, row: NoteDiscovery, linkedId: String?, withPins: Boolean,
    verified: (suspend () -> Unit) -> Unit, readPayload: (JSONObject) -> ByteArray,
    readPhoto: (String) -> ByteArray
) {
    val member = JSONObject(row.member)
    val envelope = member.optJSONObject("envelope")
    val photos = discoveryPhotoReferences(member)
    val external = envelope?.has("payloadObject") == true
    if (external && withPins) requireNotNull(photos)
    var stored: NoteDiscovery? = null
    var cached = emptyList<String>()
    var missing: ProtectedNoteBody? = null
    verified {
        if (linkedId != null && (photos == null ||
            (notes.dao.syncHead(row.scope,linkedId)?.cloudRevision ?: 0) >= row.revision)) return@verified
        notes.receiveDiscovery(row)
        // Bootstrap includes operationId on the member. Feed carries it on the group.
        // Retain the exact stored row for subsequent compare-and-write checks.
        val current = notes.dao.discovery(row.scope,row.wireId) ?: return@verified
        if (current.revision != row.revision) return@verified
        check(current.operation == row.operation)
        stored = current
        cached = notes.dao.discoveryPhotoIds(row.scope,row.wireId,row.revision)
        if (external && photos != null) {
            val body = ProtectedNoteBody(current,requireNotNull(envelope))
            if (body.load(notes) == null) missing = body
        }
    }
    val current = stored ?: return
    missing?.let { body ->
        val bytes = readPayload(requireNotNull(envelope))
        try { verified { body.save(notes,bytes) } }
        finally { bytes.fill(0) }
    }
    for (id in photos.orEmpty() - cached.toSet()) {
        val bytes = readPhoto(id)
        try { verified { notes.saveDiscoveryPhoto(current,id,bytes) } }
        finally { bytes.fill(0) }
    }
}

/** Called inside the saved-delivery guard. Never fetch from the network on viewing unlock. */
internal fun applyProtectedDiscovery(
    notes: NotesStore, row: NoteDiscovery, scope: EnrollmentScope, master: ByteArray,
    identity: ByteArray, readPhoto: (JSONObject, ByteArray) -> NoteImage
) {
    val member = JSONObject(row.member)
    val envelope=member.getJSONObject("envelope")
    val refs=discoveryPhotoReferences(member)
    val inlineText=isInlineProtectedText(member)
    val staged=kotlinx.coroutines.runBlocking { notes.dao.discoveryPhotoIds(row.scope,row.wireId,row.revision) }.toSet()
    if(inlineText || (refs!=null && refs==staged)) {
        if(kotlinx.coroutines.runBlocking { notes.dao.state()?.moduleLocked }==true) NotesSession.requireUnlocked()
        val body=if(envelope.has("payloadObject")) {
            kotlinx.coroutines.runBlocking { ProtectedNoteBody(row,envelope).load(notes) }
                ?: return
        } else null
        val opened=mutableSetOf<String>()
        val peer=EnrollmentCrypto.openAuthoredNote(scope,row.wireId,row.operation,row.revision-1,envelope,master,identity,{ descriptor ->
            val id=descriptor.getString("objectId")
            require(refs!=null && id in refs && opened.add(id))
            val bytes=kotlinx.coroutines.runBlocking { requireNotNull(notes.dao.discoveryPhoto(row.scope,row.wireId,row.revision,id)) }
            readPhoto(descriptor,bytes)
        },readPayload={ requireNotNull(body) })
        check(refs==null || refs==opened)
        kotlinx.coroutines.runBlocking { notes.applyDiscovery(row,peer.note,peer.edit) }
    }
}

/** Only the signed object pins and ciphertext are needed while Notes is locked. */
private fun discoveryPhotoReferences(member:JSONObject):Set<String>? {
    val box=member.optJSONObject("envelope") ?: return null
    val schema=box.optInt("schemaVersion")
    val hasPhotos=schema in setOf(3,4,5,6,9,10,13,14)
    if(!hasPhotos && !box.has("payloadObject")) return null
    val pins=member.optJSONArray("objects") ?: return null
    val ids=(0 until pins.length()).map { pins.getString(it).also { id -> require(canonicalNoteId(id)) } }.toMutableSet()
    require(ids.isNotEmpty() && ids.size==pins.length())
    if(box.has("payloadObject")) require(ids.remove(box.getString("payloadObject")))
    require(hasPhotos==ids.isNotEmpty())
    return ids
}

/** Only account ciphertext is staged. No session refresh or network IO inside Room. */
internal class ProtectedNoteOutbox(private val context: Context, private val slot: String) {
    private fun file(id: String): File {
        require(canonicalNoteId(id))
        return File(context.noBackupFilesDir, "$slot.note.payload.$id.out")
    }

    fun read(box: JSONObject): ByteArray {
        val source = file(box.getString("payloadObject"))
        require(source.length() in 16L..64L*1024*1024 && source.length() == box.getString("ciphertextSize").toLong())
        return source.readBytes()
    }

    private fun ids(packet: PublishedUpload?): Set<String> =
        listOfNotNull(packet?.body, packet?.following?.body).mapNotNull { body ->
            JSONObject(body).getJSONArray("members").getJSONObject(0).optJSONObject("envelope")
                ?.takeIf { it.has("payloadObject") }?.getString("payloadObject")
        }.toSet()

    // A later autosave can replace the unsent successor. Keep the frozen predecessor
    // until receipt, and discard superseded files only after Room has committed.
    suspend fun <T> change(notes: NotesStore, id: String, update: suspend ((ByteArray) -> String) -> T): T {
        val obsolete = mutableSetOf<String>()
        val result = notes.db.withTransaction {
            obsolete += ids(notes.preparedProtectedNote(slot,id))
            val value = update { bytes ->
                val key = UUID.randomUUID().toString()
                writeStagedPayload(file(key), bytes)
                obsolete.add(key)
                key
            }
            obsolete -= ids(notes.preparedProtectedNote(slot,id))
            value
        }
        for (key in obsolete) AtomicFile(file(key)).delete()
        return result
    }
}

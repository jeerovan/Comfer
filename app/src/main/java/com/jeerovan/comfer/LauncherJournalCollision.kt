package com.jeerovan.comfer

import android.content.Context
import com.jeerovan.comfer.journals.JournalStore
import com.jeerovan.comfer.journals.materializeCollision
import com.jeerovan.comfer.notes.canonicalNoteId
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The original and alternate packets are scoped Keystore records. Commit the alternate
 * packet and its routing information before sending it so retry can use the same operation. */
internal class LauncherJournalCollision(private val context: Context, private val slot: String) {
    private fun creation(id: String): BillingSessionFile {
        require(canonicalNoteId(id))
        return BillingSessionFile(context, "$slot.note.journal-create.$id", slot)
    }

    suspend fun project(store: JournalStore, receivedId: String, operation: String, revision: Long) {
        val record = creation(receivedId).read() ?: return
        val parent = record.optString("collisionParent")
        val child = record.optString("collisionCopy")
        if (parent.isEmpty() && child.isEmpty()) return
        val target = child.ifEmpty { receivedId }
        val source = parent.ifEmpty { receivedId }
        // A later remote edit can arrive after this device has materialized both rows
        // and compacted the alternate receipt.
        if (store.db.rawDao().creationOwner(source) != slot) return
        val copy = if (target == receivedId) record else requireNotNull(creation(target).read())
        check(copy.getString("collisionParent") == source)
        val receivedOwnCreation = receivedId == target && revision == 1L && operation == copy.getString("operation")
        if (receivedId == target) check(copy.optBoolean("acknowledged") || receivedOwnCreation)
        store.materializeCollision(slot, source, target, copy.getLong("localRevision"),
            receivedOwnCreation || copy.optBoolean("acknowledged"))
    }

    fun publish(id: String, original: JSONObject, scope: EnrollmentScope, master: ByteArray,
                identity: ByteArray, texts: LauncherNotePayloads, photos: LauncherNotePayloads,
                guard: () -> Unit, request: (String, JSONObject) -> JSONObject): Boolean {
        val c = EnrollmentCrypto
        val member = original.getJSONObject("member")
        fun open(packet: JSONObject, operation: String, base: Long) =
            c.openJournalRevision(scope, packet, operation, base, master, identity,
                readPayload = texts::read, readPhoto = { descriptor ->
                    photos.read(JSONObject().put("payloadObject", descriptor.getString("objectId"))
                        .put("ciphertextSize", descriptor.getInt("size").toString())
                        .put("ciphertextSha256", descriptor.getString("sha256")))
                })
        var target = original.optString("collisionCopy")
        if (target.isEmpty()) {
            val wire = c.taskIdentity(identity, "journal", id)
            val state = request("sync/state", JSONObject().put("journalSchemaVersion", 3)
                .put("identities", JSONArray().put(JSONObject().put("kind", "journal").put("id", wire))))
            check(state.getString("generation") == scope.generation)
            val heads = state.getJSONArray("entities")
            check(heads.length() == 1)
            val head = heads.getJSONObject(0)
            check(head.getString("id") == wire && head.getLong("revision") > 0)
            if (head.getString("action") != "put") return false
            val local = open(member, original.getString("operation"), 0)
            try {
                val remote = open(head, head.getString("operationId"), head.getLong("revision") - 1)
                try {
                    if (sameJournal(local, remote)) return true
                } finally { remote.photo?.fill(0) }
                target = UUID.randomUUID().toString()
                val operation = UUID.randomUUID().toString()
                // The photo already belongs to this account and generation. Its authenticated
                // descriptor can be reused when the document is sealed for the new identity.
                val copy = JSONObject().put("collisionParent", id).put("operation", operation)
                    .put("mutation", original.getString("mutation"))
                    .put("localRevision", original.getLong("localRevision"))
                original.optJSONObject("photo")?.let { copy.put("photo", it) }
                synchronized(InstallationLossWatch) {
                    guard()
                    copy.put("member", c.encodeJournal(scope, local.document.put("id", target),
                        operation, 0, master, identity, texts::stage))
                    creation(target).write(copy)
                    creation(id).write(original.put("collisionCopy", target))
                }
            } finally { local.photo?.fill(0) }
        }
        val file = creation(target)
        val copy = requireNotNull(file.read())
        check(copy.getString("collisionParent") == id)
        if (copy.optBoolean("acknowledged")) return true
        val packet = copy.getJSONObject("member")
        val operation = copy.getString("operation")
        val wire = c.taskIdentity(identity, "journal", target)
        check(packet.getString("id") == wire)
        copy.optJSONObject("photo")?.let(photos::upload)
        val envelope = packet.getJSONObject("envelope")
        if (envelope.has("payloadObject")) texts.upload(envelope)
        val result = request("sync/operations", JSONObject().put("journalSchemaVersion", 2)
            .put("operationId", operation).put("members", JSONArray().put(packet)))
        val heads = result.getJSONArray("members")
        check(result.getString("operationId") == operation && heads.length() == 1 &&
            heads.getJSONObject(0).getString("id") == wire && heads.getJSONObject(0).getLong("revision") == 1L)
        synchronized(InstallationLossWatch) {
            guard()
            file.write(copy.put("acknowledged", true))
            texts.acknowledged(envelope, false)
            texts.acknowledged(member.getJSONObject("envelope"), false)
            copy.optJSONObject("photo")?.let { photos.acknowledged(it, false) }
        }
        return true
    }

    private fun sameJournal(a: EnrollmentCrypto.OpenedJournal, b: EnrollmentCrypto.OpenedJournal): Boolean {
        val local = a.document
        val remote = b.document
        val l = local.getJSONObject("edit")
        val r = remote.getJSONObject("edit")
        val sameEdit = if (l.has("utcMicros")) r.has("utcMicros") &&
            l.getLong("utcMicros") == r.getLong("utcMicros") && l.getString("id") == r.getString("id")
        else r.has("historicalSavedAtMillis") && l.getLong("historicalSavedAtMillis") == r.getLong("historicalSavedAtMillis")
        return sameEdit && local.getString("id") == remote.getString("id") &&
            local.getString("text") == remote.getString("text") && local.getLong("day") == remote.getLong("day") &&
            local.optString("sourceZone", "UTC") == remote.optString("sourceZone", "UTC") &&
            local.getLong("createdUtcMillis") == remote.getLong("createdUtcMillis") &&
            local.opt("deletedAt") == remote.opt("deletedAt") && a.photo.contentEquals(b.photo)
    }
}

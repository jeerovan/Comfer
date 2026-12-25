package com.jeerovan.comfer.journals

import com.jeerovan.comfer.notes.NoteEdit
import com.jeerovan.comfer.notes.isLaterThan
import org.json.JSONObject

/** Apply inside the transaction which checkpoints the received page. */
internal suspend fun JournalStore.receivePut(
    scope: String,
    revision: Long,
    document: JSONObject,
    photo: ByteArray? = null,
    importPhoto: suspend () -> String?,
) {
    val id = document.getString("id")
    val rows = db.rawDao()
    val links = rows.links(id)
    val link = links.singleOrNull { it.scope == scope }
    require(revision > 0)
    if (link != null && revision <= link.cloudRevision) return
    var local = dao.entry(id)
    check(links.all { it.scope == scope }) { "Journal belongs to another enrollment" }
    check(local?.needsReview == null) { "Confirm recovered Journal before applying cloud edits" }
    if (local != null && link == null) {
        val original = local
        check(rows.creationOwner(id)?.let { it == scope } != false) { "Journal belongs to another enrollment" }
        check(rows.pendingPurge(scope, id) == null && rows.draftEntryId("composer") != id &&
            retainedEditDraft(original) == null) { "Finish the local Journal draft first" }
        val change = rows.localChange(id)
        check(change == null || change.revision == original.revision) { "Journal source changed" }
        val source = JournalCloudRevision(original, change)
        // Another device can create the same ID after our bootstrap. Reconcile the
        // live source in this checkpoint before retiring its superseded upload.
        val pending = rows.mergeCapture(scope, id)
        if (pending?.originalId == id) {
            rows.finishMerge(scope, id)
            dao.removeDraft("merge:$id")
        }
        if (matchesJournal(source, document, photo)) {
            rows.link(JournalSyncLink(scope, id, revision, original.revision))
            return
        }
        preserveCollision(scope, source)
        local = null
    }
    val remoteEdit = document.getJSONObject("edit")
    val timed = remoteEdit.has("utcMicros")
    val modified = if (timed) remoteEdit.getLong("utcMicros") / 1000 else remoteEdit.getLong("historicalSavedAtMillis")
    val pendingPurge = rows.pendingPurge(scope, id)
    if (pendingPurge != null) {
        check(local == null)
        if (revision <= pendingPurge.cloudRevision) return
        if (!timed || !NoteEdit(remoteEdit.getLong("utcMicros"), remoteEdit.getString("id"))
                .isLaterThan(NoteEdit(pendingPurge.utcMicros, pendingPurge.mutation))) {
            rows.rebasePurge(scope, id, pendingPurge.mutation, revision)
            return
        }
        rows.acknowledgePurge(scope, id, pendingPurge.mutation)
    }
    if (local != null && local.revision != link!!.localRevision) {
        val change = rows.localChange(id)
        check(change != null && change.revision == local.revision) { "Resolve the historical Journal before overwriting it" }
        val localTime = NoteEdit(Math.multiplyExact(change.editedAtMillis, 1000L), change.mutationId)
        val remoteTime = if (timed) NoteEdit(remoteEdit.getLong("utcMicros"), remoteEdit.getString("id")) else null
        if (remoteTime == null || localTime == remoteTime || localTime.isLaterThan(remoteTime)) {
            val baseline = if (localTime == remoteTime) local.revision else -1L
            rows.link(JournalSyncLink(scope, id, revision, baseline))
            return
        }
    }
    check((local == null || retainedEditDraft(local) == null) && rows.draftEntryId("composer") != id) { "Finish the local Journal draft first" }
    val next = (local?.revision ?: -1L) + 1
    val entry = JournalEntry(id, document.getLong("day"), document.optString("sourceZone", "UTC"),
        document.getLong("createdUtcMillis"), modified, document.getString("text"), importPhoto(), next,
        if (document.has("deletedAt")) document.getLong("deletedAt") else null)
    if (local == null) dao.insert(entry) else dao.update(entry)
    rows.link(JournalSyncLink(scope, id, revision, next))
}

internal suspend fun JournalStore.receiveDeletion(scope: String, revision: Long, marker: JSONObject) {
    val id = marker.getString("id")
    val rows = db.rawDao()
    val local = dao.entry(id)
    check(rows.draftEntryId("composer") != id) { "Finish local Journal capture before applying deletion" }
    if (local != null) {
        val link = rows.links(id).singleOrNull { it.scope == scope }
        check(link != null) { "Resolve independent Journal before applying deletion" }
        if (link.cloudRevision >= revision) return
        check(local.needsReview == null)
        val change = if (local.revision != link.localRevision) {
            requireNotNull(rows.localChange(id)).also { check(it.revision == local.revision) }
        } else null
        val edit = marker.getJSONObject("edit")
        check(!db.editing(id)) { "Finish the local Journal edit before applying deletion" }
        val draft = retainedEditDraft(local)
        if (change != null && NoteEdit.fromSavedTime(change.editedAtMillis, change.mutationId)
                .isLaterThan(NoteEdit(edit.getLong("utcMicros"), edit.getString("id")))) {
            val target = marker.getString("replacementId")
            check(dao.entry(target) == null && rows.pendingPurge(scope, target) == null)
            dao.insert(local.copy(id = target, revision = 1, deletedAt = null))
            rows.recordChange(change.copy(entryId = target, revision = 1))
            rows.link(JournalSyncLink(scope, target, 0, -1))
            if (draft != null) {
                dao.putDraft(draft.copy(key = "edit:$target", entryId = target, baseRevision = 1))
                dao.removeDraft("edit:$id")
            }
        } else check(draft == null) { "Finish the local Journal draft before applying deletion" }
        check(rows.removeAcceptedPurge(id, local.revision) == 1)
        dao.deleteSegments(id)
    }
    rows.pendingPurge(scope, id)?.let { rows.acknowledgePurge(scope, id, it.mutation) }
}

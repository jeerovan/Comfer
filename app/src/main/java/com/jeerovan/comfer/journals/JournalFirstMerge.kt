package com.jeerovan.comfer.journals

import androidx.room.withTransaction
import org.json.JSONObject
import java.util.UUID

internal fun JournalStore.matchesJournal(source: JournalCloudRevision, document: JSONObject, photo: ByteArray?): Boolean {
    val entry = source.entry
    val edit = document.getJSONObject("edit")
    val change = source.localChange
    if (entry.id != document.getString("id") || entry.text != document.getString("text") ||
        entry.day != document.getLong("day") || entry.zone != document.optString("sourceZone", "UTC") ||
        entry.createdAt != document.getLong("createdUtcMillis") ||
        entry.deletedAt != (if (document.has("deletedAt")) document.getLong("deletedAt") else null)) return false
    if (change == null) {
        if (!edit.has("historicalSavedAtMillis") || entry.updatedAt != edit.getLong("historicalSavedAtMillis")) return false
    } else if (edit.optString("id") != change.mutationId || !edit.has("utcMicros") ||
        edit.getLong("utcMicros") != Math.multiplyExact(change.editedAtMillis, 1000L)) return false
    if (entry.image == null) return photo == null
    val original = JournalMedia(requireNotNull(db.storageContext)).read(entry.image)
    return try { original.contentEquals(photo) } finally { original.fill(0) }
}

internal suspend fun JournalStore.frozenMerge(capture: JournalMergeCapture): JournalCloudRevision {
    val draft = requireNotNull(dao.draft("merge:${capture.copyId}"))
    check(draft.entryId == capture.copyId)
    val entry = JournalEntry(draft.entryId, draft.day, draft.zone, requireNotNull(draft.createdAt),
        capture.updatedAt, draft.text, draft.image, draft.baseRevision, capture.deletedAt)
    val change = capture.mutation?.let { JournalLocalChange(entry.id, entry.revision, it, requireNotNull(capture.editedAtMillis)) }
    return JournalCloudRevision(entry, change)
}

/** The capture and ownership are committed together before the first upload. */
internal suspend fun JournalStore.stageUnassigned(scope: String, guard: () -> Unit) {
    val rows = db.rawDao()
    val cutoff = System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(7)
    for (id in rows.unassignedMergeIds(cutoff)) db.withTransaction {
        guard()
        val entry = dao.entry(id) ?: return@withTransaction
        if (entry.needsReview != null || entry.deletedAt?.let { it <= cutoff } == true ||
            rows.links(id).isNotEmpty() || rows.creationOwner(id) != null ||
            rows.draftEntryId("composer") == id || retainedEditDraft(entry) != null) return@withTransaction
        val change = rows.localChange(id)
        if (change != null && change.revision != entry.revision) return@withTransaction
        freezeMerge(scope, entry, entry, change)
        rows.rememberCreation(JournalCreationScope(id, scope))
        guard()
    }
}

private suspend fun JournalStore.freezeMerge(scope: String, original: JournalEntry, copy: JournalEntry,
    change: JournalLocalChange?) {
    val rows = db.rawDao()
    val capture = JournalMergeCapture(scope, copy.id, original.id, original.updatedAt, original.deletedAt,
        change?.mutationId, change?.editedAtMillis)
    val frozenImage = original.image?.let { id ->
        val media = JournalMedia(requireNotNull(db.storageContext))
        val name = media.copyEncrypted(id, dao.initialize().moduleLocked)
        val before = media.read(id)
        try { val after = media.read(name); try { check(before.contentEquals(after)) } finally { after.fill(0) } }
        finally { before.fill(0) }
        name
    }
    dao.putDraft(JournalDraft(key = "merge:${copy.id}", entryId = copy.id, day = copy.day, zone = copy.zone,
        text = copy.text, image = frozenImage, createdAt = copy.createdAt, baseRevision = copy.revision))
    rows.rememberMerge(capture)
    check(frozenMerge(capture) == JournalCloudRevision(copy.copy(image = frozenImage), change))
}

/** Called inside the receiver's checkpoint transaction, after authorizing the source and checking drafts. */
internal suspend fun JournalStore.preserveCollision(scope: String, source: JournalCloudRevision) {
    val rows = db.rawDao()
    val original = source.entry
    val copy = original.copy(id = UUID.randomUUID().toString())
    val change = source.localChange?.copy(entryId = copy.id)
    freezeMerge(scope, original, copy, change)
    dao.insert(copy)
    change?.let { rows.recordChange(it) }
    for (segment in dao.segments(original.id)) dao.segment(segment.copy(entryId = copy.id))
    if (copy.deletedAt != null && copy.deletedAt <= System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(7)) {
        // The old archive deadline also applies when the first cloud head collides.
        rows.rememberCreation(JournalCreationScope(copy.id, scope))
        rows.finishMerge(scope, copy.id)
        dao.removeDraft("merge:${copy.id}")
    } else rows.link(JournalSyncLink(scope, copy.id, 0, -1))
    check(rows.removeAcceptedPurge(original.id, original.revision) == 1)
}

/** Materialize the already routed device copy on an ordinary viewing unlock. Both the
 * parent and child feed paths use this transaction so snapshot order is immaterial. */
internal suspend fun JournalStore.materializeCollision(scope: String, parent: String, child: String,
                                                       baseline: Long, accepted: Boolean) {
    val rows = db.rawDao()
    if (rows.links(parent).isNotEmpty()) return
    val entry = dao.entry(parent) ?: return
    check(rows.creationOwner(parent) == scope && entry.needsReview == null &&
        rows.pendingPurge(scope, parent) == null && rows.draftEntryId("composer") != parent &&
        retainedEditDraft(entry) == null && !db.editing(parent))
    check(dao.entry(child) == null && rows.links(child).isEmpty() && rows.creationOwner(child) == null)
    val change = rows.localChange(parent)
    check(change == null || change.revision == entry.revision)
    dao.insert(entry.copy(id = child))
    change?.let { rows.recordChange(it.copy(entryId = child)) }
    for (segment in dao.segments(parent)) dao.segment(segment.copy(entryId = child))
    rows.link(JournalSyncLink(scope, child, if (accepted) 1 else 0, if (accepted) baseline else -1))
    rows.finishMerge(scope, parent)
    dao.removeDraft("merge:$parent")
    check(rows.removeAcceptedPurge(parent, entry.revision) == 1)
}

package com.jeerovan.comfer.notes

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable

/** Identifies a content edit across autosave, process recovery and upload retries. */
@Serializable data class NoteEdit(val utcMicros: Long, val id: String) {
    init {
        require(utcMicros >= 0)
        val uuid = UUID.fromString(id)
        require(uuid.version() == 4 && uuid.variant() == 2 && uuid.toString() == id)
    }

    companion object {
        fun fromSavedTime(milliseconds: Long, mutationId: String) =
            NoteEdit(Math.multiplyExact(milliseconds, 1000L), mutationId)

        fun now(): NoteEdit {
            val instant = Instant.now()
            return NoteEdit(instant.epochSecond * 1_000_000L + instant.nano / 1000, UUID.randomUUID().toString())
        }
    }
}

internal fun Note.supportsPlainSync(): Boolean = content.images.isEmpty() && content.marks.isEmpty() && supportsPhotoOrPlainSync()

internal fun Note.supportsPhotoOrPlainSync(): Boolean = !protected && hasSupportedSyncContent()

// Viewing protection belongs to local storage. The wire codec sees content only
// after the caller has obtained it through an authorized read.
internal fun Note.hasSupportedSyncContent(): Boolean =
    !archived && (deletedAt == null || deletedAt in 0L..8640000000000000L) &&
    (notebook == Note.INBOX || canonicalNoteId(notebook)) && tags.all(::canonicalNoteId) &&
    !content.checklist && content.items.isEmpty()

internal fun NoteEdit.laterThan(other:NoteEdit):Boolean =
    utcMicros > other.utcMicros || (utcMicros == other.utcMicros && id > other.id)

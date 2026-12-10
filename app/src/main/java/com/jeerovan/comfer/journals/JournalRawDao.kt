package com.jeerovan.comfer.journals

import androidx.room.withTransaction
import kotlinx.coroutines.flow.map

/** CursorWindow carries metadata and ordinary strings. A wide field is fetched
 * with a scalar SQLite statement in the same transaction as its metadata.
 * Existing ciphertext, backups and the on-disk Room schema remain compatible. */
class JournalRawDao internal constructor(
    private val db: JournalDatabase,
    private val rows: JournalRowQueries
) : JournalRowQueries by rows {
    private fun field(value: String, query: String, id: String, segment: Int? = null): String {
        if (value != JOURNAL_WIDE_FIELD) return value
        return db.openHelper.readableDatabase.compileStatement(query).use { statement ->
            statement.bindString(1, id)
            if (segment != null) statement.bindLong(2, segment.toLong())
            checkNotNull(statement.simpleQueryForString())
        }
    }

    private fun full(row: JournalEntry): JournalEntry = if (row.text != JOURNAL_WIDE_FIELD) row
        else row.copy(text = field(row.text, "SELECT text FROM journal_entries WHERE id=?", row.id))
    private fun full(row: JournalDraft): JournalDraft = if (row.text != JOURNAL_WIDE_FIELD) row
        else row.copy(text = field(row.text, "SELECT text FROM journal_drafts WHERE `key`=?", row.key))
    private fun full(row: JournalSegment): JournalSegment {
        if (row.finalized != JOURNAL_WIDE_FIELD && row.provisional != JOURNAL_WIDE_FIELD) return row
        return row.copy(
            finalized = field(row.finalized, "SELECT finalized FROM journal_segments WHERE sessionId=? AND segmentId=?", row.sessionId, row.segmentId),
            provisional = field(row.provisional, "SELECT provisional FROM journal_segments WHERE sessionId=? AND segmentId=?", row.sessionId, row.segmentId)
        )
    }

    override suspend fun entry(id: String) = db.withTransaction { rows.entry(id)?.let(::full) }
    override suspend fun draft(key: String) = db.withTransaction { rows.draft(key)?.let(::full) }
    override suspend fun page(day: Long, limit: Int, offset: Int) =
        db.withTransaction { rows.page(day, limit, offset).map(::full) }
    override suspend fun expired(cutoff: Long) = db.withTransaction { rows.expired(cutoff).map(::full) }
    override suspend fun trashForPurge() = db.withTransaction { rows.trashForPurge().map(::full) }
    override suspend fun exportEntries() = db.withTransaction { rows.exportEntries().map(::full) }
    override suspend fun exportDrafts() = db.withTransaction { rows.exportDrafts().map(::full) }
    override suspend fun exportSegments() = db.withTransaction { rows.exportSegments().map(::full) }
    override suspend fun allSegments() = db.withTransaction { rows.allSegments().map(::full) }
    override suspend fun segments(id: String) = db.withTransaction { rows.segments(id).map(::full) }

    // Re-read a wide reactive result atomically. Its original observer query
    // may have finished before a concurrent writer changed the row.
    override suspend fun observeDayRows(day: Long, limit: Int, offset: Int) =
        db.withTransaction { rows.observeDayRows(day, limit, offset).map(::full) }
    override fun observeDay(day: Long, limit: Int, offset: Int) =
        rows.observeDay(day, limit, offset).map { page ->
            if (page.any { it.text == JOURNAL_WIDE_FIELD }) observeDayRows(day, limit, offset) else page
        }
    override suspend fun trashRows(cutoff: Long, limit: Int, offset: Int) =
        db.withTransaction { rows.trashRows(cutoff, limit, offset).map(::full) }
    override fun trash(cutoff: Long, limit: Int, offset: Int) =
        rows.trash(cutoff, limit, offset).map { page ->
            if (page.any { it.text == JOURNAL_WIDE_FIELD }) trashRows(cutoff, limit, offset) else page
        }
    override fun observeDraft() = rows.observeDraft().map { row ->
        if (row?.text == JOURNAL_WIDE_FIELD) draft("composer") else row
    }
}

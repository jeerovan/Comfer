package com.jeerovan.comfer

import androidx.room.withTransaction
import com.jeerovan.comfer.journals.JournalReadProgress
import com.jeerovan.comfer.journals.JournalStore
import com.jeerovan.comfer.notes.canonicalNoteId
import org.json.JSONObject
import java.util.UUID

/** Resume a pinned snapshot or the account feed. A checkpoint moves only with its entries. */
internal class LauncherJournalReader(
    private val store: JournalStore,
    private val slot: String,
    private val generation: String,
    private val guard: () -> Unit,
    private val request: (String, JSONObject) -> JSONObject,
    private val prepare: (JSONObject, String) -> JournalRead,
) {
    private val rows = store.db.rawDao()

    suspend fun pull() {
        var refreshes = 0
        while (true) {
            guard()
            val progress = rows.readProgress(slot)
            try {
                if (progress == null) startSnapshot(null)
                else if (progress.snapshot != null) snapshotPage(progress)
                else if (!feedPage(progress)) return
            } catch (failure: BillingResponse) {
                if (failure.status != 409 || failure.reason !in setOf("bootstrap_expired", "bootstrap_required") ||
                    ++refreshes > 2) throw failure
                startSnapshot(progress)
            }
        }
    }

    private suspend fun startSnapshot(previous: JournalReadProgress?) {
        checkpoint(previous, JournalReadProgress(slot, previous?.cursor, UUID.randomUUID().toString(), null, false))
    }

    private suspend fun snapshotPage(p: JournalReadProgress) {
        val body = JSONObject().put("bootstrapId", p.snapshot)
        val action = when {
            p.page == null -> "start"
            p.finishing -> "complete"
            else -> "page"
        }
        if (p.page != null) body.put("cursor", p.page)
        if (action == "start") body.put("journalChangeOrder", true)
        // Fetch small heads together, but decrypt only one text and photo at a time.
        if (action == "page") body.put("limit", 32)
        val reply = request("sync/bootstrap/$action", body)
        check(reply.getString("generation") == generation && reply.getString("bootstrapId") == p.snapshot)
        when (action) {
            "start" -> {
                check(reply.getBoolean("journalChangeOrder"))
                checkpoint(p, p.copy(page = uuid(reply, "cursor")))
            }
            "complete" -> {
                check(reply.has("cursor"))
                val end = if (reply.isNull("cursor")) null else uuid(reply, "cursor")
                checkpoint(p, JournalReadProgress(slot, end, null, null, false))
            }
            else -> {
                val entries = reply.getJSONArray("entries")
                val next = uuid(reply, "nextCursor")
                val done = reply.getBoolean("complete")
                require(entries.length() <= 32)
                check(if (entries.length() == 0) done && next == p.page else next != p.page)
                val after = p.copy(page = next, finishing = done)
                if (entries.length() == 0) checkpoint(p, after)
                for (index in 0 until entries.length()) {
                    val entry = entries.getJSONObject(index)
                    val read = prepare(entry, uuid(entry, "operationId"))
                    // Snapshot entries are independent heads. If a later transfer stops,
                    // the same pinned page replays; acknowledged revisions are idempotent.
                    checkpoint(p, if (index == entries.length() - 1) after else p, listOf(read))
                }
            }
        }
    }

    private suspend fun feedPage(p: JournalReadProgress): Boolean {
        val reply = request("sync/feed", JSONObject().put("cursor", p.cursor ?: JSONObject.NULL))
        val groups = reply.getJSONArray("groups")
        val more = reply.getBoolean("hasMore")
        if (groups.length() == 0) {
            check(!more && reply.has("cursor") && (if (reply.isNull("cursor")) null else uuid(reply,"cursor")) == p.cursor)
            return false
        }
        check(groups.length() == 1)
        val next = uuid(reply,"cursor")
        check(next != p.cursor)
        val group = groups.getJSONObject(0)
        val op = uuid(group,"operationId")
        val members = group.getJSONArray("members")
        check(members.length() in 1..128)
        if (members.length() == 1) {
            checkpoint(p, p.copy(cursor = next), listOf(prepare(members.getJSONObject(0), op)))
        } else {
            // Legacy small-memory phones cannot retain 128 decoded 8 MiB documents.
            // Keep a multi-record operation atomic and release each decoded member immediately.
            store.db.withTransaction {
                guard()
                check(rows.readProgress(slot) == p)
                for (index in 0 until members.length()) {
                    prepare(members.getJSONObject(index), op).use { it.apply() }
                }
                guard()
                rows.saveProgress(p.copy(cursor = next))
            }
        }
        return more
    }

    private suspend fun checkpoint(previous: JournalReadProgress?, next: JournalReadProgress, reads: List<JournalRead> = emptyList()) {
        try {
            store.db.withTransaction {
                guard()
                check(rows.readProgress(slot) == previous)
                for (read in reads) read.apply()
                guard()
                rows.saveProgress(next)
            }
        } finally {
            reads.forEach { it.close() }
        }
    }

    private fun uuid(json: JSONObject, field: String) = json.getString(field).also { require(canonicalNoteId(it)) }
}

internal class JournalRead(val apply: suspend () -> Unit, private val release: () -> Unit = {}) : AutoCloseable {
    override fun close() = release()
}

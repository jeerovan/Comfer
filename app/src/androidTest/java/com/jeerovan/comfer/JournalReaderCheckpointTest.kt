package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.journals.JournalDatabase
import com.jeerovan.comfer.journals.JournalStore
import com.jeerovan.comfer.journals.receivePut
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class JournalReaderCheckpointTest {
    @Test fun interruptedSnapshotReusesPinnedPageWithoutOverwritingCommittedEntry() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "journal-reader-${UUID.randomUUID()}.db")
        val slot = "test"
        val generation = UUID.randomUUID().toString()
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val initial = UUID.randomUUID().toString()
        val next = UUID.randomUUID().toString()
        val op = UUID.randomUUID().toString()
        var interrupted = false
        var snapshot: String? = null
        var pageCalls = 0
        var db = JournalDatabase.open(context, file.absolutePath)
        fun reader(): LauncherJournalReader {
            val store = JournalStore(db)
            return LauncherJournalReader(store, slot, generation, {}, { path, body ->
                val reply = JSONObject().put("generation", generation).put("bootstrapId", body.optString("bootstrapId"))
                when (path) {
                    "sync/bootstrap/start" -> {
                        assertNull(snapshot)
                        snapshot = body.getString("bootstrapId")
                        reply.put("cursor", initial).put("journalChangeOrder", true)
                    }
                    "sync/bootstrap/page" -> {
                        assertEquals(snapshot, body.getString("bootstrapId"))
                        assertEquals(initial, body.getString("cursor"))
                        assertTrue("Small entries should share a snapshot page", body.getInt("limit") >= 2)
                        pageCalls++
                        val entries = JSONArray()
                        for (id in listOf(first, second)) entries.put(JSONObject().put("id", id).put("operationId", op))
                        reply.put("entries", entries).put("nextCursor", next).put("complete", true)
                    }
                    "sync/bootstrap/complete" -> reply.put("cursor", next)
                    "sync/feed" -> reply.put("cursor", next).put("hasMore", false).put("groups", JSONArray())
                    else -> error("Unexpected route")
                }
            }, { member, _ ->
                val id = member.getString("id")
                if (id == second && !interrupted) {
                    interrupted = true
                    throw IOException("Interrupted before the second entry")
                }
                val doc = JSONObject().put("id",id).put("day",1).put("createdUtcMillis",1)
                    .put("text","Fixture").put("edit",JSONObject().put("utcMicros",1000).put("id",op))
                JournalRead(apply = { store.receivePut(slot,1,doc) { null } })
            })
        }
        try {
            try { reader().pull(); fail("The first transfer should stop") } catch (_: IOException) {}
            assertTrue(interrupted)
            assertEquals(initial, db.rawDao().readProgress(slot)?.page)
            assertNull(db.rawDao().readProgress(slot)?.cursor)
            assertEquals(0L, db.dao().entry(first)?.revision)
            assertNull(db.dao().entry(second))
            db.close()
            db = JournalDatabase.open(context, file.absolutePath)
            reader().pull()
            assertEquals(2, pageCalls)
            assertEquals(0L, db.dao().entry(first)?.revision)
            assertEquals(0L, db.dao().entry(second)?.revision)
            assertEquals(next, db.rawDao().readProgress(slot)?.cursor)
            assertNull(db.rawDao().readProgress(slot)?.snapshot)
        } finally {
            db.close()
            context.deleteDatabase(file.absolutePath)
        }
    }
}

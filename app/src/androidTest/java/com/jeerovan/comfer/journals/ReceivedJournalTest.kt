package com.jeerovan.comfer.journals

import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class ReceivedJournalTest {
    @Test fun ciphertextAndCursorCommitTogetherAndDeliveryReplaysOnce() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "journal-inbox-${UUID.randomUUID()}.db")
        var db = JournalDatabase.open(context, file.absolutePath)
        val scope = "synthetic-slot"
        val member = JSONObject().put("id", "synthetic-wire").put("revision", 1)
        val data = ByteArray(450_000) { (it % 251).toByte() }
        val next = JournalReadProgress(scope, UUID.randomUUID().toString(), null, null, false)
        suspend fun receive() {
            db.rawDao().queueDelivery(scope, member, "operation", null, data)
            db.rawDao().saveProgress(next)
        }
        try {
            try { db.withTransaction { receive(); throw java.io.IOException("interrupt") } } catch (_: java.io.IOException) {}
            assertFalse(db.rawDao().hasDeliveries(scope))
            assertNull(db.rawDao().readProgress(scope))
            db.withTransaction { receive() }
            db.close()
            db = JournalDatabase.open(context, file.absolutePath)
            db.withTransaction { receive() }
            val rows = db.rawDao()
            assertEquals(next, rows.readProgress(scope))
            assertFalse(rows.hasDeliveries("different-account"))
            val receipt = requireNotNull(rows.firstDelivery(scope))
            assertArrayEquals(data, rows.deliveryBytes(receipt.sequence, "photo"))
            assertEquals(0, rows.finishDelivery("different-account", receipt.sequence))
            assertEquals(1, rows.finishDelivery(scope, receipt.sequence))
            assertFalse(rows.hasDeliveries(scope))
            assertNull(rows.deliveryBytes(receipt.sequence, "photo"))
        } finally { db.close(); context.deleteDatabase(file.absolutePath) }
    }
}

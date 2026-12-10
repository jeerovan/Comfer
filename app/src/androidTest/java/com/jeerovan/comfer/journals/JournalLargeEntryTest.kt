package com.jeerovan.comfer.journals

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class JournalLargeEntryTest {
    @Test fun draftSubmitReopenAndArchiveAtEightMiB() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        check(ctx.packageName.endsWith(".notificationtest"))
        val path = File(ctx.cacheDir, "journal-size-" + java.util.UUID.randomUUID() + ".db")
        var db = JournalDatabase.open(ctx, path.absolutePath)
        try {
            val text = "é".repeat(4 * 1024 * 1024)
            val writer = JournalStore(db)
            val draft = writer.saveDraft(writer.ensureDraft().copy(text=text, day=20513, createdAt=1772324100000L))
            val saved = writer.submit(draft)
            db.close()
            db = JournalDatabase.open(ctx, path.absolutePath)
            val reopened = JournalStore(db)
            val read = reopened.dao.entry(saved.id)!!
            check(read.text == text && read.createdAt == saved.createdAt && read.day == 20513L)
            check(reopened.dao.page(read.day).single().text == text)
            val oversized = reopened.saveDraft(reopened.beginEdit(read).copy(text=text+"x"))
            val failure = runCatching { reopened.saveEdit(read, oversized.text, null) }.exceptionOrNull()
            check(failure is IllegalArgumentException)
            check(reopened.dao.draft(oversized.key)?.text == oversized.text)
            reopened.discardDraft(oversized.key)
            val archived = reopened.delete(read)
            check(reopened.dao.trash().first().single().text == text)
            check(reopened.restore(archived).text == text)
        } finally {
            db.close()
            android.database.sqlite.SQLiteDatabase.deleteDatabase(path)
        }
    }
}

package com.jeerovan.comfer.tasks

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.R
import com.jeerovan.comfer.StartupCoordinator
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class TaskStorageUpgradeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val path get() = File(context.noBackupFilesDir,"tasks.db")
    private val header = "SQLite format 3".toByteArray()
    private fun plain() = path.inputStream().use { val bytes=ByteArray(header.size); it.read(bytes)==bytes.size && bytes.contentEquals(header) }
    private fun isolated() = assumeTrue(context.packageName.endsWith(".privacyqa") &&
        InstrumentationRegistry.getArguments().getString("storageUpgrade") == "yes")

    @Test fun seedBeforeUpgrade() = runBlocking<Unit> {
        isolated()
        withTimeout(20000) { StartupCoordinator.awaitReady() }
        check(TaskStore.snapshot(context).tasks.isEmpty() && plain())
        TaskStore.change(context) {
            it.saveTask(TaskItem(id="ce82d838-3481-4e5b-a104-d0281c5ae560",
                listId="tasks", title="Offline storage fixture", notes="Retain this offline edit"), null)
        }
        check(TaskStore.snapshot(context).tasks.single().title=="Offline storage fixture")
    }

    @Test fun coldStartupMigratesWithoutOpeningTasks() = runBlocking<Unit> {
        isolated()
        withTimeout(20000) { StartupCoordinator.awaitReady() }
        // Observe the application startup path before opening a DAO or the Tasks UI.
        withTimeout(20000) {
            while (!path.isFile || path.length()<16 || plain()) delay(100)
        }
        assertFalse(plain())
        val row = TaskStore.snapshot(context).tasks.single()
        assertEquals("ce82d838-3481-4e5b-a104-d0281c5ae560",row.id)
        assertEquals("Offline storage fixture",row.title)
        assertEquals("Retain this offline edit",row.notes)
        assertNotNull(TaskDatabase.get(context).dao().authoredEdit(row.id))
    }

    @Test fun freshOfflineDatabaseRejectsAnotherValidInstallationPassword() = runBlocking<Unit> {
        isolated()
        fun dir() = File(context.noBackupFilesDir, java.util.UUID.randomUUID().toString()).apply { check(mkdir()) }
        fun fixture(folder: File) = object : android.content.ContextWrapper(context) {
            override fun getNoBackupFilesDir() = folder
        }
        val one = dir()
        val two = dir()
        try {
            val fresh = TaskStorage.open(fixture(one))
            val row = TaskItem(id = "local", listId = "tasks", title = "Fresh offline task")
            try { fresh.dao().tasks(listOf(row)) } finally { fresh.close() }
            val source = File(one, TaskStorage.DATABASE)
            val bytes = source.readBytes()
            assertFalse(bytes.toString(Charsets.ISO_8859_1).contains(row.title))
            val original = File(one, TaskStorage.WRAPPED_KEY)
            val held = File(one, "test-key")
            check(original.renameTo(held))
            TaskStorage.open(fixture(two)).close()
            File(two, TaskStorage.WRAPPED_KEY).copyTo(original)
            assertTrue(runCatching { TaskStorage.open(fixture(one)).close() }.isFailure)
            assertArrayEquals(bytes, source.readBytes())
            check(held.renameTo(original))
            val reopened = TaskStorage.open(fixture(one))
            try { assertEquals(row, reopened.dao().tasks().single()) } finally { reopened.close() }
        } finally { one.deleteRecursively(); two.deleteRecursively() }
    }

    private fun seedLegacy(source: File, version: Int = 4, onSeeded: (SQLiteDatabase) -> Unit = {}) {
        val schema = InstrumentationRegistry.getInstrumentation().context.assets
            .open("com.jeerovan.comfer.tasks.TaskDatabase/$version.json")
            .bufferedReader().use { org.json.JSONObject(it.readText()) }.getJSONObject("database")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(source, null).use { db ->
            db.enableWriteAheadLogging()
            val tables = schema.getJSONArray("entities")
            for (i in 0 until tables.length()) {
                val table = tables.getJSONObject(i)
                db.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
            }
            db.version = schema.getInt("version")
            db.execSQL("INSERT INTO task_lists VALUES ('work','Work',0)")
            db.execSQL("INSERT INTO task_preferences VALUES (1,'work',480,1,1,'selected',1,'manual',17,1,1,1,1)")
            db.execSQL("INSERT INTO task_series VALUES ('daily','{}','{}',3,0)")
            db.execSQL("INSERT INTO tasks VALUES ('a','work','Offline history','Private text',NULL,1,20700,480,1,12345,0,100,200,'daily',2,333,444,7)")
            if (version == 9) db.execSQL("INSERT INTO task_authored_edits VALUES ('a','old',1,0,NULL)")
            onSeeded(db)
        }
    }

    private fun withStorage(block: suspend (Context, File) -> Unit) = runBlocking<Unit> {
        check(context.packageName.endsWith(".notificationtest"))
        val dir = File(context.noBackupFilesDir, java.util.UUID.randomUUID().toString())
        check(dir.mkdir())
        val fixture = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir() = dir
        }
        try {
            block(fixture, File(dir, TaskStorage.DATABASE))
        } finally {
            check(dir.deleteRecursively())
        }
    }

    // Confirm that the second caller actually entered the wait before releasing the owner.
    private fun <T> overlap(open: (Boolean, () -> Unit) -> T): Pair<() -> T, () -> T> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val second = java.util.concurrent.atomic.AtomicReference<Thread>()
        val elapsed = LongArray(2)
        val started = SystemClock.elapsedRealtime()
        try {
            val first = pool.submit<Result<T>> {
                runCatching { open(true) { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) } }
                    .also { elapsed[0] = SystemClock.elapsedRealtime() - started }
            }
            check(entered.await(20, TimeUnit.SECONDS)) { "Owner did not reach the switch" }
            val holding = SystemClock.elapsedRealtime()
            val waiter = pool.submit<Result<T>> {
                val start = SystemClock.elapsedRealtime()
                second.set(Thread.currentThread())
                runCatching { open(false) { error("Unexpected second hold") } }
                    .also { elapsed[1] = SystemClock.elapsedRealtime() - start }
            }
            try {
                while (second.get()?.state !in setOf(Thread.State.BLOCKED, Thread.State.WAITING)) {
                    check(!waiter.isDone && SystemClock.elapsedRealtime() - holding < 5000)
                    Thread.sleep(5)
                }
                check(!first.isDone && !waiter.isDone)
            } finally { release.countDown() }
            val released = SystemClock.elapsedRealtime()
            val a = first.get(20, TimeUnit.SECONDS)
            val b = waiter.get(20, TimeUnit.SECONDS)
            val ended = SystemClock.elapsedRealtime()
            check(ended - released < 20_000)
            android.util.Log.i("TaskOpenTest", "ownerMs=${elapsed[0]} waiterMs=${elapsed[1]} " +
                "holdMs=${released - holding} afterReleaseMs=${ended - released}")
            return Pair({ a.getOrThrow() }, { b.getOrThrow() })
        } finally {
            release.countDown()
            pool.shutdownNow()
            check(pool.awaitTermination(20, TimeUnit.SECONDS))
        }
    }

    @Test fun concurrentCallersShareFailedUpgradeAndNextUseRetries() = withStorage { fixture, source ->
        seedLegacy(source)
        val attempts = AtomicInteger()
        val failure = IOException("Interrupted before switch")
        var hold: (() -> Unit)? = null
        var interrupt = true
        val opener = TaskDatabaseOpener { ctx ->
            attempts.incrementAndGet()
            TaskStorage.open(ctx) {
                if (interrupt) {
                    hold?.invoke()
                    throw failure
                }
            }
        }
        val (first, waiting) = overlap { owner, barrier ->
            if (owner) hold = barrier
            opener.get(fixture)
        }
        assertSame(failure, runCatching(first).exceptionOrNull())
        assertSame(failure, runCatching(waiting).exceptionOrNull())
        assertEquals("Simultaneous callers must share one failed export", 1, attempts.get())
        interrupt = false
        val db = opener.get(fixture)
        try {
            assertSame(db, opener.get(fixture))
            assertEquals(2, attempts.get())
            assertEquals("Private text", db.dao().tasks().single().notes)
        } finally { db.close() }
    }

    private fun verifyStoredTask(fixture: Context, note: String = "Private text",
                                 beforeSwitch: () -> Unit = { error("Unexpected replacement") }) {
        val db = TaskStorage.open(fixture, beforeSwitch)
        try {
            runBlocking {
                val dao = db.dao()
                val item = dao.tasks().single()
                assertEquals("a", item.id)
                assertEquals(note, item.notes)
                assertEquals(12345L, item.completedAt)
                assertEquals(333L, item.snoozedUntil)
                assertEquals(444L, item.notifiedAt)
                assertEquals("Work", dao.lists().single().name)
                assertEquals("work", dao.preferences()!!.selectedList)
                assertEquals("daily", dao.series().single().id)
            }
        } finally { db.close() }
    }

    private fun checkConverted(source: File) {
        assertFalse(source.readBytes().toString(Charsets.ISO_8859_1).let {
            it.startsWith("SQLite format 3") || it.contains("Private text")
        })
        assertFalse(source.parentFile!!.listFiles()!!.any { it.name.startsWith(TaskStorage.STAGE) })
    }

    @Test fun interruptedStageNeverReplacesMoreRecentLegacyData() = withStorage { fixture, source ->
        seedLegacy(source)
        val failure = IOException("Before replacement")
        assertSame(failure, runCatching { TaskStorage.open(fixture) { throw failure }.close() }.exceptionOrNull())
        assertTrue(File(fixture.noBackupFilesDir, TaskStorage.STAGE).length() > 0)
        SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
            assertEquals(4, old.version)
            old.rawQuery("SELECT notes FROM tasks", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("Private text", it.getString(0))
            }
            old.execSQL("UPDATE tasks SET notes='Later edit' WHERE id='a'")
        }
        verifyStoredTask(fixture, "Later edit") {}
        verifyStoredTask(fixture, "Later edit")
        checkConverted(source)
    }

    // Some framework writers leave a zero-byte journal even in PERSIST mode.
    // Use the same bundled SQLite engine as the exporter, with a plaintext legacy file.
    private fun legacyWriter(source: File): net.zetetic.database.sqlcipher.SQLiteDatabase {
        System.loadLibrary("sqlcipher")
        return net.zetetic.database.sqlcipher.SQLiteDatabase.openDatabase(
            source.path, ByteArray(0), null, SQLiteDatabase.OPEN_READWRITE,
            net.zetetic.database.DatabaseErrorHandler { _, error -> throw error }, null
        )
    }

    private fun retainedJournal(mode: String) = withStorage { fixture, source ->
        seedLegacy(source)
        val journal = File(source.path + "-journal")
        legacyWriter(source).use { writer ->
            writer.rawQuery("PRAGMA journal_mode=$mode", null).use {
                check(it.moveToFirst() && it.getString(0).equals(mode, ignoreCase = true))
            }
            if (mode == "PERSIST") {
                // A connection's size limit can truncate a PERSIST journal at commit.
                writer.rawQuery("PRAGMA main.journal_size_limit=-1", null).use {
                    check(it.moveToFirst() && it.getLong(0) == -1L)
                }
            }
            writer.execSQL("UPDATE tasks SET notes='Committed' WHERE id='a'")
        }
        check(journal.isFile)
        if (mode == "PERSIST") {
            assertTrue("PERSIST journal was ${journal.length()} bytes", journal.length() > 512)
            journal.inputStream().use { input -> check((1..28).all { input.read() == 0 }) }
        } else assertEquals(0L, journal.length())
        verifyStoredTask(fixture, "Committed") {}
        assertFalse(journal.exists())
        verifyStoredTask(fixture, "Committed")
        checkConverted(source)
    }

    @Test fun persistentJournalAfterCommit() = retainedJournal("PERSIST")

    @Test fun truncatedJournalAfterCommit() = retainedJournal("TRUNCATE")

    @Test fun busyWriterPreventsReplacementAndCanCommit() = withStorage { fixture, source ->
        seedLegacy(source)
        val journal = File(source.path + "-journal")
        legacyWriter(source).use { writer ->
            writer.rawQuery("PRAGMA journal_mode=DELETE", null).use {
                check(it.moveToFirst() && it.getString(0) == "delete")
            }
            writer.beginTransactionNonExclusive()
            try {
                writer.execSQL("UPDATE tasks SET notes='Writer edit' WHERE id='a'")
                check(journal.length() > 0)
                var switched = false
                val failed = runCatching { TaskStorage.open(fixture) { switched = true }.close() }
                assertTrue(failed.isFailure)
                assertFalse(switched)
                assertTrue(journal.length() > 0)
                writer.setTransactionSuccessful()
            } finally { writer.endTransaction() }
        }
        verifyStoredTask(fixture, "Writer edit") {}
        verifyStoredTask(fixture, "Writer edit")
        checkConverted(source)
    }

    @Test fun interruptionAfterRenamePreservesDataAndRefusesMissingKey() = withStorage { fixture, source ->
        seedLegacy(source)
        val failure = IOException("After replacement")
        val dir = fixture.noBackupFilesDir
        assertSame(failure, runCatching {
            TaskStorage.open(fixture) {
                android.system.Os.rename(File(dir, TaskStorage.STAGE).path, source.path)
                throw failure
            }.close()
        }.exceptionOrNull())
        checkConverted(source)
        val encrypted = source.readBytes()
        val key = File(dir, TaskStorage.WRAPPED_KEY)
        val held = File(dir, "held")
        check(key.renameTo(held))
        assertTrue(runCatching { TaskStorage.open(fixture).close() }.isFailure)
        assertFalse(key.exists())
        assertArrayEquals(encrypted, source.readBytes())
        check(held.renameTo(key))
        repeat(2) { verifyStoredTask(fixture) }
        checkConverted(source)
    }

    @Test fun committedWalEditsAndMetadataSurviveUpgrade() = withStorage { fixture, source ->
        val old = File(fixture.noBackupFilesDir, "writer.db")
        seedLegacy(old, 9) { writer ->
            writer.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use {
                check(it.moveToFirst() && it.getInt(0) == 0)
            }
            writer.beginTransaction()
            try {
                writer.execSQL("UPDATE tasks SET notes='WAL edit' WHERE id='a'")
                writer.execSQL("UPDATE task_authored_edits SET mutation='updated', utcMicros=2 WHERE taskId='a'")
                writer.setTransactionSuccessful()
            } finally { writer.endTransaction() }
            val wal = File(old.path + "-wal")
            check(wal.length() > 32)
            old.copyTo(source)
            wal.copyTo(File(source.path + "-wal"))
            val control = old.copyTo(File(old.parentFile, "without-wal.db"))
            SQLiteDatabase.openDatabase(control.path, null, SQLiteDatabase.OPEN_READONLY).use { stale ->
                stale.rawQuery("SELECT notes, mutation FROM tasks JOIN task_authored_edits ON id=taskId", null).use {
                    check(it.moveToFirst())
                    assertEquals("Private text", it.getString(0))
                    assertEquals("old", it.getString(1))
                }
            }
        }
        var switches = 0
        repeat(2) {
            val db = TaskStorage.open(fixture) { switches++ }
            try {
                assertEquals("WAL edit", db.dao().tasks().single().notes)
                val edit = db.dao().authoredEdit("a")!!
                assertEquals("updated", edit.mutation)
                assertEquals(2L, edit.utcMicros)
            } finally { db.close() }
        }
        assertEquals(1, switches)
        checkConverted(source)
    }

    private fun competingOpens(interrupt: Boolean) = withStorage { fixture, source ->
        seedLegacy(source)
        val failure = IOException("Interrupted owner")
        val switches = AtomicInteger()
        val (owner, waiter) = overlap { first, hold ->
            verifyStoredTask(fixture) {
                if (first) {
                    hold()
                    if (interrupt) throw failure
                }
                switches.incrementAndGet()
            }
        }
        if (interrupt) assertSame(failure, runCatching(owner).exceptionOrNull()) else owner()
        waiter()
        assertEquals(1, switches.get())
        val start = SystemClock.elapsedRealtime()
        verifyStoredTask(fixture)
        android.util.Log.i("TaskOpenTest", "encryptedReopenMs=${SystemClock.elapsedRealtime() - start}")
        checkConverted(source)
    }

    @Test fun concurrentStorageOpensSwitchOnce() = competingOpens(interrupt = false)

    @Test fun independentStorageOpenRetriesAfterInterruption() = competingOpens(interrupt = true)

    @Test fun legacySchemaRetriesAfterInterruptionAndRefusesMissingKey() = runBlocking<Unit> {
        isolated()
        val dir = File(context.noBackupFilesDir, java.util.UUID.randomUUID().toString()).apply { check(mkdir()) }
        val fixture = object : android.content.ContextWrapper(context) {
            override fun getNoBackupFilesDir() = dir
        }
        val source = File(dir, TaskStorage.DATABASE)
        val stage = File(dir, TaskStorage.STAGE)
        val key = File(dir, TaskStorage.WRAPPED_KEY)
        try {
            seedLegacy(source)
            val failure = runCatching {
                TaskStorage.open(fixture) { throw java.io.IOException("interrupted") }.close()
            }.exceptionOrNull()
            assertEquals("interrupted", failure?.message)
            assertTrue(stage.length() > 0)
            android.database.sqlite.SQLiteDatabase.openDatabase(source.path, null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                assertEquals(4, db.version)
                db.rawQuery("SELECT notes FROM tasks", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals("Private text", it.getString(0))
                }
            }
            fun assertEncrypted() {
                assertFalse(source.readBytes().toString(Charsets.ISO_8859_1).let {
                    it.startsWith("SQLite format 3") || it.contains("Private text")
                })
                assertFalse(dir.listFiles()!!.any { it.name.startsWith(TaskStorage.STAGE) })
            }
            val database = TaskStorage.open(fixture)
            val expected = try {
                val dao = database.dao()
                assertEquals("Work", dao.lists().single().name)
                assertEquals("work", dao.preferences()!!.selectedList)
                assertTrue(dao.preferences()!!.guidanceDismissed)
                assertEquals("daily", dao.series().single().id)
                dao.tasks().single().also {
                    assertEquals("a", it.id)
                    assertEquals("Private text", it.notes)
                    assertEquals(12345L, it.completedAt)
                    assertEquals(333L, it.snoozedUntil)
                    assertEquals(444L, it.notifiedAt)
                    assertEquals(2, it.occurrence)
                }
            } finally { database.close() }
            assertEncrypted()
            val held = File(dir, "held")
            check(key.renameTo(held))
            val oldBytes = source.readBytes()
            assertTrue(runCatching { TaskStorage.open(fixture).close() }.isFailure)
            assertArrayEquals(oldBytes, source.readBytes())
            assertFalse(key.exists())
            check(held.renameTo(key))
            val reopened = TaskStorage.open(fixture)
            try { assertEquals(expected, reopened.dao().tasks().single()) } finally { reopened.close() }
            assertEncrypted()
        } finally { dir.deleteRecursively() }
    }
}

class TaskStorageRetryTest {
    @get:org.junit.Rule val compose = androidx.compose.ui.test.junit4.createEmptyComposeRule()

    // Run on a disposable notificationTest APK packaged without libsqlcipher.so.
    @Test fun missingLibraryKeepsTasksUnavailableAcrossRetry() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("missingSqlCipher") == "yes")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        ActivityScenario.launch(TasksActivity::class.java).use {
            val message = context.getString(R.string.tasks_component_unavailable)
            fun checkUnavailable() {
                compose.waitUntil(15000) {
                    compose.onAllNodesWithText(message).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                compose.onNodeWithText(message).assertIsDisplayed()
                compose.onNodeWithTag("tasks-bottom-actions").assertDoesNotExist()
                compose.onNodeWithTag("tasks-storage-retry").assertIsDisplayed()
            }
            checkUnavailable()
            compose.onNodeWithTag("tasks-storage-retry").performClick()
            checkUnavailable()
        }
    }

    @Test fun retryAfterKeyReturns() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".privacyqa") &&
            InstrumentationRegistry.getArguments().getString("storageUpgrade") == "yes")
        val held = File(context.noBackupFilesDir, "held-for-task-storage-test")
        val key = File(context.noBackupFilesDir, TaskStorage.WRAPPED_KEY)
        assumeTrue(held.isFile && !key.exists())
        try {
            // MIUI can suppress a background instrumentation activity launch.
            val cmd = "am start -W -n " + context.packageName + "/com.jeerovan.comfer.tasks.TasksActivity"
            val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
            compose.waitUntil(15000) {
                compose.onAllNodesWithTag("tasks-storage-retry").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithText("Offline storage fixture").assertDoesNotExist()
            check(held.renameTo(key))
            compose.onNodeWithTag("tasks-storage-retry").assertIsDisplayed().performClick()
            compose.waitUntil(15000) {
                compose.onAllNodesWithText("Offline storage fixture").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithTag("tasks-storage-retry").assertDoesNotExist()
        } finally { if (held.exists()) check(held.renameTo(key)) }
    }
}

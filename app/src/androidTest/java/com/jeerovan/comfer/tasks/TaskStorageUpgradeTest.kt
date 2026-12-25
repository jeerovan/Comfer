package com.jeerovan.comfer.tasks

import androidx.compose.ui.test.*
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.R
import com.jeerovan.comfer.StartupCoordinator
import java.io.File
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
            val schema = InstrumentationRegistry.getInstrumentation().context.assets
                .open("com.jeerovan.comfer.tasks.TaskDatabase/4.json")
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
            }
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

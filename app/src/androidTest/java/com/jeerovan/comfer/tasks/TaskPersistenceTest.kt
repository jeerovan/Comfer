package com.jeerovan.comfer.tasks

import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.*
import com.jeerovan.comfer.data.ComferRepository
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.time.LocalDate
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.security.MessageDigest

class TaskPersistenceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var previous: TaskSnapshot
    @Before fun setup() = runBlocking {
        check(context.packageName.endsWith(".notificationtest"))
        withTimeout(20000) { StartupCoordinator.awaitReady() }
        previous = TaskStore.snapshot(context)
        TaskStore.exclusive(context) { TaskStore.write(context, TaskSnapshot()) }
    }
    @After fun cleanup() = runBlocking { TaskStore.exclusive(context) { TaskStore.write(context, previous) }; Unit }
    @Test fun stopOnCompletedRowIsDurableAndUndoCannotLeaveAnUpload() = runBlocking {
        val first=LocalDate.now().minusDays(5).toEpochDay()
        val template=TaskItem(listId="tasks",title="stop history",day=first,minute=540)
        TaskStore.change(context) { it.saveTask(template,TaskRepeat(count=4)) }
        val row=TaskStore.snapshot(context).tasks.single { it.day==first+1 }
        TaskStore.change(context) { it.completeTask(row.id,true) }
        val before=TaskStore.snapshot(context)
        val token=TaskStore.change(context,null,futureFrom=row.id,holdStop=true) { it.deleteTask(row.id,true) }
        val id=requireNotNull(token.pendingStop)
        assertFalse(TaskStore.canPublishStop(id))
        assertEquals(before.tasks.single { it.id==row.id },TaskStore.snapshot(context).tasks.single { it.id==row.id })
        assertEquals(setOf(first,first+1),TaskStore.snapshot(context).tasks.map { it.day }.toSet())
        TaskStore.undo(context,token)
        TaskStore.releaseUndo(token)
        val dao=TaskDatabase.get(context).dao()
        assertTrue(dao.scheduleHistory(requireNotNull(row.seriesId)).none { it.mutation==id })
        assertEquals(before.tasks.toSet(),TaskStore.snapshot(context).tasks.toSet())
        val next=TaskStore.change(context,null,futureFrom=row.id,holdStop=true) { it.deleteTask(row.id,true) }
        TaskStore.releaseUndo(next)
        assertTrue(TaskStore.canPublishStop(requireNotNull(next.pendingStop)))
        assertEquals(first+1,dao.scheduleHistory(row.seriesId).single().effectiveDay)
        assertEquals(setOf(first,first+1),dao.tasks().map { it.day }.toSet())
    }

    @Test fun projectingNewScheduleDoesNotStampUneditedOccurrences() = runBlocking {
        val day=LocalDate.now().toEpochDay()
        val item=TaskItem(listId="tasks",title="generated fixture",day=day)
        TaskStore.change(context) { it.saveTask(item,TaskRepeat(count=3)) }
        val occurrence=TaskStore.snapshot(context).tasks.single { it.title==item.title && it.day==day }
        val dao=TaskDatabase.get(context).dao()
        assertEquals(null,dao.authoredEdit(occurrence.id))
        TaskStore.change(context) { it.completeTask(occurrence.id,true) }
        assertNotNull(dao.authoredEdit(occurrence.id)?.document)
    }

    @Test fun myOrderCapturesOnlySiblingsAndSortingPreservesThePendingDrag() = runBlocking {
        val id = taskId()
        val peer = taskId()
        val other = taskId()
        val one = TaskItem(id = id, listId = "tasks", title = "Z", position = 0)
        val two = one.copy(id = peer, title = "A", position = 1)
        val done = one.copy(id = other, title = "Done", completedAt = 1L)
        TaskStore.change(context) { it.copy(tasks = listOf(one, two, done), preferences = it.preferences.copy(sort = "manual")) }
        val content = requireNotNull(TaskDatabase.get(context).dao().authoredEdit(peer))
        val drag = TaskDrag.atDrop(peer)
        TaskStore.change(context, drag) { reorderTask(it, peer, -1) }
        TaskStore.change(context) { it.copy(preferences = it.preferences.copy(sort = "alphabetical")) }
        TaskStore.change(context, TaskDrag.atDrop(id)) { reorderTask(it, id, -1) }
        val file = File(context.noBackupFilesDir, "tasks.db")
        val reopened = Room.databaseBuilder(context, TaskDatabase::class.java, file.absolutePath).build()
        try {
            val saved = reopened.dao().orderIntents().single { it.listId == "tasks" && it.parentKey.isEmpty() && !it.completed }
            assertEquals(content, reopened.dao().authoredEdit(peer))
            assertEquals(drag.mutation, saved.mutation)
            assertEquals(drag.utcMicros, saved.utcMicros)
            assertEquals(listOf(peer, id), taskJson.decodeFromString<List<String>>(saved.members))
            assertEquals("alphabetical", reopened.dao().preferences()?.sort)
            assertEquals(listOf(peer, id), reopened.dao().tasks().filter { it.completedAt == null }.map { it.id })
        } finally { reopened.close() }
    }

    @Test fun historicalLongIdentifierRemainsEditableOnTheDevice() = runBlocking {
        val historical=TaskItem(id="x".repeat(257),listId="tasks",title="Before")
        TaskStore.exclusive(context) { TaskStore.write(context,TaskSnapshot(tasks=listOf(historical))) }
        TaskStore.change(context) { it.saveTask(historical.copy(title="After")) }
        assertEquals("After",TaskStore.snapshot(context).tasks.single().title)
        val pending=requireNotNull(TaskDatabase.get(context).dao().authoredEdit(historical.id))
        assertNull(pending.document)
    }

    @Test fun historicalTaskRetriesItsFirstUploadAndPrefersRecordedTime() = runBlocking {
        val scope=EnrollmentScope("qa",taskId(),taskId(),null)
        val slot="task-test-"+taskId()
        val key=ByteArray(32) { it.toByte() }
        val initial=TaskItem(id=taskId(),listId="tasks",title="Historical",createdAt=1000,updatedAt=9000000)
        TaskStore.exclusive(context) { TaskStore.write(context, TaskSnapshot(tasks=listOf(initial))) }
        val incomplete=initial.copy(id=taskId(),title="Local pending edit without a frozen snapshot")
        TaskStore.exclusive(context) { TaskStore.write(context,TaskSnapshot(tasks=listOf(initial,incomplete))) }
        val dao=TaskDatabase.get(context).dao()
        dao.authoredEdits(listOf(TaskAuthoredEdit(incomplete.id,taskId(),7000000,false,null)))
        val history=mutableListOf<org.json.JSONObject>()
        var firstBody:String?=null
        var entries=0
        fun request(route:String,body:org.json.JSONObject):org.json.JSONObject {
            val reply=org.json.JSONObject().put("version",1).put("generation",scope.generation)
            if(body.has("bootstrapId")) reply.put("bootstrapId",body.getString("bootstrapId"))
            when(route) {
                "sync/bootstrap/start" -> reply.put("cursor","first")
                "sync/bootstrap/page" -> reply.put("nextCursor","end").put("complete",true).put("entries",org.json.JSONArray())
                "sync/bootstrap/complete" -> reply.put("cursor",org.json.JSONObject.NULL)
                "sync/feed" -> {
                    val at=if(body.isNull("cursor")) 0 else history.indexOfFirst { it.getString("operationId")==body.getString("cursor") }+1
                    val group=history.getOrNull(at)
                    reply.put("cursor",group?.getString("operationId") ?: body.get("cursor"))
                        .put("hasMore",at+1<history.size).put("groups",org.json.JSONArray(listOfNotNull(group)))
                }
                "sync/operations" -> {
                    check(!body.has("localCreation"))
                    val op=body.getString("operationId")
                    val members=body.getJSONArray("members")
                    val records=List(members.length()) { index ->
                        org.json.JSONObject(members.getJSONObject(index).toString()).apply {
                            put("revision",(getString("baseRevision").toLong()+1).toString())
                        }
                    }
                    if(firstBody==null) {
                        firstBody=body.toString()
                        val task=records.single { it.getString("kind")=="task" }
                        val doc=EnrollmentCrypto.openTaskMember(scope,task,op,0,key,key)
                        assertNull(doc.edit.utcMicros)
                        assertEquals(initial.updatedAt,doc.edit.modifiedMillis)
                        history+=org.json.JSONObject().put("operationId",op).put("members",org.json.JSONArray(records))
                        throw java.io.IOException("Synthetic lost reply")
                    }
                    assertEquals(firstBody,body.toString())
                    reply.put("operationId",op).put("members",org.json.JSONArray(records))
                    entries++
                }
                else -> error("Unexpected test route")
            }
            return reply
        }
        suspend fun sync()=LauncherTaskTransfer(context,scope,slot,key,key,::request,{ action->runBlocking { action() } }).run()
        try {
            try { sync(); fail("Expected lost reply") } catch (_:java.io.IOException) {}
            sync()
            assertEquals(1,entries)
            val winner=TaskDocument(initial.copy(title="Recorded"),com.jeerovan.comfer.notes.NoteEdit(4000000,taskId()))
            val next=taskId()
            val task=EnrollmentCrypto.taskMember(scope,winner,next,1,key,key).put("revision","2")
            history+=org.json.JSONObject().put("operationId",next).put("members",org.json.JSONArray(listOf(task)))
            sync()
            val accepted=TaskStore.snapshot(context).tasks.single { it.id==initial.id }
            assertEquals("Recorded",accepted.title)
            assertEquals(4000L,accepted.updatedAt)
            TaskStore.change(context,null,authored=3500000) {
                it.copy(tasks=it.tasks.map { t -> if(t.id==accepted.id) t.copy(title="Older delayed save") else t })
            }
            sync()
            assertEquals("Recorded",TaskStore.snapshot(context).tasks.single { it.id==initial.id }.title)
            assertEquals(7000000L,requireNotNull(dao.authoredEdit(incomplete.id)).utcMicros)
            assertNull(TaskDatabase.get(context).dao().authoredEdit(initial.id))
            assertEquals(1,entries)
        } finally {
            val db=TaskDatabase.get(context).openHelper.writableDatabase
            db.execSQL("DELETE FROM task_replica_heads WHERE scope=?",arrayOf(slot))
            db.execSQL("DELETE FROM task_replica_state WHERE scope=?",arrayOf(slot))
        }
    }

    @Test fun laterOfflineTitleUsesTheWholeAuthenticatedTask() {
        val id="d07e5ff3-9cce-46d9-a85f-4a49b3a1eb61"
        val op="e2904934-4f21-4e92-917c-2b73dc28520a"
        val scope=EnrollmentScope("qa","e7bf3cab-945e-40fb-aa4b-c98a9583a764","dd555482-ced4-483c-82a4-d0b1687a6df2",null)
        val key=ByteArray(32) { it.toByte() } // synthetic interop key
        val original=TaskItem(id=id,listId="tasks",title="Original",createdAt=1000,day=21000,minute=540)
        val earlier=TaskDocument(original.copy(completedAt=2000,notifiedAt=2000),com.jeerovan.comfer.notes.NoteEdit(2000000,id))
        val later=TaskDocument(original.copy(title="Later title"),com.jeerovan.comfer.notes.NoteEdit(3000000,op))
        val member=EnrollmentCrypto.taskMember(scope,earlier,op,1,key,key)
        val opened=EnrollmentCrypto.openTaskMember(scope,member,op,1,key,key)
        assertEquals(later,opened.latest(later))
        assertEquals(later,later.latest(opened))
        val historical=TaskDocument(original,com.jeerovan.comfer.TaskVersion(id,null,9000000))
        val frozen=EnrollmentCrypto.taskMember(scope,historical,op,2,key,key)
        val restored=EnrollmentCrypto.openTaskMember(scope,frozen,op,2,key,key)
        assertNull(restored.edit.utcMicros)
        assertEquals(9000000L,restored.edit.modifiedMillis)
        assertEquals(later,restored.latest(later))
        assertEquals(later,later.latest(restored))
        assertNull(opened.task.notifiedAt)
        val tampered=org.json.JSONObject(member.toString()).apply {
            getJSONArray("parents").getJSONObject(1).put("id",getString("id"))
        }
        assertThrows(Exception::class.java) { EnrollmentCrypto.openTaskMember(scope,tampered,op,1,key,key) }
        val fixture=org.json.JSONObject().put("account",scope.account).put("generation",scope.generation)
            .put("operation",op).put("member",member)
        if (InstrumentationRegistry.getArguments().getString("exportTaskVector")=="1") {
            File(context.cacheDir,"synthetic-task-vector.json").writeText(fixture.toString())
        }
    }

    @Test fun changingFutureScheduleRetainsAlreadyCompletedOccurrences() {
        val anchor=LocalDate.now().minusDays(3)
        val template=TaskItem(id="sample",listId="tasks",title="Calendar",day=anchor.toEpochDay())
        val series=TaskSeries("schedule",taskJson.encodeToString(template),taskJson.encodeToString(TaskRepeat()))
        val initial=TaskSnapshot(series=listOf(series)).materialize()
        val completed=initial.tasks.single { it.id=="schedule:2" }.copy(completedAt=42000)
        val before=initial.copy(tasks=initial.tasks.map { if (it.id==completed.id) completed else it })
        val next=before.saveTask(before.tasks.single { it.id=="schedule:1" }.copy(day=LocalDate.now().plusDays(5).toEpochDay()),
            TaskRepeat(unit=RepeatUnit.WEEKLY),future=true)
        next.validate()
        assertEquals(completed,next.tasks.singleOrNull { it.id==completed.id })
        assertEquals(1,next.series.count { !it.stopped })
    }

    @Test fun futureScheduleChangesKeepTheirEffectiveRangesAcrossRestart() = runBlocking {
        val march8=LocalDate.of(2026,3,8).toEpochDay()
        val march22=march8+14
        val template=TaskItem(listId="tasks",title="Original",day=march8-7)
        val rule=TaskRepeat(endDay=march22+10)
        val series=TaskSeries(taskId(),taskJson.encodeToString(template),taskJson.encodeToString(rule))
        val march24=march22+2
        val base=TaskSnapshot(series=listOf(series)).materialize(LocalDate.ofEpochDay(march22+12))
        val completed=base.tasks.single { it.day==march24 }.copy(minute=540,completedAt=123456)
        val original=base.copy(tasks=base.tasks.map { if(it.id==completed.id) completed else it })
        // Both devices start with this series, before either has seen the other's edit.
        for(reverse in listOf(false,true)) {
            val root=if(reverse) taskId() else series.id
            val baseline=original.copy(series=listOf(series.copy(id=root)),tasks=original.tasks.map {
                it.copy(id="$root:${it.occurrence}",seriesId=root)
            })
            val changes=listOf(Triple(march8,"Redmi",1000L),Triple(march22,"Mac",2000L))
            for((day,title,time) in if(reverse) changes.reversed() else changes) {
                TaskStore.exclusive(context) { TaskStore.write(context,baseline) }
                val selected=baseline.tasks.single { it.day==day }
                TaskStore.change(context,null,authored=time,futureFrom=selected.id) {
                    it.saveTask(selected.copy(day=day+1,title=title,minute=1020),rule,future=true)
                }
                assertEquals(completed.completedAt,TaskStore.snapshot(context).tasks.single {
                    it.seriesId==root && it.occurrence==completed.occurrence
                }.completedAt)
            }
            val path=File(context.noBackupFilesDir,"tasks.db").absolutePath
            val reopened=Room.databaseBuilder(context,TaskDatabase::class.java,path).build()
            try {
                val db=reopened.openHelper.readableDatabase
                db.query("SELECT COUNT(*) FROM task_schedule_edits WHERE rootId=?",arrayOf(root)).use {
                    it.moveToFirst()
                    assertEquals("Both effective dates must survive Room reopen",2,it.getInt(0))
                }
                suspend fun titleOn(day:Long):String? {
                    val edit=reopened.dao().scheduleOn(root,day) ?: return null
                    val branch=taskJson.decodeFromString<TaskSeries>(requireNotNull(edit.replacement))
                    return taskJson.decodeFromString<TaskItem>(branch.template).title
                }
                val unfinished=reopened.dao().tasks().filter { it.completedAt==null }
                val onMarch24=reopened.dao().tasks().filter { it.day==march24 }
                assertEquals("Completion covers the later time on the same day",1,onMarch24.size)
                assertEquals(540,onMarch24.single().minute)
                assertEquals(123456L,onMarch24.single().completedAt)
                assertEquals(listOf("Redmi"),unfinished.filter { it.day==march22-1 }.map { it.title })
                assertEquals(listOf("Mac"),unfinished.filter { it.day==march22+1 }.map { it.title })
                // The new rule starts on the selected occurrence, even when its
                // first replacement occurrence is on the following day.
                assertTrue(unfinished.none { it.day==march22 })
                assertNull(titleOn(march8-1))
                assertEquals("Redmi",titleOn(march8))
                assertEquals("Redmi",titleOn(march22-1))
                assertEquals("Mac",titleOn(march22))
                assertEquals("Mac",titleOn(march22+1))
            } finally { reopened.close() }
        }
    }

    @Test fun subsequentFutureSchedulesKeepOneLogicalItemAndTheAuthoredInstant() = runBlocking {
        val day=LocalDate.now().plusDays(4).toEpochDay()
        val template=TaskItem(listId="tasks",title="Scheduled",day=day)
        val series=TaskSeries(taskId(),taskJson.encodeToString(template),taskJson.encodeToString(TaskRepeat()))
        TaskStore.change(context) { it.copy(series=listOf(series)).materialize() }
        suspend fun editBranch(seriesId:String, updatedDay:Long, time:Long): TaskScheduleEdit {
            val item=TaskStore.snapshot(context).tasks.single { it.seriesId==seriesId }
            TaskStore.change(context,null,authored=time,futureFrom=item.id) {
                it.saveTask(item.copy(day=updatedDay),TaskRepeat(unit=RepeatUnit.WEEKLY),future=true)
            }
            return requireNotNull(TaskDatabase.get(context).dao().scheduleEdit(series.id))
        }
        val earlier=editBranch(series.id,day+1,1000000)
        val later=editBranch(requireNotNull(earlier.replacementId),day+4,2000000)
        assertEquals(earlier.rootId,later.rootId)
        assertEquals(earlier.replacementId,later.fromSeries)
        assertEquals(later,later.latest(earlier))
        assertEquals(later,earlier.latest(later))
        val templateAfter=taskJson.decodeFromString<TaskSeries>(requireNotNull(later.replacement)).template
        assertEquals(day+4,taskJson.decodeFromString<TaskItem>(templateAfter).day)
        TaskStore.change(context) { it.materialize() }
        assertEquals(later,TaskDatabase.get(context).dao().scheduleEdit(series.id))
        try {
            editBranch(requireNotNull(later.replacementId),day+2,1500000)
            fail("An older schedule edit replaced a later one")
        } catch (_: IllegalStateException) {}
        assertEquals(later,TaskDatabase.get(context).dao().scheduleEdit(series.id))
        assertEquals(day+4,TaskStore.snapshot(context).tasks.single { it.seriesId==later.replacementId }.day)
    }

    @Test fun reminderDeliveryCannotReplaceAnAuthoredTaskWithItsLocalDeliveryState() = runBlocking {
        val id=taskId()
        val item=TaskItem(id=id,listId="tasks",title="Snoozed task",snoozedUntil=4102444800000)
        TaskStore.change(context,null,authored=123456789) { it.copy(tasks=listOf(item)) }
        val dao=TaskDatabase.get(context).dao()
        val before=requireNotNull(dao.authoredEdit(id))
        TaskStore.exclusive(context) { state ->
            TaskStore.write(context,state.copy(tasks=listOf(item.copy(notifiedAt=1000,snoozedUntil=null))))
        }
        val stored=requireNotNull(dao.authoredEdit(id))
        assertEquals(before,stored)
        assertEquals(123456789L,stored.utcMicros)
        val record=TaskDocument.parse(org.json.JSONObject(requireNotNull(stored.document)))
        assertEquals(item.snoozedUntil,record.task.snoozedUntil)
        assertNull(record.task.notifiedAt)
    }

    @Test fun newDatabaseAndReopenPreserveLauncherAndTaskData() = runBlocking {
        val launcher = ComferRepository.snapshot(context)
        val item = TaskItem(id = "persist", listId = "tasks", title = "Survives reopen", notes = "https://example.com", starred = true)
        TaskStore.change(context) { it.saveTask(item) }
        val reopened = Room.databaseBuilder(context, TaskDatabase::class.java, File(context.noBackupFilesDir, "tasks.db").absolutePath).build()
        try { assertEquals("Survives reopen", reopened.dao().tasks().single().title); assertTrue(reopened.dao().tasks().single().starred) } finally { reopened.close() }
        assertEquals(launcher, ComferRepository.snapshot(context))
        assertTrue(File(context.noBackupFilesDir, "tasks.db").isFile)
    }
    @Test fun concurrentAddsAndRepeatedCompletionDoNotLoseRows() = runBlocking {
        coroutineScope { (1..25).map { i -> async { TaskStore.change(context) { it.saveTask(TaskItem(id = "t$i", listId = "tasks", title = "Task $i")) } } }.awaitAll() }
        repeat(3) { TaskStore.change(context) { it.completeTask("t1", true) } }
        assertEquals(25, TaskStore.snapshot(context).tasks.size)
        assertEquals(1, TaskStore.snapshot(context).tasks.count { it.completedAt != null })
    }
    @Test fun invalidChangesAndAbortedRoomTransactionLeavePriorState() = runBlocking {
        TaskStore.change(context) { it.saveTask(TaskItem(id = "safe", listId = "tasks", title = "Keep")) }
        val before = TaskStore.snapshot(context)
        try { TaskStore.change(context) { it.copy(lists = emptyList()) }; fail("Must reject") } catch(_: IllegalArgumentException) { }
        val db = TaskDatabase.get(context)
        try { db.withTransaction { db.dao().clearTasks(); error("Injected failure after delete") } } catch(_: IllegalStateException) { }
        assertEquals(before, TaskStore.snapshot(context))
        assertEquals(before.tasks, db.dao().tasks())
    }
    @Test fun undoRestoresChildStatesAndKeepsUnrelatedEdits() = runBlocking {
        val parent = TaskItem(id = "p", listId = "tasks", title = "Parent")
        TaskStore.change(context) { it.copy(tasks = listOf(parent, parent.copy(id = "child", title = "Child", parentId = "p"))) }
        val token = TaskStore.change(context) { it.completeTask("p", true, true) }
        TaskStore.change(context) { it.saveTask(TaskItem(id = "other", listId = "tasks", title = "Later")) }
        TaskStore.undo(context, token)
        assertEquals(3, TaskStore.snapshot(context).tasks.size)
        assertTrue(TaskStore.snapshot(context).tasks.all { it.completedAt == null })
    }
    @Test fun undoNewSelectedListRestoresValidSelection() = runBlocking {
        val token = TaskStore.change(context) { it.copy(lists = it.lists + TaskList("work", "Work"), preferences = it.preferences.copy(selectedList = "work")) }
        TaskStore.undo(context, token)
        val restored = TaskStore.snapshot(context)
        restored.validate()
        assertEquals("tasks", restored.preferences.selectedList)
        assertEquals(1, restored.lists.size)
    }
    @Test fun actualArchiveRestoresListsSeriesAndFutureIntentWithoutOldDeliveryState() = runBlocking {
        val item = TaskItem(id = "future", listId = "tasks", title = "Future task", day = LocalDate.now().plusDays(5).toEpochDay(), minute = 630, starred = true)
        TaskStore.change(context) { it.saveTask(item, TaskRepeat(RepeatUnit.MONTHLY, count = 3)) }
        TaskStore.change(context) { it.copy(preferences = it.preferences.copy(swipeGuideShown = true, reorderGuideShown = true, listGuideShown = true)) }
        val expected = TaskStore.snapshot(context)
        val archive = File(context.cacheDir, "tasks-roundtrip.zip")
        try {
            val summary = BackupRestoreManager.createBackup(context, Uri.fromFile(archive), "en")
            assertEquals(expected.tasks.size, summary.taskCount)
            ZipFile(archive).use { zip -> assertTrue(zip.getInputStream(zip.getEntry("payload.json")).reader().readText().contains("Future task")) }
            TaskStore.change(context) { TaskSnapshot() }
            repeat(2) { BackupRestoreManager.restoreBackup(context, Uri.fromFile(archive)) }
            val restored = TaskStore.snapshot(context)
            assertTrue(restored.preferences.swipeGuideShown && restored.preferences.reorderGuideShown && restored.preferences.listGuideShown)
            assertEquals(expected.lists, restored.lists)
            assertEquals(expected.series, restored.series)
            assertEquals(expected.tasks.map { it.title }, restored.tasks.map { it.title })
            assertTrue(restored.tasks.all { reminderAt(it, restored.preferences) != null })
            assertTrue(restored.tasks.all { it.version > expected.tasks.first().version })
        } finally { archive.delete() }
    }
    @Test fun journalRecoveryRestoresTasksAlongsideLauncher() = runBlocking {
        val room = ComferRepository.snapshot(context)
        val previousSettings = PreferenceManager.snapshotForBackup()
        val before = TaskSnapshot(tasks = listOf(TaskItem(id = "recover", listId = "tasks", title = "Recovered")))
        // Use a real archive payload to obtain the launcher's portable Room representation.
        val archive = File(context.cacheDir, "tasks-journal.zip")
        try {
            BackupRestoreManager.createBackup(context, Uri.fromFile(archive), "en")
            val payload = ZipFile(archive).use { zip -> taskJson.decodeFromString<BackupPayload>(zip.getInputStream(zip.getEntry("payload.json")).reader().readText()) }
            File(context.filesDir, "backup_restore_journal.json").writeText(taskJson.encodeToString(RestoreJournal(previousSettings, payload.room, tasks = before)))
            BackupRestoreManager.recoverInterruptedRestore(context)
            assertEquals(before, TaskStore.snapshot(context))
            assertEquals(room, ComferRepository.snapshot(context))
        } finally { archive.delete() }
    }
    @Test fun missingSectionPreservesTasksAndExplicitEmptyReplacesThem() = runBlocking {
        val archive = File(context.cacheDir, "tasks-compat.zip")
        try {
            BackupRestoreManager.createBackup(context, Uri.fromFile(archive), "en")
            val (manifest, payload) = ZipFile(archive).use { zip ->
                taskJson.decodeFromString<BackupManifest>(zip.getInputStream(zip.getEntry("manifest.json")).reader().readText()) to
                    taskJson.decodeFromString<BackupPayload>(zip.getInputStream(zip.getEntry("payload.json")).reader().readText())
            }
            val attachments = ZipFile(archive).use { zip -> zip.entries().asSequence().filter { !it.isDirectory && it.name !in setOf("manifest.json", "payload.json") }.associate { it.name to zip.getInputStream(it).use { stream -> stream.readBytes() } } }
            fun rewrite(value: BackupPayload) {
                val bytes = taskJson.encodeToString(value).toByteArray()
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
                ZipOutputStream(archive.outputStream()).use { zip ->
                    zip.putNextEntry(ZipEntry("manifest.json")); zip.write(taskJson.encodeToString(manifest.copy(payloadSha256 = hash)).toByteArray()); zip.closeEntry()
                    zip.putNextEntry(ZipEntry("payload.json")); zip.write(bytes); zip.closeEntry()
                    attachments.forEach { (name, content) -> zip.putNextEntry(ZipEntry(name)); zip.write(content); zip.closeEntry() }
                }
            }
            TaskStore.change(context) { it.saveTask(TaskItem(id = "keep", listId = "tasks", title = "Keep me")) }
            rewrite(payload.copy(tasks = null))
            assertNull(BackupRestoreManager.inspectBackup(context, Uri.fromFile(archive)).taskCount)
            BackupRestoreManager.restoreBackup(context, Uri.fromFile(archive))
            assertEquals("Keep me", TaskStore.snapshot(context).tasks.single().title)
            rewrite(payload.copy(tasks = TaskSnapshot()))
            assertEquals(0, BackupRestoreManager.inspectBackup(context, Uri.fromFile(archive)).taskCount)
            BackupRestoreManager.restoreBackup(context, Uri.fromFile(archive))
            assertTrue(TaskStore.snapshot(context).tasks.isEmpty())
            rewrite(payload.copy(tasks = TaskSnapshot(lists = emptyList())))
            try { BackupRestoreManager.restoreBackup(context, Uri.fromFile(archive)); fail("Invalid archive accepted") } catch(_: InvalidBackupException) { }
            assertTrue(TaskStore.snapshot(context).tasks.isEmpty())
        } finally { archive.delete() }
    }
    @Test fun deliverySnoozeAndStaleActionAreIdempotentOnDevice() = runBlocking {
        val item = TaskItem(id = "reminder", listId = "tasks", title = "Synthetic reminder", snoozedUntil = System.currentTimeMillis() - 1, day = LocalDate.now().minusDays(1).toEpochDay())
        TaskStore.change(context) { it.saveTask(item) }
        TaskReminders.reconcile(context)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        withTimeout(3000) { while(manager.activeNotifications.none { it.tag == "tasks-summary" }) delay(50) }
        // The persisted date changed at first save; set due snooze in a separate mutation.
        TaskStore.change(context) { it.copy(tasks = it.tasks.map { task -> task.copy(snoozedUntil = System.currentTimeMillis() - 1, notifiedAt = null, version = task.version + 1) }) }
        TaskReminders.reconcile(context)
        val delivered = TaskStore.snapshot(context).tasks.single()
        assertNotNull(delivered.notifiedAt)
        withTimeout(3000) { while(manager.activeNotifications.none { it.tag == "task:reminder:${delivered.version}" }) delay(50) }
        TaskReminders.act(context, delivered.id, delivered.version, "SNOOZE", 30)
        val snoozed = TaskStore.snapshot(context).tasks.single()
        assertTrue(snoozed.snoozedUntil!! > System.currentTimeMillis())
        // NotificationManager cancellation is processed asynchronously by the system.
        withTimeout(3000) { while(manager.activeNotifications.any { it.tag?.startsWith("task:reminder:") == true }) delay(50) }
        TaskReminders.act(context, delivered.id, delivered.version, "COMPLETE")
        assertNull(TaskStore.snapshot(context).tasks.single().completedAt)
        TaskReminders.act(context, snoozed.id, snoozed.version, "COMPLETE")
        assertNotNull(TaskStore.snapshot(context).tasks.single().completedAt)
    }
    @Test fun versionOneMigrationKeepsExistingListsAndTasks() = runBlocking {
        val file = File(context.cacheDir, "tasks-migration.db")
        file.delete()
        val schema = org.json.JSONObject(InstrumentationRegistry.getInstrumentation().context.assets.open("com.jeerovan.comfer.tasks.TaskDatabase/1.json").reader().readText()).getJSONObject("database")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for(i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
            }
            db.execSQL("INSERT INTO task_lists VALUES ('tasks','Keep this list',0)")
            db.execSQL("INSERT INTO task_preferences VALUES (1,'tasks',540,1,1,'today',0,'manual',12)")
            db.version = 1
        }
        val migrated = Room.databaseBuilder(context, TaskDatabase::class.java, file.absolutePath).addMigrations(TaskDatabase.MIGRATION_1_2, TaskDatabase.MIGRATION_2_3, TaskDatabase.MIGRATION_3_4, TaskDatabase.MIGRATION_4_5, TaskDatabase.MIGRATION_5_6, TaskDatabase.MIGRATION_6_7, TaskDatabase.MIGRATION_7_8, TaskDatabase.MIGRATION_8_9).build()
        try {
            assertEquals("Keep this list", migrated.dao().lists().single().name)
            assertEquals(12L, migrated.dao().preferences()!!.revision)
            assertFalse(migrated.dao().preferences()!!.guidanceDismissed)
            assertFalse(migrated.dao().preferences()!!.swipeGuideShown)
            assertFalse(migrated.dao().preferences()!!.reorderGuideShown)
            assertFalse(migrated.dao().preferences()!!.listGuideShown)
        } finally { migrated.close(); file.delete() }
    }
    @Test fun versionTwoMigrationPreservesDataAndAddsUnseenGuides() = runBlocking {
        val file = File(context.cacheDir, "tasks-migration-two.db")
        file.delete()
        val schema = org.json.JSONObject(InstrumentationRegistry.getInstrumentation().context.assets.open("com.jeerovan.comfer.tasks.TaskDatabase/2.json").reader().readText()).getJSONObject("database")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for(i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
            }
            db.execSQL("INSERT INTO task_lists VALUES ('tasks','Retained',0)")
            db.execSQL("INSERT INTO task_preferences VALUES (1,'tasks',615,1,0,'today',0,'manual',42,1)")
            db.version = 2
        }
        val migrated = Room.databaseBuilder(context, TaskDatabase::class.java, file.absolutePath).addMigrations(TaskDatabase.MIGRATION_2_3, TaskDatabase.MIGRATION_3_4, TaskDatabase.MIGRATION_4_5, TaskDatabase.MIGRATION_5_6, TaskDatabase.MIGRATION_6_7, TaskDatabase.MIGRATION_7_8, TaskDatabase.MIGRATION_8_9).build()
        try {
            assertEquals("Retained", migrated.dao().lists().single().name)
            val prefs = migrated.dao().preferences()!!
            assertEquals(615, prefs.defaultMinute)
            assertEquals(42L, prefs.revision)
            assertTrue(prefs.guidanceDismissed)
            assertFalse(prefs.swipeGuideShown || prefs.reorderGuideShown || prefs.listGuideShown)
        } finally { migrated.close(); file.delete() }
    }
    @Test fun versionThreeMigrationKeepsExistingGuideProgress() = runBlocking {
        val file = File(context.cacheDir, "tasks-migration-three.db")
        file.delete()
        val schema = org.json.JSONObject(InstrumentationRegistry.getInstrumentation().context.assets.open("com.jeerovan.comfer.tasks.TaskDatabase/3.json").reader().readText()).getJSONObject("database")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for(i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
            }
            db.execSQL("INSERT INTO task_lists VALUES ('tasks','Retained',0)")
            db.execSQL("INSERT INTO task_preferences VALUES (1,'tasks',615,1,0,'today',0,'manual',42,1,1,1)")
            db.version = 3
        }
        val migrated = Room.databaseBuilder(context, TaskDatabase::class.java, file.absolutePath).addMigrations(TaskDatabase.MIGRATION_3_4, TaskDatabase.MIGRATION_4_5, TaskDatabase.MIGRATION_5_6, TaskDatabase.MIGRATION_6_7, TaskDatabase.MIGRATION_7_8, TaskDatabase.MIGRATION_8_9).build()
        try {
            assertEquals("Retained", migrated.dao().lists().single().name)
            val prefs = migrated.dao().preferences()!!
            assertEquals(615, prefs.defaultMinute)
            assertEquals(42L, prefs.revision)
            assertTrue(prefs.guidanceDismissed)
            assertTrue(prefs.swipeGuideShown && prefs.reorderGuideShown)
            assertFalse(prefs.listGuideShown)
        } finally { migrated.close(); file.delete() }
    }
    @Test fun versionEightScheduleKeepsItsPayloadWithoutGuessingAStartDate() = runBlocking {
        val file=File(context.cacheDir,"tasks-legacy-eight.db")
        file.delete()
        val entities=InstrumentationRegistry.getInstrumentation().context.assets
            .open("com.jeerovan.comfer.tasks.TaskDatabase/8.json").bufferedReader().use {
                org.json.JSONObject(it.readText()).getJSONObject("database").getJSONArray("entities")
            }
        val mutation=taskId()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file,null).use { old ->
            for(index in 0 until entities.length()) {
                val entity=entities.getJSONObject(index)
                old.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}",entity.getString("tableName")))
            }
            old.execSQL("INSERT INTO task_schedule_edits VALUES(?,?,?,?,?,?,?)",
                arrayOf("root","original",2,mutation,1234567,"replacement","preserved"))
            old.version=8
        }
        val db=Room.databaseBuilder(context,TaskDatabase::class.java,file.absolutePath)
            .addMigrations(TaskDatabase.MIGRATION_8_9).build()
        try {
            val old=requireNotNull(db.dao().scheduleEdit("root"))
            assertEquals(mutation,old.mutation)
            assertEquals(1234567L,old.utcMicros)
            assertEquals("preserved",old.replacement)
            assertNull(old.effectiveDay)
            assertNull(db.dao().scheduleOn("root",25000))
        } finally { db.close();file.delete() }
    }

    @Test fun versionFourKeepsExistingTaskAndSortWithoutInventingAnEditOrDragTime() = runBlocking {
        val file=File(context.cacheDir,"tasks-legacy-four.db")
        file.delete()
        val schema=org.json.JSONObject(InstrumentationRegistry.getInstrumentation().context.assets
            .open("com.jeerovan.comfer.tasks.TaskDatabase/4.json").reader().readText()).getJSONObject("database")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file,null).use { old ->
            val rows=schema.getJSONArray("entities")
            for(index in 0 until rows.length()) {
                val row=rows.getJSONObject(index)
                old.execSQL(row.getString("createSql").replace("\${TABLE_NAME}",row.getString("tableName")))
            }
            old.execSQL("INSERT INTO task_lists VALUES('tasks','Existing list',0)")
            old.execSQL("INSERT INTO task_preferences VALUES(1,'tasks',540,1,1,'today',1,'date',12,0,1,1,0)")
            old.execSQL("""INSERT INTO tasks(id,listId,title,notes,starred,reminder,position,createdAt,updatedAt,occurrence,version)
                VALUES('legacy','tasks','Existing task','Description',1,1,5,90,100,0,3)""")
            old.version=4
        }
        val migrated=Room.databaseBuilder(context,TaskDatabase::class.java,file.absolutePath)
            .addMigrations(TaskDatabase.MIGRATION_4_5,TaskDatabase.MIGRATION_5_6,TaskDatabase.MIGRATION_6_7, TaskDatabase.MIGRATION_7_8, TaskDatabase.MIGRATION_8_9).build()
        try {
            val dao=migrated.dao()
            assertEquals("date",dao.preferences()?.sort)
            val task=dao.tasks().single()
            assertEquals("Existing task",task.title)
            assertEquals(5,task.position)
            assertTrue(task.starred)
            assertEquals(100L,task.updatedAt)
            assertNull(dao.authoredEdit(task.id))
            assertTrue(dao.orderIntents().isEmpty())
        } finally { migrated.close();file.delete() }
    }

    @Test fun largeSnapshotPersistsWithoutLosingOrderOrNotes() = runBlocking {
        val rows = (0 until 2500).map { i -> TaskItem(id = "bulk:$i", listId = "tasks", title = "Task $i", notes = "Offline note $i", position = i) }
        TaskStore.change(context) { it.copy(tasks = rows) }
        val persisted = TaskDatabase.get(context).dao().tasks()
        assertEquals(2500, persisted.size)
        assertEquals("Offline note 2499", persisted.last().notes)
        assertEquals((0 until 2500).toList(), persisted.map { it.position })
    }
    @Test fun taskWriteFailureRollsBackAllStores() = runBlocking {
        val archive = File(context.cacheDir, "task-failure.zip")
        val db = TaskDatabase.get(context)
        try {
            TaskStore.change(context) { it.saveTask(TaskItem(id = "reject", listId = "tasks", title = "Reject restore")) }
            BackupRestoreManager.createBackup(context, Uri.fromFile(archive), "en")
            TaskStore.change(context) { TaskSnapshot(tasks = listOf(TaskItem(id = "keep", listId = "tasks", title = "Keep"))) }
            val before = TaskStore.snapshot(context)
            val settings = PreferenceManager.snapshotForBackup()
            val room = ComferRepository.snapshot(context)
            val notification = com.jeerovan.comfer.notifications.NotificationPreferences.withBackupAccess(context) { snapshot() }
            db.openHelper.writableDatabase.execSQL("CREATE TEMP TRIGGER reject_task_restore BEFORE INSERT ON tasks WHEN NEW.title='Reject restore' BEGIN SELECT RAISE(ABORT,'Injected task write failure'); END")
            try { BackupRestoreManager.restoreBackup(context, Uri.fromFile(archive)); fail("Failed write accepted") } catch(_: android.database.sqlite.SQLiteException) { }
            assertEquals(before, TaskStore.snapshot(context))
            assertEquals(settings, PreferenceManager.snapshotForBackup())
            assertEquals(room, ComferRepository.snapshot(context))
            assertEquals(notification, com.jeerovan.comfer.notifications.NotificationPreferences.withBackupAccess(context) { snapshot() })
            assertFalse(File(context.filesDir, "backup_restore_journal.json").exists())
        } finally { db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS reject_task_restore"); archive.delete() }
    }
    @Test fun futureAlarmActuallyDeliversWithoutForegroundActivity() = runBlocking {
        org.junit.Assume.assumeTrue(TaskReminders.exactAllowed(context) && TaskReminders.notificationsAllowed(context))
        // Simulate an alarm token created by a pre-v54 installation. Extras-only
        // updates must not leave its background-priority Intent in use.
        val legacy = android.app.PendingIntent.getBroadcast(context, 4211,
            android.content.Intent(context, TaskReminderReceiver::class.java).setAction("comfer.tasks.ALARM"),
            android.app.PendingIntent.FLAG_CANCEL_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
        val task = TaskItem(id = "alarm-probe", listId = "tasks", title = "Synthetic alarm probe", day = LocalDate.now().toEpochDay(), snoozedUntil = System.currentTimeMillis() + 5000)
        TaskStore.change(context) { it.copy(tasks = listOf(task)) }
        TaskReminders.reconcile(context)
        assertThrows(android.app.PendingIntent.CanceledException::class.java) { legacy.send() }
        withTimeout(45000) { while(TaskStore.snapshot(context).tasks.single().notifiedAt == null) delay(250) }
        assertTrue(context.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any { it.tag?.startsWith("task:alarm-probe:") == true })
    }
    @Test fun scheduledDateTimeNotificationCompleteButtonPersistsCompletion() = runBlocking {
        assertTrue("Exact alarm access required for this delivery test", TaskReminders.exactAllowed(context))
        assertTrue("Notification posting must be enabled for this test", TaskReminders.notificationsAllowed(context))
        val zone = java.time.ZoneId.systemDefault()
        var due = java.time.ZonedDateTime.now(zone).plusMinutes(1).withSecond(0).withNano(0)
        if(due.toInstant().toEpochMilli() < System.currentTimeMillis() + 3000) due = due.plusMinutes(1)
        val item = TaskItem(id = "date-time-button", listId = "tasks", title = "Scheduled date/time test", day = due.toLocalDate().toEpochDay(), minute = due.hour * 60 + due.minute)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        TaskStore.change(context) { it.saveTask(item) }
        TaskReminders.reconcile(context)
        assertNull(TaskStore.snapshot(context).tasks.single().snoozedUntil)
        assertNull(TaskStore.snapshot(context).tasks.single().notifiedAt)
        assertFalse(manager.activeNotifications.any { it.tag?.startsWith("task:${item.id}:") == true })
        // Wait for AlarmManager/receiver; do not trigger reconciliation at delivery time.
        withTimeout(90000) { while(manager.activeNotifications.none { it.tag?.startsWith("task:${item.id}:") == true }) delay(200) }
        val notification = manager.activeNotifications.single { it.tag?.startsWith("task:${item.id}:") == true }.notification
        assertEquals(item.title, notification.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertTrue(System.currentTimeMillis() >= due.toInstant().toEpochMilli())
        val complete = notification.actions.single { it.title.toString() == context.getString(R.string.tasks_complete) }
        complete.actionIntent.send()
        withTimeout(10000) { while(TaskStore.snapshot(context).tasks.single().completedAt == null || manager.activeNotifications.any { it.tag?.startsWith("task:${item.id}:") == true }) delay(100) }
        val completed = TaskStore.snapshot(context).tasks.single()
        assertNotNull(completed.completedAt)
        assertEquals(completed, TaskDatabase.get(context).dao().tasks().single())
        assertNull(reminderAt(completed, TaskStore.snapshot(context).preferences))
        complete.actionIntent.send()
        delay(500)
        assertEquals(completed, TaskStore.snapshot(context).tasks.single())
    }

}

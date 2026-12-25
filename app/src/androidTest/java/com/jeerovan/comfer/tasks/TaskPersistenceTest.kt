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
        check(context.packageName.endsWith(".notificationtest") ||
            (context.packageName.endsWith(".privacyqa") &&
                InstrumentationRegistry.getArguments().getString("storageUpgrade") == "yes"))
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
        val reopened = TaskStorage.open(context)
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

    @Test fun listDeletionSurvivesLostReceiptAndPreservesOnlyLaterTasks() = listDeletionRace(false)
    @Test fun concurrentFinalListDeletesProduceOneFreshEmptyList() = listDeletionRace(true)

    @Test fun laterSubtaskKeepsParentButNotEarlierSibling() = listDeletionRace(false, localFamily = true)

    @Test fun moveRemovalMergesOlderRemoteTasksAndKeepsLaterTasksInWork() =
        listDeletionRace(false, moving = true)

    @Test fun earlierOfflineTaskFollowsIncomingMoveAndLaterOneRestoresWork() =
        listDeletionRace(false, receivingMove = true)

    @Test fun moveSeparatesRemoteChildrenBeforeReceiptReplay() =
        listDeletionRace(false, moving = true, split = true)

    @Test fun incomingMoveSeparatesLocalChildren() =
        listDeletionRace(false, receivingMove = true, split = true)

    @Test fun incomingMoveRestoresOnlyEditedSharedChild() =
        listDeletionRace(false, receivingMove = true, split = true, shared = true)

    @Test fun parentEditedAfterMoveKeepsOriginalIdInWork() =
        listDeletionRace(false, receivingMove=true, split=true, shared=true, parentEdit=true)

    @Test fun remoteParentEditBeforeMoveReceiptKeepsEarlierChildrenInDestination() =
        listDeletionRace(false, moving=true, split=true, parentEdit=true)

    @Test fun movedChildAlreadyKnownWhenParentEditArrives() =
        listDeletionRace(false,moving=true,split=true,parentEdit=true,shared=true)

    @Test fun largeTaskFamilyAndMoveResumeOnlyAfterLastPart() =
        listDeletionRace(false,large=true)

    @Test fun recurringListMoveSeparatesLaterOccurrenceAndPreservesCompletion() =
        listDeletionRace(false,moving=true,recurring=true,split=true)

    @Test fun recurringListMoveRetainsProjectedDaysThroughRetry() =
        listDeletionRace(false,moving=true,recurring=true)

    @Test fun laterRemoteCompletionRetainsOneSuccessor() =
        listDeletionRace(false,localCompletion=100)

    @Test fun laterLocalCompletionRetainsOneSuccessorAfterRetry() =
        listDeletionRace(false,localCompletion=300)

    @Test fun returningFamilyReopensOnlyItsOwnChildOrder() =
        listDeletionRace(false, roundTrip = true)

    @Test fun laterChildFollowsIncomingParentMove() =
        listDeletionRace(false, roundTrip = true, childRace = "move")

    @Test fun incomingLaterChildFollowsLocalParentMove() =
        listDeletionRace(false, roundTrip = true, childRace = "child")

    private fun listDeletionRace(deleteBoth: Boolean, localFamily: Boolean = false, moving: Boolean = false,
                                 receivingMove: Boolean = false, split: Boolean = false, shared: Boolean = false, parentEdit: Boolean = false, recurring: Boolean = false, large: Boolean = false,
                                 roundTrip: Boolean = false, localCompletion: Long? = null, childRace: String? = null) = runBlocking {
        val scope = EnrollmentScope("qa",taskId(),taskId(),null)
        val slot = "list-test-" + taskId()
        val key = ByteArray(32) { it.toByte() }
        val work = taskId()
        val dao = TaskDatabase.get(context).dao()
        val history = mutableListOf<org.json.JSONObject>()
        var frozen: String? = null
        var ready = false
        var parentReady = false
        val staged = mutableMapOf<String,MutableList<String>>()
        fun group(op: String, rows: List<org.json.JSONObject>) {
            history += org.json.JSONObject().put("operationId", op).put("members", org.json.JSONArray(
                rows.map { org.json.JSONObject(it.toString()).put("revision", (it.getString("baseRevision").toLong()+1).toString()) }))
        }
        val setup = taskId()
        group(setup, listOf(TaskList("tasks","Tasks"), TaskList(work,"Work")).map {
            EnrollmentCrypto.taskCollectionMember(scope,"task-list",it.collectionDocument(),setup,0,key,key)
        })
        fun latest(wire: String) = history.asReversed().firstNotNullOfOrNull { op ->
            val members = op.getJSONArray("members")
            (0 until members.length()).map { members.getJSONObject(it) }.firstOrNull { it.getString("id")==wire }
        }
        fun request(route:String, body:org.json.JSONObject):org.json.JSONObject {
            val result = org.json.JSONObject().put("version",1).put("generation",scope.generation)
            if (body.has("bootstrapId")) result.put("bootstrapId",body.getString("bootstrapId"))
            when (route) {
                "sync/bootstrap/start" -> result.put("cursor","first")
                "sync/bootstrap/page" -> result.put("nextCursor","end").put("complete",true).put("entries",org.json.JSONArray())
                "sync/bootstrap/complete" -> result.put("cursor",org.json.JSONObject.NULL)
                "sync/feed" -> {
                    val i = if(body.isNull("cursor")) 0 else history.indexOfFirst { it.getString("operationId")==body.getString("cursor") }+1
                    val next = history.getOrNull(i)
                    result.put("cursor",next?.getString("operationId") ?: body.get("cursor")).put("hasMore",i+1<history.size)
                        .put("groups",org.json.JSONArray(listOfNotNull(next))).put("taskDeletionReady",true).put("taskListsReady",true)
                        .put("taskListDeletionReady",ready && body.getInt("taskSchemaVersion") >= 4)
                        .put("taskFamiliesReady",ready && body.getInt("taskSchemaVersion") >= 5)
                        .put("taskListMoveReady",ready && body.getInt("taskSchemaVersion") >= 6)
                        .put("taskBatchReady",parentReady && body.getInt("taskSchemaVersion") >= 9)
                        .put("taskSeriesMoveReady",parentReady && body.getInt("taskSchemaVersion") >= 8)
                        .put("taskParentMoveReady",parentReady && body.getInt("taskSchemaVersion") >= 7)
                }
                "sync/state" -> {
                    check(roundTrip)
                    val ids=body.getJSONArray("identities")
                    result.put("entities",org.json.JSONArray(List(ids.length()) {
                        val order=ids.getJSONObject(it)
                        assertEquals("task-order",order.getString("kind"))
                        requireNotNull(latest(order.getString("id")))
                    }))
                }
                "sync/operations" -> {
                    assertTrue(ready)
                    if (roundTrip) {
                        val items=body.getJSONArray("members")
                        val all=List(items.length()) { items.getJSONObject(it) }
                        var returning=false
                        for (m in all) {
                            val old=latest(m.getString("id"))
                            if ((old?.getString("revision") ?: "0")!=m.getString("baseRevision"))
                                throw BillingResponse(409,"stale_revision")
                            if (old?.getString("action")=="delete") {
                                assertEquals("task-order",m.getString("kind"))
                                returning=true
                            }
                        }
                        val op=body.getString("operationId")
                        group(op,all)
                        if (returning) history.last().put("returnsTaskOrder",true)
                        return result.put("operationId",op).put("members",history.last().getJSONArray("members"))
                    }
                    if (large) {
                        assertEquals(9,body.getInt("taskSchemaVersion"))
                        assertTrue(parentReady)
                        val op=body.getString("operationId")
                        val batch=body.getJSONObject("batch")
                        val index=batch.getInt("index")
                        val bytes=batch.getString("bytes")
                        val digest=MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it) }
                        assertEquals(batch.getJSONArray("hashes").getString(index),digest)
                        val parts=staged.getOrPut(op) { mutableListOf() }
                        result.put("operationId",op)
                        if (index<parts.size) {
                            assertEquals(bytes,parts[index])
                            if (parts.size==1) return result.put("nextPart",1)
                            return result.put("members",history.last().getJSONArray("members"))
                        }
                        assertEquals(parts.size,index)
                        parts.add(bytes)
                        if (index==0) throw java.io.IOException("Lost part acknowledgement")
                        val buffer=java.io.ByteArrayOutputStream()
                        for (part in parts) buffer.write(android.util.Base64.decode(part,android.util.Base64.URL_SAFE))
                        val members=org.json.JSONArray(buffer.toString("UTF-8"))
                        assertEquals(batch.getInt("count"),members.length())
                        assertTrue(members.length()>128)
                        group(op,List(members.length()) { members.getJSONObject(it) })
                        history.last().put("memberCount",members.length())
                        throw java.io.IOException("Lost commit receipt")
                    }
                    if (receivingMove && !(parentEdit && parentReady)) {
                        val op = body.getString("operationId")
                        val members = body.getJSONArray("members")
                        group(op,List(members.length()) { members.getJSONObject(it) })
                        return result.put("operationId",op).put("members",history.last().getJSONArray("members"))
                    }
                    assertEquals(if (localCompletion!=null) 3 else if (recurring) 8 else if (moving) 6 else if (parentEdit) 7 else if (localFamily) 5 else 4,body.getInt("taskSchemaVersion"))
                    val members = body.getJSONArray("members")
                    val op = body.getString("operationId")
                    if (frozen == null) {
                        frozen = body.toString()
                        group(op, List(members.length()) { members.getJSONObject(it) })
                        throw java.io.IOException("Lost list receipt")
                    }
                    assertTrue("Replay must be identical", frozen == body.toString())
                    result.put("operationId", op).put("members",history.last().getJSONArray("members"))
                }
                else -> error("Unexpected route")
            }
            return result
        }
        suspend fun transfer() = LauncherTaskTransfer(context,scope,slot,key,key,::request,{ block->runBlocking { block() } }).run()
        try {
            transfer()
            if (roundTrip) {
                ready=true
                parentReady=true
                val root=TaskItem(listId=work,title="Parent")
                val child=TaskItem(listId=work,title="Open",parentId=root.id)
                val done=child.copy(id=taskId(),title="Done",completedAt=1L)
                TaskStore.change(context,null,authored=100L) { it.copy(tasks=listOf(root,child,done)) }
                transfer()
                if (childRace != null) {
                    val op=taskId()
                    val changes=mutableListOf<org.json.JSONObject>()
                    if (childRace == "move") {
                        TaskStore.change(context,null,authored=300L) { s ->
                            s.saveTask(s.tasks.single { it.id==child.id }.copy(title="Edited"))
                        }
                        for (h in dao.replicaHeads(slot)) {
                            val doc=org.json.JSONObject(h.document)
                            if (h.kind=="task") {
                                val item=TaskDocument.parse(doc).task.copy(listId="tasks")
                                val moved=TaskDocument(item,com.jeerovan.comfer.notes.NoteEdit(200L,taskId()))
                                changes += EnrollmentCrypto.taskMember(scope,moved,op,h.revision,key,key)
                            } else if (h.kind=="task-order") {
                                if (doc.isNull("parentId")) {
                                    val empty=org.json.JSONObject(h.document).put("members",org.json.JSONArray())
                                    changes += EnrollmentCrypto.taskCollectionMember(scope,h.kind,empty,op,h.revision,key,key)
                                } else {
                                    changes += org.json.JSONObject().put("kind",h.kind).put("id",h.wire)
                                        .put("action","delete").put("baseRevision",h.revision.toString()).put("parents",org.json.JSONArray())
                                }
                                doc.put("listId","tasks").put("id",org.json.JSONArray(h.logicalId).put(0,"tasks").toString())
                                changes += EnrollmentCrypto.taskCollectionMember(scope,h.kind,doc,op,0,key,key)
                            }
                        }
                    } else {
                        TaskStore.change(context,null,authored=200L) { s ->
                            s.saveTask(s.tasks.single { it.id==root.id }.copy(listId="tasks"))
                        }
                        val edited=TaskDocument(child.copy(title="Edited"),com.jeerovan.comfer.notes.NoteEdit(300L,taskId()))
                        changes += EnrollmentCrypto.taskMember(scope,edited,op,1,key,key)
                    }
                    group(op,changes)
                    val count=history.size
                    transfer()
                    transfer()
                    val tasks=dao.tasks()
                    assertEquals(setOf(root.id,child.id,done.id),tasks.map { it.id }.toSet())
                    assertTrue(tasks.all { it.listId=="tasks" && (it.id==root.id || it.parentId==root.id) })
                    assertEquals("Edited",tasks.single { it.id==child.id }.title)
                    assertEquals(1L,tasks.single { it.id==done.id }.completedAt)
                    assertEquals(count+1,history.size)
                    val accepted=dao.replicaHeads(slot).single { it.kind=="task" && it.localId==child.id }
                    val doc=TaskDocument.parse(org.json.JSONObject(accepted.document))
                    assertEquals("tasks",doc.task.listId)
                    assertEquals("Edited",doc.task.title)
                    assertEquals(300L,doc.edit.utcMicros)
                    assertNull(dao.replicaState().single { it.scope==slot }.packet)
                    for (task in tasks) assertNull(dao.authoredEdit(task.id))
                    return@runBlocking
                }
                for ((dest,time) in listOf("tasks" to 200L,work to 300L)) {
                    val count=history.size
                    TaskStore.change(context,null,authored=time) { state ->
                        state.saveTask(state.tasks.single { it.id==root.id }.copy(listId=dest))
                    }
                    transfer()
                    assertEquals(count+1,history.size)
                    val tasks=dao.tasks()
                    assertEquals(3,tasks.size)
                    assertTrue(tasks.all { it.listId==dest && (it.id==root.id || it.parentId==root.id) })
                    assertEquals(1L,tasks.single { it.id==done.id }.completedAt)
                    assertNull(dao.replicaState().single { it.scope==slot }.packet)
                    for (task in tasks) assertNull(dao.authoredEdit(task.id))
                }
                assertTrue(history.last().getBoolean("returnsTaskOrder"))
                return@runBlocking
            }
            if (localCompletion!=null) {
                val day=LocalDate.now().plusDays(7).toEpochDay()
                val template=TaskItem(listId=work,title="Water plants",day=day)
                val def=TaskSeries(taskId(),taskJson.encodeToString(template),taskJson.encodeToString(TaskRepeat(count=3)))
                val create=taskId()
                group(create,listOf(EnrollmentCrypto.taskCollectionMember(scope,"task-series",
                    com.jeerovan.comfer.TaskSeriesDocument(def.id,def,null).json(),create,0,key,key)))
                transfer()
                val first=dao.tasks().single()
                TaskStore.change(context,null,authored=localCompletion) { it.completeTask(first.id,true) }
                val completion=dao.tasks().single { it.id==first.id }.completedAt
                assertNotNull(completion)
                val peer=TaskDocument(first.copy(completedAt=200L),com.jeerovan.comfer.notes.NoteEdit(200,taskId()))
                val op=taskId()
                val order=org.json.JSONObject().put("version",1).put("id",peer.groupId).put("listId",work)
                    .put("parentId",org.json.JSONObject.NULL).put("completed",true).put("edit",org.json.JSONObject.NULL)
                    .put("members",org.json.JSONArray(listOf(first.id)))
                group(op,listOf(EnrollmentCrypto.taskMember(scope,peer,op,0,key,key),
                    EnrollmentCrypto.taskCollectionMember(scope,"task-order",order,op,0,key,key)))
                ready=true
                if (localCompletion>200) {
                    try { transfer(); fail("Expected lost receipt") } catch (_:java.io.IOException) {}
                }
                transfer()
                transfer()
                val rows=dao.tasks()
                assertEquals(2,rows.size)
                assertEquals(if (localCompletion>200) completion else 200L,rows.single { it.id==first.id }.completedAt)
                val next=rows.single { it.completedAt==null }
                assertEquals("${def.id}:1",next.id)
                assertEquals(day+1,next.day)
                assertEquals(if(localCompletion>200) 4 else 3,history.size)
                assertNull(dao.authoredEdit(first.id))
                assertNull(dao.replicaState().single().packet)
                return@runBlocking
            }
            if (large) {
                val root=TaskItem(listId=work,title="Family")
                val tasks=listOf(root)+List(126) { TaskItem(listId=work,title="Child $it",parentId=root.id,position=it) }
                TaskStore.change(context,null,authored=100) { it.copy(tasks=tasks) }
                ready=true
                for (n in 1..2) {
                    parentReady=false
                    if (n==2) TaskStore.change(context,null,authored=200) { it.moveList(work,"tasks",true) }
                    transfer()
                    assertEquals(n,history.size)
                    parentReady=true
                    try { transfer(); fail("Missing part") } catch (_:java.io.IOException) {}
                    assertEquals(n,history.size)
                    try { transfer(); fail("Missing commit") } catch (_:java.io.IOException) {}
                    assertEquals(n+1,history.size)
                    transfer()
                    transfer()
                    assertEquals(n+1,history.size)
                    assertNull(dao.replicaState().single().packet)
                    assertEquals(tasks.map { it.id }.toSet(),dao.tasks().map { it.id }.toSet())
                }
                assertTrue(dao.tasks().all { it.listId=="tasks" })
                assertEquals(126,dao.tasks().count { it.parentId==root.id })
                return@runBlocking
            }
            if (recurring) {
                val template=TaskItem(listId=work,title="Daily",day=20000L)
                val series=TaskSeries(taskId(),taskJson.encodeToString(template),taskJson.encodeToString(TaskRepeat(count=3)))
                val op=taskId()
                group(op,listOf(EnrollmentCrypto.taskCollectionMember(scope,"task-series",
                    com.jeerovan.comfer.TaskSeriesDocument(series.id,series,null).json(),op,0,key,key)))
                transfer()
                val ids=dao.tasks().map { it.id }.toSet()
                assertEquals(3,ids.size)
                TaskStore.change(context,null,authored=200) { it.moveList(work,"tasks",true) }
                ready=true
                transfer()
                assertNull("Hold until every reader understands schedule moves",frozen)
                if (split) {
                    // A second device publishes its edits while the move is offline.
                    val pending=TaskStore.snapshot(context).tasks.associateBy { it.occurrence }
                    val remote=taskId()
                    val dates=listOf(
                        TaskDocument(pending.getValue(0).copy(listId=work,completedAt=1L),com.jeerovan.comfer.notes.NoteEdit(100,taskId())),
                        TaskDocument(pending.getValue(1).copy(listId=work,title="One date"),com.jeerovan.comfer.notes.NoteEdit(300,taskId())))
                    group(remote,dates.flatMap { date ->
                        val order=org.json.JSONObject().put("version",1).put("id",date.groupId).put("listId",work)
                            .put("parentId",org.json.JSONObject.NULL).put("completed",date.task.completedAt!=null)
                            .put("edit",org.json.JSONObject.NULL).put("members",org.json.JSONArray(listOf(date.task.id)))
                        listOf(EnrollmentCrypto.taskMember(scope,date,remote,0,key,key),
                            EnrollmentCrypto.taskCollectionMember(scope,"task-order",order,remote,0,key,key))
                    })
                }
                parentReady=true
                try { transfer(); fail("Expected lost series receipt") } catch (_: java.io.IOException) {}
                transfer()
                transfer()
                assertEquals(if (split) 4 else 3,history.size)
                val snapshot=TaskStore.snapshot(context)
                assertEquals(ids,snapshot.tasks.map { it.id }.toSet())
                if (split) {
                    val fresh=snapshot.lists.single { it.name=="Work" }
                    assertNotEquals(work,fresh.id)
                    assertEquals("One date",snapshot.tasks.single { it.listId==fresh.id }.title)
                    assertEquals(1L,snapshot.tasks.single { it.occurrence==0 }.completedAt)
                    assertEquals(setOf(0,2),snapshot.tasks.filter { it.listId=="tasks" }.map { it.occurrence }.toSet())
                } else assertTrue(snapshot.tasks.all { it.listId=="tasks" })
                assertEquals("tasks",taskJson.decodeFromString<TaskItem>(snapshot.series.single().template).listId)
                return@runBlocking
            }
            if (receivingMove) {
                val parent = if (split) TaskItem(listId=work,title="Parent") else null
                val earlier = TaskItem(listId=work,title="Earlier",parentId=parent?.id)
                val later = TaskItem(listId=work,title="Later",parentId=parent?.id)
                TaskStore.change(context,null,authored=150) { it.copy(tasks=listOfNotNull(parent,earlier)) }
                val op=taskId()
                val replacement=taskId()
                val changes = mutableListOf(EnrollmentCrypto.taskDeletion(scope,work,replacement,
                    com.jeerovan.comfer.notes.NoteEdit(200,taskId()),op,1,key,key,"task-list","Work","tasks"))
                if (shared) {
                    ready=true
                    TaskStore.change(context,null,authored=160) { it.copy(tasks=it.tasks+later.copy(title="Original")) }
                    transfer()
                    val before = dao.replicaHeads(slot)
                    assertEquals(3,before.count { it.kind=="task" })
                    for (head in before) {
                        if (head.kind=="task") {
                            val original=TaskDocument.parse(org.json.JSONObject(head.document))
                            val move=TaskDocument(original.task.copy(listId="tasks"),com.jeerovan.comfer.notes.NoteEdit(200,taskId()))
                            changes += EnrollmentCrypto.taskMember(scope,move,op,1,key,key)
                        }
                        if (head.kind=="task-order") {
                            changes += org.json.JSONObject().put("kind","task-order").put("id",head.wire)
                                .put("action","delete").put("baseRevision","1").put("parents",org.json.JSONArray())
                            val order=org.json.JSONObject(head.document).put("listId","tasks")
                            val group=org.json.JSONArray(order.getString("id")).put(0,"tasks")
                            order.put("id",group.toString())
                            changes += EnrollmentCrypto.taskCollectionMember(scope,"task-order",order,op,0,key,key)
                        }
                    }
                }
                if (parentEdit) TaskStore.change(context,null,authored=300) { state ->
                    state.copy(tasks=state.tasks.map { if(it.id==parent!!.id) it.copy(title="Updated") else it })
                } else TaskStore.change(context,null,authored=300) { it.copy(tasks=it.tasks.filterNot { row -> row.id==later.id }+later) }
                group(op,changes)
                ready=true
                transfer()
                if (parentEdit) {
                    assertEquals(3,history.size)
                    assertEquals(replacement,dao.tasks().single { it.id==parent!!.id }.listId)
                    parentReady=true
                    try { transfer();fail("Expected lost receipt") } catch(_:java.io.IOException) {}
                    transfer()
                    transfer()
                    val rows=dao.tasks()
                    val original=rows.single { it.listId==replacement }
                    assertEquals(parent!!.id,original.id)
                    assertEquals("Updated",original.title)
                    val copy=rows.single { it.listId=="tasks" && it.parentId==null }
                    assertEquals("Parent",copy.title)
                    assertEquals(setOf(earlier.id,later.id),rows.filter { it.listId=="tasks" && it.parentId==copy.id }.map { it.id }.toSet())
                    assertEquals(4,history.size)
                    assertEquals(4,rows.size)
                    for (row in rows) assertNull(dao.authoredEdit(row.id))
                    return@runBlocking
                }
                val byTitle=dao.tasks().associateBy { it.title }
                if (parent != null) {
                    val copy = dao.tasks().single { it.listId==replacement && it.parentId==null }
                    assertNotEquals(parent.id,copy.id)
                    assertEquals("Parent",copy.title)
                    assertEquals(parent.id,byTitle.getValue("Earlier").parentId)
                    assertEquals(copy.id,byTitle.getValue("Later").parentId)
                    assertEquals(4,dao.tasks().size)
                    if (shared) {
                        val orders = dao.replicaHeads(slot).filter { it.kind=="task-order" }
                            .map { org.json.JSONObject(it.document) }
                        for ((owner,child) in mapOf(parent.id to earlier.id,copy.id to later.id)) {
                            val members = orders.single { it.optString("parentId")==owner }.getJSONArray("members")
                            assertEquals(1,members.length())
                            assertEquals(child,members.getString(0))
                        }
                        val size=history.size
                        transfer()
                        assertEquals(size,history.size)
                    }
                } else assertEquals(2,byTitle.size)
                for ((title,list) in mapOf("Earlier" to "tasks","Later" to replacement)) {
                    val row=byTitle.getValue(title)
                    assertEquals(list,row.listId)
                    val head=dao.replicaHeads(slot).single { it.kind=="task" && it.localId==row.id }
                    assertEquals(list,TaskDocument.parse(org.json.JSONObject(head.document)).task.listId)
                    assertNull(dao.authoredEdit(row.id))
                }
                assertTrue(dao.lists().none { it.id==work })
                return@runBlocking
            }
            if (moving) {
                val seen = TaskDocument(TaskItem(listId=work,title="Seen"),com.jeerovan.comfer.notes.NoteEdit(100,taskId()))
                val op = taskId()
                val order = org.json.JSONObject().put("version",1).put("id",seen.groupId).put("listId",work)
                    .put("parentId",org.json.JSONObject.NULL).put("completed",false).put("edit",org.json.JSONObject.NULL)
                    .put("members",org.json.JSONArray(listOf(seen.task.id)))
                val initial=mutableListOf(EnrollmentCrypto.taskMember(scope,seen,op,0,key,key),
                    EnrollmentCrypto.taskCollectionMember(scope,"task-order",order,op,0,key,key))
                val known=TaskDocument(TaskItem(listId=work,title="Known",parentId=seen.task.id),
                    com.jeerovan.comfer.notes.NoteEdit(120,taskId()))
                if (shared) {
                    val nested=org.json.JSONObject(order.toString()).put("parentId",seen.task.id)
                        .put("id",known.groupId).put("members",org.json.JSONArray(listOf(known.task.id)))
                    initial += EnrollmentCrypto.taskMember(scope,known,op,0,key,key)
                    initial += EnrollmentCrypto.taskCollectionMember(scope,"task-order",nested,op,0,key,key)
                }
                group(op,initial)
                transfer()
                TaskStore.change(context,null,authored=200) { it.moveList(work,"tasks",true) }
                transfer()
                assertNull(frozen)
                val unseen = listOf(150L,300L).map { stamp ->
                    TaskDocument(TaskItem(listId=work,title="Task $stamp",parentId=if (split) seen.task.id else null),com.jeerovan.comfer.notes.NoteEdit(stamp,taskId()))
                }
                val remote = taskId()
                if (parentEdit) {
                    val updated=TaskDocument(seen.task.copy(title="Updated"),com.jeerovan.comfer.notes.NoteEdit(350,taskId()))
                    order.put("members",org.json.JSONArray(listOfNotNull(unseen.first().task.id,known.task.id.takeIf { shared })))
                        .put("parentId",seen.task.id).put("id",unseen.first().groupId)
                    group(remote,listOf(EnrollmentCrypto.taskMember(scope,updated,remote,1,key,key),
                        EnrollmentCrypto.taskMember(scope,unseen.first(),remote,0,key,key),
                        EnrollmentCrypto.taskCollectionMember(scope,"task-order",order,remote,if(shared) 1 else 0,key,key)))
                    ready=true
                    parentReady=true
                    try { transfer();fail("Expected lost receipt") } catch(_:java.io.IOException) {}
                    transfer()
                    transfer()
                    val rows=dao.tasks()
                    val original=rows.single { it.listId!="tasks" }
                    assertEquals(seen.task.id,original.id)
                    assertEquals("Updated",original.title)
                    val copy=rows.single { it.listId=="tasks" && it.parentId==null }
                    assertEquals("Seen",copy.title)
                    assertEquals(copy.id,rows.single { it.title=="Task 150" }.parentId)
                    if (shared) assertEquals(copy.id,rows.single { it.title=="Known" }.parentId)
                    assertEquals(if(shared) 4 else 3,rows.size)
                    assertEquals(4,history.size)
                    return@runBlocking
                }
                if (split) order.put("members",org.json.JSONArray(unseen.map { it.task.id }))
                    .put("parentId",seen.task.id).put("id",unseen.first().groupId)
                else order.put("members",org.json.JSONArray((unseen + seen).map { it.task.id }))
                group(remote,unseen.map { EnrollmentCrypto.taskMember(scope,it,remote,0,key,key) } +
                    EnrollmentCrypto.taskCollectionMember(scope,"task-order",order,remote,if (split) 0 else 1,key,key))
                ready=true
                try { transfer(); fail("Expected lost move receipt") } catch (_: java.io.IOException) {}
                transfer()
                val replacement = dao.lists().single { it.name=="Work" }
                assertNotEquals(work,replacement.id)
                assertEquals(setOf("Seen","Task 150"),dao.tasks().filter { it.listId=="tasks" }.map { it.title }.toSet())
                if (split) {
                    val copy = dao.tasks().single { it.listId==replacement.id && it.parentId==null }
                    assertNotEquals(seen.task.id,copy.id)
                    assertEquals("Seen",copy.title)
                    assertEquals(seen.task.id,dao.tasks().single { it.title=="Task 150" }.parentId)
                    assertEquals(copy.id,dao.tasks().single { it.title=="Task 300" }.parentId)
                    assertEquals(4,dao.tasks().size)
                } else assertEquals("Task 300",dao.tasks().single { it.listId==replacement.id }.title)
                assertTrue(dao.listDeletions(slot).isEmpty())
                assertEquals(4,history.size)
                return@runBlocking
            }
            if (localFamily) {
                val root = TaskItem(listId=work,title="Parent")
                val child = root.copy(id=taskId(),parentId=root.id,title="Later")
                val sibling = child.copy(id=taskId(),title="Earlier")
                TaskStore.change(context,null,authored=100) { it.copy(tasks=listOf(root,child,sibling)) }
                TaskStore.change(context,null,authored=300) { state ->
                    state.copy(tasks=state.tasks.map { if(it.id==child.id) it.copy(title="Later edit") else it })
                }
                val replacement = taskId()
                val op = taskId()
                group(op,listOf(EnrollmentCrypto.taskDeletion(scope,work,replacement,
                    com.jeerovan.comfer.notes.NoteEdit(200,taskId()),op,1,key,key,"task-list","Work")))
                transfer()
                transfer()
                assertEquals(setOf(root.id,child.id),dao.tasks().map { it.id }.toSet())
                assertEquals(root.id,dao.tasks().single { it.id==child.id }.parentId)
                assertTrue(dao.tasks().all { it.listId==replacement })
                assertNull(dao.authoredEdit(sibling.id))
                assertEquals(100L,dao.authoredEdit(root.id)?.utcMicros)
                assertEquals(300L,dao.authoredEdit(child.id)?.utcMicros)
                assertEquals(2,history.size)
                ready=true
                try { transfer(); fail("Expected lost family receipt") } catch (_: java.io.IOException) {}
                transfer()
                assertEquals(3,history.size)
                assertEquals(5,history.last().getJSONArray("members").length())
                assertNull(dao.authoredEdit(child.id))
                assertEquals(root.id,dao.tasks().single { it.id==child.id }.parentId)
                TaskStore.change(context,null,authored=600) { state ->
                    state.copy(tasks=state.tasks.map { if(it.id==child.id) it.copy(title="Newest") else it })
                }
                val next = taskId()
                val freshList = taskId()
                val freshRoot = taskId()
                val freshChild = taskId()
                val stamp = com.jeerovan.comfer.notes.NoteEdit(500,taskId())
                fun retireOrder(parent: String?) = org.json.JSONObject().put("kind","task-order")
                    .put("id",EnrollmentCrypto.taskIdentity(key,"task-order",orderId(replacement,parent,false)))
                    .put("baseRevision","1").put("parents",org.json.JSONArray()).put("action","delete")
                group(next,listOf(
                    EnrollmentCrypto.taskDeletion(scope,replacement,freshList,stamp,next,1,key,key,"task-list","Work"),
                    EnrollmentCrypto.taskDeletion(scope,child.id,freshChild,stamp,next,1,key,key),
                    EnrollmentCrypto.taskDeletion(scope,root.id,freshRoot,stamp,next,1,key,key),
                    retireOrder(null),retireOrder(root.id)))
                frozen = null
                try { transfer(); fail("Expected recovered family receipt loss") } catch (_: java.io.IOException) {}
                transfer()
                assertEquals(5,history.size)
                val docs = dao.replicaHeads(slot).filter { it.kind=="task" }
                    .map { TaskDocument.parse(org.json.JSONObject(it.document)) }.associateBy { it.task.id }
                assertEquals(setOf(freshRoot,freshChild),docs.keys)
                assertEquals(100L,docs.getValue(freshRoot).edit.utcMicros)
                assertEquals(600L,docs.getValue(freshChild).edit.utcMicros)
                assertEquals(freshRoot,docs.getValue(freshChild).task.parentId)
                assertTrue(dao.tasks().all { it.listId==freshList })
                assertEquals(root.id,dao.tasks().single { it.title=="Newest" }.parentId)
                // The peer's edit is already in the replica when an older
                // list removal freezes. It must carry the unchanged parent.
                TaskStore.change(context,null,authored=550) { it.moveList(freshList,null,true) }
                frozen=null
                try { transfer(); fail("Expected list retirement receipt loss") } catch (_: java.io.IOException) {}
                transfer()
                assertEquals(6,history.size)
                val surviving = dao.tasks()
                assertEquals(setOf("Parent","Newest"),surviving.map { it.title }.toSet())
                val recovered = surviving.single { it.title=="Parent" }
                assertNotEquals(freshList,recovered.listId)
                assertEquals(recovered.id,surviving.single { it.title=="Newest" }.parentId)
                assertTrue(dao.listDeletions(slot).isEmpty())
                // Older standalone delete packets cannot retire a parent alone.
                TaskStore.change(context,null,authored=800) { it.deleteTask(recovered.id) }
                transfer()
                assertEquals(6, history.size)
                assertNull(dao.replicaState().single().packet)
                assertTrue(dao.authoredEdit(recovered.id)?.deleted == true)
                return@runBlocking
            }
            TaskStore.change(context,null,authored=200) { it.moveList(work,null,true) }
            transfer()
            assertNull(frozen)
            val op = taskId()
            if (deleteBoth) {
                group(op, listOf(EnrollmentCrypto.taskDeletion(scope,"tasks",taskId(),
                    com.jeerovan.comfer.notes.NoteEdit(250,taskId()),op,1,key,key,"task-list","Tasks")))
            } else {
            val docs = listOf(100L,300L).map { stamp ->
                TaskDocument(TaskItem(listId=work,title="Task $stamp",createdAt=0,updatedAt=0),
                    com.jeerovan.comfer.notes.NoteEdit(stamp,taskId()))
            }
            val order = org.json.JSONObject().put("version",1).put("id",docs.first().groupId).put("listId",work)
                .put("parentId",org.json.JSONObject.NULL).put("completed",false).put("edit",org.json.JSONObject.NULL)
                .put("members",org.json.JSONArray(docs.map { it.task.id }))
            group(op, docs.map { EnrollmentCrypto.taskMember(scope,it,op,0,key,key) } +
                EnrollmentCrypto.taskCollectionMember(scope,"task-order",order,op,0,key,key))
            }
            ready = true
            try { transfer(); fail("Expected lost list receipt") } catch (_: java.io.IOException) {}
            transfer()
            if (deleteBoth) {
                val fresh = dao.lists().single()
                assertEquals("Tasks", fresh.name)
                assertFalse(fresh.id in setOf(work, "tasks"))
                assertEquals(fresh.id, dao.preferences()?.selectedList)
                assertTrue(dao.tasks().isEmpty())
            } else {
                val survivor = dao.tasks().single()
                assertEquals("Task 300", survivor.title)
                assertNotEquals(work, survivor.listId)
                assertEquals("Work", dao.lists().single { it.id==survivor.listId }.name)
            }
            assertFalse(dao.lists().any { it.id==work })
            assertTrue(dao.listDeletions(slot).isEmpty())
            assertEquals(3, history.size)
        } finally {
            val db = TaskDatabase.get(context).openHelper.writableDatabase
            for (table in listOf("task_list_deletions","task_replica_heads","task_replica_state"))
                db.execSQL("DELETE FROM $table WHERE scope=?",arrayOf(slot))
        }
    }

    @Test fun historicalTaskRetriesItsFirstUploadAndPrefersRecordedTime() = historicalTaskTransfer("tasks")

    @Test fun onlyWorkWaitsForEveryReaderAndRetriesWithoutCreatingTasks() = historicalTaskTransfer(taskId())

    @Test fun expiredTaskCursorAfterLostReceiptKeepsEachCreationOnce() =
        historicalTaskTransfer("tasks", expireCursor = true)

    @Test fun interruptedTaskSnapshotResumesAtTheNextPage() =
        historicalTaskTransfer("tasks", expireCursor = true, interruptPage = true)

    private fun historicalTaskTransfer(listId:String, expireCursor:Boolean = false,
        interruptPage:Boolean = false) = runBlocking {
        val scope=EnrollmentScope("qa",taskId(),taskId(),null)
        val slot="task-test-"+taskId()
        val key=ByteArray(32) { it.toByte() }
        val initial=TaskItem(id=taskId(),listId=listId,title="Historical",createdAt=1000,updatedAt=9000000)
        val custom = listId!="tasks"
        val name = if(custom) "Work" else "Personal"
        var ready = !custom
        val incomplete=initial.copy(id=taskId(),title="Local pending edit without a frozen snapshot")
        TaskStore.exclusive(context) { TaskStore.write(context,TaskSnapshot(lists=listOf(TaskList(listId,name)),preferences=TaskPreferences(selectedList=listId),tasks=listOf(initial,incomplete))) }
        val dao=TaskDatabase.get(context).dao()
        dao.authoredEdits(listOf(TaskAuthoredEdit(incomplete.id,taskId(),7000000,false,null)))
        val history=mutableListOf<org.json.JSONObject>()
        var firstBody:String?=null
        var entries=0
        // A null cursor always starts at sequence zero. Pin a prior
        // deletion so this fixture expires an actual saved position.
        if (expireCursor) {
            val retired = org.json.JSONObject().put("kind","task").put("action","delete")
                .put("id",EnrollmentCrypto.encode(ByteArray(32){42})).put("revision","2")
                .put("parents",org.json.JSONArray())
            history += org.json.JSONObject().put("operationId",taskId())
                .put("members",org.json.JSONArray().put(retired))
        }
        var expired = false
        var starts = 0
        var firstPages = 0
        var interrupted = false
        var pinnedId: String? = null
        fun request(route:String,body:org.json.JSONObject):org.json.JSONObject {
            val reply=org.json.JSONObject().put("version",1).put("generation",scope.generation)
            if(body.has("bootstrapId")) reply.put("bootstrapId",body.getString("bootstrapId"))
            when(route) {
                "sync/bootstrap/start" -> { starts++; reply.put("cursor","first") }
                "sync/bootstrap/page" -> {
                    val snapshot = org.json.JSONArray()
                    for (group in history) {
                        val members = group.getJSONArray("members")
                        for (i in 0 until members.length()) {
                            snapshot.put(org.json.JSONObject(members.getJSONObject(i).toString())
                                .put("operationId",group.getString("operationId")))
                        }
                    }
                    if (interruptPage && expired) {
                        if (body.getString("cursor") == "first") {
                            firstPages++
                            pinnedId = body.getString("bootstrapId")
                            reply.put("nextCursor","second").put("complete",false)
                                .put("entries",org.json.JSONArray().put(snapshot.get(0)))
                        } else {
                            assertEquals("second",body.getString("cursor"))
                            assertEquals(pinnedId,body.getString("bootstrapId"))
                            if (!interrupted) {
                                interrupted = true
                                throw java.io.IOException("Page two interrupted")
                            }
                            snapshot.remove(0)
                            reply.put("nextCursor","end").put("complete",true).put("entries",snapshot)
                        }
                    } else reply.put("nextCursor","end").put("complete",true).put("entries",snapshot)
                }
                "sync/bootstrap/complete" -> reply.put("cursor",history.lastOrNull()?.getString("operationId") ?: org.json.JSONObject.NULL)
                "sync/feed" -> {
                    if (expireCursor && !expired && entries == 1) {
                        check(!body.isNull("cursor"))
                        expired=true
                        throw BillingResponse(409,"bootstrap_required")
                    }
                    if (body.getInt("taskSchemaVersion")>=3) reply.put("taskListsReady",ready).put("taskDeletionReady", true)
                    val at=if(body.isNull("cursor")) 0 else history.indexOfFirst { it.getString("operationId")==body.getString("cursor") }+1
                    val group=history.getOrNull(at)
                    reply.put("cursor",group?.getString("operationId") ?: body.get("cursor"))
                        .put("hasMore",at+1<history.size).put("groups",org.json.JSONArray(listOfNotNull(group)))
                }
                "sync/operations" -> {
                    assertTrue(ready)
                    assertEquals(if(custom) 3 else 1,body.getInt("taskSchemaVersion"))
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
                        val list=records.single { it.getString("kind")=="task-list" }
                        val savedName=EnrollmentCrypto.openTaskCollection(scope,list,op,0,key,key)
                        assertEquals(name,savedName.getString("name"))
                        assertEquals(listId,savedName.getString("id"))
                        assertFalse(savedName.has("edit"))
                        val task=records.single { it.getString("kind")=="task" }
                        val doc=EnrollmentCrypto.openTaskMember(scope,task,op,0,key,key)
                        assertNull(doc.edit.utcMicros)
                        assertEquals(initial.updatedAt,doc.edit.modifiedMillis)
                        history+=org.json.JSONObject().put("operationId",op).put("members",org.json.JSONArray(records))
                        throw java.io.IOException("Synthetic lost reply")
                    }
                    assertTrue("Unexpected partial list write", firstBody == body.toString())
                    reply.put("operationId",op).put("members",org.json.JSONArray(records))
                    entries++
                }
                else -> error("Unexpected test route")
            }
            return reply
        }
        suspend fun sync()=LauncherTaskTransfer(context,scope,slot,key,key,::request,{ action->runBlocking { action() } }).run()
        try {
            if(custom) {
                sync()
                assertNull(firstBody)
                ready=true
            }
            try { sync(); fail("Expected lost reply") } catch (_:java.io.IOException) {}
            if (interruptPage) {
                try { sync(); fail("Expected interrupted snapshot") } catch (_:java.io.IOException) {}
                assertTrue(interrupted)
                assertEquals(listOf(0,1),dao.snapshotPages(slot).map { it.page })
                assertEquals(setOf(initial.id,incomplete.id),TaskStore.snapshot(context).tasks.map { it.id }.toSet())
            }
            sync()
            if (interruptPage) {
                assertEquals(1,firstPages)
                assertTrue(dao.snapshotPages(slot).isEmpty())
            }
            assertEquals(1,entries)
            if (expireCursor) {
                assertTrue(expired)
                assertEquals(2,starts)
                assertEquals(setOf(initial.id,incomplete.id),TaskStore.snapshot(context).tasks.map { it.id }.toSet())
                assertNull(dao.replicaState().single().packet)
            }
            assertEquals(name,dao.lists().single().name)
            assertEquals(listId,dao.preferences()?.selectedList)
            val rename = taskId()
            val nameDoc = TaskList(listId, "Shared", renameMicros = 6000000, renameId = taskId()).collectionDocument()
            val renamed = EnrollmentCrypto.taskCollectionMember(scope, "task-list", nameDoc, rename, 1, key, key).put("revision", "2")
            history += org.json.JSONObject().put("operationId", rename).put("members", org.json.JSONArray(listOf(renamed)))
            TaskStore.change(context, null, authored=5000000) { snapshot ->
                snapshot.copy(lists = snapshot.lists.map { it.copy(name = "Earlier") })
            }
            assertEquals(5000000L, dao.lists().single().renameMicros)
            sync()
            assertEquals("Shared", TaskStore.snapshot(context).lists.single().name)
            assertEquals("Shared", dao.lists().single().name)
            assertEquals(6000000L, dao.lists().single().renameMicros)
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
            if (custom) {
                val secondId = taskId()
                suspend fun deliver(label: String, base: Long) {
                    val operation = taskId()
                    val other = TaskList(secondId, label, renameMicros = 8000000 + base, renameId = taskId())
                    val member = EnrollmentCrypto.taskCollectionMember(scope, "task-list", other.collectionDocument(),
                        operation, base, key, key).put("revision", (base + 1).toString())
                    history += org.json.JSONObject().put("operationId", operation).put("members", org.json.JSONArray(listOf(member)))
                    sync()
                }
                deliver("Shared", 0)
                val displayed = TaskStore.snapshot(context).lists.associate { it.id to it.name }
                assertEquals("Shared", displayed[minOf(listId, secondId)])
                assertEquals("Shared (2)", displayed[maxOf(listId, secondId)])
                assertEquals(listOf("Shared", "Shared"), dao.lists().map { it.name })
                assertEquals(listId, dao.preferences()?.selectedList)
                assertTrue(dao.tasks().all { it.listId == listId })
                sync()
                deliver("Personal", 1)
                assertEquals(mapOf(listId to "Shared", secondId to "Personal"),
                    TaskStore.snapshot(context).lists.associate { it.id to it.name })
                // Schema 3 cannot publish a whole-list removal. A surviving
                // reader must never observe its tasks disappearing one by one.
                val deletion = TaskStore.change(context, null, authored = 10000000) { it.moveList(listId, null, true) }
                sync()
                assertNotNull(dao.authoredEdit(initial.id))
                assertEquals(listOf(secondId), dao.lists().map { it.id })
                // A delayed rename still belongs to the deleted identity.
                val delayed = taskId()
                val oldName = TaskList(listId, "Delayed", renameMicros = 9000000, renameId = taskId()).collectionDocument()
                val lateMember = EnrollmentCrypto.taskCollectionMember(scope, "task-list", oldName,
                    delayed, 2, key, key).put("revision", "3")
                history += org.json.JSONObject().put("operationId", delayed).put("members", org.json.JSONArray(listOf(lateMember)))
                sync()
                assertEquals("A delayed rename must not recreate a removed list", listOf(secondId), dao.lists().map { it.id })
                val reopened = TaskStorage.open(context)
                try {
                    reopened.openHelper.readableDatabase.query(
                        "SELECT listId, name, utcMicros, mutation FROM task_list_deletions WHERE scope=?", arrayOf(slot)
                    ).use { row ->
                        assertTrue(row.moveToFirst())
                        assertEquals(listId, row.getString(0))
                        assertEquals("Shared", row.getString(1))
                        assertEquals(10000000L, row.getLong(2))
                        assertNotNull(java.util.UUID.fromString(row.getString(3)))
                        assertFalse(row.moveToNext())
                    }
                } finally { reopened.close() }
                TaskStore.undo(context, deletion)
                TaskDatabase.get(context).openHelper.readableDatabase.query(
                    "SELECT 1 FROM task_list_deletions WHERE scope=?", arrayOf(slot)
                ).use { assertFalse(it.moveToFirst()) }
                assertTrue(dao.lists().any { it.id == listId })
            }
            assertEquals(1,entries)
        } finally {
            val db=TaskDatabase.get(context).openHelper.writableDatabase
            db.execSQL("DELETE FROM task_list_deletions WHERE scope=?",arrayOf(slot))
            db.execSQL("DELETE FROM task_replica_heads WHERE scope=?",arrayOf(slot))
            db.execSQL("DELETE FROM task_replica_state WHERE scope=?",arrayOf(slot))
            db.execSQL("DELETE FROM task_snapshot_pages WHERE scope=?",arrayOf(slot))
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
            val reopened = TaskStorage.open(context)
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
        val reopened = TaskStorage.open(context)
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
        val migrated = Room.databaseBuilder(context, TaskDatabase::class.java, file.absolutePath).addMigrations(TaskDatabase.MIGRATION_1_2, TaskDatabase.MIGRATION_2_3, TaskDatabase.MIGRATION_3_4, TaskDatabase.MIGRATION_4_5, TaskDatabase.MIGRATION_5_6, TaskDatabase.MIGRATION_6_7, TaskDatabase.MIGRATION_7_8, TaskDatabase.MIGRATION_8_9, TaskDatabase.MIGRATION_9_10, TaskDatabase.MIGRATION_10_11).build()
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
        val migrated = Room.databaseBuilder(context, TaskDatabase::class.java, file.absolutePath).addMigrations(TaskDatabase.MIGRATION_2_3, TaskDatabase.MIGRATION_3_4, TaskDatabase.MIGRATION_4_5, TaskDatabase.MIGRATION_5_6, TaskDatabase.MIGRATION_6_7, TaskDatabase.MIGRATION_7_8, TaskDatabase.MIGRATION_8_9, TaskDatabase.MIGRATION_9_10, TaskDatabase.MIGRATION_10_11).build()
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
        val migrated = Room.databaseBuilder(context, TaskDatabase::class.java, file.absolutePath).addMigrations(TaskDatabase.MIGRATION_3_4, TaskDatabase.MIGRATION_4_5, TaskDatabase.MIGRATION_5_6, TaskDatabase.MIGRATION_6_7, TaskDatabase.MIGRATION_7_8, TaskDatabase.MIGRATION_8_9, TaskDatabase.MIGRATION_9_10, TaskDatabase.MIGRATION_10_11).build()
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
            .addMigrations(TaskDatabase.MIGRATION_8_9, TaskDatabase.MIGRATION_9_10, TaskDatabase.MIGRATION_10_11).build()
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
            .addMigrations(TaskDatabase.MIGRATION_4_5,TaskDatabase.MIGRATION_5_6,TaskDatabase.MIGRATION_6_7, TaskDatabase.MIGRATION_7_8, TaskDatabase.MIGRATION_8_9, TaskDatabase.MIGRATION_9_10, TaskDatabase.MIGRATION_10_11).build()
        try {
            val dao=migrated.dao()
            assertEquals("date",dao.preferences()?.sort)
            val original = dao.lists().single()
            assertEquals("Existing list", original.name)
            assertNull(original.renameMicros)
            assertNull(original.renameId)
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

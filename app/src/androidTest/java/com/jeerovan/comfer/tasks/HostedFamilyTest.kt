package com.jeerovan.comfer.tasks

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.BuildConfig
import com.jeerovan.comfer.StartupCoordinator
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only the legacy input is seeded. Home performs enrollment and transfer. */
class HostedFamilyTest {
    @Test fun checkFamily() {
        val mode = InstrumentationRegistry.getArguments().getString("familyStage")
        assumeTrue(mode in listOf("seed", "before", "after", "splitSeed", "splitAfter", "nextSeed", "parentAfter", "parentFinal",
            "seriesSeed", "seriesCheck", "seriesAdd", "seriesFinal",
            "completionSeed","completionFirst","completionFinal",
            "placeSeed","placeFirst","placeFinal","returnSeed","returnWork","returnTasks","childSeed","childBefore","childFirst","childFinal"))
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && BuildConfig.COMFER_TASK_SYNC && Build.MODEL.contains("sdk", true))
        runBlocking {
            withTimeout(30000) { StartupCoordinator.awaitReady() }
            val before = TaskStore.snapshot(ctx)
            val dao = TaskDatabase.get(ctx).dao()
            if (mode=="childSeed") {
                val work=TaskList(taskId(),"Work",1)
                val personal=TaskList(taskId(),"Personal",2)
                val parent=TaskItem(listId=work.id,title="Pack")
                val coat=TaskItem(listId=work.id,parentId=parent.id,title="Coat")
                val done=coat.copy(id=taskId(),title="Shoes",completedAt=1L)
                TaskStore.change(ctx) { current ->
                    check(current.tasks.isEmpty() && current.lists.single().id=="tasks" && current.series.isEmpty())
                    current.copy(lists=current.lists+work+personal,
                        tasks=listOf(parent,coat,done,TaskItem(listId=personal.id,title="Home")),
                        preferences=current.preferences.copy(selectedList=work.id))
                }
                check(ctx.getSharedPreferences("child-qa",0).edit()
                    .putString("parent",parent.id).putString("child",coat.id).putString("done",done.id).commit())
            } else if (mode in setOf("childBefore","childFirst","childFinal")) {
                val saved=ctx.getSharedPreferences("child-qa",0)
                val dest=before.lists.single { it.name==if(mode=="childFirst") "Personal" else "Work" }.id
                // The unclaimed, empty starter list is omitted at first sync (CH-107).
                assertEquals(listOf("Personal","Work"),before.lists.map { it.name }.sorted())
                assertEquals(4,before.tasks.size)
                val parent=before.tasks.single { it.title=="Pack" }
                assertEquals(saved.getString("parent",null),parent.id)
                assertNull(parent.parentId)
                assertEquals(dest,parent.listId)
                val children=before.tasks.filter { it.parentId==parent.id && it.listId==dest }
                assertEquals(2,children.size)
                val coat=children.single { it.id==saved.getString("child",null) }
                assertNull(coat.completedAt)
                assertEquals(when(mode) { "childBefore" -> "Coat"; "childFirst" -> "Blue coat"; else -> "Grey coat" },coat.title)
                assertEquals(1L,children.single { it.id==saved.getString("done",null) && it.title=="Shoes" }.completedAt)
                assertEquals(before.lists.single { it.name=="Personal" }.id,before.tasks.single { it.title=="Home" }.listId)
                assertNull(dao.replicaState().single().packet)
                for (task in before.tasks) assertNull(dao.authoredEdit(task.id))
            } else if (mode=="returnSeed") {
                val work=TaskList(taskId(),"Work",1)
                val parent=TaskItem(listId=work.id,title="Pack")
                val open=TaskItem(listId=work.id,parentId=parent.id,title="Shoes")
                val done=open.copy(id=taskId(),title="Coat",completedAt=1L)
                TaskStore.change(ctx) { current ->
                    check(current.tasks.isEmpty() && current.lists.single().id=="tasks" && current.series.isEmpty())
                    current.copy(lists=current.lists+work,
                        tasks=listOf(parent,open,done,TaskItem(listId="tasks",title="Home")),
                        preferences=current.preferences.copy(selectedList=work.id))
                }
            } else if (mode=="returnTasks" || mode=="returnWork") {
                val dest=if (mode=="returnTasks") "tasks" else before.lists.single { it.name=="Work" }.id
                assertEquals(2,before.lists.size)
                assertEquals(4,before.tasks.size)
                val parent=before.tasks.single { it.title=="Pack" }
                assertNull(parent.parentId)
                assertEquals(dest,parent.listId)
                assertEquals("tasks",before.tasks.single { it.title=="Home" }.listId)
                val children=before.tasks.filter { it.parentId==parent.id && it.listId==dest }
                assertEquals(2,children.size)
                assertNull(children.single { it.title=="Shoes" }.completedAt)
                assertEquals(1L,children.single { it.title=="Coat" }.completedAt)
                assertNull(dao.replicaState().single().packet)
                for (task in before.tasks) assertNull(dao.authoredEdit(task.id))
            } else if (mode=="placeSeed") {
                val work=TaskList(taskId(),"Work",1)
                val personal=TaskList(taskId(),"Personal",2)
                TaskStore.change(ctx) { current ->
                    check(current.tasks.isEmpty() && current.lists.single().id=="tasks" && current.series.isEmpty())
                    current.copy(lists=current.lists+work+personal, tasks=listOf(
                        TaskItem(listId="tasks",title="Parcel A"),
                        TaskItem(listId="tasks",title="Parcel B"),
                        TaskItem(listId=work.id,title="Office"),
                        TaskItem(listId=personal.id,title="Home")
                    ))
                }
            } else if (mode=="placeFirst" || mode=="placeFinal") {
                val work=before.lists.single { it.name=="Work" }
                val personal=before.lists.single { it.name=="Personal" }
                assertEquals(3,before.lists.size)
                assertEquals(4,before.tasks.size)
                assertNull(dao.replicaState().single().packet)
                for ((title,list) in listOf("Office" to work.id,"Home" to personal.id,
                    "Parcel A" to personal.id,"Parcel B" to if (mode=="placeFirst") "tasks" else personal.id)) {
                    val task=before.tasks.single { it.title==title }
                    assertEquals(list,task.listId)
                    assertNull(dao.authoredEdit(task.id))
                }
            } else if (mode=="completionSeed") {
                check(before.tasks.isEmpty() && before.series.isEmpty() && before.lists.single().id=="tasks")
                check(dao.replicaState().single().packet==null)
                val start=java.time.LocalDate.now().plusDays(7).toEpochDay()
                val definitions=(1..2).map { n ->
                    val template=TaskItem(listId="tasks",title="Completion$n",day=start+n)
                    TaskSeries(taskId(),taskJson.encodeToString(template),taskJson.encodeToString(TaskRepeat(count=3)))
                }
                TaskStore.change(ctx) { current ->
                    check(current.tasks.isEmpty() && current.series.isEmpty())
                    current.copy(series=definitions).materialize()
                }
            } else if (mode=="completionFirst" || mode=="completionFinal") {
                val expected=if (mode=="completionFirst") 1 else 2
                val args=InstrumentationRegistry.getArguments()
                val state=dao.replicaState().single()
                assertNull(state.packet)
                assertEquals(2,before.series.size)
                assertEquals(2+expected,before.tasks.size)
                for (n in 1..expected) {
                    val pair=before.tasks.filter { it.title=="Completion$n" }
                    val done=pair.single { it.completedAt!=null }
                    val next=pair.single { it.completedAt==null }
                    assertEquals(args.getString("date$n")!!.toLong(),done.completedAt)
                    assertEquals("${done.seriesId}:0",done.id)
                    assertEquals("${done.seriesId}:1",next.id)
                    assertEquals(done.day!!+1,next.day)
                    assertNull(dao.authoredEdit(done.id))
                    assertNull(dao.authoredEdit(next.id))
                }
            } else if (mode=="seriesSeed" || mode=="seriesAdd") {
                val first=mode=="seriesSeed"
                val n=if (first) 1 else 2
                check(dao.replicaState().single().packet==null)
                check(before.series.size==n-1 && before.tasks.size==if (first) 0 else 130)
                val work=if (first) TaskList(taskId(),"Work",1) else before.lists.single { it.name=="Work" }
                val template=TaskItem(listId=work.id,title="Daily$n",day=20000L+n*10)
                val schedule=TaskSeries(taskId(),taskJson.encodeToString(template),
                    taskJson.encodeToString(TaskRepeat(count=3)))
                val parent=TaskItem(listId=work.id,title="BulkParent",position=5)
                val bulk=if (first) listOf(parent)+List(126) {
                    TaskItem(listId=work.id,title="Bulk$it",position=6+it,parentId=parent.id)
                } else emptyList()
                TaskStore.change(ctx) { current ->
                    check(current.tasks==before.tasks && current.series==before.series)
                    val expanded=current.copy(lists=if(first) current.lists+work else current.lists,
                        preferences=current.preferences.copy(selectedList=work.id),
                        tasks=current.tasks+bulk,series=current.series+schedule).materialize()
                    expanded.copy(tasks=expanded.tasks.map {
                        when {
                            it.seriesId!=schedule.id -> it
                            it.occurrence==0 -> it.copy(completedAt=1L)
                            it.occurrence==1 -> it.copy(title="EditDate$n")
                            else -> it
                        }
                    })
                }
            } else if (mode=="seriesCheck" || mode=="seriesFinal") {
                val n=if (mode=="seriesCheck") 1 else 2
                val work=before.lists.single { it.name=="Work" }
                assertEquals(2,before.lists.size)
                assertEquals(127+3*n,before.tasks.size)
                assertEquals(n,before.series.size)
                val parent=before.tasks.single { it.title=="BulkParent" }
                assertEquals("tasks",parent.listId)
                val children=before.tasks.filter { it.parentId==parent.id }
                assertEquals((0..125).map { "Bulk$it" }.toSet(),children.map { it.title }.toSet())
                assertTrue(children.all { it.listId=="tasks" })
                assertEquals("EditedDate$n",before.tasks.single { it.listId==work.id }.title)
                for (i in 1..n) {
                    val schedule=before.series.single { taskJson.decodeFromString<TaskItem>(it.template).title=="Daily$i" }
                    assertEquals("tasks",taskJson.decodeFromString<TaskItem>(schedule.template).listId)
                    val dates=before.tasks.filter { it.seriesId==schedule.id }.associateBy { it.occurrence }
                    assertEquals(setOf(0,1,2),dates.keys)
                    assertEquals(1L,dates.getValue(0).completedAt)
                    assertEquals("EditedDate$i",dates.getValue(1).title)
                    assertEquals("tasks",dates.getValue(2).listId)
                }
                val state=dao.replicaState().single()
                assertNull(state.packet)
                assertTrue(dao.listDeletions(state.scope).isEmpty())
                for (task in before.tasks) assertNull(dao.authoredEdit(task.id))
            } else if (mode == "seed" || mode == "splitSeed") {
                check(before.tasks.isEmpty() && before.lists.single().id == "tasks" && before.series.isEmpty())
                if (mode == "seed") check(dao.replicaState().isEmpty())
                else check(dao.replicaState().single().packet == null)
                val list = TaskList(taskId(), "Work", 1)
                val root = TaskItem(listId=list.id,title="FamilyRoot")
                val first = TaskItem(listId=list.id,title="FirstChild",parentId=root.id,position=1)
                val other = TaskItem(listId=list.id,title="OldSibling",parentId=root.id,position=2)
                if (mode == "splitSeed") {
                    TaskStore.change(ctx) { current ->
                        check(current.tasks.isEmpty() && current.lists.single().id=="tasks")
                        current.copy(lists=current.lists+list,tasks=listOf(root,first,other),
                            preferences=current.preferences.copy(selectedList=list.id))
                    }
                } else TaskStore.exclusive(ctx) {
                    TaskStore.write(ctx,before.copy(lists=before.lists+list,tasks=listOf(root,first,other),
                        preferences=before.preferences.copy(selectedList=list.id)))
                }
            } else if (mode=="nextSeed" || mode=="parentAfter" || mode=="parentFinal") {
                val work=before.lists.single { it.name=="Work" }
                val second=mode=="parentFinal"
                val root=before.tasks.single { it.listId==work.id }
                assertNull(root.parentId)
                assertEquals(if(second) "FinalRoot" else "UpdatedRoot",root.title)
                val dest=before.tasks.filter { it.listId=="tasks" }
                val copy=dest.single { it.title=="FamilyRoot" }
                assertNull(copy.parentId)
                assertEquals(setOf("OldSibling","FirstChild"),dest.filter { it.parentId==copy.id }.map { it.title }.toSet())
                assertEquals(if(second) 5 else 3,dest.size)
                if(second) {
                    val previous=dest.single { it.title=="UpdatedRoot" }
                    assertNull(previous.parentId)
                    assertEquals(previous.id,dest.single { it.title=="SecondChild" }.parentId)
                }
                val state=dao.replicaState().single()
                assertNull(state.packet)
                assertEquals(before.tasks.size,dao.replicaHeads(state.scope).count { it.kind=="task" })
                assertTrue(dao.listDeletions(state.scope).isEmpty())
                for (task in before.tasks) assertNull(dao.authoredEdit(task.id))
                if(mode=="nextSeed") TaskStore.change(ctx) { current ->
                    check(current.tasks==before.tasks)
                    current.copy(tasks=current.tasks+TaskItem(listId=work.id,parentId=root.id,title="SecondChild"))
                }
            } else if (mode == "splitAfter") {
                val work = before.lists.single { it.name=="Work" }
                assertEquals(2,before.lists.size)
                assertEquals(4,before.tasks.size)
                for ((list,child) in mapOf(work.id to "EditedChild","tasks" to "OldSibling")) {
                    val rows = before.tasks.filter { it.listId == list }
                    val root = rows.single { it.title=="FamilyRoot" }
                    assertNull(root.parentId)
                    assertEquals(root.id,rows.single { it.title==child }.parentId)
                }
                val state=dao.replicaState().single()
                assertNull(state.packet)
                assertEquals(4,dao.replicaHeads(state.scope).count { it.kind=="task" })
                assertTrue(dao.listDeletions(state.scope).isEmpty())
                for (task in before.tasks) assertNull(dao.authoredEdit(task.id))
            } else {
                val work = before.lists.single { it.name=="Work" }
                val expected = if(mode=="before") setOf("FamilyRoot","FirstChild","OldSibling")
                    else setOf("FamilyRoot","EditedChild")
                assertEquals(expected, before.tasks.map { it.title }.toSet())
                assertEquals(expected.size,before.tasks.size)
                assertTrue(before.tasks.all { it.listId==work.id })
                val parent=before.tasks.single { it.title=="FamilyRoot" }
                assertNull(parent.parentId)
                assertTrue(before.tasks.filterNot { it.id==parent.id }.all { it.parentId==parent.id })
                val state=dao.replicaState().single()
                assertNull(state.packet)
                assertEquals(expected.size,dao.replicaHeads(state.scope).count { it.kind=="task" })
                assertTrue(dao.listDeletions(state.scope).isEmpty())
            }
        }
    }
}


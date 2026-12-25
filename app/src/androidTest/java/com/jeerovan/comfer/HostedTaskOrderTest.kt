package com.jeerovan.comfer

import android.net.ConnectivityManager
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.tasks.TaskDatabase
import com.jeerovan.comfer.tasks.TaskDrag
import com.jeerovan.comfer.tasks.TaskStore
import com.jeerovan.comfer.tasks.reorderTask
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Paired only with linux_live_task_order_test and the isolated beta enrollment. */
class HostedTaskOrderTest {
    @Test fun reconcile() = runBlocking<Unit> {
        val phase = InstrumentationRegistry.getArguments().getString("taskOrder")
        assumeTrue(phase != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && BuildConfig.COMFER_TASK_SYNC &&
            context.packageName == "com.jeerovan.comfer.privacyqa")
        withTimeout(30000) { StartupCoordinator.awaitReady() }
        val account = PlayBillingAccount(context)
        check(account.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        val service = LauncherEnrollment(context, account)
        checkNotNull(service.creationScope())
        val dao = TaskDatabase.get(context).dao()
        suspend fun rows() = TaskStore.snapshot(context).tasks.sortedBy { it.position }
        val initial = listOf("Compass", "Map", "Atlas")
        val phone = listOf("Atlas", "Compass", "Map")
        val desktop = listOf("Compass", "Atlas", "Map")
        if (phase == "phoneOrder") {
            check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
            val before = rows()
            check(before.map { it.title } == initial && dao.orderIntents().isEmpty())
            val id = before.last().id
            TaskStore.change(context, TaskDrag.atDrop(id)) { reorderTask(it, id, -2) }
            val after = rows()
            check(after.map { it.title } == phone && dao.orderIntents().size == 1)
            check(after.map { it.id } == listOf(id, before[0].id, before[1].id))
            return@runBlocking
        }
        val expected = when (phase) {
            "initial" -> initial
            "publishOrder" -> phone
            "desktopOrder", "restartOrder" -> desktop
            else -> error("Unknown phase")
        }
        if (phase == "restartOrder") {
            check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        } else {
            withTimeout(120000) {
                do {
                    service.syncEnrolledTasks()
                    if (rows().map { it.title } == expected && dao.orderIntents().isEmpty()) break
                    delay(1800)
                } while (true)
            }
        }
        val tasks = rows()
        check(tasks.map { it.title } == expected)
        check(tasks.all { it.listId == "tasks" && it.parentId == null && it.completedAt == null })
        check(dao.replicaState().single().packet == null && dao.orderIntents().isEmpty())
        for (task in tasks) check(dao.authoredEdit(task.id) == null)
    }
}

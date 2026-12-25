package com.jeerovan.comfer.tasks

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.StartupCoordinator
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*

class TaskListFlowTest {
    @get:Rule val compose = createComposeRule()
    @Test fun moveThenDeleteAllowsUndoOfTheWholeList() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".taskviews.notificationtest"))
        val original = runBlocking { StartupCoordinator.awaitReady(); TaskStore.snapshot(context) }
        val work = TaskList(taskId(), "Work", 1)
        val task = TaskItem(listId = work.id, title = "Move sample")
        val fixture = TaskSnapshot().let { state ->
            state.copy(lists = state.lists + work, tasks = listOf(task),
                preferences = state.preferences.copy(selectedList = work.id, listGuideShown = true,
                    swipeGuideShown = true, reorderGuideShown = true))
        }
        try {
            runBlocking { TaskStore.exclusive(context) { TaskStore.write(context, fixture) } }
            compose.setContent { MaterialTheme { TasksScreen({}) } }
            compose.waitUntil(10000) { compose.onAllNodesWithTag("tasks-heading").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("tasks-heading").performClick()
            compose.onNodeWithContentDescription("Delete list").performClick()
            compose.onNodeWithText("Move tasks, then delete list").performClick()
            compose.onNode(hasText("Tasks") and hasClickAction()).performClick()
            compose.onNode(hasText("Move tasks") and hasClickAction()).performClick()
            compose.waitUntil(10000) { TaskStore.state.value.lists.size == 1 }
            assertEquals("tasks", TaskStore.state.value.tasks.single().listId)
            compose.onNodeWithText("Undo").assertIsDisplayed().performClick()
            compose.waitUntil(10000) { TaskStore.state.value.lists.any { it.id == work.id } }
            assertEquals(task, TaskStore.state.value.tasks.single())
            assertEquals(work.id, TaskStore.state.value.preferences.selectedList)
        } finally {
            runBlocking { TaskStore.exclusive(context) { TaskStore.write(context, original) } }
        }
    }

    @Test fun addListSelectRenameAndCancelDeletionPreserveTasks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        runBlocking { check(context.packageName.endsWith(".notificationtest")); StartupCoordinator.awaitReady(); TaskStore.exclusive(context) { TaskStore.write(context, TaskSnapshot()) } }
        compose.setContent { MaterialTheme { TasksScreen({}) } }
        compose.waitUntil(10000) { compose.onAllNodesWithTag("tasks-list-picker").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tasks-list-picker").performClick()
        compose.onNodeWithText("Manage lists").assertDoesNotExist()
        compose.onNodeWithText("Add list").performClick()
        compose.onNodeWithContentDescription("Delete list").assertDoesNotExist()
        compose.onNodeWithContentDescription("Save").assertIsNotEnabled()
        compose.onNodeWithTag("tasks-list-name").performTextInput("Work")
        compose.onNodeWithContentDescription("Save").performClick()
        compose.waitUntil(10000) { TaskStore.state.value.lists.size == 2 }
        val workId = TaskStore.state.value.lists.first { it.name == "Work" }.id
        assertEquals(workId, TaskStore.state.value.preferences.selectedList)
        compose.onNodeWithTag("tasks-heading").assertTextContains("Work")
        compose.onNodeWithContentDescription("Add").performClick()
        compose.onNodeWithTag("task-title").performTextInput("Work task")
        compose.onNodeWithTag("task-save").performClick()
        compose.waitUntil(10000) { TaskStore.state.value.tasks.isNotEmpty() }
        assertEquals(workId, TaskStore.state.value.tasks.single().listId)
        compose.onNodeWithTag("tasks-heading").performClick()
        compose.onNodeWithText("Rename").assertIsDisplayed()
        compose.onNodeWithContentDescription("Delete list").assertIsDisplayed()
        compose.onNodeWithTag("tasks-list-name").assertTextContains("Work")
        compose.onNodeWithTag("tasks-list-name").performTextReplacement("Renamed work")
        compose.onNodeWithContentDescription("Save").performClick()
        compose.waitUntil(10000) { TaskStore.state.value.lists.any { it.id == workId && it.name == "Renamed work" } }
        compose.onNodeWithTag("tasks-heading").assertTextContains("Renamed work")
        compose.onNodeWithTag("tasks-heading").performClick()
        compose.onNodeWithContentDescription("Delete list").performClick()
        androidx.test.espresso.Espresso.pressBack()
        assertTrue(TaskStore.state.value.lists.any { it.id == workId })
        compose.onNodeWithContentDescription("Delete list").performClick()
        compose.onNode(hasText("Delete") and hasClickAction()).performClick()
        compose.waitUntil(10000) { TaskStore.state.value.lists.none { it.id == workId } }
        compose.onNodeWithText("Deleted").assertIsDisplayed()
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntil(10000) { TaskStore.state.value.lists.any { it.id == workId } }
        assertEquals("Renamed work", TaskStore.state.value.lists.first { it.id == workId }.name)
        assertEquals(workId, TaskStore.state.value.tasks.single().listId)
    }
}

class TaskListColdStartTest {
    // Run with -e listRestart seed then -e listRestart verify in separate processes.
    @Test fun matchingListLabelsAfterColdStart() {
        val stage = InstrumentationRegistry.getArguments().getString("listRestart")
        Assume.assumeTrue(stage == "seed" || stage == "verify")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".taskviews.notificationtest"))
        val ids = listOf("qa-label-a", "qa-label-b")
        val title = "QA Work"
        runBlocking { kotlinx.coroutines.withTimeout(20000) { StartupCoordinator.awaitReady() } }
        val current = runBlocking { TaskStore.snapshot(context) }
        if (stage == "seed") {
            check(current.lists.none { it.id in ids || it.name.startsWith(title, ignoreCase = true) })
            runBlocking { TaskDatabase.get(context).dao().lists(ids.map { id -> TaskList(id, title) }) }
            return
        }
        try {
            assertEquals(listOf(title, "$title (2)"), ids.map { id -> current.lists.single { it.id == id }.name })
            runBlocking { TaskStore.change(context) { it.copy(preferences = it.preferences.copy(selectedList = ids.last())) } }
            assertEquals(ids.last(), runBlocking { TaskStore.snapshot(context).preferences.selectedList })
            val saved = runBlocking { TaskDatabase.get(context).dao().lists() }
            assertEquals(listOf(title, title), saved.filter { it.id in ids }.map { it.name })
        } finally {
            runBlocking {
                TaskStore.exclusive(context) {
                    check(current.preferences.selectedList !in ids && current.tasks.none { it.listId in ids })
                    TaskStore.write(context, current.copy(lists = current.lists.filterNot { it.id in ids }))
                }
            }
        }
    }
}

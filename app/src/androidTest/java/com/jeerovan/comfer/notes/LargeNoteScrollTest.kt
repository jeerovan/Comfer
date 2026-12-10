package com.jeerovan.comfer.notes

import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test

class LargeNoteScrollTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun swipesCrossWindowInBothDirectionsWithoutChangingText() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName.endsWith(".notificationtest") && !File(ctx.noBackupFilesDir,"comfer-billing.session").exists())
        val original = runBlocking { NotesBackup.local(ctx) }
        val store = NotesStore(NotesDatabase.get(ctx))
        val id = UUID.randomUUID().toString()
        val body = ("one two three four ".repeat(5)+"\n").repeat(2100)
        val content = NoteContent("Scrolling QA", body)
        fun foreground() = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<NotesActivity>().singleOrNull()
        fun caret(): Int {
            var offset = -1
            inst.runOnMainSync { offset = ViewModelProvider(requireNotNull(foreground()))[NotesViewModel::class.java].canvasSelection.end }
            return offset
        }
        try {
            runBlocking { store.replace(NotesSnapshot(notes=listOf(Note(id=id,content=content)))) }
            val component=ctx.packageName+"/com.jeerovan.comfer.notes.NotesActivity"
            ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("am start -W -n "+component)).use { it.readBytes() }
            val row = hasTestTag("note-"+id)
            ui.waitUntil(30000) { ui.onAllNodes(row).fetchSemanticsNodes(atLeastOneRootRequired=false).isNotEmpty() }
            ui.onNode(row).performClick()
            val editor = ui.onNodeWithTag("notes-editor")
            ui.waitUntil(30000) { ui.onAllNodesWithTag("notes-editor").fetchSemanticsNodes().isNotEmpty() }
            editor.performTouchInput { click(center) }
            val start = caret()
            check(start in 0..3000)
            fun move(up: Boolean) {
                editor.performTouchInput {
                    val top = Offset(centerX, height*0.18f)
                    val bottom = Offset(centerX, height*0.85f)
                    swipe(if(up) bottom else top, if(up) top else bottom, 150L)
                }
                inst.waitForIdleSync()
                editor.performTouchInput { click(center) }
            }
            var moved=start
            for (gesture in 0 until 100) {
                if (moved-start > 17000) break
                move(true)
                val next = caret()
                check(next >= moved) { "Forward swipe moved backwards: "+moved+" to "+next }
                moved=next
            }
            check(moved-start > 17000) { "Forward swipes stopped at "+moved }
            var back=moved
            for (gesture in 0 until 100) {
                if (back < 2000) break
                move(false)
                val next=caret()
                check(next <= back) { "Reverse swipe moved forward: "+back+" to "+next }
                back=next
            }
            check(back < 2000) { "Reverse swipes stopped at "+back }
            // replace() deliberately invalidates the fixture writer’s generation.
            val reopenedStore = NotesStore(NotesDatabase.get(ctx))
            check(runBlocking { reopenedStore.note(id)?.content } == content)
        } finally {
            inst.runOnMainSync { foreground()?.finish() }
            inst.waitForIdleSync()
            runBlocking { NotesBackup.restoreLocal(ctx,original) }
        }
    }
}

package com.jeerovan.comfer.notes

import android.view.KeyEvent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Explicitly opt in with the ID of the synthetic desktop fixture on the media QA account. */
class HostedLargeNoteEditorTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun desktopPayloadOpensAndPublishesLastCharacter() {
        val args = InstrumentationRegistry.getArguments()
        val fixture = args.getString("largeNoteFixture")
        assumeTrue(fixture != null)
        val id = UUID.fromString(fixture).toString()
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.jeerovan.comfer.notificationtest")
        val store = NotesStore(NotesDatabase.get(context))
        fun awaitCloudRevision(revision: Long) {
            // Initial recovery also authenticates historical records. Poll the
            // small metadata row without contending with Room on every UI frame.
            val deadline = android.os.SystemClock.elapsedRealtime() + 360000
            do {
                val received = runBlocking { store.dao.headsFor(id).any { it.cloudRevision == revision } }
                if (received) return
                android.os.SystemClock.sleep(500)
            } while (android.os.SystemClock.elapsedRealtime() < deadline)
            throw AssertionError("The beta note did not reach revision "+revision)
        }
        ActivityScenario.launch(NotesActivity::class.java).use { screen ->
            if (runBlocking { store.dao.headsFor(id).none { it.cloudRevision == 2L } }) awaitCloudRevision(1)
            val received = runBlocking { requireNotNull(store.note(id)).content }
            val text = if(received.title.isEmpty()) received.text else NoteFormatting.canvas(received)
            check(text.length == 4 * 1024 * 1024 && text.dropLast(1).all { it == 'é' } && text.last() in "éa")
            val row = hasTestTag("note-" + id)
            // Room can expose the revision before the asynchronous collection
            // query and LazyVerticalGrid have published their keys.
            val collection = SemanticsMatcher("contains the downloaded note") { node ->
                (node.config.getOrNull(SemanticsProperties.IndexForKey)?.invoke(id) ?: -1) >= 0
            }
            ui.waitUntil(90000) { ui.onAllNodes(collection).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(collection).performScrollToKey(id)
            ui.onNode(row).performClick()
            val editor = ui.onNodeWithTag("notes-editor")
            ui.waitUntil(60000) { ui.onAllNodesWithTag("notes-editor").fetchSemanticsNodes().isNotEmpty() }
            editor.performTouchInput { click(center) }
            if (text.last() == 'é') {
                fun chord(modifier: Int, mask: Int, key: Int) {
                    val down = android.os.SystemClock.uptimeMillis()
                    fun send(action: Int, code: Int, meta: Int) = inst.sendKeySync(KeyEvent(down,
                        android.os.SystemClock.uptimeMillis(), action, code, 0, meta, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,
                        0, 0, android.view.InputDevice.SOURCE_KEYBOARD))
                    send(KeyEvent.ACTION_DOWN, modifier, mask)
                    send(KeyEvent.ACTION_DOWN, key, mask)
                    send(KeyEvent.ACTION_UP, key, mask)
                    send(KeyEvent.ACTION_UP, modifier, 0)
                    inst.waitForIdleSync()
                }
                fun selection(): androidx.compose.ui.text.TextRange {
                    var selection = androidx.compose.ui.text.TextRange.Zero
                    screen.onActivity { selection=ViewModelProvider(it)[NotesViewModel::class.java].canvasSelection }
                    return selection
                }
                val end = NoteFormatting.canvas(received).length
                chord(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.META_CTRL_ON, KeyEvent.KEYCODE_MOVE_END)
                check(selection() == androidx.compose.ui.text.TextRange(end)) { "End navigation: "+selection()+" expected "+end }
                chord(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.META_SHIFT_ON, KeyEvent.KEYCODE_DPAD_LEFT)
                val selected = selection()
                check(selected.max == end && selected.length == 1) { "Last character selection: "+selected+" expected end "+end }
                inst.sendStringSync("a")
            }
            awaitCloudRevision(2)
            val saved = runBlocking { requireNotNull(store.note(id)).content }
            check((if(saved.title.isEmpty()) saved.text else NoteFormatting.canvas(saved)) == text.dropLast(1) + "a")
        }
    }
}

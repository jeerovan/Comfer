package com.jeerovan.comfer.notes

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class HostedNoteRestoreTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun coldNotesReceivesNewControlAndKeepsTheConfirmedLargeNote() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("restoreControl") && args.containsKey("largeNoteFixture"))
        val control = UUID.fromString(args.getString("restoreControl")).toString()
        val large = UUID.fromString(args.getString("largeNoteFixture")).toString()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.jeerovan.comfer.notificationtest")
        val notes = NotesStore(NotesDatabase.get(context))
        runBlocking {
            assertNull(notes.note(control))
            assertTrue(notes.dao.headsFor(large).any { it.cloudRevision == 2L })
        }
        ActivityScenario.launch(NotesActivity::class.java).use {
            ui.waitUntil(180000) { runBlocking { notes.dao.headsFor(control).any { it.cloudRevision == 1L } } }
            runBlocking {
                assertEquals("QA cold restore control", notes.note(control)!!.content.text)
                val content = notes.note(large)!!.content
                val text = if (content.title.isEmpty()) content.text else NoteFormatting.canvas(content)
                assertTrue(text.length == 4*1024*1024 && text.last() == 'a' && text.dropLast(1).all { it == 'é' })
            }
        }
    }
}

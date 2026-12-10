package com.jeerovan.comfer.notes

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class HostedNoteInkTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun opensMacInkAndAutosavesTheOfflineEdit() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("inkFixture"))
        val id = UUID.fromString(args.getString("inkFixture")).toString()
        val offline = args.getString("inkMode") == "offline"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.jeerovan.comfer.notificationtest")
        val net = context.getSystemService(ConnectivityManager::class.java)
        fun connected() = net.getNetworkCapabilities(net.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val store = NotesStore(NotesDatabase.get(context))
        val original = "QA ink "+id.take(8)+" blue"
        val mark = NoteMark(original.length-4, original.length, "color", "blue")
        ActivityScenario.launch(NotesActivity::class.java).use {
            ui.waitUntil(200000) { runBlocking { store.dao.headsFor(id).any { h -> h.cloudRevision == 1L } } }
            val initial = runBlocking { requireNotNull(store.note(id)).content }
            assertEquals(original, NoteFormatting.canvas(initial))
            assertEquals(listOf(mark), initial.marks)
            val list = SemanticsMatcher("contains restored ink note") { node ->
                (node.config.getOrNull(SemanticsProperties.IndexForKey)?.invoke(id) ?: -1) >= 0
            }
            ui.waitUntil(60000) { ui.onAllNodes(list).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(list).performScrollToKey(id)
            ui.onNodeWithTag("note-"+id).performClick()
            val editor = ui.onNodeWithTag("notes-editor")
            ui.waitUntil(60000) { ui.onAllNodesWithTag("notes-editor").fetchSemanticsNodes().isNotEmpty() }
            val layouts = mutableListOf<TextLayoutResult>()
            editor.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get -> assertTrue(get(layouts)) }
            val ink = layouts.single().layoutInput.text.spanStyles.single { range ->
                range.start == mark.start && range.end == mark.end && range.item.color in listOf(
                    noteTextColor("blue", androidx.compose.ui.graphics.Color.White),
                    noteTextColor("blue", androidx.compose.ui.graphics.Color.Black))
            }
            assertEquals("blue", original.substring(ink.start, ink.end))
            if (offline) {
                check(!connected())
                editor.performClick()
                editor.performSemanticsAction(SemanticsActions.SetSelection) { set ->
                    set(original.length, original.length, false)
                }
                editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange,
                    androidx.compose.ui.text.TextRange(original.length)))
                editor.performTextInput(" offline")
                ui.waitUntil(30000) { runBlocking {
                    store.note(id)?.content?.let { content -> NoteFormatting.canvas(content)==original+" offline" && content.marks==listOf(mark.copy(end = original.length+" offline".length)) } == true
                } }
                check(!connected())
                assertEquals(1L, runBlocking { store.dao.headsFor(id).single().cloudRevision })
            }
        }
    }
}

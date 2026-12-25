package com.jeerovan.comfer.notes

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.BackupRestoreManager
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import java.io.File

class NotesEditorTest {
    @get:Rule val compose=createEmptyComposeRule()
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var previous:NotesLocalSnapshot
    private var activity:ActivityScenario<NotesActivity>?=null
    @Before fun before()=runBlocking {
        check(context.packageName.endsWith(".notificationtest"))
        check(!File(context.noBackupFilesDir, "comfer-billing.session").exists()) { "Editor fixtures require a local-only QA installation" }
        NotesSession.lock()
        previous=NotesBackup.local(context)
        NotesStore(NotesDatabase.get(context)).replace(NotesSnapshot(notes=listOf(Note(id="editor",content=NoteContent("Title","Alpha beta")))))
    }
    @After fun after()=runBlocking {
        activity?.close()
        if (::previous.isInitialized) { NotesSession.lock(); NotesBackup.restoreLocal(context,previous) }
        Unit
    }
    @Test fun interruptedEditsAppearInCollectionOnceWithoutOpeningAnEditor() {
        val store=NotesStore(NotesDatabase.get(context))
        val created=runBlocking {
            val base=store.beginEdit(requireNotNull(store.note("editor")))
            store.saveDraft(base.copy(note=base.note.copy(content=NoteContent("Title","Before restart"))))
            store.newDraft()
            store.newDraft(NoteContent(text="Interrupted new note"))
        }
        repeat(2) {
            activity=ActivityScenario.launch(NotesActivity::class.java)
            compose.waitUntil(15000) {
                compose.onAllNodesWithTag("note-${created.note.id}").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("note-editor").assertExists()
            val rows=runBlocking { NotesBackup.snapshot(context).notes }
            assertEquals(2,rows.size)
            val updated=rows.single { it.id=="editor" }
            assertEquals("Before restart",updated.content.text)
            assertEquals(1L,updated.revision)
            assertEquals("Interrupted new note",rows.single { it.id==created.note.id }.content.text)
            activity?.close()
        }
    }

    private fun launch(timeout: Long = 10000) {
        activity=ActivityScenario.launch(NotesActivity::class.java)
        compose.waitUntil(timeout){compose.onAllNodesWithTag("note-editor").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("note-editor").performClick()
        compose.waitUntil(timeout){compose.onAllNodesWithTag("notes-editor").fetchSemanticsNodes().isNotEmpty()}
    }
    private fun saved()=runBlocking{NotesBackup.snapshot(context).notes.single{it.id=="editor"}.content}
    private fun select(start:Int,end:Int)=compose.onNodeWithTag("notes-editor").performSemanticsAction(SemanticsActions.SetSelection){it(start,end,false)}
    private fun imageWritingArea(index:Int):SemanticsNodeInteraction {
        val tag="notes-editor-after-image-$index"
        // The keyboard can put later segments outside a small screen's lazy
        // viewport. Scroll the list to create the child before addressing it.
        compose.onNodeWithTag("notes-canvas").performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag).assertIsDisplayed()
    }
    private fun capture(name:String) {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(100,3000)
        val bitmap=InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(context.cacheDir,"notes-editor-$name.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
    }
    private fun format()=compose.onNodeWithContentDescription("Text formatting").performScrollTo().performClick()
    private fun returnToCollection() {
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        repeat(3) {
            androidx.test.espresso.Espresso.pressBack()
            try {
                compose.waitUntil(3000) {
                    compose.onAllNodesWithTag("note-editor").fetchSemanticsNodes(atLeastOneRootRequired=false).isNotEmpty()
                }
                return
            } catch (_: androidx.compose.ui.test.ComposeTimeoutException) {
                // Samsung can consume Back for selection controls before closing the editor.
            }
        }
        compose.onNodeWithTag("note-editor").assertIsDisplayed()
    }
    @Test fun maximumTextOpensAcceptsAnEditAndReopens() {
        val store=NotesStore(NotesDatabase.get(context))
        val chunk="A".repeat(127)+"\n"
        val original=chunk.repeat(65536)
        check(original.length==8*1024*1024)
        runBlocking { store.replace(NotesSnapshot(notes=listOf(Note(id="editor",content=NoteContent(text=original))))) }
        val inst=InstrumentationRegistry.getInstrumentation()
        fun foreground(): NotesActivity? =
            androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).filterIsInstance<NotesActivity>().singleOrNull()
        fun onNotes(read: (NotesActivity) -> Unit) = inst.runOnMainSync { read(requireNotNull(foreground())) }
        fun openFixture() {
            // MIUI can suppress a background instrumentation activity launch. Use
            // Android's public activity entry point and wait for the resumed UI.
            val component=context.packageName+"/com.jeerovan.comfer.notes.NotesActivity"
            inst.uiAutomation.executeShellCommand("am start -W -n "+component).let { fd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
            }
            compose.waitUntil(90000) {
                compose.onAllNodesWithTag("note-editor").fetchSemanticsNodes(atLeastOneRootRequired=false).isNotEmpty()
            }
            compose.onNodeWithTag("note-editor").performClick()
            compose.waitUntil(90000) { compose.onAllNodesWithTag("notes-editor").fetchSemanticsNodes().isNotEmpty() }
        }
        openFixture()
        fun editor(v:android.view.View):LargeNoteInput? {
            if(v is LargeNoteInput) return v
            if(v is android.view.ViewGroup) for(i in 0 until v.childCount) editor(v.getChildAt(i))?.let{return it}
            return null
        }
        fun windowReady():Boolean {
            var result=false
            onNotes { a -> editor(a.window.decorView)?.let { result=it.layout!=null && it.length() in 1..16384 } }
            return result
        }
        fun selection():androidx.compose.ui.text.TextRange {
            var range=androidx.compose.ui.text.TextRange.Zero
            onNotes { range=ViewModelProvider(it)[NotesViewModel::class.java].canvasSelection }
            return range
        }
        compose.waitUntil(30000){windowReady()}
        compose.onNodeWithTag("notes-editor").performTouchInput { click(center) }
        fun key(code:Int,mod:Int=0) {
            val t=android.os.SystemClock.uptimeMillis()
            for(action in listOf(android.view.KeyEvent.ACTION_DOWN,android.view.KeyEvent.ACTION_UP))
                inst.sendKeySync(android.view.KeyEvent(t,t,action,code,0,mod))
        }
        key(android.view.KeyEvent.KEYCODE_A,android.view.KeyEvent.META_CTRL_ON)
        compose.waitUntil(10000){selection().length==original.length+1}
        key(android.view.KeyEvent.KEYCODE_C,android.view.KeyEvent.META_CTRL_ON)
        var copied=false
        onNotes { a ->
            val clipboard=a.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val uri=clipboard.primaryClip?.getItemAt(0)?.uri
            copied=uri!=null && a.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText()=="\n"+original }==true
        }
        assertTrue("Select all copies the complete note through the Android clipboard",copied)
        key(android.view.KeyEvent.KEYCODE_MOVE_HOME,android.view.KeyEvent.META_CTRL_ON)
        compose.waitUntil(10000){selection().collapsed && selection().start==0}
        for (page in 0 until 160) {
            if (selection().length > 18000) break
            key(android.view.KeyEvent.KEYCODE_PAGE_DOWN,android.view.KeyEvent.META_SHIFT_ON)
            inst.waitForIdleSync()
        }
        assertTrue("Selection spans multiple native windows: "+selection(), selection().length>18000)
        val range=selection()
        assertEquals(0,range.min)
        inst.sendStringSync("z")

        compose.waitUntil(90000){
            var done=false
            onNotes { val m=ViewModelProvider(it)[NotesViewModel::class.java]
                done=m.status=="Saved" && m.title.startsWith("z") }
            done
        }
        val expected="z"+original.substring(range.max-1)
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntil(90000) {
            compose.onAllNodesWithTag("note-editor").fetchSemanticsNodes(atLeastOneRootRequired=false).isNotEmpty()
        }
        val saved=runBlocking { requireNotNull(NotesStore(NotesDatabase.get(context)).note("editor")).content }
        assertTrue("Changed selection only",NoteFormatting.canvas(saved)==expected)
        androidx.test.espresso.Espresso.pressBackUnconditionally()
        compose.waitUntil(20000) {
            var closed=false
            inst.runOnMainSync { closed=foreground()==null }
            closed
        }
        openFixture()
        compose.waitUntil(30000){windowReady()}
        var reopened=false
        onNotes { val m=ViewModelProvider(it)[NotesViewModel::class.java]
            reopened=m.title==saved.title && m.body.text==saved.text }
        assertTrue("Same full note reopened",reopened)
        onNotes { it.finish() }
        inst.waitForIdleSync()
    }

    @Test fun toolbarScrollHasNoBackButtonOrOptionsMenu() {
        launch()
        compose.onNodeWithContentDescription("Notes options").assertDoesNotExist()
        compose.onNodeWithContentDescription("All notes").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add image").performScrollTo().assertIsDisplayed()
        capture("toolbar")
        compose.onNodeWithContentDescription("All notes").assertDoesNotExist()
        compose.onNodeWithContentDescription("Numbered list").assertExists()
        compose.onNodeWithContentDescription("Manage labels").performScrollTo().performClick()
        compose.onNodeWithText("Labels",substring=false).assertExists()
    }
    @Test fun selectedFormattingSurvivesSaveReopenAndUndo() {
        launch();select(6,11);format()
        listOf("Bold","Italic","Underline","Strikethrough",context.getString(com.jeerovan.comfer.R.string.module_text_color_1_s,context.getString(com.jeerovan.comfer.R.string.module_blue))).forEach{compose.onNodeWithContentDescription(it).performClick()}
        compose.onNodeWithText("Heading",substring=false).performClick()
        capture("formatting")
        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntil(10000){saved().marks.size==6}
        val content=saved()
        val layouts=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithTag("notes-editor").performSemanticsAction(SemanticsActions.GetTextLayoutResult){it(layouts)}
        var dark=false
        activity!!.onActivity { dark=(it.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)==android.content.res.Configuration.UI_MODE_NIGHT_YES }
        val blue=noteTextColor("blue",if(dark)Color.Black else Color.White)
        assertTrue("Bold must render immediately, not only persist",layouts.last().layoutInput.text.spanStyles.any{it.start==6&&it.end==11&&it.item.fontWeight==androidx.compose.ui.text.font.FontWeight.Bold})
        assertTrue("Text color must render immediately in the active palette",layouts.last().layoutInput.text.spanStyles.any{it.start==6&&it.end==11&&it.item.color==blue})
        capture("formatted-text")
        assertTrue(content.marks.any{it.kind=="bold"&&it.start==6&&it.end==11})
        assertTrue(content.marks.any{it.kind=="paragraph"&&it.value=="heading"&&it.end==16})
        compose.onNodeWithContentDescription("Undo edit").performScrollTo().performClick()
        compose.waitUntil(10000){saved().marks.none{it.kind=="paragraph"}}
        compose.onNodeWithContentDescription("Redo edit").performClick()
        compose.waitUntil(10000){saved().marks==content.marks}
        returnToCollection()
        compose.onNodeWithTag("note-editor").performClick()
        compose.waitUntil(10000){compose.onAllNodesWithTag("notes-editor").fetchSemanticsNodes().isNotEmpty()}
        assertEquals(content,saved())
    }
    @Test fun linkRejectsUnsafeSchemeAndPersistsValidUrl() {
        launch();select(6,11);format();compose.onNodeWithContentDescription("URL").performClick()
        compose.onNode(hasSetTextAction() and hasText("URL")).performTextInput("javascript:alert(1)")
        compose.onNodeWithContentDescription("Save link").performClick()
        compose.onNodeWithText("Enter a valid http or https URL").assertExists()
        compose.onNode(hasSetTextAction() and hasText("URL")).performTextReplacement("https://example.com")
        compose.onNodeWithContentDescription("Save link").performClick()
        compose.waitUntil(10000){saved().marks.any{it.kind=="url"&&it.value=="https://example.com"}}
        assertEquals("Alpha beta",saved().text)
        compose.onNodeWithContentDescription("Undo edit").performScrollTo().performClick()
        compose.waitUntil(10000){saved().marks.none{it.kind=="url"}}
    }
    @Test fun circularChecklistAndNumberingCoexistWithProse() {
        launch();select(6,6)
        compose.onNodeWithContentDescription("Insert checklist").performScrollTo().performClick()
        compose.waitUntil(10000){saved().text=="[ ] Alpha beta"}
        val layouts=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithTag("notes-editor").performSemanticsAction(SemanticsActions.GetTextLayoutResult){it(layouts)}
        assertTrue(layouts.last().layoutInput.text.text.contains("○   Alpha"))
        val box=layouts.last().getBoundingBox(6)
        compose.onNodeWithTag("notes-editor").performTouchInput{click(box.center)}
        compose.waitUntil(10000){saved().text=="[x] Alpha beta"}
        compose.onNodeWithTag("notes-editor").performTextReplacement("Title\nOne\nTwo")
        select(6,13)
        compose.onNodeWithContentDescription("Numbered list").performScrollTo().performClick()
        compose.waitUntil(10000){saved().text=="1. One\n2. Two"}
    }
    @Test fun collapsedFormattingAppliesToNextTypedText() {
        launch();select(16,16);format()
        compose.onNodeWithContentDescription("Bold").performClick()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("notes-editor").performTextInput(" bold")
        compose.waitUntil(10000){saved().text.endsWith(" bold")&&saved().marks.any{it.kind=="bold"&&it.start==16&&it.end==21}}
    }
    @Test fun corruptImageLeavesSavedNoteIntactAndImportRecovers() {
        launch()
        val source=File(context.cacheDir,"notes-broken-image.png").apply{writeText("not an image")}
        try {
            val before=saved()
            activity!!.onActivity{ViewModelProvider(it)[NotesViewModel::class.java].queueImage(Uri.fromFile(source))}
            compose.waitUntil(10000){compose.onAllNodesWithText("Image is damaged or too large").fetchSemanticsNodes().isNotEmpty()}
            assertEquals(before,saved())
            compose.onNodeWithContentDescription("Add image").performScrollTo().assertIsEnabled()
        }finally{source.delete()}
    }
    @Test fun importedImageIsCopiedEncryptedAndIncludedInRealBackup() {
        launch();select(6,11);format();compose.onNodeWithContentDescription("Bold").performClick();androidx.test.espresso.Espresso.pressBack()
        val source=File(context.cacheDir,"notes-source.png")
        val archive=File(context.cacheDir,"notes-rich-backup.zip")
        val bitmap=Bitmap.createBitmap(200,100,Bitmap.Config.ARGB_8888).apply{eraseColor(android.graphics.Color.BLUE)}
        source.outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
        try {
            activity!!.onActivity{ViewModelProvider(it)[NotesViewModel::class.java].queueImage(Uri.fromFile(source))}
            compose.waitUntil(15000){saved().images.size==1}
            source.delete()
            imageWritingArea(1).performClick().performTextInput("Below the image")
            compose.waitUntil(10000){saved().text.endsWith("Below the image")}
            compose.onNodeWithTag("notes-editor-after-image-1").performSemanticsAction(SemanticsActions.SetSelection){it(0,5,false)}
            format();compose.onNodeWithContentDescription("Italic").performClick();androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(10000){saved().marks.any{it.kind=="italic"&&it.start==saved().images.single().offset}}
            returnToCollection()
            compose.onNodeWithTag("note-editor").performClick()
            compose.waitUntil(10000){compose.onAllNodesWithTag("notes-editor-after-image-1").fetchSemanticsNodes().isNotEmpty()}
            imageWritingArea(1).assertTextContains("Below the image")
            val rich=saved();assertNotNull(NotesImages.decode(rich.images.single()))
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            capture("image")
            activity!!.onActivity{ViewModelProvider(it)[NotesViewModel::class.java].removeImage(rich.images.single().id)}
            compose.waitUntil(10000){saved().images.isEmpty()}
            compose.onNodeWithContentDescription("Undo edit").performScrollTo().performClick()
            compose.waitUntil(10000){saved()==rich}
            val row=runBlocking{NotesDatabase.get(context).dao().note("editor")!!}
            assertFalse(row.payload.toString(Charsets.UTF_8).contains(rich.images.single().jpeg.take(30)))
            runBlocking {
                BackupRestoreManager.createBackup(context,Uri.fromFile(archive),"en")
                val store=NotesStore(NotesDatabase.get(context));val old=store.note("editor")!!
                store.mutate(old.id,old.revision){it.copy(content=NoteContent("Changed","after backup"))}
                BackupRestoreManager.restoreBackup(context,Uri.fromFile(archive))
                assertTrue(NotesBackup.snapshot(context).notes.any{it.content==rich})
            }
        } finally {source.delete();archive.delete()}
    }
    @Test fun olderImagesGainWritingAreasAndTypingBetweenImagesKeepsTheirOrder() {
        val source=File(context.cacheDir,"notes-legacy-image.png")
        val bitmap=Bitmap.createBitmap(100,50,Bitmap.Config.ARGB_8888)
        source.outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
        try {
            val image=NotesImages.read(context,Uri.fromFile(source))
            runBlocking {
                val store=NotesStore(NotesDatabase.get(context));val note=store.note("editor")!!
                store.mutate(note.id,note.revision){it.copy(content=it.content.copy(images=listOf(image,image.copy(id="second-image"))))}
            }
            launch()
            imageWritingArea(1).performClick().performTextInput("Between")
            imageWritingArea(2).performClick().performTextInput("After")
            compose.waitUntil(10000){saved().text.endsWith("After")}
            val content=saved();val canvas=NoteFormatting.canvas(content)
            assertEquals("Between\n\n",canvas.substring(content.images[0].offset!!,content.images[1].offset!!))
            assertEquals("After",canvas.substring(content.images[1].offset!!))
            compose.onNodeWithTag("notes-canvas").performScrollToIndex(0)
            compose.onNodeWithTag("notes-editor").performTextReplacement("")
            compose.waitUntil(10000){saved().title.isEmpty()}
            assertTrue(saved().text.contains("Between"));assertTrue(saved().text.endsWith("After"))
        }finally{source.delete()}
    }
}

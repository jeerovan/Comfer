package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.notes.NoteContent
import com.jeerovan.comfer.notes.NotesDatabase
import com.jeerovan.comfer.notes.NotesStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

class LinkedNoteTransferTest {
    @Test fun publishOneNewNoteAndReplay() = runBlocking {
        val run = InstrumentationRegistry.getArguments().getString("comferNoteRun")
        assumeTrue(BuildConfig.DEBUG && run?.matches(Regex("[a-f0-9]{8}")) == true)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val billing = PlayBillingAccount(context)
        check(billing.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        val enrollment = LauncherEnrollment(context, billing)
        val (scope, step) = enrollment.prepare()
        assertEquals(EnrollmentStep.Linked, step)
        val notes = NotesStore(NotesDatabase.get(context))
        val saved = notes.commit(notes.newDraft(NoteContent(title = "Comfer sync check $run", text = "Redmi to iOS $run")))
        notes.finishDraft(saved)
        val mutation = UUID.randomUUID().toString()
        val receipt = enrollment.publishNewPlainNote(scope, saved.note, mutation)
        val replay = LauncherEnrollment(context, billing).publishNewPlainNote(scope, saved.note, mutation)
        assertEquals(receipt, replay)
    }
}

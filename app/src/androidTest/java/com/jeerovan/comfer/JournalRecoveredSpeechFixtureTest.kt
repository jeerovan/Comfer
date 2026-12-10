package com.jeerovan.comfer

import android.content.Intent
import android.os.Build
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.journals.JournalActivity
import com.jeerovan.comfer.journals.JournalDraft
import com.jeerovan.comfer.journals.JournalProtection
import com.jeerovan.comfer.journals.JournalViewModel
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

class JournalRecoveredSpeechFixtureTest {
    /** Supply only the unavailable recognizer result. The foreground UI confirms it later. */
    @Test fun stageInterruptedSpeechInEnrolledEmulator() = runBlocking<Unit> {
        val caption = InstrumentationRegistry.getArguments().getString("recoveredCaption")
        assumeTrue(caption != null)
        val text = requireNotNull(caption)
        check(Regex("Journal QA automatic [a-f0-9]{10}").matches(text))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(BuildConfig.DEBUG && BuildConfig.COMFER_JOURNAL_SYNC && context.packageName == "com.jeerovan.comfer")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val account = PlayBillingAccount(context)
        check(account.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        val (scope, step) = LauncherEnrollment(context, account).prepare()
        check(step == EnrollmentStep.Linked && scope.covered)
        check(scope.account == File(context.cacheDir, "qa-journal-account").readText().trim())
        check(JournalProtection.requiresAuthentication(context))
        val monitor = instrumentation.addMonitor(JournalActivity::class.java.name, null, false)
        try {
            context.startActivity(Intent(context, JournalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val activity = requireNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 20_000)) as JournalActivity
            withTimeout(90_000) { while (!JournalProtection.authorized()) delay(200) }
            lateinit var viewModel: JournalViewModel
            instrumentation.runOnMainSync { viewModel = ViewModelProvider(activity)[JournalViewModel::class.java] }
            val store = viewModel.store
            check(store.dao.exportEntries().none { it.text == text })
            val draft = store.saveDraft(JournalDraft(key = "qa:" + UUID.randomUUID()))
            val entry = requireNotNull(store.speech(draft, UUID.randomUUID().toString(), 0,
                text.substringBeforeLast(' '), text.substringAfterLast(' '), finished = true, review = true))
            check(entry.needsReview != null && entry.text == text && store.cloudRevision(entry.id) == null)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }
}

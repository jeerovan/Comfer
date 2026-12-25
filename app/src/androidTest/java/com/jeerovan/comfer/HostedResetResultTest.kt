package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.ComferRepository
import com.jeerovan.comfer.journals.JournalDatabase
import com.jeerovan.comfer.notes.NotesDatabase
import com.jeerovan.comfer.notes.NotesStore
import com.jeerovan.comfer.tasks.TaskDatabase
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

/** Hosted reset observations. Only newRoot explicitly enrolls the disposable QA installation. */
class HostedResetResultTest {
    @Test fun newBackup() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("stage") in setOf("newRoot", "newBackup"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC &&
            app.packageName == "com.jeerovan.comfer.privacyqa")
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        val account = PlayBillingAccount(app)
        val enrollment = LauncherEnrollment(app, account)
        val (scope, step) = enrollment.prepare()
        val digest = scope.account.toByteArray()
        check(EnrollmentCrypto.hex(digest) == args.getString("expectedQa"))
        val dao = com.jeerovan.comfer.data.ComferDatabase.get(app).placementDao()
        if (args.getString("stage") == "newRoot") {
            check(step == EnrollmentStep.New && scope.root == null && scope.covered)
            val previous = requireNotNull(dao.current())
            val oldSlot = previous.scope.substringBefore(".layout.")
            val oldId = previous.scope.substringAfter(".layout.")
            check(UnassignedLoss.completed(app, EnrollmentCrypto.hex(EnrollmentCrypto.tuple(oldSlot, oldId))))
            enrollment.acknowledge(scope, enrollment.newWords(scope))
            enrollment.registerReviewed(scope)
        } else check(step == EnrollmentStep.Linked)
        val active = requireNotNull(enrollment.creationScope())
        withTimeout(90_000) {
            while (dao.current()?.scope?.startsWith("$active.layout.") != true) delay(300)
        }
        check(PreferenceManager.snapshotForBackup()["clock_size"] == "119")
        check(ComferRepository.getFolder(app, "folder_homeqa")?.title == "Home QA")
        check(AppInfoManager.getAppPackageNames(app, "primary") == listOf("folder_homeqa"))
        check(File(requireNotNull(PreferenceManager.getBackgroundImagePath(app))).length() > 0)
        check(TaskDatabase.get(app).dao().tasks().isEmpty())
        check(JournalDatabase.get(app).dao().exportEntries().isEmpty())
        val notes = NotesStore(NotesDatabase.get(app))
        notes.initialize()
        check(notes.snapshot().notes.isEmpty())
    }

    @Test fun resetResult() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("stage") == "resetResult")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC &&
            app.packageName == "com.jeerovan.comfer.privacyqa")
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        val receipts = checkNotNull(File(app.noBackupFilesDir, "reported-installations").listFiles())
        check(receipts.count { it.extension == "done" } == 1)
        check(receipts.none { it.extension in setOf("pending", "detached") })
        val account = PlayBillingAccount(app)
        check(account.localOwner() != null)
        check(LauncherEnrollment(app, account).creationScope() == null)
        val notes = NotesStore(NotesDatabase.get(app))
        notes.initialize()
        check(notes.snapshot().notes.isEmpty())
        check(TaskDatabase.get(app).dao().tasks().isEmpty())
        check(JournalDatabase.get(app).dao().exportEntries().isEmpty())
        check(PreferenceManager.snapshotForBackup()["clock_size"] == "119")
        check(ComferRepository.getFolder(app, "folder_homeqa")?.title == "Home QA")
        check(AppInfoManager.getAppPackageNames(app, "primary") == listOf("folder_homeqa"))
        val image = File(requireNotNull(PreferenceManager.getBackgroundImagePath(app)))
        check(image.length() > 0 && image == File(app.filesDir, "local-homeqa.image"))
    }
}

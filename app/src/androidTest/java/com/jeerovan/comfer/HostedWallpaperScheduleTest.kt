package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Host fixture for a real, unattended hourly rotation. Never run a worker here.
 * After the fixture exits, launch Home normally before the interval expires.
 * Observe the Android job, both devices' images and the hosted Home receipts.
 */
class HostedWallpaperScheduleTest {
    @Test fun prepareBeforeDeadline() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        assumeTrue(app.packageName == "com.jeerovan.comfer.privacyqa" && BuildConfig.DEBUG &&
            BuildConfig.COMFER_LAYOUT_SYNC &&
            InstrumentationRegistry.getArguments().getString("homePhase") == "beforeFolderDeadline")
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        check(PreferenceManager.getAutoWallpapers(app))
        check(PreferenceManager.getWallpaperFrequency(app) == "Hourly")
        check(PreferenceManager.getWallpaperDirectory(app) != null)
        check(LauncherWallpaper.selection(app) == null)
        val previous = requireNotNull(PreferenceManager.getBackgroundImagePath(app))
        check(File(previous).isFile && PreferenceManager.getAppliedWallpaperImage(app) == previous)
        val job = withTimeout(15_000) {
            WorkManager.getInstance(app).getWorkInfosForUniqueWorkFlow("ImageWorker")
                .first { work -> work.any { !it.state.isFinished } }
                .single { !it.state.isFinished }
        }
        check(ImageWorker::class.java.name in job.tags && job.periodicityInfo != null)
        val now = System.currentTimeMillis()
        val deadline = now + TimeUnit.MINUTES.toMillis(2)
        check(job.nextScheduleTimeMillis in deadline..(now + TimeUnit.MINUTES.toMillis(21)))
        // Age only the earlier successful rotation. Leave system time and scheduling alone.
        val prior = deadline - TimeUnit.HOURS.toMillis(1)
        PreferenceManager.setLong(app, PreferenceManager.WALLPAPER_LAST_SUCCESS, prior)
        withTimeout(15_000) {
            app.settingsDataStore.data.first {
                preferencesToSnapshot(it)["wallpaper_last_success"] == prior.toString()
            }
        }
        check(PreferenceManager.getBackgroundImagePath(app) == previous)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putLong("rotationDueAt", deadline)
            putLong("scheduledAt", job.nextScheduleTimeMillis)
        })
    }
}

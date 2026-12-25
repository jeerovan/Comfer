package com.jeerovan.comfer

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.os.SystemClock
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Run with -e quotaPhase fill, then -e quotaPhase recover in a new process. */
@SdkSuppress(minSdkVersion = 30, maxSdkVersion = 30)
class WallpaperJobQuotaTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val probeTag = "comfer-quota-recovery"

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
        assertTrue(message, condition())
    }

    private fun startedManager(phase: String): WorkManager {
        assumeTrue(InstrumentationRegistry.getArguments().getString("quotaPhase") == phase)
        check(context.packageName == "com.jeerovan.comfer.notificationtest")
        await("Application startup must initialize WorkManager") { WorkManager.isInitialized() }
        return WorkManager.getInstance(context)
    }

    @Test fun rejectedJobKeepsWorkEnqueued() {
        val manager = startedManager("fill")
        val wallpaper = manager.getWorkInfosForUniqueWork("ImageWorker").get(15, TimeUnit.SECONDS)
            .single { !it.state.isFinished }
        await("Normal startup must register the wallpaper job") {
            scheduler.allPendingJobs.any { it.extras.getString("EXTRA_WORK_SPEC_ID") == wallpaper.id.toString() }
        }
        val initial = scheduler.allPendingJobs
        val service = ComponentName(context, "com.jeerovan.comfer.QuotaFixtureService")
        val slots = 710000 until 710120
        check(initial.none { it.id in slots })
        val request = OneTimeWorkRequestBuilder<ImageWorker>()
            .setInitialDelay(7, TimeUnit.DAYS).addTag(probeTag).build()
        var accepted = false
        try {
            // Startup also schedules jobs. Require a real platform rejection before probing WorkManager.
            var rejected = false
            for (id in slots) {
                val filler = JobInfo.Builder(id, service).setMinimumLatency(TimeUnit.DAYS.toMillis(1)).build()
                try {
                    assertEquals(JobScheduler.RESULT_SUCCESS, scheduler.schedule(filler))
                } catch (limit: IllegalStateException) {
                    if (scheduler.allPendingJobs.size < 100) throw limit
                    rejected = true
                    break
                }
            }
            assertTrue("Android must actually reject the next job", rejected)
            manager.enqueue(request).result.get(15, TimeUnit.SECONDS)
            assertEquals(androidx.work.WorkInfo.State.ENQUEUED,
                manager.getWorkInfoById(request.id).get(5, TimeUnit.SECONDS)!!.state)
            assertTrue(scheduler.allPendingJobs.none { it.extras.getString("EXTRA_WORK_SPEC_ID") == request.id.toString() })
            accepted = true
        } finally {
            slots.forEach(scheduler::cancel)
            if (!accepted) manager.cancelWorkById(request.id).result.get(10, TimeUnit.SECONDS)
            assertTrue(scheduler.allPendingJobs.none { it.id in slots })
        }
    }

    @Test fun nextStartupReschedulesMissingJob() {
        val manager = startedManager("recover")
        val work = manager.getWorkInfosByTag(probeTag).get(10, TimeUnit.SECONDS).single { !it.state.isFinished }
        try {
            await("Startup must reschedule exactly one Android job for the original work") {
                scheduler.allPendingJobs.count { it.extras.getString("EXTRA_WORK_SPEC_ID") == work.id.toString() } == 1
            }
        } finally {
            manager.cancelWorkById(work.id).result.get(10, TimeUnit.SECONDS)
        }
    }
}

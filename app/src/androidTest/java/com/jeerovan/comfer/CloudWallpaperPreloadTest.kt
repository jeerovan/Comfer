package com.jeerovan.comfer

import android.app.Application
import android.app.WallpaperManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.jeerovan.comfer.spatial.LocalSpatialRepository
import com.jeerovan.comfer.spatial.LocalSpatialStatus
import com.jeerovan.comfer.spatial.LOCAL_SPATIAL
import com.jeerovan.comfer.spatial.spatialPreferences
import com.jeerovan.comfer.utils.CommonUtil
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

class CloudWallpaperPreloadTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val image = ImageData(980057, "https://test.invalid/preloaded-photo",
        spatialSceneUrl = "https://test.invalid/preloaded-scene")

    /** Keep real background work outside each fixture and restore the isolated app's preferences. */
    private fun fixture(block: suspend (CloudWallpaperPreload) -> Unit) = runBlocking {
        check(context.packageName.endsWith(".notificationtest"))
        withTimeout(25_000) { StartupCoordinator.awaitReady() }
        WallpaperWorkCoordinator.runExclusive {
            val previous = PreferenceManager.snapshotForBackup()
            val directory = File(context.noBackupFilesDir, "wallpaper-preload")
            val backup = File.createTempFile("wallpaper-preload-test-", ".backup", context.noBackupFilesDir)
            backup.delete()
            if (directory.exists()) check(directory.renameTo(backup))
            val preload = CloudWallpaperPreload(context)
            try {
                PreferenceManager.setAutoWallpapers(context, false)
                PreferenceManager.setMonochrome(context, false)
                PreferenceManager.setBatterySaver(context, false)
                PreferenceManager.setWallpaperDirectory(context, null)
                for (key in listOf(PreferenceManager.PREF_BACKGROUND_IMAGE, PreferenceManager.KEY_IMAGE_DATA,
                    PreferenceManager.KEY_TEMP_IMAGE_DATA, PreferenceManager.APPLIED_WALLPAPER_IMAGE,
                    PreferenceManager.WALLPAPER_LAST_SUCCESS, PreferenceManager.WALLPAPER_LAST_PERIOD,
                    PreferenceManager.WALLPAPER_PENDING_PERIOD)) PreferenceManager.clear(context, key)
                PreferenceManager.setBoolean(context, PreferenceManager.IMAGE_AVAILABLE, false)
                PreferenceManager.setWallpaperApplied(context, true)
                block(preload)
            } finally {
                WorkManager.getInstance(context).cancelUniqueWork("WallpaperSolarBoundary").result.get()
                LocalSpatialRepository.prepare(context, null, false)
                PreferenceManager.replaceSnapshot(context, previous)
                preload.clear()
                if (backup.exists()) check(backup.renameTo(directory))
                File(context.filesDir, "comfer_${image.id}.jpg").delete()
                WallpaperScheduler.schedule(context)
            }
        }
        Unit
    }

    private fun writeImage(destination: File, color: Int = Color.BLUE) {
        val bitmap = Bitmap.createBitmap(64, 128, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            destination.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun writeScene(output: File) {
        writeImage(File(output, "background.png"), Color.RED)
        File(output, "background.depth").writeText("1 1 0 0 0 0")
        File(output, "ready").writeText("1")
    }

    private suspend fun seed(preload: CloudWallpaperPreload, schedule: WallpaperSchedule =
        wallpaperSchedule(context, System.currentTimeMillis())): Boolean = preload.prepare(schedule,
        fetch = { assertEquals(schedule.cloudRequestHour, it); image },
        download = { _, file -> writeImage(file); true },
        details = { error("Published spatial metadata must not require another request") },
        spatial = { _, _, output -> writeScene(output) })

    @Test fun disabledPreparationKeepsWallpaperAndReusesThePreviewAcrossRestarts() = fixture { preload ->
        val wallpaper = WallpaperManager.getInstance(context)
        val systemId = wallpaper.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
        val lockId = wallpaper.getWallpaperId(WallpaperManager.FLAG_LOCK)
        val palette = PreferenceManager.getThemedColors(context)
        val spatial = spatialPreferences(context).getBoolean(LOCAL_SPATIAL, false)
        val schedule = wallpaperSchedule(context, System.currentTimeMillis())
        assertTrue(seed(preload, schedule))
        assertEquals(image, CloudWallpaperPreload(context).imageFor(schedule))
        assertEquals(image, preload.imageFor(schedule.copy(periodKey = "another-day-same-phase")))
        assertFalse(PreferenceManager.getAutoWallpapers(context))
        assertNull(PreferenceManager.getBackgroundImagePath(context))
        assertNull(PreferenceManager.getImageData(context))
        assertNull(PreferenceManager.getAppliedWallpaperImage(context))
        assertEquals(palette, PreferenceManager.getThemedColors(context))
        assertEquals(spatial, spatialPreferences(context).getBoolean(LOCAL_SPATIAL, false))
        assertEquals(systemId, wallpaper.getWallpaperId(WallpaperManager.FLAG_SYSTEM))
        assertEquals(lockId, wallpaper.getWallpaperId(WallpaperManager.FLAG_LOCK))
        assertTrue(CloudWallpaperPreload(context).prepare(schedule.copy(periodKey = "later"),
            fetch = { error("Do not rotate the hidden preview") },
            download = { _, _ -> error("Do not redownload the preview") },
            spatial = { _, _, _ -> error("Do not regenerate the prepared scene") }))
    }

    @Test fun aDifferentDayNightPeriodCannotSelectTheHiddenPreview() = fixture { preload ->
        val schedule = wallpaperSchedule(context, System.currentTimeMillis())
        assertTrue(seed(preload, schedule))
        assertNull(preload.imageFor(schedule.copy(isDay = !schedule.isDay)))
        assertNotNull(preload.sourceFor(image))
    }

    @Test fun invalidPhotoIsNotPublishedAndTheNextAttemptRecovers() = fixture { preload ->
        val schedule = wallpaperSchedule(context, System.currentTimeMillis())
        assertFalse(preload.prepare(schedule, fetch = { image },
            download = { _, file -> file.writeText("not an image"); true }))
        assertNull(preload.imageFor(schedule))
        assertNull(preload.sourceFor(image))
        assertTrue(seed(preload, schedule))
    }

    @Test fun failedDownloadDoesNotPublishOrApplyAPhoto() = fixture { preload ->
        val schedule = wallpaperSchedule(context, System.currentTimeMillis())
        assertFalse(preload.prepare(schedule, fetch = { image },
            download = { _, file -> file.writeText("partial download"); false }))
        assertNull(preload.imageFor(schedule))
        assertNull(PreferenceManager.getBackgroundImagePath(context))
        assertTrue(seed(preload, schedule))
    }

    @Test fun failedSpatialDownloadKeepsThePhotoAndRetriesOnlyTheScene() = fixture { preload ->
        val schedule = wallpaperSchedule(context, System.currentTimeMillis())
        try {
            preload.prepare(schedule, fetch = { image }, download = { _, file -> writeImage(file); true },
                spatial = { _, _, output -> File(output, "partial").writeText("incomplete"); throw IOException("offline") })
            fail("Spatial failure must be recoverable by background work")
        } catch (_: IOException) { }
        assertEquals(image, preload.imageFor(schedule))
        assertFalse(File(context.noBackupFilesDir, "wallpaper-preload/scene.partial").exists())
        assertTrue(CloudWallpaperPreload(context).prepare(schedule,
            fetch = { error("The completed photo must survive a retry") },
            download = { _, _ -> error("The completed photo must not be redownloaded") },
            spatial = { _, _, output -> writeScene(output) }))
    }

    @Test fun cancellationKeepsThePhotoButNeverPublishesAPartialScene() = fixture { preload ->
        val schedule = wallpaperSchedule(context, System.currentTimeMillis())
        try {
            preload.prepare(schedule, fetch = { image }, download = { _, file -> writeImage(file); true },
                spatial = { _, _, _ -> throw CancellationException("worker stopped") })
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
        assertEquals(image, preload.imageFor(schedule))
        assertFalse(File(context.noBackupFilesDir, "wallpaper-preload/scene.partial").exists())
        assertFalse(File(context.noBackupFilesDir, "wallpaper-preload/scene/ready").exists())
    }

    @Test fun firstPhotoReachesHomeWhileWallpaperWorkIsStillRunning() = fixture { preload ->
        assertTrue(seed(preload))
        PreferenceManager.setAutoWallpapers(context, true)
        val model = withContext(Dispatchers.Main) {
            MainViewModel(context.applicationContext as Application).apply { loadBackgroundData() }
        }
        try {
            // The fixture owns the wallpaper coordinator, just like a worker finishing
            // the 3D cache after publishing the photo and its palette.
            assertNull(model.uiState.value.imagePath)
            assertEquals(ImageWorkOutcome.SUCCESS, CommonUtil.refreshWallpaper(context))
            val photo = requireNotNull(PreferenceManager.getBackgroundImagePath(context))
            assertTrue(File(photo).isFile)
            assertNotNull(PreferenceManager.getThemedColors(context).widgetBackdrop)
            val visible = withTimeoutOrNull(5_000) { model.uiState.first { it.imagePath == photo } }
            assertEquals("Home must receive the photo before the coordinator is released", photo, visible?.imagePath)
        } finally {
            model.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun optInAppliesCachedPhotoAndThreeDUsesPreparedAssetsOffline() = fixture { preload ->
        assertTrue(seed(preload))
        PreferenceManager.setAutoWallpapers(context, true)
        assertEquals(ImageWorkOutcome.SUCCESS, CommonUtil.refreshWallpaper(context))
        val path = requireNotNull(PreferenceManager.getBackgroundImagePath(context))
        assertEquals("comfer_${image.id}.jpg", File(path).name)
        assertTrue(File(path).isFile)
        assertEquals(image, PreferenceManager.getImageData(context))
        assertTrue(PreferenceManager.getWallpaperApplied(context))
        assertTrue(PreferenceManager.getLong(context, PreferenceManager.WALLPAPER_LAST_SUCCESS, 0) > 0)
        assertNull(preload.sourceFor(image))
        // Reapplying inside the rotation interval must also use the current photo offline.
        PreferenceManager.setWallpaperApplied(context, false)
        assertEquals(ImageWorkOutcome.SUCCESS, CommonUtil.refreshWallpaper(context))
        assertTrue(PreferenceManager.getWallpaperApplied(context))
        assertEquals(path, PreferenceManager.getBackgroundImagePath(context))
        LocalSpatialRepository.prepare(context, path, false, cloudSceneUrl = image.spatialSceneUrl)
        LocalSpatialRepository.maintainCache(context)
        // The URL cannot be downloaded. Ready therefore requires the prepared disk assets.
        LocalSpatialRepository.prepare(context, path, true, cloudSceneUrl = image.spatialSceneUrl)
        val ready = withTimeout(5_000) {
            LocalSpatialRepository.status.first { it is LocalSpatialStatus.Ready && it.source == path }
        } as LocalSpatialStatus.Ready
        val scene = LocalSpatialRepository.loadScene(ready.directory)
        try { assertEquals(Color.RED, scene.layers.single().bitmap.getPixel(0, 0)) }
        finally { scene.layers.forEach { it.bitmap.recycle() } }
    }

    @Test fun delayedEnqueueReleasesWorkerAndStillSchedulesAfterTimeout() = fixture {
        val work = WorkManager.getInstance(context)
        val name = "WallpaperSolarBoundary"
        fun pending() = work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS)
            .filterNot { it.state.isFinished }
        // Startup requests a refresh asynchronously after marking itself ready.
        // Drain that isolated work before testing KEEP with an empty queue.
        withTimeout(10_000) {
            do {
                work.cancelUniqueWork(name).result.get(5, TimeUnit.SECONDS)
                delay(100)
            } while (pending().isNotEmpty())
        }
        assertTrue("Unexpected work before delay", pending().isEmpty())

        // Hold only the isolated WorkManager queue. Use its real enqueue operation and database.
        val executor = work.configuration.taskExecutor as ThreadPoolExecutor
        val busy = CountDownLatch(executor.corePoolSize)
        val release = CountDownLatch(1)
        try {
            repeat(executor.corePoolSize) {
                executor.execute {
                    busy.countDown()
                    release.await(12, TimeUnit.SECONDS)
                }
            }
            assertTrue("WorkManager queue not held", busy.await(5, TimeUnit.SECONDS))
            coroutineScope {
                val lane = Dispatchers.IO.limitedParallelism(1)
                val started = CompletableDeferred<Long>()
                val request = async(lane) {
                    started.complete(SystemClock.elapsedRealtime())
                    WallpaperScheduler.enqueue(context)
                    SystemClock.elapsedRealtime()
                }
                val start = started.await()
                val marker = async(lane) { SystemClock.elapsedRealtime() }
                val markerMs = withTimeout(4_000) { marker.await() } - start
                val waitMs = withTimeout(4_000) { request.await() } - start
                val report = "markerMs=$markerMs waitMs=$waitMs"
                instrumentation.sendStatus(2, android.os.Bundle().apply { putString("enqueueEvidence", report) })
                assertTrue("Missing two-second enqueue deadline: $report", waitMs in 1_900L..3_500L)
                assertTrue("Worker unavailable during enqueue: $report", markerMs < 1_000)
            }
        } finally {
            release.countDown()
        }
        withTimeout(10_000) { while (pending().isEmpty()) delay(25) }
        val late = pending().single()
        assertTrue(ImageWorker::class.java.name in late.tags)
        assertTrue(late.constraints.requiresBatteryNotLow())
        WallpaperScheduler.enqueue(context)
        assertEquals(late.id, pending().single().id)
    }

    @Test fun enablingAutoWallpapersRequestsImmediateWork() = fixture { preload ->
        assertTrue(seed(preload))
        val work = WorkManager.getInstance(context)
        work.cancelUniqueWork("WallpaperSolarBoundary").result.get()
        val old = work.getWorkInfosForUniqueWork("WallpaperSolarBoundary").get().map { it.id }.toSet()
        val store = ViewModelStore()
        try {
            val factory = ViewModelProvider.AndroidViewModelFactory(context.applicationContext as Application)
            val model = ViewModelProvider(store, factory)[SettingsViewModel::class.java]
            model.setAutoWallpapers(true)
            withTimeout(10_000) {
                while (!PreferenceManager.getAutoWallpapers(context) ||
                    work.getWorkInfosForUniqueWork("WallpaperSolarBoundary").get().none { it.id !in old && !it.state.isFinished }) delay(25)
            }
            assertFalse("Opt-in must request reapplication even within the current interval",
                PreferenceManager.getWallpaperApplied(context))
        } finally { instrumentation.runOnMainSync { store.clear() } }
    }

    @Test fun localWallpapersAndBatterySaverDoNotStartCloudPreparation() = fixture { preload ->
        PreferenceManager.setWallpaperDirectory(context, "content://test/local-wallpapers")
        assertEquals(ImageWorkOutcome.SUCCESS, CommonUtil.refreshWallpaper(context))
        assertNull(preload.imageFor(wallpaperSchedule(context, System.currentTimeMillis())))
        PreferenceManager.setWallpaperDirectory(context, null)
        // Settings generates these before rendering Battery Saver's monochrome
        // background. Direct preference writes bypass that setup in this fixture.
        val generated = listOf("comfer_black.jpg" to Color.BLACK, "comfer_white.jpg" to Color.WHITE)
            .map { (name, color) -> File(context.filesDir, name) to color }
            .filterNot { (file, _) -> file.exists() }
        try {
            generated.forEach { (file, color) -> writeImage(file, color) }
            PreferenceManager.setBatterySaver(context, true)
            assertEquals(ImageWorkOutcome.SUCCESS, CommonUtil.refreshWallpaper(context))
            assertNull(preload.sourceFor(image))
            assertNull(PreferenceManager.getString(context, PreferenceManager.PREF_BACKGROUND_IMAGE, null))
        } finally {
            generated.forEach { (file, _) -> file.delete() }
        }
    }

    @Test fun publishedWallpaperPreloadsBeforeOptIn() = fixture { preload ->
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("liveWallpaperPreload") == "true")
        val schedule = wallpaperSchedule(context, System.currentTimeMillis())
        assertTrue(preload.prepare(schedule))
        val prepared = requireNotNull(preload.imageFor(schedule))
        assertNotNull(preload.sourceFor(prepared))
        val hasSpatial = !prepared.spatialSceneUrl.isNullOrBlank() || !prepared.depthUrl.isNullOrBlank()
        val ready = LocalSpatialRepository.validScene(File(context.noBackupFilesDir, "wallpaper-preload/scene"))
        if (hasSpatial) assertTrue("Published spatial assets must be ready before opt-in", ready)
        assertFalse(PreferenceManager.getAutoWallpapers(context))
        assertNull(PreferenceManager.getBackgroundImagePath(context))
        File(context.getExternalFilesDir(null), "wallpaper-preload-live.json").writeText(
            """{"imageId":${prepared.id},"day":${schedule.isDay},"spatialAvailable":$hasSpatial,"spatialReady":$ready,"autoEnabled":false,"wallpaperApplied":false}""")
    }
}

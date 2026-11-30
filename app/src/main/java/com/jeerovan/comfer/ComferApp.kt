package com.jeerovan.comfer

import android.app.Application
import android.app.job.JobScheduler
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.StrictMode
import android.util.Log
import androidx.work.*
import coil.ImageLoaderFactory
import java.util.concurrent.TimeUnit
import coil.ImageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

const val saveCrashes = false
const val saveLogs = false
class ComferApp : Application(), ImageLoaderFactory, Configuration.Provider {

    // A persisted JobScheduler job can create SystemJobService before our IO
    // startup coroutine runs. WorkManager's synchronized on-demand initialization
    // lets that entry point and normal background setup share one instance.
    override val workManagerConfiguration: Configuration
        get() {
            check(workManagerRuntimeAvailable()) {
                "WorkManager disabled: framework has no JobScheduler.forNamespace"
            }
            return Configuration.Builder().build()
        }

    // App-wide scope for startup and requested wallpaper work. Wallpaper opt-ins
    // must survive closing their Activity. Running startup on Main was the #1
    // cold-start ANR source: the first-ever Room build + full migration could
    // exceed the input-dispatch timeout.
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val holdHintAnimationsEnabled by lazy {
        holdHintAnimationSettings(contentResolver).stateIn(
            appScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null,
        )
    }
    private var initializationJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        ProtectionSession.initialize(this)
        enableStrictMode()
        // One-time import of legacy SharedPreferences into Room + DataStore, then
        // load the scalar settings snapshot. Both are suspend and run off the main
        // thread; the in-memory snapshot fills in and the UI updates when done.
        initializeApplicationData()
        if(saveCrashes) {
            Thread.setDefaultUncaughtExceptionHandler(CrashHandler(this))
            LogcatRecorder(this).startLogging()
        }
        scheduleImageWorker()
    }

    /**
     * Idempotent retry entry point for startup UI/recovery handling.
     * Concurrent calls share the currently active attempt.
     */
    fun initializeApplicationData() {
        if (StartupCoordinator.isReady || initializationJob?.isActive == true) return
        StartupCoordinator.markInitializing()
        initializationJob = appScope.launch {
            PerformanceTrace.beginAsync("startupInitialization", 1)
            try {
                PrefMigrator.runOnce(applicationContext)
                BackupRestoreManager.recoverInterruptedRestore(applicationContext)
                PreferenceManager.reload(applicationContext)
                StartupCoordinator.markReady()
                WallpaperScheduler.request(applicationContext, refresh = true)
                com.jeerovan.comfer.tasks.TaskReminders.request(applicationContext)
                Log.i("ComferApp", "Application data initialization complete")
                com.jeerovan.comfer.spatial.LocalSpatialRepository.maintainCache(applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                StartupCoordinator.markFailed(e)
                Log.e("ComferApp", "Application data initialization failed", e)
            } finally {
                PerformanceTrace.endAsync("startupInitialization", 1)
            }
        }
    }

    /** Debug-only logging for main-thread I/O and leaked resources. AppCompat may
     *  perform locale-storage reads while attaching an Activity, before app code
     *  can scope an allowance, so killing on every violation makes debug builds
     *  unusable on affected Android versions. */
    private fun enableStrictMode() {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()
                    .detectLeakedClosableObjects()
                    .penaltyLog()
                    .build()
            )
        }
    }

    // WorkManager builds Room and acquires system services synchronously. Keep
    // normal optional setup off Main, independently of the startup data gate.
    // A cold OS job may initialize on demand through Configuration.Provider first.
    internal fun scheduleImageWorker(setup: () -> Unit = ::setupImageWorker): Job =
        appScope.launch {
            try {
                setup()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: LinkageError) {
                Log.e("ComferApp", "Periodic wallpaper WorkManager is incompatible", error)
            } catch (error: Exception) {
                // A failed scheduling attempt must not take down the launcher.
                // The next process startup retries the same unique work request.
                Log.e("ComferApp", "Periodic wallpaper scheduling failed", error)
            }
        }

    internal fun applyCurrentWallpaperToLockScreen(): Job = appScope.launch {
        try {
            StartupCoordinator.awaitReady()
            WallpaperWorkCoordinator.runExclusive {
                com.jeerovan.comfer.utils.CommonUtil.setLockScreenWallpaper(applicationContext)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("ComferApp", "Could not copy the current wallpaper to the lock screen", error)
        }
    }

    private fun workManagerRuntimeAvailable(): Boolean {
        val hasNamespaceMethod = Build.VERSION.SDK_INT <
            Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            runCatching {
                JobScheduler::class.java.getMethod("forNamespace", String::class.java)
            }.isSuccess
        return isWorkManagerRuntimeSupported(Build.VERSION.SDK_INT, hasNamespaceMethod)
    }

    private fun setupImageWorker() {
        if (!workManagerRuntimeAvailable()) {
            Log.e(
                "ComferApp",
                "Periodic wallpaper work disabled: API 34 framework has no " +
                    "JobScheduler.forNamespace",
            )
            return
        }

        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .build()

        val periodicWorkRequest = PeriodicWorkRequestBuilder<ImageWorker>(20, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()

        val workManager = try {
            WorkManager.getInstance(applicationContext)
        } catch (linkageError: LinkageError) {
            // A platform API may still be missing on partially updated OEM
            // firmware even after the reflective preflight.
            Log.e("ComferApp", "Periodic wallpaper WorkManager is incompatible", linkageError)
            return
        }

        workManager.enqueueUniquePeriodicWork(
            "ImageWorker",
            // Update existing installations too, without restarting the interval.
            ExistingPeriodicWorkPolicy.UPDATE,
            periodicWorkRequest
        )
    }

    // App-scoped singleton: the 3 AppWidgetHosts + AppWidgetManager are created
    // ONCE per process and reused across Activity recreations, avoiding repeated
    // Binder registration and host leaks.
    val widgetHostManager: WidgetHostManager by lazy {
        WidgetHostManager(applicationContext).apply { initHosts() }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .crossfade(true) // Optional: Add a crossfade animation
            // Add any other global configurations for Coil here
            .build()
    }
}

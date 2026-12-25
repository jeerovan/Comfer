package com.jeerovan.comfer

import android.app.Application
import android.app.job.JobScheduler
import android.content.ComponentCallbacks2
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
            return Configuration.Builder()
                .setSchedulingExceptionHandler { error ->
                    // JobScheduler can reject even a small WorkManager queue.
                    // Keep the work in its database for startup reconciliation.
                    Log.w("ComferApp", "Android rejected background job scheduling", error)
                }
                .build()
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
    private val wallpaperScheduleMutex = Mutex()
    private val taskSync = TaskSyncRequests()
    private val placementWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    internal fun requestPlacementSync() { placementWake.trySend(Unit) }

    // Slider drags can generate many DataStore commits. Submit the last value
    // after the gesture settles. The durable values are also read on reconnect.
    private val homeEdits = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    internal fun requestHomeEditSync() {
        if (BuildConfig.COMFER_LAYOUT_SYNC) homeEdits.trySend(Unit)
    }

    private val workspaceWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    // Enrollment and coverage may become available after Android validated
    // the network. Resolve the current account when the collector runs.
    internal fun requestWorkspaceSync(includePlacement: Boolean = true) {
        workspaceWake.trySend(Unit)
        if (includePlacement) requestPlacementSync()
        requestTaskSync()
    }

    internal fun requestTaskSync() {
        if (BuildConfig.COMFER_TASK_SYNC) taskSync.request()
    }

    private var switchProcess = false
    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(base)
        val process = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
            else java.io.File("/proc/self/cmdline").inputStream().use { input ->
                input.readBytes().toString(Charsets.UTF_8).substringBefore(0.toChar())
            }
        switchProcess = process == "$packageName:home_switch"
        if (switchProcess) return
        UnassignedLoss.detachPending(this)
    }

    @Suppress("DEPRECATION") // Android 13 and earlier also deliver running pressure levels.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (switchProcess) return
        // Switching from Home to an app hides the UI on every launch. Keep that return path warm.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level in ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW until ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            AppIconCache.clearCache()
            RenderedIconCache.releaseMemory()
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (switchProcess) return
        // Android Keystore needs ActivityThread's application, unavailable in attachBaseContext.
        // No provider opens workspace data. Run before any worker, repository or UI starts.
        LauncherHomes.activatePending(this)
        WorkspaceRemoval.initialize(this)
        appScope.launch {
            try {
                UnassignedLoss.purgeDetached(this@ComferApp)
            } catch (error: Exception) {
                Log.e("ComferApp", "Reported installation cleanup requires retry", error)
            }
        }
        InstallationLossWatch.start(this, appScope)
        ProtectionSession.initialize(this)
        watchWorkspaceConnectivity()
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

    // Only exception types and source locations. Never include messages,
    // request bodies, device identifiers or local content in diagnostics.
    private fun deferredSync(module: String, error: Exception) {
        if (!BuildConfig.DEBUG) return
        val location = error.stackTrace.filter { it.className.startsWith("com.jeerovan.comfer.") }
            .take(4).joinToString { "${it.fileName}:${it.lineNumber}" }
        val status = (error as? BillingResponse)?.status
        Log.d("HomeSync", "$module deferred ${error.javaClass.simpleName} status=$status at $location")
    }

    /** One process-wide collector also receives the current network on cold start. */
    private fun watchWorkspaceConnectivity() {
        val networks = getSystemService(android.net.ConnectivityManager::class.java)
        if (BuildConfig.COMFER_TASK_SYNC) {
            appScope.launch {
                val enrollment = LauncherEnrollment(this@ComferApp, PlayBillingAccount(this@ComferApp))
                taskSync.collect { enrollment.syncEnrolledTasks() }
            }
            appScope.launch {
                com.jeerovan.comfer.tasks.TaskStore.localChanges.collect { requestTaskSync() }
            }
        }
        if (BuildConfig.COMFER_LAYOUT_SYNC) appScope.launch {
            for (event in homeEdits) {
                do { kotlinx.coroutines.delay(450) } while (homeEdits.tryReceive().isSuccess)
                requestPlacementSync()
            }
        }
        appScope.launch {
            val enrollment = LauncherEnrollment(this@ComferApp, PlayBillingAccount(this@ComferApp))
            for (event in placementWake) {
                StartupCoordinator.awaitReady()
                try { enrollment.syncActivatedPlacement() }
                catch (cancel: CancellationException) { throw cancel }
                catch (failure: Exception) {
                    // Do not log request data, account identifiers or error messages.
                    if (BuildConfig.DEBUG) {
                        val first = failure.stackTrace.firstOrNull { it.className.startsWith("com.jeerovan.comfer.") }
                        Log.d("HomeSync", "Deferred ${failure.javaClass.simpleName} at ${first?.fileName}:${first?.lineNumber}")
                    }
                }
            }
        }
        networks.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
            private var validated: android.net.Network? = null
            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    if (validated != network) {
                        requestWorkspaceSync()
                    }
                    validated = network
                } else if (validated == network) validated = null
            }
            override fun onLost(network: android.net.Network) {
                if (validated == network) validated = null
            }
        })
        appScope.launch {
            val enrollment = LauncherEnrollment(this@ComferApp, PlayBillingAccount(this@ComferApp))
            for (event in workspaceWake) {
                StartupCoordinator.awaitReady()
                // Don't put a large Notes download in front of Journal. Both children
                // finish before the next conflated connectivity event is consumed.
                kotlinx.coroutines.coroutineScope {
                    launch {
                        try { enrollment.syncNotesFromHome() }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { deferredSync("Notes", error) }
                    }
                    try {
                        if (BuildConfig.COMFER_JOURNAL_SYNC && enrollment.creationScope() != null) {
                            val db = com.jeerovan.comfer.journals.JournalDatabase.get(this@ComferApp)
                            enrollment.syncJournals(com.jeerovan.comfer.journals.JournalStore(db), background = true)
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { deferredSync("Journal", error) }
                }
            }
        }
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
                LauncherLayoutActivation.recover(applicationContext)
                InstallationWallpaper.activate(applicationContext)
                PreferenceManager.reload(applicationContext)
                StartupCoordinator.markReady()
                WallpaperScheduler.request(applicationContext, refresh = true)
                // Removal can suppress reminders entirely. Local encryption must still
                // run, without loading task contents into the locked workspace.
                appScope.launch {
                    try {
                        com.jeerovan.comfer.tasks.TaskDatabase.get(applicationContext)
                    } catch (failure: Exception) {
                        Log.w("ComferApp", "Local Tasks storage pending retry: " + failure.javaClass.simpleName)
                    }
                }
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
    internal fun scheduleImageWorker(setup: suspend () -> Unit = ::setupImageWorker): Job =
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

    private suspend fun setupImageWorker() {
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

        val workManager = try {
            WorkManager.getInstance(applicationContext)
        } catch (linkageError: LinkageError) {
            // A platform API may still be missing on partially updated OEM
            // firmware even after the reflective preflight.
            Log.e("ComferApp", "Periodic wallpaper WorkManager is incompatible", linkageError)
            return
        }

        val interval = TimeUnit.MINUTES.toMillis(20)
        val cadence = WorkInfo.PeriodicityInfo(interval, interval)
        val name = "ImageWorker"
        wallpaperScheduleMutex.withLock {
            val registered = workManager.getWorkInfosForUniqueWorkFlow(name).first().any { work ->
                !work.state.isFinished && ImageWorker::class.java.name in work.tags &&
                    work.constraints == constraints && work.periodicityInfo == cadence && work.initialDelayMillis == 0L
            }
            if (registered) return@withLock

            // UPDATE preserves the original cadence for an older schedule, but even
            // an identical UPDATE replaces the Android job with a new generation.
            val request = PeriodicWorkRequestBuilder<ImageWorker>(interval, TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .build()
            workManager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.UPDATE, request).await()
        }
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

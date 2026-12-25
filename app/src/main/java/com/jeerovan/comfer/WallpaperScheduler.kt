package com.jeerovan.comfer

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

internal fun wallpaperSchedule(context: Context, now: Long): WallpaperSchedule {
    val directory = PreferenceManager.getWallpaperDirectory(context)
    val schedule = wallpaperSchedule(now,
        latitude = PreferenceManager.getString(context, "weather_latitude", null)?.toDoubleOrNull(),
        longitude = PreferenceManager.getString(context, "weather_longitude", null)?.toDoubleOrNull(),
        ownWallpapers = directory != null)
    return schedule.copy(periodKey = "${directory ?: "cloud"}:${schedule.periodKey}")
}

/** A solar alarm supplements periodic recovery work; no extra permission or service. */
internal object WallpaperScheduler {
    const val ACTION = "com.jeerovan.comfer.WALLPAPER_SOLAR_BOUNDARY"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun request(context: Context, refresh: Boolean = false) {
        val app = context.applicationContext
        scope.launch {
            StartupCoordinator.awaitReady()
            schedule(app)
            if (refresh) enqueue(app)
        }
    }

    @Synchronized
    fun schedule(context: Context, now: Long = System.currentTimeMillis()): Long? {
        return try {
            val alarms = context.getSystemService(AlarmManager::class.java)
            val intent = PendingIntent.getBroadcast(context, 0,
                Intent(context, WallpaperBoundaryReceiver::class.java).setAction(ACTION)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            if (!PreferenceManager.getAutoWallpapers(context) || PreferenceManager.getWallpaperFrequency(context) != "Daily") {
                alarms.cancel(intent)
                null
            } else {
                val next = wallpaperSchedule(context, now).nextChange
                // Android may defer background delivery for power management.
                // Home also refreshes at the boundary while it is visible.
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, intent)
                next
            }
        } catch (error: Exception) {
            Log.e("WallpaperScheduler", "Could not schedule the next solar boundary", error)
            null // Periodic work and foreground checks can recover.
        }
    }

    internal suspend fun enqueue(context: Context) {
        try {
            val result = WorkManager.getInstance(context).enqueueUniqueWork("WallpaperSolarBoundary", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<ImageWorker>()
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .build()).result
            // Release the IO worker while waiting. A timeout ends only our wait, so a
            // queued WorkManager operation can still complete after the broadcast.
            if (!result.isDone) {
                val ready = CompletableDeferred<Unit>()
                result.addListener({ ready.complete(Unit) }, Runnable::run)
                withTimeoutOrNull(2_000) { ready.await() }
                    ?: throw TimeoutException("Wallpaper enqueue acknowledgement timed out")
            }
            result.get(0, TimeUnit.MILLISECONDS) // Surface a completed operation's failure.
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: LinkageError) {
            Log.e("WallpaperScheduler", "Wallpaper WorkManager is incompatible", error)
        } catch (error: Exception) {
            Log.e("WallpaperScheduler", "Could not enqueue solar wallpaper work", error)
        }
    }
}

class WallpaperBoundaryReceiver : BroadcastReceiver() {
    private companion object {
        // The broadcast deadline includes time spent waiting for a worker. An elastic IO
        // view can run even when ordinary IO is full, including during a previous enqueue.
        val receiverDispatcher = Dispatchers.IO.limitedParallelism(2)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val startupWaitMillis = when (intent.action) {
            // Android can queue reminders behind this receiver. Leave room for their
            // six-second deadline. ComferApp requests a fresh schedule after startup
            // succeeds, even if this boot or update broadcast has already finished.
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> 2_000L
            WallpaperScheduler.ACTION, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> 6_000L
            else -> return
        }
        val pending = goAsync()
        CoroutineScope(receiverDispatcher).launch {
            try {
                (context.applicationContext as? ComferApp)?.initializeApplicationData()
                withTimeout(startupWaitMillis) { StartupCoordinator.awaitReady() }
                WallpaperScheduler.schedule(context.applicationContext)
                if (PreferenceManager.getAutoWallpapers(context)) WallpaperScheduler.enqueue(context.applicationContext)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("WallpaperScheduler", "Could not reconcile solar wallpaper work", error)
            } finally {
                pending.finish()
            }
        }
    }
}

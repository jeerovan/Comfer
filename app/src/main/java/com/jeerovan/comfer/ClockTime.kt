package com.jeerovan.comfer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.shareIn

/** One IO lifetime owns registration and its matching cleanup, even after late cancellation. */
internal fun clockTimeUpdates(context: Context, now: () -> Long = System::currentTimeMillis) = callbackFlow {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { trySend(now()) }
    }
    var registered = false
    try {
        context.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
        registered = true
        ensureActive()
        trySend(now())
        awaitCancellation()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: RuntimeException) {
        Log.w("ClockTime", "Clock receiver unavailable", error)
    } finally {
        channel.close()
        if (registered) {
            try { context.unregisterReceiver(receiver) }
            catch (error: RuntimeException) { Log.w("ClockTime", "Clock receiver cleanup failed", error) }
        }
    }
}.conflate().flowOn(Dispatchers.IO)

internal fun widgetTimeUpdates(context: Context, now: () -> Long = System::currentTimeMillis) = flow {
    emit(now()) // Refresh on return even during slow receiver registration.
    emitAll(clockTimeUpdates(context, now))
    // If registration failed, keep checking the date and zone until the next start retries.
    // The clock only displays minutes, so don't invalidate it every second during fallback.
    while (true) {
        emit(now() / 60_000 * 60_000)
        delay(1000)
    }
}

internal val LocalWidgetTime = staticCompositionLocalOf<Flow<Long>?> { null }

@Composable
internal fun ProvideHomeWidgetTime(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val updates = remember(context, scope) {
        // The two widgets collect independently. Never replay a pre-stop time on return.
        widgetTimeUpdates(context).shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)
    }
    CompositionLocalProvider(LocalWidgetTime provides updates, content = content)
}

@Composable
internal fun rememberClockTime(): State<Long> {
    val context = LocalContext.current
    val updates = LocalWidgetTime.current ?: remember(context) { clockTimeUpdates(context) }
    return updates.collectAsStateWithLifecycle(initialValue = remember(context) { System.currentTimeMillis() })
}

package com.jeerovan.comfer

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@SuppressLint("WrongConstant")
private fun resolveShadeExpansion(context: Context): (() -> Unit)? {
    val manager = context.getSystemService("statusbar") ?: return null
    val expand = Class.forName("android.app.StatusBarManager").getMethod("expandNotificationsPanel")
    return { expand.invoke(manager) }
}

@Composable
internal fun rememberNotificationShadeSwipe(
    context: Context,
    resolve: (Context) -> (() -> Unit)? = ::resolveShadeExpansion,
): () -> Unit {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var pending by remember { mutableStateOf<Job?>(null) }
    LifecycleResumeEffect(lifecycle) {
        onPauseOrDispose { pending?.cancel() }
    }
    return {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && pending?.isActive != true) {
            pending = scope.launch(Dispatchers.IO) {
                try {
                    val expand = resolve(context) ?: return@launch
                    ensureActive()
                    expand()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w("NotificationShade", "Could not expand the notification shade", failure)
                }
            }
        }
    }
}

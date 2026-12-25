package com.jeerovan.comfer

import android.app.ActivityOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jeerovan.comfer.utils.CommonUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberIconLaunch(): (String, ActivityOptions?) -> Unit {
    val context = LocalContext.current
    val launch = rememberPendingLaunch()
    return remember(context, launch) {
        { packageName, options ->
            launch(packageName) {
                val intent = withContext(Dispatchers.IO) {
                    CommonUtil.getLaunchIntentSafe(context, packageName)
                }
                CommonUtil.handleStartActivity(context, intent, options)
            }
        }
    }
}

/** One pending request per control. A completed tap never starts a cooldown. */
@Composable
internal fun rememberPendingLaunch(): (String, suspend () -> Unit) -> Unit {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    return remember(lifecycle, scope) {
        var pending: Job? = null
        var target: String? = null
        fun launchOnce(request: String, perform: suspend () -> Unit) {
            if (lifecycle.currentState != Lifecycle.State.RESUMED) return
            if (target == request && pending?.isActive == true) return
            pending?.cancel()
            target = request
            pending = scope.launch(Dispatchers.Main.immediate) {
                // Observe only while resolving. A pause invalidates the result even if we
                // resume before PackageManager returns from its synchronous Binder call.
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_PAUSE) cancel()
                }
                lifecycle.addObserver(observer)
                try {
                    perform()
                } finally {
                    lifecycle.removeObserver(observer)
                }
            }
        }
        ::launchOnce
    }
}

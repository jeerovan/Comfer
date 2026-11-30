package com.jeerovan.comfer

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberPatternAppLaunch(
    packageFor: (String) -> String?,
    resolve: (String) -> Intent?,
    start: (Intent) -> Unit,
): (String) -> Unit {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentPackageFor by rememberUpdatedState(packageFor)
    var pending by remember { mutableStateOf<Job?>(null) }

    LifecycleResumeEffect(lifecycle) {
        onPauseOrDispose { pending?.cancel() }
    }
    return { pattern ->
        pending?.cancel()
        val target = currentPackageFor(pattern)
        if (target != null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            pending = scope.launch {
                val intent = withContext(Dispatchers.IO) { resolve(target) }
                if (intent != null && currentPackageFor(pattern) == target) start(intent)
            }
        }
    }
}

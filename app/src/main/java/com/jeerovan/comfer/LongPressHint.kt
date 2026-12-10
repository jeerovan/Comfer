package com.jeerovan.comfer

import android.content.ContentResolver
import android.database.ContentObserver
import android.provider.Settings
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

/** Collected in the application IO scope only while a hold hint is visible. */
internal fun holdHintAnimationSettings(resolver: ContentResolver) = callbackFlow {
    val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { trySend(Unit) }
    }
    resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
    trySend(Unit) // Read after registration so a concurrent setting change is observed.
    awaitClose { resolver.unregisterContentObserver(observer) }
}.conflate().map {
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
}.catch { error ->
    if (error is SecurityException) emit(false) else throw error
}

/** Shared, input-transparent demonstration. Only real gestures produce haptics. */
@Composable
fun LongPressHint(
    modifier: Modifier = Modifier,
    dragDistance: Float = 0f,
    contentDescription: String? = null,
    size: Dp = 58.dp,
    dragDistanceX: Float = 0f,
) {
    val app = LocalContext.current.applicationContext as ComferApp
    val animated by app.holdHintAnimationsEnabled.collectAsState()
    val config = LocalViewConfiguration.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var sampledTimeout by remember(config) { mutableStateOf<Int?>(null) }
    val timeout = sampledTimeout
    var beforeFade = true
    var hold = 1f
    var travel = 0f
    var opacity = 1f
    // A new timeout starts a new demonstration with matching fill, drag and fade timings.
    if (animated != false && timeout != null) key(timeout) {
        val holdEnd = 150 + timeout
        val cycleEnd = holdEnd + 1400
        val transition = rememberInfiniteTransition(label = "holdGuide")
        val progress by transition.animateFloat(0f, 1f, infiniteRepeatable(keyframes {
            durationMillis = cycleEnd
            0f at 0
            0f at 150
            1f at holdEnd using LinearEasing
            1f at cycleEnd
        }), label = "holdProgress")
        val movement by transition.animateFloat(0f, 1f, infiniteRepeatable(keyframes {
            durationMillis = cycleEnd
            0f at 0
            0f at holdEnd + 200
            1f at holdEnd + 900 using FastOutSlowInEasing
            1f at cycleEnd
        }), label = "dragAfterHold")
        val alpha by transition.animateFloat(1f, 0f, infiniteRepeatable(keyframes {
            durationMillis = cycleEnd
            1f at 0
            1f at cycleEnd - 200
            0f at cycleEnd
        }), label = "release")
        beforeFade = alpha == 1f
        if (animated == true) {
            hold = progress
            travel = movement
            opacity = alpha
        }
    }
    // The fade ends once per demonstration. Read the platform setting on entry, on
    // resume, and at that boundary. Android 11 can take a process-wide lock here.
    if (animated != false && beforeFade) {
        LaunchedEffect(config, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                sampledTimeout = withContext(Dispatchers.IO) { config.longPressTimeoutMillis.toInt() }
            }
        }
    }
    Box(
        modifier = Modifier.absoluteOffset { IntOffset((dragDistanceX * travel).roundToInt(), (dragDistance * travel).roundToInt()) }.then(modifier)
            .graphicsLayer { alpha = opacity }
            .background(Color.Black.copy(alpha = .7f), CircleShape).padding(size * (4f / 58f)),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(
            progress = { hold }, modifier = Modifier.size(size * (50f / 58f)), color = Color.White,
            strokeWidth = 2.dp, trackColor = ProgressIndicatorDefaults.circularIndeterminateTrackColor,
            strokeCap = StrokeCap.Round,
        )
        Icon(Icons.Filled.TouchApp, contentDescription, tint = Color.White,
            modifier = Modifier.size(size * (40f / 58f)).graphicsLayer { scaleX = 1f - .2f * hold; scaleY = scaleX })
    }
}

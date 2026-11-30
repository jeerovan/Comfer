package com.jeerovan.comfer

import android.os.Build
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

/** One snapshot on resume plus OS callbacks. No polling, bitmap reads, or frame loop. */
@Composable
internal fun rememberSystemGlassBackground(enabled: Boolean, source: WallpaperColorSource? = null): Color? {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val provider = remember(context, enabled, source) {
        if (!enabled) null else source ?: if (Build.VERSION.SDK_INT >= 27)
            AndroidWallpaperColorSource(context) { Color(it.primaryColor.toArgb()) } else null
    }
    var background by remember(provider) { mutableStateOf<Color?>(null) }
    LaunchedEffect(provider, lifecycle) {
        if (provider != null) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            provider.updates().collect { background = it }
        }
    }
    return background
}

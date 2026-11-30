package com.jeerovan.comfer

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

internal interface WallpaperColorSource {
    suspend fun current(): Color?
    fun observe(onColor: (Color?) -> Unit): () -> Unit
}

@RequiresApi(27)
internal class AndroidWallpaperColorSource(context: Context, private val select: (WallpaperColors) -> Color) : WallpaperColorSource {
    private val appContext = context.applicationContext
    private val manager by lazy { WallpaperManager.getInstance(appContext) }

    override suspend fun current(): Color? = withContext(Dispatchers.IO) {
        try {
            manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)?.let(select)
        } catch (_: RuntimeException) { null }
    }

    override fun observe(onColor: (Color?) -> Unit): () -> Unit {
        val listener = WallpaperManager.OnColorsChangedListener { colors, which ->
            if (which and WallpaperManager.FLAG_SYSTEM != 0) onColor(colors?.let(select))
        }
        try {
            manager.addOnColorsChangedListener(listener, Handler(Looper.getMainLooper()))
        } catch (_: RuntimeException) {
            // The initial snapshot is still available when a device rejects registration.
        }
        return {
            try { manager.removeOnColorsChangedListener(listener) } catch (_: RuntimeException) { }
        }
    }
}

/** Register, read and unregister on IO. Only publication is serialized with the OS callback. */
internal fun WallpaperColorSource.updates() = callbackFlow {
    val lock = Any()
    var callbackReceived = false
    val unsubscribe = observe { color ->
        synchronized(lock) {
            callbackReceived = true
            trySend(color)
        }
    }
    try {
        val snapshot = current()
        synchronized(lock) {
            if (!callbackReceived) trySend(snapshot)
        }
        awaitCancellation()
    } finally {
        unsubscribe()
    }
}.buffer(Channel.CONFLATED).flowOn(Dispatchers.IO)

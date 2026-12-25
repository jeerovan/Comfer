package com.jeerovan.comfer.spatial

import android.content.SharedPreferences
import android.content.Context
import android.graphics.Paint
import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.jeerovan.comfer.AnimatedBackground
import com.jeerovan.comfer.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import java.io.File

internal data class LocalWallpaperChoice(val path: String?, val spatial: Boolean)
internal data class LocalSpatialHint(
    val pending: Boolean, val failed: Boolean, val progress: Float?, val active: Boolean,
    val wallpaperReady: Boolean, val retry: () -> Unit,
)

/** Preference acquisition can wait for disk loading, including on first composition. */
internal fun localWallpaperChoices(context: Context) = callbackFlow {
    val refresh = Channel<Unit>(Channel.CONFLATED)
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == LOCAL_SPATIAL) refresh.trySend(Unit)
    }
    var preferences: SharedPreferences? = null
    var registered = false
    try {
        val prefs = spatialPreferences(context)
        preferences = prefs
        ensureActive()
        prefs.registerOnSharedPreferenceChangeListener(listener)
        registered = true
        ensureActive()
        refresh.trySend(Unit)
        for (ignored in refresh) {
            val spatial = try { prefs.getBoolean(LOCAL_SPATIAL, true) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: RuntimeException) {
                // Stay still until a later preference change can be read successfully.
                Log.w("LocalWallpaperChoice", "Spatial preference unavailable", error)
                false
            }
            ensureActive()
            send(LocalWallpaperChoice(null, spatial))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: RuntimeException) {
        trySend(LocalWallpaperChoice(null, false))
        Log.w("LocalWallpaperChoice", "Spatial preferences unavailable", error)
    } finally {
        refresh.close()
        channel.close()
        if (registered) {
            try { preferences?.unregisterOnSharedPreferenceChangeListener(listener) }
            catch (error: RuntimeException) {
                Log.w("LocalWallpaperChoice", "Preference listener cleanup failed", error)
            }
        }
    }
}.conflate().flowOn(Dispatchers.IO)

@Composable
internal fun rememberLocalWallpaperChoice(): LocalWallpaperChoice {
    val context = LocalContext.current.applicationContext
    var choice by remember(context) { mutableStateOf(LocalWallpaperChoice(null, false)) }
    LaunchedEffect(context) {
        localWallpaperChoices(context).collect { choice = it }
    }
    return choice
}

@Composable
fun LocalWallpaperSetting(ownWallpapers: Boolean = true) {
    val context = LocalContext.current
    val choice = rememberLocalWallpaperChoice()
    val modelState by DepthModelDownload.state.collectAsState()
    LaunchedEffect(ownWallpapers) { if (ownWallpapers) DepthModelDownload.check(context.applicationContext) }
    LaunchedEffect(choice.spatial, ownWallpapers) {
        if (choice.spatial && ownWallpapers) DepthModelDownload.start(context.applicationContext)
    }
    fun setEnabled(enabled: Boolean) {
        spatialPreferences(context).edit().putBoolean(LOCAL_SPATIAL, enabled).apply()
        if (enabled && ownWallpapers) DepthModelDownload.start(context.applicationContext)
        if (!enabled) LocalSpatialRepository.prepare(context, null, false)
    }
    ListItem(
        headlineContent = { Text(stringResource(R.string.local_spatial_title)) },
        supportingContent = { Text(stringResource(if (!ownWallpapers) R.string.local_spatial_description else when (modelState) {
            DepthModelState.READY -> R.string.local_spatial_description
            DepthModelState.DOWNLOADING -> R.string.local_spatial_downloading
            DepthModelState.FAILED -> R.string.local_spatial_model_failed
            else -> R.string.local_spatial_download_description
        })) },
        leadingContent = { Icon(Icons.Outlined.ViewInAr, contentDescription = null) },
        trailingContent = { Switch(checked = choice.spatial, onCheckedChange = ::setEnabled) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable { setEnabled(!choice.spatial) },
    )
}

/** Applies completed assets in place. There is deliberately no preview or confirmation screen. */
@Composable
internal fun renderLocalSpatialWallpaper(
    motionEnabled: Boolean, width: Float, height: Float,
    path: String?, spatialEnabled: Boolean, ownWallpapers: Boolean = true,
    cloudDepthUrl: String? = null, cloudSceneUrl: String? = null,
): LocalSpatialHint {
    val context = LocalContext.current.applicationContext
    val choice = LocalWallpaperChoice(path, spatialEnabled &&
        (ownWallpapers || !cloudDepthUrl.isNullOrBlank() || !cloudSceneUrl.isNullOrBlank()))
    val status by LocalSpatialRepository.status.collectAsState()
    val active = (motionEnabled || choice.spatial) && rememberWallpaperActive()
    LaunchedEffect(choice, cloudDepthUrl, cloudSceneUrl) {
        LocalSpatialRepository.prepare(context, choice.path, choice.spatial, cloudDepthUrl = if (ownWallpapers) null else cloudDepthUrl,
            cloudSceneUrl = if (ownWallpapers) null else cloudSceneUrl)
    }
    val ready = (status as? LocalSpatialStatus.Ready)?.takeIf { it.source == choice.path && choice.spatial }
    var loadFailed by remember(ready) { mutableStateOf(false) }
    val loaded by produceState<Pair<LocalSpatialStatus.Ready, LocalScene>?>(null, ready) {
        value = null
        if (ready != null) {
            try { value = ready to LocalSpatialRepository.loadScene(ready.directory) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { loadFailed = true }
            catch (_: OutOfMemoryError) { loadFailed = true }
        }
    }
    val scene = loaded?.takeIf { it.first == ready }?.second
    // Rendered bitmaps follow Compose/RenderThread lifetime; do not recycle them during a draw.
    // Cloud choices share a null path; a new prepared scene must still reset tilt.
    val pose = rememberSpatialTilt(choice.spatial && scene != null && active, ready)
    val orbit = rememberWallpaperOrbit(motionEnabled, active)
    val reveal = remember(choice.path) { Animatable(0f) }
    // Only the first image needs a fallback palette. Keep the current look through
    // later photo transitions and while a flat photo is upgraded to a 3D scene.
    var wallpaperReady by remember { mutableStateOf(false) }
    LaunchedEffect(scene, active) {
        if (scene != null) wallpaperReady = true
        if (scene == null) reveal.snapTo(0f)
        else if (active) reveal.animateTo(1f, tween(350))
        else reveal.snapTo(1f)
    }
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG) }
    Box(Modifier.fillMaxSize()) {
        // Keep this composed through preparation and reveal so its orbit phase is preserved.
        if (scene == null || reveal.value < 1f) AnimatedBackground(choice.path?.let(::File), 0, motionEnabled, width, height,
            externalOrbit = orbit, spatialOverscan = choice.spatial,
            onPhotoReady = { wallpaperReady = true })
        if (scene != null) Canvas(Modifier.fillMaxSize()) {
            if (size.width <= 0 || size.height <= 0) return@Canvas
            val tilt = pose.offset.value
            val orbitOffset = if (motionEnabled) wallpaperOrbit(orbit.value) else null
            paint.alpha = (reveal.value * 255).toInt()
            for (layer in scene!!.layers) {
                drawContext.canvas.nativeCanvas.drawBitmapMesh(layer.bitmap, layer.mesh.columns, layer.mesh.rows,
                    layer.mesh.project(size.width, size.height, layer.bitmap.width, layer.bitmap.height,
                        tilt.x, tilt.y, orbitOffset), 0, null, 0, paint)
            }
        }
    }
    val pending = choice.spatial && choice.path != null &&
        (status is LocalSpatialStatus.Preparing || ready != null && (scene == null || reveal.value < 1f) && !loadFailed || status is LocalSpatialStatus.Idle)
    val failed = choice.spatial && choice.path != null &&
        (loadFailed || (status as? LocalSpatialStatus.Failed)?.source == choice.path)
    return LocalSpatialHint(pending, failed, (status as? LocalSpatialStatus.Preparing)?.progress, active, wallpaperReady) {
        loadFailed = false
        LocalSpatialRepository.prepare(context, choice.path, true, retry = true, invalidateCache = ready != null, cloudDepthUrl = if (ownWallpapers) null else cloudDepthUrl,
            cloudSceneUrl = if (ownWallpapers) null else cloudSceneUrl)
    }
}

@Composable
internal fun SpatialProgressHint(modifier: Modifier = Modifier, active: Boolean, failed: Boolean,
                                 progress: Float?, onRetry: () -> Unit) {
    val label = stringResource(if (failed) R.string.local_spatial_retry else R.string.local_spatial_preparing)
    Box(modifier.size(48.dp).background(Color.Black.copy(alpha = 0.65f), CircleShape)
        .then(if (failed) Modifier.clickable(onClickLabel = label, onClick = onRetry) else Modifier)
        .semantics(mergeDescendants = true) {
            contentDescription = label
            liveRegion = LiveRegionMode.Polite
            if (!failed) progressBarRangeInfo = progress?.let { ProgressBarRangeInfo(it, 0f..1f) }
                ?: ProgressBarRangeInfo.Indeterminate
        }, contentAlignment = Alignment.Center) {
        Icon(Icons.Outlined.ViewInAr, null, Modifier.size(20.dp), tint = Color.White)
        if (!failed) {
            if (progress != null || !active) CircularProgressIndicator(
                progress = { progress ?: 0.25f }, modifier = Modifier.size(36.dp).clearAndSetSemantics {},
                color = Color.White, strokeWidth = 2.dp)
            else CircularProgressIndicator(Modifier.size(36.dp).clearAndSetSemantics {}, color = Color.White, strokeWidth = 2.dp)
        } else Text("!", color = Color.White, modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp))
    }
}

@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.jeerovan.comfer

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import com.jeerovan.comfer.data.ComferRepository
import android.content.res.Resources
import android.os.BatteryManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import coil.request.ImageRequest
import com.jeerovan.comfer.ui.theme.ComferTheme
import com.jeerovan.comfer.utils.CommonUtil.isDefaultLauncher
import com.jeerovan.comfer.utils.CommonUtil.openAppListing
import com.jeerovan.comfer.utils.CommonUtil.openUrl
import kotlin.math.PI
import kotlin.math.absoluteValue
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.text.TextUtils
import android.view.SoundEffectConstants
import android.view.View
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.*
import androidx.compose.ui.text.style.TextAlign
import coil.compose.AsyncImage
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.graphics.Shape
import com.jeerovan.comfer.utils.CommonUtil.getShapeFromShape
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.runtime.saveable.rememberSaveable
import com.jeerovan.comfer.notifications.HomeSetupSheet
import com.jeerovan.comfer.notifications.NotificationAccessOnboarding
import com.jeerovan.comfer.notifications.NotificationInboxActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.compose.runtime.withFrameNanos

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.os.Trace
import android.provider.AlarmClock
import android.util.Log
import android.view.WindowManager
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import android.view.ContextThemeWrapper
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.text.ifEmpty
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.TextUnit
import com.jeerovan.comfer.utils.CommonUtil.getFontWeightFromString
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.abs

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.ui.graphics.StrokeCap
import java.util.Calendar

import androidx.compose.ui.layout.onGloballyPositioned
import kotlin.math.atan2
import com.jeerovan.comfer.utils.CommonUtil.handleStartActivity

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import com.google.android.play.core.install.model.InstallStatus
import com.jeerovan.comfer.utils.CommonUtil.doesMatchSearch
import com.jeerovan.comfer.utils.KeyboardLayoutEngine
import com.jeerovan.comfer.utils.KeyboardLocale
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.resolveAsTypeface
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlin.math.pow

import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.outlined.Workspaces
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import com.jeerovan.comfer.utils.CommonUtil
import kotlinx.coroutines.Job


data class Contact(
    val id: Long,
    val name: String?,
    val photoUri: Uri?,
    val number: String?
)

// Enum to manage the active tab state
enum class SearchTab {
    APPS, CONTACTS
}

enum class SwipeDirection {
    TOP, LEFT, BOTTOM, RIGHT
}

internal fun calculateSwipeEdgeOffset(
    direction: SwipeDirection,
    width: Float,
    height: Float,
    handSize: Float,
    outsideTarget: Boolean,
): Offset {
    val centerX = width / 2f - handSize / 2f
    val centerY = height / 2f - handSize / 2f
    return when (direction) {
        SwipeDirection.TOP -> Offset(centerX, if (outsideTarget) -handSize else 0f)
        SwipeDirection.BOTTOM -> Offset(centerX, if (outsideTarget) height else height - handSize)
        SwipeDirection.LEFT -> Offset(if (outsideTarget) -handSize else 0f, centerY)
        SwipeDirection.RIGHT -> Offset(if (outsideTarget) width else width - handSize, centerY)
    }
}

@Composable
fun SwipeHelper(
    start: SwipeDirection,
    end: SwipeDirection,
    handSize: Dp = 48.dp,
    modifier: Modifier = Modifier,
    remainVisibleInsideTarget: Boolean = false,
    handModifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.TopStart,
    ) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val handSizePx = with(LocalDensity.current) { handSize.toPx() }
        val transition = rememberInfiniteTransition(label = "swipeTransition")
        val progress by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1500, easing = CubicBezierEasing(
                    0.4f,
                    0.0f,
                    1.0f,
                    1.0f
                )
                ),
                repeatMode = RepeatMode.Restart
            ),
            label = "progress"
        )

        val startOffset = calculateSwipeEdgeOffset(
            direction = start,
            width = width,
            height = height,
            handSize = handSizePx,
            outsideTarget = false,
        )
        val endOffset = calculateSwipeEdgeOffset(
            direction = end,
            width = width,
            height = height,
            handSize = handSizePx,
            outsideTarget = !remainVisibleInsideTarget,
        )

        // Only placement and opacity change on each tick. Keep the same RTL-aware offset.
        Box(
            modifier = Modifier
                .offset {
                    val fraction = progress
                    IntOffset(
                        (startOffset.x + (endOffset.x - startOffset.x) * fraction).roundToInt(),
                        (startOffset.y + (endOffset.y - startOffset.y) * fraction).roundToInt(),
                    )
                }
                .size(handSize)
                .graphicsLayer {
                    alpha = if (remainVisibleInsideTarget) 1f else 1f - progress / 2f
                }
                .background(Color.Black, CircleShape)
                .then(handModifier),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Filled.TouchApp,
                contentDescription = null,
                tint = Color.White
            )
        }
    }
}


@Composable
fun DoubleTapHint(modifier: Modifier = Modifier) {
    val infiniteTransition = rememberInfiniteTransition()

    // Pulse animation for the 'Double Tap' feel (two quick pulses)
    val scale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 1000
                0.8f at 100
                1f at 200
                0.8f at 300
                1f at 400
            },
            repeatMode = RepeatMode.Restart
        )
    )

    Box(contentAlignment = Alignment.Center,
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.7f), CircleShape)
            .padding(4.dp)
    ) {
        Icon(
            imageVector = Icons.Default.TouchApp,
            contentDescription = null,
            modifier = Modifier
                .size(40.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                },
            tint = Color.White
        )
    }
}

@Composable
fun SingleTapHint(modifier: Modifier = Modifier) {
    val infiniteTransition = rememberInfiniteTransition()

    // Single pulse animation for the 'Single Tap' feel
    val scale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 1000
                0.8f at 200
                1f at 400
            },
            repeatMode = RepeatMode.Restart
        )
    )

    Box(contentAlignment = Alignment.Center,
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.7f), CircleShape)
            .padding(4.dp)
    ) {
        Icon(
            imageVector = Icons.Default.TouchApp,
            contentDescription = null,
            modifier = Modifier
                .size(40.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                },
            tint = Color.White
        )
    }
}

data class BatteryState(val level: Int, val isCharging: Boolean)

private const val MAIN_WIDGET_HOST_ID = 1025
private const val LEFT_SIDE_WIDGET_HOST_ID = 1024
private const val RIGHT_SIDE_WIDGET_HOST_ID = 1026
private const val BOUND_WIDGETS_KEY = "bound_widgets_v2"

// Serializes AppWidgetHost.createView calls across all WidgetInstance composables
// so N widgets don't pile onto the Main thread at once. Waiting coroutines
// suspend off-Main instead of blocking the message queue. Reduces ANR risk
// from RemoteViews inflation bursts.
private val widgetCreateMutex = Mutex()

// AnimatedVisibility disposes a side widget screen after its exit animation.
// Keep the already-inflated host views for the lifetime of their AppWidgetHost so
// reopening the same screen can reattach them instead of reinflating RemoteViews
// on Main. Weak host keys avoid extending a host/activity lifetime.
private object WidgetHostViewCache {
    private val views = WeakHashMap<AppWidgetHost, MutableMap<Int, AppWidgetHostView>>()
    private val invalidatedIds = WeakHashMap<AppWidgetHost, MutableSet<Int>>()

    fun acquire(host: AppWidgetHost, widgetId: Int): AppWidgetHostView? {
        // A newly composed bound widget is allowed to own/cache this ID again.
        invalidatedIds[host]?.remove(widgetId)
        val hostViews = views[host] ?: return null
        val cached = hostViews[widgetId] ?: return null
        if (!canReuseCachedWidgetView(hasParent = cached.parent != null)) return null

        hostViews.remove(widgetId)
        if (hostViews.isEmpty()) views.remove(host)
        return cached
    }

    fun release(host: AppWidgetHost, widgetId: Int, view: AppWidgetHostView) {
        if (invalidatedIds[host]?.contains(widgetId) == true) return
        // Keep the first released instance. During an enter/exit overlap this
        // prevents an outgoing owner from replacing another reusable view.
        views.getOrPut(host) { mutableMapOf() }.putIfAbsent(widgetId, view)
    }

    fun remove(host: AppWidgetHost, widgetId: Int) {
        invalidatedIds.getOrPut(host) { mutableSetOf() }.add(widgetId)
        views[host]?.let { hostViews ->
            hostViews.remove(widgetId)
            if (hostViews.isEmpty()) views.remove(host)
        }
    }
}

@Serializable
data class PersistableBoundWidget(
    val widgetId: Int,
    val providerPackage: String,
    val providerClass: String,
    val gridX: Int,
    val gridY: Int,
    val spanX: Int,
    val spanY: Int,
    val portableId: String? = null,
    val pending: Boolean = false,
)

data class BoundWidget(
    val widgetId: Int,
    val providerInfo: AppWidgetProviderInfo,
    var gridX: Int,
    var gridY: Int,
    var spanX: Int,
    var spanY: Int,
    val original: PersistableBoundWidget? = null,
    val projected: PersistableBoundWidget? = null,
    val setupLabel: String? = null,
)

data class WidgetProviderGroup(
    val appName: String,
    val packageName: String,
    val providers: List<AppWidgetProviderInfo>
)

class MainActivity : AppCompatActivity() {
    private val appInfoViewModel: AppInfoViewModel by viewModels()
    private val settingsViewModel:SettingsViewModel by viewModels()
    private val mainViewModel: MainViewModel by viewModels()
    private val contactsViewModel: ContactsViewModel by viewModels()

    // Widgets
    private lateinit var widgetHosts: WidgetHostManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(launcherSavedState(savedInstanceState))
        // Consolidated Widget Host Management
        // App-scoped singleton: hosts created once per process, reused across
        // Activity recreations (avoids repeated Binder registration + leaks).
        widgetHosts = (application as ComferApp).widgetHostManager
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                mainViewModel.onBackButtonPressed()
            }
        })
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // Older devices get the status bar color from Home's theme at window creation.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        // Handle display cutout
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
        windowInsetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
        windowInsetsController.hide(WindowInsetsCompat.Type.navigationBars())

        lifecycleScope.launch {
            var checkedBindings = false
            // Home may remain visible without a module Activity or a new
            // connectivity callback. Share the existing conflated collectors.
            val homeRefresh = HomeLayoutRefresh {
                if (BuildConfig.DEBUG) Log.d("HomeSync", "Visible Home refresh")
                (application as ComferApp).requestWorkspaceSync(
                    includePlacement = BuildConfig.COMFER_LAYOUT_SYNC
                )
            }
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                StartupCoordinator.awaitReady()
                // Cancel the timer on pause. The application owns any in-flight exchange.
                launch { homeRefresh.whileResumed() }
                if (!checkedBindings) launch {
                    try {
                        checkedBindings = WidgetRestoreActivity.reclaimInterruptedBindings(application as ComferApp)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w("WidgetRestore", "Interrupted widget cleanup deferred", error)
                    }
                }
                LauncherLayoutActivation.changes.collect {
                    val key = LauncherLayoutActivation.PENDING_LOCALE
                    val tags = PreferenceManager.getString(applicationContext, key, null) ?: return@collect
                    settingsViewModel.refreshRestoredHome()
                    mainViewModel.refreshRestoredHome()
                    if (PreferenceManager.getString(applicationContext, key, null) == tags) {
                        androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(
                            androidx.core.os.LocaleListCompat.forLanguageTags(tags))
                        PreferenceManager.clear(applicationContext, key)
                    }
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                settingsViewModel.uiState.collect { settings ->
                    if (settings.topBarVisible) {
                        windowInsetsController.show(WindowInsetsCompat.Type.statusBars())
                    } else {
                        windowInsetsController.hide(WindowInsetsCompat.Type.statusBars())
                    }
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Catch up on returning Home and switch at the solar boundary
                // while visible, independently of deferred background jobs.
                while (true) {
                    mainViewModel.refreshScheduledWallpaper()
                    val now = System.currentTimeMillis()
                    val untilBoundary = withContext(Dispatchers.IO) { wallpaperSchedule(applicationContext, now).nextChange - now }
                    delay(untilBoundary.coerceIn(1_000L, 60_000L))
                }
            }
        }

        setContent {
            ComferTheme {
                LauncherScreen(
                    appInfoViewModel,
                    settingsViewModel,
                    mainViewModel,
                    contactsViewModel,
                    widgetHosts = widgetHosts
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        InstallationLossWatch.wake()
        settingsViewModel.loadSettings()
        mainViewModel.reloadImagePath()
        // Preserve lifecycle order; the manager applies pending RemoteViews on Main.
        widgetHosts.startListening()
    }

    override fun onStop(){
        super.onStop()
        widgetHosts.stopListening()
        mainViewModel.unloadWallpaperIfInteractive()
    }
}

@Composable
fun WidgetHostScreen(
    modifier:Modifier = Modifier,
    appWidgetManager: AppWidgetManager,
    appWidgetHost: AppWidgetHost,
    widgetPrefsTitle: String,
    gridColumns: Int,
    onSwipeLeft: () -> Unit,
    onSwipeRight: () -> Unit,
    onLongPressGuideCompleted: () -> Unit = {},
    providerInventoryLoader: suspend (Context) -> WidgetProviderInventory? = ::getWidgetProviderInventory,
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val stringWidgetBindingCancelled = stringResource(R.string.widget_binding_cancelled)
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    var editMode by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }
    val boundWidgets = remember { mutableStateListOf<BoundWidget>() }
    var inventory by remember { mutableStateOf<WidgetProviderInventory?>(null) }
    var pickerGroups by remember(inventory) { mutableStateOf<List<WidgetProviderGroup>?>(null) }
    val isDarkTheme = isSystemInDarkTheme()
    val activation by LauncherLayoutActivation.changes.collectAsState()
    var loadedGeneration by remember { mutableStateOf(-1L) }
    fun syncAndRefreshProviders(rows: Int): Job = coroutineScope.launch {
        StartupCoordinator.awaitReady()
        // A failed query is not an uninstall. Retry on the next normal resume.
        val snapshot = providerInventoryLoader(context) ?: return@launch
        if (loadedGeneration != activation || boundWidgets.any { it.original != null }) {
            val loaded = withContext(Dispatchers.IO) {
                loadWidgets(context, widgetPrefsTitle, snapshot.providers, gridColumns, rows)
            }
            boundWidgets.clear()
            boundWidgets.addAll(loaded)
            loadedGeneration = activation
        } else {
            val available = snapshot.providers.mapTo(mutableSetOf()) { it.provider }
            val removed = boundWidgets.filter { it.providerInfo.provider !in available }
            if (removed.isNotEmpty()) {
                removed.forEach {
                    WidgetHostViewCache.remove(appWidgetHost, it.widgetId)
                    appWidgetHost.deleteAppWidgetId(it.widgetId)
                }
                boundWidgets.removeAll(removed.toSet())
                saveWidgets(context, widgetPrefsTitle, boundWidgets)
            }
        }
        inventory = snapshot
    }
    fun refreshWidgets(){
        val providerClasses = boundWidgets
            .map { it.providerInfo.provider.className }
            .distinct()

        // Send an update broadcast for each provider class
        providerClasses.forEach { className ->
            try {
                val providerClass = Class.forName(className)
                val componentName = ComponentName(context, providerClass)
                val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)

                if (appWidgetIds.isNotEmpty()) {
                    val intent = Intent(context, providerClass).apply {
                        action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, appWidgetIds)
                    }
                    context.sendBroadcast(intent)
                }
            } catch (_: ClassNotFoundException) {
            // Handle case where the provider class can't be found, if necessary
            }
        }
    }
    // This effect runs when the composable first launches and any time isDarkTheme changes.
    LaunchedEffect(isDarkTheme, ) {
        // Find all unique provider classes from the currently bound widgets
        withContext(Dispatchers.IO) {
            refreshWidgets()
        }
    }

    BoxWithConstraints(
        modifier = modifier
            //.border(width=1.dp,Color.Blue)
            .detectSwipes(
                Unit,
                onSwipeLeft = onSwipeLeft,
                onSwipeRight = onSwipeRight
            )
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        if (editMode) {
                            editMode = false
                        }
                    },
                    onLongPress = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        editMode = !editMode
                        onLongPressGuideCompleted()
                    }
                )
            }
    ) {
        // 1. Get exact dimensions available to this Box
        // maxHeight and maxWidth are provided by BoxWithConstraintsScope
        val containerHeight = maxHeight
        val containerWidth = maxWidth

        // 2. Perform your Grid Calculations here (inside the scope)
        val gapWidth = 8.dp

        // Convert Dp to Px for math
        // LocalDensity is available here
        val density = LocalDensity.current

        val windowHeightPx = with(density) { containerHeight.toPx() }
        val screenWidthPx = with(density) { containerWidth.toPx() }
        val gapWidthPx = with(density) { gapWidth.toPx() }

        val totalHorizontalGapPx = (gridColumns + 1) * gapWidthPx
        val totalAvailableWidth = screenWidthPx - totalHorizontalGapPx
        val cellWidthPx = totalAvailableWidth / gridColumns

        val minHeightPx = cellWidthPx // Assuming square cells
        val totalGridRows = floor(windowHeightPx / (minHeightPx + gapWidthPx)).toInt()

        val totalVerticalGapPx = (totalGridRows + 1) * gapWidthPx
        val totalAvailableHeight = windowHeightPx - totalVerticalGapPx
        val cellHeightPx = if (totalGridRows > 0) totalAvailableHeight / totalGridRows else 0f

        val currentGridRows by rememberUpdatedState(totalGridRows)
        DisposableEffect(context, lifecycleOwner, activation, totalGridRows, gridColumns, widgetPrefsTitle) {
            var job: Job? = null
            var listener: Job? = null
            fun refresh() {
                if (totalGridRows <= 0 || !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
                job?.cancel()
                job = syncAndRefreshProviders(totalGridRows)
            }
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME && totalGridRows > 0) {
                    if (listener?.isActive == true) {
                        refresh()
                    } else {
                        listener = coroutineScope.launch {
                            widgetPackageUpdates(context).collect { refresh() }
                        }
                    }
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                listener?.cancel()
                job?.cancel()
            }
        }

        fun createWidgetView(provider: AppWidgetProviderInfo,widgetId:Int){
            val position = findNextAvailableCell(boundWidgets, gridColumns,totalGridRows)
            if(position != null) {
                val newWidget = BoundWidget(widgetId, provider, position.first, position.second, 3, 3)
                boundWidgets.add(newWidget)
                coroutineScope.launch {
                    saveWidgets(context, widgetPrefsTitle, boundWidgets)
                }
        } else {
            coroutineScope.launch(Dispatchers.IO) {
                appWidgetHost.deleteAppWidgetId(widgetId)
            }
        }
    }

        val configureWidgetLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val appWidgetId = result.data?.getIntExtra(
                AppWidgetManager.EXTRA_APPWIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID
            ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

            val provider = appWidgetManager.getAppWidgetInfo(appWidgetId)
            if (result.resultCode == Activity.RESULT_OK) {
                if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    if (provider != null) {
                        Log.i("configureWidgetLauncher", "Creating Widget:$appWidgetId:${provider.provider}")
                        createWidgetView(provider, appWidgetId)
                    } else {
                        appWidgetHost.deleteAppWidgetId(appWidgetId)
                        Log.i("configureWidgetLauncher", "Provider is NULL")
                    }
                } else {
                    Log.i("configureWidgetLauncher","Invalid widgetId")
                }
            } else {
                if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    coroutineScope.launch(Dispatchers.IO) {
                        appWidgetHost.deleteAppWidgetId(appWidgetId)
                    }
                }
                Toast.makeText(context, stringWidgetBindingCancelled, Toast.LENGTH_SHORT).show()
            }
        }
        fun checkConfigureWidget(provider: AppWidgetProviderInfo,appWidgetId:Int) {
            if (provider.configure != null) {
                // This widget needs configuration
                val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
                intent.component = provider.configure
                intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, provider.provider)
                // Use ActivityResultLauncher to start the activity and handle the result
                try {
                    Log.i("CheckConfigureWidget","Running configureWidgetLauncher")
                    configureWidgetLauncher.launch(intent)
                } catch (e:Exception){
                    Log.e( "configureWidgetLauncher.launch failed",e.toString())
                    createWidgetView(provider,appWidgetId)
                }
            } else {
                // No configuration needed, create the widget view directly
                Log.i("CheckConfigureWidget","Not Required")
                createWidgetView(provider, appWidgetId)
            }
        }
        val bindWidgetLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val appWidgetId = result.data?.getIntExtra(
                AppWidgetManager.EXTRA_APPWIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID
            ) ?: AppWidgetManager.INVALID_APPWIDGET_ID
            val provider = appWidgetManager.getAppWidgetInfo(appWidgetId)
            if (result.resultCode == Activity.RESULT_OK) {
                if( appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    if (provider != null) {
                        Log.i("BindWidgetLauncher", "Checking configuration")
                        checkConfigureWidget(provider, appWidgetId)
                    } else {
                        appWidgetHost.deleteAppWidgetId(appWidgetId)
                        Log.i("BindWidgetLauncher", "provider is null: $appWidgetId")
                    }
                } else {
                    Log.i("BindWidgetLauncher", "Invalid appWidgetId")
                }
            } else {
                // User cancelled the binding. Clean up the allocated ID.
                if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    coroutineScope.launch(Dispatchers.IO) {
                        appWidgetHost.deleteAppWidgetId(appWidgetId)
                    }
                }
                Toast.makeText(context, stringWidgetBindingCancelled, Toast.LENGTH_SHORT).show()
            }
        }

        if (boundWidgets.isEmpty() && !editMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.5f)),
                contentAlignment = Alignment.Center, // Center the Text inside the Box
            ) {
                Text(
                    text = stringResource(R.string.long_press_to_add_edit_widgets),
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 20.sp,
                    textAlign = TextAlign.Center, // Ensure placeholder text is centered
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp) // Inner padding for the text
                )
            }
        }
        if (currentGridRows > 0) {
            WidgetGrid(
                boundWidgets = boundWidgets,
                slot = widgetPrefsTitle,
                appWidgetHost = appWidgetHost,
                gapWidth,
                gridColumns,
                windowHeightPx,
                cellWidthPx,
                cellHeightPx,
                totalGridRows,
                editMode = editMode,
                onWidgetUpdate = {
                    coroutineScope.launch { saveWidgets(context, widgetPrefsTitle, boundWidgets) }
                },
                onWidgetRemove = { widgetToRemove ->
                    WidgetHostViewCache.remove(appWidgetHost, widgetToRemove.widgetId)
                    appWidgetHost.deleteAppWidgetId(widgetToRemove.widgetId)
                    boundWidgets.remove(widgetToRemove)
                    coroutineScope.launch {
                        saveWidgets(context, widgetPrefsTitle, boundWidgets)
                    }
                },
                onAddClick = { showPicker = true }
            )
        }

        if (showPicker) {
            LaunchedEffect(inventory) {
                if (pickerGroups == null) pickerGroups = inventory?.loadPickerGroups()
            }
            val boundProviders = boundWidgets.map { it.providerInfo.provider }.toSet()
            val availableGroups = remember(pickerGroups, boundProviders) {
                pickerGroups.orEmpty().mapNotNull { group ->
                    val available = group.providers.filterNot { it.provider in boundProviders }
                    if (available.isEmpty()) null else group.copy(providers = available)
                }
            }
            WidgetPickerFullScreen(
                onDismiss = { showPicker = false },
                onWidgetSelected = { provider ->
                    showPicker = false
                    coroutineScope.launch(Dispatchers.IO) {
                        val appWidgetId = appWidgetHost.allocateAppWidgetId()
                        Log.i("WidgetHost","Allocated WidgetId: $appWidgetId")
                        val canBind = appWidgetManager.bindAppWidgetIdIfAllowed(appWidgetId, provider.provider)
                        
                        withContext(Dispatchers.Main) {
                            if (canBind) {
                                checkConfigureWidget(provider,appWidgetId)
                            } else {
                                Log.i("WidgetHost","Can NOT bind: $appWidgetId")
                                val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND).apply {
                                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, provider.provider)
                                }
                                try {
                                    Log.i("WidgetHost","Calling bindWidgetLauncher")
                                    bindWidgetLauncher.launch(intent)
                                } catch (e:Exception){
                                    launch(Dispatchers.IO) {
                                        if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                                            appWidgetHost.deleteAppWidgetId(appWidgetId)
                                        }
                                    }
                                    Log.i("bindWidgetLauncher.launch failed", e.toString())
                                }
                            }
                        }
                    }
                },
                widgetProviderGroups = availableGroups
            )
        }
    }
}

// --- Widget Grid ---
@Composable
fun WidgetGrid(
    boundWidgets: List<BoundWidget>,
    slot: String,
    appWidgetHost: AppWidgetHost,
    gapWidth: Dp,
    gridColumns: Int,
    windowHeightPx: Float,
    cellWidthPx: Float,
    cellHeightPx: Float,
    totalGridRows: Int,
    editMode: Boolean,
    onWidgetUpdate: () -> Unit,
    onWidgetRemove: (BoundWidget) -> Unit,
    onAddClick: () -> Unit
) {
    var beingRearranged by remember { mutableStateOf(false) }
    val gapWidthPx = with(LocalDensity.current) { gapWidth.toPx() }

    val heightRows = boundWidgets.maxOfOrNull { it.gridY + it.spanY } ?: 0
    val page = if (heightRows > totalGridRows && boundWidgets.any { it.original != null }) {
        val h = with(LocalDensity.current) { (heightRows * (cellHeightPx + gapWidthPx) + gapWidthPx).toDp() }
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).height(h)
    } else Modifier.fillMaxSize()
    Box(modifier = page.padding(horizontal = gapWidth)) {
        boundWidgets.forEach { widget ->
            key(widget.original?.portableId, widget.widgetId) {
                if (widget.widgetId < 0 && widget.original != null) {
                    PendingHomeWidget(widget, slot, cellWidthPx, cellHeightPx, gapWidthPx)
                } else WidgetInstance(
                    widget = widget,
                    allWidgets = boundWidgets,
                    appWidgetHost = appWidgetHost,
                    editMode = editMode,
                    gridColumns,
                    windowHeightPx,
                    cellWidthPx = cellWidthPx,
                    cellHeightPx = cellHeightPx,
                    gapPx = gapWidthPx,
                    onUpdate = onWidgetUpdate,
                    onRemove = onWidgetRemove,
                    beingRearranged = {flag:Boolean -> beingRearranged = flag}
                )
            }
        }
        if(editMode && !beingRearranged){
            val position = findNextAvailableCell(boundWidgets,gridColumns,totalGridRows)
            if(position != null) {
                WidgetAddButton(
                    position,
                    cellWidthPx,
                    cellHeightPx,
                    gapWidthPx,
                    onAddClick
                )
            }
        }
    }
}
@Composable
fun WidgetAddButton(
    buttonPosition: Pair<Int,Int>,
    cellWidthPx: Float,
    cellHeightPx: Float,
    gapPx: Float,
    onAddClick: () -> Unit
) {

    val view = LocalView.current
    val gridX = buttonPosition.first
    val gridY = buttonPosition.second
    val spanX = 3
    val spanY = 3
    val initialX = (gridX * (cellWidthPx + gapPx))
    val initialY = (gridY * (cellHeightPx + gapPx)) + gapPx
    val initialWidth = (spanX * cellWidthPx) + ((spanX - 1) * gapPx)
    val initialHeight = (spanY * cellHeightPx) + ((spanY - 1) * gapPx)

    var position by remember { mutableStateOf(Offset(initialX, initialY)) }
    var size by remember { mutableStateOf(IntSize(initialWidth.roundToInt(), initialHeight.roundToInt())) }

    // Re-sync position and size if the widget's grid properties change externally
    LaunchedEffect(gridX, gridY) {
        position = Offset(initialX, initialY)
        size = IntSize(initialWidth.roundToInt(), initialHeight.roundToInt())
    }
    val density = LocalDensity.current
    Box(
        modifier = Modifier
            .offset { IntOffset(position.x.roundToInt(), position.y.roundToInt()) }
            .size(with(density) { size.width.toDp() }, with(density) { size.height.toDp() })
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.primary,
                shape = RoundedCornerShape(16.dp)
            )
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        view.playLauncherClick()
                        onAddClick()
                    }
                )
            },
        contentAlignment = Alignment.Center
    ){
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.7f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.Add,
                stringResource(R.string.add_widget))
        }
    }
}

@Composable
private fun WidgetInstance(
    widget: BoundWidget,
    allWidgets: List<BoundWidget>,
    appWidgetHost: AppWidgetHost,
    editMode: Boolean,
    gridColumns: Int,
    windowHeightPx: Float,
    cellWidthPx: Float,
    cellHeightPx: Float,
    gapPx: Float,
    onUpdate: () -> Unit,
    onRemove: (BoundWidget) -> Unit,
    beingRearranged: (Boolean) -> Unit
) {
    val view = LocalView.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    // Capture density and providerInfo during composition
    val density = LocalDensity.current
    val appWidgetProviderInfo = remember { widget.providerInfo }
    val providerName = remember(appWidgetProviderInfo) {
        appWidgetProviderInfo.provider.flattenToShortString()
    }
    val isKnownUnsafeProvider = remember(providerName) {
        WidgetInflationGuard.isKnownUnsafe(providerName)
    }

    // Initial grid-based calculations
    val initialX = (widget.gridX * (cellWidthPx + gapPx))
    val initialY = (widget.gridY * (cellHeightPx + gapPx)) + gapPx
    val initialWidth = (widget.spanX * cellWidthPx) + ((widget.spanX - 1) * gapPx)
    val initialHeight = (widget.spanY * cellHeightPx) + ((widget.spanY - 1) * gapPx)

    var position by remember { mutableStateOf(Offset(initialX, initialY)) }
    var size by remember { mutableStateOf(IntSize(initialWidth.roundToInt(), initialHeight.roundToInt())) }
    var widgetUpdated by remember { mutableStateOf(false) }

    // Widget view state management
    var hostView by remember(widget.widgetId, appWidgetHost) {
        mutableStateOf(
            if (isKnownUnsafeProvider) null
            else WidgetHostViewCache.acquire(appWidgetHost, widget.widgetId)
        )
    }
    var isLoading by remember(widget.widgetId, appWidgetHost) {
        mutableStateOf(hostView == null && !isKnownUnsafeProvider)
    }
    var hasError by remember { mutableStateOf(false) }
    var isQuarantined by remember { mutableStateOf(false) }
    var isUnsupported by remember { mutableStateOf(isKnownUnsafeProvider) }
    var retryGeneration by remember { mutableIntStateOf(0) }

    // Re-sync position and size if the widget's grid properties change externally
    LaunchedEffect(widget.gridX, widget.gridY, widget.spanX, widget.spanY) {
        position = Offset(initialX, initialY)
        size = IntSize(initialWidth.roundToInt(), initialHeight.roundToInt())
    }

    // Async widget initialization to prevent ANR.
    // createView must run on Main (View creation constraint), so we:
    //  - run the options Binder call on IO
    //  - yield to the next frame so the first frame (window focus) is never
    //    delayed by RemoteViews inflation
    //  - serialize host creation. On API 26+ the framework can prepare RemoteViews
    //    asynchronously, so the slow-provider guard measures only synchronous work.
    LaunchedEffect(widget.widgetId, retryGeneration) {
        if (isKnownUnsafeProvider) {
            WidgetHostViewCache.remove(appWidgetHost, widget.widgetId)
            hostView = null
            isUnsupported = true
            isLoading = false
            return@LaunchedEffect
        }

        if (hostView != null) {
            isLoading = false
            hasError = false
            isQuarantined = false
            return@LaunchedEffect
        }

        WidgetHostViewCache.acquire(appWidgetHost, widget.widgetId)?.let { cachedView ->
            hostView = cachedView
            isLoading = false
            hasError = false
            isQuarantined = false
            return@LaunchedEffect
        }

        isLoading = true
        hasError = false
        isQuarantined = false
        isUnsupported = false

        if (withContext(Dispatchers.IO) {
                WidgetInflationGuard.isQuarantined(context, providerName)
            }) {
            isQuarantined = true
            isLoading = false
            return@LaunchedEffect
        }

        // Capture size values during composition context
        val width = with(density) { size.width.toDp().value.toInt() }
        val height = with(density) { size.height.toDp().value.toInt() }

        val options = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, width)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, height)
        }

        // 1. Heavy Binder (IPC) calls on the IO dispatcher
        withContext(Dispatchers.IO) {
            try {
                val appWidgetManager = AppWidgetManager.getInstance(context)
                appWidgetManager.updateAppWidgetOptions(widget.widgetId, options)
            } catch (e: Exception) {
                Log.e("WidgetInstance", "Error updating widget options", e)
            }
        }

        // 2. Yield to the next frame so the first frame (window focus) is never
        //    delayed by widget RemoteViews inflation.
        withFrameNanos { }

        // 3. Serialize createView so N widgets don't pile onto Main at once.
        widgetCreateMutex.withLock {
            withContext(Dispatchers.Main) {
                try {
                    val themedContext = ContextThemeWrapper(
                        context.applicationContext,
                        android.R.style.Theme_DeviceDefault
                    )

                    val startedAt = SystemClock.elapsedRealtime()
                    Trace.beginSection("widgetInflate:${providerName.take(80)}")
                    val view = try {
                        // Host registration and view mutations must remain on Main.
                        appWidgetHost.createView(
                            themedContext,
                            widget.widgetId,
                            appWidgetProviderInfo
                        )
                    } finally {
                        Trace.endSection()
                        val durationMs = SystemClock.elapsedRealtime() - startedAt
                        if (durationMs >= 500) {
                            Log.w(
                                "WidgetInstance",
                                "Slow widget inflation provider=$providerName durationMs=$durationMs"
                            )
                        }
                        withContext(Dispatchers.IO) {
                            WidgetInflationGuard.recordDuration(context, providerName, durationMs)
                        }
                    }

                    hostView = view
                    isLoading = false
                } catch (e: Exception) {
                    Log.e("WidgetInstance", "Error setting up widget view", e)
                    hasError = true
                    isLoading = false
                }
            }
        }
    }

    DisposableEffect(appWidgetHost, widget.widgetId, hostView) {
        val ownedView = hostView
        onDispose {
            if (ownedView != null) {
                WidgetHostViewCache.release(appWidgetHost, widget.widgetId, ownedView)
            }
        }
    }

    val windowWidthPx = with(density) { LocalConfiguration.current.screenWidthDp.dp.toPx() }
    val minWidgetSizePx = with(density) { 40.dp.toPx() }

    fun getBundleOptionsFromCurrentSize(): Bundle {
        val width = with(density) { size.width.toDp().value.toInt() }
        val height = with(density) { size.height.toDp().value.toInt() }
        return Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, width)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, height)
        }
    }

    Box { // Parent container for the widget and its handles
        // Main widget Box, which is also the repositioning drag area
        Box(
            modifier = Modifier
                .offset { IntOffset(position.x.roundToInt(), position.y.roundToInt()) }
                .size(with(density) { size.width.toDp() }, with(density) { size.height.toDp() })
                .border(
                    width = if (editMode) 1.dp else 0.dp,
                    color = if (editMode) MaterialTheme.colorScheme.primary else Color.Transparent,
                    shape = RoundedCornerShape(16.dp)
                )
                .pointerInput(editMode, allWidgets) {
                    if (editMode) {
                        detectDragGestures(
                            onDragEnd = {
                                val finalGridX = ((position.x) / (cellWidthPx + gapPx)).roundToInt()
                                val finalGridY =
                                    ((position.y - gapPx) / (cellHeightPx + gapPx)).roundToInt()

                                if (widget.gridX != finalGridX || widget.gridY != finalGridY) {
                                    widget.gridX = finalGridX
                                    widget.gridY = finalGridY
                                    onUpdate()
                                }
                                position = Offset(
                                    widget.gridX * (cellWidthPx + gapPx),
                                    widget.gridY * (cellHeightPx + gapPx) + gapPx
                                )
                                beingRearranged(false)
                            }
                        ) { change, dragAmount ->
                            change.consume()
                            val newPos = Offset(
                                x = clampToAvailableRange(
                                    position.x + dragAmount.x,
                                    0f,
                                    windowWidthPx - size.width
                                ),
                                y = clampToAvailableRange(
                                    position.y + dragAmount.y,
                                    gapPx,
                                    windowHeightPx - size.height
                                )
                            )

                            val newGridX = ((newPos.x) / (cellWidthPx + gapPx)).roundToInt()
                                .coerceIn(0, maximumWidgetGridStart(gridColumns, widget.spanX))
                            val newGridY =
                                ((newPos.y - gapPx) / (cellHeightPx + gapPx)).roundToInt()
                                    .coerceAtLeast(0)
                            val proposedRect = IntRect(
                                newGridX,
                                newGridY,
                                newGridX + widget.spanX,
                                newGridY + widget.spanY
                            )

                            if (!isColliding(proposedRect, widget.widgetId, allWidgets)) {
                                position = newPos
                            }
                            beingRearranged(true)
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            when {
                isLoading -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(48.dp),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                hasError -> {
                    Text(
                        text = stringResource(R.string.could_not_load_widget),
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(8.dp),
                        textAlign = TextAlign.Center
                    )
                }
                isUnsupported -> {
                    Text(
                        text = stringResource(R.string.widget_provider_unsupported),
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(8.dp),
                        textAlign = TextAlign.Center
                    )
                }
                isQuarantined -> {
                    TextButton(
                        onClick = {
                            coroutineScope.launch(Dispatchers.IO) {
                                WidgetInflationGuard.clear(context, providerName)
                                withContext(Dispatchers.Main) { retryGeneration++ }
                            }
                        },
                    ) {
                        Text(stringResource(R.string.ui_retry_slow_widget))
                    }
                }
                hostView != null -> {
                    AndroidView(
                        // Never steal a live view from an outgoing composition.
                        // Mutating its ViewGroup during measure/visibility traversal
                        // caused repeatable framework NPE clusters in production.
                        factory = { requireNotNull(hostView) },
                        update = { view ->
                            if (!widgetUpdated) {
                                widgetUpdated = true
                                coroutineScope.launch(Dispatchers.IO) {
                                    try {
                                        val manager = AppWidgetManager.getInstance(context)
                                        manager.updateAppWidgetOptions(widget.widgetId, getBundleOptionsFromCurrentSize())
                                    } catch (e: Exception) {
                                        Log.e("WidgetInstance", "Error updating widget options on resize", e)
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        // --- Edit Mode Controls ---
        AnimatedVisibility(visible = editMode, enter = fadeIn(), exit = fadeOut()) {
            val handleSize = 12.dp
            val handleSizePx = with(density) { handleSize.toPx() }

            val onResizeEnd: () -> Unit = {
                val finalSpanX = max(1, (size.width / (cellWidthPx + gapPx)).roundToInt()).coerceAtMost(gridColumns - widget.gridX)
                val finalSpanY = max(1, (size.height / (cellHeightPx + gapPx)).roundToInt())

                val finalGridX = ((position.x) / (cellWidthPx + gapPx)).roundToInt()
                val finalGridY = ((position.y - gapPx) / (cellHeightPx + gapPx)).roundToInt()

                if (widget.spanX != finalSpanX || widget.spanY != finalSpanY || widget.gridX != finalGridX || widget.gridY != finalGridY) {
                    widget.spanX = finalSpanX
                    widget.spanY = finalSpanY
                    widget.gridX = finalGridX
                    widget.gridY = finalGridY
                    onUpdate()
                }

                position = Offset(widget.gridX * (cellWidthPx + gapPx), widget.gridY * (cellHeightPx + gapPx) + gapPx)
                size = IntSize(
                    (widget.spanX * cellWidthPx + (widget.spanX - 1) * gapPx).roundToInt(),
                    (widget.spanY * cellHeightPx + (widget.spanY - 1) * gapPx).roundToInt()
                )
                beingRearranged(false)
                widgetUpdated = false
            }

            val resizeModifier = Modifier
                .size(handleSize)
                .background(MaterialTheme.colorScheme.primary, CircleShape)

            // Right (Resize)
            Box(modifier = Modifier
                .offset(
                    x = with(density) { (position.x + size.width - handleSizePx / 2).toDp() },
                    y = with(density) { (position.y + size.height / 2 - handleSizePx / 2).toDp() }
                )
                .pointerInput(Unit) {
                    detectDragGestures(onDragEnd = { onResizeEnd() }) { change, dragAmount ->
                        change.consume()
                        val newWidth = clampToAvailableRange(
                            size.width + dragAmount.x,
                            minWidgetSizePx,
                            windowWidthPx - position.x
                        )
                        val newSpanX =
                            max(1, (newWidth / (cellWidthPx + gapPx)).roundToInt()).coerceAtMost(
                                (gridColumns - widget.gridX).coerceAtLeast(1)
                            )
                        val proposedRect = IntRect(
                            widget.gridX,
                            widget.gridY,
                            widget.gridX + newSpanX,
                            widget.gridY + widget.spanY
                        )

                        if (!isColliding(proposedRect, widget.widgetId, allWidgets)) {
                            size = IntSize(newWidth.roundToInt(), size.height)
                        }
                        beingRearranged(true)
                    }
                }
                .then(resizeModifier)
            )

            // Left (Resize)
            Box(modifier = Modifier
                .offset(
                    x = with(density) { (position.x - handleSizePx / 2).toDp() },
                    y = with(density) { (position.y + size.height / 2 - handleSizePx / 2).toDp() }
                )
                .pointerInput(Unit) {
                    detectDragGestures(onDragEnd = { onResizeEnd() }) { change, dragAmount ->
                        change.consume()
                        val newX = (position.x + dragAmount.x).coerceAtLeast(0f)
                        val widthChange = position.x - newX
                        val newWidth = (size.width + widthChange).coerceAtLeast(minWidgetSizePx)

                        val newGridX =
                            ((newX) / (cellWidthPx + gapPx)).roundToInt().coerceAtLeast(0)
                        val newSpanX = max(1, (newWidth / (cellWidthPx + gapPx)).roundToInt())

                        if (newGridX + newSpanX <= gridColumns) {
                            val proposedRect = IntRect(
                                newGridX,
                                widget.gridY,
                                newGridX + newSpanX,
                                widget.gridY + widget.spanY
                            )
                            if (!isColliding(proposedRect, widget.widgetId, allWidgets)) {
                                position = Offset(newX, position.y)
                                size = IntSize(newWidth.roundToInt(), size.height)
                            }
                        }
                        beingRearranged(true)
                    }
                }
                .then(resizeModifier)
            )

            // Bottom (Resize)
            Box(modifier = Modifier
                .offset(
                    x = with(density) { (position.x + size.width / 2 - handleSizePx / 2).toDp() },
                    y = with(density) { (position.y + size.height - handleSizePx / 2).toDp() }
                )
                .pointerInput(Unit) {
                    detectDragGestures(onDragEnd = { onResizeEnd() }) { change, dragAmount ->
                        change.consume()
                        val newHeight = clampToAvailableRange(
                            size.height + dragAmount.y,
                            minWidgetSizePx,
                            windowHeightPx - position.y
                        )
                        val newSpanY = max(1, (newHeight / (cellHeightPx + gapPx)).roundToInt())
                        val proposedRect = IntRect(
                            widget.gridX,
                            widget.gridY,
                            widget.gridX + widget.spanX,
                            widget.gridY + newSpanY
                        )

                        if (!isColliding(proposedRect, widget.widgetId, allWidgets)) {
                            size = IntSize(size.width, newHeight.roundToInt())
                        }
                        beingRearranged(true)
                    }
                }
                .then(resizeModifier)
            )

            // Top (Resize)
            Box(modifier = Modifier
                .offset(
                    x = with(density) { (position.x + size.width / 2 - handleSizePx / 2).toDp() },
                    y = with(density) { (position.y - handleSizePx / 2).toDp() }
                )
                .pointerInput(Unit) {
                    detectDragGestures(onDragEnd = { onResizeEnd() }) { change, dragAmount ->
                        change.consume()
                        val newY = (position.y + dragAmount.y).coerceAtLeast(gapPx)
                        val heightChange = position.y - newY
                        val newHeight = (size.height + heightChange).coerceAtLeast(minWidgetSizePx)

                        val newGridY =
                            ((newY - gapPx) / (cellHeightPx + gapPx)).roundToInt().coerceAtLeast(0)
                        val newSpanY = max(1, (newHeight / (cellHeightPx + gapPx)).roundToInt())

                        val proposedRect = IntRect(
                            widget.gridX,
                            newGridY,
                            widget.gridX + widget.spanX,
                            newGridY + newSpanY
                        )
                        if (!isColliding(proposedRect, widget.widgetId, allWidgets)) {
                            position = Offset(position.x, newY)
                            size = IntSize(size.width, newHeight.roundToInt())
                        }
                        beingRearranged(true)
                    }
                }
                .then(resizeModifier)
            )

            // Remove Button
            Box(
                modifier = Modifier
                    .offset { IntOffset(position.x.roundToInt(), position.y.roundToInt()) }
                    .size(
                        with(density) { size.width.toDp() },
                        with(density) { size.height.toDp() })
            ) {
                SmallFloatingActionButton(
                    onClick = {
                        view.playLauncherClick()
                        onRemove(widget)
                    },
                    modifier = Modifier.align(Alignment.TopEnd),
                    shape = CircleShape,
                    elevation = FloatingActionButtonDefaults.elevation(0.dp, 0.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = stringResource(R.string.remove_widget)
                    )
                }
            }
        }
    }
}

private fun isColliding(
    proposedRect: IntRect,
    currentWidgetId: Int,
    allWidgets: List<BoundWidget>
): Boolean {
    for (other in allWidgets) {
        if (other.widgetId == currentWidgetId) continue

        if (proposedRect.left >= other.gridX + other.spanX ||
            proposedRect.right <= other.gridX ||
            proposedRect.top >= other.gridY + other.spanY ||
            proposedRect.bottom <= other.gridY) {
            continue
        }
        return true
    }
    return false
}

// --- Full-Screen Widget Picker ---
@Composable
fun WidgetPickerFullScreen(
    onDismiss: () -> Unit,
    onWidgetSelected: (AppWidgetProviderInfo) -> Unit,
    widgetProviderGroups: List<WidgetProviderGroup>
) {
    val context = LocalContext.current
    val view = LocalView.current
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column {
            LazyVerticalGrid(
                columns = GridCells.Fixed(1),
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                items(widgetProviderGroups, key = { it.packageName }) { group ->
                    val appIcon by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
                        initialValue = null, key1 = group.packageName,
                    ) {
                        value = loadWidgetImage(128) {
                            context.packageManager.getApplicationIcon(group.packageName)
                        }
                    }
                    Card(elevation = CardDefaults.cardElevation(4.dp)) {
                        Column(Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (appIcon != null) {
                                    Image(
                                        bitmap = appIcon!!,
                                        contentDescription = null,
                                        modifier = Modifier.size(32.dp),
                                    )
                                } else {
                                    Spacer(Modifier.size(32.dp))
                                }
                                Spacer(Modifier.width(12.dp))
                                Text(group.appName, style = MaterialTheme.typography.titleLarge)
                            }
                            Spacer(Modifier.height(16.dp))
                            androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                group.providers.forEach { provider ->
                                    WidgetPreviewItem(
                                        provider = provider,
                                        onSelected = {
                                            view.playLauncherClick()
                                            onWidgetSelected(provider)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

        }
        Box(modifier = Modifier.fillMaxSize()) { // Use a Box to control alignment
            SmallFloatingActionButton(
                onClick = {
                    view.playLauncherClick()
                    onDismiss()
                },
                shape = CircleShape,
                modifier = Modifier
                    .align(Alignment.BottomEnd) // Align to the bottom-right corner
                    .padding(16.dp) // Add standard margin from the edges
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.close),
                )
            }
        }
    }
}
@Composable
private fun WidgetPreviewItem(
    provider: AppWidgetProviderInfo,
    onSelected: () -> Unit
) {
    val context = LocalContext.current
    var previewBitmap by remember(provider) {
        mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    }
    var previewLoaded by remember(provider) { mutableStateOf(false) }
    var label by remember(provider) { mutableStateOf("") }

    LaunchedEffect(provider) {
        label = withContext(Dispatchers.IO) {
            try {
                provider.loadLabel(context.packageManager).orEmpty()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                provider.provider.shortClassName
            } catch (_: RuntimeException) {
                provider.provider.shortClassName
            }
        }
        previewBitmap = loadWidgetImage(256) {
            provider.loadPreviewImage(context, android.util.DisplayMetrics.DENSITY_DEFAULT)
                ?: provider.loadIcon(context, android.util.DisplayMetrics.DENSITY_DEFAULT)
        }
        previewLoaded = true
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(120.dp)
            .clickable(enabled = previewLoaded) { onSelected() }
    ) {
        if (previewBitmap != null) {
            Image(
                bitmap = previewBitmap!!,
                contentDescription = label,
                modifier = Modifier
                    .height(100.dp)
                    .fillMaxWidth(),
                contentScale = ContentScale.Fit
            )
        } else {
            // Show placeholder while loading
            Box(
                modifier = Modifier
                    .height(100.dp)
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                if (!previewLoaded) CircularProgressIndicator(modifier = Modifier.size(24.dp))
            }
        }
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2
        )
    }
}

// --- Utility & Persistence Functions ---
internal suspend fun getWidgetProviderInventory(context: Context): WidgetProviderInventory? = withContext(Dispatchers.IO) {
    readWidgetProviderInventory(
        queryProviders = { AppWidgetManager.getInstance(context).installedProviders },
        loadLabel = { packageName ->
            val packageManager = context.packageManager
            packageManager.getApplicationInfo(packageName, 0).loadLabel(packageManager).toString()
        },
    )
}

private suspend fun loadWidgets(
    context: Context,
    slot: String,
    installedProviders: List<AppWidgetProviderInfo>, columns: Int, rows: Int,
): List<BoundWidget> {
    val entity = ComferRepository.getWidgetPlacement(context, slot)
        ?: return emptyList()
    try {
        val persistableList = Json.decodeFromString<List<PersistableBoundWidget>>(entity.widgetsJson)

        val projected = fitRestoredWidgets(persistableList, columns, rows)
        val manager = AppWidgetManager.getInstance(context)
        return projected.mapIndexedNotNull { index, persist ->
            val component = ComponentName(persist.providerPackage, persist.providerClass)
            val provider = installedProviders.firstOrNull { it.provider == component }
            val original = persistableList[index].takeIf { it.portableId != null }
            if (provider == null && original == null) return@mapIndexedNotNull null
            val pending = original != null && (persist.pending || provider == null || persist.widgetId <= 0 ||
                manager.getAppWidgetInfo(persist.widgetId)?.provider != component)
            val label = if (pending && provider != null) {
                runCatching { provider.loadLabel(context.packageManager)?.toString() }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: persist.providerPackage
            } else null
            // Negative keys only identify placeholder cells for Compose and collision detection.
            BoundWidget(if (pending) -1 - index else persist.widgetId,
                provider ?: AppWidgetProviderInfo().apply { this.provider = component },
                persist.gridX, persist.gridY, persist.spanX, persist.spanY,
                original, persist.takeIf { original != null }, label)
        }
    } catch (e: Exception) {
        Log.e("LoadWidgets", "Error loading widgets", e)
        return emptyList()
    }
}

private suspend fun saveWidgets(
    context: Context,
    slot: String,
    widgets: List<BoundWidget>
) {
    val persistableList = widgets.map {
        val projected = it.projected
        val original = it.original
        if (projected != null && original != null) {
            // Moving a neighbour never writes this screen's geometry back over the desired one.
            original.copy(
                gridX = if (it.gridX == projected.gridX) original.gridX else it.gridX,
                gridY = if (it.gridY == projected.gridY) original.gridY else it.gridY,
                spanX = if (it.spanX == projected.spanX) original.spanX else it.spanX,
                spanY = if (it.spanY == projected.spanY) original.spanY else it.spanY,
            )
        } else PersistableBoundWidget(it.widgetId, it.providerInfo.provider.packageName,
            it.providerInfo.provider.className, it.gridX, it.gridY, it.spanX, it.spanY)
    }
    val jsonString = Json.encodeToString(persistableList)
    ComferRepository.saveWidgetPlacement(context, slot, jsonString)
    (context.applicationContext as? ComferApp)?.requestHomeEditSync()
}


private fun findNextAvailableCell(widgets: List<BoundWidget>,
                                  gridColumns: Int,
                                  gridRows: Int): Pair<Int, Int>? {
    val spanX = 3
    val spanY = 3
    // Iterate through rows up to the calculated max
    for (y in 0..(gridRows - spanY)) {
        for (x in 0..(gridColumns - spanX)) {
            val rect = IntRect(x, y, x + spanX, y + spanY)
            val collision = widgets.any {
                val otherRect = IntRect(it.gridX, it.gridY, it.gridX + it.spanX, it.gridY + it.spanY)
                rect.overlaps(otherRect)
            }
            if (!collision) {
                return Pair(x, y)
            }
        }
    }
    // No space was found within the dynamic grid bounds
    return null
}

@Immutable
data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun overlaps(other: IntRect): Boolean {
        return left < other.right && right > other.left && top < other.bottom && bottom > other.top
    }
}

@Composable
fun rememberBatteryState(enabled: Boolean): State<BatteryState> {
    if (!enabled) return remember { mutableStateOf(BatteryState(-1, false)) }
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    return produceState(initialValue = BatteryState(-1, false), key1 = context, key2 = lifecycle) {
        // callbackFlow adapts the callback-based BroadcastReceiver to a Coroutine Flow
        val batteryFlow = callbackFlow {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                    val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                    val batteryLevel = if (level != -1 && scale != -1) {
                        (level * 100 / scale.toFloat()).toInt()
                    } else {
                        -1
                    }

                    val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                    val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                            status == BatteryManager.BATTERY_STATUS_FULL

                    trySend(BatteryState(batteryLevel, isCharging))
                }
            }

            try {
                // Registering receiver is an IPC call; doing it on IO prevents Main Thread ANRs
                context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            } catch (e: Exception) {
                // Catches DeadSystemRuntimeException (Crash fix) and SecurityException
                e.printStackTrace()
            }

            awaitClose {
                try {
                    // Unregistering is also an IPC call; safe to do here as flowOn(IO) handles the context
                    context.unregisterReceiver(receiver)
                } catch (e: Exception) {
                    // Ignore exceptions during unregistration (e.g., if system service is dead)
                }
            }
        }.flowOn(Dispatchers.IO) // Register and unregister on IO. Android delivers onReceive on Main.

        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            batteryFlow.collect { value = it }
        }
    }
}



@Composable
internal fun BatteryStatusContent(
    settings: SettingsUiState,
    foregroundColor: Color,
    showBorder: Boolean,
    batteryState: BatteryState,
    glassBackground: Color? = null
) {
    val customColor = !settings.autoWallpapers && !settings.monochrome
    val baseColor = if(customColor) settings.batteryColor.copy(alpha = settings.batteryAlpha/100f) else foregroundColor
    val themeColor = rememberWidgetInk(settings, baseColor, glassBackground)
    val shadowColor = widgetShadowColor(themeColor).toArgb()
    val borderColor = if(showBorder) themeColor else Color.Transparent
    val showBatteryIcon = settings.showBatteryIcon
    val showBatteryPercentage = settings.showBatteryPercentage
    val fontFamily = settings.batteryFontFamily
    val fontWeight = getFontWeightFromString(settings.batteryFontWeight)
    val fontSize = settings.batteryFontSize.sp
    val batteryLevel = batteryState.level
    val isCharging = batteryState.isCharging
    val isLow = batteryLevel in 0..9
    val warningColor = Color.Red.copy(alpha = themeColor.alpha)
    val glass = settings.widgetGlassEffect
    val backdrop = settings.glassTextBackground
    val bodyBrush = remember(themeColor, glass, backdrop) {
        if (glass) Brush.verticalGradient(*GlassTextColors(themeColor, backdrop, WidgetGlassFinish.Detail).fill) else SolidColor(themeColor)
    }
    val warningBrush = remember(warningColor, glass) {
        if (glass) Brush.verticalGradient(*widgetGlassStops(warningColor)) else SolidColor(warningColor)
    }
    val levelBrush = if (isLow) warningBrush else bodyBrush

    // Calculate icon size based on font size
    val iconHeight = with(LocalDensity.current) { fontSize.toDp() * 0.6f}
    val iconWidth = iconHeight * 2 // Maintain a 2:1 aspect ratio

    Row(modifier = Modifier
        .border(width = 2.dp, color = borderColor, shape = RoundedCornerShape(8.dp))
        .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (showBatteryIcon) Box(
            modifier = Modifier
                .size(width = iconWidth, height = iconHeight)
                .padding(end = 4.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (themeColor.alpha == 0f) return@Canvas
                val strokeWidth = 2.dp.toPx()
                widgetHalo(themeColor) { halo, spread ->
                    drawRoundRect(color = halo, size = Size(size.width - strokeWidth, size.height),
                        style = Stroke(width = strokeWidth + spread * 2), cornerRadius = CornerRadius(2.dp.toPx()))
                    drawRoundRect(color = halo, topLeft = Offset(size.width - strokeWidth, size.height / 4),
                        size = Size(strokeWidth, size.height / 2), style = Stroke(width = spread * 2))
                }
                // Battery body
                drawRoundRect(
                    brush = bodyBrush,
                    size = Size(size.width - strokeWidth, size.height),
                    style = Stroke(width = strokeWidth),
                    cornerRadius = CornerRadius(2.dp.toPx())
                )
                // Battery terminal
                drawRoundRect(
                    brush = bodyBrush,
                    topLeft = Offset(size.width - strokeWidth, size.height / 4),
                    size = Size(strokeWidth, size.height / 2),
                    style = Fill
                )

                if (batteryLevel > 0) {
                    // Battery level
                    val levelWidth = (size.width - strokeWidth * 3) * (batteryLevel / 100f)
                    drawRoundRect(
                        brush = levelBrush,
                        topLeft = Offset(strokeWidth * 1.5f, strokeWidth * 1.5f),
                        size = Size(levelWidth, size.height - strokeWidth * 3),
                        cornerRadius = CornerRadius(1.dp.toPx())
                    )
                }

                if (isCharging) {
                    val path = Path().apply {
                        val w = size.width
                        val h = size.height
                        moveTo(w * 0.7f, h * 0.15f)
                        lineTo(w * 0.4f, h * 0.6f)
                        lineTo(w * 0.55f, h * 0.6f)
                        lineTo(w * 0.3f, h * 0.85f)
                        lineTo(w * 0.6f, h * 0.4f)
                        lineTo(w * 0.45f, h * 0.4f)
                        close()
                    }
                    widgetHalo(warningColor) { halo, spread -> drawPath(path, color = halo, style = Stroke(width = spread * 2)) }
                    drawPath(path, brush = warningBrush)
                }
            }
        }
        if (batteryLevel >= 0 && showBatteryPercentage) {
            EffectTextBlock(
                text = "$batteryLevel%",
                color = themeColor,
                fontSize = fontSize,
                fontFamily = fontFamily,
                fontWeight = fontWeight,
                shadowColor = shadowColor,
                glass = glass,
                glassFinish = WidgetGlassFinish.Detail,
                glassBackground = settings.glassTextBackground
            )
        }
    }
}

internal data class LauncherPaneSizes(
    val firstWidth: Int,
    val firstHeight: Int,
    val secondWidth: Int,
    val secondHeight: Int,
)

internal fun calculateLauncherPaneSizes(
    width: Int,
    height: Int,
    isLandscape: Boolean,
    portraitSecondPaneHeight: Int,
): LauncherPaneSizes {
    require(width >= 0 && height >= 0) { "Pane dimensions must be non-negative" }
    return if (isLandscape) {
        val firstWidth = width / 2
        LauncherPaneSizes(
            firstWidth = firstWidth,
            firstHeight = height,
            secondWidth = width - firstWidth,
            secondHeight = height,
        )
    } else {
        val secondHeight = portraitSecondPaneHeight.coerceIn(0, height)
        LauncherPaneSizes(
            firstWidth = width,
            firstHeight = height - secondHeight,
            secondWidth = width,
            secondHeight = secondHeight,
        )
    }
}

@Composable
internal fun LauncherTwoPaneLayout(
    isLandscape: Boolean,
    portraitSecondPaneHeight: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(modifier = modifier, content = content) { measurables, constraints ->
        require(measurables.size == 2) { "LauncherTwoPaneLayout requires exactly two panes" }
        val paneSizes = calculateLauncherPaneSizes(
            width = constraints.maxWidth,
            height = constraints.maxHeight,
            isLandscape = isLandscape,
            portraitSecondPaneHeight = portraitSecondPaneHeight.roundToPx(),
        )
        val firstPane = measurables[0].measure(
            Constraints.fixed(paneSizes.firstWidth, paneSizes.firstHeight),
        )
        val secondPane = measurables[1].measure(
            Constraints.fixed(paneSizes.secondWidth, paneSizes.secondHeight),
        )
        layout(constraints.maxWidth, constraints.maxHeight) {
            firstPane.placeRelative(0, 0)
            if (isLandscape) {
                secondPane.placeRelative(paneSizes.firstWidth, 0)
            } else {
                secondPane.placeRelative(0, paneSizes.firstHeight)
            }
        }
    }
}

@Composable
fun QuickListOverlay(apps: List<AppInfo>,
                     folders: Map<String,List<AppInfo>>,
                     appWidgetManager: () -> AppWidgetManager,
                     mainWidgetHost: () -> AppWidgetHost,
                     notificationPackages: List<String>,
                     settingsModel: SettingsViewModel,
                     batteryState: State<BatteryState>,
                     onSwipeUp: () -> Unit,
                     onSwipeRight: () -> Unit,
                     onSwipeLeft: () -> Unit,
                     onShowSearch:() -> Unit,
                     onDoubleTap: suspend () -> Unit,
                     wallpaperReady: Boolean = true,
                     isHomeVisible: () -> Boolean = { true }) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    var iconSize by remember { mutableStateOf(48.dp) }
    var iconShape: Shape by remember { mutableStateOf(CircleShape)}
    var isDefault by remember { mutableStateOf<Boolean?>(null) }
    val quickAppsGestureKey = HomeGuideStep.SWIPE_UP.preferenceKey
    val settingsLongPressKey = HomeGuideStep.SETTINGS.preferenceKey
    val widgetsLongPressKey = HomeGuideStep.WIDGETS.preferenceKey
    val recentAppsGestureKey = HomeGuideStep.RECENTS.preferenceKey
    val widgetClockTapKey = HomeGuideStep.CLOCK_TAP.preferenceKey
    val widgetClockLongPressKey = HomeGuideStep.CLOCK_LONG_PRESS.preferenceKey
    var recentAppsGestureShown by remember { mutableStateOf(true)}
    var quickGestureShown by remember { mutableStateOf(true)}
    var settingsLongPressShown by remember { mutableStateOf(true) }
    var widgetsLongPressShown by remember { mutableStateOf(true) }
    var widgetClockTapShown by remember { mutableStateOf(true) }
    var widgetClockLongPressShown by remember { mutableStateOf(true) }
    var inboxGestureShown by remember { mutableStateOf(true) }
    val inboxGestureKey = HomeGuideStep.INBOX.preferenceKey
    var offerNotificationAccess by rememberSaveable { mutableStateOf(false) }
    var offerWeather by rememberSaveable { mutableStateOf(false) }
    var feedbackShown by remember { mutableStateOf(true)}
    var guidePreferencesLoaded by remember { mutableStateOf(false) }
    val settings by settingsModel.uiState.collectAsState()

    var activeFolderId by remember { mutableStateOf<String?>(null) }
    var workspaceOpen by remember { mutableStateOf(false) }
    var pendingModule by remember { mutableStateOf<WorkspaceModule?>(null) }
    androidx.activity.compose.BackHandler(activeFolderId != null || workspaceOpen || pendingModule != null) {
        activeFolderId = null; workspaceOpen = false; pendingModule = null
    }

    val handleFolderTap: (String) -> Unit = { folderId ->
        if (pendingModule == null) { workspaceOpen = false; activeFolderId = folderId }
    }

    fun openDefaultLauncherSettings() {
        val intent = Intent(Settings.ACTION_HOME_SETTINGS)
        handleStartActivity(context,intent,null)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, context, settingsModel) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            isDefault = null
            guidePreferencesLoaded = false
            launch {
                isDefault = withContext(Dispatchers.IO) { isDefaultLauncher(context) }
            }
            StartupCoordinator.awaitReady()
            iconSize = PreferenceManager.getIconSize(context).dp
            iconShape = PreferenceManager.getIconShape(context)
            quickGestureShown = settingsModel.isStepGuideShown(context,quickAppsGestureKey)
            settingsLongPressShown = settingsModel.isStepGuideShown(context, settingsLongPressKey)
            widgetsLongPressShown = settingsModel.isStepGuideShown(context,widgetsLongPressKey)
            recentAppsGestureShown = settingsModel.isStepGuideShown(context,recentAppsGestureKey)
            widgetClockTapShown = settingsModel.isStepGuideShown(context,widgetClockTapKey)
            widgetClockLongPressShown = settingsModel.isStepGuideShown(context,widgetClockLongPressKey)
            inboxGestureShown = settingsModel.isStepGuideShown(context, inboxGestureKey)
            if (inboxGestureShown && PreferenceManager.getBoolean(context, PreferenceManager.PENDING_WEATHER_OFFER, false)) {
                offerWeather = true
            }
            feedbackShown = PreferenceManager.getFeedbackDialogShown(context)
            guidePreferencesLoaded = true
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                activeFolderId = null; workspaceOpen = false; pendingModule = null
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    fun onFeedbackDismiss(){
        feedbackShown = true
        PreferenceManager.setFeedbackDialogShown(context)
    }
    fun onFeedbackRateIt(){
        onFeedbackDismiss()
        openAppListing(context)
    }
    if (guidePreferencesLoaded && !feedbackShown && isDefault == true)
        FeedbackDialog(
        {onFeedbackDismiss()},
        {onFeedbackRateIt()}
    )
    val lowerPartHeight = 400.dp
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val widgetOrientation = if (isLandscape) {
        WidgetLayoutOrientation.LANDSCAPE
    } else {
        WidgetLayoutOrientation.PORTRAIT
    }
    val activeWidgetPositions = if (isLandscape) {
        settings.landscapeWidgetPositions
    } else {
        settings.widgetPositions
    }

    val glassBackground = rememberSystemGlassBackground(
        enabled = settings.widgetGlassEffect && !settings.autoWallpapers && !settings.monochrome
    )
    val isLightHour = PreferenceManager.isLightHour(context)
    // Keep photo-derived ink and glass contrast together. App icons use their own settings.
    val widgetSettings = if (wallpaperReady || !settings.autoWallpapers || settings.monochrome) settings
        else settings.copy(themedColors = null)
    val hourFgColor = if (isLightHour || widgetSettings.widgetBackdrop != null) {
        if(settings.monochrome) Color.Black else Color.White
    } else Color.White.copy(alpha = 0.7f)
    val hourBgColor = if(settings.monochrome) Color.Transparent else Color.Black
    val widgetPalette = widgetSettings.themedColors.takeIf { settings.showThemedText }
    val foregroundColor = widgetPalette?.let { Color(it.textFg) } ?: hourFgColor
    val backgroundColor = widgetPalette?.let { Color(it.textBg) } ?: hourBgColor

    var showWidgetSettings by remember { mutableStateOf(false) }
    val completedGuides = buildSet {
        if (quickGestureShown) add(HomeGuideStep.SWIPE_UP)
        if (settingsLongPressShown) add(HomeGuideStep.SETTINGS)
        if (widgetsLongPressShown) add(HomeGuideStep.WIDGETS)
        if (recentAppsGestureShown) add(HomeGuideStep.RECENTS)
        if (widgetClockTapShown) add(HomeGuideStep.CLOCK_TAP)
        if (widgetClockLongPressShown) add(HomeGuideStep.CLOCK_LONG_PRESS)
        if (inboxGestureShown) add(HomeGuideStep.INBOX)
    }
    val activeGuide by rememberUpdatedState(if (guidePreferencesLoaded && isDefault != null && !showWidgetSettings && activeFolderId == null && !workspaceOpen && pendingModule == null &&
        (feedbackShown || isDefault == false)) nextHomeGuideStep(
        completed = completedGuides,
        hasClock = !settings.hasCustomWidgets && "time" in settings.widgetIds,
    ) else null)
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    // Empty widget IDs are the initial placeholder. Do not skip ahead of a
    // pending clock guide or count time spent in Calendar, Recents or a drawer.
    val teachingInbox by rememberUpdatedState(
        activeGuide == HomeGuideStep.INBOX && settings.widgetIds.isNotEmpty() &&
            isHomeVisible() && lifecycleState == Lifecycle.State.RESUMED &&
            LocalWindowInfo.current.isWindowFocused
    )
    fun finishInboxGuide() {
        // The preference snapshot updates immediately and flushes on IO. A fast
        // return from the Inbox must not start a second prompt on Home.
        PreferenceManager.setBoolean(context, inboxGestureKey, true)
        inboxGestureShown = true
    }
    InboxGuideTimeout(active = teachingInbox) {
        if (!inboxGestureShown) {
            finishInboxGuide()
            offerNotificationAccess = true
        }
    }
    // Keep the location launchers alive when the onboarding sheet closes.
    val updateWeatherWidget = rememberWeatherWidgetToggle(settingsModel)
    if (offerNotificationAccess) {
        NotificationAccessOnboarding {
            offerNotificationAccess = false
            offerWeather = true
        }
    }
    val homeReady = offerWeather && guidePreferencesLoaded && inboxGestureShown && isHomeVisible() &&
        !showWidgetSettings && activeFolderId == null && !workspaceOpen && pendingModule == null &&
        lifecycleState == Lifecycle.State.RESUMED
    if (homeReady && !offerNotificationAccess) {
        // The sheet takes focus, so only require Home window focus before it opens.
        var showing by rememberSaveable { mutableStateOf(false) }
        if (!showing && LocalWindowInfo.current.isWindowFocused) {
            LaunchedEffect(Unit) {
                if (PreferenceManager.hasKey(context, PreferenceManager.PENDING_WEATHER_OFFER)) {
                    PreferenceManager.clear(context, PreferenceManager.PENDING_WEATHER_OFFER)
                }
                if (PreferenceManager.getCustomWidgets(context) ||
                    PreferenceManager.getBoolean(context, PreferenceManager.SHOW_WEATHER_WIDGET, false)) {
                    offerWeather = false
                } else {
                    showing = true
                }
            }
        }
        if (showing) HomeSetupSheet(
            weather = true,
            onEnable = {
                offerWeather = false
                updateWeatherWidget(true)
            },
            onDismiss = { offerWeather = false },
        )
    }
    val showThemedIcon = settings.showThemedIcons && settings.autoWallpapers
    fun exitWidgetSettings() {
        // The Material back button already plays its click sound.
        showWidgetSettings = false
    }

    val launchSwipeIntentsCache = remember {
        mutableMapOf<String, Intent?>()
    }
    LaunchedEffect(settings.rightSwipeApp,settings.leftSwipeApp) {
        withContext(Dispatchers.IO) {
            val leftPackage = PreferenceManager.getSwipeApp(context, "left")
            if (leftPackage != null) {
                launchSwipeIntentsCache["left"] = CommonUtil.getLaunchIntentSafe(context, leftPackage)
            }
            val rightPackage = PreferenceManager.getSwipeApp(context, "right")
            if (rightPackage != null) {
                launchSwipeIntentsCache["right"] = CommonUtil.getLaunchIntentSafe(context, rightPackage)
            }
        }
    }
    val haptic = LocalHapticFeedback.current
    val openNotificationShade = key(activeFolderId, workspaceOpen, pendingModule) {
        if (isHomeVisible() && !showWidgetSettings) rememberNotificationShadeSwipe(context) else ({})
    }
    // A delayed access check belongs to the Home surface where the gesture began.
    val launchRecents = if (isHomeVisible() && !showWidgetSettings &&
        activeFolderId == null && !workspaceOpen && pendingModule == null
    ) rememberPendingLaunch() else null
    // Each Home surface owns its pending launch, including during animated navigation.
    val launchPattern = key(isHomeVisible(), showWidgetSettings, activeFolderId, workspaceOpen, pendingModule) {
        rememberPatternAppLaunch(
            packageFor = { pattern ->
                if (isHomeVisible()) settingsModel.uiState.value.patternApps[pattern]?.packageName else null
            },
            resolve = { target -> CommonUtil.getLaunchIntentSafe(context, target) },
            start = { intent -> handleStartActivity(context, intent, null) },
        )
    }
    fun onPattern(pattern: String) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        launchPattern(pattern)
    }
    Box(modifier = Modifier
        .fillMaxSize()
    ) {
        LauncherTwoPaneLayout(
            isLandscape = isLandscape,
            portraitSecondPaneHeight = lowerPartHeight,
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                val completeWidgetLongPressGuide = {
                    if(activeGuide == HomeGuideStep.WIDGETS) {
                        settingsModel.setStepGuideShown(context, widgetsLongPressKey)
                        widgetsLongPressShown = true
                    }
                }
                if(settings.hasCustomWidgets) {
                    WidgetHostScreen(
                        modifier = Modifier.fillMaxSize(),
                        appWidgetManager = appWidgetManager(),
                        appWidgetHost = mainWidgetHost(),
                        widgetPrefsTitle = "widgets_center",
                        gridColumns = 9,
                        onSwipeRight = {},
                        onSwipeLeft = {},
                        onLongPressGuideCompleted = completeWidgetLongPressGuide,
                    )
                } else ProvideHomeWidgetTime {
                    key(widgetOrientation, settings.widgetResetGeneration) {
                        DraggableQuickWidgetsContainer (
                            modifier = Modifier.fillMaxSize(),
                            editMode = showWidgetSettings,
                            widgetIds = settings.widgetIds,
                            widgetPositions = activeWidgetPositions,
                            heightScales = buildMap {
                                put("date", settings.dateHeightScale)
                                if (!settings.showAnalog) put("time", settings.timeHeightScale)
                            },
                            resizeBorderColors = if (!settings.autoWallpapers && !settings.monochrome)
                                mapOf("time" to settings.timeFontColor, "date" to settings.dateFontColor)
                            else mapOf("time" to foregroundColor, "date" to foregroundColor),
                            onHeightScaleChanged = settingsModel::setWidgetHeightScale,
                            onPositionChanged = { id, offset ->
                                settingsModel.saveWidgetPosition(
                                    id,
                                    offset.x,
                                    offset.y,
                                    widgetOrientation,
                                )
                            },
                            onEditModeChanged = { editMode ->  showWidgetSettings = editMode},
                            composableContent = { id, editMode, heightScale ->
                                when (id) {
                            "time" -> Box {
                                WidgetClock(
                                    widgetSettings.copy(timeHeightScale = heightScale ?: settings.timeHeightScale),
                                    foregroundColor,
                                    editMode = editMode,
                                    backgroundColor,
                                    glassBackground = glassBackground,
                                    drawEditBorder = settings.showAnalog,
                                    onTap = {
                                        if(!editMode && activeGuide == HomeGuideStep.CLOCK_TAP) {
                                            settingsModel.setStepGuideShown(context, widgetClockTapKey)
                                            widgetClockTapShown = true
                                        }
                                    },
                                    onLongPress = {
                                        if(!editMode && activeGuide == HomeGuideStep.CLOCK_LONG_PRESS) {
                                            settingsModel.setStepGuideShown(context, widgetClockLongPressKey)
                                            widgetClockLongPressShown = true
                                        }
                                    }
                                )
                                if(!editMode && activeGuide == HomeGuideStep.CLOCK_TAP) {
                                    Box(
                                        modifier = Modifier
                                            .matchParentSize()
                                            .padding(16.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        SingleTapHint()
                                    }
                                } else if(!editMode && activeGuide == HomeGuideStep.CLOCK_LONG_PRESS) {
                                    Box(
                                        modifier = Modifier
                                            .matchParentSize()
                                            .padding(16.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        LongPressHint()
                                    }
                                }
                            }
                            "date" -> WidgetDate(
                                widgetSettings.copy(dateHeightScale = heightScale ?: settings.dateHeightScale),
                                foregroundColor,
                                showBorder = false,
                                backgroundColor,
                                glassBackground = glassBackground)
                            "weather" -> WeatherWidget(
                                settings = widgetSettings,
                                foregroundColor = foregroundColor,
                                editMode = editMode,
                                backgroundColor = backgroundColor,
                                onLocationChanged = { coordinates ->
                                    settingsModel.setWeatherCoordinates(
                                        coordinates.latitude,
                                        coordinates.longitude,
                                    )
                                },
                                onTemperatureChanged = settingsModel::setWeatherTemperature,
                                glassBackground = glassBackground,
                            )
                            "battery" -> BatteryStatusContent(
                                widgetSettings,
                                foregroundColor,
                                showBorder = editMode,
                                batteryState = batteryState.value,
                                glassBackground = glassBackground)
                            "notifications" -> NotificationIconRow(
                                settings = widgetSettings,
                                foregroundColor =  foregroundColor,
                                showBorder = editMode,
                                backgroundColor = backgroundColor,
                                glassBackground = glassBackground)
                                }
                            },
                            onWidgetLongPressShown = completeWidgetLongPressGuide,
                        )
                    }
                }
                if(activeGuide == HomeGuideStep.WIDGETS) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .offset(x = 20.dp,y = (-40).dp),
                        contentAlignment = Alignment.BottomStart,
                    ) {
                        LongPressHint()
                    }
                }
            }
            AnimatedContent(
                targetState = showWidgetSettings,
                transitionSpec = {
                    if (isLandscape && targetState) {
                        slideInHorizontally(initialOffsetX = { it }) + fadeIn() togetherWith
                                slideOutHorizontally(targetOffsetX = { -it }) + fadeOut()
                    } else if (isLandscape) {
                        slideInHorizontally(initialOffsetX = { -it }) + fadeIn() togetherWith
                                slideOutHorizontally(targetOffsetX = { it }) + fadeOut()
                    } else if (targetState) {
                        slideInVertically(initialOffsetY = { it }) + fadeIn() togetherWith
                                slideOutVertically(targetOffsetY = { -it }) + fadeOut()
                    } else {
                        slideInVertically(initialOffsetY = { -it }) + fadeIn() togetherWith
                                slideOutVertically(targetOffsetY = { it }) + fadeOut()
                    }
                }
            ) { isShowingSettings ->
                if (isShowingSettings) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onTap = {},
                                    onDoubleTap = {},
                                    onLongPress = {
                                    }
                                )
                            }
                    ) {
                        ProSettingsScreen(settingsModel,
                            { exitWidgetSettings() })
                    }
                } else {
                    Box(
                        modifier = (if (isLandscape) {
                            Modifier
                                .fillMaxSize()
                                .navigationBarsPadding()
                        } else {
                            Modifier.fillMaxSize()
                        })
                            //.border(1.dp, color = Color.Red)
                            .pointerInput(launchRecents) {
                                detectTapGestures (
                                    onLongPress = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        if(SettingsActivity.open(context) && activeGuide == HomeGuideStep.SETTINGS) {
                                            settingsModel.setStepGuideShown(
                                                context,
                                                settingsLongPressKey
                                            )
                                            settingsLongPressShown = true
                                        }
                                    },
                                    onDoubleTap = {
                                        if(activeGuide == HomeGuideStep.RECENTS){
                                            settingsModel.setStepGuideShown(context,recentAppsGestureKey)
                                            recentAppsGestureShown = true
                                        }
                                        launchRecents?.invoke("recents", onDoubleTap)
                                    }
                                )
                            }
                            .testTag("home-gesture-surface")
                            .detectGestures(
                                onInbox = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val guided = teachingInbox && !inboxGestureShown
                                    if (NotificationInboxActivity.open(context, guided = guided) && guided) {
                                        finishInboxGuide()
                                    }
                                },
                                onSwipeUp = {
                                    if(activeGuide == HomeGuideStep.SWIPE_UP) {
                                        settingsModel.setStepGuideShown(
                                            context,
                                            quickAppsGestureKey
                                        )
                                        quickGestureShown = true
                                    }
                                    onSwipeUp()
                                },
                                onSwipeDown = openNotificationShade,
                                onSwipeLeft = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val showWidget =
                                        PreferenceManager.getWidgetsOnSwipe(context, "left")
                                    if (showWidget) {
                                        onSwipeLeft()
                                    } else {
                                        val launchIntent = launchSwipeIntentsCache["left"]
                                        if (launchIntent != null) {
                                            handleStartActivity(context, launchIntent, null)
                                        }
                                    }
                                },
                                onSwipeRight = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val showWidget =
                                        PreferenceManager.getWidgetsOnSwipe(context, "right")
                                    if (showWidget) {
                                        onSwipeRight()
                                    } else {
                                        val launchIntent = launchSwipeIntentsCache["right"]
                                        if (launchIntent != null) {
                                            handleStartActivity(context, launchIntent, null)
                                        }
                                    }
                                },
                                onCircular = { onPattern("Center") },
                                onLPatternDetected = { pattern -> onPattern(pattern) }
                            ),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.padding(bottom = 64.dp)
                        ) {
                            if (isDefault == false) {
                                OutlinedButton(
                                    onClick = { openDefaultLauncherSettings() },
                                    border = null,
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = Color.Black.copy(alpha = 0.5f) // Text color
                                    )
                                ) {
                                    Text(
                                        stringResource(R.string.set_default_launcher),
                                        fontSize = 18.sp,
                                        color = Color.White
                                    )
                                }
                            }
                            val onCenterAction = {
                                if (pendingModule == null) {
                                    if (activeFolderId != null) activeFolderId = null
                                    else workspaceOpen = !workspaceOpen
                                }
                            }
                            HomeFolderLayout(
                                apps = apps,
                                folders = folders,
                                activeFolderId = activeFolderId,
                                circular = settings.quickAppsLayout == "circular",
                                notificationPackages = notificationPackages,
                                iconSize = iconSize,
                                iconShape = iconShape,
                                onCenterAction = onCenterAction,
                                workspaceOpen = workspaceOpen,
                                onModuleSelected = { module ->
                                    if (workspaceOpen && pendingModule == null) {
                                        pendingModule = module
                                        workspaceOpen = false
                                    }
                                },
                                onClosed = {
                                    val destination = pendingModule
                                    pendingModule = null
                                    when (destination) {
                                        WorkspaceModule.SEARCH -> onShowSearch()
                                        WorkspaceModule.TASKS -> com.jeerovan.comfer.tasks.TasksActivity.open(context)
                                        WorkspaceModule.JOURNAL -> com.jeerovan.comfer.journals.JournalActivity.open(context)
                                        WorkspaceModule.NOTES -> com.jeerovan.comfer.notes.NotesActivity.open(context)
                                        null -> Unit
                                    }
                                },
                                showThemedIcon = showThemedIcon,
                                themedColors = settings.themedColors,
                                isLightMode = settings.isLightHour,
                                onTappingFolder = handleFolderTap,
                                showGestureGuide = activeGuide == HomeGuideStep.SWIPE_UP,
                                showInboxGestureGuide = teachingInbox,
                            )
                        }
                        if(activeGuide == HomeGuideStep.SETTINGS) {
                            Box(
                                modifier = Modifier.matchParentSize()
                                    .offset(x=20.dp,y= (-80).dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                LongPressHint()
                            }
                            Box(
                                modifier = Modifier.matchParentSize()
                                    .offset(x= (-20).dp,y= (-80).dp),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                LongPressHint()
                            }
                        }
                        if(activeGuide == HomeGuideStep.RECENTS) {
                            Box(
                                modifier = Modifier.matchParentSize()
                                    .offset(x=20.dp,y= (-80).dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                DoubleTapHint()
                            }
                            Box(
                                modifier = Modifier.matchParentSize()
                                    .offset(x=-(20).dp,y= (-80).dp),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                DoubleTapHint()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SearchListOverlay(apps: List<AppInfo>,
                      notificationPackages: List<String>,
                      contactState: ContactsUiState,
                      onRequestContactsPermission: () -> Unit,
                      onSwipeDown: () -> Unit,
                      settingsModel: SettingsViewModel,
                      contactsPermission: Boolean?,
                      onContactsResumed: suspend () -> Unit) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val hasContactPermission = contactsPermission == true
    val visibleContacts = if (hasContactPermission) contactState else ContactsUiState.Loading
    var iconSize by remember { mutableStateOf(48.dp) }
    var iconShape: Shape by remember { mutableStateOf(CircleShape) }
    var inputText by remember { mutableStateOf("") }
    val searchSwipeDownGestureKey = "search_swipe_down_gesture_key"
    val searchTabSwipeGestureKey = "search_tab_swipe_gesture_key"
    val contactSwipeGestureKey = "contact_swipe_gesture_key"
    val contactDoubleTapKey = "contact_double_tap_key"
    var contactDoubleTapShown by remember { mutableStateOf(true)}
    var contactSwipeGestureShown by remember { mutableStateOf(true)}
    var searchTabSwipeGestureShown by remember { mutableStateOf(true)}
    var searchSwipeDownGestureShown by remember { mutableStateOf(true)}
    var activeTab: SearchTab by remember { mutableStateOf(SearchTab.APPS) }
    if (activeTab == SearchTab.CONTACTS) {
        val currentRefresh by rememberUpdatedState(onContactsResumed)
        val scope = rememberCoroutineScope()
        LifecycleResumeEffect(Unit) {
            val check = scope.launch { currentRefresh() }
            onPauseOrDispose { check.cancel() }
        }
    }
    val filteredApps by produceState<List<AppInfo>>(
        initialValue = uniqueSearchApps(apps),
        key1 = apps,
        key2 = activeTab,
        key3 = inputText,
    ) {
        value = if (activeTab == SearchTab.APPS && inputText.isNotBlank()) {
            withContext(Dispatchers.Default) {
                val query = inputText.trim()
                uniqueSearchApps(apps).filter { app -> doesMatchSearch(query, app.label) }
            }
        } else {
            uniqueSearchApps(apps)
        }
    }
    val contacts = visibleContacts.contacts
    val filteredContacts by produceState<List<Contact>>(
        initialValue = contacts,
        key1 = contacts,
        key2 = activeTab,
        key3 = inputText,
    ) {
        value = if (activeTab == SearchTab.CONTACTS) {
            withContext(Dispatchers.Default) { searchContacts(inputText, contacts) }
        } else {
            contacts
        }
    }
    var selectedContactIndex by remember { mutableIntStateOf(0) }
    // Pointer-input detectors outlive recomposition. Read the latest selection
    // through State so both double-tap handlers follow dragging and result updates.
    val selectedContact by rememberUpdatedState(
        filteredContacts.getOrNull(selectedContactIndex)
    )
    // Coroutine scope to run suspend functions like scrolling
    val coroutineScope = rememberCoroutineScope()

    // The scroll handle for the LazyColumn
    val lazyListState = rememberLazyListState()

    // Function to handle the double-tap action
    fun onTapSelectedContact() {
        val number = selectedContact?.number
        coroutineScope.launch {
            placeCallWithDialer(context, number)
        }
    }

    fun onTabSelected(tab:SearchTab){
        if(activeTab != tab) {
            inputText = ""
        }
        activeTab = tab
    }
    fun swipeRightOnKeyboard() {
        activeTab = SearchTab.CONTACTS
        inputText = ""
        if(!searchTabSwipeGestureShown){
            settingsModel.setStepGuideShown(
                context,
                searchTabSwipeGestureKey
            )
            searchTabSwipeGestureShown = true
        }
    }
    fun swipeLeftOnKeyboard() {
        activeTab = SearchTab.APPS
        inputText = ""
    }
    fun swipeDownOnKeyboard() {
        if(!searchSwipeDownGestureShown){
            settingsModel.setStepGuideShown(
                context,
                searchSwipeDownGestureKey
            )
            searchSwipeDownGestureShown = true
        }
        onSwipeDown()
    }
    LaunchedEffect(filteredApps) {
        if (filteredApps.size == 1) {
            val singleApp = filteredApps.first()
            // Launch the app
            val launchIntent: Intent? = withContext(Dispatchers.IO) {
                CommonUtil.getLaunchIntentSafe(context, singleApp.packageName)
            }
            if (launchIntent != null) {
                handleStartActivity(context,launchIntent,null)
                // Optional: Clear the input text after launching
                inputText = ""
            }
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            iconSize = PreferenceManager.getIconSize(context).dp
            iconShape = PreferenceManager.getIconShape(context)
            searchSwipeDownGestureShown = settingsModel.isStepGuideShown(context,searchSwipeDownGestureKey)
            searchTabSwipeGestureShown = settingsModel.isStepGuideShown(context,searchTabSwipeGestureKey)
            contactSwipeGestureShown = settingsModel.isStepGuideShown(context,contactSwipeGestureKey)
            contactDoubleTapShown = settingsModel.isStepGuideShown(context,contactDoubleTapKey)
        }
    }

    LaunchedEffect(lazyListState) {
        snapshotFlow { lazyListState.firstVisibleItemIndex to lazyListState.firstVisibleItemScrollOffset }
            .map { (index, offset) ->
                if (index == 0 && offset == 0) {
                    // When at the absolute top, select the first item.
                    0
                } else {
                    // Otherwise, select the second visible item.
                    // Fallback to the last visible item if there's no second one.
                    lazyListState.layoutInfo.visibleItemsInfo.getOrNull(1)?.index
                        ?: lazyListState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
                        ?: 0
                }
            }
            .distinctUntilChanged()
            .collect { index ->
                selectedContactIndex = index
            }
    }

    var dragAccumulator by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val scrollThreshold = with(density) { 50.dp.toPx() }
    var keyboardWidth by remember { mutableFloatStateOf(0f) }

    var showLocaleSelection by remember { mutableStateOf(false)}
    var keyboardLocale by remember { mutableStateOf(PreferenceManager.getKeyboardLocale(context)) }
    fun onLocaleSelected(locale:Locale) {
        keyboardLocale = locale
        PreferenceManager.setKeyboardLocale(context,locale)
        showLocaleSelection = false
    }
    fun onLocaleSelection(){
        showLocaleSelection = true
    }
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    if (isLandscape) {
        Box(modifier = Modifier.fillMaxSize()) {
            Row(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(start = 8.dp, top = 8.dp, bottom = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    TabRow(
                        selectedTabIndex = activeTab.ordinal,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .clip(RoundedCornerShape(12.dp)),
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f),
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        indicator = { tabPositions ->
                            TabRowDefaults.SecondaryIndicator(
                                modifier = Modifier
                                    .tabIndicatorOffset(tabPositions[activeTab.ordinal])
                                    .clip(RoundedCornerShape(100)),
                                height = 4.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        },
                        divider = {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        },
                    ) {
                        Tab(
                            selected = activeTab == SearchTab.APPS,
                            onClick = { onTabSelected(SearchTab.APPS) },
                            text = { Text(stringResource(R.string.applications)) },
                            selectedContentColor = MaterialTheme.colorScheme.primary,
                            unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Tab(
                            selected = activeTab == SearchTab.CONTACTS,
                            onClick = { onTabSelected(SearchTab.CONTACTS) },
                            text = { Text(stringResource(R.string.contacts)) },
                            selectedContentColor = MaterialTheme.colorScheme.primary,
                            unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    AnimatedContent(
                        targetState = activeTab,
                        modifier = Modifier.weight(1f),
                        transitionSpec = {
                            if (targetState == SearchTab.CONTACTS && initialState == SearchTab.APPS) {
                                (slideInHorizontally(initialOffsetX = { -it }) + fadeIn()).togetherWith(
                                    slideOutHorizontally(targetOffsetX = { it }) + fadeOut()
                                )
                            } else {
                                (slideInHorizontally(initialOffsetX = { it }) + fadeIn()).togetherWith(
                                    slideOutHorizontally(targetOffsetX = { -it }) + fadeOut()
                                )
                            }
                        },
                    ) { targetTab ->
                        when (targetTab) {
                            SearchTab.APPS -> {
                                LazyVerticalGrid(
                                    columns = GridCells.Adaptive(minSize = iconSize + 24.dp),
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    items(
                                        items = filteredApps,
                                        key = { app ->
                                            app.searchIdentity()
                                        },
                                    ) { app ->
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(iconSize + 16.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            AppIcon(
                                                app = app,
                                                notificationPackages = notificationPackages,
                                                shape = iconShape,
                                                iconSize = iconSize,
                                            )
                                        }
                                    }
                                }
                            }

                            SearchTab.CONTACTS -> {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .pointerInput(hasContactPermission) {
                                            detectTapGestures(
                                                onDoubleTap = {
                                                    if (selectedContact != null) {
                                                        onTapSelectedContact()
                                                        if (
                                                            !contactDoubleTapShown &&
                                                            hasContactPermission &&
                                                            contactSwipeGestureShown
                                                        ) {
                                                            settingsModel.setStepGuideShown(
                                                                context,
                                                                contactDoubleTapKey,
                                                            )
                                                            contactDoubleTapShown = true
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                        .pointerInput(lazyListState, hasContactPermission) {
                                            detectVerticalDragGestures(
                                                onDragStart = { dragAccumulator = 0f },
                                                onDragEnd = { dragAccumulator = 0f },
                                                onVerticalDrag = { change, dragAmount ->
                                                    change.consume()
                                                    val isAtTop = !lazyListState.canScrollBackward
                                                    val isAtBottom = !lazyListState.canScrollForward
                                                    when {
                                                        dragAmount > 0 -> {
                                                            if (isAtTop) {
                                                                dragAccumulator += dragAmount
                                                                if (dragAccumulator > scrollThreshold) {
                                                                    selectedContactIndex =
                                                                        (selectedContactIndex - 1).coerceAtLeast(0)
                                                                    dragAccumulator = 0f
                                                                }
                                                            } else {
                                                                lazyListState.dispatchRawDelta(-2 * dragAmount)
                                                            }
                                                        }

                                                        dragAmount < 0 -> {
                                                            if (isAtBottom) {
                                                                dragAccumulator += dragAmount
                                                                if (dragAccumulator < -scrollThreshold) {
                                                                    selectedContactIndex =
                                                                        (selectedContactIndex + 1)
                                                                            .coerceAtMost(filteredContacts.lastIndex)
                                                                    dragAccumulator = 0f
                                                                }
                                                            } else {
                                                                lazyListState.dispatchRawDelta(-2 * dragAmount)
                                                            }
                                                        }
                                                    }
                                                    if (!contactSwipeGestureShown && hasContactPermission) {
                                                        settingsModel.setStepGuideShown(
                                                            context,
                                                            contactSwipeGestureKey,
                                                        )
                                                        contactSwipeGestureShown = true
                                                    }
                                                },
                                            )
                                        },
                                ) {
                                    if (contactsPermission != false) {
                                        ContactSearchResults(
                                            visibleContacts, filteredContacts, selectedContact, lazyListState, 8.dp
                                        )
                                    } else {
                                        PermissionRequestView { onRequestContactsPermission() }
                                    }
                                }
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(start = 16.dp, end = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Bottom,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp)
                            .height(40.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.Black.copy(alpha = 0.5f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = inputText.ifEmpty { stringResource(R.string.search) },
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 20.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Box(contentAlignment = Alignment.Center) {
                        CircularKeyboard(
                            locale = keyboardLocale,
                            onChar = { char -> inputText += char },
                            onBackspace = {
                                if (inputText.isNotEmpty()) inputText = inputText.dropLast(1)
                            },
                            showLocaleSelection = { onLocaleSelection() },
                            onSwipeDown = { swipeDownOnKeyboard() },
                            onSwipeRight = { swipeRightOnKeyboard() },
                            onSwipeLeft = { swipeLeftOnKeyboard() },
                        )
                        if (!searchSwipeDownGestureShown) {
                            SwipeHelper(
                                start = SwipeDirection.TOP,
                                end = SwipeDirection.BOTTOM,
                                modifier = Modifier.matchParentSize(),
                            )
                        } else if (!searchTabSwipeGestureShown && activeTab == SearchTab.APPS) {
                            SwipeHelper(
                                start = SwipeDirection.LEFT,
                                end = SwipeDirection.RIGHT,
                                modifier = Modifier.matchParentSize(),
                            )
                        }
                    }
                }
            }
            if (showLocaleSelection) {
                LocaleSelectionDialog(
                    onDismissRequest = { showLocaleSelection = false },
                    onLocaleSelected = { locale -> onLocaleSelected(locale) },
                )
            }
        }
    } else Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(hasContactPermission) {
                // Combine multiple gesture detectors in one pointerInput.
                // Key on hasContactPermission (plain Boolean param, not State) so the
                // lambda re-captures a fresh value when permission is granted at runtime;
                // otherwise the contactDoubleTapShown persist block below never runs.
                detectTapGestures(
                    onDoubleTap = {
                        if (selectedContact != null) {
                            onTapSelectedContact()
                        }
                        if(!contactDoubleTapShown && hasContactPermission && activeTab == SearchTab.CONTACTS && contactSwipeGestureShown){
                            settingsModel.setStepGuideShown(context,contactDoubleTapKey)
                            contactDoubleTapShown = true
                        }
                    }
                )
            }
            .pointerInput(lazyListState, hasContactPermission) {
                // Relaunch gesture detection if scroll state or contact permission changes.
                // hasContactPermission is a plain Boolean param (not State), so it must be
                // part of the key or the gesture lambda captures a stale value and the
                // contactSwipeGestureShown persist block never runs.
                detectVerticalDragGestures(
                    onDragStart = { dragAccumulator = 0f },
                    onDragEnd = { dragAccumulator = 0f },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        val isAtTop = !lazyListState.canScrollBackward
                        val isAtBottom = !lazyListState.canScrollForward

                        when {
                            dragAmount > 0 -> { // Dragging Down
                                if (isAtTop) {
                                    dragAccumulator += dragAmount
                                    if (dragAccumulator > scrollThreshold) {
                                        selectedContactIndex =
                                            (selectedContactIndex - 1).coerceAtLeast(0)
                                        dragAccumulator = 0f
                                    }
                                } else {
                                    lazyListState.dispatchRawDelta(-2 * dragAmount)
                                }
                            }

                            dragAmount < 0 -> { // Dragging Up
                                if (isAtBottom) {
                                    dragAccumulator += dragAmount
                                    if (dragAccumulator < -scrollThreshold) {
                                        selectedContactIndex =
                                            (selectedContactIndex + 1).coerceAtMost(filteredContacts.lastIndex)
                                        dragAccumulator = 0f
                                    }
                                } else {
                                    lazyListState.dispatchRawDelta(-2 * dragAmount)
                                }
                            }
                        }
                        if(!contactSwipeGestureShown && hasContactPermission && activeTab == SearchTab.CONTACTS){
                            settingsModel.setStepGuideShown(context,contactSwipeGestureKey)
                            contactSwipeGestureShown = true
                        }
                    }

                )
            },
        contentAlignment = Alignment.BottomCenter
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier.padding(bottom = 40.dp)
            ) {
                TabRow(
                    selectedTabIndex = activeTab.ordinal,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 16.dp)
                        .clip(RoundedCornerShape(12.dp)),
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f), // Adapts to theme
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant, // Default for unselected tabs
                    indicator = { tabPositions ->
                        // A more modern, pill-shaped indicator
                        TabRowDefaults.SecondaryIndicator(
                            modifier = Modifier
                                .tabIndicatorOffset(tabPositions[activeTab.ordinal])
                                .clip(RoundedCornerShape(100)),
                            height = 4.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    },
                    divider = {
                        // A subtle divider for better visual separation
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                ) {
                    // "Apps" Tab
                    Tab(
                        selected = activeTab == SearchTab.APPS,
                        onClick = { onTabSelected(SearchTab.APPS) },
                        text = { Text(stringResource(R.string.applications)) },
                        // Let the Tab itself handle color changes based on its 'selected' state
                        selectedContentColor = MaterialTheme.colorScheme.primary,
                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    // "Contacts" Tab
                    Tab(
                        selected = activeTab == SearchTab.CONTACTS,
                        onClick = { onTabSelected(SearchTab.CONTACTS) },
                        text = { Text(stringResource(R.string.contacts)) },
                        selectedContentColor = MaterialTheme.colorScheme.primary,
                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                AnimatedContent(
                    targetState = activeTab,
                    modifier = Modifier.weight(1f),
                    transitionSpec = {
                        // Determine animation direction based on tab switch
                        if (targetState == SearchTab.CONTACTS && initialState == SearchTab.APPS) {
                            // Apps -> Contacts: Contacts slide in from right, Apps slide out to left
                            (slideInHorizontally(initialOffsetX = { -it }) + fadeIn()).togetherWith(
                                slideOutHorizontally(targetOffsetX = { it }) + fadeOut()
                            )
                        } else {
                            // Contacts -> Apps: Apps slide in from left, Contacts slide out to right
                            (slideInHorizontally(initialOffsetX = { it }) + fadeIn()).togetherWith(
                                slideOutHorizontally(targetOffsetX = { -it }) + fadeOut()
                            )
                        }
                    }
                ) { targetTab ->
                    if (targetTab == SearchTab.CONTACTS) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            if (contactsPermission != false) {
                                ContactSearchResults(
                                    visibleContacts, filteredContacts, selectedContact, lazyListState, 16.dp
                                )
                            } else {
                                PermissionRequestView { onRequestContactsPermission() }
                            }
                        }
                    }
                }
                val textBoxPadding = (LocalConfiguration.current.screenWidthDp / 5).dp
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = textBoxPadding) // Keep horizontal padding for screen margins
                        .height(40.dp)
                        .clip(RoundedCornerShape(16.dp)) // Clip the content to the rounded shape
                        .background(Color.Black.copy(alpha = 0.5f)), // Black background for the box
                    contentAlignment = Alignment.Center // Center the Text inside the Box
                ) {
                    Text(
                        text = inputText.ifEmpty { stringResource(R.string.search) },
                        color = Color.White.copy(alpha = 0.8f),
                        fontSize = 20.sp,
                        textAlign = TextAlign.Center, // Ensure placeholder text is centered
                        modifier = Modifier.padding(horizontal = 16.dp) // Inner padding for the text
                    )
                }
                Box(
                    modifier = Modifier.onGloballyPositioned { coordinates ->
                        keyboardWidth = with(density) { coordinates.size.width.toDp().value }
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    CircularKeyboard(
                        locale = keyboardLocale,
                        onChar = { char ->
                            inputText += char
                        },
                        onBackspace = {
                            if (inputText.isNotEmpty()) {
                                inputText = inputText.dropLast(1)
                            }
                        },
                        showLocaleSelection = { onLocaleSelection() },
                        onSwipeDown = { swipeDownOnKeyboard() },
                        onSwipeRight = { swipeRightOnKeyboard() },
                        onSwipeLeft = { swipeLeftOnKeyboard() },
                    )
                    if (!searchSwipeDownGestureShown) {
                        SwipeHelper(
                            start = SwipeDirection.TOP,
                            end = SwipeDirection.BOTTOM,
                            modifier = Modifier.matchParentSize(),
                        )
                    } else if (!searchTabSwipeGestureShown && activeTab == SearchTab.APPS) {
                        SwipeHelper(
                            start = SwipeDirection.LEFT,
                            end = SwipeDirection.RIGHT,
                            modifier = Modifier.matchParentSize(),
                        )
                    }
                    if (!contactSwipeGestureShown && hasContactPermission && activeTab == SearchTab.CONTACTS) {
                        SwipeHelper(
                            start = SwipeDirection.BOTTOM,
                            end = SwipeDirection.TOP,
                            modifier = Modifier
                                .matchParentSize()
                                .offset(x = (-keyboardWidth / 2).dp + (-10).dp),
                        )
                        SwipeHelper(
                            start = SwipeDirection.BOTTOM,
                            end = SwipeDirection.TOP,
                            modifier = Modifier
                                .matchParentSize()
                                .offset(x = (keyboardWidth / 2).dp + 10.dp),
                        )
                    } else if (!contactDoubleTapShown && hasContactPermission && activeTab == SearchTab.CONTACTS) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .offset(x = (keyboardWidth / 2).dp + 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            DoubleTapHint()
                        }
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .offset(x = (-keyboardWidth / 2).dp + (-10).dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            DoubleTapHint()
                        }
                    }
                }
                AnimatedContent(
                    targetState = activeTab,
                    transitionSpec = {
                        // Determine animation direction based on tab switch
                        if (targetState == SearchTab.CONTACTS && initialState == SearchTab.APPS) {
                            // Apps -> Contacts: Contacts slide in from right, Apps slide out to left
                            (slideInHorizontally(initialOffsetX = { -it }) + fadeIn()).togetherWith(
                                slideOutHorizontally(targetOffsetX = { it }) + fadeOut()
                            )
                        } else {
                            // Contacts -> Apps: Apps slide in from left, Contacts slide out to right
                            (slideInHorizontally(initialOffsetX = { it }) + fadeIn()).togetherWith(
                                slideOutHorizontally(targetOffsetX = { -it }) + fadeOut()
                            )
                        }
                    }
                ) { targetTab ->
                    if (targetTab == SearchTab.APPS) {
                        LazyRow(
                            Modifier.height(iconSize + 20.dp),
                            // Add some padding around the content
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                            // Add spacing between the items
                            horizontalArrangement = Arrangement.spacedBy(20.dp)
                        ) {
                            items(filteredApps, key = { app ->
                                app.searchIdentity()
                            }) { app ->
                                AppIcon(app,
                                    notificationPackages,
                                    iconShape,
                                    iconSize=iconSize)
                            }
                        }
                    }
                }
                if(showLocaleSelection){
                    LocaleSelectionDialog(
                        { showLocaleSelection = false},
                        { locale -> onLocaleSelected(locale) }
                    )
                }
            }

        }
}

@Composable
private fun ContactSearchResults(
    state: ContactsUiState,
    filteredContacts: List<Contact>,
    selectedContact: Contact?,
    listState: LazyListState,
    horizontalPadding: Dp,
) {
    if (state.contacts.isNotEmpty()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(horizontal = horizontalPadding),
        ) {
            items(filteredContacts, key = { it.id }) { contact ->
                ContactListItem(contact, isSelected = contact.id == selectedContact?.id)
            }
        }
        return
    }

    Box(
        modifier = Modifier.fillMaxSize().padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            ContactsUiState.Idle -> Unit
            ContactsUiState.Loading -> CircularProgressIndicator()
            else -> Text(
                modifier = Modifier.fillMaxWidth(),
                text = stringResource(
                    if (state is ContactsUiState.Loaded) R.string.contacts_empty
                    else R.string.contacts_unavailable
                ),
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
fun ContactListItem(contact: Contact,isSelected:Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        scope.launch {
                            placeCallWithDialer(context, contact.number)
                        }
                    }
                )
            }, // Rounded corners for each item
        colors = ListItemDefaults.colors(
            containerColor = if (isSelected) MaterialTheme.colorScheme.surface.copy(alpha = 0.8f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f)
        ),
        headlineContent = {
            Text(
                text = contact.name ?: "",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        supportingContent = {
            // Only display the subtitle if a number is present
            contact.number?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        },
        leadingContent = {
            Box(
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center
            ) {
                if (contact.photoUri != null) {
                    // Use AsyncImage from Coil to load the photo
                    AsyncImage(
                        model = contact.photoUri,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.clip(CircleShape)
                    )
                } else {
                    // If no photo, display the first initial in a colored circle
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.primary, shape = CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = contact.name?.firstOrNull()?.toString() ?: "",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
            }
        }
    )
}
@Composable
fun PermissionRequestView(onRequestPermission: () -> Unit) {
    val context = LocalContext.current
    val privacyPolicyUrl = "https://comfer.jeerovan.com/privacy"
    Box(modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp)
        ) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White.copy(alpha = 0.7f))
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.requires_contact_permission),
                textAlign = TextAlign.Center
            )
            Button(onClick = onRequestPermission) {
                Text(stringResource(R.string.grant_permission))
            }
            Text(
                text = stringResource(R.string.privacy_policy_text),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                        modifier = Modifier.clickable {
                    openUrl(privacyPolicyUrl, context)
                }
            )
        }
    }
}

@Composable
fun AppListOverlay(apps: List<AppInfo>,
                   folders: Map<String,List<AppInfo>>,
                   notificationPackages: List<String>,
                   settingsModel: SettingsViewModel,
                   onSwipeDown: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val clickSound = rememberDrawerClickSound()
    val launchIcon = rememberIconLaunch()
    val haptic = LocalHapticFeedback.current
    var iconSize by remember { mutableStateOf(48.dp) }
    var iconShape: Shape by remember { mutableStateOf(CircleShape) }
    val settings by settingsModel.uiState.collectAsState()
    val showThemedIcon = settings.showThemedIcons && settings.autoWallpapers
    // State to hold the ID of the currently active folder
    var activeFolderId by remember { mutableStateOf<String?>(null) }
    var horizontalSwipeShown by remember { mutableStateOf(true) }
    var doubleTapShown by remember { mutableStateOf(true) }
    var verticalSwipeShown by remember { mutableStateOf(true) }
    var longPressGestureShown by remember { mutableStateOf(true) }
    val horizontalSwipeKey = "app_drawer_circular_horizontal_swipe"
    val doubleTapKey = "double_tap_circular_drawer"
    val verticalSwipeKey = "app_drawer_circular_vertical_swipe"
    val longPressGestureKey = "circular_drawer_long_press_gesture"
    var animationSpeed by remember { mutableFloatStateOf(1.0f) }
    var showSpeedDialog by remember { mutableStateOf(false) }
    val drawerScroll = rememberUShapeScrollState()
    var centerAppIndex by remember { mutableIntStateOf(0) }
    var lastCenterAppIndex by remember { mutableIntStateOf(0) }
    var centerIconX by remember { mutableFloatStateOf(0f) }
    var centerIconY by remember { mutableFloatStateOf(0f) }
    var centerIconSize by remember { mutableFloatStateOf(0f) }
    var drawerCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var lastSoundTime by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            iconSize = PreferenceManager.getIconSize(context).dp
            iconShape = PreferenceManager.getIconShape(context)
            animationSpeed = settingsModel.getDrawerScrollSpeed(context)
            horizontalSwipeShown = settingsModel.isStepGuideShown(context, horizontalSwipeKey)
            doubleTapShown = settingsModel.isStepGuideShown(context,doubleTapKey)
            verticalSwipeShown = settingsModel.isStepGuideShown(context, verticalSwipeKey)
            longPressGestureShown = settingsModel.isStepGuideShown(context,longPressGestureKey)
        }
    }
    fun updateCenterAppIndex(index:Int){
        centerAppIndex = index
        if(centerAppIndex != lastCenterAppIndex) {
            val currentTime = System.currentTimeMillis()

            // Check if at least 50ms have passed since the last sound
            if (currentTime - lastSoundTime >= 50) {
                if (view.isAttachedToWindow && view.isSoundEffectsEnabled) clickSound.request()
                lastSoundTime = currentTime
            }

            lastCenterAppIndex = centerAppIndex
        }
    }

    LaunchedEffect(apps) {
        drawerScroll.stop()
        // If the current index is now out of bounds, clamp it to the last valid index
        if (centerAppIndex >= apps.size) {
            centerAppIndex = apps.lastIndex.coerceAtLeast(0)
        }
    }
    fun onLongPress(){
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        showSpeedDialog = true
        if(!longPressGestureShown && horizontalSwipeShown && doubleTapShown && verticalSwipeShown){
            settingsModel.setStepGuideShown(context,longPressGestureKey)
            longPressGestureShown = true
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { drawerCoordinates = it }
            .pointerInput(activeFolderId, launchIcon) {
                if (activeFolderId == null) {
                    detectTapGestures(
                        onLongPress = { onLongPress() },
                        onDoubleTap = {
                            if (apps.isNotEmpty()) {
                                if (centerAppIndex < apps.size) {
                                    val app = apps[centerAppIndex]
                                    if (app.packageName.startsWith("folder_")) {
                                        activeFolderId = app.packageName
                                    } else {
                                        val coordinates = drawerCoordinates?.takeIf { it.isAttached }
                                        val halfSize = centerIconSize / 2
                                        val bounds = coordinates?.let {
                                            Rect(
                                                it.localToWindow(Offset(centerIconX - halfSize, centerIconY - halfSize)),
                                                it.localToWindow(Offset(centerIconX + halfSize, centerIconY + halfSize))
                                            )
                                        }
                                        launchIcon(app.packageName, iconLaunchOptions(view, bounds))
                                    }
                                    if(!doubleTapShown && horizontalSwipeShown){
                                        settingsModel.setStepGuideShown(context,doubleTapKey)
                                        doubleTapShown = true
                                    }
                                }
                            }
                        }
                    )
                }
            }
            .uShapeScrollGestures(
                state = drawerScroll,
                enabled = activeFolderId == null && !showSpeedDialog,
                itemCount = apps.size,
                speed = animationSpeed,
                onHorizontalDrag = {
                    if (!horizontalSwipeShown) {
                        settingsModel.setStepGuideShown(context, horizontalSwipeKey)
                        horizontalSwipeShown = true
                    }
                },
                onSwipeDown = {
                    onSwipeDown()
                    if (!verticalSwipeShown && horizontalSwipeShown && doubleTapShown) {
                        settingsModel.setStepGuideShown(context, verticalSwipeKey)
                        verticalSwipeShown = true
                    }
                },
            )
    ) {
        if (apps.isNotEmpty()) {
            UshapedAppList(
                apps = apps,
                notificationPackages,
                updateCenterIndex = { updateCenterAppIndex(it) },
                scrollOffset = { -drawerScroll.offset },
                occurrenceOffset = -drawerScroll.wrappedIconSteps,
                iconSize = iconSize,
                iconShape = iconShape,
                updateCenterIconGeom = { x, y, size ->
                    centerIconX = x
                    centerIconY = y
                    centerIconSize = size
                },
                onTappingFolder = { folderId ->
                    activeFolderId = folderId
                }
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth() // Takes up the full screen width
                    .padding(top = 130.dp),
                horizontalArrangement = Arrangement.Center // Centers the content within the Row
            ) {
                AnimatedContent(
                    targetState = centerAppIndex,
                    transitionSpec = {
                        // Defines the animation: fade in new content while fading out old content
                        fadeIn(animationSpec = tween(200, 100)) togetherWith
                                fadeOut(animationSpec = tween(100))
                    },
                    label = "AppNameAnimation"
                ) { targetIndex ->
                    // The content lambda provides the updated index
                    if(targetIndex < apps.size) {
                        Text(
                            text = apps[targetIndex].label.replace(" ", "\n"),
                            textAlign = TextAlign.Center, // 1. Centers the text lines horizontally
                            style = MaterialTheme.typography.titleMedium, // 2. Use Theme instead of hardcoded 18.sp
                            color = Color.White,
                            lineHeight = 20.sp, // 3. Adjusts spacing between the stacked words
                            modifier = Modifier
                                .background(
                                    color = Color.Black.copy(alpha = 0.5f),
                                    shape = RoundedCornerShape(16.dp)
                                )
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                }
            }
            if(!horizontalSwipeShown) {
                SwipeHelper(
                    start = SwipeDirection.LEFT,
                    end = SwipeDirection.RIGHT,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .align(Alignment.BottomCenter),
                )
            }
            if(horizontalSwipeShown && !doubleTapShown) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .align(Alignment.BottomCenter),
                    contentAlignment = Alignment.Center,
                ) {
                    DoubleTapHint()
                }
            }
            if(horizontalSwipeShown && doubleTapShown && !verticalSwipeShown) {
                SwipeHelper(
                    start = SwipeDirection.TOP,
                    end = SwipeDirection.BOTTOM,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .align(Alignment.BottomCenter),
                )
            }
            if(!longPressGestureShown && horizontalSwipeShown && doubleTapShown && verticalSwipeShown) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .align(Alignment.BottomCenter),
                    contentAlignment = Alignment.Center,
                ) {
                    LongPressHint()
                }
            }
            DrawerFolderLayout(
                activeFolderId = activeFolderId,
                folders = folders,
                notificationPackages = notificationPackages,
                iconSize = iconSize,
                iconShape = iconShape,
                onClose = { activeFolderId = null },
                showThemedIcon = showThemedIcon,
                themedColors = settings.themedColors,
                isLightMode = settings.isLightHour,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        }

    if (showSpeedDialog) {
        SensitivityDialog(
            currentSpeed = animationSpeed,
            onDismiss = { showSpeedDialog = false },
            onSave = { newSpeed ->
                animationSpeed = newSpeed
                showSpeedDialog = false
                settingsModel.setDrawerScrollSpeed(context,newSpeed)
            }
        )
    }
}


@Composable
fun SensitivityDialog(
    currentSpeed: Float,
    onDismiss: () -> Unit,
    onSave: (Float) -> Unit
) {
    var localSpeed by remember { mutableFloatStateOf(currentSpeed) }
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    Dialog(onDismissRequest = onDismiss) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = if (isLandscape) 8.dp else 40.dp),
            contentAlignment = Alignment.BottomCenter
        ) {
            SensitivityDialogContent(
                speed = localSpeed,
                onSpeedChange = { localSpeed = it },
                onDismiss = onDismiss,
                onSave = { onSave(localSpeed) },
                compact = isLandscape,
                modifier = Modifier.heightIn(max = maxHeight)
            )
        }
    }
}

@Composable
internal fun SensitivityDialogContent(
    speed: Float,
    onSpeedChange: (Float) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        tonalElevation = 6.dp,
        shadowElevation = 8.dp
    ) {
        BoxWithConstraints {
            val contentPadding = if (compact) 12.dp else 20.dp
            val dialSize = if (compact) {
                (maxHeight - 152.dp).coerceIn(72.dp, 180.dp)
            } else {
                180.dp
            }

            Column(
                modifier = Modifier
                    .padding(contentPadding)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(R.string.scroll_speed),
                    style = MaterialTheme.typography.titleLarge
                )
                Spacer(modifier = Modifier.height(if (compact) 8.dp else 16.dp))
                CircularSeekBar(
                    value = speed,
                    onValueChange = onSpeedChange,
                    minValue = 0.1f,
                    maxValue = 3.0f,
                    size = dialSize
                )
                Spacer(modifier = Modifier.height(if (compact) 4.dp else 8.dp))
                Text(
                    text = "%.2fx".format(speed),
                    style = MaterialTheme.typography.bodyLarge
                )
                Spacer(modifier = Modifier.height(if (compact) 8.dp else 16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.cancel_text))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = onSave) {
                        Text(stringResource(R.string.button_text_save))
                    }
                }
            }
        }
    }
}

@Composable
fun CircularSeekBar(
    value: Float,
    onValueChange: (Float) -> Unit,
    minValue: Float = 0.1f,
    maxValue: Float = 3.0f,
    modifier: Modifier = Modifier,
    size: Dp = 180.dp,
    strokeWidth: Dp = 12.dp,
    handleRadius: Dp = 14.dp
) {
    val range = maxValue - minValue
    val normalized = ((value - minValue) / range).coerceIn(0f, 1f)

    val primaryColor = MaterialTheme.colorScheme.primary
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val handleColor = MaterialTheme.colorScheme.onPrimary
    val handleBorderColor = MaterialTheme.colorScheme.primary

    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val sizePx = with(density) { size.toPx() }
    val strokeWidthPx = with(density) { strokeWidth.toPx() }
    val handleRadiusPx = with(density) { handleRadius.toPx() }
    val center = Offset(sizePx / 2f, sizePx / 2f)
    val radius = (sizePx - strokeWidthPx) / 2f

    // Sweep from -90deg (top) clockwise for full 360 range
    val sweepAngle = 360f * normalized
    val handleAngleDeg = -90f + sweepAngle
    val handleAngleRad = Math.toRadians(handleAngleDeg.toDouble()).toFloat()
    val handlePos = Offset(
        center.x + radius * cos(handleAngleRad),
        center.y + radius * sin(handleAngleRad)
    )

    Box(
        modifier = modifier
            .size(size)
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { },
                    onDrag = { change, _ ->
                        change.consume()
                        val dx = change.position.x - center.x
                        val dy = change.position.y - center.y
                        var ang = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                        // Shift so 0deg = top, range 0..360
                        ang = (ang + 90f + 360f) % 360f
                        val newNormalized = (ang / 360f).coerceIn(0f, 1f)
                        onValueChange(minValue + newNormalized * range)
                    }
                )
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Track
            drawCircle(
                color = trackColor,
                radius = radius,
                center = center,
                style = Stroke(width = strokeWidthPx)
            )
            // Progress arc
            drawArc(
                color = primaryColor,
                startAngle = -90f,
                sweepAngle = sweepAngle,
                useCenter = false,
                topLeft = Offset(center.x - radius, center.y - radius),
                size = Size(radius * 2, radius * 2),
                style = Stroke(width = strokeWidthPx, cap = StrokeCap.Round)
            )
            // Handle border ring
            drawCircle(
                color = handleBorderColor,
                radius = handleRadiusPx,
                center = handlePos,
                style = Fill
            )
            // Handle inner
            drawCircle(
                color = handleColor,
                radius = handleRadiusPx * 0.7f,
                center = handlePos,
                style = Fill
            )
        }
    }
}


@Composable
internal fun rememberNotificationBadgePackages(hasNotificationAccess: Boolean): List<String> {
    if (!hasNotificationAccess) return emptyList()

    // The notification row needs every revision. App dots only depend on membership,
    // so a progress update, a new sibling or a change in post order can skip Home.
    val notifications = MyNotificationListenerService.activeNotifications.collectAsState()
    val packages by remember(notifications) {
        derivedStateOf(structuralEqualityPolicy()) {
            notifications.value.mapTo(mutableSetOf()) { it.packageName }
        }
    }
    return remember(packages) { packages.toList() }
}

@Composable
fun LauncherScreen(appInfoViewModel: AppInfoViewModel,
                   settingsViewModel: SettingsViewModel,
                   mainViewModel: MainViewModel,
                   contactsViewModel: ContactsViewModel,
                   widgetHosts: WidgetHostManager) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }

    var isAppListVisible by remember { mutableStateOf(false) }
    var isSearchListVisible by remember { mutableStateOf(false) }
    var areLeftWigetsVisible by remember { mutableStateOf(false) }
    var areRightWigetsVisible by remember { mutableStateOf(false) }
    //var backgroundImage by remember { mutableStateOf<String?>(null) }
    var showDisclosure by remember { mutableStateOf(false) }

    val appInfoUiState by appInfoViewModel.launcherAppsState.collectAsState()
    val settingInfoUiState by settingsViewModel.launcherSettingsState.collectAsState()
    val batteryState = rememberBatteryState(settingInfoUiState.showBuiltInBattery)
    val mainUiState by mainViewModel.uiState.collectAsState()

    val quickApps = remember(appInfoUiState.quickApps, settingInfoUiState.arrangeInAlphabeticalOrder) {
        appInfoUiState.quickApps.orderedForDisplay(settingInfoUiState.arrangeInAlphabeticalOrder)
    }
    val primaryApps = appInfoUiState.primaryApps
    val hiddenApps = appInfoUiState.restApps
    val folders = appInfoUiState.folderApps

    val sortedPrimaryApps = remember(primaryApps, settingInfoUiState.arrangeInAlphabeticalOrder) {
        primaryApps.orderedForDisplay(settingInfoUiState.arrangeInAlphabeticalOrder)
    }
    val searchableApps = remember(primaryApps, hiddenApps) {
        primaryApps.filterNot { it.packageName.startsWith("folder") } + hiddenApps
    }

    val wallpaperMotionEnabled = settingInfoUiState.autoWallpapers && settingInfoUiState.wallpaperMotionEnabled

    LaunchedEffect(mainUiState.iconVersion, // after changing background, update app icons.
        settingInfoUiState.appListsVersion, // after modifying app list: quick list <-> primary list (in or between)
        settingInfoUiState.appDrawerLayout,
        settingInfoUiState.showThemedIcons,
        settingInfoUiState.autoWallpapers,
        settingInfoUiState.monochrome,
        settingInfoUiState.iconPackPackage) {
        appInfoViewModel.reloadList()
    }

    val notificationPackages = rememberNotificationBadgePackages(settingInfoUiState.hasNotificationAccess)

    LaunchedEffect(Unit) {
        mainViewModel.backPressEvent.collect {
            if(areLeftWigetsVisible) {
                areLeftWigetsVisible = false
            }
            if(areRightWigetsVisible){
                areRightWigetsVisible = false
            }
            if (isSearchListVisible) {
                isSearchListVisible = false
            }
            if (isAppListVisible){
                isAppListVisible = false
            }
        }
    }
    // 1. Define all possible enter and exit animations
    val slideUpExit = slideOutVertically(targetOffsetY = { -it }) + fadeOut()
    val slideDownEnter = slideInVertically(initialOffsetY = { -it }) + fadeIn()

    val slideLeftExit = slideOutHorizontally(targetOffsetX = { -it }) + fadeOut()
    val slideRightEnter = slideInHorizontally(initialOffsetX = { it }) + fadeIn()

    val slideRightExit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut()
    val slideLeftEnter = slideInHorizontally(initialOffsetX = { -it }) + fadeIn()

    // 2. Create state variables to hold the current enter/exit transitions.
    //    Initialize them with the default (vertical) animations.
    var enterTransition by remember { mutableStateOf(slideDownEnter) }
    var exitTransition by remember { mutableStateOf(slideUpExit) }
    // --- Transitions for AppList and SearchList (Second Layer) ---

    // These overlays always enter from the bottom and exit to the bottom
    val layer2Enter = slideInVertically(initialOffsetY = { it }) + fadeIn()
    val layer2Exit = slideOutVertically(targetOffsetY = { it }) + fadeOut()

    val backgroundImage = mainUiState.imagePath

    // Unknown until Contacts is visible. Neither Home nor Apps needs this Binder call.
    var hasContactsPermission by remember { mutableStateOf<Boolean?>(null) }
    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { granted ->
            val changed = hasContactsPermission != granted
            hasContactsPermission = granted
            // A permission dialog normally returns before ON_RESUME. An immediate
            // grant can arrive while already resumed, with no lifecycle event.
            if (!granted || (changed && isSearchListVisible &&
                    lifecycleOwner.lifecycle.currentState == Lifecycle.State.RESUMED)) {
                contactsViewModel.refreshIfNeeded(granted)
            }
        }
    )

    suspend fun showRecents() {
        if (showDisclosure) return
        val hasAccess = withContext(Dispatchers.IO) {
            isAccessibilityServiceEnabled(context, RecentsAccessibilityService::class.java)
        }
        if (hasAccess) showRecentApps() else showDisclosure = true
    }

    Box(
        modifier = Modifier
            //.border(width=1.dp,Color.White)
            .fillMaxSize()) {
        val maxWidthPx = with(LocalDensity.current) { LocalConfiguration.current.screenWidthDp.dp.toPx() }
        val maxHeightPx = with(LocalDensity.current) { LocalConfiguration.current.screenHeightDp.dp.toPx() }

        var spatialHint: com.jeerovan.comfer.spatial.LocalSpatialHint? = null
        // onStop temporarily clears imagePath; retain the applied image while Home is inactive.
        var spatialPath by remember { mutableStateOf<String?>(null) }
        if (backgroundImage != null) spatialPath = backgroundImage
        if (settingInfoUiState.autoWallpapers) {
            // Cloud metadata and the renderer must use the same 3D preference subscription.
            val spatialEnabled = com.jeerovan.comfer.spatial.rememberLocalWallpaperChoice().spatial
            val cloudFile = remember(spatialPath) {
                spatialPath?.substringAfterLast('/')?.startsWith("comfer_") == true
            }
            val currentCloud = if (cloudFile) {
                com.jeerovan.comfer.spatial.rememberCloudWallpaper(spatialPath, spatialEnabled)
            } else null
            spatialHint = com.jeerovan.comfer.spatial.renderLocalSpatialWallpaper(
                motionEnabled = wallpaperMotionEnabled,
                width = maxWidthPx, height = maxHeightPx,
                path = spatialPath,
                spatialEnabled = spatialEnabled,
                ownWallpapers = settingInfoUiState.wallpaperDirectory != null && !cloudFile,
                cloudDepthUrl = currentCloud?.depthUrl,
                cloudSceneUrl = currentCloud?.spatialSceneUrl,
            )
        } else if (settingInfoUiState.monochrome) {
            AnimatedBackground(backgroundImage, mainUiState.iconVersion, false, maxWidthPx, maxHeightPx)
        }
        LaunchedEffect(settingInfoUiState.autoWallpapers) {
            if (!settingInfoUiState.autoWallpapers) com.jeerovan.comfer.spatial.LocalSpatialRepository.prepare(context, null, false)
        }

        // Quick-list layer, goes up and hides, come down and shows up
        val isHomeVisible = { !isAppListVisible && !isSearchListVisible && !areLeftWigetsVisible && !areRightWigetsVisible }
        AnimatedVisibility(
            visible = isHomeVisible(),
            enter = enterTransition,
            exit = exitTransition
        ) {
            QuickListOverlay(apps = quickApps,
                folders,
                { widgetHosts.appWidgetManager },
                { widgetHosts.mainHost },
                notificationPackages = notificationPackages,
                settingsModel = settingsViewModel,
                batteryState = batteryState,
                onSwipeUp = {
                    // Set transitions for vertical exit, then hide
                    enterTransition = slideDownEnter
                    exitTransition = slideUpExit
                    isAppListVisible = true
                },
                onSwipeLeft = {
                    // Set transitions for sliding left, then hide
                    enterTransition = slideLeftEnter
                    exitTransition = slideLeftExit
                    areRightWigetsVisible = true
                },
                onSwipeRight = {
                    // Set transitions for sliding right, then hide
                    enterTransition = slideRightEnter
                    exitTransition = slideRightExit
                    areLeftWigetsVisible = true
                },
                onShowSearch = {
                    // Set transitions for vertical exit, then hide
                    enterTransition = slideDownEnter
                    exitTransition = slideUpExit
                    isSearchListVisible = true
                },
                onDoubleTap = { showRecents() },
                wallpaperReady = spatialHint?.wallpaperReady ?: true,
                isHomeVisible = isHomeVisible,
            )
        }

        // app list - second layer
        AnimatedVisibility(
            visible = isAppListVisible,
            enter = layer2Enter,
            exit = layer2Exit
        ) {
            if (settingInfoUiState.appDrawerLayout == "circular") {
                AppListOverlay(
                    apps = sortedPrimaryApps,
                    folders,
                    notificationPackages,
                    settingsViewModel,
                    onSwipeDown = { isAppListVisible = false })
            } else {
                AppDrawerScreen(
                    folders,
                    notificationPackages,
                    settingsViewModel,
                    appInfoViewModel,
                    onSwipeDown = { isAppListVisible = false},
                    wallpaperPath = if (settingInfoUiState.autoWallpapers || settingInfoUiState.monochrome) backgroundImage else null,
                    wallpaperVersion = mainUiState.iconVersion)
            }
        }

        // search list
        AnimatedVisibility(
            visible = isSearchListVisible,
            enter = layer2Enter,
            exit = layer2Exit
        ) {
            val contactState by contactsViewModel.state.collectAsState()
            SearchListOverlay(apps = searchableApps,
                notificationPackages,
                contactState,
                onSwipeDown = { isSearchListVisible = false },
                onRequestContactsPermission = {
                    contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                },
                settingsModel = settingsViewModel,
                contactsPermission = hasContactsPermission,
                onContactsResumed = {
                    if (isSearchListVisible) {
                        hasContactsPermission = null
                        val granted = withContext(Dispatchers.IO) {
                            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
                                PackageManager.PERMISSION_GRANTED
                        }
                        // An explicit permission result wins over an older service reply.
                        if (isSearchListVisible && hasContactsPermission == null) {
                            hasContactsPermission = granted
                            contactsViewModel.refreshIfNeeded(granted)
                        }
                    }
                }
            )
        }

        // left widgets, add enter, exit animation. Enter from left, exit to left
        AnimatedVisibility(
            visible = areLeftWigetsVisible,
            enter = slideInHorizontally(initialOffsetX = { -it }) + fadeIn(),
            exit = slideOutHorizontally(targetOffsetX = { -it }) + fadeOut()
        ) {
            WidgetHostScreen(
                modifier = Modifier,
                widgetHosts.appWidgetManager,
                widgetHosts.leftHost,
                "widgets_prefs_left",
                gridColumns = 7,
                onSwipeLeft = { areLeftWigetsVisible = false},
                onSwipeRight = {}
            )
        }
        // right widgets, add enter, exit animation. Enter from right, exit to right
        AnimatedVisibility(
            visible = areRightWigetsVisible,
            enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
            exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut()
        ) {
            WidgetHostScreen(
                modifier = Modifier,
                widgetHosts.appWidgetManager,
                widgetHosts.rightHost,
                "widgets_prefs_right",
                gridColumns = 7,
                onSwipeLeft = { },
                onSwipeRight = { areRightWigetsVisible = false}
            )
        }

        if (showDisclosure) {
            AccessibilityPermissionDisclosureScreen(
                onContinue = {
                    // The user consented. Now we can send them to the settings.
                    showDisclosure = false
                    requestAccessibilityPermission(context)
                },
                onCancel = {
                    // The user declined. Just hide the dialog.
                    showDisclosure = false
                }
            )
        }

        spatialHint?.let { hint ->
            if (hint.pending || hint.failed) com.jeerovan.comfer.spatial.SpatialProgressHint(
                modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(16.dp),
                active = hint.active,
                failed = hint.failed, progress = hint.progress, onRetry = hint.retry,
            )
        }
        AutoUpdateManager(
            snackbarHostState,
            settingInfoUiState.shouldAppUpdatePromptUserCounter,
            remember(context) { AppUpdateHandler(context) },
        )
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                // detailed padding ensures it doesn't overlap with navigation gestures/bars
                .navigationBarsPadding()
                .padding(16.dp)
        )
    }
}

@Composable
fun AnimatedBackground(
    background: Any?,
    cacheVersion: Int,
    wallpaperMotionEnabled: Boolean,
    maxWidthPx: Float,
    maxHeightPx: Float,
    externalOrbit: State<Double>? = null,
    spatialOverscan: Boolean = false,
    onPhotoReady: (() -> Unit)? = null,
) {
    val context = LocalContext.current

    // 1. Optimize Image Request: Remember it so it doesn't rebuild constantly.
    // Also, limit memory usage by resizing the image to the screen dimensions (fixes "Unresponsive GPU").
    val imageRequest = remember(background, cacheVersion, context, maxWidthPx, maxHeightPx) {
        val cacheKey = "launcher-wallpaper:$background:$cacheVersion"
        ImageRequest.Builder(context)
            .data(background)
            .memoryCacheKey(cacheKey)
            .diskCacheKey(cacheKey)
            .size(width = maxWidthPx.toInt(), height = maxHeightPx.toInt()) // Crucial for GPU performance
            .crossfade(true)
            .build()
    }

    // The spatial parent already observes screen power and animation settings for its orbit.
    val angleState = externalOrbit ?: com.jeerovan.comfer.spatial.rememberWallpaperOrbit(
        wallpaperMotionEnabled,
        wallpaperMotionEnabled && com.jeerovan.comfer.spatial.rememberWallpaperActive(),
    )

    AsyncImage(
        model = imageRequest,
        onSuccess = { onPhotoReady?.invoke() },
        contentDescription = stringResource(R.string.background_image),
        modifier = Modifier
            .fillMaxSize()
            .scale(com.jeerovan.comfer.spatial.wallpaperScale(wallpaperMotionEnabled, spatialOverscan))
            .graphicsLayer {
                // 3. Defer Read: Only read the state INSIDE this block.
                // This runs on the RenderThread/Layout phase, NOT the Main Thread composition.
                if (wallpaperMotionEnabled) {
                    val angle = angleState.value / 60.0 * 2.0 * Math.PI // Drawing-only read
                    val x = kotlin.math.cos(angle) * maxWidthPx * 0.08f
                    val y = kotlin.math.sin(angle) * maxHeightPx * 0.08f
                    translationX = x.toFloat()
                    translationY = y.toFloat()
                } else {
                    translationX = 0f
                    translationY = 0f
                }
            },
        contentScale = ContentScale.Crop
    )
}


private fun lerp(start: Float, stop: Float, fraction: Float): Float {
    return start + (stop - start) * fraction
}

private class DrawerSlot(val x: Float, val y: Float, val size: Dp)

// Only center feedback and the icon layers need to observe motion between slots.
@Composable
private fun DrawerCenterEffect(fraction: State<Float>, report: (Float) -> Unit) {
    val progress = fraction.value
    SideEffect { report(progress) }
}

@Composable
fun UshapedAppList(
    apps: List<AppInfo>,
    notificationPackages: List<String>,
    updateCenterIndex: (Int) -> Unit,
    scrollOffset: () -> Float,
    iconSize: Dp,
    iconShape: Shape,
    updateCenterIconGeom: (x: Float, y: Float, size: Float) -> Unit,
    occurrenceOffset: Long = 0L,
    onTappingFolder: ((String) -> Unit)? = null
) {
    val sidePadding = 18.dp
    val topPadding = 70.dp
    val smallIconSize = iconSize
    val largeIconSize = smallIconSize + 30.dp
    val minimumGap = 6.dp

    val totalIcons = apps.size
    if (totalIcons == 0) return

    // The arc uses physical left-origin coordinates for graphics translations.
    // Keep that origin in RTL without overriding descendants' text direction.
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = AbsoluteAlignment.TopLeft,
    ) {
        val density = LocalDensity.current
        val availableWidthPx = with(density) { maxWidth.toPx() }
        val availableHeightPx = with(density) { maxHeight.toPx() }

        // Cache all expensive calculations that don't depend on scrollOffset
        val layoutParams = remember(
            availableWidthPx,
            availableHeightPx,
            iconSize,
            density.density,
        ) {
            calculateUShapeLayoutParams(
                width = availableWidthPx,
                height = availableHeightPx,
                sidePadding = with(density) { sidePadding.toPx() },
                topPadding = with(density) { topPadding.toPx() },
                smallIconSize = with(density) { smallIconSize.toPx() },
                largeIconSize = with(density) { largeIconSize.toPx() },
                minimumGap = with(density) { minimumGap.toPx() },
            )
        }

        if (layoutParams == null) return@BoxWithConstraints

        val numVisibleIcons = layoutParams.numSideIcons * 2 + layoutParams.numTopIcons + 1

        // The set of visible occurrences only changes on a whole step. Capture that
        // step with its layers so an outgoing layer cannot wrap back to the start.
        val baseScrollIndex = remember(scrollOffset) {
            derivedStateOf { floor(scrollOffset() / U_SHAPE_ICON_STEP) }
        }.value
        val scrollFraction = remember(scrollOffset, baseScrollIndex) {
            derivedStateOf { (scrollOffset() / U_SHAPE_ICON_STEP - baseScrollIndex).coerceIn(0f, 1f) }
        }
        val startLogicalIndex = uShapeLogicalIndex(
            scrollIndex = baseScrollIndex.toLong(),
            visibleIconCount = numVisibleIcons,
            slot = 0,
        )

        val centerSlot = layoutParams.numSideIcons + layoutParams.numTopIcons / 2
        // Include slot -1 so the outgoing icon can slide beyond the left column.
        val slots = remember(layoutParams, iconSize) {
            List(numVisibleIcons + 1) { index ->
                val slot = index - 1
                when {
                    slot < layoutParams.numSideIcons -> {
                        val xPos = layoutParams.leftColumnX
                        val yPos = layoutParams.sideColumnY +
                                (layoutParams.numSideIcons - 1) * layoutParams.iconWithSpace -
                                (slot - 1) * layoutParams.verticalSpacingPx -
                                slot * layoutParams.smallIconPx
                        DrawerSlot(xPos, yPos, smallIconSize)
                    }
                    slot < layoutParams.numSideIcons + layoutParams.numTopIcons -> {
                        val arcIndex = slot - layoutParams.numSideIcons
                        val angle = PI - arcIndex * layoutParams.angularSpacingRad
                        var xPos = layoutParams.width / 2 - layoutParams.smallIconPx / 2 +
                                layoutParams.arcRadius * cos(angle).toFloat()
                        var yPos = layoutParams.arcCenterY -
                                layoutParams.arcRadius * sin(angle).toFloat() -
                                layoutParams.smallIconPx / 2
                        if (slot == centerSlot) {
                            xPos = xPos + layoutParams.smallIconPx / 2 - layoutParams.largeIconPx / 2
                            yPos = yPos + layoutParams.smallIconPx / 2 - layoutParams.largeIconPx / 2
                        }
                        DrawerSlot(xPos, yPos, if (slot == centerSlot) largeIconSize else smallIconSize)
                    }
                    else -> {
                        val sideIndex = slot - layoutParams.numSideIcons - layoutParams.numTopIcons
                        val xPos = layoutParams.rightColumnX
                        val yPos = layoutParams.sideColumnY + layoutParams.verticalSpacingPx +
                                sideIndex * layoutParams.verticalSpacingPx +
                                sideIndex * layoutParams.smallIconPx
                        DrawerSlot(xPos, yPos, smallIconSize)
                    }
                }
            }
        }

        DrawerCenterEffect(scrollFraction) { progress ->
            val i = if (progress >= .5f) centerSlot + 1 else centerSlot
            val current = slots[i + 1]
            val previous = slots[i]
            val x = lerp(current.x, previous.x, progress)
            val y = lerp(current.y, previous.y, progress)
            val sizePx = with(density) { lerp(current.size.value, previous.size.value, progress).dp.toPx() }
            updateCenterIndex(wrapAppIndex(startLogicalIndex + i, totalIcons))
            updateCenterIconGeom(x + sizePx / 2, y + sizePx / 2, sizePx)
        }

        for (i in 0 until numVisibleIcons) {
            val logicalIndex = startLogicalIndex + i
            val appIndex = wrapAppIndex(logicalIndex, totalIcons)
            val current = slots[i + 1]
            val previous = slots[i]

            // Preserve the identity of an app occurrence as it moves between slots.
            // The unwrapped logical index also stays unique when a small app list is
            // repeated around the U-shape, avoiding duplicate package-name keys.
            key(logicalIndex + occurrenceOffset) {
                // Layout offset/size round to whole pixels, visibly stepping at
                // low sensitivity. Keep a sharp, fixed-size icon layer and apply
                // fractional translation and scaling, including its badge.
                Box(Modifier.graphicsLayer {
                    val progress = scrollFraction.value
                    val renderedSizePx = lerp(current.size.value, previous.size.value, progress).dp.toPx()
                    translationX = lerp(current.x, previous.x, progress)
                    translationY = lerp(current.y, previous.y, progress)
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = com.jeerovan.comfer.ui.layerScale(renderedSizePx, this.size.width)
                    scaleY = com.jeerovan.comfer.ui.layerScale(renderedSizePx, this.size.height)
                }) {
                    AppIcon(
                        app = apps[appIndex],
                        notificationPackages,
                        shape = iconShape,
                        iconSize = largeIconSize,
                        onTappingFolder = onTappingFolder
                    )
                }
            }
        }
    }
}

internal fun wrapAppIndex(index: Long, appCount: Int): Int {
    require(appCount > 0) { "appCount must be positive" }
    return (((index % appCount) + appCount) % appCount).toInt()
}

internal fun uShapeLogicalIndex(
    scrollIndex: Long,
    visibleIconCount: Int,
    slot: Int,
): Long = scrollIndex - visibleIconCount / 2L + slot

internal fun calculateUShapeLayoutParams(
    width: Float,
    height: Float,
    sidePadding: Float,
    topPadding: Float,
    smallIconSize: Float,
    largeIconSize: Float,
    minimumGap: Float,
): UShapeLayoutParams? {
    if (
        width <= 0f ||
        height <= 0f ||
        sidePadding < 0f ||
        topPadding < 0f ||
        smallIconSize <= 0f ||
        largeIconSize < smallIconSize ||
        minimumGap < 0f
    ) {
        return null
    }

    val horizontalArcRadius = width / 2f - sidePadding - smallIconSize / 2f
    // Keep one transition slot just outside the bottom edge in height-constrained
    // layouts. The regular portrait geometry remains width-constrained and is
    // therefore unchanged by this value.
    val bottomPadding = minimumGap
    val verticalArcRadius =
        height - topPadding - smallIconSize * 1.5f - minimumGap - bottomPadding
    val arcRadius = minOf(horizontalArcRadius, verticalArcRadius)
    val minimumArcRadius = smallIconSize + minimumGap / 2f
    if (arcRadius <= minimumArcRadius) return null

    val innerArcRadius = arcRadius - smallIconSize / 2f
    val chordRatio = ((smallIconSize + minimumGap) / (2f * innerArcRadius))
        .coerceIn(0f, 0.999f)
    val iconsPerHalfArc = floor(PI / (4 * asin(chordRatio))).toInt().coerceAtLeast(1)
    val numTopIcons = iconsPerHalfArc * 2 + 1
    val angularSpacingRad = PI / (numTopIcons - 1)
    val naturalVerticalSpacing = 2 * (
        2 * innerArcRadius * sin(angularSpacingRad / 2).toFloat() - smallIconSize
    ).absoluteValue
    val isHeightConstrained = verticalArcRadius < horizontalArcRadius
    val verticalSpacing = if (isHeightConstrained) minimumGap else naturalVerticalSpacing

    val arcCenterY = topPadding + arcRadius
    val sideColumnY = arcCenterY + smallIconSize / 2f
    val iconWithSpace = smallIconSize + verticalSpacing
    val numSideIcons = if (isHeightConstrained) {
        val firstSideIconTop = sideColumnY + verticalSpacing
        val fullyAvailableHeight = height - bottomPadding - firstSideIconTop - smallIconSize
        if (fullyAvailableHeight < 0f) {
            0
        } else {
            floor(fullyAvailableHeight / iconWithSpace).toInt() + 1
        }
    } else {
        ceil((height - sideColumnY) / iconWithSpace).toInt()
    }
    if (numSideIcons <= 0) return null

    return UShapeLayoutParams(
        width = width,
        height = height,
        smallIconPx = smallIconSize,
        largeIconPx = largeIconSize,
        arcRadius = arcRadius,
        arcCenterY = arcCenterY,
        verticalSpacingPx = verticalSpacing,
        angularSpacingRad = angularSpacingRad,
        sideColumnY = sideColumnY,
        iconWithSpace = iconWithSpace,
        leftColumnX = width / 2f - arcRadius - smallIconSize / 2f,
        rightColumnX = width / 2f + arcRadius - smallIconSize / 2f,
        numTopIcons = numTopIcons,
        numSideIcons = numSideIcons,
        isHeightConstrained = isHeightConstrained,
    )
}

internal data class UShapeLayoutParams(
    val width: Float,
    val height: Float,
    val smallIconPx: Float,
    val largeIconPx: Float,
    val arcRadius: Float,
    val arcCenterY: Float,
    val verticalSpacingPx: Float,
    val angularSpacingRad: Double,
    val sideColumnY: Float,
    val iconWithSpace: Float,
    val leftColumnX: Float,
    val rightColumnX: Float,
    val numTopIcons: Int,
    val numSideIcons: Int,
    val isHeightConstrained: Boolean,
)


// A failed audio Binder call must not consume the tap. Keep the action outside this guard.
private fun View.playLauncherClick() {
    try {
        playSoundEffect(SoundEffectConstants.CLICK)
    } catch (failure: RuntimeException) {
        if (failure.cause !is android.os.DeadObjectException) throw failure
    }
}

@Composable
fun AppIcon(app: AppInfo,
            notificationPackages: List<String>,
            shape: Shape,
            x: Dp = 0.dp,
            y: Dp = 0.dp,
            iconSize: Dp,
            clickable: Boolean = true,
            onTappingFolder: ((String) -> Unit)? = null) {
    val context = LocalContext.current
    val view = LocalView.current
    val haptic = LocalHapticFeedback.current
    val iconShape = getShapeFromShape(shape,iconSize)
    var iconCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val launchIcon = if (clickable) key(app.packageName) { rememberIconLaunch() } else null
    Box (modifier = Modifier
        .offset(x = x, y = y),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(iconSize)
                .clip(iconShape)
                .onGloballyPositioned { coordinates ->
                    iconCoordinates = coordinates
                }
                .pointerInput(app.packageName, launchIcon) {
                    if (launchIcon != null) detectTapGestures(
                        onTap = {
                            view.playLauncherClick()
                            if (app.packageName.startsWith("folder_")) {
                                onTappingFolder?.invoke(app.packageName)
                            } else {
                                // Read at tap time: layer motion need not trigger layout.
                                // Both corners include the current translation and scale.
                                val coordinates = iconCoordinates?.takeIf { it.isAttached }
                                val iconBounds = if (coordinates != null) {
                                    Rect(
                                        coordinates.localToWindow(Offset.Zero),
                                        coordinates.localToWindow(Offset(
                                            coordinates.size.width.toFloat(),
                                            coordinates.size.height.toFloat()
                                        ))
                                    )
                                } else Rect.Zero
                                launchIcon(app.packageName, iconLaunchOptions(view, iconBounds))
                            }
                        },
                        onLongPress = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            intent.data = "package:${app.packageName}".toUri()
                            handleStartActivity(context, intent, null)
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            // Background Layer
            if (app.background != null) {
                Image(
                    painter = rememberDrawableBitmapPainter(app.background),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.FillBounds
                )
            }

            // Foreground Layer
            if (app.foreground != null) {
                Image(
                    painter = rememberDrawableBitmapPainter(app.foreground),
                    contentDescription = app.label,
                    modifier = Modifier
                        .fillMaxSize()
                        .scale(app.scale),
                    contentScale = ContentScale.FillBounds
                )
            }
        }
        if (app.packageName in notificationPackages) {
            val badgeSize = iconSize / 4
            Box(
                modifier = Modifier
                    .size(badgeSize)
                    .align(Alignment.TopEnd)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            )
        }
    }
}
@Composable
fun SearchIcon(
    iconSize: Dp,
    iconShape: Shape,
    onShowSearch: () -> Unit,
    showThemedIcon: Boolean,
    themedColors: WallpaperThemeColors?,
    isLightMode: Boolean,
    isFolderActive: Boolean = false,
    workspaceCenter: Boolean = false,
) {
    // Cache colors to avoid recalculation
    val backgroundColor = remember(showThemedIcon, themedColors, isLightMode) {
        if (showThemedIcon && themedColors != null) {
            Color(getThemedBackgroundColor(themedColors, isLightMode))
        } else {
            getBackgroundColor(isLightMode)
        }
    }

    val foregroundColor = remember(showThemedIcon, themedColors, isLightMode) {
        if (showThemedIcon && themedColors != null) {
            Color(getThemedIconColor(themedColors, isLightMode))
        } else {
            if (isLightMode) Color.Black else Color.White.copy(alpha = 0.7f)
        }
    }

    val shape = remember(iconShape, iconSize) { getShapeFromShape(iconShape, iconSize) }

    val iconResource = if (isFolderActive) R.drawable.outline_close_24 else R.drawable.outline_search_24
    val iconDescription = stringResource(if (isFolderActive) R.string.close else if (workspaceCenter) R.string.home_workspace else R.string.search)

    Box(
        modifier = Modifier
            .testTag("home-search-button")
            .clip(shape)
            .background(color = backgroundColor)
            .size(iconSize)
            .scale(0.8f)
            // combinedClickable already supplies the platform click sound.
            .combinedClickable(onClick = onShowSearch),
        contentAlignment = Alignment.Center
    ) {
        if (workspaceCenter && !isFolderActive) Icon(
            Icons.Outlined.Workspaces, iconDescription, Modifier.size(iconSize), tint = foregroundColor,
        ) else Icon(
            painter = painterResource(iconResource),
            contentDescription = iconDescription,
            modifier = Modifier.size(iconSize),
            tint = foregroundColor
        )
    }
}

private fun Float.toDp(): Dp {
    return (this / Resources.getSystem().displayMetrics.density).dp
}
fun showRecentApps() {
    RecentsAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
}
fun isAccessibilityServiceEnabled(context: Context, serviceClass: Class<*>): Boolean {
    val service = "${context.packageName}/${serviceClass.canonicalName}"
    try {
        val accessibilityEnabled = Settings.Secure.getInt(
            context.applicationContext.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED
        )
        if (accessibilityEnabled == 1) {
            val settingValue = Settings.Secure.getString(
                context.applicationContext.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            if (settingValue != null) {
                val mStringColonSplitter = TextUtils.SimpleStringSplitter(':')
                mStringColonSplitter.setString(settingValue)
                while (mStringColonSplitter.hasNext()) {
                    val accessibilityService = mStringColonSplitter.next()
                    if (accessibilityService.equals(service, ignoreCase = true)) {
                        return true
                    }
                }
            }
        }
    } catch (_: Settings.SettingNotFoundException) {
        // Handle exception
    }
    return false
}

@Composable
fun FeedbackDialog(
    onDismissRequest: () -> Unit,
    onConfirmation: () -> Unit,
    dialogTitle: String = stringResource(R.string.feedback),
    dialogText: String = stringResource(R.string.feedback_text)
) {

    val ratingGuide = listOf(
        "😡",
        "😞",
        "😐",
        "🙂",
        "🤩"
    )

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(
                text = dialogTitle,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = dialogText,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(20.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    repeat(5) {
                        Icon(
                            imageVector = Icons.Filled.Star,
                            contentDescription = null,
                            tint = Color(0xFFFFB300),
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    ratingGuide.forEach { emoji ->
                        Text(
                            text = emoji,
                            style = MaterialTheme.typography.headlineSmall
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirmation) {
                Text(stringResource(R.string.rate_comfer))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(R.string.not_now))
            }
        }
    )
}

@Composable
fun AccessibilityPermissionDisclosureScreen(
    onContinue: () -> Unit,
    onCancel: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.permission_required),
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.recent_apps_permission_title),
                textAlign = TextAlign.Center,
                fontSize = 16.sp
            )
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = stringResource(R.string.what_recent_apps_short_do_title),
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.what_recent_apps_short_do_content),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp)
            )
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = stringResource(R.string.what_recent_apps_short_do_not_title),
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.what_recent_apps_short_do_not_content),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp)
            )
            Spacer(modifier = Modifier.height(32.dp))
            Row {
                Button(onClick = onContinue) {
                    Text(stringResource(R.string.continue_text))
                }
                Spacer(modifier = Modifier.width(16.dp))
                OutlinedButton(onClick = onCancel) {
                    Text(stringResource(R.string.cancel_text))
                }
            }
        }
    }
}
fun requestAccessibilityPermission(context: Context) {
    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    handleStartActivity(context,intent,null)
}

@Composable
fun CircularButton(
    onClick: () -> Unit,
    showLocaleSelection: () -> Unit,
    modifier: Modifier = Modifier,
    char: String? = null,
    size: Dp
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    // 1. Refined Animation: Scale down for a more natural "push" effect
    val scale by animateFloatAsState(targetValue = if (isPressed) 0.9f else 1f, label = "scale")
    val shadowElevation by animateFloatAsState(targetValue = if (isPressed) 4f else 8f, label = "shadow")

    // 2. Haptic and Auditory Feedback
    val view = LocalView.current
    val haptic = LocalHapticFeedback.current

    // 3. Sophisticated Color Palette with Gradients
    val buttonColor by animateColorAsState(
        targetValue = if (isPressed) Color(0xFF2C2C2E) else Color(0xFF1C1C1E),
        label = "color"
    )
    val gradient = Brush.radialGradient(
        colors = listOf(Color.White.copy(alpha = 0.05f), Color.Transparent),
        radius = size.value * 0.8f
    )

    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .shadow(
                elevation = shadowElevation.dp,
                shape = CircleShape,
                clip = false
            )
            .clip(CircleShape)
            .background(buttonColor)
            .background(gradient) // Subtle gradient for a "sheen" effect
            .pointerInput(char) {
                detectTapGestures(
                    onTap = {
                        // Handle Click
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        view.playLauncherClick()
                        onClick()
                    },
                    onLongPress = {
                        // Handle Long Press
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        showLocaleSelection()
                    },
                    onPress = { press ->
                        // Handle Press state for animation manually
                        val pressInteraction = PressInteraction.Press(press)
                        interactionSource.emit(pressInteraction)
                        tryAwaitRelease()
                        interactionSource.emit(PressInteraction.Release(pressInteraction))
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        if (char != null) {
            Text(
                text = char.uppercase(),
                color = Color.White,
                fontSize = (size.value / 1.5).sp, // Slightly smaller font for better padding
                fontWeight = FontWeight.W300 // A lighter font weight can look more modern
            )
        } else {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.backspace_key),
                tint = Color.White,
                modifier = Modifier.size(size * 0.45f) // Adjust icon size
            )
        }
    }
}
@Composable
fun CircularKeyboard(
    locale: Locale,
    onChar: (String) -> Unit,
    onBackspace: () -> Unit,
    showLocaleSelection: () -> Unit,
    onSwipeDown: () -> Unit,
    onSwipeLeft: () -> Unit,
    onSwipeRight: () -> Unit
) {
    val availableListOfChars by rememberUpdatedState(KeyboardLocale.getCharsForLocale(locale))

    // [LOG 1] Check if state is resetting or persisting correctly
    var charsListIndex by remember(locale) {
        mutableIntStateOf(0)
    }

    // Calculate list based on index
    val charsList = availableListOfChars.getOrElse(charsListIndex) {
        availableListOfChars.firstOrNull() ?: emptyList()
    }

    val layers = remember(charsList) {
        KeyboardLayoutEngine.distributeCharsToLayers(charsList)
    }

    fun onSwipeUp() {
        if (availableListOfChars.size > 1) {
            charsListIndex = (charsListIndex + 1) % availableListOfChars.size
        }
    }
    Box(
        modifier = Modifier
            .wrapContentSize(Alignment.Center)
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { })
            }
            .detectSwipes(
                locale,
                onSwipeUp = { onSwipeUp() },
                onSwipeDown = onSwipeDown,
                onSwipeLeft = onSwipeLeft,
                onSwipeRight = onSwipeRight
            ),
        contentAlignment = Alignment.Center
    ) {
        val numLayers = layers.size
        val totalRadius = (KeyboardLayoutEngine.CenterButtonSize / 2) +
                (KeyboardLayoutEngine.KeyButtonSize + KeyboardLayoutEngine.Spacing) * numLayers +
                KeyboardLayoutEngine.KeyButtonSize / 2 // Add half button for outer edge

        Box(
            modifier = Modifier.size(totalRadius * 2),
            contentAlignment = Alignment.Center
        ) {
            // --- Render Layers (Inner to Outer) ---
            layers.forEachIndexed { layerIndex, charsInLayer ->

                // Calculate precise radius for this layer
                val radius = (KeyboardLayoutEngine.CenterButtonSize / 2) +
                        KeyboardLayoutEngine.Spacing +
                        (KeyboardLayoutEngine.KeyButtonSize / 2) +
                        ((KeyboardLayoutEngine.KeyButtonSize + KeyboardLayoutEngine.Spacing) * layerIndex)

                val angleStep = (2 * Math.PI) / charsInLayer.size

                charsInLayer.forEachIndexed { charIndex, char ->
                    // Distribute from top (-PI/2)
                    val angle = angleStep * charIndex - (Math.PI / 2)

                    val x = (radius.value * cos(angle)).dp
                    val y = (radius.value * sin(angle)).dp

                    CircularButton(
                        onClick = { onChar(char) },
                        showLocaleSelection = {},
                        char = char,
                        size = KeyboardLayoutEngine.KeyButtonSize, // Fixed optimal size
                        modifier = Modifier
                            .align(Alignment.Center)
                            .offset(x = x, y = y)
                    )
                }
            }

            // --- Render Center Backspace Button ---
            // Placed last to ensure it's on top or distinct (though minimal overlap due to math)
            CircularButton(
                onClick = onBackspace,
                showLocaleSelection,
                size = KeyboardLayoutEngine.CenterButtonSize, // Fixed largest size
                modifier = Modifier.align(Alignment.Center)
            )
        }
    }
}

fun searchContacts(query: String, contactList: List<Contact>): List<Contact> {
    if (query.isBlank()) {
        return contactList // Return the full list if search text is empty
    }
    return contactList.filter {
        contact -> doesMatchSearch(query,contact.name)
    }
}
suspend fun placeCallWithDialer(context: Context, number: String?) {
    if (number.isNullOrBlank()) {
        Toast.makeText(context, context.getString(R.string.contact_number_not_available), Toast.LENGTH_SHORT).show()
        return
    }

    val intent = Intent(Intent.ACTION_DIAL).apply {
        data = "tel:$number".toUri()
    }

    // Check if there's an app that can handle this intent
    val canHandle = withContext(Dispatchers.IO) {
        intent.resolveActivity(context.packageManager) != null
    }
    if (canHandle) {
        handleStartActivity(context,intent,null)
    } else {
        Toast.makeText(context, context.getString(R.string.no_app_to_place_calls), Toast.LENGTH_SHORT).show()
    }
}

fun Modifier.detectSwipes(
    updateOn: Any,
    onSwipeUp: () -> Unit = {},
    onSwipeDown: () -> Unit = {},
    onSwipeLeft: () -> Unit = {},
    onSwipeRight: () -> Unit = {}
) : Modifier =
    this.pointerInput(updateOn) {
        val swipeThreshold = 50.dp.toPx()
        var totalHorizontalDrag = 0f
        var totalVerticalDrag = 0f

        detectDragGestures(
            onDragStart = {
                // Reset drag totals when a new gesture starts
                totalHorizontalDrag = 0f
                totalVerticalDrag = 0f
            },
            onDrag = { change, dragAmount ->
                // Consume the pointer input
                change.consume()
                // Accumulate the drag amounts on both axes
                totalHorizontalDrag += dragAmount.x
                totalVerticalDrag += dragAmount.y
            },
            onDragEnd = {
                val absHorizontal = abs(totalHorizontalDrag)
                val absVertical = abs(totalVerticalDrag)

                // Determine if the swipe was primarily horizontal or vertical
                if (absHorizontal > absVertical) {
                    // Horizontal swipe detected
                    if (absHorizontal > swipeThreshold) {
                        if (totalHorizontalDrag > 0) {
                            onSwipeRight()
                        } else {
                            onSwipeLeft()
                        }
                    }
                } else {
                    // Vertical swipe detected
                    if (absVertical > swipeThreshold) {
                        if (totalVerticalDrag > 0) {
                            onSwipeDown()
                        } else {
                            onSwipeUp()
                        }
                    }
                }
            }
        )
    }


@Composable
fun CircularLayout(
    apps: List<AppInfo>,
    notificationPackages: List<String>,
    iconSize: Dp,
    iconShape: Shape,
    onShowSearch: () -> Unit,
    showThemedIcon: Boolean,
    themedColors: WallpaperThemeColors?,
    isLightMode: Boolean,
    isFolderActive: Boolean = false,
    onTappingFolder: ((String) -> Unit)? = null,
    showGestureGuide: Boolean,
    showInboxGestureGuide: Boolean = false,
    expansionKey: String? = null,
    iconMotion: FolderIconMotion? = null,
    onFolderPosition: ((Offset) -> Unit)? = null,
    showCenter: Boolean = true,
    visibilityTransition: androidx.compose.animation.core.Transition<androidx.compose.animation.EnterExitState>? = null,
    workspaceCenter: Boolean = false,
    itemCount: Int = apps.size,
    itemContent: (@Composable (Int, Offset) -> Unit)? = null,
) {
    var expansionOrigin by remember { mutableStateOf(Offset.Zero) }
    val radius = iconSize * 1.768f
    val angles = listOf(180f, 0f, 270f, 90f, 225f, 315f, 135f, 45f)
    val boxSize = iconSize * 4.8f

    Box(
        modifier = Modifier.size(boxSize),
        contentAlignment = Alignment.Center
    ) {
        if (showCenter) SearchIcon(
            iconSize = iconSize,
            iconShape = iconShape,
            onShowSearch = onShowSearch,
            showThemedIcon = showThemedIcon,
            themedColors = themedColors,
            isLightMode = isLightMode,
            isFolderActive = isFolderActive,
            workspaceCenter = workspaceCenter,
        )
        (0 until itemCount.coerceAtMost(8)).forEach { index ->
            val angleRad = Math.toRadians(angles[index].toDouble())
            val xOffset = (radius.value * cos(angleRad)).dp
            val yOffset = (radius.value * sin(angleRad)).dp

            Box(modifier = Modifier.offset(x = xOffset, y = yOffset)) {
                if (itemContent != null) itemContent(index, -Offset(xOffset.value, yOffset.value))
                else FolderExpansionIcon(
                    apps[index], notificationPackages, iconShape, iconSize, index,
                    if (isFolderActive) expansionKey ?: "folder" else null,
                    (iconMotion?.origin ?: expansionOrigin) - Offset(xOffset.value, yOffset.value),
                    onTappingFolder = { folderId ->
                        expansionOrigin = Offset(xOffset.value, yOffset.value)
                        onFolderPosition?.invoke(expansionOrigin)
                        onTappingFolder?.invoke(folderId)
                    },
                    motion = iconMotion,
                    visibilityTransition = visibilityTransition,
                )
            }
        }
        if (showInboxGestureGuide) {
            // Cross Search with extra clearance above the navigation area.
            // Match-parent keeps the guide from moving the quick-app layout.
            Box(Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                InboxGestureHint(Modifier.offset(y = 10.dp - maxOf(40.dp, iconSize / 2 + 12.dp)))
            }
        }
        if(showGestureGuide) {
            SwipeHelper(
                start = SwipeDirection.BOTTOM,
                end = SwipeDirection.TOP,
                modifier = Modifier.matchParentSize(),
                remainVisibleInsideTarget = true,
            )
        }
    }
}


@Composable
fun FiveColumnLayout(
    apps: List<AppInfo>,
    notificationPackages: List<String>,
    iconSize: Dp,
    iconShape: Shape,
    onShowSearch: () -> Unit,
    showThemedIcon: Boolean,
    themedColors: WallpaperThemeColors?,
    isLightMode: Boolean,
    isFolderActive: Boolean = false,
    onTappingFolder: ((String) -> Unit)? = null,
    showGestureGuide: Boolean = false,
    showInboxGestureGuide: Boolean = false,
    expansionKey: String? = null,
    iconMotion: FolderIconMotion? = null,
    onFolderPosition: ((Offset) -> Unit)? = null,
    showCenter: Boolean = true,
    workspaceCenter: Boolean = false,
    itemCount: Int = apps.size,
    itemContent: (@Composable (Int, Offset) -> Unit)? = null,
) {
    val gap = 20.dp
    var expansionOrigin by remember { mutableStateOf(Offset.Zero) }
    @Composable
    fun Slot(index: Int) {
        if (index >= itemCount) return
        val column = when (index % 4) { 0 -> 1; 1 -> 3; 2 -> 0; else -> 4 }
        // Empty columns have zero width, but their adjacent gaps remain in the Row.
        val widths = listOf(2, 0, -1, 1, 3).map {
            if (it == -1 || itemCount > it) iconSize.value else 0f
        }
        val hasSecondRow = itemCount > index % 4 + 4
        val target = Offset(
            -(widths.sum() + 4 * gap.value) / 2 +
                widths.take(column).sum() + column * gap.value + iconSize.value / 2,
            if (!hasSecondRow) 0f else (iconSize + gap).value * if (index < 4) -.5f else .5f,
        )
        if (itemContent != null) itemContent(index, -target)
        else FolderExpansionIcon(
            apps[index], notificationPackages, iconShape, iconSize, index,
            if (isFolderActive) expansionKey ?: "folder" else null,
            (iconMotion?.origin ?: expansionOrigin) - target,
            onTappingFolder = { folderId ->
                expansionOrigin = target
                onFolderPosition?.invoke(target)
                onTappingFolder?.invoke(folderId)
            },
            motion = iconMotion,
        )
    }
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                Slot(2)
                Slot(6)
            }
            Box(modifier = Modifier.size(width = gap, height = 1.dp))
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                Slot(0)
                Slot(4)
            }
            Box(modifier = Modifier.size(width = gap, height = 1.dp))

            Box(Modifier.size(iconSize)) {
            if (showCenter) SearchIcon(
                iconSize = iconSize,
                iconShape = iconShape,
                onShowSearch = onShowSearch,
                showThemedIcon = showThemedIcon,
                themedColors = themedColors,
                isLightMode = isLightMode,
                isFolderActive = isFolderActive,
                workspaceCenter = workspaceCenter,
            )
            }

            Box(modifier = Modifier.size(width = gap, height = 1.dp))
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                Slot(1)
                Slot(5)
            }
            Box(modifier = Modifier.size(width = gap, height = 1.dp))
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                Slot(3)
                Slot(7)
            }
        }
        if (showInboxGestureGuide) {
            // Cross Search with extra clearance above the navigation area.
            // Match-parent keeps the guide from moving the quick-app layout.
            Box(Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                InboxGestureHint(Modifier.offset(y = 18.dp - maxOf(40.dp, iconSize / 2 + 12.dp)))
            }
        }
        if (showGestureGuide) {
            SwipeHelper(
                start = SwipeDirection.BOTTOM,
                end = SwipeDirection.TOP,
                modifier = Modifier.matchParentSize(),
                remainVisibleInsideTarget = true,
            )
        }
    }
}

@Composable
fun NotificationIconRow(
    modifier: Modifier = Modifier,
    maxVisibleIcons: Int = 5,
    settings: SettingsUiState,
    foregroundColor: Color,
    showBorder: Boolean,
    backgroundColor: Color = Color.Black,
    glassBackground: Color? = null
) {
    val baseColor = if (!settings.autoWallpapers && !settings.monochrome)
        settings.notificationColor.copy(alpha = settings.notificationAlpha / 100f) else foregroundColor
    com.jeerovan.comfer.notifications.NotificationHomeEntry(
        iconSize = settings.notificationSize.dp,
        hasAccess = settings.hasNotificationAccess,
        modifier = modifier,
        horizontal = settings.notificationLayoutId == 1,
        color = rememberWidgetInk(settings, baseColor, glassBackground),
        glass = settings.widgetGlassEffect,
        glassBackground = settings.widgetBackdrop,
        showBorder = showBorder,
        maxVisibleIcons = maxVisibleIcons,
    )
}

/**
 * Extension on LazyListScope to share the "Items + Overflow" logic
 * between both LazyRow and LazyColumn.
 */
private fun LazyListScope.notificationItems(
    icons: List<Pair<String, Drawable>>,
    iconSize: Dp,
    iconColor: Color,
    hasOverflow: Boolean,
    overflowCount: Int
) {
    items(
        items = icons,
        key = { (key, _) -> key }
    ) { (_, drawable) ->
        NotificationIcon(
            drawable = drawable,
            iconColor = iconColor,
            size = iconSize
        )
    }

    if (hasOverflow) {
        item {
            NotificationRowOverflowBadge(
                count = overflowCount,
                color = iconColor,
                size = iconSize
            )
        }
    }
}

@Composable
private fun NotificationIcon(
    drawable: Drawable,
    iconColor: Color,
    size: Dp
) {
    AndroidView(
        factory = { ctx ->
            ImageView(ctx).apply {
                setImageDrawable(drawable)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
        },
        update = { view ->
            // Update drawable if it changes
            if (view.drawable != drawable) {
                view.setImageDrawable(drawable)
            }
            view.setColorFilter(iconColor.toArgb())
        },
        modifier = Modifier.size(size)
    )
}

@Composable
private fun NotificationRowOverflowBadge(
    count: Int,
    color: Color,
    size: Dp
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(color),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "+$count",
            // Select text color for contrast
            color = if (color == Color.White) Color.Black else Color.White,
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
fun WidgetDate(
    settings: SettingsUiState,
    foregroundColor: Color,
    showBorder: Boolean,
    backgroundColor: Color = Color.Black,
    glassBackground: Color? = null
){
    val date = rememberWidgetDate()
    val customColor = !settings.autoWallpapers && !settings.monochrome
    val borderColor = if(showBorder) {
        if(customColor) settings.dateFontColor else foregroundColor
    } else Color.Transparent
    val baseColor = if(customColor) settings.dateFontColor.copy(alpha = settings.dateFontAlpha/100f) else foregroundColor
    val textColor = rememberWidgetInk(settings, baseColor, glassBackground)
    val shadowColor = if(customColor){
        if(settings.dateHasShadow)settings.dateShadowColor.toArgb()
        else Color.Transparent.toArgb()
    } else backgroundColor.toArgb()
    val dateParts = remember(date) { date.split(" ") }
    Box(modifier = Modifier
        .border(width = 2.dp, color = borderColor, shape = RoundedCornerShape(8.dp))
        .padding(4.dp)){
        VerticalTextScale(settings.dateHeightScale) {
            when (settings.dateLayoutId) {
                1 ->
                    EffectTextBlock(
                        text = date,
                        color = textColor,
                        fontSize = settings.dateFontSize.sp,
                        fontWeight = getFontWeightFromString(settings.dateFontWeight),
                        fontFamily = settings.dateFontFamily,
                        angle = settings.dateAngle.toFloat(),
                        radius = settings.dateRadius.toFloat(),
                        shadowColor = shadowColor,
                        glass = settings.widgetGlassEffect,
                        glassBackground = settings.glassTextBackground
                    )
                2 ->
                    if(dateParts.size == 3) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            dateParts.forEach { part ->
                                EffectTextBlock(
                                    text = part,
                                    color = textColor,
                                    fontSize = settings.dateFontSize.sp,
                                    fontWeight = getFontWeightFromString(settings.dateFontWeight),
                                    fontFamily = settings.dateFontFamily,
                                    angle = settings.dateAngle.toFloat(),
                                    radius = settings.dateRadius.toFloat(),
                                    shadowColor = shadowColor,
                                    glass = settings.widgetGlassEffect,
                                    glassBackground = settings.glassTextBackground
                                )
                            }
                        }
                    }
            }
        }
    }
}
@Composable
fun WidgetClock(
    settings: SettingsUiState,
    foregroundColor: Color,
    editMode: Boolean,
    backgroundColor: Color = Color.Black,
    onTap: () -> Unit = {},
    onLongPress: () -> Unit = {},
    glassBackground: Color? = null,
    drawEditBorder: Boolean = true,
){
    val context = LocalContext.current
    val view = LocalView.current
    val haptic = LocalHapticFeedback.current
    // Leaving interaction mode disposes the pending lookup, even if editing ends quickly.
    val launch = if (editMode) null else rememberPendingLaunch()
    val currentTap by rememberUpdatedState(onTap)
    val currentLongPress by rememberUpdatedState(onLongPress)
    val customColor = !settings.autoWallpapers && !settings.monochrome
    val borderColor = if (editMode && drawEditBorder) {
        if (customColor) {
            if (settings.showAnalog) settings.clockHourColor else settings.timeFontColor
        } else foregroundColor
    } else Color.Transparent
    Box(modifier = Modifier
        .border(width = 2.dp, color = borderColor, shape = RoundedCornerShape(8.dp))
        .pointerInput(launch, context) {
            if (launch != null) {
                detectTapGestures(
                    onTap = {
                        view.playLauncherClick()
                        // Open Alarms
                        val intent = Intent(AlarmClock.ACTION_SHOW_ALARMS)
                        launch(AlarmClock.ACTION_SHOW_ALARMS) {
                            val canHandle = withContext(Dispatchers.IO) {
                                intent.resolveActivity(context.packageManager) != null
                            }
                            if (canHandle) handleStartActivity(context, intent, null)
                            currentTap()
                        }
                    },
                    onLongPress = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        // Open Calendar
                        val calendarIntent = Intent(Intent.ACTION_MAIN).apply {
                            addCategory(Intent.CATEGORY_APP_CALENDAR)
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                        launch(Intent.CATEGORY_APP_CALENDAR) {
                            val canHandle = withContext(Dispatchers.IO) {
                                calendarIntent.resolveActivity(context.packageManager) != null
                            }
                            if (canHandle) handleStartActivity(context, calendarIntent, null)
                            currentLongPress()
                        }
                    }
                )
            }
        }
    ) {
        if (settings.showAnalog) {
            AnalogClock(
                settings.clockSize.dp,
                if (customColor) settings.clockBgColor.copy(alpha = settings.clockBgAlpha/100f) else backgroundColor,
                if (customColor) settings.clockMinuteColor.copy(alpha = settings.clockMinuteAlpha/100f) else foregroundColor,
                if (customColor) settings.clockHourColor.copy(alpha = settings.clockHourAlpha/100f) else foregroundColor
            )
        } else {
            TextClock(
                settings,
                foregroundColor,
                customColor,
                backgroundColor,
                glassBackground
            )
        }
    }
}
@Composable
fun TextClock(
    settings: SettingsUiState,
    foregroundColor: Color,
    customColor: Boolean,
    backgroundColor: Color = Color.Black,
    glassBackground: Color? = null
) {
    val baseColor = if (customColor) settings.timeFontColor.copy(alpha=settings.timeFontAlpha/100f) else foregroundColor
    val color = rememberWidgetInk(settings, baseColor, glassBackground)
    val shadowColor = if(customColor) {
        if(settings.timeHasShadow) settings.timeShadowColor.toArgb()
        else Color.Transparent.toArgb()
    } else backgroundColor.toArgb()
    val fontWeight = getFontWeightFromString(settings.timeFontWeight)
    val fontFamily = settings.timeFontFamily
    val timeFormat = remember(settings.timeFormat) {
        val pattern = if (settings.timeFormat == "H12") "hh:mm" else "HH:mm"
        SimpleDateFormat(pattern, Locale.getDefault())
    }
    val currentTime by rememberClockTime()
    val time = remember(timeFormat, currentTime) { timeFormat.format(currentTime) }
    Box(
        modifier = Modifier
            .padding(4.dp),
        contentAlignment = Alignment.Center
    ) {
        ClockText(
            time = time,
            layoutId = settings.timeLayoutId,
            color = color,
            fontSize = settings.timeFontSize.sp,
            fontWeight = fontWeight,
            fontFamily = fontFamily,
            angle = settings.timeAngle.toFloat(),
            radius = settings.timeRadius.toFloat(),
            shadowColor = Color(shadowColor),
            glass = settings.widgetGlassEffect,
            heightScale = settings.timeHeightScale,
            glassBackground = settings.glassTextBackground,
        )
    }
}
@Composable
fun AnalogClock(
    size: Dp,
    backgroundColor: Color,
    minuteHandColor: Color,
    hourHandColor: Color
) {
    val currentTime by rememberClockTime()

    val calendar = remember { Calendar.getInstance() }
    calendar.timeInMillis = currentTime

    val hours = calendar.get(Calendar.HOUR)
    val minutes = calendar.get(Calendar.MINUTE)

    Box(
        modifier = Modifier
            .size(size)
            .padding(4.dp)
            .background(color = backgroundColor, shape = CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(size)) {
            val centerX = this.size.width / 2
            val centerY = this.size.height / 2
            val radius = this.size.width / 2

            // Hour Hand
            val hourAngle = (hours + minutes / 60f) * 30f - 90
            val hourHandLength = radius * 0.5f
            val hourHandEndX = centerX + hourHandLength * cos(Math.toRadians(hourAngle.toDouble())).toFloat()
            val hourHandEndY = centerY + hourHandLength * sin(Math.toRadians(hourAngle.toDouble())).toFloat()

            widgetHalo(hourHandColor) { halo, spread ->
                drawLine(color = halo, start = Offset(centerX, centerY), end = Offset(hourHandEndX, hourHandEndY),
                    strokeWidth = size.toPx() * .05f + spread * 2, cap = StrokeCap.Round)
            }
            drawLine(
                color = hourHandColor,
                start = Offset(centerX, centerY),
                end = Offset(hourHandEndX, hourHandEndY),
                strokeWidth = size.toPx() * 0.05f,
                cap = StrokeCap.Round
            )

            // Minute Hand
            val minuteAngle = minutes * 6f - 90
            val minuteHandLength = radius * 0.8f
            val minuteHandEndX = centerX + minuteHandLength * cos(Math.toRadians(minuteAngle.toDouble())).toFloat()
            val minuteHandEndY = centerY + minuteHandLength * sin(Math.toRadians(minuteAngle.toDouble())).toFloat()

            widgetHalo(minuteHandColor) { halo, spread ->
                drawLine(color = halo, start = Offset(centerX, centerY), end = Offset(minuteHandEndX, minuteHandEndY),
                    strokeWidth = size.toPx() * .03f + spread * 2, cap = StrokeCap.Round)
            }
            drawLine(
                color = minuteHandColor,
                start = Offset(centerX, centerY),
                end = Offset(minuteHandEndX, minuteHandEndY),
                strokeWidth = size.toPx() * 0.03f,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
fun AutoUpdateManager(
    snackbarHostState: SnackbarHostState,
    shouldPromptUserCounter: Int?,
    updateHandler: AppUpdateHandler,
) {
    val scope = rememberCoroutineScope()

    // Handle "Update" button click from Prompt 1
    val updateLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) {
            updateHandler.saveLastPromptTime()
        }
    }
    val updateMessage = stringResource(R.string.update_available)
    val updateAction = stringResource(R.string.update_action)
    val updateDownloaded = stringResource(R.string.update_downloaded)
    val updateInstall = stringResource(R.string.update_install)
    // Starting a second coroutine cannot retract a request already sent to Play.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(updateHandler, shouldPromptUserCounter, lifecycle) {
        if (shouldPromptUserCounter == null) return@LaunchedEffect
        // Settings can arrive after Home is replaced. Wait once per trigger,
        // cancelling on destruction without starting a check on every resume.
        lifecycle.withResumed { }
        updateHandler.checkForUpdate(
            onUpdateAvailable = { updateInfo ->
                scope.launch {
                    val result = snackbarHostState.showSnackbar(
                        message = updateMessage,
                        actionLabel = updateAction,
                        withDismissAction = true,
                        duration = SnackbarDuration.Indefinite
                    )
                    when (result) {
                        SnackbarResult.ActionPerformed -> {
                            updateHandler.startUpdate(updateLauncher, updateInfo)
                        }
                        SnackbarResult.Dismissed -> {
                            updateHandler.saveLastPromptTime()
                        }
                    }
                }
            },
            onUpdateDownloaded = {
                scope.launch {
                    val result = snackbarHostState.showSnackbar(
                        message = updateDownloaded,
                        actionLabel = updateInstall,
                        duration = SnackbarDuration.Indefinite
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        updateHandler.completeUpdate()
                    }
                }
            }
        )
    }

    // Listen for downloads even before the first settings snapshot arrives.
    LaunchedEffect(updateHandler) {
        updateHandler.registerDownloadListener().collect { status ->
            if (status == InstallStatus.DOWNLOADED) {
                // FIX: Launch in scope to prevent blocking the flow collector
                scope.launch {
                    // Standard behavior: showSnackbar cancels any existing snackbar
                    val result = snackbarHostState.showSnackbar(
                        message = updateDownloaded,
                        actionLabel = updateInstall,
                        duration = SnackbarDuration.Indefinite
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        updateHandler.completeUpdate()
                    }
                }
            }
        }
    }
}



class WidgetHostManager(private val context: Context) {
    val appWidgetManager by lazy { AppWidgetManager.getInstance(context) }
    private lateinit var center: Lazy<AppWidgetHost>
    private lateinit var left: Lazy<AppWidgetHost>
    private lateinit var right: Lazy<AppWidgetHost>
    var mainHost: AppWidgetHost
        get() = center.value
        internal set(value) { center = lazyOf(value) }
    var leftHost: AppWidgetHost
        get() = left.value
        internal set(value) { left = lazyOf(value) }
    var rightHost: AppWidgetHost
        get() = right.value
        internal set(value) { right = lazyOf(value) }

    // startListening also applies pending RemoteViews and adapter updates inline.
    // Running it on IO races with layout/draw and corrupts the widget hierarchy.
    // Only stopListening (a service call with no view mutation) runs on IO.
    // One consumer keeps a new start behind an in-flight stop. Conflation bounds
    // queued lifecycle work if the service stalls during repeated resume/pause.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val listeningRequests = kotlinx.coroutines.channels.Channel<Boolean>(
        kotlinx.coroutines.channels.Channel.CONFLATED
    )
    private val startedHosts = mutableSetOf<AppWidgetHost>()
    private val hostsNeedingStop = mutableSetOf<AppWidgetHost>()
    private var listeningRequested = false

    init {
        scope.launch {
            for (listening in listeningRequests) {
                if (listening) {
                    // Lifecycle events must never instantiate unused panels. A host
                    // created after resume requests listening when its first view binds.
                    for (panel in listOf(center, left, right)) {
                        if (!panel.isInitialized()) continue
                        val host = panel.value
                        if (host in startedHosts || !hasWidgetViews(host)) continue
                        // A start can register remotely before throwing while
                        // applying pending views. It still needs a matching stop.
                        hostsNeedingStop.add(host)
                        try {
                            host.startListening()
                            startedHosts.add(host)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.e("WidgetHostManager", "Error starting widget host", error)
                        }
                    }
                }
                for (host in hostsNeedingStop.toList()) {
                    if (listening && hasWidgetViews(host)) continue
                    try {
                        withContext(Dispatchers.IO) { host.stopListening() }
                        hostsNeedingStop.remove(host)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        // Retain the stop obligation for the next stop request.
                        Log.e("WidgetHostManager", "Error stopping widget host", error)
                    } finally {
                        startedHosts.remove(host)
                    }
                }
            }
        }
    }

    internal fun initHosts(
        mainId: Int = MAIN_WIDGET_HOST_ID,
        leftId: Int = LEFT_SIDE_WIDGET_HOST_ID,
        rightId: Int = RIGHT_SIDE_WIDGET_HOST_ID
    ) {
        center = lazy { createHost(mainId) }
        left = lazy { createHost(leftId) }
        right = lazy { createHost(rightId) }
    }

    private fun hasWidgetViews(host: AppWidgetHost) = host !is RecoverableWidgetHost || host.hasWidgetViews

    private fun createHost(hostId: Int): AppWidgetHost = RecoverableWidgetHost(context, hostId) {
        // Android installs the view listener after onCreateView returns. Reconcile
        // first-view and last-ID changes in the same queue as lifecycle requests.
        scope.launch(Dispatchers.Main) {
            if (listeningRequested) listeningRequests.trySend(true)
        }
    }

    fun startListening() {
        listeningRequested = true
        listeningRequests.trySend(true)
    }

    fun stopListening() {
        listeningRequested = false
        listeningRequests.trySend(false)
    }

    fun cleanup() {
        listeningRequests.close()
        scope.cancel()
    }
}


@Composable
fun DraggableQuickWidgetsContainer(
    modifier: Modifier = Modifier,
    editMode: Boolean,
    widgetIds: List<String>,
    widgetPositions: Map<String, Offset?>,
    onPositionChanged: (String, Offset) -> Unit,
    onEditModeChanged: (Boolean) -> Unit,
    composableContent: @Composable (String, Boolean, Float?) -> Unit,
    onWidgetLongPressShown: () -> Unit,
    heightScales: Map<String, Float> = emptyMap(),
    resizeBorderColors: Map<String, Color> = emptyMap(),
    onHeightScaleChanged: (String, Float) -> Unit = { _, _ -> },
) {
    val hapticService = LocalHapticFeedback.current
    // Default centers use measured widget frames within this pane.
    val measuredSizes = remember { mutableStateMapOf<String, IntSize>() }

    val initialPositions = remember { mutableStateMapOf<String, Offset>() }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            //.border(width = 1.dp, Color.Cyan)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        onEditModeChanged(false)
                    },
                    onDoubleTap = {},
                    onLongPress = {
                        hapticService.performHapticFeedback(HapticFeedbackType.LongPress)
                        onEditModeChanged(true)
                        onWidgetLongPressShown()
                    }
                )
            }
    ) {
        // Convert constraints to Px for calculations
        val density = LocalDensity.current
        val containerWidthPx = with(density) { maxWidth.toPx() }
        val containerHeightPx = with(density) { maxHeight.toPx() }
        val edgeMarginPx = with(density) { 16.dp.toPx() }

        fun calculateInitialPositions() {
            if (containerWidthPx > 0 && containerHeightPx > 0) {
                if (widgetIds.any { measuredSizes[it] == null }) return
                val columnIds = widgetIds.filterNot { it == "weather" || it == "battery" }
                val totalHeight = columnIds.sumOf { measuredSizes.getValue(it).height }
                var currentY = (containerHeightPx - totalHeight) / 2f

                widgetIds.forEach { id ->
                    val size = measuredSizes.getValue(id)
                    val isCornerWidget = id == "weather" || id == "battery"
                    if (widgetPositions[id] == null) {
                        if (isCornerWidget) {
                            // Physical left/right also apply in RTL. Remeasure these
                            // defaults so changing the content keeps the edge margins.
                            val availableX = (containerWidthPx - size.width).coerceAtLeast(0f)
                            val availableY = (containerHeightPx - size.height).coerceAtLeast(0f)
                            val insetX = edgeMarginPx.coerceAtMost(availableX / 2f)
                            val insetY = edgeMarginPx.coerceAtMost(availableY / 2f)
                            val left = if (id == "battery") availableX - insetX else insetX
                            initialPositions[id] = Offset(left + size.width / 2f, insetY + size.height / 2f)
                        } else {
                            // The Inbox can join after the clock and date have settled.
                            // Center all unsaved frames from the same measurements.
                            initialPositions[id] = Offset(containerWidthPx / 2f, currentY + size.height / 2f)
                        }
                    }
                    if (!isCornerWidget) currentY += size.height
                }
            }
        }

        // Trigger calculation when relevant sizes or constraints change
        LaunchedEffect(widgetIds, widgetPositions, containerWidthPx, containerHeightPx, measuredSizes.size) {
            calculateInitialPositions()
        }

        widgetIds.forEach { id ->
            key(id, widgetPositions[id]) {
                DraggableQuickWidgets(
                    id = id,
                    editMode = editMode,
                    savedPosition = widgetPositions[id],
                    initialPosition = initialPositions[id],
                    onPositionChanged = onPositionChanged,
                    heightScale = heightScales[id],
                    borderColor = resizeBorderColors[id] ?: Color.White,
                    containerHeight = containerHeightPx,
                    onHeightScaleChanged = onHeightScaleChanged,
                    onSizeMeasured = { size ->
                        measuredSizes[id] = size
                        // Re-trigger calculation when a child reports its size
                        calculateInitialPositions()
                    },
                    content = { scale -> composableContent(id, editMode, scale) }
                )
            }
        }
    }
}


@Composable
fun LocaleSelectionDialog(
    onDismissRequest: () -> Unit,
    onLocaleSelected: (Locale) -> Unit
) {
    val locales = KeyboardLocale.getSupportedLocales()
    Dialog(onDismissRequest = onDismissRequest) {
        // A Surface to provide a background and shape for the dialog
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 8.dp
        ) {
            LazyColumn(modifier = Modifier.padding(vertical = 16.dp)) {
                items(locales) { locale ->

                    // A list item that is clickable to select
                    ListItem(
                        headlineContent = {
                            Text(
                                text = locale.getDisplayName(locale),
                                fontSize = 30.sp
                            )
                        },
                        modifier = Modifier.clickable {
                            onLocaleSelected(locale)
                            onDismissRequest() // Close the dialog on selection
                        }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        thickness = DividerDefaults.Thickness,
                        color = DividerDefaults.color
                    )
                }
            }
        }
    }
}

@Composable
fun EffectTextBlock(
    text: String,
    fontSize: TextUnit = 30.sp,
    color: Color = Color.Blue,
    fontWeight: FontWeight = FontWeight.Normal,
    fontStyle: FontStyle = FontStyle.Normal,
    fontFamily: FontFamily = FontFamily.Default,
    angle: Float = 0f,
    radius: Float = 0f,
    shadowColor: Int = Color.Black.toArgb(),
    glass: Boolean = false,
    glassBackground: Color? = null,
    glassFinish: WidgetGlassFinish = WidgetGlassFinish.Date,
) {
    val density = LocalDensity.current
    val colors = if (glass) remember(color, glassBackground, glassFinish) {
        GlassTextColors(color, glassBackground, glassFinish)
    } else null
    val resolvedShadow = widgetShadowColor(colors?.ink ?: color, Color(shadowColor)).let { it.copy(alpha = it.alpha * color.alpha) }
    val shadowBlur = with(density) { 1.5.dp.toPx() }
    val shadowOffset = with(density) { .75.dp.toPx() }
    if (angle == 0f && radius == 0f) {
        val style = TextStyle(
            fontSize = fontSize,
            fontWeight = fontWeight,
            fontStyle = fontStyle,
            fontFamily = fontFamily,
            shadow = if (resolvedShadow.alpha > 0f)
                Shadow(resolvedShadow, Offset(0f, shadowOffset), shadowBlur) else null,
        )
        if (colors != null) WidgetGlassText(text, colors, style)
        else Text(text = text, color = color, style = style)
        return
    }

    val resolver = LocalFontFamilyResolver.current
    val reverse = radius < 0
    val absRadius = if (radius < 0) {
        500f + radius
    } else {
        500f - radius
    }
    val curveRadius = (1.02f).pow(absRadius) - 1
    // Resolve Typeface
    val typefaceState = remember(resolver, fontFamily, fontWeight, fontStyle) {
        resolver.resolveAsTypeface(
            fontFamily = fontFamily,
            fontWeight = fontWeight,
            fontStyle = fontStyle
        )
    }
    val typeface = typefaceState.value
    // 1. Calculate the required size
    // For text on a path (Arc), the width is roughly the chord length or diameter,
    // and height depends on the font size + curve height.
    // Since curveRadius is usually huge (10000f) for slight bends, we shouldn't use it directly for size.
    // Instead, we measure the text width using Paint.
    val textPaint = remember(fontSize, typeface, fontStyle, fontWeight, density) {
        android.graphics.Paint().apply {
            this.textSize = with(density) { fontSize.toPx() }
            this.typeface = typeface
            this.isFakeBoldText = fontWeight.weight >= FontWeight.Bold.weight && !typeface.isBold
            this.textSkewX = if (fontStyle == FontStyle.Italic && !typeface.isItalic) -0.25f else 0f
        }
    }

    // Measure text dimensions
    val textWidth = remember(text, textPaint) { textPaint.measureText(text) }
    val fontMetrics = remember(textPaint) { textPaint.fontMetrics }
    val textHeight = remember(fontMetrics) {
        (fontMetrics.descent - fontMetrics.ascent)
    }

    // Determine Canvas Size
    // If we rotate, the bounding box changes. For simplicity, we create a box large enough
    // to hold the text width and height plus some padding for the shadow and curve.
    // A more complex math solution would calculate exact rotated bounds.
    val canvasWidth = with(density) { textWidth.toDp() } // 20% padding
    val canvasHeight = with(density) { (textHeight*0.7f).toDp() } // 30% padding for arc/shadow

    // 2. Use the calculated size modifiers
    Canvas(
        modifier = Modifier
            .size(width = canvasWidth, height = canvasHeight)
        //.border(width=1.dp,Color.Blue)
        // Optional: wrapContentSize if you want it to center in a larger parent
        // .wrapContentSize()
    ) {
        if (color.alpha == 0f) return@Canvas
        val paint = textPaint.apply {
            this.color = color.toArgb()
            this.textAlign = android.graphics.Paint.Align.CENTER
            this.isAntiAlias = true
            if (resolvedShadow.alpha > 0f)
                setShadowLayer(shadowBlur, 0f, shadowOffset, resolvedShadow.toArgb())
            else clearShadowLayer()
        }

        // Center the arc in the new dynamic size
        val cx = size.width / 2
        val cy = size.height / 2

        // Adjust the path to curve around the center of our canvas
        var top = cy
        var bottom = cy + (curveRadius * 2)
        var sweepAngle = 180f
        if(reverse){
            top = cy - (curveRadius * 2)
            bottom  = cy
            sweepAngle = -180f
        }
        val path = android.graphics.Path().apply {
            addArc(
                RectF(
                    cx - curveRadius,
                    top,
                    cx + curveRadius,
                    bottom
                ),
                180f,
                sweepAngle
            )
        }

        val vOffsetCorrection = -((textPaint.descent() + textPaint.ascent()) / 2)

        drawIntoCanvas { canvas ->
            val nativeCanvas = canvas.nativeCanvas
            nativeCanvas.save()

            // Rotate around the calculated center
            nativeCanvas.rotate(angle, cx, cy)

            fun glassShader(stops: Array<Pair<Float, Color>>): android.graphics.Shader {
                return android.graphics.LinearGradient(
                    0f, cy - textHeight / 2, 0f, cy + textHeight / 2,
                    IntArray(stops.size) { stops[it].second.toArgb() },
                    FloatArray(stops.size) { stops[it].first },
                    android.graphics.Shader.TileMode.CLAMP,
                )
            }
            // The shader already carries the user's opacity; do not multiply it twice.
            if (glass) paint.alpha = 255
            if (colors != null) {
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = .65.dp.toPx()
                paint.shader = glassShader(colors.rim)
                nativeCanvas.drawTextOnPath(text, path, 0f, vOffsetCorrection, paint)
                paint.clearShadowLayer()
                paint.style = android.graphics.Paint.Style.FILL
            }
            paint.shader = colors?.let { glassShader(it.fill) }
            nativeCanvas.drawTextOnPath(text, path, 0f, vOffsetCorrection, paint)
            paint.shader = null

            nativeCanvas.restore()
        }
    }
}

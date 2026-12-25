package com.jeerovan.comfer

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.get
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.palette.graphics.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import androidx.core.graphics.scale

import android.content.ComponentName
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.os.UserHandle
import android.os.UserManager
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.graphics.Shape
import kotlin.collections.map

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection

private const val ICON_ANALYSIS_SIZE = 64
private const val ICON_ALPHA_THRESHOLD = 32
private const val APP_REFRESH_DEBOUNCE_MS = 300L

internal const val MAX_QUICK_APPS = 8

enum class AppMoveResult { MOVED, QUICK_FULL, REJECTED }

data class AppInfoUiState(
    val quickApps: List<AppInfo> = emptyList(),
    val primaryApps: List<AppInfo> = emptyList(),
    val restApps: List<AppInfo> = emptyList(),
    val folderApps: Map<String, List<AppInfo>> = emptyMap(),
    val folders : Map<String, FolderData> = emptyMap(),
    val settings: Map<String, Any> = emptyMap()
)
data class LauncherAppsUiState(
    val quickApps: List<AppInfo> = emptyList(),
    val primaryApps: List<AppInfo> = emptyList(),
    val restApps: List<AppInfo> = emptyList(),
    val folderApps: Map<String, List<AppInfo>> = emptyMap(),
)
data class WallpaperThemeColors(
    val lightBg: Int,
    val lightFg: Int,
    val darkBg: Int,
    val darkFg: Int,
    val textFg: Int,
    val textBg: Int,
    val glassTint: Int? = null,
    val widgetBackdrop: Int? = null,
)
data class AppInfo(
    val background: Drawable?,
    val foreground: Drawable?,
    val label: String,
    val scale: Float,
    val packageName: String,
    val icon: Drawable?,
    val componentName: ComponentName?,
    val user: UserHandle? // Important for work profiles
)

private data class LegacyIconAnalysis(
    val scale: Float,
    val propagatedColor: Int?,
)

// LauncherActivityInfo icon/label reads eventually enter Android's process-global
// ResourcesManager. Parallel reads can hold that lock behind other workers and
// indirectly block main-thread resource/input work, even though these calls are
// dispatched off main. Keep resource acquisition serial; bitmap processing below
// remains parallel on iconProcessingDispatcher.
private val packageManagerDispatcher = Dispatchers.IO.limitedParallelism(1)
// Cache hits still stat APKs and may read labels from SQLite. Don't queue those
// lookups behind CPU work or occupy CPU permits during blocking file reads.
private val iconLookupDispatcher = Dispatchers.IO.limitedParallelism(2)
private val iconProcessingDispatcher = Dispatchers.Default.limitedParallelism(2)
// Cap complete icon jobs as well as CPU dispatcher parallelism. Resource reads
// switch to the serialized package-manager IO dispatcher above.
private val iconLoadSemaphore = Semaphore(2)
suspend fun getAppInfo(
    context: Context,
    info: LauncherActivityInfo,
    showThemedIcons: Boolean,
    themedColors: WallpaperThemeColors,
    isLightHour: Boolean,
    iconPackPackage: String?
): AppInfo? = withContext(iconProcessingDispatcher) {
    try {
        PerformanceTrace.iconLoaded()
        val packageName = info.componentName.packageName
        val user = info.user
        val cacheKey = AppIconCache.Key.from(info)

        val (loadedDrawable, appLabel) = withContext(packageManagerDispatcher) {
            val customIcon = if (iconPackPackage != null) {
                IconPackManager.getCustomIcon(context, info.componentName, iconPackPackage)
            } else null
            // A zero density forces the PackageItemInfo.loadIcon fallback. Samsung
            // Android 11 crashed natively in that path (AssetManager2::FindEntry).
            // Request a non-zero but bounded density to prefer direct resource
            // loading, retain work-profile badging, and avoid decoding an
            // unbounded vendor bitmap for a launcher-sized icon.
            val densityDpi = requestedLauncherIconDensity(
                context.resources.displayMetrics.densityDpi
            )
            val drawable = customIcon ?: AppIconCache.getOrLoad(cacheKey, context.resources) {
                info.getBadgedIcon(densityDpi)
            }
            drawable to info.label.toString().trim()
        }

        // 3. Create a mutable copy for processing to ensure thread safety
        // and prevent modifying the cached instance.
        val iconDrawable = loadedDrawable.constantState?.newDrawable()?.mutate()
            ?: loadedDrawable // Fallback if constantState is null

        var backgroundDrawable: Drawable?
        var foregroundDrawable: Drawable?

        val foregroundColor = getThemedIconColor(themedColors, isLightHour)

        val isAdaptive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && iconDrawable is AdaptiveIconDrawable
        var scale = if (isAdaptive) 1.5f else 0.8f

        // 4. Heavy Image Processing (CPU bound, but fine inside IO context)
        if (isAdaptive) {
            if (showThemedIcons) {
                val backgroundColor = getThemedBackgroundColor(themedColors, isLightHour)
                backgroundDrawable = backgroundColor.toDrawable()

                foregroundDrawable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // Try monochrome first for Android 13+
                    iconDrawable.monochrome?.mutate()?.apply {
                        setTint(foregroundColor)
                    } ?: iconDrawable.foreground?.mutate()?.apply {
                        colorFilter = PorterDuffColorFilter(foregroundColor, PorterDuff.Mode.SRC_IN)
                    }
                } else {
                        ThemedIconProcessor.applyThemedColor(
                            iconDrawable.foreground,
                            foregroundColor,
                            backgroundColor,
                            isLightHour
                        )
                }
            } else {
                // Original adaptive icon
                backgroundDrawable = iconDrawable.background
                foregroundDrawable = iconDrawable.foreground
            }
        } else {
            val backgroundColor = if (showThemedIcons) {
                getThemedBackgroundColor(themedColors, isLightHour)
            } else {
                getBackgroundColor(isLightHour).toArgb()
            }
            backgroundDrawable = backgroundColor.toDrawable()

            foregroundDrawable = if (showThemedIcons && iconDrawable != null) {
                    ThemedIconProcessor.applyThemedColor(
                        iconDrawable,
                        foregroundColor,
                        backgroundColor,
                        isLightHour
                    )
            } else {
                iconDrawable
            }
        }

        AppInfo(
            background = backgroundDrawable,
            foreground = foregroundDrawable,
            scale = scale,
            label = appLabel,
            packageName = packageName,
            icon = loadedDrawable,
            componentName = info.componentName,
            user = user
        )
    } catch (e: CancellationException) {
        throw e
    } catch (error: OutOfMemoryError) {
        // A malformed third-party icon requested an 81 MB allocation in
        // production. Drop cached icon state and omit only that app entry.
        AppIconCache.clearCache()
        Log.e(
            "getAppInfo",
            "Icon allocation failed for ${info.componentName.packageName}",
            error,
        )
        null
    } catch (e: Exception) {
        // Log generic error to avoid spamming logs with specific package failures
        Log.e("getAppInfo", "Failed to load ${info.componentName.packageName}: ${e.message}")
        null
    }
}


fun generateFolderForeground(
    context: Context,
    title: String,
    appIcons: List<AppInfo>,
    foregroundColor: Int,
    shape: Shape
): Drawable {
    val size = 128
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val mainCanvas = Canvas(bitmap)

    if (appIcons.isEmpty()) {
        val displayText = title.take(2).lowercase().replaceFirstChar { it.uppercase() }

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = foregroundColor
            textSize = 72f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }

        val xPos = mainCanvas.width / 2f
        val yPos = (mainCanvas.height / 2f) - ((paint.descent() + paint.ascent()) / 2f)
        mainCanvas.drawText(displayText, xPos, yPos, paint)

    } else {
        val padding = 8
        val iconsToDraw = appIcons.take(8)

        val rowCounts = when (iconsToDraw.size) {
            1 -> listOf(1)
            2 -> listOf(2)
            3 -> listOf(2, 1)
            4 -> listOf(2, 2)
            5 -> listOf(3, 2)
            else -> {
                val list = mutableListOf<Int>()
                var remaining = iconsToDraw.size
                while (remaining > 0) {
                    val count = minOf(3, remaining)
                    list.add(count)
                    remaining -= count
                }
                list
            }
        }

        val totalRows = rowCounts.size
        val maxCols = rowCounts.maxOrNull() ?: 1

        val maxIconWidth = (size - (padding * (maxCols + 1))) / maxCols
        val maxIconHeight = (size - (padding * (totalRows + 1))) / totalRows
        val iconSize = minOf(maxIconWidth, maxIconHeight)

        val totalHeight = (totalRows * iconSize) + ((totalRows - 1) * padding)
        val startY = (size - totalHeight) / 2

        // 1. Create the clip path based on the calculated mini-icon size
        val density = Density(context.resources.displayMetrics.density)
        val outline = shape.createOutline(
            Size(iconSize.toFloat(), iconSize.toFloat()),
            layoutDirection = LayoutDirection.Ltr,
            density = density
        )

        val clipPath = when (outline) {
            is Outline.Rounded -> android.graphics.Path().apply {
                addRoundRect(
                    outline.roundRect.left, outline.roundRect.top,
                    outline.roundRect.right, outline.roundRect.bottom,
                    outline.roundRect.topLeftCornerRadius.x, outline.roundRect.topLeftCornerRadius.y,
                    android.graphics.Path.Direction.CW
                )
            }
            is Outline.Rectangle -> android.graphics.Path().apply {
                addRect(outline.rect.left, outline.rect.top, outline.rect.right, outline.rect.bottom, android.graphics.Path.Direction.CW)
            }
            is Outline.Generic -> outline.path.asAndroidPath()
        }

        // 2. Prepare a reusable buffer to render each individual shaped mini-icon
        val miniBitmap = Bitmap.createBitmap(iconSize, iconSize, Bitmap.Config.ARGB_8888)
        val miniCanvas = Canvas(miniBitmap)

        var iconIndex = 0
        for ((rowIndex, countInRow) in rowCounts.withIndex()) {
            val totalWidth = (countInRow * iconSize) + ((countInRow - 1) * padding)
            val startX = (size - totalWidth) / 2
            val currentY = startY + (rowIndex * (iconSize + padding))

            for (colIndex in 0 until countInRow) {
                val currentX = startX + (colIndex * (iconSize + padding))
                val app = iconsToDraw[iconIndex]

                // Clear the reusable buffer for the next icon
                miniBitmap.eraseColor(android.graphics.Color.TRANSPARENT)

                miniCanvas.save()
                miniCanvas.clipPath(clipPath) // Apply shape clip

                // Draw background layer inside the shape
                app.background?.let { bg ->
                    bg.mutate()
                    bg.setBounds(0, 0, iconSize, iconSize)
                    bg.draw(miniCanvas)
                }

                // Draw foreground layer inside the shape
                val fg = app.foreground ?: app.icon
                val scaledSize = (iconSize * app.scale).toInt()
                val offset = (iconSize - scaledSize) / 2

                fg?.mutate()
                fg?.setBounds(offset, offset, offset + scaledSize, offset + scaledSize)
                fg?.draw(miniCanvas)

                miniCanvas.restore()

                // Stamp the fully rendered, shaped mini-icon onto the main folder canvas
                mainCanvas.drawBitmap(miniBitmap, currentX.toFloat(), currentY.toFloat(), null)

                iconIndex++
            }
        }

        // Clean up the buffer to immediately free memory
        miniBitmap.recycle()
    }

    return LauncherIconBitmap(context.resources, bitmap)
}

/**
 * Legacy helper: Tries to find an app by string package name.
 * Defaults to the CURRENT user only.
 */
suspend fun mapPackageNameToAppInfo(
    context: Context,
    packageName: String?
): AppInfo? {
    if (packageName.isNullOrEmpty()) return null

    val autoWallpapers = PreferenceManager.getAutoWallpapers(context)
    val monochrome = PreferenceManager.getMonochrome(context)
    val showThemedIcons = PreferenceManager.getThemedIcons(context) && (autoWallpapers || monochrome)
    val themedColors = PreferenceManager.getThemedColors(context)
    val isLightHour = PreferenceManager.isLightHour(context)
    val iconPackPackage = PreferenceManager.getIconPack(context)

    return try {
        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
        val activityInfo = launcherApps.getActivityList(packageName, android.os.Process.myUserHandle())
            .firstOrNull { it.componentName.packageName == packageName }

        if (activityInfo != null) {
            getAppInfo(
                context,
                activityInfo,
                showThemedIcons,
                themedColors,
                isLightHour,
                iconPackPackage
            )
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }
}
class AppInfoViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(AppInfoUiState())
    val uiState: StateFlow<AppInfoUiState> = _uiState.asStateFlow()
    val launcherAppsState: StateFlow<LauncherAppsUiState> = uiState
        .map { state ->
            LauncherAppsUiState(
                state.quickApps,
                state.primaryApps,
                state.restApps,
                state.folderApps,
            )
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LauncherAppsUiState())

    // System Services for modern launcher tracking
    // First use is callback registration on packageManagerDispatcher or the IO
    // inventory refresh. Service lookup can itself perform a blocking Binder call;
    // do not do it in the ViewModel constructor on Main.
    private val launcherApps by lazy {
        application.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
    }
    private val userManager by lazy {
        application.getSystemService(Context.USER_SERVICE) as UserManager
    }
    private val refreshRequests = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val refreshGeneration = AtomicLong(0L)
    private val inventoryRefreshTracker = InventoryRefreshTracker()
    @Volatile
    private var activityInventory: Map<String, LauncherActivityInfo> = emptyMap()
    private var settingsLoadJob: Job? = null

    init {
        viewModelScope.launch {
            StartupCoordinator.awaitReady()
            observeRefreshRequests()
        }
        viewModelScope.launch {
            StartupCoordinator.awaitReady()
            application.dataStore.data
                .map { it[PreferenceKeys.ICON_PACK_LOAD] ?: 0L }
                .distinctUntilChanged()
                .collect {
                    loadIconPack()
                }
        }
        settingsLoadJob = viewModelScope.launch {
            StartupCoordinator.awaitReady()
            loadSettingsSnapshot()
        }
    }

    fun loadSettings() {
        if (settingsLoadJob?.isActive == true) return
        settingsLoadJob = viewModelScope.launch {
            StartupCoordinator.awaitReady()
            loadSettingsSnapshot()
        }
    }

    private suspend fun loadSettingsSnapshot() = withContext(Dispatchers.IO) {
        val context:Context = getApplication()
        val iconSize = PreferenceManager.getIconSize(context)
        val shape = PreferenceManager.getIconShape(context)
        val autoWallpapers = PreferenceManager.getAutoWallpapers(context)
        val monochrome = PreferenceManager.getMonochrome(context)
        val showThemedIcons = PreferenceManager.getThemedIcons(context) && (autoWallpapers || monochrome)
        val themedColors = PreferenceManager.getThemedColors(context)
        val isLightHour = PreferenceManager.isLightHour(context)
        _uiState.update {
            it.copy(settings = mapOf(
                "iconSize" to iconSize,
                "shape" to shape,
                "showThemedIcons" to showThemedIcons,
                "themedColors" to themedColors,
                "isLightHour" to isLightHour
            ))
        }
    }
    private suspend fun loadIconPack(){
        val iconPackPackage = PreferenceManager.getIconPack(getApplication())
        if(iconPackPackage != null) {
            IconPackManager.loadIconPack(getApplication(), iconPackPackage)
        } else {
            IconPackManager.unloadIconPack(getApplication())
        }
    }
    private fun packageChanges() = callbackFlow {
                fun requestInventoryRefresh(packageNames: Collection<String>, user: UserHandle?) {
                    if (user != null) {
                        packageNames.forEach { packageName ->
                            AppIconCache.removePackage(packageName, user.hashCode())
                        }
                    }
                    inventoryRefreshTracker.requestReload()
                    trySend(packageNames.toSet() to user?.hashCode())
                }
                val callback = object : LauncherApps.Callback() {
                    override fun onPackageAdded(packageName: String, user: UserHandle) { requestInventoryRefresh(listOf(packageName), user) }
                    override fun onPackageRemoved(packageName: String, user: UserHandle) { requestInventoryRefresh(listOf(packageName), user) }
                    override fun onPackageChanged(packageName: String, user: UserHandle) { requestInventoryRefresh(listOf(packageName), user) }
                    override fun onPackagesAvailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) { requestInventoryRefresh(packageNames?.asList().orEmpty(), user) }
                    override fun onPackagesUnavailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) { requestInventoryRefresh(packageNames?.asList().orEmpty(), user) }
                }

                // Keep callbacks on Main, but perform the synchronous
                // addOnAppsChangedListener Binder transaction off Main.
                launcherApps.registerCallback(callback, Handler(Looper.getMainLooper()))

                awaitClose {
                    // Unregister is safe to call here
                    launcherApps.unregisterCallback(callback)
                }
    }.buffer(Channel.UNLIMITED).map { (packages, profile) ->
        if (PreferenceManager.getIconPack(getApplication()) in packages) {
            IconPackManager.invalidate()
            RenderedIconCache.invalidatePack(getApplication())
        } else {
            RenderedIconCache.remove(getApplication(), packages, profile)
        }
    }.flowOn(packageManagerDispatcher)

    fun reloadList() {
        refreshRequests.tryEmit(Unit)
    }

    private suspend fun observeRefreshRequests() {
        merge(packageChanges(), refreshRequests, RenderedIconCache.requests.map { Unit },
            LauncherPlacementStore.changes.map { Unit })
            .collectLatest {
                val generation = refreshGeneration.incrementAndGet()
                // Cancel the old generation immediately, then coalesce callback
                // bursts before doing PackageManager, Room, and icon work.
                delay(APP_REFRESH_DEBOUNCE_MS)
                val inventoryRequest =
                    inventoryRefreshTracker.snapshot(activityInventory.isNotEmpty())
                val traceCookie = PerformanceTrace.appRefreshStarted()
                val traceName = "appRefresh:$generation"
                PerformanceTrace.beginAsync(traceName, traceCookie)
                try {
                    val epoch = RenderedIconCache.requests.value
                    val ok = RenderedIconCache.batchUsage(getApplication()) {
                        refreshAppLists(generation, inventoryRequest)
                    }
                    RenderedIconCache.finished(epoch, ok)
                } finally {
                    PerformanceTrace.endAsync(traceName, traceCookie)
                    PerformanceTrace.appRefreshFinished()
                }
            }
    }

    private fun isCurrentGeneration(generation: Long): Boolean {
        return refreshGeneration.get() == generation
    }

    private inline fun publishIfCurrent(generation: Long, update: (AppInfoUiState) -> AppInfoUiState) {
        if (isCurrentGeneration(generation)) {
            _uiState.update(update)
        }
    }

    /** Snapshot one appearance for a placement change or inventory generation, on a worker. */
    private class DisplayStyle(context: Context) {
        val themed = PreferenceManager.getThemedIcons(context) &&
            (PreferenceManager.getAutoWallpapers(context) || PreferenceManager.getMonochrome(context))
        val colors = PreferenceManager.getThemedColors(context)
        val light = PreferenceManager.isLightHour(context)
        val appearance = IconAppearance(context, PreferenceManager.getIconPack(context), themed, colors, light)
        private val dp = PreferenceManager.getIconSize(context)
        private val density = context.resources.displayMetrics.density
        private val circular = PreferenceManager.getAppDrawerLayout(context) == "circular"

        fun edge(primary: Boolean) = launcherBitmapEdge(dp + if (primary && circular) 30 else 0, density)
    }

    private suspend fun refreshAppLists(
        generation: Long,
        inventoryRequest: InventoryRefreshRequest
    ) = withContext(Dispatchers.IO) {
        try {
            Log.i("LoadAppLists", "Loading started")
            val reloadInventory = inventoryRequest.shouldReload

            // --- Stage 1: Fetch All Launchable Activities (Personal + Work) ---
            val allActivitiesMap = if (reloadInventory) {
                val freshInventory = mutableMapOf<String, LauncherActivityInfo>()
                val profiles = userManager.userProfiles
                for (user in profiles) {
                    val activities = launcherApps.getActivityList(null, user)
                    for (info in activities) {
                        val pkg = info.componentName.packageName
                        if (!freshInventory.containsKey(pkg)) {
                            freshInventory[pkg] = info
                        }
                        // TODO: key by component + user to preserve multiple activities/profiles.
                    }
                }
                freshInventory.toMap().also { activityInventory = it }
            } else {
                activityInventory
            }

            val allCurrentPackageNames = allActivitiesMap.keys.toSet()
            val context: Application = getApplication()

            // --- Stage 2: List Management (Quick/Primary/Rest) ---
            if (reloadInventory) LauncherPlacementStore.refresh(context, allCurrentPackageNames)
            val savedQuickPackageNames = AppInfoManager.getAppPackageNames(context, AppInfoManager.QUICK_APPS_LIST_NAME)
            val savedPrimaryPackageNames = AppInfoManager.getAppPackageNames(context, AppInfoManager.PRIMARY_APPS_LIST_NAME)
            val finalQuickPackageNames: List<String>
            val finalPrimaryPackageNames: List<String>

            if (!reloadInventory || allCurrentPackageNames.isEmpty()) {
                // An empty device scan cannot establish defaults or prove packages were removed.
                // Theme-only refreshes also reuse the saved layout without writing it.
                finalQuickPackageNames = savedQuickPackageNames.orEmpty()
                finalPrimaryPackageNames = savedPrimaryPackageNames.orEmpty()
            } else {
                val savedInventory = AppInfoManager.getAppPackageNames(
                    context,
                    AppInfoManager.ALL_APPS_LIST_NAME
                )
                val savedAllPackageNames = savedInventory.orEmpty().toSet()
                val hasBaseline = savedAllPackageNames.isNotEmpty()
                val rebuildingSavedLayout = !hasBaseline && (savedQuickPackageNames != null ||
                    savedPrimaryPackageNames != null ||
                    AppInfoManager.getAppPackageNames(context, AppInfoManager.REST_APPS_LIST_NAME) != null)

                if (rebuildingSavedLayout) {
                    // These rows carry user intent, including an intentional empty list.
                    // Rebuild only the device inventory. Other installed apps appear in Rest.
                    finalQuickPackageNames = savedQuickPackageNames.orEmpty()
                    finalPrimaryPackageNames = savedPrimaryPackageNames.orEmpty()
                } else if (!hasBaseline) {
                    PreferenceManager.onFirstOpen(context)
                    val allStandardApps = filterStandardApps(allCurrentPackageNames).toList()
                    var eightStandardApps = allStandardApps.take(8)

                    if (eightStandardApps.size < 8) {
                        val remainingSpace = 8 - eightStandardApps.size
                        val remainingPackageNames =
                            allCurrentPackageNames.filter { it !in eightStandardApps }
                        eightStandardApps =
                            eightStandardApps + remainingPackageNames.take(remainingSpace)
                    }
                    finalQuickPackageNames = eightStandardApps
                    finalPrimaryPackageNames =
                        allCurrentPackageNames.filter { it !in finalQuickPackageNames }
                } else {
                    val addedPackages = allCurrentPackageNames - savedAllPackageNames
                    val removedPackages = savedAllPackageNames - allCurrentPackageNames

                    val iconPackApp = PreferenceManager.getIconPack(context)
                    if (iconPackApp != null && removedPackages.contains(iconPackApp)) {
                        IconPackManager.unloadIconPack(context)
                    }

                    var currentQuickPackages =
                        savedQuickPackageNames.orEmpty().filter { it !in removedPackages }
                    var currentPrimaryPackages =
                        savedPrimaryPackageNames.orEmpty().filter { it !in removedPackages }

                    if (addedPackages.isNotEmpty()) {
                        val quickAppsCapacity = 8
                        val quickAppsSpace = quickAppsCapacity - currentQuickPackages.size
                        if (quickAppsSpace > 0) {
                            currentQuickPackages =
                                currentQuickPackages + addedPackages.take(quickAppsSpace)
                        }
                        currentPrimaryPackages =
                            currentPrimaryPackages + addedPackages.drop(quickAppsSpace)
                    }
                    finalQuickPackageNames = currentQuickPackages
                    finalPrimaryPackageNames = currentPrimaryPackages
                }

                // Placement is ordered. The all-apps row tracks membership across scans.
                val changedLists = buildMap<String, Collection<String>> {
                    val quickOrder = finalQuickPackageNames.distinct()
                    if (quickOrder != savedQuickPackageNames) put(AppInfoManager.QUICK_APPS_LIST_NAME, quickOrder)
                    val primaryOrder = finalPrimaryPackageNames.distinct()
                    if (primaryOrder != savedPrimaryPackageNames) put(AppInfoManager.PRIMARY_APPS_LIST_NAME, primaryOrder)
                    if (savedInventory?.size != allCurrentPackageNames.size || savedAllPackageNames != allCurrentPackageNames) {
                        put(AppInfoManager.ALL_APPS_LIST_NAME, allCurrentPackageNames)
                    }
                }
                if (changedLists.isNotEmpty()) AppInfoManager.saveAppPackageLists(context, changedLists)
                if (BuildConfig.COMFER_LAYOUT_SYNC && !hasBaseline && allCurrentPackageNames.isNotEmpty())
                    (context.applicationContext as? ComferApp)?.requestPlacementSync()
                inventoryRefreshTracker.markCompleted(inventoryRequest.version)
            }

            // --- Stage 3: Load App Info / Icons Concurrently ---
            PerformanceTrace.counter("launcherActivities", allActivitiesMap.size)
            PerformanceTrace.resetIconLoads()
            val style = DisplayStyle(context)
            val showThemedIcons = style.themed
            val themedColors = style.colors
            val isLightHour = style.light
            val iconPackPackage = style.appearance.pack
            val shape = PreferenceManager.getIconShape(context)

            if (reloadInventory) RenderedIconCache.reconcile(context, allActivitiesMap.values)
            if (iconPackPackage != null) IconPackManager.loadIconPack(context, iconPackPackage)
            val userSerials = allActivitiesMap.values.map { it.user }.distinct().associateWith {
                userManager.getSerialNumberForUser(it)
            }
            val primaryPackages = finalPrimaryPackageNames.toHashSet()
            val savedFolders = AppInfoManager.getFolders(context)
            // One deferred model per real package for this generation. Folder
            // previews and list membership share the same result, so an app icon
            // is never loaded/analysed twice during one refresh.
            val appInfoJobs = mutableMapOf<String, Deferred<AppInfo?>>()

            fun appInfoJob(packageName: String): Deferred<AppInfo?> {
                synchronized(appInfoJobs) {
                    appInfoJobs[packageName]?.let { return it }
                    return async(iconLookupDispatcher) {
                        iconLoadSemaphore.withPermit {
                            allActivitiesMap[packageName]?.let { activityInfo ->
                                val edge = style.edge(packageName in primaryPackages)
                                loadRenderedApp(context, activityInfo, style.appearance, userSerials.getValue(activityInfo.user),
                                    edge, showThemedIcons, themedColors, isLightHour)
                            }
                        }
                    }.also { appInfoJobs[packageName] = it }
                }
            }

            val resolvedFolders = java.util.concurrent.ConcurrentHashMap<String, List<AppInfo>>()
            suspend fun resolveMembers(folder: FolderData): List<AppInfo> =
                folder.packages.distinct().map { appInfoJob(it) }.awaitAll().filterNotNull()

            suspend fun folderAppInfo(folderData: FolderData): AppInfo {
                val childApps = resolveMembers(folderData)
                resolvedFolders[folderData.id] = childApps

                return iconLoadSemaphore.withPermit {
                    createFolderAppInfoFromApps(
                        context,
                        folderData,
                        childApps,
                        showThemedIcons,
                        themedColors,
                        isLightHour,
                        shape
                    )
                }
            }

            suspend fun mapPackagesToAppInfo(
                packageNames: List<String>
            ): List<AppInfo> = withContext(iconLookupDispatcher) {
                packageNames.distinct().map { packageName ->
                    async {
                        if (packageName.startsWith("folder_")) {
                            savedFolders[packageName]?.let { folderAppInfo(it) }
                        } else {
                            appInfoJob(packageName).await()
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
                val user = android.os.Process.myUserHandle()
                withContext(packageManagerDispatcher) {
                    if (reloadInventory) AppIconCache.reconcilePackages(context.packageManager, user.hashCode())
                    val quickKeys = finalQuickPackageNames.take(MAX_QUICK_APPS).mapNotNull { name ->
                        allActivitiesMap[name]?.takeIf { it.user == user }?.let(AppIconCache.Key::from)
                    }
                    AppIconCache.preferQuick(quickKeys)
                }
            }

            // 1. Quick Apps - Update Immediately
            val quickApps = mapPackagesToAppInfo(finalQuickPackageNames.toSet().toList())

            publishIfCurrent(generation) {
                it.copy(quickApps = quickApps, folderApps = it.folderApps + resolvedFolders, folders = savedFolders)
            }

            // 2. Primary Apps
            if (iconPackPackage == null) {
                val resident = AppIconCache.drawerPackagesInCache()
                if (resident.isNotEmpty()) {
                    // Resolve cache hits before a scan of the misses can evict them.
                    // Folder members share these same jobs. Publication below keeps saved order.
                    val cachedMembers = finalPrimaryPackageNames.flatMap { name ->
                        savedFolders[name]?.packages ?: listOf(name)
                    }.filter { it in resident }.distinct()
                    cachedMembers.map(::appInfoJob).awaitAll()
                }
            }
            val primaryApps = mapPackagesToAppInfo(finalPrimaryPackageNames.toSet().toList())

            publishIfCurrent(generation) {
                it.copy(primaryApps = primaryApps, folderApps = it.folderApps + resolvedFolders)
            }

            // 3. Rest Apps
            val quickAndPrimaryPackages = finalQuickPackageNames.toSet() + finalPrimaryPackageNames.toSet()
            val restPackages = allCurrentPackageNames - quickAndPrimaryPackages
            // Ghost membership is inferred. The optional saved row supplies only manual order.
            val ghostOrder = AppInfoManager.getAppPackageNames(context, AppInfoManager.REST_APPS_LIST_NAME).orEmpty()
            val restApps = mapPackagesToAppInfo((ghostOrder.filter { it in restPackages } + restPackages).distinct())

            for ((id, folder) in savedFolders) {
                if (!resolvedFolders.containsKey(id)) resolvedFolders[id] = resolveMembers(folder)
            }
            publishIfCurrent(generation) {
                it.copy(restApps = restApps, folderApps = resolvedFolders.toMap(), folders = savedFolders)
            }

            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("AppInfoViewModel", e.toString())
            false
        }
    }

    private suspend fun loadRenderedApp(
        context: Context, info: LauncherActivityInfo, appearance: IconAppearance, serial: Long,
        edge: Int, themed: Boolean, colors: WallpaperThemeColors, light: Boolean,
    ): AppInfo? {
        var source: AppInfo? = null
        return try {
            val revision = RenderedIconCache.revision
            val key = appearance.key(info, serial, edge)
            val build: suspend () -> Bitmap? = {
                source = createAppInfo(context, info, themed, colors, light, appearance.pack)
                source?.renderIcon(edge)
            }
            val bitmap = if (appearance.pack == null || IconPackManager.isLoaded(appearance.pack)) {
                RenderedIconCache.obtain(context, key, edge, build)
            } else build()
            if (bitmap == null) {
                RenderedIconCache.reportFailure()
                return source
            }
            val label = RenderedIconCache.resolveLabel(context, key, appearance.labelScope(info), revision, source?.label) {
                withContext(packageManagerDispatcher) { info.label.toString().trim() }
            }
            val art = LauncherIconBitmap(context.resources, bitmap)
            AppInfo(null, art, label, 1f, info.componentName.packageName, art, info.componentName, info.user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            RenderedIconCache.reportFailure()
            RenderedIconCache.releaseMemory()
            AppIconCache.clearCache()
            source
        } catch (e: RuntimeException) {
            RenderedIconCache.reportFailure()
            // A broken package or drawable must not suppress the other launcher activities.
            source ?: createAppInfo(context, info, themed, colors, light, appearance.pack)
        }
    }

    suspend fun createAppInfo(
        context: Context,
        info: LauncherActivityInfo,
        showThemedIcons: Boolean,
        themedColors: WallpaperThemeColors,
        isLightHour: Boolean,
        iconPackPackage: String?
    ): AppInfo? {
        return getAppInfo(
            context,
            info,
            showThemedIcons,
            themedColors,
            isLightHour,
            iconPackPackage
        )
    }

    suspend fun createFolderAppInfo(
        context: Context,
        folderData: FolderData,
        activities: List<LauncherActivityInfo>,
        showThemedIcons: Boolean,
        themedColors: WallpaperThemeColors,
        isLightHour: Boolean,
        iconPackPackage: String?,
        shape: Shape
    ): AppInfo? {
        val appInfos = activities.mapNotNull { info ->
            getAppInfo(
                context,
                info,
                showThemedIcons,
                themedColors,
                isLightHour,
                iconPackPackage
            )
        }
        return createFolderAppInfoFromApps(
            context,
            folderData,
            appInfos,
            showThemedIcons,
            themedColors,
            isLightHour,
            shape
        )
    }

    private suspend fun createFolderAppInfoFromApps(
        context: Context,
        folderData: FolderData,
        appInfos: List<AppInfo>,
        showThemedIcons: Boolean,
        themedColors: WallpaperThemeColors,
        isLightHour: Boolean,
        shape: Shape
    ): AppInfo {
        val foregroundColorInt = if (showThemedIcons) {
            getThemedIconColor(themedColors, isLightHour)
        } else {
            getForegroundColor(isLightHour).toArgb()
        }
        val foreground = withContext(iconProcessingDispatcher) {
            generateFolderForeground(
                context,
                folderData.title,
                appInfos,
                foregroundColorInt,
                shape
            )
        }
        val backgroundColorInt = if (showThemedIcons) {
            getThemedBackgroundColor(themedColors, isLightHour)
        } else {
            getBackgroundColor(isLightHour).toArgb()
        }
        val background = backgroundColorInt.toDrawable()

        return AppInfo(
            background,
            foreground,
            folderData.title,
            1.0f,
            folderData.id,
            foreground,
            null,
            null,
        )
    }

    private val placementMutex = Mutex()

    private fun appList(state: AppInfoUiState, listName: String): List<AppInfo>? = when (listName) {
        AppInfoManager.QUICK_APPS_LIST_NAME -> state.quickApps
        AppInfoManager.PRIMARY_APPS_LIST_NAME -> state.primaryApps
        AppInfoManager.REST_APPS_LIST_NAME -> state.restApps
        else -> null
    }

    fun moveAppInList(listName: String, fromIndex: Int, toIndex: Int) {
        val apps = appList(_uiState.value, listName) ?: return
        val from = apps.getOrNull(fromIndex)?.packageName ?: return
        val to = apps.getOrNull(toIndex)?.packageName ?: return
        moveAppInList(listName, from, to)
    }

    fun moveAppInList(listName: String, fromKey: String, toKey: String) {
        if (PreferenceManager.getAlphabeticalOrder(getApplication())) return
        val apps = appList(_uiState.value, listName) ?: return
        val reordered = moveListItemByKey(apps, fromKey, toKey) { it.packageName }
        if (reordered === apps) return

        // Reorderable must see the new list before onMove returns, especially
        // when it preserves the scroll anchor while moving the first item.
        _uiState.update { state ->
            when (listName) {
                AppInfoManager.QUICK_APPS_LIST_NAME -> state.copy(quickApps = reordered)
                AppInfoManager.PRIMARY_APPS_LIST_NAME -> state.copy(primaryApps = reordered)
                else -> state.copy(restApps = reordered)
            }
        }
        val packageNames = reordered.map { it.packageName }
        persistReorder {
            AppInfoManager.saveAppPackageNames(getApplication(), listName, packageNames)
            PreferenceManager.increaseAppListVersion(getApplication())
        }
    }

    fun moveAppsInFolder(folderName: String, fromKey: String, toKey: String) {
        val apps = _uiState.value.folderApps[folderName] ?: return
        val reordered = moveListItemByKey(apps, fromKey, toKey) { it.packageName }
        if (reordered === apps) return
        _uiState.update { state ->
            val folder = state.folders[folderName]
            state.copy(
                folderApps = state.folderApps + (folderName to reordered),
                folders = if (folder == null) state.folders else
                    state.folders + (folderName to folder.copy(
                        packages = moveListItemByKey(folder.packages, fromKey, toKey) { it },
                    )),
            )
        }
        persistReorder {
            val context: Context = getApplication()
            val folder = AppInfoManager.getFolders(context)[folderName] ?: return@persistReorder
            val updated = folder.copy(
                packages = moveListItemByKey(folder.packages, fromKey, toKey) { it },
            )
            AppInfoManager.saveFolders(context, mapOf(folderName to updated))
            val state = _uiState.value
            val location = when {
                state.quickApps.any { it.packageName == folderName } -> AppInfoManager.QUICK_APPS_LIST_NAME
                else -> AppInfoManager.PRIMARY_APPS_LIST_NAME
            }
            updateFolderIcon(context, location, folder.title, folderName, state.folderApps[folderName].orEmpty())
            PreferenceManager.increaseAppListVersion(context)
        }
    }

    private fun persistReorder(save: suspend () -> Unit) {
        // Launch on Main to enter the mutex in gesture order. Only disk work is
        // dispatched to IO; an older save must never overwrite a newer order.
        viewModelScope.launch {
            placementMutex.withLock {
                try {
                    withContext(Dispatchers.IO) { LauncherPlacementStore.record(getApplication()) { save() } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("AppInfoViewModel", "Could not save app order", e)
                    reloadList()
                }
            }
        }
    }

    fun moveAppsToList(fromListName: String, toListName: String, selectedPackageNames: Set<String>) {
        viewModelScope.launch(Dispatchers.IO) {
            performMoveAppsToList(fromListName, toListName, selectedPackageNames)
        }
    }

    suspend fun performMoveAppsToList(fromListName: String, toListName: String, selectedPackageNames: Set<String>): AppMoveResult =
        withContext(Dispatchers.IO) {
            placementMutex.withLock { applyPlacement(fromListName, toListName, selectedPackageNames) }
        }

    private data class FolderEdit(val list: String, val folder: FolderData, val visible: List<AppInfo>)

    // Call with placementMutex held. A folder edit can leave every list position unchanged.
    private suspend fun applyPlacement(
        fromListName: String, toListName: String, selectedPackageNames: Set<String>, edit: FolderEdit? = null,
    ): AppMoveResult {
        if (fromListName == toListName ||
            toListName !in setOf(AppInfoManager.QUICK_APPS_LIST_NAME,
                AppInfoManager.PRIMARY_APPS_LIST_NAME, AppInfoManager.REST_APPS_LIST_NAME)) {
            return AppMoveResult.REJECTED
        }
        if (toListName == AppInfoManager.QUICK_APPS_LIST_NAME &&
            fromListName != AppInfoManager.PRIMARY_APPS_LIST_NAME) {
            return AppMoveResult.REJECTED
        }
        if (selectedPackageNames.isEmpty()) return AppMoveResult.REJECTED

        val currentState = _uiState.value
        val source = appList(currentState, fromListName) ?: return AppMoveResult.REJECTED
        val appsToMove = source.filter { app ->
            app.packageName in selectedPackageNames &&
                (toListName != AppInfoManager.REST_APPS_LIST_NAME || !app.packageName.startsWith("folder_"))
        }.orderedForDisplay(PreferenceManager.getAlphabeticalOrder(getApplication()))
        if (appsToMove.isEmpty() && edit == null) return AppMoveResult.REJECTED

        val appsToMovePackageNames = appsToMove.map { it.packageName }.toSet()

        // Validate the entire transfer before removing anything or writing to Room.
        if (toListName == AppInfoManager.QUICK_APPS_LIST_NAME &&
            currentState.quickApps.size + appsToMove.size > MAX_QUICK_APPS) {
            return AppMoveResult.QUICK_FULL
        }

        val context: Context = getApplication()
        val style = DisplayStyle(context)
        val targetEdge = style.edge(toListName == AppInfoManager.PRIMARY_APPS_LIST_NAME)
        val placedApps = appsToMove.map { app ->
            val activity = activityInventory[app.packageName]
            val artwork = app.foreground as? LauncherIconBitmap
            if (activity == null || artwork?.bitmap?.width == targetEdge) app
            else iconLoadSemaphore.withPermit {
                loadRenderedApp(context, activity, style.appearance, userManager.getSerialNumberForUser(activity.user),
                    targetEdge, style.themed, style.colors, style.light) ?: app
            }
        }
        fun transferredList(listName: String, existing: List<AppInfo>): List<AppInfo> = when (listName) {
            fromListName -> existing.filterNot { it.packageName in appsToMovePackageNames }
            toListName -> placedApps + existing
            else -> existing
        }
        val newQuickApps = transferredList(AppInfoManager.QUICK_APPS_LIST_NAME, currentState.quickApps)
        val newPrimaryApps = transferredList(AppInfoManager.PRIMARY_APPS_LIST_NAME, currentState.primaryApps)
        val newRestApps = transferredList(AppInfoManager.REST_APPS_LIST_NAME, currentState.restApps)
        val changes = listOf(
            AppInfoManager.QUICK_APPS_LIST_NAME to newQuickApps,
            AppInfoManager.PRIMARY_APPS_LIST_NAME to newPrimaryApps,
            AppInfoManager.REST_APPS_LIST_NAME to newRestApps,
        ).filter { (name, _) -> name == fromListName || name == toListName }
            .associate { (name, apps) -> name to apps.map { it.packageName } }
        LauncherPlacementStore.record(context) {
            if (edit != null) AppInfoManager.saveFolders(context, mapOf(edit.folder.id to edit.folder))
            if (appsToMove.isNotEmpty()) AppInfoManager.saveAppPackageLists(context, changes)
        }
        _uiState.update { current ->
            val placed = current.copy(quickApps = newQuickApps, primaryApps = newPrimaryApps, restApps = newRestApps)
            if (edit == null) placed else placed.copy(
                folders = placed.folders + (edit.folder.id to edit.folder),
                folderApps = placed.folderApps + (edit.folder.id to edit.visible),
            )
        }
        if (edit != null) updateFolderIcon(context, edit.list, edit.folder.title, edit.folder.id, edit.visible)
        PreferenceManager.increaseAppListVersion(context)
        return AppMoveResult.MOVED
    }

    fun createNewFolder(title: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val context:Context = getApplication()
            val currentFolders = _uiState.value.folderApps.toMutableMap()
            if (currentFolders.size >= 10) return@launch // Max 10 folders restriction

            val newFolderId = "folder_${System.currentTimeMillis()}" // Ensuring unique Number/ID
            val newFolder = FolderData(id = newFolderId, title = title, packages = emptyList())
            val savedFolders = AppInfoManager.getFolders(context).toMutableMap()
            savedFolders[newFolderId] = newFolder

            val autoWallpapers = PreferenceManager.getAutoWallpapers(context)
            val monochrome = PreferenceManager.getMonochrome(context)
            val showThemedIcons = PreferenceManager.getThemedIcons(context) && (autoWallpapers || monochrome)
            val themedColors = PreferenceManager.getThemedColors(context)
            val isLightHour = PreferenceManager.isLightHour(context)
            val shape = PreferenceManager.getIconShape(context)
            val activities:List<LauncherActivityInfo> = emptyList()
            
            val folderAppInfo = createFolderAppInfo(
                context,
                newFolder,
                activities,
                showThemedIcons,
                themedColors,
                isLightHour,
                null,
                shape)
            val primaryApps = _uiState.value.primaryApps.toMutableList()
            if(folderAppInfo != null){ primaryApps.add(0,folderAppInfo)}
            LauncherPlacementStore.record(context) {
                AppInfoManager.saveFolders(context, mapOf(newFolderId to newFolder))
                AppInfoManager.saveAppPackageNames(context, AppInfoManager.PRIMARY_APPS_LIST_NAME,
                    primaryApps.map { it.packageName })
            }
            currentFolders[newFolderId] = emptyList()
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        primaryApps = primaryApps,
                        folderApps = currentFolders,
                        folders = savedFolders
                    )
                }
            }

        }
    }

    fun renameFolder(listName:String?, folderId: String, title: String) {
        viewModelScope.launch(Dispatchers.IO) { // Changed to IO
            val context = getApplication<Application>()
            val state = _uiState.value
            val updatedFolders = state.folders.toMutableMap()
            val folderData = updatedFolders[folderId] ?: return@launch
            
            // 1. Update data
            updatedFolders[folderId] = folderData.copy(title = title)
            LauncherPlacementStore.record(context) {
                AppInfoManager.saveFolders(context, mapOf(folderId to updatedFolders.getValue(folderId)))
            }
            
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(folders = updatedFolders) }
            }

            if (listName != null) {
                val folderApps = state.folderApps[folderId] ?: emptyList()
                updateFolderIcon(context, listName, title, folderId, folderApps)
            }
        }
    }

    fun deleteFolder(selectedList: String?, folderPackageName: String) {
        // 1. Move to Dispatchers.IO for safe disk operations
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            // Grab a snapshot of the current state
            val currentState = _uiState.value
            val appList = when (selectedList) {
                AppInfoManager.QUICK_APPS_LIST_NAME -> currentState.quickApps
                AppInfoManager.PRIMARY_APPS_LIST_NAME -> currentState.primaryApps
                AppInfoManager.REST_APPS_LIST_NAME -> currentState.restApps
                else -> return@launch
            }

            val currentFolders = currentState.folders.toMutableMap()
            val currentFolderApps = currentState.folderApps.toMutableMap()

            currentFolders.remove(folderPackageName)
            currentFolderApps.remove(folderPackageName)

            val newList = appList.filter { it.packageName != folderPackageName }

            // 2. Perform a single batch update to the UI state
            withContext(Dispatchers.Main){
                _uiState.update { state ->
                    val updatedState = state.copy(
                        folders = currentFolders,
                        folderApps = currentFolderApps
                    )
                    when (selectedList) {
                        AppInfoManager.QUICK_APPS_LIST_NAME -> updatedState.copy(quickApps = newList)
                        AppInfoManager.PRIMARY_APPS_LIST_NAME -> updatedState.copy(primaryApps = newList)
                        AppInfoManager.REST_APPS_LIST_NAME -> updatedState.copy(restApps = newList)
                        else -> updatedState
                    }
                }
            }

            LauncherPlacementStore.record(context) {
                AppInfoManager.saveAppPackageNames(context, selectedList, newList.map { it.packageName })
                AppInfoManager.deleteFolder(context, folderPackageName)
            }
        }
    }

    private fun editPlacement(edit: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) { placementMutex.withLock { edit() } }
    }

    fun moveAppsToFolder(selectedList: String?, folderPackageName: String, selectedPackageNames: Set<String>) {
        editPlacement {
            if (selectedList == null || selectedPackageNames.isEmpty()) return@editPlacement
            val context: Context = getApplication()

            val folder = AppInfoManager.getFolders(context)[folderPackageName] ?: return@editPlacement
            val state = _uiState.value
            val members = state.folderApps[folderPackageName] ?: return@editPlacement
            val source = appList(state, selectedList) ?: return@editPlacement
            val existing = folder.packages.distinct()
            val additions = source.filter {
                it.packageName in selectedPackageNames && it.packageName !in existing && !it.packageName.startsWith("folder_")
            }.take((8 - existing.size).coerceAtLeast(0))
            if (additions.isEmpty()) return@editPlacement

            val addedNames = additions.map { it.packageName }
            val updated = folder.copy(packages = addedNames + existing)
            val visible = additions + members
            applyPlacement(selectedList, AppInfoManager.REST_APPS_LIST_NAME, addedNames.toSet(),
                FolderEdit(selectedList, updated, visible))
        }
    }

    fun moveAppsFromFolder(selectedList: String?, folderPackageName: String, selectedPackageNames: Set<String>) {
        editPlacement {
            if (selectedList == null || selectedPackageNames.isEmpty()) return@editPlacement
            val context: Context = getApplication()
            val folder = AppInfoManager.getFolders(context)[folderPackageName] ?: return@editPlacement
            val members = _uiState.value.folderApps[folderPackageName] ?: return@editPlacement
            val removed = folder.packages.intersect(selectedPackageNames)
            if (removed.isEmpty()) return@editPlacement

            val updated = folder.copy(packages = folder.packages.filterNot { it in removed })
            val visible = members.filterNot { it.packageName in removed }
            applyPlacement(AppInfoManager.REST_APPS_LIST_NAME, AppInfoManager.PRIMARY_APPS_LIST_NAME, removed,
                FolderEdit(selectedList, updated, visible))
        }
    }

    // Helper function to regenerate the composite icon so the folder reflects its new contents
    private suspend fun updateFolderIcon(context: Context,
                                 selectedList:  String,
                                 folderTitle: String,
                                 folderPackageName: String,
                                 folderApps: List<AppInfo>) {
        val autoWallpapers = PreferenceManager.getAutoWallpapers(context)
        val monochrome = PreferenceManager.getMonochrome(context)
        val showThemedIcons =
            PreferenceManager.getThemedIcons(context) && (autoWallpapers || monochrome)
        val themedColors = PreferenceManager.getThemedColors(context)
        val isLightHour = PreferenceManager.isLightHour(context)
        val shape = PreferenceManager.getIconShape(context)
        val foregroundColorInt = if (showThemedIcons) {
            getThemedIconColor(themedColors, isLightHour)
        } else {
            getForegroundColor(isLightHour).toArgb()
        }
        val folderForeground = withContext(iconProcessingDispatcher) {
            generateFolderForeground(
                context,
                folderTitle,
                folderApps,
                foregroundColorInt,
                shape
            )
        }
        when (selectedList) {
            AppInfoManager.QUICK_APPS_LIST_NAME -> {
                withContext(Dispatchers.Main) {
                    _uiState.update { currentState ->
                        val updatedQuickApps = currentState.quickApps.map { app ->
                            if (app.packageName == folderPackageName) {
                                app.copy(foreground = folderForeground)
                            } else {
                                app
                            }
                        }
                        currentState.copy(quickApps = updatedQuickApps)
                    }
                }
            }
            AppInfoManager.PRIMARY_APPS_LIST_NAME -> {
                withContext(Dispatchers.Main) {
                    _uiState.update { currentState ->
                        val updatedPrimaryApps = currentState.primaryApps.map { app ->
                            if (app.packageName == folderPackageName) {
                                app.copy(foreground = folderForeground)
                            } else {
                                app
                            }
                        }
                        currentState.copy(primaryApps = updatedPrimaryApps)
                    }
                }
            }

            else -> {
                withContext(Dispatchers.Main) {
                    _uiState.update { currentState ->
                        val updatedRestApps = currentState.restApps.map { app ->
                            if (app.packageName == folderPackageName) {
                                app.copy(foreground = folderForeground)
                            } else {
                                app
                            }
                        }
                        currentState.copy(restApps = updatedRestApps)
                    }
                }
            }
        }
    }
}
fun filterStandardApps(allPackageNames: Set<String>): Set<String> {
    val standardAppPackageNames = setOf(
        // Telephony/Dialer
        "com.android.dialer",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.providers.telephony",
        "com.google.android.dialer",
        "com.google.android.apps.messaging",
        "com.samsung.android.dialer",
        "com.samsung.android.contacts",
        "com.samsung.android.app.telephonyui",
        "com.miui.dialer",
        "com.android.contacts", // Xiaomi
        "com.android.mms",      // Xiaomi

        // Camera
        "com.android.camera",
        "com.android.camera2",
        "com.google.android.camera",
        "com.sec.android.app.camera",
        "com.samsung.android.camera.internal",
        "com.miui.camera",

        // Gallery
        "com.android.gallery3d",
        "com.android.gallery",
        "com.google.android.apps.photos",
        "com.sec.android.gallery3d",
        "com.samsung.android.gallery",
        "com.miui.gallery",

        // Generally available / must have
        "com.whatsapp",
        "com.facebook.katana",
        "com.google.android.gm",
        "com.google.android.chrome",
        "com.google.android.apps.maps",
        "com.google.android.youtube",
        "com.google.android.apps.nbu.paisa.user",
        "com.phonepe.app",
        "com.openai.chatgpt",
        "com.instagram.android"
    )

    return allPackageNames.filter { packageName ->
        standardAppPackageNames.contains(packageName)
    }.toSet()
}

fun getThemedIconColor(
                       themeColors: WallpaperThemeColors,
                       isLightHour: Boolean): Int {
    return if(isLightHour){
        themeColors.lightFg
    } else {
        themeColors.darkFg
    }
}

fun getThemedBackgroundColor(
                             themeColors: WallpaperThemeColors,
                             isLightHour: Boolean): Int {
    //return Color.Cyan.toArgb()
    return if(isLightHour){
        themeColors.lightBg
    } else {
        themeColors.darkBg
    }
}

fun getBackgroundColor(isLightHour: Boolean):Color {
    return if (isLightHour) {
        Color.White.copy(alpha = 0.5f)
    } else {
        Color.Black.copy(alpha = 0.5f)
    }
}
fun getForegroundColor(isLightHour: Boolean):Color {
    return if (isLightHour) {
        Color.Black.copy(alpha = 0.5f)
    } else {
        Color.White.copy(alpha = 0.5f)
    }
}

object ThemedIconProcessor {
    fun applyThemedColor(drawable: Drawable,
                         foregroundColor: Int,
                         backgroundColor: Int,
                         isLightHour: Boolean): Drawable {
        return if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && drawable is AdaptiveIconDrawable){
            handleAdaptiveIcon(
                drawable,
                foregroundColor)
        } else {
            val bitmap = drawableToBitmap(drawable)
            try {
                if (hasSignificantTransparency(bitmap)) {
                    drawable.apply {
                        colorFilter = PorterDuffColorFilter(foregroundColor, PorterDuff.Mode.SRC_IN)
                    }
                } else {
                    drawable
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun handleAdaptiveIcon(
        adaptiveIcon: AdaptiveIconDrawable,
        foregroundColor: Int,
    ): Drawable {
        val foreground = adaptiveIcon.foreground ?: return adaptiveIcon
        // Convert to bitmap
        val bitmap = drawableToBitmap(foreground)
        // Check if it has meaningful transparency
        return try {
            if (hasSignificantTransparency(bitmap)) {
                foreground.apply {
                    colorFilter = PorterDuffColorFilter(
                        foregroundColor,
                        PorterDuff.Mode.SRC_IN
                    )
                }
            } else {
                foreground
            }
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Check if bitmap has meaningful transparency
     */
    private fun hasSignificantTransparency(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false

        val width = bitmap.width
        val height = bitmap.height
        val sampleSize = max(1, width / 20) // Sample every 5% of width

        var transparentPixels = 0
        var totalSampled = 0

        for (x in 0 until width step sampleSize) {
            for (y in 0 until height step sampleSize) {
                val pixel = bitmap[x, y]
                val alpha = android.graphics.Color.alpha(pixel)
                if (alpha < 250) transparentPixels++
                totalSampled++
            }
        }

        // Consider significant if > 90% pixels have some transparency
        return (transparentPixels.toFloat() / totalSampled) > 0.9f
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        val width = 64
        val height = 64

        val bitmap = createBitmap(width, height)
        val canvas = Canvas(bitmap)
        val oldBounds = drawable.copyBounds()
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        drawable.bounds = oldBounds

        return bitmap
    }
}

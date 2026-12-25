package com.jeerovan.comfer

import android.app.Application
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Shape
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jeerovan.comfer.utils.CommonUtil.getShapeFromString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.jeerovan.comfer.notifications.openNotificationAccessSettings
import android.content.Context
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationManagerCompat
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.googlefonts.Font
import androidx.compose.ui.text.googlefonts.GoogleFont
import com.jeerovan.comfer.ui.theme.fontProvider
import android.graphics.Bitmap
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

enum class WidgetLayoutOrientation {
    PORTRAIT,
    LANDSCAPE,
}

internal fun widgetPositionPreferenceKey(
    id: String,
    axis: String,
    orientation: WidgetLayoutOrientation,
): String {
    require(axis == "x" || axis == "y") { "Unsupported widget position axis: $axis" }
    val orientationPrefix = if (orientation == WidgetLayoutOrientation.LANDSCAPE) {
        "landscape_"
    } else {
        ""
    }
    return "widget_${orientationPrefix}${id}_$axis"
}

internal const val DEFAULT_TIME_FONT_SIZE = 100
internal const val DEFAULT_DATE_FONT_SIZE = 30
private const val DEFAULT_SHOW_THEMED_TEXT = true
private const val DEFAULT_WIDGET_GLASS_EFFECT = true

data class SettingsUiState(
    val protectionTimeoutSeconds: Int = ProtectionSession.DEFAULT_SECONDS,
    val autoWallpapers: Boolean = DEFAULT_AUTO_WALLPAPERS,
    val wallpaperMotionEnabled: Boolean = true,
    val wallpaperDirectory: String? = null,
    val wallpaperFrequency:String = "Hourly",
    val wallpaperOnLockScreen: Boolean = false,
    val monochrome: Boolean = false,
    val iconSize: Int = 48,
    val iconShapeString: String = "circle",
    val iconShape: Shape = CircleShape,
    val iconPackPackage: String? = null,
    val showThemedIcons: Boolean = false,
    val showThemedText: Boolean = DEFAULT_SHOW_THEMED_TEXT,
    val widgetGlassEffect: Boolean = DEFAULT_WIDGET_GLASS_EFFECT,
    val isLightHour: Boolean = true,
    val appListsVersion: Int = 0,
    val quickAppsLayout: String = "circular",
    val appDrawerLayout: String = "circular",
    val showAppTitles: Boolean = true,
    val drawerHeight:Int = 0,
    val drawerOffset:Int = 0,
    val leftSwipeApp:AppInfo? = null,
    val rightSwipeApp:AppInfo? = null,
    val isLeftSwipeWidgets: Boolean = false,
    val isRightSwipeWidgets: Boolean = false,
    val hasNotificationAccess: Boolean = false,
    val hasCustomWidgets: Boolean = false,
    val widgetIds: List<String> = emptyList(),
    val widgetPositions: Map<String,Offset?> = emptyMap(),
    val landscapeWidgetPositions: Map<String,Offset?> = emptyMap(),
    val widgetResetGeneration: Int = 0,
    val patternApps: Map<String,AppInfo?> = emptyMap(),
    val showAnalog:Boolean = false,
    val clockSize: Int = 150,
    val clockBgColor: Color = Color.Black,
    val clockBgAlpha: Int = 40,
    val clockHourColor: Color = Color.White,
    val clockHourAlpha: Int = 100,
    val clockMinuteColor: Color = Color.White,
    val clockMinuteAlpha: Int = 100,
    val timeFormat: String = "H12",
    val timeFontSize: Int = DEFAULT_TIME_FONT_SIZE,
    val timeHeightScale: Float = 1f,
    val timeFontName: String = "Roboto",
    val timeFontColor: Color = Color.White,
    val timeFontFamily: FontFamily = FontFamily.Default,
    val timeFontWeight: String = "Light",
    val timeFontAlpha: Int = 100,
    val timeLayoutId: Int = 1,
    val timeAngle: Int = 0,
    val timeRadius: Int = 0,
    val timeHasShadow: Boolean = false,
    val timeShadowColor: Color = Color.White,
    val dateFormat: String? = "EEE,MMM d",
    val dateFontSize: Int = DEFAULT_DATE_FONT_SIZE,
    val dateHeightScale: Float = 1f,
    val dateFontName: String = "Roboto",
    val dateFontColor: Color = Color.White,
    val dateFontFamily: FontFamily = FontFamily.Default,
    val dateFontWeight: String = "Normal",
    val dateFontAlpha: Int = 100,
    val dateLayoutId: Int = 1,
    val dateAngle: Int = 0,
    val dateRadius: Int = 0,
    val dateHasShadow: Boolean = false,
    val dateShadowColor: Color = Color.Transparent,
    val showWeatherWidget: Boolean = false,
    val weatherLatitude: Double? = null,
    val weatherLongitude: Double? = null,
    val weatherTemperatureC: Double? = null,
    val weatherUseFahrenheit: Boolean = false,
    val weatherColor: Color = Color.White,
    val weatherAlpha: Int = 100,
    val weatherFontSize: Int = 26,
    val showBatteryIcon: Boolean  = false,
    val batteryColor: Color = Color.White,
    val batteryAlpha: Int = 100,
    val showBatteryPercentage: Boolean = true,
    val batteryFontName: String = "Roboto",
    val batteryFontSize: Int = 20,
    val batteryFontFamily: FontFamily = FontFamily.Default,
    val batteryFontWeight: String = "Normal",
    val showNotificationRow : Boolean = true,
    val notificationColor: Color = Color.White,
    val notificationAlpha: Int = 100,
    val notificationSize: Int = 18,
    val notificationLayoutId: Int = 1,
    val arrangeInAlphabeticalOrder: Boolean = false,
    // Null only while loading. Zero is a valid saved counter during prompt cooldown.
    val shouldAppUpdatePromptUserCounter: Int? = null,
    val themedColors: WallpaperThemeColors? = null,
    val isBatterySaver: Boolean = false,
    val topBarVisible: Boolean = false,
)

data class KeyTextObject(
    val text: String,
    val key: String
)

data class LauncherSettingsUiState(
    val appDrawerLayout: String = "circular",
    val appListsVersion: Int = 0,
    val arrangeInAlphabeticalOrder: Boolean = false,
    val autoWallpapers: Boolean = DEFAULT_AUTO_WALLPAPERS,
    val hasNotificationAccess: Boolean = false,
    val iconPackPackage: String? = null,
    val monochrome: Boolean = false,
    val shouldAppUpdatePromptUserCounter: Int? = null,
    val showThemedIcons: Boolean = false,
    val wallpaperMotionEnabled: Boolean = true,
    val isBatterySaver: Boolean = false,
    val wallpaperDirectory: String? = null,
    val showBuiltInBattery: Boolean = false,
)

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState = _uiState.asStateFlow()
    val launcherSettingsState = uiState
        .map { state ->
            LauncherSettingsUiState(
                state.appDrawerLayout,
                state.appListsVersion,
                state.arrangeInAlphabeticalOrder,
                state.autoWallpapers,
                state.hasNotificationAccess,
                state.iconPackPackage,
                state.monochrome,
                state.shouldAppUpdatePromptUserCounter,
                state.showThemedIcons,
                state.wallpaperMotionEnabled,
                state.isBatterySaver,
                state.wallpaperDirectory,
                showBuiltInBattery = !state.hasCustomWidgets && "battery" in state.widgetIds,
            )
        }
        .distinctUntilChanged()
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            LauncherSettingsUiState(),
        )
    private var settingsLoadJob: Job? = null
    // const
    private val ANALOG_CLOCK = "analog_clock"
    private val CLOCK_BG_COLOR = "clock_bg_color"
    private val CLOCK_BG_ALPHA = "clock_bg_alpha"
    private val CLOCK_SIZE = "clock_size"
    private val CLOCK_HOUR_COLOR = "clock_hour_color"
    private val CLOCK_HOUR_ALPHA = "clock_hour_alpha"
    private val CLOCK_MINUTE_COLOR = "clock_minute_color"
    private val CLOCK_MINUTE_ALPHA = "clock_minute_alpha"
    private val TIME_FORMAT = "time_format"
    private val TIME_FONT_SIZE = "time_font_size"
    private val TIME_FONT_NAME = "time_font_name"
    private val TIME_FONT_COLOR = "time_font_color"
    private val TIME_FONT_ALPHA = "time_font_alpha"
    private val TIME_FONT_WEIGHT = "time_font_weight"
    private val TIME_LAYOUT_ID = "time_layout_id"
    private val TIME_ANGLE = "time_angle"
    private val TIME_RADIUS = "time_radius"
    private val TIME_HAS_SHADOW = "time_has_shadow"
    private val TIME_SHADOW_COLOR = "time_shadow_color"
    private val DATE_FONT_SIZE = "date_font_size"
    private val DATE_FONT_COLOR = "date_font_color"
    private val DATE_FONT_ALPHA = "date_font_alpha"
    private val DATE_FONT_NAME = "date_font_name"
    private val DATE_FONT_WEIGHT = "date_font_weight"
    private val DATE_LAYOUT_ID = "date_layout_id"
    private val DATE_ANGLE = "date_angle"
    private val DATE_RADIUS = "date_radius"
    private val DATE_HAS_SHADOW = "date_has_shadow"
    private val DATE_SHADOW_COLOR = "date_shadow_color"
    private val WEATHER_LATITUDE = "weather_latitude"
    private val WEATHER_LONGITUDE = "weather_longitude"
    private val WEATHER_TEMPERATURE_C = "weather_temperature_c"
    private val WEATHER_USE_FAHRENHEIT = "weather_use_fahrenheit"
    private val WEATHER_COLOR = "weather_color"
    private val WEATHER_ALPHA = "weather_alpha"
    private val WEATHER_FONT_SIZE = "weather_font_size"
    private val SHOW_BATTERY_ICON = "show_battery_icon"
    private val SHOW_BATTERY_PERCENTAGE = "show_battery_percentage"
    private val BATTERY_COLOR = "battery_color"
    private val BATTERY_ALPHA = "battery_alpha"
    private val BATTERY_FONT_SIZE = "battery_size"
    private val BATTERY_FONT_NAME = "battery_font_name"
    private val BATTERY_FONT_WEIGHT = "battery_font_weight"
    private val NOTIFICATION_COLOR = "notification_color"
    private val NOTIFICATION_ALPHA = "notification_alpha"
    private val SHOW_NOTIFICATIONS_ROW = "show_notifications_row"
    private val NOTIFICATION_SIZE = "notification_size"
    private val NOTIFICATION_LAYOUT_ID = "notification_layout_id"
    private val DRAWER_HEIGHT = "drawer_height"
    private val DRAWER_OFFSET = "drawer_offset"
    private val SHOW_APP_TITLES = "show_app_titles"
    private val SHOW_THEMED_TEXT = "show_themed_text"
    private val WIDGET_GLASS_EFFECT = "widget_glass_effect"
    private val FIXED_WIDGET_POSITIONS = "fixed_widget_positions"
    private val CIRCULAR_DRAWER_SCROLL_SPEED = "circular_drawer_scroll_speed"
    val predefinedColors = listOf(
        Color.Red, Color.Green, Color.Blue, Color.Yellow,
        Color.Cyan, Color.Magenta, Color.Black, Color.Gray,
        Color.White, Color(0xFF_FFA500), Color(0xFF_800080), Color(0xFF_008080)
    )
    val widgetIds = listOf("time", "date", "weather", "battery", "notifications")
    val patternIds = listOf("TopLeft","TopRight","BottomRight","BottomLeft","Center")
    fun getWidgetIds(showBatteryIcon:Boolean,
                     showBatteryPercentage:Boolean,
                     isNotificationServiceEnabled:Boolean,
                     showNotificationRow:Boolean,
                     showWeatherWidget:Boolean,

    ): List<String> {
        val widgetIds = mutableListOf("time", "date")
        if (showWeatherWidget) {
            widgetIds.add("weather")
        }
        if(showBatteryIcon || showBatteryPercentage){
            widgetIds.add("battery")
        }
        com.jeerovan.comfer.notifications.NotificationPreferences.initialize(getApplication())
        if (isNotificationServiceEnabled || com.jeerovan.comfer.notifications.NotificationPreferences.state.value.setup){
            widgetIds.add("notifications")
        }
        return widgetIds
    }
    init {
        loadSettings()
        viewModelScope.launch {
            StartupCoordinator.awaitReady()
            application.dataStore.data
                .map { it[PreferenceKeys.WALLPAPER_UPDATE] ?: 0L }
                .distinctUntilChanged()
                .collect { timestamp ->
                    setThemedColors()
                }
        }
    }
    fun setProtectionTimeout(seconds: Int) {
        require(seconds in ProtectionSession.options)
        // Observe expiration before changing the duration, so an old session stays expired.
        ProtectionSession.authorized()
        PreferenceManager.setInt(getApplication(), ProtectionSession.PREFERENCE_KEY, seconds)
        ProtectionSession.authorized()
        _uiState.update { it.copy(protectionTimeoutSeconds = seconds) }
    }

    internal suspend fun refreshRestoredHome() {
        settingsLoadJob?.join()
        loadSettings()
    }

    fun loadSettings() {
        if (settingsLoadJob?.isActive == true) return
        val loadStartedAtMs = android.os.SystemClock.elapsedRealtime()
        Log.i("SettingsViewModel","LoadSettings")
        settingsLoadJob = viewModelScope.launch(Dispatchers.IO) {
            StartupCoordinator.awaitReady()
            // Run any migrations to fix things
            resetWidgetPositions()
            
            val autoWallpapers = PreferenceManager.getAutoWallpapers(getApplication())
            val monochrome = PreferenceManager.getMonochrome(getApplication(), default = false)
            val wallpaperMotion = PreferenceManager.getWallpaperMotion(getApplication())
            val wallpaperOnLockScreen = PreferenceManager.getWallpaperOnLockScreen(getApplication())
            val wallpaperDirectory = PreferenceManager.getWallpaperDirectory(getApplication())
            val wallpaperFrequency = PreferenceManager.getWallpaperFrequency(getApplication())
            val iconSize = PreferenceManager.getIconSize(getApplication())
            val iconShapeString  = PreferenceManager.getIconShapeString(getApplication())
            val iconShape  = PreferenceManager.getIconShape(getApplication())
            val iconPackPackage = PreferenceManager.getIconPack(getApplication())
            val showThemedIcons = PreferenceManager.getThemedIcons(getApplication())
            val showThemedText = PreferenceManager.getBoolean(
                getApplication(), SHOW_THEMED_TEXT, DEFAULT_SHOW_THEMED_TEXT
            )
            val isLightHour = PreferenceManager.isLightHour(getApplication())
            val appListUpdateCounter = PreferenceManager.getAppListVersion(getApplication())
            val quickAppsLayout = PreferenceManager.getQuickAppsLayout(getApplication())
            val appDrawerLayout = PreferenceManager.getAppDrawerLayout(getApplication())
            val showAppTitles = PreferenceManager.getBoolean(
                getApplication(),
                SHOW_APP_TITLES,
                true,
            )
            val drawerHeight = PreferenceManager.getInt(getApplication(),DRAWER_HEIGHT,0)
            val drawerOffset = PreferenceManager.getInt(getApplication(),DRAWER_OFFSET,0)
            val leftSwipeApp = mapPackageNameToAppInfo(
                getApplication(),
                PreferenceManager.getSwipeApp(getApplication(),"left"))
            val rightSwipeApp = mapPackageNameToAppInfo(
                getApplication(),
                PreferenceManager.getSwipeApp(getApplication(),"right"))
            val isLeftSwipeWidgets = PreferenceManager.getWidgetsOnSwipe(getApplication(),"left")
            val isRightSwipeWidgets = PreferenceManager.getWidgetsOnSwipe(getApplication(),"right")
            val isNotificationServiceEnabled = isNotificationServiceEnabled(getApplication())
            val hasCustomWidgets = PreferenceManager.getCustomWidgets(getApplication())
            val widgetPositions = widgetIds.associateWith { id ->
                loadWidgetPosition(id)
            }
            val landscapeWidgetPositions = widgetIds.associateWith { id ->
                loadWidgetPosition(id, WidgetLayoutOrientation.LANDSCAPE)
            }
            val patternApps = patternIds.associateWith {id -> loadPatternApp(id)}
            val showAnalog = PreferenceManager.getBoolean(getApplication(),ANALOG_CLOCK,false)
            val clockSize = PreferenceManager.getInt(getApplication(),CLOCK_SIZE,150)
            val clockBgColor = Color(PreferenceManager.getInt(getApplication(),CLOCK_BG_COLOR,Color.Black.toArgb()))
            val clockBgAlpha = PreferenceManager.getInt(getApplication(),CLOCK_BG_ALPHA,40)
            val clockHourColor = Color(PreferenceManager.getInt(getApplication(),CLOCK_HOUR_COLOR,Color.White.toArgb()))
            val clockMinuteColor = Color(PreferenceManager.getInt(getApplication(),CLOCK_MINUTE_COLOR,Color.White.toArgb()))
            val timeFormat = PreferenceManager.getString(getApplication(),TIME_FORMAT, "H12") ?: "H12"
            val timeFontSize = PreferenceManager.getInt(getApplication(),TIME_FONT_SIZE,DEFAULT_TIME_FONT_SIZE)
            val timeFontColor = Color(PreferenceManager.getInt(getApplication(),TIME_FONT_COLOR,Color.White.toArgb()))
            val timeFontAlpha = PreferenceManager.getInt(getApplication(),TIME_FONT_ALPHA,100)
            val timeFontName =
                PreferenceManager.getString(getApplication(),TIME_FONT_NAME,"Iter") ?: "Iter"
            val timeFontFamily = try {
                FontFamily(
                    Font(
                        googleFont = GoogleFont(timeFontName),
                        fontProvider = fontProvider
                    )
                )
            } catch (_: Exception) {
                FontFamily.Default
            }
            val timeFontWeight = PreferenceManager.getString(getApplication(),TIME_FONT_WEIGHT,
                "Light") ?: "Light"
            val timeLayoutId = PreferenceManager.getInt(getApplication(),TIME_LAYOUT_ID,1)
            val timeAngle = PreferenceManager.getInt(getApplication(),TIME_ANGLE,0)
            val timeRadius = PreferenceManager.getInt(getApplication(),TIME_RADIUS,0)
            val timeHasShadow = PreferenceManager.getBoolean(getApplication(),TIME_HAS_SHADOW,false)
            val timeShadowColor = Color(PreferenceManager.getInt(getApplication(),TIME_SHADOW_COLOR,Color.White.toArgb()))
            val dateFontSize = PreferenceManager.getInt(getApplication(),DATE_FONT_SIZE,DEFAULT_DATE_FONT_SIZE)
            val dateFontColor = Color(PreferenceManager.getInt(getApplication(),DATE_FONT_COLOR,Color.White.toArgb()))
            val dateFontAlpha = PreferenceManager.getInt(getApplication(),DATE_FONT_ALPHA,100)
            val dateFontName =
                PreferenceManager.getString(getApplication(),DATE_FONT_NAME,"Iter") ?: "Iter"
            val dateFontFamily = try {
                FontFamily(
                    Font(
                        googleFont = GoogleFont(dateFontName),
                        fontProvider = fontProvider
                    )
                )
            } catch (_: Exception) {
                FontFamily.Default
            }
            val dateFontWeight = PreferenceManager.getString(getApplication(),DATE_FONT_WEIGHT,"Normal") ?: "Normal"
            val dateLayoutId = PreferenceManager.getInt(getApplication(),DATE_LAYOUT_ID,1)
            val dateAngle = PreferenceManager.getInt(getApplication(),DATE_ANGLE,0)
            val dateRadius = PreferenceManager.getInt(getApplication(),DATE_RADIUS,0)
            val dateHasShadow = PreferenceManager.getBoolean(getApplication(),DATE_HAS_SHADOW,false)
            val dateShadowColor = Color(PreferenceManager.getInt(getApplication(),DATE_SHADOW_COLOR,Color.White.toArgb()))
            val showWeatherWidget = PreferenceManager.getBoolean(
                getApplication(),
                PreferenceManager.SHOW_WEATHER_WIDGET,
                false,
            )
            val weatherLatitude = PreferenceManager.getString(
                getApplication(),
                WEATHER_LATITUDE,
                null,
            )?.toDoubleOrNull()
            val weatherLongitude = PreferenceManager.getString(
                getApplication(),
                WEATHER_LONGITUDE,
                null,
            )?.toDoubleOrNull()
            val weatherTemperatureC = PreferenceManager.getString(
                getApplication(),
                WEATHER_TEMPERATURE_C,
                null,
            )?.toDoubleOrNull()
            val weatherUseFahrenheit = PreferenceManager.getBoolean(
                getApplication(),
                WEATHER_USE_FAHRENHEIT,
                false,
            )
            val weatherColor = Color(
                PreferenceManager.getInt(
                    getApplication(),
                    WEATHER_COLOR,
                    Color.White.toArgb(),
                ),
            )
            val weatherAlpha = PreferenceManager.getInt(
                getApplication(),
                WEATHER_ALPHA,
                100,
            )
            val weatherFontSize = PreferenceManager.getInt(
                getApplication(),
                WEATHER_FONT_SIZE,
                26,
            )

            val showBatteryIcon = PreferenceManager.getBoolean(getApplication(),SHOW_BATTERY_ICON,false)
            val batteryColor = Color(PreferenceManager.getInt(getApplication(),BATTERY_COLOR,Color.White.toArgb()))
            val batteryAlpha = PreferenceManager.getInt(getApplication(),BATTERY_ALPHA,100)
            val batteryFontSize = PreferenceManager.getInt(getApplication(),BATTERY_FONT_SIZE,20)
            val batteryFontName =
                PreferenceManager.getString(getApplication(),BATTERY_FONT_NAME,"Iter") ?: "Iter"
            val batteryFontFamily = try {
                FontFamily(
                    Font(
                        googleFont = GoogleFont(batteryFontName),
                        fontProvider = fontProvider
                    )
                )
            } catch (_: Exception) {
                FontFamily.Default
            }
            val batteryFontWeight = PreferenceManager.getString(getApplication(),BATTERY_FONT_WEIGHT,"Normal") ?: "Normal"
            val showBatteryPercentage = PreferenceManager.getBoolean(getApplication(),SHOW_BATTERY_PERCENTAGE,true)
            val notificationColor = Color(PreferenceManager.getInt(getApplication(),NOTIFICATION_COLOR,Color.White.toArgb()))
            val notificationAlpha = PreferenceManager.getInt(getApplication(),NOTIFICATION_ALPHA,100)
            val notificationSize = PreferenceManager.getInt(getApplication(),NOTIFICATION_SIZE,18)
            val notificationLayoutId = PreferenceManager.getInt(getApplication(),NOTIFICATION_LAYOUT_ID,1)
            val showNotificationRow = PreferenceManager.getBoolean(getApplication(),SHOW_NOTIFICATIONS_ROW,true)
            val widgetIds = getWidgetIds(showBatteryIcon,
                showBatteryPercentage,
                isNotificationServiceEnabled,
                showNotificationRow,
                showWeatherWidget)
            val alphabeticalOrder = PreferenceManager.getAlphabeticalOrder(getApplication())
            val shouldAppUpdatePromptUserCounter = PreferenceManager.getAppUpdatePromptUserCounter(getApplication())
            val themedColors = PreferenceManager.getThemedColors(getApplication())
            val isBatterySaver = PreferenceManager.isBatterySaver(getApplication())
            val isTopBarVisible = PreferenceManager.isTopBarVisible(getApplication())
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        protectionTimeoutSeconds = ProtectionSession.timeoutSeconds(),
                        autoWallpapers = autoWallpapers,
                        wallpaperMotionEnabled = wallpaperMotion,
                        wallpaperOnLockScreen = wallpaperOnLockScreen,
                        wallpaperDirectory = wallpaperDirectory,
                        wallpaperFrequency = wallpaperFrequency,
                        monochrome = monochrome,
                        iconSize = iconSize,
                        iconShape = iconShape,
                        iconPackPackage = iconPackPackage,
                        showThemedIcons = showThemedIcons,
                        showThemedText = showThemedText,
                        widgetGlassEffect = PreferenceManager.getBoolean(
                            getApplication(), WIDGET_GLASS_EFFECT, DEFAULT_WIDGET_GLASS_EFFECT
                        ),
                        isLightHour = isLightHour,
                        appListsVersion = appListUpdateCounter,
                        quickAppsLayout = quickAppsLayout,
                        appDrawerLayout = appDrawerLayout,
                        showAppTitles = showAppTitles,
                        drawerHeight = drawerHeight,
                        drawerOffset = drawerOffset,
                        iconShapeString = iconShapeString,
                        leftSwipeApp = leftSwipeApp,
                        rightSwipeApp = rightSwipeApp,
                        isLeftSwipeWidgets = isLeftSwipeWidgets,
                        isRightSwipeWidgets = isRightSwipeWidgets,
                        patternApps = patternApps,
                        hasNotificationAccess = isNotificationServiceEnabled,
                        hasCustomWidgets = hasCustomWidgets,
                        widgetIds = widgetIds,
                        widgetPositions = widgetPositions,
                        landscapeWidgetPositions = landscapeWidgetPositions,
                        showAnalog = showAnalog,
                        clockSize = clockSize,
                        clockBgColor = clockBgColor,
                        clockBgAlpha = clockBgAlpha,
                        clockHourColor = clockHourColor,
                        clockMinuteColor = clockMinuteColor,
                        timeFormat = timeFormat,
                        timeFontSize = timeFontSize,
                        timeHeightScale = widgetHeightScale(PreferenceManager.getFloat(getApplication(), widgetHeightPreferenceKey("time"), 1f)),
                        timeFontColor = timeFontColor,
                        timeFontAlpha = timeFontAlpha,
                        timeFontName = timeFontName,
                        timeFontFamily = timeFontFamily,
                        timeFontWeight = timeFontWeight,
                        timeLayoutId = timeLayoutId,
                        timeAngle = timeAngle,
                        timeRadius = timeRadius,
                        timeHasShadow = timeHasShadow,
                        timeShadowColor = timeShadowColor,
                        dateFontSize = dateFontSize,
                        dateHeightScale = widgetHeightScale(PreferenceManager.getFloat(getApplication(), widgetHeightPreferenceKey("date"), 1f)),
                        dateFontColor = dateFontColor,
                        dateFontAlpha = dateFontAlpha,
                        dateFontName = dateFontName,
                        dateFontFamily = dateFontFamily,
                        dateFontWeight = dateFontWeight,
                        dateLayoutId = dateLayoutId,
                        dateAngle = dateAngle,
                        dateRadius = dateRadius,
                        dateHasShadow = dateHasShadow,
                        dateShadowColor = dateShadowColor,
                        showWeatherWidget = showWeatherWidget,
                        weatherLatitude = weatherLatitude,
                        weatherLongitude = weatherLongitude,
                        weatherTemperatureC = weatherTemperatureC,
                        weatherUseFahrenheit = weatherUseFahrenheit,
                        weatherColor = weatherColor,
                        weatherAlpha = weatherAlpha,
                        weatherFontSize = weatherFontSize,
                        showBatteryIcon = showBatteryIcon,
                        batteryColor = batteryColor,
                        batteryAlpha = batteryAlpha,
                        batteryFontSize = batteryFontSize,
                        batteryFontName = batteryFontName,
                        batteryFontFamily = batteryFontFamily,
                        batteryFontWeight = batteryFontWeight,
                        showBatteryPercentage = showBatteryPercentage,
                        showNotificationRow = showNotificationRow,
                        notificationColor = notificationColor,
                        notificationAlpha = notificationAlpha,
                        notificationSize = notificationSize,
                        notificationLayoutId = notificationLayoutId,
                        arrangeInAlphabeticalOrder = alphabeticalOrder,
                        shouldAppUpdatePromptUserCounter = shouldAppUpdatePromptUserCounter,
                        themedColors = themedColors,
                        isBatterySaver = isBatterySaver,
                        topBarVisible = isTopBarVisible
                    )
                }
            }
            if (BuildConfig.DEBUG) {
                Log.i(
                    "SettingsLaunch",
                    "settingsLoadMs=${android.os.SystemClock.elapsedRealtime() - loadStartedAtMs}",
                )
            }
        }
    }
    // Migration functions, on IO
    fun resetWidgetPositions() {
        val fixedWidgetPositions = PreferenceManager.getBoolean(getApplication(),FIXED_WIDGET_POSITIONS,false)
        if(!fixedWidgetPositions){
            for (id in widgetIds){
                PreferenceManager.clear(getApplication(),"widget_${id}_x")
                PreferenceManager.clear(getApplication(),"widget_${id}_y")
            }
            PreferenceManager.setBoolean(getApplication(),FIXED_WIDGET_POSITIONS,true)
        }
    }
    fun getDrawerScrollSpeed(context: Context): Float {
        return PreferenceManager.getFloat(context,CIRCULAR_DRAWER_SCROLL_SPEED, default = 1.0f)
    }
    fun setDrawerScrollSpeed(context: Context,speed: Float){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setFloat(context,CIRCULAR_DRAWER_SCROLL_SPEED,speed)
        }
    }
    fun isStepGuideShown(context: Context, swipeKey: String): Boolean {
        return PreferenceManager.getBoolean(context, swipeKey, default = false)
    }
    fun setStepGuideShown(context: Context,swipeKey:String){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(context, swipeKey, true)
        }
    }
    fun setThemedColors(){
        viewModelScope.launch(Dispatchers.IO) {
            val themedColors = PreferenceManager.getThemedColors(getApplication())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(themedColors = themedColors) }
            }
        }
    }
    fun setThemedIcons(enabled: Boolean){
        viewModelScope.launch(Dispatchers.IO) {
            if (!PreferenceManager.isBatterySaver(getApplication())) {
                PreferenceManager.setThemedIcons(getApplication(), enabled)
                val leftSwipeApp = mapPackageNameToAppInfo(
                    getApplication(),
                    PreferenceManager.getSwipeApp(getApplication(), "left")
                )
                val rightSwipeApp = mapPackageNameToAppInfo(
                    getApplication(),
                    PreferenceManager.getSwipeApp(getApplication(), "right")
                )
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            showThemedIcons = enabled,
                            leftSwipeApp = leftSwipeApp,
                            rightSwipeApp = rightSwipeApp
                        )
                    }
                }
            }
        }
    }
    fun setWidgetGlassEffect(enabled: Boolean) {
        PreferenceManager.setBoolean(getApplication(), WIDGET_GLASS_EFFECT, enabled)
        _uiState.update { it.copy(widgetGlassEffect = enabled) }
    }

    fun setThemedText(enabled: Boolean){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(getApplication(),SHOW_THEMED_TEXT,enabled)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(
                    showThemedText = enabled
                ) }
            }
        }
    }
    fun setAlphabeticalOrder(enabled:Boolean){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setAlphabeticalOrder(getApplication(),enabled)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(arrangeInAlphabeticalOrder = enabled) }
            }
        }
    }
    fun saveWidgetPosition(
        id: String,
        offsetX: Float,
        offsetY: Float,
        orientation: WidgetLayoutOrientation = WidgetLayoutOrientation.PORTRAIT,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setFloat(
                getApplication(),
                widgetPositionPreferenceKey(id, "x", orientation),
                offsetX,
            )
            PreferenceManager.setFloat(
                getApplication(),
                widgetPositionPreferenceKey(id, "y", orientation),
                offsetY,
            )
            // Update state with new position
            withContext(Dispatchers.Main) {
                _uiState.update { currentState ->
                    val currentPositions = if (orientation == WidgetLayoutOrientation.LANDSCAPE) {
                        currentState.landscapeWidgetPositions
                    } else {
                        currentState.widgetPositions
                    }
                    val updatedPositions = currentPositions.toMutableMap().apply {
                        this[id] = Offset(offsetX, offsetY)
                    }
                    if (orientation == WidgetLayoutOrientation.LANDSCAPE) {
                        currentState.copy(landscapeWidgetPositions = updatedPositions)
                    } else {
                        currentState.copy(widgetPositions = updatedPositions)
                    }
                }
            }
        }
    }

    private val weatherLocationWrites = Dispatchers.IO.limitedParallelism(1)

    fun setWeatherCoordinates(latitude: Double, longitude: Double) {
        viewModelScope.launch(weatherLocationWrites) {
            val current = _uiState.value
            if (current.weatherLatitude == latitude && current.weatherLongitude == longitude) return@launch
            PreferenceManager.setString(getApplication(), WEATHER_LATITUDE, latitude.toString())
            PreferenceManager.setString(getApplication(), WEATHER_LONGITUDE, longitude.toString())
            _uiState.update { it.copy(weatherLatitude = latitude, weatherLongitude = longitude) }
            WallpaperScheduler.request(getApplication(), refresh = true)
        }
    }

    fun setWeatherTemperature(temperatureC: Double) {
        viewModelScope.launch(Dispatchers.IO) {
            if (_uiState.value.weatherTemperatureC == temperatureC) return@launch
            PreferenceManager.setString(
                getApplication(),
                WEATHER_TEMPERATURE_C,
                temperatureC.toString(),
            )
            withContext(Dispatchers.Main) {
                _uiState.update { current ->
                    if (current.weatherTemperatureC == temperatureC) {
                        current
                    } else {
                        current.copy(weatherTemperatureC = temperatureC)
                    }
                }
            }
        }
    }

    fun setWeatherUseFahrenheit(useFahrenheit: Boolean) {
        if (_uiState.value.weatherUseFahrenheit == useFahrenheit) return
        _uiState.update { current ->
            current.copy(weatherUseFahrenheit = useFahrenheit)
        }
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(
                getApplication(),
                WEATHER_USE_FAHRENHEIT,
                useFahrenheit,
            )
        }
    }

    fun loadWidgetPosition(
        id: String,
        orientation: WidgetLayoutOrientation = WidgetLayoutOrientation.PORTRAIT,
    ): Offset? {
        if(!hasWidgetPosition(id, orientation)){
            return null
        }
        return Offset(
            x = PreferenceManager.getFloat(
                getApplication(),
                widgetPositionPreferenceKey(id, "x", orientation),
                0f,
            ),
            y = PreferenceManager.getFloat(
                getApplication(),
                widgetPositionPreferenceKey(id, "y", orientation),
                0f,
            )
        )
    }
    fun setPatternApp(id: String, app: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val patternKey = "Pattern_$id"
            PreferenceManager.setString(getApplication(),patternKey,app)
            val appInfo = withContext(Dispatchers.Default){
                mapPackageNameToAppInfo(getApplication(),app)
            }
            withContext(Dispatchers.Main) {
                _uiState.update { currentState ->
                    val updatedPatternApps = currentState.patternApps.toMutableMap().apply {
                        this[id] = appInfo
                    }
                    currentState.copy(patternApps = updatedPatternApps)
                }
            }
        }
    }
    suspend fun loadPatternApp(id:String): AppInfo? {
        val patternKey = "Pattern_$id"
        val packageName = PreferenceManager.getString(getApplication(),patternKey,null)
        return withContext(Dispatchers.Default){
            mapPackageNameToAppInfo(getApplication(),packageName)
        }
    }
    fun resetWidgets(
        orientation: WidgetLayoutOrientation = WidgetLayoutOrientation.PORTRAIT,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            for (id in widgetIds){
                PreferenceManager.clear(
                    getApplication(),
                    widgetPositionPreferenceKey(id, "x", orientation),
                )
                PreferenceManager.clear(
                    getApplication(),
                    widgetPositionPreferenceKey(id, "y", orientation),
                )
            }
            PreferenceManager.setInt(getApplication(), TIME_FONT_SIZE, DEFAULT_TIME_FONT_SIZE)
            PreferenceManager.setInt(getApplication(), DATE_FONT_SIZE, DEFAULT_DATE_FONT_SIZE)
            PreferenceManager.setFloat(getApplication(), widgetHeightPreferenceKey("time"), 1f)
            PreferenceManager.setFloat(getApplication(), widgetHeightPreferenceKey("date"), 1f)
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        timeFontSize = DEFAULT_TIME_FONT_SIZE,
                        dateFontSize = DEFAULT_DATE_FONT_SIZE,
                        timeHeightScale = 1f,
                        dateHeightScale = 1f,
                        widgetPositions = if (orientation == WidgetLayoutOrientation.PORTRAIT) emptyMap() else it.widgetPositions,
                        landscapeWidgetPositions = if (orientation == WidgetLayoutOrientation.LANDSCAPE) emptyMap() else it.landscapeWidgetPositions,
                        widgetResetGeneration = it.widgetResetGeneration + 1,
                    )
                }
            }
        }
    }
    fun hasWidgetPosition(
        id: String,
        orientation: WidgetLayoutOrientation = WidgetLayoutOrientation.PORTRAIT,
    ): Boolean {
        return PreferenceManager.hasKey(
            getApplication(),
            widgetPositionPreferenceKey(id, "x", orientation),
        )
    }
    fun setBatterySize(size: Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),BATTERY_FONT_SIZE,size)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(batteryFontSize = size) }
            }
        }
    }
    fun setWeatherSize(size: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(), WEATHER_FONT_SIZE, size)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(weatherFontSize = size) }
            }
        }
    }
    fun setBatteryFontName(fontName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // Save the new font name to preferences
            PreferenceManager.setString(getApplication(), BATTERY_FONT_NAME, fontName)

            // Create the new FontFamily
            val dateFontFamily = try {
                FontFamily(
                    Font(
                        googleFont = GoogleFont(fontName),
                        fontProvider = fontProvider
                    )
                )
            } catch (e: Exception) {
                Log.e("SetTimeFontName", e.toString())
                FontFamily.Default
            }

            // Update the UI state with the new font name and family
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        batteryFontName = fontName,
                        batteryFontFamily = dateFontFamily
                    )
                }
            }
        }
    }
    fun setBatteryFontWeight(style: String) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setString(getApplication(),BATTERY_FONT_WEIGHT,style)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(batteryFontWeight = style) }
            }
        }
    }
    fun setNotificationSize(size: Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),NOTIFICATION_SIZE,size)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(notificationSize = size) }
            }
        }
    }
    fun setNotificationLayoutId(id:Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),NOTIFICATION_LAYOUT_ID,id)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(notificationLayoutId = id) }
            }
        }
    }
    fun setTimeFontColor(color: Color){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),TIME_FONT_COLOR,color.toArgb())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(timeFontColor = color) }
            }
        }
    }
    fun setTimeFontAlpha(alpha: Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),TIME_FONT_ALPHA,alpha)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(timeFontAlpha = alpha) }
            }
        }
    }
    fun setDateFontColor(color: Color){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),DATE_FONT_COLOR,color.toArgb())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(dateFontColor = color) }
            }
        }
    }
    fun setDateFontAlpha(alpha: Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),DATE_FONT_ALPHA,alpha)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(dateFontAlpha = alpha) }
            }
        }
    }
    fun setBatteryColor(color: Color){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),BATTERY_COLOR,color.toArgb())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(batteryColor = color) }
            }
        }
    }
    fun setWeatherColor(color: Color) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(), WEATHER_COLOR, color.toArgb())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(weatherColor = color) }
            }
        }
    }
    fun setWeatherAlpha(alpha: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(), WEATHER_ALPHA, alpha)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(weatherAlpha = alpha) }
            }
        }
    }
    fun setBatteryAlpha(alpha: Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),BATTERY_ALPHA,alpha)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(batteryAlpha = alpha) }
            }
        }
    }
    fun setNotificationColor(color: Color){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),NOTIFICATION_COLOR,color.toArgb())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(notificationColor = color) }
            }
        }
    }
    fun setNotificationAlpha(alpha: Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),NOTIFICATION_ALPHA,alpha)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(notificationAlpha = alpha) }
            }
        }
    }
    fun setWallpaperFrequency(frequency: String){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setWallpaperFrequency(getApplication(),frequency)
            WallpaperScheduler.request(getApplication(), refresh = true)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(wallpaperFrequency = frequency) }
            }
        }
    }
    fun setWallpaperDirectory(directoryUri: String?){
        viewModelScope.launch(Dispatchers.IO) {
            val context: Context = getApplication()
            PreferenceManager.setWallpaperDirectory(context,directoryUri)
            WallpaperScheduler.request(context)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(wallpaperDirectory = directoryUri) }
            }
            signalToChangeWallpaper()
        }
    }
    fun showAnalog(show: Boolean){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(getApplication(),ANALOG_CLOCK,show)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(showAnalog = show) }
            }
        }
    }
    fun setClockSize(size: Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),CLOCK_SIZE,size)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(clockSize = size) }
            }
        }
    }
    fun setClockBgColor(color: Color){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),CLOCK_BG_COLOR,color.toArgb())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(clockBgColor = color) }
            }
        }
    }
    fun setClockBgAlpha(alpha: Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),CLOCK_BG_ALPHA,alpha)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(clockBgAlpha = alpha) }
            }
        }
    }
    fun setClockHourColor(color: Color){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),CLOCK_HOUR_COLOR,color.toArgb())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(clockHourColor = color) }
            }
        }
    }
    fun setClockHourAlpha(alpha: Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),CLOCK_HOUR_ALPHA,alpha)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(clockHourAlpha = alpha) }
            }
        }
    }
    fun setClockMinuteColor(color: Color){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),CLOCK_MINUTE_COLOR,color.toArgb())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(clockMinuteColor = color) }
            }
        }
    }
    fun setClockMinuteAlpha(alpha: Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),CLOCK_MINUTE_ALPHA,alpha)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(clockMinuteAlpha = alpha) }
            }
        }
    }
    fun setTimeFormat(format: String) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setString(getApplication(),TIME_FORMAT,format)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(timeFormat = format) }
            }
        }
    }

    fun setTimeFontSize(size: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),TIME_FONT_SIZE,size)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(timeFontSize = size) }
            }
        }
    }

    fun setWidgetHeightScale(id: String, scale: Float) {
        val key = widgetHeightPreferenceKey(id)
        val value = widgetHeightScale(scale)
        _uiState.update { if (id == "time") it.copy(timeHeightScale = value) else it.copy(dateHeightScale = value) }
        // One persisted update on release; live resizing stays local to the widget.
        PreferenceManager.setFloat(getApplication(), key, value)
    }

    fun setTimeFontName(fontName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // Save the new font name to preferences
            PreferenceManager.setString(getApplication(), TIME_FONT_NAME, fontName)

            // Create the new FontFamily
            val timeFontFamily = try {
                FontFamily(
                    Font(
                        googleFont = GoogleFont(fontName),
                        fontProvider = fontProvider
                    )
                )
            } catch (e: Exception) {
                Log.e("SetTimeFontName",e.toString())
                FontFamily.Default
            }

            // Update the UI state with the new font name and family
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        timeFontName = fontName,
                        timeFontFamily = timeFontFamily
                    )
                }
            }
        }
    }

    fun setTimeFontWeight(style: String) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setString(getApplication(),TIME_FONT_WEIGHT,style)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(timeFontWeight = style) }
            }
        }
    }
    fun setTimeLayoutId(id:Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),TIME_LAYOUT_ID,id)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(timeLayoutId = id) }
            }
        }
    }
    fun setTimeAngle(value:Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),TIME_ANGLE,value)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(timeAngle = value) }
            }
        }
    }
    fun setTimeRadius(value:Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),TIME_RADIUS,value)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(timeRadius = value) }
            }
        }
    }
    fun setTimeHasShadow(has:Boolean){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(getApplication(),TIME_HAS_SHADOW,has)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(timeHasShadow = has) }
            }
        }
    }
    fun setTimeShadow(color:Color){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),TIME_SHADOW_COLOR,color.toArgb())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(timeShadowColor = color) }
            }
        }
    }

    fun setDateFontSize(size: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),DATE_FONT_SIZE,size)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(dateFontSize = size) }
            }
        }
    }

    fun setDateFontName(fontName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // Save the new font name to preferences
            PreferenceManager.setString(getApplication(), DATE_FONT_NAME, fontName)

            // Create the new FontFamily
            val dateFontFamily = try {
                FontFamily(
                    Font(
                        googleFont = GoogleFont(fontName),
                        fontProvider = fontProvider
                    )
                )
            } catch (e: Exception) {
                Log.e("SetTimeFontName", e.toString())
                FontFamily.Default
            }

            // Update the UI state with the new font name and family
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        dateFontName = fontName,
                        dateFontFamily = dateFontFamily
                    )
                }
            }
        }
    }
    fun setDateFontWeight(style: String) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setString(getApplication(),DATE_FONT_WEIGHT,style)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(dateFontWeight = style) }
            }
        }
    }
    fun setDateLayoutId(id:Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),DATE_LAYOUT_ID,id)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(dateLayoutId = id) }
            }
        }
    }
    fun setDateAngle(value:Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),DATE_ANGLE,value)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(dateAngle = value) }
            }
        }
    }
    fun setDateRadius(value:Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),DATE_RADIUS,value)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(dateRadius = value) }
            }
        }
    }
    fun setDateHasShadow(has:Boolean){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(getApplication(),DATE_HAS_SHADOW,has)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(dateHasShadow = has) }
            }
        }
    }
    fun setDateShadow(color:Color){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),DATE_SHADOW_COLOR,color.toArgb())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(dateShadowColor = color) }
            }
        }
    }

    fun setShowBatteryIcon(show: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(getApplication(),SHOW_BATTERY_ICON,show)
            val isNotificationServiceEnabled = _uiState.value.hasNotificationAccess
            val showBatteryPercentage = _uiState.value.showBatteryPercentage
            val showNotificationRow = _uiState.value.showNotificationRow
            val showWeatherWidget = _uiState.value.showWeatherWidget
            val widgetIds = getWidgetIds(show,
                showBatteryPercentage,isNotificationServiceEnabled,showNotificationRow,showWeatherWidget)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(showBatteryIcon = show, widgetIds = widgetIds) }
            }
        }
    }

    fun setShowBatteryPercentage(show: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(getApplication(),SHOW_BATTERY_PERCENTAGE,show)
            val showBatteryIcon = _uiState.value.showBatteryIcon
            val isNotificationServiceEnabled = _uiState.value.hasNotificationAccess
            val showNotificationRow = _uiState.value.showNotificationRow
            val showWeatherWidget = _uiState.value.showWeatherWidget
            val widgetIds = getWidgetIds(showBatteryIcon,
                show,isNotificationServiceEnabled,showNotificationRow,showWeatherWidget)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(showBatteryPercentage = show, widgetIds = widgetIds) }
            }
        }
    }

    fun setShowNotificationRow(show: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(getApplication(),SHOW_NOTIFICATIONS_ROW,show)
            val showBatteryIcon = _uiState.value.showBatteryIcon
            val showBatteryPercentage = _uiState.value.showBatteryPercentage
            val isNotificationServiceEnabled = _uiState.value.hasNotificationAccess
            val showWeatherWidget = _uiState.value.showWeatherWidget
            val widgetIds = getWidgetIds(showBatteryIcon,
                showBatteryPercentage,isNotificationServiceEnabled,show,showWeatherWidget)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(showNotificationRow = show, widgetIds = widgetIds) }
            }
        }
    }

    fun setWeatherWidgetEnabled(enabled: Boolean) {
        // A guided Inbox result can arrive while Home is reloading notification access.
        val pendingLoad = settingsLoadJob
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(getApplication(), PreferenceManager.SHOW_WEATHER_WIDGET, enabled)
            pendingLoad?.join()
            val current = _uiState.value
            val widgetIds = getWidgetIds(
                current.showBatteryIcon,
                current.showBatteryPercentage,
                current.hasNotificationAccess,
                current.showNotificationRow,
                enabled,
            )
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(showWeatherWidget = enabled, widgetIds = widgetIds)
                }
            }
        }
    }

    fun setCustomWidgets(enabled: Boolean){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setCustomWidgets(getApplication(),enabled)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(hasCustomWidgets = enabled) }
            }
        }
    }
    fun setQuickAppsLayout(layout:String){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setQuickAppsLayout(getApplication(),layout)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(quickAppsLayout = layout) }
            }
        }
    }
    fun setAppDrawerLayout(layout:String){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setAppDrawerLayout(getApplication(),layout)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(appDrawerLayout = layout) }
            }
        }
    }
    fun setShowAppTitles(show: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBoolean(getApplication(), SHOW_APP_TITLES, show)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(showAppTitles = show) }
            }
        }
    }
    fun setDrawerHeight(height:Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),DRAWER_HEIGHT,height)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(drawerHeight = height) }
            }
        }
    }
    fun setDrawerOffset(offset:Int){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setInt(getApplication(),DRAWER_OFFSET,offset)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(drawerOffset = offset) }
            }
        }
    }
    fun setSwipeApp(swipeDirection:String, appName: String){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setSwipeApp(getApplication(),swipeDirection,appName)
            PreferenceManager.setWidgetsOnSwipe(getApplication(),swipeDirection,false)
            val swipeApp = mapPackageNameToAppInfo(
                getApplication(),
                PreferenceManager.getSwipeApp(getApplication(),swipeDirection))
            withContext(Dispatchers.Main) {
                if( swipeDirection == "left"){
                    _uiState.update { it.copy( leftSwipeApp =  swipeApp, isLeftSwipeWidgets = false) }
                }
                if( swipeDirection == "right"){
                    _uiState.update { it.copy( rightSwipeApp =  swipeApp, isRightSwipeWidgets = false) }
                }
            }
        }
    }

    fun setWidgetsOnSwipe(swipeDirection: String) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setWidgetsOnSwipe(getApplication(),swipeDirection,true)
            PreferenceManager.setSwipeApp(getApplication(),swipeDirection,null)
            withContext(Dispatchers.Main) {
                if( swipeDirection == "left"){
                    _uiState.update { it.copy( isLeftSwipeWidgets = true, leftSwipeApp = null) }
                }
                if( swipeDirection == "right"){
                    _uiState.update { it.copy( isRightSwipeWidgets = true, rightSwipeApp = null) }
                }
            }
        }
    }
    fun setAutoWallpapers(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            StartupCoordinator.awaitReady()
            if (enabled && PreferenceManager.isBatterySaver(getApplication())) return@launch
            if (enabled) PreferenceManager.setMonochrome(getApplication(), false)
            PreferenceManager.setAutoWallpapers(getApplication(),enabled)
            if (enabled) PreferenceManager.setWallpaperApplied(getApplication(), false)
            WallpaperScheduler.request(getApplication(), refresh = enabled)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(autoWallpapers = enabled,
                    monochrome = if (enabled) false else it.monochrome) }
            }
            if (enabled) {
                // A user's opt-in should not wait for JobScheduler or battery constraints.
                // The queued worker can finish/retry if this screen closes meanwhile.
                try {
                    WallpaperWorkCoordinator.runExclusive {
                        com.jeerovan.comfer.utils.CommonUtil.refreshWallpaper(getApplication())
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { Log.w("SettingsViewModel", "Wallpaper refresh will retry", error) }
            }
        }
    }
    fun setWallpaperMotion(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setWallpaperMotion(getApplication(), enabled)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(wallpaperMotionEnabled = enabled) }
            }
        }
    }
    fun setWallpaperOnLockScreen(enabled: Boolean): Job =
        viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            StartupCoordinator.awaitReady()
            val context: Context = getApplication()
            PreferenceManager.setWallpaperOnLockScreen(context, enabled)
            // Queue outside the ViewModel before publishing the switch state:
            // navigating back immediately must not cancel the requested copy.
            val copy = if (enabled) getApplication<ComferApp>().applyCurrentWallpaperToLockScreen() else null
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(wallpaperOnLockScreen = enabled) }
            }
            copy?.join()
        }

    fun setMonochrome(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val context:Context = getApplication()
            PreferenceManager.setMonochrome(context,enabled)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(monochrome = enabled) }
            }
            if(enabled) {
                generateMonochromeColorWallpapers(context)
                // to load wallpaper
                PreferenceManager.clear(context, PreferenceManager.WALLPAPER_LAST_SUCCESS)
                context.dataStore.edit { preferences ->
                    preferences[PreferenceKeys.WALLPAPER_CHANGE] = System.currentTimeMillis()
                }
            } else {
                context.dataStore.edit { preferences ->
                    preferences[PreferenceKeys.WALLPAPER_RESET] = System.currentTimeMillis()
                }
            }
        }
    }
    fun setIconShape(shapeString: String){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setIconShape(getApplication(),shapeString)
            val iconShape = getShapeFromString(shapeString)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(iconShapeString = shapeString, iconShape = iconShape) }
            }
        }
    }
    fun setIconPackPackage(pack: String?){
        viewModelScope.launch(Dispatchers.IO) {
            val context: Context = getApplication()
            PreferenceManager.setIconPack(context,pack)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(
                    iconPackPackage = pack
                ) }
            }
            context.dataStore.edit { preferences ->
                preferences[PreferenceKeys.ICON_PACK_LOAD] = System.currentTimeMillis()
            }
        }
    }
    fun refreshAppIcons() {
        viewModelScope.launch { RenderedIconCache.startRefresh(getApplication()) }
    }

    fun changeIconSize(increase: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val currentSize = _uiState.value.iconSize
            val newSize = if (increase) {
                (currentSize + 4).coerceAtMost(56) // Max size 56
            } else {
                (currentSize - 4).coerceAtLeast(40) // Min size 40
            }
            if (newSize != currentSize) {
                PreferenceManager.setIconSize(getApplication(), newSize)
                PreferenceManager.increaseAppListVersion(getApplication())
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(iconSize = newSize) }
                }
            }
        }
    }
    fun setBatterySaver(enabled: Boolean){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setBatterySaver(getApplication(),enabled)
            val showThemedIcons = if (enabled) false else PreferenceManager.getThemedIcons(getApplication())
            val autoWallpapers = if (enabled) false else PreferenceManager.getAutoWallpapers(getApplication())
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(
                    isBatterySaver = enabled,
                    showThemedIcons = showThemedIcons,
                    autoWallpapers = autoWallpapers
                    )
                }
            }
            setMonochrome(enabled)
        }
    }
    fun setTopBarVisible(enabled: Boolean){
        viewModelScope.launch(Dispatchers.IO) {
            PreferenceManager.setTopBarVisible(getApplication(),enabled)
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(topBarVisible = enabled) }
            }
        }
    }
    // Function to check if the notification listener permission is enabled
    fun isNotificationServiceEnabled(context: Context): Boolean {
        return MyNotificationListenerService.hasAccess(context)
    }
    fun requestNotificationPermission(context: Context) {
        openNotificationAccessSettings(context)
    }
    fun signalToChangeWallpaper(){
        viewModelScope.launch {
            val context:Context = getApplication()
            context.dataStore.edit { preferences ->
                preferences[PreferenceKeys.WALLPAPER_CHANGE] = System.currentTimeMillis()
            }
        }
    }
    suspend fun generateMonochromeColorWallpapers(context: Context) = withContext(Dispatchers.IO) {
        // 1. Define the files
        val fileBlack = File(context.filesDir, "comfer_black.jpg")
        val fileWhite = File(context.filesDir, "comfer_white.jpg")
        if(fileBlack.exists() && fileWhite.exists()) return@withContext
        // 2. Create a helper function to save a solid color
        // We use 100x100 for efficiency; it scales perfectly as a solid color.
        fun saveColorToFile(file: File, color: Color) {
            try {
                // Create a mutable bitmap
                val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)

                // Fill it with the specified color
                bitmap.eraseColor(color.toArgb())

                // Save to file
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 100, out)
                }

                // Recycle to free native memory immediately
                bitmap.recycle()

            } catch (e: IOException) {
                e.printStackTrace()
            }
        }

        // 3. Generate and save the Black image
        saveColorToFile(fileBlack, Color.Black)

        // 4. Generate and save the White image
        saveColorToFile(fileWhite, Color.White)
    }

}

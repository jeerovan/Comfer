package com.jeerovan.comfer

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import com.jeerovan.comfer.utils.CommonUtil
import com.jeerovan.comfer.utils.CommonUtil.getShapeFromString
import kotlinx.serialization.json.Json
import java.util.Calendar
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import com.jeerovan.comfer.utils.KeyboardLocale
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun preferencesToSnapshot(data: Preferences): Map<String, String> =
    data.asMap().mapKeys { (key, _) -> key.name }.mapValues { (_, value) -> value.toString() }

internal const val DEFAULT_AUTO_WALLPAPERS = true

internal fun Map<String, String>.useAutomaticWallpapers(default: Boolean = DEFAULT_AUTO_WALLPAPERS): Boolean {
    if (this[PreferenceManager.BATTERY_SAVER_MODE] == "true") return false
    // Older installs could select Monochrome without ever writing the automatic switch.
    return this[PreferenceManager.AUTO_WALLPAPER]?.toBooleanStrictOrNull()
        ?: (default && this[PreferenceManager.MONOCHROME] != "true")
}

object PreferenceManager {
    const val PREF_BACKGROUND_IMAGE = "background_image"
    const val KEY_WALLPAPER_MOTION = "wallpaper_motion"
    const val WALLPAPER_ON_LOCK_SCREEN = "wallpaper_on_lock_screen"
    const val KEY_ICON_SIZE = "icon_size"
    const val KEY_ICON_SHAPE = "icon_shape"
    const val ICON_PACK_PACKAGE = "icon_pack_package"
    const val DUMMY_NAME = "dummy_name"
    const val USER_NAME = "user_name"
    const val KEY_IMAGE_DATA = "image_data"
    const val KEY_TEMP_IMAGE_DATA = "temp_image_data"
    const val IMAGE_AVAILABLE = "image_available"
    const val FEEDBACK_DIALOG = "feedback_dialog"
    const val WALLPAPER_SET = "wallpaper_set"
    const val QUICK_APPS_LAYOUT = "quick_apps_layout"
    const val APP_DRAWER_LAYOUT = "app_drawer_layout"
    const val CUSTOM_WIDGETS = "custom_widgets"
    const val SHOW_WEATHER_WIDGET = "show_weather_widget"
    // Device-local handoff from the guided Inbox to the next visible Home.
    const val PENDING_WEATHER_OFFER = "pending_weather_offer"
    const val WALLPAPER_DIRECTORY = "wallpaper_directory"
    const val WALLPAPER_FREQUENCY = "wallpaper_frequency"
    const val WALLPAPER_LAST_SUCCESS = "wallpaper_last_success"
    const val WALLPAPER_LAST_PERIOD = "wallpaper_last_period"
    const val WALLPAPER_PENDING_PERIOD = "wallpaper_pending_period"
    const val WALLPAPER_URI = "wallpaper_uri"
    const val APPLIED_WALLPAPER_IMAGE = "applied_wallpaper_image"
    const val ALPHABETICAL_ORDER = "alphabetical_order"
    const val THEMED_ICONS = "themed_icons"
    const val WALLPAPER_LIGHT_BG = "wallpaper_light_bg"
    const val WALLPAPER_LIGHT_FG = "wallpaper_light_fg"
    const val APP_LIST_UPDATE_COUNTER = "apps_list_update_counter"
    const val WALLPAPER_DARK_BG = "wallpaper_dark_bg"
    const val WALLPAPER_DARK_FG = "wallpaper_dark_fg"
    const val WALLPAPER_TEXT_FG = "wallpaper_text_fg"
    const val WALLPAPER_TEXT_BG = "wallpaper_text_bg"
    const val WALLPAPER_GLASS_TINT = "wallpaper_glass_tint"
    const val WALLPAPER_WIDGET_BACKDROP = "wallpaper_widget_backdrop"
    internal const val WALLPAPER_LOCAL_PALETTE = "wallpaper_local_palette"
    const val AUTO_WALLPAPER = "auto_wallpaper"
    const val MONOCHROME = "monochrome"
    const val APP_UPDATE_PROMPT_TIME = "app_update_prompt_time"
    const val APP_UPDATE_PROMPT_COUNTER = "app_update_prompt_counter"
    const val KEYBOARD_LOCALE = "keyboard_locale"
    const val BATTERY_SAVER_MODE = "battery_saver_mode"
    const val TOP_BAR_VISIBLE = "top_bar_visible"

    // Backed by Preferences DataStore ("comfer_settings").
    //
    // An in-memory snapshot keeps synchronous reads fast and off disk (they were
    // previously served from the SharedPreferences in-memory cache anyway). Writes
    // update the snapshot immediately and flush to DataStore on a background scope,
    // so the facade keeps the exact same synchronous API for existing callers.
    @Volatile
    private var snapshot: Map<String, String> = emptyMap()

    private val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val snapshotLock = Any()
    private val pendingWriteLock = Any()
    private val pendingWrites = mutableMapOf<String, PendingWrite>()
    private val writeSignal = Channel<Unit>(Channel.CONFLATED)
    private val dataStoreWriteMutex = Mutex()
    @Volatile
    private var writeGeneration = 0L

    private data class PendingWrite(
        val context: Context,
        val value: String?,
        val generation: Long,
        val updateAfterStartup: Boolean,
    )

    init {
        writeScope.launch {
            for (signal in writeSignal) {
                delay(50)
                StartupCoordinator.awaitReady()
                var batch = emptyMap<String, PendingWrite>()
                try {
                    dataStoreWriteMutex.withLock {
                        batch = synchronized(pendingWriteLock) {
                            pendingWrites.toMap().also { pendingWrites.clear() }
                        }
                        if (batch.isEmpty()) return@withLock
                        val context = batch.values.first().context
                        val currentGeneration = writeGeneration
                        val validBatch = batch.filterValues {
                            it.generation == currentGeneration
                        }
                        if (validBatch.isNotEmpty()) {
                            context.settingsDataStore.edit { prefs ->
                                validBatch.forEach { (key, write) ->
                                    val prefKey = stringPreferencesKey(key)
                                    if (write.value == null) {
                                        prefs.remove(prefKey)
                                    } else {
                                        prefs[prefKey] = write.value
                                    }
                                }
                            }
                            if (BuildConfig.COMFER_LAYOUT_SYNC && validBatch.keys.any {
                                it in LauncherLayout.keys || it == LauncherLayoutActivation.LOCAL_LOCALE
                            }) (context.applicationContext as? ComferApp)?.requestHomeEditSync()
                            synchronized(pendingWriteLock) {
                                validBatch.forEach { (key, write) ->
                                    // Normal writes already updated the snapshot. Replaying
                                    // an older completed batch would overwrite newer choices.
                                    // Only pre-startup writes still need to fill the snapshot.
                                    if (write.updateAfterStartup && !pendingWrites.containsKey(key)) {
                                        updateSnapshot(key, write.value)
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e("PreferenceManager", "Failed to persist preference batch", e)
                    synchronized(pendingWriteLock) {
                        batch.forEach { (key, write) ->
                            if (
                                write.generation == writeGeneration &&
                                !pendingWrites.containsKey(key)
                            ) {
                                pendingWrites[key] = write
                            }
                        }
                    }
                    delay(250)
                    writeSignal.trySend(Unit)
                }
            }
        }
    }

    /** Re-sync the snapshot from DataStore. Suspend; DO NOT call from the Main
     *  thread. Removed the old blocking [load] wrapper so this never stalls the
     *  UI thread. Callers (e.g. [ComferApp.onCreate]) run it on a background scope. */
    suspend fun reload(context: Context) {
        val data = context.settingsDataStore.data.first()
        snapshot = preferencesToSnapshot(data)
    }

    private fun write(context: Context, key: String, value: String?) {
        val updateAfterStartup = !StartupCoordinator.isReady
        synchronized(pendingWriteLock) {
            pendingWrites[key] = PendingWrite(
                context = context.applicationContext,
                value = value,
                generation = writeGeneration,
                updateAfterStartup = updateAfterStartup,
            )
            if (!updateAfterStartup) updateSnapshot(key, value)
        }
        writeSignal.trySend(Unit)
    }

    private fun updateSnapshot(key: String, value: String?) {
        synchronized(snapshotLock) {
            val next = snapshot.toMutableMap()
            if (value == null) next.remove(key) else next[key] = value
            snapshot = next
        }
    }

    fun clear(context: Context, key: String) {
        write(context, key, null)
    }

    internal fun snapshotForBackup(): Map<String, String> =
        snapshot.filterKeys {
            it != PREFS_MIGRATED_FLAG && it != LauncherLayoutActivation.LOCAL_LOCALE && it != PENDING_WEATHER_OFFER
        }

    /** Serialize with the normal writer. Leave device-only preferences and
     * writes queued after the switch alone, including during startup recovery. */
    internal suspend fun patchHome(
        context: Context, values: Map<String, String>,
        requested: Set<String> = LauncherLayout.restoredKeys + LauncherLayoutActivation.PENDING_LOCALE + LauncherLayoutActivation.LOCAL_LOCALE,
        expected: Map<String, String?>? = null,
    ) {
        dataStoreWriteMutex.withLock {
            val (keys, displaced) = synchronized(pendingWriteLock) {
                // A user edit that raced a download wins over its stale observation.
                val keys = requested.filterTo(mutableSetOf()) {
                    expected == null || it !in expected || snapshot[it] == expected[it]
                }
                keys to pendingWrites.filterKeys { it in keys }.also { pendingWrites.keys.removeAll(keys) }
            }
            try {
                context.settingsDataStore.edit { prefs ->
                    keys.forEach { key ->
                        val name = stringPreferencesKey(key)
                        val value = values[key]
                        if (value == null) prefs.remove(name) else prefs[name] = value
                    }
                }
                synchronized(pendingWriteLock) {
                    synchronized(snapshotLock) {
                        val owned = keys - pendingWrites.keys
                        snapshot = (snapshot - owned) + values.filterKeys { it in owned }
                    }
                }
            } catch (failure: Throwable) {
                synchronized(pendingWriteLock) {
                    displaced.forEach { (key, value) -> pendingWrites.putIfAbsent(key, value) }
                }
                writeSignal.trySend(Unit)
                throw failure
            }
        }
    }

    internal suspend fun replaceSnapshot(
        context: Context,
        values: Map<String, String>,
    ) {
        synchronized(pendingWriteLock) {
            writeGeneration += 1
            pendingWrites.clear()
        }
        dataStoreWriteMutex.withLock {
            context.settingsDataStore.edit { preferences ->
                preferences.clear()
                values.forEach { (key, value) ->
                    preferences[stringPreferencesKey(key)] = value
                }
                preferences[booleanPreferencesKey(PREFS_MIGRATED_FLAG)] = true
            }
            synchronized(snapshotLock) {
                snapshot = values.toMap()
            }
        }
    }

    fun hasKey(context: Context, key: String): Boolean {
        return snapshot.containsKey(key)
    }

    fun getBoolean(context: Context, key: String, default: Boolean): Boolean {
        return snapshot[key]?.toBooleanStrictOrNull() ?: default
    }

    fun setBoolean(context: Context, key: String, state: Boolean) {
        write(context, key, state.toString())
    }

    fun getFloat(context: Context, key: String, default: Float): Float {
        return snapshot[key]?.toFloatOrNull() ?: default
    }

    fun setFloat(context: Context, key: String, value: Float) {
        write(context, key, value.toString())
    }

    fun getLong(context: Context, key: String, default: Long): Long {
        return snapshot[key]?.toLongOrNull() ?: default
    }

    fun setLong(context: Context, key: String, value: Long) {
        write(context, key, value.toString())
    }

    fun setString(context: Context, key: String, string: String?) {
        write(context, key, string)
    }

    fun getString(context: Context, key: String, default: String?): String? {
        return snapshot[key] ?: default
    }

    fun setInt(context: Context, key: String, int: Int) {
        write(context, key, int.toString())
    }

    fun getInt(context: Context, key: String, default: Int): Int {
        return snapshot[key]?.toIntOrNull() ?: default
    }

    fun onFirstOpen(context: Context){
        val milliseconds = System.currentTimeMillis()
        val millisecondsString = milliseconds.toString()
        val dummyName = CommonUtil.randomCode(millisecondsString,20)
        if (getDummyName(context).isNullOrEmpty()) setString(context, DUMMY_NAME, dummyName)
        // No inventory yet does not mean no user settings. getQuickAppsLayout
        // already supplies circular when the owner has no saved preference.
    }
    fun isLightHour(context: Context): Boolean {
        if (isBatterySaver(context)) {
            return false
        } else {
            val calendar = Calendar.getInstance()
            val hour = calendar.get(Calendar.HOUR_OF_DAY)
            return hour in 7..<19
        }
    }
    // on IO
    // Only folder imports use immutable content-addressed names. A restored file,
    // queued selection or cloud image may be replaced at the same path.
    private val localPhoto by lazy { Regex("local-[0-9a-f]{64}\\.image") }
    private val paletteKeys = listOf(
        WALLPAPER_LIGHT_BG, WALLPAPER_LIGHT_FG, WALLPAPER_DARK_BG, WALLPAPER_DARK_FG,
        WALLPAPER_TEXT_BG, WALLPAPER_TEXT_FG, WALLPAPER_GLASS_TINT, WALLPAPER_WIDGET_BACKDROP,
    )

    internal fun hasLocalPalette(context: Context, image: File): Boolean {
        val prefs = snapshot
        return image.name == prefs[WALLPAPER_LOCAL_PALETTE] &&
            image.parentFile == context.filesDir && localPhoto.matches(image.name) &&
            paletteKeys.all { prefs[it]?.toIntOrNull() != null }
    }

    fun setThemedColors(context: Context,
                        lightBg:Int,
                        lightFg:Int,
                        darkBg:Int,
                        darkFg:Int,
                        textFg:Int,
                        textBg:Int,
                        glassTint: Int? = null,
                        widgetBackdrop: Int? = null,
                        source: File? = null){
        // Invalidate first so an interrupted write cannot certify a partial replacement.
        if (snapshot.containsKey(WALLPAPER_LOCAL_PALETTE)) clear(context, WALLPAPER_LOCAL_PALETTE)
        setInt(context,WALLPAPER_LIGHT_FG,lightFg)
        setInt(context,WALLPAPER_LIGHT_BG,lightBg)
        setInt(context,WALLPAPER_DARK_FG,darkFg)
        setInt(context,WALLPAPER_DARK_BG,darkBg)
        setInt(context,WALLPAPER_TEXT_FG,textFg)
        setInt(context,WALLPAPER_TEXT_BG,textBg)
        setString(context, WALLPAPER_GLASS_TINT, glassTint?.toString())
        setString(context, WALLPAPER_WIDGET_BACKDROP, widgetBackdrop?.toString())
        if (source != null && source.parentFile == context.filesDir && localPhoto.matches(source.name)) {
            setString(context, WALLPAPER_LOCAL_PALETTE, source.name)
        }
    }
    fun getThemedColors(context: Context): WallpaperThemeColors {
        if(getMonochrome(context)){
            return getMonoThemedColors(context)
        }
        return WallpaperThemeColors(
            getInt(context,WALLPAPER_LIGHT_BG,Color.White.copy(alpha = 0.7f).toArgb()),
            getInt(context,WALLPAPER_LIGHT_FG,Color.Black.toArgb()),
            getInt(context,WALLPAPER_DARK_BG,Color.Black.copy(alpha = 0.7f).toArgb()),
            getInt(context,WALLPAPER_DARK_FG,Color.White.toArgb()),
            getInt(context,WALLPAPER_TEXT_FG,Color.White.toArgb()),
            getInt(context,WALLPAPER_TEXT_BG,Color.Black.toArgb()),
            getString(context, WALLPAPER_GLASS_TINT, null)?.toIntOrNull(),
            getString(context, WALLPAPER_WIDGET_BACKDROP, null)?.toIntOrNull()
        )
    }
    fun getMonoThemedColors(context: Context) : WallpaperThemeColors {
        val isLightHour = isLightHour(context)
        val textFg = if (isLightHour) Color.Black.toArgb() else Color.White.toArgb()
        val textBg = Color.Transparent.toArgb()
        return WallpaperThemeColors(
            -1275068417,-16777216 ,  -1291845632 , -1,textFg,textBg,
            (if (isLightHour) Color.White else Color.Black).toArgb()
        )
    }
    fun getAppUpdatePromptUserCounter(context: Context): Int {
        var currentCounter = getInt(context,APP_UPDATE_PROMPT_COUNTER,0)
        if(shouldAppUpdatePromptUser(context)){
            currentCounter += 1
            setInt(context,APP_UPDATE_PROMPT_COUNTER,currentCounter)
        }
        return currentCounter
    }
    fun shouldAppUpdatePromptUser(context: Context): Boolean {
        val lastPromptTime = getLong(context,APP_UPDATE_PROMPT_TIME, default = 0L)
        val fortyEightHoursInMillis = 48 * 60 * 60 * 1000
        return (System.currentTimeMillis() - lastPromptTime) > fortyEightHoursInMillis
    }
    fun setAppUpdatePromptTime(context: Context, time: Long) {
        setLong(context,APP_UPDATE_PROMPT_TIME,time)
    }
    fun setThemedIcons(context: Context,enabled: Boolean){
        setBoolean(context,THEMED_ICONS,enabled)
    }
    fun getThemedIcons(context: Context): Boolean {
        return if(isBatterySaver(context)){
            false
        }  else {
            getBoolean(context,THEMED_ICONS,false)
        }
    }
    fun setAlphabeticalOrder(context: Context,enabled: Boolean){
        setBoolean(context,ALPHABETICAL_ORDER,enabled)
    }
    fun getAlphabeticalOrder(context: Context):Boolean{
        return getBoolean(context,ALPHABETICAL_ORDER,false)
    }
    fun getBackgroundImageUri(context: Context): Uri? {
        val uriString = getString(context,WALLPAPER_URI,null)
        return uriString?.toUri()
    }
    fun setBackgroundImageUri(context: Context, uri: Uri) {
        setString(context,WALLPAPER_URI,uri.toString())
    }
    fun setAppliedWallpaperImage(context: Context,image: String?){
        setString(context,APPLIED_WALLPAPER_IMAGE,image)
    }
    fun getAppliedWallpaperImage(context:Context): String? {
        return getString(context,APPLIED_WALLPAPER_IMAGE,null)
    }
    fun getWallpaperDirectory(context: Context): String?{
        return getString(context,WALLPAPER_DIRECTORY,null)
    }
    fun setWallpaperDirectory(context: Context,directoryUri: String?){
        setString(context,WALLPAPER_DIRECTORY,directoryUri)
    }
    fun getWallpaperFrequency(context: Context):String {
        return getString(context,WALLPAPER_FREQUENCY,"Hourly") ?: "Hourly"
    }
    fun setWallpaperFrequency(context: Context,frequency:String){
        setString(context,WALLPAPER_FREQUENCY,frequency)
    }
    fun setQuickAppsLayout(context: Context,layout:String){
        setString(context,QUICK_APPS_LAYOUT,layout)
    }
    fun getQuickAppsLayout(context: Context):String {
        return getString(context,QUICK_APPS_LAYOUT,"circular") ?: "circular"
    }
    fun setAppDrawerLayout(context: Context,layout:String){
        setString(context,APP_DRAWER_LAYOUT,layout)
    }
    fun getAppDrawerLayout(context: Context):String {
        return getString(context,APP_DRAWER_LAYOUT,"circular") ?: "circular"
    }
    fun setCustomWidgets(context: Context, enabled: Boolean){
        setBoolean(context,CUSTOM_WIDGETS,enabled)
    }
    fun getCustomWidgets(context: Context):Boolean{
        return getBoolean(context,CUSTOM_WIDGETS,false)
    }

    fun setWallpaperMotion(context: Context, enabled: Boolean) {
        setBoolean(context,KEY_WALLPAPER_MOTION,enabled)
    }
    fun getAutoWallpapers(context: Context, default: Boolean = DEFAULT_AUTO_WALLPAPERS): Boolean =
        snapshot.useAutomaticWallpapers(default)

    fun setAutoWallpapers(context: Context, enabled: Boolean) {
        setBoolean(context,AUTO_WALLPAPER,enabled)
    }
    fun getMonochrome(context: Context, default: Boolean = false): Boolean {
        return if (isBatterySaver(context)) true else getBoolean(context,MONOCHROME,default)
    }
    fun setMonochrome(context: Context, enabled: Boolean) {
        setBoolean(context,MONOCHROME,enabled)
    }
    fun getWallpaperMotion(context: Context, default: Boolean = true): Boolean {
        return getBoolean(context,KEY_WALLPAPER_MOTION,default)
    }

    fun getWallpaperOnLockScreen(context: Context,default: Boolean = false): Boolean {
        return getBoolean(context,WALLPAPER_ON_LOCK_SCREEN,default)
    }
    fun setWallpaperOnLockScreen(context: Context,enabled: Boolean) {
        setBoolean(context,WALLPAPER_ON_LOCK_SCREEN,enabled)
    }
    fun setIconSize(context: Context, size: Int) {
        setInt(context,KEY_ICON_SIZE,size)
    }
    fun getIconSize(context: Context, default: Int = 48): Int {
        return getInt(context,KEY_ICON_SIZE,default)
    }
    fun increaseAppListVersion(context: Context){
        val currentVersion = getAppListVersion(context)
        setInt(context,APP_LIST_UPDATE_COUNTER,currentVersion + 1)
    }
    fun getAppListVersion(context: Context): Int{
        return getInt(context,APP_LIST_UPDATE_COUNTER,0)
    }
    fun setIconShape(context: Context, shape: String) {
        setString(context,KEY_ICON_SHAPE,shape)
    }

    fun getIconShapeString(context: Context, default: String = "circle"): String {
        return getString(context,KEY_ICON_SHAPE,default) ?: default
    }

    fun getIconShape(context: Context, default: String = "circle"): Shape {
        val iconShapeString = getIconShapeString(context, default)
        return getShapeFromString(iconShapeString)
    }

    fun setIconPack(context: Context,pack: String?){
        setString(context,ICON_PACK_PACKAGE,pack)
    }
    fun getIconPack(context: Context): String? {
        return getString(context,ICON_PACK_PACKAGE,null)
    }

    fun getBackgroundImagePath(context: Context): String? {
        if(getMonochrome(context,false)){
            val fileBlack = File(context.filesDir, "comfer_black.jpg")
            val fileWhite = File(context.filesDir, "comfer_white.jpg")
            return if(isLightHour(context)){
                fileWhite.absolutePath
            } else {
                fileBlack.absolutePath
            }
        }
        return getString(context,PREF_BACKGROUND_IMAGE,null)
    }

    fun setBackgroundImagePath(context: Context, path: String) {
        setString(context,PREF_BACKGROUND_IMAGE,path)
    }

    fun getSwipeApp(context:Context,swipeDirection:String):String?{
        return getString(context,"${swipeDirection}_swipe_app",null)
    }

    fun setSwipeApp(context:Context,swipeDirection:String,appPackage:String?){
        setString(context,"${swipeDirection}_swipe_app", appPackage)
    }

    fun getWidgetsOnSwipe(context:Context, swipeDirection:String):Boolean{
        return getBoolean(context,"${swipeDirection}_swipe_widgets",false)
    }

    fun setWidgetsOnSwipe(context:Context, swipeDirection:String,set: Boolean){
        setBoolean(context,"${swipeDirection}_swipe_widgets", set)
    }

    fun getUsername(context: Context):String? {
        return getString(context,USER_NAME,getDummyName(context))
    }

    fun getDummyName(context: Context):String? {
        return getString(context,DUMMY_NAME,"")
    }

    fun saveImageData(context: Context, imageData: ImageData) {
        val previousImageData:ImageData? = getImageData(context)
        if (previousImageData != null){
            if(previousImageData.id == imageData.id){
                // must be saved/overwritten for changes other than image url
                val jsonString = Json.encodeToString(imageData)
                setImageDataString(context,jsonString)
            } else {
                val jsonString = Json.encodeToString(imageData)
                setTempImageData(context,jsonString)
            }
        } else {
            // must be saved/overwritten for changes other than image url
            val jsonString = Json.encodeToString(imageData)
            setTempImageData(context,jsonString)
        }
    }
    fun setImageDataString(context: Context,jsonString:String) {
        setString(context,KEY_IMAGE_DATA,jsonString)
    }
    fun getImageDataString(context: Context,default:String?): String? {
        return getString(context,KEY_IMAGE_DATA,default)
    }
    fun getImageData(context: Context): ImageData? {
        val jsonString = getImageDataString(context,null)
        return jsonString?.let { Json.decodeFromString(it) }
    }
    fun getTempImageData(context: Context): ImageData? {
        val jsonString = getString(context,KEY_TEMP_IMAGE_DATA,null)
        return jsonString?.let { Json.decodeFromString(it) }
    }
    fun setTempImageData(context: Context,jsonString:String){
        setString(context,KEY_TEMP_IMAGE_DATA,jsonString)
        setBoolean(context,IMAGE_AVAILABLE,true)
    }
    fun newImageAvailable(context: Context):Boolean{
        return getBoolean(context,IMAGE_AVAILABLE,false)
    }
    fun setImageDownloaded(context: Context){
        val tempImageData:ImageData? = getTempImageData(context)
        val jsonString = Json.encodeToString(tempImageData)
        setImageDataString(context,jsonString)
        setBoolean(context,IMAGE_AVAILABLE,false)
    }

    fun getFeedbackDialogShown(context: Context):Boolean {
        return getBoolean(context,FEEDBACK_DIALOG,false)
    }
    fun setFeedbackDialogShown(context: Context){
        setBoolean(context,FEEDBACK_DIALOG,true)
    }

    fun getWallpaperApplied(context: Context):Boolean {
        return getBoolean(context,WALLPAPER_SET,true)
    }
    fun setWallpaperApplied(context: Context,applied : Boolean){
        setBoolean(context,WALLPAPER_SET,applied)
    }
    fun getKeyboardLocale(context: Context): Locale {
        // 1. Get the raw preference (default to "system" if not set)
        val savedTag = getString(context, KEYBOARD_LOCALE, "system")
        // 2. If user selected a specific language manually, return it
        if (savedTag != null && savedTag != "system") {
            return Locale.forLanguageTag(savedTag)
        }
        // 3. "Follow System" Logic:
        // Get the device's top preferred locale
        val deviceLocale = LocaleListCompat.getAdjustedDefault()[0] ?: Locale.ENGLISH
        val supportedLocales = KeyboardLocale.getSupportedLocales()
        // 4. Find the best match in your supported list
        // First try exact match (fr-FR == fr-FR)
        // Then try language match (fr-FR matches fr)
        val bestMatch = supportedLocales.firstOrNull { it == deviceLocale }
            ?: supportedLocales.firstOrNull { it.language == deviceLocale.language }
            ?: Locale.ENGLISH
        return bestMatch
    }
    fun setKeyboardLocale(context: Context,locale: Locale) {
        setString(context,KEYBOARD_LOCALE,locale.toLanguageTag())
    }
    fun setBatterySaver(context: Context,enabled:Boolean){
        setBoolean(context,BATTERY_SAVER_MODE,enabled)
    }
    fun isBatterySaver(context: Context): Boolean {
        return getBoolean(context,BATTERY_SAVER_MODE,false)
    }
    fun setTopBarVisible(context: Context,enabled: Boolean){
        setBoolean(context,TOP_BAR_VISIBLE,enabled)
    }
    fun isTopBarVisible(context: Context): Boolean {
        return getBoolean(context,TOP_BAR_VISIBLE,false);
    }
}

@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.jeerovan.comfer

import com.jeerovan.comfer.ui.rememberThumbReach
import androidx.compose.ui.input.nestedscroll.nestedScroll

import com.jeerovan.comfer.utils.FlowerShape
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import androidx.compose.ui.graphics.Shape
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.platform.testTag
import com.jeerovan.comfer.notifications.NotificationPreferences
import com.jeerovan.comfer.notifications.reachableHeightDp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BatterySaver
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ColorLens
import androidx.compose.material.icons.filled.Grain
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.InvertColors
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SmartButton
import androidx.compose.material.icons.filled.Support
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DividerDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.jeerovan.comfer.ui.theme.ComferTheme
import com.jeerovan.comfer.utils.CommonUtil.isDefaultLauncher
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jeerovan.comfer.utils.CommonUtil.getKeyTextObject
import com.jeerovan.comfer.utils.CommonUtil.getShapeFromShape
import com.jeerovan.comfer.utils.CommonUtil.getShapeFromString
import com.jeerovan.comfer.utils.CommonUtil.getUriPath
import com.jeerovan.comfer.utils.CommonUtil.openUrl
import com.jeerovan.comfer.utils.PebbleShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.Locale
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow

data class IconPackInfo(
    val name: String,
    val packageName: String,
    val icon: Drawable
)

private enum class BackupRestoreOperation { BACKUP, RESTORE }

class SettingsActivity : AppCompatActivity() {
    companion object {
        fun open(context: android.content.Context): Boolean {
            // Internal navigation stays in the launcher's task, like the notification inbox.
            return launchInternalActivity(context, Intent(context, SettingsActivity::class.java))
        }
    }
    private val settingsViewModel: SettingsViewModel by viewModels()
    private val refreshInventory: AppInfoViewModel by viewModels()
    private val launchStartedAtMs = SystemClock.elapsedRealtime()
    private val launchTraceCookie = hashCode()
    private var firstLayoutReported = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NotificationPreferences.initialize(this)
        PerformanceTrace.beginAsync("settingsLaunch", launchTraceCookie)
        PerformanceTrace.begin("settingsActivityCreate")
        // Start the activity-scoped snapshot load before Compose first accesses the
        // ViewModel. Warm preference/package stages finish while window setup runs,
        // avoiding a second full settings publication after first layout.
        settingsViewModel.loadSettings()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        // Only set colors for Android 14 and below to avoid deprecation warnings
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        // Handle display cutout
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        setContent {
            ComferTheme {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .onGloballyPositioned {
                            if (!firstLayoutReported) {
                                firstLayoutReported = true
                                val elapsedMs = SystemClock.elapsedRealtime() - launchStartedAtMs
                                if (BuildConfig.DEBUG) {
                                    Log.i("SettingsLaunch", "firstLayoutMs=$elapsedMs")
                                }
                                PerformanceTrace.endAsync("settingsLaunch", launchTraceCookie)
                                try {
                                    reportFullyDrawn()
                                } catch (e: RuntimeException) {
                                    // Some multi-user OEM builds reject the framework's
                                    // internal report broadcast from secondary users.
                                    Log.w("SettingsLaunch", "Could not report fully drawn", e)
                                }
                            }
                        },
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f)
                ) {
                    SettingsScreen(settingsViewModel) {
                        if (!RenderedIconCache.hasInventoryObserver) refreshInventory.reloadList()
                        settingsViewModel.refreshAppIcons()
                    }
                }
            }
        }
        PerformanceTrace.end()
        if (BuildConfig.DEBUG) {
            Log.i(
                "SettingsLaunch",
                "setContentReturnMs=${SystemClock.elapsedRealtime() - launchStartedAtMs}",
            )
        }
    }
    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            // required to load notification change settings (example)
            settingsViewModel.loadSettings()
        }
    }
}

@Composable
fun SettingsScreen(settingsViewModel: SettingsViewModel, onRefreshIcons: () -> Unit) {
    val iconRefresh by RenderedIconCache.refreshStatus.collectAsState()
    val settingsState by settingsViewModel.uiState.collectAsState()
    val context = LocalContext.current
    val resources = LocalResources.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isDefaultLauncherState by produceState(
        initialValue = false,
        lifecycleOwner,
        context
    ) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            value = withContext(Dispatchers.IO) { isDefaultLauncher(context) }
        }
    }
    val appVersion by produceState<String?>(initialValue = null, context) {
        value = withContext(Dispatchers.IO) { getAppVersion(context) }
    }
    val coroutineScope = rememberCoroutineScope()
    var backupRestoreOperation by remember {
        mutableStateOf<BackupRestoreOperation?>(null)
    }
    var pendingRestore by remember {
        mutableStateOf<Pair<Uri, RestorePreview>?>(null)
    }
    val stringShareWith = stringResource(R.string.title_share_with)
    val appSelectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.let {
                val direction = it.getStringExtra("swipe_direction")
                val packageName = it.getStringExtra("package_name")
                if (direction != null && packageName != null) {
                    settingsViewModel.setSwipeApp(direction, packageName)
                }
            }
        }
    }
    val requestWeatherLocation = rememberWeatherLocationSetup()
    var journalPassword by remember { mutableStateOf("") }
    var protectedNotesForBackup by remember { mutableStateOf(false) }
    var showJournalExportPassword by remember { mutableStateOf(false) }
    var authorizedJournalAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val journalAuthentication = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val action = authorizedJournalAction
        authorizedJournalAction = null
        if (result.resultCode == Activity.RESULT_OK) {
            coroutineScope.launch {
                try { ProtectionSession.completeAuthentication(context); action?.invoke() }
                catch (error: Exception) { Toast.makeText(context, localizedModuleMessage(resources, error.message), Toast.LENGTH_LONG).show() }
            }
        }
    }
    fun withJournalAuthorization(forceNotes: Boolean = false, action: () -> Unit) {
        coroutineScope.launch {
            val notesProtected = try { withContext(Dispatchers.IO) { com.jeerovan.comfer.notes.NotesBackup.requiresAuthentication(context) } } catch (error: Exception) { Toast.makeText(context, resources.getString(backupErrorLabel(error)), Toast.LENGTH_LONG).show(); return@launch }
            if (ProtectionSession.authorized() || (!forceNotes && !notesProtected && !com.jeerovan.comfer.journals.JournalProtection.requiresAuthentication(context))) action()
            else {
                val intent = context.getSystemService(android.app.KeyguardManager::class.java).createConfirmDeviceCredentialIntent(resources.getString(R.string.module_unlock_protected), resources.getString(R.string.module_authorize_backup))
                if (intent != null) { authorizedJournalAction = action; journalAuthentication.launch(intent) }
                else Toast.makeText(context, R.string.journal_lock_setup, Toast.LENGTH_LONG).show()
            }
        }
    }
    val createBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { destination ->
        if (destination != null) {
            backupRestoreOperation = BackupRestoreOperation.BACKUP
            coroutineScope.launch {
                try {
                    val summary = BackupRestoreManager.createBackup(
                        context = context,
                        destination = destination,
                        journalPassword = journalPassword.takeIf { it.isNotEmpty() },
                        appLocaleTags = AppCompatDelegate.getApplicationLocales()
                            .toLanguageTags(),
                    )
                    Toast.makeText(
                        context,
                        resources.getString(
                            R.string.backup_success,
                            summary.appListCount,
                            summary.folderCount,
                        ) + "\n" + resources.getString(R.string.tasks_backup_complete, summary.taskCount ?: 0, summary.taskListCount ?: 0),
                        Toast.LENGTH_LONG,
                    ).show()
                } catch (error: Exception) {
                    Toast.makeText(
                        context,
                        resources.getString(
                            R.string.backup_failed,
                            if (error is com.jeerovan.comfer.journals.JournalArchiveException) localizedModuleMessage(resources, error.message) else resources.getString(backupErrorLabel(error)),
                        ),
                        Toast.LENGTH_LONG,
                    ).show()
                } finally {
                    backupRestoreOperation = null
                }
            }
        }
    }
    val openRestoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { source ->
        if (source != null) {
            backupRestoreOperation = BackupRestoreOperation.RESTORE
            coroutineScope.launch {
                try {
                    pendingRestore = source to BackupRestoreManager.inspectBackup(context, source)
                } catch (error: Exception) {
                    Toast.makeText(
                        context,
                        resources.getString(
                            R.string.restore_invalid,
                            if (error is com.jeerovan.comfer.journals.JournalArchiveException) localizedModuleMessage(resources, error.message) else resources.getString(backupErrorLabel(error)),
                        ),
                        Toast.LENGTH_LONG,
                    ).show()
                } finally {
                    backupRestoreOperation = null
                }
            }
        }
    }

    fun updateWeatherWidget(enabled: Boolean) {
        settingsViewModel.setWeatherWidgetEnabled(enabled)
        if (enabled) requestWeatherLocation(false)
    }

    val leftSwipeApp = settingsState.leftSwipeApp
    val rightSwipeApp = settingsState.rightSwipeApp

    val isLeftSwipeWidgets = settingsState.isLeftSwipeWidgets
    val isRightSwipeWidgets = settingsState.isRightSwipeWidgets

    val iconShape = settingsState.iconShape
    val iconSize = settingsState.iconSize - 10
    val iconShapeString = settingsState.iconShapeString
    val iconPackPackage = settingsState.iconPackPackage

    val quickAppsLayout = settingsState.quickAppsLayout
    val appDrawerLayout = settingsState.appDrawerLayout
    var showDisclosure by remember { mutableStateOf(false) }
    var showLocaleSelection by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

    val textSavingBattery = stringResource(R.string.text_saving_battery)

    fun checkShowDiscloseOrPermissionIntent(){
        if(settingsState.hasNotificationAccess){
            settingsViewModel.requestNotificationPermission(context)
        } else {
            showDisclosure = true
        }
    }
    fun changeAppLanguage(locale:Locale){
        /*val appLocale: LocaleListCompat = LocaleListCompat.forLanguageTags(locale.toLanguageTag())
        AppCompatDelegate.setApplicationLocales(appLocale)*/
        showLocaleSelection = false
        val intent = Intent(context, LanguageUpdateActivity::class.java).apply {
            putExtra(LanguageUpdateActivity.EXTRA_LOCALE_TAG, locale.toLanguageTag())
            // Add flags to ensure it starts a new clean flow if needed
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.startActivity(intent)
    }

    var howtoGuideShown by remember { mutableStateOf(true) }
    val howtoGuideKey = "howto_guide_shown_key"
    LaunchedEffect(Unit) {
        howtoGuideShown = settingsViewModel.isStepGuideShown(context, howtoGuideKey)
    }
    SettingsNavigation(onLanguage = { showLocaleSelection = true }) { page ->
        when (page) {
            SettingsPage.WALLPAPERS -> {
                item(key = "wallpaper-auto") {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_auto_wallpapers)) },
                        supportingContent = { Text(stringResource(R.string.auto_wallpaper_text)) },
                        leadingContent = {
                            Icon(
                                Icons.Filled.Wallpaper,
                                contentDescription = stringResource(R.string.icon_wallpaper)
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = settingsState.autoWallpapers,
                                enabled = !settingsState.isBatterySaver,
                                onCheckedChange = { settingsViewModel.setAutoWallpapers(it) }
                            )
                        },
                        modifier = Modifier.clickable {
                            if (!settingsState.isBatterySaver) settingsViewModel.setAutoWallpapers(!settingsState.autoWallpapers)
                            else Toast.makeText(context, textSavingBattery, Toast.LENGTH_SHORT).show()
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                if(!settingsState.autoWallpapers)item(key = "wallpaper-monochrome") {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_monochrome)) },
                        supportingContent = { Text(stringResource(R.string.title_color_less_world)) },
                        leadingContent = {
                            Icon(
                                Icons.Filled.InvertColors,
                                contentDescription = stringResource(R.string.icon_monochrome)
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = settingsState.monochrome,
                                onCheckedChange = {
                                    if(!settingsState.isBatterySaver) {
                                        settingsViewModel.setMonochrome(it)
                                    } else {
                                        Toast.makeText(context,textSavingBattery,Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                        },
                        modifier = Modifier.clickable {
                            if (!settingsState.isBatterySaver) {
                                settingsViewModel.setMonochrome(!settingsState.monochrome)
                            } else {
                                Toast.makeText(context,textSavingBattery,Toast.LENGTH_SHORT).show()
                            }
                                                      },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                if (settingsState.autoWallpapers) item(key = "wallpaper-motion") {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_wallpaper_motion)) },
                        supportingContent = { Text(stringResource(R.string.wallpaper_motion_text)) },
                        leadingContent = {
                            Icon(
                                painter = painterResource(R.drawable.outline_motion_mode_24),
                                contentDescription = stringResource(R.string.icon_wallpaper_motion)
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = settingsState.wallpaperMotionEnabled,
                                onCheckedChange = { settingsViewModel.setWallpaperMotion(it) }
                            )
                        },
                        modifier = Modifier.clickable { settingsViewModel.setWallpaperMotion(!settingsState.wallpaperMotionEnabled) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                if (settingsState.autoWallpapers) item(key = "wallpaper-3d") {
                    com.jeerovan.comfer.spatial.LocalWallpaperSetting(ownWallpapers = settingsState.wallpaperDirectory != null)
                }
                if(settingsState.autoWallpapers){
                    item(key = "wallpaper-frequency") {
                        SelectOptionsWithListItemSettingItem(
                            stringResource(R.string.title_wallpaper_frequency),
                            stringResource(R.string.wallpaper_frequency_text),
                            {Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.icon_wallpaper_frequency))},
                            settingsState.wallpaperFrequency,
                            {frequency -> settingsViewModel.setWallpaperFrequency(frequency)},
                            arrayOf(getKeyTextObject("Hourly",context),getKeyTextObject("Daily",context))
                        )
                    }
                }
                if(settingsState.autoWallpapers)item(key = "wallpaper-own") {
                    SelectSetOwnWallpapersDirectory(
                        isDefaultLauncher = isDefaultLauncherState,
                        onSelectDirectory = { directoryUri -> settingsViewModel.setWallpaperDirectory(directoryUri)},
                        selectedDirectory = settingsState.wallpaperDirectory)
                }
                if (settingsState.autoWallpapers) item(key = "wallpaper-change") {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_change_wallpaper)) },
                        supportingContent = { Text(stringResource(R.string.change_wallpaper_text)) },
                        leadingContent = {
                            Icon(Icons.Filled.Wallpaper, contentDescription = stringResource(R.string.icon_wallpaper_change))
                        },
                        modifier = Modifier.clickable { settingsViewModel.signalToChangeWallpaper() },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                if(isDefaultLauncherState){
                    item {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.title_lock_screen)) },
                            supportingContent = { Text(stringResource(R.string.lock_screen_wallpaper_text)) },
                            leadingContent = {
                                Icon(
                                    painter = painterResource(R.drawable.outline_mobile_lock_portrait_24),
                                    contentDescription = stringResource(R.string.icon_lock_screen_wallpaper)
                                )
                            },
                            trailingContent = {
                                Switch(
                                    checked = settingsState.wallpaperOnLockScreen,
                                    onCheckedChange = { settingsViewModel.setWallpaperOnLockScreen(it) }
                                )
                            },
                            modifier = Modifier.clickable { settingsViewModel.setWallpaperOnLockScreen(!settingsState.wallpaperOnLockScreen) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                        )
                    }
                }
            }
            SettingsPage.ICONS -> {
                item {
                    val refreshing = iconRefresh == IconRefreshStatus.Refreshing
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.refresh_app_icons)) },
                        supportingContent = {
                            when (iconRefresh) {
                                IconRefreshStatus.Refreshing -> Text(stringResource(R.string.refreshing_app_icons))
                                IconRefreshStatus.Complete -> Text(stringResource(R.string.app_icons_refreshed))
                                IconRefreshStatus.Failed -> Text(stringResource(R.string.app_icons_refresh_failed))
                                IconRefreshStatus.Idle -> Unit
                            }
                        },
                        leadingContent = { Icon(Icons.Default.Refresh, contentDescription = null) },
                        modifier = Modifier.clickable(enabled = !refreshing, onClick = onRefreshIcons),
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_app_icon_size)) },
                        supportingContent = { Text("${settingsState.iconSize} dp") },
                        leadingContent = {
                            Icon(
                                painter = painterResource(R.drawable.outline_photo_size_select_small_24),
                                contentDescription = stringResource(R.string.icon_app_icon_size)
                            )
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { settingsViewModel.changeIconSize(increase = false) }) {
                                    Icon(
                                        painter = painterResource(R.drawable.outline_remove_24),
                                        contentDescription = stringResource(R.string.button_decrease_app_icon_size)
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(56.dp)
                                        .clip(CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(settingsState.iconSize.dp) // Adjust preview size
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.onSurface)
                                    )
                                }
                                IconButton(onClick = { settingsViewModel.changeIconSize(increase = true) }) {
                                    Icon(Icons.Default.Add, contentDescription = stringResource(R.string.button_increase_app_icon_size))
                                }
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                item {
                    IconShapeSettingItem(currentShape = iconShapeString,
                        onShapeChange = {
                            newShape ->
                            settingsViewModel.setIconShape(newShape)
                        }
                    )
                }
                item {
                    IconPackSettingItem(
                        currentPack = iconPackPackage,
                       onSetPack = { pack ->
                           settingsViewModel.setIconPackPackage(pack)
                       } )
                }
                if(settingsState.autoWallpapers || settingsState.monochrome )item{
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_themed_icons)) },
                        supportingContent = { Text(stringResource(R.string.themed_icons_text)) },
                        leadingContent = {
                            Icon(
                                Icons.Filled.ColorLens,
                                contentDescription = stringResource(R.string.icon_themed_icons)
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = settingsState.showThemedIcons,
                                onCheckedChange = {
                                    if(!settingsState.isBatterySaver){
                                        settingsViewModel.setThemedIcons(it)
                                    } else {
                                        Toast.makeText(context,textSavingBattery,Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                        },
                        modifier = Modifier.clickable {
                            if(!settingsState.isBatterySaver) {
                                settingsViewModel.setThemedIcons(!settingsState.showThemedIcons)
                            } else {
                                Toast.makeText(context,textSavingBattery,Toast.LENGTH_SHORT).show()
                            }
                                                      },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_notification_badges)) },
                        supportingContent = { Text(stringResource(R.string.requires_notification_permission)) },
                        leadingContent = {
                            Icon(
                                painter = painterResource(R.drawable.outline_notifications_unread_24),
                                contentDescription = stringResource(R.string.icon_notification_badges)
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = settingsState.hasNotificationAccess,
                                onCheckedChange = { checkShowDiscloseOrPermissionIntent() }
                            )
                        },
                        modifier = Modifier.clickable { checkShowDiscloseOrPermissionIntent() },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
            }
            SettingsPage.HOME -> {
                item {
                    ListItem(
                        headlineContent = {
                            Row {
                                Text(stringResource(R.string.title_custom_widgets))
                            }
                        },
                        supportingContent = { Text(stringResource(R.string.custom_widgets_text)) },
                        leadingContent = {
                            Icon(
                                painter = painterResource(R.drawable.outline_custom_widgets_24),
                                contentDescription = stringResource(R.string.icon_custom_widgets)
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = settingsState.hasCustomWidgets,
                                onCheckedChange = { settingsViewModel.setCustomWidgets(it) }
                            )
                        },
                        modifier = Modifier.clickable {
                            settingsViewModel.setCustomWidgets(!settingsState.hasCustomWidgets)
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                if (!settingsState.hasCustomWidgets) {
                    item {
                        ListItem(
                            headlineContent = {
                                Text(stringResource(R.string.weather_widget_title))
                            },
                            supportingContent = {
                                Text(stringResource(R.string.weather_widget_summary))
                            },
                            leadingContent = {
                                Icon(
                                    Icons.Filled.Cloud,
                                    contentDescription = stringResource(R.string.weather_widget_title),
                                )
                            },
                            trailingContent = {
                                Switch(
                                    checked = settingsState.showWeatherWidget,
                                    onCheckedChange = ::updateWeatherWidget,
                                )
                            },
                            modifier = Modifier.clickable {
                                updateWeatherWidget(!settingsState.showWeatherWidget)
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
                item {
                    val layoutOptions:Map<String,Painter> = mapOf(
                        "linear" to painterResource(R.drawable.layout_linear),
                        "circular" to painterResource(R.drawable.layout_circular)
                    )
                    AppsLayoutSettingItem(
                        title = stringResource(R.string.title_quick_apps_layout),
                        subtitle = stringResource(R.string.quick_apps_layout_text),
                        leadingPainter = painterResource(R.drawable.outline_apps_24),
                        layoutOptions = layoutOptions,
                        selectedLayout = quickAppsLayout,
                        onLayoutSelected = { layout -> settingsViewModel.setQuickAppsLayout(layout)}
                    )
                }
                item {
                    val intent = Intent(context, AppSelectionActivity::class.java).apply {
                        putExtra("swipe_direction", "left")
                    }
                    SwipeActionSettingItem(
                        headline = stringResource(R.string.title_left_swipe_action),
                        icon = {
                            Icon(
                                Icons.AutoMirrored.Default.ArrowBack,
                                contentDescription = stringResource(R.string.icon_left_swipe_action)
                            )
                        },
                        selectedApp = leftSwipeApp, // Your state variable
                        isWidgetsSelected = isLeftSwipeWidgets, // Your state variable
                        onAppSelectionClick = {
                            // This now launches the app selection activity
                            appSelectionLauncher.launch(intent)
                        },
                        onWidgetsSelectionClick = {
                            settingsViewModel.setWidgetsOnSwipe("left")
                        },
                        iconShape = getShapeFromShape(iconShape, iconSize.dp)
                    )
                }
                item {
                    val intent = Intent(context, AppSelectionActivity::class.java).apply {
                        putExtra("swipe_direction", "right")
                    }
                    SwipeActionSettingItem(
                        headline = stringResource(R.string.title_right_swipe_action),
                        icon = {
                            Icon(
                                Icons.AutoMirrored.Default.ArrowForward,
                                contentDescription = stringResource(R.string.icon_right_swipe_action)
                            )
                        },
                        selectedApp = rightSwipeApp, // Your state variable
                        isWidgetsSelected = isRightSwipeWidgets, // Your state variable
                        onAppSelectionClick = {
                            // This now launches the app selection activity
                            appSelectionLauncher.launch(intent)
                        },
                        onWidgetsSelectionClick = {
                            settingsViewModel.setWidgetsOnSwipe("right")
                        },
                        iconShape = getShapeFromShape(iconShape, iconSize.dp)
                    )
                }
                item {
                    ListItem(
                        headlineContent = {
                            Row {
                                Text(stringResource(R.string.title_swipe_gestures))
                            }
                                          },
                        supportingContent = { Text(stringResource(R.string.swipe_gestures_text)) },
                        leadingContent = { Icon(painter = painterResource(R.drawable.outline_gesture_24),
                            contentDescription = stringResource(R.string.icon_swipe_gestures)) },
                        trailingContent = {
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = stringResource(R.string.icon_arrow_right)
                            )
                        },
                        modifier = Modifier.clickable {
                            context.startActivity(Intent(context, GestureShortcutActivity::class.java))
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_status_bar)) },
                        supportingContent = { Text(stringResource(R.string.show_hide_status_bar)) },
                        leadingContent = {
                            Icon(
                                Icons.Filled.SmartButton,
                                contentDescription = stringResource(R.string.title_status_bar)
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = settingsState.topBarVisible,
                                onCheckedChange = { settingsViewModel.setTopBarVisible(it) }
                            )
                        },
                        modifier = Modifier.clickable { settingsViewModel.setTopBarVisible(!settingsState.topBarVisible) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
            }
            SettingsPage.DRAWER -> {
                item {
                    val layoutOptions:Map<String,Painter> = mapOf(
                        "linear" to painterResource(R.drawable.outline_apps_24),
                        "circular" to painterResource(R.drawable.layout_comfer)
                    )
                    AppsLayoutSettingItem(
                        title = stringResource(R.string.title_app_drawer_layouts),
                        subtitle = stringResource(R.string.app_drawer_layouts_text),
                        leadingPainter = painterResource(R.drawable.outline_apps_24),
                        layoutOptions = layoutOptions,
                        selectedLayout = appDrawerLayout,
                        onLayoutSelected = { layout -> settingsViewModel.setAppDrawerLayout(layout)}
                    )
                }
                if (appDrawerLayout != "circular") {
                    item {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.show_app_titles)) },
                            supportingContent = {
                                Text(stringResource(R.string.show_app_titles_summary))
                            },
                            leadingContent = {
                                Icon(
                                    Icons.Filled.TextFields,
                                    contentDescription = stringResource(R.string.show_app_titles),
                                )
                            },
                            trailingContent = {
                                Switch(
                                    checked = settingsState.showAppTitles,
                                    onCheckedChange = settingsViewModel::setShowAppTitles,
                                )
                            },
                            modifier = Modifier.clickable {
                                settingsViewModel.setShowAppTitles(!settingsState.showAppTitles)
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_alphabetical_order)) },
                        supportingContent = { Text(stringResource(R.string.alphabetical_order_text)) },
                        leadingContent = {
                            Icon(
                                Icons.AutoMirrored.Filled.Sort,
                                contentDescription = stringResource(R.string.icon_alphabetical_order)
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = settingsState.arrangeInAlphabeticalOrder,
                                onCheckedChange = { settingsViewModel.setAlphabeticalOrder(it) }
                            )
                        },
                        modifier = Modifier.clickable { settingsViewModel.setAlphabeticalOrder(!settingsState.arrangeInAlphabeticalOrder) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                item { SectionHeader(stringResource(R.string.title_apps_list)) }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_manage_app_list)) },
                        supportingContent = { Text(stringResource(R.string.manage_app_list_text)) },
                        leadingContent = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = stringResource(R.string.icon_manage_app_list)) },
                        trailingContent = {
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = stringResource(R.string.icon_arrow_right)
                            )
                        },
                        modifier = Modifier.clickable {
                            context.startActivity(Intent(context, ManageAppListActivity::class.java))
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
            }
            SettingsPage.PROTECTION -> {
                item { ProtectionTimeoutSetting(settingsState.protectionTimeoutSeconds, settingsViewModel::setProtectionTimeout) }
            }
            SettingsPage.BACKUP -> {
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_backup)) },
                        supportingContent = { Text(stringResource(R.string.backup_summary)) },
                        leadingContent = {
                            Icon(
                                Icons.Filled.Backup,
                                contentDescription = stringResource(R.string.title_backup),
                            )
                        },
                        trailingContent = {
                            if (backupRestoreOperation == BackupRestoreOperation.BACKUP) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        },
                        modifier = Modifier.clickable(enabled = backupRestoreOperation == null) {
                            coroutineScope.launch {
                            protectedNotesForBackup = try { withContext(Dispatchers.IO) { com.jeerovan.comfer.notes.NotesBackup.requiresAuthentication(context) } } catch (error: Exception) { Toast.makeText(context, resources.getString(backupErrorLabel(error)), Toast.LENGTH_LONG).show(); return@launch }
                            if (com.jeerovan.comfer.journals.JournalProtection.requiresAuthentication(context) || protectedNotesForBackup) {
                                journalPassword = ""; showJournalExportPassword = true
                            } else if (!launchDocumentPickerSafely {
                                    journalPassword = ""
                                    createBackupLauncher.launch(
                                        BackupRestoreManager.suggestedFileName()
                                    )
                                }) {
                                Toast.makeText(
                                    context,
                                    R.string.backup_document_picker_unavailable,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_restore)) },
                        supportingContent = { Text(stringResource(R.string.restore_summary)) },
                        leadingContent = {
                            Icon(
                                Icons.Filled.Restore,
                                contentDescription = stringResource(R.string.title_restore),
                            )
                        },
                        trailingContent = {
                            if (backupRestoreOperation == BackupRestoreOperation.RESTORE) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        },
                        modifier = Modifier.clickable(enabled = backupRestoreOperation == null) {
                            // Older DocumentsUI providers report ZIP files with
                            // vendor-specific MIME types. Let the user select any
                            // file; the restore preflight strictly validates ZIP
                            // structure, manifest, version, and checksums.
                            if (!launchDocumentPickerSafely {
                                    openRestoreLauncher.launch(arrayOf("*/*"))
                                }) {
                                Toast.makeText(
                                    context,
                                    R.string.backup_document_picker_unavailable,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
            SettingsPage.PERFORMANCE -> {
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_battery_saver)) },
                        supportingContent = { Text(stringResource(R.string.battery_saver_text)) },
                        leadingContent = {
                            Icon(
                                Icons.Filled.BatterySaver,
                                contentDescription = stringResource(R.string.title_battery_saver)
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = settingsState.isBatterySaver,
                                onCheckedChange = { settingsViewModel.setBatterySaver(it) }
                            )
                        },
                        modifier = Modifier.clickable { settingsViewModel.setBatterySaver(!settingsState.isBatterySaver) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
            }
            SettingsPage.SUPPORT -> {
                item { SocialLinksRow() }
                item {
                    val scale = if (!howtoGuideShown) {
                        val infiniteTransition = rememberInfiniteTransition(label = "howToGuidePulse")
                        infiniteTransition.animateFloat(
                            initialValue = 1.07f,
                            targetValue = 1f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(1000, easing = FastOutSlowInEasing),
                                repeatMode = RepeatMode.Reverse
                            ),
                            label = "howToGuideScale",
                        ).value
                    } else {
                        1f
                    }
                    var howtoGuideModifier  = Modifier
                        .then(if (!howtoGuideShown) Modifier.graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                        } else Modifier)
                        .clickable {
                            if(!howtoGuideShown) {
                                settingsViewModel.setStepGuideShown(context, howtoGuideKey)
                                howtoGuideShown = true
                            }
                            context.startActivity(Intent(context, GuideActivity::class.java))
                        }
                    ListItem(
                        modifier = howtoGuideModifier,
                        headlineContent = { Text(stringResource(R.string.title_how_to)) },
                        supportingContent = { Text(stringResource(R.string.app_guide_title)) },
                        leadingContent = { Icon(painter = painterResource(R.drawable.outline_gesture_24),
                            contentDescription = stringResource(R.string.icon_how_to_guide)) },
                        trailingContent = {
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = stringResource(R.string.icon_arrow_right)
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                item {
                    val context = LocalContext.current
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_report_issue)) },
                        leadingContent = {
                            Icon(
                                Icons.Filled.Support,
                                contentDescription = stringResource(R.string.icon_support))
                        },
                        trailingContent = {
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = stringResource(R.string.icon_arrow_right)
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable {
                            openUrl("https://github.com/jeerovan/Comfer/issues",context)
                        }
                    )
                }
                item {
                    val context = LocalContext.current
                    val packageName = context.packageName
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_feedback)) },
                        leadingContent = { Icon(painter = painterResource(R.drawable.outline_star_rate_24), contentDescription = stringResource(R.string.icon_feedback)) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable {
                            try {
                                // Try to open the Play Store app directly
                                val playStoreIntent = Intent(Intent.ACTION_VIEW,
                                    "market://details?id=$packageName".toUri())
                                context.startActivity(playStoreIntent)
                            } catch (_: Exception) {
                                // If Play Store is not installed, open in a web browser
                                openUrl(
                                    "https://play.google.com/store/apps/details?id=$packageName",
                                    context,
                                )
                            }
                        }
                    )
                }
                item {
                    val context = LocalContext.current
                    val packageName = context.packageName
                    val playStoreUrl = "https://play.google.com/store/apps/details?id=$packageName"
                    val shareText = stringResource(R.string.share_app_text)
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_share_app)) },
                        leadingContent = { Icon(Icons.Default.Share, contentDescription = stringResource(R.string.icon_share_app)) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable {
                            // Create a share intent
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(
                                    Intent.EXTRA_TEXT,
                                    "$shareText $playStoreUrl"
                                )
                            }
                            // Use a chooser to show the Android share sheet
                            context.startActivity(Intent.createChooser(shareIntent, stringShareWith))
                        }
                    )
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.title_app_version)) },
                        supportingContent = { Text(appVersion.orEmpty()) },
                        leadingContent = { Icon(Icons.Default.Info, contentDescription = stringResource(R.string.icon_app_version)) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                if(saveLogs)item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.ui_logs)) },
                        supportingContent = { Text(stringResource(R.string.ui_app_logs)) },
                        leadingContent = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = stringResource(R.string.ui_app_logs)) },
                        trailingContent = {
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = stringResource(R.string.ui_view)
                            )
                        },
                        modifier = Modifier.clickable {
                            context.startActivity(Intent(context, LogcatViewActivity::class.java))
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                if(saveCrashes)item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.ui_crash_logs)) },
                        supportingContent = { Text(stringResource(R.string.ui_view_uncaught_exceptions)) },
                        leadingContent = {
                            Icon(
                                Icons.Default.Menu,
                                contentDescription = stringResource(R.string.ui_view_crash_logs))
                        },
                        trailingContent = {
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = stringResource(R.string.ui_go)
                            )
                        },
                        modifier = Modifier.clickable {
                            context.startActivity(Intent(context, CrashViewActivity::class.java))
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                item { SectionHeader(stringResource(R.string.more_from_jeerovan)) }
                item {
                    PromoAppSection(
                        title = "FiFe",
                        subtitle = stringResource(R.string.fife_subtitle),
                        logoPainter = painterResource(R.drawable.fife_logo),
                        onClick = {
                            openUrl(
                                "https://play.google.com/store/apps/details?id=com.jeerovan.fife",
                                context,
                            )
                        }
                    )
                }
                item {
                    PromoAppSection(
                        title = "TechNews24",
                        subtitle = "AI & Tech News",
                        logoPainter = painterResource(R.drawable.technews24),
                        onClick = {
                            openUrl(
                                "https://play.google.com/store/apps/details?id=app.technews24",
                                context,
                            )
                        }
                    )
                }
            }
        }
    }
    if (showJournalExportPassword) com.jeerovan.comfer.journals.JournalExportPasswordDialog(
        onDismiss = { showJournalExportPassword = false; journalPassword = "" },
        onConfirm = { password ->
            journalPassword = password
            showJournalExportPassword = false
            withJournalAuthorization { launchDocumentPickerSafely { createBackupLauncher.launch(BackupRestoreManager.suggestedFileName()) } }
        },
    )
    pendingRestore?.let { (source, preview) ->
        val createdAt = remember(preview.createdAtEpochMs) {
            java.text.DateFormat.getDateTimeInstance().format(Date(preview.createdAtEpochMs))
        }
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text(stringResource(R.string.title_restore)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(
                            R.string.restore_backup_summary,
                            preview.sourceVersionName,
                            createdAt,
                        ),
                    )
                    if (preview.journalsEncrypted || preview.notesEncrypted) OutlinedTextField(journalPassword, { journalPassword = it }, label = { Text(stringResource(R.string.journal_password)) }, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        withJournalAuthorization(forceNotes = preview.notesProtected || preview.journalsEncrypted) {
                        pendingRestore = null
                        backupRestoreOperation = BackupRestoreOperation.RESTORE
                        coroutineScope.launch {
                            try {
                                val result = BackupRestoreManager.restoreBackup(context, source, journalPassword.takeIf { it.isNotEmpty() })
                                Toast.makeText(
                                    context,
                                    resources.getString(R.string.restore_success),
                                    Toast.LENGTH_LONG,
                                ).show()
                                restartAfterRestore(context, result.appLocaleTags)
                            } catch (error: Exception) {
                                pendingRestore = source to preview
                                Toast.makeText(
                                    context,
                                    resources.getString(
                                        R.string.restore_failed,
                                        if (error is com.jeerovan.comfer.journals.JournalArchiveException) localizedModuleMessage(resources, error.message) else resources.getString(backupErrorLabel(error)),
                                    ),
                                    Toast.LENGTH_LONG,
                                ).show()
                            } finally {
                                backupRestoreOperation = null
                            }
                        }
                        }
                    },
                ) {
                    Text(stringResource(R.string.title_restore))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestore = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    if (showDisclosure) {
        NotificationServicePermissionDisclosureScreen(
            onContinue = {
                // The user consented. Now we can send them to the settings.
                showDisclosure = false
                settingsViewModel.requestNotificationPermission(context)
            },
            onCancel = {
                // The user declined. Just hide the dialog.
                showDisclosure = false
            }
        )
    }
    if(showLocaleSelection) {
        LocaleSelectionDialog(
            onDismissRequest = { showLocaleSelection = false},
            onLocaleSelected = { locale -> changeAppLanguage(locale)}
        )
    }
}

private fun restartAfterRestore(context: Context, localeTags: String) {
    val currentLocaleTags = AppCompatDelegate.getApplicationLocales().toLanguageTags()
    if (currentLocaleTags != localeTags) {
        context.startActivity(
            Intent(context, LanguageUpdateActivity::class.java).apply {
                putExtra(LanguageUpdateActivity.EXTRA_LOCALE_TAG, localeTags)
                putExtra(LanguageUpdateActivity.EXTRA_LAUNCH_MAIN, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            },
        )
    } else {
        context.startActivity(
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            },
        )
    }
    (context as? Activity)?.finish()
}

@Composable
fun IconPackSettingItem(
    currentPack: String?,
    onSetPack: (String?) -> Unit
) {
    var showDialog by remember { mutableStateOf(false) }
    ListItem(
        modifier = Modifier.clickable { showDialog = true },
        headlineContent = {
            Row {
                Text(stringResource(R.string.title_icon_pack))
            }
                          },
        supportingContent = { Text(currentPack ?: stringResource(R.string.title_select_icon_app)) },
        leadingContent = {
            Icon(
                Icons.Filled.Grain,
                contentDescription = stringResource(R.string.icon_icon_shapes)
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )
    if (showDialog){
        IconPackSelectionDialog(
            currentPack = currentPack,
            onDismissRequest = {showDialog = false},
            onPackSelected = { pack:String? ->
                onSetPack(pack)
                showDialog = false
            }
        )
    }
}
@Composable
fun IconShapeSettingItem(
    currentShape: String? = "circle",
    onShapeChange: (String) -> Unit
) {
    var showDialog by remember { mutableStateOf(false) }
    val currentShape:Shape = getShapeFromString(currentShape)

    ListItem(
        modifier = Modifier.clickable { showDialog = true },
        headlineContent = { Text(stringResource(R.string.title_icon_shapes)) },
        supportingContent = { Text(stringResource(R.string.icon_shapes_text)) },
        leadingContent = {
            Icon(
                painter = painterResource(R.drawable.outline_blur_circular_24),
                contentDescription = stringResource(R.string.icon_icon_shapes)
            )
        },
        trailingContent = {
            IconShapePreview(shape = currentShape)
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )

    if (showDialog) {
        ShapeSelectionDialog(
            onDismissRequest = { showDialog = false },
            onShapeSelected = { shapeName ->
                onShapeChange(shapeName)
                showDialog = false
            }
        )
    }
}
@Composable
fun SectionHeader(title: String) {
    Text(
        text = title.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    )
}

fun getAppVersion(context: Context): String? {
    return try {
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        packageInfo.versionName
    } catch (_: PackageManager.NameNotFoundException) {
        "N/A"
    }
}
@Composable
fun ShapeSelectionDialog(
    onDismissRequest: () -> Unit,
    onShapeSelected: (String) -> Unit
) {
    val shapesRowOne = mapOf(
        "circle" to CircleShape,
        "cloud" to FlowerShape(angle = 45.0f),
        "squircle" to RoundedCornerShape(0.0f)
    )
    val shapesRowTwo = mapOf(
        "flower" to FlowerShape(petalCount = 7),
        "cutcorner" to CutCornerShape(0.dp),
        "pebble" to PebbleShape()
    )

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.title_select_icon_shape)) },
        text = {
            Column {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    shapesRowOne.forEach { (name, shape) ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.clickable { onShapeSelected(name) }
                        ) {
                            IconShapePreview(
                                shape = shape,
                                size = 56.dp,
                                borderColor = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    shapesRowTwo.forEach { (name, shape) ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.clickable { onShapeSelected(name) }
                        ) {
                            IconShapePreview(
                                shape = shape,
                                size = 56.dp,
                                borderColor = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(R.string.cancel_text))
            }
        },
        properties = DialogProperties()
    )
}
@Composable
fun IconShapePreview(
    shape: Shape,
    size: Dp = 44.dp,
    borderColor: Color = MaterialTheme.colorScheme.outline
) {
    var iconShape = shape
    when (shape) {
        CircleShape -> {
            iconShape = shape
        }
        is RoundedCornerShape -> {
            val cornerRadius = size * 0.425f
            iconShape = RoundedCornerShape(cornerRadius)
        }

        is CutCornerShape -> {
            val cornerCut = size * 0.225f
            iconShape = CutCornerShape(cornerCut)
        }
    }
    Box(
        modifier = Modifier
            .size(size)
            .clip(iconShape)
            .border(width = 2.dp, color = borderColor, shape = iconShape)
    )
}

@Composable
fun SelectSetOwnWallpapersDirectory(
    isDefaultLauncher: Boolean,
    onSelectDirectory: (directory: String?) -> Unit,
    selectedDirectory: String?
) {
    val context = LocalContext.current
    val stringSetLauncherFirst = stringResource(R.string.set_launcher_first)
    val isChecked = selectedDirectory != null

    val directoryPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
        onResult = { uri ->
            if (uri?.path?.isNotEmpty() == true) {
                try {
                    // Take persistable URI permission so you can read the directory later
                    // across device restarts without prompting the user again.
                    val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION

                    context.contentResolver.takePersistableUriPermission(uri, takeFlags)
                    onSelectDirectory(uri.toString())
                } catch (e: SecurityException) {
                    e.printStackTrace()
                    // If persistable permission fails on specific custom ROMs,
                    // still try to pass the URI for temporary session usage.
                    onSelectDirectory(uri.toString())
                }
            } else {
                // Handle the case where the user cancels the picker.
                // If it was toggled from OFF to ON and cancelled, we revert the state.
                if (!isChecked) {
                    onSelectDirectory(null)
                }
            }
        }
    )

    // Helper function to avoid repeating the launch logic
    fun handleDirectoryToggle(check: Boolean) {
        if (check) {
            // Launch directly. The system picker handles all privacy boundaries.
            try {
                directoryPickerLauncher.launch(null)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(
                    context,
                    R.string.wallpaper_directory_picker_unavailable,
                    Toast.LENGTH_SHORT,
                ).show()
                onSelectDirectory(null)
            } catch (_: SecurityException) {
                Toast.makeText(
                    context,
                    R.string.wallpaper_directory_picker_unavailable,
                    Toast.LENGTH_SHORT,
                ).show()
                onSelectDirectory(null)
            }
        } else {
            onSelectDirectory(null)
        }
    }

    ListItem(
        headlineContent = {
            Text(stringResource(R.string.title_own_wallpapers))
        },
        supportingContent = {
            Text(getUriPath(selectedDirectory) ?: stringResource(R.string.wallpaper_directory_select))
        },
        leadingContent = {
            Icon(
                painter = painterResource(R.drawable.outline_wallpaper_directory),
                contentDescription = stringResource(R.string.icon_wallpaper_directory)
            )
        },
        trailingContent = {
            Switch(
                enabled = isDefaultLauncher,
                checked = isChecked,
                onCheckedChange = { checked -> handleDirectoryToggle(checked) }
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable {
            if (isDefaultLauncher) {
                handleDirectoryToggle(!isChecked)
            } else {
                Toast.makeText(context, stringSetLauncherFirst, Toast.LENGTH_SHORT).show()
            }
        }
    )
}


@Composable
fun NotificationServicePermissionDisclosureScreen(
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
                text = stringResource(R.string.notification_permission_text),
                textAlign = TextAlign.Center,
                fontSize = 16.sp
            )
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = stringResource(R.string.what_notification_permission_do_title),
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.what_notification_permission_do_text),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp)
            )
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = stringResource(R.string.what_notification_permission_do_not_title),
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.what_notification_permission_do_not_text),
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
@Composable
fun AppsLayoutSettingItem(
    title: String,
    subtitle: String,
    leadingPainter: Painter,
    layoutOptions: Map<String,Painter>,
    selectedLayout: String?,
    onLayoutSelected: (String) -> Unit
) {
    var showDialog by remember { mutableStateOf(false) }

    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        leadingContent = { Icon(
            painter = leadingPainter,
            contentDescription = stringResource(R.string.icon_apps_layout))
        },
        trailingContent = {
            layoutOptions[selectedLayout]?.let {
                Icon(
                    painter = it,
                    contentDescription = stringResource(R.string.icon_apps_layout),
                    modifier = Modifier.size(48.dp)
                )
            }
        },
        modifier = Modifier.clickable { showDialog = true },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(stringResource(R.string.title_choose_layout)) },
            text = {
                Column (modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    layoutOptions.forEach { (key, painter) ->
                        Icon(
                            painter = painter,
                            contentDescription = key,
                            modifier = Modifier
                                .size(if (key == "linear") 76.dp else 56.dp)
                                .clickable {
                                    showDialog = false
                                    onLayoutSelected(key)
                                }
                        )
                        if (key != layoutOptions.keys.last()) {
                            Spacer(modifier = Modifier.height(24.dp))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) {
                    Text(stringResource(R.string.cancel_text))
                }
            }
        )
    }
}
@Composable
fun SwipeActionSettingItem(
    headline: String,
    icon: @Composable () -> Unit,
    selectedApp: AppInfo?,
    isWidgetsSelected: Boolean,
    onAppSelectionClick: () -> Unit,
    onWidgetsSelectionClick: () -> Unit,
    iconShape: Shape
) {
    var showDialog by remember { mutableStateOf(false) }

    ListItem(
        headlineContent = { Text(headline) },
        supportingContent = { Text(stringResource(R.string.swipe_action_selection)) },
        leadingContent = { icon() },
        trailingContent = {
            when {
                // If widgets are selected, show a widgets icon
                isWidgetsSelected -> {
                    Icon(
                        painter = painterResource(R.drawable.outline_widgets_24),
                        contentDescription = stringResource(R.string.icon_custom_widgets),
                        modifier = Modifier.size(40.dp)
                    )
                }
                // If an app is selected, show its icon
                selectedApp != null -> {
                    AppIcon(selectedApp,emptyList(),shape=iconShape,iconSize=40.dp, clickable = false)
                }
            }
        },
        modifier = Modifier.clickable { showDialog = true },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(stringResource(R.string.title_choose_options)) },
            text = {
                Column {
                    TextButton(
                        onClick = {
                            showDialog = false
                            onAppSelectionClick()
                        }
                    ) {
                        Text(stringResource(R.string.title_select_app))
                    }
                    TextButton(
                        onClick = {
                            showDialog = false
                            onWidgetsSelectionClick()
                        }
                    ) {
                        Text(stringResource(R.string.title_widgets_screen))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) {
                    Text(stringResource(R.string.cancel_text))
                }
            }
        )
    }
}

@Composable
fun SelectOptionsWithListItemSettingItem(
    headline: String,
    supportingLine: String?,
    icon: @Composable (() -> Unit)?,
    selectedOption: String,
    onSelectionClick: (String) -> Unit,
    options: Array<KeyTextObject>,
    dialogTitleRes: Int = R.string.title_choose_action,
) {
    var showDialog by remember { mutableStateOf(false) }
    val selectedFrequency = getKeyTextObject(selectedOption,LocalContext.current)
    ListItem(
        headlineContent = { Text(headline) },
        supportingContent = { if(supportingLine != null)Text(supportingLine) },
        leadingContent = { if(icon != null)icon() },
        trailingContent = {
            Text(selectedFrequency.text,style = MaterialTheme.typography.bodyLarge )
        },
        modifier = Modifier.fillMaxWidth().clickable { showDialog = true },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(stringResource(dialogTitleRes)) },
            text = {
                LazyColumn {
                    items(options) {
                        option ->
                            TextButton(
                            onClick = {
                                showDialog = false
                                onSelectionClick(option.key)
                            }
                        ) {
                            Text(option.text)
                        }
                    }

                }
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) {
                    Text(stringResource(R.string.cancel_text))
                }
            }
        )
    }
}

@Composable
fun IconPackSelectionDialog(
    currentPack: String?,
    onDismissRequest: () -> Unit,
    onPackSelected: (String?) -> Unit
) {
    val context = LocalContext.current
    var iconPacks by remember { mutableStateOf<List<IconPackInfo>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }

    // 2. Asynchronously load icon packs
    LaunchedEffect(Unit) {
        iconPacks = getInstalledIconPacks(context)
        isLoading = false
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(text = stringResource(R.string.title_select_icon_app))
        },
        text = {
            if (isLoading) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (iconPacks.isEmpty()) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(R.string.title_not_available),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 400.dp), // Limit height
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(iconPacks) { pack ->
                        val isSelected = pack.packageName == currentPack

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPackSelected(pack.packageName) }
                                .background(
                                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                    shape = RoundedCornerShape(12.dp)
                                )
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Display Icon Pack Icon
                            Image(
                                painter = rememberDrawableBitmapPainter(pack.icon),
                                contentDescription = null,
                                modifier = Modifier.size(40.dp)
                            )

                            Spacer(modifier = Modifier.width(16.dp))

                            Text(
                                text = pack.name,
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (isSelected)
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                else
                                    MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )

                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = stringResource(R.string.ui_selected),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onPackSelected(null) }, // Clear action
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
            ) {
                Text(stringResource(R.string.title_action_clear))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(R.string.cancel_text))
            }
        }
    )
}

private suspend fun getInstalledIconPacks(context: Context): List<IconPackInfo> = withContext(
    Dispatchers.IO) {
    val pm = context.packageManager
    val iconPacks = mutableListOf<IconPackInfo>()

    // Common actions used by icon packs
    val intentActions = listOf(
        "org.adw.launcher.THEMES",
        "com.novalauncher.THEME",
        "com.teslacoilsw.launcher.THEME",
        "com.fede.launcher.THEME_ICONPACK",
        "com.anddoes.launcher.THEME",
        "com.dlto.atom.launcher.THEME"
    )

    val seenPackages = mutableSetOf<String>()

    for (action in intentActions) {
        val intent = Intent(action)
        val resolvedList = pm.queryIntentActivities(intent, PackageManager.GET_META_DATA)

        for (info in resolvedList) {
            val packageName = info.activityInfo.packageName
            if (packageName !in seenPackages) {
                seenPackages.add(packageName)
                try {
                    val appInfo = pm.getApplicationInfo(packageName, 0)
                    val label = pm.getApplicationLabel(appInfo).toString()
                    val icon = pm.getApplicationIcon(appInfo)

                    iconPacks.add(IconPackInfo(label, packageName, icon))
                } catch (_: Exception) {
                    // Ignore packages that can't be loaded
                }
            }
        }
    }

    // Sort alphabetically
    iconPacks.sortedBy { it.name }
}


@Composable
fun SocialLinksRow(
    modifier: Modifier = Modifier,
    redditUrl: String = "https://www.reddit.com/r/ComferLauncher",
    githubUrl: String = "https://github.com/jeerovan/Comfer",
    telegramUrl: String = "https://t.me/s/comfer_launcher"
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current // Needed for the Toast

    // Helper function to safely open URLs
    fun safeOpenUri(url: String) {
        try {
            uriHandler.openUri(url)
        } catch (e: Exception) {
            Toast.makeText(context, R.string.ui_no_app_found_to_open_this_link, Toast.LENGTH_SHORT).show()
        }
    }

    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SocialIconButton(
            icon = R.drawable.reddit_icon,
            contentDescription = stringResource(R.string.ui_reddit),
            onClick = { safeOpenUri(redditUrl) }
        )

        SocialIconButton(
            icon = R.drawable.github_icon,
            contentDescription = stringResource(R.string.ui_github),
            onClick = { safeOpenUri(githubUrl) },
            iconModifier = Modifier.background(Color.White, CircleShape).padding(4.dp),
        )

        SocialIconButton(
            icon = R.drawable.telegram_icon,
            contentDescription = stringResource(R.string.ui_telegram),
            onClick = { safeOpenUri(telegramUrl) }
        )
    }
}

@Composable
private fun SocialIconButton(
    icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    iconModifier: Modifier = Modifier,
) {
    IconButton(onClick = onClick) {
        Image(
            painter = painterResource(icon),
            contentDescription = contentDescription,
            modifier = Modifier.size(35.dp).then(iconModifier),
        )
    }
}

@Composable
fun PromoAppSection(
    title: String,
    subtitle: String,
    logoPainter: Painter,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {

        Row(
            modifier = modifier.padding(16.dp).clickable(onClick = onClick),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Image(
                painter = logoPainter,
                contentDescription = title,
                modifier = Modifier.size(48.dp)
            )
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = stringResource(R.string.go_to_page),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

}

@Composable
internal fun ProtectionTimeoutSetting(seconds: Int, onSelected: (Int) -> Unit) {
    val choices = arrayOf(
        KeyTextObject(stringResource(R.string.protection_timeout_30_seconds), "30"),
        KeyTextObject(stringResource(R.string.protection_timeout_2_minutes), "120"),
        KeyTextObject(stringResource(R.string.protection_timeout_5_minutes), "300"),
    )
    SelectOptionsWithListItemSettingItem(
        headline = stringResource(R.string.protection_timeout),
        supportingLine = stringResource(R.string.protection_timeout_subtitle),
        icon = { Icon(Icons.Filled.Shield, contentDescription = null) },
        selectedOption = choices.first { it.key == ProtectionSession.validTimeout(seconds).toString() }.text,
        onSelectionClick = { onSelected(it.toInt()) },
        options = choices,
        dialogTitleRes = R.string.protection_choose_duration,
    )
}

package com.jeerovan.comfer

import android.app.Application
import android.content.Context
import android.os.PowerManager
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jeerovan.comfer.utils.CommonUtil.refreshWallpaper
import com.jeerovan.comfer.utils.CommonUtil.isDefaultLauncher
import com.jeerovan.comfer.utils.CommonUtil.setWallpaper
import com.jeerovan.comfer.utils.CommonUtil.setWallpaperThemedColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

// An in-flight Binder call can outlive cancellation during a rapid Home return.
private val wallpaperPowerDispatcher = Dispatchers.IO.limitedParallelism(1)

data class MainUiState (
    val imagePath:String? = null,
    val iconVersion:Int = 0
)
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(MainUiState())
    val uiState = _uiState.asStateFlow()
    private var backgroundLoadJob: Job? = null
    private var wallpaperUnloadJob: Job? = null
    private var wallpaperChangeJob: Job? = null
    private val _backPressEvent = MutableSharedFlow<Unit>()
    val backPressEvent = _backPressEvent.asSharedFlow()
    fun onBackButtonPressed() {
        viewModelScope.launch {
            _backPressEvent.emit(Unit)
        }
    }

    init {
        // Observer for Wallpaper Updates
        viewModelScope.launch {
            StartupCoordinator.awaitReady()
            application.dataStore.data
                .map { it[PreferenceKeys.WALLPAPER_UPDATE] ?: 0L }
                .distinctUntilChanged() // Critical: ignore unrelated DataStore updates
                .collect { timestamp ->
                    Log.d("MainViewModel", "Wallpaper Updated At: $timestamp")
                    if (backgroundLoadJob?.isActive == true) {
                        // The first refresh publishes the photo and palette before it finishes
                        // caching 3D assets. Don't drop that event or start another refresh.
                        val path = withContext(Dispatchers.IO) {
                            PreferenceManager.getBackgroundImagePath(application)
                        }
                        if (path != null) _uiState.update { it.copy(imagePath = path) }
                    } else {
                        loadBackgroundData()
                    }
                }
        }

        // Observer for Wallpaper Changes
        viewModelScope.launch {
            StartupCoordinator.awaitReady()
            application.dataStore.data
                .map { it[PreferenceKeys.WALLPAPER_CHANGE] ?: 0L }
                .distinctUntilChanged() // Critical: ignore unrelated DataStore updates
                .collect { timestamp ->
                    if(timestamp > 0L) {
                        Log.d("MainViewModel", "Wallpaper Changed At: $timestamp")
                        changeWallpaper()
                        // Consume the event so it doesn't replay on app restart
                        application.dataStore.edit { preferences ->
                            preferences[PreferenceKeys.WALLPAPER_CHANGE] = 0L
                        }
                    }
                }
        }
        // Observer for Wallpaper Changes
        viewModelScope.launch {
            StartupCoordinator.awaitReady()
            application.dataStore.data
                .map { it[PreferenceKeys.WALLPAPER_RESET] ?: 0L }
                .distinctUntilChanged() // Critical: ignore unrelated DataStore updates
                .collect { timestamp ->
                    if(timestamp > 0L) {
                        Log.d("MainViewModel", "Wallpaper Reset At: $timestamp")
                        reapplyWallpaper()
                        // Consume the event so it doesn't replay on app restart
                        application.dataStore.edit { preferences ->
                            preferences[PreferenceKeys.WALLPAPER_RESET] = 0L
                        }
                    }
                }
        }
    }
    internal suspend fun refreshRestoredHome() {
        backgroundLoadJob?.join()
        _uiState.update { it.copy(imagePath = null) }
        loadBackgroundData()
        reloadImagePath()
    }

    fun reloadImagePath(): Job {
        // A slow power-service response from the previous stop belongs to that stop.
        wallpaperUnloadJob?.cancel()
        return viewModelScope.launch {
            StartupCoordinator.awaitReady()
            val context: Context = getApplication()
            val backgroundImage = withContext(Dispatchers.IO) {
                PreferenceManager.getBackgroundImagePath(context)
            }

            if (_uiState.value.imagePath == null) {
                _uiState.update { it.copy(imagePath = backgroundImage) }
            }

            if (backgroundImage == null || backgroundImage == PreferenceManager.getAppliedWallpaperImage(context)) {
                return@launch
            }

            if (withContext(Dispatchers.IO) { isDefaultLauncher(context) }) {
                reapplyWallpaper()
            }
        }
    }
    internal fun unloadWallpaperIfInteractive(readInteractive: () -> Boolean = {
        getApplication<Application>().getSystemService(PowerManager::class.java)?.isInteractive == true
    }): Job {
        wallpaperUnloadJob?.cancel()
        return viewModelScope.launch {
            val interactive = try {
                withContext(wallpaperPowerDispatcher) { readInteractive() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: RuntimeException) {
                Log.w("MainViewModel", "Keeping wallpaper after power state query failed", error)
                return@launch
            }
            if (interactive) _uiState.update { it.copy(imagePath = null) }
        }.also { wallpaperUnloadJob = it }
    }

    internal suspend fun refreshScheduledWallpaper() {
        StartupCoordinator.awaitReady()
        val context: Context = getApplication()
        if (!PreferenceManager.getAutoWallpapers(context) || PreferenceManager.getWallpaperFrequency(context) != "Daily") return
        try {
            WallpaperWorkCoordinator.runExclusive { refreshWallpaper(context) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e("MainViewModel", "Scheduled wallpaper refresh failed", error)
        }
    }
    fun loadBackgroundData(){
        if(backgroundLoadJob?.isActive == true) return
        backgroundLoadJob = viewModelScope.launch {
            try {
                StartupCoordinator.awaitReady()
                val applicationContext: Application = getApplication()
                
                // Move preferences access to IO
                val (imageData, backgroundImagePath) = withContext(Dispatchers.IO) {
                    PreferenceManager.getImageData(applicationContext) to 
                    PreferenceManager.getBackgroundImagePath(applicationContext)
                }

                if (imageData == null || backgroundImagePath == null) {
                    WallpaperWorkCoordinator.runExclusive {
                        refreshWallpaper(applicationContext)
                        
                        // update uiState
                        val filePath = PreferenceManager.getBackgroundImagePath(applicationContext)
                        if (filePath != null) {
                            val imageFile = File(filePath)
                            // A local photo has no cloud metadata. Refresh may already have
                            // published its palette and the update that brought us here.
                            if (!PreferenceManager.hasLocalPalette(applicationContext, imageFile)) {
                                setWallpaperThemedColors(applicationContext, imageFile)
                            }
                            // check if current image was already set as wallpaper
                            if (PreferenceManager.getAppliedWallpaperImage(applicationContext) != filePath){
                                setWallpaper(applicationContext)
                            }
                            
                            _uiState.update { it.copy(imagePath = filePath) }
                        }
                    }
                } else {
                // Backfill both legacy palettes and restored images under the existing wallpaper lock.
                fun needsPalette() = with(PreferenceManager) {
                    getString(applicationContext, WALLPAPER_GLASS_TINT, null) == null ||
                        getString(applicationContext, WALLPAPER_WIDGET_BACKDROP, null) == null
                }
                if (needsPalette()) {
                        WallpaperWorkCoordinator.runExclusive {
                            val currentPath = PreferenceManager.getBackgroundImagePath(applicationContext)
                        if (currentPath != null && needsPalette()) {
                                setWallpaperThemedColors(applicationContext, File(currentPath))
                            }
                        }
                    }
                    if (_uiState.value.imagePath != backgroundImagePath) {
                        _uiState.update {
                            it.copy(
                                imagePath = backgroundImagePath,
                                iconVersion = _uiState.value.iconVersion + 1
                            )
                        }
                    }
                }
            }
            catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            }
            catch (e: Exception){
                Log.e("MainViewModel",e.toString())
            }
        }
    }
    fun reapplyWallpaper(){
        viewModelScope.launch {
            StartupCoordinator.awaitReady()
            WallpaperWorkCoordinator.runExclusive {
                val context: Context = getApplication()
                // A lifecycle resume may enqueue this while a download/apply still owns
                // the coordinator. Re-check after acquiring it so the completed apply's
                // marker can invalidate this now-stale request.
                val desiredImage = PreferenceManager.getBackgroundImagePath(context)
                val appliedImage = PreferenceManager.getAppliedWallpaperImage(context)
                if (desiredImage != null && desiredImage != appliedImage) {
                    setWallpaper(context)
                }
            }
        }
    }
    fun changeWallpaper(){
        if(wallpaperChangeJob?.isActive == true) return
        wallpaperChangeJob = viewModelScope.launch {
            val context:Context = getApplication()
            try {
                StartupCoordinator.awaitReady()
                WallpaperWorkCoordinator.runExclusive {
                    val before = PreferenceManager.snapshotForBackup()[PreferenceManager.PREF_BACKGROUND_IMAGE]
                    val outcome = refreshWallpaper(context, manualChange = true)
                    val selected = PreferenceManager.snapshotForBackup()[PreferenceManager.PREF_BACKGROUND_IMAGE]
                    if (outcome == ImageWorkOutcome.SUCCESS && selected != null && selected != before) {
                        LauncherWallpaper.rememberSelection(context)
                    }
                }
            }
            catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            }
            catch (e: Exception){
                Log.e("MainViewModel",e.toString())
            }
        }
    }
}

package com.jeerovan.comfer

import android.content.Context
import android.util.Log
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.result.ActivityResult
import androidx.activity.result.IntentSenderRequest
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import com.google.android.play.core.ktx.requestAppUpdateInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

class AppUpdateHandler(
    private val context: Context,
    createManager: (Context) -> AppUpdateManager = AppUpdateManagerFactory::create
) {
    // Lazy initialization ensures this is only created when needed
    private val appUpdateManager: AppUpdateManager by lazy {
        createManager(context)
    }

    private fun shouldPromptUser(): Boolean {
        return PreferenceManager.shouldAppUpdatePromptUser(context)
    }

    suspend fun checkForUpdate(
        onUpdateAvailable: (AppUpdateInfo) -> Unit,
        onUpdateDownloaded: () -> Unit
    ) {
        // Both creating the manager and submitting the request can synchronously call Play.
        val info = try {
            withContext(Dispatchers.IO) { appUpdateManager.requestAppUpdateInfo() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.d("AppUpdateHandler", "Play update check unavailable", error)
            return
        }

        if (info.installStatus() == InstallStatus.DOWNLOADED) {
            onUpdateDownloaded()
        } else if (info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
            info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) && shouldPromptUser()
        ) {
            onUpdateAvailable(info)
        }
    }

    fun startUpdate(
        activityResultLauncher: ManagedActivityResultLauncher<IntentSenderRequest, ActivityResult>,
        info: AppUpdateInfo
    ) {
        appUpdateManager.startUpdateFlowForResult(
            info,
            activityResultLauncher,
            AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build()
        )
    }

    fun registerDownloadListener(): Flow<Int> = callbackFlow {
        val listener = InstallStateUpdatedListener { state ->
            trySend(state.installStatus())
        }
        // Registering listener is a binder call, it must be executed in IO
        appUpdateManager.registerListener(listener)

        awaitClose {
            appUpdateManager.unregisterListener(listener)
        }
    }.flowOn(Dispatchers.IO) // <--- THIS FIXES THE ANR

    fun completeUpdate() {
        appUpdateManager.completeUpdate()
    }

    fun saveLastPromptTime() {
        PreferenceManager.setAppUpdatePromptTime(context, System.currentTimeMillis())
    }
}

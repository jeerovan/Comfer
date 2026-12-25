package com.jeerovan.comfer

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.IntentSenderRequest
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationSettingsRequest

private suspend fun weatherProviderResolution(context: Context): PendingIntent? = withContext(Dispatchers.IO) {
    withTimeoutOrNull(5_000) {
        val request = LocationSettingsRequest.Builder().addLocationRequest(
            LocationRequest.create().setPriority(LocationRequest.PRIORITY_BALANCED_POWER_ACCURACY)
                .setInterval(10 * 60_000L)
        ).build()
        suspendCancellableCoroutine<PendingIntent?> { continuation ->
            LocationServices.getSettingsClient(context).checkLocationSettings(request).addOnCompleteListener { task ->
                continuation.resume((task.exception as? ResolvableApiException)?.resolution)
            }
        }
    }
}

@Composable
internal fun rememberWeatherWidgetToggle(settings: SettingsViewModel): (Boolean) -> Unit {
    val requestLocation = rememberWeatherLocationSetup()
    return { enabled ->
        settings.setWeatherWidgetEnabled(enabled)
        if (enabled) requestLocation(false)
    }
}

@Composable
internal fun rememberWeatherLocationSetup(onResolved: () -> Unit = {}): (Boolean) -> Unit {
    val context = LocalContext.current
    val tracker = remember(context) { WeatherLocationTracker(context) }
    val scope = rememberCoroutineScope()
    var prompt by rememberSaveable { mutableStateOf<WeatherAccess?>(null) }
    val resolved by rememberUpdatedState(onResolved)
    val resolution = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (it.resultCode == Activity.RESULT_OK) resolved()
    }
    suspend fun resolveProviders(): Boolean {
        val pending = weatherProviderResolution(context) ?: return false
        resolution.launch(IntentSenderRequest.Builder(pending).build())
        return true
    }
    var visitingAppPermissions by rememberSaveable { mutableStateOf(false) }
    val systemSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        scope.launch {
            when (withContext(Dispatchers.IO) { tracker.access() }) {
                WeatherAccess.Ready -> if (!resolveProviders()) resolved()
                WeatherAccess.LocationOff -> if (visitingAppPermissions) prompt = WeatherAccess.LocationOff
                WeatherAccess.PermissionRequired -> Unit
            }
        }
    }
    fun openSettings(appPermission: Boolean) {
        visitingAppPermissions = appPermission
        val intent = if (appPermission) {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        } else Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        try {
            systemSettings.launch(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.weather_location_unavailable, Toast.LENGTH_LONG).show()
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        scope.launch {
            prompt = withContext(Dispatchers.IO) { tracker.access() }.takeUnless { it == WeatherAccess.Ready }
            if (prompt == null && !resolveProviders()) resolved()
        }
    }
    prompt?.let { missing ->
        val permissionMissing = missing == WeatherAccess.PermissionRequired
        AlertDialog(
            onDismissRequest = { prompt = null },
            title = { Text(stringResource(R.string.weather_widget_title)) },
            text = { Text(stringResource(R.string.weather_widget_summary)) },
            confirmButton = {
                TextButton(onClick = {
                    prompt = null
                    openSettings(permissionMissing)
                }) { Text(stringResource(if (permissionMissing) R.string.grant_permission else R.string.weather_enable_location)) }
            },
            dismissButton = { TextButton(onClick = { prompt = null }) { Text(stringResource(R.string.cancel_text)) } },
        )
    }
    return { openSettingsIfReady ->
        scope.launch {
            when (withContext(Dispatchers.IO) { tracker.access() }) {
                WeatherAccess.PermissionRequired -> permission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                WeatherAccess.LocationOff -> prompt = WeatherAccess.LocationOff
                WeatherAccess.Ready -> if (!resolveProviders() && openSettingsIfReady) openSettings(false)
            }
        }
    }
}

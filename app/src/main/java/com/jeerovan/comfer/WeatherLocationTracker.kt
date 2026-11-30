package com.jeerovan.comfer

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

private const val LOCATION_UPDATE_INTERVAL_MS = 10 * 60 * 1_000L
private const val LOCATION_UPDATE_DISTANCE_METERS = 1_000f
private const val FUSED_PROVIDER = "fused"

data class WeatherCoordinates(
    val latitude: Double,
    val longitude: Double,
)

internal enum class WeatherAccess { PermissionRequired, LocationOff, Ready }

class WeatherLocationTracker(context: Context) {
    private val applicationContext = context.applicationContext
    private val locationManager by lazy {
        applicationContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    }

    internal fun access(): WeatherAccess = when {
        ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED -> WeatherAccess.PermissionRequired
        !LocationManagerCompat.isLocationEnabled(locationManager) -> WeatherAccess.LocationOff
        else -> WeatherAccess.Ready
    }

    internal fun accessUpdates(): Flow<WeatherAccess> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { trySend(Unit) }
        }
        ContextCompat.registerReceiver(applicationContext, receiver,
            IntentFilter(LocationManager.MODE_CHANGED_ACTION), ContextCompat.RECEIVER_EXPORTED)
        trySend(Unit)
        awaitClose { applicationContext.unregisterReceiver(receiver) }
    }.map { access() }.distinctUntilChanged().flowOn(Dispatchers.IO)

    @SuppressLint("MissingPermission")
    fun locationUpdates(): Flow<WeatherCoordinates> = callbackFlow {
        if (
            ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            close()
            return@callbackFlow
        }

        var newestFix = Long.MIN_VALUE
        val fixLock = Any()
        fun publish(location: Location) = synchronized(fixLock) {
            if (location.elapsedRealtimeNanos > newestFix) {
                newestFix = location.elapsedRealtimeNanos
                trySend(location.toWeatherCoordinates())
            }
        }
        @Suppress("OVERRIDE_DEPRECATION")
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                publish(location)
            }

            override fun onProviderEnabled(provider: String) = Unit

            override fun onProviderDisabled(provider: String) = Unit

            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }

        val providers = listOf(
            LocationManager.PASSIVE_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            FUSED_PROVIDER,
        ).filter { it in locationManager.allProviders }

        val lastKnownLocations = providers.mapNotNull { provider ->
            try {
                locationManager.getLastKnownLocation(provider)
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val recentFix = lastKnownLocations.maxByOrNull(Location::getElapsedRealtimeNanos)?.takeIf {
            SystemClock.elapsedRealtime() - it.elapsedRealtimeNanos / 1_000_000 <= LOCATION_UPDATE_INTERVAL_MS
        }
        recentFix?.let(::publish)

        // Older devices can expose only a passive or unusable network provider to
        // coarse-only clients. Ask Play services for one foreground fix as well.
        val firstFix = CancellationTokenSource()
        if (recentFix == null) {
            try {
                LocationServices.getFusedLocationProviderClient(applicationContext)
                    .getCurrentLocation(LocationRequest.PRIORITY_BALANCED_POWER_ACCURACY, firstFix.token)
                    .addOnSuccessListener { location ->
                        if (location != null) publish(location)
                    }
            } catch (_: SecurityException) {
                // Permission can change between checking access and requesting a fix.
            }
        }

        providers.forEach { provider ->
            try {
                locationManager.requestLocationUpdates(
                    provider,
                    LOCATION_UPDATE_INTERVAL_MS,
                    LOCATION_UPDATE_DISTANCE_METERS,
                    listener,
                    Looper.getMainLooper(),
                )
            } catch (_: SecurityException) {
                // Permission can be revoked while providers are being registered.
            } catch (_: IllegalArgumentException) {
                // Some devices report a provider but reject registration for it.
            }
        }

        awaitClose {
            firstFix.cancel()
            try {
                locationManager.removeUpdates(listener)
            } catch (_: SecurityException) {
                // Permission can be revoked while the flow is active.
            }
        }
    }
        // Provider discovery and registration can cross Binder. Keep those calls
        // away from the main thread; the explicit Looper still delivers updates on it.
        .flowOn(Dispatchers.IO)
        .distinctUntilChanged()
}

private fun Location.toWeatherCoordinates() = WeatherCoordinates(
    latitude = latitude,
    longitude = longitude,
)

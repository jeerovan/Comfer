package com.jeerovan.comfer

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val WEATHER_REFRESH_INTERVAL_MS = 30 * 60 * 1_000L
private const val LOCATION_WAIT_MS = 30_000L

private enum class WeatherStatus(val label: Int) {
    Permission(R.string.grant_permission), LocationOff(R.string.weather_enable_location),
    Locating(R.string.weather_waiting_for_location), NoFix(R.string.weather_location_unavailable),
    Loading(R.string.weather_loading), Failed(R.string.weather_unavailable), Available(R.string.weather_details_title);

    val loading get() = this == Locating || this == Loading
    val needsSetup get() = this == Permission || this == LocationOff
}

@Composable
fun WeatherWidget(
    settings: SettingsUiState,
    foregroundColor: Color,
    editMode: Boolean,
    backgroundColor: Color = Color.Black,
    onLocationChanged: (WeatherCoordinates) -> Unit,
    onTemperatureChanged: (Double) -> Unit,
    glassBackground: Color? = null,
    fetchWeather: suspend (Double, Double) -> CurrentWeather = { latitude, longitude ->
        WeatherRepository.getCurrentWeather(latitude, longitude)
    },
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val locationTracker = remember(context) { WeatherLocationTracker(context) }
    var access by remember { mutableStateOf<WeatherAccess?>(null) }
    var attempt by remember { mutableStateOf(0) }
    val requestLocation = rememberWeatherLocationSetup { attempt++ }
    val hasCoordinates = settings.weatherLatitude != null && settings.weatherLongitude != null
    var locationTimedOut by remember(attempt, access, hasCoordinates) { mutableStateOf(false) }
    var forecastFailed by remember(attempt, access, settings.weatherLatitude, settings.weatherLongitude) { mutableStateOf(false) }
    var currentWeather by remember { mutableStateOf<CurrentWeather?>(null) }
    var showDetails by remember { mutableStateOf(false) }

    LaunchedEffect(lifecycleOwner, locationTracker, attempt) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            locationTracker.accessUpdates().collectLatest { available ->
                access = available
                if (available == WeatherAccess.Ready) {
                    locationTracker.locationUpdates().collect(onLocationChanged)
                }
            }
        }
    }

    LaunchedEffect(access, hasCoordinates, attempt, lifecycleOwner) {
        if (access == WeatherAccess.Ready && !hasCoordinates) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                locationTimedOut = false
                delay(LOCATION_WAIT_MS)
                locationTimedOut = true
            }
        }
    }

    LaunchedEffect(access, settings.weatherLatitude, settings.weatherLongitude, attempt) {
        currentWeather = null
        if (access != WeatherAccess.Ready) return@LaunchedEffect
        val latitude = settings.weatherLatitude ?: return@LaunchedEffect
        val longitude = settings.weatherLongitude ?: return@LaunchedEffect
        while (true) {
            try {
                val fetchedWeather = withContext(Dispatchers.IO) { fetchWeather(latitude, longitude) }
                currentWeather = fetchedWeather
                forecastFailed = false
                onTemperatureChanged(fetchedWeather.temperatureC)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                forecastFailed = true
            }
            delay(WEATHER_REFRESH_INTERVAL_MS)
        }
    }

    LaunchedEffect(editMode) {
        if (editMode) showDetails = false
    }

    val customColor = !settings.autoWallpapers && !settings.monochrome
    val baseColor = if (customColor) {
        settings.weatherColor.copy(alpha = settings.weatherAlpha / 100f)
    } else {
        foregroundColor
    }
    val weatherColor = rememberWidgetInk(settings, baseColor, glassBackground)
    val shadowColor = widgetShadowColor(weatherColor).toArgb()
    val borderColor = if (editMode) weatherColor else Color.Transparent
    val status = when {
        access == WeatherAccess.PermissionRequired -> WeatherStatus.Permission
        access == WeatherAccess.LocationOff -> WeatherStatus.LocationOff
        !hasCoordinates -> if (locationTimedOut) WeatherStatus.NoFix else WeatherStatus.Locating
        forecastFailed -> WeatherStatus.Failed
        currentWeather == null -> WeatherStatus.Loading
        else -> WeatherStatus.Available
    }
    val temperature = currentWeather?.temperatureC ?: settings.weatherTemperatureC
    val backdrop = settings.glassTextBackground
    val label = stringResource(status.label)

    Box(
        modifier = Modifier
            .border(2.dp, borderColor, RoundedCornerShape(8.dp))
            .clickable(enabled = !editMode) {
                if (temperature == null && status.needsSetup) requestLocation(false) else showDetails = true
            }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        if (temperature != null) EffectTextBlock(
            text = "${convertTemperature(temperature, settings.weatherUseFahrenheit).roundToInt()}°",
            color = weatherColor,
            fontSize = settings.weatherFontSize.sp,
            fontWeight = FontWeight.Light,
            shadowColor = shadowColor,
            glass = settings.widgetGlassEffect,
            glassBackground = backdrop,
        glassFinish = WidgetGlassFinish.Detail,
        ) else if (status.loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp).semantics { contentDescription = label },
                color = weatherColor, trackColor = widgetShadowColor(weatherColor).copy(alpha = weatherColor.alpha * .45f),
                strokeWidth = 2.dp,
            )
        } else if (status.needsSetup || status == WeatherStatus.NoFix) {
            Text(label, color = weatherColor, style = MaterialTheme.typography.labelLarge.copy(
                shadow = Shadow(widgetShadowColor(weatherColor).let { it.copy(alpha = it.alpha * weatherColor.alpha) },
                    Offset(1f, 2f), 4f),
            ))
        } else {
            Icon(Icons.Filled.Refresh, contentDescription = label, tint = weatherColor)
        }
    }

    if (showDetails) {
        WeatherDetailsDialog(
            weather = currentWeather,
            cachedTemperatureC = settings.weatherTemperatureC,
            useFahrenheit = settings.weatherUseFahrenheit,
            status = status,
            onRetry = { if (status.needsSetup) requestLocation(false) else attempt++ },
            onLocationSettings = { requestLocation(true) },
            onDismiss = { showDetails = false },
        )
    }
}

@Composable
private fun WeatherDetailsDialog(
    weather: CurrentWeather?,
    cachedTemperatureC: Double?,
    useFahrenheit: Boolean,
    status: WeatherStatus,
    onRetry: () -> Unit,
    onLocationSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val presentation = weather?.let {
        weatherPresentation(it.weatherCode, it.isDay == 1)
    }
    val temperatureC = weather?.temperatureC ?: cachedTemperatureC

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 380.dp),
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.weather_details_title),
                            style = MaterialTheme.typography.titleLarge,
                        )
                        if (presentation != null) {
                            Text(
                                text = "${presentation.icon} ${stringResource(presentation.descriptionRes)}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.weather_close_details),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                if (temperatureC != null) Text(
                    text = formatTemperature(temperatureC, useFahrenheit),
                    style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Light,
                ) else if (status.loading) {
                    CircularProgressIndicator(modifier = Modifier.size(32.dp))
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 20.dp))
                if (weather == null) {
                    Text(
                        text = stringResource(if (status == WeatherStatus.Loading && cachedTemperatureC != null)
                            R.string.weather_more_details_loading else status.label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!status.loading) {
                        TextButton(onClick = onRetry) {
                            Text(stringResource(if (status.needsSetup) status.label else R.string.module_retry))
                        }
                        if (status == WeatherStatus.NoFix) {
                            TextButton(onClick = onLocationSettings) { Text(stringResource(R.string.notification_settings_tab)) }
                        }
                    }
                } else {
                    WeatherDetailRow(
                        label = stringResource(R.string.weather_feels_like),
                        value = formatTemperature(weather.apparentTemperatureC, useFahrenheit),
                    )
                    WeatherDetailRow(
                        label = stringResource(R.string.weather_humidity),
                        value = "${weather.relativeHumidity}%",
                    )
                    WeatherDetailRow(
                        label = stringResource(R.string.weather_wind),
                        value = "${weather.windSpeedKmh.roundToInt()} km/h",
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.weather_widget_summary),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun WeatherDetailRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
        )
    }
}

internal fun convertTemperature(temperatureC: Double, useFahrenheit: Boolean): Double =
    if (useFahrenheit) temperatureC * 9.0 / 5.0 + 32.0 else temperatureC

internal fun formatTemperature(temperatureC: Double, useFahrenheit: Boolean): String =
    "${convertTemperature(temperatureC, useFahrenheit).roundToInt()}°${if (useFahrenheit) "F" else "C"}"

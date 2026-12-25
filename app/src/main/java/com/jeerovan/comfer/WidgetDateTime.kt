package com.jeerovan.comfer

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

internal fun widgetDateUpdates(
    context: Context,
    sharedTime: Flow<Long>? = null,
    now: () -> Long = System::currentTimeMillis,
) = (sharedTime ?: widgetTimeUpdates(context, now))
    .map { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()) }
    .distinctUntilChangedBy { it.toLocalDate() }
    .flowOn(Dispatchers.Default)

@Composable
internal fun rememberWidgetDate(): String {
    val context = LocalContext.current
    val locales = LocalConfiguration.current.locales
    val appLocale = locales[0]
    // Android places the language selected in Comfer before the device locale (e.g. ar, ar-EG).
    val region = if (locales.size() > 1) locales[1] else null
    val locale = if (region != null && appLocale.toLanguageTag() == region.language) region else appLocale
    val sharedTime = LocalWidgetTime.current
    val updates = remember(context, sharedTime) { widgetDateUpdates(context, sharedTime) }
    val sample by updates.collectAsStateWithLifecycle(
        initialValue = remember(context) { ZonedDateTime.now() }
    )
    return remember(sample.toLocalDate(), locale) {
        SimpleDateFormat("EEE MMM d", locale).apply {
            timeZone = TimeZone.getTimeZone(sample.zone.id)
        }.format(sample.toInstant().toEpochMilli())
    }
}

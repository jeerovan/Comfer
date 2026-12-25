package com.jeerovan.comfer.notifications

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.jeerovan.comfer.MyNotificationListenerService
import com.jeerovan.comfer.R
import com.jeerovan.comfer.tryLaunchActivity
import kotlinx.coroutines.CancellationException

/** Some OEMs omit or restrict the per-listener screen even on Android 11+. */
internal fun openNotificationAccessSettings(
    context: Context,
    launcher: ActivityResultLauncher<Intent>? = null,
): Boolean {
    fun open(intent: Intent) {
        if (launcher == null) context.startActivity(intent) else launcher.launch(intent)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val listener = ComponentName(context, MyNotificationListenerService::class.java)
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, listener.flattenToString())
        try {
            open(detail)
            return true
        } catch (_: ActivityNotFoundException) {
            // Fall back to the listener list below.
        } catch (_: SecurityException) {
            // Device policy may allow only the list.
        }
    }
    return tryLaunchActivity(context) { open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
}

private enum class SetupStep { CheckAccess, Notifications, AndroidSettings }

@Composable
internal fun NotificationAccessOnboarding(onFinished: () -> Unit) {
    val context = LocalContext.current
    var step by rememberSaveable { mutableStateOf(SetupStep.CheckAccess) }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Android may return RESULT_CANCELED even when the listener was enabled.
        onFinished()
    }
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (state != Lifecycle.State.RESUMED) return

    when (step) {
        SetupStep.CheckAccess -> LaunchedEffect(context) {
            val granted = try {
                MyNotificationListenerService.readAccess(context)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                // An unavailable access check must not show a spurious listener request.
                null
            }
            if (granted == false) step = SetupStep.Notifications else onFinished()
        }
        SetupStep.Notifications -> HomeSetupSheet(
            weather = false,
            onEnable = {
                step = SetupStep.AndroidSettings
                if (!openNotificationAccessSettings(context, settings)) onFinished()
            },
            onDismiss = onFinished,
        )
        SetupStep.AndroidSettings -> Unit
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeSetupSheet(weather: Boolean, onEnable: () -> Unit, onDismiss: () -> Unit) {
    val tag = if (weather) "weather-setup" else "notification-access"
    val compact = LocalConfiguration.current.screenHeightDp < 480
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!compact) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                    Icon(if (weather) Icons.Filled.Cloud else Icons.Outlined.Notifications,
                        null, Modifier.padding(12.dp).size(28.dp))
                }
                Spacer(Modifier.height(16.dp))
            }
            Text(
                stringResource(if (weather) R.string.weather_widget_title else R.string.notification_access_prompt_title),
                Modifier.semantics { heading() }.testTag("$tag-title"),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(if (weather) R.string.weather_setup_body else R.string.notification_access_prompt_body),
                Modifier.testTag("$tag-body"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = if (compact) 8.dp else 16.dp)) {
            Button(
                onClick = onEnable,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$tag-enable"),
            ) { Text(stringResource(if (weather) R.string.add_widget else R.string.notification_access_enable), textAlign = TextAlign.Center) }
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$tag-later"),
            ) { Text(stringResource(R.string.notification_access_later), textAlign = TextAlign.Center) }
        }
    }
}

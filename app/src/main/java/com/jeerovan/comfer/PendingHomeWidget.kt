package com.jeerovan.comfer

import android.content.ComponentName
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** Reserve the real cell, including while the provider is unavailable. */
@Composable
internal fun PendingHomeWidget(
    widget: BoundWidget, slot: String, cellWidth: Float, cellHeight: Float, gap: Float,
) {
    val context = LocalContext.current
    val row = requireNotNull(widget.original)
    val label = widget.setupLabel ?: row.providerPackage
    val blocked = WidgetInflationGuard.isKnownUnsafe(ComponentName(row.providerPackage,
        row.providerClass).flattenToShortString())
    val action = stringResource(when {
        blocked -> R.string.widget_provider_unsupported
        widget.setupLabel == null -> R.string.ui_app_not_found
        else -> R.string.add_widget
    })
    val density = LocalDensity.current
    val width = with(density) { (widget.spanX * (cellWidth + gap) - gap).toDp() }
    val height = with(density) { (widget.spanY * (cellHeight + gap) - gap).toDp() }
    val compact = width < 88.dp || height < 58.dp
    Column(
        modifier = Modifier.offset { IntOffset(
            (widget.gridX * (cellWidth + gap)).roundToInt(),
            (widget.gridY * (cellHeight + gap) + gap).roundToInt()) }
            .size(width, height)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xc4292929))
            .semantics { contentDescription = "$label, $action" }
            .clickable(role = Role.Button, onClickLabel = action) {
                if (blocked) Toast.makeText(context, action, Toast.LENGTH_SHORT).show()
                else WidgetRestoreActivity.open(context, slot, requireNotNull(row.portableId))
            }.padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (!compact) Text(label, color = Color(0xffcccccc), fontSize = 12.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        Text(if (compact) if (widget.setupLabel == null || blocked) "…" else "+" else action,
            color = Color(0xffeeeeee), textAlign = TextAlign.Center,
            fontSize = if (compact) 20.sp else 14.sp,
            maxLines = if (height > 84.dp) 2 else 1, overflow = TextOverflow.Ellipsis)
    }
}

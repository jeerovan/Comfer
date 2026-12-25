package com.jeerovan.comfer.journals

import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.jeerovan.comfer.R
import com.jeerovan.comfer.notes.LargeNoteInput

// Bound measurement by both line count and UTF-16 length on small devices.
private fun previewEnd(text: String): Int {
    var lines = 1
    val limit = minOf(text.length, 2048)
    for (i in 0 until limit) {
        if (text[i] == '\n' && ++lines > 32) return i
    }
    return if (limit < text.length && text[limit].isLowSurrogate()) limit - 1 else limit
}

internal fun journalPreview(text: String): String {
    val end = previewEnd(text)
    return if (end == text.length) text else text.substring(0, end) + "…"
}

internal fun needsJournalWindow(text: String) = previewEnd(text) < text.length

@Composable
internal fun JournalTextWindow(
    text: String,
    modifier: Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    onChange: (String) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val size = MaterialTheme.typography.bodyLarge.fontSize.value
    val label = stringResource(R.string.journal_input)
    var selection by remember { mutableStateOf(TextRange.Zero) }
    AndroidView(
        modifier = modifier.height(144.dp),
        factory = { context ->
            LargeNoteInput(context).apply {
                contentDescription = label
                if (readOnly) {
                    keyListener = null
                    setTextIsSelectable(true)
                }
            }
        },
        update = { input ->
            input.isEnabled = enabled
            input.changed = { value ->
                selection = value.selection
                if (!readOnly && value.text != text) onChange(value.text)
            }
            input.bind(TextFieldValue(text, selection), emptyList(), emptyList(),
                colors.onSurface.toArgb(), colors.surface, colors.primary.toArgb(), size)
        },
        onRelease = { it.release() },
    )
}

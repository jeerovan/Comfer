package com.jeerovan.comfer.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.Layout
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.*
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.util.LruCache
import kotlinx.coroutines.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.viewinterop.AndroidView
import com.jeerovan.comfer.R
import kotlin.math.abs

internal const val LARGE_CANVAS_THRESHOLD = 128 * 1024
private const val WINDOW = 16 * 1024

/** The IME and Android layout own a sliding substring. Selection and autosave use
 * offsets in the full document. Replacing the window preserves the top visible glyph. */
internal class LargeNoteInput(context: Context) : EditText(context) {
    private var full = ""
    private var range = TextRange.Zero
    private var base = 0
    private var updating = false
    private var mutating = false
    private var initialized = false
    private var windowPending = false
    private var images = emptyList<NoteImage>()
    private var inlineImages = emptyList<Pair<Int, List<NoteImage>>>()
    private val hitTargets = mutableListOf<Pair<Rect, NoteImage>>()
    private val mediaScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val fetching = mutableSetOf<String>()
    private val bitmaps = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val failedImages = mutableSetOf<String>()
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var downX = 0f
    private var downY = 0f
    var preview: (NoteImage) -> Unit = {}
    private var marks = emptyList<NoteMark>()
    private var surface = Color.White
    private var accent = 0
    private var decorations = mutableListOf<Any>()
    var changed: (TextFieldValue) -> Unit = {}
    var history: (Boolean) -> Unit = {}

    init {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        gravity = Gravity.TOP or Gravity.START
        typeface = Typeface.DEFAULT
        background = null
        setPadding(0, 0, 0, 0)
        isSaveEnabled = false
        if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        addTextChangedListener(object : TextWatcher {
            private var oldRange = TextRange.Zero
            private var replacing = false
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {
                if (updating) return
                mutating = true
                oldRange = range
                replacing = !range.collapsed && start == local(range.min) && start + count == local(range.max)
            }
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
                if (updating) return
                val from = if (replacing) oldRange.min else base + start
                val to = if (replacing) oldRange.max else base + start + before
                val insert = s.subSequence(start, start + count).toString()
                full = full.replaceRange(from, to, insert)
                range = TextRange(from + count)
                if (replacing && (from < base || to > base + s.length - count + before)) {
                    // Posting avoids replacing the Editable inside its TextWatcher.
                    val edited = full
                    post { if (full === edited) jump(range.end) }
                }
            }
            override fun afterTextChanged(s: Editable) {
                if (updating) return
                mutating = false
                guarded { decorate() }
                changed(TextFieldValue(full, range))
                scheduleWindow()
            }
        })
    }

    private fun local(offset: Int) = (offset - base).coerceIn(0, length())
    private fun clipSelection() = setSelection(local(range.start), local(range.end))

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        if (!initialized || updating || mutating || selStart < 0 || selEnd < 0) return
        fun absolute(previous: Int, next: Int): Int {
            if (selStart != selEnd && local(previous) == next) return previous
            return (base + next).coerceIn(0, full.length)
        }
        val next = TextRange(absolute(range.start, selStart), absolute(range.end, selEnd))
        if (next != range) {
            range = next
            changed(TextFieldValue(full, next))
        }
    }

    fun bind(value: TextFieldValue, styles: List<NoteMark>, photos: List<NoteImage>, foreground: Int, background: Color, primary: Int, size: Float) {
        if (currentTextColor != foreground) setTextColor(foreground)
        val pixels = size * resources.displayMetrics.scaledDensity
        if (abs(textSize - pixels) > 0.1f) textSize = size
        val restyle = photos != images || styles != marks || surface != background || accent != primary
        images = photos
        marks = styles
        surface = background
        accent = primary
        if (!initialized || full !== value.text && full != value.text) {
            initialized = true
            full = value.text
            range = value.selection
            jump(range.end)
        } else if (range != value.selection) {
            range = value.selection
            if (range.end !in base..(base + length())) jump(range.end)
            else guarded { clipSelection() }
        }
        if (restyle) guarded { decorate() }
    }

    private inline fun guarded(action: () -> Unit) {
        val wasUpdating = updating
        updating = true
        try { action() } finally { updating = wasUpdating }
    }

    private fun jump(offset: Int) = loadWindow(offset, null, 0)

    private fun loadWindow(center: Int, anchor: Int?, dy: Int) {
        var from = (center - WINDOW / 2).coerceIn(0, (full.length - WINDOW).coerceAtLeast(0))
        // Align the start to a line without shifting the requested end out of view.
        var until = (from + WINDOW).coerceAtMost(full.length)
        if (from > 0) {
            var boundary = from
            while (boundary > (from - 1024).coerceAtLeast(0) && full[boundary - 1] != '\n') boundary--
            if (boundary > 0 && full[boundary - 1] == '\n') from = boundary
            else if (full[from].isLowSurrogate()) from--
        }
        if (until < full.length && full[until].isLowSurrogate()) until--
        guarded {
            base = from
            setText(full.substring(from, until), BufferType.EDITABLE)
            clipSelection()
            decorate()
        }
        if (anchor != null) {
            val installedBase = base
            post { if (base == installedBase) layout?.let { scrollTo(0, it.getLineTop(it.getLineForOffset(local(anchor))) + dy) } }
        } else if (layout != null) bringPointIntoView(local(range.end))
    }

    private fun decorate() {
        val buffer = editableText
        decorations.forEach { buffer.removeSpan(it) }
        decorations.clear()
        fun apply(span: Any, start: Int, end: Int) {
            val lo = local(start)
            val hi = local(end)
            if (lo < hi) {
                buffer.setSpan(span, lo, hi, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                decorations.add(span)
            }
        }
        val titleEnd = full.indexOf('\n').let { if (it < 0) full.length else it }
        val checkPattern = Regex("(?m)^\\[([ xX])\\] ")
        for (match in checkPattern.findAll(buffer)) {
            val start = match.range.first
            if (base + start <= titleEnd || full.getOrNull(base + start - 1) != '\n') continue
            if (match.groupValues[1] != " ") {
                val end = buffer.indexOf('\n', start).let { if (it < 0) buffer.length else it }
                apply(StrikethroughSpan(), base + start + 4, base + end)
            }
        }
        inlineImages = images.filter { (it.offset ?: full.length) in base..(base + buffer.length) }
            .groupBy { local(it.offset ?: full.length) }.toList()
        for ((at, group) in inlineImages) {
            if (buffer.isEmpty()) continue
            val offset = at.coerceAtMost(buffer.length - 1)
            val height = group.sumOf { photoHeight(it) }
            val span = LineHeightSpan { _, _, _, _, _, fm ->
                fm.ascent -= height
                fm.top = minOf(fm.top, fm.ascent)
            }
            apply(span, base + offset, base + offset + 1)
        }
        if (base == 0) apply(RelativeSizeSpan(1.65f), 0, buffer.indexOf('\n').let { if (it < 0) length() else it })
        for (mark in marks) {
            if (mark.start >= base + length() || mark.end <= base) continue
            val span: Any = when (mark.kind) {
                "paragraph" -> RelativeSizeSpan(when (mark.value) { "title" -> 1.65f; "heading" -> 1.4f; "subheading" -> 1.15f; else -> 1f })
                "bold" -> StyleSpan(Typeface.BOLD)
                "italic" -> StyleSpan(Typeface.ITALIC)
                "underline", "url" -> UnderlineSpan()
                "strike" -> StrikethroughSpan()
                "color" -> {
                    val color = noteTextColor(mark.value, surface)
                    if (color == Color.Unspecified) continue
                    ForegroundColorSpan(color.toArgb())
                }
                else -> continue
            }
            apply(span, mark.start, mark.end)
            if (mark.kind == "url") apply(ForegroundColorSpan(accent), mark.start, mark.end)
        }
    }

    private fun photoHeight(image: NoteImage) =
        (width.coerceAtLeast(1).toLong() * image.height / image.width.coerceAtLeast(1))
            .coerceIn(1, (resources.displayMetrics.heightPixels / 2).toLong()).toInt()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (initialized && w != oldw && images.isNotEmpty()) post { guarded { decorate() } }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val lines = layout ?: return
        hitTargets.clear()
        for ((at, group) in inlineImages) {
            var top = totalPaddingTop + lines.getLineTop(lines.getLineForOffset(at.coerceAtMost((length() - 1).coerceAtLeast(0))))
            for (image in group) {
                val h = photoHeight(image)
                val w = (h.toLong() * image.width / image.height.coerceAtLeast(1)).toInt().coerceIn(1, width.coerceAtLeast(1))
                val box = Rect(0, top, w, top + h)
                top += h
                if (box.bottom <= scrollY || box.top >= scrollY + height) continue
                hitTargets.add(box to image)
                val bitmap = bitmaps.get(image.id)
                if (bitmap != null) canvas.drawBitmap(bitmap, null, box, imagePaint)
                else if (image.id !in failedImages && fetching.add(image.id)) mediaScope.launch {
                    val decoded = withContext(Dispatchers.Default) { NotesImages.decode(image) }
                    fetching.remove(image.id)
                    if (decoded == null) failedImages.add(image.id) else bitmaps.put(image.id, decoded)
                    invalidate()
                }
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y }
            MotionEvent.ACTION_UP -> {
                val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
                if (abs(event.x - downX) <= slop && abs(event.y - downY) <= slop) {
                    val photo = hitTargets.firstOrNull { it.first.contains((event.x + scrollX).toInt(), (event.y + scrollY).toInt()) }
                    val offset = getOffsetForPosition(event.x, event.y)
                    val text = editableText
                    val start = text.lastIndexOf('\n', offset - 1) + 1
                    val checklist = base + start > 0 && full.getOrNull(base + start - 1) == '\n' &&
                        offset in start until start + 3 && start + 4 <= text.length &&
                        text[start] == '[' && text[start + 1] in " xX" && text[start + 2] == ']' && text[start + 3] == ' '
                    if (photo != null || checklist) {
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.onTouchEvent(cancel)
                        cancel.recycle()
                        if (photo != null) preview(photo.second) else text.replace(start + 1, start + 2, if (text[start + 1] == ' ') "x" else " ")
                        return true
                    }
                }
            }
        }
        return super.onTouchEvent(event)
    }

    fun release() {
        mediaScope.cancel()
        bitmaps.evictAll()
    }

    private fun scheduleWindow() {
        if (windowPending || updating || !initialized || full.length <= WINDOW) return
        windowPending = true
        post {
            windowPending = false
            val lines = layout ?: return@post
            val firstLine = lines.getLineForVertical(scrollY.coerceAtLeast(0))
            val top = lines.getLineStart(firstLine)
            val bottom = lines.getLineEnd(lines.getLineForVertical(scrollY + height))
            val absoluteTop = base + top
            if ((base > 0 && top < WINDOW / 8) ||
                (base + length() < full.length && bottom > length() - WINDOW / 8)) {
                loadWindow(absoluteTop, absoluteTop, scrollY - lines.getLineTop(firstLine))
            }
        }
    }
    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        scheduleWindow()
    }
    private fun selectAllDocument(): Boolean {
        range = TextRange(0, full.length)
        guarded { clipSelection() }
        changed(TextFieldValue(full, range))
        return true
    }
    private fun extendsPastWindow() = !range.collapsed && (range.min < base || range.max > base + length())

    private fun replaceLogicalSelection(insert: String, cursor: Int = 1) {
        val start = range.min
        full = full.replaceRange(start, range.max, insert)
        val caret = if (cursor > 0) start + insert.length + cursor - 1 else start + cursor
        range = TextRange(caret.coerceIn(0, full.length))
        jump(range.end)
        changed(TextFieldValue(full, range))
    }

    override fun onCreateInputConnection(info: EditorInfo): android.view.inputmethod.InputConnection? {
        val input = super.onCreateInputConnection(info) ?: return null
        return object : android.view.inputmethod.InputConnectionWrapper(input, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!extendsPastWindow()) return super.commitText(text, newCursorPosition)
                replaceLogicalSelection(text?.toString().orEmpty(), newCursorPosition)
                return true
            }
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!extendsPastWindow()) return super.setComposingText(text, newCursorPosition)
                val start = range.min
                val insert = text?.toString().orEmpty()
                replaceLogicalSelection(insert, newCursorPosition)
                return super.setComposingRegion(local(start), local(start + insert.length))
            }
        }
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (id == android.R.id.selectAll) return selectAllDocument()
        if (extendsPastWindow() && (id == android.R.id.paste || id == android.R.id.pasteAsPlainText)) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val item = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return false
            replaceLogicalSelection(item.coerceToText(context).toString())
            return true
        }
        if ((id == android.R.id.copy || id == android.R.id.cut) && extendsPastWindow()) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val data = NoteSelectionProvider.clip(context, full.substring(range.min, range.max))
            try { clipboard.setPrimaryClip(data) } catch (_: RuntimeException) { return false }
            if (id == android.R.id.cut) replaceLogicalSelection("")
            return true
        }
        return super.onTextContextMenuItem(id)
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (extendsPastWindow() && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
            val insert = when (keyCode) {
                KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> ""
                KeyEvent.KEYCODE_ENTER -> "\n"
                else -> event.unicodeChar.takeIf { it >= 32 && Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) }
            }
            if (insert != null) { replaceLogicalSelection(insert); return true }
        }
        if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_UP) {
            val lines = layout ?: return super.onKeyDown(keyCode, event)
            val at = local(range.end)
            val row = lines.getLineForOffset(at)
            val direction = if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN) 1 else -1
            val nextRow = lines.getLineForVertical(lines.getLineTop(row) + direction * (height - totalPaddingTop - totalPaddingBottom).coerceAtLeast(lineHeight))
            val next = base + lines.getOffsetForHorizontal(nextRow, lines.getPrimaryHorizontal(at))
            range = TextRange(if (event.isShiftPressed) range.start else next, next)
            val nearEdge = (at < WINDOW / 4 && direction < 0 && base > 0) ||
                (at > length() - WINDOW / 4 && direction > 0 && base + length() < full.length)
            if (nearEdge) jump(next)
            else guarded { clipSelection(); bringPointIntoView(local(next)) }
            changed(TextFieldValue(full, range))
            return true
        }
        if (event.isCtrlPressed) when (keyCode) {
            KeyEvent.KEYCODE_A -> return selectAllDocument()
            KeyEvent.KEYCODE_Z -> { history(event.isShiftPressed); return true }
            KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END -> {
                val end = if (keyCode == KeyEvent.KEYCODE_MOVE_HOME) 0 else full.length
                range = TextRange(if (event.isShiftPressed) range.start else end, end)
                jump(end)
                changed(TextFieldValue(full, range))
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}

@Composable internal fun LargeNoteCanvas(model: NotesViewModel, value: TextFieldValue, modifier: Modifier,
    onChange: (TextFieldValue) -> Unit, preview: (NoteImage) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val size = MaterialTheme.typography.bodyLarge.fontSize.value
    AndroidView(modifier = modifier.testTag("notes-editor"), factory = { LargeNoteInput(it).apply {
        contentDescription = it.getString(R.string.module_note)
    } }, update = {
        it.preview = preview
        it.changed = onChange
        it.history = { redo -> if (redo) model.redoEdit() else model.undoEdit() }
        it.bind(value, model.marks, model.images, colors.onSurface.toArgb(), colors.surface, colors.primary.toArgb(), size)
    }, onRelease = { it.release() })
}

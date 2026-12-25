package com.jeerovan.comfer

/** Prefer the original rectangle. Adapt only the local projection and leave the
 * portable row intact. Legacy widgets keep their existing cells. */
internal fun fitRestoredWidgets(
    widgets: List<PersistableBoundWidget>, columns: Int, rows: Int,
): List<PersistableBoundWidget> {
    require(columns > 0 && rows > 0)
    val used = Array(rows) { BooleanArray(columns) }
    fun mark(w: PersistableBoundWidget) {
        for (y in w.gridY until minOf(rows, w.gridY + w.spanY))
            for (x in w.gridX until minOf(columns, w.gridX + w.spanX)) used[y][x] = true
    }
    widgets.filter { it.portableId == null }.forEach(::mark)
    var overflow = rows
    return widgets.map { w ->
        if (w.portableId == null) return@map w
        val width = minOf(columns, w.spanX)
        val height = minOf(rows, w.spanY)
        val left = w.gridX.coerceIn(0, columns - width)
        val top = w.gridY.coerceIn(0, rows - height)
        var best: PersistableBoundWidget? = null
        var area = 0
        var distance = Int.MAX_VALUE
        for (y in 0 until rows) for (x in 0 until columns) {
            var free = minOf(width, columns - x)
            for (h in 1..minOf(height, rows - y)) {
                val line = used[y + h - 1]
                for (dx in 0 until free) if (line[x + dx]) { free = dx; break }
                if (free == 0) break
                val delta = kotlin.math.abs(x - left) + kotlin.math.abs(y - top)
                if (free * h > area || (free * h == area && delta < distance)) {
                    best = w.copy(gridX = x, gridY = y, spanX = free, spanY = h)
                    area = free * h
                    distance = delta
                }
            }
        }
        best?.also(::mark) ?: w.copy(gridX = 0, gridY = overflow++, spanX = columns, spanY = 1)
    }
}

package com.jeerovan.comfer.tasks

import java.time.LocalDate

private data class ScheduleRange(val from: Long?, val until: Long?) {
    fun includes(day: Long) = (from == null || day >= from) && (until == null || day < until)
}

/** Project saved schedule commands onto open occurrences. Completed rows retain their original identity. */
internal fun TaskSnapshot.applyScheduleRanges(root: String, edits: List<TaskScheduleEdit>): TaskSnapshot {
    val dated = edits.filter { it.effectiveDay != null }
    if (dated.isEmpty()) return this
    val boundaries = mutableListOf<TaskScheduleEdit>()
    for ((_, sameDay) in dated.groupBy { requireNotNull(it.effectiveDay) }.toSortedMap()) {
        val change = sameDay.reduce(TaskScheduleEdit::latest)
        val prior = boundaries.lastOrNull()
        if (prior == null || prior.latest(change) == change) boundaries += change
    }
    val ranges = mutableMapOf<String, ScheduleRange>()
    // The retained source can itself be a replacement from before v9.
    val baseline = boundaries.first().fromSeries.takeUnless { source -> dated.any { it.replacementId == source } } ?: root
    ranges[baseline] = ScheduleRange(null, boundaries.first().effectiveDay)
    val singleRanges = mutableMapOf<String, ScheduleRange>()
    val definitions = mutableMapOf<String, TaskSeries>()
    val singles = mutableMapOf<String, TaskItem>()
    for (edit in dated) {
        val payload = edit.replacement ?: continue
        if (edit.replacementId != null) {
            val definition = taskJson.decodeFromString<TaskSeries>(payload)
            require(definition.id == edit.replacementId)
            definitions[definition.id] = definition
        } else {
            val item = taskJson.decodeFromString<TaskItem>(payload)
            singles[edit.mutation] = item
        }
    }
    for ((index, edit) in boundaries.withIndex()) {
        val range = ScheduleRange(edit.effectiveDay, boundaries.getOrNull(index + 1)?.effectiveDay)
        if (edit.replacementId != null) ranges[edit.replacementId] = range
        else if (edit.mutation in singles) singleRanges[edit.mutation] = range
    }

    val seriesById = series.associateBy { it.id }.toMutableMap()
    val byId = tasks.associateBy { it.id }.toMutableMap()
    val family = definitions.keys + baseline
    for (id in family) {
        val existing = seriesById[id]
        val saved = definitions[id] ?: existing ?: continue
        // A range command owns the rule. A subsequent list move owns the location.
        val definition = if (existing == null || existing === saved) saved else {
            val list = taskJson.decodeFromString<TaskItem>(existing.template).listId
            val original = taskJson.decodeFromString<TaskItem>(saved.template)
            saved.copy(template = taskJson.encodeToString(original.copy(listId=list)))
        }
        val template = taskJson.decodeFromString<TaskItem>(definition.template)
        val rule = taskJson.decodeFromString<TaskRepeat>(definition.rule)
        val anchor = LocalDate.ofEpochDay(requireNotNull(template.day))
        val range = ranges[id]
        val retained = tasks.filter { it.seriesId == id }.filter { item ->
            val originalDay = occurrenceDay(anchor, rule, item.occurrence)?.toEpochDay()
            val keep = item.completedAt != null || (range != null && originalDay != null && range.includes(originalDay))
            if (!keep) byId.remove(item.id)
            keep
        }
        val endDay = listOfNotNull(rule.endDay, range?.until?.minus(1)).minOrNull()
        if (range == null || (endDay != null && endDay < anchor.toEpochDay())) {
            if (existing != null || retained.isNotEmpty()) seriesById[id] = (existing ?: definition).copy(stopped = true)
            continue
        }
        val bounded = rule.copy(endDay = endDay)
        var next = existing?.nextIndex ?: 0
        if (range.from != null) next = maxOf(next, firstOccurrenceIndex(anchor, bounded, range.from))
        val revised = definition.copy(rule = taskJson.encodeToString(bounded), nextIndex = next,
            stopped = occurrenceDay(anchor, bounded, next) == null)
        val generated = copy(tasks = retained, series = listOf(revised)).materialize()
        seriesById[id] = generated.series.single()
        for (item in generated.tasks) byId[item.id] = item
    }
    val winningSingles = singleRanges.mapNotNull { (mutation, range) ->
        val item = singles.getValue(mutation)
        item.takeIf { it.day == null || range.includes(it.day) }
    }.associateBy { it.id }
    for (item in singles.values) {
        if (item.id !in winningSingles && byId[item.id]?.completedAt == null) byId.remove(item.id)
    }
    for ((id, item) in winningSingles) if (id !in byId) byId[id] = item
    val roots = seriesRoots + family.associateWith { root }
    val projected = copy(tasks = byId.values.toList(), series = seriesById.values.toList(), seriesRoots = roots)
    return projected.materialize(onlySeries = family)
}

private fun firstOccurrenceIndex(anchor: LocalDate, rule: TaskRepeat, start: Long): Int {
    fun before(index: Int) = occurrenceDay(anchor, rule, index)?.toEpochDay()?.let { it < start } == true
    if (!before(0)) return 0
    var low = 0
    var high = 1
    while (before(high)) {
        low = high
        high *= 2
    }
    while (low + 1 < high) {
        val middle = low + (high - low) / 2
        if (before(middle)) low = middle else high = middle
    }
    return high
}

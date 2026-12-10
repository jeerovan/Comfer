package com.jeerovan.comfer

import com.jeerovan.comfer.notes.NoteEdit
import com.jeerovan.comfer.tasks.TaskItem
import com.jeerovan.comfer.tasks.taskJson
import kotlinx.serialization.json.*
import org.json.JSONObject

internal data class TaskVersion(val id: String, val utcMicros: Long?, val historicalSavedAtMillis: Long?) {
    init {
        require((utcMicros == null) != (historicalSavedAtMillis == null))
        require(historicalSavedAtMillis == null || historicalSavedAtMillis >= 0)
        NoteEdit(utcMicros ?: 0, id) // Validate the canonical mutation UUID for either source.
    }

    fun compare(other: TaskVersion): Int = compareValuesBy(this, other, { it.utcMicros }, { it.id })
    val modifiedMillis: Long get() = historicalSavedAtMillis ?: requireNotNull(utcMicros) / 1000
    fun json(): JSONObject = JSONObject().put("id",id).apply {
        if (utcMicros != null) put("utcMicros",utcMicros) else put("historicalSavedAtMillis",historicalSavedAtMillis)
    }
}

internal fun TaskItem.hasPortableIds() =
    listOfNotNull(id,listId,parentId,seriesId).all { it.isNotBlank() && it.length<=256 }

internal data class TaskDocument(val task: TaskItem, val edit: TaskVersion) {
    constructor(task: TaskItem, edit: NoteEdit): this(task, TaskVersion(edit.id,edit.utcMicros,null))

    init {
        require(task.hasPortableIds())
        require(task.title.isNotBlank() && task.title.length <= 2000 && task.notes.length <= 100000)
        require(task.day == null || task.day in -25567L..2932896L)
        require(task.minute == null || task.day != null && task.minute in 0..1439)
        require(task.occurrence >= 0 && task.parentId != task.id)
        require(task.seriesId == null || task.parentId == null && task.id == "${task.seriesId}:${task.occurrence}")
    }

    val groupId: String get() = buildJsonArray {
        add(task.listId); add(task.parentId?.let(::JsonPrimitive) ?: JsonNull); add(task.completedAt != null)
    }.toString()

    fun document(): JSONObject {
        val portable = JSONObject(taskJson.encodeToString(task))
        for (field in listOf("version","position","updatedAt","notifiedAt")) portable.remove(field)
        return JSONObject().put("version",1).put("task",portable)
            .put("edit",edit.json())
    }

    fun latest(other: TaskDocument): TaskDocument {
        require(task.id == other.task.id)
        val comparison = edit.compare(other.edit)
        if (comparison != 0) return if (comparison > 0) this else other
        require(edit == other.edit && task.copy(position=0,updatedAt=0,notifiedAt=null,version=1) ==
            other.task.copy(position=0,updatedAt=0,notifiedAt=null,version=1))
        return this
    }

    companion object {
        private val fields = setOf("id","listId","title","notes","parentId","starred","day","minute",
            "reminder","completedAt","createdAt","seriesId","occurrence","snoozedUntil")
        fun parse(doc: JSONObject): TaskDocument {
            require(doc.length()==3 && doc.get("version")==1)
            val json=doc.getJSONObject("task")
            require(json.keys().asSequence().toSet()==fields)
            val stamp=doc.getJSONObject("edit")
            val dated=stamp.has("utcMicros")
            val value=stamp.get(if (dated) "utcMicros" else "historicalSavedAtMillis")
            require(stamp.length()==2 && (value is Int || value is Long))
            val time=(value as Number).toLong()
            val edit=TaskVersion(stamp.get("id") as String, time.takeIf { dated }, time.takeUnless { dated })
            val task=taskJson.decodeFromString<TaskItem>(json.toString())
            return TaskDocument(task,edit)
        }
    }
}

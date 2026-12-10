package com.jeerovan.comfer

import com.jeerovan.comfer.tasks.*
import com.jeerovan.comfer.notes.NoteEdit
import org.json.JSONObject

/** One immutable schedule. Device-local reminder state and materialization cursors never travel. */
internal data class TaskSeriesDocument(val root: String, val series: TaskSeries, val change: TaskScheduleEdit?) {
    val template get() = taskJson.decodeFromString<TaskItem>(series.template)
    fun json(): JSONObject {
        val task = JSONObject(taskJson.encodeToString(template))
        listOf("version","updatedAt","position","notifiedAt").forEach(task::remove)
        return JSONObject().put("version",1).put("id",series.id).put("listId",template.listId).put("rootId",root)
            .put("template",task).put("rule",JSONObject(series.rule)).put("change",change?.let {
                JSONObject().put("id",it.mutation).put("utcMicros",it.utcMicros).put("effectiveDay",requireNotNull(it.effectiveDay))
                    .put("fromSeries",it.fromSeries).put("fromOccurrence",it.fromOccurrence)
            } ?: JSONObject.NULL)
    }

    companion object {
        fun parse(doc: JSONObject): TaskSeriesDocument {
            require(doc.length()==7 && doc.get("version")==1 && doc.has("change"))
            val id=doc.get("id") as String
            val root=doc.get("rootId") as String
            require(listOf(id,root).all { it.isNotBlank() && it.length<=245 })
            val portable=doc.getJSONObject("template")
            val task=TaskDocument.parse(JSONObject().put("version",1).put("task",portable)
                .put("edit",JSONObject().put("id","00000000-0000-4000-8000-000000000000").put("historicalSavedAtMillis",0))).task
            require(task.listId==doc.get("listId") && task.parentId==null && task.seriesId==null && task.day!=null)
            val ruleObject=doc.getJSONObject("rule")
            require(ruleObject.keys().asSequence().toSet()==setOf("unit","interval","weekdays","endDay","count"))
            val rule=taskJson.decodeFromString<TaskRepeat>(ruleObject.toString())
            require(rule.interval in 1..1000 && rule.weekdays.all { it in 1..7 } && (rule.count==null || rule.count in 1..10000))
            require(rule.endDay==null || rule.endDay in task.day..2932896L)
            val series=TaskSeries(id,taskJson.encodeToString(task),taskJson.encodeToString(rule))
            val change=if(doc.isNull("change")) null else doc.getJSONObject("change").let {
                require(it.length()==5 && it.get("fromOccurrence") is Int && it.getInt("fromOccurrence")>=0)
                for (key in listOf("utcMicros","effectiveDay")) require(it.get(key) is Int || it.get(key) is Long)
                val stamp=NoteEdit(it.getLong("utcMicros"),it.get("id") as String)
                val from=it.get("fromSeries") as String
                require(from.isNotBlank() && from.length<=245 && from!=id && it.getLong("effectiveDay") in -25567L..2932896L)
                TaskScheduleEdit(root,from,it.getInt("fromOccurrence"),stamp.id,stamp.utcMicros,id,taskJson.encodeToString(series),it.getLong("effectiveDay"))
            }
            require((change==null)==(root==id))
            return TaskSeriesDocument(root,series,change)
        }
    }
}

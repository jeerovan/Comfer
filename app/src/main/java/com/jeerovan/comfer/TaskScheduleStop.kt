package com.jeerovan.comfer

import com.jeerovan.comfer.notes.NoteEdit
import com.jeerovan.comfer.tasks.TaskScheduleEdit
import org.json.JSONObject

/** A dated, immutable range command. The referenced schedule and its completed rows keep their identities. */
internal fun TaskScheduleEdit.stopDocument(list: String): JSONObject {
    require(replacement == null && replacementId == null)
    return JSONObject().put("version",1).put("action","stop").put("id",mutation)
        .put("listId",list).put("rootId",rootId).put("fromSeries",fromSeries)
        .put("fromOccurrence",fromOccurrence).put("effectiveDay",requireNotNull(effectiveDay)).put("utcMicros",utcMicros)
}

internal fun parseScheduleStop(doc: JSONObject): TaskScheduleEdit {
    require(doc.length()==9 && doc.get("action")=="stop" && doc.get("version")==1)
    val id=doc.get("id") as String
    val root=doc.get("rootId") as String
    val source=doc.get("fromSeries") as String
    require(listOf(root,source,doc.get("listId") as String).all { it.isNotBlank() && it.length<=245 })
    require(id!=source && id!=root)
    val index=doc.get("fromOccurrence") as Int
    fun number(key:String):Long {
        val value=doc.get(key)
        require(value is Int || value is Long)
        return (value as Number).toLong()
    }
    val stamp=NoteEdit(number("utcMicros"),id)
    val day=number("effectiveDay")
    require(index>=0 && day in -25567L..2932896L)
    return TaskScheduleEdit(root,source,index,stamp.id,stamp.utcMicros,null,null,day)
}

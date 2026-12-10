package com.jeerovan.comfer

import kotlinx.serialization.json.*
import org.json.JSONObject

internal fun orderId(list: String, parent: String?, completed: Boolean): String = buildJsonArray {
    add(list); add(parent?.let(::JsonPrimitive) ?: JsonNull); add(completed)
}.toString()

internal fun taskCollectionParents(kind: String, doc: JSONObject, identity: ByteArray): List<Pair<String,String>> {
    require(doc.get("version") == 1)
    val id=doc.get("id") as String
    if (kind == "task-list") {
        require(id.isNotBlank() && (doc.get("name") as String).isNotBlank())
        return emptyList()
    }
    if (kind == "task-series") {
        val list = if (doc.opt("action") == "stop") {
            parseScheduleStop(doc)
            doc.getString("listId")
        } else TaskSeriesDocument.parse(doc).template.listId
        return listOf("task-list" to EnrollmentCrypto.taskIdentity(identity,"task-list",list))
    }
    require(kind == "task-order")
    val list=doc.get("listId") as String
    val parent=doc.get("parentId").let { if(it == JSONObject.NULL) null else it as String }
    val completed=doc.get("completed") as Boolean
    require(list.isNotEmpty() && id == orderId(list,parent,completed))
    val members=doc.getJSONArray("members")
    val ids=List(members.length()) { members.get(it) as String }
    require(ids.all(String::isNotEmpty) && ids.distinct().size == ids.size)
    if (!doc.isNull("edit")) {
        val stamp=doc.getJSONObject("edit")
        val time=stamp.get("utcMicros")
        require(time is Long || time is Int)
        com.jeerovan.comfer.notes.NoteEdit((time as Number).toLong(),stamp.get("id") as String)
    }
    return buildList {
        parent?.let { add("task" to EnrollmentCrypto.taskIdentity(identity,"task",it)) }
        add("task-list" to EnrollmentCrypto.taskIdentity(identity,"task-list",list))
    }
}

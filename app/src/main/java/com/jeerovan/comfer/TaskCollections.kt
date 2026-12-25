package com.jeerovan.comfer

import kotlinx.serialization.json.*
import org.json.JSONObject
import com.jeerovan.comfer.tasks.TaskList
import com.jeerovan.comfer.notes.canonicalNoteId

/** Legacy lists have no rename time. The first custom name in the feed wins. */
internal fun TaskList.mergeName(cloud: TaskList): TaskList {
    require(id == cloud.id)
    val comparison = compareValuesBy(this, cloud, { it.renameMicros }, { it.renameId })
    if (comparison > 0) return this
    if (comparison == 0) {
        if (renameMicros != null) require(name == cloud.name)
        if (cloud.name == "Tasks") return this
    }
    return cloud.copy(position = position)
}

internal fun TaskList.collectionDocument(): JSONObject {
    val doc = JSONObject().put("version", 1).put("id", id).put("name", name)
    if (renameMicros != null) doc.put("edit", JSONObject()
        .put("utcMicros", renameMicros).put("id", requireNotNull(renameId)))
    return doc
}

internal fun JSONObject.taskList(): TaskList {
    val name = get("name") as String
    val id = get("id") as String
    require(id.isNotBlank() && id.length <= 256)
    require(name.isNotBlank() && name.length <= 200)
    if (!has("edit")) return TaskList(id, name)
    val edit = getJSONObject("edit")
    val time = edit.get("utcMicros")
    require(time is Long || time is Int)
    val micros = (time as Number).toLong()
    val mutation = edit.get("id") as String
    require(micros >= 0 && canonicalNoteId(mutation))
    return TaskList(id, name, renameMicros = micros, renameId = mutation)
}

internal fun orderId(list: String, parent: String?, completed: Boolean): String = buildJsonArray {
    add(list); add(parent?.let(::JsonPrimitive) ?: JsonNull); add(completed)
}.toString()

internal fun taskCollectionParents(kind: String, doc: JSONObject, identity: ByteArray): List<Pair<String,String>> {
    require(doc.get("version") == 1)
    val id=doc.get("id") as String
    if (kind == "task-list") {
        doc.taskList()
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

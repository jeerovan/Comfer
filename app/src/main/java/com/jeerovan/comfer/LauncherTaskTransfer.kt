package com.jeerovan.comfer

import android.content.Context
import com.jeerovan.comfer.notes.NoteEdit
import com.jeerovan.comfer.tasks.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Synchronizes authored tasks and one-level families grouped by their list. A historical seed retains its
 * displayed save date and carries no authored edit time. */
internal class LauncherTaskTransfer(
    private val context: Context, private val scope: EnrollmentScope, private val slot: String,
    private val master: ByteArray, private val identity: ByteArray,
    private val request: (String,JSONObject)->JSONObject,
    private val verified: (suspend ()->Unit)->Unit,
) {
    private val db=TaskDatabase.get(context)
    private val crypto=EnrollmentCrypto
    private var deletionReady=false
    private var listsReady=false
    private var listDeletionReady=false
    private var listMoveReady=false
    private var parentMoveReady=false
    private var seriesMoveReady=false
    private var batchReady=false
    private var readsOrderReturns=false
    private val retiredOrderBases=mutableMapOf<String,Long>()
    private var familiesReady=false
    private fun writable(list:String) = list == "tasks" || (listsReady && list.length <= 256)
    private fun stateBody()=JSONObject().put("version",1).put("generation",scope.generation).put("taskSchemaVersion",1)
    private fun send(route:String,body:JSONObject)=request("sync/$route",body).also { require(it.get("version")==1) }
    private suspend fun state():TaskReplicaState? {
        val rows=db.dao().replicaState()
        require(rows.all { it.scope==slot }) { "Tasks belong to a different workspace" }
        return rows.singleOrNull()
    }
    private fun basic(item:TaskItem)=item.parentId==null
    private fun stamp(doc:JSONObject?):NoteEdit?=doc?.optJSONObject("edit")?.let { NoteEdit(it.getLong("utcMicros"),it.getString("id")) }
    private fun newer(a:NoteEdit,b:NoteEdit?)=b==null || compareValuesBy(a,b,{it.utcMicros},{it.id})>0
    private fun ids(doc:JSONObject?):List<String> = doc?.getJSONArray("members")?.let { array->List(array.length()) {array.get(it) as String} }.orEmpty()
    // Bind the recovery parent to the shared replacement list and logical
    // parent ID, never to a device-local alias or the time of reconnect.
    private fun splitParentId(list: String, parent: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(parent.toByteArray())
        return "split-$list-" + digest.joinToString("") { "%02x".format(it) }
    }

    private fun decode(head:TaskReplicaHead?)=head?.document?.let(::JSONObject)
    private fun logicalDoc(item:TaskAuthoredEdit,logicalId:String):TaskDocument? {
        val doc=item.document?.let { TaskDocument.parse(JSONObject(it)) } ?: return null
        require(doc.task.id==item.taskId && doc.edit.id==item.mutation && doc.edit.utcMicros==item.utcMicros)
        return doc.copy(task=doc.task.copy(id=logicalId))
    }

    private fun localized(doc:TaskDocument,id:String,before:TaskItem?,position:Int):TaskItem {
        val item=doc.task
        val sameReminder=before!=null && before.day==item.day && before.minute==item.minute &&
            before.completedAt==item.completedAt && before.reminder==item.reminder && before.snoozedUntil==item.snoozedUntil
        return item.copy(id=id,position=position,updatedAt=doc.edit.modifiedMillis,
            version=(before?.version ?: 0L)+1,notifiedAt=if(sameReminder) before?.notifiedAt else null)
    }

    private data class Incoming(val kind:String,val wire:String,val id:String,val revision:Long,val doc:JSONObject,val task:TaskDocument?)
    private fun decrypt(m:JSONObject,op:String):Incoming {
        val kind=m.get("kind") as String
        val version=m.get("revision") as String
        val revision=version.toLong()
        require(revision>0 && revision.toString()==version)
        if(m.get("action")=="delete") {
            require(kind in setOf("task","task-list","task-order") && revision>1 && !m.has("envelope") && !m.has("objects") && m.getJSONArray("parents").length()==0)
            val wire=m.getString("id")
            crypto.decode(wire,32)
            if (kind=="task-list") require(m.has("deletion"))
            if (kind=="task-order") require(!m.has("deletion"))
            val marker=if(m.has("deletion")) crypto.openTaskDeletion(scope,m,op,revision-1,master,identity,kind) else JSONObject()
            return Incoming("$kind-deletion",wire,marker.optString("id",wire),revision,marker,null)
        }
        require(m.get("action")=="put" && !m.has("deletion"))
        val task=if(kind=="task") crypto.openTaskMember(scope,m,op,revision-1,master,identity) else null
        val doc=task?.document() ?: crypto.openTaskCollection(scope,m,op,revision-1,master,identity)
        val id=task?.task?.id ?: doc.getString("id")
        require(when(kind) {
            "task", "task-order" -> true
            "task-series", "task-list" -> true
            else -> false
        }) { "This task family needs a newer adapter" }
        return Incoming(kind,m.getString("id"),id,revision,doc,task)
    }

    private suspend fun apply(incoming:List<Incoming>,previous:String?,next:String?,operation:String?,snapshot:Boolean,returnsOrder:Boolean=false) {
        require(incoming.distinctBy { it.kind to it.wire }.size==incoming.size)
        verified {
            val removals=mutableSetOf<String>()
            TaskStore.replicaTransaction(context,removals) { local ->
                val saved=state()
                require(saved?.cursor == previous && (saved != null || snapshot))
                if (snapshot && saved != null) require(previous != null && saved.packet == null)
                val heads=replicaHeads(slot).associateBy { it.kind to it.wire }.toMutableMap()
                if (snapshot && saved != null) {
                    val present = incoming.mapTo(hashSetOf()) { it.kind.removeSuffix("-deletion") to it.wire }
                    require(heads.values.all { (it.kind.removeSuffix("-deletion") to it.wire) in present })
                }
                val rows=local.tasks.associateBy { it.id }.toMutableMap()
                val lists = local.lists.toMutableList()
                val removedLists = listDeletions(slot).mapTo(hashSetOf()) { it.listId }
                val frozen=saved?.packet?.let(::JSONObject)
                val ours=operation!=null && frozen?.getString("operationId")==operation
                val series=local.series.associateBy { it.id }.toMutableMap()
                val roots=local.seriesRoots.toMutableMap()
                val affected=mutableSetOf<String>()
                var selected = local.preferences.selectedList
                val retiring = incoming.filter { it.kind=="task-list-deletion" }.map { it.id }.toSet()
                val requiredParents = hashSetOf<String>()
                for (marker in incoming.filter { it.kind == "task-list-deletion" }) {
                    val deletion = requireNotNull(stamp(marker.doc))
                    for (item in rows.values) {
                        if (item.listId != marker.id || item.parentId == null) continue
                        val edit = authoredEdit(item.id) ?: continue
                        if (!edit.deleted && newer(NoteEdit(edit.utcMicros,edit.mutation),deletion))
                            requiredParents.add(item.parentId)
                    }
                }
                for (entry in incoming.sortedBy { when (it.kind) {
                    "task-series" -> 0
                    "task-list-deletion" -> 3
                    else -> if (it.task?.task?.parentId != null) 2 else 1
                } }) {
                    val key=entry.kind to entry.wire
                    if (snapshot && saved != null) {
                        // Existing rows, including completed deletions, have
                        // already been applied. Preserve drafts and local IDs.
                        val prior = heads[key] ?: heads[entry.kind.removeSuffix("-deletion") to entry.wire]
                        if (prior != null) {
                            require(entry.revision >= prior.revision)
                            if (entry.revision == prior.revision) {
                                require(entry.kind == prior.kind)
                                continue
                            }
                        }
                    }
                    if(entry.kind=="task" || entry.kind=="task-deletion") require(heads["task-deletion" to entry.wire]==null)
                    if (entry.kind=="task-order-deletion" || entry.kind=="task-list-deletion") {
                        val kind = entry.kind.removeSuffix("-deletion")
                        val old = heads.remove(kind to entry.wire)
                        require(snapshot || (old != null && old.revision + 1 == entry.revision))
                        if (old == null) continue
                        if (kind == "task-order") {
                            val order = JSONObject(old.document)
                            val owner = order.getString("listId")
                            if (owner !in retiring) {
                                val parent = order.getString("parentId")
                                require(incoming.any { it.kind=="task" && it.id==parent &&
                                    it.task?.task?.let { t -> t.listId!=owner && t.parentId==null }==true })
                            }
                        } else {
                            require(old.logicalId == entry.id)
                            val replacement = entry.doc.getString("replacementId")
                            val destination = entry.doc.opt("destination") as String?
                            if (destination != null) require(lists.any { it.id == destination })
                            val deletion = requireNotNull(stamp(entry.doc))
                            val candidates = rows.values.filter { it.listId == entry.id }
                            val pending = candidates.associate { it.id to authoredEdit(it.id) }
                            val kept = hashSetOf<String>()
                            // Resolve children first, regardless of row order. Keeping a parent
                            // for a newer child must not keep its earlier siblings.
                            for (item in candidates) {
                                require(item.seriesId == null || destination != null)
                                val edit = pending.getValue(item.id) ?: continue
                                if (!edit.deleted && newer(NoteEdit(edit.utcMicros, edit.mutation), deletion)) {
                                    kept.add(item.id)
                                    if (destination == null) item.parentId?.let { parent ->
                                        require(parent in pending && rows.getValue(parent).parentId == null)
                                        kept.add(parent)
                                    }
                                }
                            }
                            for (item in candidates) {
                                val edit = pending.getValue(item.id)
                                val target = if (item.id in kept) replacement else destination
                                if (target != null) {
                                    val parent = item.parentId
                                    val link = if (destination != null && target == replacement &&
                                        parent != null && parent !in kept) {
                                        val source = rows.getValue(parent)
                                        require(source.parentId == null && source.seriesId == null &&
                                            source.listId in setOf(entry.id,destination))
                                        val original = heads.values.singleOrNull { it.kind=="task" && it.localId==parent }
                                        val clone = splitParentId(replacement, original?.logicalId ?: parent)
                                        val current = rows[clone]
                                        if (current == null) {
                                            val copy = source.copy(id=clone,listId=replacement,notifiedAt=null)
                                            rows[clone] = copy
                                            val time = pending[parent]?.utcMicros ?: original?.let {
                                                TaskDocument.parse(JSONObject(it.document)).edit.utcMicros
                                            }
                                            if (time != null) {
                                                val version = NoteEdit(time,taskId())
                                                authoredEdits(listOf(TaskAuthoredEdit(clone,version.id,time,false,
                                                    TaskDocument(copy,version).document().toString())))
                                            }
                                        } else require(current.listId==replacement && current.parentId==null)
                                        clone
                                    } else parent
                                    val moved = item.copy(listId = target, parentId = link)
                                    rows[item.id] = moved
                                    if (edit != null) {
                                        val document = TaskDocument(moved, NoteEdit(edit.utcMicros,edit.mutation)).document()
                                        authoredEdits(listOf(edit.copy(document = document.toString())))
                                    }
                                } else {
                                    rows.remove(item.id)
                                    removals.add(item.id)
                                    if (edit != null) acknowledgeEdit(item.id,edit.mutation)
                                }
                            }
                            if (destination != null) {
                                // Some earlier children were already applied before this marker.
                                // Rebind them and any older local-only siblings in this transaction.
                                for (root in candidates.filter { it.parentId==null && it.id in kept }) {
                                    val children = rows.values.filter { it.parentId==root.id && it.listId==destination }
                                    if (children.isEmpty()) continue
                                    val head = heads.values.singleOrNull { it.kind=="task" && it.localId==root.id }
                                    val accepted = decode(head)?.let { TaskDocument.parse(it) }
                                    val clone = splitParentId(destination,"$replacement:${head?.logicalId ?: root.id}")
                                    val source = accepted?.task ?: root
                                    require(source.parentId==null && source.seriesId==null && clone !in rows)
                                    val copy = source.copy(id=clone,listId=destination,notifiedAt=null)
                                    rows[clone] = copy
                                    val stamp = NoteEdit(accepted?.edit?.utcMicros ?: deletion.utcMicros,taskId())
                                    authoredEdits(listOf(TaskAuthoredEdit(clone,stamp.id,stamp.utcMicros,false,
                                        TaskDocument(copy,stamp).document().toString())))
                                    for (child in children) {
                                        val moved = child.copy(parentId=clone)
                                        rows[child.id]=moved
                                        val edit = pending[child.id] ?: continue
                                        val doc = TaskDocument(moved,NoteEdit(edit.utcMicros,edit.mutation))
                                        authoredEdits(listOf(edit.copy(document=doc.document().toString())))
                                    }
                                }
                            }
                            if (destination != null) {
                                require(heads.values.none { it.kind=="task-series" && JSONObject(it.document).getString("listId")==entry.id })
                                // Local definitions may still be waiting for their first upload.
                                for ((id,definition) in series.toMap()) {
                                    if (taskJson.decodeFromString<TaskItem>(definition.template).listId==entry.id)
                                        series[id]=definition.inList(destination)
                                }
                                if (ours) {
                                    // Moving an untouched generated date is implicit in the schedule.
                                    val known= heads.values.filter { it.kind=="task" }.mapTo(hashSetOf()) { it.localId }
                                    for (row in rows.values) {
                                        val def=series[row.seriesId] ?: continue
                                        if (row.listId!=destination || row.id in known || !row.matchesGeneratedOccurrence(def)) continue
                                        val edit=authoredEdit(row.id) ?: continue
                                        if (!edit.deleted && edit.utcMicros==deletion.utcMicros) acknowledgeEdit(row.id,edit.mutation)
                                    }
                                }
                            }
                            lists.removeAll { it.id == entry.id }
                            if (rows.values.any { it.listId==replacement } && lists.none { it.id==replacement })
                                lists.add(TaskList(replacement,entry.doc.getString("name"),lists.size))
                            if (selected==entry.id) selected = lists.firstOrNull { it.id==replacement }?.id
                                ?: destination ?: lists.firstOrNull()?.id.orEmpty()
                            cancelListDeletion(slot,entry.id)
                            orderIntents().filter { it.listId==entry.id }.forEach { acknowledgeOrder(it.mutation) }
                        }
                        retireContainer(slot,kind,entry.wire)
                        continue
                    }
                    if(entry.kind=="task-deletion") {
                        val old=heads.remove("task" to entry.wire)
                        require(snapshot || (old!=null && entry.revision==old.revision+1))
                        val localId=old?.localId ?: entry.id
                        if(old!=null) {
                            val prior=TaskDocument.parse(JSONObject(old.document))
                            val retiringList = prior.task.listId in retiring
                            require(prior.task.seriesId==null && (retiringList ||
                                (basic(prior.task) && rows.values.none {it.parentId==localId})))
                            require(!entry.doc.has("id") || entry.id==old.logicalId)
                            val pending=authoredEdit(localId)
                            val deletion=stamp(entry.doc)
                            if(pending!=null && !pending.deleted) require(deletion!=null && pending.document!=null)
                            if(localId in requiredParents || (pending!=null && !pending.deleted &&
                                newer(NoteEdit(pending.utcMicros,pending.mutation),deletion))) {
                                entry.doc.put("claimedLocal",localId)
                                if (pending == null) {
                                    val micros = prior.edit.utcMicros
                                    if (micros != null) authoredEdits(listOf(TaskAuthoredEdit(
                                        localId,prior.edit.id,micros,false,prior.document().toString())))
                                }
                            } else {
                                rows.remove(localId)
                                removals.add(localId)
                                if(pending!=null) acknowledgeEdit(localId,pending.mutation)
                            }
                            removeReplicaTask(slot,entry.wire)
                        }
                        val tombstone=TaskReplicaHead(slot,"task-deletion",entry.wire,old?.logicalId ?: entry.id,localId,entry.revision,entry.doc.toString())
                        replicaHead(tombstone);heads[key]=tombstone
                        continue
                    }
                    val head=heads[key]
                    val returned=returnsOrder && head==null && entry.kind=="task-order" &&
                        entry.revision>=3 && !entry.doc.isNull("parentId")
                    require(snapshot || returned || entry.revision==(head?.revision ?: 0L)+1)
                    val creation=if(ours && head==null && entry.kind=="task") frozen?.optJSONObject("localCreation") else null
                    val creating=creation!=null && creation.getString("logicalId")==entry.id
                    var localId=head?.localId ?: if(creating) requireNotNull(creation).getString("localId") else entry.id
                    val recovery=heads.values.firstOrNull { it.kind=="task-deletion" && JSONObject(it.document).let { marker->
                        marker.has("claimedLocal") && marker.optString("replacementId")==entry.id } }
                    if(head==null && recovery!=null) localId=recovery.localId
                    // The encrypted head keeps the cloud parent ID. Compare and
                    // materialize the child using this installation's parent ID.
                    val remote=entry.task?.let { doc ->
                        val parent=doc.task.parentId ?: return@let doc
                        val parentHead = heads["task" to crypto.taskIdentity(identity,"task",parent)]
                        require(parentHead != null && parentHead.logicalId == parent)
                        doc.copy(task=doc.task.copy(parentId=parentHead.localId))
                    }
                    if (entry.kind=="task-series" && head!=null) {
                        val prior=JSONObject(head.document)
                        val marker=incoming.single { it.kind=="task-list-deletion" && it.id==prior.getString("listId") }
                        val target=marker.doc.getString("destination")
                        require(taskJson.parseToJsonElement(relocate(prior,target).toString())==
                            taskJson.parseToJsonElement(entry.doc.toString())) { "A move cannot rewrite a schedule" }
                    }
                    if (entry.kind == "task-list") {
                        val cloud = entry.doc.taskList()
                        // Keep the accepted revision below for conflict resolution.
                        // A delayed list name must not undo a local list deletion.
                        if (cloud.id !in removedLists) {
                            val index = lists.indexOfFirst { it.id == cloud.id }
                            val winner = if (index < 0) cloud else lists[index].mergeName(cloud)
                            if (index < 0) lists.add(winner) else lists[index] = winner
                        }
                    } else if(entry.kind=="task-series" && entry.doc.opt("action")=="stop") {
                        val stop=parseScheduleStop(entry.doc)
                        val prior=scheduleHistory(stop.rootId).singleOrNull { it.mutation==stop.mutation }
                        if(prior==null) saveScheduleEdit(stop) else require(prior==stop)
                        affected.add(stop.rootId)
                    } else if(entry.kind=="task-series") {
                        val definition=TaskSeriesDocument.parse(entry.doc)
                        val id=definition.series.id
                        val original=series[id]
                        if(original!=null && !ours) {
                            // A local UUID collision cannot claim someone else's schedule.
                            require(roots[id]==definition.root && heads.values.any { it.kind=="task-series" && it.logicalId==id })
                        }
                        series[id]=original?.inList(definition.template.listId) ?: definition.series
                        roots[id]=definition.root
                        saveLineage(TaskSeriesLineage(id,definition.root))
                        definition.change?.let { change ->
                            val previousEdit=scheduleHistory(definition.root).singleOrNull { it.mutation==change.mutation }
                            if(previousEdit==null) saveScheduleEdit(change)
                            else {
                                val savedDefinition=taskJson.decodeFromString<TaskSeries>(requireNotNull(previousEdit.replacement))
                                require(taskJson.parseToJsonElement(TaskSeriesDocument(definition.root,savedDefinition.inList(definition.template.listId),previousEdit).json().toString())==
                                    taskJson.parseToJsonElement(entry.doc.toString()))
                            }
                        }
                        affected.add(definition.root)
                    }
                    // While a local removal waits for Undo or older readers,
                    // stage late arrivals in the replica without orphaning UI rows.
                    if (remote!=null && remote.task.listId in removedLists) {
                        val staged = TaskReplicaHead(slot,entry.kind,entry.wire,entry.id,localId,entry.revision,entry.doc.toString())
                        replicaHead(staged);heads[key]=staged
                        continue
                    }
                    if(remote!=null) {
                        val seriesId=remote.task.seriesId
                        if(seriesId!=null) {
                            require(seriesId in series)
                            affected.add(roots[seriesId] ?: seriesId)
                        }
                        val sharedOccurrence=seriesId!=null && rows[localId]?.seriesId==seriesId
                        // Preserve independently created local data under its own ID.
                        val sharedParent = remote.task.parentId == null &&
                            localId.startsWith("split-${remote.task.listId}-") && rows[localId]?.listId == remote.task.listId
                        if(head==null && rows.containsKey(localId) && !ours && !sharedOccurrence && !sharedParent && recovery==null)
                            localId=UUID.randomUUID().toString()
                        val before=rows[localId]
                        val pending=authoredEdit(localId)
                        if(pending?.deleted==true && head!=null && remote.task.seriesId==null) {
                            // Retain the hidden row while its delete wins. A newer remote edit cancels the local delete.
                            val restoredWithList = retiring.isNotEmpty() &&
                                TaskDocument.parse(JSONObject(head.document)).task.listId in retiring
                            if(!restoredWithList && remote.edit.compare(TaskVersion(pending.mutation,pending.utcMicros,null))<=0) {
                                val updated=head.copy(revision=entry.revision,document=entry.doc.toString())
                                replicaHead(updated);heads[key]=updated
                                continue
                            }
                            acknowledgeEdit(localId,pending.mutation)
                        } else if(pending?.deleted==true) {
                            if(creating && remote.task.seriesId==null) {
                                val created=TaskReplicaHead(slot,entry.kind,entry.wire,entry.id,localId,entry.revision,entry.doc.toString())
                                replicaHead(created);heads[key]=created
                                continue
                            }
                            error("Pending local task deletion")
                        }
                        if ((head!=null || creating) && pending!=null && !pending.deleted && pending.document==null)
                            error("The pending task edit has no frozen snapshot")
                        val candidate=if ((head!=null || creating || sharedOccurrence || recovery!=null) && pending?.document!=null) requireNotNull(logicalDoc(pending,entry.id)) else null
                        // Undo captured the child before the parent split. Only our
                        // acknowledged move may replace that same edit's parent link.
                        val assignedCopy = ours && candidate!=null && candidate.edit==remote.edit &&
                            candidate.task.parentId!=null && incoming.any { marker ->
                                marker.kind=="task-list-deletion" && marker.doc.opt("destination")==remote.task.listId &&
                                    head!=null && TaskDocument.parse(JSONObject(head.document)).task.let { prior ->
                                        prior.listId==marker.id && prior.parentId!=null && remote.task.parentId==
                                            splitParentId(remote.task.listId,"${marker.doc.getString("replacementId")}:${prior.parentId}")
                                    }
                            }
                        val comparable = if (assignedCopy && candidate!=null)
                            candidate.copy(task=candidate.task.copy(parentId=remote.task.parentId)) else candidate
                        if(comparable==null || comparable.latest(remote).edit==remote.edit) {
                            val unchanged=!assignedCopy && candidate?.edit==remote.edit && before!=null
                            if(!unchanged) {
                                rows[localId]=localized(remote,localId,before,before?.position ?: ((rows.values.minOfOrNull { it.position } ?: 1)-1))
                            }
                            if(pending!=null) acknowledgeEdit(localId,pending.mutation)
                        }
                    }
                    val updated=TaskReplicaHead(slot,entry.kind,entry.wire,entry.id,localId,entry.revision,entry.doc.toString())
                    replicaHead(updated);heads[key]=updated
                }
                // Resolve content first. A subtask's list follows its parent
                // even when the device that edited the child missed the move.
                val taskHeads = heads.values.filter { it.kind=="task" }.associateBy { it.localId }
                for (child in rows.values) {
                    val parent = rows[child.parentId ?: continue] ?: continue
                    if (child.listId == parent.listId) continue
                    val rootHead = requireNotNull(taskHeads[parent.id])
                    val remoteRoot = TaskDocument.parse(JSONObject(rootHead.document)).task
                    val remoteChild = taskHeads[child.id]?.let { TaskDocument.parse(JSONObject(it.document)).task }
                    require(remoteRoot.parentId==null && remoteRoot.seriesId==null)
                    require(remoteChild==null || remoteChild.parentId==rootHead.logicalId && remoteChild.listId==remoteRoot.listId)
                    val edit = authoredEdit(child.id)
                    val move = authoredEdit(parent.id)
                    require(edit!=null || move!=null)
                    require((move?.let { logicalDoc(it,rootHead.logicalId)?.task?.listId } ?: remoteRoot.listId)==parent.listId)
                    rows[child.id] = child.copy(listId=parent.listId)
                    if (edit!=null) {
                        val doc = requireNotNull(logicalDoc(edit,child.id))
                        require(doc.task.parentId==parent.id)
                        val linked = doc.copy(task=doc.task.copy(listId=parent.listId))
                        authoredEdits(listOf(edit.copy(document=linked.document().toString())))
                    }
                }
                applyOrder(heads.values,rows)
                replicaState(TaskReplicaState(slot,next,if(ours) null else saved?.packet))
                if (snapshot) clearPages(slot)
                if (snapshot && saved == null && lists.size > 1 && lists.any { it.id != "tasks" } &&
                    heads.values.none { it.kind=="task-list" && it.logicalId=="tasks" } &&
                    rows.values.none { it.listId=="tasks" } && local.series.isEmpty()) {
                    lists.removeAll { it.id=="tasks" && it.name=="Tasks" && it.renameMicros==null }
                }
                if (lists.isEmpty()) {
                    // Both installations removed their own penultimate list.
                    // This ID is persisted before the pending deletion freezes.
                    require(removedLists.isNotEmpty())
                    lists.add(TaskList(taskId(),"Tasks"))
                }
                if (lists.none { it.id==selected }) selected = lists.first().id
                var projected=local.copy(lists=lists,preferences=local.preferences.copy(selectedList=selected),tasks=rows.values.toList(),series=series.values.toList(),seriesRoots=roots)
                for (root in affected) {
                    val family=roots.filterValues { it==root }.keys
                    require(root in series)
                    val history=scheduleHistory(root)
                    require(history.all { it.fromSeries in family })
                    projected=projected.applyScheduleRanges(root,history).materialize(onlySeries=family)
                }
                projected
            }
        }
    }

    private suspend fun TaskDao.applyOrder(heads:Collection<TaskReplicaHead>,rows:MutableMap<String,TaskItem>) {
        val known=heads.filter { it.kind=="task" }.associateBy { it.logicalId }
        val drags=orderIntents()
        for(order in heads.filter { it.kind=="task-order" }) {
            val doc=JSONObject(order.document)
            val list=doc.getString("listId")
            val done=doc.getBoolean("completed")
            val parent=if (doc.isNull("parentId")) null else known.getValue(doc.getString("parentId")).localId
            val drag=drags.singleOrNull { it.listId==list && it.parentKey==parent.orEmpty() && it.completed==done }
            val peer=stamp(doc)
            if(drag!=null && newer(NoteEdit(drag.utcMicros,drag.mutation),peer)) continue
            val accepted=ids(doc).mapNotNull { known[it]?.localId }.filter { id->
                rows[id]?.let { it.parentId==parent && it.listId==list && (it.completedAt!=null)==done }==true
            }
            val ranks=accepted.map { rows.getValue(it).position }.sorted()
            accepted.forEachIndexed { index,id -> rows[id]=rows.getValue(id).copy(position=ranks[index]) }
            if(drag!=null) acknowledgeOrder(drag.mutation)
        }
    }

    private suspend fun bootstrap(replacing: String? = null) {
        try {
            readSnapshot(replacing)
        } catch (failure: BillingResponse) {
            if (failure.status != 409 || failure.reason != "bootstrap_expired") throw failure
            verified { db.dao().clearPages(slot) }
            readSnapshot(replacing)
        }
    }

    private suspend fun readSnapshot(replacing: String?) {
        val staged = db.dao().snapshotPages(slot)
        check(staged.withIndex().all { (i,row) -> row.page == i && row.base == replacing })
        val saved = staged.firstOrNull()?.let { JSONObject(it.body) }
        val id = saved?.getString("bootstrapId") ?: UUID.randomUUID().toString()
        var dialect = saved?.getInt("dialect") ?: 9
        fun stage(page: Int, value: JSONObject) = verified {
            db.dao().stagePage(TaskSnapshotPage(slot, page, replacing, value.toString()))
        }
        fun body()=stateBody().put("bootstrapId",id).put("taskSchemaVersion",dialect)
        fun checkScope(reply:JSONObject) { check(reply.getString("generation")==scope.generation && reply.getString("bootstrapId")==id) }
        fun startRequest(): JSONObject = try { send("bootstrap/start",body()) } catch (error: BillingResponse) {
            if (dialect == 1 || error.status!=426 || error.reason!="unsupported_task_schema") throw error
            dialect = if (dialect >= 5) dialect-1 else 1
            startRequest()
        }
        val start = saved ?: startRequest()
        checkScope(start)
        var cursor=start.getString("cursor")
        if (saved == null) stage(0, start.put("dialect", dialect))
        var index = 1
        val entries=mutableListOf<Incoming>();val seen=mutableSetOf<String>();var bytes=0L
        while(true) {
            check(seen.add(cursor))
            val cached = staged.getOrNull(index)
            val page = cached?.let { JSONObject(it.body) } ?: send("bootstrap/page",body().put("cursor",cursor))
            checkScope(page)
            bytes+=page.toString().toByteArray().size
            require(bytes<=8L*1024*1024)
            val rows=page.getJSONArray("entries")
            for(i in 0 until rows.length()) {val row=rows.getJSONObject(i);entries+=decrypt(row,row.getString("operationId"))}
            cursor=page.getString("nextCursor")
            val complete = page.get("complete") as Boolean
            check(complete || cursor !in seen)
            if (cached == null) stage(index, page)
            index++
            if (complete) break
        }
        val end=send("bootstrap/complete",body().put("cursor",cursor));checkScope(end)
        val watermark = end.get("cursor").let { if (it == JSONObject.NULL) null else it as String }
        if (watermark != null) require(UUID.fromString(watermark).toString() == watermark)
        if (replacing != null) require(watermark != null)
        apply(entries, replacing, watermark, null, true)
    }

    private suspend fun pull(accepted: JSONObject? = null):Boolean {
        val saved = state()
        val resuming = saved != null && db.dao().snapshotPages(slot).isNotEmpty()
        var bootstrapped = saved == null || resuming
        if (bootstrapped) bootstrap(saved?.cursor)
        var advanced = resuming
        while(true) {
            val before=requireNotNull(state()).cursor
            val fields=stateBody().put("cursor",before ?: JSONObject.NULL)
            fun feed(version:Int):JSONObject = try {
                send("feed",fields.put("taskSchemaVersion",version))
            } catch(e:BillingResponse) {
                if(version==1 || e.reason!="unsupported_task_schema" || e.status!=426) throw e
                feed(version-1)
            }
            val page = try { feed(10) } catch (failure: BillingResponse) {
                if (failure.status != 409 || failure.reason != "bootstrap_required" ||
                    bootstrapped || before == null) throw failure
                // Only run() passes a group with a verified receipt. Commit
                // its local IDs before a newer snapshot can supersede it.
                if (accepted != null && state()?.packet != null) {
                    val op = accepted.getString("operationId")
                    check(JSONObject(requireNotNull(state()?.packet)).getString("operationId") == op)
                    val members = accepted.getJSONArray("members")
                    val confirmed = List(members.length()) {
                        val row = JSONObject(members.getJSONObject(it).toString())
                        row.put("revision", (row.getString("baseRevision").toLong() + 1).toString())
                        decrypt(row, op)
                    }
                    apply(confirmed, before, before, op, false, true)
                }
                bootstrap(before)
                bootstrapped = true
                advanced = true
                continue
            }
            readsOrderReturns=fields.getInt("taskSchemaVersion")>=10
            batchReady=page.optBoolean("taskBatchReady",false)
            seriesMoveReady=page.optBoolean("taskSeriesMoveReady",false)
            parentMoveReady=page.optBoolean("taskParentMoveReady",false)
            listMoveReady=page.optBoolean("taskListMoveReady",false)
            familiesReady=page.optBoolean("taskFamiliesReady",false)
            listDeletionReady=page.optBoolean("taskListDeletionReady",false)
            listsReady=page.optBoolean("taskListsReady",false)
            deletionReady=page.optBoolean("taskDeletionReady",false)
            val groups=page.getJSONArray("groups");val more=page.get("hasMore") as Boolean
            if(groups.length()==0) {
                check(!more && page.get("cursor")== (before ?: JSONObject.NULL))
                return advanced
            }
            check(groups.length()==1)
            val next=page.getString("cursor")
            require(UUID.fromString(next).toString()==next && next!=before)
            val group=groups.getJSONObject(0);val op=group.getString("operationId")
            val members=group.getJSONArray("members");require(members.length() in 1..512)
            if (members.length()>128 || group.has("memberCount")) require(group.get("memberCount")==members.length())
            apply(List(members.length()) {decrypt(members.getJSONObject(it),op)},before,next,op,false,
                readsOrderReturns && group.optBoolean("returnsTaskOrder",false))
            advanced=true;if(!more)return true
        }
    }

    private fun orderMember(head:TaskReplicaHead?,list:String,done:Boolean,sequence:List<String>,edit:NoteEdit?,op:String,parent:String?=null):JSONObject {
        val doc=JSONObject().put("version",1).put("id",orderId(list,parent,done)).put("listId",list).put("parentId",parent ?: JSONObject.NULL)
            .put("completed",done).put("members",JSONArray(sequence)).put("edit",edit?.let {
                JSONObject().put("id",it.id).put("utcMicros",it.utcMicros)
            } ?: JSONObject.NULL)
        val retired=if (head==null && parent!=null)
            retiredOrderBases[crypto.taskIdentity(identity,"task-order",doc.getString("id"))] else null
        return crypto.taskCollectionMember(scope,"task-order",doc,op,head?.revision ?: retired ?: 0,master,identity)
    }

    private fun addListMember(list:TaskList,head:TaskReplicaHead?,members:JSONArray,op:String) {
        members.put(crypto.taskCollectionMember(scope,"task-list",list.collectionDocument(),
            op,head?.revision ?: 0L,master,identity))
    }

    // A single signed group retires the original list and all its orders.
    // Leave unsupported families and oversized groups queued in their entirety.
    private fun relocate(doc: JSONObject, destination: String): JSONObject {
        doc.put("listId",destination)
        doc.optJSONObject("template")?.put("listId",destination)
        return doc
    }

    private fun TaskSeries.inList(destination: String): TaskSeries {
        val item = taskJson.decodeFromString<TaskItem>(template)
        return copy(template=taskJson.encodeToString(item.copy(listId=destination)))
    }

    private suspend fun TaskDao.removalMembers(
        removal: TaskListDeletion, heads: List<TaskReplicaHead>, op: String, localLists: List<TaskList>
    ): JSONArray? {
        val destination = removal.destination
        if (destination != null && (!listMoveReady || localLists.none { it.id==destination })) return null
        val id = removal.listId
        val list = heads.singleOrNull { it.kind=="task-list" && it.logicalId==id } ?: return null
        val tasks = heads.filter { it.kind=="task" }.map { it to TaskDocument.parse(JSONObject(it.document)) }
            .filter { it.second.task.listId==id }
        val schedules = heads.filter { it.kind=="task-series" && JSONObject(it.document).getString("listId")==id }
        if ((schedules.isNotEmpty() || tasks.any { it.second.task.seriesId!=null }) &&
            (destination==null || !seriesMoveReady)) return null
        val orders = heads.filter { it.kind=="task-order" && JSONObject(it.document).getString("listId")==id }
        val stamp = NoteEdit(removal.utcMicros,removal.mutation)
        val edited = tasks.filter { it.second.edit.compare(TaskVersion(stamp.id,stamp.utcMicros,null))>0 }
        val parents = edited.mapNotNullTo(hashSetOf()) { it.second.task.parentId }
        val survivors = if (destination == null)
            edited + tasks.filter { it.first.logicalId in parents && it !in edited }
        else edited
        val replacement = taskId()
        val result = JSONArray()
        val last = heads.none { it.kind=="task-list" && it.logicalId!=id }
        if (destination != null && heads.none { it.kind=="task-list" && it.logicalId==destination })
            addListMember(localLists.single { it.id==destination },null,result,op)
        if (survivors.isNotEmpty()) addListMember(TaskList(replacement,removal.name),null,result,op)
        else if (last && destination==null) addListMember(localLists.first(),null,result,op)
        val kept = survivors.mapTo(hashSetOf()) { it.first.logicalId }
        val copies = if (destination == null) emptyMap() else
            (parents - kept).associateWith { splitParentId(replacement,it) }
        if (!fits(result.length()+tasks.size+orders.size+copies.size+schedules.size+1)) return null
        for (head in schedules) {
            val moved = relocate(JSONObject(head.document),requireNotNull(destination))
            result.put(crypto.taskCollectionMember(scope,"task-series",moved,op,head.revision,master,identity))
        }
        for ((parent,clone) in copies) {
            val source = tasks.singleOrNull { it.first.logicalId==parent }?.second ?: return null
            if (source.task.parentId != null) return null
            val copy = TaskDocument(source.task.copy(id=clone,listId=replacement),stamp)
            result.put(crypto.taskMember(scope,copy,op,0,master,identity))
        }
        // A parent edited later retains its identity. Earlier children need a
        // destination copy using the parent as it was when the user moved it.
        val destinationCopies = linkedMapOf<String,String>()
        if (destination != null) {
            val roots = tasks.filter { it.first.logicalId !in kept }
                .mapNotNull { it.second.task.parentId }.filter { it in kept }.toSet()
            for (parent in roots) {
                val (head,doc) = tasks.single { it.first.logicalId==parent }
                val local = authoredEdit(head.localId)
                val source = if (local != null && !local.deleted && local.utcMicros==removal.utcMicros)
                    logicalDoc(local,parent)?.task ?: return null else doc.task
                val clone = splitParentId(destination,"$replacement:$parent")
                destinationCopies[parent] = clone
                val copy = TaskDocument(source.copy(id=clone,listId=destination),stamp)
                result.put(crypto.taskMember(scope,copy,op,0,master,identity))
            }
        }
        for ((head,doc) in tasks) {
            if (head.logicalId in kept) {
                val moved = doc.copy(task=doc.task.copy(listId=replacement,
                    parentId=doc.task.parentId?.let { copies[it] ?: it }))
                result.put(crypto.taskMember(scope,moved,op,head.revision,master,identity))
            } else if (destination != null) {
                val local = authoredEdit(head.localId)
                val moved = if (local != null && local.utcMicros == removal.utcMicros && !local.deleted) {
                    val frozen = logicalDoc(local,head.logicalId) ?: return null
                    if (frozen.task.listId != destination || frozen.task.completedAt != doc.task.completedAt) return null
                    frozen.copy(task=frozen.task.copy(parentId=doc.task.parentId))
                } else TaskDocument(doc.task.copy(listId=destination),stamp)
                val target = doc.task.parentId?.let { destinationCopies[it] ?: it }
                result.put(crypto.taskMember(scope,moved.copy(task=moved.task.copy(parentId=target)),op,head.revision,master,identity))
            } else {
                result.put(crypto.taskDeletion(scope,head.logicalId,taskId(),stamp,op,head.revision,master,identity))
            }
        }
        for (order in orders) {
            val doc = JSONObject(order.document)
            val parent = if (doc.isNull("parentId")) null else doc.getString("parentId")
            val remaining = ids(doc).mapNotNull { copies[it] ?: it.takeIf(kept::contains) }
            if (remaining.isNotEmpty())
                result.put(orderMember(null,replacement,doc.getBoolean("completed"),remaining,stamp(doc),op,
                    parent?.let { copies[it] ?: it }))
            if (destination != null) {
                val moving = ids(doc).mapNotNull { destinationCopies[it] ?: it.takeUnless(kept::contains) }
                val target = parent?.let { destinationCopies[it] ?: it }
                if (moving.isNotEmpty()) {
                    val done=doc.getBoolean("completed")
                    val prior=heads.singleOrNull { it.kind=="task-order" && it.logicalId==orderId(destination,target,done) }
                    val before=decode(prior)
                    result.put(orderMember(prior,destination,done,moving + ids(before),stamp(before),op,target))
                }
            }
            result.put(JSONObject().put("kind","task-order").put("id",order.wire).put("action","delete")
                .put("parents",JSONArray()).put("baseRevision",order.revision.toString()))
        }
        result.put(crypto.taskDeletion(scope,id,replacement,stamp,op,list.revision,master,identity,"task-list",removal.name,destination))
        return result.takeIf { fits(it.length()) && fitsBytes(it) }
    }

    private suspend fun TaskDao.familyMembers(
        family: List<TaskItem>, tasks: Map<String,TaskReplicaHead>, orders: Map<String,TaskReplicaHead>,
        op: String, reserved: Set<String>, replacements: Map<String,String>
    ): JSONArray? {
        val root = family.single { it.parentId == null }
        fun logical(id: String) = tasks[id]?.logicalId ?: replacements[id] ?: id
        val members = JSONArray()
        val changed = linkedMapOf<String,TaskItem>()
        for (item in family) {
            val head = tasks[item.id]
            val edit = authoredEdit(item.id)
            if (head != null && edit == null) continue
            if (!item.hasPortableIds() || item.seriesId != null || edit?.deleted == true ||
                (head == null && logical(item.id) in reserved)) return null
            val localDoc = if (edit == null)
                TaskDocument(item, TaskVersion(taskId(), null, item.updatedAt))
            else logicalDoc(edit, item.id) ?: return null
            val doc = localDoc.copy(task=localDoc.task.copy(id=logical(item.id),parentId=item.parentId?.let(::logical)))
            val old = decode(head)?.let { TaskDocument.parse(it) }
            if (old != null && (old.task.listId != root.listId || old.task.parentId != doc.task.parentId) &&
                (old.task.parentId == null || doc.task.parentId != splitParentId(root.listId,old.task.parentId))) return null
            if (old?.groupId != doc.groupId) {
                if (old != null) changed[old.groupId] = old.task
                changed[doc.groupId] = doc.task
            }
            members.put(crypto.taskMember(scope,doc,op,head?.revision ?: 0L,master,identity))
        }
        if (members.length() == 0) return null
        val moving = family.mapTo(hashSetOf()) { logical(it.id) }
        for ((group,item) in changed) {
            val head = orders[group]
            val prior = decode(head)
            val done = item.completedAt != null
            val sequence = ids(prior).toMutableList()
            val accepted = family.filter { it.listId == item.listId && it.parentId?.let(::logical) == item.parentId && (it.completedAt != null)==done }
                .sortedBy { it.position }.map { logical(it.id) }
            sequence.removeAll { it in moving && it !in accepted }
            sequence.addAll(0, accepted.filterNot { it in sequence })
            members.put(orderMember(head,item.listId,done,sequence,stamp(prior),op,item.parentId))
        }
        return members
    }

    // A parent leaving a still-live destination must also retire its previous
    // child orders. Build the complete graph again from durable heads on retry.
    private suspend fun TaskDao.returningParent(
        root: TaskItem, head: TaskReplicaHead, old: TaskDocument, rows: Map<String,TaskItem>,
        tasks: Map<String,TaskReplicaHead>, orders: Map<String,TaskReplicaHead>, op: String
    ): JSONArray? {
        val result = JSONArray()
        val dest = old.task.listId
        val copyId = splitParentId(dest,"${root.listId}:${head.logicalId}")
        val copy = authoredEdit(copyId)?.let { logicalDoc(it,copyId) }
        val edit = authoredEdit(root.id) ?: return null
        val current = logicalDoc(edit,head.logicalId) ?: return null
        val byLogical = tasks.values.associateBy { it.logicalId }
        val sequences = linkedMapOf<String,MutableList<String>>()
        val samples = mutableMapOf<String,TaskItem>()
        val stamps = mutableMapOf<String,NoteEdit?>()
        fun sequence(doc:TaskDocument):MutableList<String> = sequences.getOrPut(doc.groupId) {
            val before = decode(orders[doc.groupId])
            samples[doc.groupId] = doc.task
            stamps[doc.groupId] = stamp(before)
            ids(before).toMutableList()
        }
        result.put(crypto.taskMember(scope,current,op,head.revision,master,identity))
        val top = sequence(old)
        val index = top.indexOf(head.logicalId)
        if (index < 0) return null
        top.removeAt(index)
        if (copy != null) {
            result.put(crypto.taskMember(scope,copy,op,0,master,identity))
            sequence(copy).add(if(copy.groupId==old.groupId) index else 0,copyId)
        }
        sequence(current).add(0,head.logicalId)
        for (done in listOf(false,true)) {
            val order = orders[orderId(dest,head.logicalId,done)] ?: continue
            result.put(JSONObject().put("kind","task-order").put("id",order.wire).put("action","delete")
                .put("parents",JSONArray()).put("baseRevision",order.revision.toString()))
            val prior = decode(order)
            for (id in ids(prior)) {
                val child = byLogical[id] ?: return null
                val local = rows[child.localId] ?: return null
                val parent = when {
                    local.parentId==root.id && local.listId==root.listId -> head.logicalId
                    local.parentId==copyId && local.listId==dest && copy!=null -> copyId
                    else -> return null
                }
                val pending = authoredEdit(child.localId)
                val version = if (pending == null) TaskDocument.parse(JSONObject(child.document))
                    else logicalDoc(pending,id) ?: return null
                val linked = version.copy(task=version.task.copy(parentId=parent,listId=local.listId))
                result.put(crypto.taskMember(scope,linked,op,child.revision,master,identity))
                sequence(linked).add(id)
                if (stamps[linked.groupId]==null) stamps[linked.groupId]=stamp(prior)
            }
        }
        for ((key,sequence) in sequences) {
            val item = samples.getValue(key)
            result.put(orderMember(orders[key],item.listId,item.completedAt!=null,sequence,stamps[key],op,item.parentId))
        }
        return result
    }

    private suspend fun freeze():JSONObject? {
        var packet:JSONObject?=null
        verified {
            TaskStore.replicaTransaction(context) { local ->
                val progress=requireNotNull(state())
                require(progress.packet==null)
                val heads=replicaHeads(slot)
                val tasks=heads.filter { it.kind=="task" }.associateBy {it.localId}
                val orders=heads.filter {it.kind=="task-order"}.associateBy {it.logicalId}
                val op=UUID.randomUUID().toString();val members=JSONArray()
                val rows=local.tasks.associateBy { it.id }.toMutableMap()
                var restored=false
                var creation:JSONObject?=null
                val knownLogical=tasks.values.mapTo(mutableSetOf()) { it.logicalId }
                val listHeads = heads.filter { it.kind=="task-list" }.associateBy { it.logicalId }
                val lists = local.lists.associateBy { it.id }
                val removals = listDeletions(slot)
                for (head in tasks.values) {
                    val root = rows[head.localId] ?: continue
                    if (root.parentId!=null || root.seriesId!=null) continue
                    val old = TaskDocument.parse(JSONObject(head.document))
                    val dest = old.task.listId
                    if (dest==root.listId || removals.any { it.listId==dest } ||
                        listOf(false,true).none { orderId(dest,head.logicalId,it) in orders }) continue
                    if (!parentMoveReady) return@replicaTransaction local
                    val group = returningParent(root,head,old,rows,tasks,orders,op) ?: return@replicaTransaction local
                    if (root.listId !in listHeads) addListMember(lists.getValue(root.listId),null,group,op)
                    if (!fits(group.length()) || !fitsBytes(group)) return@replicaTransaction local
                    packet = stateBody().put("taskSchemaVersion",if (group.length()>128) 9 else 7).put("operationId",op).put("members",group)
                    replicaState(progress.copy(packet=packet.toString()))
                    return@replicaTransaction local
                }
                if (listDeletionReady) {
                    for (removal in removals) {
                        if (removal.utcMicros > System.currentTimeMillis()*1000L-5_000_000L) continue
                        val hasFamily = heads.any { head ->
                            head.kind == "task-order" && JSONObject(head.document).let {
                                it.getString("listId") == removal.listId && !it.isNull("parentId")
                            }
                        }
                        if (hasFamily && !familiesReady) continue
                        val group = removalMembers(removal,heads,op,local.lists) ?: continue
                        val seriesMove = (0 until group.length()).any { index ->
                            val member = group.getJSONObject(index)
                            val refs = member.getJSONArray("parents")
                            member.getString("kind")=="task-series" ||
                                (0 until refs.length()).any { refs.getJSONObject(it).getString("kind")=="task-series" }
                        }
                        packet = stateBody().put("taskSchemaVersion",if (group.length()>128) 9 else if (seriesMove) 8 else if (removal.destination!=null) 6 else if (hasFamily) 5 else 4).put("operationId",op).put("members",group)
                        replicaState(progress.copy(packet=packet.toString()))
                        return@replicaTransaction local
                    }
                }
                // A removed list and its old members must travel atomically.
                // Do not send a cascade as individual edits to v3 readers.
                // A locally moved task can have no head yet. Do not publish it
                // independently before Undo expires or a reader is upgraded.
                val heldDestinations = removals.mapNotNullTo(hashSetOf()) { it.destination }
                fun publishable(id: String) = id in lists && id !in heldDestinations && writable(id)
                var custom = false
                var splitOccurrence = false
                fun useList(id: String) {
                    custom = custom || id != "tasks"
                    if (listHeads[id] == null) addListMember(lists.getValue(id), null, members, op)
                }
                for (list in local.lists) {
                    if (!publishable(list.id)) continue
                    val head = listHeads[list.id] ?: continue
                    val cloud = JSONObject(head.document).taskList()
                    val winner = list.mergeName(cloud)
                    if (winner != list) return@replicaTransaction local.copy(
                        lists = local.lists.map { if (it.id == list.id) winner else it })
                    if (winner != cloud.copy(position = winner.position)) {
                        custom = list.id != "tasks"
                        addListMember(winner, head, members, op)
                        break
                    }
                }
                val publishedSeries=heads.filter { it.kind=="task-series" }.mapTo(hashSetOf()) { it.logicalId }
                val roots=lineages().associate { it.seriesId to it.rootId }
                val histories=mutableMapOf<String,List<TaskScheduleEdit>>()
                val definitions=local.series.associateBy { it.id }
                val ordered=orderIntents().flatMap { taskJson.decodeFromString<List<String>>(it.members) }.toSet()
                for (definition in local.series) {
                    if (members.length() > 0) break
                    val root=roots[definition.id] ?: definition.id
                    val history=histories.getOrPut(root) { scheduleHistory(root) }
                    // Undated historical changes and a switch to a standalone task need their own wire representation.
                    if(history.any { it.effectiveDay==null || it.replacementId==null && it.replacement!=null || !TaskStore.canPublishStop(it.mutation) }) continue
                    val stop=history.firstOrNull { it.replacement==null && it.replacementId==null &&
                        it.mutation !in publishedSeries && it.fromSeries in publishedSeries }
                    if(stop!=null) {
                        val source=definitions.getValue(stop.fromSeries)
                        val list=taskJson.decodeFromString<TaskItem>(source.template).listId
                        if(publishable(list)) {
                            useList(list)
                            members.put(crypto.taskCollectionMember(scope,"task-series",stop.stopDocument(list),op,0,master,identity))
                            break
                        }
                    }
                    if(definition.id in publishedSeries) continue
                    val change=history.singleOrNull { it.replacementId==definition.id }
                    if(change!=null && change.fromSeries !in publishedSeries || change==null && definition.id!=root) continue
                    if(definition.stopped && history.isEmpty()) {
                        val template=taskJson.decodeFromString<TaskItem>(definition.template)
                        val rule=taskJson.decodeFromString<TaskRepeat>(definition.rule)
                        val next=occurrenceDay(java.time.LocalDate.ofEpochDay(requireNotNull(template.day)),rule,definition.nextIndex)
                        if(next!=null || local.tasks.none { it.seriesId==definition.id }) continue
                    }
                    val saved=change?.replacement?.let { taskJson.decodeFromString<TaskSeries>(it) } ?: definition
                    val doc=TaskSeriesDocument(root,saved.inList(taskJson.decodeFromString<TaskItem>(definition.template).listId),change)
                    if(!publishable(doc.template.listId)) continue
                    useList(doc.template.listId)
                    members.put(crypto.taskCollectionMember(scope,"task-series",doc.json(),op,0,master,identity))
                    break
                }
                val deleted=heads.filter { it.kind=="task-deletion" }
                if(deletionReady && members.length()==0) for(pending in pendingDeletes(System.currentTimeMillis()*1000L-5_000_000L)) {
                    val head=tasks[pending.taskId] ?: continue
                    val prior=TaskDocument.parse(JSONObject(head.document))
                    if(!basic(prior.task) || prior.task.seriesId!=null || rows.containsKey(pending.taskId)) continue
                    // The local cascade removed the children already. Their
                    // shared orders still reference this parent until the
                    // complete family can be retired in one transaction.
                    if (orders.containsKey(orderId(prior.task.listId,head.logicalId,false)) ||
                        orders.containsKey(orderId(prior.task.listId,head.logicalId,true))) continue
                    val completed=prior.task.completedAt!=null
                    val list=prior.task.listId
                    if(!publishable(list)) continue
                    custom = list!="tasks"
                    val order=orders.getValue(orderId(list,null,completed));val doc=JSONObject(order.document)
                    members.put(orderMember(order,list,completed,ids(doc).filter {it!=head.logicalId},stamp(doc),op))
                    members.put(crypto.taskDeletion(scope,head.logicalId,UUID.randomUUID().toString(),NoteEdit(pending.utcMicros,pending.mutation),op,head.revision,master,identity))
                    break
                }
                val familyRoots = local.tasks.mapNotNullTo(hashSetOf()) { it.parentId }
                val replacements = deleted.mapNotNull { head ->
                    val marker = JSONObject(head.document)
                    if (marker.has("claimedLocal")) head.localId to marker.getString("replacementId") else null
                }.toMap()
                var familyPacket = false
                if (members.length() == 0 && familiesReady) for (rootId in familyRoots) {
                    val root = rows.getValue(rootId)
                    if (!publishable(root.listId)) continue
                    val family = local.tasks.filter { it.id == rootId || it.parentId == rootId }
                    val group = familyMembers(family,tasks,orders,op,knownLogical + deleted.map { it.logicalId },replacements) ?: continue
                    if (!fits(group.length() + (if (root.listId in listHeads) 0 else 1))) continue
                    useList(root.listId)
                    for (n in 0 until group.length()) members.put(group.getJSONObject(n))
                    familyPacket = true
                    break
                }
                // Publishing older siblings first lets a subsequent new task keep its local slot.
                for (item in local.tasks.sortedByDescending { it.position }) {
                    if(members.length()>0) break
                    if(item.seriesId!=null && item.seriesId !in publishedSeries) continue
                    if (!publishable(item.listId) || !basic(item) || item.id in familyRoots || !item.hasPortableIds()) continue
                    val id=item.id
                    val pending=authoredEdit(id)
                    val head=tasks[id]
                    if (pending?.deleted==true || (head!=null && pending==null)) continue
                    // Calendar expansion is deterministic. A genuine pending user edit, including
                    // a change back to the default title, must still travel with its authored time.
                    if (item.seriesId!=null && head==null && pending==null && item.id !in ordered &&
                        item.matchesGeneratedOccurrence(definitions.getValue(item.seriesId))) continue
                    val claim=deleted.firstOrNull { it.localId==id && JSONObject(it.document).has("claimedLocal") }
                    val logical=head?.logicalId ?: claim?.let { JSONObject(it.document).getString("replacementId") } ?:
                        if (id in knownLogical || deleted.any {it.wire==crypto.taskIdentity(identity,"task",id)}) UUID.randomUUID().toString() else id
                    val candidate=when {
                        pending?.document!=null -> requireNotNull(logicalDoc(pending,logical))
                        // An old snapshot has a display date, but system actions could change
                        // its fields without advancing that date. Never promote it to an edit time.
                        pending==null && head==null && item.updatedAt>=0 -> TaskDocument(item.copy(id=logical),
                            TaskVersion(UUID.randomUUID().toString(),null,item.updatedAt))
                        else -> continue
                    }
                    if (!basic(candidate.task)) continue
                    val previous=head?.let { TaskDocument.parse(JSONObject(it.document)) }
                    if(previous!=null && !publishable(previous.task.listId)) continue
                    if (previous!=null && (previous.latest(candidate).edit!=candidate.edit || previous.edit==candidate.edit)) {
                        if(previous.edit!=candidate.edit) {
                            rows[id]=localized(previous,id,item,item.position)
                            applyOrder(heads,rows)
                            restored=true
                        }
                        acknowledgeEdit(id,requireNotNull(pending).mutation)
                        continue
                    }
                    if (item.seriesId != null) {
                        val schedule = heads.single { it.kind=="task-series" && it.logicalId==item.seriesId }
                        if (JSONObject(schedule.document).getString("listId")!=item.listId) {
                            if (!seriesMoveReady) continue
                            splitOccurrence=true
                        }
                    }
                    useList(candidate.task.listId)
                    if (previous?.groupId!=candidate.groupId) for (changed in listOfNotNull(previous,candidate)) {
                        val groupId=changed.groupId
                        val list=changed.task.listId
                        val done=changed.task.completedAt!=null
                        custom = custom || list!="tasks"
                        val groupHead=orders[groupId]
                        val prior=decode(groupHead)
                        val sequence=ids(prior).toMutableList()
                        sequence.remove(logical)
                        if (groupId==candidate.groupId) {
                            val current=rows.values.filter { basic(it) && it.listId==list && (it.completedAt!=null)==done }.sortedBy { it.position }
                            val at=current.indexOfFirst { it.id==id }
                            check(at>=0)
                            val preceding=current.take(at).mapNotNull {tasks[it.id]?.logicalId}.lastOrNull {it in sequence}
                            val following=current.drop(at+1).mapNotNull {tasks[it.id]?.logicalId}.firstOrNull {it in sequence}
                            sequence.add(if(preceding!=null) sequence.indexOf(preceding)+1 else if(following!=null) sequence.indexOf(following) else 0,logical)
                        }
                        members.put(orderMember(groupHead,list,done,sequence,stamp(prior),op))
                    }
                    members.put(crypto.taskMember(scope,candidate,op,head?.revision ?: 0,master,identity))
                    if (head==null) creation=JSONObject().put("localId",id).put("logicalId",logical)
                    break
                }
                if (members.length()==0) local.lists.firstOrNull {
                    publishable(it.id) && it.id !in listHeads &&
                        local.tasks.none { task -> task.listId == it.id && task.parentId != null } &&
                        (it.id!="tasks" || it.renameMicros!=null || it.name!="Tasks")
                }?.let { useList(it.id) }
                if(members.length()==0) for(drag in orderIntents()) {
                    if(!publishable(drag.listId) || drag.parentKey.isNotEmpty()) continue
                    val head=orders[orderId(drag.listId,null,drag.completed)] ?: continue;val doc=JSONObject(head.document)
                    val edit=NoteEdit(drag.utcMicros,drag.mutation)
                    val previous=stamp(doc)
                    if(!newer(edit,previous)) continue
                    val cloud=ids(doc)
                    val order=taskJson.decodeFromString<List<String>>(drag.members).mapNotNull {tasks[it]?.logicalId}.filter {it in cloud}
                    if(order.size<2) continue
                    val selected=order.toSet();val iter=order.iterator()
                    val projected=cloud.map {if(it in selected) iter.next() else it}
                    custom = drag.listId!="tasks"
                    members.put(orderMember(head,drag.listId,drag.completed,projected,edit,op));break
                }
                if(members.length()>0) {
                    packet=stateBody().put("operationId",op).put("members",members)
                    if((0 until members.length()).any {members.getJSONObject(it).has("deletion")}) requireNotNull(packet).put("taskSchemaVersion",2)
                    if(custom) requireNotNull(packet).put("taskSchemaVersion",3)
                    if(familyPacket) requireNotNull(packet).put("taskSchemaVersion",5)
                    if(splitOccurrence) requireNotNull(packet).put("taskSchemaVersion",8)
                    if(members.length()>128) {
                        if (!fitsBytes(members)) { packet=null;return@replicaTransaction local }
                        requireNotNull(packet).put("taskSchemaVersion",9)
                    }
                    creation?.let { requireNotNull(packet).put("localCreation",it) }
                    replicaState(progress.copy(packet=packet.toString()))
                }
                if(restored) local.copy(tasks=rows.values.toList()) else local
            }
        }
        return packet
    }

    private fun fits(count: Int) = count<=128 || (batchReady && count<=512)
    private fun fitsBytes(group: JSONArray) =
        group.length()<=128 || group.toString().toByteArray().size<=1280*1024

    // A frozen operation is the source of every part, even after a restart.
    // Its first part is also a resume request if the last reply was lost.
    private fun sendPacket(body: JSONObject): JSONObject {
        val members=body.getJSONArray("members")
        if (members.length()<=128) return send("operations",body)
        val raw=members.toString().toByteArray()
        require(members.length()<=512 && raw.size<=1280*1024)
        val count=(members.length()+127)/128
        val parts=List(count) { i ->
            val start=i*raw.size/count
            val end=(i+1)*raw.size/count
            android.util.Base64.encodeToString(raw,start,end-start,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        }
        val hashes=JSONArray(parts.map { part ->
            java.security.MessageDigest.getInstance("SHA-256").digest(part.toByteArray()).joinToString("") { "%02x".format(it) }
        })
        val op=body.getString("operationId")
        var index=0
        while (true) {
            val batch=JSONObject().put("count",members.length()).put("hashes",hashes)
                .put("index",index).put("bytes",parts[index])
            val response=send("operations",stateBody().put("taskSchemaVersion",9)
                .put("operationId",op).put("batch",batch))
            require(response.getString("operationId")==op)
            if (response.has("members")) return response
            val next=response.get("nextPart") as Int
            require(next>index && next<count)
            index=next
        }
    }

    // A prior installation may already have discarded the deleted child order.
    // Recover only opaque identities from this rejected packet, never task content.
    private fun recoverOrderBases(body:JSONObject):Boolean {
        if (!readsOrderReturns) return false
        val ids=mutableSetOf<String>()
        val members=body.getJSONArray("members")
        for (i in 0 until members.length()) {
            val m=members.getJSONObject(i)
            if (m.getString("kind")!="task-order" || m.getString("action")!="put" ||
                m.getString("baseRevision")!="0") continue
            val parents=m.getJSONArray("parents")
            if ((0 until parents.length()).any { parents.getJSONObject(it).getString("kind")=="task" })
                ids.add(m.getString("id"))
        }
        if (ids.isEmpty() || ids.size>128) return false
        val query=JSONArray(ids.map { JSONObject().put("kind","task-order").put("id",it) })
        val page=send("state",stateBody().put("taskSchemaVersion",10).put("identities",query))
        require(page.getString("generation")==scope.generation)
        val rows=page.getJSONArray("entities")
        require(rows.length()==ids.size)
        val bases=mutableMapOf<String,Long>()
        for (i in 0 until rows.length()) {
            val row=rows.getJSONObject(i)
            val wire=row.getString("id")
            require(row.getString("kind")=="task-order" && ids.remove(wire))
            if (row.optString("action")!="delete") continue
            val revision=row.getString("revision").toLong()
            require(revision>=2 && !row.has("envelope") && !row.has("deletion") &&
                row.getJSONArray("parents").length()==0)
            bases[wire]=revision
        }
        retiredOrderBases.putAll(bases)
        return bases.isNotEmpty()
    }

    suspend fun run() {
        retiredOrderBases.clear()
        var packet=state()?.packet?.let(::JSONObject)
        if(packet==null) pull()
        var raced=false
        while(true) {
            val body=packet ?: freeze() ?: return
            try {
                // Local identity correlation belongs only in Room. Sign and send the wire request.
                val wireBody=JSONObject(body.toString()).apply { remove("localCreation") }
                val receipt=sendPacket(wireBody)
                check(receipt.getString("operationId")==body.getString("operationId"))
                val members=body.getJSONArray("members");val accepted=receipt.getJSONArray("members")
                require(members.length()==accepted.length())
                for(i in 0 until members.length()) {
                    val m=members.getJSONObject(i);val ack=accepted.getJSONObject(i)
                    require(m.getString("id")==ack.getString("id") && m.getString("kind")==ack.getString("kind") &&
                        ack.getString("revision").toLong()==m.getString("baseRevision").toLong()+1)
                }
            } catch(e:BillingResponse) {
                val conflict = e.reason=="stale_revision" || (body.optInt("taskSchemaVersion")>=4 &&
                    e.reason in setOf("last_task_list","invalid_task_relationship"))
                if (e.status!=409 || (!conflict && e.reason !in setOf("task_list_delete_waiting_for_devices","task_order_return_waiting_for_devices",
                        "task_delete_waiting_for_devices","task_lists_waiting_for_devices","task_family_waiting_for_devices",
                        "task_list_move_waiting_for_devices","task_parent_move_waiting_for_devices","task_series_move_waiting_for_devices","task_batch_waiting_for_devices"))) throw e
                verified {TaskStore.replicaTransaction(context) { local ->
                    val current=requireNotNull(state());check(current.packet==body.toString())
                    replicaState(current.copy(packet=null));local
                }}
                if(!conflict) return
                val advanced=pull()
                if(raced || (!advanced && (e.reason!="stale_revision" || !recoverOrderBases(body)))) return
                raced=true;packet=null;continue
            }
            check(pull(body) && state()?.packet==null)
            packet=null
        }
    }
}

package com.jeerovan.comfer

import android.content.Context
import com.jeerovan.comfer.notes.NoteEdit
import com.jeerovan.comfer.tasks.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Synchronizes authored, standalone tasks in the default list. A historical seed retains its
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
    private fun stateBody()=JSONObject().put("version",1).put("generation",scope.generation).put("taskSchemaVersion",1)
    private fun send(route:String,body:JSONObject)=request("sync/$route",body).also { require(it.get("version")==1) }
    private suspend fun state():TaskReplicaState? {
        val rows=db.dao().replicaState()
        require(rows.all { it.scope==slot }) { "Tasks belong to a different workspace" }
        return rows.singleOrNull()
    }
    private fun group(done:Boolean)=orderId("tasks",null,done)
    private fun basic(item:TaskItem)=item.listId=="tasks" && item.parentId==null
    private fun stamp(doc:JSONObject?):NoteEdit?=doc?.optJSONObject("edit")?.let { NoteEdit(it.getLong("utcMicros"),it.getString("id")) }
    private fun newer(a:NoteEdit,b:NoteEdit?)=b==null || compareValuesBy(a,b,{it.utcMicros},{it.id})>0
    private fun ids(doc:JSONObject?):List<String> = doc?.getJSONArray("members")?.let { array->List(array.length()) {array.get(it) as String} }.orEmpty()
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
            require(kind=="task" && revision>1 && !m.has("envelope") && !m.has("objects") && m.getJSONArray("parents").length()==0)
            val wire=m.getString("id")
            crypto.decode(wire,32)
            val marker=if(m.has("deletion")) crypto.openTaskDeletion(scope,m,op,revision-1,master,identity) else JSONObject()
            return Incoming("task-deletion",wire,marker.optString("id",wire),revision,marker,null)
        }
        require(m.get("action")=="put" && !m.has("deletion"))
        val task=if(kind=="task") crypto.openTaskMember(scope,m,op,revision-1,master,identity) else null
        val doc=task?.document() ?: crypto.openTaskCollection(scope,m,op,revision-1,master,identity)
        val id=task?.task?.id ?: doc.getString("id")
        require(when(kind) {
            "task" -> basic(requireNotNull(task).task)
            "task-order" -> id==group(false) || id==group(true)
            "task-series" -> doc.get("listId")=="tasks"
            "task-list" -> id=="tasks"
            else -> false
        }) { "This task family needs a newer adapter" }
        return Incoming(kind,m.getString("id"),id,revision,doc,task)
    }

    private suspend fun apply(incoming:List<Incoming>,previous:String?,next:String?,operation:String?,snapshot:Boolean) {
        require(incoming.distinctBy { it.kind to it.wire }.size==incoming.size)
        verified {
            val removals=mutableSetOf<String>()
            TaskStore.replicaTransaction(context,removals) { local ->
                val saved=state()
                require(saved?.cursor==previous && (saved==null)==snapshot)
                val heads=replicaHeads(slot).associateBy { it.kind to it.wire }.toMutableMap()
                val rows=local.tasks.associateBy { it.id }.toMutableMap()
                val frozen=saved?.packet?.let(::JSONObject)
                val ours=operation!=null && frozen?.getString("operationId")==operation
                val series=local.series.associateBy { it.id }.toMutableMap()
                val roots=local.seriesRoots.toMutableMap()
                val affected=mutableSetOf<String>()
                for (entry in incoming.sortedBy { if(it.kind=="task-series") 0 else 1 }) {
                    val key=entry.kind to entry.wire
                    if(entry.kind=="task" || entry.kind=="task-deletion") require(heads["task-deletion" to entry.wire]==null)
                    if(entry.kind=="task-deletion") {
                        val old=heads.remove("task" to entry.wire)
                        require(snapshot || (old!=null && entry.revision==old.revision+1))
                        val localId=old?.localId ?: entry.id
                        if(old!=null) {
                            val prior=TaskDocument.parse(JSONObject(old.document))
                            require(basic(prior.task) && prior.task.seriesId==null && rows.values.none {it.parentId==localId})
                            require(!entry.doc.has("id") || entry.id==old.logicalId)
                            val pending=authoredEdit(localId)
                            val deletion=stamp(entry.doc)
                            if(pending!=null && !pending.deleted) require(deletion!=null && pending.document!=null)
                            if(pending!=null && !pending.deleted && newer(NoteEdit(pending.utcMicros,pending.mutation),deletion)) {
                                entry.doc.put("claimedLocal",localId)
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
                    require(snapshot || entry.revision==(head?.revision ?: 0L)+1)
                    val creation=if(ours && head==null && entry.kind=="task") frozen?.optJSONObject("localCreation") else null
                    val creating=creation!=null && creation.getString("logicalId")==entry.id
                    var localId=head?.localId ?: if(creating) requireNotNull(creation).getString("localId") else entry.id
                    val recovery=heads.values.firstOrNull { it.kind=="task-deletion" && JSONObject(it.document).let { marker->
                        marker.has("claimedLocal") && marker.optString("replacementId")==entry.id } }
                    if(head==null && recovery!=null) localId=recovery.localId
                    val remote=entry.task
                    if(entry.kind=="task-series" && entry.doc.opt("action")=="stop") {
                        require(head==null)
                        val stop=parseScheduleStop(entry.doc)
                        val prior=scheduleHistory(stop.rootId).singleOrNull { it.mutation==stop.mutation }
                        if(prior==null) saveScheduleEdit(stop) else require(prior==stop)
                        affected.add(stop.rootId)
                    } else if(entry.kind=="task-series") {
                        val definition=TaskSeriesDocument.parse(entry.doc)
                        val id=definition.series.id
                        require(head==null) { "Series definitions are immutable" }
                        val original=series[id]
                        if(original!=null && !ours) {
                            // A local UUID collision cannot claim someone else's schedule.
                            require(roots[id]==definition.root && heads.values.any { it.kind=="task-series" && it.logicalId==id })
                        }
                        series.putIfAbsent(id,definition.series)
                        roots[id]=definition.root
                        saveLineage(TaskSeriesLineage(id,definition.root))
                        definition.change?.let { change ->
                            val previousEdit=scheduleHistory(definition.root).singleOrNull { it.mutation==change.mutation }
                            if(previousEdit==null) saveScheduleEdit(change)
                            else {
                                val savedDefinition=taskJson.decodeFromString<TaskSeries>(requireNotNull(previousEdit.replacement))
                                require(taskJson.parseToJsonElement(TaskSeriesDocument(definition.root,savedDefinition,previousEdit).json().toString())==
                                    taskJson.parseToJsonElement(entry.doc.toString()))
                            }
                        }
                        affected.add(definition.root)
                    }
                    if(remote!=null) {
                        val seriesId=remote.task.seriesId
                        if(seriesId!=null) {
                            require(seriesId in series)
                            affected.add(roots[seriesId] ?: seriesId)
                        }
                        val sharedOccurrence=seriesId!=null && rows[localId]?.seriesId==seriesId
                        // Preserve independently created local data under its own ID.
                        if(head==null && rows.containsKey(localId) && !ours && !sharedOccurrence && recovery==null) localId=UUID.randomUUID().toString()
                        val before=rows[localId]
                        val pending=authoredEdit(localId)
                        if(pending?.deleted==true && head!=null && remote.task.seriesId==null) {
                            // Retain the hidden row while its delete wins. A newer remote edit cancels the local delete.
                            if(remote.edit.compare(TaskVersion(pending.mutation,pending.utcMicros,null))<=0) {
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
                        if(candidate==null || candidate.latest(remote).edit==remote.edit) {
                            val unchanged=candidate?.edit==remote.edit && before!=null
                            if(!unchanged) {
                                rows[localId]=localized(remote,localId,before,before?.position ?: ((rows.values.minOfOrNull { it.position } ?: 1)-1))
                            }
                            if(pending!=null) acknowledgeEdit(localId,pending.mutation)
                        }
                    }
                    val updated=TaskReplicaHead(slot,entry.kind,entry.wire,entry.id,localId,entry.revision,entry.doc.toString())
                    replicaHead(updated);heads[key]=updated
                }
                applyOrder(heads.values,rows)
                replicaState(TaskReplicaState(slot,next,if(ours) null else saved?.packet))
                var projected=local.copy(tasks=rows.values.toList(),series=series.values.toList(),seriesRoots=roots)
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
        for(done in listOf(false,true)) {
            val order=heads.singleOrNull { it.kind=="task-order" && it.logicalId==group(done) } ?: continue
            val doc=JSONObject(order.document)
            val drag=drags.singleOrNull { it.listId=="tasks" && it.parentKey.isEmpty() && it.completed==done }
            val peer=stamp(doc)
            if(drag!=null && newer(NoteEdit(drag.utcMicros,drag.mutation),peer)) continue
            val accepted=ids(doc).mapNotNull { known[it]?.localId }.filter { id->
                rows[id]?.let { basic(it) && (it.completedAt!=null)==done }==true
            }
            val ranks=accepted.map { rows.getValue(it).position }.sorted()
            accepted.forEachIndexed { index,id -> rows[id]=rows.getValue(id).copy(position=ranks[index]) }
            if(drag!=null) acknowledgeOrder(drag.mutation)
        }
    }

    private suspend fun bootstrap() {
        val id=UUID.randomUUID().toString()
        fun body()=stateBody().put("bootstrapId",id)
        fun checkScope(reply:JSONObject) { check(reply.getString("generation")==scope.generation && reply.getString("bootstrapId")==id) }
        val start=send("bootstrap/start",body());checkScope(start)
        var cursor=start.getString("cursor")
        val entries=mutableListOf<Incoming>();val seen=mutableSetOf<String>();var bytes=0L
        while(true) {
            check(seen.add(cursor))
            val page=send("bootstrap/page",body().put("cursor",cursor));checkScope(page)
            bytes+=page.toString().toByteArray().size
            require(bytes<=8L*1024*1024)
            val rows=page.getJSONArray("entries")
            for(i in 0 until rows.length()) {val row=rows.getJSONObject(i);entries+=decrypt(row,row.getString("operationId"))}
            cursor=page.getString("nextCursor");if(page.get("complete")==true) break
        }
        val end=send("bootstrap/complete",body().put("cursor",cursor));checkScope(end)
        apply(entries,null,end.get("cursor").let { if(it==JSONObject.NULL)null else it as String },null,true)
    }

    private suspend fun pull():Boolean {
        if(state()==null) bootstrap()
        var advanced=false
        while(true) {
            val before=requireNotNull(state()).cursor
            val fields=stateBody().put("cursor",before ?: JSONObject.NULL)
            val page=try { send("feed",fields.put("taskSchemaVersion",2)) } catch(e:BillingResponse) {
                if(e.reason!="unsupported_task_schema" || e.status!=426) throw e
                send("feed",fields.put("taskSchemaVersion",1))
            }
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
            val members=group.getJSONArray("members");require(members.length() in 1..128)
            apply(List(members.length()) {decrypt(members.getJSONObject(it),op)},before,next,op,false)
            advanced=true;if(!more)return true
        }
    }

    private fun orderMember(head:TaskReplicaHead?,done:Boolean,sequence:List<String>,edit:NoteEdit?,op:String):JSONObject {
        val doc=JSONObject().put("version",1).put("id",group(done)).put("listId","tasks").put("parentId",JSONObject.NULL)
            .put("completed",done).put("members",JSONArray(sequence)).put("edit",edit?.let {
                JSONObject().put("id",it.id).put("utcMicros",it.utcMicros)
            } ?: JSONObject.NULL)
        return crypto.taskCollectionMember(scope,"task-order",doc,op,head?.revision ?: 0,master,identity)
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
                val publishedSeries=heads.filter { it.kind=="task-series" }.mapTo(hashSetOf()) { it.logicalId }
                val roots=lineages().associate { it.seriesId to it.rootId }
                val histories=mutableMapOf<String,List<TaskScheduleEdit>>()
                val definitions=local.series.associateBy { it.id }
                val ordered=orderIntents().flatMap { taskJson.decodeFromString<List<String>>(it.members) }.toSet()
                for (definition in local.series) {
                    val root=roots[definition.id] ?: definition.id
                    val history=histories.getOrPut(root) { scheduleHistory(root) }
                    // Undated historical changes and a switch to a standalone task need their own wire representation.
                    if(history.any { it.effectiveDay==null || it.replacementId==null && it.replacement!=null || !TaskStore.canPublishStop(it.mutation) }) continue
                    val stop=history.firstOrNull { it.replacement==null && it.replacementId==null &&
                        it.mutation !in publishedSeries && it.fromSeries in publishedSeries }
                    if(stop!=null) {
                        val source=definitions.getValue(stop.fromSeries)
                        val list=taskJson.decodeFromString<TaskItem>(source.template).listId
                        if(list=="tasks") {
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
                    val doc=TaskSeriesDocument(root,saved,change)
                    if(doc.template.listId!="tasks") continue
                    if(heads.none { it.kind=="task-list" && it.logicalId=="tasks" })
                        members.put(crypto.taskCollectionMember(scope,"task-list",JSONObject().put("version",1).put("id","tasks").put("name","Tasks"),op,0,master,identity))
                    members.put(crypto.taskCollectionMember(scope,"task-series",doc.json(),op,0,master,identity))
                    break
                }
                val deleted=heads.filter { it.kind=="task-deletion" }
                if(deletionReady && members.length()==0) for(pending in pendingDeletes(System.currentTimeMillis()*1000L-5_000_000L)) {
                    val head=tasks[pending.taskId] ?: continue
                    val prior=TaskDocument.parse(JSONObject(head.document))
                    if(!basic(prior.task) || prior.task.seriesId!=null || rows.containsKey(pending.taskId)) continue
                    val completed=prior.task.completedAt!=null
                    val order=orders.getValue(group(completed));val doc=JSONObject(order.document)
                    members.put(orderMember(order,completed,ids(doc).filter {it!=head.logicalId},stamp(doc),op))
                    members.put(crypto.taskDeletion(scope,head.logicalId,UUID.randomUUID().toString(),NoteEdit(pending.utcMicros,pending.mutation),op,head.revision,master,identity))
                    break
                }
                // Publishing older siblings first lets a subsequent new task keep its local slot.
                for (item in local.tasks.sortedByDescending { it.position }) {
                    if(members.length()>0) break
                    if(item.seriesId!=null && item.seriesId !in publishedSeries) continue
                    if (!basic(item) || !item.hasPortableIds()) continue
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
                    if (previous!=null && (previous.latest(candidate).edit!=candidate.edit || previous.edit==candidate.edit)) {
                        if(previous.edit!=candidate.edit) {
                            rows[id]=localized(previous,id,item,item.position)
                            applyOrder(heads,rows)
                            restored=true
                        }
                        acknowledgeEdit(id,requireNotNull(pending).mutation)
                        continue
                    }
                    if (heads.none { it.kind=="task-list" && it.logicalId=="tasks" }) {
                        val list=JSONObject().put("version",1).put("id","tasks").put("name","Tasks")
                        members.put(crypto.taskCollectionMember(scope,"task-list",list,op,0,master,identity))
                    }
                    if (previous?.groupId!=candidate.groupId) for (done in listOf(false,true)) {
                        val groupId=group(done)
                        if (groupId!=previous?.groupId && groupId!=candidate.groupId) continue
                        val groupHead=orders[groupId]
                        val prior=decode(groupHead)
                        val sequence=ids(prior).toMutableList()
                        sequence.remove(logical)
                        if (groupId==candidate.groupId) {
                            val current=rows.values.filter { basic(it) && (it.completedAt!=null)==done }.sortedBy { it.position }
                            val at=current.indexOfFirst { it.id==id }
                            check(at>=0)
                            val preceding=current.take(at).mapNotNull {tasks[it.id]?.logicalId}.lastOrNull {it in sequence}
                            val following=current.drop(at+1).mapNotNull {tasks[it.id]?.logicalId}.firstOrNull {it in sequence}
                            sequence.add(if(preceding!=null) sequence.indexOf(preceding)+1 else if(following!=null) sequence.indexOf(following) else 0,logical)
                        }
                        members.put(orderMember(groupHead,done,sequence,stamp(prior),op))
                    }
                    members.put(crypto.taskMember(scope,candidate,op,head?.revision ?: 0,master,identity))
                    if (head==null) creation=JSONObject().put("localId",id).put("logicalId",logical)
                    break
                }
                if(members.length()==0) for(drag in orderIntents()) {
                    if(drag.listId!="tasks" || drag.parentKey.isNotEmpty()) continue
                    val head=orders[group(drag.completed)] ?: continue;val doc=JSONObject(head.document)
                    val edit=NoteEdit(drag.utcMicros,drag.mutation)
                    val previous=stamp(doc)
                    if(!newer(edit,previous)) continue
                    val cloud=ids(doc)
                    val order=taskJson.decodeFromString<List<String>>(drag.members).mapNotNull {tasks[it]?.logicalId}.filter {it in cloud}
                    if(order.size<2) continue
                    val selected=order.toSet();val iter=order.iterator()
                    val projected=cloud.map {if(it in selected) iter.next() else it}
                    members.put(orderMember(head,drag.completed,projected,edit,op));break
                }
                if(members.length()>0) {
                    packet=stateBody().put("operationId",op).put("members",members)
                    if((0 until members.length()).any {members.getJSONObject(it).has("deletion")}) requireNotNull(packet).put("taskSchemaVersion",2)
                    creation?.let { requireNotNull(packet).put("localCreation",it) }
                    replicaState(progress.copy(packet=packet.toString()))
                }
                if(restored) local.copy(tasks=rows.values.toList()) else local
            }
        }
        return packet
    }

    suspend fun run() {
        var packet=state()?.packet?.let(::JSONObject)
        if(packet==null) pull()
        var raced=false
        while(true) {
            val body=packet ?: freeze() ?: return
            try {
                // Local identity correlation belongs only in Room. Sign and send the wire request.
                val wireBody=JSONObject(body.toString()).apply { remove("localCreation") }
                val receipt=send("operations",wireBody)
                check(receipt.getString("operationId")==body.getString("operationId"))
                val members=body.getJSONArray("members");val accepted=receipt.getJSONArray("members")
                require(members.length()==accepted.length())
                for(i in 0 until members.length()) {
                    val m=members.getJSONObject(i);val ack=accepted.getJSONObject(i)
                    require(m.getString("id")==ack.getString("id") && m.getString("kind")==ack.getString("kind") &&
                        ack.getString("revision").toLong()==m.getString("baseRevision").toLong()+1)
                }
            } catch(e:BillingResponse) {
                if(e.status!=409 || e.reason !in setOf("stale_revision","task_delete_waiting_for_devices")) throw e
                verified {TaskStore.replicaTransaction(context) { local ->
                    val current=requireNotNull(state());check(current.packet==body.toString())
                    replicaState(current.copy(packet=null));local
                }}
                if(e.reason=="task_delete_waiting_for_devices") return
                if(!pull() || raced) return
                raced=true;packet=null;continue
            }
            check(pull() && state()?.packet==null)
            packet=null
        }
    }
}

package com.jeerovan.comfer.notes

import kotlinx.serialization.Serializable
import java.util.UUID

internal class UnsupportedNotesMerge : IllegalStateException()
internal fun canonicalNoteId(id:String): Boolean = runCatching {
    val parsed=UUID.fromString(id)
    parsed.version()==4 && parsed.variant()==2 && parsed.toString()==id
}.getOrDefault(false)

internal data class MergeNoteHead(val note:Note, val edit:NoteEdit, val revision:Long)
@Serializable internal data class NotesMergeSource(val notes:List<Note>, val drafts:List<NoteDraft>,
    val stamps:Map<String,NoteEdit>, val draftStamps:Map<String,NoteEdit>,
    val linked:Map<String,Long>,val generation:Long,val keyGeneration:String,val manualOrder:Boolean=false,
    val pendingOrders: Map<String,NoteGroupOrder> = emptyMap(),
    val heldPhotos: Map<String,String> = emptyMap(), val heldDrafts: Map<String,String> = emptyMap())

@Serializable internal data class NoteGroupOrder(val members:List<String>,val edit:NoteEdit? = null)
internal fun NoteEdit.isLaterThan(other:NoteEdit?) = other==null ||
    utcMicros>other.utcMicros || (utcMicros==other.utcMicros && id>other.id)

// Choose positions only within a pin group. Unlisted notes keep their slots.
internal fun initialNotePositions(cloud: List<Note>, local: List<Note>, mapped: Map<String,String>,
                                  manual: Boolean, shared: Map<String,List<String>>): Map<String,Long> {
    if (!manual && shared.isEmpty()) return emptyMap()
    val cloudIds = cloud.mapTo(mutableSetOf()) { it.id }
    val baseline = cloud.sortedWith(compareBy<Note> { it.order }.thenBy { it.id }) +
        local.map { it.copy(id=mapped.getValue(it.id)) }.filter { it.id !in cloudIds }
    val positions = mutableMapOf<String,Long>()
    for ((pinned,notes) in baseline.filter { it.deletedAt==null }.groupBy { it.pinned }) {
        val group = if (pinned) "notes:pinned" else "notes:unpinned"
        val desired = shared[group] ?: if (manual) local.filter { it.pinned==pinned && it.deletedAt==null }
            .map { mapped.getValue(it.id) } else continue
        val eligible = notes.mapTo(mutableSetOf()) { it.id }
        val known = desired.filter { it in eligible }
        val movable = known.toSet()
        val replacements = known.iterator()
        val sorted = notes.map { if (it.id in movable) replacements.next() else it.id }
        if (sorted != notes.map { it.id }) sorted.forEachIndexed { index,id -> positions[id]=index.toLong() }
    }
    return positions
}

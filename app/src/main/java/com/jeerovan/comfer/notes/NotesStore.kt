package com.jeerovan.comfer.notes

import androidx.room.withTransaction
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

internal data class PublishedNoteChange(val source: Note, val revision: Long, val remote: Note?, val edit: NoteEdit? = null, val operation:String? = null, val replacement:String? = null)

@kotlinx.serialization.Serializable
internal data class PublishedUpload(val noteId:String, val base:Long, val payloadHash:ByteArray, val body:String, val placement:List<String>?=null,
    val following:FollowingNoteEdit?=null, val collisionCopy:ProtectedNoteCopy?=null)

@kotlinx.serialization.Serializable
internal data class ProtectedNoteCopy(val id:String,val acknowledged:Boolean=false)

@kotlinx.serialization.Serializable
internal data class FollowingNoteEdit(val payloadHash:ByteArray,val body:String,val placement:List<String>?)

internal sealed interface ProtectedNoteDecision {
    data object Receipt:ProtectedNoteDecision
    data object Peer:ProtectedNoteDecision
    data class Local(val body:String):ProtectedNoteDecision
}

/** A live editor may hold keystrokes that its durable draft has not saved yet.
 * Claims are acquired in the same Room transaction used to read that draft. */
internal class NoteEditorClaim {
    fun use(id:String) = synchronized(active) { active[this]=id }
    fun release() = synchronized(active) { active.remove(this); Unit }
    companion object {
        private val active=java.util.WeakHashMap<NoteEditorClaim,String>()
        fun holds(id:String)=synchronized(active) { active.containsValue(id) }
    }
}

/** All mutations verify revisions inside the same Room transaction as their write. */
class NotesStore(val db: NotesDatabase, private val cipher: NotesCipher = KeystoreNotesCipher()) {
    val dao = db.dao()
    private val photos = PhotoRows(dao, cipher)
    internal val labelLedger = LabelLedger(dao,cipher)
    private val json = Json { encodeDefaults = true }
    private var generation: Long? = null
    private fun identity(kind: String, id: String, revision: Long = 0) = "Comfer Notes 1:$kind:$id:$revision"
    private inline fun <reified T> seal(value: T, kind: String, id: String, revision: Long = 0, protected: Boolean = false):ByteArray {
        val bytes=json.encodeToString(value).toByteArray(Charsets.UTF_8)
        if (kind != "note" && kind != "draft") require(bytes.size <= 1_000_000) { "Notes metadata exceeds its storage limit." }
        return cipher.seal(bytes, identity(kind,id,revision),protected)
    }
    private inline fun <reified T> open(payload: ByteArray, kind: String, id: String, revision: Long = 0, protected: Boolean = false): T =
        json.decodeFromString(cipher.open(payload, identity(kind, id, revision), protected).toString(Charsets.UTF_8))
    private fun storedNote(row: NoteRow): Note = open<Note>(row.payload, "note", row.id, row.revision, row.protected).also {
        check(it.id == row.id && it.revision == row.revision && it.notebook == row.notebook && it.deletedAt == row.deletedAt)
    }.let { if (it.content.checklist) it.copy(content = it.content.asText()) else it }
    private fun storedDraft(row: NoteDraftRow): NoteDraft = open<NoteDraft>(row.payload, "draft", row.id, row.revision, row.protected).also {
        check(it.id == row.id && it.revision == row.revision && it.note.id == row.noteId)
    }.let { if (it.note.content.checklist) it.copy(note = it.note.copy(content = it.note.content.asText())) else it }
    private suspend fun decode(row: NoteRow): Note = storedNote(row).let {
        it.copy(content = photos.open(it.content, "note", row.id, row.protected))
    }
    internal suspend fun visibleNote(row: NoteRow): Note? {
        if (row.payload.size == NOTE_READ_BYTES) return note(row.id)
        val stored = storedNote(row)
        if (stored.content.images.none { photos.isReference(it) }) return stored
        // An observed row can be superseded before its photos are loaded.
        // Resolve the current parent and its children in one snapshot.
        return note(row.id)
    }
    private suspend fun decode(row: NoteDraftRow): NoteDraft = storedDraft(row).let {
        it.copy(note = it.note.copy(content = photos.open(it.note.content, "draft", row.id, row.protected)))
    }

    private suspend fun verify() {
        val state = dao.state()
        cipher.selectGeneration(state?.keyGeneration.orEmpty())
        if (state?.moduleLocked == true) NotesSession.requireUnlocked()
        val current = state?.generation ?: 0
        if (generation != null && generation != current) throw NotesConflict()
        generation = current
    }
    suspend fun initialize() = db.withTransaction {
        if (dao.state() == null) {
            dao.putState(NotesStateRow(payload = seal(NotesPreferences(), "settings", "1")))
            putLabel(NoteLabel(Note.INBOX, "Inbox"))
        }
        verify()
    }
    /** Prepare pre-sync labels without dating them at sign-in. Reconcile
     * received assignments only when their local viewing keys are available. */
    internal suspend fun prepareLabels() = db.withTransaction {
        val state=dao.state() ?: return@withTransaction
        cipher.selectGeneration(state.keyGeneration)
        if(state.moduleLocked && !NotesSession.unlocked()) return@withTransaction
        verify()
        val initial=dao.labelAction("initialized")==null
        val refresh=dao.labelAction("project")!=null
        if(!initial && !refresh) return@withTransaction
        val definitions=labels().associateBy { it.id }
        if(initial) definitions.values.forEach { labelLedger.definition(it,initial=true) }
        if(definitions.size>1 || refresh) {
            var offset=0
            while(true) {
                val page=dao.page(offset=offset)
                if(page.isEmpty()) break
                for(row in page) {
                    if(row.protected && !NotesSession.unlocked()) return@withTransaction
                    val note=decode(row)
                    if(initial) labelLedger.change(null,note,initial=true)
                    if(refresh) {
                        val next=labelLedger.project(note,definitions)
                        if(next!=note) rewriteWithoutContentEdit(row,next)
                    }
                }
                offset+=page.size
            }
            if(refresh) for(row in dao.drafts()) {
                if(row.protected && !NotesSession.unlocked()) return@withTransaction
                val draft=decode(row)
                val next=labelLedger.project(draft.note,definitions)
                if(next!=draft.note) writeDraft(draft.copy(note=next),edit(row),row.creationScope)
            }
        }
        labelLedger.put("initialized",org.json.JSONObject())
        dao.forgetLabelAction("project")
    }

    internal suspend fun applyLabels(batch:org.json.JSONArray) {
        for(i in 0 until batch.length()) {
            val value=batch.getJSONObject(i)
            if(!labelLedger.receive(value)) continue
            if(!value.has("item")) {
                val label=value.getString("label")
                if(value.isNull("name")) dao.deleteLabel(label)
                else putLabel(NoteLabel(label,value.getString("name"),value.getBoolean("tag")))
            }
            labelLedger.put("project",org.json.JSONObject())
        }
        prepareLabels()
    }

    /** Re-encrypt old authenticated-key payloads without changing IDs, revisions or content. */
    suspend fun upgradeProtectedContent() = db.withTransaction {
        verify()
        var offset = 0
        while (true) {
            val rows = dao.page(offset = offset)
            if (rows.isEmpty()) break
            rows.filter { cipher.needsSessionUpgrade(it.payload, it.protected) }.forEach { row ->
                rewriteWithoutContentEdit(row, decode(row))
            }
            offset += rows.size
        }
        dao.drafts().filter { cipher.needsSessionUpgrade(it.payload, it.protected) }.forEach { row ->
            writeDraft(decode(row), edit(row), row.creationScope)
        }
    }
    suspend fun preferences(): NotesPreferences {
        val state = dao.state() ?: return NotesPreferences()
        if (state.moduleLocked) NotesSession.requireUnlocked()
        return open<NotesPreferences>(state.payload, "settings", "1").also { check(it.moduleLocked == state.moduleLocked) }.copy(sort="manual")
    }
    suspend fun preferences(value: NotesPreferences) = db.withTransaction {
        verify()
        if (value.moduleLocked) NotesSession.requireUnlocked()
        val previous = preferences()
        val lockChanged = previous.moduleLocked != value.moduleLocked
        if (lockChanged) rekeySyncMetadata(previous.moduleLocked, value.moduleLocked)
        dao.putState(requireNotNull(dao.state()).copy(payload = seal(value.copy(sort="manual"), "settings", "1"), moduleLocked = value.moduleLocked))
        if (lockChanged) rewriteProtectionRows(value.moduleLocked, adoptLegacyLocks = false)
    }
    private suspend fun rekeySyncMetadata(previous: Boolean, protected: Boolean) {
        for (group in listOf("notes:pinned","notes:unpinned")) {
            val row=dao.orderIntent(group) ?: continue
            val order=open<NoteGroupOrder>(row.payload,"note-order-intent",group,protected=previous)
            dao.putOrderIntent(row.copy(payload=seal(order,"note-order-intent",group,protected=protected)))
        }
        for (row in dao.pendingMerges()) {
            val source = open<NotesMergeSource>(requireNotNull(row.safety), "merge-source", row.scope, protected=previous)
            val ids = open<List<String>>(requireNotNull(row.members), "merge-members", row.scope, protected=previous)
            dao.updateMerge(row.copy(safety=seal(source, "merge-source", row.scope, protected=protected),
                members=seal(ids, "merge-members", row.scope, protected=protected)))
        }
    }

    suspend fun labels(): List<NoteLabel> { verify(); return dao.labels().map { open(it.payload, "label", it.id) } }
    private suspend fun putLabel(value: NoteLabel) = dao.putLabel(NoteLabelRow(value.id, seal(value, "label", value.id)))
    suspend fun saveLabel(value: NoteLabel) = db.withTransaction {
        verify(); require(value.name.isNotBlank()) { "Enter a name" }
        val existing = labels().firstOrNull { it.id == value.id }
        require(existing == null || existing.tag == value.tag)
        require(value.id != Note.INBOX || !value.tag)
        val saved=value.copy(name=value.name.trim())
        putLabel(saved)
        labelLedger.definition(saved)
    }
    suspend fun note(id: String): Note? = db.withTransaction { verify(); dao.note(id)?.let { decode(it) } }
    private fun sealEdit(edit: NoteEdit?, kind:String, id:String, revision:Long, protected:Boolean) =
        edit?.let { seal(it,kind,id,revision,protected) }
    private fun edit(row:NoteRow):NoteEdit? = row.authoredEdit?.let { open(it,"note-edit",row.id,row.revision,row.protected) }
    private fun edit(row:NoteDraftRow):NoteEdit? = row.authoredEdit?.let { open(it,"draft-edit",row.id,row.revision,row.protected) }

    /** Reject a stale caller after another edit or restore has replaced this revision. */
    internal suspend fun authoredEdit(note:Note): NoteEdit? = db.withTransaction {
        verify()
        dao.note(note.id)?.takeIf { it.revision == note.revision && decode(it) == note }?.let { edit(it) }
    }

    // Called inside the owning Room transaction. Seal the generated tie-breaker
    // once without changing the note's revision, payload fingerprint or saved time.
    private suspend fun syncEdit(row: NoteRow, note: Note): NoteEdit? {
        edit(row)?.let { return it }
        if (note.updatedAt !in 0..Long.MAX_VALUE / 1000L) return null
        val stamp = NoteEdit.fromSavedTime(note.updatedAt, java.util.UUID.randomUUID().toString())
        dao.put(row.copy(authoredEdit = sealEdit(stamp, "note-edit", row.id, row.revision, row.protected)))
        return stamp
    }

    internal suspend fun publicationEdit(note: Note): NoteEdit? = db.withTransaction {
        verify()
        val row = dao.note(note.id)
        if (row == null && note.revision == 0L) return@withTransaction null
        if (row == null || row.revision != note.revision || decode(row) != note) throw NotesConflict()
        require(note.supportsPlainSync())
        requireNotNull(syncEdit(row, note)) { "Invalid original note save time" }
    }

    internal suspend fun mergeSource(scope: String): NotesMergeSource = db.withTransaction {
        verify()
        if (dao.state()?.moduleLocked == true) throw NotesLocked()
        if (dao.hasMerge()) throw NotesConflict()
        val heads = dao.allSyncHeads()
        if (heads.any { it.scope != scope || it.pendingUpload != null }) throw NotesConflict()
        val notes = mutableListOf<Note>()
        val stamps = mutableMapOf<String,NoteEdit>()
        val draftStamps = mutableMapOf<String,NoteEdit>()
        val linked = heads.filter { it.cloudRevision > 0 }.associateBy { it.noteId }
        val heldPhotos = mutableMapOf<String,String>()
        val heldDrafts = mutableMapOf<String,String>()
        // Keep the encrypted merge checkpoint compact. The sealed fingerprint
        // binds deferred content and independent drafts to this reviewed source.
        var inlineBudget = 512 * 1024
        fun fitsCheckpoint(bytes: Int): Boolean {
            if (bytes > minOf(224 * 1024, inlineBudget)) return false
            inlineBudget -= bytes
            return true
        }
        var offset = 0
        while (true) {
            val rows = dao.page(offset=offset)
            offset += rows.size
            if (rows.isEmpty()) break
            for (row in rows) {
                if (row.protected) throw NotesLocked()
                val note = storedNote(row)
                if (note.updatedAt !in 0..Long.MAX_VALUE/1000L ||
                    !canonicalNoteId(note.id)) throw UnsupportedNotesMerge()
                if (note.content.images.isNotEmpty() || note.content.marks.isNotEmpty() || !fitsCheckpoint(row.payload.size)) {
                    if (note.content.images.isEmpty() && !note.supportsPhotoOrPlainSync()) throw UnsupportedNotesMerge()
                    // The deferred publication path compares, remaps and queues the original row.
                    heldPhotos[row.id] = fingerprint(row.payload)
                    continue
                }
                if (!note.supportsPlainSync()) throw UnsupportedNotesMerge()
                if (linked[row.id]?.let { !it.payloadHash.contentEquals(noteHash(row)) } == true) throw NotesConflict()
                notes += note
                val authored = edit(row)
                if (authored != null) stamps[row.id] = authored
                // A canonical note ID has the same encoded length as the historical mutation ID.
                checkPublishableSize(note, authored ?: NoteEdit.fromSavedTime(note.updatedAt, note.id))
            }
        }
        // A photo can already belong to this scope when it was created after
        // enrollment but before bootstrap. Only plain creations must publish first.
        if (heads.any { it.cloudRevision == 0L && it.noteId !in heldPhotos }) throw NotesConflict()
        val drafts = dao.drafts().mapNotNull { row ->
            if (row.protected) throw NotesLocked()
            if (row.noteId in heldPhotos) {
                heldDrafts[row.id] = fingerprint(row.payload)
                return@mapNotNull null
            }
            edit(row)?.let { draftStamps[row.id] = it }
            val draft = storedDraft(row)
            if (!fitsCheckpoint(row.payload.size)) {
                heldDrafts[row.id] = fingerprint(row.payload)
                draft.copy(note = draft.note.copy(content = NoteContent()))
            } else if (draft.note.content.images.isEmpty()) draft else {
                heldDrafts[row.id] = fingerprint(row.payload)
                val content = draft.note.content.copy(images = draft.note.content.images.map { it.copy(jpeg = "") })
                draft.copy(note = draft.note.copy(content = content))
            }
        }
        NotesMergeSource(notes, drafts, stamps, draftStamps, linked.mapValues { it.value.cloudRevision },
            dao.state()?.generation ?: 0, dao.state()?.keyGeneration.orEmpty(), true,
            listOf("notes:pinned","notes:unpinned").mapNotNull { group -> pendingOrder(group)?.let { group to it } }.toMap(),
            heldPhotos, heldDrafts).also {
            if (json.encodeToString(it).toByteArray(Charsets.UTF_8).size > 1_000_000) throw UnsupportedNotesMerge()
        }
    }

    private fun checkPublishableSize(note: Note, edit: NoteEdit) {
        try { com.jeerovan.comfer.EnrollmentCrypto.encodePlainNote(note, edit).fill(0) }
        catch (_:com.jeerovan.comfer.PlainNoteTooLarge) { throw UnsupportedNotesMerge() }
    }

    private fun fingerprint(payload: ByteArray): String = android.util.Base64.encodeToString(
        java.security.MessageDigest.getInstance("SHA-256").digest(payload), android.util.Base64.NO_WRAP)

    private fun noteHash(row: NoteRow) = java.security.MessageDigest.getInstance("SHA-256").digest(row.payload)

    private fun matchesCloudPhoto(local: Note, remote: Note): Boolean {
        if (!local.supportsPhotoOrPlainSync() || local.pinned != remote.pinned ||
            local.color != remote.color || local.deletedAt != remote.deletedAt ||
            local.content.copy(images = emptyList()) != remote.content.copy(images = emptyList())) return false
        val images = local.content.images
        val other = remote.content.images
        if (images.size != other.size) return false
        val end = NoteFormatting.canvas(local.content).length
        return images.indices.all { index ->
            val a = images[index]
            val b = other[index]
            a.width == b.width && a.height == b.height && a.jpeg == b.jpeg &&
                (a.offset ?: end) == (b.offset ?: end)
        }
    }

    internal suspend fun acceptNoteMerge(scope: String, device: String, reviewed: NotesMergeSource,
        cloud: List<MergeNoteHead>, deletedLocalIds: Set<String>, watermark: String? = null,
        sharedOrders: Map<String,List<String>> = emptyMap(), sharedEdits:Map<String,NoteEdit?> = emptyMap()) = db.withTransaction {
        val source = mergeSource(scope)
        if (source != reviewed) throw NotesConflict()
        val byId = cloud.associateBy { it.note.id }
        require(byId.size == cloud.size)
        if (source.linked.any { (id, rev) -> byId[id]?.revision != rev }) throw NotesConflict()
        val matchingDrafts = mutableMapOf<String,List<NoteDraftRow>>()
        val photoDrafts = dao.drafts().filter { it.noteId in source.heldPhotos }.groupBy { it.noteId }
        // Object IDs can differ from the original gallery IDs. Reuse the cloud identity
        // only when both saved versions match and every local working draft is clean.
        for (id in source.heldPhotos.keys) {
            if (id in source.linked) continue
            val row = requireNotNull(dao.note(id))
            val local = decode(row)
            requireNotNull(syncEdit(row,local))
            dao.putSyncHead(NoteSyncHead(scope,id,0,byteArrayOf()))
            val peer = byId[id]
            val working = photoDrafts[id].orEmpty()
            if (peer != null && matchesCloudPhoto(local,peer.note) &&
                working.all { decode(it).note.content == local.content }) {
                matchingDrafts[id] = working
            } else if (peer != null || id in deletedLocalIds) {
                moveIndependentCreation(scope,id,null)
            }
        }
        // Capture the actual drafts only after verifying the sealed fingerprints.
        // The snapshot identifies working photos without duplicating their JPEGs.
        val drafts = source.drafts.map { draft ->
            if (draft.id in source.heldDrafts) decode(requireNotNull(dao.draft(draft.id))) else draft
        }
        val localIds = source.notes.mapTo(mutableSetOf()) { it.id }
        // Source-only drafts stay unpublished, including when their previous identity is taken.
        val draftCollisions=drafts.filter { it.note.id !in localIds &&
            (it.note.id in byId || it.note.id in deletedLocalIds) }.groupBy { it.note.id }
        for (drafts in draftCollisions.values) {
            val id=java.util.UUID.randomUUID().toString()
            check(id !in byId && id !in deletedLocalIds && dao.note(id)==null && !dao.hasDraftFor(id))
            for (draft in drafts) writeDraft(draft.copy(note=draft.note.copy(id=id),
                remappedFrom=draft.note.id),source.draftStamps[draft.id])
        }
        val safety = seal(source, "merge-source", scope)
        val members = mutableSetOf<String>()
        val ordered = source.notes.sortedWith(compareBy<Note>{ it.order }.thenBy { it.id })
        val draftsById = drafts.groupBy { it.note.id }
        val appended = mutableSetOf<String>()
        val mapped = ordered.associate { local ->
            val head=byId[local.id]
            val same=head!=null && head.note.content==local.content && head.note.pinned==local.pinned &&
                head.note.color==local.color && head.note.deletedAt==local.deletedAt
            if (local.id in source.linked && !same) throw NotesConflict()
            val reuse = same && (local.id in source.linked || draftsById[local.id].orEmpty().all { it.note.content==local.content })
            if (!reuse) appended.add(local.id)
            local.id to if (!reuse && (head!=null || local.id in deletedLocalIds)) java.util.UUID.randomUUID().toString() else local.id
        }
        val winners=sharedOrders.toMutableMap()
        for (pinned in listOf(true,false)) {
            val group=if(pinned) "notes:pinned" else "notes:unpinned"
            val local=source.pendingOrders[group]
            val ids=local?.members ?: if(source.manualOrder) ordered.filter { it.pinned==pinned && it.deletedAt==null }.map { it.id } else emptyList()
            if (ids.isEmpty()) continue
            if (group !in sharedOrders || local?.edit?.isLaterThan(sharedEdits[group])==true) {
                val members=ids.mapNotNull(mapped::get)
                winners[group]=members
                saveOrder(group,NoteGroupOrder(members,local?.edit))
            } else {
                dao.removeOrderIntent(group)
            }
        }
        val positions=initialNotePositions(cloud.map { it.note },ordered,mapped,source.manualOrder,winners)
        var tail = cloud.maxOfOrNull { it.note.order } ?: -1L
        for (local in ordered) {
            if (local.id !in appended) continue
            val id=mapped.getValue(local.id)
            val collision=id!=local.id
            val drafts=draftsById[local.id].orEmpty()
            tail = Math.addExact(tail,1)
            val saved = local.copy(id=id,order=positions[id] ?: tail,revision=Math.addExact(local.revision,1))
            val stamp = source.stamps[local.id] ?: NoteEdit.fromSavedTime(local.updatedAt,java.util.UUID.randomUUID().toString())
            checkPublishableSize(saved,stamp)
            if (collision) {
                check(dao.note(id) == null && id !in byId)
                labelLedger.remap(local.id,id)
                dao.delete(local.id)
            }
            writeNote(saved,stamp)
            drafts.forEach { draft ->
                writeDraft(draft.copy(note=draft.note.copy(id=id,order=saved.order,revision=saved.revision),
                    revision=Math.addExact(draft.revision,1),baseRevision=saved.revision),source.draftStamps[draft.id])
            }
            dao.putSyncHead(NoteSyncHead(scope,id,0,byteArrayOf()))
            members += id
        }
        for (head in cloud) {
            if (head.note.id in source.heldPhotos && head.note.id in source.linked) continue
            val old = dao.note(head.note.id)
            val prior=old?.let { storedNote(it) }
            val received = head.note.copy(order=positions[head.note.id] ?: head.note.order,revision=old?.let { Math.addExact(it.revision,1) } ?: 0,
                tags=prior?.tags.orEmpty(),notebook=prior?.notebook ?: Note.INBOX)
            writeNote(withReceivedLabels(received),head.edit)
            for (row in matchingDrafts[received.id].orEmpty()) {
                val draft = decode(row)
                writeDraft(draft.copy(note = received, baseRevision = received.revision,
                    revision = Math.addExact(draft.revision,1)), edit(row))
            }
            if (old != null) {
                for (draft in drafts.filter { it.note.id == received.id }) {
                    writeDraft(draft.copy(note=received.copy(content=draft.note.content),
                        revision=Math.addExact(draft.revision,1),baseRevision=received.revision),source.draftStamps[draft.id])
                }
            }
            dao.putSyncHead(NoteSyncHead(scope,received.id,head.revision,noteHash(requireNotNull(dao.note(received.id)))))
            members += received.id
        }
        dao.startMerge(NoteMergeRow(scope,device,safety,seal(members.sorted(),"merge-members",scope),watermark,true))
        val stored = requireNotNull(dao.mergeState(scope))
        check(open<NotesMergeSource>(requireNotNull(stored.safety),"merge-source",scope) == source)
        check(open<List<String>>(requireNotNull(stored.members),"merge-members",scope) == members.sorted())
    }

    // Called inside the same transaction that admits the cloud identity.
    private suspend fun moveIndependentCreation(scope:String, id:String, rejected:PublishedUpload?, viewingProtected:Boolean=false,
        next:String=java.util.UUID.randomUUID().toString()):String {
        if(viewingProtected) NotesSession.requireUnlocked()
        val row=dao.note(id)
        val heads=dao.headsFor(id)
        val drafts=dao.drafts().filter { it.noteId==id }
        if (row==null) {
            if (heads.isNotEmpty() || rejected!=null || drafts.isEmpty()) throw NotesConflict()
        } else {
            val head=heads.singleOrNull() ?: throw NotesConflict()
            if (row.protected!=viewingProtected || head.scope!=scope || head.cloudRevision!=0L ||
                pending(head)?.body != rejected?.body) throw NotesConflict()
        }
        check(canonicalNoteId(next))
        check(dao.note(next)==null && !dao.hasDraftFor(next) && !dao.purging(scope,next))
        if (row!=null) {
            val local=decode(row)
            if (!local.supportsPhotoOrPlainSync() && local.content.images.isEmpty()) throw UnsupportedNotesMerge()
            labelLedger.remap(local.id,next)
            writeNote(local.copy(id=next),edit(row))
            dao.putSyncHead(NoteSyncHead(scope,next,0,byteArrayOf()))
        }
        for (entry in drafts) {
            if (entry.protected!=viewingProtected || (row==null && entry.creationScope!=scope)) throw NotesConflict()
            val draft=decode(entry)
            if (row==null && draft.baseRevision>=0) throw NotesConflict()
            writeDraft(draft.copy(note=draft.note.copy(id=next),remappedFrom=id),edit(entry),entry.creationScope)
        }
        if (row!=null) dao.delete(id)
        return next
    }

    internal suspend fun replaceRejectedCreation(scope:String, device:String, upload:PublishedUpload,
        remote:MergeNoteHead?):String = db.withTransaction {
        verify()
        val merge=dao.mergeState(scope) ?: throw NotesConflict()
        if (merge.device!=device || merge.safety!=null || dao.state()?.moduleLocked==true) throw NotesConflict()
        val next=moveIndependentCreation(scope,upload.noteId,upload)
        if (remote!=null) {
            require(remote.note.id==upload.noteId && remote.revision>0 && remote.note.supportsPhotoOrPlainSync())
            writeNote(withReceivedLabels(remote.note.copy(revision=0)),remote.edit)
            dao.putSyncHead(NoteSyncHead(scope,upload.noteId,remote.revision,noteHash(requireNotNull(dao.note(upload.noteId)))))
        }
        next
    }

    /** Atomically associate genuinely unseen records and checkpoint only this enrolled installation. */
    internal suspend fun discoverNotes(previous: NoteMergeRow, next: String?, heads: List<MergeNoteHead>, removed:Map<String,Long> = emptyMap(),
        orders: Map<String,NoteGroupOrder> = emptyMap(), deletions:Map<String,Pair<NoteEdit,String>> = emptyMap()) = db.withTransaction {
        verify()
        if (dao.state()?.moduleLocked == true) throw NotesLocked()
        val current=dao.mergeState(previous.scope) ?: throw NotesConflict()
        if (current.device!=previous.device || current.safety!=null || current.discoveryCursor!=previous.discoveryCursor ||
            current.discoveryReady!=previous.discoveryReady) throw NotesConflict()
        for (remote in heads) {
            val note=remote.note
            if (dao.purging(current.scope,note.id)) continue
            val linked=dao.syncHead(current.scope,note.id)
            if (linked!=null && linked.cloudRevision>0) {
                if (remote.revision>linked.cloudRevision) {
                    val local=dao.note(note.id)?.takeUnless { it.protected }?.let { decode(it) } ?: continue
                    reconcilePublishedNotes(current.scope,listOf(PublishedNoteChange(local,remote.revision,note,remote.edit)),freeze=null)
                }
                continue
            }
            if (linked!=null || dao.note(note.id)!=null || dao.hasDraftFor(note.id))
                moveIndependentCreation(current.scope,note.id,null)
            require(remote.revision>0 && note.supportsPhotoOrPlainSync())
            writeNote(withReceivedLabels(note.copy(revision=0)),remote.edit)
            val row=requireNotNull(dao.note(note.id))
            dao.putSyncHead(NoteSyncHead(current.scope,note.id,remote.revision,noteHash(row)))
        }
        for ((id,revision) in removed) {
            val linked=dao.syncHead(current.scope,id) ?: continue
            if (linked.cloudRevision>0) dao.note(id)?.let { applyRemotePurge(current.scope,decode(it),revision,deletions[id]) }
        }
        if (orders.isNotEmpty()) applySharedOrders(current.scope, orders)
        dao.checkpointDiscovery(current.scope,current.device,next)
    }

    internal suspend fun pendingMergeMembers(scope:String,device:String):List<String>? = db.withTransaction {
        verify()
        if (dao.state()?.moduleLocked == true) throw NotesLocked()
        val state=dao.mergeState(scope) ?: return@withTransaction null
        val members=state.members ?: return@withTransaction null
        check(state.device==device)
        open<List<String>>(members,"merge-members",scope)
    }

    internal suspend fun verifyNoteMerge(scope:String,device:String,cloud:Map<String,MergeNoteHead>) = db.withTransaction {
        val ids=pendingMergeMembers(scope,device) ?: return@withTransaction
        for (id in ids) {
            val row=dao.note(id) ?: throw NotesConflict()
            val local=decode(row)
            val head=dao.syncHead(scope,id) ?: throw NotesConflict()
            val remote=cloud[id] ?: throw NotesConflict()
            if (head.pendingUpload!=null || !head.payloadHash.contentEquals(noteHash(row)) ||
                // The accepted local fingerprint covers the merged rank. A content envelope
                // can retain an older position than the separately authenticated order.
                head.cloudRevision!=remote.revision || remote.note.copy(revision=local.revision,order=local.order,
                    tags=local.tags,notebook=local.notebook)!=local ||
                remote.edit!=edit(row)) throw NotesConflict()
        }
        dao.finishMerge(scope,device)
    }

    /** An editor checkpoint can outlive the process that owned it. Resume
     * its original write, including its author time and enrollment scope. */
    internal suspend fun finishInterruptedNotes() = db.withTransaction {
        if (dao.state()?.moduleLocked == true && !NotesSession.unlocked()) return@withTransaction
        for (row in dao.drafts()) {
            if (NoteEditorClaim.holds(row.id) || (row.protected && !NotesSession.unlocked())) continue
            verify()
            val saved = decode(row)
            val existing = dao.note(saved.note.id)
            if ((existing?.revision ?: -1L) != saved.baseRevision || existing?.deletedAt != null) continue
            if (existing == null && !saved.note.content.meaningful) continue
            if (existing != null && decode(existing) == saved.note) continue
            finishDraft(commit(saved, creationScope = row.creationScope))
        }
    }

    suspend fun drafts(): List<NoteDraft> = db.withTransaction { verify(); dao.drafts().filter { !it.protected || NotesSession.unlocked() }.map { decode(it) } }
    suspend fun newDraft(content: NoteContent = NoteContent(), protected:Boolean=false, creationScope:String?=null): NoteDraft = db.withTransaction {
        verify()
        val draft = NoteDraft(note = Note(content = content, protected=protected))
        writeDraft(draft, if (content.meaningful) NoteEdit.now() else null, creationScope); draft
    }
    internal suspend fun openEditorDraft(id:String,claim:NoteEditorClaim):NoteDraft=db.withTransaction {
        verify()
        val current=decode(dao.draft(id) ?: throw NotesConflict())
        claim.use(id)
        current
    }

    suspend fun beginEdit(note: Note): NoteDraft = db.withTransaction {
        verify(); val current = dao.note(note.id)?.let { decode(it) } ?: throw NotesConflict()
        if (current.revision != note.revision || current.deletedAt != null) throw NotesConflict()
        dao.drafts().firstOrNull { it.noteId == note.id }?.let { decode(it) }
            ?: NoteDraft(note = current, baseRevision = current.revision).also { writeDraft(it) }
    }
    private suspend fun writeDraft(draft: NoteDraft, authored: NoteEdit? = null, creationScope:String?=null) {
        val protected = draft.note.protected || dao.state()?.moduleLocked == true
        draft.note.content.validate()
        val previous = dao.draft(draft.id)
        val reusable = previous?.takeIf { it.protected == protected && !cipher.needsSessionUpgrade(it.payload, protected) }
        photos.write(draft.note.content, "draft", draft.id, protected, reusable?.takeIf { draft.note.content.images.isNotEmpty() }?.let { storedDraft(it).note.content }) { content ->
            val packed = draft.copy(note = draft.note.copy(content = content))
            dao.putDraft(NoteDraftRow(draft.id, draft.note.id, seal(packed, "draft", draft.id, draft.revision, protected),
                protected, draft.revision, sealEdit(authored, "draft-edit", draft.id, draft.revision, protected),
                if (draft.baseRevision < 0) creationScope ?: previous?.creationScope else null))
        }
    }
    // Existing databases keep the rank inside each encrypted note. Once initialized,
    // this single lower bound lets a new note precede even currently locked rows.
    private suspend fun rankFloor(): Long {
        dao.state()?.rankFloor?.let { return it }
        var floor = 0L
        var offset = 0
        while (true) {
            val rows = dao.page(offset=offset)
            if (rows.isEmpty()) break
            for (row in rows) {
                if (!row.protected || NotesSession.unlocked()) floor = minOf(floor,decode(row).order)
            }
            offset += rows.size
        }
        dao.lowerRankFloor(floor)
        return floor
    }

    // Metadata can arrive before a deferred note body. Rebind it when the
    // body arrives, including first bootstrap, protected delivery and replay.
    private suspend fun withReceivedLabels(note:Note):Note {
        if (dao.labelActionsFor(note.id).isEmpty()) return note
        return labelLedger.project(note,labels().associateBy { it.id })
    }

    private suspend fun writeNote(note: Note, authored: NoteEdit? = null) {
        note.content.validate()
        val labels = labels()
        require(labels.any { it.id == note.notebook && !it.tag }) { "Notebook no longer exists" }
        require(note.tags.all { id -> labels.any { it.id == id && it.tag } }) { "Label no longer exists" }
        val protected = note.protected || dao.state()?.moduleLocked == true
        if (note.order < rankFloor()) dao.lowerRankFloor(note.order)
        val previous = if (note.content.images.isEmpty()) null else dao.note(note.id)?.takeIf { it.protected == protected && !cipher.needsSessionUpgrade(it.payload, protected) }
        photos.write(note.content, "note", note.id, protected, previous?.let { storedNote(it).content }) { content ->
            dao.put(NoteRow(note.id, seal(note.copy(content = content), "note", note.id, note.revision, protected),
                protected, note.revision, note.notebook, note.deletedAt, sealEdit(authored,"note-edit",note.id,note.revision,protected)))
        }
    }
    /** A confirmed publication associates only this original note with the account.
     * Its ciphertext fingerprint changes on any independent local write or restore.
     * Apply and remember the new head in one Room commit, without emitting an edit. */
    internal suspend fun applyPublishedNotes(scope:String, changes:List<PublishedNoteChange>) {
        reconcilePublishedNotes(scope,changes,freeze=null)
    }

    /** A remote revision is reusable only while the local committed bytes still match its receipt. */
    internal suspend fun matchesConfirmedHead(head: NoteSyncHead, revision: Long): Boolean {
        if (head.cloudRevision != revision || head.pendingUpload != null) return false
        val row = dao.note(head.noteId) ?: return false
        return noteHash(row).contentEquals(head.payloadHash)
    }

    private fun pending(head:NoteSyncHead):PublishedUpload? = head.pendingUpload?.let {
        open(it,"note-upload",head.scope + "/" + head.noteId)
    }

    /** A protected peer delivery contains only the signed server member and its E2EE envelope. */
    internal suspend fun receiveProtectedNotes(rows:List<NoteDelivery>) = db.withTransaction {
        for (row in rows) {
            val head=dao.syncHead(row.scope,row.noteId) ?: continue
            if (head.cloudRevision>=row.revision) continue
            val prior=dao.delivery(row.scope,row.noteId)
            if (prior==null || prior.revision<row.revision) dao.putDelivery(row)
            else if (prior.revision==row.revision) check(prior.operation==row.operation)
        }
    }

    internal suspend fun receiveDiscovery(row:NoteDiscovery) = db.withTransaction {
        if(dao.state()?.moduleLocked!=true) throw NotesConflict()
        val prior=dao.discovery(row.scope,row.wireId)
        if(prior==null || prior.revision<row.revision) {
            if(prior!=null) dao.clearDiscovery(prior.scope,prior.wireId,prior.revision)
            dao.putDiscovery(row)
        } else if(prior.revision==row.revision) {
            check(prior.operation==row.operation)
            // A v15 inbox can already contain the same immutable envelope without its object references.
            if(!org.json.JSONObject(prior.member).has("objects") && org.json.JSONObject(row.member).has("objects")) dao.putDiscovery(row)
        }
    }

    internal suspend fun saveDiscoveryPhoto(row:NoteDiscovery,objectId:String,bytes:ByteArray) = db.withTransaction {
        if(dao.discovery(row.scope,row.wireId)==row)
            dao.putDiscoveryPhoto(NoteDiscoveryPhoto(row.scope,row.wireId,objectId,row.revision,bytes))
    }

    internal suspend fun applyDiscovery(row:NoteDiscovery,remote:Note,edit:NoteEdit) = db.withTransaction {
        verify()
        if(dao.discovery(row.scope,row.wireId)!=row) return@withTransaction
        val head=dao.syncHead(row.scope,remote.id)
        if(!dao.purging(row.scope,remote.id)) {
            if(head!=null && head.cloudRevision>0) {
                if(head.cloudRevision<row.revision) {
                    val delivery=NoteDelivery(row.scope,remote.id,row.revision,row.operation,row.member)
                    receiveProtectedNotes(listOf(delivery))
                    val pending=dao.delivery(row.scope,remote.id)
                    if(pending?.operation==row.operation && pending.revision==row.revision) {
                        applyNoteDelivery(pending,remote,edit)
                        // The active editor or a later local edit can defer reconciliation.
                        if((dao.syncHead(row.scope,remote.id)?.cloudRevision ?: 0)<row.revision) return@withTransaction
                    }
                }
            } else {
                val local=dao.note(remote.id)
                val drafts=dao.draftsFor(remote.id)
                var next=remote.copy(revision=0)
                if(local!=null) {
                    // Only a proven, as-yet-unsent creation can move. A pending operation
                    // may already have a server receipt following an interrupted upload.
                    if(!local.protected || head==null || head.pendingUpload!=null ||
                        dao.headsFor(remote.id).size!=1 || drafts.any { NoteEditorClaim.holds(it.id) }) return@withTransaction
                    NotesSession.requireUnlocked()
                    val original=decode(local)
                    val working=drafts.map { it to decode(it) }
                    if(matchesCloudPhoto(original,remote) && working.all { (_,draft) ->
                            draft.baseRevision==original.revision && draft.note.content==original.content }) {
                        next=remote.copy(revision=Math.addExact(original.revision,1L),order=original.order,
                            tags=original.tags,notebook=original.notebook)
                        working.forEach { (entry,draft) ->
                            writeDraft(draft.copy(note=next,baseRevision=next.revision,revision=Math.addExact(draft.revision,1L)),
                                edit(entry),entry.creationScope)
                        }
                    } else {
                        moveIndependentCreation(row.scope,remote.id,null,viewingProtected=true)
                    }
                } else if(drafts.isNotEmpty()) return@withTransaction
                writeNote(withReceivedLabels(next),edit)
                dao.putSyncHead(NoteSyncHead(row.scope,remote.id,row.revision,noteHash(requireNotNull(dao.note(remote.id)))))
            }
        }
        dao.clearDiscovery(row.scope,row.wireId,row.revision)
    }

    internal suspend fun applyNoteDelivery(row:NoteDelivery,remote:Note,edit:NoteEdit) = db.withTransaction {
        verify()
        if(dao.delivery(row.scope,row.noteId)!=row) return@withTransaction
        require(remote.id==row.noteId)
        val local=dao.note(row.noteId) ?: return@withTransaction
        if(local.protected) NotesSession.requireUnlocked()
        val source=storedNote(local)
        if(source.pinned!=remote.pinned || source.deletedAt!=null || !source.hasSupportedSyncContent()) return@withTransaction
        reconcilePublishedNotes(row.scope,listOf(PublishedNoteChange(source,row.revision,remote,edit,row.operation)),
            applyingDelivery=true,freeze=null)
        if((dao.syncHead(row.scope,row.noteId)?.cloudRevision ?: 0)>=row.revision)
            dao.finishDelivery(row.scope,row.noteId,row.revision)
    }

    internal suspend fun reconcilePublishedNotes(scope:String, changes:List<PublishedNoteChange>,
        orders:Map<String,NoteGroupOrder> = emptyMap(), allowPhotos:Boolean=false, allowFormatting:Boolean=false, applyingDelivery:Boolean=false, freeze:((Note,NoteEdit,Long)->String?)?): List<PublishedUpload> = db.withTransaction {
        verify()
        if (dao.state()?.moduleLocked == true && !applyingDelivery) return@withTransaction emptyList()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val uploads = mutableListOf<PublishedUpload>()
        for ((source, revision, remote, remoteEdit, operation, changeReplacement) in changes) {
            if (remote == null) {
                applyRemotePurge(scope,source,revision,remoteEdit?.let { it to requireNotNull(changeReplacement) })
                continue
            }
            require(source.id == remote.id && revision > 0)
            val row = dao.note(source.id) ?: continue
            if (row.protected) { if (!applyingDelivery) continue; NotesSession.requireUnlocked() }
            var head = dao.syncHead(scope,row.id)
            if (head != null && head.cloudRevision > revision) continue
            val current = decode(row)
            if (!current.hasSupportedSyncContent()) continue
            // A content edit keeps its occupied slot within a shared order group.
            val effectiveOrder = if (head != null && current.pinned == remote.pinned) current.order else remote.order
            val updated = remote.copy(revision=current.revision, order=effectiveOrder, protected=current.protected,
                tags=current.tags,notebook=current.notebook)
            var frozen = head?.let(::pending)
            // A signed read can acknowledge our exact operation after its reply was lost.
            // Compare later typing against that accepted base, even after a clock correction.
            if (frozen != null && operation != null && revision == Math.addExact(frozen.base,1) &&
                org.json.JSONObject(frozen.body).getString("operationId") == operation) {
                head = acceptedHead(requireNotNull(head),frozen,revision)
                dao.putSyncHead(head)
                frozen=pending(head)
            }
            val hash = digest.digest(row.payload)
            val dirty = head != null && !hash.contentEquals(head.payloadHash)
            if (dirty) {
                val confirmed = requireNotNull(head)
                val localEdit = syncEdit(row,current) ?: continue
                if (frozen != null && frozen.base == revision && freeze != null) {
                    uploads.add(frozen)
                    continue
                }
                val newer = when {
                    confirmed.cloudRevision == revision -> true
                    remoteEdit == null -> continue
                    localEdit.utcMicros != remoteEdit.utcMicros -> localEdit.utcMicros > remoteEdit.utcMicros
                    localEdit.id != remoteEdit.id -> localEdit.id > remoteEdit.id
                    current != updated -> continue
                    else -> false
                }
                if (newer) {
                    if (freeze == null ||
                        (!allowPhotos && (current.content.images.isNotEmpty() || remote.content.images.isNotEmpty())) ||
                        (!allowFormatting && (current.content.marks.isNotEmpty() || remote.content.marks.isNotEmpty()))) continue
                    val body = freeze(current,localEdit,revision) ?: continue
                    val upload = PublishedUpload(row.id,revision,hash,body)
                    val encrypted = seal(upload,"note-upload",scope + "/" + row.id)
                    dao.putSyncHead(confirmed.copy(pendingUpload=encrypted))
                    uploads.add(upload)
                    continue
                }
            } else if (head?.cloudRevision == revision) continue
            if (head == null && current != source) continue
            val parked=dao.draftsFor(row.id)
            if(parked.any { (it.protected && !applyingDelivery) || NoteEditorClaim.holds(it.id) }) continue
            val drafts=parked.map { it to decode(it) }
            if(drafts.any { (_,draft) -> draft.baseRevision!=current.revision || draft.note.copy(order=current.order)!=current }) continue
            if (updated != current) {
                val next=updated.copy(revision=Math.addExact(current.revision,1))
                writeNote(next,remoteEdit)
                for((draftRow,draft) in drafts) {
                    if(next.deletedAt!=null) {
                        dao.deleteDraft(draft.id)
                    } else {
                        val length=next.content.text.length
                        writeDraft(draft.copy(note=next,baseRevision=next.revision,revision=Math.addExact(draft.revision,1),
                            selectionStart=draft.selectionStart.coerceIn(0,length),
                            selectionEnd=draft.selectionEnd.coerceIn(0,length)),remoteEdit,draftRow.creationScope)
                    }
                }
            } else if (remoteEdit != null && edit(row) != remoteEdit) {
                dao.put(row.copy(authoredEdit=sealEdit(remoteEdit,"note-edit",row.id,row.revision,row.protected)))
            }
            dao.putSyncHead(NoteSyncHead(scope,row.id,revision,digest.digest(requireNotNull(dao.note(row.id)).payload)))
        }
        if(orders.isNotEmpty()) applySharedOrders(scope,orders)
        uploads
    }

    /** Associate a committed local row on its first authorized open after enrollment. */
    internal suspend fun adoptProtectedNote(scope:String,id:String) = db.withTransaction {
        verify()
        NotesSession.requireUnlocked()
        if (!canonicalNoteId(id) || dao.headsFor(id).isNotEmpty() || dao.pendingMerges().isNotEmpty() ||
            dao.purging(scope,id)) return@withTransaction
        val row=dao.note(id)?.takeIf { it.protected && it.deletedAt==null } ?: return@withTransaction
        val note=storedNote(row)
        if (!note.hasSupportedSyncContent() || syncEdit(row,note)==null) return@withTransaction
        dao.putSyncHead(NoteSyncHead(scope,id,0,byteArrayOf()))
    }

    /** Take a viewing-authorized snapshot before staging objects outside the Room transaction.
     * The freeze callback below rechecks the IDs and bytes against the committed row. */
    internal suspend fun protectedPhotosToStage(scope:String,id:String):List<NoteImage> = db.withTransaction {
        verify()
        NotesSession.requireUnlocked()
        val head=dao.syncHead(scope,id) ?: return@withTransaction emptyList()
        val row=dao.note(id)?.takeIf { it.protected } ?: return@withTransaction emptyList()
        val packet=pending(head)
        val preparedHash=packet?.following?.payloadHash ?: packet?.payloadHash ?: head.payloadHash
        if(noteHash(row).contentEquals(preparedHash)) return@withTransaction emptyList()
        val note=storedNote(row)
        if(note.deletedAt!=null || !note.hasSupportedSyncContent() || note.content.images.isEmpty()) return@withTransaction emptyList()
        decode(row).content.images
    }

    internal suspend fun freezeProtectedPublication(scope:String,id:String,withPhotos:Boolean=false,freeze:(Note,NoteEdit,Long)->String?):PublishedUpload? =
        freezePublication(scope,id,withPhotos,allowFormatting=true,preparingProtected=true,freeze=freeze)

    internal suspend fun freezeNewPublication(scope:String, id:String, allowPhotos:Boolean=false, allowFormatting:Boolean=false, freeze:(Note,NoteEdit)->String?):PublishedUpload? =
        freezePublication(scope,id,allowPhotos,allowFormatting,false) { note,edit,_ -> freeze(note,edit) }

    private suspend fun freezePublication(scope:String,id:String,allowPhotos:Boolean,allowFormatting:Boolean,
        preparingProtected:Boolean,freeze:(Note,NoteEdit,Long)->String?):PublishedUpload? = db.withTransaction {
            verify()
            if (preparingProtected) NotesSession.requireUnlocked()
            else if (dao.state()?.moduleLocked == true) return@withTransaction null
            val head = dao.syncHead(scope,id)?.takeIf { preparingProtected || it.cloudRevision == 0L } ?: return@withTransaction null
            val row = dao.note(id)?.takeIf { it.protected == preparingProtected } ?: return@withTransaction null
            val hash = noteHash(row)
            if (head.pendingUpload==null && head.cloudRevision>0 && hash.contentEquals(head.payloadHash)) return@withTransaction null
            val note = if(allowPhotos) decode(row) else storedNote(row)
            if (!note.hasSupportedSyncContent() || (preparingProtected && note.deletedAt != null)) return@withTransaction null
            val packet=pending(head)
            // A rejected first publication has a new wire identity. Materialize it on the
            // next viewing unlock before freezing any following edit under a local ID.
            if(packet?.collisionCopy!=null) return@withTransaction null
            val hasLaterEdit=packet!=null && preparingProtected &&
                !hash.contentEquals(packet.following?.payloadHash ?: packet.payloadHash)
            if (packet!=null && !hasLaterEdit) {
                if (!preparingProtected || packet.placement!=null) return@withTransaction packet
                val placement=shareableOrder(scope,note,true)[if(note.pinned) "notes:pinned" else "notes:unpinned"]
                val updated=packet.copy(placement=placement)
                dao.putSyncHead(head.copy(pendingUpload=seal(updated,"note-upload",scope + "/" + id)))
                return@withTransaction updated
            }
            if ((!allowPhotos && note.content.images.isNotEmpty()) ||
                (!allowFormatting && note.content.marks.isNotEmpty())) return@withTransaction packet
            val stamp = edit(row) ?: return@withTransaction packet
            val base = if(packet==null) head.cloudRevision else Math.addExact(packet.base,1L)
            val body = freeze(note,stamp,base) ?: return@withTransaction packet
            val placement = if (preparingProtected) {
                shareableOrder(scope,note,preparingProtected=true)[if(note.pinned) "notes:pinned" else "notes:unpinned"]
            } else null
            // Keep the first operation byte-for-byte until its receipt arrives. Only the
            // still-unsent edit following it can be replaced by a later confirmed autosave.
            val upload = packet?.copy(following=FollowingNoteEdit(hash,body,placement))
                ?: PublishedUpload(id,base,hash,body,placement)
            dao.putSyncHead(head.copy(pendingUpload=seal(upload,"note-upload",scope + "/" + id)))
            upload
        }

    /** Transport opens only the account-bound upload record. It never reads note or draft content. */
    internal suspend fun preparedProtectedNote(scope:String,id:String):PublishedUpload? =
        dao.preparedProtectedHead(scope,id)?.let(::pending)

    private suspend fun acceptedHead(head:NoteSyncHead, packet:PublishedUpload, revision:Long):NoteSyncHead {
        require(revision==Math.addExact(packet.base,1L))
        val next=packet.following?.let {
            cipher.selectGeneration(dao.state()?.keyGeneration.orEmpty())
            seal(PublishedUpload(packet.noteId,revision,it.payloadHash,it.body,it.placement),
                "note-upload",head.scope + "/" + packet.noteId)
        }
        return head.copy(cloudRevision=revision,payloadHash=packet.payloadHash,pendingUpload=next)
    }

    /** Install a resolution only while both the waiting operation and the peer delivery still belong to this head. */
    internal suspend fun resolveProtectedUpdate(scope:String,id:String,
        choose:(PublishedUpload,NoteDelivery)->ProtectedNoteDecision?):Boolean = db.withTransaction {
        val head=dao.preparedProtectedHead(scope,id) ?: return@withTransaction false
        val packet=pending(head) ?: return@withTransaction false
        val peer=dao.delivery(scope,id) ?: return@withTransaction false
        if(packet.base==0L || head.cloudRevision!=packet.base || peer.revision<=packet.base) return@withTransaction false
        val latestHash=packet.following?.payloadHash ?: packet.payloadHash
        when(val decision=choose(packet,peer)) {
            null -> return@withTransaction false
            ProtectedNoteDecision.Receipt -> dao.putSyncHead(acceptedHead(head,packet,peer.revision))
            ProtectedNoteDecision.Peer -> {
                // A save can commit before its encrypted successor is prepared. Allow it to join the comparison.
                if(!latestHash.contentEquals(noteHash(dao.note(id) ?: return@withTransaction false))) return@withTransaction false
                dao.putSyncHead(head.copy(pendingUpload=null))
                return@withTransaction true // Keep the incoming winner for the local viewing store.
            }
            is ProtectedNoteDecision.Local -> {
                if(!latestHash.contentEquals(noteHash(dao.note(id) ?: return@withTransaction false))) return@withTransaction false
                val next=PublishedUpload(id,peer.revision,latestHash,decision.body,packet.following?.placement ?: packet.placement)
                cipher.selectGeneration(dao.state()?.keyGeneration.orEmpty())
                dao.putSyncHead(head.copy(cloudRevision=peer.revision,payloadHash=byteArrayOf(),
                    pendingUpload=seal(next,"note-upload",scope+"/"+id)))
            }
        }
        dao.finishDelivery(scope,id,peer.revision)
        true
    }

    /** A signed rejection of this exact creation proves the cloud ID is independent.
     * Only the sync copy is re-addressed here. Re-keying the local row needs viewing authorization. */
    internal suspend fun retargetRejectedProtectedCreation(scope:String,rejected:PublishedUpload,
        retarget:(String,PublishedUpload)->String?):Boolean = db.withTransaction {
        val head=dao.preparedProtectedHead(scope,rejected.noteId) ?: return@withTransaction false
        val saved=pending(head) ?: return@withTransaction false
        if(head.cloudRevision!=0L || saved.base!=0L || saved.body!=rejected.body ||
            saved.collisionCopy?.acknowledged==true) return@withTransaction false
        val copy=java.util.UUID.randomUUID().toString()
        check(dao.note(copy)==null && !dao.hasDraftFor(copy) && !dao.purging(scope,copy))
        val body=retarget(copy,saved) ?: return@withTransaction false
        val placement=(saved.following?.placement ?: saved.placement)?.map { if(it==(saved.collisionCopy?.id ?: saved.noteId)) copy else it }
        val next=PublishedUpload(saved.noteId,0,saved.following?.payloadHash ?: saved.payloadHash,body,
            placement,collisionCopy=ProtectedNoteCopy(copy))
        cipher.selectGeneration(dao.state()?.keyGeneration.orEmpty())
        dao.putSyncHead(head.copy(pendingUpload=seal(next,"note-upload",scope + "/" + saved.noteId)))
        true
    }

    internal suspend fun materializeProtectedCopy(scope:String,id:String):String? = db.withTransaction {
        verify()
        NotesSession.requireUnlocked()
        val head=dao.preparedProtectedHead(scope,id) ?: return@withTransaction null
        val packet=pending(head) ?: return@withTransaction null
        val copy=packet.collisionCopy ?: return@withTransaction null
        val matches=packet.payloadHash.contentEquals(noteHash(requireNotNull(dao.note(id))))
        moveIndependentCreation(scope,id,packet,viewingProtected=true,next=copy.id)
        val hash=if(matches) noteHash(requireNotNull(dao.note(copy.id))) else byteArrayOf()
        if(copy.acknowledged) {
            dao.putSyncHead(NoteSyncHead(scope,copy.id,1,hash))
        } else {
            val next=packet.copy(noteId=copy.id,payloadHash=hash,collisionCopy=null)
            dao.putSyncHead(NoteSyncHead(scope,copy.id,0,byteArrayOf(),seal(next,"note-upload",scope + "/" + copy.id)))
        }
        copy.id
    }

    internal suspend fun acknowledgePreparedNote(scope:String,upload:PublishedUpload,revision:Long) = db.withTransaction {
        require(revision==Math.addExact(upload.base,1L))
        // An unlock can move a collision copy while the exact operation is in flight.
        for(id in listOfNotNull(upload.noteId,upload.collisionCopy?.id)) {
            val head=dao.preparedProtectedHead(scope,id) ?: continue
            val saved=pending(head) ?: continue
            if(head.cloudRevision!=upload.base || saved.base!=upload.base || saved.body!=upload.body) continue
            val copy=saved.collisionCopy
            if(copy==null) dao.putSyncHead(acceptedHead(head,saved,revision))
            else {
                check(revision==1L)
                val accepted=saved.copy(collisionCopy=copy.copy(acknowledged=true))
                cipher.selectGeneration(dao.state()?.keyGeneration.orEmpty())
                dao.putSyncHead(head.copy(pendingUpload=seal(accepted,"note-upload",scope + "/" + id)))
            }
            break
        }
    }

    internal suspend fun releaseRejectedUpload(scope: String, upload: PublishedUpload) = db.withTransaction {
        verify()
        val head = dao.syncHead(scope,upload.noteId) ?: return@withTransaction
        if (pending(head)?.body == upload.body) dao.putSyncHead(head.copy(pendingUpload=null))
    }

    internal suspend fun acknowledgePublishedNote(scope:String, upload:PublishedUpload, revision:Long) = db.withTransaction {
        verify()
        require(revision == Math.addExact(upload.base,1))
        val head = dao.syncHead(scope,upload.noteId) ?: return@withTransaction
        val frozen=pending(head) ?: return@withTransaction
        if (frozen.body == upload.body && head.cloudRevision <= revision)
            dao.putSyncHead(acceptedHead(head,frozen,revision))
    }

    /** A screen may have kept typing while sync changed the note ID. Match
     * only the same draft revision and the explicitly recorded old identity. */
    private fun NoteDraft.followMove(stored:NoteDraft):NoteDraft {
        if (note.id==stored.note.id) return this
        if (id!=stored.id || revision!=stored.revision || note.id!=stored.remappedFrom) throw NotesConflict()
        return copy(note=note.copy(id=stored.note.id),remappedFrom=stored.remappedFrom)
    }

    /** First persist the working draft. A stale note never prevents recovering the user's text. */
    suspend fun saveDraft(
        draft: NoteDraft,
        authored: NoteEdit? = null,
        editorBase: Note? = null,
    ): NoteDraft = db.withTransaction {
        verify()
        val current = dao.draft(draft.id) ?: throw NotesConflict()
        if (current.revision != draft.revision) throw NotesConflict()
        draft.note.content.validate()
        val previous = decode(current)
        val edit = if (previous.note.content == draft.note.content) edit(current) else authored ?: NoteEdit.now()
        val moved=draft.followMove(previous)
        // Sync projects labels into the durable draft without revising its text.
        // Apply only the editor's explicit membership changes to that newer set.
        val base = editorBase ?: moved.note.takeIf { it.content != previous.note.content }
        val requested = moved.note
        val merged = if (base == null) requested.tags else
            (previous.note.tags - (base.tags - requested.tags)) + (requested.tags - base.tags)
        val notebook = if (base?.notebook == requested.notebook) previous.note.notebook else requested.notebook
        val tags=merged.filterTo(mutableSetOf()) { labelLedger.read("label:$it")?.isNull("name")!=true }
        val book=notebook.takeUnless { labelLedger.read("label:$it")?.isNull("name")==true } ?: Note.INBOX
        moved.copy(note=moved.note.copy(tags=tags,notebook=book),revision = draft.revision + 1).also { writeDraft(it,edit) }
    }
    /** Keep the draft as the durable editor session, advanced to the committed note revision. */
    suspend fun commit(draft: NoteDraft, now: Long = System.currentTimeMillis(), creationScope:String?=null): NoteDraft = db.withTransaction {
        verify()
        val row = dao.draft(draft.id) ?: throw NotesConflict()
        val durable = decode(row)
        val submitted=draft.followMove(durable)
        // An incoming assignment can also land between saveDraft and commit.
        val currentDraft = submitted.copy(note = submitted.note.copy(
            tags = durable.note.tags, notebook = durable.note.notebook,
        ))
        if (durable != currentDraft) throw NotesConflict()
        val existing = dao.note(currentDraft.note.id)?.let { decode(it) }
        if ((existing?.revision ?: -1L) != currentDraft.baseRevision || existing?.deletedAt != null) throw NotesConflict()
        if (!currentDraft.note.content.meaningful && existing == null) return@withTransaction currentDraft
        // A peer can rearrange the collection while this editor holds a draft.
        val content = currentDraft.note.copy(order = existing?.order ?: Math.subtractExact(rankFloor(),1L))
        if (existing == content) return@withTransaction currentDraft
        if (existing?.content != content.content) content.content.requireEditableSize()
        val edit = edit(row)
        val committed = content.copy(revision = currentDraft.baseRevision + 1, updatedAt = edit?.utcMicros?.div(1000) ?: now)
        labelLedger.change(existing,committed)
        writeNote(committed,edit)
        if (existing == null && edit != null && creationScope != null && creationScope == row.creationScope &&
            (row.protected || committed.supportsPhotoOrPlainSync() || committed.content.images.isNotEmpty())) {
            dao.putSyncHead(NoteSyncHead(creationScope,committed.id,0,byteArrayOf()))
        }
        currentDraft.copy(note = committed, baseRevision = committed.revision, revision = currentDraft.revision + 1).also { writeDraft(it) }
    }
    suspend fun finishDraft(draft: NoteDraft) = db.withTransaction {
        verify(); val stored = dao.draft(draft.id)?.let { decode(it) } ?: return@withTransaction
        if (stored != draft.followMove(stored)) throw NotesConflict()
        val note = dao.note(stored.note.id)?.let { decode(it) }
        require((note == stored.note && stored.baseRevision == note.revision) || (note == null && !stored.note.content.meaningful)) { "Keep or save this draft before leaving" }
        dao.deleteDraft(draft.id)
    }
    suspend fun mutate(id: String, expected: Long, change: (Note) -> Note): Note = db.withTransaction {
        verify(); val current = dao.note(id)?.let { decode(it) } ?: throw NotesConflict()
        if (current.revision != expected) throw NotesConflict()
        change(current).also { require(it.id == id) }.copy(revision = expected + 1, updatedAt = System.currentTimeMillis()).also {
            labelLedger.change(current,it)
            if(it.copy(tags=current.tags,notebook=current.notebook,updatedAt=current.updatedAt,revision=current.revision)==current)
                rewriteWithoutContentEdit(requireNotNull(dao.note(id)),it)
            else writeNote(it, if (it.deletedAt != current.deletedAt || it.pinned != current.pinned) NoteEdit.now() else null)
        }
    }
    suspend fun batch(notes: List<Note>, change: (Note) -> Note): List<Note> = db.withTransaction {
        verify(); notes.map { mutate(it.id, it.revision, change) }
    }
    suspend fun undo(before: List<Note>, after: List<Note>) = db.withTransaction {
        require(before.size == after.size)
        before.zip(after).forEach { (old, updated) -> mutate(updated.id, updated.revision) { old } }
    }
    suspend fun removeLabel(id: String, destination: String = Note.INBOX) = db.withTransaction {
        verify(); require(id != Note.INBOX && id != destination)
        val label = labels().first { it.id == id }
        var offset = 0
        while (true) {
            val rows = dao.page(offset = offset); if (rows.isEmpty()) break
            rows.forEach { row ->
                val note = decode(row)
                if (note.notebook == id || id in note.tags) {
                    val next=note.copy(notebook=if(note.notebook==id) destination else note.notebook,tags=note.tags-id,revision=note.revision+1)
                    labelLedger.change(note,next)
                    rewriteWithoutContentEdit(row,next)
                }
            }
            offset += rows.size
        }
        dao.drafts().forEach { row ->
            val draft = decode(row)
            if (draft.note.notebook == id || id in draft.note.tags) writeDraft(draft.copy(note = draft.note.copy(notebook = if(draft.note.notebook == id) destination else draft.note.notebook, tags = draft.note.tags - id), revision = draft.revision + 1))
        }
        if (!label.tag) require(labels().any { it.id == destination && !it.tag })
        labelLedger.definition(label,deleted=true)
        dao.deleteLabel(id)
        if(preferences().notebook==id)preferences(preferences().copy(notebook=null))
    }
    /** Older builds allowed item locks. Preserve protection while adopting one module switch. */
    suspend fun normalizeLegacyProtection() = db.withTransaction {
        verify()
        if (!dao.hasProtectedContent()) return@withTransaction
        NotesSession.requireUnlocked()
        val state = requireNotNull(dao.state())
        if (!state.moduleLocked) {
            val prefs = preferences().copy(moduleLocked = true)
            rekeySyncMetadata(false, true)
            dao.putState(state.copy(payload = seal(prefs, "settings", "1"), moduleLocked = true))
        }
        rewriteProtectionRows(moduleLocked = true, adoptLegacyLocks = true)
    }

    private suspend fun rewriteProtectionRows(moduleLocked: Boolean, adoptLegacyLocks: Boolean) {
        var offset = 0
        while (true) {
            val rows = dao.page(offset = offset)
            if (rows.isEmpty()) break
            for (row in rows) {
                val itemLock = storedNote(row).protected
                val keepItemLock = itemLock && !adoptLegacyLocks
                if (row.protected == (moduleLocked || keepItemLock) && itemLock == keepItemLock) continue
                rewriteWithoutContentEdit(row, decode(row).copy(protected = keepItemLock))
            }
            offset += rows.size
        }
        for (row in dao.drafts()) {
            val itemLock = storedDraft(row).note.protected
            val keepItemLock = itemLock && !adoptLegacyLocks
            if (row.protected == (moduleLocked || keepItemLock) && itemLock == keepItemLock) continue
            val draft = decode(row)
            writeDraft(draft.copy(note = draft.note.copy(protected = keepItemLock)), edit(row), row.creationScope)
        }
    }
    private suspend fun applyRemotePurge(scope:String, source:Note, revision:Long, deletion:Pair<NoteEdit,String>? = null) {
        require(revision > 1)
        val row = dao.note(source.id) ?: return
        val head = dao.syncHead(scope,source.id)
        val current = decode(row)
        // A legacy publication file alone cannot claim a replaced local row.
        if (head == null && current != source) return
        if (head != null && head.cloudRevision >= revision) return
        if (row.protected) NotesSession.requireUnlocked()
        if (dao.headsFor(row.id).any { it.scope != scope }) throw NotesConflict()
        val drafts = dao.draftsFor(row.id)
        // Finish live typing before moving or removing its durable checkpoint.
        if (drafts.any { NoteEditorClaim.holds(it.id) }) throw NotesConflict()
        val dirty = head != null && !head.payloadHash.contentEquals(noteHash(row))
        val candidates = mutableListOf<Pair<Note,NoteEdit>>()
        if (dirty && current.deletedAt == null) {
            syncEdit(row,current)?.let { candidates += current to it }
        }
        for (record in drafts) {
            val draft = decode(record)
            if (draft.note.content != current.content) {
                val time = edit(record) ?: NoteEdit.fromSavedTime(draft.note.updatedAt,java.util.UUID.randomUUID().toString())
                candidates += draft.note to time
            }
        }
        val winner = candidates.maxWithOrNull(compareBy({ it.second.utcMicros }, { it.second.id }))
        if (winner != null && (deletion == null || winner.second.laterThan(deletion.first))) {
            val id = deletion?.second ?: java.util.UUID.randomUUID().toString()
            check(id != row.id && dao.note(id) == null && !dao.hasDraftFor(id))
            val copy = winner.first.copy(id=id,revision=0,deletedAt=null,updatedAt=winner.second.utcMicros/1000,
                order=Math.subtractExact(rankFloor(),1L))
            writeNote(copy,winner.second)
            labelLedger.change(null,copy)
            dao.putSyncHead(NoteSyncHead(scope,id,0,byteArrayOf()))
        }
        for (draft in drafts) dao.deleteDraft(draft.id)
        dao.delete(row.id)
    }

    internal suspend fun applyProtectedPurge(row:NoteDelivery, deletion:Pair<NoteEdit,String>?) = db.withTransaction {
        verify()
        if (dao.delivery(row.scope,row.noteId)!=row) return@withTransaction
        dao.note(row.noteId)?.let { applyRemotePurge(row.scope,decode(it),row.revision,deletion) }
    }

    internal suspend fun acceptNewerRemote(purge:NotePurge, remote:MergeNoteHead) = db.withTransaction {
        verify()
        val id = purge.noteId
        check(remote.note.id==id && dao.note(id)==null && dao.finishPurge(purge.scope,id,purge.operation)==1)
        writeNote(withReceivedLabels(remote.note.copy(revision=0)),remote.edit)
        dao.putSyncHead(NoteSyncHead(purge.scope,id,remote.revision,noteHash(requireNotNull(dao.note(id)))))
    }

    internal suspend fun expiryStillMatches(purge:NotePurge):Boolean = db.withTransaction {
        verify()
        val head=dao.syncHead(purge.scope,purge.noteId) ?: return@withTransaction false
        val row=dao.note(purge.noteId) ?: return@withTransaction false
        row.deletedAt!=null && row.deletedAt==purge.expiredBinTime && !dao.hasDraftFor(row.id) &&
            !row.protected && dao.state()?.moduleLocked!=true && matchesConfirmedHead(head,purge.base)
    }

    internal suspend fun finishExpiry(purge:NotePurge,revision:Long) = db.withTransaction {
        verify()
        dao.note(purge.noteId)?.let { applyRemotePurge(purge.scope,decode(it),revision) }
        dao.finishPurge(purge.scope,purge.noteId,purge.operation)
    }

    private suspend fun removePermanently(id:String) {
        val heads=dao.headsFor(id)
        if (heads.size>1 || heads.any { dao.mergeState(it.scope)?.safety!=null }) throw NotesConflict()
        for (head in heads) {
            if (head.cloudRevision > 0 || head.pendingUpload != null) {
                dao.purges(head.scope).singleOrNull { it.noteId==id && it.expiredBinTime!=null }?.let {
                    dao.finishPurge(it.scope,it.noteId,it.operation)
                }
                val creation = if (head.cloudRevision==0L)
                    org.json.JSONObject(requireNotNull(pending(head)).body).getString("operationId") else null
                val action = NoteEdit.now()
                dao.queuePurge(NotePurge(head.scope,id,head.cloudRevision,
                    java.util.UUID.randomUUID().toString(),creation,
                    actionMicros=action.utcMicros,actionId=action.id,replacement=java.util.UUID.randomUUID().toString()))
            }
        }
        dao.delete(id)
    }

    suspend fun cleanup(now: Long = System.currentTimeMillis()) = db.withTransaction {
        verify()
        for (id in dao.expiredNoteIds(now - 7L*24*60*60*1000, NotesSession.unlocked())) {
            val row = requireNotNull(dao.note(id))
            val note=decode(row)
            val heads=dao.headsFor(row.id)
            if (heads.isEmpty() || heads.all { it.cloudRevision==0L && it.pendingUpload==null }) {
                removePermanently(row.id)
                continue
            }
            // Keep the local version until a conditional delete succeeds. An offline
            // clock reaching day seven cannot delete a newer restoration on a peer.
            val head=heads.singleOrNull() ?: continue
            if (head.cloudRevision>0 && head.pendingUpload==null && note.content.images.isEmpty() && note.supportsPhotoOrPlainSync() &&
                dao.mergeState(head.scope)?.safety==null && !dao.purging(head.scope,row.id) &&
                matchesConfirmedHead(head,head.cloudRevision)) {
                val action = requireNotNull(syncEdit(row,note))
                dao.queuePurge(NotePurge(head.scope,row.id,head.cloudRevision,java.util.UUID.randomUUID().toString(),
                    expiredBinTime=note.deletedAt,actionMicros=action.utcMicros,actionId=action.id,
                    replacement=java.util.UUID.randomUUID().toString()))
            }
        }
    }
    internal suspend fun pendingOrder(group:String):NoteGroupOrder? {
        verify()
        return dao.orderIntent(group)?.let { open(it.payload,"note-order-intent",group,protected=dao.state()?.moduleLocked==true) }
    }

    internal suspend fun shareableOrder(scope:String, added:Note?, preparingProtected:Boolean=false):Map<String,List<String>> = db.withTransaction {
        verify()
        if (preparingProtected) NotesSession.requireUnlocked() else if (dao.state()?.moduleLocked==true) throw NotesLocked()
        data class Position(val id:String,val rank:Long,val pinned:Boolean)
        val visible=mutableListOf<Position>()
        var offset=0
        while(true) {
            val rows=if(preparingProtected) dao.scopedOrderPage(scope,offset)
                else dao.sharedActivePage(scope,offset)
            if(rows.isEmpty()) break
            for(row in rows) {
                if(row.id==added?.id) continue
                val note=storedNote(row)
                if(note.hasSupportedSyncContent()) visible+=Position(note.id,note.order,note.pinned)
            }
            offset+=rows.size
        }
        if(added!=null && added.deletedAt==null && added.hasSupportedSyncContent() && (preparingProtected || !added.protected)) {
            // The content packet may predate another drag of the same local card.
            val rank=dao.note(added.id)?.takeUnless { it.protected }?.let { decode(it).order } ?: added.order
            visible+=Position(added.id,rank,added.pinned)
        }
        visible.sortedWith(compareBy<Position>{ it.rank }.thenBy{ it.id })
            .groupBy({ if(it.pinned) "notes:pinned" else "notes:unpinned" },{ it.id })
    }
    internal suspend fun acceptGroupOrder(scope:String, orders:Map<String,NoteGroupOrder>) = db.withTransaction {
        verify()
        if(dao.state()?.moduleLocked==true) throw NotesLocked()
        applySharedOrders(scope,orders)
    }

    private suspend fun saveOrder(group:String,order:NoteGroupOrder) {
        dao.putOrderIntent(NoteOrderIntentRow(group,seal(order,"note-order-intent",group,protected=dao.state()?.moduleLocked==true)))
    }

    suspend fun reorder(notes: List<Note>, stamp:NoteEdit=NoteEdit.now()) = db.withTransaction {
        verify()
        require(notes.map { it.id }.distinct().size == notes.size)
        val groups=notes.groupBy { it.pinned }
        for ((pinned,groupNotes) in groups) {
            val before=groupNotes.sortedWith(compareBy<Note>{it.order}.thenBy{it.id})
            val eligible=groupNotes.filter { it.deletedAt==null && it.supportsPhotoOrPlainSync() }.map { it.id }
            if (before.map { it.id }!=groupNotes.map { it.id } && eligible.isNotEmpty() && dao.state()?.moduleLocked!=true) {
                saveOrder(if(pinned) "notes:pinned" else "notes:unpinned",NoteGroupOrder(eligible,stamp))
            }
        }
        notes.forEachIndexed { index,note ->
            val row=dao.note(note.id) ?: throw NotesConflict()
            val current=decode(row)
            if (current.revision!=note.revision) throw NotesConflict()
            if (current.order!=index.toLong()) {
                rewriteWithoutContentEdit(row, current.copy(order = index.toLong(), revision = Math.addExact(current.revision, 1)))
            }
        }
    }
    /** Confirmed group membership moves only the shared slots. Unknown IDs never create records. */
    private suspend fun applySharedOrders(scope:String, orders:Map<String,NoteGroupOrder>) {
        if (orders.isEmpty()) return
        val linked = dao.sharedActiveIds(scope).toSet()
        data class Slot(val id:String,val rank:Long,val pinned:Boolean,val shared:Boolean)
        val slots = mutableListOf<Slot>()
        var offset = 0
        while (true) {
            val rows=dao.page(offset=offset)
            if (rows.isEmpty()) break
            for (row in rows) {
                if (row.deletedAt!=null || (row.protected && !NotesSession.unlocked())) continue
                val note=decode(row)
                slots+=Slot(note.id,note.order,note.pinned,note.id in linked && note.supportsPhotoOrPlainSync())
            }
            offset+=rows.size
        }
        for ((group, order) in orders) {
            require(group=="notes:pinned" || group=="notes:unpinned")
            val pending = pendingOrder(group)
            if (pending?.edit?.isLaterThan(order.edit)==true) continue
            val local = slots.filter { it.pinned==(group=="notes:pinned") }
                .sortedWith(compareBy<Slot>{ it.rank }.thenBy{ it.id })
            val shared = local.filter { it.shared }.associateBy { it.id }
            val movable = order.members.mapNotNull(shared::get)
            val ids = movable.mapTo(mutableSetOf()) { it.id }
            val next = movable.iterator()
            val desired = local.map { if (it.id in ids) next.next() else it }
            if (desired!=local) {
                // Independent offline insertions can have the same numeric rank.
                // Give each occupied slot a distinct rank while retaining private rows in place.
                val tied=local.zipWithNext().any { (left,right) -> left.rank==right.rank }
                for ((index,slot) in desired.withIndex()) {
                    val rank=if (tied) index.toLong() else local[index].rank
                    if (slot.rank==rank) continue
                    val row=requireNotNull(dao.note(slot.id))
                    rewriteWithoutContentEdit(row, decode(row).copy(order = rank))
                }
            }
            if (pending!=null) dao.removeOrderIntent(group)
        }
    }

    // A local storage or ordering change reseals the row. Move only fingerprints that
    // matched the previous bytes, so a late receipt cannot acknowledge newer typing.
    private suspend fun rewriteWithoutContentEdit(row: NoteRow, current: Note) {
        writeNote(current, edit(row))
        val heads = dao.headsFor(current.id)
        if (heads.isEmpty()) return
        val oldHash = noteHash(row)
        val newHash = noteHash(requireNotNull(dao.note(current.id)))
        for(head in heads) {
            val frozen=pending(head)
            val firstMatches=frozen?.payloadHash?.contentEquals(oldHash)==true
            val nextMatches=frozen?.following?.payloadHash?.contentEquals(oldHash)==true
            val pendingBytes=if(frozen!=null && (firstMatches || nextMatches)) {
                val updated=frozen.copy(payloadHash=if(firstMatches) newHash else frozen.payloadHash,
                    following=if(nextMatches) frozen.following?.copy(payloadHash=newHash) else frozen.following)
                seal(updated,"note-upload",head.scope+"/"+current.id)
            } else head.pendingUpload
            dao.putSyncHead(head.copy(
                payloadHash=if(head.payloadHash.contentEquals(oldHash)) newHash else head.payloadHash,
                pendingUpload=pendingBytes))
        }
    }

    suspend fun purge(note: Note) = db.withTransaction {
        verify(); val current = dao.note(note.id)?.let { decode(it) } ?: return@withTransaction
        if (current.revision != note.revision) throw NotesConflict()
        require(current.deletedAt != null)
        require(dao.drafts().none { it.noteId == note.id }) { "Finish editing before deleting this note" }
        removePermanently(note.id)
    }
    suspend fun snapshot(): NotesSnapshot = db.withTransaction {
        verify(); val notes = mutableListOf<Note>(); var offset = 0
        while (true) { val rows = dao.page(offset = offset); if(rows.isEmpty()) break; notes += rows.map { decode(it) }; offset += rows.size }
        NotesSnapshot(notes = notes, drafts = dao.drafts().map { decode(it) }, labels = labels(), preferences = preferences())
    }
    suspend fun replace(snapshot: NotesSnapshot, rotateKey:Boolean=false) = db.withTransaction {
        verify(); snapshot.validate()
        if(snapshot.preferences.moduleLocked || snapshot.notes.any { it.protected } || snapshot.drafts.any { it.note.protected }) NotesSession.requireUnlocked()
        val keyGeneration=if(rotateKey)java.util.UUID.randomUUID().toString() else dao.state()?.keyGeneration.orEmpty()
        cipher.selectGeneration(keyGeneration)
        dao.clearLabelActions()
        dao.clearDiscoveries(); dao.clearOrderIntents(); dao.clearMerge(); dao.clearNotes(); dao.clearDrafts(); dao.clearLabels()
        dao.putState(NotesStateRow(payload = seal(snapshot.preferences, "settings", "1"), generation = dao.state()?.generation ?: 0, moduleLocked = snapshot.preferences.moduleLocked, keyGeneration=keyGeneration))
        snapshot.labels.forEach { putLabel(it) }
        snapshot.notes.forEach { writeNote(it) }; snapshot.drafts.forEach { writeDraft(it) }
        val next = (dao.state()?.generation ?: 0) + 1
        dao.putState(requireNotNull(dao.state()).copy(generation = next))
        // Existing editor stores deliberately remain stale after a replacement.
    }
}

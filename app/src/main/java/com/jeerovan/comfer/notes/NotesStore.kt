package com.jeerovan.comfer.notes

import androidx.room.withTransaction
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

internal data class PublishedNoteChange(val source: Note, val revision: Long, val remote: Note?, val edit: NoteEdit? = null, val operation:String? = null)

@kotlinx.serialization.Serializable
internal data class PublishedUpload(val noteId:String, val base:Long, val payloadHash:ByteArray, val body:String)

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
    }
    private fun storedDraft(row: NoteDraftRow): NoteDraft = open<NoteDraft>(row.payload, "draft", row.id, row.revision, row.protected).also {
        check(it.id == row.id && it.revision == row.revision && it.note.id == row.noteId)
    }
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
    /** Re-encrypt old authenticated-key payloads without changing IDs, revisions or content. */
    suspend fun upgradeProtectedContent() = db.withTransaction {
        verify()
        var offset = 0
        while (true) {
            val rows = dao.page(offset = offset)
            if (rows.isEmpty()) break
            rows.filter { cipher.needsSessionUpgrade(it.payload, it.protected) }.forEach { row ->
                writeNote(decode(row), edit(row))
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
        val snapshot = if (previous.moduleLocked != value.moduleLocked) snapshot() else null
        if (snapshot != null) rekeySyncMetadata(previous.moduleLocked, value.moduleLocked)
        dao.putState(requireNotNull(dao.state()).copy(payload = seal(value.copy(sort="manual"), "settings", "1"), moduleLocked = value.moduleLocked))
        snapshot?.notes?.forEach { note -> writeNote(note, dao.note(note.id)?.let { edit(it) }) }
        snapshot?.drafts?.forEach { draft -> writeDraft(draft, dao.draft(draft.id)?.let { edit(it) }) }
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
        putLabel(value.copy(name = value.name.trim()))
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
            val received = head.note.copy(order=positions[head.note.id] ?: head.note.order,revision=old?.let { Math.addExact(it.revision,1) } ?: 0)
            writeNote(received,head.edit)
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
    private suspend fun moveIndependentCreation(scope:String, id:String, rejected:PublishedUpload?):String {
        val row=dao.note(id)
        val heads=dao.headsFor(id)
        val drafts=dao.drafts().filter { it.noteId==id }
        if (row==null) {
            if (heads.isNotEmpty() || rejected!=null || drafts.isEmpty()) throw NotesConflict()
        } else {
            val head=heads.singleOrNull() ?: throw NotesConflict()
            if (row.protected || head.scope!=scope || head.cloudRevision!=0L ||
                pending(head)?.body != rejected?.body) throw NotesConflict()
        }
        val next=java.util.UUID.randomUUID().toString()
        check(dao.note(next)==null && !dao.hasDraftFor(next) && !dao.purging(scope,next))
        if (row!=null) {
            val local=decode(row)
            if (!local.supportsPhotoOrPlainSync() && local.content.images.isEmpty()) throw UnsupportedNotesMerge()
            writeNote(local.copy(id=next),edit(row))
            dao.putSyncHead(NoteSyncHead(scope,next,0,byteArrayOf()))
        }
        for (entry in drafts) {
            if (entry.protected || (row==null && entry.creationScope!=scope)) throw NotesConflict()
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
            writeNote(remote.note.copy(revision=0),remote.edit)
            dao.putSyncHead(NoteSyncHead(scope,upload.noteId,remote.revision,noteHash(requireNotNull(dao.note(upload.noteId)))))
        }
        next
    }

    /** Atomically associate genuinely unseen records and checkpoint only this enrolled installation. */
    internal suspend fun discoverNotes(previous: NoteMergeRow, next: String?, heads: List<MergeNoteHead>, removed:Map<String,Long> = emptyMap(),
        orders: Map<String,NoteGroupOrder> = emptyMap()) = db.withTransaction {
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
            writeNote(note.copy(revision=0),remote.edit)
            val row=requireNotNull(dao.note(note.id))
            dao.putSyncHead(NoteSyncHead(current.scope,note.id,remote.revision,noteHash(row)))
        }
        for ((id,revision) in removed) {
            val linked=dao.syncHead(current.scope,id) ?: continue
            if (linked.cloudRevision>0) dao.note(id)?.let { applyRemotePurge(current.scope,decode(it),revision) }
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
                head.cloudRevision!=remote.revision || remote.note.copy(revision=local.revision,order=local.order)!=local ||
                remote.edit!=edit(row)) throw NotesConflict()
        }
        dao.finishMerge(scope,device)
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
                if (draft.baseRevision < 0 && !protected) creationScope ?: previous?.creationScope else null))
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

    internal suspend fun reconcilePublishedNotes(scope:String, changes:List<PublishedNoteChange>,
        orders:Map<String,NoteGroupOrder> = emptyMap(), allowPhotos:Boolean=false, allowFormatting:Boolean=false, freeze:((Note,NoteEdit,Long)->String?)?): List<PublishedUpload> = db.withTransaction {
        verify()
        if (dao.state()?.moduleLocked == true) return@withTransaction emptyList()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val uploads = mutableListOf<PublishedUpload>()
        for ((source, revision, remote, remoteEdit, operation) in changes) {
            if (remote == null) {
                applyRemotePurge(scope,source,revision)
                continue
            }
            require(source.id == remote.id && revision > 0)
            val row = dao.note(source.id) ?: continue
            if (row.protected) continue
            var head = dao.syncHead(scope,row.id)
            if (head != null && head.cloudRevision > revision) continue
            val current = decode(row)
            if (!current.supportsPhotoOrPlainSync()) continue
            // A content edit keeps its occupied slot within a shared order group.
            val effectiveOrder = if (head != null && current.pinned == remote.pinned) current.order else remote.order
            val updated = remote.copy(revision=current.revision, order=effectiveOrder)
            val frozen = head?.let(::pending)
            // A signed read can acknowledge our exact operation after its reply was lost.
            // Compare later typing against that accepted base, even after a clock correction.
            if (frozen != null && operation != null && revision == Math.addExact(frozen.base,1) &&
                org.json.JSONObject(frozen.body).getString("operationId") == operation) {
                head = requireNotNull(head).copy(cloudRevision=revision,payloadHash=frozen.payloadHash,pendingUpload=null)
                dao.putSyncHead(head)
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
            if(parked.any { it.protected || NoteEditorClaim.holds(it.id) }) continue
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

    internal suspend fun freezeNewPublication(scope:String, id:String, allowPhotos:Boolean=false, allowFormatting:Boolean=false, freeze:(Note,NoteEdit)->String?):PublishedUpload? =
        db.withTransaction {
            verify()
            if (dao.state()?.moduleLocked == true) return@withTransaction null
            val head = dao.syncHead(scope,id)?.takeIf { it.cloudRevision == 0L } ?: return@withTransaction null
            val row = dao.note(id)?.takeUnless { it.protected } ?: return@withTransaction null
            val note = if(allowPhotos) decode(row) else storedNote(row)
            if (!note.supportsPhotoOrPlainSync()) return@withTransaction null
            pending(head)?.let { return@withTransaction it }
            if ((!allowPhotos && note.content.images.isNotEmpty()) ||
                (!allowFormatting && note.content.marks.isNotEmpty())) return@withTransaction null
            val stamp = edit(row) ?: return@withTransaction null
            val body = freeze(note,stamp) ?: return@withTransaction null
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(row.payload)
            val upload = PublishedUpload(id,0,hash,body)
            dao.putSyncHead(head.copy(pendingUpload=seal(upload,"note-upload",scope + "/" + id)))
            upload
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
            dao.putSyncHead(head.copy(cloudRevision=revision,payloadHash=frozen.payloadHash,pendingUpload=null))
    }

    /** A screen may have kept typing while sync changed the note ID. Match
     * only the same draft revision and the explicitly recorded old identity. */
    private fun NoteDraft.followMove(stored:NoteDraft):NoteDraft {
        if (note.id==stored.note.id) return this
        if (id!=stored.id || revision!=stored.revision || note.id!=stored.remappedFrom) throw NotesConflict()
        return copy(note=note.copy(id=stored.note.id),remappedFrom=stored.remappedFrom)
    }

    /** First persist the working draft. A stale note never prevents recovering the user's text. */
    suspend fun saveDraft(draft: NoteDraft, authored: NoteEdit? = null): NoteDraft = db.withTransaction {
        verify()
        val current = dao.draft(draft.id) ?: throw NotesConflict()
        if (current.revision != draft.revision) throw NotesConflict()
        draft.note.content.validate()
        val previous = decode(current)
        val edit = if (previous.note.content == draft.note.content) edit(current) else authored ?: NoteEdit.now()
        draft.followMove(previous).copy(revision = draft.revision + 1).also { writeDraft(it,edit) }
    }
    /** Keep the draft as the durable editor session, advanced to the committed note revision. */
    suspend fun commit(draft: NoteDraft, now: Long = System.currentTimeMillis(), creationScope:String?=null): NoteDraft = db.withTransaction {
        verify()
        val row = dao.draft(draft.id) ?: throw NotesConflict()
        val durable = decode(row)
        val currentDraft=draft.followMove(durable)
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
        writeNote(committed,edit)
        if (existing == null && edit != null && creationScope != null && creationScope == row.creationScope &&
            !row.protected && (committed.supportsPhotoOrPlainSync() || committed.content.images.isNotEmpty())) {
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
            writeNote(it, if (it.deletedAt != current.deletedAt || it.pinned != current.pinned) NoteEdit.now() else null)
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
                if (note.notebook == id || id in note.tags) writeNote(note.copy(notebook = if(note.notebook == id) destination else note.notebook, tags = note.tags - id, revision = note.revision + 1))
            }
            offset += rows.size
        }
        dao.drafts().forEach { row ->
            val draft = decode(row)
            if (draft.note.notebook == id || id in draft.note.tags) writeDraft(draft.copy(note = draft.note.copy(notebook = if(draft.note.notebook == id) destination else draft.note.notebook, tags = draft.note.tags - id), revision = draft.revision + 1))
        }
        if (!label.tag) require(labels().any { it.id == destination && !it.tag })
        dao.deleteLabel(id)
        if(preferences().notebook==id)preferences(preferences().copy(notebook=null))
    }
    /** Older builds allowed item locks. Preserve protection while adopting one module switch. */
    suspend fun normalizeLegacyProtection() = db.withTransaction {
        verify()
        if (!dao.hasProtectedContent()) return@withTransaction
        NotesSession.requireUnlocked()
        val snapshot=snapshot()
        val prefs=preferences().copy(moduleLocked=true)
        val state=dao.state()!!
        if (!state.moduleLocked) rekeySyncMetadata(false, true)
        dao.putState(state.copy(payload=seal(prefs,"settings","1"),moduleLocked=true))
        snapshot.notes.forEach { note ->
            val authored = edit(requireNotNull(dao.note(note.id)))
            writeNote(note.copy(protected=false), authored)
        }
        snapshot.drafts.forEach { draft ->
            val authored = edit(requireNotNull(dao.draft(draft.id)))
            writeDraft(draft.copy(note=draft.note.copy(protected=false)), authored)
        }
    }
    private suspend fun applyRemotePurge(scope:String, source:Note, revision:Long) {
        require(revision > 1)
        val row = dao.note(source.id) ?: return
        val head = dao.syncHead(scope,source.id)
        val current = decode(row)
        // A legacy publication file alone cannot claim a replaced local row.
        if (head == null && current != source) return
        if (head != null && head.cloudRevision >= revision) return
        if (row.protected || dao.headsFor(row.id).any { it.scope != scope }) throw NotesConflict()
        val drafts = dao.drafts().filter { it.noteId == row.id }
        val dirty = head != null && !head.payloadHash.contentEquals(noteHash(row))
        fun detached(note:Note) = note.copy(id=java.util.UUID.randomUUID().toString(),revision=0,deletedAt=null)
        var savedContent = false
        for (record in drafts) {
            val draft = decode(record)
            if (draft.note.content != current.content || dirty) {
                writeDraft(draft.copy(note=detached(draft.note),baseRevision=-1,
                    revision=Math.addExact(draft.revision,1)),edit(record))
                if (draft.note.content == current.content) savedContent=true
            } else dao.deleteDraft(record.id)
        }
        if (dirty && !savedContent) writeDraft(NoteDraft(note=detached(current)),edit(row))
        dao.delete(row.id)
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
                dao.queuePurge(NotePurge(head.scope,id,head.cloudRevision,
                    java.util.UUID.randomUUID().toString(),creation))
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
                dao.queuePurge(NotePurge(head.scope,row.id,head.cloudRevision,java.util.UUID.randomUUID().toString(),
                    expiredBinTime=note.deletedAt))
            }
        }
    }
    internal suspend fun pendingOrder(group:String):NoteGroupOrder? {
        verify()
        return dao.orderIntent(group)?.let { open(it.payload,"note-order-intent",group,protected=dao.state()?.moduleLocked==true) }
    }

    internal suspend fun shareableOrder(scope:String, added:Note?):Map<String,List<String>> = db.withTransaction {
        verify()
        if (dao.state()?.moduleLocked==true) throw NotesLocked()
        data class Position(val id:String,val rank:Long,val pinned:Boolean)
        val visible=mutableListOf<Position>()
        var offset=0
        while(true) {
            val rows=dao.sharedActivePage(scope,offset)
            if(rows.isEmpty()) break
            for(row in rows) {
                if(row.id==added?.id) continue
                val note=decode(row)
                if(note.supportsPhotoOrPlainSync()) visible+=Position(note.id,note.order,note.pinned)
            }
            offset+=rows.size
        }
        if(added!=null && added.deletedAt==null && added.supportsPhotoOrPlainSync()) {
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
                writeRank(row, current, index.toLong(), Math.addExact(current.revision,1))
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
                    writeRank(row,decode(row),rank,row.revision)
                }
            }
            if (pending!=null) dao.removeOrderIntent(group)
        }
    }

    private suspend fun writeRank(row:NoteRow, current:Note, rank:Long, revision:Long) {
        val oldHash=noteHash(row)
        writeNote(current.copy(order=rank,revision=revision),edit(row))
        val newHash=noteHash(requireNotNull(dao.note(current.id)))
        for(head in dao.headsFor(current.id)) {
            val frozen=pending(head)
            val pendingBytes=if(frozen!=null && frozen.payloadHash.contentEquals(oldHash))
                seal(frozen.copy(payloadHash=newHash),"note-upload",head.scope+"/"+current.id) else head.pendingUpload
            dao.putSyncHead(head.copy(
                payloadHash=if(head.payloadHash.contentEquals(oldHash)) newHash else head.payloadHash,
                pendingUpload=pendingBytes))
        }
    }

    suspend fun purge(note: Note) = db.withTransaction {
        verify(); val current = dao.note(note.id)?.let { decode(it) } ?: return@withTransaction
        if (current.revision != note.revision) throw NotesConflict()
        require(current.deletedAt != null)
        require(dao.drafts().none { it.noteId == note.id }) { "Resolve the recovered draft before permanent deletion" }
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
        dao.clearOrderIntents(); dao.clearMerge(); dao.clearNotes(); dao.clearDrafts(); dao.clearLabels()
        dao.putState(NotesStateRow(payload = seal(snapshot.preferences, "settings", "1"), generation = dao.state()?.generation ?: 0, moduleLocked = snapshot.preferences.moduleLocked, keyGeneration=keyGeneration))
        snapshot.labels.forEach { putLabel(it) }
        snapshot.notes.forEach { writeNote(it) }; snapshot.drafts.forEach { writeDraft(it) }
        val next = (dao.state()?.generation ?: 0) + 1
        dao.putState(requireNotNull(dao.state()).copy(generation = next))
        // Existing editor stores deliberately remain stale after a replacement.
    }
}

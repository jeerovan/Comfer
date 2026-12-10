package com.jeerovan.comfer

import androidx.room.withTransaction
import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.jeerovan.comfer.notes.*
import com.jeerovan.comfer.journals.*
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

internal enum class EnrollmentStep { New, Recover, Billing, Renew, Linked }
internal data class EnrollmentScope(val owner: String, val account: String, val generation: String, val root: JSONObject?, val covered: Boolean = true, val deviceDirectory: Boolean = false) {
    var ownerProof: Boolean? = null
}
internal class WrongRecoveryWords : Exception()

internal class LauncherEnrollment(
    private val context: Context,
    private val account: PlayBillingAccount,
    private val stopReportedProcess: () -> Unit = { android.os.Process.killProcess(android.os.Process.myPid()) },
) {
    @Volatile private var formatProtocol: Boolean?=null
    @Volatile private var payloadProtocol: Boolean?=null
    private val c = EnrollmentCrypto
    private val dictionary by lazy {
        context.assets.open("sync/bip39-english.txt").bufferedReader().use { it.readLines() }
    }
    private fun slot(s: EnrollmentScope) = "comfer.enrollment.v1." + c.hex(c.tuple(account.origin, account.issuer, s.owner, s.account, s.generation))
    private fun file(s: EnrollmentScope) = BillingSessionFile(context,slot(s),slot(s))
    private fun reviewSlot(owner: String) = "comfer.enrollment.review.v1." + c.hex(c.tuple(account.origin,account.issuer,owner))
    private fun reviewStore(s: EnrollmentScope) = BillingSessionFile(context, reviewSlot(s.owner),reviewSlot(s.owner))
    private fun reviewScope(s: EnrollmentScope) = if(s.root==null) (if(s.covered) "first/${s.account}/${s.generation}" else "first") else
        s.account + "/" + s.generation + "/" + s.root.getString("ownershipPublicKey")
    private fun draft(s: EnrollmentScope) = reviewStore(s).read()?.takeIf { it.getString("scope")==reviewScope(s) || (s.covered && s.root==null && it.getString("scope")=="first") }
    private fun saveDraft(s: EnrollmentScope,raw: ByteArray,confirmed: Boolean) {
        reviewStore(s).write(JSONObject().put("scope",reviewScope(s)).put("entropy",c.encode(raw)).put("confirmed",confirmed))
    }
    suspend fun acknowledge(s: EnrollmentScope,phrase: String) = withContext(Dispatchers.IO) {
        val raw = try { c.entropy(phrase,dictionary) } catch (_: IllegalArgumentException) { throw WrongRecoveryWords() }
        try {
            if(s.root != null) {
                val owner=c.derive(raw,s.account,"ownership-sign")
                try { if(c.publicKey(owner)!=s.root.getString("ownershipPublicKey")) throw WrongRecoveryWords() }
                finally { owner.fill(0) }
                if(s.covered) {
                    val wrap=c.derive(raw,s.account,"recovery-wrap")
                    try {
                        val (master,identity)=c.unlock(s.account,s.generation,s.root,wrap)
                        master.fill(0); identity.fill(0)
                    } finally { wrap.fill(0) }
                }
            } else {
                val saved=if(s.covered) file(s).read()?.optString("pendingEntropy") else draft(s)?.optString("entropy")
                if(saved!=c.encode(raw)) throw WrongRecoveryWords()
            }
            saveDraft(s,raw,true)
        } finally { raw.fill(0) }
    }
    suspend fun registerReviewed(s: EnrollmentScope) = withContext(Dispatchers.IO) {
        check(s.covered)
        val saved=requireNotNull(draft(s))
        check(saved.getBoolean("confirmed"))
        val raw=c.decode(saved.getString("entropy"),32)
        try { confirm(s,c.words(raw,dictionary)); reviewStore(s).clear() }
        finally { raw.fill(0) }
    }
    suspend fun newWords(s: EnrollmentScope): String = withContext(Dispatchers.IO) {
        RandomAccessFile(File(context.noBackupFilesDir,slot(s)+".lock"),"rw").use { lockFile ->
            lockFile.channel.tryLock().use { lock ->
                checkNotNull(lock)
                val earlier=draft(s)?.optString("entropy")
                if (!s.covered) {
                    check(s.root == null)
                    val raw=earlier?.let { c.decode(it,32) } ?: c.fresh()
                    try { saveDraft(s,raw,false); return@withContext c.words(raw,dictionary) } finally { raw.fill(0) }
                }
                val store = file(s)
                val pending = store.read()
                check(pending?.optBoolean("active") != true)
                if (pending != null && pending.has("pendingEntropy")) {
                    val raw = c.decode(pending.getString("pendingEntropy"),32)
                    try { return@withContext c.words(raw,dictionary) } finally { raw.fill(0) }
                }
                check(pending == null && s.root == null)
                val raw = earlier?.let { c.decode(it,32) } ?: c.fresh()
                val seed = c.fresh()
                val owner = c.derive(raw,s.account,"ownership-sign")
                val wrap = c.derive(raw,s.account,"recovery-wrap")
                try {
                    val root = c.root(s.account,s.generation,c.publicKey(owner),wrap)
                    store.write(JSONObject().put("active",false).put("id",UUID.randomUUID().toString())
                        .put("seed",c.encode(seed)).put("proposal",root).put("pendingEntropy",c.encode(raw)))
                    c.words(raw,dictionary)
                } finally { raw.fill(0); seed.fill(0); owner.fill(0); wrap.fill(0) }
            }
        }
    }
    private fun deviceProfile(): JSONObject {
        val raw = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"
        val clean = raw.replace(Regex("""[\p{Cc}\p{Cf}\p{Z}\s]+"""), " ").trim()
        val limited = clean.take(80).trimEnd { it.isHighSurrogate() || it.isWhitespace() }
        return JSONObject().put("platform","android").put("name",limited.ifBlank { "Android device" })
    }

    data class NamedDevice(val id: String, val name: String?, val current: Boolean)

    suspend fun devices(s: EnrollmentScope): List<NamedDevice> = withContext(Dispatchers.IO) {
        check(s.deviceDirectory)
        val grant = requireNotNull(file(s).read())
        check(grant.getBoolean("active"))
        val id = grant.getString("id")
        val seed = c.decode(grant.getString("seed"),32)
        try {
            val rows = mutableListOf<NamedDevice>()
            var after: String? = null
            do {
                val body = JSONObject().put("version",1).put("generation",s.generation).put("after",after)
                val page = signed(s,"devices/directory",body,id,seed,null)
                check(page.getInt("version")==1)
                val devices = page.getJSONArray("devices")
                for (index in 0 until devices.length()) {
                    val device = devices.getJSONObject(index)
                    val deviceId = device.getString("id")
                    check(UUID.fromString(deviceId).toString()==deviceId && (rows.isEmpty() || rows.last().id < deviceId))
                    rows.add(NamedDevice(deviceId,if (device.isNull("name")) null else device.getString("name"), deviceId==id))
                }
                after = if (page.isNull("next")) null else page.getString("next")
                check(after == null || (devices.length()>0 && rows.last().id==after))
            } while (after != null)
            rows
        } finally { seed.fill(0) }
    }

    private fun membership(s: EnrollmentScope, id: String, seed: ByteArray, ownership: ByteArray? = null,
                           onProof: (Boolean?) -> Unit = {}): String {
        val reply = try {
            val body = JSONObject().put("version",1).put("generation",s.generation)
            if (s.deviceDirectory) body.put("profile",deviceProfile())
            signed(s,"devices/membership",body,id,seed,ownership)
        } catch (error: BillingResponse) {
            if (error.status == 404 && error.reason == "not_found") return "legacy"
            throw error
        }
        check(reply.get("version") == 1 && reply.getString("accountId") == s.account &&
            reply.getString("generation") == s.generation && reply.getString("deviceId") == id)
        return when (val status = reply.getString("status")) {
            "active" -> { onProof(reply.opt("ownerProof") as? Boolean); status }
            "removed" -> status
            "lost_or_stolen" -> {
                val epoch = reply.get("lossEpoch")
                check(epoch is Int && epoch > 0)
                check(file(s).read()?.getString("id") == id)
                val digest = c.hex(c.tuple(slot(s), id))
                synchronized(InstallationLossWatch) {
                    val store = file(s)
                    val saved = requireNotNull(store.read())
                    check(saved.getString("id") == id)
                    val shouldStop = UnassignedLoss.record(context, digest)
                    if (saved.remove("ownerSigningSeed") != null) store.write(saved)
                    if (shouldStop) stopReportedProcess()
                }
                throw BillingResponse(403,"device_reported_lost")
            }
            else -> error("Unrecognized device membership")
        }
    }

    private fun checkSavedGrant(s: EnrollmentScope, local: JSONObject): EnrollmentStep {
        val seed = c.decode(local.getString("seed"),32)
        try {
            val id = local.getString("id")
            val ownership = local.optString("ownerSigningSeed").takeIf { it.isNotEmpty() }?.let { c.decode(it,32) }
            val status = try { membership(s,id,seed,ownership) { s.ownerProof = it } }
                         finally { ownership?.fill(0) }
            when (status) {
                "removed" -> {
                    RandomAccessFile(File(context.noBackupFilesDir,slot(s)+".lock"),"rw").use { guard ->
                        guard.channel.tryLock().use { lock ->
                            checkNotNull(lock)
                            replaceRevokedGrant(s,local)
                        }
                    }
                    return EnrollmentStep.Recover
                }
                "legacy" -> if (s.covered) {
                    signed(s,"sync/receipts",JSONObject().put("version",1).put("generation",s.generation)
                        .put("operationIds",JSONArray()),id,seed,null)
                }
            }
            if (status == "active" || s.covered) InstallationLossWatch.remember(context,account.origin,s,slot(s),id,seed)
            return if (s.covered) EnrollmentStep.Linked else EnrollmentStep.Renew
        } finally { seed.fill(0) }
    }

    suspend fun prepare(): Pair<EnrollmentScope,EnrollmentStep> = withContext(Dispatchers.IO) {
        val (owner,result) = try {
            account.enrollmentRequest("enrollment/prepare",JSONObject().put("version",1))
        } catch (e: BillingResponse) {
            if (e.status!=403 || e.reason!="access_denied") throw e
            val (subject,preview)=account.enrollmentRequest("enrollment/inspect",JSONObject().put("version",1))
            check(preview.getInt("version")==1 && preview.has("recovery"))
            val root=preview.optJSONObject("recovery")
            val s=EnrollmentScope(subject,root?.getString("accountId").orEmpty(),root?.getString("generation").orEmpty(),root,false,preview.optBoolean("deviceDirectory"))
            val local = if (root != null) file(s).read() else null
            return@withContext s to when {
                local?.optBoolean("active") == true -> checkSavedGrant(s,local)
                draft(s)?.optBoolean("confirmed")==true -> EnrollmentStep.Billing
                root==null -> EnrollmentStep.New
                else -> EnrollmentStep.Recover
            }
        }
        check(result.getInt("version")==1 && result.has("root"))
        val scope = EnrollmentScope(owner,result.getString("accountId"),result.getString("generation"),result.optJSONObject("root"),deviceDirectory=result.optBoolean("deviceDirectory"))
        val local = file(scope).read()
        val step = when {
            local?.optBoolean("active") == true -> checkSavedGrant(scope,local)
            draft(scope)?.optBoolean("confirmed")==true -> EnrollmentStep.Billing
            local?.has("pendingEntropy") == true && (scope.root == null ||
                scope.root.getString("ownershipPublicKey")==local.optJSONObject("proposal")?.optString("ownershipPublicKey")) -> EnrollmentStep.New
            scope.root != null || local?.has("proposal") == true -> EnrollmentStep.Recover
            else -> EnrollmentStep.New
        }
        scope to step
    }
    /** Accepts one already-associated, newly committed note. Initial workspace merge owns selection. */
    suspend fun publishNewPlainNote(s: EnrollmentScope, note: com.jeerovan.comfer.notes.Note,
                                    mutation: String): String = withContext(Dispatchers.IO) {
        require(note.supportsPlainSync())
        require(s.covered && UUID.fromString(mutation).toString() == mutation)
        val local = checkNotNull(file(s).read())
        check(local.getBoolean("active"))
        val name = slot(s) + ".note." + mutation
        val frozen = BillingSessionFile(context, name, slot(s))
        val (record, retry) = RandomAccessFile(File(context.noBackupFilesDir, slot(s) + ".lock"), "rw").use { lockFile ->
            lockFile.channel.tryLock().use { lock ->
                checkNotNull(lock)
                frozen.read()?.let { it to true } ?: run {
                    val master = c.decode(local.getString("master"), 32)
                    val identity = c.decode(local.getString("identity"), 32)
                    try {
                        val operation = UUID.randomUUID().toString()
                        val notes = com.jeerovan.comfer.notes.NotesStore(com.jeerovan.comfer.notes.NotesDatabase.get(context))
                        val stamp = notes.publicationEdit(note)
                        val member = c.newNoteMember(s, note, mutation, operation, master, identity, stamp)
                        val body = JSONObject().put("version", 1).put("generation", s.generation)
                            .put("operationId", operation).put("members", JSONArray().put(member))
                        JSONObject().put("sourceId", note.id).put("body", body.toString()).also(frozen::write) to false
                    } finally { master.fill(0); identity.fill(0) }
                }
            }
        }
        check(record.getString("sourceId") == note.id)
        val body = JSONObject(record.getString("body"))
        val seed = c.decode(local.getString("seed"), 32)
        try {
            val operation = body.getString("operationId")
            val id = local.getString("id")
            val known = if (retry) {
                val query = JSONObject().put("version",1).put("generation",s.generation)
                    .put("operationIds",JSONArray().put(operation))
                val reply = signed(s,"sync/receipts",query,id,seed,null)
                check(reply.getInt("version") == 1)
                val receipts = reply.getJSONArray("receipts")
                check(receipts.length() <= 1)
                if (receipts.length() == 0) null else receipts.getJSONObject(0)
            } else null
            val receipt = known ?: signed(s,"sync/operations",body,id,seed,null)
            check(receipt.getInt("version") == 1 && receipt.getString("operationId") == operation)
            val members = receipt.getJSONArray("members")
            check(members.length() == 1)
            val accepted = members.getJSONObject(0)
            check(accepted.getString("kind") == "note" && accepted.getString("revision") == "1" &&
                accepted.getString("id") == body.getJSONArray("members").getJSONObject(0).getString("id"))
            operation
        } finally { seed.fill(0) }
    }

    private fun notesStore() = NotesStore(NotesDatabase.get(context))

    suspend fun reviewExistingNotes(s:EnrollmentScope, visible:()->Boolean):LauncherNotesReview =
        withContext(Dispatchers.IO) { noteSyncMutex.withLock {
            val owner=requireNotNull(account.localOwner())
            check(owner.first==s.owner && s.covered && visible())
            val slot=slot(s)
            val grant=requireNotNull(file(s).read()).also { check(it.getBoolean("active")) }
            val device=grant.getString("id")
            val notes=notesStore()
            notes.initialize()
            notes.dao.mergeState(slot)?.let { throw NotesMergeAlreadyAccepted(it.safety==null) }
            val source=notes.mergeSource(slot)
            val localIds=source.notes.mapTo(mutableSetOf()) { it.id } + source.heldPhotos.keys
            for (entry in context.noBackupFilesDir.listFiles().orEmpty()) {
                val fileSlot=entry.name.substringBefore(".note.")
                if (!fileSlot.startsWith("comfer.enrollment.v1.") || fileSlot==entry.name ||
                    !canonicalNoteId(entry.name.substringAfter(".note."))) continue
                val link=requireNotNull(BillingSessionFile(context,entry.name,fileSlot).read())
                val id=link.getString("sourceId")
                if (id in localIds && (fileSlot!=slot || id !in source.linked)) throw NotesConflict()
            }
            val seed=c.decode(grant.getString("seed"),32)
            val master=c.decode(grant.getString("master"),32)
            val identity=c.decode(grant.getString("identity"),32)
            try {
                fun guard() {
                    check(visible() && account.localOwner()==owner && creationScope()==slot)
                }
                val reader=LauncherNoteSnapshot(s,master,identity) { path,body ->
                    guard()
                    signed(s,path,body,device,seed,null)
                }
                reader.withPhotos(photoReader(s,device,seed,master,::guard),payloadTransfers(s,device,seed,::guard)::read).review(slot,device,owner,source).also {
                    guard()
                    if(notes.mergeSource(slot)!=source) throw NotesConflict()
                }
            } finally { seed.fill(0); master.fill(0); identity.fill(0) }
        } }

    suspend fun confirmExistingNotes(s:EnrollmentScope, review:LauncherNotesReview, visible:()->Boolean) =
        withContext(Dispatchers.IO) { noteSyncMutex.withLock {
            val slot=slot(s)
            check(visible() && review.slot==slot && account.localOwner()==review.owner && creationScope()==slot)
            val grant=requireNotNull(file(s).read())
            check(grant.getBoolean("active") && grant.getString("id")==review.device)
            val seed=c.decode(grant.getString("seed"),32)
            val notes=notesStore()
            try {
                val orders=review.orders
                val delta=signed(s,"sync/feed",JSONObject().put("version",1).put("generation",s.generation)
                    .put("cursor",review.watermark ?: JSONObject.NULL),review.device,seed,null)
                if(delta.getInt("version")!=1 || delta.getJSONArray("groups").length()!=0 || delta.getBoolean("hasMore") ||
                    !delta.has("cursor") || (if(delta.isNull("cursor")) null else delta.getString("cursor"))!=review.watermark)
                    throw NotesConflict()
                synchronized(InstallationLossWatch) {
                    check(visible() && creationScope()==slot && file(s).read()?.getString("id")==review.device)
                    account.applyForVerifiedSession(review.owner) {
                        kotlinx.coroutines.runBlocking { notes.acceptNoteMerge(slot,review.device,review.source,review.heads,review.deletedLocalIds,review.watermark,orders.mapValues{it.value.members},orders.mapValues{it.value.edit}) }
                    }
                }
            } finally { seed.fill(0) }
            try {
                syncPublishedNotes(notes)
            } catch (cancel:kotlinx.coroutines.CancellationException) { throw cancel }
              catch (_:Exception) { throw NotesMergeAlreadyAccepted(false) }
            if(notes.dao.mergeState(slot)?.safety!=null) throw NotesMergeAlreadyAccepted(false)
        } }

    /** Cloud opt-in authorizes a keep-both merge. Existing grants resume it on foreground or reconnect. */
    suspend fun syncEnrolledNotes(notes: NotesStore, prepared: EnrollmentScope? = null, current: () -> Boolean = { true }) {
        val localScope = creationScope()
        if (localScope == null || notes.dao.mergeState(localScope) != null) {
            refreshPublishedNotes(notes)
            return
        }
        val scope = prepared ?: prepare().let { (s, step) -> if (step == EnrollmentStep.Linked) s else return }
        if (!scope.covered || slot(scope) != localScope || !current()) return
        // Finish earlier publications first. The snapshot rejects unacknowledged or foreign links.
        refreshPublishedNotes(notes)
        try {
            val snapshot = reviewExistingNotes(scope, current)
            confirmExistingNotes(scope, snapshot, current)
        } catch (accepted: NotesMergeAlreadyAccepted) {
            if (!accepted.verified && current()) refreshPublishedNotes(notes)
        }
    }

    suspend fun syncAfterEnrollment(scope: EnrollmentScope, current: () -> Boolean): Boolean {
        val notes = notesStore()
        syncEnrolledNotes(notes, scope, current)
        return notes.dao.mergeState(slot(scope))?.let { it.safety == null } == true
    }

    suspend fun resumeNotesMerge(s:EnrollmentScope):Boolean = withContext(Dispatchers.IO) {
        val notes=notesStore()
        val slot=slot(s)
        check(creationScope()==slot)
        refreshPublishedNotes(notes)
        notes.dao.mergeState(slot)?.let { it.safety==null }==true
    }

    private companion object { val noteSyncMutex = Mutex(); val taskSyncMutex = Mutex() }
    private var notesScope: Pair<Pair<String,Long>,EnrollmentScope>? = null

    // A foreground coordinator retains only authenticated IDs and revisions. A new
    // coordinator reconstructs them from the server, including on a cold start.
    private data class ConfirmedHeads(
        val owner: Pair<String,Long>, val slot: String, val device: String,
        val cursor: String?, val revisions: Map<String,Long>,
    )
    private var confirmedHeads: ConfirmedHeads? = null

    fun creationScope():String? {
        val owner = account.localOwner() ?: return null
        return InstallationLossWatch.activeNoteScope(context,account.origin) { accountId,generation ->
            slot(EnrollmentScope(owner.first,accountId,generation,null))
        }
    }

    /** Refresh notes already associated by a confirmed first publication. Do not
     * infer ownership of local-only notes from their title, contents or UUID. */
    suspend fun refreshPublishedNotes(notes: com.jeerovan.comfer.notes.NotesStore) =
        noteSyncMutex.withLock { syncPublishedNotes(notes) }

    private suspend fun syncPublishedNotes(notes: com.jeerovan.comfer.notes.NotesStore) = withContext(Dispatchers.IO) {
        val files = context.noBackupFilesDir.listFiles { f ->
            f.name.startsWith("comfer.enrollment.v1.") && f.name.contains(".note.")
        }.orEmpty()
        if (files.isEmpty() && !notes.dao.hasNewPublications() && !notes.dao.hasMerge() && !notes.dao.hasPurges()) return@withContext
        val owner = account.localOwner() ?: return@withContext
        val scope = notesScope?.takeIf { it.first == owner }?.second ?: run {
            val result = account.enrollmentRequest("enrollment/prepare",JSONObject().put("version",1),owner.first).second
            check(result.getInt("version") == 1)
            EnrollmentScope(owner.first,result.getString("accountId"),result.getString("generation"),null)
                .also { notesScope = owner to it }
        }
        val slot = slot(scope)
        val prefix = "$slot.note."
        fun associatedFiles() = context.noBackupFilesDir.listFiles().orEmpty().filter { it.name.startsWith(prefix) &&
            runCatching { UUID.fromString(it.name.removePrefix(prefix)).toString() == it.name.removePrefix(prefix) }.getOrDefault(false) }
        val newIds = notes.dao.newPublications(slot)
        val merge=notes.dao.mergeState(slot)
        if (newIds.isEmpty() && associatedFiles().isEmpty() && merge==null && notes.dao.purges(slot).isEmpty()) return@withContext
        val grant = file(scope).read()?.takeIf { it.optBoolean("active") } ?: return@withContext
        val device = grant.getString("id")
        val loss = c.hex(c.tuple(slot,device))
        if (UnassignedLoss.recorded(context,loss)) return@withContext
        val seed = c.decode(grant.getString("seed"),32)
        val master = c.decode(grant.getString("master"),32)
        val identity = c.decode(grant.getString("identity"),32)
        val job = coroutineContext[kotlinx.coroutines.Job]!!
        try {
            fun verified(action:suspend ()->Unit) {
                job.ensureActive()
                synchronized(InstallationLossWatch) {
                    val current = file(scope).read()
                    check(current?.optBoolean("active")==true && current.getString("id")==device &&
                        !UnassignedLoss.recorded(context,loss))
                    account.applyForVerifiedSession(owner) { kotlinx.coroutines.runBlocking { action() } }
                }
            }
            var binReady:Boolean?=null
            var positionedReady=false
            var formatReady=false
            var payloadReady=false
            var heldBin=false
            var needsNotesUpgrade=false
            var capabilityPage:JSONObject?=null
            var orderSupported=false
            var orderReady=false
            fun observeCapabilities(reply:JSONObject):JSONObject {
                if(reply.has("noteFormatSyncReady")) formatProtocol=true
                formatReady=reply.optBoolean("noteFormatSyncReady")
                if(reply.has("notePayloadSyncReady")) payloadProtocol=true
                payloadReady=reply.optBoolean("notePayloadSyncReady")
                positionedReady=reply.optBoolean("photoPositionSyncReady")
                binReady=reply.optBoolean("binSyncReady")
                orderSupported=reply.has("datedNoteOrderReady")
                orderReady=reply.optBoolean("datedNoteOrderReady")
                return reply
            }
            fun binAllowed():Boolean {
                binReady?.let { return it }
                val query=JSONObject().put("version",1).put("generation",scope.generation)
                    .put("cursor",merge?.discoveryCursor ?: JSONObject.NULL)
                val reply=try { signed(scope,"sync/feed",query,device,seed,null) }
                    catch(e:BillingResponse) {
                        if(e.status!=409 || e.reason!="bootstrap_required") throw e
                        signed(scope,"sync/feed",JSONObject().put("version",1).put("generation",scope.generation)
                            .put("cursor",JSONObject.NULL),device,seed,null)
                            .also(::observeCapabilities)
                        return binReady==true
                    }
                capabilityPage=observeCapabilities(reply)
                return binReady==true
            }
            fun photoGuard() {
                job.ensureActive()
                check(account.localOwner()==owner && creationScope()==slot)
            }
            val assets=LauncherNotePhotos(context,slot,scope,master,::photoGuard,
                { path,body -> signed(scope,path,body,device,seed,null) },
                { lease,bytes -> account.uploadPhotoPart(scope.generation,lease,scope.owner,bytes) { token,path ->
                    deviceHeaders(scope,device,seed,token,"PUT",path,bytes)
                } })
            val payloads=payloadTransfers(scope,device,seed,::photoGuard)
            val readPhoto=photoReader(scope,device,seed,master,::photoGuard,assets::received)
            val preparedPhotos=mutableMapOf<String,Map<String,Pair<String,JSONObject>>>()
            suspend fun preparePhotos(id:String) {
                if(!positionedReady || notes.dao.state()?.moduleLocked==true || notes.dao.note(id)?.protected!=false) return
                val head=notes.dao.syncHead(slot,id) ?: return
                if(head.pendingUpload!=null || (head.cloudRevision>0 && notes.matchesConfirmedHead(head,head.cloudRevision))) return
                val note=notes.note(id) ?: return
                if(!note.supportsPhotoOrPlainSync() || note.content.images.isEmpty() || (!formatReady && note.content.marks.isNotEmpty())) return
                // Read the grant and stage assets before entering the verified Room
                // transaction. Its thread must never reacquire the outer loss lock.
                preparedPhotos[id]=note.content.images.associate { image ->
                    image.id to (image.jpeg to assets.stage(image))
                }
            }
            fun freezeMember(note:com.jeerovan.comfer.notes.Note,edit:com.jeerovan.comfer.notes.NoteEdit,base:Long,op:String):JSONObject? {
                if (!formatReady && note.content.marks.isNotEmpty()) return null
                val stage = if(payloadReady) payloads::stage else null
                if(note.content.images.isEmpty()) return if(base==0L) c.newNoteMember(scope,note,edit.id,op,master,identity,edit,stage)
                    else c.updatedNoteMember(scope,note,edit,op,base,master,identity,stage)
                if(!positionedReady) return null
                val prepared=preparedPhotos[note.id] ?: return null
                val descriptors=note.content.images.map { image ->
                    prepared[image.id]?.takeIf { it.first==image.jpeg }?.second ?: return null
                }
                return c.photoMember(scope,note,edit,op,base,master,identity,descriptors,stage)
            }
            val orderWriter=LauncherNoteOrderWriter(scope,master,identity,
                { path,body -> signed(scope,path,body,device,seed,null) },
                { name -> BillingSessionFile(context,"$slot.order.$name",slot) },
                { added ->
                    var groups=emptyMap<String,List<String>>()
                    verified { groups=notes.shareableOrder(slot,added) }
                    groups
                },
                {
                    val intents=mutableMapOf<String,NoteGroupOrder>()
                    verified {
                        for (group in listOf("notes:pinned","notes:unpinned"))
                            notes.pendingOrder(group)?.let { intents[group]=it }
                    }
                    intents
                },
                { orders -> verified { notes.acceptGroupOrder(slot,orders) } },
                { verified {} },payloads::read)
            fun submit(path:String,body:JSONObject):JSONObject {
                if(path=="sync/operations"){
                    if (needsNotesUpgrade) throw BillingResponse(426,"note_order_upgrade_required")
                    val member=body.getJSONArray("members").getJSONObject(0)
                    if((member.optJSONObject("envelope")?.optInt("schemaVersion") in setOf(2,4,6,8,10) || member.getString("action")=="delete") &&
                        !binAllowed()){
                        heldBin=true
                        throw BillingResponse(409,"bin_waiting_for_devices")
                    }
                }
                return try {
                    if(path=="sync/operations") {
                        binAllowed()
                        if(orderSupported) orderWriter.content(body)
                        else signed(scope,path,JSONObject(body.toString()).apply { remove("noteOrderVersion") },device,seed,null)
                    } else signed(scope,path,body,device,seed,null)
                } catch(e:BillingResponse){
                    if (e.requiresNotesUpgrade) needsNotesUpgrade=true
                    if(e.status==409 && e.reason=="bin_waiting_for_devices"){heldBin=true;binReady=false}
                    throw e
                }
            }
            fun send(upload:PublishedUpload) {
                val body = JSONObject(upload.body)
                val member = body.getJSONArray("members").getJSONObject(0)
                // Only a refusal of this exact packet proves that it has no receipt.
                // A later packet skipped during this pass could already be committed.
                if (needsNotesUpgrade) throw BillingResponse(426,"note_order_upgrade_required")
                val objects=member.optJSONArray("objects")
                if(objects!=null && objects.length()>0) {
                    binAllowed()
                    val box=member.getJSONObject("envelope")
                    for(i in 0 until objects.length()) {
                        val id=objects.getString(i)
                        if (id==box.optString("payloadObject")) {
                            if(!payloadReady) throw BillingResponse(409,"note_payload_waiting_for_devices")
                            payloads.upload(box)
                        } else {
                            if(!positionedReady) throw BillingResponse(409,"photo_waiting_for_devices")
                            assets.upload(id)
                        }
                    }
                }
                val reply = try {
                    submit("sync/operations",body)
                } catch (e:BillingResponse) {
                    val encoded = member.optJSONObject("envelope")?.optString("ciphertext").orEmpty()
                    val byteCount = encoded.length.toLong() * 3 / 4
                    val oversizedLegacyPacket = e.status == 400 && e.reason=="invalid_encoding" &&
                        byteCount in (256*1024+1).toLong()..(256*1024+16).toLong()
                    if (e.requiresNotesUpgrade || oversizedLegacyPacket) verified {
                        if (upload.base == 0L) {
                            val operation = body.getString("operationId")
                            BillingSessionFile(context,"$prefix$operation",slot).clear()
                        }
                        notes.releaseRejectedUpload(slot,upload)
                        if (oversizedLegacyPacket) orderWriter.acknowledged(member.getString("id"),body.getString("operationId"))
                    }
                    if (oversizedLegacyPacket) throw BillingResponse(409,"note_payload_waiting_for_devices")
                    throw e
                }
                val revision = Math.addExact(upload.base,1)
                val members = reply.getJSONArray("members")
                check(reply.getInt("version")==1 && reply.getString("operationId")==body.getString("operationId") &&
                    members.length()==1)
                val accepted = members.getJSONObject(0)
                check(accepted.getString("kind")=="note" && accepted.getString("id")==member.getString("id") &&
                    accepted.getString("revision")==revision.toString())
                verified {
                    notes.acknowledgePublishedNote(slot,upload,revision)
                    member.optJSONObject("envelope")?.let { payloads.acknowledged(it,upload.base==0L) }
                    orderWriter.acknowledged(member.getString("id"),body.getString("operationId"))
                }
            }
            syncNotePurges(notes,slot,scope,identity,
                ::submit,::verified,orderWriter::acknowledged)
            suspend fun publishCreation(id:String):String? {
                job.ensureActive()
                if (account.localOwner() != owner) return null
                binAllowed()
                preparePhotos(id)
                val upload = notes.freezeNewPublication(slot,id,positionedReady,formatReady) { note,edit ->
                    val operation = UUID.randomUUID().toString()
                    val member = try { freezeMember(note,edit,0L,operation) ?: return@freezeNewPublication null }
                    catch (_:PlainNoteTooLarge) { return@freezeNewPublication null }
                    JSONObject().put("version",1).put("generation",scope.generation).put("operationId",operation)
                        .put("noteOrderVersion",2).put("members",JSONArray().put(member)).apply { if(formatProtocol==true) put("noteFormatVersion",1); if(positionedReady) put("notePhotoVersion",2); if(payloadProtocol==true) put("notePayloadVersion",1) }.toString()
                } ?: return null
                val operation = JSONObject(upload.body).getString("operationId")
                // Keep the established publication index for subsequent remote reads.
                synchronized(InstallationLossWatch) {
                    check(account.localOwner() == owner && !UnassignedLoss.recorded(context,loss))
                    val link = BillingSessionFile(context,"$prefix$operation",slot)
                    val existing = link.read()
                    if (existing == null) link.write(JSONObject().put("sourceId",id).put("body",upload.body))
                    else check(existing.getString("sourceId")==id && existing.getString("body")==upload.body)
                }
                try { send(upload) } catch (e:BillingResponse) {
                    if (e.requiresNotesUpgrade || (e.status==409 && e.reason in setOf("bin_waiting_for_devices","photo_waiting_for_devices","note_payload_waiting_for_devices","note_format_waiting_for_devices"))) return null
                    if (e.status != 409 || e.reason != "stale_revision") throw e
                    if (merge==null || merge.safety!=null) return null
                    // The Worker checks the operation receipt before the revision.
                    // A stale creation therefore belongs to an independent writer.
                    val wire=c.noteIdentity(identity,id)
                    val body=JSONObject().put("version",1).put("generation",scope.generation)
                        .put("identities",JSONArray().put(JSONObject().put("kind","note").put("id",wire)))
                    val reply=signed(scope,"sync/state",body,device,seed,null)
                    check(reply.getInt("version")==1 && reply.getString("generation")==scope.generation)
                    val entities=reply.getJSONArray("entities")
                    check(entities.length()==1)
                    val entry=entities.getJSONObject(0)
                    check(entry.getString("id")==wire && entry.getString("kind")=="note" &&
                        canonicalNoteId(entry.getString("operationId")) && entry.getString("operationId")!=operation)
                    val remote=when(entry.getString("action")) {
                        "put" -> LauncherNoteSnapshot(scope,master,identity) { path,request -> signed(scope,path,request,device,seed,null) }
                            .withPhotos(readPhoto,payloads::read).openHead(entry).also { check(it.note.id==id) }
                        "delete" -> { check(entry.getString("revision").toLong()>1 && !entry.has("envelope")); null }
                        else -> error("Unexpected note head")
                    }
                    var replacement:String?=null
                    verified {
                        // Removing the legacy link first is retry-safe. The frozen
                        // creation can recreate it until the Room transaction commits.
                        BillingSessionFile(context,"$prefix$operation",slot).clear()
                        replacement=notes.replaceRejectedCreation(slot,device,upload,remote)
                    }
                    return replacement
                }
                return null
            }
            for (id in newIds) {
                val replacement=publishCreation(id)
                if (replacement!=null) publishCreation(replacement)
            }
            val prior = confirmedHeads
            confirmedHeads = null
            val observed = mutableMapOf<String,Long>()
            var firstPage: Result<JSONObject>? = capabilityPage?.let { Result.success(it) }
            var feedUnchanged = false
            if (prior!=null && merge!=null && merge.safety==null && merge.discoveryReady &&
                prior.owner==owner && prior.slot==slot && prior.device==device &&
                prior.cursor==merge.discoveryCursor && creationScope()==slot &&
                merge.device==device && notes.dao.state()?.moduleLocked!=true) {
                val query=JSONObject().put("version",1).put("generation",scope.generation)
                    .put("cursor",merge.discoveryCursor ?: JSONObject.NULL)
                firstPage=firstPage ?: try { Result.success(signed(scope,"sync/feed",query,device,seed,null)) }
                    catch (e:BillingResponse) {
                        if (e.status!=409 || e.reason!="bootstrap_required") throw e
                        Result.failure(e)
                    }
                firstPage.getOrNull()?.let(::observeCapabilities)
                feedUnchanged=firstPage.getOrNull()?.isEmptyNoteFeed(merge.discoveryCursor)==true
            }
            val indexed = associatedFiles().map { f ->
                    job.ensureActive()
                    val item = requireNotNull(BillingSessionFile(context,f.name,slot).read())
                    val body = JSONObject(item.getString("body"))
                    check(body.getString("generation") == scope.generation)
                    val member = body.getJSONArray("members").getJSONObject(0)
                    check(member.getString("baseRevision") == "0" && member.getString("action") == "put" && member.getString("kind") == "note")
                    val initial = c.openAuthoredNote(scope,member.getString("id"),body.getString("operationId"),0,
                        member.getJSONObject("envelope"),master,identity,metadataOnly=true,readPayload=payloads::read).note
                    val source = if(member.getJSONObject("envelope").getInt("schemaVersion")>=3) notes.note(initial.id) ?: initial else initial
                    check(source.id == item.getString("sourceId"))
                    PublishedSource(member.getString("id"),body.getString("operationId"),source)
                }
            val fileIds=indexed.mapTo(mutableSetOf()) { it.note.id }
            val roomSources = if(merge==null) emptyList() else notes.dao.allSyncHeads()
                .filter { it.scope==slot && it.cloudRevision>0 && it.noteId !in fileIds }
                .mapNotNull { head -> notes.note(head.noteId)?.let { note ->
                    PublishedSource(c.noteIdentity(identity,note.id),"",note)
                } }
            for (sources in (indexed+roomSources).chunked(16)) {
                job.ensureActive()
                val heads = sources.associateWith { notes.dao.syncHead(slot,it.note.id) }
                val unknown = sources.filter { heads[it] == null }
                val confirmed = if (unknown.isEmpty()) emptySet<String>() else {
                    val body = JSONObject().put("version",1).put("generation",scope.generation)
                        .put("operationIds",JSONArray(unknown.map { it.operation }))
                    val reply = signed(scope,"sync/receipts",body,device,seed,null)
                    check(reply.getInt("version")==1)
                    val receipts = reply.getJSONArray("receipts")
                    (0 until receipts.length()).map { i ->
                        val receipt = receipts.getJSONObject(i)
                        val op = receipt.getString("operationId")
                        val source = unknown.single { it.operation == op }
                        val members = receipt.getJSONArray("members")
                        val accepted=noteReceiptMember(members)
                        check(accepted.getString("kind")=="note" && accepted.getString("id")==source.wire &&
                            accepted.getString("revision")=="1")
                        op
                    }.toSet()
                }
                val linked = sources.filter { source ->
                    val head=heads[source]
                    val revision=if (feedUnchanged) prior?.revisions?.get(source.wire) else null
                    if (head!=null && revision!=null && notes.matchesConfirmedHead(head,revision)) {
                        observed[source.wire]=revision
                        false
                    } else (head?.cloudRevision ?: 0)>0 || source.operation in confirmed
                }
                if (linked.isEmpty()) continue
                suspend fun fetch(group:List<PublishedSource>): List<com.jeerovan.comfer.notes.PublishedNoteChange> {
                    val ids = JSONArray(group.map { JSONObject().put("kind","note").put("id",it.wire) })
                    val reply = try {
                        signed(scope,"sync/state",JSONObject().put("version",1).put("generation",scope.generation)
                            .put("identities",ids),device,seed,null)
                    } catch (e:BillingResponse) {
                        if (e.status!=413 || group.size==1) throw e
                        val split=group.size/2
                        return fetch(group.take(split))+fetch(group.drop(split))
                    }
                    check(reply.getInt("version")==1 && reply.getString("generation")==scope.generation)
                    val remoteHeads=reply.getJSONArray("entities")
                    check(remoteHeads.length()==group.size)
                    return group.mapIndexedNotNull { i, source ->
                        val head=remoteHeads.getJSONObject(i)
                        check(head.getString("id")==source.wire && head.getString("kind")=="note")
                        if (head.optString("action")=="delete") {
                            val revision=head.getString("revision").toLong()
                            check(revision>1 && !head.has("envelope") && canonicalNoteId(head.getString("operationId")))
                            return@mapIndexedNotNull com.jeerovan.comfer.notes.PublishedNoteChange(source.note,revision,null)
                        }
                        if (head.optString("action")!="put") return@mapIndexedNotNull null
                        val revision=head.getString("revision").toLong()
                        check(revision>0)
                        val localHead=heads[source]
                        val envelope = head.getJSONObject("envelope")
                        val referencesObjects = envelope.has("payloadObject") || envelope.getInt("schemaVersion") in setOf(3,4,5,6,9,10)
                        if (referencesObjects && localHead!=null && notes.matchesConfirmedHead(localHead,revision)) {
                            observed[source.wire]=revision
                            return@mapIndexedNotNull null
                        }
                        val localImages=if(head.getJSONObject("envelope").getInt("schemaVersion")>=3)
                            notes.note(source.note.id)?.content?.images.orEmpty() else emptyList()
                        val remote=c.openAuthoredNote(scope,source.wire,head.getString("operationId"),revision-1,
                            head.getJSONObject("envelope"),master,identity,{ desc -> assets.existing(desc,localImages) ?: readPhoto(desc) },readPayload=payloads::read)
                        check(remote.note.id==source.note.id)
                        observed[source.wire]=revision
                        orderWriter.observed(source.wire,revision,remote.note)
                        com.jeerovan.comfer.notes.PublishedNoteChange(source.note,revision,remote.note,remote.edit,head.getString("operationId"))
                    }
                }
                var group = linked
                for (attempt in 0..1) {
                    val changes = fetch(group)
                    val previousRevisions=heads.mapKeys { it.key.note.id }
                    val membershipChanged=orderSupported && changes.any { change ->
                        val remote=change.remote
                        if(remote==null || change.revision<=(previousRevisions[remote.id]?.cloudRevision ?: 0L)) false
                        else notes.note(remote.id)?.let { local ->
                            local.pinned!=remote.pinned || (local.deletedAt==null)!=(remote.deletedAt==null)
                        }==true
                    }
                    val groupOrders=if(membershipChanged) orderWriter.currentOrders() else emptyMap()
                    binAllowed()
                    for(change in changes) preparePhotos(change.source.id)
                    var uploads = emptyList<PublishedUpload>()
                    verified {
                        uploads = notes.reconcilePublishedNotes(slot,changes,groupOrders,positionedReady,formatReady) { note,edit,base ->
                            val operation = UUID.randomUUID().toString()
                            val member = try { freezeMember(note,edit,base,operation) ?: return@reconcilePublishedNotes null }
                            catch (_:PlainNoteTooLarge) { return@reconcilePublishedNotes null }
                            JSONObject().put("version",1).put("generation",scope.generation)
                                .put("operationId",operation).put("noteOrderVersion",2).put("members",JSONArray().put(member)).apply { if(formatProtocol==true) put("noteFormatVersion",1); if(positionedReady) put("notePhotoVersion",2); if(payloadProtocol==true) put("notePayloadVersion",1) }.toString()
                        }
                    }
                    val stale = mutableSetOf<String>()
                    for (upload in uploads) {
                        job.ensureActive()
                        try { send(upload) } catch (e:BillingResponse) {
                            if (e.requiresNotesUpgrade || (e.status==409 && e.reason in setOf("bin_waiting_for_devices","photo_waiting_for_devices","note_payload_waiting_for_devices","note_format_waiting_for_devices"))) continue
                            if (e.status != 409 || e.reason != "stale_revision") throw e
                            stale.add(upload.noteId)
                        }
                    }
                    if (stale.isEmpty()) break
                    group = group.filter { it.note.id in stale }
                }
            }
            val expected=if(needsNotesUpgrade || heldBin || merge?.safety==null) null else notes.pendingMergeMembers(slot,device)
            if (expected!=null) {
                val verifiedHeads=mutableMapOf<String,MergeNoteHead>()
                val reader=LauncherNoteSnapshot(scope,master,identity) { path,body -> signed(scope,path,body,device,seed,null) }.withPhotos(readPhoto,payloads::read)
                fun verifyBatch(ids: List<String>) {
                    val wires=ids.map { c.noteIdentity(identity,it) }
                    val body=JSONObject().put("version",1).put("generation",scope.generation)
                        .put("identities",JSONArray(wires.map { JSONObject().put("kind","note").put("id",it) }))
                    val reply=try { signed(scope,"sync/state",body,device,seed,null) } catch(e:BillingResponse) {
                        if(e.status!=413 || ids.size==1) throw e
                        val half=ids.size/2
                        verifyBatch(ids.take(half)); verifyBatch(ids.drop(half)); return
                    }
                    check(reply.getInt("version")==1 && reply.getString("generation")==scope.generation)
                    val entries=reply.getJSONArray("entities")
                    check(entries.length()==ids.size)
                    ids.forEachIndexed { i,id ->
                        val e=entries.getJSONObject(i)
                        check(e.getString("id")==wires[i])
                        verifiedHeads[id]=reader.openHead(e).also { check(it.note.id==id) }
                    }
                }
                expected.chunked(32).forEach(::verifyBatch)
                verified { notes.verifyNoteMerge(slot,device,verifiedHeads) }
            }
            if (merge!=null && merge.safety==null && notes.dao.state()?.moduleLocked!=true) {
                check(merge.device==device && creationScope()==slot)
                val reader=LauncherNoteSnapshot(scope,master,identity) { path, body -> signed(scope,path,body,device,seed,null) }.withPhotos(readPhoto,payloads::read)
                val eligible = discoverPublishedNotes(notes,merge,scope,reader,
                    { path,body -> signed(scope,path,body,device,seed,null).also { if(path=="sync/feed") observeCapabilities(it) } },::verified,firstPage ?: capabilityPage?.let { Result.success(it) })
                if (eligible && observed.isNotEmpty()) {
                    confirmedHeads=ConfirmedHeads(owner,slot,device,merge.discoveryCursor,observed)
                }
            }
            // A signed head can acknowledge an upload after a lost reply. Its encrypted
            // membership packet can then be removed even if there is no subsequent edit.
            val packetPrefix="$slot.order.member."
            val packetFiles=context.noBackupFilesDir.listFiles { f ->
                f.name.startsWith(packetPrefix) && f.name.removePrefix(packetPrefix).matches(Regex("[A-Za-z0-9_-]{43}"))
            }.orEmpty()
            if(packetFiles.isNotEmpty()) verified {
                val pending=notes.dao.pendingOrderPacketOwners(slot).mapTo(mutableSetOf()) { c.noteIdentity(identity,it) }
                for(f in packetFiles) if(f.name.removePrefix(packetPrefix) !in pending) {
                    BillingSessionFile(context,f.name,slot).clear()
                }
            }
            if (needsNotesUpgrade) throw BillingResponse(426,"note_order_upgrade_required")
            if (merge!=null && notes.dao.mergeState(slot)?.safety==null && notes.dao.state()?.moduleLocked!=true) {
                val readerMark=BillingSessionFile(context,"$slot.order.reader",slot)
                val generation=notes.dao.state()?.generation ?: 0L
                val mark=readerMark.read()
                if(orderSupported && (mark?.optString("device")!=device || mark.optLong("workspace",-1)!=generation)) {
                    orderWriter.restoreCurrentOrders()
                    verified { readerMark.write(JSONObject().put("device",device).put("workspace",generation)) }
                }
                orderWriter.drags { binAllowed(); orderReady }
            }
        } finally { identity.fill(0); master.fill(0); seed.fill(0) }
    }

    suspend fun syncEnrolledTasks() = withContext(Dispatchers.IO) {
        taskSyncMutex.withLock {
            val owner=account.localOwner() ?: return@withLock
            val candidates=mutableMapOf<String,EnrollmentScope>()
            val slot=InstallationLossWatch.activeNoteScope(context,account.origin) { id,generation ->
                val scope=EnrollmentScope(owner.first,id,generation,null)
                slot(scope).also { candidates[it]=scope }
            } ?: return@withLock
            val scope=candidates.getValue(slot)
            val grant=file(scope).read()?.takeIf { it.optBoolean("active") } ?: return@withLock
            val device=grant.getString("id")
            val loss=c.hex(c.tuple(slot,device))
            val job=coroutineContext[kotlinx.coroutines.Job]!!
            val seed=c.decode(grant.getString("seed"),32)
            val master=c.decode(grant.getString("master"),32)
            val identity=c.decode(grant.getString("identity"),32)
            try {
                fun verified(action:suspend ()->Unit) {
                    job.ensureActive()
                    synchronized(InstallationLossWatch) {
                        val active=file(scope).read()
                        check(active?.optBoolean("active")==true && active.getString("id")==device && !UnassignedLoss.recorded(context,loss))
                        account.applyForVerifiedSession(owner) { kotlinx.coroutines.runBlocking { action() } }
                    }
                }
                LauncherTaskTransfer(context,scope,slot,master,identity,
                    { path,body -> signed(scope,path,body,device,seed,null) },::verified).run()
            } finally { identity.fill(0);master.fill(0);seed.fill(0) }
        }
    }

    private suspend fun prepareJournalAccess(owner: Pair<String,Long>, grant: JSONObject, loss: String) {
        check(grant.optBoolean("active") && !UnassignedLoss.recorded(context, loss))
        if (com.jeerovan.comfer.journals.JournalProtection.requiresAuthentication(context))
            com.jeerovan.comfer.journals.JournalProtection.requireAuthorization()
        account.ensureVerifiedSession(owner)
    }

    /** The reader pilot is independent from the established creation-only build. */
    private suspend fun pullJournals(scope: EnrollmentScope, store: JournalStore) = noteSyncMutex.withLock {
        val owner = requireNotNull(account.localOwner())
        val slot = slot(scope)
        check(owner.first == scope.owner && creationScope() == slot)
        val grant = requireNotNull(file(scope).read())
        val device = grant.getString("id")
        val loss = c.hex(c.tuple(slot, device))
        prepareJournalAccess(owner, grant, loss)
        val protectedAtStart = JournalProtection.requiresAuthentication(context)
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!
        fun guard() {
            job.ensureActive()
            check(creationScope() == slot && !UnassignedLoss.recorded(context, loss))
            val active = file(scope).read()
            check(active?.optBoolean("active") == true && active.getString("id") == device)
            account.applyForVerifiedSession(owner) {}
            if (protectedAtStart || JournalProtection.enabled(context)) JournalProtection.requireAuthorization()
        }
        val seed = c.decode(grant.getString("seed"), 32)
        val identity = c.decode(grant.getString("identity"), 32)
        val master = c.decode(grant.getString("master"), 32)
        try {
            val photos = payloadTransfers(scope, device, seed, ::guard, "journal-photo")
            val texts = payloadTransfers(scope, device, seed, ::guard, "journal-payload")
            fun prepare(member: JSONObject, op: String): JournalRead {
                guard()
                val revision = member.getLong("revision")
                check(revision > 0 && member.getString("kind") == "journal")
                if (member.getString("action") == "delete") {
                    val marker = c.openTaskDeletion(scope, member, op, revision - 1, master, identity, "journal")
                    return JournalRead(apply = { store.receiveDeletion(slot, revision, marker) })
                }
                val result = c.openJournalRevision(scope, member, op, revision - 1, master, identity,
                    readPayload = texts::read, readPhoto = { d -> photos.read(JSONObject()
                        .put("payloadObject", d.getString("objectId")).put("ciphertextSize", d.getInt("size").toString())
                        .put("ciphertextSha256", d.getString("sha256"))) })
                return JournalRead(apply = {
                    guard()
                    store.receivePut(slot, revision, result.document, result.photo) {
                        result.photo?.let { bytes ->
                            val name = UUID.randomUUID().toString() + ".jpg"
                            JournalMedia(context).write(name, bytes, store.dao.initialize().moduleLocked)
                            name
                        }
                    }
                }, release = { result.photo?.fill(0) })
            }
            LauncherJournalReader(store, slot, scope.generation, ::guard, { path, body ->
                guard()
                signed(scope, path, body.put("version", 1).put("generation", scope.generation)
                    .put("journalSchemaVersion", 3), device, seed, null).also { guard() }
            }, ::prepare).pull()
        } finally {
            seed.fill(0); identity.fill(0); master.fill(0)
        }
    }

    internal suspend fun syncJournals(store: com.jeerovan.comfer.journals.JournalStore) = withContext(Dispatchers.IO) {
        val owner = account.localOwner() ?: return@withContext
        val scopes = mutableMapOf<String, EnrollmentScope>()
        val active = InstallationLossWatch.activeNoteScope(context, account.origin) { id, generation ->
            val scope = EnrollmentScope(owner.first, id, generation, null)
            slot(scope).also { scopes[it] = scope }
        } ?: return@withContext
        val pending = store.db.rawDao().unpublishedCreations(active)
        if (pending.isEmpty() && !BuildConfig.COMFER_JOURNAL_READER) return@withContext
        if (com.jeerovan.comfer.journals.JournalProtection.requiresAuthentication(context) &&
            !com.jeerovan.comfer.journals.JournalProtection.authorized()) return@withContext
        val scope = scopes.getValue(active)
        for (id in pending) {
            try {
                publishJournalCreation(scope, id)
            } catch (response: BillingResponse) {
                // First merge resolves independent creations with the same logical ID.
                val awaitingReader = BuildConfig.COMFER_JOURNAL_READER && response.reason in
                    setOf("journal_waiting_for_devices", "journal_payload_waiting_for_devices")
                if (response.status != 409 || (response.reason != "stale_revision" && !awaitingReader)) throw response
            }
        }
        if (BuildConfig.COMFER_JOURNAL_READER) {
            suspend fun publishCaptured() {
                for (capture in store.db.rawDao().capturedMerges(active)) {
                    publishJournalCreation(scope, capture.copyId, recovering = true, capture = capture)
                }
            }
            publishCaptured()
            pullJournals(scope, store)
            publishCaptured()
            for (link in store.db.rawDao().changedLinked(active)) {
                try {
                    publishJournalCreation(scope, link.entryId, link.cloudRevision, recovering = true)
                } catch (conflict: BillingResponse) {
                    if (conflict.status != 409 || conflict.reason != "stale_revision") throw conflict
                    // The next pull reconciles the new head using the authored edit time.
                    pullJournals(scope, store)
                    val retry = store.db.rawDao().changedLinked(active).firstOrNull { it.entryId == link.entryId }
                    if (retry != null) publishJournalCreation(scope, retry.entryId, retry.cloudRevision, recovering = true)
                }
            }
            for (id in store.db.rawDao().queuedPurges(active)) publishJournalPurge(scope, id)
        }
    }

    /** Send a local creation selected by the caller after merge. The creation packet
     * stays immutable across uncertain responses and later local edits. */
    internal suspend fun publishJournalCreation(scope: EnrollmentScope, id: String, base:Long=0, recovering:Boolean=false,
        capture: JournalMergeCapture? = null): Boolean = withContext(Dispatchers.IO) {
        require(canonicalNoteId(id))
        val owner = requireNotNull(account.localOwner())
        check(owner.first == scope.owner)
        val slot = slot(scope)
        noteSyncMutex.withLock {
            val store = com.jeerovan.comfer.journals.JournalStore(com.jeerovan.comfer.journals.JournalDatabase.get(context))
            val current = if (capture == null) store.cloudRevision(id) ?: return@withLock false else {
                require(capture.scope == slot && capture.copyId == id && base == 0L)
                if (capture !in store.db.rawDao().capturedMerges(slot)) return@withLock true
                store.frozenMerge(capture)
            }
            val grant = requireNotNull(file(scope).read())
            val device = grant.getString("id")
            val loss = c.hex(c.tuple(slot,device))
            prepareJournalAccess(owner,grant,loss)
            val job = coroutineContext[kotlinx.coroutines.Job]!!
            fun guard() {
                job.ensureActive()
                synchronized(InstallationLossWatch) {
                    val active=file(scope).read()
                    check(active?.optBoolean("active")==true && active.getString("id")==device && !UnassignedLoss.recorded(context,loss))
                    account.applyForVerifiedSession(owner) {}
                    kotlinx.coroutines.runBlocking {
                        if (com.jeerovan.comfer.journals.JournalProtection.requiresAuthentication(context))
                            com.jeerovan.comfer.journals.JournalProtection.requireAuthorization()
                    }
                }
            }
            guard()
            val seed=c.decode(grant.getString("seed"),32)
            val identity=c.decode(grant.getString("identity"),32)
            val master=c.decode(grant.getString("master"),32)
            try {
                val photos=payloadTransfers(scope,device,seed,::guard,"journal-photo")
                val texts=payloadTransfers(scope,device,seed,::guard,"journal-payload")
                val prefix=if(base==0L) "$slot.note.journal-create.$id" else "$slot.note.journal-update.$id.$base"
                val pending=BillingSessionFile(context,prefix,slot)
                fun request(path:String, body:JSONObject):JSONObject {
                    guard()
                    return signed(scope,path,body.put("generation",scope.generation).put("version",1),device,seed,null).also { guard() }
                }
                val frozen=pending.read() ?: run {
                    // Keep the original Archive deadline. Frozen operations still replay after it.
                    val archivedAt = current.entry.deletedAt
                    if (capture == null && base == 0L && archivedAt != null &&
                        archivedAt <= System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(7)
                    ) return@withLock false
                    val mutation=current.localChange?.mutationId ?: UUID.randomUUID().toString()
                    val op=if(base==0L && !recovering) mutation else UUID.randomUUID().toString()
                    val record=JSONObject().put("operation",op).put("mutation",mutation)
                        .put("localRevision",current.entry.revision)
                    val member=c.journalMember(scope,current,mutation,op,base,master,identity,preparePhoto={ source ->
                        guard()
                        val image=com.jeerovan.comfer.journals.JournalMedia(context).read(source)
                        val box=try { c.sealJournalPhoto(scope,image,master) } finally { image.fill(0) }
                        val desc=box.getJSONObject("descriptor")
                        val bytes=c.decode(box.getString("bytes"),desc.getInt("size"))
                        synchronized(InstallationLossWatch) { guard(); photos.stageObject(bytes,desc.getString("objectId")) }
                        record.put("photo",JSONObject().put("payloadObject",desc.getString("objectId"))
                            .put("ciphertextSize",bytes.size.toString()).put("ciphertextSha256",desc.getString("sha256")))
                        desc
                    },storePayload={ bytes -> synchronized(InstallationLossWatch) { guard(); texts.stage(bytes) } })
                    record.put("member",member)
                    synchronized(InstallationLossWatch) { guard(); pending.write(record) }
                    record
                }
                val op = frozen.getString("operation")
                val mutation = frozen.optString("mutation", op)
                val baseline = when {
                    frozen.has("localRevision") -> frozen.getLong("localRevision")
                    current.localChange?.mutationId == mutation -> current.entry.revision
                    else -> -1L
                }
                suspend fun verifyCapture() {
                    if (capture == null) return
                    val wire = c.taskIdentity(identity, "journal", id)
                    val result = request("sync/state", JSONObject().put("journalSchemaVersion", 3)
                        .put("identities", JSONArray().put(JSONObject().put("kind", "journal").put("id", wire))))
                    check(result.getString("generation") == scope.generation)
                    val entities = result.getJSONArray("entities")
                    check(entities.length() == 1)
                    val head = entities.getJSONObject(0)
                    check(head.getString("id") == wire && head.getLong("revision") >= 1L)
                    // A peer may already have edited this copy. The replayed creation receipt
                    // authenticates the exact frozen request, including the immutable object IDs.
                    val accepted = if (head.getLong("revision") == 1L) {
                        check(head.getString("operationId") == op)
                        head
                    } else frozen.getJSONObject("member")
                    val opened = c.openJournalRevision(scope, accepted, op, 0, master, identity, readPayload = texts::read,
                        readPhoto = { d -> photos.read(JSONObject().put("payloadObject", d.getString("objectId"))
                            .put("ciphertextSize", d.getInt("size").toString()).put("ciphertextSha256", d.getString("sha256"))) })
                    try {
                        store.db.withTransaction {
                            guard()
                            check(store.matchesJournal(store.frozenMerge(capture), opened.document, opened.photo))
                            store.db.rawDao().finishMerge(slot, id)
                            store.dao.removeDraft("merge:$id")
                        }
                    } finally { opened.photo?.fill(0) }
                }
                if (frozen.optBoolean("acknowledged")) {
                    verifyCapture()
                    guard()
                    val link = store.db.rawDao().links(id).singleOrNull { it.scope == slot }
                    if (link != null && (link.cloudRevision != base + 1 || link.localRevision >= 0)) return@withLock true
                    var acknowledgedRevision = baseline
                    // An early beta receipt omitted the local revision. A legacy Journal has
                    // no mutation of its own, so compare the exact authenticated original.
                    if (baseline < 0 && current.localChange == null) {
                        val wire = c.taskIdentity(identity, "journal", id)
                        val result = request("sync/state", JSONObject().put("journalSchemaVersion", 3)
                            .put("identities", JSONArray().put(JSONObject().put("kind","journal").put("id",wire))))
                        check(result.getString("generation") == scope.generation)
                        val entities = result.getJSONArray("entities")
                        check(entities.length() == 1)
                        val head = entities.getJSONObject(0)
                        check(head.getString("kind") == "journal" && head.getString("id") == wire)
                        if (head.getLong("revision") == base + 1 && head.optString("operationId") == op &&
                            head.optString("action") == "put") {
                            val opened = c.openJournalRevision(scope,head,op,base,master,identity,
                                readPayload=texts::read,readPhoto={ desc -> photos.read(JSONObject()
                                    .put("payloadObject",desc.getString("objectId")).put("ciphertextSize",desc.getInt("size").toString())
                                    .put("ciphertextSha256",desc.getString("sha256"))) })
                            val original = current.entry
                            val doc = opened.document
                            val edit = doc.getJSONObject("edit")
                            val image = original.image?.let { com.jeerovan.comfer.journals.JournalMedia(context).read(it) }
                            try {
                                if (doc.getString("id") == id && doc.getString("text") == original.text &&
                                    doc.getLong("day") == original.day && doc.getString("sourceZone") == original.zone &&
                                    doc.getLong("createdUtcMillis") == original.createdAt &&
                                    (if (doc.has("deletedAt")) doc.getLong("deletedAt") else null) == original.deletedAt &&
                                    edit.getString("id") == mutation && edit.has("historicalSavedAtMillis") &&
                                    edit.getLong("historicalSavedAtMillis") == original.updatedAt &&
                                    image.contentEquals(opened.photo)) acknowledgedRevision = original.revision
                            } finally { image?.fill(0); opened.photo?.fill(0) }
                        }
                    }
                    guard()
                    if (link == null || acknowledgedRevision >= 0) {
                        store.db.rawDao().link(com.jeerovan.comfer.journals.JournalSyncLink(slot,id,base + 1,acknowledgedRevision))
                    }
                    return@withLock true
                }
                val member=frozen.getJSONObject("member")
                val envelope=member.getJSONObject("envelope")
                frozen.optJSONObject("photo")?.let(photos::upload)
                if(envelope.has("payloadObject")) texts.upload(envelope)
                val reply=request("sync/operations",JSONObject().put("journalSchemaVersion",2)
                    .put("operationId",op).put("members",JSONArray().put(member)))
                val heads=reply.getJSONArray("members")
                check(reply.getString("operationId")==op && heads.length()==1 &&
                    heads.getJSONObject(0).getString("id")==member.getString("id") && heads.getJSONObject(0).getString("revision")==(base+1).toString())
                synchronized(InstallationLossWatch) {
                    guard()
                    kotlinx.coroutines.runBlocking { store.db.rawDao().link(com.jeerovan.comfer.journals.JournalSyncLink(slot,id,base+1,
                        baseline)) }
                    if (capture == null) pending.write(JSONObject().put("operation",op).put("mutation",mutation).put("localRevision",baseline).put("acknowledged",true))
                }
                verifyCapture()
                synchronized(InstallationLossWatch) {
                    guard()
                    if (capture != null) pending.write(JSONObject().put("operation",op).put("mutation",mutation).put("localRevision",baseline).put("acknowledged",true))
                    texts.acknowledged(envelope,false)
                    frozen.optJSONObject("photo")?.let { photos.acknowledged(it,false) }
                }
                true
            } finally { seed.fill(0);identity.fill(0);master.fill(0) }
        }
    }

    /** Replay the exact authenticated marker after process death or a lost receipt. */
    internal suspend fun publishJournalPurge(scope:EnrollmentScope,id:String) = withContext(Dispatchers.IO) {
        require(canonicalNoteId(id))
        val owner=requireNotNull(account.localOwner())
        check(owner.first==scope.owner)
        val slot=slot(scope)
        noteSyncMutex.withLock {
            val rows=com.jeerovan.comfer.journals.JournalDatabase.get(context).rawDao()
            val queued=rows.pendingPurge(slot,id) ?: return@withLock
            val grant=requireNotNull(file(scope).read())
            val device=grant.getString("id")
            val loss=c.hex(c.tuple(slot,device))
            prepareJournalAccess(owner,grant,loss)
            val job=coroutineContext[kotlinx.coroutines.Job]!!
            fun checkCurrent(){
                job.ensureActive()
                val active=file(scope).read()
                check(active?.optBoolean("active")==true && active.getString("id")==device && !UnassignedLoss.recorded(context,loss))
                account.applyForVerifiedSession(owner) {}
                kotlinx.coroutines.runBlocking {
                    if(com.jeerovan.comfer.journals.JournalProtection.requiresAuthentication(context))
                        com.jeerovan.comfer.journals.JournalProtection.requireAuthorization()
                }
            }
            val seed=c.decode(grant.getString("seed"),32)
            val identity=c.decode(grant.getString("identity"),32)
            val master=c.decode(grant.getString("master"),32)
            try {
                val pending=BillingSessionFile(context,"$slot.note.journal-purge.$id",slot)
                val packet=synchronized(InstallationLossWatch){
                    checkCurrent()
                    val saved = pending.read()
                    val previous = if (saved?.optString("localMutation") == queued.mutation)
                        saved.optJSONObject("packet")
                    else saved?.takeIf { it.optString("operationId") == queued.mutation }
                    previous?.takeIf { it.getJSONArray("members").getJSONObject(0).getLong("baseRevision") == queued.cloudRevision } ?: run {
                        val op = UUID.randomUUID().toString()
                        val member=c.taskDeletion(scope,id,queued.replacement,
                            NoteEdit(queued.utcMicros,queued.mutation),op,queued.cloudRevision,master,identity,"journal")
                        JSONObject().put("version",1).put("generation",scope.generation).put("journalSchemaVersion",3)
                            .put("operationId",op).put("members",JSONArray().put(member)).also {
                                pending.write(JSONObject().put("localMutation",queued.mutation).put("packet",it))
                            }
                    }
                }
                val op = packet.getString("operationId")
                check(canonicalNoteId(op))
                val reply=signed(scope,"sync/operations",packet,device,seed,null)
                val heads=reply.getJSONArray("members")
                check(reply.getString("operationId")==op && heads.length()==1 &&
                    heads.getJSONObject(0).getString("id")==c.taskIdentity(identity,"journal",id) &&
                    heads.getJSONObject(0).getString("revision")== (queued.cloudRevision+1).toString())
                synchronized(InstallationLossWatch) {
                    checkCurrent()
                    kotlinx.coroutines.runBlocking { rows.acknowledgePurge(slot,id,queued.mutation) }
                    pending.clear()
                }
            } finally { seed.fill(0);master.fill(0);identity.fill(0) }
        }
    }

    /** Resolve the signed purge before reusing its replacement identity. A later
     * local edit keeps its original mutation and photo through the ID change. */
    internal suspend fun reconcileJournalPurge(scope:EnrollmentScope,id:String):String = withContext(Dispatchers.IO) {
        require(canonicalNoteId(id))
        val owner=requireNotNull(account.localOwner())
        check(scope.owner==owner.first)
        val slot=slot(scope)
        val db=com.jeerovan.comfer.journals.JournalDatabase.get(context)
        val dao=db.dao()
        val rows=db.rawDao()
        var publish=false
        val replacement=noteSyncMutex.withLock {
            val grant=requireNotNull(file(scope).read())
            val device=grant.getString("id")
            val loss=c.hex(c.tuple(slot,device))
            prepareJournalAccess(owner,grant,loss)
            val job=coroutineContext[kotlinx.coroutines.Job]!!
            val protectedAtStart=com.jeerovan.comfer.journals.JournalProtection.requiresAuthentication(context)
            fun guard(){
                job.ensureActive()
                val active=file(scope).read()
                check(active?.optBoolean("active")==true && active.getString("id")==device && !UnassignedLoss.recorded(context,loss))
                account.applyForVerifiedSession(owner) {}
                if(protectedAtStart || com.jeerovan.comfer.journals.JournalProtection.enabled(context))
                    com.jeerovan.comfer.journals.JournalProtection.requireAuthorization()
            }
            val seed=c.decode(grant.getString("seed"),32)
            val identity=c.decode(grant.getString("identity"),32)
            val master=c.decode(grant.getString("master"),32)
            try {
                fun head(logical:String):JSONObject {
                    guard()
                    val wire=c.taskIdentity(identity,"journal",logical)
                    val body=JSONObject().put("version",1).put("generation",scope.generation).put("journalSchemaVersion",3)
                        .put("identities",JSONArray().put(JSONObject().put("kind","journal").put("id",wire)))
                    val result=signed(scope,"sync/state",body,device,seed,null)
                    guard()
                    check(result.getString("generation")==scope.generation)
                    val entities=result.getJSONArray("entities")
                    return entities.getJSONObject(0).also { check(entities.length()==1 && it.getString("id")==wire && it.getString("kind")=="journal") }
                }
                val removed=head(id)
                val marker=c.openTaskDeletion(scope,removed,removed.getString("operationId"),removed.getLong("revision")-1,master,identity,"journal")
                check(marker.getString("id")==id)
                val target=marker.getString("replacementId")
                val deletion=marker.getJSONObject("edit")
                val remote=head(target)
                val revision=remote.getLong("revision")
                // A later purge of the replacement is a separate event; its ID also stays retired.
                check(revision==0L || remote.getString("action")=="put")
                val previous=rows.links(target).singleOrNull { it.scope==slot }
                val remoteEntry=if(revision==0L || previous?.cloudRevision==revision) null else {
                    val photo=payloadTransfers(scope,device,seed,::guard,"journal-photo")
                    val text=payloadTransfers(scope,device,seed,::guard,"journal-payload")
                    c.openJournalRevision(scope,remote,remote.getString("operationId"),revision-1,master,identity,readPayload=text::read,readPhoto={ desc ->
                        photo.read(JSONObject().put("payloadObject",desc.getString("objectId")).put("ciphertextSize",desc.getInt("size").toString())
                            .put("ciphertextSha256",desc.getString("sha256")))
                    })
                }
                db.withTransaction {
                    guard()
                    val protected=dao.initialize().moduleLocked
                    val current=dao.entry(id)
                    if(current!=null){
                        val link=rows.links(id).singleOrNull { it.scope==slot } ?: error("Journal first merge required")
                        check(link.cloudRevision<removed.getLong("revision") && current.needsReview==null)
                        val local=rows.localChange(id)?.takeIf { it.revision==current.revision && it.revision!=link.localRevision }
                        if(local==null && current.revision!=link.localRevision) error("Recover undated Journal edit before purge")
                        check(!db.editing(id)) { "Finish the local Journal edit before applying deletion" }
                        val draft=JournalStore(db).retainedEditDraft(current)
                        val wins=local!=null && NoteEdit(local.editedAtMillis*1000L,local.mutationId).isLaterThan(
                            NoteEdit(deletion.getLong("utcMicros"),deletion.getString("id")))
                        if(wins){
                            check(dao.entry(target)==null)
                            dao.insert(current.copy(id=target,deletedAt=null,revision=1))
                            rows.recordChange(requireNotNull(local).copy(entryId=target,revision=1))
                            rows.link(com.jeerovan.comfer.journals.JournalSyncLink(slot,target,0,-1))
                            if(draft!=null){
                                dao.putDraft(draft.copy(key="edit:$target",entryId=target,baseRevision=1))
                                dao.removeDraft("edit:$id")
                            }
                        } else check(draft==null) { "Finish the local draft before purge" }
                        check(rows.removeAcceptedPurge(id,current.revision)==1)
                        dao.deleteSegments(id)
                    }
                    val linked=rows.links(target).singleOrNull { it.scope==slot }
                    val localTarget=dao.entry(target)
                    if(remoteEntry!=null) {
                        val doc=remoteEntry.document
                        check(doc.getString("id")==target)
                        if(localTarget!=null && linked==null) error("Journal first merge required")
                        val local=if(localTarget==null || linked?.localRevision==localTarget.revision) null else
                            requireNotNull(rows.localChange(target)).also { check(it.revision==localTarget.revision) }
                        val edit=doc.getJSONObject("edit")
                        val comparison=local?.let { compareValuesBy(NoteEdit(it.editedAtMillis*1000L,it.mutationId),NoteEdit(edit.getLong("utcMicros"),edit.getString("id")),{ e->e.utcMicros },{ e->e.id }) }
                        if(comparison!=null && comparison>0) {
                            rows.link(com.jeerovan.comfer.journals.JournalSyncLink(slot,target,revision,-1))
                            publish=true
                        } else if(comparison==0) {
                            rows.link(com.jeerovan.comfer.journals.JournalSyncLink(slot,target,revision,requireNotNull(localTarget).revision))
                        } else {
                            check((localTarget == null || JournalStore(db).retainedEditDraft(localTarget) == null) && localTarget?.needsReview==null)
                            val photo=remoteEntry.photo?.let { bytes ->
                                val image=UUID.randomUUID().toString()+".jpg"
                                com.jeerovan.comfer.journals.JournalMedia(context).write(image,bytes,protected)
                                image
                            }
                            val localRevision=(localTarget?.revision ?: -1L)+1
                            val entry=com.jeerovan.comfer.journals.JournalEntry(target,doc.getLong("day"),doc.optString("sourceZone","UTC"),
                                doc.getLong("createdUtcMillis"),edit.getLong("utcMicros")/1000L,doc.getString("text"),photo,localRevision,
                                if(doc.has("deletedAt")) doc.getLong("deletedAt") else null)
                            if(localTarget==null) dao.insert(entry) else dao.update(entry)
                            rows.link(com.jeerovan.comfer.journals.JournalSyncLink(slot,target,revision,localRevision))
                        }
                    } else if(localTarget!=null && linked?.localRevision!=localTarget.revision) {
                        check(linked!=null && linked.cloudRevision==revision)
                        publish=true
                    }
                }
                target
            } finally { seed.fill(0);master.fill(0);identity.fill(0) }
        }
        if(publish){
            val link=rows.links(replacement).single { it.scope==slot }
            check(publishJournalCreation(scope,replacement,link.cloudRevision,recovering=true))
        }
        replacement
    }

    private data class PublishedSource(val wire:String, val operation:String, val note:com.jeerovan.comfer.notes.Note)

    private fun deviceHeaders(s:EnrollmentScope, device:String, seed:ByteArray, token:String, method:String,
                              path:String, bytes:ByteArray, ownership:ByteArray? = null): Map<String,String> {
        val now=(System.currentTimeMillis()/1000).toString()
        val nonce=c.encode(c.fresh())
        val fields=arrayOf(s.owner,s.account,device,method,path,now,nonce,c.hex(bytes),c.hex(token.toByteArray()))
        return buildMap {
            put("x-comfer-device",device); put("x-comfer-time",now); put("x-comfer-nonce",nonce)
            put("x-comfer-signature",c.sign(seed,c.tuple("comfer",1,"device-request","comfer-sync-v1",*fields)))
            if(ownership!=null) put("x-comfer-ownership",c.sign(ownership,c.tuple("comfer",1,
                if(path=="/v1/devices/membership") "trust-device" else "enrollment",account.origin,account.issuer,*fields)))
        }
    }

    private fun payloadTransfers(scope: EnrollmentScope, device: String, seed: ByteArray, guard: ()->Unit, purpose: String = "entity-payload") =
        LauncherNotePayloads(context,slot(scope),scope,guard,
            { path,body -> signed(scope,path,body,device,seed,null) },
            { lease,number,length -> account.downloadPhotoPart(scope.generation,lease,scope.owner,length,number) { token,path ->
                deviceHeaders(scope,device,seed,token,"GET",path,byteArrayOf())
            } },
            { lease,number,bytes -> account.uploadPhotoPart(scope.generation,lease,scope.owner,bytes,number) { token,path ->
                deviceHeaders(scope,device,seed,token,"PUT",path,bytes)
            } }, purpose)

    private fun photoReader(scope:EnrollmentScope, device:String, seed:ByteArray, master:ByteArray,
                            guard:()->Unit, received:((JSONObject,ByteArray)->Unit)?=null): (JSONObject)->NoteImage {
        return { descriptor ->
            guard()
            require(descriptor.keys().asSequence().toSet() == setOf("objectId","size","sha256","nonce","key"))
            val objectId=descriptor.getString("objectId")
            require(canonicalNoteId(objectId))
            val size=descriptor.getInt("size")
            require(size in 17..300_016)
            val requested=UUID.randomUUID().toString()
            val query=JSONObject().put("version",1).put("generation",scope.generation)
                .put("direction","download").put("objectId",objectId)
            val reply=try {
                signed(scope,"objects/leases",query.put("leaseId",requested),device,seed,null)
                    .also { require(it.getString("leaseId")==requested) }
            } catch (e:BillingResponse) {
                if(e.status!=429 || e.reason!="object_transfer_limit") throw e
                query.remove("leaseId")
                try { signed(scope,"objects/leases",query.put("resume",true),device,seed,null) }
                catch (resume:BillingResponse) {
                    if(resume.reason in setOf("invalid_request","object_transfer_unknown")) throw e
                    throw resume
                }
            }
            val lease=reply.getString("leaseId")
            require(canonicalNoteId(lease))
            require(reply.getString("generation")==scope.generation && reply.getString("direction")=="download" &&
                reply.getString("purpose")=="media" && reply.getString("objectId")==objectId &&
                reply.getInt("partCount")==1 && reply.getInt("partBytes")==5*1024*1024 && reply.getInt("keyEpoch")==1 &&
                reply.getString("ciphertextSize")==size.toString() && reply.getString("ciphertextSha256")==descriptor.getString("sha256"))
            guard()
            val bytes=account.downloadPhotoPart(scope.generation,lease,scope.owner,size) { token,path ->
                deviceHeaders(scope,device,seed,token,"GET",path,byteArrayOf())
            }
            val plain=c.openPhoto(scope,descriptor,bytes,master)
            try {
                guard()
                val bounds=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
                android.graphics.BitmapFactory.decodeByteArray(plain,0,plain.size,bounds)
                require(bounds.outMimeType in setOf("image/png","image/jpeg") && bounds.outWidth in 1..1440 && bounds.outHeight in 1..1440)
                received?.invoke(descriptor,plain)
                NoteImage(id=objectId,jpeg=android.util.Base64.encodeToString(plain,android.util.Base64.NO_WRAP),
                    width=bounds.outWidth,height=bounds.outHeight)
            } finally { plain.fill(0) }
        }
    }

    private fun signed(s: EnrollmentScope,path: String, body: JSONObject, deviceId: String,seed: ByteArray,ownership: ByteArray?): JSONObject {
        val notes = !body.has("taskSchemaVersion") && !body.has("journalSchemaVersion")
        if(path=="sync/feed" && notes) body.put("noteSchemaVersion",2).put("noteOrderVersion",2).put("notePhotoVersion",2)
        if (BuildConfig.COMFER_JOURNAL_SYNC && BuildConfig.COMFER_JOURNAL_READER && path == "sync/feed" && !body.has("journalSchemaVersion"))
            body.put("journalReaderVersion", 3)
        val noteRead = notes && (path=="sync/feed" || path=="sync/state" || path.startsWith("sync/bootstrap/"))
        if (noteRead && formatProtocol!=false) body.put("noteFormatVersion",1)
        if (noteRead && payloadProtocol!=false) body.put("notePayloadVersion",1)
        fun perform()=account.enrollmentRequest(path,body,s.owner) { token ->
            deviceHeaders(s,deviceId,seed,token,"POST","/v1/"+path,body.toString().toByteArray(),ownership)
        }.second
        while(true) {
            try { return perform() } catch(e:BillingResponse) {
                if(noteRead && body.has("noteFormatVersion") && e.status==400 && e.reason=="invalid_request") {
                    body.remove("noteFormatVersion")
                    try { return perform().also { formatProtocol=false } }
                    catch(legacy:BillingResponse) { if(legacy.status!=400 || legacy.reason!="invalid_request") throw legacy }
                }
                if(noteRead && body.has("notePayloadVersion") && e.status==400 && e.reason=="invalid_request") {
                    body.remove("notePayloadVersion")
                    try { return perform().also { payloadProtocol=false } }
                    catch(legacy:BillingResponse) { if(legacy.status!=400 || legacy.reason!="invalid_request") throw legacy }
                }
                if(path!="sync/feed" || !notes) throw e
                val unknown=e.status==400 && e.reason=="invalid_request"
                if(body.has("notePhotoVersion") && (unknown || (e.status==426 && e.reason=="unsupported_note_photos"))) {
                    body.remove("notePhotoVersion")
                } else if(body.has("noteOrderVersion") && (unknown || (e.status==426 && e.reason=="unsupported_note_order"))) {
                    body.remove("noteOrderVersion")
                } else throw e
            }
        }
    }

    suspend fun trustDevice(s: EnrollmentScope, phrase: String) = withContext(Dispatchers.IO) {
        check(s.ownerProof != null)
        RandomAccessFile(File(context.noBackupFilesDir,slot(s)+".lock"),"rw").use { guard ->
            guard.channel.tryLock().use { lock ->
                checkNotNull(lock)
                val store = file(s)
                val local = requireNotNull(store.read())
                check(local.getBoolean("active"))
                val id = local.getString("id")
                val raw = try { c.entropy(phrase,dictionary) } catch (_: IllegalArgumentException) { throw WrongRecoveryWords() }
                val ownership = try { c.derive(raw,s.account,"ownership-sign") } finally { raw.fill(0) }
                try {
                    if (c.publicKey(ownership) != s.root?.getString("ownershipPublicKey")) throw WrongRecoveryWords()
                    val seed = c.decode(local.getString("seed"),32)
                    var verified: Boolean? = null
                    val status = try { membership(s,id,seed,ownership) { verified=it } } finally { seed.fill(0) }
                    check(status=="active" && verified==true)
                    synchronized(InstallationLossWatch) {
                        synchronized(UnassignedLoss) {
                            check(!UnassignedLoss.recorded(context,c.hex(c.tuple(slot(s),id))))
                            val current=requireNotNull(store.read())
                            check(current.optBoolean("active") && current.getString("id")==id &&
                                  current.getString("seed")==local.getString("seed"))
                            store.write(current.put("ownerSigningSeed",c.encode(ownership)))
                        }
                    }
                    s.ownerProof=true
                } finally { ownership.fill(0) }
            }
        }
    }

    suspend fun confirm(s: EnrollmentScope, phrase: String) = withContext(Dispatchers.IO) {
        RandomAccessFile(File(context.noBackupFilesDir,slot(s)+".lock"),"rw").use { lockFile ->
            lockFile.channel.tryLock().use { lock ->
                checkNotNull(lock)
                val raw = try { c.entropy(phrase,dictionary) } catch (_: IllegalArgumentException) { throw WrongRecoveryWords() }
                try { register(s,raw) } finally { raw.fill(0) }
            }
        }
    }
    // Caller holds the installation lock. A delayed denial cannot overwrite a newer grant.
    private fun replaceRevokedGrant(s: EnrollmentScope, revoked: JSONObject) {
        val store = file(s)
        val current = requireNotNull(store.read())
        check(current.getString("id") == revoked.getString("id") &&
            current.getBoolean("active") == revoked.getBoolean("active"))
        val seed = c.fresh()
        try {
            val candidate = JSONObject().put("active",false).put("id",UUID.randomUUID().toString())
                .put("seed",c.encode(seed))
            for (key in listOf("master","identity","epoch")) {
                if (current.has(key)) candidate.put(key,current.get(key))
            }
            reviewStore(s).clear()
            store.write(candidate)
        } finally { seed.fill(0) }
    }

    private fun register(s: EnrollmentScope, raw: ByteArray) {
        check(s.covered)
        val store = file(s)
        val pending = store.read()
        check(pending?.optBoolean("active")!=true)
        val ownership = c.derive(raw,s.account,"ownership-sign")
        val wrapping = c.derive(raw,s.account,"recovery-wrap")
        try {
            val publicOwner = c.publicKey(ownership)
            val root = s.root ?: pending?.optJSONObject("proposal") ?: c.root(s.account,s.generation,publicOwner,wrapping)
            if (root.getString("ownershipPublicKey") != publicOwner) throw WrongRecoveryWords()
            val (master,identity) = c.unlock(s.account,s.generation,root,wrapping)
            try {
                val seed = pending?.getString("seed")?.let { c.decode(it,32) } ?: c.fresh()
                try {
                    val id = pending?.getString("id") ?: UUID.randomUUID().toString()
                    val record = JSONObject().put("active",false).put("id",id).put("seed",c.encode(seed))
                    if (pending?.has("master") == true) {
                        check(pending.getString("master") == c.encode(master) &&
                            pending.getString("identity") == c.encode(identity))
                        for (key in listOf("master","identity","epoch")) record.put(key,pending.get(key))
                    }
                    val body = JSONObject().put("version",1).put("generation",s.generation)
                        .put("device",JSONObject().put("id",id).put("publicKey",c.publicKey(seed)))
                    if (s.deviceDirectory) {
                        val profile = pending?.optJSONObject("profile") ?: deviceProfile()
                        record.put("profile",profile)
                        body.getJSONObject("device").put("profile",profile)
                    }
                    if (s.root==null) { record.put("proposal",root); body.put("root",root) }
                    if (pending?.has("pendingEntropy") == true && pending.optJSONObject("proposal")?.optString("ownershipPublicKey") == publicOwner) {
                        record.put("pendingEntropy",pending.getString("pendingEntropy")).put("proposal",root)
                    }
                    store.write(record)
                    val path = if(s.root==null) "enrollment/root" else "enrollment/devices"
                    val reply = try { signed(s,path,body,id,seed,ownership) }
                    catch (error: BillingResponse) {
                        if (s.root != null && error.status == 403 && error.reason == "device_revoked" &&
                            membership(s,id,seed) == "removed")
                            replaceRevokedGrant(s,record)
                        throw error
                    }
                    check(reply.getInt("version")==1 && reply.getString("deviceId")==id &&
                        reply.getString("accountId")==s.account && reply.getString("generation")==s.generation)
                    record.remove("proposal")
                    record.remove("pendingEntropy")
                    InstallationLossWatch.remember(context,account.origin,s,slot(s),id,seed)
                    store.write(record.put("active",true).put("ownerSigningSeed",c.encode(ownership)).put("epoch",record.optInt("epoch",1)).put("master",c.encode(master)).put("identity",c.encode(identity)))
                    s.ownerProof=true
                } finally { seed.fill(0) }
            } finally { master.fill(0); identity.fill(0) }
        } finally { ownership.fill(0); wrapping.fill(0) }
    }
}

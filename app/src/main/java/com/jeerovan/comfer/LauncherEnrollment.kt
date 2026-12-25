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

internal enum class JournalPublishMode { SYNC, PREPARE_OFFLINE, REPLAY_ENCRYPTED }
internal enum class EnrollmentStep { New, Recover, Billing, Renew, Linked }
internal data class EnrollmentScope(val owner: String, val account: String, val generation: String, val root: JSONObject?, val covered: Boolean = true, val deviceDirectory: Boolean = false) {
    var ownerProof: Boolean? = null
    var lossReporting = false
    var reported: String? = null
    var latestRoot: JSONObject? = null
    val needsPhrase get() = latestRoot != null && ownerProof == false
    val canReport get() = lossReporting && reported == null && ownerProof == true
    var resetOwner: Pair<String,Long>? = null
}
internal class WrongRecoveryWords : Exception()

internal class LauncherEnrollment(
    private val context: Context,
    private val account: PlayBillingAccount,
    private val stopReportedProcess: () -> Unit = { android.os.Process.killProcess(android.os.Process.myPid()) },
) {
    @Volatile private var formatProtocol: Boolean?=null
    @Volatile private var requestedNoteFormat=2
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
            "active" -> {
                s.lossReporting = reply.optBoolean("lossReporting")
                s.reported = reply.optJSONObject("protectionRequired")?.let {
                    check(it.getInt("keyEpoch")==reply.optInt("keyEpoch",1))
                    it.getString("deviceId").also { target -> check(target!=id && UUID.fromString(target).toString()==target) }
                }
                s.latestRoot = reply.optJSONObject("currentRoot")
                onProof(reply.opt("ownerProof") as? Boolean)
                status
            }
            "removed" -> { WorkspaceRemoval.block(context,slot(s),id); status }
            "lost_or_stolen" -> {
                val epoch = reply.get("lossEpoch")
                check(epoch is Int && epoch > 0)
                check(file(s).read()?.getString("id") == id)
                val digest = c.hex(c.tuple(slot(s), id))
                synchronized(InstallationLossWatch) {
                    val store = file(s)
                    val saved = requireNotNull(store.read())
                    check(saved.getString("id") == id)
                    if (account.recordLoss(context,slot(s),digest,LauncherHomes.active(context),s.account,s.generation)) {
                        try {
                            reviewStore(s).clear()
                            store.clear()
                            WorkspaceRemoval.cancelReminders(context)
                        } finally { stopReportedProcess() }
                    }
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
            if (status == "active" && s.needsPhrase && local.has("protection")) {
                val proposal = JSONObject(local.getJSONObject("protection").getString("body"))
                if (proposal.getJSONObject("root").getString("ownershipPublicKey") ==
                        s.latestRoot?.getString("ownershipPublicKey")) {
                    RandomAccessFile(File(context.noBackupFilesDir,slot(s)+".lock"),"rw").use { guard ->
                        guard.channel.tryLock().use { lock ->
                            checkNotNull(lock)
                            val saved = requireNotNull(file(s).read())
                            check(saved.getString("id")==id && saved.getBoolean("active"))
                            adopt(s,saved,c.decode(saved.getJSONObject("protection").getString("entropy"),32))
                        }
                    }
                }
            }
            if (status == "active" || s.covered) InstallationLossWatch.remember(context,account.origin,s,slot(s),id,seed)
            if (status == "active") WorkspaceRemoval.resume(context,slot(s),id)
            return if (s.covered) EnrollmentStep.Linked else EnrollmentStep.Renew
        } finally { seed.fill(0) }
    }

    private fun resetEligibility(s: EnrollmentScope, response: JSONObject) {
        if (s.account.isEmpty()) return
        if (InstallationLossWatch.hasWorkspace(context,account.origin,s.account,slot(s)))
            throw BillingResponse(409,"retirement_pending")
        if (response.opt("resetAvailable") == true && s.root != null && !WorkspaceRemoval.locked &&
            file(s).read() == null && !InstallationLossWatch.hasWorkspace(context,account.origin,s.account))
            s.resetOwner = account.localOwner()?.takeIf { it.first == s.owner }
    }

    private fun requireReset(s: EnrollmentScope): Pair<String,Long> {
        val owner = requireNotNull(s.resetOwner)
        check(owner == account.localOwner() && s.root != null && !WorkspaceRemoval.locked &&
            file(s).read() == null && !InstallationLossWatch.hasWorkspace(context,account.origin,s.account))
        return owner
    }

    private suspend fun reset(s: EnrollmentScope, code: String?, current: () -> Boolean) =
        withContext(Dispatchers.IO) {
            val owner = requireReset(s)
            val name = slot(s)
            RandomAccessFile(File(context.noBackupFilesDir,"$name.lock"),"rw").use { file ->
                file.channel.tryLock().use { guard ->
                    checkNotNull(guard)
                    val intent = BillingSessionFile(context,"$name.reset",name)
                    val saved = intent.read()?.getString("requestId")
                    val id = saved ?: UUID.randomUUID().toString()
                    val body = JSONObject().put("version",1).put("requestId",id).put("generation",s.generation)
                    fun verify() {
                        check(current() && owner == requireReset(s) && intent.read()?.getString("requestId") == id)
                    }
                    if (code == null) {
                        intent.write(JSONObject().put("requestId",id))
                        verify()
                    } else check(saved == id && Regex("[0-9]{6}").matches(code))
                    val result = if (code == null)
                        account.enrollmentRequest("sync/reset/prepare", body, s.owner).second
                    else account.confirmReset(owner,code,body.put("confirm",true),::verify)
                    verify()
                    check(result.get("version")==1 && result.getString("generation")==s.generation &&
                        result.getString("resetDigest")==c.hex(id.toByteArray()) &&
                        result.getString("state")== (if(code==null) "verify_email" else "accepted"))
                    if (code == null) account.send(account.resetEmail(owner)) else {
                        s.resetOwner = null
                        intent.clear()
                    }
                }
            }
        }

    suspend fun requestResetCode(s: EnrollmentScope, current: () -> Boolean) = reset(s,null,current)
    suspend fun confirmReset(s: EnrollmentScope, code: String, current: () -> Boolean) = reset(s,code,current)

    suspend fun prepare(): Pair<EnrollmentScope,EnrollmentStep> = withContext(Dispatchers.IO) {
        val (owner,result) = try {
            account.enrollmentRequest("enrollment/prepare",JSONObject().put("version",1))
        } catch (e: BillingResponse) {
            if (e.status!=403 || e.reason!="access_denied") throw e
            val (subject,preview)=account.enrollmentRequest("enrollment/inspect",JSONObject().put("version",1))
            check(preview.getInt("version")==1 && preview.has("recovery"))
            val root=preview.optJSONObject("recovery")
            val s=EnrollmentScope(subject,root?.getString("accountId").orEmpty(),root?.getString("generation").orEmpty(),root,false,preview.optBoolean("deviceDirectory"))
            resetEligibility(s,preview)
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
        resetEligibility(scope,result)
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
                    val master = c.storedMasters(local)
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

    private suspend fun reviewExistingNotes(s:EnrollmentScope, visible:()->Boolean):LauncherNotesReview =
        withContext(Dispatchers.IO) {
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
            val master=c.storedMasters(grant)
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
        }

    private suspend fun confirmExistingNotes(s:EnrollmentScope, review:LauncherNotesReview, visible:()->Boolean) =
        withContext(Dispatchers.IO) {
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
        }

    /** Home may run without a Notes Activity or a viewing credential. */
    internal suspend fun syncNotesFromHome() {
        if (WorkspaceRemoval.locked) return
        val slot = creationScope() ?: return
        val notes = notesStore()
        if (notes.dao.state()?.moduleLocked == true) {
            replayProtectedNotes(notes)
            return
        }
        notes.initialize()
        syncEnrolledNotes(notes, background = true) {
            !WorkspaceRemoval.locked && creationScope() == slot
        }
    }

    /** Cloud opt-in authorizes a keep-both merge. Existing grants resume it on foreground or reconnect. */
    suspend fun syncEnrolledNotes(
        notes: NotesStore,
        prepared: EnrollmentScope? = null,
        background: Boolean = false,
        current: () -> Boolean = { true },
    ) {
        notes.finishInterruptedNotes()
        replayProtectedNotes(notes)
        if (!background && NotesSession.unlocked()) prepareProtectedNotes(notes)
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
            // Home and Notes may start together. Keep the first snapshot and
            // confirmation in one critical section so a waiter sees the
            // accepted merge before it can review the same source again.
            noteSyncMutex.withLock {
                val snapshot = reviewExistingNotes(scope, current)
                confirmExistingNotes(scope, snapshot, current)
            }
        } catch (accepted: NotesMergeAlreadyAccepted) {
            if (!accepted.verified && current()) refreshPublishedNotes(notes)
        }
    }

    suspend fun syncAfterEnrollment(scope: EnrollmentScope, current: () -> Boolean): Boolean {
        val notes = notesStore()
        syncEnrolledNotes(notes, scope, current = current)
        return notes.dao.mergeState(slot(scope))?.let { it.safety == null } == true
    }

    suspend fun resumeNotesMerge(s:EnrollmentScope):Boolean = withContext(Dispatchers.IO) {
        val notes=notesStore()
        val slot=slot(s)
        check(creationScope()==slot)
        notes.finishInterruptedNotes()
        refreshPublishedNotes(notes)
        notes.dao.mergeState(slot)?.let { it.safety==null }==true
    }

    private companion object { val noteSyncMutex = Mutex(); val taskSyncMutex = Mutex(); val layoutMutex = Mutex() }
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

    internal suspend fun replayProtectedNotes(notes: NotesStore) {
        val slot=creationScope() ?: return
        if(notes.dao.state()?.moduleLocked!=true && notes.dao.preparedProtectedNotes(slot).isEmpty() && notes.dao.linkedProtectedIds(slot).isEmpty()) return
        noteSyncMutex.withLock { syncPublishedNotes(notes,preparedOnly=true) }
    }

    private suspend fun syncPublishedNotes(notes: NotesStore, preparedOnly:Boolean=false) = withContext(Dispatchers.IO) {
        val files = context.noBackupFilesDir.listFiles { f ->
            f.name.startsWith("comfer.enrollment.v1.") && f.name.contains(".note.")
        }.orEmpty()
        if (!preparedOnly && files.isEmpty() && !notes.dao.hasNewPublications() && !notes.dao.hasMerge() && !notes.dao.hasPurges()) return@withContext
        val owner = account.localOwner() ?: return@withContext
        val scope = (if(preparedOnly) activeEnrollmentScope(owner) ?: return@withContext else notesScope?.takeIf { it.first == owner }?.second) ?: run {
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
        val savedMerge=notes.dao.mergeState(slot)
        val preparedIds=notes.dao.preparedProtectedNotes(slot)
        val protectedIds=if(preparedOnly) notes.dao.linkedProtectedIds(slot) else emptyList()
        val discoverLocked=preparedOnly && notes.dao.state()?.moduleLocked==true
        if (preparedOnly && !discoverLocked && preparedIds.isEmpty() && protectedIds.isEmpty()) return@withContext
        if (!discoverLocked && protectedIds.isEmpty() && preparedIds.isEmpty() && newIds.isEmpty() && associatedFiles().isEmpty() && savedMerge==null && notes.dao.purges(slot).isEmpty()) return@withContext
        val grant = file(scope).read()?.takeIf { it.optBoolean("active") } ?: return@withContext
        val device = grant.getString("id")
        val loss = c.hex(c.tuple(slot,device))
        if (UnassignedLoss.recorded(context,loss)) return@withContext
        val seed = c.decode(grant.getString("seed"),32)
        val master = c.storedMasters(grant)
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
            val merge = if (savedMerge != null && savedMerge.device != device) {
                account.ensureVerifiedSession(owner)
                verified {
                    check(!WorkspaceRemoval.locked && creationScope() == slot)
                    check(notes.dao.replaceMergeDevice(slot,savedMerge.device,device) == 1)
                }
                confirmedHeads = null
                savedMerge.copy(device=device, discoveryReady=false, discoveryCursor=null)
            } else savedMerge
            var binReady:Boolean?=null
            var positionedReady=false
            var formatReady=false
            var checklistReady=false
            var payloadReady=false
            var heldBin=false
            var needsNotesUpgrade=false
            var capabilityPage:JSONObject?=null
            var orderSupported=false
            var orderReady=false
            var labelHint:JSONObject?=null
            fun observeCapabilities(reply:JSONObject):JSONObject {
                if(reply.has("labelCursor")) labelHint=reply
                if(reply.has("noteFormatSyncReady")) formatProtocol=true
                formatReady=reply.optBoolean("noteFormatSyncReady")
                checklistReady=formatReady && reply.optBoolean("noteChecklistSyncReady")
                if(reply.has("notePayloadSyncReady")) payloadProtocol=true
                payloadReady=reply.optBoolean("notePayloadSyncReady")
                positionedReady=reply.optBoolean("photoPositionSyncReady")
                binReady=reply.optBoolean("binSyncReady")
                orderSupported=reply.has("datedNoteOrderReady")
                orderReady=reply.optBoolean("datedNoteOrderReady")
                return reply
            }
            suspend fun transferLabels() {
                val hint = labelHint ?: return
                if (merge == null || merge.device != device || notes.dao.mergeState(slot)?.safety != null) return
                syncNoteLabels(notes,slot,scope,master,hint,::verified) { body ->
                    signed(scope,"sync/labels",body,device,seed,null)
                }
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
            val assets=LauncherNotePhotos(context,slot,scope,master,::photoGuard)
            val payloads=payloadTransfers(scope,device,seed,::photoGuard)
            val outbox=ProtectedNoteOutbox(context,slot)
            val readPhoto=photoReader(scope,device,seed,master,::photoGuard,assets::received)
            val preparedPhotos=mutableMapOf<String,Map<String,Pair<String,JSONObject>>>()
            suspend fun preparePhotos(id:String) {
                if(!positionedReady || notes.dao.state()?.moduleLocked==true || notes.dao.note(id)?.protected!=false) return
                val head=notes.dao.syncHead(slot,id) ?: return
                if(head.pendingUpload!=null || (head.cloudRevision>0 && notes.matchesConfirmedHead(head,head.cloudRevision))) return
                val note=notes.note(id) ?: return
                if(!note.supportsPhotoOrPlainSync() || note.content.images.isEmpty() || (!formatReady && note.content.marks.isNotEmpty()) || (!checklistReady && note.content.hasChecklistIds)) return
                // Read the grant and stage assets before entering the verified Room
                // transaction. Its thread must never reacquire the outer loss lock.
                preparedPhotos[id]=note.content.images.associate { image ->
                    image.id to (image.jpeg to assets.stage(image))
                }
            }
            fun freezeMember(note:com.jeerovan.comfer.notes.Note,edit:com.jeerovan.comfer.notes.NoteEdit,base:Long,op:String):JSONObject? {
                if ((!formatReady && note.content.marks.isNotEmpty()) || (!checklistReady && note.content.hasChecklistIds)) return null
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
            var preparedPacket:PublishedUpload?=null
            fun submit(path:String,body:JSONObject):JSONObject {
                if(path=="sync/operations"){
                    if (needsNotesUpgrade) throw BillingResponse(426,"note_order_upgrade_required")
                    val member=body.getJSONArray("members").getJSONObject(0)
                    if((member.optJSONObject("envelope")?.optInt("schemaVersion") in setOf(2,4,6,8,10,12,14) || member.getString("action")=="delete") &&
                        !binAllowed()){
                        heldBin=true
                        throw BillingResponse(409,"bin_waiting_for_devices")
                    }
                }
                return try {
                    if(path=="sync/operations") {
                        binAllowed()
                        if(orderSupported) {
                            val packet=preparedPacket
                            if(packet==null) orderWriter.content(body)
                            else orderWriter.content(body) { packet.placement ?: throw com.jeerovan.comfer.notes.NotesLocked() }
                        }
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
                            assets.upload(id,
                                { path,request -> signed(scope,path,request,device,seed,null) },
                                { lease,bytes -> account.uploadPhotoPart(scope.generation,lease,scope.owner,bytes) { token,path ->
                                    deviceHeaders(scope,device,seed,token,"PUT",path,bytes)
                                } })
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
                    if (preparedPacket==null && (e.requiresNotesUpgrade || oversizedLegacyPacket)) verified {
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
                    if(preparedPacket!=null) notes.acknowledgePreparedNote(slot,upload,revision)
                    else notes.acknowledgePublishedNote(slot,upload,revision)
                    member.optJSONObject("envelope")?.let { payloads.acknowledged(it,upload.base==0L) }
                    orderWriter.acknowledged(member.getString("id"),body.getString("operationId"))
                }
            }
            fun indexCreation(id:String,upload:PublishedUpload,operation:String) {
                // Keep the established publication index for subsequent remote reads.
                synchronized(InstallationLossWatch) {
                    check(account.localOwner() == owner && !UnassignedLoss.recorded(context,loss))
                    val link = BillingSessionFile(context,"$prefix$operation",slot)
                    val existing = link.read()
                    if (existing == null) link.write(JSONObject().put("sourceId",id).put("body",upload.body))
                    else check(existing.getString("sourceId")==id && existing.getString("body")==upload.body)
                }
            }
            val staleProtected=mutableSetOf<String>()
            suspend fun sendPrepared(id:String):Boolean {
                val packet=notes.preparedProtectedNote(slot,id) ?: return false
                if(packet.collisionCopy?.acknowledged==true) return false
                val logicalId=packet.collisionCopy?.id ?: id
                val body=JSONObject(packet.body)
                val member=body.getJSONArray("members").getJSONObject(0)
                val schema=member.optJSONObject("envelope")?.optInt("schemaVersion")
                if(member.optString("action")!="put") return false
                check(body.getString("generation")==scope.generation && member.getString("id")==c.noteIdentity(identity,logicalId))
                if(creationScope()!=slot || account.localOwner()!=owner) return false
                binAllowed()
                if(!protectedNoteUploadReady(schema,positionedReady,formatReady,checklistReady)) return false
                if(member.getJSONObject("envelope").has("payloadObject") && !payloadReady) return false
                check(member.getString("baseRevision")==packet.base.toString())
                if(packet.base==0L) indexCreation(logicalId,packet,body.getString("operationId"))
                preparedPacket=packet
                try { send(packet) }
                catch (_:com.jeerovan.comfer.notes.NotesLocked) { return false /* Older packet needs local order on authorized open. */ }
                catch (failure:BillingResponse) {
                    if(failure.status==409 && failure.reason in setOf("photo_waiting_for_devices","note_format_waiting_for_devices","note_payload_waiting_for_devices")) return false
                    if(failure.status!=409 || failure.reason!="stale_revision") throw failure
                    if(packet.base>0) { staleProtected.add(id);return false }
                    // Receipts precede revision checks on the Worker. Verify the competing head
                    // before allocating a new logical ID or retiring the rejected operation.
                    val wire=member.getString("id")
                    val state=signed(scope,"sync/state",JSONObject().put("version",1).put("generation",scope.generation)
                        .put("identities",JSONArray().put(JSONObject().put("kind","note").put("id",wire))),device,seed,null)
                    val entities=state.getJSONArray("entities")
                    check(state.getInt("version")==1 && state.getString("generation")==scope.generation && entities.length()==1)
                    val peer=entities.getJSONObject(0)
                    val op=body.getString("operationId")
                    check(peer.getString("id")==wire && peer.getString("kind")=="note" && peer.getString("revision").toLong()>0 &&
                        peer.getString("action") in setOf("put","delete") && canonicalNoteId(peer.getString("operationId")) &&
                        peer.getString("operationId")!=op)
                    var retry=false
                    verified {
                        BillingSessionFile(context,"$prefix$op",slot).clear()
                        orderWriter.acknowledged(wire,op)
                        retry=outbox.change(notes,id) { stage ->
                            notes.retargetRejectedProtectedCreation(slot,packet) { target,saved ->
                                protectedCreationCopy(scope,saved,target,master,identity,outbox::read,stage)
                            }
                        }
                    }
                    return retry
                } finally { preparedPacket=null }
                return true
            }
            for (id in preparedIds) {
                // Acknowledging a packet can expose the most recent confirmed offline edit.
                if(sendPrepared(id)) sendPrepared(id)
            }
            if(preparedOnly) {
                fun receive(withPins:Boolean) = pullProtectedNoteHeads(scope,slot,protectedIds,identity,
                    BillingSessionFile(context,"$slot.protected-feed.$device",slot),merge?.discoveryCursor,
                    {path,body ->
                        if(withPins) body.put("noteObjectReferences",true)
                        signed(scope,path,body,device,seed,null).also {
                            if (path == "sync/feed") observeCapabilities(it)
                        }
                    }, withObjectPins=withPins,
                    discover=if(discoverLocked) { row,linkedId ->
                        stageProtectedDiscovery(notes,row,linkedId,withPins,::verified,payloads::read) { id ->
                            photoGuard()
                            downloadPinnedNotePhoto(scope,device,seed,id,::photoGuard)
                        }
                    } else null) { rows,checkpoint ->
                    verified { if(rows.isNotEmpty()) notes.receiveProtectedNotes(rows);checkpoint?.invoke() }
                }
                if(discoverLocked || protectedIds.isNotEmpty()) {
                    try { receive(discoverLocked) } catch(e:BillingResponse) {
                        if(!discoverLocked || e.status!=400 || e.reason!="invalid_request") throw e
                        // The legacy checkpoint must not stand in for a snapshot that includes object pins.
                        receive(false)
                    }
                }
                for(id in staleProtected.toList()) {
                    var resolved=false
                    verified {
                        resolved=outbox.change(notes,id) { stage ->
                            val wire=c.noteIdentity(identity,id)
                            val row=notes.dao.discovery(slot,wire)
                            val box=row?.let { JSONObject(it.member).optJSONObject("envelope") }
                            val bytes=if(row!=null && box?.has("payloadObject")==true)
                                ProtectedNoteBody(row,box).load(notes) else null
                            notes.resolveProtectedUpdate(slot,id) { local,peer ->
                                val readRemote: ((JSONObject)->ByteArray)? = if(bytes!=null &&
                                    row?.operation==peer.operation && row.revision==peer.revision) { _ -> bytes } else null
                                resolveProtectedNoteConflict(scope,local,peer,master,identity,outbox::read,stage,readRemote)
                            }
                        }
                    }
                    if(resolved) sendPrepared(id)
                }
                // The ledger can advance while viewing is locked. prepareLabels
                // projects the assignments onto protected rows at the next unlock.
                transferLabels()
                return@withContext
            }
            val purgeReader=LauncherNoteSnapshot(scope,master,identity,::submit).withPhotos(readPhoto,payloads::read)
            syncNotePurges(notes,slot,scope,identity,master,purgeReader,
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
                        .put("noteOrderVersion",2).put("members",JSONArray().put(member)).apply { if(formatProtocol==true) put("noteFormatVersion",if (note.content.hasChecklistIds) 2 else 1); if(positionedReady) put("notePhotoVersion",2); if(payloadProtocol==true) put("notePayloadVersion",1) }.toString()
                } ?: return null
                val operation = JSONObject(upload.body).getString("operationId")
                indexCreation(id,upload,operation)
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
                            val marker=purgeReader.openDeletion(head,head.getString("operationId"))
                            return@mapIndexedNotNull com.jeerovan.comfer.notes.PublishedNoteChange(
                                source.note,revision,null,marker?.first,replacement=marker?.second)
                        }
                        if (head.optString("action")!="put") return@mapIndexedNotNull null
                        val revision=head.getString("revision").toLong()
                        check(revision>0)
                        val localHead=heads[source]
                        val envelope = head.getJSONObject("envelope")
                        val referencesObjects = envelope.has("payloadObject") || envelope.getInt("schemaVersion") in setOf(3,4,5,6,9,10,13,14)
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
                                .put("operationId",operation).put("noteOrderVersion",2).put("members",JSONArray().put(member)).apply { if(formatProtocol==true) put("noteFormatVersion",if (note.content.hasChecklistIds) 2 else 1); if(positionedReady) put("notePhotoVersion",2); if(payloadProtocol==true) put("notePayloadVersion",1) }.toString()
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
            // Reconciliation can turn a later edit of a retired ID into a
            // new creation. Publish it now, even if no further UI event occurs.
            for (id in notes.dao.newPublications(slot) - newIds.toSet()) publishCreation(id)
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
            transferLabels()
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
            val master=c.storedMasters(grant)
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
        account.ensureVerifiedSession(owner)
    }

    private fun openJournalRead(scope: EnrollmentScope, slot: String, store: JournalStore, member: JSONObject,
                                op: String, master: ByteArray, identity: ByteArray, readText: (JSONObject) -> ByteArray,
                                readPhoto: (JSONObject) -> ByteArray): JournalRead {
        val revision = member.getLong("revision")
        check(revision > 0 && member.getString("kind") == "journal")
        if (member.getString("action") == "delete") {
            val marker = c.openTaskDeletion(scope, member, op, revision - 1, master, identity, "journal")
            return JournalRead(apply = {
                LauncherJournalCollision(context, slot).project(store, marker.getString("id"), op, revision)
                store.receiveDeletion(slot, revision, marker)
            })
        }
        val result = c.openJournalRevision(scope, member, op, revision - 1, master, identity,
            readPayload = readText, readPhoto = readPhoto)
        return JournalRead(apply = {
            LauncherJournalCollision(context, slot).project(store, result.document.getString("id"), op, revision)
            store.receivePut(slot, revision, result.document, result.photo) {
                result.photo?.let { bytes ->
                    val name = UUID.randomUUID().toString() + ".jpg"
                    JournalMedia(context).write(name, bytes, store.dao.initialize().moduleLocked)
                    name
                }
            }
        }, release = { result.photo?.fill(0) })
    }

    /** Apply whole operations in receipt order. The view may unlock with no network. */
    private suspend fun applyReceivedJournals(scope: EnrollmentScope, store: JournalStore) = noteSyncMutex.withLock {
        val slot = slot(scope)
        val rows = store.db.rawDao()
        if (!rows.hasDeliveries(slot)) return@withLock
        val owner = account.localOwner() ?: return@withLock
        if (owner.first != scope.owner || !account.canApplySavedDelivery(owner)) return@withLock
        val grant = file(scope).read() ?: return@withLock
        val device = grant.getString("id")
        val loss = c.hex(c.tuple(slot, device))
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!
        suspend fun guard() {
            job.ensureActive()
            val current = file(scope).read()
            check(current?.optBoolean("active") == true && current.getString("id") == device &&
                creationScope() == slot && !UnassignedLoss.recorded(context, loss) && account.canApplySavedDelivery(owner))
            if (JournalProtection.requiresAuthentication(context)) JournalProtection.requireAuthorization()
        }
        guard()
        val identity = c.decode(grant.getString("identity"), 32)
        val master = c.storedMasters(grant)
        try {
            while (store.db.withTransaction {
                var next = rows.firstDelivery(slot) ?: return@withTransaction false
                val op = next.operation
                do {
                    guard()
                    val text = rows.deliveryBytes(next.sequence, "text")
                    val photo = rows.deliveryBytes(next.sequence, "photo")
                    openJournalRead(scope, slot, store, JSONObject(next.member), op, master, identity,
                        { requireNotNull(text) }, { requireNotNull(photo) }).use { it.apply() }
                    check(rows.finishDelivery(slot, next.sequence) == 1)
                    next = rows.firstDelivery(slot) ?: break
                } while (next.operation == op)
                guard()
                true
            }) { /* Continue with the next complete operation. */ }
        } finally { identity.fill(0); master.fill(0) }
    }

    private suspend fun pullJournals(scope: EnrollmentScope, store: JournalStore) = noteSyncMutex.withLock {
        val owner = requireNotNull(account.localOwner())
        val slot = slot(scope)
        check(owner.first == scope.owner && creationScope() == slot)
        val grant = requireNotNull(file(scope).read())
        val device = grant.getString("id")
        val loss = c.hex(c.tuple(slot, device))
        prepareJournalAccess(owner, grant, loss)
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!
        fun guard() {
            job.ensureActive()
            check(creationScope() == slot && !UnassignedLoss.recorded(context, loss))
            val active = file(scope).read()
            check(active?.optBoolean("active") == true && active.getString("id") == device)
            account.applyForVerifiedSession(owner) {}
        }
        val seed = c.decode(grant.getString("seed"), 32)
        val identity = c.decode(grant.getString("identity"), 32)
        val master = c.storedMasters(grant)
        try {
            val photos = payloadTransfers(scope, device, seed, ::guard, "journal-photo")
            val texts = payloadTransfers(scope, device, seed, ::guard, "journal-payload")
            val rows = store.db.rawDao()
            fun prepare(member: JSONObject, op: String): JournalRead {
                guard()
                var text: ByteArray? = null
                var photo: ByteArray? = null
                val verified = openJournalRead(scope, slot, store, member, op, master, identity,
                    { box -> texts.read(box).also { text = it } },
                    { d -> photos.read(JSONObject().put("payloadObject", d.getString("objectId"))
                        .put("ciphertextSize", d.getInt("size").toString()).put("ciphertextSha256", d.getString("sha256"))).also { photo = it } })
                return JournalRead(apply = {
                    guard()
                    if (rows.storageState()?.moduleLocked == true || rows.hasDeliveries(slot))
                        rows.queueDelivery(slot, member, op, text, photo)
                    else verified.apply()
                }, release = verified::close)
            }
            LauncherJournalReader(store, slot, scope.generation, ::guard, { path, body ->
                guard()
                signed(scope, path, body.put("version", 1).put("generation", scope.generation)
                    .put("journalSchemaVersion", 3), device, seed, null).also { guard() }
            }, ::prepare).pull()
        } finally { seed.fill(0); identity.fill(0); master.fill(0) }
    }

    private suspend fun finishJournalPull(scope: EnrollmentScope, store: JournalStore) {
        pullJournals(scope, store)
        applyReceivedJournals(scope, store)
        val owner = requireNotNull(account.localOwner())
        val slot = slot(scope)
        noteSyncMutex.withLock {
            store.stageUnassigned(slot) {
                check(creationScope() == slot && owner.first == scope.owner)
                account.applyForVerifiedSession(owner) {}
                if (JournalProtection.enabled(context)) JournalProtection.requireAuthorization()
            }
        }
    }

    /** Stage a confirmed inline creation while the device permits viewing it. No network request
     * or billing refresh is needed to prepare ciphertext for the enrolled account. */
    internal suspend fun prepareProtectedNotes(notes: NotesStore, noteId: String? = null) = withContext(Dispatchers.IO) {
        val owner = account.localOwner() ?: return@withContext
        if (!account.canApplySavedDelivery(owner)) return@withContext
        val scope = activeEnrollmentScope(owner) ?: return@withContext
        val slot = slot(scope)
        val unlocked=NotesSession.unlocked()
        val prepared=if(unlocked) noteId?.let(::listOf) ?: notes.dao.preparedProtectedNotes(slot) else emptyList()
        val ids=if(unlocked && noteId==null) notes.dao.protectedNotesWithoutPacket(slot) + prepared else prepared
        val unassigned=if(noteId==null && NotesSession.unlocked()) notes.dao.unassignedProtectedNotes() else emptyList()
        val discoveries=if(noteId==null) notes.dao.discoveryIds(slot) else emptyList()
        if (ids.isEmpty() && discoveries.isEmpty() && unassigned.isEmpty()) return@withContext
        val grant = file(scope).read()?.takeIf { it.optBoolean("active") } ?: return@withContext
        val loss = c.hex(c.tuple(slot,grant.getString("id")))
        val master = c.storedMasters(grant)
        val assets=LauncherNotePhotos(context,slot,scope,master) {
            check(creationScope()==slot && !UnassignedLoss.recorded(context,loss) && account.canApplySavedDelivery(owner))
        }
        try {
            val identity = c.decode(grant.getString("identity"),32)
            try {
                val moved=mutableListOf<String>()
                if(NotesSession.unlocked()) {
                    for(id in prepared) {
                        synchronized(InstallationLossWatch) {
                            check(creationScope()==slot && !UnassignedLoss.recorded(context,loss))
                            account.applyForSavedDelivery(owner) {
                                kotlinx.coroutines.runBlocking { notes.materializeProtectedCopy(slot,id) }?.let(moved::add)
                            }
                        }
                    }
                }
                if(unassigned.isNotEmpty()) {
                    // An older publisher may have recorded ownership in a file before creating its Room head.
                    val publishedIds=context.noBackupFilesDir.listFiles().orEmpty().mapNotNull { entry ->
                        val fileSlot=entry.name.substringBefore(".note.")
                        if(!fileSlot.startsWith("comfer.enrollment.v1.") || fileSlot==entry.name ||
                            !canonicalNoteId(entry.name.substringAfter(".note."))) return@mapNotNull null
                        requireNotNull(BillingSessionFile(context,entry.name,fileSlot).read()).getString("sourceId")
                    }.toSet()
                    for(id in unassigned) {
                        if(id in publishedIds) continue
                        synchronized(InstallationLossWatch) {
                            check(creationScope()==slot && !UnassignedLoss.recorded(context,loss))
                            account.applyForSavedDelivery(owner) {
                                kotlinx.coroutines.runBlocking { notes.adoptProtectedNote(slot,id) }
                            }
                        }
                    }
                }
                for(wire in discoveries) {
                    val row=notes.dao.discovery(slot,wire) ?: continue
                    val member=JSONObject(row.member)
                    synchronized(InstallationLossWatch) {
                        check(creationScope()==slot && !UnassignedLoss.recorded(context,loss))
                        account.applyForSavedDelivery(owner) {
                            if(member.getString("action")=="delete") {
                                kotlinx.coroutines.runBlocking { notes.dao.clearDiscovery(slot,wire,row.revision) }
                            } else {
                                applyProtectedDiscovery(notes,row,scope,master,identity) { descriptor,bytes ->
                                    decodeNotePhoto(scope,descriptor,bytes,master,assets::received)
                                }
                            }
                        }
                    }
                }
                // A collision can move a local creation to a new ID inside applyDiscovery.
                val candidates=if(discoveries.isNotEmpty() && NotesSession.unlocked())
                    (ids + notes.dao.protectedNotesWithoutPacket(slot)).distinct() else ids + unassigned
                for (id in (candidates + moved).distinct()) {
                    if (creationScope() != slot || !account.canApplySavedDelivery(owner) ||
                        UnassignedLoss.recorded(context,loss)) return@withContext
                    val received=notes.dao.delivery(slot,id)
                    if(received!=null) {
                        val member=JSONObject(received.member)
                        if(member.optString("action")=="delete") {
                            check(member.getString("id")==c.noteIdentity(identity,id))
                            val marker=LauncherNoteSnapshot(scope,master,identity) { _,_ -> error("Local replay") }
                                .openDeletion(member,received.operation)
                            synchronized(InstallationLossWatch) {
                                check(creationScope()==slot && !UnassignedLoss.recorded(context,loss))
                                account.applyForSavedDelivery(owner) {
                                    NotesSession.requireUnlocked()
                                    kotlinx.coroutines.runBlocking { notes.applyProtectedPurge(received,marker) }
                                }
                            }
                            continue
                        }
                        if(member.optString("action")=="put" && isInlineProtectedText(member)) {
                            val wire=c.noteIdentity(identity,id)
                            check(member.getString("id")==wire)
                            synchronized(InstallationLossWatch) {
                                check(creationScope()==slot && !UnassignedLoss.recorded(context,loss))
                                account.applyForSavedDelivery(owner) {
                                    NotesSession.requireUnlocked()
                                    val peer=c.openAuthoredNote(scope,wire,received.operation,received.revision-1,member.getJSONObject("envelope"),master,identity)
                                    kotlinx.coroutines.runBlocking { notes.applyNoteDelivery(received,peer.note,peer.edit) }
                                }
                            }
                        }
                    }
                    if(notes.dao.discovery(slot,c.noteIdentity(identity,id))!=null && notes.dao.syncHead(slot,id)?.cloudRevision==0L)
                        continue
                    val staged=notes.protectedPhotosToStage(slot,id).associate { image ->
                        NotesSession.requireUnlocked()
                        image.id to (image.jpeg to assets.stage(image))
                    }
                    ProtectedNoteOutbox(context,slot).change(notes,id) { stage ->
                        notes.freezeProtectedPublication(slot,id,withPhotos=staged.isNotEmpty()) { note,edit,base ->
                            protectedPublication(scope,note,edit,base,master,identity,staged,stage)
                        }
                    }
                }
            } finally { identity.fill(0) }
        } finally { master.fill(0) }
    }

    /** Stage without applying, for diagnostics and transport tests. */
    internal suspend fun stageLauncherLayout(): LauncherLayoutExchange.Staged =
        requireNotNull(exchangeLauncherLayout(automatic = false))

    internal suspend fun syncActivatedPlacement() {
        StartupCoordinator.awaitReady()
        if (account.localOwner() == null) return
        if (BuildConfig.COMFER_LAYOUT_SYNC) {
            // The first network callback may beat the package scan. Home wakes
            // the collector again after durable inventory and default lists.
            if (AppInfoManager.getAppPackageNames(context, AppInfoManager.ALL_APPS_LIST_NAME).isNullOrEmpty()) return
        } else if (com.jeerovan.comfer.data.ComferDatabase.get(context).placementDao().current() == null) return
        exchangeLauncherLayout(automatic = true)
    }

    private suspend fun exchangeLauncherLayout(automatic: Boolean): LauncherLayoutExchange.Staged? = withContext(Dispatchers.IO) {
        StartupCoordinator.awaitReady()
        layoutMutex.withLock {
            val owner = requireNotNull(account.localOwner())
            val scope = requireNotNull(activeEnrollmentScope(owner))
            val slot = slot(scope)
            val local = requireNotNull(file(scope).read())
            check(local.getBoolean("active"))
            val id = local.getString("id")
            val name = "$slot.layout.$id"
            val saved = com.jeerovan.comfer.data.ComferDatabase.get(context).placementDao().current()
            val retired = saved?.takeIf { it.scope != name }
            if (retired != null && !UnassignedLoss.retiredPlacement(context, retired.scope)) return@withLock null
            // A reset preserves the local arrangement, never its old cursor or pending packet.
            val placement = saved?.takeIf { it.scope == name }
            if (automatic && placement == null && !BuildConfig.COMFER_LAYOUT_SYNC) return@withLock null
            val activatedOnly = automatic && placement != null
            fun verified(action: () -> Unit = {}) = account.applyForVerifiedSession(owner) {
                check(!WorkspaceRemoval.locked && creationScope() == slot)
                check(file(scope).read()?.getString("id") == id)
                check(LauncherHomes.belongsTo(context, account, owner.first))
                action()
            }
            account.ensureVerifiedSession(owner)
            verified()
            val disk = BillingSessionFile(context, name, slot)
            val guarded = object : BillingRecordStore by disk {
                override fun write(value: JSONObject) = verified { disk.write(value) }
            }
            val seed = c.decode(local.getString("seed"), 32)
            try {
                val master = c.storedMasters(local)
                try {
                    val images = payloadTransfers(scope, id, seed, { verified() }, "launcher-wallpaper")
                    val exchange = LauncherLayoutExchange(scope, master, guarded,
                        upload = { images.upload(it.descriptor()) },
                        release = { images.acknowledged(it.descriptor(), false) },
                    ) { request ->
                        verified()
                        try {
                            signed(scope, "sync/layout", request, id, seed, null)
                        } catch (failure: BillingResponse) {
                            if (failure.status != 403 || failure.reason != "layout_access_denied") throw failure
                            // Existing enrollments keep their root, device ID and keys. Only an
                            // owner signature can add layout access, never an editable profile.
                            verified()
                            val ownership = c.decode(local.getString("ownerSigningSeed"), 32)
                            try {
                                val device = JSONObject().put("id", id).put("publicKey", c.publicKey(seed))
                                    .put("profile", deviceProfile()).put("launcherLayout", true)
                                val grant = JSONObject().put("version", 1).put("generation", scope.generation)
                                    .put("device", device)
                                val reply = signed(scope, "enrollment/devices", grant, id, seed, ownership)
                                check(reply.getInt("version") == 1 && reply.getString("deviceId") == id &&
                                    reply.getString("accountId") == scope.account && reply.getString("generation") == scope.generation)
                            } finally { ownership.fill(0) }
                            verified()
                            signed(scope, "sync/layout", request, id, seed, null)
                        }
                    }
                    if (BuildConfig.COMFER_LAYOUT_SYNC && automatic && placement != null) {
                        val change = exchange.reconcile(placement.revision, placement.edit) { base ->
                            verified()
                            kotlinx.coroutines.runBlocking {
                                WallpaperWorkCoordinator.runExclusive {
                                    com.jeerovan.comfer.notifications.NotificationPreferences.withBackupAccess(context) {
                                        val room = com.jeerovan.comfer.data.ComferRepository.snapshot(context)
                                        val prefs = LauncherLayoutActivation.localPreferences(context)
                                        val locale = prefs[LauncherLayoutActivation.LOCAL_LOCALE] ?: base.locale
                                        val edit = LauncherWallpaper.selection(context)
                                        val selected = if (edit == null) base.wallpaper else LauncherWallpaper.capture(
                                            context, scope, LauncherWallpaper.selectedPreferences(context), images)
                                        val authored = LauncherLayout.capture(room, prefs, locale, id).copy(
                                            apps = placement.placement(),
                                            notifications = export().copy(paused = base.notifications.paused),
                                            wallpaper = selected,
                                        )
                                        LauncherLayoutExchange.Local(authored, edit)
                                    }
                                }
                            }
                        } ?: return@withLock null
                        val incoming = change.result.home.wallpaper
                        val image = if (incoming != change.local.home.wallpaper) incoming?.readVerified(scope, images) else null
                        try {
                            verified()
                            LauncherLayoutActivation.applyChange(context, name, id, placement.revision, change, image) { verified() }
                        } finally { image?.fill(0) }
                        return@withLock change.result
                    }
                    val result = if (placement?.edit != null) {
                        exchange.publishPlacement(placement.edit, placement.placement())
                    } else if (activatedOnly) {
                        exchange.refreshPlacement(requireNotNull(placement).revision) ?: return@withLock null
                    } else exchange.join {
                        verified()
                        kotlinx.coroutines.runBlocking {
                            com.jeerovan.comfer.notifications.NotificationPreferences.withBackupAccess(context) {
                                val room = com.jeerovan.comfer.data.ComferRepository.snapshot(context)
                                val prefs = PreferenceManager.snapshotForBackup()
                                check(room.settings.isEmpty())
                                val locale = androidx.appcompat.app.AppCompatDelegate.getApplicationLocales().toLanguageTags()
                                val captured = LauncherLayout.capture(room, prefs, locale, id)
                                val home = captured.copy(notifications = export(),
                                    apps = retired?.placement() ?: captured.apps)
                                val wallpaper = LauncherWallpaper.capture(context, scope, prefs, images)
                                check(PreferenceManager.snapshotForBackup()[PreferenceManager.PREF_BACKGROUND_IMAGE] ==
                                    prefs[PreferenceManager.PREF_BACKGROUND_IMAGE])
                                home.copy(wallpaper = wallpaper)
                            }
                        }
                    }
                    verified()
                    if (placement != null && (activatedOnly || placement.edit != null)) {
                        LauncherPlacementStore.acknowledge(context, placement, result)
                    } else if (result.seeded) {
                        LauncherPlacementStore.acceptSeed(context, name, result, retired?.scope)
                    } else {
                        val image = result.home.wallpaper?.readVerified(scope, images)
                        try {
                            verified()
                            if (automatic) LauncherLayoutActivation.install(context, name, result, image, retired?.scope) { verified() }
                        } finally { image?.fill(0) }
                    }
                    result
                } finally { master.fill(0) }
            } finally { seed.fill(0) }
        }
    }

    private fun activeEnrollmentScope(owner: Pair<String, Long>): EnrollmentScope? {
        val scopes = mutableMapOf<String, EnrollmentScope>()
        val slot = InstallationLossWatch.activeNoteScope(context, account.origin) { accountId, generation ->
            val candidate = EnrollmentScope(owner.first, accountId, generation, null)
            slot(candidate).also { scopes[it] = candidate }
        } ?: return null
        return scopes.getValue(slot)
    }

    /** Convert protected historical entries under the normal viewing unlock. This path
     * only writes local encrypted packets; a failed network call cannot precede conversion. */
    private suspend fun prepareLegacyJournals(store: JournalStore, scope: EnrollmentScope, owner: Pair<String, Long>) {
        val slot = slot(scope)
        fun guard() {
            JournalProtection.requireAuthorization()
            check(creationScope() == slot && account.canApplySavedDelivery(owner))
        }
        if (!account.canApplySavedDelivery(owner)) return
        noteSyncMutex.withLock { store.stageUnassigned(slot, ::guard) }
        val rows = store.db.rawDao()
        suspend fun prepareTracked(id: String, base: Long) {
            guard()
            if (!rows.hasPreparedUpload(slot, id))
                publishJournalCreation(scope, id, base, recovering = base > 0, mode = JournalPublishMode.PREPARE_OFFLINE)
        }
        for (id in rows.unpublishedCreations(slot)) prepareTracked(id, 0)
        for (link in rows.changedLinked(slot)) prepareTracked(link.entryId, link.cloudRevision)
        for (capture in rows.capturedMerges(slot)) {
            guard()
            publishJournalCreation(scope, capture.copyId, recovering = true, capture = capture,
                mode = JournalPublishMode.PREPARE_OFFLINE)
        }
    }

    internal suspend fun prepareConfirmedJournal(db: JournalDatabase, revision: JournalCloudRevision) {
        val owner = account.localOwner() ?: return
        val scope = activeEnrollmentScope(owner) ?: return
        val slot = slot(scope)
        val id = revision.entry.id
        val rows = db.rawDao()
        val link = rows.links(id).singleOrNull { it.scope == slot }
        if (link == null && rows.creationOwner(id) != slot) return
        if (rows.mergeCapture(slot, id) != null) return
        val grant = requireNotNull(file(scope).read())
        val master = c.storedMasters(grant)
        val identity = c.decode(grant.getString("identity"), 32)
        try {
            PreparedJournal.save(db, slot, scope, revision, link?.cloudRevision ?: 0L, master, identity)
            check(account.localOwner() == owner && creationScope() == slot)
        } finally { master.fill(0); identity.fill(0) }
    }

    internal suspend fun syncJournals(store: JournalStore, background: Boolean = false) = withContext(Dispatchers.IO) {
        val owner = account.localOwner() ?: return@withContext
        val scope = activeEnrollmentScope(owner) ?: return@withContext
        val active = slot(scope)
        val pending = store.db.rawDao().unpublishedCreations(active)
        if (pending.isEmpty() && !BuildConfig.COMFER_JOURNAL_READER) return@withContext
        // A background run must never borrow an editor's viewing grant.
        // Unprotected stores still need a normal pull to advertise the reader
        // and capture entries created before enrollment.
        if (JournalProtection.requiresAuthentication(context) && (background || !JournalProtection.authorized())) {
            // Only immutable encrypted packets and confirmed purge markers are readable here.
            suspend fun replay(id: String, base: Long, capture: JournalMergeCapture? = null) {
                try {
                    publishJournalCreation(scope, id, base, recovering = capture != null || base > 0, capture = capture,
                        mode = JournalPublishMode.REPLAY_ENCRYPTED)
                } catch (response: BillingResponse) {
                    // A collision needs reconciliation. Other frozen records can still advance.
                    if (response.status != 409 || response.reason !in setOf("stale_revision",
                            "journal_waiting_for_devices", "journal_payload_waiting_for_devices")) throw response
                }
            }
            for (id in pending) replay(id, 0)
            if (BuildConfig.COMFER_JOURNAL_READER) {
                for (capture in store.db.rawDao().capturedMerges(active)) replay(capture.copyId, 0, capture)
                for (link in store.db.rawDao().changedLinked(active)) {
                    replay(link.entryId, link.cloudRevision)
                    // A lost receipt can advance an earlier frozen edit. Publish the
                    // still-pending confirmed copy against that acknowledged base.
                    val head = store.db.rawDao().links(link.entryId).singleOrNull { it.scope == active }
                    if (head != null && head.cloudRevision > link.cloudRevision &&
                        store.db.rawDao().localChange(link.entryId)?.revision != head.localRevision)
                        replay(link.entryId, head.cloudRevision)
                }
                for (id in store.db.rawDao().queuedPurges(active)) publishJournalPurge(scope, id)
                if (JournalProtection.requiresAuthentication(context)) pullJournals(scope, store)
            }
            return@withContext
        }
        if (BuildConfig.COMFER_JOURNAL_READER) {
            applyReceivedJournals(scope, store)
            if (JournalProtection.requiresAuthentication(context)) prepareLegacyJournals(store, scope, owner)
        }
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
                    try {
                        publishJournalCreation(scope, capture.copyId, recovering = true, capture = capture)
                    } catch (conflict: BillingResponse) {
                        if (capture.originalId != capture.copyId || conflict.status != 409 ||
                            conflict.reason != "stale_revision") throw conflict
                        // Pull the independent head and let first merge preserve both entries.
                    }
                }
            }
            publishCaptured()
            finishJournalPull(scope, store)
            publishCaptured()
            for (link in store.db.rawDao().changedLinked(active)) {
                try {
                    publishJournalCreation(scope, link.entryId, link.cloudRevision, recovering = true)
                } catch (conflict: BillingResponse) {
                    if (conflict.status != 409 || conflict.reason != "stale_revision") throw conflict
                    // The next pull reconciles the new head using the authored edit time.
                    finishJournalPull(scope, store)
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
        capture: JournalMergeCapture? = null, mode: JournalPublishMode = JournalPublishMode.SYNC): Boolean = withContext(Dispatchers.IO) {
        require(canonicalNoteId(id))
        val owner = requireNotNull(account.localOwner())
        check(owner.first == scope.owner)
        val slot = slot(scope)
        noteSyncMutex.withLock {
            val store = com.jeerovan.comfer.journals.JournalStore(com.jeerovan.comfer.journals.JournalDatabase.get(context))
            val prefix=if(base==0L) "$slot.note.journal-create.$id" else "$slot.note.journal-update.$id.$base"
            val pending=BillingSessionFile(context,prefix,slot)
            val saved = pending.read()
            val prepared = if (saved == null && capture == null) PreparedJournal.read(store.db, slot, id) else null
            if (mode == JournalPublishMode.PREPARE_OFFLINE && saved != null) return@withLock true
            if (mode == JournalPublishMode.REPLAY_ENCRYPTED) {
                if ((saved == null && prepared == null) || (saved != null && saved.optLong("localRevision", -1L) < 0))
                    return@withLock false
                val linked = store.db.rawDao().links(id).singleOrNull { it.scope == slot }
                if ((linked?.cloudRevision ?: 0L) != base) return@withLock false
            }
            suspend fun localRevision(): com.jeerovan.comfer.journals.JournalCloudRevision? {
                if (JournalProtection.requiresAuthentication(context)) JournalProtection.requireAuthorization()
                return if (capture == null) store.cloudRevision(id) else store.frozenMerge(capture)
            }
            if (capture != null) {
                require(capture.scope == slot && capture.copyId == id && base == 0L)
                if (capture !in store.db.rawDao().capturedMerges(slot)) return@withLock true
            }
            val grant = requireNotNull(file(scope).read())
            val device = grant.getString("id")
            val loss = c.hex(c.tuple(slot,device))
            if (mode != JournalPublishMode.PREPARE_OFFLINE) prepareJournalAccess(owner,grant,loss)
            val job = coroutineContext[kotlinx.coroutines.Job]!!
            fun guard() {
                job.ensureActive()
                synchronized(InstallationLossWatch) {
                    val active=file(scope).read()
                    check(active?.optBoolean("active")==true && active.getString("id")==device && !UnassignedLoss.recorded(context,loss))
                    if (mode == JournalPublishMode.PREPARE_OFFLINE) {
                        check(account.canApplySavedDelivery(owner))
                        JournalProtection.requireAuthorization()
                    } else account.applyForVerifiedSession(owner) {}
                    check(creationScope() == slot)
                }
            }
            guard()
            val seed=c.decode(grant.getString("seed"),32)
            val identity=c.decode(grant.getString("identity"),32)
            val master=c.storedMasters(grant)
            try {
                val photos=payloadTransfers(scope,device,seed,::guard,"journal-photo")
                val texts=payloadTransfers(scope,device,seed,::guard,"journal-payload")
                fun request(path:String, body:JSONObject):JSONObject {
                    guard()
                    return signed(scope,path,body.put("generation",scope.generation).put("version",1),device,seed,null).also { guard() }
                }
                val frozen=saved ?: prepared?.let {
                    synchronized(InstallationLossWatch) {
                        guard()
                        it.stage(scope, id, base, master, identity, texts, photos).also(pending::write)
                    }
                } ?: run {
                    val current = localRevision() ?: return@withLock false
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
                if (mode == JournalPublishMode.PREPARE_OFFLINE) return@withLock true
                val op = frozen.getString("operation")
                val mutation = frozen.optString("mutation", op)
                val baseline = when {
                    frozen.has("localRevision") -> frozen.getLong("localRevision")
                    else -> localRevision()?.takeIf { it.localChange?.mutationId == mutation }?.entry?.revision ?: -1L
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
                    if (capture != null) {
                        // The server receipt is durable. Comparing and releasing the protected
                        // safety copy can wait until a human next opens the view.
                        if (mode == JournalPublishMode.REPLAY_ENCRYPTED) return@withLock true
                        verifyCapture()
                        frozen.optJSONObject("member")?.getJSONObject("envelope")?.let { envelope ->
                            synchronized(InstallationLossWatch) {
                                guard()
                                texts.acknowledged(envelope, false)
                                frozen.optJSONObject("photo")?.let { photos.acknowledged(it, false) }
                                pending.write(JSONObject().put("operation",op).put("mutation",mutation)
                                    .put("localRevision",baseline).put("acknowledged",true))
                            }
                        }
                    }
                    guard()
                    val link = store.db.rawDao().links(id).singleOrNull { it.scope == slot }
                    if (link != null && (link.cloudRevision != base + 1 || link.localRevision >= 0)) return@withLock true
                    var acknowledgedRevision = baseline
                    // An early beta receipt omitted the local revision. A legacy Journal has
                    // no mutation of its own, so compare the exact authenticated original.
                    val current = if (baseline < 0) localRevision() else null
                    if (current != null && current.localChange == null) {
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
                if (base == 0L && frozen.has("collisionCopy")) {
                    return@withLock LauncherJournalCollision(context, slot).publish(id, frozen, scope, master,
                        identity, texts, photos, ::guard, ::request)
                }
                frozen.optJSONObject("photo")?.let(photos::upload)
                if(envelope.has("payloadObject")) texts.upload(envelope)
                val reply = try {
                    request("sync/operations", JSONObject().put("journalSchemaVersion", 2)
                        .put("operationId", op).put("members", JSONArray().put(member)))
                } catch (conflict: BillingResponse) {
                    if (mode != JournalPublishMode.REPLAY_ENCRYPTED || base != 0L || conflict.status != 409 ||
                        conflict.reason != "stale_revision" || store.db.rawDao().links(id).isNotEmpty() ||
                        store.db.rawDao().creationOwner(id) != slot) throw conflict
                    return@withLock LauncherJournalCollision(context, slot).publish(id, frozen, scope, master,
                        identity, texts, photos, ::guard, ::request)
                }
                val heads=reply.getJSONArray("members")
                check(reply.getString("operationId")==op && heads.length()==1 &&
                    heads.getJSONObject(0).getString("id")==member.getString("id") && heads.getJSONObject(0).getString("revision")==(base+1).toString())
                synchronized(InstallationLossWatch) {
                    guard()
                    kotlinx.coroutines.runBlocking {
                        store.db.withTransaction {
                            store.db.rawDao().link(JournalSyncLink(slot,id,base+1,baseline))
                            store.db.rawDao().clearUploadParts(slot,id,mutation)
                        }
                    }
                    if (capture == null) pending.write(JSONObject().put("operation",op).put("mutation",mutation).put("localRevision",baseline).put("acknowledged",true))
                    else pending.write(frozen.put("acknowledged",true))
                }
                if (capture != null && mode == JournalPublishMode.REPLAY_ENCRYPTED) return@withLock true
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
                check(creationScope() == slot)
            }
            val seed=c.decode(grant.getString("seed"),32)
            val identity=c.decode(grant.getString("identity"),32)
            val master=c.storedMasters(grant)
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
            val master=c.storedMasters(grant)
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
                              path:String, bytes:ByteArray, ownership:ByteArray? = null, next:ByteArray? = null): Map<String,String> {
        val now=(System.currentTimeMillis()/1000).toString()
        val nonce=c.encode(c.fresh())
        val fields=arrayOf(s.owner,s.account,device,method,path,now,nonce,c.hex(bytes),c.hex(token.toByteArray()))
        return buildMap {
            put("x-comfer-device",device); put("x-comfer-time",now); put("x-comfer-nonce",nonce)
            put("x-comfer-signature",c.sign(seed,c.tuple("comfer",1,"device-request","comfer-sync-v1",*fields)))
            put("x-comfer-protection-version","1")
            if(next!=null) put("x-comfer-next-ownership",c.sign(next,c.tuple("comfer",1,
                "accept-ownership",account.origin,account.issuer,*fields)))
            if(ownership!=null) put("x-comfer-ownership",c.sign(ownership,c.tuple("comfer",1,
                when(path) {
                    "/v1/devices/membership" -> "trust-device"
                    "/v1/devices/remove" -> "remove-device"
                    "/v1/devices/report-loss" -> "report-loss"
                    "/v1/protection/prepare","/v1/protection/confirm" -> "protect-account"
                    else -> "enrollment"
                },account.origin,account.issuer,*fields)))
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

    private fun downloadPinnedNotePhoto(scope:EnrollmentScope,device:String,seed:ByteArray,id:String,guard:()->Unit,
        descriptor:JSONObject?=null):ByteArray {
        guard()
        require(canonicalNoteId(id))
        val requested=UUID.randomUUID().toString()
        val body=JSONObject().put("version",1).put("generation",scope.generation)
            .put("direction","download").put("objectId",id).put("leaseId",requested)
        val lease=try { signed(scope,"objects/leases",body,device,seed,null).also { require(it.getString("leaseId")==requested) } }
        catch(e:BillingResponse) {
            if(e.status!=429 || e.reason!="object_transfer_limit") throw e
            body.remove("leaseId")
            try { signed(scope,"objects/leases",body.put("resume",true),device,seed,null) }
            catch(resume:BillingResponse) {
                if(resume.reason in setOf("invalid_request","object_transfer_unknown")) throw e
                throw resume
            }
        }
        val active=lease.getString("leaseId")
        val size=lease.getString("ciphertextSize").toInt()
        require(canonicalNoteId(active) && lease.getString("generation")==scope.generation &&
            lease.getString("direction")=="download" && lease.getString("objectId")==id && lease.getString("purpose")=="media" &&
            lease.getInt("partCount")==1 && lease.getInt("partBytes")==5*1024*1024 && lease.getInt("keyEpoch")==1 && size in 17..300016)
        if(descriptor!=null) require(size==descriptor.getInt("size") && lease.getString("ciphertextSha256")==descriptor.getString("sha256"))
        guard()
        val bytes=account.downloadPhotoPart(scope.generation,active,scope.owner,size) { token,path ->
            deviceHeaders(scope,device,seed,token,"GET",path,byteArrayOf())
        }
        require(bytes.size==size && c.hex(bytes)==lease.getString("ciphertextSha256"))
        return bytes
    }

    private fun decodeNotePhoto(scope:EnrollmentScope,descriptor:JSONObject,bytes:ByteArray,master:ByteArray,
        received:((JSONObject,ByteArray)->Unit)?=null):NoteImage {
        require(descriptor.keys().asSequence().toSet()==setOf("objectId","size","sha256","nonce","key"))
        val plain=c.openPhoto(scope,descriptor,bytes,master)
        try {
            val bounds=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
            android.graphics.BitmapFactory.decodeByteArray(plain,0,plain.size,bounds)
            require(bounds.outMimeType in setOf("image/png","image/jpeg") && bounds.outWidth in 1..1440 && bounds.outHeight in 1..1440)
            received?.invoke(descriptor,plain)
            return NoteImage(id=descriptor.getString("objectId"),jpeg=android.util.Base64.encodeToString(plain,android.util.Base64.NO_WRAP),
                width=bounds.outWidth,height=bounds.outHeight)
        } finally { plain.fill(0) }
    }

    private fun photoReader(scope:EnrollmentScope, device:String, seed:ByteArray, master:ByteArray,
                            guard:()->Unit, received:((JSONObject,ByteArray)->Unit)?=null): (JSONObject)->NoteImage {
        return { descriptor ->
            guard()
            require(descriptor.keys().asSequence().toSet() == setOf("objectId","size","sha256","nonce","key"))
            val objectId=descriptor.getString("objectId")
            require(canonicalNoteId(objectId))
            val bytes=downloadPinnedNotePhoto(scope,device,seed,objectId,guard,descriptor)
            guard()
            decodeNotePhoto(scope,descriptor,bytes,master,received)
        }
    }

    private fun signed(s: EnrollmentScope,path: String, body: JSONObject, deviceId: String,seed: ByteArray,ownership: ByteArray?): JSONObject {
        if (WorkspaceRemoval.locked) {
            WorkspaceRemoval.requireScope(slot(s))
            check(path == "devices/membership" || path.startsWith("enrollment/"))
        }
        val notes = !body.has("taskSchemaVersion") && !body.has("journalSchemaVersion")
        if(path=="sync/feed" && notes) body.put("noteSchemaVersion",2).put("noteOrderVersion",2).put("notePhotoVersion",2)
        if (BuildConfig.COMFER_JOURNAL_SYNC && BuildConfig.COMFER_JOURNAL_READER && path == "sync/feed" && !body.has("journalSchemaVersion"))
            body.put("journalReaderVersion", 3)
        val noteRead = notes && (path=="sync/feed" || path=="sync/state" || path.startsWith("sync/bootstrap/"))
        if (noteRead && formatProtocol!=false) body.put("noteFormatVersion",requestedNoteFormat)
        if (noteRead && payloadProtocol!=false) body.put("notePayloadVersion",1)
        fun perform()=account.enrollmentRequest(path,body,s.owner) { token ->
            deviceHeaders(s,deviceId,seed,token,"POST","/v1/"+path,body.toString().toByteArray(),ownership)
        }.second
        while(true) {
            try { return perform() } catch(e:BillingResponse) {
                if (e.status == 403 && e.reason == "device_revoked") WorkspaceRemoval.block(context,slot(s),deviceId)
                if(noteRead && body.optInt("noteFormatVersion")==2 && e.status==426 && e.reason=="note_format_upgrade_required") {
                    requestedNoteFormat=1
                    body.put("noteFormatVersion",1)
                    continue
                }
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

    suspend fun removeDevice(s: EnrollmentScope, target: String, lost:Boolean=false) = withContext(Dispatchers.IO) {
        if (lost) check(s.canReport)
        check(s.deviceDirectory && s.ownerProof == true && UUID.fromString(target).toString() == target)
        RandomAccessFile(File(context.noBackupFilesDir,slot(s)+".lock"),"rw").use { guard ->
            guard.channel.tryLock().use { lock ->
                checkNotNull(lock)
                val local = requireNotNull(file(s).read())
                val id = local.getString("id")
                check(local.getBoolean("active") && id != target)
                val seed = c.decode(local.getString("seed"),32)
                try {
                    val owner = c.decode(local.getString("ownerSigningSeed"),32)
                    try {
                        val body = JSONObject().put("version",1).put("generation",s.generation).put("targetDeviceId",target)
                        val reply = signed(s,if(lost) "devices/report-loss" else "devices/remove",body,id,seed,owner)
                        check(reply.getInt("version")==1 && reply.getString("deviceId")==target)
                        if (lost) {
                            check(reply.getString("status")=="lost_or_stolen" && reply.getString("accountId")==s.account &&
                                reply.getString("generation")==s.generation && reply.getInt("lossEpoch")==local.optInt("epoch",1))
                            s.reported=target
                        } else check(reply.getString("status")=="removed")
                    } finally { owner.fill(0) }
                } finally { seed.fill(0) }
            }
        }
    }

    private suspend fun <T> withProtection(s:EnrollmentScope, visible:()->Boolean,
        action:suspend (JSONObject,Pair<String,Long>)->T):T = withContext(Dispatchers.IO) {
        val owner=requireNotNull(account.localOwner())
        check(owner.first==s.owner && s.ownerProof==true && s.lossReporting &&
            s.reported!=null && visible() && !WorkspaceRemoval.locked)
        account.ensureVerifiedSession(owner)
        RandomAccessFile(File(context.noBackupFilesDir,slot(s)+".lock"),"rw").use { guard ->
            guard.channel.tryLock().use { lock ->
                checkNotNull(lock)
                val local=requireNotNull(file(s).read())
                check(local.getBoolean("active") && local.getString("id")!=s.reported &&
                    owner==account.localOwner() && visible())
                action(local,owner)
            }
        }
    }

    // Called only from the successful device credential result for this grant.
    suspend fun replacementWords(s:EnrollmentScope, visible:()->Boolean) = withProtection(s,visible) { local,owner ->
        val pending=local.optJSONObject("protection")
        val entropy=if(pending==null) c.fresh() else c.decode(pending.getString("entropy"),32)
        try {
            if(pending==null) {
                val prior=c.storedMasters(local)
                val identity=c.decode(local.getString("identity"),32)
                val key=c.derive(entropy,s.account,"ownership-sign")
                val wrap=c.derive(entropy,s.account,"recovery-wrap")
                try {
                    val root=c.rotateRoot(s.account,s.generation,c.publicKey(key),wrap,prior,identity)
                    val body=JSONObject().put("version",1).put("generation",s.generation)
                        .put("targetDeviceId",s.reported).put("requestId",UUID.randomUUID().toString()).put("root",root)
                    check(visible() && account.localOwner()==owner)
                    saveProtection(s,local) {
                        it.put("protection",JSONObject().put("entropy",c.encode(entropy)).put("body",body.toString()))
                    }
                } finally { prior.fill(0); identity.fill(0); key.fill(0); wrap.fill(0) }
            }
            check(visible() && account.localOwner()==owner)
            c.words(entropy,dictionary)
        } finally { entropy.fill(0) }
    }

    suspend fun protect(s:EnrollmentScope,code:String?,visible:()->Boolean):Boolean = withProtection(s,visible) { local,owner ->
        val pending=local.getJSONObject("protection")
        val text=pending.getString("body")
        val body=JSONObject(text)
        val root=body.getJSONObject("root")
        check(body.toString()==text && body.getString("generation")==s.generation && body.getString("targetDeviceId")==s.reported)
        val id=local.getString("id")
        val path=if(code==null) "protection/prepare" else "protection/confirm"
        fun verify() {
            check(visible() && owner==account.localOwner() && !WorkspaceRemoval.locked &&
                file(s).read()?.optJSONObject("protection")?.optString("body")==text)
        }
        val entropy=c.decode(pending.getString("entropy"),32)
        val key=c.derive(entropy,s.account,"ownership-sign")
        val old=c.decode(local.getString("ownerSigningSeed"),32)
        val device=c.decode(local.getString("seed"),32)
        try {
            val bytes=text.toByteArray()
            check(c.publicKey(key)==root.getString("ownershipPublicKey"))
            fun submit(source:PlayBillingAccount):JSONObject {
                verify()
                return source.enrollmentRequest(path,body,s.owner) { token ->
                    deviceHeaders(s,id,device,token,"POST","/v1/"+path,bytes,old,key)
                }.second
            }
            val result=if(code==null) submit(account) else {
                check(pending.optBoolean("prepared") && Regex("[0-9]{6}").matches(code))
                account.withEmailVerification(owner,code,::verify,::submit)
            }
            verify()
            check(result.getInt("version")==1 && result.getString("accountId")==s.account &&
                result.getString("generation")==s.generation && result.getString("requestId")==body.getString("requestId") &&
                result.getString("proposalDigest")==c.hex(bytes) &&
                result.getInt("keyEpoch")==root.getJSONObject("masterEnvelope").getInt("keyEpoch"))
            if (code==null && result.getString("state")=="prepared") {
                saveProtection(s,local) { it.getJSONObject("protection").put("prepared",true) }
                account.send(account.resetEmail(owner))
                false
            } else {
                check(result.getString("state")=="accepted")
                s.latestRoot=root
                adopt(s,local,entropy)
                true
            }
        } finally { entropy.fill(0); key.fill(0); old.fill(0); device.fill(0) }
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
                adopt(s,local,raw)
            }
        }
    }

    private fun adopt(s:EnrollmentScope, local:JSONObject, raw:ByteArray) {
        var master:ByteArray?=null
        var identity:ByteArray?=null
        val next=s.latestRoot
        val id=local.getString("id")
        val ownership=c.derive(raw,s.account,"ownership-sign")
        try {
            if (c.publicKey(ownership)!=(next ?: s.root)?.getString("ownershipPublicKey")) throw WrongRecoveryWords()
            if (next!=null) {
                val wrap=c.derive(raw,s.account,"recovery-wrap")
                val keys=try { c.unlock(s.account,s.generation,next,wrap) } finally { wrap.fill(0) }
                master=keys.first; identity=keys.second
                check(c.continues(local,master,identity))
            }
            val seed=c.decode(local.getString("seed"),32)
            var verified:Boolean?=null
            val status=try { membership(s,id,seed,ownership) { verified=it } } finally { seed.fill(0) }
            check(status=="active" && verified==true)
            saveProtection(s,local) {
                if (master!=null) it.put("master",c.encode(master)).put("epoch",c.activeEpoch(master))
                it.remove("protection")
                it.put("ownerSigningSeed",c.encode(ownership))
            }
            s.ownerProof=true
        } finally {
            raw.fill(0); ownership.fill(0); master?.fill(0); identity?.fill(0)
        }
    }

    private fun saveProtection(s:EnrollmentScope, local:JSONObject, update:(JSONObject)->Unit) {
        val id=local.getString("id")
        synchronized(InstallationLossWatch) {
            synchronized(UnassignedLoss) {
                check(!UnassignedLoss.recorded(context,c.hex(c.tuple(slot(s),id))))
                val store=file(s)
                val current=requireNotNull(store.read())
                check(current.optBoolean("active") && current.getString("id")==id &&
                    current.getString("seed")==local.getString("seed") && current.optInt("epoch",1)==local.optInt("epoch",1))
                update(current)
                store.write(current)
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
                        check((pending.getString("master") == c.encode(master) &&
                            pending.getString("identity") == c.encode(identity)) || c.continues(pending,master,identity))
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
                    store.write(record.put("active",true).put("ownerSigningSeed",c.encode(ownership)).put("epoch",c.activeEpoch(master)).put("master",c.encode(master)).put("identity",c.encode(identity)))
                    WorkspaceRemoval.resume(context,slot(s),id)
                    s.ownerProof=true
                    s.lossReporting=reply.optBoolean("lossReporting")
                    // The network may have been validated before the grant existed.
                    (context.applicationContext as? ComferApp)?.requestWorkspaceSync()
                } finally { seed.fill(0) }
            } finally { master.fill(0); identity.fill(0) }
        } finally { ownership.fill(0); wrapping.fill(0) }
    }
}

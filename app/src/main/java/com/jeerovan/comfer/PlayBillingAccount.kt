package com.jeerovan.comfer

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.KeyStore
import kotlin.io.encoding.Base64
import java.time.Instant
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

internal class BillingResponse(val status: Int, val reason: String = "") : Exception() {
    val requiresNotesUpgrade get() = status == 426 && reason in setOf("note_order_upgrade_required","note_format_upgrade_required")
}
internal class BillingSignInRequired : Exception()

internal interface BillingRecordStore {
    fun read(): JSONObject?
    fun write(value: JSONObject)
    fun clear()
}

internal typealias BillingHttp = (String, JSONObject?, String?, Map<String,String>) -> JSONObject?

/** One scoped session, encrypted with an installation-local key and excluded from device backups. */
internal class BillingSessionFile(context: Context, name: String = "comfer-billing.session",
    private val alias: String = "comfer.billing.session.v1") : BillingRecordStore {
    // AtomicFile can restore its backup on read, even while another handle is
    // committing. Share a bounded set of monitors across all handles in the
    // launcher process. Keep encryption and network work outside the file lock.
    private companion object {
        val fileLocks = Array(64) { Any() }
    }
    private val path = File(context.noBackupFilesDir, name)
    private val file = AtomicFile(path)
    private val fileLock = fileLocks[(path.hashCode() and Int.MAX_VALUE) % fileLocks.size]

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    override fun read(): JSONObject? {
        val bytes = try { synchronized(fileLock) { file.readFully() } } catch (_: java.io.FileNotFoundException) { return null }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
    }
    override fun write(value: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        val bytes = cipher.iv + cipher.doFinal(value.toString().toByteArray(Charsets.UTF_8))
        synchronized(fileLock) {
            val output = file.startWrite()
            try { output.write(bytes); file.finishWrite(output) }
            catch (error: Exception) { file.failWrite(output); throw error }
        }
    }
    override fun clear() = synchronized(fileLock) { file.delete() }
}

internal fun billingHttps(url: String, body: JSONObject? = null, bearer: String? = null, headers: Map<String,String> = emptyMap()): JSONObject? {
    val conn = URL(url).openConnection() as HttpsURLConnection
    try {
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 10000
        conn.readTimeout = 20000
        conn.setRequestProperty("Accept", "application/json")
        if (bearer != null) conn.setRequestProperty("Authorization", "Bearer "+bearer)
        headers.forEach { (key,value) -> conn.setRequestProperty(key,value) }
        if (body != null) {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        }
        val status = conn.responseCode
        val input = if (status in 200..299) conn.inputStream else conn.errorStream
        val limit = when {
            status in 200..299 && conn.url.path in setOf("/v1/sync/labels", "/v1/sync/layout") -> 512*1024
            status !in 200..299 || body?.has("taskSchemaVersion")!=true -> 65536
            conn.url.path=="/v1/sync/feed" -> 2*1024*1024
            conn.url.path=="/v1/sync/bootstrap/page" -> 1024*1024
            else -> 65536
        }
        val text = input?.bufferedReader()?.use { reader ->
            val chunk=CharArray(2048)
            buildString {
                while (true) {
                    val count=reader.read(chunk)
                    if (count == -1) break
                    check(length + count <= limit)
                    append(chunk,0,count)
                }
            }
        }
        if (status !in 200..299) throw BillingResponse(status,runCatching { JSONObject(text.orEmpty()).optString("error") }.getOrDefault(""))
        return if (text?.trim() == "null") null else JSONObject(text.orEmpty())
    } finally { conn.disconnect() }
}

// Shared by launcher entry points in this process. Only the Jeero session credential goes on disk.
internal class LauncherSessionState {
    var epoch = 0L
    var cached: LauncherAccessToken? = null
    var verifiedEmail: String? = null
    fun invalidateOwner() { epoch++; cached = null; verifiedEmail = null }
}

internal class LauncherAccessToken(val owner: String, val credential: String, val jwt: String,
                                  val expires: Instant, val epoch: Long)

internal class PlayBillingAccount(
    private val session: BillingRecordStore,
    private val http: BillingHttp,
    private val now: () -> Instant = Instant::now,
    private val state: LauncherSessionState = LauncherSessionState(),
    private val workspace: Context? = null,
) {
    companion object {
        private val qa = BuildConfig.BUILD_TYPE == "jeeroQa"
        private val pilot = BuildConfig.JEERO_SIGNING_PROFILE == "pilot"
        private val project = if (qa) "pq-pilot-b" else "comfer"
        private val environment = if (qa) "staging" else "production"
        private val root = BuildConfig.JEERO_AUTH_ORIGIN + "/v1/projects/$project/environments/$environment"
        internal val serviceOrigin = when {
            qa -> BuildConfig.JEERO_AUTH_ORIGIN.replace("probe.invalid", "comfer.invalid")
                .replaceFirst("-auth.", "-comfer.")
            BuildConfig.DEBUG || BuildConfig.COMFER_BETA_BILLING -> "https://comfer-beta.tojeevansingh.workers.dev"
            else -> "https://comfer.jeero.one"
        }
        private val processSession = LauncherSessionState()
        private val retryable = setOf("account/status", "enrollment/inspect", "enrollment/prepare",
            "sync/feed", "sync/labels", "sync/layout", "sync/state", "sync/receipts", "objects/leases", "sync/operations", "devices/membership", "devices/directory", "devices/remove")
    }
    constructor(context: Context, transport: BillingHttp = ::billingHttps) : this(BillingSessionFile(context), transport, state = processSession, workspace = context.applicationContext)

    private val auth = "$root/native/auth/"
    private val tokenUrl = if (pilot) "$root/pq-v2/token" else auth+"token"
    private val api = "$serviceOrigin/v1/"

    internal val origin get() = api.removeSuffix("/v1/")
    internal val issuer get() = "$root/auth"

    /** Select local work only. Every transfer still needs a Worker-verified device request. */
    internal fun localOwner(): Pair<String,Long>? = synchronized(state) {
        session.read()?.takeUnless { it.optBoolean("pendingSignOut") }?.let { it.getString("owner") to state.epoch }
    }

    /** Renew a cold or expiring in-memory token through the saved session.
     * The transfer still rechecks this owner and epoch before applying any result. */
    internal fun ensureVerifiedSession(owner: Pair<String,Long>) {
        access(owner.first, owner.second)
    }

    // Home callbacks resolve the active installation. Journal, Notes and Tasks
    // already hold this monitor when they verify a delivery. Always enter
    // installation before session so the two paths cannot wait on each other.
    internal fun applyForVerifiedSession(owner: Pair<String, Long>, apply: () -> Unit) =
        synchronized(InstallationLossWatch) {
            synchronized(state) {
                val token = state.cached ?: throw BillingSignInRequired()
                if (owner != localOwner() || token.owner != owner.first || token.epoch != owner.second ||
                    !token.expires.isAfter(now())) throw BillingSignInRequired()
                apply()
            }
        }

    internal fun enrollmentRequest(path: String, body: JSONObject, expectedOwner: String? = null,
        proof: (String) -> Map<String,String> = { emptyMap() }): Pair<String,JSONObject> {
        return authorized(path, body, expectedOwner) { token ->
            val headers = proof(token)
            if (path.startsWith("enrollment/")) headers + ("x-comfer-reset-version" to "1") else headers
        }
    }

    private fun request(url: String, body: JSONObject? = null, bearer: String? = null,
                        headers: Map<String,String> = emptyMap()) = http(url, body, bearer, headers)

    internal fun resetEmail(owner: Pair<String, Long>): String {
        ensureVerifiedSession(owner)
        return synchronized(state) {
            check(localOwner() == owner)
            requireNotNull(state.verifiedEmail)
        }
    }

    // Use an isolated login for the one confirmation. Do not activate it,
    // replace the current account, switch Home or persist its credential.
    internal suspend fun confirmReset(owner: Pair<String,Long>, code: String, body: JSONObject,
                                      guard: () -> Unit): JSONObject =
        withEmailVerification(owner,code,guard) { fresh ->
            fresh.enrollmentRequest("sync/reset/confirm",body,owner.first).second
        }

    internal suspend fun withEmailVerification(owner: Pair<String,Long>, code: String,
        guard: () -> Unit, submit: (PlayBillingAccount) -> JSONObject): JSONObject {
        val memory = object: BillingRecordStore {
            private var value: JSONObject? = null
            override fun read() = value
            override fun write(value: JSONObject) { this.value = value }
            override fun clear() { value = null }
        }
        val fresh = PlayBillingAccount(memory,http,now)
        try {
            fresh.signIn(resetEmail(owner),code)
            val verified = requireNotNull(fresh.localOwner())
            check(verified.first == owner.first)
            fresh.ensureVerifiedSession(verified)
            check(localOwner() == owner)
            guard()
            return submit(fresh)
        } finally {
            try { fresh.signOut() } catch (_: Exception) { memory.clear() }
        }
    }

    suspend fun send(email: String) = withContext(Dispatchers.IO) {
        request(auth+"email-otp/send-verification-otp", JSONObject().put("email",email).put("type","sign-in"))
        Unit
    }
    suspend fun signIn(email: String, code: String) = withContext(Dispatchers.IO) {
        synchronized(state) {
            val previous = session.read()
            if (previous?.optBoolean("pendingSignOut") == true) finishSignOut(previous)
            val reply = requireNotNull(request(auth+"sign-in/email-otp", JSONObject().put("email",email).put("otp",code)))
            val user = reply.getJSONObject("user")
            check(user.get("emailVerified") == true)
            val owner = (user.get("id") as String).also { require(it.isNotBlank()) }
            val credential = (reply.get("sessionCredential") as String).also { require(it.isNotBlank()) }
            val next = JSONObject().put("owner",owner).put("credential",credential)
            state.invalidateOwner()
            workspace?.let { LauncherHomes.select(it, this@PlayBillingAccount, previous?.getString("owner"), next) }
            session.write(next)
        }
    }

    // Called with the session monitor held. A transient or malformed reply leaves the saved login intact.
    private fun verifySession(record: JSONObject): Instant {
        val reply = try { request(auth+"get-session",bearer=record.getString("credential")) }
        catch (e: BillingResponse) { if (e.status == 401) null else throw e }
        if (reply == null || (reply.has("session") && reply.isNull("session") && reply.has("user") && reply.isNull("user"))) {
            state.invalidateOwner()
            session.clear()
            throw BillingSignInRequired()
        }
        val user = reply.getJSONObject("user")
        val details = reply.getJSONObject("session")
        check(user.getString("id") == record.getString("owner") && details.getString("userId") == record.getString("owner"))
        val expires = Instant.parse(details.getString("expiresAt"))
        check(user.getBoolean("emailVerified"))
        if (!expires.isAfter(now())) {
            state.invalidateOwner()
            session.clear()
            throw BillingSignInRequired()
        }
        state.verifiedEmail = (user.opt("email") as? String)?.takeIf { it.isNotBlank() }
        saveRotation(record, reply, expires)
        return expires
    }

    // Local playback of a previously authenticated delivery only. Every network
    // transfer continues to obtain a verified access token and a device signature.
    internal fun canApplySavedDelivery(owner: Pair<String, Long>): Boolean = synchronized(state) {
        val record = session.read() ?: return false
        owner.second == state.epoch && owner.first == record.getString("owner") &&
            !record.optBoolean("pendingSignOut") && record.optLong("verifiedSessionExpiresMillis", 0) > now().toEpochMilli()
    }

    internal fun applyForSavedDelivery(owner:Pair<String,Long>,apply:()->Unit) = synchronized(state) {
        check(canApplySavedDelivery(owner))
        apply()
    }

    private fun saveRotation(record: JSONObject, reply: JSONObject, sessionExpiry: Instant? = null) {
        var changed = false
        if (sessionExpiry != null && record.optLong("verifiedSessionExpiresMillis") != sessionExpiry.toEpochMilli()) {
            record.put("verifiedSessionExpiresMillis", sessionExpiry.toEpochMilli())
            changed = true
        }
        if (!reply.isNull("sessionCredential")) {
            val rotated = reply.getString("sessionCredential")
            check(rotated.isNotBlank())
            if (record.getString("credential") != rotated) {
                record.put("credential", rotated)
                changed = true
            }
        }
        if (changed) session.write(record)
    }

    private fun access(expectedOwner: String?, expectedEpoch: Long?): LauncherAccessToken = synchronized(state) {
        if (expectedEpoch != null && expectedEpoch != state.epoch) throw BillingSignInRequired()
        val record = session.read() ?: throw BillingSignInRequired()
        if (record.optBoolean("pendingSignOut")) {
            finishSignOut(record)
            throw BillingSignInRequired()
        }
        val owner = record.getString("owner")
        if (expectedOwner != null && owner != expectedOwner) throw BillingSignInRequired()
        val cached = state.cached
        if (cached != null && cached.owner == owner && cached.epoch == state.epoch &&
            cached.credential == record.getString("credential") && cached.expires.isAfter(now().plusSeconds(30))) {
            return@synchronized cached
        }
        state.cached = null
        val sessionExpiry = verifySession(record)
        val issued = try { requireNotNull(request(tokenUrl,bearer=record.getString("credential"))) }
        catch (failure: BillingResponse) {
            if (failure.status == 401) verifySession(record)
            throw failure
        }
        saveRotation(record, issued)
        val jwt = issued.getString("token")
        val parts = jwt.split('.')
        check(parts.size == 3)
        val decoder = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
        val claims = JSONObject(String(decoder.decode(parts[1]), Charsets.UTF_8))
        // Reject a mismatched QA response before caching. Only the Worker can verify
        // the signature and active server session. Never fall back to a different route.
        check(claims.getString("sub") == owner)
        if (qa) {
            check(jwt.length <= 8192 && parts.all { it.isNotEmpty() })
            val header = JSONObject(String(decoder.decode(parts.first()), Charsets.UTF_8))
            val audience = if (pilot) "jeero-pq-v2" else "jeero"
            check(header.get("alg") == (if (pilot) "ML-DSA-65" else "EdDSA"))
            check(claims.get("iss") == issuer && claims.get("sub") == owner)
            check(claims.get("aud") == "$audience:$project:$environment")
        }
        val expires = minOf(sessionExpiry, Instant.ofEpochSecond(claims.getLong("exp")))
        check(expires.isAfter(now()))
        LauncherAccessToken(owner, record.getString("credential"), jwt, expires, state.epoch).also { state.cached = it }
    }

    private fun checkCurrent(token: LauncherAccessToken) {
        if (state.epoch != token.epoch) throw BillingSignInRequired()
    }

    private fun authorized(path: String, body: JSONObject?, expectedOwner: String?,
                           proof: (String) -> Map<String,String>): Pair<String, JSONObject> {
        return authorizedCall(expectedOwner, path in retryable) { jwt ->
            requireNotNull(request(api+path, body, jwt, proof(jwt)))
        }
    }

    internal fun downloadPhotoPart(generation:String, lease:String, expectedOwner:String, size:Int, partNumber:Int=1,
                                   proof:(String,String)->Map<String,String>):ByteArray {
        require(java.util.UUID.fromString(generation).toString()==generation && java.util.UUID.fromString(lease).toString()==lease)
        require(size in 1..5*1024*1024 && partNumber in 1..10000)
        val path="/v1/objects/parts?generation=$generation&leaseId=$lease&partNumber=$partNumber"
        return authorizedCall(expectedOwner, true) { token ->
            val conn=URL(origin+path).openConnection() as HttpsURLConnection
            try {
                conn.instanceFollowRedirects=false
                conn.connectTimeout=10000
                conn.readTimeout=20000
                conn.setRequestProperty("Authorization","Bearer "+token)
                conn.setRequestProperty("Accept","application/octet-stream")
                proof(token,path).forEach { (key,value) -> conn.setRequestProperty(key,value) }
                if (conn.responseCode!=200) {
                    val status=conn.responseCode
                    val error=conn.errorStream?.bufferedReader()?.use { reader ->
                        val chars=CharArray(2048)
                        val count=reader.read(chars)
                        if(count>0) runCatching { JSONObject(String(chars,0,count)).optString("error") }.getOrNull() else null
                    }
                    throw BillingResponse(status,error.orEmpty())
                }
                require(conn.contentType?.substringBefore(';')=="application/octet-stream")
                conn.inputStream.use { input ->
                    val bytes=ByteArray(size)
                    java.io.DataInputStream(input).readFully(bytes)
                    check(input.read()==-1)
                    bytes
                }
            } finally { conn.disconnect() }
        }.second
    }

    internal fun uploadPhotoPart(generation:String,lease:String,owner:String,bytes:ByteArray,partNumber:Int=1,
                                 proof:(String,String)->Map<String,String>):JSONObject {
        require(java.util.UUID.fromString(generation).toString()==generation && java.util.UUID.fromString(lease).toString()==lease)
        val path="/v1/objects/parts?generation=$generation&leaseId=$lease&partNumber=$partNumber"
        require(bytes.size in 1..5*1024*1024 && partNumber in 1..10000)
        return authorizedCall(owner,true) { token ->
            val conn=URL(origin+path).openConnection() as HttpsURLConnection
            try {
                conn.instanceFollowRedirects=false
                conn.connectTimeout=10000
                conn.readTimeout=20000
                conn.requestMethod="PUT"
                conn.doOutput=true
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.setRequestProperty("Authorization","Bearer "+token)
                conn.setRequestProperty("Content-Type","application/octet-stream")
                proof(token,path).forEach { (key,value)->conn.setRequestProperty(key,value) }
                conn.outputStream.use { it.write(bytes) }
                val status=conn.responseCode
                val stream=if(status in 200..299) conn.inputStream else conn.errorStream
                val response=stream?.bufferedReader()?.use { reader ->
                    val out=StringBuilder()
                    val buffer=CharArray(512)
                    while(true) {
                        val count=reader.read(buffer)
                        if(count<0) break
                        check(out.length+count<=8192)
                        out.append(buffer,0,count)
                    }
                    out.toString()
                }
                if(status !in 200..299) throw BillingResponse(status,runCatching { JSONObject(response.orEmpty()).optString("error") }.getOrDefault(""))
                JSONObject(response.orEmpty())
            } finally { conn.disconnect() }
        }.second
    }

    private fun <T> authorizedCall(expectedOwner:String?, retryableRequest:Boolean, perform:(String)->T):Pair<String,T> {
        var token = access(expectedOwner, null)
        for (attempt in 0..1) {
            try {
                val reply = perform(token.jwt)
                synchronized(state) { checkCurrent(token) }
                return token.owner to reply
            } catch (failure: BillingResponse) {
                synchronized(state) {
                    checkCurrent(token)
                    if (failure.status != 401) throw failure
                    if (state.cached === token) state.cached = null
                    if (failure.reason != "token_expired") {
                        verifySession(session.read() ?: throw BillingSignInRequired())
                        throw failure
                    }
                }
                // Safe reads and the frozen, operation-ID-deduplicated write may retry once.
                if (attempt != 0 || !retryableRequest) throw failure
                token = access(token.owner, token.epoch)
            }
        }
        error("Unreachable retry state")
    }

    private fun worker(path: String, post: Boolean) =
        authorized(path, if (post) JSONObject() else null, null) { emptyMap() }.second

    suspend fun billingId(): String = withContext(Dispatchers.IO) { worker("billing/google-play/identity",true).getString("appUserId") }
    suspend fun refresh(): Boolean = withContext(Dispatchers.IO) {
        val (owner, reply) = authorized("billing/google-play/reconcile", JSONObject(), null) { emptyMap() }
        check(reply.getInt("version") == 1)
        if (reply.has("subscribed")) {
            val status = reply.get("subscribed")
            check(status is Boolean)
            status
        } else {
            // Older v1 Workers acknowledge reconciliation without an account coverage field.
            authorized("account/status", null, owner) { emptyMap() }.second.getBoolean("subscribed")
        }
    }
    suspend fun subscribed(): Boolean = withContext(Dispatchers.IO) { worker("account/status",false).getBoolean("subscribed") }
    private fun finishSignOut(record: JSONObject) {
        workspace?.let { LauncherHomes.select(it, this, record.getString("owner"), null) }
        try {
            val reply = request(auth+"sign-out",JSONObject(),record.getString("credential"))
            if (reply?.optBoolean("success") != true) throw BillingSignInRequired()
        } catch (failure: BillingResponse) {
            if (failure.status != 401) throw BillingSignInRequired()
        } catch (_: java.io.IOException) { throw BillingSignInRequired() }
        session.clear()
    }

    // The grant has already been checked. A signed-out watch may target an
    // archived owner, so compare the entire slot before touching the login.
    internal fun recordLoss(context: Context, slot: String, digest: String, home:String,
                            accountId:String, generation:String):Boolean = synchronized(state) {
        val owner=session.read()?.getString("owner")
        val matches=owner!=null && slot=="comfer.enrollment.v1."+EnrollmentCrypto.hex(
            EnrollmentCrypto.tuple(origin,issuer,owner,accountId,generation))
        val stop=UnassignedLoss.record(context,digest,home,lossSlot=slot,clearSession=matches)
        if(stop && matches) {
            state.invalidateOwner()
            session.clear()
        }
        stop
    }

    suspend fun signOut() = withContext(Dispatchers.IO) {
        synchronized(state) {
            state.invalidateOwner()
            val record = session.read() ?: return@synchronized
            session.write(record.put("pendingSignOut",true))
            finishSignOut(record)
        }
    }
}

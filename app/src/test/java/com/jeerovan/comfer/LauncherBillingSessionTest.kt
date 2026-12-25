package com.jeerovan.comfer

import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LauncherBillingSessionTest {
    private class MemoryRecord : BillingRecordStore {
        var saved: String? = null
        override fun read() = saved?.let(::JSONObject)
        override fun write(value: JSONObject) { saved = value.toString() }
        override fun clear() { saved = null }
    }

    private class Fixture {
        var time: Instant = Instant.parse("2026-01-01T00:00:00Z")
        val record = MemoryRecord()
        val qa = BuildConfig.BUILD_TYPE == "jeeroQa"
        val pilot = BuildConfig.JEERO_SIGNING_PROFILE == "pilot"
        val scope = if (qa) "pq-pilot-b:staging" else "comfer:production"
        val root = BuildConfig.JEERO_AUTH_ORIGIN + if (qa) "/v1/projects/pq-pilot-b/environments/staging"
            else "/v1/projects/comfer/environments/production"
        val routes = java.util.Collections.synchronizedList(mutableListOf<String>())
        var algorithm = if (pilot) "ML-DSA-65" else "EdDSA"
        var audience = (if (pilot) "jeero-pq-v2:" else "jeero:") + scope
        var issuer = "$root/auth"
        var subject: String? = null
        var failToken = false
        var sessions = 0
        var issued = 0
        var calls = 0
        var expiry = time.plusSeconds(3600)
        var sessionActive = true
        var owner = "one"
        var rejection: BillingResponse? = null
        var tokenLifetime = 300L
        var beforeReply: (() -> Unit)? = null
        var failSignOut = false
        var reconcileReply: JSONObject? = null
        var rotateOnToken = false
        var credential = "session-one"
        val tokensUsed = java.util.Collections.synchronizedList(mutableListOf<String>())
        fun api(state: LauncherSessionState = LauncherSessionState()) = PlayBillingAccount(record, ::http, { time }, state)
        private fun http(url: String, body: JSONObject?, bearer: String?, headers: Map<String,String>): JSONObject? {
            routes.add(url)
            return when {
                url.endsWith("/sign-in/email-otp") -> {
                    credential = "session-$owner"
                    JSONObject().put("user", JSONObject().put("id", owner).put("emailVerified", true)).put("sessionCredential",credential)
                }
                url.endsWith("/get-session") -> {
                    sessions++
                    check(bearer == credential)
                    if (!sessionActive) return null
                    JSONObject().put("user",JSONObject().put("id",owner).put("emailVerified",true))
                        .put("session",JSONObject().put("userId",owner).put("expiresAt",expiry.toString()))
                }
                url.endsWith("/token") -> {
                    issued++
                    check(bearer == credential)
                    if (failToken) throw BillingResponse(503, "unavailable")
                    val claims = JSONObject().put("sub",subject ?: owner).put("exp",time.epochSecond + tokenLifetime)
                        .put("iss",issuer).put("aud",audience)
                    fun encode(value: JSONObject) = Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(value.toString().toByteArray())
                    val header = encode(JSONObject().put("alg",algorithm))
                    JSONObject().put("token","$header.${encode(claims)}.$issued").also {
                        if (rotateOnToken) { credential = "rotated-$issued"; it.put("sessionCredential", credential) }
                    }
                }
                url.endsWith("/sign-out") -> if (failSignOut) throw java.io.IOException() else JSONObject().put("success",true)
                else -> {
                    calls++
                    tokensUsed.add(requireNotNull(bearer))
                    beforeReply?.invoke()
                    rejection?.let { rejection = null; throw it }
                    if (url.endsWith("/reconcile")) reconcileReply ?: JSONObject().put("version",1)
                    else JSONObject().put("version",1).put("subscribed",true)
                }
            }
        }
        fun login(api: PlayBillingAccount) = runBlocking { api.signIn("user@example.test","000000") }
    }

    @Test fun buildSelectsOnlyTheTokenRouteAndKeepsTheIssuer() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        assertTrue(runBlocking { api.subscribed() })
        val native = f.root + "/native/auth/"
        assertEquals(listOf(native+"sign-in/email-otp", native+"get-session",
            if (f.pilot) f.root+"/pq-v2/token" else native+"token",
            api.origin+"/v1/account/status"), f.routes)
        assertEquals(f.root+"/auth", api.issuer)
        if (f.qa) {
            val isolatedId = "com.jeerovan.comfer.jeeroqa"
            if (BuildConfig.JEERO_AUTH_ORIGIN == "https://probe.invalid") {
                assertEquals(isolatedId, BuildConfig.APPLICATION_ID)
            } else {
                assertTrue(BuildConfig.APPLICATION_ID.startsWith("$isolatedId.run"))
            }
            assertEquals(BuildConfig.JEERO_AUTH_ORIGIN.replace("probe.invalid", "comfer.invalid")
                .replace("-auth.", "-comfer."), api.origin)
        }
    }

    @Test fun qaRejectsWrongProfileOrAccountBeforeWorkerAccess() {
        if (BuildConfig.BUILD_TYPE != "jeeroQa") return
        for (field in listOf("alg", "aud", "iss", "sub")) {
            val f = Fixture()
            val api = f.api()
            f.login(api)
            when (field) {
                "alg" -> f.algorithm = if (f.pilot) "EdDSA" else "ML-DSA-65"
                "aud" -> f.audience = "jeero:another:staging"
                "iss" -> f.issuer = "https://other.invalid/auth"
                "sub" -> f.subject = "other"
            }
            assertThrows(IllegalStateException::class.java) { runBlocking { api.subscribed() } }
            assertEquals(0, f.calls)
            assertEquals(1, f.issued)
            assertNotNull(f.record.saved)
        }
    }

    @Test fun failedIssuanceRetriesTheSelectedProfileWithTheSavedSession() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        f.failToken = true
        assertThrows(BillingResponse::class.java) { runBlocking { api.subscribed() } }
        assertEquals(0, f.calls)
        f.failToken = false
        assertTrue(runBlocking { api.subscribed() })
        val selected = f.root + if (f.pilot) "/pq-v2/token" else "/native/auth/token"
        assertEquals(listOf(selected, selected), f.routes.filter { it.endsWith("/token") })
        assertEquals(1, f.calls)
    }

    @Test fun savedDeliveryNeedsTheVerifiedOwnerAndUnexpiredSessionAfterRestart() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        assertFalse(api.canApplySavedDelivery(requireNotNull(api.localOwner())))
        assertTrue(runBlocking { api.subscribed() })
        val restarted = f.api()
        val owner = requireNotNull(restarted.localOwner())
        f.time = f.time.plusSeconds(f.tokenLifetime + 1)
        assertTrue(restarted.canApplySavedDelivery(owner))
        assertFalse(restarted.canApplySavedDelivery("different" to owner.second))
        assertFalse(restarted.canApplySavedDelivery(owner.first to owner.second + 1))
        f.time = f.expiry
        assertFalse(restarted.canApplySavedDelivery(owner))
        assertEquals(1, f.sessions)
        assertEquals(1, f.issued)
    }

    @Test fun warmBillingAndEnrollmentShareTheVerifiedSession() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        assertTrue(runBlocking { api.subscribed() })
        assertEquals("one",api.enrollmentRequest("enrollment/prepare",JSONObject()).first)
        assertEquals(2,f.calls)
        assertEquals(1,f.sessions)
        assertEquals(1,f.issued)
        assertEquals(1,f.tokensUsed.distinct().size)
        assertFalse(f.record.saved!!.contains(f.tokensUsed.first()))
    }

    @Test fun renewalRespectsBothSessionAndTokenDeadlines() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        fun read() = runBlocking { api.subscribed() }
        read()
        f.time = f.time.plusSeconds(271)
        read()
        assertEquals(2,f.issued)
        f.time = f.time.plusSeconds(271)
        f.expiry = f.time.plusSeconds(12)
        read()
        f.time = f.time.plusSeconds(13)
        assertThrows(BillingSignInRequired::class.java) { read() }
        assertNull(f.record.saved)
        assertEquals(3,f.calls)
    }

    @Test fun readAndFrozenWriteRenewOnceButPermissionErrorsDoNotReplay() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        val proofs = mutableListOf<String>()
        f.rejection = BillingResponse(401,"token_expired")
        api.enrollmentRequest("sync/operations",JSONObject(),"one") { jwt ->
            proofs.add(jwt)
            emptyMap()
        }
        assertEquals(2,proofs.distinct().size)
        f.rejection = BillingResponse(403,"access_denied")
        assertThrows(BillingResponse::class.java) { runBlocking { api.subscribed() } }
        assertEquals(2,f.sessions)
        assertEquals(3,f.calls)
        f.rejection = BillingResponse(401,"token_expired")
        assertThrows(BillingResponse::class.java) { runBlocking { api.refresh() } }
        assertEquals(4,f.calls)
    }

    @Test fun endedSessionLocksButATransientFailurePreservesLogin() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        runBlocking { api.subscribed() }
        f.rejection = BillingResponse(503,"auth_provider_unavailable")
        assertThrows(BillingResponse::class.java) { runBlocking { api.subscribed() } }
        assertNotNull(f.record.saved)
        f.sessionActive = false
        f.rejection = BillingResponse(401,"unauthorized")
        assertThrows(BillingSignInRequired::class.java) { runBlocking { api.subscribed() } }
        assertNull(f.record.saved)
        assertThrows(BillingSignInRequired::class.java) { runBlocking { api.subscribed() } }
        assertEquals(3,f.calls)
    }

    @Test fun lateWorkerResponseCannotRestoreSignedOutOrReplacedOwner() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        f.beforeReply = {
            f.beforeReply = null
            runBlocking { api.signOut() }
            f.owner = "two"
            f.login(api)
        }
        assertThrows(BillingSignInRequired::class.java) { runBlocking { api.subscribed() } }
        assertThrows(BillingSignInRequired::class.java) { api.enrollmentRequest("sync/feed",JSONObject(),"one") }
        assertEquals("two",api.enrollmentRequest("enrollment/prepare",JSONObject()).first)
        assertEquals(2,f.tokensUsed.distinct().size)
    }

    @Test fun interruptedSignOutSurvivesRestart() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        runBlocking { api.subscribed() }
        f.failSignOut = true
        assertThrows(BillingSignInRequired::class.java) { runBlocking { api.signOut() } }
        val restarted = f.api()
        assertThrows(BillingSignInRequired::class.java) { runBlocking { restarted.subscribed() } }
        assertTrue(f.record.read()!!.getBoolean("pendingSignOut"))
        f.failSignOut = false
        assertThrows(BillingSignInRequired::class.java) { runBlocking { restarted.subscribed() } }
        assertNull(f.record.saved)
        assertEquals(1,f.calls)
    }

    @Test fun currentCoverageReturnsInTheReconcileResponseAndOlderWorkersFallBack() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        f.reconcileReply = JSONObject().put("version",1).put("subscribed",false)
        assertEquals(false,runBlocking { api.refresh() })
        assertEquals(1,f.calls)
        f.reconcileReply = JSONObject().put("version",1)
        assertEquals(true,runBlocking { api.refresh() })
        assertEquals(3,f.calls)
        f.reconcileReply = JSONObject().put("version",1).put("subscribed","invalid")
        assertThrows(IllegalStateException::class.java) { runBlocking { api.refresh() } }
        assertEquals(4,f.calls)
    }

    @Test fun rotatedCredentialsSurviveRestartWithoutPersistingWorkerTokens() {
        val f = Fixture()
        val api = f.api()
        f.login(api)
        f.rotateOnToken = true
        runBlocking { api.subscribed(); api.subscribed(); f.api().subscribed() }
        assertEquals(2,f.sessions)
        assertEquals(2,f.issued)
        assertEquals(2,f.tokensUsed.distinct().size)
        assertEquals("rotated-2",f.record.read()!!.getString("credential"))
    }

    @Test fun layoutWaitsForInstallationWithoutBlockingJournalSessionCheck() {
        val fixture = Fixture()
        val state = LauncherSessionState()
        val home = fixture.api(state)
        val journal = fixture.api(state)
        fixture.login(home)
        val owner = requireNotNull(home.localOwner())
        home.ensureVerifiedSession(owner)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val seconds = java.util.concurrent.TimeUnit.SECONDS
        val started = java.util.concurrent.CompletableFuture<Thread>()
        try {
            // Journal owns the installation guard. Home needs the same guard
            // to look up the active enrollment inside its verified callback.
            val result = synchronized(InstallationLossWatch) {
                val layout = pool.submit<Boolean> {
                    started.complete(Thread.currentThread())
                    home.applyForVerifiedSession(owner) {
                        synchronized(InstallationLossWatch) { check(home.localOwner() == owner) }
                    }
                    true
                }
                val worker = started.get(5, seconds)
                val deadline = System.nanoTime() + seconds.toNanos(5)
                while (worker.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
                assertEquals(Thread.State.BLOCKED, worker.state)
                // A bounded independent read detects inversion without hanging the JVM.
                assertEquals(owner, pool.submit<Pair<String, Long>?> { journal.localOwner() }.get(3, seconds))
                journal.applyForVerifiedSession(owner) {}
                layout
            }
            assertTrue(result.get(5, seconds))
        } finally { pool.shutdownNow() }
    }

    @Test fun concurrentWorkerReadsShareOneIssuerRefresh() {
        val f = Fixture()
        val state = LauncherSessionState()
        val first = f.api(state)
        val second = f.api(state)
        f.login(first)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val gate = java.util.concurrent.CountDownLatch(1)
        try {
            val reads = listOf(first, second).map { client ->
                pool.submit<Boolean> { gate.await(); runBlocking { client.subscribed() } }
            }
            gate.countDown()
            assertTrue(reads.all { it.get(5, java.util.concurrent.TimeUnit.SECONDS) })
            assertEquals(1,f.sessions)
            assertEquals(1,f.issued)
            assertEquals(2,f.tokensUsed.size)
        } finally { pool.shutdownNow() }
    }
}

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
                    val claims = JSONObject().put("sub",owner).put("exp",time.epochSecond + tokenLifetime)
                    val part = Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toString().toByteArray())
                    JSONObject().put("token","header.$part.$issued").also {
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

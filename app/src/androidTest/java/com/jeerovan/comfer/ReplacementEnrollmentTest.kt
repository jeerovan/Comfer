package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.util.UUID
import android.util.Base64
import com.jeerovan.comfer.tasks.TaskAuthoredEdit
import com.jeerovan.comfer.tasks.TaskItem
import com.jeerovan.comfer.tasks.TaskReplicaState
import com.jeerovan.comfer.tasks.TaskStorage

class ReplacementEnrollmentTest {
    private fun coldStartupFixture(context: android.content.Context): Boolean =
        context.packageName == "com.jeerovan.comfer.lossqa" &&
            InstrumentationRegistry.getArguments().getString("lossRuntime") == "1"

    private fun databases(context: android.content.Context) = listOf(
        com.jeerovan.comfer.notes.NotesDatabase.get(context),
        com.jeerovan.comfer.tasks.TaskDatabase.get(context),
        com.jeerovan.comfer.journals.JournalDatabase.get(context),
    )

    // Run in a second instrumentation invocation after verified loss stopped the QA process.
    @Test fun reportedLauncherColdStartClearsUnassignedRecords() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        org.junit.Assume.assumeTrue(coldStartupFixture(app))
        assertEquals("keep", java.io.File(app.noBackupFilesDir, "unrelated-fixture").readText())
        assertFalse(java.io.File(app.noBackupFilesDir, "journal-media/loss-fixture").exists())
        val receipts = checkNotNull(java.io.File(app.noBackupFilesDir, "reported-installations").listFiles())
        assertTrue(receipts.any { it.extension == "done" })
        assertFalse(receipts.any { it.extension == "pending" })
        databases(app).forEach { database ->
            database.openHelper.readableDatabase.query(
                "SELECT name FROM sqlite_master WHERE name='loss_test_canary'"
            ).use { assertFalse(it.moveToFirst()) }
        }
    }

    @Test fun revokedInstallationRecoversWithStableFreshGrantAfterLostReply() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = java.io.File(app.cacheDir, "loss-fixture-" + UUID.randomUUID())
        fun directory(name: String) = java.io.File(folder, name).apply { mkdirs() }
        val coldStart = coldStartupFixture(app)
        val context = if (coldStart) app else object : android.content.ContextWrapper(app) {
            override fun getNoBackupFilesDir() = directory("private")
            override fun getFilesDir() = directory("files")
            override fun getCacheDir() = directory("cache")
        }
        var stops = 0
        val owner = "fixture-" + UUID.randomUUID()
        val workspace = UUID.randomUUID().toString()
        val generation = UUID.randomUUID().toString()
        var root: JSONObject? = null
        val devices = mutableMapOf<String,String>()
        var revoked: String? = null
        var reportedLost: String? = null
        val accepted = mutableMapOf<String,JSONObject>()
        val frozenBodies = mutableMapOf<String,String>()
        var beforeReconnect = true
        var attempts = 0
        var lookups = 0
        var missingReply = true
        var denyProbe = false
        var covered = true
        var alternateGeneration: String? = null
        var sessionRecord: JSONObject? = JSONObject().put("owner", owner).put("credential", "fixture")
        val session = object : BillingRecordStore {
            override fun read() = sessionRecord?.let { JSONObject(it.toString()) }
            override fun write(value: JSONObject) { sessionRecord = JSONObject(value.toString()) }
            override fun clear() { sessionRecord = null }
        }
        val issuer = "https://auth.jeero.one/v1/projects/comfer/environments/production/auth"
        val http: BillingHttp = { url, body, bearer, headers ->
            if (sessionRecord == null) check(url.endsWith("/devices/loss-status"))
            val response = JSONObject().put("version", 1)
            when {
                url.endsWith("/sign-out") -> response.put("success",true)
                url.endsWith("/devices/loss-status") -> {
                    assertNull(bearer)
                    val query = requireNotNull(body)
                    val id = query.getString("deviceId")
                    val signature = headers.getValue("Authorization").removePrefix("Comfer-Loss ")
                    com.google.crypto.tink.subtle.Ed25519Verify(EnrollmentCrypto.decode(devices.getValue(id),32)).verify(
                        EnrollmentCrypto.decode(signature,64),EnrollmentCrypto.tuple("comfer",1,"loss-status",
                            PlayBillingAccount.serviceOrigin,workspace,generation,id))
                    response.put("challenge",query.getString("challenge")).put("reportedLost",id == reportedLost)
                }
                url.endsWith("/get-session") -> response
                    .put("user", JSONObject().put("id",owner).put("emailVerified",true))
                    .put("session", JSONObject().put("userId",owner).put("expiresAt",Instant.now().plusSeconds(300).toString()))
                url.endsWith("/token") -> {
                    val claims = JSONObject().put("sub",owner).put("exp",Instant.now().epochSecond + 300)
                    val part = Base64.encodeToString(claims.toString().toByteArray(),Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
                    response.put("token","fixture.$part.fixture")
                }
                url.endsWith("/prepare") && !covered -> throw BillingResponse(403,"access_denied")
                url.endsWith("/inspect") -> response.put("recovery",JSONObject().put("accountId",workspace)
                    .put("generation",generation).put("ownershipPublicKey",requireNotNull(root).getString("ownershipPublicKey")))
                url.endsWith("/prepare") -> response.put("accountId",workspace)
                    .put("generation",alternateGeneration ?: generation)
                    .put("root",if (alternateGeneration != null) JSONObject.NULL else root ?: JSONObject.NULL)
                url.endsWith("/devices") || url.endsWith("/root") -> {
                    val device = body!!.getJSONObject("device")
                    val id = device.getString("id")
                    assertEquals(id,headers["x-comfer-device"])
                    assertTrue(headers.containsKey("x-comfer-ownership"))
                    val key = device.getString("publicKey")
                    check(devices.put(id,key)?.let { it == key } != false)
                    if (root == null) root = body.getJSONObject("root")
                    else if (missingReply) { missingReply = false; throw IOException("fixture dropped committed reply") }
                    response.put("accountId",workspace).put("generation",generation).put("deviceId",id)
                }
                url.endsWith("/operations") -> {
                    check(headers["x-comfer-device"] in devices && headers["x-comfer-device"] != revoked)
                    val op = body!!.getString("operationId")
                    val payload = body.toString()
                    check(frozenBodies.put(op,payload)?.let { it == payload } != false)
                    attempts++
                    val member = body.getJSONArray("members").getJSONObject(0)
                    val receipt = response.put("operationId",op).put("members",org.json.JSONArray().put(
                        JSONObject().put("kind","note").put("id",member.getString("id")).put("revision","1")))
                    // First edit committed without an acknowledgement; the second never reached storage.
                    if (!beforeReconnect || attempts == 1) accepted[op] = receipt
                    if (beforeReconnect) throw IOException("Uncertain fixture write")
                    receipt
                }
                url.endsWith("/membership") -> {
                    if (denyProbe) throw BillingResponse(403,"access_denied")
                    val id = headers["x-comfer-device"]
                    check(id in devices)
                    val status = when (id) {
                        reportedLost -> "lost_or_stolen"
                        revoked -> "removed"
                        else -> "active"
                    }
                    response.put("accountId",workspace).put("generation",generation)
                        .put("deviceId",id).put("status",status)
                    if (status == "active") {
                        val signature = headers["x-comfer-ownership"]
                        if (signature != null) {
                            val c = EnrollmentCrypto
                            com.google.crypto.tink.subtle.Ed25519Verify(c.decode(requireNotNull(root).getString("ownershipPublicKey"),32))
                                .verify(c.decode(signature,64),c.tuple("comfer",1,"trust-device",PlayBillingAccount.serviceOrigin,
                                    issuer,owner,workspace,requireNotNull(id),"POST","/v1/devices/membership",
                                    headers.getValue("x-comfer-time"),headers.getValue("x-comfer-nonce"),
                                    c.hex(requireNotNull(body).toString().toByteArray()),c.hex(requireNotNull(bearer).toByteArray())))
                        }
                        response.put("ownerProof",signature != null)
                    }
                    if (status == "lost_or_stolen") response.put("lossEpoch",1)
                    response
                }
                url.endsWith("/receipts") -> {
                    if (denyProbe) throw BillingResponse(403,"access_denied")
                    if (headers["x-comfer-device"] == revoked) throw BillingResponse(403,"device_revoked")
                    check(headers["x-comfer-device"] in devices)
                    val ids = body!!.getJSONArray("operationIds")
                    val receipts = org.json.JSONArray()
                    for (i in 0 until ids.length()) {
                        lookups++
                        accepted[ids.getString(i)]?.let(receipts::put)
                    }
                    response.put("receipts",receipts)
                }
                else -> error("Unexpected route")
            }
        }
        fun reopen(): LauncherEnrollment {
            val billing = PlayBillingAccount(session,http)
            return if (coldStart) LauncherEnrollment(context, billing)
                else LauncherEnrollment(context, billing) { stops++ }
        }
        val first = reopen()
        val (initial, start) = first.prepare()
        assertEquals(EnrollmentStep.New,start)
        val words = first.newWords(initial)
        first.acknowledge(initial,words)
        first.registerReviewed(initial)
        covered = false
        val (renew, renewalStep) = reopen().prepare()
        assertEquals("Renew",renewalStep.name)
        assertEquals(true,renew.ownerProof)
        val c=EnrollmentCrypto
        val slot="comfer.enrollment.v1."+c.hex(c.tuple(PlayBillingAccount.serviceOrigin,issuer,owner,workspace,generation))
        val savedGrant=BillingSessionFile(context,slot,slot)
        val old=requireNotNull(savedGrant.read())
        check(old.remove("ownerSigningSeed") != null)
        savedGrant.write(old)
        val upgraded=reopen()
        val legacy=upgraded.prepare().first
        assertEquals(false,legacy.ownerProof)
        try { upgraded.trustDevice(legacy,"wrong"); fail("Expected invalid recovery words") }
        catch (_: WrongRecoveryWords) {}
        assertFalse(requireNotNull(savedGrant.read()).has("ownerSigningSeed"))
        upgraded.trustDevice(legacy,words)
        assertEquals(true,reopen().prepare().first.ownerProof)
        covered = true
        assertEquals(EnrollmentStep.Linked,reopen().prepare().second)
        assertEquals(1,devices.size)
        val edits = List(2) { com.jeerovan.comfer.notes.Note() to UUID.randomUUID().toString() }
        for ((note,mutation) in edits) {
            try { first.publishNewPlainNote(initial,note,mutation); fail("Expected uncertain send") }
            catch (_: IOException) {}
        }
        // Only the disposable directory owns these rows. Never alter the running
        // application database in the separate cold-start loss test.
        val task = TaskItem(id = UUID.randomUUID().toString(), listId = "tasks", title = "Offline task")
        val edit = TaskAuthoredEdit(task.id, UUID.randomUUID().toString(), 123456789L, false)
        val pending = TaskReplicaState(slot, "cursor", "pending-packet")
        if (!coldStart) {
            val localTasks = TaskStorage.open(context)
            try {
                localTasks.dao().tasks(listOf(task))
                localTasks.dao().authoredEdits(listOf(edit))
                localTasks.dao().replicaState(pending)
            } finally { localTasks.close() }
        }
        revoked = devices.keys.single()
        denyProbe = true
        try { reopen().prepare(); fail("Expected entitlement failure") }
        catch (e: BillingResponse) { assertEquals("access_denied",e.reason) }
        denyProbe = false
        val recovering = reopen()
        val (scope, step) = recovering.prepare()
        assertEquals(EnrollmentStep.Recover,step)
        assertFalse(requireNotNull(savedGrant.read()).has("ownerSigningSeed"))
        if (!coldStart) {
            // A reset can return an empty root for the same account. It must
            // never inherit the removed installation's frozen operations.
            assertTrue(WorkspaceRemoval.locked)
            alternateGeneration = UUID.randomUUID().toString()
            val fresh = reopen()
            try {
                fresh.prepare()
                fail("Preparation must wait for cleanup of the previous generation")
            } catch (error: BillingResponse) {
                assertEquals(409,error.status)
                assertEquals("retirement_pending",error.reason)
                assertTrue(WorkspaceRemoval.locked)
            }
            // Also exercise registration directly as if an enrollment form
            // had already been opened before this generation was blocked.
            val other=scope.copy(generation=requireNotNull(alternateGeneration),root=null)
            fresh.acknowledge(other, fresh.newWords(other))
            try {
                fresh.registerReviewed(other)
                fail("A different generation reopened the retained workspace")
            } catch (error: IllegalStateException) {
                assertTrue(error.stackTrace.any { it.className == WorkspaceRemoval::class.java.name && it.methodName == "requireScope" })
                assertTrue(WorkspaceRemoval.locked)
            }
            assertEquals(1, devices.size)
            assertEquals(2, attempts)
            assertEquals(0, lookups)
            alternateGeneration = null
        }
        recovering.acknowledge(scope,words)
        try { recovering.registerReviewed(scope); fail("Expected lost reply") }
        catch (_: IOException) {}
        val retry = reopen()
        val (again, resumed) = retry.prepare()
        assertEquals(EnrollmentStep.Billing,resumed)
        retry.registerReviewed(again)
        assertEquals(2,devices.size)
        assertEquals(2,devices.values.distinct().size)
        val restored = reopen()
        val (restoredScope,linked) = restored.prepare()
        assertEquals(EnrollmentStep.Linked,linked)
        beforeReconnect = false
        val results = edits.map { (note,mutation) -> restored.publishNewPlainNote(restoredScope,note,mutation) }
        assertEquals(accepted.keys,results.toSet())
        assertEquals(2, frozenBodies.size)
        assertEquals(2, lookups)
        assertEquals(3, attempts)
        if (coldStart) {
            databases(app).forEach {
                val db = it.openHelper.writableDatabase
                db.execSQL("CREATE TABLE loss_test_canary (payload TEXT)")
                db.execSQL("INSERT INTO loss_test_canary VALUES ('unsynced local content')")
            }
            java.io.File(app.noBackupFilesDir, "journal-media/loss-fixture").apply {
                parentFile?.mkdirs()
                writeText("private image")
            }
            java.io.File(app.noBackupFilesDir, "unrelated-fixture").writeText("keep")
            PlayBillingAccount(session,http).signOut()
            assertNull(session.read())
            assertTrue(InstallationLossWatch.check(app, PlayBillingAccount.serviceOrigin,http))
            assertTrue(java.io.File(app.noBackupFilesDir, "journal-media/loss-fixture").exists())
            reportedLost = devices.keys.last()
            covered = false
            InstallationLossWatch.check(app, PlayBillingAccount.serviceOrigin,http)
            fail("The reported process stayed open")
        }
        val reopenedTasks = TaskStorage.open(context)
        try {
            assertEquals(task, reopenedTasks.dao().tasks().single())
            assertEquals(edit, reopenedTasks.dao().authoredEdit(task.id))
            assertEquals(pending, reopenedTasks.dao().replicaState().single())
        } finally { reopenedTasks.close() }
        val retained = listOf(TaskStorage.DATABASE, TaskStorage.WRAPPED_KEY).map {
            java.io.File(context.noBackupFilesDir, it).also { file -> assertTrue(file.length() > 0) }
        }
        val local = listOf("notes.db", "journals.db", "journals.db-wal", "journal-media/image",
            TaskStorage.STAGE, TaskStorage.STAGE + "-wal", TaskStorage.STAGE + "-shm",
            TaskStorage.STAGE + "-journal", TaskStorage.WRAPPED_KEY + ".bak", TaskStorage.WRAPPED_KEY + ".new")
            .map { java.io.File(context.noBackupFilesDir, it).apply { parentFile?.mkdirs(); writeText("local") } }
        val restore = java.io.File(context.filesDir, "backup_restore_journal.json").apply { writeText("old snapshot") }
        val control = java.io.File(context.noBackupFilesDir, "other-owner").apply { writeText("keep") }
        reportedLost = devices.keys.last()
        covered = false
        try {
            reopen().prepare()
            fail("A confirmed loss cannot open subscription renewal")
        } catch (e: BillingResponse) {
            assertEquals("device_reported_lost",e.reason)
        }
        assertEquals(1, stops)
        assertNull(sessionRecord)
        UnassignedLoss.detachPending(context)
        UnassignedLoss.purgeDetached(context)
        assertNull(savedGrant.read())
        assertTrue((local + retained).none { it.exists() })
        assertFalse(restore.exists())
        assertEquals("keep", control.readText())
        local.first().writeText("created later")
        assertTrue(InstallationLossWatch.check(context, PlayBillingAccount.serviceOrigin,http))
        assertNull(savedGrant.read())
        assertNull(sessionRecord)
        assertEquals(1, stops)
        UnassignedLoss.detachPending(context)
        assertEquals("created later", local.first().readText())
        check(folder.deleteRecursively())
        assertEquals(2,devices.size)
    }
}

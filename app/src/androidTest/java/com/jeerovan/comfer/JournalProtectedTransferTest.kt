package com.jeerovan.comfer

import android.app.KeyguardManager
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.journals.*
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

class JournalProtectedTransferTest {
    @Test fun lockedSourceResumesAfterSystemUnlock() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("journalProtectedStage") == "transfer")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.jeerovan.comfer" && BuildConfig.DEBUG)
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.getSystemService(KeyguardManager::class.java).isDeviceSecure)
        val account = PlayBillingAccount(context)
        check(account.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        val enrollment = LauncherEnrollment(context, account)
        val (scope, step) = enrollment.prepare()
        check(step == EnrollmentStep.Linked && scope.covered)
        check(scope.account == File(context.cacheDir,"qa-journal-account").readText().trim())
        val db = JournalDatabase.get(context)
        val legacy = JSONArray(File(context.cacheDir,"qa-legacy-journals.json").readText())
        val previous = (0 until legacy.length()).map { legacy.getJSONObject(it).getString("id") }
        val id = db.openHelper.readableDatabase.query("SELECT id FROM journal_entries").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }.single { it !in previous }
        }
        val c = EnrollmentCrypto
        val slot = "comfer.enrollment.v1." + c.hex(c.tuple(account.origin, account.issuer, scope.owner, scope.account, scope.generation))
        val grant = requireNotNull(BillingSessionFile(context,slot,slot).read())
        val identity = c.decode(grant.getString("identity"),32)
        val wire = try { c.taskIdentity(identity,"journal",id) } finally { identity.fill(0) }
        fun remoteRevision(): Long {
            val body = JSONObject().put("version",1).put("generation",scope.generation).put("journalSchemaVersion",3)
                .put("identities",JSONArray().put(JSONObject().put("id",wire).put("kind","journal")))
            val device = grant.getString("id")
            val seed = c.decode(grant.getString("seed"),32)
            val reply = try {
                account.enrollmentRequest("sync/state",body,scope.owner) { token ->
                    val time=(System.currentTimeMillis()/1000).toString()
                    val nonce=c.encode(c.fresh())
                    val fields=arrayOf(scope.owner,scope.account,device,"POST","/v1/sync/state",time,nonce,
                        c.hex(body.toString().toByteArray()),c.hex(token.toByteArray()))
                    mapOf("x-comfer-device" to device,"x-comfer-time" to time,"x-comfer-nonce" to nonce,
                        "x-comfer-signature" to c.sign(seed,c.tuple("comfer",1,"device-request","comfer-sync-v1",*fields)))
                }.second
            } finally { seed.fill(0) }
            check(reply.getString("generation")==scope.generation)
            val head=reply.getJSONArray("entities").getJSONObject(0)
            check(head.getString("kind")=="journal" && head.getString("id")==wire)
            return head.getLong("revision")
        }
        check(JournalProtection.requiresAuthentication(context) && !JournalProtection.authorized())
        check(remoteRevision() == 0L)
        val failure = runCatching { enrollment.publishJournalCreation(scope,id) }.exceptionOrNull()
        check(failure is IllegalStateException && failure.message.orEmpty().contains("unlock",ignoreCase=true)) {
            "Locked transfer did not report a module lock"
        }
        check(db.rawDao().links(id).none { it.scope == slot } && remoteRevision() == 0L)
        context.startActivity(Intent(context,JournalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(100_000) { while (!JournalProtection.authorized()) delay(200) }
        val source = requireNotNull(JournalStore(db).cloudRevision(id))
        check(source.entry.text=="Journal QA protected unlock")
        check(enrollment.publishJournalCreation(scope,id))
        check(enrollment.publishJournalCreation(scope,id))
        check(remoteRevision()==1L)
        check(db.rawDao().links(id).single { it.scope==slot }.localRevision==source.entry.revision)
    }
}

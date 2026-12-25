package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.journals.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File

class JournalLegacyEnrollmentTest {
    @Test fun readHistoricalSourceMetadata() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("journalLegacyStage") == "read-source")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && context.packageName == "com.jeerovan.comfer")
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val id = requireNotNull(args.getString("journalId"))
        val entry = requireNotNull(JournalStore(JournalDatabase.get(context)).cloudRevision(id)).entry
        check(entry.text.matches(Regex("Journal QA automatic [a-f0-9]{10}")))
        java.time.ZoneId.of(entry.zone)
        // Room deliberately clears the plaintext zone. Read the authenticated source document.
        val metadata = JSONObject().put("id", entry.id).put("text", entry.text)
            .put("created", entry.createdAt).put("updated", entry.updatedAt)
            .put("day", entry.day).put("zone", entry.zone)
        File(context.cacheDir, "qa-historical-journal.json").writeText(metadata.toString())
    }

    @Test fun publishArchivedBuildEntries() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("journalLegacyStage") == "publish")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && context.packageName == "com.jeerovan.comfer")
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val account = PlayBillingAccount(context)
        check(account.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        val enrollment = LauncherEnrollment(context, account)
        val (scope, step) = enrollment.prepare()
        check(scope.covered && step == EnrollmentStep.Linked)
        val expectedAccount = File(context.cacheDir, "qa-journal-account").readText().trim()
        check(scope.account == expectedAccount)
        val store = JournalStore(JournalDatabase.get(context))
        val crypto = EnrollmentCrypto
        val slot="comfer.enrollment.v1."+crypto.hex(crypto.tuple(account.origin,account.issuer,scope.owner,scope.account,scope.generation))
        val grant=requireNotNull(BillingSessionFile(context,slot,slot).read())
        check(grant.getBoolean("active"))
        val device=grant.getString("id")
        val seed=crypto.decode(grant.getString("seed"),32)
        val path="sync/feed"
        val body=JSONObject().put("version",1).put("generation",scope.generation).put("cursor",JSONObject.NULL)
            .put("noteSchemaVersion",2).put("journalReaderVersion",3)
        val ready=try { account.enrollmentRequest(path,body,scope.owner){ token ->
            val time=(System.currentTimeMillis()/1000).toString()
            val nonce=crypto.encode(crypto.fresh())
            val fields=arrayOf(scope.owner,scope.account,device,"POST","/v1/"+path,time,nonce,
                crypto.hex(body.toString().toByteArray()),crypto.hex(token.toByteArray()))
            mapOf("x-comfer-device" to device,"x-comfer-time" to time,"x-comfer-nonce" to nonce,
                "x-comfer-signature" to crypto.sign(seed,crypto.tuple("comfer",1,"device-request","comfer-sync-v1",*fields)))
        }.second.getBoolean("journalSyncReady") } finally { seed.fill(0) }

        check(ready)
        val names = setOf("Journal QA legacy one", "Journal QA legacy two")
        val rows = store.dao.exportEntries().filter { it.text in names }
        check(rows.size == 2 && rows.map { it.text }.toSet() == names)
        val expected = JSONArray()
        for (entry in rows) {
            val row = requireNotNull(store.cloudRevision(entry.id))
            check(row.localChange == null)
            check(enrollment.publishJournalCreation(scope, entry.id))
            check(enrollment.publishJournalCreation(scope, entry.id))
            val link = store.db.rawDao().links(entry.id).single { it.scope == slot }
            expected.put(JSONObject().put("id", entry.id).put("text", entry.text)
                .put("createdAt", entry.createdAt).put("updatedAt", entry.updatedAt)
                .put("day", entry.day).put("revision", entry.revision))
            check(link.cloudRevision == 1L)
            check(link.localRevision == entry.revision) { "Original saved revision is missing" }
        }
        File(context.cacheDir,"qa-legacy-journals.json").writeText(expected.toString())
    }
}

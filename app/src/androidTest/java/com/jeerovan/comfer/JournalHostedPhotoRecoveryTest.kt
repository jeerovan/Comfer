package com.jeerovan.comfer

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LocalServerSocket
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.journals.JournalActivity
import com.jeerovan.comfer.journals.JournalDatabase
import com.jeerovan.comfer.journals.JournalMedia
import com.jeerovan.comfer.journals.JournalStore
import com.jeerovan.comfer.journals.JournalProtection
import com.jeerovan.comfer.journals.deliveryBytes
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in only. The host holds credentials in memory and drives the system PIN
 * prompt. Never send credentials as instrumentation arguments or log them. */
class JournalHostedPhotoRecoveryTest {
    @Test fun lockedPhotoAfterProcessDeath() = runBlocking<Unit> {
        val stage = InstrumentationRegistry.getArguments().getString("photoRecovery")
        assumeTrue(stage in setOf("enroll", "offline", "reopen", "publish", "verify"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && BuildConfig.COMFER_JOURNAL_SYNC && BuildConfig.COMFER_JOURNAL_READER)
        check(context.packageName == "com.jeerovan.comfer.notificationtest" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.getSystemService(KeyguardManager::class.java).isDeviceSecure)
        StartupCoordinator.awaitReady()
        val account = PlayBillingAccount(context)
        check(account.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        val enrollment = LauncherEnrollment(context, account)
        val db = JournalDatabase.get(context)
        val rows = db.rawDao()
        if (stage == "verify") {
            check(!JournalProtection.requiresAuthentication(context))
            val scope = requireNotNull(enrollment.creationScope())
            val entry = db.dao().exportEntries().single()
            check(entry.text == "Photo from Android")
            // Check the durable receipt without opening Journal or invoking sync.
            check(rows.links(entry.id).single { it.scope == scope }.cloudRevision == 1L)
            return@runBlocking
        }
        if (stage == "publish") {
            // Opposite protection settings. The peer requires credentials,
            // while this device publishes an ordinary pre-enrollment save.
            check(account.localOwner() == null && db.dao().exportEntries().isEmpty())
            check(!JournalProtection.requiresAuthentication(context))
            val fixture = File(context.cacheDir, "qa-return-photo.jpg")
            val bytes = fixture.readBytes()
            check(EnrollmentCrypto.hex(bytes) == digest)
            fixture.delete()
            val image = "${UUID.randomUUID()}.jpg"
            JournalMedia(context).write(image, bytes, protected = false)
            val store = JournalStore(db)
            val draft = store.ensureDraft().copy(text = "Photo from Android", image = image)
            val saved = store.submit(store.saveDraft(draft))
            enroll(context, account, enrollment)
            val slot = requireNotNull(enrollment.creationScope())
            // Registration must wake the already-running app even though the
            // initial network callback arrived before the grant existed.
            withTimeout(150_000) {
                while (rows.links(saved.id).none { it.scope == slot && it.cloudRevision == 1L }) delay(250)
            }
            check(!JournalProtection.requiresAuthentication(context))
            return@runBlocking
        }
        if (stage == "enroll") {
            check(account.localOwner() == null && db.dao().exportEntries().isEmpty())
            // Synthetic setup on an empty emulator. The later read requires
            // the real Journal activity's credential callback.
            JournalProtection.authorize()
            try { JournalProtection.setEnabled(context, true) }
            finally { JournalProtection.lock() }
            check(JournalProtection.requiresAuthentication(context))
            enroll(context, account, enrollment)
            check(!JournalProtection.authorized() && enrollment.creationScope() != null)
            return@runBlocking
        }

        val networks = context.getSystemService(ConnectivityManager::class.java)
        check(networks.activeNetwork == null)
        check(JournalProtection.requiresAuthentication(context) && !JournalProtection.authorized())
        val slot = requireNotNull(enrollment.creationScope())
        if (stage == "offline") {
            val waiting = requireNotNull(rows.firstDelivery(slot))
            check(waiting.revision == 1L)
            val bytes = requireNotNull(rows.deliveryBytes(waiting.sequence, "photo"))
            check(bytes.size > 283 && EnrollmentCrypto.hex(bytes) != digest)
            check(rows.exportEntries().isEmpty())
        } else {
            check(!rows.hasDeliveries(slot))
        }
        // Even an empty protected store rejects reads before authentication.
        val denied = runCatching { db.dao().exportEntries() }.exceptionOrNull()
        check(denied is IllegalStateException && denied.message == "Unlock Journal before this operation")

        context.startActivity(Intent(context, JournalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(100_000) { while (!JournalProtection.authorized()) delay(150) }
        withTimeout(40_000) { while (rows.hasDeliveries(slot)) delay(150) }
        val entry = db.dao().exportEntries().single()
        check(entry.text == "Confirmed cross-device photograph")
        check(rows.links(entry.id).single { it.scope == slot }.cloudRevision == 1L)
        val photo = requireNotNull(entry.image)
        val media = JournalMedia(context)
        check(EnrollmentCrypto.hex(media.read(photo)) == digest)
        val decoded = requireNotNull(media.thumbnail(photo))
        check(decoded.width > 0 && decoded.height > 0)
        decoded.recycle()
        check(networks.activeNetwork == null)
    }

    private suspend fun enroll(context: Context, account: PlayBillingAccount, service: LauncherEnrollment) {
        val token = UUID.randomUUID().toString()
        val rendezvous = File(context.cacheDir, "journal-hosted-bridge")
        LocalServerSocket("comfer-qa-$token").use { server ->
            try {
                rendezvous.writeText(token)
                server.accept().use { peer ->
                    check(peer.peerCredentials.uid == 2000)
                    peer.soTimeout = 180_000
                    val input = peer.inputStream.bufferedReader()
                    val output = peer.outputStream.bufferedWriter()
                    fun exchange(request: String): String {
                        output.write(request)
                        output.newLine()
                        output.flush()
                        return requireNotNull(input.readLine())
                    }
                    val email = exchange("identity")
                    check(email.matches(Regex("[a-z0-9._-]+[+]comfer-jbind-[a-z0-9]+@gmail[.]com")))
                    account.send(email)
                    account.signIn(email, exchange("otp"))
                    val (scope, step) = service.prepare()
                    check(scope.covered && step == EnrollmentStep.Recover)
                    service.acknowledge(scope, exchange("recover " + scope.account))
                    service.registerReviewed(scope)
                }
            } finally { rendezvous.delete() }
        }
    }

    private val digest = "06ee854b4f347c44c9b675b83d229118345a49281ebbe156e5b272ff8ebde49c"
}


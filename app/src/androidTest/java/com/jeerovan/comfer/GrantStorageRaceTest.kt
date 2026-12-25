package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Test
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The form and background membership checks open independent handles to the same grant. */
class GrantStorageRaceTest {
    @Test fun readingDuringReplacementNeverRollsBackCommittedGrant() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val slot = "test.grant." + UUID.randomUUID()
        val writer = BillingSessionFile(context, slot, slot)
        val reader = BillingSessionFile(context, slot, slot)
        val pool = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val done = AtomicBoolean(false)
        try {
            writer.write(JSONObject().put("revision", 0))
            val observing = pool.submit {
                var prior = 0
                while (!done.get()) {
                    val current = checkNotNull(reader.read()).getInt("revision")
                    check(current >= prior) { "Reader saw a grant go backwards" }
                    prior = current
                    started.countDown()
                }
            }
            check(started.await(10, TimeUnit.SECONDS))
            try {
                for (revision in 1..48) {
                    writer.write(JSONObject().put("revision", revision).put("proposal", "x".repeat(2048)))
                    check(writer.read()?.getInt("revision") == revision) { "Committed grant rolled back" }
                }
            } finally {
                done.set(true)
                observing.get(15, TimeUnit.SECONDS)
            }
            check(reader.read()?.getInt("revision") == 48)
        } finally {
            done.set(true)
            pool.shutdownNow()
            pool.awaitTermination(10, TimeUnit.SECONDS)
            writer.clear()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(slot) }
        }
    }
}

package com.jeerovan.comfer

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class LauncherAccountTimingTest {
    @Test fun matchedColdAndWarmAccountStatus() = runBlocking {
        assumeTrue(BuildConfig.DEBUG && InstrumentationRegistry.getArguments().getString("comferTiming") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val record = BillingSessionFile(context)
        var issuerCalls = 0
        var workerCalls = 0
        var issuerMs = 0L
        var workerMs = 0L
        val transport: BillingHttp = { url, body, bearer, headers ->
            val start = SystemClock.elapsedRealtime()
            val response = billingHttps(url, body, bearer, headers)
            val elapsed = SystemClock.elapsedRealtime() - start
            when {
                url.endsWith("/account/status") -> { workerCalls++; workerMs += elapsed }
                url.endsWith("/get-session") || url.endsWith("/token") -> { issuerCalls++; issuerMs += elapsed }
                else -> error("Unexpected route in account-status sample")
            }
            response
        }
        val warm = PlayBillingAccount(context, transport)
        check(warm.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        val expected = warm.subscribed()
        repeat(5) { pair ->
            // Reverse the order on alternating pairs to spread short-term network variation.
            for (cold in listOf(pair % 2 == 0, pair % 2 != 0)) {
                val client = if (cold) PlayBillingAccount(record, transport) else warm
                issuerCalls = 0; workerCalls = 0; issuerMs = 0; workerMs = 0
                val start = SystemClock.elapsedRealtime()
                assertEquals(expected, client.subscribed())
                val total = SystemClock.elapsedRealtime() - start
                assertEquals(1, workerCalls)
                val mode = if (cold) "cold" else "warm"
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("comferTiming", "${pair+1},$mode,$issuerCalls,$workerCalls,$issuerMs,$workerMs,$total")
                })
            }
        }
    }
}

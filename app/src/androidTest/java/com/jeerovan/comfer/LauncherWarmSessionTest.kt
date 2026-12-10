package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class LauncherWarmSessionTest {
    @Test fun installedSessionChecksWorkerTwiceWithOneIssuerExchange() = runBlocking {
        assumeTrue(BuildConfig.DEBUG && InstrumentationRegistry.getArguments().getString("comferLiveSession") == "true")
        var sessionReads = 0
        var tokenReads = 0
        var workerReads = 0
        var reconciles = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // Delegate all HTTP to the production transport; count only route classes.
        val account = PlayBillingAccount(context) { url, body, bearer, headers ->
            when {
                url.endsWith("/get-session") -> sessionReads++
                url.endsWith("/token") -> tokenReads++
                url.endsWith("/account/status") -> workerReads++
                url.endsWith("/reconcile") -> reconciles++
            }
            billingHttps(url, body, bearer, headers)
        }
        check(account.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        account.subscribed()
        account.subscribed()
        // A scoped restore/refresh answer serves the account display in the same response.
        account.refresh()
        assertEquals(1, reconciles)
        assertEquals(1, sessionReads)
        assertEquals(1, tokenReads)
        assertEquals(2, workerReads)
    }
}

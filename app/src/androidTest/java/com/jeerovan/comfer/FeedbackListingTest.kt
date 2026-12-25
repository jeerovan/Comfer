package com.jeerovan.comfer

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.utils.CommonUtil.openAppListing
import org.junit.Assert.assertEquals
import org.junit.Test

class FeedbackListingTest {
    private fun checkLaunch(acceptedScheme: String?, vararg expected: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val launches = mutableListOf<String>()
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun startActivity(intent: Intent) {
                assertEquals(Intent.ACTION_VIEW, intent.action)
                val uri = requireNotNull(intent.data)
                launches.add(uri.toString())
                if (uri.scheme != acceptedScheme) throw ActivityNotFoundException()
            }
        }
        val result = java.util.concurrent.FutureTask { openAppListing(context) }
        instrumentation.runOnMainSync(result)
        result.get()
        assertEquals(expected.map { it + context.packageName }, launches)
    }

    private val market = "market://details?id="
    private val web = "https://play.google.com/store/apps/details?id="

    @Test fun installedStoreHandlesListing() = checkLaunch("market", market)
    @Test fun browserHandlesListingIfStoreUnavailable() = checkLaunch("https", market, web)
    @Test fun missingStoreAndBrowserReturnToLauncher() = checkLaunch(null, market, web)
}

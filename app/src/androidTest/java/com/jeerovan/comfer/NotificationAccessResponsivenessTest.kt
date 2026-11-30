package com.jeerovan.comfer

import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationAccessResponsivenessTest {
    @Test
    @SdkSuppress(minSdkVersion = 27)
    fun refreshKeepsMainResponsiveWhileNotificationServiceIsSlow() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val responsive = CountDownLatch(1)
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this

            override fun getSystemService(name: String): Any? {
                if (name == Context.NOTIFICATION_SERVICE) {
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return super.getSystemService(name)
            }
        }
        val main = Handler(Looper.getMainLooper())
        main.post { MyNotificationListenerService.refresh(context) }
        try {
            assertTrue("Refresh reached Android's notification service", started.await(5, TimeUnit.SECONDS))
            main.post { responsive.countDown() }
            assertTrue("Main must handle input while listener access is pending", responsive.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
    }
}

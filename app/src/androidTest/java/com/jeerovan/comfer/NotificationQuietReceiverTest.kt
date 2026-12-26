package com.jeerovan.comfer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.notifications.NotificationQuietHours
import com.jeerovan.comfer.notifications.NotificationQuietReceiver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationQuietReceiverTest {
    @Test fun quietBoundaryFinishesWhileOrdinaryIoIsBusy() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        NotificationQuietHours.reconcile(context)
        val finished = CompletableDeferred<Unit>()
        withBusyIo {
            context.sendOrderedBroadcast(
                Intent(context, NotificationQuietReceiver::class.java)
                    .setAction("${context.packageName}.NOTIFICATION_QUIET_BOUNDARY")
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
                null, object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) { finished.complete(Unit) }
                }, null, 0, null, null,
            )
            assertTrue("Quiet boundary waited for ordinary IO",
                withTimeoutOrNull(3_000) { finished.await(); true } == true)
        }
    }
}

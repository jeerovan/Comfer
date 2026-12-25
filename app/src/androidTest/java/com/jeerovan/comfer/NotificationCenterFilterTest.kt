package com.jeerovan.comfer

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@SdkSuppress(minSdkVersion = 26)
class NotificationCenterFilterTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Suppress("DEPRECATION")
    private fun post(
        app: String = "com.miui.notification",
        channel: String = "notification_center",
        id: Int = 1,
        tag: String? = null,
        change: Notification.() -> Unit = {},
    ): StatusBarNotification {
        val notification = Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.ic_dialog_info).build().apply {
                flags = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR or Notification.FLAG_FOREGROUND_SERVICE
                extras = Bundle().apply {
                    putBoolean("android.reduced.images", true)
                    putParcelable("android.appInfo", context.applicationInfo)
                }
                change()
            }
        return StatusBarNotification(app, app, id, tag, Process.myUid(), Process.myPid(), 0,
            notification, Process.myUserHandle(), System.currentTimeMillis())
    }

    @Test fun onlyTheObservedServiceIdentityMatches() {
        assertTrue(post().isEmptyMiuiServiceMarker())
        assertFalse(post(app = "another.app").isEmptyMiuiServiceMarker())
        assertFalse(post(channel = "alerts").isEmptyMiuiServiceMarker())
        assertFalse(post(id = 2).isEmptyMiuiServiceMarker())
        assertFalse(post(tag = "tagged").isEmptyMiuiServiceMarker())
        assertFalse(post { flags = Notification.FLAG_ONGOING_EVENT }.isEmptyMiuiServiceMarker())
    }

    @Test fun keepHiddenPreviewsAndUpdatesWithAnyContent() {
        assertFalse(post { visibility = Notification.VISIBILITY_SECRET }.isEmptyMiuiServiceMarker())
        assertFalse(post { extras.putString(Notification.EXTRA_TITLE, "New message") }.isEmptyMiuiServiceMarker())
        assertFalse(post { extras.putString(Notification.EXTRA_TEXT, "Content hidden") }.isEmptyMiuiServiceMarker())
        assertFalse(post { extras.putInt(Notification.EXTRA_PROGRESS, 20) }.isEmptyMiuiServiceMarker())
        assertFalse(post { extras.putString("vendor.detail", "custom") }.isEmptyMiuiServiceMarker())
    }

    @Test fun keepAnActionableNoticeEvenWithoutAnyText() {
        val open = PendingIntent.getActivity(context, 129, Intent(context, GuideActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        try {
            assertFalse(post { contentIntent = open }.isEmptyMiuiServiceMarker())
        } finally {
            open.cancel()
        }
    }
}

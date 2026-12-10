package com.jeerovan.comfer

import android.content.Intent
import android.os.SystemClock
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.fail

internal fun changeTestLanguage(tag: String) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    // Exercise the same trampoline used by the language picker in Settings.
    instrumentation.targetContext.startActivity(
        Intent(instrumentation.targetContext, LanguageUpdateActivity::class.java)
            .putExtra(LanguageUpdateActivity.EXTRA_LOCALE_TAG, tag)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
    val deadline = SystemClock.uptimeMillis() + 10000
    do {
        // There may be no active AppCompat delegate between scenarios. On Android 13+
        // the platform owns the selection, including a completed return to system default.
        val current = if (android.os.Build.VERSION.SDK_INT >= 33) {
            instrumentation.targetContext.getSystemService(android.app.LocaleManager::class.java)
                .applicationLocales.toLanguageTags()
        } else {
            var selected = ""
            instrumentation.runOnMainSync { selected = AppCompatDelegate.getApplicationLocales().toLanguageTags() }
            selected
        }
        if (current == tag) return
        SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < deadline)
    fail("LanguageUpdateActivity did not apply '$tag'")
}

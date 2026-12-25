package com.jeerovan.comfer

import android.content.Intent
import android.os.SystemClock
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.fail

internal fun changeTestLanguage(tag: String) {
    // A redundant launch returns from awaitTestLanguage immediately and can
    // receive the next test's selection before the trampoline has finished.
    if (currentTestLanguage() == tag) return
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    // Exercise the same trampoline used by the language picker in Settings.
    instrumentation.targetContext.startActivity(
        Intent(instrumentation.targetContext, LanguageUpdateActivity::class.java)
            .putExtra(LanguageUpdateActivity.EXTRA_LOCALE_TAG, tag)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
    awaitTestLanguage(tag)
}

/** Observe a selection made by either the picker or the system-default handler. */
internal fun awaitTestLanguage(tag: String) {
    val deadline = SystemClock.uptimeMillis() + 10000
    do {
        if (currentTestLanguage() == tag) return
        SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < deadline)
    fail("LanguageUpdateActivity did not apply '$tag'")
}

private fun currentTestLanguage(): String {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    // There may be no active AppCompat delegate between scenarios. On Android 13+
    // the platform owns the selection, including a completed return to system default.
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        return instrumentation.targetContext.getSystemService(android.app.LocaleManager::class.java)
            .applicationLocales.toLanguageTags()
    }
    var selected = ""
    instrumentation.runOnMainSync { selected = AppCompatDelegate.getApplicationLocales().toLanguageTags() }
    return selected
}

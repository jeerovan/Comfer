package com.jeerovan.comfer

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask

class HomeSystemBarsTest {
    private fun startHome() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    private fun <T> onMain(block: () -> T): T {
        val task = FutureTask(Callable { block() })
        InstrumentationRegistry.getInstrumentation().runOnMainSync(task)
        return task.get()
    }

    private fun resumedHome(previous: MainActivity? = null): MainActivity {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val home = onMain {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull { it !== previous }
            }
            if (home != null) return home
            SystemClock.sleep(50)
        }
        error("Home did not resume")
    }

    @Suppress("DEPRECATION")
    private fun verifyBars(home: MainActivity) {
        val colors = home.obtainStyledAttributes(intArrayOf(android.R.attr.statusBarColor))
        try {
            if (Build.VERSION.SDK_INT < 35) {
                assertTrue("The Home theme supplies its startup status bar color", colors.hasValue(0))
                assertEquals("Home theme status bar color", Color.TRANSPARENT, colors.getColor(0, Color.MAGENTA))
            } else {
                val inherited = home.resources.newTheme().apply { applyStyle(R.style.Theme_Comfer, true) }
                    .obtainStyledAttributes(intArrayOf(android.R.attr.statusBarColor))
                try {
                    assertEquals(inherited.getColor(0, Color.MAGENTA), colors.getColor(0, Color.MAGENTA))
                } finally {
                    inherited.recycle()
                }
            }
        } finally {
            colors.recycle()
        }
        assertEquals(Color.TRANSPARENT, home.window.statusBarColor)
        if (Build.VERSION.SDK_INT < 35) assertEquals(Color.TRANSPARENT, home.window.navigationBarColor)
        val controller = WindowCompat.getInsetsController(home.window, home.window.decorView)
        assertEquals(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE,
            controller.systemBarsBehavior)
    }

    @Test fun homeStartsAndRecreatesWithItsExpectedSystemBars() {
        startHome()
        var home = resumedHome()
        try {
            onMain { verifyBars(home); home.recreate() }
            home = resumedHome(previous = home)
            onMain { verifyBars(home) }
        } finally {
            onMain { home.finish() }
        }
    }
}

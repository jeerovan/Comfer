package com.jeerovan.comfer

import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.minutes

/** One instance per Home activity. The application handles cold startup. */
internal class HomeLayoutRefresh(private val request: () -> Unit) {
    private var started = false

    suspend fun whileResumed() {
        if (started) request()
        started = true
        while (true) {
            delay(2.minutes)
            request()
        }
    }
}

package com.jeerovan.comfer

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Saturate ordinary IO without burning CPU. Never leave the workers waiting after an assertion. */
internal suspend fun withBusyIo(block: suspend () -> Unit) = coroutineScope {
    val slots = System.getProperty("kotlinx.coroutines.io.parallelism")?.toInt()
        ?: maxOf(64, Runtime.getRuntime().availableProcessors())
    val entered = CountDownLatch(slots)
    val release = CountDownLatch(1)
    try {
        repeat(slots) {
            launch(Dispatchers.IO) {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS))
            }
        }
        check(entered.await(5, TimeUnit.SECONDS)) { "Ordinary IO did not fill" }
        block()
    } finally {
        release.countDown()
    }
}

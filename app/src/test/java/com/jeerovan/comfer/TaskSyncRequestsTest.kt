package com.jeerovan.comfer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class TaskSyncRequestsTest {
    @Test fun pendingWorkSurvivesFailedAttemptAndConcurrentWakes() = runBlocking {
        val requests = TaskSyncRequests()
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<String>()
        var name = "Offline"
        var attempts = 0
        requests.request() // Connectivity can arrive before the collector runs.
        val worker = launch {
            requests.collect {
                if (++attempts == 1) {
                    started.complete(Unit)
                    resume.await()
                    throw java.io.IOException("lost connection")
                }
                delivered.complete(name)
            }
        }
        try {
            withTimeout(5000) {
                started.await()
                name = "Later edit"
                repeat(30) { requests.request() }
                resume.complete(Unit)
                assertEquals("Later edit", delivered.await())
                assertEquals(2, attempts)
            }
        } finally {
            worker.cancelAndJoin()
        }
    }
}

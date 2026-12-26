package com.jeerovan.comfer.tasks

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskDatabaseOpenerTest {
    @Test(timeout = 20_000)
    fun lateFailureCleanupCannotEvictSuccessfulRetry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val recovered = Room.inMemoryDatabaseBuilder(context, TaskDatabase::class.java).build()
        val attempts = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = IOException("injected open failure")
        val opener = TaskDatabaseOpener {
            if (attempts.incrementAndGet() == 1) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                throw failure
            }
            recovered
        }
        val worker = Executors.newSingleThreadExecutor()
        try {
            val owner = worker.submit<Throwable?> { runCatching { opener.get(context) }.exceptionOrNull() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            // Hold the cleanup monitor so the original owner cannot retire its failure
            // until another caller has already seen that failure and published a retry.
            synchronized(opener) {
                release.countDown()
                assertSame(failure, runCatching { opener.get(context) }.exceptionOrNull())
                assertSame(recovered, opener.get(context))
                assertFalse("The failed owner must still be pending", owner.isDone)
            }
            assertSame(failure, owner.get(5, TimeUnit.SECONDS))
            assertSame(recovered, opener.get(context))
            assertEquals("A stale failure must not force a third open", 2, attempts.get())
        } finally {
            release.countDown()
            worker.shutdownNow()
            recovered.close()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}

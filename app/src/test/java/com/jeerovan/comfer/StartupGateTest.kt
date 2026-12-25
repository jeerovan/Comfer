package com.jeerovan.comfer

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupGateTest {
    @Test
    fun awaitReadySuspendsUntilReady() = runBlocking {
        val gate = StartupGate()
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            gate.awaitReady()
            true
        }

        assertFalse(waiter.isCompleted)
        gate.markReady()

        assertTrue(waiter.await())
        assertTrue(gate.isReady)
    }

    @Test
    fun readyDoesNotLetCancelledWorkThrough() = runBlocking {
        val gate = StartupGate()
        gate.markReady()
        var returned = false
        launch {
            cancel()
            gate.awaitReady()
            returned = true
        }.join()
        assertFalse(returned)
    }

    @Test
    fun failureIsExplicitAndCanBeRetried() = runBlocking {
        val gate = StartupGate()
        gate.markReady()
        gate.awaitReady()
        val failure = IllegalStateException("migration failed")
        gate.markFailed(failure)

        val retry = async(start = CoroutineStart.UNDISPATCHED) {
            gate.awaitReady()
            true
        }
        assertFalse(retry.isCompleted)
        assertTrue(gate.state.value is StartupState.Failed)

        gate.markInitializing()
        yield()
        assertFalse(retry.isCompleted)

        gate.markReady()
        assertTrue(retry.await())
    }
}

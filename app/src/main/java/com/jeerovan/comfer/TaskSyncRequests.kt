package com.jeerovan.comfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Room owns pending edits. Wakes carry neither credentials nor a stale account. */
internal class TaskSyncRequests {
    private val pending = Channel<Unit>(Channel.CONFLATED)

    fun request() { pending.trySend(Unit) }

    suspend fun collect(sync: suspend () -> Unit) {
        for (event in pending) {
            try {
                sync()
            } catch (cancel: CancellationException) {
                currentCoroutineContext().ensureActive()
            } catch (_: Exception) {
                // A new edit, activation or network event retries the frozen packet.
            }
        }
    }
}

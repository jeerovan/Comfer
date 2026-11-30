package com.jeerovan.comfer

import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetDateUpdatesTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val today = LocalDate.of(2026, 11, 30)
    private val midnight = today.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test fun ticksOnTheSameDayAreSkippedButMidnightAndClockRollbackAreDelivered() = runBlocking {
        withTimeout(10_000) {
            val registered = CompletableDeferred<BroadcastReceiver>()
            val context = object : ContextWrapper(target) {
                override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
                    check(requireNotNull(filter).hasAction(Intent.ACTION_DATE_CHANGED))
                    registered.complete(requireNotNull(receiver))
                    return null
                }
                override fun unregisterReceiver(receiver: BroadcastReceiver?) = Unit
            }
            val time = AtomicLong(midnight - 60_000)
            val reads = Channel<Long>(Channel.UNLIMITED)
            val days = Channel<LocalDate>(Channel.UNLIMITED)
            val job = launch {
                widgetDateUpdates(context) { time.get().also { reads.trySend(it) } }
                    .collect { days.send(it.toLocalDate()) }
            }
            try {
                assertEquals(today, days.receive())
                val receiver = registered.await()
                reads.receive() // Lifecycle start.
                reads.receive() // Registered.
                time.set(midnight - 1000)
                receiver.onReceive(context, Intent(Intent.ACTION_TIME_TICK))
                reads.receive()
                time.set(midnight)
                receiver.onReceive(context, Intent(Intent.ACTION_DATE_CHANGED))
                assertEquals(today.plusDays(1), days.receive())
                time.set(midnight - 1)
                receiver.onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))
                assertEquals(today, days.receive())
            } finally {
                job.cancel()
            }
        }
    }

    @Test fun refusedRegistrationStillCrossesMidnightAndNextVisitRetries() = runBlocking {
        val attempts = AtomicInteger()
        val context = object : ContextWrapper(target) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
                attempts.incrementAndGet()
                throw SecurityException("registration unavailable")
            }
        }
        var calls = 0
        val updates = widgetDateUpdates(context) {
            if (++calls <= 2) midnight - 1 else midnight
        }
        val days = withTimeout(5_000) { updates.take(2).toList() }.map { it.toLocalDate() }
        assertEquals(listOf(today, today.plusDays(1)), days)
        calls = 0
        withTimeout(5_000) { updates.take(2).toList() }
        assertEquals(2, attempts.get())
    }
}

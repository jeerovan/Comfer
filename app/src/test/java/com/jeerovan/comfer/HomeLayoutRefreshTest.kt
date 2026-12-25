package com.jeerovan.comfer

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeLayoutRefreshTest {
    @Test fun visibleHomeChecksEveryTwoMinutesWithoutDuplicatingStartup() = runTest {
        val checks = mutableListOf<Long>()
        val home = HomeLayoutRefresh { checks.add(testScheduler.currentTime) }
        backgroundScope.launch { home.whileResumed() }
        advanceTimeBy(119_999)
        runCurrent()
        assertEquals(emptyList<Long>(), checks)
        advanceTimeBy(120_001)
        runCurrent()
        assertEquals(listOf(120_000L, 240_000L), checks)
    }

    @Test fun pauseCancelsTheDueCheckAndResumeStartsOneFreshInterval() = runTest {
        val checks = mutableListOf<Long>()
        val home = HomeLayoutRefresh { checks.add(testScheduler.currentTime) }
        val initial = backgroundScope.launch { home.whileResumed() }
        advanceTimeBy(119_999)
        initial.cancelAndJoin()
        advanceTimeBy(240_000)
        assertEquals(emptyList<Long>(), checks)

        backgroundScope.launch { home.whileResumed() }
        runCurrent()
        assertEquals(listOf(359_999L), checks)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(listOf(359_999L, 479_999L), checks)
    }
}

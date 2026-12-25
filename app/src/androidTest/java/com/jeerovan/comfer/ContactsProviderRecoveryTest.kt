package com.jeerovan.comfer

import android.app.Application
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteDiskIOException
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ContactsProviderRecoveryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val store = ViewModelStore()
    private lateinit var activeSource: Source
    private val first = listOf(Contact(1, "Saved contact", null, "5550101"))
    private val updated = listOf(Contact(2, "Updated contact", null, "5550102"))

    private class Source : ContactSource {
        @Volatile override var isDirty = true
        @Volatile var calls = 0
        @Volatile var queryStarted = CountDownLatch(1)
        var query: suspend () -> List<Contact>? = { emptyList() }
        var permissionChanged: (Boolean) -> Unit = {}
        var release: () -> Unit = {}
        override fun updatePermission(hasPermission: Boolean) = permissionChanged(hasPermission)
        override suspend fun loadContacts(): List<Contact>? {
            calls++
            queryStarted.countDown()
            return query()?.also { isDirty = false }
        }
        override fun close() = release()
    }

    @After fun close() { instrumentation.runOnMainSync { store.clear() } }

    private fun model(source: Source): ContactsViewModel {
        activeSource = source
        lateinit var model: ContactsViewModel
        instrumentation.runOnMainSync {
            model = ContactsViewModel(instrumentation.targetContext.applicationContext as Application, source)
            store.put("contacts", model)
        }
        return model
    }

    private fun refresh(model: ContactsViewModel, permission: Boolean = true, expectQuery: Boolean = permission) {
        val started = CountDownLatch(1)
        activeSource.queryStarted = started
        instrumentation.runOnMainSync { model.refreshIfNeeded(permission) }
        // Main can be idle while the observer is registering. Wait for the actual
        // query before draining Main for the fake's immediate result or suspension.
        if (expectQuery) assertTrue("Contacts query never started", started.await(3, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
    }

    @Test fun slowObserverDoesNotBlockMainAndLateRegistrationIsReleasedOnClear() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val cleared = CountDownLatch(1)
        val released = CountDownLatch(1)
        val source = Source().apply {
            permissionChanged = { granted ->
                if (granted) {
                    entered.countDown()
                    check(unblock.await(5, TimeUnit.SECONDS))
                }
            }
            release = { released.countDown() }
        }
        val model = model(source)
        val main = Handler(Looper.getMainLooper())
        try {
            main.post { model.refreshIfNeeded(true) }
            assertTrue("Observer registration never started", entered.await(3, TimeUnit.SECONDS))
            main.post {
                store.clear()
                cleared.countDown()
            }
            assertTrue("Blocked observer stalled Main or ViewModel teardown", cleared.await(1, TimeUnit.SECONDS))
            assertEquals("Must detach after registration completes", 1L, released.count)
        } finally {
            unblock.countDown()
        }
        assertTrue("Late registration leaked", released.await(3, TimeUnit.SECONDS))
        assertEquals("Cleared model started a contacts query", 0, source.calls)
    }

    @Test fun emptyResultIsDistinctFromLoadingAndCanLaterBePopulated() {
        val pending = CompletableDeferred<List<Contact>>()
        val source = Source().apply { query = { pending.await() } }
        val model = model(source)
        assertEquals(ContactsUiState.Idle, model.state.value)
        refresh(model)
        assertEquals(ContactsUiState.Loading, model.state.value)
        pending.complete(emptyList())
        instrumentation.waitForIdleSync()
        assertEquals(ContactsUiState.Loaded(emptyList()), model.state.value)
        source.isDirty = true
        source.query = { first }
        refresh(model)
        assertEquals(first, model.state.value.contacts)
        source.isDirty = true
        source.query = { emptyList() }
        refresh(model)
        assertEquals(ContactsUiState.Loaded(emptyList()), model.state.value)
    }

    @Test fun unavailableProviderIsNotAnEmptyAddressBook() {
        val source = Source().apply { query = { null } }
        val model = model(source)
        refresh(model)
        assertEquals(ContactsUiState.Unavailable, model.state.value)
        source.query = { first }
        refresh(model)
        source.isDirty = true
        source.query = { null }
        refresh(model)
        assertEquals(first, model.state.value.contacts)
        refresh(model, permission = false)
        assertEquals(ContactsUiState.Idle, model.state.value)
    }

    @Test fun lockedProviderOnFirstLoadCanRecoverOnNextRefresh() {
        val source = Source().apply { query = { throw SQLiteDatabaseLockedException("provider busy") } }
        val model = model(source)
        refresh(model)
        assertTrue(model.state.value.contacts.isEmpty())
        assertEquals(ContactsUiState.Unavailable, model.state.value)
        assertTrue(source.isDirty)
        source.query = { updated }
        refresh(model)
        assertEquals(updated, model.state.value.contacts)
        assertEquals(2, source.calls)
        refresh(model, expectQuery = false)
        assertEquals("Successful cache does not query again", 2, source.calls)
    }

    @Test fun ioFailurePreservesLastGoodListAndRetriesWithoutPublishingPartialData() {
        val source = Source().apply { query = { first } }
        val model = model(source)
        refresh(model)
        source.isDirty = true
        source.query = { throw SQLiteDiskIOException("provider I/O failure") }
        refresh(model)
        assertEquals(first, model.state.value.contacts)
        assertTrue(source.isDirty)
        source.query = { updated }
        refresh(model)
        assertEquals(updated, model.state.value.contacts)
    }

    @Test fun revokedPermissionClearsCachedContactsAfterProviderFailure() {
        val source = Source().apply { query = { first } }
        val model = model(source)
        refresh(model)
        source.isDirty = true
        source.query = { throw SecurityException("permission revoked during query") }
        refresh(model)
        assertTrue(model.state.value.contacts.isEmpty())
        source.query = { updated }
        refresh(model)
        assertEquals(updated, model.state.value.contacts)
        refresh(model, permission = false)
        assertTrue(model.state.value.contacts.isEmpty())
    }

    @Test fun cancelledQueryCannotPublishOverPermissionRevocationAndLaterRefreshRecovers() {
        val source = Source().apply { query = { first } }
        val model = model(source)
        refresh(model)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        source.isDirty = true
        source.query = {
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        refresh(model)
        assertTrue(started.isCompleted)
        refresh(model, permission = false)
        assertTrue(cancelled.isCompleted)
        assertTrue(model.state.value.contacts.isEmpty())
        source.query = { updated }
        refresh(model)
        assertEquals(updated, model.state.value.contacts)
    }
}

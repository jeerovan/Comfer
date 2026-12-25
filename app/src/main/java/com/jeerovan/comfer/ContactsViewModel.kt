package com.jeerovan.comfer

import android.app.Application
import android.database.ContentObserver
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.util.Log
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal sealed interface ContactsUiState {
    val contacts: List<Contact> get() = emptyList()

    data object Idle : ContactsUiState
    data object Loading : ContactsUiState
    data class Loaded(override val contacts: List<Contact>) : ContactsUiState
    data object Unavailable : ContactsUiState
}

class ContactsViewModel internal constructor(
    application: Application,
    private val repository: ContactSource,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, ContactsRepository(application))
    private val _state = MutableStateFlow<ContactsUiState>(ContactsUiState.Idle)
    internal val state = _state.asStateFlow()
    private var refreshJob: Job? = null

    private class ObserverUpdate(val granted: Boolean) {
        val applied = CompletableDeferred<Unit>()
    }
    private val observerUpdates = Channel<ObserverUpdate>(Channel.CONFLATED)

    init {
        // One owner for the synchronous ContentService calls. If registration is still
        // in Binder when the model is cleared, detach as soon as that call returns.
        viewModelScope.launch(Dispatchers.IO) {
            try {
                for (update in observerUpdates) {
                    repository.updatePermission(update.granted)
                    update.applied.complete(Unit)
                }
            } finally {
                repository.close()
            }
        }
    }

    fun refreshIfNeeded(hasPermission: Boolean) {
        val update = ObserverUpdate(hasPermission)
        observerUpdates.trySend(update)
        if (!hasPermission) {
            refreshJob?.cancel()
            _state.value = ContactsUiState.Idle
            return
        }
        val hasResults = _state.value.contacts.isNotEmpty()
        if (!repository.isDirty && hasResults) return
        refreshJob?.cancel()
        if (!hasResults) _state.value = ContactsUiState.Loading
        refreshJob = viewModelScope.launch {
            // Do not miss a provider change between the initial query and registration.
            update.applied.await()
            val result = try {
                repository.loadContacts()
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                _state.value = ContactsUiState.Unavailable
                return@launch
            } catch (e: SQLiteException) {
                Log.w("ContactsViewModel", "Contacts provider unavailable", e)
                null
            }
            // A failed refresh must not replace previously usable contacts.
            if (result != null) {
                _state.value = ContactsUiState.Loaded(result)
            } else if (!hasResults) {
                _state.value = ContactsUiState.Unavailable
            }
        }
    }

}

internal interface ContactSource {
    val isDirty: Boolean
    fun updatePermission(hasPermission: Boolean)
    // null means the provider could not supply a complete result.
    suspend fun loadContacts(): List<Contact>?
    fun close()
}

private class ContactsRepository(private val application: Application) : ContactSource {
    private val loadMutex = Mutex()
    private var observerRegistered = false
    @Volatile override var isDirty = true
        private set

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            isDirty = true
        }
    }

    override fun updatePermission(hasPermission: Boolean) {
        if (hasPermission && !observerRegistered) {
            try {
                application.contentResolver.registerContentObserver(
                    ContactsContract.Contacts.CONTENT_URI,
                    true,
                    observer,
                )
                observerRegistered = true
            } catch (_: SecurityException) {
                observerRegistered = false
            }
        } else if (!hasPermission && observerRegistered) {
            application.contentResolver.unregisterContentObserver(observer)
            observerRegistered = false
        }
    }

    override suspend fun loadContacts(): List<Contact>? = loadMutex.withLock {
        withContext(Dispatchers.IO) {
            val traceCookie = PerformanceTrace.contactQueryStarted()
            PerformanceTrace.beginAsync("contactsQuery", traceCookie)
            val resolver = application.contentResolver
            val cancellationSignal = CancellationSignal()
            val completionHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
                if (cause is CancellationException) cancellationSignal.cancel()
            }
            try {
                val phoneMap = mutableMapOf<Long, String>()
                resolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ),
                    null,
                    null,
                    null,
                    cancellationSignal,
                )?.use { cursor ->
                    val idIndex = cursor.getColumnIndex(
                        ContactsContract.CommonDataKinds.Phone.CONTACT_ID
                    )
                    val numberIndex = cursor.getColumnIndex(
                        ContactsContract.CommonDataKinds.Phone.NUMBER
                    )
                    if (idIndex < 0 || numberIndex < 0) return@withContext null
                    while (cursor.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        val id = cursor.getLong(idIndex)
                        if (!phoneMap.containsKey(id)) {
                            cursor.getString(numberIndex)?.let { phoneMap[id] = it }
                        }
                    }
                } ?: return@withContext null

                val contacts = mutableListOf<Contact>()
                resolver.query(
                    ContactsContract.Contacts.CONTENT_URI,
                    arrayOf(
                        ContactsContract.Contacts._ID,
                        ContactsContract.Contacts.DISPLAY_NAME,
                        ContactsContract.Contacts.PHOTO_URI,
                        ContactsContract.Contacts.HAS_PHONE_NUMBER,
                    ),
                    null,
                    null,
                    null,
                    cancellationSignal,
                )?.use { cursor ->
                    val idIndex = cursor.getColumnIndex(ContactsContract.Contacts._ID)
                    val nameIndex = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                    val photoIndex = cursor.getColumnIndex(ContactsContract.Contacts.PHOTO_URI)
                    val hasPhoneIndex = cursor.getColumnIndex(
                        ContactsContract.Contacts.HAS_PHONE_NUMBER
                    )
                    if (idIndex < 0 || nameIndex < 0 || photoIndex < 0 || hasPhoneIndex < 0) {
                        return@withContext null
                    }
                    while (cursor.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        val id = cursor.getLong(idIndex)
                        val name = cursor.getString(nameIndex)
                        val number = if (cursor.getInt(hasPhoneIndex) > 0) phoneMap[id] else null
                        if (!name.isNullOrEmpty() && number != null) {
                            contacts += Contact(
                                id,
                                name,
                                cursor.getString(photoIndex)?.toUri(),
                                number,
                            )
                        }
                    }
                } ?: return@withContext null
                contacts.distinctBy { it.id }.sortedBy { it.name }
                    .also { isDirty = false }
            } finally {
                completionHandle.dispose()
                PerformanceTrace.endAsync("contactsQuery", traceCookie)
                PerformanceTrace.contactQueryFinished()
            }
        }
    }

    override fun close() {
        if (observerRegistered) {
            application.contentResolver.unregisterContentObserver(observer)
            observerRegistered = false
        }
    }
}

package com.jeerovan.comfer

import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.jeerovan.comfer.notifications.ListenerHealth
import com.jeerovan.comfer.notifications.NotificationItem
import com.jeerovan.comfer.notifications.notificationRedactionPlaceholder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@OptIn(FlowPreview::class)
internal class DebouncedSyncCoordinator(
    private val scope: CoroutineScope,
    debounceMillis: Long,
    private val sync: suspend () -> Unit,
) {
    private val requests = MutableSharedFlow<Unit>(
        replay = 1,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val debouncedRequests = requests.debounce(debounceMillis)
    private var job: Job? = null

    fun start() {
        job?.cancel()
        job = scope.launch { debouncedRequests.collect { sync() } }
    }

    fun request() {
        requests.tryEmit(Unit)
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}

@OptIn(FlowPreview::class)
class MyNotificationListenerService : NotificationListenerService() {
    companion object {
        private val _activeNotifications = MutableStateFlow<List<StatusBarNotification>>(emptyList())
        val activeNotifications = _activeNotifications.asStateFlow()
        private val mutableSnapshot = MutableStateFlow(com.jeerovan.comfer.notifications.NotificationSnapshot())
        val snapshot = mutableSnapshot.asStateFlow()
        @Volatile private var connectedService: MyNotificationListenerService? = null

        @androidx.annotation.WorkerThread
        fun hasAccess(context: Context): Boolean {
            val expected = android.content.ComponentName(context, MyNotificationListenerService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 27) return context.getSystemService(android.app.NotificationManager::class.java)
                .isNotificationListenerAccessGranted(expected)
            return android.provider.Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                ?.split(':')?.any { android.content.ComponentName.unflattenFromString(it) == expected } == true
        }

        // Access reads are serialized so a slow earlier reply cannot undo a newer one.
        // Listener callbacks and all consumers of this suspend function run on Main.
        private val accessReads = Mutex()
        private var listenerEpoch = 0L

        @androidx.annotation.MainThread
        internal suspend fun readAccess(context: Context): Boolean = accessReads.withLock {
            var epoch: Long
            var granted: Boolean
            do {
                epoch = listenerEpoch
                granted = withContext(Dispatchers.IO) { hasAccess(context) }
            } while (epoch != listenerEpoch)
            granted
        }

        private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var recoveryJob: Job? = null
        private var lastRecoveryAttempt = Long.MIN_VALUE

        fun refresh(context: android.content.Context, force: Boolean = false) {
            val app = context.applicationContext
            recoveryScope.launch {
                if (!readAccess(app)) {
                    recoveryJob?.cancel()
                    _activeNotifications.value = emptyList()
                    mutableSnapshot.update { it.copy(items = emptyList(), health = com.jeerovan.comfer.notifications.ListenerHealth.ACCESS_NEEDED) }
                    return@launch
                }
                connectedService?.syncCoordinator?.request()
                if (snapshot.value.health == com.jeerovan.comfer.notifications.ListenerHealth.CONNECTED && connectedService != null) return@launch
                if (recoveryJob?.isActive == true) return@launch
                val now = android.os.SystemClock.elapsedRealtime()
                if (!force && lastRecoveryAttempt != Long.MIN_VALUE && now - lastRecoveryAttempt < 60_000) {
                    mutableSnapshot.update { it.copy(items = emptyList(), health = com.jeerovan.comfer.notifications.ListenerHealth.RECOVERY_NEEDED) }
                    return@launch
                }
                lastRecoveryAttempt = now
                recoveryJob = recoveryScope.launch recovery@ {
                    val component = android.content.ComponentName(app, MyNotificationListenerService::class.java)
                    mutableSnapshot.update { it.copy(items = emptyList(), health = com.jeerovan.comfer.notifications.ListenerHealth.RECONNECTING) }
                    _activeNotifications.value = emptyList()
                    try {
                        android.util.Log.i("NotificationRecovery", "request_rebind")
                        requestRebind(component)
                        repeat(20) {
                            delay(250)
                            if (!readAccess(app)) {
                                mutableSnapshot.update { it.copy(items = emptyList(), health = com.jeerovan.comfer.notifications.ListenerHealth.ACCESS_NEEDED) }
                                return@recovery
                            }
                            if (snapshot.value.health == com.jeerovan.comfer.notifications.ListenerHealth.CONNECTED && connectedService != null) return@recovery
                        }
                        // Through Android 10, requestRebind can be a no-op when the
                        // system still considers a dead listener binding enabled.
                        // Refresh registration without disabling the service or changing access.
                        val manager = app.packageManager
                        val current = manager.getComponentEnabledSetting(component)
                        val defaultState = android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                        val enabledState = android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                        if (android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.Q && (current == defaultState || current == enabledState)) {
                            android.util.Log.i("NotificationRecovery", "refresh_enabled_registration")
                            manager.setComponentEnabledSetting(component,
                                if (current == defaultState) enabledState else defaultState,
                                android.content.pm.PackageManager.DONT_KILL_APP)
                            requestRebind(component)
                        }
                        repeat(80) {
                            delay(250)
                            if (!readAccess(app)) {
                                mutableSnapshot.update { it.copy(items = emptyList(), health = com.jeerovan.comfer.notifications.ListenerHealth.ACCESS_NEEDED) }
                                return@recovery
                            }
                            if (snapshot.value.health == com.jeerovan.comfer.notifications.ListenerHealth.CONNECTED && connectedService != null) return@recovery
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Report a recoverable state, never a healthy empty inbox. */ }
                    val granted = readAccess(app)
                    mutableSnapshot.update {
                        if (granted && it.health == ListenerHealth.CONNECTED && connectedService != null) it
                        else it.copy(items = emptyList(), health = if (granted) ListenerHealth.RECOVERY_NEEDED else ListenerHealth.ACCESS_NEEDED)
                    }
                }
            }
        }

        suspend fun act(key: String, revision: Long, action: String, sessionId: String): String = withContext(Dispatchers.Main) {
            val service = connectedService ?: return@withContext "unavailable"
            if (action == "open") {
                val candidate = service.actionRequests.withLock { service.historyOpenCandidate(key, revision, sessionId) }
                if (candidate != null && !com.jeerovan.comfer.notifications.NotificationHistory.retainOpened(candidate)) return@withContext "history_failed"
            }
            val actionItem = synchronized(service.lock) { service.ledger.current(key, revision) }
            val result = service.actionRequests.withLock {
                var outcome = service.performAction(key, revision, action, sessionId)
                if (action == "open" && outcome in setOf("requested", "app_open_requested") && actionItem != null &&
                    com.jeerovan.comfer.notifications.canManageNotification(actionItem, com.jeerovan.comfer.notifications.NotificationPreferences.state.value.protectedApps)) {
                    val dismissal = service.performAction(key, revision, "dismiss", sessionId)
                    if (dismissal !in setOf("requested", "removed")) outcome = "opened_dismiss_failed"
                }
                outcome
            }
            if (action == "dismiss" && result == "requested" && actionItem != null) {
                com.jeerovan.comfer.notifications.NotificationHistory.dismissFromInbox(com.jeerovan.comfer.notifications.savedNotificationId(actionItem))
            }
            result
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ledger = com.jeerovan.comfer.notifications.NotificationLedger()
    private val handles = linkedMapOf<String, StatusBarNotification>()
    private val lock = Any()
    // Serialize rule and inbox actions without making Main wait on the rule’s Android reads.
    private val actionRequests = Mutex()
    private data class ActionIdentity(val content: android.app.PendingIntent?, val delete: android.app.PendingIntent?, val actions: List<List<Any?>>?)
    private val actionIdentities = mutableMapOf<String, Pair<ActionIdentity, Long>>()
    private var nextActionIdentity = 0L
    @Volatile private var connectionId = ""
    private data class PreparedNotification(val sbn: StatusBarNotification, val content: NotificationItem, val actions: ActionIdentity)

    // Called with lock held. Token changes are committed in the same order as ledger updates.
    private fun resolveActions(prepared: PreparedNotification): NotificationItem {
        val key = prepared.sbn.key
        val previous = actionIdentities[key]
        if (previous != null && previous.first == prepared.actions) {
            return prepared.content.copy(actionSignature = previous.second)
        }
        val token = ++nextActionIdentity
        actionIdentities[key] = prepared.actions to token
        return prepared.content.copy(actionSignature = token)
    }
    private data class Event(val generation: Long, val posted: StatusBarNotification? = null, val removed: String? = null, val configGeneration: Long = com.jeerovan.comfer.notifications.NotificationPreferences.state.value.generation)
    private val events = kotlinx.coroutines.channels.Channel<Event>(256)
    private val syncCoordinator = DebouncedSyncCoordinator(serviceScope, 250L) { events.send(Event(connectionGeneration)) }
    private var periodicJob: Job? = null
    private var consumer: Job? = null
    @Volatile private var connectionGeneration = 0L
    @Volatile private var connected = false
    @Volatile private var overflow = false
    @Volatile private var dirty = false
    @Volatile private var lastSyncElapsed = 0L

    override fun onListenerConnected() {
        super.onListenerConnected()
        listenerEpoch++
        connectionGeneration++
        connectionId = java.util.UUID.randomUUID().toString()
        connected = true
        connectedService = this
        android.util.Log.i("NotificationRecovery", "listener_connected")
        com.jeerovan.comfer.notifications.NotificationPreferences.initialize(this)
        com.jeerovan.comfer.notifications.NotificationHistory.initialize(this)
        serviceScope.launch { com.jeerovan.comfer.notifications.NotificationPreferences.update { it.copy(setup = true) } }
        serviceScope.launch { com.jeerovan.comfer.notifications.NotificationQuietHours.reconcile(this@MyNotificationListenerService) }
        if (consumer == null) consumer = serviceScope.launch {
            for (event in events) {
                try {
                    if (!isCurrent(event)) continue
                    when {
                        event.posted != null -> processPosted(event, event.posted)
                        event.removed != null -> synchronized(lock) {
                            if (isCurrent(event)) {
                                handles.remove(event.removed)
                                actionIdentities.remove(event.removed)
                                ledger.remove(event.removed)
                                dirty = true
                            }
                        }
                        else -> reconcile(event)
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    synchronized(lock) {
                        if (!isCurrent(event)) return@synchronized
                        val wasHealthy = snapshot.value.health == ListenerHealth.CONNECTED
                        mutableSnapshot.update {
                            val health = when {
                                e is SecurityException -> ListenerHealth.RESTRICTED
                                it.health == ListenerHealth.RECOVERY_NEEDED -> it.health
                                else -> ListenerHealth.RECONNECTING
                            }
                            it.copy(items = emptyList(), health = health)
                        }
                        _activeNotifications.value = emptyList()
                        if (e !is SecurityException && wasHealthy) refresh(this@MyNotificationListenerService)
                    }
                }
            }
        }
        syncCoordinator.start()
        syncCoordinator.request()
        periodicJob?.cancel()
        periodicJob = serviceScope.launch {
            while (isActive) {
                delay(1000L)
                if (dirty || android.os.SystemClock.elapsedRealtime() - lastSyncElapsed > 30_000L)
                    events.send(Event(connectionGeneration))
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (!connected) return
        if (sbn != null && events.trySend(Event(connectionGeneration, posted = sbn)).isFailure) reportOverflow()
        syncCoordinator.request()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        if (!connected) return
        if (sbn != null && events.trySend(Event(connectionGeneration, removed = sbn.key)).isFailure) reportOverflow()
        syncCoordinator.request()
    }

    private fun reportOverflow() {
        overflow = true; dirty = true
        mutableSnapshot.update { it.copy(reconciliationNeeded = true) }
    }

    private fun isCurrent(event: Event) = connected && event.generation == connectionGeneration && connectedService === this

    private fun reconcile(event: Event) {
        val cookie = PerformanceTrace.notificationSyncStarted()
        PerformanceTrace.beginAsync("notificationSync", cookie)
        try {
            val live = getActiveNotifications() ?: throw IllegalStateException("Notification listener snapshot unavailable")
            val placeholder = if (live.isEmpty()) null else notificationRedactionPlaceholder(this)
            val prepared = live.map {
                if (!isCurrent(event)) return
                prepare(it, placeholder)
            }
            synchronized(lock) {
                if (!isCurrent(event)) return
                handles.clear()
                live.forEach { handles[it.key] = it }
                actionIdentities.keys.retainAll(handles.keys)
                ledger.reconcile(prepared.map(::resolveActions))
                overflow = false
                dirty = false
                lastSyncElapsed = android.os.SystemClock.elapsedRealtime()
                publish(System.currentTimeMillis())
            }
        } finally {
            PerformanceTrace.endAsync("notificationSync", cookie)
            PerformanceTrace.notificationSyncFinished()
        }
    }

    private suspend fun processPosted(event: Event, sbn: StatusBarNotification) {
        val prepared = prepare(sbn)
        val item = synchronized(lock) {
            if (!isCurrent(event)) return
            handles[sbn.key] = sbn
            resolveActions(prepared).also {
                ledger.put(it)
                dirty = true
            }
        }
        val canCapture = sbn.notification.visibility != android.app.Notification.VISIBILITY_SECRET &&
            !getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked
        if (!isCurrent(event)) return
        com.jeerovan.comfer.notifications.NotificationHistory.offer(item, canCapture)
        applyContentRules(item, event)
    }

    private fun prepare(sbn: StatusBarNotification, placeholder: String? = notificationRedactionPlaceholder(this)): PreparedNotification {
        val n = sbn.notification
        val actions = ActionIdentity(n.contentIntent, n.deleteIntent,
            n.actions?.map { listOf(it.title?.toString(), it.actionIntent, it.remoteInputs?.map { input -> input.resultKey }) })
        val item = runCatching { normalizeContent(sbn, placeholder) }.getOrElse {
            // One unsupported extras payload must not prevent other apps from being viewed.
            NotificationItem(sbn.key, sbn.packageName, sbn.user.hashCode(), "", "", sbn.postTime, sbn.groupKey,
                n.flags and android.app.Notification.FLAG_GROUP_SUMMARY != 0,
                clearable = false, protected = true, hasContentIntent = n.contentIntent != null)
        }
        return PreparedNotification(sbn, item, actions)
    }

    private fun normalizeContent(sbn: StatusBarNotification, placeholder: String?): NotificationItem {
        val notification = sbn.notification
        val extras = notification.extras
        val rawTitle = extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty()
        val title = rawTitle.take(2048)
        val messages = extras?.getParcelableArray(android.app.Notification.EXTRA_MESSAGES)
            ?.mapNotNull { (it as? android.os.Bundle)?.getCharSequence("text")?.toString() }
            ?.takeIf { it.isNotEmpty() }?.joinToString("\n")
        val body = messages ?: extras?.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
            ?: extras?.getCharSequenceArray(android.app.Notification.EXTRA_TEXT_LINES)?.joinToString("\n")
            ?: ""
        val protected = sbn.isOngoing || notification.category in setOf(
            android.app.Notification.CATEGORY_CALL, android.app.Notification.CATEGORY_ALARM,
            android.app.Notification.CATEGORY_TRANSPORT, android.app.Notification.CATEGORY_NAVIGATION,
            android.app.Notification.CATEGORY_SYSTEM,
        )
        return com.jeerovan.comfer.notifications.NotificationItem(
            sbn.key, sbn.packageName, sbn.user.hashCode(), title, body.take(8192), sbn.postTime,
            sbn.groupKey, notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY != 0,
            sbn.isClearable, protected,
            channelId = if (android.os.Build.VERSION.SDK_INT >= 26) notification.channelId else null,
            progress = extras?.getInt(android.app.Notification.EXTRA_PROGRESS, 0) ?: 0,
            progressMax = extras?.getInt(android.app.Notification.EXTRA_PROGRESS_MAX, 0) ?: 0,
            progressIndeterminate = extras?.getBoolean(android.app.Notification.EXTRA_PROGRESS_INDETERMINATE, false) ?: false,
            hasContentIntent = notification.contentIntent != null,
            previewAvailable = com.jeerovan.comfer.notifications.hasNotificationPreview(title, body, placeholder) &&
                (extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty().let { deliveredText ->
                    deliveredText.isBlank() || com.jeerovan.comfer.notifications.hasNotificationPreview(title, deliveredText, placeholder)
                }),
            contentComplete = rawTitle.length <= 2048 && body.length <= 8192 && notification.visibility != android.app.Notification.VISIBILITY_SECRET &&
                !getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked,
        )
    }

    private fun publish(lastSync: Long?) {
        if (!connected) return
        mutableSnapshot.value = com.jeerovan.comfer.notifications.NotificationSnapshot(
            ledger.items(), com.jeerovan.comfer.notifications.ListenerHealth.CONNECTED, lastSync, overflow, connectionId,
        )
        // Home resolves the selected child's artwork by notification key. Keep every
        // handle: deduplicating by app here can retain a newer group summary while
        // notificationChildren selects a different key, yielding the generic icon.
        // Row grouping and badge package membership are handled by their consumers.
        _activeNotifications.value = handles.values.sortedByDescending { it.postTime }
    }

    private suspend fun applyContentRules(item: NotificationItem, event: Event) {
        val config = com.jeerovan.comfer.notifications.NotificationPreferences.state.value
        if (!isCurrent(event) || config.paused || config.generation != event.configGeneration) return
        val activity = com.jeerovan.comfer.notifications.NotificationRuleActivity
        config.rules.filter { it.enabled && it.observeOnly }.forEach { rule ->
            if (com.jeerovan.comfer.notifications.matchNotificationRule(rule, item, config.protectedApps).matches) activity.record(rule.id, "Test only: matched; no action")
        }
        val rule = com.jeerovan.comfer.notifications.firstNotificationRule(item, config) ?: return
        // Act only on fresh posted events, never on refresh/backlog or rule-editor preview.
        // Recheck Android's current content and the saved configuration just before cancellation.
        actionRequests.withLock {
            if (!isCurrent(event) || com.jeerovan.comfer.notifications.NotificationPreferences.state.value.generation != event.configGeneration) return
            val current = getActiveNotifications(arrayOf(item.key))?.firstOrNull() ?: return
            val prepared = prepare(current)
            synchronized(lock) {
                if (!isCurrent(event) || com.jeerovan.comfer.notifications.NotificationPreferences.state.value.generation != event.configGeneration) return
                if (resolveActions(prepared) != item) {
                    activity.record(rule.id, "Skipped: notification changed")
                    return
                }
                try {
                    cancelNotification(item.key)
                    activity.record(rule.id, "Dismissal requested")
                } catch (_: Exception) { activity.record(rule.id, "Dismissal unavailable") }
            }
        }
    }

    private fun historyOpenCandidate(key: String, revision: Long, sessionId: String): com.jeerovan.comfer.notifications.NotificationItem? = synchronized(lock) {
        val config = com.jeerovan.comfer.notifications.NotificationPreferences.state.value
        val item = ledger.current(key, revision) ?: return@synchronized null
        if (!connected || sessionId != connectionId || !config.historyEnabled || item.summary || item.protected ||
            item.appId in config.historyExcludedApps || item.appId in config.protectedApps ||
            (!item.previewAvailable || !item.contentComplete || !com.jeerovan.comfer.notifications.hasNotificationPreview(item.title, item.text)) ||
            handles[key]?.notification?.visibility == android.app.Notification.VISIBILITY_SECRET ||
            getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) null else item
    }

    private fun performAction(key: String, revision: Long, action: String, sessionId: String): String = synchronized(lock) {
        if (!connected || sessionId != connectionId || mutableSnapshot.value.health != com.jeerovan.comfer.notifications.ListenerHealth.CONNECTED) return@synchronized "unavailable"
        val item = ledger.current(key, revision) ?: return@synchronized if (action == "dismiss" && ledger.items().none { it.key == key }) "removed" else "changed"
        try {
            val current = getActiveNotifications(arrayOf(key))?.firstOrNull() ?: return@synchronized "removed"
            if (resolveActions(prepare(current)) != item.copy(revision = 0)) {
                syncCoordinator.request(); return@synchronized "changed"
            }
            when (action) {
                "open" -> {
                    // Launch first. act() requests cancellation only after launch succeeds.
                    val intent = current.notification.contentIntent
                    if (intent != null) intent.send()
                    else return@synchronized openApp(item)
                }
                "dismiss" -> {
                    if (!item.clearable || item.protected || item.summary || item.appId in com.jeerovan.comfer.notifications.NotificationPreferences.state.value.protectedApps) return@synchronized "protected"
                    cancelNotification(key)
                }
                "snooze" -> {
                    if (android.os.Build.VERSION.SDK_INT < 26 || !item.clearable || item.protected || item.appId in com.jeerovan.comfer.notifications.NotificationPreferences.state.value.protectedApps) return@synchronized "unavailable"
                    snoozeNotification(key, 15 * 60_000L)
                }
                else -> return@synchronized "unavailable"
            }
            "requested"
        } catch (_: android.app.PendingIntent.CanceledException) { if (action == "open") openApp(item) else "expired" }
        catch (_: Exception) { "failed" }
    }

    private fun openApp(item: com.jeerovan.comfer.notifications.NotificationItem): String {
        if (item.profile != android.os.Process.myUserHandle().hashCode()) return "unavailable"
        return try {
            val intent = packageManager.getLaunchIntentForPackage(item.app) ?: return "unavailable"
            startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            "app_open_requested"
        } catch (_: Exception) { "failed" }
    }

    private fun clearConnection(): Boolean {
        connectionGeneration++
        connected = false
        val ownsSnapshot = connectedService == null || connectedService === this
        if (ownsSnapshot) listenerEpoch++
        if (connectedService === this) connectedService = null
        synchronized(lock) {
            handles.clear()
            actionIdentities.clear()
            ledger.reconcile(emptyList())
            if (ownsSnapshot) {
                _activeNotifications.value = emptyList()
                mutableSnapshot.update { it.copy(items = emptyList(), health = ListenerHealth.RECONNECTING) }
            }
        }
        return ownsSnapshot
    }

    override fun onListenerDisconnected() {
        clearConnection()
        syncCoordinator.stop(); periodicJob?.cancel()
        super.onListenerDisconnected()
        refresh(this)
    }

    override fun onDestroy() {
        if (clearConnection()) {
            val epoch = listenerEpoch
            val app = applicationContext
            recoveryScope.launch {
                val granted = readAccess(app)
                if (!granted && listenerEpoch == epoch) {
                    mutableSnapshot.update { it.copy(items = emptyList(), health = ListenerHealth.ACCESS_NEEDED) }
                }
            }
        }
        serviceScope.cancel(); events.close()
        super.onDestroy()
    }
}

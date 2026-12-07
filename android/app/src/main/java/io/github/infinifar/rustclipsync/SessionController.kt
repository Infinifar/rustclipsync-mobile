package io.github.infinifar.rustclipsync

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.infinifar.rustclipsync.bindings.FilterConfig
import io.github.infinifar.rustclipsync.bindings.TextFilterMode
import io.github.infinifar.rustclipsync.bindings.testFilter
import io.github.infinifar.rustclipsync.bindings.MobileConfig
import io.github.infinifar.rustclipsync.bindings.MobileException
import io.github.infinifar.rustclipsync.bindings.MobileSession
import io.github.infinifar.rustclipsync.bindings.Platform
import io.github.infinifar.rustclipsync.bindings.SensitivePolicy
import io.github.infinifar.rustclipsync.bindings.SessionStatus
import io.github.infinifar.rustclipsync.bindings.reconnectDelayMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One process owner for UI and service; all entry points and observable state stay on main. */
internal class SessionController(
    context: Context,
    private val resources: (Context) -> Pair<SessionPlatform, ByteArray> = {
        val store = SecureState(it); AndroidPlatform(it, store) to store.key()
    },
    private val open: (MobileConfig, Platform) -> MobileSession = { config, adapter -> MobileSession(config, adapter) },
    private val credentials: (Context) -> ConnectionStore = { SecureConnectionStore(it) },
) {
    private val application = context.applicationContext
    private val connectionStore by lazy { credentials(application) }
    private val connectivity = application.getSystemService(ConnectivityManager::class.java)
    private val preferences = application.getSharedPreferences("background-running-v2", Context.MODE_PRIVATE)
    private val syncPreferences = application.getSharedPreferences("sync-settings", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val notifications = InboxNotifications(application)
    internal val privilegedClipboard get() = (application as SyncApplication).privilegedClipboard
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var scheduler: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    var captureUnavailable by mutableStateOf(false); private set
    private var native: MobileSession? = null
    private var platform: SessionPlatform? = null
    private var retiring: Job? = null
    private var epoch = 0L
    private var intentEpoch = 0L
    private var startingService = false
    private var focused = false
    private var directionDirty = true
    private var storedConnection: ConnectionCredentials? = null
    private var resumeRequested = false
    private var waitForForeground = false
    private var consecutiveFailures = 0u
    private var reconnectAt = 0L
    private var selectedPolicy by mutableStateOf(SensitivePolicy.entries.firstOrNull {
        it.name == syncPreferences.getString("sensitive-policy", "DISABLED")
    } ?: SensitivePolicy.DISABLED)
    val policySelection get() = selectedPolicy
    var notificationAuthorized by mutableStateOf(InboxNotifications.authorized(application)); private set
    var foreground by mutableStateOf(false); private set
    var backgroundEnabled by mutableStateOf(preferences.getBoolean("enabled", false)); private set
    var backgroundRunning by mutableStateOf(false); private set
    var busy by mutableStateOf(false); private set
    var paused by mutableStateOf(syncPreferences.getBoolean("paused", false)); private set
    var pauseUpdating by mutableStateOf(false); private set
    var connected by mutableStateOf(false); private set
    var resumeEnabled by mutableStateOf(syncPreferences.getBoolean("resume-connection", false)); private set
    // Application-owned memory survives Activity/locale recreation; never use rememberSaveable for secrets.
    var connectionServer by mutableStateOf("")
    var connectionUsername by mutableStateOf("")
    var connectionPassword by mutableStateOf("")
    var credentialsBusy by mutableStateOf(true); private set
    var savedCredentials by mutableStateOf(false); private set
    var credentialLoadFailed by mutableStateOf(false); private set
    var credentialMessage by mutableStateOf<UiMessage?>(null); private set
    var status by mutableStateOf<SessionStatus?>(null); private set
    var direction by mutableStateOf(SyncDirection.entries.firstOrNull { it.key == syncPreferences.getString("direction", "both") } ?: SyncDirection.BOTH); private set
    var filterMode by mutableStateOf(TextFilterMode.entries.firstOrNull { it.name == syncPreferences.getString("filter-mode", "OFF") } ?: TextFilterMode.OFF); private set
    var filterRules by mutableStateOf(syncPreferences.getString("filter-rules", "") ?: ""); private set
    var filterDownloads by mutableStateOf(syncPreferences.getBoolean("filter-downloads", false)); private set
    fun filterConfig() = FilterConfig(filterMode, filterRules.lines().map { it.trim() }.filter { it.isNotEmpty() }, filterDownloads)

    // Native direction admission and generation invalidation remain serialized in the facade.
    fun configureDirection(value: SyncDirection) {
        if (value == direction || busy) return
        direction = value
        directionDirty = true
        syncPreferences.edit().putString("direction", value.key).apply()
        native?.clipboardChanged()
        updateWriteAccess()
        syncNotification()
        updateServiceTitle()
        if (connected) command {
            confirmDirection(this)
            UiMessage(R.string.status_direction_changed)
        } else {
            statusText = UiMessage(R.string.status_direction_changed)
            wakeSync()
        }
    }

    fun configureFilter(value: FilterConfig) {
        fun save() {
            filterMode = value.mode; filterRules = value.patterns.joinToString("\n"); filterDownloads = value.downloads
            syncPreferences.edit().putString("filter-mode", filterMode.name).putString("filter-rules", filterRules)
                .putBoolean("filter-downloads", filterDownloads).apply()
        }
        if (busy) return
        if (connected) command {
            try { updateFilter(value); save(); UiMessage(R.string.status_filter_updated) }
            catch (_: MobileException.InvalidInput) { UiMessage(R.string.filter_invalid_syntax) }
        }
        else scope.launch {
            busy = true
            try { withContext(Dispatchers.Default) { testFilter(value, "", false) }; save(); statusText = UiMessage(R.string.status_filter_saved) }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                statusText = UiMessage(R.string.filter_invalid_limits)
            }
            finally { busy = false; wakeSync() }
        }
    }

    val message: String get() = statusText.resolve(application)
    private var statusText by mutableStateOf(UiMessage(R.string.status_idle)); private set

    fun configurePause(value: Boolean) {
        if (pauseUpdating || (!connected && busy) || (value == paused && !resumeRequested)) return
        resumeRequested = !value
        if (value) savePause(true)
        val session = native
        if (session == null) {
            resumeRequested = false
            if (!value) savePause(false)
            statusText = UiMessage(if (value) R.string.sync_paused else R.string.sync_resumed)
            wakeSync(immediateReconnect = true)
            return
        }
        if (!value && !connected && resumeEnabled) {
            wakeSync(immediateReconnect = true)
            return
        }
        val version = epoch
        pauseUpdating = true
        scope.launch {
            try {
                if (!value) confirmDirection(session)
                session.setPaused(value)
                if (version == epoch) {
                    resumeRequested = false
                    savePause(value)
                    val updated = session.status()
                    if (version != epoch) return@launch
                    status = updated
                    statusText = UiMessage(if (value) R.string.sync_paused else R.string.sync_resumed)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (version == epoch) handleFailure(error)
            } finally {
                if (version == epoch) { pauseUpdating = false; wakeSync() }
            }
        }
    }

    private fun savePause(value: Boolean) {
        paused = value
        syncPreferences.edit().putBoolean("paused", value).apply()
        native?.clipboardChanged()
        updateWriteAccess()
        syncNotification()
        updateServiceTitle()
    }

    init {
        scope.launch {
            try {
                val value = withContext(Dispatchers.IO) { connectionStore.load() }
                storedConnection = value
                if (value == null) saveResumeIntent(false) else {
                    connectionServer = value.server; connectionUsername = value.username; connectionPassword = value.password
                    savedCredentials = true
                    credentialMessage = UiMessage(R.string.credentials_restored)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                saveResumeIntent(false)
                credentialLoadFailed = true
                credentialMessage = UiMessage(R.string.credentials_load_failed)
            } finally { credentialsBusy = false; wakeSync() }
        }
    }

    fun forgetCredentials() {
        if (busy || connected || credentialsBusy) return
        saveResumeIntent(false)
        retireSession()
        credentialsBusy = true
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { connectionStore.clear() }
                storedConnection = null
                connectionServer = ""; connectionUsername = ""; connectionPassword = ""
                savedCredentials = false; credentialLoadFailed = false
                credentialMessage = UiMessage(R.string.credentials_deleted)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                credentialMessage = UiMessage(R.string.credentials_delete_failed)
            } finally { credentialsBusy = false; busy = false }
        }
    }

    fun connect(server: String, username: String, password: String, policy: SensitivePolicy) {
        if (busy || credentialsBusy || credentialLoadFailed || connected || paused || !foreground || !focused) return
        saveResumeIntent(false)
        retireSession()
        waitForForeground = false
        selectedPolicy = policy
        scope.launch { attemptConnection(ConnectionCredentials(server, username, password), explicit = true) }
    }

    private suspend fun attemptConnection(connection: ConnectionCredentials, explicit: Boolean) {
        val version = epoch
        val intent = intentEpoch
        busy = true
        try {
            val session = native ?: run {
                retiring?.join()
                if (version != epoch || !foreground || !focused) return
                val (adapter, key) = withContext(Dispatchers.IO) { resources(application) }
                if (version != epoch || !foreground || !focused) {
                    key.fill(0); adapter.revoke(); return
                }
                platform = adapter
                val opened = try {
                    open(MobileConfig(connection.server, connection.username, connection.password, key, selectedPolicy), adapter)
                } finally { key.fill(0) }
                native = opened
                adapter.focus(focused)
                adapter.observe(opened)
                updateWriteAccess()
                opened
            }
            session.updateFilter(filterConfig())
            if (version != epoch) return
            session.updatePolicy(selectedPolicy)
            if (version != epoch) return
            confirmDirection(session)
            if (version != epoch) return
            if (resumeRequested) session.setPaused(false) else session.check()
            val value = session.status()
            if (version != epoch) return
            if (explicit) rememberSuccessfulConnection(connection, intent)
            if (version != epoch) return
            if (resumeRequested) { resumeRequested = false; savePause(false) }
            connectionServer = connection.server; connectionUsername = connection.username; connectionPassword = connection.password
            status = value; connected = true; statusText = UiMessage(R.string.status_connected)
            consecutiveFailures = 0u; reconnectAt = 0L
            updateWriteAccess()
            startBackgroundIfEnabled()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (version == epoch) {
                if (error is MobileException.Clipboard && resumeEnabled && foreground && !focused) {
                    statusText = safeError(error) // A restored upload may need validation after focus returns.
                } else handleFailure(error, connecting = true)
            }
        } finally {
            if (version == epoch) busy = false
            if (explicit) wakeSync()
        }
    }

    private suspend fun rememberSuccessfulConnection(connection: ConnectionCredentials, intent: Long) {
        credentialsBusy = true
        try {
            withContext(Dispatchers.IO) { connectionStore.save(connection) }
            storedConnection = connection
            savedCredentials = true
            credentialMessage = UiMessage(R.string.credentials_saved)
            if (intent == intentEpoch) saveResumeIntent(true)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            credentialMessage = UiMessage(R.string.credentials_save_failed)
        } finally { credentialsBusy = false }
    }

    private suspend fun confirmDirection(session: MobileSession) {
        if (!directionDirty) return
        session.updateDirection(io.github.infinifar.rustclipsync.bindings.SyncDirection.valueOf(direction.name))
        if (session === native) { directionDirty = false; updateWriteAccess(); syncNotification() }
    }

    private fun saveResumeIntent(value: Boolean) {
        if (!value) ++intentEpoch
        resumeEnabled = value
        syncPreferences.edit().putBoolean("resume-connection", value).apply()
    }

    fun uiVisible(value: Boolean) {
        if (value && !foreground) waitForForeground = false
        foreground = value
        updateWriteAccess()
        native?.clipboardChanged() // Invalidate an in-flight receive across a lifecycle transition.
        if (value) {
            notifications.mask(); refreshNotificationAuthorization(); privilegedClipboard.refreshPermission(); startBackgroundIfEnabled()
            // Recreated activities also refresh the running FGS title after a per-app locale change.
            updateServiceTitle()
        }
        else {
            clipboardFocus(false)
            if (!backgroundEnabled || (!backgroundRunning && !startingService)) retireSession()
            else syncNotification()
        }
        refreshScheduler()
        wakeSync(immediateReconnect = value)
    }

    fun clipboardFocus(value: Boolean) {
        val newFocus = value && foreground
        if (newFocus == focused) return
        focused = newFocus
        platform?.focus(focused)
        native?.clipboardChanged()
        if (focused) startBackgroundIfEnabled()
        wakeSync(immediateReconnect = focused)
    }

    fun configureBackgroundRunning(value: Boolean) {
        backgroundEnabled = value
        native?.clipboardChanged()
        updateWriteAccess()
        preferences.edit().putBoolean("enabled", value).apply()
        if (value) startBackgroundIfEnabled() else {
            startingService = false; backgroundRunning = false
            notifications.clear()
            application.stopService(Intent(application, BackgroundSyncService::class.java))
            if (!foreground) retireSession()
        }
        refreshScheduler()
        wakeSync()
    }

    private fun updateWriteAccess() {
        platform?.syncPaused(paused)
        val confirmed = connected && !paused && !directionDirty
        val background = confirmed && backgroundEnabled && backgroundRunning && !foreground
        platform?.foregroundWrite(confirmed && direction.receives && foreground)
        platform?.backgroundRead(background && direction.sends)
        platform?.backgroundWrite(background && direction.receives)
        privilegedClipboard.requireSource(background && direction.sends)
        privilegedClipboard.wake = { native?.clipboardChanged(); wakeSync() }
    }

    private fun startBackgroundIfEnabled() {
        if (!backgroundEnabled || !connected || !foreground || !focused || waitForForeground || backgroundRunning || startingService) return
        startingService = true
        try { application.startForegroundService(Intent(application, BackgroundSyncService::class.java).setAction(InboxNotifications.START)) }
        catch (_: RuntimeException) {
            startingService = false
            statusText = UiMessage(R.string.status_service_denied)
        }
    }

    private fun updateServiceTitle() {
        if (!backgroundRunning) return
        try { application.startService(Intent(application, BackgroundSyncService::class.java).setAction(InboxNotifications.START)) }
        catch (_: RuntimeException) { /* The existing service stays bounded by its system lifetime. */ }
    }

    fun serviceStarted(): Boolean {
        startingService = false
        backgroundRunning = backgroundEnabled && (connected || (backgroundRunning && resumeEnabled && native != null))
        updateWriteAccess()
        syncNotification()
        refreshScheduler()
        wakeSync()
        return backgroundRunning
    }

    fun serviceStopped() {
        startingService = false; backgroundRunning = false
        updateWriteAccess()
        notifications.clear()
        if (!foreground && native != null) retireSession()
        refreshScheduler()
        wakeSync()
    }

    fun serviceTimedOut() {
        // Android restores the eligible budget when the user returns to a foreground Activity.
        waitForForeground = true
        retireSession()
        statusText = UiMessage(R.string.status_service_timeout)
    }

    fun keepServiceOnTaskRemoval(): Boolean = SyncSchedule.keepServiceOnTaskRemoval(
        backgroundEnabled, connected || (resumeEnabled && native != null && backgroundRunning))

    fun notificationEligible(): Boolean = !paused && !directionDirty && direction.receives && backgroundEnabled && backgroundRunning && connected && selectedPolicy == SensitivePolicy.ENCRYPTED_INBOX

    val inboxNotificationReady: Boolean get() = notificationEligible() && notificationAuthorized && status?.inbox != null
    val inboxNotificationHint: String get() = when {
        paused -> application.translated(R.string.sync_paused)
        !connected -> application.translated(R.string.hint_connect_notification)
        !direction.receives -> application.translated(R.string.status_upload_only)
        !backgroundEnabled || !backgroundRunning -> application.translated(R.string.hint_start_listening)
        selectedPolicy != SensitivePolicy.ENCRYPTED_INBOX -> application.translated(R.string.hint_wrong_policy)
        !notificationAuthorized -> application.translated(R.string.hint_notification_denied)
        status?.inbox == null -> application.translated(R.string.hint_empty_inbox)
        else -> application.translated(R.string.hint_inbox_ready)
    }

    private fun syncNotification() = notifications.sync(status?.inbox?.id, notificationEligible())
    fun showInboxNotification() {
        refreshNotificationAuthorization()
        val id = status?.inbox?.id ?: return
        if (inboxNotificationReady) notifications.offer(id)
    }

    fun refreshNotificationAuthorization() {
        notificationAuthorized = InboxNotifications.authorized(application)
        notifications.refreshAuthorization()
        syncNotification()
    }

    private fun wakeSync(immediateReconnect: Boolean = false) {
        if (immediateReconnect) reconnectAt = 0L
        wake.trySend(Unit)
    }

    private fun refreshScheduler() {
        if (!foreground && !backgroundRunning) {
            scheduler?.cancel(); scheduler = null
            networkCallback?.let { connectivity.unregisterNetworkCallback(it) }
            networkCallback = null
            return
        }
        if (scheduler != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var defaultNetwork: Network? = null
            private var validated: Boolean? = null

            override fun onAvailable(network: Network) {
                if (networkCallback !== this) return
                defaultNetwork = network; validated = null
                wakeSync(immediateReconnect = true)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (networkCallback !== this || network != defaultNetwork) return
                val usable = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (usable && validated == false) wakeSync(immediateReconnect = true)
                validated = usable
            }
        }
        try {
            connectivity.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
            networkCallback = callback
        } catch (_: RuntimeException) { /* Foreground wakeups and timed recovery remain available. */ }
        scheduler = scope.launch(start = CoroutineStart.LAZY) {
            while (isActive) {
                val connection = storedConnection
                val wait = when {
                    connection != null && !connected && !busy && !credentialsBusy && !pauseUpdating &&
                        SyncSchedule.canReconnect(resumeEnabled, !credentialLoadFailed, paused && !resumeRequested,
                            foreground, focused, backgroundRunning, native != null, waitForForeground) -> {
                        val delay = reconnectAt - SystemClock.elapsedRealtime()
                        if (delay > 0) delay else {
                            attemptConnection(connection, explicit = false)
                            continue
                        }
                    }
                    scheduledTick() != SyncSchedule.Tick.NONE -> {
                        pollBackground()
                        3_000L
                    }
                    else -> null
                }
                if (wait == null) wake.receive() else withTimeoutOrNull(wait) { wake.receive() }
            }
        }
        scheduler?.start()
    }

    private fun scheduledTick() = SyncSchedule.tick(backgroundEnabled, backgroundRunning, connected,
        busy || pauseUpdating || directionDirty, foreground, focused, direction.receives,
        pending = status?.hasPending == true, paused = paused)

    /** A scheduling tick, not an upload retry loop. Core owns all receive/ack rules. */
    suspend fun pollBackground() {
        when (scheduledTick()) {
            SyncSchedule.Tick.NONE -> return
            SyncSchedule.Tick.FOREGROUND_PENDING -> {
                perform { UiMessage.outcome(retryPending()) }
                return
            }
            SyncSchedule.Tick.FOREGROUND_RECEIVE -> {
                perform { UiMessage.outcome(receive()) }
                return
            }
            SyncSchedule.Tick.BACKGROUND -> Unit
        }
        refreshNotificationAuthorization()
        privilegedClipboard.refresh()
        perform {
            val source = if (direction.sends && privilegedClipboard.ready)
                io.github.infinifar.rustclipsync.bindings.BackgroundClipboardSource.PRIVILEGED
                else io.github.infinifar.rustclipsync.bindings.BackgroundClipboardSource.PENDING_ONLY
            val result = syncBackground(source)
            captureUnavailable = result.capture == io.github.infinifar.rustclipsync.bindings.BackgroundCapture.UNAVAILABLE
            UiMessage(R.string.status_background_sync, listOf(UiMessage.outcome(result.sent), UiMessage.outcome(result.received)))
        }
    }

    suspend fun notificationAction(intent: Intent) = notifications.action(intent, ::notificationEligible) { id ->
        val session = native ?: return@action null
        val version = epoch
        val text = session.readInbox(id)
        if (version == epoch && status?.inbox?.id == id) text else null
    }

    suspend fun notificationCopy(intent: Intent) {
        if (!notificationEligible()) return
        val permit = notifications.claimCopy(intent) ?: return
        val id = permit.id
        val version = epoch
        repeat(80) { if (busy && version == epoch) delay(25) }
        if (busy || version != epoch || !notificationEligible() || notifications.claimCopy(intent) != permit || status?.inbox?.id != id) return
        val adapter = platform ?: return
        // One explicit operation, bound to this item. Recheck authorization,
        // lifecycle, current ticket and lock state inside the main-thread write.
        adapter.explicitCopy(id) { version == epoch && notificationEligible() && notifications.claimCopy(intent) == permit }
        try { perform { copyInbox(id); notifications.mask(); UiMessage(R.string.status_copied) } }
        finally { adapter.explicitCopy(null) { false } }
    }

    fun send() { if (!paused && !pauseUpdating && !directionDirty && focused && direction.sends) command { UiMessage.outcome(sendClipboard()) } }
    fun receive() { if (!paused && !pauseUpdating && !directionDirty && focused && direction.receives) command { UiMessage.outcome(receive()) } }
    fun retry() { if (!paused && !pauseUpdating && !directionDirty && focused) command { UiMessage.outcome(retryPending()) } }
    fun policy(value: SensitivePolicy) {
        if (busy) return
        fun save() {
            selectedPolicy = value
            syncPreferences.edit().putString("sensitive-policy", value.name).apply()
            notifications.clear()
        }
        if (connected) command { updatePolicy(value); save(); UiMessage(R.string.status_policy_saved) }
        else { save(); statusText = UiMessage(R.string.status_policy_saved) }
    }
    fun copyInbox() {
        val id = status?.inbox?.id ?: return
        if (focused) command {
            val version = epoch
            val adapter = platform
            adapter?.explicitCopy(id) { version == epoch && focused && this@SessionController.status?.inbox?.id == id }
            try { copyInbox(id); UiMessage(R.string.status_copied) }
            finally { adapter?.explicitCopy(null) { false } }
        }
    }
    fun clearInbox() { val id = status?.inbox?.id ?: return; command { clearInbox(id); notifications.clear(); UiMessage(R.string.status_inbox_cleared) } }
    private fun command(operation: suspend MobileSession.() -> UiMessage) { scope.launch {
        perform(operation)
        wakeSync()
    } }
    private suspend fun perform(operation: suspend MobileSession.() -> UiMessage) {
        val session = native ?: return
        if (busy || !connected) return
        val version = epoch
        busy = true
        try {
            val result = session.operation(); val value = session.status()
            if (version == epoch) { statusText = result; status = value }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (version == epoch) {
                val value = try { session.status() } catch (cancellation: CancellationException) { throw cancellation }
                catch (_: Exception) { null }
                if (version != epoch) return
                status = value
                handleFailure(error)
            }
        } finally { if (version == epoch) { busy = false; syncNotification() } }
    }

    private fun handleFailure(error: Exception, connecting: Boolean = false) {
        when {
            error is MobileException.Network && resumeEnabled -> {
                // Keep the native owner and its uncertain direction/data operations across retries.
                connected = false
                consecutiveFailures = (consecutiveFailures + 1u).coerceAtMost(6u)
                reconnectAt = SystemClock.elapsedRealtime() + reconnectDelayMs(consecutiveFailures).toLong()
                updateWriteAccess()
                syncNotification()
            }
            connecting || error is MobileException.Network || error is MobileException.Storage ||
                error is MobileException.Closed || error is MobileException.Internal || error is MobileException.Pairing ||
                error is MobileException.Protocol || error is MobileException.ProtocolUnsupported -> {
                saveResumeIntent(false)
                retireSession()
            }
        }
        statusText = safeError(error)
        wakeSync()
    }

    fun close() {
        saveResumeIntent(false)
        retireSession()
        statusText = UiMessage(R.string.status_closed)
    }

    private fun retireSession() {
        ++epoch
        resumeRequested = false; pauseUpdating = false; directionDirty = true
        consecutiveFailures = 0u; reconnectAt = 0L
        startingService = false; backgroundRunning = false
        notifications.clear()
        privilegedClipboard.requireSource(false)
        application.stopService(Intent(application, BackgroundSyncService::class.java))
        platform?.revoke(); platform = null
        val session = native; native = null
        connected = false; busy = false; status = null
        if (session != null) {
            session.requestClose()
            val previous = retiring
            retiring = cleanup.launch {
                previous?.join()
                try { session.shutdown() }
                catch (_: Exception) { /* Revoked; still release the binding. */ }
                finally { session.destroy() }
            }
        }
        refreshScheduler()
        wakeSync()
    }
    private fun safeError(error: Exception): UiMessage = UiMessage(when (error) {
        is MobileException.Closed -> R.string.error_closed
        is MobileException.Busy -> R.string.error_busy
        is MobileException.InvalidInput -> R.string.error_invalid
        is MobileException.Storage -> R.string.error_storage
        is MobileException.Clipboard -> R.string.error_clipboard
        is MobileException.Pairing -> R.string.error_pairing
        is MobileException.Conflict -> R.string.error_conflict
        is MobileException.Expired -> R.string.error_expired
        is MobileException.Network -> R.string.error_network
        is MobileException.Protocol -> R.string.error_protocol
        is MobileException.ProtocolUnsupported -> R.string.error_protocol_unsupported
        is MobileException.Internal -> R.string.error_internal
        else -> R.string.error_platform
    })
}

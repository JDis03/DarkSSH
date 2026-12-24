package com.darkssh.client.service

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Network
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.model.OsType
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.data.repository.TabRepository
import com.darkssh.client.terminal.DarkTerminalSession
import com.darkssh.client.terminal.emulator.TerminalEmulator
import com.darkssh.client.terminal.emulator.TerminalSessionClient
import com.darkssh.client.transport.AbsTransport
import com.darkssh.client.transport.CbsshTerminalTransport
import com.darkssh.client.transport.SSH
import com.darkssh.client.transport.TerminalTransportFactory
import com.darkssh.client.util.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class TerminalBridge(
    val host: Host,
    private val terminalService: TerminalService,
    private val knownHostRepository: KnownHostRepository,
    private val tabRepository: TabRepository,
    private val clipboardManager: ClipboardManager,
    val tabId: String? = null,
    initialFontSize: Float = 14f,
    private val transportFactory: (Host, TerminalBridge, TerminalService, KnownHostRepository) -> AbsTransport = { h, b, s, r ->
        TerminalTransportFactory.create(h, b, s, r)
    },
) : TerminalSessionClient {
    companion object {
        /**
         * Where old transports are closed. It outlives every bridge on purpose: a bridge's own
         * scope is cancelled in [close], which would drop the close of its last transport.
         */
        private val transportCloseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Android SOCK_DESTROY kills TCP sockets ~50-200ms before ConnectivityManager.onLost(). */
        internal const val NETWORK_LOSS_CORRELATION_MS = 5_000L
        internal const val MAX_AUTO_RECONNECT_ATTEMPTS = 3

        /**
         * How long a bridge in [SessionState.WaitingForNetwork] keeps the service's wake lock and
         * Wi-Fi lock. After that it keeps waiting (a returning network still reconnects it, and
         * the reconnect takes the locks again), but it no longer keeps the phone awake.
         */
        internal const val WAITING_FOR_NETWORK_LOCK_LIMIT_MS = 5 * 60_000L

        /**
         * How long a transport waits for the terminal view to report its real size before it
         * requests the PTY. The console now shows the terminal while it connects, so the view
         * is normally laid out within tens of milliseconds, well before the SSH handshake ends.
         * A tab opened off screen never lays out; it falls back to [lastViewportSize].
         */
        internal const val INITIAL_SIZE_WAIT_MS = 500L

        /**
         * All tabs share one screen, so a new bridge with the same font size starts from the
         * last size another view reported instead of the 80x24 placeholder (bug-029).
         */
        @Volatile
        internal var lastViewportSize: ViewportSize? = null

        /** True when a disconnect [deltaMs] ago was caused by the network loss reported now. */
        internal fun isCorrelatedNetworkLoss(deltaMs: Long): Boolean = deltaMs in 0L..NETWORK_LOSS_CORRELATION_MS

        private val RECONNECT_BACKOFF_MS = longArrayOf(750L, 2_000L, 4_000L)

        /** Shown when an automatic reconnect stopped because it needed something from the user. */
        internal const val NEEDS_USER_MESSAGE =
            "Reconnecting needs your password, key passphrase or a host key check. Tap Reconnect to continue."
    }

    private val _fontSize = MutableStateFlow(initialFontSize.coerceIn(8f, 36f))
    val fontSize: StateFlow<Float> = _fontSize

    private var lastFontResizeTime = 0L

    fun increaseFontSize() {
        val now = System.currentTimeMillis()
        if (now - lastFontResizeTime < 80) return
        lastFontResizeTime = now
        val newSize = (_fontSize.value + 2f).coerceAtMost(36f)
        _fontSize.value = newSize
        runCatching { AppPreferences.setTerminalFontSize(terminalService, newSize) }
        com.darkssh.client.util.DebugLogger.UI
            .volumeZoom("UP", newSize)
    }

    fun decreaseFontSize() {
        val now = System.currentTimeMillis()
        if (now - lastFontResizeTime < 80) return
        lastFontResizeTime = now
        val newSize = (_fontSize.value - 2f).coerceAtLeast(8f)
        _fontSize.value = newSize
        runCatching { AppPreferences.setTerminalFontSize(terminalService, newSize) }
        com.darkssh.client.util.DebugLogger.UI
            .volumeZoom("DOWN", newSize)
    }

    /**
     * Paste text into the terminal with proper bracketed paste mode support.
     * Uses TerminalEmulator.paste() which handles:
     * - Newline conversion (\n -> \r)
     * - Bracketed paste wrapping (\e[200~...\e[201~) when DECSET 2004 is active
     */
    fun pasteText(text: String) {
        terminalEmulator?.paste(text)
    }

    private val bridgeJob = SupervisorJob()
    private val bridgeScope = CoroutineScope(bridgeJob + Dispatchers.Main)

    private sealed class TransportOperation {
        data class WriteData(
            val data: ByteArray,
        ) : TransportOperation()

        data class SetDimensions(
            val cols: Int,
            val rows: Int,
            val width: Int,
            val height: Int,
        ) : TransportOperation()

        data object Flush : TransportOperation()
    }

    private val transportOperations = Channel<TransportOperation>(Channel.UNLIMITED)

    @Volatile
    var transport: AbsTransport? = null
        private set

    private val _darkTerminalSession = MutableStateFlow<DarkTerminalSession?>(null)

    /**
     * The terminal session as a flow, so the UI mounts the terminal view as soon as the session
     * exists, while the transport is still connecting. The view then measures itself and reports
     * its size before the PTY is requested (bug-029). A plain field gave Compose no signal.
     */
    val darkTerminalSessionFlow: StateFlow<DarkTerminalSession?> = _darkTerminalSession.asStateFlow()

    val darkTerminalSession: DarkTerminalSession?
        get() = _darkTerminalSession.value

    val terminalEmulator: TerminalEmulator?
        get() = darkTerminalSession?.emulator

    private val initialViewportSize = lastViewportSize?.takeIf { it.fontSize == _fontSize.value }

    @Volatile
    var columns: Int = initialViewportSize?.columns ?: 80
        private set

    @Volatile
    var rows: Int = initialViewportSize?.rows ?: 24
        private set

    /**
     * Completed once the terminal view has reported its real size. Until then [columns] and
     * [rows] hold an estimate: the last size another view reported at this font size, or
     * 80x24 when there is none. Requesting the PTY with those made the remote
     * shell lay out its first prompt for the wrong width: with a large font only ~58 columns
     * fit, and zsh's PROMPT_SP marker ('%' padded to 80 columns) wrapped and stayed on screen
     * until the next resize (bug-029). Never reset: a reconnect reuses the known size.
     */
    private val terminalSizeKnown = CompletableDeferred<Unit>()

    /**
     * Waits until the terminal view has reported its real size, at most [timeoutMs]. Returns
     * false on timeout, in which case [columns] and [rows] are still the estimate. Transports
     * call this right before requesting the PTY.
     */
    suspend fun awaitTerminalSize(timeoutMs: Long = INITIAL_SIZE_WAIT_MS): Boolean {
        if (terminalSizeKnown.isCompleted) return true
        val known = withTimeoutOrNull(timeoutMs) { terminalSizeKnown.await() } != null
        if (!known) {
            Timber.w("TerminalBridge: terminal size not reported within ${timeoutMs}ms for ${host.nickname}; using ${columns}x$rows")
        }
        return known
    }

    /** Blocking form of [awaitTerminalSize] for transports that connect on a plain thread. */
    fun awaitTerminalSizeBlocking(timeoutMs: Long = INITIAL_SIZE_WAIT_MS): Boolean =
        if (terminalSizeKnown.isCompleted) true else runBlocking { awaitTerminalSize(timeoutMs) }

    private val _sessionState = MutableStateFlow<SessionState>(SessionState.Connecting)
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private val _isDisconnected = MutableStateFlow(false)
    val isDisconnected: StateFlow<Boolean> = _isDisconnected

    private val _disconnectReason = MutableStateFlow<DisconnectReason?>(null)
    val disconnectReason: StateFlow<DisconnectReason?> = _disconnectReason

    private val _disconnectMessage = MutableStateFlow<String?>(null)
    val disconnectMessage: StateFlow<String?> = _disconnectMessage

    private val _osType = MutableStateFlow(OsType.UNKNOWN)
    val osType: StateFlow<OsType> = _osType

    /**
     * Set to true the moment close() is called permanently (tab closed / service destroyed).
     * Never set during reconnects so the bridge and its DarkTerminalSession stay alive.
     */
    @Volatile
    private var _isClosed = false
    val isClosed: Boolean get() = _isClosed

    /**
     * Monotonic transport attempt counter. [activeAttemptGen] equals the current attempt's ID
     * while active and is atomically cleared to 0 on disconnect/teardown, preventing both
     * duplicate disconnect dispatches and stale callbacks from aborted transport attempts.
     */
    private val transportGen = AtomicInteger(1)
    private val activeAttemptGen = AtomicInteger(1)

    @Volatile
    private var hasConnectedOnce = false

    @Volatile
    private var lastDisconnectedAtMs = 0L

    @Volatile
    private var activeAttemptNetworkId: String? = null

    @Volatile
    private var failedOnNetworkId: String? = null

    @Volatile
    private var autoReconnectAttempt = 0

    /**
     * True while the current attempt was started by the bridge itself (an automatic reconnect),
     * not by the user. Such an attempt never shows a prompt: nobody may be looking, and a prompt
     * left unanswered would only time out. It stops instead, see [attemptNeededUser].
     */
    @Volatile
    private var attemptIsAutomatic = false

    /** Set when the current automatic attempt needed a prompt; its failure becomes NEEDS_USER. */
    @Volatile
    private var attemptNeededUser = false

    internal var reconnectDelayOverrideMs: Long? = null

    /** Test hook for [WAITING_FOR_NETWORK_LOCK_LIMIT_MS]. */
    internal var waitingForNetworkLockLimitOverrideMs: Long? = null

    /** Releases the connection locks once WaitingForNetwork has lasted too long. */
    private var waitingLockLimitJob: Job? = null

    /** Set when the current WaitingForNetwork stretch has passed its lock limit. */
    @Volatile
    private var waitingLocksExpired = false

    /** Called by Terminal composable to receive screen update notifications. */
    var onScreenUpdate: (() -> Unit)? = null

    private val _promptRequest = MutableStateFlow<PromptRequest?>(null)
    val promptRequest: StateFlow<PromptRequest?> = _promptRequest

    /** A size a terminal view reported, with the font size it was measured at. */
    internal data class ViewportSize(val columns: Int, val rows: Int, val fontSize: Float)

    data class NetworkState(
        val ipAddresses: Set<String>,
        val networkId: String,
    )

    private var lastKnownNetworkState: NetworkState? = null

    @Volatile
    private var inGracePeriod = false

    private var networkGracePeriodJob: Job? = null
    private var connectJob: Job? = null
    private var transportProcessorJob: Job? = null
    private var autoReconnectJob: Job? = null

    private val _inGracePeriodFlow = MutableStateFlow(false)
    val inGracePeriodFlow: StateFlow<Boolean> = _inGracePeriodFlow

    private val _networkStatusMessage = MutableStateFlow<String?>(null)
    val networkStatusMessage: StateFlow<String?> = _networkStatusMessage

    private var relay: Relay? = null
    private var pendingPrompt: CompletableDeferred<PromptResponse>? = null

    /**
     * Runs [block] on the main thread. Every event that changes this bridge's state (transport
     * failures, a finished connect, network changes, a reconnect request) goes through here, so
     * they are handled one at a time and in the order they were reported, whichever thread
     * reported them. Called on the main thread it runs at once.
     */
    private fun onBridgeThread(block: () -> Unit) {
        if (_isClosed) return
        bridgeScope.launch(Dispatchers.Main.immediate) {
            if (!_isClosed) block()
        }
    }

    private fun transitionTo(newState: SessionState) {
        // Every state change ends the current WaitingForNetwork stretch, if any;
        // enterWaitingForNetwork starts a fresh limit after this call.
        waitingLockLimitJob?.cancel()
        waitingLockLimitJob = null
        waitingLocksExpired = false
        _sessionState.value = newState
        when (newState) {
            is SessionState.Connected -> {
                _isConnected.value = true
                _isDisconnected.value = false
                _disconnectMessage.value = null
                _disconnectReason.value = null
            }

            is SessionState.Disconnected -> {
                _disconnectMessage.value = newState.message
                _disconnectReason.value = newState.reason
                _isConnected.value = false
                _isDisconnected.value = true
            }

            is SessionState.Connecting,
            is SessionState.WaitingForNetwork,
            is SessionState.Reconnecting,
            -> {
                _isConnected.value = false
                _isDisconnected.value = false
                _disconnectMessage.value = null
                _disconnectReason.value = null
            }
        }
    }

    /** True while this bridge is actively using or waiting to restore a network connection. */
    fun needsActiveLocks(): Boolean =
        !_isClosed &&
            when (_sessionState.value) {
                is SessionState.Connecting,
                is SessionState.Connected,
                is SessionState.Reconnecting,
                -> true

                // Waiting is cheap to keep but costly to keep awake: hold the locks only for
                // the first WAITING_FOR_NETWORK_LOCK_LIMIT_MS, then let the phone sleep.
                is SessionState.WaitingForNetwork -> !waitingLocksExpired

                is SessionState.Disconnected -> false
            }

    fun createTerminalEmulator() {
        if (darkTerminalSession != null) return
        try {
            Timber.d("Creating DarkTerminalSession")

            val session = DarkTerminalSession(5000, this)
            session.setKeyboardListener { data ->
                try {
                    write(data)
                } catch (e: Exception) {
                    Timber.e(e, "Failed to handle keyboard input")
                }
            }
            _darkTerminalSession.value = session

            Timber.d("DarkTerminalSession created successfully (emulator will be created by TerminalView)")
        } catch (e: Exception) {
            Timber.e(e, "Failed to create DarkTerminalSession")
            throw e
        }
    }

    init {
        // Load previously detected OS from Tab immediately (before UI renders)
        tabId?.let { id ->
            bridgeScope.launch(Dispatchers.IO) {
                val tab = tabRepository.getTabById(id)
                tab?.let {
                    if (it.osType != OsType.UNKNOWN) {
                        _osType.value = it.osType
                        Timber.d("Loaded cached OS type: ${it.osType.displayName}")
                    }
                }
            }
        }
    }

    /**
     * Creates the terminal session and starts the first connection. Called on the main thread
     * (as [TerminalService.openConnection] does) it runs at once, so [darkTerminalSessionFlow]
     * already holds the session when the screen first draws this bridge.
     */
    fun startConnection() {
        onBridgeThread { createSessionAndConnect("Failed to create DarkTerminalSession") }
    }

    private fun createSessionAndConnect(failureLog: String) {
        try {
            createTerminalEmulator()
            launchTransportAttempt(isReconnect = false, attempt = 0, targetNetworkId = currentNetworkId())
        } catch (e: Exception) {
            Timber.e(e, failureLog)
            disconnectCurrentAttempt("Failed to initialize terminal", DisconnectReason.UNKNOWN)
        }
    }

    /**
     * Reconnects this bridge in-place, preserving [darkTerminalSession] (terminal buffer,
     * scrollback, and [fontSize]). Safe to call from Disconnected, WaitingForNetwork, or Reconnecting.
     */
    fun reconnect() {
        onBridgeThread { handleReconnect() }
    }

    private fun handleReconnect() {
        Timber.i("TerminalBridge: Manual reconnect requested for ${host.nickname} (tabId=$tabId)")
        autoReconnectJob?.cancel()
        autoReconnectJob = null
        autoReconnectAttempt = 0
        failedOnNetworkId = null
        runCatching { terminalService.onBridgeReconnecting(this) }

        // Already on the bridge thread (reconnect() goes through onBridgeThread).
        createSessionAndConnect("Failed to initialize terminal on reconnect")
    }

    private fun launchTransportAttempt(
        isReconnect: Boolean,
        attempt: Int,
        targetNetworkId: String?,
    ) {
        if (_isClosed) return
        teardownCurrentTransport()
        val gen = transportGen.incrementAndGet()
        attemptIsAutomatic = isReconnect
        attemptNeededUser = false
        activeAttemptGen.set(gen)
        activeAttemptNetworkId = targetNetworkId ?: currentNetworkId()

        transitionTo(
            if (isReconnect) {
                SessionState.Reconnecting(attempt, MAX_AUTO_RECONNECT_ATTEMPTS)
            } else {
                SessionState.Connecting
            },
        )
        runCatching { terminalService.onBridgeReconnecting(this) }

        connectJob =
            bridgeScope.launch(Dispatchers.IO) {
                try {
                    val ssh = transportFactory(host, this@TerminalBridge, terminalService, knownHostRepository)
                    if (_isClosed || activeAttemptGen.get() != gen) {
                        ssh.close()
                        return@launch
                    }
                    transport = ssh
                    ssh.connect()
                } catch (e: CancellationException) {
                    Timber.d("Connection attempt $gen cancelled for ${host.hostname}")
                } catch (e: Exception) {
                    Timber.e(e, "Failed to connect to ${host.hostname} (attempt gen=$gen)")
                    // Usually the transport has already reported this failure; then this report
                    // finds the attempt finished and is dropped.
                    postDisconnect(
                        gen,
                        e.message ?: "Connection failed",
                        ConnectFailureException.reasonOf(e) ?: DisconnectReason.UNKNOWN,
                        preferredNetworkId = null,
                    )
                }
            }
    }

    /**
     * Closes a transport off the main thread without waiting for it. Trilead's close takes the
     * channel send lock, which a write stuck on a dead socket can hold for a long time, so a
     * synchronous close on the main thread could freeze the app. A replaced transport's late
     * reports are dropped by [dispatchDisconnect]'s source check, so nothing waits on this.
     */
    private fun closeTransportInBackground(oldTransport: AbsTransport?) {
        if (oldTransport == null) return
        transportCloseScope.launch {
            runCatching { oldTransport.close() }
                .onFailure { Timber.d(it, "Closing the previous transport ended with an error") }
        }
    }

    private fun teardownCurrentTransport() {
        activeAttemptGen.set(0)
        networkGracePeriodJob?.cancel()
        networkGracePeriodJob = null
        inGracePeriod = false
        _inGracePeriodFlow.value = false
        _networkStatusMessage.value = null

        connectJob?.cancel()
        connectJob = null

        transportProcessorJob?.cancel()
        transportProcessorJob = null

        relay?.stop()
        relay = null

        // Discard unsent keystrokes queued against the dead socket
        while (transportOperations.tryReceive().isSuccess) {
            // drain
        }

        val oldTransport = transport
        transport = null
        closeTransportInBackground(oldTransport)

        cancelPendingPrompt()
    }

    /**
     * Called by the transport, on its own thread, once the shell is open. The attempt is
     * remembered now and handled on the main thread, where it is ignored if that attempt
     * has meanwhile failed or been replaced.
     */
    fun onConnected() {
        if (_isClosed) return
        val gen = activeAttemptGen.get()
        if (gen == 0) {
            Timber.d("onConnected() ignored – no active attempt (${host.nickname})")
            return
        }
        onBridgeThread {
            if (activeAttemptGen.get() != gen) {
                Timber.d("onConnected() ignored – attempt $gen is no longer current (${host.nickname})")
            } else {
                handleConnected()
            }
        }
    }

    private fun handleConnected() {
        android.util.Log.d("TerminalBridge", "🟢 onConnected() called, transport=${transport?.javaClass?.simpleName}")
        // A reconnect keeps the old screen; clean up after the lost shell before the relay
        // delivers the new shell's first output (bug-031).
        if (hasConnectedOnce) darkTerminalSession?.prepareForNewShell()
        hasConnectedOnce = true
        autoReconnectAttempt = 0
        failedOnNetworkId = null
        captureNetworkState(runCatching { terminalService.connectivityMonitor.getCurrentNetworkInfo() }.getOrNull())
        activeAttemptNetworkId = lastKnownNetworkState?.networkId
        transitionTo(SessionState.Connected)
        runCatching { terminalService.onBridgeConnected(this) }

        try {
            val t = transport
            if (t != null) {
                android.util.Log.d("TerminalBridge", "🟢 Creating relay...")
                relay?.stop()
                relay = Relay(t, this)
                relay?.start()
                android.util.Log.d("TerminalBridge", "🟢 Relay started")
                startTransportProcessor()

                // Detect OS in background only when not already known.
                if ((t is SSH || t is CbsshTerminalTransport) && _osType.value == OsType.UNKNOWN) {
                    bridgeScope.launch(Dispatchers.IO) {
                        val detectedOs =
                            when (t) {
                                is SSH -> t.getConnection()?.let { OsDetector.detectOs(it) }
                                is CbsshTerminalTransport -> t.getConnection()?.let { OsDetector.detectOs(it) }
                                else -> null
                            } ?: return@launch

                        if (_isClosed) return@launch

                        if (detectedOs != OsType.UNKNOWN) {
                            _osType.value = detectedOs
                            Timber.d("Detected OS: ${detectedOs.displayName}")

                            tabId?.let { id ->
                                try {
                                    val tab = tabRepository.getTabById(id)
                                    tab?.let {
                                        if (it.osType != detectedOs) {
                                            tabRepository.updateTab(it.copy(osType = detectedOs))
                                            Timber.d("Saved OS type to DB: ${detectedOs.displayName}")
                                        }
                                    }
                                } catch (e: Exception) {
                                    Timber.e(e, "Failed to save OS type to database")
                                }
                            }
                        }
                    }
                } else if (_osType.value != OsType.UNKNOWN) {
                    Timber.d("OS already known (${_osType.value.displayName}), skipping detection")
                }
            } else {
                android.util.Log.e("TerminalBridge", "❌ Transport is null!")
            }
        } catch (e: Exception) {
            android.util.Log.e("TerminalBridge", "❌ Error: ${e.message}", e)
        }
    }

    private fun startTransportProcessor() {
        transportProcessorJob?.cancel()
        // Failures are reported for the attempt this processor was started for, so a write that
        // fails late on an old connection can never end a newer one.
        val gen = activeAttemptGen.get()
        transportProcessorJob =
            bridgeScope.launch(Dispatchers.IO) {
                for (operation in transportOperations) {
                    try {
                        when (operation) {
                            is TransportOperation.WriteData -> {
                                val bytes = operation.data
                                val t = transport ?: continue
                                t.write(bytes)
                                t.flush()
                            }

                            is TransportOperation.SetDimensions -> {
                                transport?.setDimensions(operation.cols, operation.rows, operation.width, operation.height)
                            }

                            is TransportOperation.Flush -> {
                                transport?.flush()
                            }
                        }
                    } catch (e: TimeoutCancellationException) {
                        Timber.e(e, "TerminalBridge: Transport op timed out for ${host.nickname}")
                        if (!_isClosed && !_isDisconnected.value) {
                            val reason = if (inGracePeriod) DisconnectReason.NETWORK_LOST else DisconnectReason.IO_ERROR
                            postDisconnect(gen, "Connection timed out (write stalled)", reason, preferredNetworkId = null)
                        }
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IOException) {
                        Timber.e(e, "TerminalBridge: Transport IO error for ${host.nickname}: ${e.message}")
                        if (!_isClosed && !_isDisconnected.value) {
                            val reason = if (inGracePeriod) DisconnectReason.NETWORK_LOST else DisconnectReason.IO_ERROR
                            postDisconnect(gen, e.message ?: "Connection lost", reason, preferredNetworkId = null)
                        }
                        break
                    } catch (e: Exception) {
                        Timber.e(e, "TerminalBridge: Transport op error for ${host.nickname}: ${e.message}")
                    }
                }
            }
    }

    internal fun attachTransportForTest(
        t: AbsTransport,
        connected: Boolean = true,
        startProcessor: Boolean = false,
        markHasConnectedOnce: Boolean = false,
    ) {
        transport = t
        val gen = transportGen.incrementAndGet()
        activeAttemptGen.set(gen)
        if (connected) {
            if (markHasConnectedOnce) hasConnectedOnce = true
            transitionTo(SessionState.Connected)
        }
        if (startProcessor) {
            startTransportProcessor()
        }
    }

    fun onRelayData(data: ByteArray) {
        try {
            darkTerminalSession?.append(data)
        } catch (e: Exception) {
            Timber.e(e, "💥 Failed to process ${data.size} bytes")
        }
    }

    fun captureNetworkState(networkInfo: ConnectivityMonitor.NetworkInfo?) {
        if (networkInfo != null) {
            lastKnownNetworkState =
                NetworkState(
                    ipAddresses = networkInfo.ipAddresses,
                    networkId = networkInfo.networkId,
                )
            Timber.d("TerminalBridge: Captured network state for ${host.nickname}: netId=${networkInfo.networkId}, IPs=${networkInfo.ipAddresses}")
        }
    }

    private fun currentNetworkId(): String? =
        runCatching { terminalService.connectivityMonitor.getCurrentNetworkInfo()?.networkId }.getOrNull()

    private fun isNetworkCurrentlyAvailable(): Boolean {
        val flow = runCatching { terminalService.isNetworkAvailable }.getOrNull()
        if (flow != null) return flow.value
        val netInfo = runCatching { terminalService.connectivityMonitor.getCurrentNetworkInfo() }.getOrNull()
        return netInfo?.isConnected ?: true
    }

    /** Called by the service on the connectivity thread; handled on the main thread. */
    fun onNetworkLost(
        network: Network,
        lostIpAddresses: Set<String>,
    ) {
        onBridgeThread { handleNetworkLost(network, lostIpAddresses) }
    }

    private fun handleNetworkLost(
        network: Network,
        lostIpAddresses: Set<String>,
    ) {
        val currentState = _sessionState.value

        when (currentState) {
            is SessionState.Disconnected -> {
                // Android's netd SOCK_DESTROY kills wlan0 sockets ~66ms BEFORE onLost() fires.
                // Promote a freshly correlated EOF/IO_ERROR disconnect into WaitingForNetwork
                // so the session recovers automatically once connectivity returns.
                if (hasConnectedOnce && !currentState.reason.isFinal) {
                    val deltaMs = System.currentTimeMillis() - lastDisconnectedAtMs
                    // Only the disconnect that this network loss just caused counts. An older
                    // IO_ERROR/NETWORK_LOST disconnect (minutes or hours ago, e.g. on a host
                    // without stayConnected that the user left Disconnected) must not come back
                    // to life on the next unrelated Wi-Fi drop. Retries exhausted on one network
                    // are still retried by onNetworkRestored when another network arrives.
                    val correlated = isCorrelatedNetworkLoss(deltaMs)
                    if (correlated) {
                        Timber.i(
                            "TerminalBridge: Correlated disconnect (reason=${currentState.reason}, delta=${deltaMs}ms) with network loss $network — waiting for network (${host.nickname})",
                        )
                        enterWaitingForNetwork()
                    }
                }
                return
            }

            is SessionState.Reconnecting -> {
                val networkUp = isNetworkCurrentlyAvailable()
                if (!networkUp || activeAttemptNetworkId == network.toString()) {
                    Timber.i("TerminalBridge: Lost network $network during reconnect for ${host.nickname} — waiting for network")
                    teardownCurrentTransport()
                    enterWaitingForNetwork()
                }
                return
            }

            is SessionState.WaitingForNetwork -> return

            is SessionState.Connecting -> {
                if (lastKnownNetworkState == null) {
                    if (hasConnectedOnce && !isNetworkCurrentlyAvailable()) {
                        teardownCurrentTransport()
                        enterWaitingForNetwork()
                    }
                    return
                }
                // Fall through to grace-period logic if network state was captured (preserves existing behavior)
            }

            is SessionState.Connected -> {
                // Fall through to grace-period logic below
            }
        }

        val state = lastKnownNetworkState ?: return
        val isAffected =
            if (state.ipAddresses.isNotEmpty() && lostIpAddresses.isNotEmpty()) {
                state.ipAddresses.intersect(lostIpAddresses).isNotEmpty()
            } else {
                state.networkId == network.toString()
            }

        if (!isAffected) {
            Timber.d("TerminalBridge: Network $network lost but bridge for ${host.nickname} not affected")
            return
        }

        // Handle race where onAvailable(newNet) arrived before onLost(oldNet) with the same IP
        val activeInfo = runCatching { terminalService.connectivityMonitor.getCurrentNetworkInfo() }.getOrNull()
        if (activeInfo != null &&
            activeInfo.isConnected &&
            activeInfo.networkId != state.networkId &&
            state.ipAddresses.isNotEmpty() &&
            state.ipAddresses.intersect(activeInfo.ipAddresses).isNotEmpty()
        ) {
            Timber.i(
                "TerminalBridge: Network $network lost but active network ${activeInfo.networkId} shares IP for ${host.nickname} — continuing seamlessly",
            )
            lastKnownNetworkState =
                NetworkState(
                    ipAddresses = activeInfo.ipAddresses,
                    networkId = activeInfo.networkId,
                )
            return
        }

        networkGracePeriodJob?.cancel()
        inGracePeriod = true
        _inGracePeriodFlow.value = true
        _networkStatusMessage.value = "Network connection interrupted. Reconnecting..."
        Timber.w("TerminalBridge: Bridge for ${host.nickname} entered network grace period (30s)")

        networkGracePeriodJob =
            bridgeScope.launch {
                delay(30_000L) // 30 seconds grace period
                inGracePeriod = false
                _inGracePeriodFlow.value = false
                _networkStatusMessage.value = null
                lastKnownNetworkState = null
                Timber.e("TerminalBridge: Network grace period expired for ${host.nickname}")
                disconnectCurrentAttempt("Network lost (grace period expired)", DisconnectReason.NETWORK_LOST)
            }
    }

    /** Called by the service on the connectivity thread; handled on the main thread. */
    fun onNetworkRestored(newNetworkInfo: ConnectivityMonitor.NetworkInfo) {
        onBridgeThread { handleNetworkRestored(newNetworkInfo) }
    }

    private fun handleNetworkRestored(newNetworkInfo: ConnectivityMonitor.NetworkInfo) {
        if (newNetworkInfo.ipAddresses.isEmpty()) {
            Timber.d("TerminalBridge: Network restored for ${host.nickname} without IPs yet — waiting for link properties")
            return
        }

        val newNetId = newNetworkInfo.networkId

        // 1. Active connection in grace period: check IP match + active liveness probe
        if (inGracePeriod) {
            networkGracePeriodJob?.cancel()
            networkGracePeriodJob = null
            inGracePeriod = false
            _inGracePeriodFlow.value = false

            val oldState = lastKnownNetworkState
            if (oldState == null || oldState.ipAddresses.isEmpty()) {
                lastKnownNetworkState =
                    NetworkState(
                        ipAddresses = newNetworkInfo.ipAddresses,
                        networkId = newNetId,
                    )
                _networkStatusMessage.value = null
                return
            }

            val ipMatches = oldState.ipAddresses.intersect(newNetworkInfo.ipAddresses).isNotEmpty()
            if (ipMatches) {
                Timber.i("TerminalBridge: Network restored with same IP for ${host.nickname} - verifying socket")
                _networkStatusMessage.value = null
                lastKnownNetworkState =
                    NetworkState(
                        ipAddresses = newNetworkInfo.ipAddresses,
                        networkId = newNetId,
                    )
                val t = transport
                val probedGen = activeAttemptGen.get()
                if (t != null && probedGen != 0 && _isConnected.value && !_isClosed && !_isDisconnected.value) {
                    bridgeScope.launch(Dispatchers.IO) {
                        val alive =
                            try {
                                t.probeConnection(timeoutMs = 8_000L)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Timber.w(e, "TerminalBridge: Post-restore probe failed for ${host.nickname}")
                                false
                            }
                        if (!alive && !_isClosed) {
                            Timber.w("TerminalBridge: Socket dead after network restore for ${host.nickname} — reconnecting")
                            postDisconnect(
                                probedGen,
                                "Connection lost after network interruption",
                                DisconnectReason.NETWORK_LOST,
                                preferredNetworkId = null,
                            )
                        }
                    }
                }
            } else {
                Timber.w(
                    "TerminalBridge: Network restored with changed IP for ${host.nickname} (${oldState.ipAddresses} -> ${newNetworkInfo.ipAddresses})",
                )
                lastKnownNetworkState = null
                _networkStatusMessage.value = null
                disconnectCurrentAttempt("Network changed (IP changed)", DisconnectReason.NETWORK_LOST, preferredNetworkId = newNetId)
            }
            return
        }

        // 2. Auto-reconnect state transitions when a network comes up
        when (_sessionState.value) {
            is SessionState.WaitingForNetwork -> {
                Timber.i("TerminalBridge: Network restored ($newNetId) while waiting — auto-reconnecting ${host.nickname}")
                failedOnNetworkId = null
                scheduleAutoReconnect(attempt = 1, targetNetworkId = newNetId)
            }

            is SessionState.Reconnecting -> {
                // If an attempt is currently hanging on an old network (e.g. 4G for a LAN host)
                // and a different network (e.g. Wi-Fi) just arrived, abort and retry immediately!
                if (activeAttemptNetworkId != newNetId) {
                    Timber.i(
                        "TerminalBridge: New network $newNetId arrived while reconnecting on $activeAttemptNetworkId — restarting immediately (${host.nickname})",
                    )
                    teardownCurrentTransport()
                    failedOnNetworkId = null
                    scheduleAutoReconnect(attempt = 1, targetNetworkId = newNetId)
                }
            }

            is SessionState.Connecting -> {
                if (hasConnectedOnce && activeAttemptNetworkId != null && activeAttemptNetworkId != newNetId) {
                    Timber.i(
                        "TerminalBridge: New network $newNetId arrived while connect stalled on $activeAttemptNetworkId — restarting (${host.nickname})",
                    )
                    teardownCurrentTransport()
                    failedOnNetworkId = null
                    scheduleAutoReconnect(attempt = 1, targetNetworkId = newNetId)
                }
            }

            is SessionState.Disconnected -> {
                // If retries were previously exhausted on another network (e.g. 4G couldn't reach LAN IP),
                // automatically try again once a different network (e.g. Wi-Fi) arrives.
                if (hasConnectedOnce && failedOnNetworkId != null && failedOnNetworkId != newNetId) {
                    Timber.i(
                        "TerminalBridge: New network $newNetId arrived after retries failed on $failedOnNetworkId — auto-reconnecting ${host.nickname}",
                    )
                    failedOnNetworkId = null
                    scheduleAutoReconnect(attempt = 1, targetNetworkId = newNetId)
                }
            }

            is SessionState.Connected -> Unit
        }
    }

    /** Reports that the current connection attempt ended. Safe to call from any thread. */
    fun dispatchDisconnect(
        message: String? = null,
        reason: DisconnectReason = DisconnectReason.UNKNOWN,
    ) {
        postDisconnect(activeAttemptGen.get(), message, reason, preferredNetworkId = null)
    }

    /**
     * Reports that [source]'s connection ended. Transports and the relay use this form: a
     * report from a transport the bridge has already replaced is dropped, so a late error from
     * an old socket can never end a newer connection. Safe to call from any thread.
     */
    fun dispatchDisconnect(
        message: String?,
        reason: DisconnectReason,
        source: AbsTransport,
    ) {
        if (_isClosed) return
        // Read the attempt before checking the transport. Teardown clears the attempt before it
        // drops the transport, and a new attempt starts only after that, so a stale source can
        // never pair with a newer attempt here.
        val gen = activeAttemptGen.get()
        if (gen == 0 || transport !== source) {
            Timber.d("dispatchDisconnect() ignored – report from a replaced transport (${host.nickname}): $message")
            return
        }
        postDisconnect(gen, message, reason, preferredNetworkId = null)
    }

    private fun postDisconnect(
        gen: Int,
        message: String?,
        reason: DisconnectReason,
        preferredNetworkId: String?,
    ) {
        if (_isClosed) {
            Timber.d("dispatchDisconnect() ignored – bridge already closed (${host.nickname})")
            return
        }
        if (gen == 0) {
            Timber.d("dispatchDisconnect() ignored – no active attempt (${host.nickname}, state=${_sessionState.value})")
            return
        }
        onBridgeThread { handleDisconnect(gen, message, reason, preferredNetworkId) }
    }

    /** Ends the current attempt from code that already runs on the main thread. */
    private fun disconnectCurrentAttempt(
        message: String?,
        reason: DisconnectReason,
        preferredNetworkId: String? = null,
    ) {
        val gen = activeAttemptGen.get()
        if (gen == 0) {
            Timber.d("disconnect ignored – no active attempt (${host.nickname}, state=${_sessionState.value})")
            return
        }
        handleDisconnect(gen, message, reason, preferredNetworkId)
    }

    private fun handleDisconnect(
        gen: Int,
        message: String?,
        reason: DisconnectReason,
        preferredNetworkId: String?,
    ) {
        if (_isClosed) return

        val wasInGracePeriod = inGracePeriod
        val previousState = _sessionState.value

        // Claim the attempt the report is about. Concurrent reports of one failure (Relay EOF +
        // cbssh disconnectedFlow) act once, and a report about an attempt that has already
        // ended or been replaced is dropped.
        if (!activeAttemptGen.compareAndSet(gen, 0)) {
            Timber.d("dispatchDisconnect() ignored – attempt $gen already ended (${host.nickname}, state=$previousState)")
            return
        }

        var effectiveReason =
            if (wasInGracePeriod && reason == DisconnectReason.UNKNOWN) {
                DisconnectReason.NETWORK_LOST
            } else {
                reason
            }
        var effectiveMessage = message
        if (attemptNeededUser && effectiveReason != DisconnectReason.USER_REQUESTED) {
            Timber.i("TerminalBridge: Automatic reconnect for ${host.nickname} needs the user ($message) — stopping")
            effectiveReason = DisconnectReason.NEEDS_USER
            effectiveMessage = NEEDS_USER_MESSAGE
        }

        val attemptNetId = activeAttemptNetworkId
        lastKnownNetworkState = null
        teardownCurrentTransport()
        lastDisconnectedAtMs = System.currentTimeMillis()

        // Final or never-connected failures go straight to Disconnected
        if (effectiveReason.isFinal || !hasConnectedOnce) {
            failedOnNetworkId = null
            transitionTo(SessionState.Disconnected(effectiveMessage, effectiveReason))
            Timber.w("Disconnected from ${host.nickname}: $effectiveMessage (reason: $effectiveReason)")
            terminalService.onBridgeDisconnected(this, effectiveReason)
            return
        }

        val networkUp = isNetworkCurrentlyAvailable()

        // Previously in Reconnecting: retry transient failures up to MAX_AUTO_RECONNECT_ATTEMPTS
        if (previousState is SessionState.Reconnecting) {
            if (!networkUp) {
                enterWaitingForNetwork()
            } else if (autoReconnectAttempt < MAX_AUTO_RECONNECT_ATTEMPTS) {
                scheduleAutoReconnect(attempt = autoReconnectAttempt + 1, targetNetworkId = preferredNetworkId)
            } else {
                Timber.w(
                    "TerminalBridge: Auto-reconnect exhausted $MAX_AUTO_RECONNECT_ATTEMPTS attempts on net=$attemptNetId for ${host.nickname}; will retry if another network arrives",
                )
                failedOnNetworkId = attemptNetId
                autoReconnectAttempt = 0
                transitionTo(SessionState.Disconnected(effectiveMessage, effectiveReason))
                terminalService.onBridgeDisconnected(this, effectiveReason)
            }
            return
        }

        // Active session dropped — decide whether to auto-reconnect or wait for network
        when (effectiveReason) {
            DisconnectReason.NETWORK_LOST -> {
                if (networkUp) {
                    scheduleAutoReconnect(attempt = 1, targetNetworkId = preferredNetworkId)
                } else {
                    enterWaitingForNetwork()
                }
            }

            DisconnectReason.IO_ERROR -> {
                if (!networkUp) {
                    enterWaitingForNetwork()
                } else if (host.stayConnected) {
                    scheduleAutoReconnect(attempt = 1, targetNetworkId = preferredNetworkId)
                } else {
                    // May still be promoted to WaitingForNetwork if onNetworkLost arrives within 5s (SOCK_DESTROY race)
                    transitionTo(SessionState.Disconnected(effectiveMessage, effectiveReason))
                    Timber.w("Disconnected from ${host.nickname}: $effectiveMessage (reason: $effectiveReason)")
                    terminalService.onBridgeDisconnected(this, effectiveReason)
                }
            }

            DisconnectReason.REMOTE_EOF -> {
                if (!networkUp) {
                    enterWaitingForNetwork()
                } else {
                    // Could be intentional shell `exit` OR SOCK_DESTROY 66ms before onNetworkLost.
                    // Stay Disconnected unless onNetworkLost correlates it within NETWORK_LOSS_CORRELATION_MS.
                    transitionTo(SessionState.Disconnected(effectiveMessage, effectiveReason))
                    Timber.w("Disconnected from ${host.nickname}: $effectiveMessage (reason: $effectiveReason)")
                    terminalService.onBridgeDisconnected(this, effectiveReason)
                }
            }

            else -> {
                transitionTo(SessionState.Disconnected(effectiveMessage, effectiveReason))
                Timber.w("Disconnected from ${host.nickname}: $effectiveMessage (reason: $effectiveReason)")
                terminalService.onBridgeDisconnected(this, effectiveReason)
            }
        }
    }

    private fun enterWaitingForNetwork() {
        if (_isClosed) return
        autoReconnectJob?.cancel()
        autoReconnectJob = null
        autoReconnectAttempt = 0
        activeAttemptNetworkId = null
        failedOnNetworkId = null
        transitionTo(SessionState.WaitingForNetwork())
        runCatching { terminalService.onBridgeReconnecting(this) }

        val limitMs = waitingForNetworkLockLimitOverrideMs ?: WAITING_FOR_NETWORK_LOCK_LIMIT_MS
        waitingLockLimitJob =
            bridgeScope.launch(Dispatchers.Main) {
                delay(limitMs)
                if (_isClosed || _sessionState.value !is SessionState.WaitingForNetwork) return@launch
                waitingLocksExpired = true
                Timber.i(
                    "TerminalBridge: Still waiting for network after ${limitMs}ms for ${host.nickname} — releasing connection locks",
                )
                runCatching { terminalService.onBridgeLocksNoLongerNeeded(this@TerminalBridge) }
            }
    }

    private fun scheduleAutoReconnect(
        attempt: Int,
        targetNetworkId: String? = null,
    ) {
        if (_isClosed) return
        autoReconnectJob?.cancel()
        autoReconnectAttempt = attempt
        val chosenNetId = targetNetworkId ?: currentNetworkId() ?: activeAttemptNetworkId
        activeAttemptNetworkId = chosenNetId
        transitionTo(SessionState.Reconnecting(attempt, MAX_AUTO_RECONNECT_ATTEMPTS))
        runCatching { terminalService.onBridgeReconnecting(this) }

        val delayMs =
            reconnectDelayOverrideMs
                ?: RECONNECT_BACKOFF_MS.getOrElse(attempt - 1) { RECONNECT_BACKOFF_MS.last() }

        autoReconnectJob =
            bridgeScope.launch(Dispatchers.Main) {
                delay(delayMs)
                if (_isClosed) return@launch
                if (!isNetworkCurrentlyAvailable()) {
                    enterWaitingForNetwork()
                    return@launch
                }
                val liveNetId = currentNetworkId() ?: chosenNetId
                Timber.i(
                    "TerminalBridge: Auto-reconnecting ${host.nickname} (attempt $attempt/$MAX_AUTO_RECONNECT_ATTEMPTS, net=$liveNetId)",
                )
                createTerminalEmulator()
                launchTransportAttempt(isReconnect = true, attempt = attempt, targetNetworkId = liveNetId)
            }
    }

    fun close(reason: DisconnectReason = DisconnectReason.USER_REQUESTED) {
        if (_isClosed) {
            Timber.d("close() ignored – bridge already closed (${host.nickname})")
            return
        }
        _isClosed = true
        activeAttemptGen.set(0)
        autoReconnectJob?.cancel()
        autoReconnectJob = null

        // Cancel network grace period
        networkGracePeriodJob?.cancel()
        networkGracePeriodJob = null
        inGracePeriod = false
        _inGracePeriodFlow.value = false
        _networkStatusMessage.value = null
        lastKnownNetworkState = null

        // Cancel all coroutines first
        waitingLockLimitJob = null
        bridgeScope.cancel()
        bridgeJob.cancel()

        // Stop relay
        relay?.stop()
        relay = null

        // Close channels and transport (Channel.close() is idempotent)
        transportOperations.close()
        closeTransportInBackground(transport)
        transport = null

        // Clean terminal session
        darkTerminalSession?.finish()
        _darkTerminalSession.value = null

        // Cancel pending prompts
        cancelPendingPrompt()

        // Update state
        transitionTo(SessionState.Disconnected(_disconnectMessage.value, reason))
    }

    private fun rememberViewportSize(cols: Int, newRows: Int) {
        if (cols > 0 && newRows > 0) lastViewportSize = ViewportSize(cols, newRows, _fontSize.value)
        terminalSizeKnown.complete(Unit)
    }

    fun setDimensions(
        cols: Int,
        newRows: Int,
        width: Int = 0,
        height: Int = 0,
    ) {
        columns = cols
        rows = newRows
        rememberViewportSize(cols, newRows)
        transportOperations.trySend(TransportOperation.SetDimensions(cols, newRows, width, height))
        darkTerminalSession?.updateSize(cols, newRows, 0, 0)
    }

    fun write(data: ByteArray) {
        transportOperations.trySend(TransportOperation.WriteData(data))
    }

    /**
     * Shows [request] and waits up to [timeoutMs] for the answer, which [read] converts. An
     * automatic reconnect never shows it and returns [unattended] at once; the attempt then
     * ends as NEEDS_USER and waits for the user to tap Reconnect. The prompt state is only
     * touched on the main thread, whichever thread the transport asks from.
     */
    private suspend fun <T> askUser(
        request: PromptRequest,
        timeoutMs: Long,
        unattended: T,
        read: (PromptResponse?) -> T,
    ): T {
        if (attemptIsAutomatic) {
            attemptNeededUser = true
            Timber.i("TerminalBridge: Automatic reconnect for ${host.nickname} needs ${request.javaClass.simpleName}; not asking")
            return unattended
        }
        return withContext(Dispatchers.Main.immediate) {
            val deferred = CompletableDeferred<PromptResponse>()
            pendingPrompt = deferred
            _promptRequest.value = request
            try {
                read(withTimeoutOrNull(timeoutMs) { deferred.await() })
            } finally {
                if (pendingPrompt === deferred) {
                    pendingPrompt = null
                    _promptRequest.value = null
                }
            }
        }
    }

    suspend fun promptForPassword(): String? =
        askUser(PromptRequest.StringPrompt("Password:", false), 60_000L, unattended = null) {
            (it as? PromptResponse.StringResponse)?.value
        }

    fun promptForPasswordBlocking(): String? =
        try {
            runBlocking(Dispatchers.Main.immediate) {
                promptForPassword()
            }
        } catch (e: CancellationException) {
            Timber.d("Password prompt cancelled")
            null
        }

    suspend fun promptForInput(
        prompt: String,
        echo: Boolean,
    ): String? =
        askUser(PromptRequest.StringPrompt(prompt, echo), 60_000L, unattended = null) {
            (it as? PromptResponse.StringResponse)?.value
        }

    fun promptForInputBlocking(
        prompt: String,
        echo: Boolean,
    ): String? =
        try {
            runBlocking(Dispatchers.Main.immediate) {
                promptForInput(prompt, echo)
            }
        } catch (e: CancellationException) {
            Timber.d("Input prompt cancelled")
            null
        }

    suspend fun promptForHostKeyVerification(
        hostname: String,
        port: Int,
        fingerprints: String,
    ): Boolean {
        Timber.d("TerminalBridge: Showing host key verification prompt for $hostname:$port")
        return askUser(PromptRequest.HostKeyPrompt(hostname, port, fingerprints), 120_000L, unattended = false) { result ->
            val accepted = (result as? PromptResponse.BooleanResponse)?.value ?: false
            Timber.d("TerminalBridge: Host key prompt result: $accepted (timeout: ${result == null})")
            accepted
        }
    }

    fun promptForHostKeyVerificationBlocking(
        hostname: String,
        port: Int,
        fingerprints: String,
    ): Boolean =
        try {
            runBlocking(Dispatchers.Main.immediate) {
                promptForHostKeyVerification(hostname, port, fingerprints)
            }
        } catch (e: CancellationException) {
            Timber.d("Host key verification prompt cancelled")
            false
        }

    fun respondToPrompt(response: PromptResponse) {
        pendingPrompt?.complete(response)
    }

    private fun cancelPendingPrompt() {
        pendingPrompt?.cancel()
        pendingPrompt = null
        _promptRequest.value = null
    }

    // TerminalSessionClient implementation

    override fun onTextChanged(session: com.darkssh.client.terminal.emulator.TerminalSession) {
        onScreenUpdate?.invoke()
    }

    override fun onTitleChanged(session: com.darkssh.client.terminal.emulator.TerminalSession) {
        Timber.d("Terminal title changed")
    }

    override fun onSessionFinished(session: com.darkssh.client.terminal.emulator.TerminalSession) {
        dispatchDisconnect("Session finished")
    }

    override fun onCopyTextToClipboard(
        session: com.darkssh.client.terminal.emulator.TerminalSession,
        text: String,
    ) {
        val preview = if (text.length > 50) text.take(50) + "..." else text
        Timber.d("[OSC52] Copied to clipboard: $preview")

        val clip = ClipData.newPlainText("terminal", text)
        clipboardManager.setPrimaryClip(clip)
    }

    override fun onPasteTextFromClipboard(session: com.darkssh.client.terminal.emulator.TerminalSession?) {
        val clip = clipboardManager.primaryClip
        if (clip == null || clip.itemCount == 0) {
            Timber.d("Paste from clipboard requested but clipboard is empty")
            return
        }
        val text = clip.getItemAt(0)?.text?.toString()
        if (text.isNullOrEmpty()) {
            Timber.d("Paste from clipboard requested but clip item has no text")
            return
        }
        val preview = if (text.length > 50) text.take(50) + "..." else text
        Timber.d("Paste from clipboard: ${text.length} chars ($preview)")
        terminalEmulator?.paste(text)
    }

    override fun onBell(session: com.darkssh.client.terminal.emulator.TerminalSession) {
        Timber.d("Bell!")
    }

    override fun onColorsChanged(session: com.darkssh.client.terminal.emulator.TerminalSession) {
        Timber.d("Colors changed")
    }

    override fun onTerminalCursorStateChange(state: Boolean) {
        // Cursor visibility changed
    }

    override fun onTerminalSizeChanged(
        columns: Int,
        rows: Int,
        cellWidthPixels: Int,
        cellHeightPixels: Int,
    ) {
        Timber.d("Terminal size changed for [${host.nickname}|${tabId ?: "no-tab"}]: ${columns}x$rows (${cellWidthPixels}x${cellHeightPixels}px)")
        this.columns = columns
        this.rows = rows
        rememberViewportSize(columns, rows)
        transportOperations.trySend(TransportOperation.SetDimensions(columns, rows, cellWidthPixels, cellHeightPixels))
    }

    override fun setTerminalShellPid(
        session: com.darkssh.client.terminal.emulator.TerminalSession,
        pid: Int,
    ) {
        // No shell PID for SSH sessions
    }

    override fun getTerminalCursorStyle(): Int? = null

    override fun logError(
        tag: String,
        message: String,
    ) = Timber.e("$tag: $message")

    override fun logWarn(
        tag: String,
        message: String,
    ) = Timber.w("$tag: $message")

    override fun logInfo(
        tag: String,
        message: String,
    ) = Timber.i("$tag: $message")

    override fun logDebug(
        tag: String,
        message: String,
    ) = Timber.d("$tag: $message")

    override fun logVerbose(
        tag: String,
        message: String,
    ) = Timber.v("$tag: $message")

    override fun logStackTraceWithMessage(
        tag: String,
        message: String,
        e: Exception,
    ) = Timber.e(e, "$tag: $message")

    override fun logStackTrace(
        tag: String,
        e: Exception,
    ) = Timber.e(e, tag)
}

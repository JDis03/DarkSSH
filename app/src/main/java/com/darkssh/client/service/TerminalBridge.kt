package com.darkssh.client.service

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.net.Network
import androidx.compose.ui.graphics.Color
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.model.OsType
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.data.repository.TabRepository
import com.darkssh.client.terminal.DarkTerminalSession
import com.darkssh.client.terminal.emulator.TerminalEmulator
import com.darkssh.client.terminal.emulator.TerminalSessionClient
import com.darkssh.client.transport.AbsTransport
import com.darkssh.client.transport.SSH
import com.darkssh.client.transport.CbsshTerminalTransport
import com.darkssh.client.transport.TerminalTransportFactory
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class TerminalBridge(
    val host: Host,
    private val terminalService: TerminalService,
    private val knownHostRepository: KnownHostRepository,
    private val tabRepository: TabRepository,
    private val clipboardManager: ClipboardManager,
    val tabId: String? = null,
    initialFontSize: Float = 14f,
) : TerminalSessionClient {
    private val _fontSize = MutableStateFlow(initialFontSize.coerceIn(8f, 36f))
    val fontSize: StateFlow<Float> = _fontSize

    private var lastFontResizeTime = 0L

    fun increaseFontSize() {
        val now = System.currentTimeMillis()
        if (now - lastFontResizeTime < 80) return
        lastFontResizeTime = now
        val newSize = (_fontSize.value + 2f).coerceAtMost(36f)
        _fontSize.value = newSize
        runCatching { com.darkssh.client.util.AppPreferences.setTerminalFontSize(terminalService, newSize) }
        com.darkssh.client.util.DebugLogger.UI
            .volumeZoom("UP", newSize)
    }

    fun decreaseFontSize() {
        val now = System.currentTimeMillis()
        if (now - lastFontResizeTime < 80) return
        lastFontResizeTime = now
        val newSize = (_fontSize.value - 2f).coerceAtLeast(8f)
        _fontSize.value = newSize
        runCatching { com.darkssh.client.util.AppPreferences.setTerminalFontSize(terminalService, newSize) }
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

    @Volatile
    var darkTerminalSession: DarkTerminalSession? = null
        private set

    val terminalEmulator: TerminalEmulator?
        get() = darkTerminalSession?.emulator

    @Volatile
    var columns: Int = 80
        private set

    @Volatile
    var rows: Int = 24
        private set

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private val _isDisconnected = MutableStateFlow(false)
    val isDisconnected: StateFlow<Boolean> = _isDisconnected

    private val _disconnectReason = MutableStateFlow<DisconnectReason?>(null)
    val disconnectReason: StateFlow<DisconnectReason?> = _disconnectReason

    private val _osType = MutableStateFlow(OsType.UNKNOWN)
    val osType: StateFlow<OsType> = _osType

    /**
     * Set to true the moment close() is called.
     * Relay, SSH and dispatchDisconnect all check this to prevent
     * double-close / double-onBridgeDisconnected (which caused the crash
     * when closing a tab while the SSH connection was still in progress).
     */
    @Volatile
    private var _isClosed = false
    val isClosed: Boolean get() = _isClosed

    /** Ensures dispatchDisconnect() fires at most once even under concurrent IO/monitor races. */
    private val disconnectDispatched = AtomicBoolean(false)

    /** Called by Terminal composable to receive screen update notifications. */
    var onScreenUpdate: (() -> Unit)? = null

    private val _promptRequest = MutableStateFlow<PromptRequest?>(null)
    val promptRequest: StateFlow<PromptRequest?> = _promptRequest

    private val _disconnectMessage = MutableStateFlow<String?>(null)
    val disconnectMessage: StateFlow<String?> = _disconnectMessage

    data class NetworkState(
        val ipAddresses: Set<String>,
        val networkId: String,
    )

    private var lastKnownNetworkState: NetworkState? = null

    @Volatile
    private var inGracePeriod = false

    private var networkGracePeriodJob: Job? = null

    private val _inGracePeriodFlow = MutableStateFlow(false)
    val inGracePeriodFlow: StateFlow<Boolean> = _inGracePeriodFlow

    private val _networkStatusMessage = MutableStateFlow<String?>(null)
    val networkStatusMessage: StateFlow<String?> = _networkStatusMessage

    private var relay: Relay? = null
    private var pendingPrompt: CompletableDeferred<PromptResponse>? = null

    fun createTerminalEmulator() {
        try {
            Timber.d("Creating DarkTerminalSession")

            darkTerminalSession = DarkTerminalSession(5000, this)
            darkTerminalSession?.setKeyboardListener { data ->
                try {
                    write(data)
                } catch (e: Exception) {
                    Timber.e(e, "Failed to handle keyboard input")
                }
            }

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

    fun startConnection() {
        bridgeScope.launch(Dispatchers.Main) {
            try {
                createTerminalEmulator()
                Timber.d("DarkTerminalSession created successfully")

                bridgeScope.launch(Dispatchers.IO) {
                    try {
                        val ssh = TerminalTransportFactory.create(host, this@TerminalBridge, terminalService, knownHostRepository)
                        transport = ssh
                        ssh.connect()
                    } catch (e: CancellationException) {
                        Timber.d("Connection cancelled for ${host.hostname}")
                    } catch (e: Exception) {
                        Timber.e(e, "Failed to connect to ${host.hostname}")
                        dispatchDisconnect(e.message ?: "Connection failed")
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to create DarkTerminalSession")
                dispatchDisconnect("Failed to initialize terminal")
            }
        }
    }

    fun onConnected() {
        android.util.Log.d("TerminalBridge", "🟢 onConnected() called, transport=${transport?.javaClass?.simpleName}")
        _isConnected.value = true
        _isDisconnected.value = false
        captureNetworkState(terminalService.connectivityMonitor.getCurrentNetworkInfo())
        try {
            val t = transport
            if (t != null) {
                android.util.Log.d("TerminalBridge", "🟢 Creating relay...")
                relay = Relay(t, this)
                relay?.start()
                android.util.Log.d("TerminalBridge", "🟢 Relay started")
                startTransportProcessor()

                // Detect OS in background only when not already known.
                // If we have a cached osType (from a previous connection persisted
                // in Tab.osType), skip the 5-second detection script entirely.
                if ((t is SSH || t is CbsshTerminalTransport) && _osType.value == OsType.UNKNOWN) {
                    bridgeScope.launch(Dispatchers.IO) {
                        val detectedOs = when (t) {
                            is SSH -> t.getConnection()?.let { OsDetector.detectOs(it) }
                            is CbsshTerminalTransport -> t.getConnection()?.let { OsDetector.detectOs(it) }
                            else -> null
                        } ?: return@launch

                        // Bridge may have been closed during the 5s detection window
                        if (_isClosed) return@launch

                        if (detectedOs != OsType.UNKNOWN) {
                            _osType.value = detectedOs
                            Timber.d("Detected OS: ${detectedOs.displayName}")

                            // Persist detected OS for future connections (skip if unchanged)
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
                        dispatchDisconnect("Connection timed out (write stalled)", reason)
                    }
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    Timber.e(e, "TerminalBridge: Transport IO error for ${host.nickname}: ${e.message}")
                    if (!_isClosed && !_isDisconnected.value) {
                        val reason = if (inGracePeriod) DisconnectReason.NETWORK_LOST else DisconnectReason.IO_ERROR
                        dispatchDisconnect(e.message ?: "Connection lost", reason)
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
    ) {
        transport = t
        _isConnected.value = connected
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
            lastKnownNetworkState = NetworkState(
                ipAddresses = networkInfo.ipAddresses,
                networkId = networkInfo.networkId,
            )
            Timber.d("TerminalBridge: Captured network state for ${host.nickname}: netId=${networkInfo.networkId}, IPs=${networkInfo.ipAddresses}")
        }
    }

    fun onNetworkLost(network: Network, lostIpAddresses: Set<String>) {
        if (_isClosed || _isDisconnected.value) return
        val state = lastKnownNetworkState ?: return

        val isAffected = if (state.ipAddresses.isNotEmpty() && lostIpAddresses.isNotEmpty()) {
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
            lastKnownNetworkState = NetworkState(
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

        networkGracePeriodJob = bridgeScope.launch {
            delay(30_000L) // 30 seconds grace period
            inGracePeriod = false
            _inGracePeriodFlow.value = false
            _networkStatusMessage.value = null
            lastKnownNetworkState = null
            Timber.e("TerminalBridge: Network grace period expired for ${host.nickname}")
            dispatchDisconnect("Network lost (grace period expired)", DisconnectReason.NETWORK_LOST)
        }
    }

    fun onNetworkRestored(newNetworkInfo: ConnectivityMonitor.NetworkInfo) {
        if (!inGracePeriod) return
        if (newNetworkInfo.ipAddresses.isEmpty()) {
            Timber.d("TerminalBridge: Network restored for ${host.nickname} without IPs yet — waiting for link properties")
            return
        }

        networkGracePeriodJob?.cancel()
        inGracePeriod = false
        _inGracePeriodFlow.value = false

        val oldState = lastKnownNetworkState
        if (oldState == null || oldState.ipAddresses.isEmpty()) {
            lastKnownNetworkState = NetworkState(
                ipAddresses = newNetworkInfo.ipAddresses,
                networkId = newNetworkInfo.networkId,
            )
            _networkStatusMessage.value = null
            return
        }

        val ipMatches = oldState.ipAddresses.intersect(newNetworkInfo.ipAddresses).isNotEmpty()
        if (ipMatches) {
            Timber.i("TerminalBridge: Network restored with same IP for ${host.nickname} - resuming connection")
            _networkStatusMessage.value = null
            lastKnownNetworkState = NetworkState(
                ipAddresses = newNetworkInfo.ipAddresses,
                networkId = newNetworkInfo.networkId,
            )
            // Actively verify the underlying TCP/SSH session survived the interruption.
            // Without a probe, a half-open socket after AP/router bounce leaves the terminal frozen.
            val t = transport
            if (t != null && _isConnected.value && !_isClosed && !_isDisconnected.value) {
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
                    if (!alive && !_isClosed && !_isDisconnected.value) {
                        Timber.w("TerminalBridge: Socket dead after network restore for ${host.nickname} — disconnecting")
                        dispatchDisconnect("Connection lost after network interruption", DisconnectReason.NETWORK_LOST)
                    }
                }
            }
        } else {
            Timber.w("TerminalBridge: Network restored but IP changed for ${host.nickname} (${oldState.ipAddresses} -> ${newNetworkInfo.ipAddresses}) - disconnecting")
            lastKnownNetworkState = null
            _networkStatusMessage.value = null
            dispatchDisconnect("Network changed (IP changed)", DisconnectReason.NETWORK_LOST)
        }
    }

    fun dispatchDisconnect(
        message: String? = null,
        reason: DisconnectReason = DisconnectReason.UNKNOWN,
    ) {
        val wasInGracePeriod = inGracePeriod
        // Cancel grace period job
        networkGracePeriodJob?.cancel()
        networkGracePeriodJob = null
        inGracePeriod = false
        _inGracePeriodFlow.value = false
        _networkStatusMessage.value = null
        lastKnownNetworkState = null

        val effectiveReason =
            if (wasInGracePeriod && reason == DisconnectReason.UNKNOWN) {
                DisconnectReason.NETWORK_LOST
            } else {
                reason
            }

        // Atomic guard: don't fire if close() was already called or another thread
        // (e.g. Relay EOF + cbssh disconnectedFlow simultaneously) already dispatched.
        if (_isClosed || !disconnectDispatched.compareAndSet(false, true)) {
            Timber.d("dispatchDisconnect() ignored – bridge already closed or disconnected (${host.nickname})")
            return
        }
        _disconnectMessage.value = message
        _disconnectReason.value = effectiveReason
        _isConnected.value = false
        _isDisconnected.value = true

        // Stop relay
        relay?.stop()
        relay = null

        // Cancel pending prompts
        cancelPendingPrompt()

        Timber.w("Disconnected from ${host.nickname}: $message (reason: $effectiveReason)")
        terminalService.onBridgeDisconnected(this, effectiveReason)
    }

    fun close(reason: DisconnectReason = DisconnectReason.USER_REQUESTED) {
        // Idempotent: safe to call multiple times (Relay, SSH.connect and
        // dispatchDisconnect can all try to close concurrently when the user
        // closes a tab while connecting).
        if (_isClosed) {
            Timber.d("close() ignored – bridge already closed (${host.nickname})")
            return
        }
        _isClosed = true
        disconnectDispatched.set(true)
        _disconnectReason.value = reason

        // Cancel network grace period
        networkGracePeriodJob?.cancel()
        networkGracePeriodJob = null
        inGracePeriod = false
        _inGracePeriodFlow.value = false
        _networkStatusMessage.value = null
        lastKnownNetworkState = null

        // Cancel all coroutines first
        bridgeScope.cancel()
        bridgeJob.cancel()

        // Stop relay
        relay?.stop()
        relay = null

        // Close channels and transport (Channel.close() is idempotent)
        transportOperations.close()
        transport?.close()
        transport = null

        // Clean terminal session
        darkTerminalSession?.finish()
        darkTerminalSession = null

        // Cancel pending prompts
        cancelPendingPrompt()

        // Update state
        _isConnected.value = false
        _isDisconnected.value = true
    }

    fun setDimensions(
        cols: Int,
        newRows: Int,
        width: Int = 0,
        height: Int = 0,
    ) {
        columns = cols
        rows = newRows
        transportOperations.trySend(TransportOperation.SetDimensions(cols, newRows, width, height))
        darkTerminalSession?.updateSize(cols, newRows, 0, 0)
    }

    fun write(data: ByteArray) {
        transportOperations.trySend(TransportOperation.WriteData(data))
    }

    suspend fun promptForPassword(): String? {
        val deferred = CompletableDeferred<PromptResponse>()
        pendingPrompt = deferred
        _promptRequest.value = PromptRequest.StringPrompt("Password:", false)
        return try {
            val result = withTimeoutOrNull(60_000L) { deferred.await() }
            (result as? PromptResponse.StringResponse)?.value
        } finally {
            pendingPrompt = null
            _promptRequest.value = null
        }
    }

    fun promptForPasswordBlocking(): String? =
        try {
            // Use Main.immediate to avoid blocking Main dispatcher unnecessarily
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
    ): String? {
        val deferred = CompletableDeferred<PromptResponse>()
        pendingPrompt = deferred
        _promptRequest.value = PromptRequest.StringPrompt(prompt, echo)
        return try {
            val result = withTimeoutOrNull(60_000L) { deferred.await() }
            (result as? PromptResponse.StringResponse)?.value
        } finally {
            pendingPrompt = null
            _promptRequest.value = null
        }
    }

    fun promptForInputBlocking(
        prompt: String,
        echo: Boolean,
    ): String? =
        try {
            // Use Main.immediate to avoid blocking Main dispatcher unnecessarily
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
        val deferred = CompletableDeferred<PromptResponse>()
        pendingPrompt = deferred
        _promptRequest.value = PromptRequest.HostKeyPrompt(hostname, port, fingerprints)
        return try {
            val result = withTimeoutOrNull(120_000L) { deferred.await() }
            val accepted = (result as? PromptResponse.BooleanResponse)?.value ?: false
            Timber.d("TerminalBridge: Host key prompt result: $accepted (timeout: ${result == null})")
            accepted
        } finally {
            pendingPrompt = null
            _promptRequest.value = null
        }
    }

    fun promptForHostKeyVerificationBlocking(
        hostname: String,
        port: Int,
        fingerprints: String,
    ): Boolean =
        try {
            // Use Main.immediate to avoid blocking Main dispatcher unnecessarily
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
        // Triggered by the long-press context menu "Paste" item
        // (TextSelectionCursorController -> TerminalSession.onPasteTextFromClipboard()).
        // This used to be a no-op stub, so long-press paste silently did nothing.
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
        // Goes through TerminalEmulator#paste() so bracketed paste mode (DECSET 2004)
        // wraps it correctly, same as the IME/mouse paste paths.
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
        // Update PTY dimensions when terminal size changes (e.g., font zoom)
        // NOTE: Don't call setDimensions() here - it would cause infinite loop
        // The emulator already resized, just notify SSH transport
        Timber.d("Terminal size changed for [${host.nickname}|${tabId ?: "no-tab"}]: ${columns}x$rows (${cellWidthPixels}x${cellHeightPixels}px)")
        this.columns = columns
        this.rows = rows
        // Only send to SSH transport, don't update emulator (already done)
        transportOperations.trySend(TransportOperation.SetDimensions(columns, rows, cellWidthPixels, cellHeightPixels))
    }

    override fun setTerminalShellPid(
        session: com.darkssh.client.terminal.emulator.TerminalSession,
        pid: Int,
    ) {
        // No shell PID for SSH sessions
    }

    override fun getTerminalCursorStyle(): Int? {
        return null // Use default cursor style
    }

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

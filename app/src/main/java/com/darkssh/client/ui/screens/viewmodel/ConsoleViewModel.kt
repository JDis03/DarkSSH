package com.darkssh.client.ui.screens.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.HostRepository
import com.darkssh.client.service.DisconnectReason
import com.darkssh.client.service.TerminalBridge
import com.darkssh.client.service.TerminalService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
class ConsoleViewModel
    @Inject
    constructor(
        application: Application,
        private val hostRepository: HostRepository,
    ) : AndroidViewModel(application) {
        companion object {
            /** Android SOCK_DESTROY kills TCP sockets ~50-200ms before ConnectivityManager.onLost(). */
            internal const val NETWORK_LOSS_CORRELATION_MS = 5_000L
            internal const val MAX_AUTO_RECONNECT_ATTEMPTS = 3
            private val RECONNECT_BACKOFF_MS = longArrayOf(750L, 2_000L, 4_000L)

            internal fun isPermanentConnectError(message: String?): Boolean {
                if (message.isNullOrBlank()) return false
                val lower = message.lowercase()
                return lower.contains("host key") ||
                    lower.contains("authentication failed") ||
                    lower.contains("authentication cancelled") ||
                    lower.contains("authentication prompt cancelled") ||
                    lower.contains("connection cancelled") ||
                    lower.contains("algorithm mismatch") ||
                    lower.contains("dsa keys are deprecated")
            }
        }

        private val _bridge = MutableStateFlow<TerminalBridge?>(null)
        val bridge: StateFlow<TerminalBridge?> = _bridge

        private val _host = MutableStateFlow<Host?>(null)
        val host: StateFlow<Host?> = _host

        private val _isDisconnected = MutableStateFlow(false)
        val isDisconnected: StateFlow<Boolean> = _isDisconnected

        private val _disconnectMessage = MutableStateFlow<String?>(null)
        val disconnectMessage: StateFlow<String?> = _disconnectMessage

        private val _disconnectReason = MutableStateFlow<DisconnectReason?>(null)
        val disconnectReason: StateFlow<DisconnectReason?> = _disconnectReason

        private val _isWaitingForNetwork = MutableStateFlow(false)
        val isWaitingForNetwork: StateFlow<Boolean> = _isWaitingForNetwork

        private val _isAutoReconnecting = MutableStateFlow(false)
        val isAutoReconnecting: StateFlow<Boolean> = _isAutoReconnecting

        private val _reconnectStatusMessage = MutableStateFlow<String?>(null)
        val reconnectStatusMessage: StateFlow<String?> = _reconnectStatusMessage

        private var terminalService: TerminalService? = null
        private var connectionJob: Job? = null
        private var autoReconnectJob: Job? = null
        private var observeJobs = mutableListOf<Job>()
        private var serviceObserveJobs = mutableListOf<Job>()
        private var currentTabId: String? = null
        private var currentHostId: Long = -1L

        private var hasConnectedOnce = false
        private var manualDisconnect = false
        private var pendingAutoReconnect = false
        private var autoReconnectAttempt = 0
        private var lastDisconnectedAtMs = 0L

        internal var reconnectDelayOverrideMs: Long? = null

        fun loadHost(hostId: Long) {
            viewModelScope.launch {
                val h = hostRepository.getHostById(hostId)
                _host.value = h
            }
        }

        fun setTerminalService(service: TerminalService?) {
            if (terminalService === service) return
            serviceObserveJobs.forEach { it.cancel() }
            serviceObserveJobs.clear()
            terminalService = service

            if (service != null) {
                serviceObserveJobs.add(
                    viewModelScope.launch {
                        service.networkLostEvents.collect { lostAtMs ->
                            onNetworkLostEvent(lostAtMs)
                        }
                    },
                )
                serviceObserveJobs.add(
                    viewModelScope.launch {
                        service.networkRestoredEvents.collect {
                            onNetworkRestoredEvent()
                        }
                    },
                )
            }
        }

        fun connect(
            hostId: Long,
            tabId: String? = null,
        ) {
            connectionJob?.cancel()
            cancelAutoReconnect()
            observeJobs.forEach { it.cancel() }
            observeJobs.clear()
            currentTabId = tabId
            currentHostId = hostId
            manualDisconnect = false

            connectionJob =
                viewModelScope.launch {
                    val h = hostRepository.getHostById(hostId) ?: return@launch
                    _host.value = h

                    val service = terminalService ?: return@launch

                    // If we have a tabId, look for bridge with matching tabId
                    // Otherwise, look for any bridge with matching hostId (legacy behavior)
                    val existingBridge =
                        if (tabId != null) {
                            service.bridges.value.find { it.tabId == tabId }
                        } else {
                            service.bridges.value.find { it.host.id == hostId && !it.isDisconnected.value }
                        }

                    if (existingBridge != null && !existingBridge.isDisconnected.value) {
                        _bridge.value = existingBridge
                        _isDisconnected.value = false
                        _disconnectMessage.value = null
                        _disconnectReason.value = null
                        observeBridge(existingBridge)
                    } else {
                        val b = service.openConnection(h, tabId)
                        _bridge.value = b
                        _isDisconnected.value = false
                        _disconnectMessage.value = null
                        _disconnectReason.value = null
                        observeBridge(b)
                    }
                }
        }

        private fun observeBridge(b: TerminalBridge) {
            observeJobs.add(
                viewModelScope.launch {
                    b.isConnected.collect { connected ->
                        if (connected) {
                            hasConnectedOnce = true
                            pendingAutoReconnect = false
                            autoReconnectAttempt = 0
                            _isWaitingForNetwork.value = false
                            _isAutoReconnecting.value = false
                            _reconnectStatusMessage.value = null
                        }
                    }
                },
            )
            observeJobs.add(
                viewModelScope.launch {
                    b.isDisconnected.collect { disconnected ->
                        if (disconnected) {
                            val reason = b.disconnectReason.value ?: DisconnectReason.UNKNOWN
                            val msg = b.disconnectMessage.value
                            _disconnectReason.value = reason
                            _disconnectMessage.value = msg
                            _isDisconnected.value = true
                            handleBridgeDisconnected(reason, msg)
                        }
                    }
                },
            )
            observeJobs.add(
                viewModelScope.launch {
                    b.disconnectMessage.collect { msg ->
                        _disconnectMessage.value = msg
                    }
                },
            )
            observeJobs.add(
                viewModelScope.launch {
                    b.disconnectReason.collect { reason ->
                        _disconnectReason.value = reason
                    }
                },
            )
            // Detect silent disconnects: wait until connected, then watch for isConnected→false
            // without isDisconnected being set (e.g. network timeout with no TCP RST)
            observeJobs.add(
                viewModelScope.launch {
                    var wasConnected = false
                    b.isConnected.collect { connected ->
                        if (connected) {
                            wasConnected = true
                        } else if (wasConnected && !b.isDisconnected.value) {
                            // Was connected, now not connected, but no disconnect event fired
                            Timber.w("Silent disconnect detected for ${b.host.nickname}")
                            _isDisconnected.value = true
                            if (_disconnectMessage.value == null) {
                                _disconnectMessage.value = "Connection lost"
                            }
                        }
                    }
                },
            )
        }

        private fun handleBridgeDisconnected(
            reason: DisconnectReason,
            message: String?,
        ) {
            lastDisconnectedAtMs = System.currentTimeMillis()
            if (manualDisconnect || reason == DisconnectReason.USER_REQUESTED || reason == DisconnectReason.AUTH_FAIL) {
                cancelAutoReconnect()
                return
            }
            if (isPermanentConnectError(message)) {
                Timber.d("ConsoleViewModel: Permanent connect error — not auto-reconnecting: $message")
                cancelAutoReconnect()
                return
            }
            if (!hasConnectedOnce) {
                return
            }

            val service = terminalService ?: return
            val networkUp = service.isNetworkAvailable.value

            // If we were already inside an auto-reconnect attempt and it failed transiently
            // (e.g. "No route to host" right as Wi-Fi comes up), retry with backoff.
            if (_isAutoReconnecting.value) {
                if (!networkUp) {
                    enterWaitingForNetwork()
                } else if (autoReconnectAttempt < MAX_AUTO_RECONNECT_ATTEMPTS) {
                    scheduleAutoReconnect(attempt = autoReconnectAttempt + 1)
                } else {
                    Timber.w("ConsoleViewModel: Auto-reconnect exhausted $MAX_AUTO_RECONNECT_ATTEMPTS attempts")
                    cancelAutoReconnect()
                }
                return
            }

            when (reason) {
                DisconnectReason.NETWORK_LOST -> {
                    if (networkUp) {
                        scheduleAutoReconnect(attempt = 1)
                    } else {
                        enterWaitingForNetwork()
                    }
                }

                DisconnectReason.IO_ERROR -> {
                    if (!networkUp) {
                        enterWaitingForNetwork()
                    } else if (_host.value?.stayConnected == true) {
                        scheduleAutoReconnect(attempt = 1)
                    }
                    // Otherwise wait: if Android SOCK_DESTROY fired ~66ms before onLost(),
                    // onNetworkLostEvent() will promote this disconnect to waitingForNetwork.
                }

                DisconnectReason.REMOTE_EOF -> {
                    if (!networkUp) {
                        enterWaitingForNetwork()
                    }
                    // If network is still up, this may be an intentional shell `exit`;
                    // only promote to pendingAutoReconnect if onNetworkLostEvent() arrives
                    // within NETWORK_LOSS_CORRELATION_MS (the SOCK_DESTROY race).
                }

                else -> Unit
            }
        }

        private fun onNetworkLostEvent(lostAtMs: Long) {
            if (manualDisconnect || !hasConnectedOnce || !_isDisconnected.value) return
            val reason = _disconnectReason.value
            if (reason == DisconnectReason.USER_REQUESTED || reason == DisconnectReason.AUTH_FAIL) return
            if (isPermanentConnectError(_disconnectMessage.value)) return

            val deltaMs = lostAtMs - lastDisconnectedAtMs
            val correlated =
                deltaMs in -2_000L..NETWORK_LOSS_CORRELATION_MS ||
                    reason == DisconnectReason.NETWORK_LOST ||
                    reason == DisconnectReason.IO_ERROR ||
                    _isAutoReconnecting.value ||
                    pendingAutoReconnect

            if (correlated) {
                Timber.i(
                    "ConsoleViewModel: Correlated disconnect (reason=$reason, delta=${deltaMs}ms) with network loss — waiting for network",
                )
                enterWaitingForNetwork()
            }
        }

        private fun onNetworkRestoredEvent() {
            if (manualDisconnect || !pendingAutoReconnect || !_isDisconnected.value) return
            if (_isAutoReconnecting.value) return
            Timber.i("ConsoleViewModel: Network restored — triggering auto-reconnect for ${_host.value?.nickname}")
            scheduleAutoReconnect(attempt = 1)
        }

        private fun enterWaitingForNetwork() {
            autoReconnectJob?.cancel()
            autoReconnectJob = null
            pendingAutoReconnect = true
            autoReconnectAttempt = 0
            _isAutoReconnecting.value = false
            _isWaitingForNetwork.value = true
            _reconnectStatusMessage.value = "Waiting for network..."
        }

        private fun scheduleAutoReconnect(attempt: Int) {
            val h = _host.value ?: return
            autoReconnectJob?.cancel()
            pendingAutoReconnect = true
            autoReconnectAttempt = attempt
            _isWaitingForNetwork.value = false
            _isAutoReconnecting.value = true
            _reconnectStatusMessage.value =
                if (attempt <= 1) {
                    "Reconnecting..."
                } else {
                    "Reconnecting (attempt $attempt/$MAX_AUTO_RECONNECT_ATTEMPTS)..."
                }

            val delayMs =
                reconnectDelayOverrideMs
                    ?: RECONNECT_BACKOFF_MS.getOrElse(attempt - 1) { RECONNECT_BACKOFF_MS.last() }

            autoReconnectJob =
                viewModelScope.launch {
                    delay(delayMs)
                    val service = terminalService ?: return@launch
                    if (manualDisconnect) return@launch
                    if (!service.isNetworkAvailable.value) {
                        enterWaitingForNetwork()
                        return@launch
                    }
                    Timber.i("ConsoleViewModel: Auto-reconnecting to ${h.nickname} (attempt $attempt/$MAX_AUTO_RECONNECT_ATTEMPTS)")
                    openFreshConnection(h, isAuto = true)
                }
        }

        private fun cancelAutoReconnect() {
            autoReconnectJob?.cancel()
            autoReconnectJob = null
            pendingAutoReconnect = false
            autoReconnectAttempt = 0
            _isWaitingForNetwork.value = false
            _isAutoReconnecting.value = false
            _reconnectStatusMessage.value = null
        }

        fun disconnect() {
            manualDisconnect = true
            cancelAutoReconnect()
            _bridge.value?.let { bridge ->
                terminalService?.onBridgeDisconnected(bridge, DisconnectReason.USER_REQUESTED)
                bridge.close()
            }
            _bridge.value = null
            _isDisconnected.value = true
        }

        fun detachFromBridge() {
            _bridge.value = null
        }

        fun reconnect() {
            val h = _host.value ?: return
            Timber.d("ConsoleViewModel: Reconnecting to ${h.nickname} (hostId=${h.id}, tabId=$currentTabId)")
            manualDisconnect = false
            cancelAutoReconnect()
            openFreshConnection(h, isAuto = false)
        }

        private fun openFreshConnection(
            h: Host,
            isAuto: Boolean,
        ) {
            observeJobs.forEach { it.cancel() }
            observeJobs.clear()
            _bridge.value = null
            _isDisconnected.value = false
            _disconnectMessage.value = null
            _disconnectReason.value = null

            connectionJob?.cancel()
            connectionJob =
                viewModelScope.launch {
                    val service = terminalService ?: return@launch
                    Timber.d("ConsoleViewModel: Calling openConnection with tabId=$currentTabId (auto=$isAuto)")
                    val b = service.openConnection(h, currentTabId)
                    Timber.d("ConsoleViewModel: openConnection returned bridge, observing...")
                    _bridge.value = b
                    observeBridge(b)
                }
        }

        override fun onCleared() {
            super.onCleared()
            connectionJob?.cancel()
            autoReconnectJob?.cancel()
            observeJobs.forEach { it.cancel() }
            observeJobs.clear()
            serviceObserveJobs.forEach { it.cancel() }
            serviceObserveJobs.clear()
        }
    }

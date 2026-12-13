package com.darkssh.client.ui.screens.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.HostRepository
import com.darkssh.client.service.DisconnectReason
import com.darkssh.client.service.SessionState
import com.darkssh.client.service.TerminalBridge
import com.darkssh.client.service.TerminalService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Thin UI adapter between [ConsoleScreen] and [TerminalBridge].
 * All connection lifecycle, network resilience, and auto-reconnect state live in [TerminalBridge].
 */
@HiltViewModel
class ConsoleViewModel
    @Inject
    constructor(
        application: Application,
        private val hostRepository: HostRepository,
    ) : AndroidViewModel(application) {
        private val _bridge = MutableStateFlow<TerminalBridge?>(null)
        val bridge: StateFlow<TerminalBridge?> = _bridge.asStateFlow()

        private val _host = MutableStateFlow<Host?>(null)
        val host: StateFlow<Host?> = _host.asStateFlow()

        private val _sessionState = MutableStateFlow<SessionState>(SessionState.Connecting)
        val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

        private val _isDisconnected = MutableStateFlow(false)
        val isDisconnected: StateFlow<Boolean> = _isDisconnected.asStateFlow()

        private val _disconnectMessage = MutableStateFlow<String?>(null)
        val disconnectMessage: StateFlow<String?> = _disconnectMessage.asStateFlow()

        private val _disconnectReason = MutableStateFlow<DisconnectReason?>(null)
        val disconnectReason: StateFlow<DisconnectReason?> = _disconnectReason.asStateFlow()

        private var terminalService: TerminalService? = null
        private var connectionJob: Job? = null
        private var observeJob: Job? = null
        private var currentTabId: String? = null

        fun loadHost(hostId: Long) {
            viewModelScope.launch {
                _host.value = hostRepository.getHostById(hostId)
            }
        }

        fun setTerminalService(service: TerminalService?) {
            terminalService = service
        }

        fun connect(
            hostId: Long,
            tabId: String? = null,
        ) {
            connectionJob?.cancel()
            observeJob?.cancel()
            currentTabId = tabId

            connectionJob =
                viewModelScope.launch {
                    val h = hostRepository.getHostById(hostId) ?: return@launch
                    _host.value = h

                    val service = terminalService ?: return@launch

                    // For tabbed sessions, always re-attach to the existing bridge for this tab
                    // (even while WaitingForNetwork, Reconnecting, or Disconnected) so the same
                    // DarkTerminalSession buffer and state machine remain attached.
                    val existingBridge =
                        if (tabId != null) {
                            service.bridges.value.find { it.tabId == tabId && !it.isClosed }
                        } else {
                            service.bridges.value.find { it.host.id == hostId && !it.isClosed && !it.isDisconnected.value }
                        }

                    val target = existingBridge ?: service.openConnection(h, tabId)
                    attachToBridge(target)
                }
        }

        private fun attachToBridge(b: TerminalBridge) {
            observeJob?.cancel()
            _bridge.value = b
            applySessionState(b.sessionState.value)
            observeJob =
                viewModelScope.launch {
                    b.sessionState.collect { state ->
                        applySessionState(state)
                    }
                }
        }

        private fun applySessionState(state: SessionState) {
            _sessionState.value = state
            when (state) {
                is SessionState.Disconnected -> {
                    _isDisconnected.value = true
                    _disconnectMessage.value = state.message
                    _disconnectReason.value = state.reason
                }

                else -> {
                    _isDisconnected.value = false
                    _disconnectMessage.value = null
                    _disconnectReason.value = null
                }
            }
        }

        fun disconnect() {
            val current = _bridge.value
            if (current != null) {
                terminalService?.closeBridge(current, DisconnectReason.USER_REQUESTED)
                current.close(DisconnectReason.USER_REQUESTED)
            }
            observeJob?.cancel()
            _bridge.value = null
            applySessionState(SessionState.Disconnected("Disconnected", DisconnectReason.USER_REQUESTED))
        }

        fun detachFromBridge() {
            observeJob?.cancel()
            _bridge.value = null
        }

        fun reconnect() {
            val existing = _bridge.value
            if (existing != null && !existing.isClosed) {
                Timber.d("ConsoleViewModel: Reconnecting existing bridge in-place for ${existing.host.nickname} (tabId=$currentTabId)")
                existing.reconnect()
                return
            }

            val h = _host.value ?: return
            Timber.d("ConsoleViewModel: Opening fresh bridge for ${h.nickname} (hostId=${h.id}, tabId=$currentTabId)")
            connectionJob?.cancel()
            connectionJob =
                viewModelScope.launch {
                    val service = terminalService ?: return@launch
                    val b = service.openConnection(h, currentTabId)
                    attachToBridge(b)
                }
        }

        override fun onCleared() {
            super.onCleared()
            connectionJob?.cancel()
            observeJob?.cancel()
        }
    }

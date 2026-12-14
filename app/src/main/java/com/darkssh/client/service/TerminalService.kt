package com.darkssh.client.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.darkssh.client.R
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.HostRepository
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.data.repository.PubkeyRepository
import com.darkssh.client.transport.ISftpClient
import com.darkssh.client.ui.MainActivity
import com.darkssh.client.util.AppPreferences
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.security.KeyPair
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

@AndroidEntryPoint
class TerminalService : Service(), ConnectivityMonitor.Listener {
    companion object {
        const val CHANNEL_ID = "darkssh_connections"
        const val CHANNEL_NAME = "SSH Connections"
        const val NOTIFICATION_ID = 1
        const val ACTION_CONNECT = "com.darkssh.client.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.darkssh.client.ACTION_DISCONNECT"
        const val EXTRA_HOST_ID = "host_id"
    }

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main)

    private val _bridges = MutableStateFlow<List<TerminalBridge>>(emptyList())
    val bridges: StateFlow<List<TerminalBridge>> = _bridges

    /**
     * Set of hostIds that currently have at least one active SSH connection.
     * Derived reactively from bridges + their isConnected states.
     * Used by HostListScreen to show online/offline indicators without
     * coupling the ViewModel to TerminalService.
     */
    val connectedHostIds: StateFlow<Set<Long>> =
        _bridges
            .flatMapLatest { bridgeList ->
                if (bridgeList.isEmpty()) {
                    kotlinx.coroutines.flow.flowOf(emptySet())
                } else {
                    // Combine all bridge isConnected flows into a single Set<Long>
                    combine(
                        bridgeList.map { bridge ->
                            bridge.isConnected.map { connected ->
                                bridge.host.id to connected
                            }
                        },
                    ) { pairs ->
                        pairs.filter { it.second }.map { it.first }.toSet()
                    }
                }
            }.stateIn(serviceScope, SharingStarted.Eagerly, emptySet())

    private val _activeBridge = MutableStateFlow<TerminalBridge?>(null)
    val activeBridge: StateFlow<TerminalBridge?> = _activeBridge

    private val _isNetworkAvailable = MutableStateFlow(true)
    val isNetworkAvailable: StateFlow<Boolean> = _isNetworkAvailable.asStateFlow()

    private val sftpClients = ConcurrentHashMap<Long, ISftpClient>()

    val loadedKeypairs: ConcurrentHashMap<String, KeyPair> = ConcurrentHashMap()

    @Inject lateinit var hostRepository: HostRepository

    @Inject lateinit var knownHostRepository: KnownHostRepository

    @Inject lateinit var tabRepository: com.darkssh.client.data.repository.TabRepository

    @Inject lateinit var pubkeyRepository: PubkeyRepository

    @Inject lateinit var clipboardManager: ClipboardManager

    val connectivityMonitor: ConnectivityMonitor by lazy {
        ConnectivityMonitor(this, this)
    }

    private val lockSync = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private fun acquireConnectionLocks() {
        synchronized(lockSync) {
            try {
                if (wakeLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DarkSSH:TerminalWakeLock")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wakeLock?.isHeld == false) {
                    wakeLock?.acquire()
                    Timber.d("TerminalService: Acquired PARTIAL_WAKE_LOCK")
                }
            } catch (e: Exception) {
                Timber.w(e, "TerminalService: Failed to acquire WakeLock")
            }

            try {
                if (wifiLock == null) {
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm?.createWifiLock(mode, "DarkSSH:TerminalWifiLock")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                    Timber.d("TerminalService: Acquired WifiLock")
                }
            } catch (e: Exception) {
                Timber.w(e, "TerminalService: Failed to acquire WifiLock")
            }
        }
    }

    private fun releaseConnectionLocks() {
        synchronized(lockSync) {
            try {
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
                    Timber.d("TerminalService: Released PARTIAL_WAKE_LOCK")
                }
            } catch (e: Exception) {
                Timber.w(e, "TerminalService: Failed to release WakeLock")
            }
            try {
                if (wifiLock?.isHeld == true) {
                    wifiLock?.release()
                    Timber.d("TerminalService: Released WifiLock")
                }
            } catch (e: Exception) {
                Timber.w(e, "TerminalService: Failed to release WifiLock")
            }
        }
    }

    private val binder = TerminalBinder()

    inner class TerminalBinder : Binder() {
        fun getService(): TerminalService = this@TerminalService
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        connectivityMonitor.init()
        Timber.d("TerminalService created")
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val hostId = intent.getLongExtra(EXTRA_HOST_ID, -1L)
                if (hostId > 0) {
                    serviceScope.launch {
                        openConnection(hostId)
                    }
                }
            }

            ACTION_DISCONNECT -> {
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()

        // Close all bridges first
        _bridges.value.forEach { it.close() }
        _bridges.value = emptyList()

        // Disconnect SFTP clients with timeout
        // Use runBlocking with timeout to prevent ANR but still cleanup properly
        sftpClients.forEach { (hostId, client) ->
            try {
                runBlocking {
                    withTimeoutOrNull(1500L) {
                        client.disconnect()
                    } ?: Timber.w("SFTP disconnect timeout for host $hostId")
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to disconnect SFTP client for host $hostId")
            }
        }
        sftpClients.clear()

        // Cancel service scope
        serviceJob.cancel()

        // Cleanup connectivity monitor
        connectivityMonitor.cleanup()

        // Ensure locks are released
        releaseConnectionLocks()

        Timber.d("TerminalService destroyed")
    }

    override fun onConnectivityLost(network: Network, lostIpAddresses: Set<String>) {
        Timber.d("TerminalService: Network lost ($network) with ${lostIpAddresses.size} IPs - notifying bridges")
        val stillConnected = runCatching { connectivityMonitor.getCurrentNetworkInfo()?.isConnected == true }.getOrDefault(false)
        _isNetworkAvailable.value = stillConnected
        _bridges.value.forEach { bridge ->
            bridge.onNetworkLost(network, lostIpAddresses)
        }
    }

    override fun onConnectivityRestored(networkInfo: ConnectivityMonitor.NetworkInfo) {
        Timber.d("TerminalService: Network restored ($networkInfo) - notifying bridges")
        _isNetworkAvailable.value = networkInfo.isConnected
        _bridges.value.forEach { bridge ->
            bridge.onNetworkRestored(networkInfo)
        }
    }

    suspend fun openConnection(
        hostId: Long,
        tabId: String? = null,
    ): TerminalBridge? {
        val host = hostRepository.getHostById(hostId) ?: return null
        return openConnection(host, tabId)
    }

    fun openConnection(
        host: Host,
        tabId: String? = null,
    ): TerminalBridge {
        Timber.d("TerminalService: openConnection called for ${host.nickname} (hostId=${host.id}, tabId=$tabId)")
        val savedFontSize = runCatching { AppPreferences.getTerminalFontSize(this) }.getOrDefault(14f)
        val bridge =
            TerminalBridge(
                host = host,
                terminalService = this,
                knownHostRepository = knownHostRepository,
                tabRepository = tabRepository,
                clipboardManager = clipboardManager,
                tabId = tabId,
                initialFontSize = savedFontSize,
            )
        _bridges.value = _bridges.value + bridge

        // Auto-set as active bridge if this is the first bridge or no active bridge
        if (_activeBridge.value == null || _bridges.value.size == 1) {
            Timber.d("TerminalService: Auto-setting bridge as active (first bridge or no active bridge)")
            _activeBridge.value = bridge
        }

        val notification = createConnectionNotification(host)
        startForeground(NOTIFICATION_ID, notification)
        acquireConnectionLocks()

        Timber.d("TerminalService: Starting connection for bridge with tabId=${bridge.tabId}")
        bridge.startConnection()
        return bridge
    }

    fun setActiveBridge(bridge: TerminalBridge?) {
        val previousBridge = _activeBridge.value
        if (previousBridge != bridge) {
            Timber.d(
                "TerminalService: Active bridge changed: ${previousBridge?.host?.nickname} (${previousBridge?.tabId}) -> ${bridge?.host?.nickname} (${bridge?.tabId})",
            )
        }
        _activeBridge.value = bridge
    }

    fun onBridgeConnected(bridge: TerminalBridge) {
        serviceScope.launch(Dispatchers.Main) {
            if (bridge !in _bridges.value) return@launch
            acquireConnectionLocks()
            updateForegroundNotification()
        }
    }

    fun onBridgeReconnecting(bridge: TerminalBridge) {
        serviceScope.launch(Dispatchers.Main) {
            if (bridge !in _bridges.value) return@launch
            acquireConnectionLocks()
            updateForegroundNotification()
        }
    }

    /**
     * Permanently closes and removes [bridge] (used when closing a tab or tapping Disconnect).
     */
    fun closeBridge(
        bridge: TerminalBridge,
        reason: DisconnectReason = DisconnectReason.USER_REQUESTED,
    ) {
        serviceScope.launch(Dispatchers.Main) {
            bridge.close(reason)

            val currentBridges = _bridges.value.toMutableList()
            currentBridges.remove(bridge)
            _bridges.value = currentBridges

            if (_activeBridge.value == bridge) {
                _activeBridge.value = currentBridges.firstOrNull()
            }

            if (currentBridges.isEmpty()) {
                releaseConnectionLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } else {
                updateForegroundNotification()
                if (currentBridges.none { it.needsActiveLocks() }) {
                    releaseConnectionLocks()
                }
            }
        }
    }

    fun onBridgeDisconnected(
        bridge: TerminalBridge,
        reason: DisconnectReason,
    ) {
        // Explicit user close/disconnect tears down and removes the bridge permanently.
        if (reason == DisconnectReason.USER_REQUESTED) {
            closeBridge(bridge, reason)
            return
        }

        // Non-user disconnects keep the bridge in _bridges so:
        // (1) ConnectivityMonitor callbacks still reach it (e.g. SOCK_DESTROY 66ms before onLost,
        //     or Wi-Fi returning after 4G exhausted retries),
        // (2) Reconnecting in-place preserves the DarkTerminalSession buffer and font size.
        serviceScope.launch(Dispatchers.Main) {
            if (_bridges.value.none { it.needsActiveLocks() }) {
                releaseConnectionLocks()
            }
            updateForegroundNotification()
        }
    }

    /**
     * A bridge stopped needing the wake lock and Wi-Fi lock without disconnecting (it has been
     * waiting for a network for too long). Releases them if no other bridge still needs them.
     */
    fun onBridgeLocksNoLongerNeeded(bridge: TerminalBridge) {
        serviceScope.launch(Dispatchers.Main) {
            if (bridge !in _bridges.value) return@launch
            if (_bridges.value.none { it.needsActiveLocks() }) {
                releaseConnectionLocks()
            }
            updateForegroundNotification()
        }
    }

    private fun updateForegroundNotification() {
        val bridges = _bridges.value
        val active = bridges.firstOrNull { it.needsActiveLocks() } ?: bridges.firstOrNull() ?: return
        val notification = createConnectionNotification(active.host)
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active SSH terminal sessions"
            }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun createConnectionNotification(host: Host): Notification {
        val intent =
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        val pendingIntent =
            PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        return NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setContentTitle("DarkSSH")
            .setContentText("Connected to ${host.nickname.ifBlank { host.hostname }}")
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }
}

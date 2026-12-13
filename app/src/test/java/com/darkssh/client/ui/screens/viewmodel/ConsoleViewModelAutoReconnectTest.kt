package com.darkssh.client.ui.screens.viewmodel

import android.app.Application
import android.content.ClipboardManager
import androidx.test.core.app.ApplicationProvider
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.HostRepository
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.data.repository.TabRepository
import com.darkssh.client.service.ConnectivityMonitor
import com.darkssh.client.service.DisconnectReason
import com.darkssh.client.service.TerminalBridge
import com.darkssh.client.service.TerminalService
import com.darkssh.client.transport.AbsTransport
import com.darkssh.client.util.AppPreferences
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class ConsoleViewModelAutoReconnectTest {
    private lateinit var app: Application
    private lateinit var hostRepository: HostRepository
    private lateinit var terminalService: TerminalService
    private lateinit var knownHostRepository: KnownHostRepository
    private lateinit var tabRepository: TabRepository
    private lateinit var clipboardManager: ClipboardManager

    private val bridgesFlow = MutableStateFlow<List<TerminalBridge>>(emptyList())
    private val isNetworkAvailableFlow = MutableStateFlow(true)
    private val networkLostEvents = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    private val networkRestoredEvents = MutableSharedFlow<ConnectivityMonitor.NetworkInfo>(extraBufferCapacity = 8)

    private val host = Host(
        id = 4L,
        nickname = "Arch-2",
        hostname = "192.168.50.152",
        username = "dark",
        port = 22,
    )

    private val createdBridges = mutableListOf<TerminalBridge>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        hostRepository = mock(HostRepository::class.java)
        terminalService = mock(TerminalService::class.java)
        knownHostRepository = mock(KnownHostRepository::class.java)
        tabRepository = mock(TabRepository::class.java)
        clipboardManager = mock(ClipboardManager::class.java)
        createdBridges.clear()

        runBlocking {
            `when`(hostRepository.getHostById(host.id)).thenReturn(host)
        }
        `when`(terminalService.bridges).thenReturn(bridgesFlow)
        `when`(terminalService.isNetworkAvailable).thenReturn(isNetworkAvailableFlow)
        `when`(terminalService.networkLostEvents).thenReturn(networkLostEvents)
        `when`(terminalService.networkRestoredEvents).thenReturn(networkRestoredEvents)
        `when`(terminalService.openConnection(host, "tab-1")).thenAnswer {
            val bridge = TerminalBridge(
                host = host,
                terminalService = terminalService,
                knownHostRepository = knownHostRepository,
                tabRepository = tabRepository,
                clipboardManager = clipboardManager,
                tabId = "tab-1",
            )
            createdBridges.add(bridge)
            bridgesFlow.value = listOf(bridge)
            bridge
        }
    }

    private fun fakeTransport(bridge: TerminalBridge): AbsTransport =
        object : AbsTransport(host, bridge, terminalService) {
            override fun connect() = Unit
            override fun read(): Int = -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
            override fun write(buffer: ByteArray) = Unit
            override fun flush() = Unit
            override fun close() = Unit
            override fun isConnected(): Boolean = true
            override fun isSessionOpen(): Boolean = true
            override fun setDimensions(cols: Int, rows: Int, width: Int, height: Int) = Unit
            override fun getNamespace(): String = "ssh://192.168.50.152:22"
        }

    private fun drainMain(advanceMs: Long = 25L) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(advanceMs))
    }

    private fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            drainMain()
            Thread.sleep(10)
        }
        drainMain()
    }

    @Test
    fun `wifi off SOCK_DESTROY EOF followed by onLost enters waiting state and auto-reconnects on restore`() {
        val vm = ConsoleViewModel(app, hostRepository).apply {
            reconnectDelayOverrideMs = 10L
        }
        vm.setTerminalService(terminalService)
        vm.connect(host.id, "tab-1")
        waitUntil { createdBridges.size == 1 }

        val firstBridge = createdBridges[0]
        firstBridge.attachTransportForTest(fakeTransport(firstBridge), connected = true)
        drainMain()

        // Android destroys wlan0 socket ~66ms before ConnectivityMonitor.onLost fires
        firstBridge.dispatchDisconnect("Connection closed by remote", DisconnectReason.REMOTE_EOF)
        drainMain()
        assertTrue(vm.isDisconnected.value)
        assertFalse(vm.isWaitingForNetwork.value)

        // 66ms later: ConnectivityMonitor fires onLost
        isNetworkAvailableFlow.value = false
        networkLostEvents.tryEmit(System.currentTimeMillis())
        waitUntil { vm.isWaitingForNetwork.value }
        assertTrue(vm.isWaitingForNetwork.value)
        assertEquals(1, createdBridges.size)

        // Wi-Fi turns back on
        isNetworkAvailableFlow.value = true
        networkRestoredEvents.tryEmit(
            ConnectivityMonitor.NetworkInfo(
                isConnected = true,
                ipAddresses = setOf("192.168.50.58"),
                networkId = "854",
                networkType = 1,
            ),
        )

        waitUntil { createdBridges.size == 2 }
        assertEquals(2, createdBridges.size)

        // Mark second bridge connected -> clears reconnecting state
        createdBridges[1].attachTransportForTest(fakeTransport(createdBridges[1]), connected = true)
        waitUntil { !vm.isAutoReconnecting.value && !vm.isWaitingForNetwork.value }
        assertFalse(vm.isAutoReconnecting.value)
        assertFalse(vm.isWaitingForNetwork.value)
        assertFalse(vm.isDisconnected.value)
    }

    @Test
    fun `network IP change disconnect while network is available auto-reconnects immediately`() {
        val vm = ConsoleViewModel(app, hostRepository).apply {
            reconnectDelayOverrideMs = 10L
        }
        vm.setTerminalService(terminalService)
        vm.connect(host.id, "tab-1")
        waitUntil { createdBridges.size == 1 }

        val firstBridge = createdBridges[0]
        firstBridge.attachTransportForTest(fakeTransport(firstBridge), connected = true)
        drainMain()

        // Wi-Fi -> Cellular switch: network is already available, bridge disconnects with NETWORK_LOST
        isNetworkAvailableFlow.value = true
        firstBridge.dispatchDisconnect("Network changed (IP changed)", DisconnectReason.NETWORK_LOST)

        waitUntil { createdBridges.size == 2 }
        assertEquals(2, createdBridges.size)
    }

    @Test
    fun `transient connect failure during auto-reconnect retries with backoff and succeeds`() {
        val vm = ConsoleViewModel(app, hostRepository).apply {
            reconnectDelayOverrideMs = 10L
        }
        vm.setTerminalService(terminalService)
        vm.connect(host.id, "tab-1")
        waitUntil { createdBridges.size == 1 }

        createdBridges[0].attachTransportForTest(fakeTransport(createdBridges[0]), connected = true)
        drainMain()

        isNetworkAvailableFlow.value = true
        createdBridges[0].dispatchDisconnect("Network changed (IP changed)", DisconnectReason.NETWORK_LOST)
        waitUntil { createdBridges.size == 2 }

        // First auto-reconnect attempt fails transiently with No route to host
        createdBridges[1].dispatchDisconnect("SSH connection failed", DisconnectReason.UNKNOWN)
        waitUntil { createdBridges.size == 3 }
        assertEquals(3, createdBridges.size)

        createdBridges[2].attachTransportForTest(fakeTransport(createdBridges[2]), connected = true)
        waitUntil { !vm.isAutoReconnecting.value }
        assertFalse(vm.isAutoReconnecting.value)
    }

    @Test
    fun `normal shell exit without network loss does not auto-reconnect`() {
        val vm = ConsoleViewModel(app, hostRepository).apply {
            reconnectDelayOverrideMs = 10L
        }
        vm.setTerminalService(terminalService)
        vm.connect(host.id, "tab-1")
        waitUntil { createdBridges.size == 1 }

        createdBridges[0].attachTransportForTest(fakeTransport(createdBridges[0]), connected = true)
        drainMain()

        // User typed `exit` while network stayed up
        createdBridges[0].dispatchDisconnect("Connection closed by remote", DisconnectReason.REMOTE_EOF)
        drainMain()
        Thread.sleep(50)
        drainMain()

        assertTrue(vm.isDisconnected.value)
        assertFalse(vm.isWaitingForNetwork.value)
        assertFalse(vm.isAutoReconnecting.value)
        assertEquals(1, createdBridges.size)
    }

    @Test
    fun `manual disconnect never auto-reconnects when network bounces`() {
        val vm = ConsoleViewModel(app, hostRepository).apply {
            reconnectDelayOverrideMs = 10L
        }
        vm.setTerminalService(terminalService)
        vm.connect(host.id, "tab-1")
        waitUntil { createdBridges.size == 1 }

        createdBridges[0].attachTransportForTest(fakeTransport(createdBridges[0]), connected = true)
        drainMain()

        vm.disconnect()
        drainMain()

        isNetworkAvailableFlow.value = false
        networkLostEvents.tryEmit(System.currentTimeMillis())
        drainMain()
        isNetworkAvailableFlow.value = true
        networkRestoredEvents.tryEmit(
            ConnectivityMonitor.NetworkInfo(true, setOf("192.168.50.58"), "855", 1),
        )
        Thread.sleep(50)
        drainMain()

        assertEquals(1, createdBridges.size)
        assertFalse(vm.isWaitingForNetwork.value)
        assertFalse(vm.isAutoReconnecting.value)
    }

    @Test
    fun `AppPreferences persists and clamps terminal font size`() {
        AppPreferences.setTerminalFontSize(app, 32f)
        assertEquals(32f, AppPreferences.getTerminalFontSize(app), 0.01f)

        AppPreferences.setTerminalFontSize(app, 99f)
        assertEquals(36f, AppPreferences.getTerminalFontSize(app), 0.01f)

        AppPreferences.setTerminalFontSize(app, 2f)
        assertEquals(8f, AppPreferences.getTerminalFontSize(app), 0.01f)
    }
}

package com.darkssh.client.service

import android.app.Application
import android.content.ClipboardManager
import android.net.Network
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.HostRepository
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.data.repository.TabRepository
import com.darkssh.client.transport.AbsTransport
import com.darkssh.client.ui.screens.viewmodel.ConsoleViewModel
import com.darkssh.client.util.AppPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
class TerminalBridgeStateMachineTest {
    private lateinit var app: Application
    private lateinit var terminalService: TerminalService
    private lateinit var connectivityMonitor: ConnectivityMonitor
    private lateinit var knownHostRepository: KnownHostRepository
    private lateinit var tabRepository: TabRepository
    private lateinit var clipboardManager: ClipboardManager

    private val isNetworkAvailableFlow = MutableStateFlow(true)
    private var currentNetworkInfo: ConnectivityMonitor.NetworkInfo? =
        ConnectivityMonitor.NetworkInfo(true, setOf("192.168.50.58"), "854", 1)

    private val host = Host(
        id = 4L,
        nickname = "Arch-2",
        hostname = "192.168.50.152",
        username = "dark",
        port = 22,
    )

    private class FakeTransport(
        host: Host,
        bridge: TerminalBridge,
        service: TerminalService,
        private val onConnectAction: (FakeTransport) -> Unit,
    ) : AbsTransport(host, bridge, service) {
        val closed = AtomicBoolean(false)
        val connected = AtomicBoolean(false)
        private val eofLatch = CountDownLatch(1)

        override fun connect() {
            onConnectAction(this)
        }

        fun markConnected() {
            connected.set(true)
            bridge.onConnected()
        }

        override fun read(): Int {
            eofLatch.await(5, TimeUnit.SECONDS)
            return -1
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            eofLatch.await(5, TimeUnit.SECONDS)
            return -1
        }

        override fun write(buffer: ByteArray) = Unit
        override fun flush() = Unit

        override fun close() {
            closed.set(true)
            connected.set(false)
            eofLatch.countDown()
        }

        override fun isConnected(): Boolean = connected.get()
        override fun isSessionOpen(): Boolean = connected.get()
        override fun setDimensions(cols: Int, rows: Int, width: Int, height: Int) = Unit
        override fun getNamespace(): String = "ssh://${host.hostname}:${host.port}"
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        terminalService = mock(TerminalService::class.java)
        connectivityMonitor = mock(ConnectivityMonitor::class.java)
        knownHostRepository = mock(KnownHostRepository::class.java)
        tabRepository = mock(TabRepository::class.java)
        clipboardManager = mock(ClipboardManager::class.java)

        `when`(terminalService.isNetworkAvailable).thenReturn(isNetworkAvailableFlow)
        `when`(terminalService.connectivityMonitor).thenReturn(connectivityMonitor)
        `when`(connectivityMonitor.getCurrentNetworkInfo()).thenAnswer { currentNetworkInfo }
    }

    private fun drainMain(advanceMs: Long = 25L) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(advanceMs))
    }

    private fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            drainMain()
            Thread.sleep(10)
        }
        drainMain()
    }

    @Test
    fun `wifi off SOCK_DESTROY EOF then onNetworkLost enters WaitingForNetwork and auto-reconnects preserving DarkTerminalSession`() {
        val createdTransports = CopyOnWriteArrayList<FakeTransport>()
        val bridge = TerminalBridge(
            host = host,
            terminalService = terminalService,
            knownHostRepository = knownHostRepository,
            tabRepository = tabRepository,
            clipboardManager = clipboardManager,
            tabId = "tab-1",
            initialFontSize = 32f,
            transportFactory = { h, b, s, _ ->
                FakeTransport(h, b, s) { t -> t.markConnected() }.also { createdTransports.add(it) }
            },
        ).apply { reconnectDelayOverrideMs = 10L }

        bridge.startConnection()
        waitUntil { bridge.sessionState.value is SessionState.Connected }
        val originalSession = bridge.darkTerminalSession
        assertNotNull(originalSession)
        assertEquals(32f, bridge.fontSize.value, 0.01f)
        assertEquals(1, createdTransports.size)

        // Android SOCK_DESTROY kills socket 66ms BEFORE onNetworkLost fires
        bridge.dispatchDisconnect("Connection closed by remote", DisconnectReason.REMOTE_EOF)
        drainMain()
        assertTrue(bridge.sessionState.value is SessionState.Disconnected)

        // 66ms later: ConnectivityMonitor fires onLost
        isNetworkAvailableFlow.value = false
        currentNetworkInfo = null
        val lostWifi = mock(Network::class.java)
        bridge.onNetworkLost(lostWifi, setOf("192.168.50.58"))
        drainMain()
        assertTrue(bridge.sessionState.value is SessionState.WaitingForNetwork)

        // Wi-Fi comes back -> auto-reconnects cleanly on SAME bridge & SAME DarkTerminalSession
        val restoredWifi = ConnectivityMonitor.NetworkInfo(true, setOf("192.168.50.58"), "867", 1)
        isNetworkAvailableFlow.value = true
        currentNetworkInfo = restoredWifi
        bridge.onNetworkRestored(restoredWifi)

        waitUntil { createdTransports.size == 2 && bridge.sessionState.value is SessionState.Connected }
        assertEquals(SessionState.Connected, bridge.sessionState.value)
        assertSame("DarkTerminalSession must be reused across reconnects", originalSession, bridge.darkTerminalSession)
        assertEquals(32f, bridge.fontSize.value, 0.01f)
        bridge.close()
    }

    @Test
    fun `waiting for network releases connection locks after the limit but still reconnects`() {
        val createdTransports = CopyOnWriteArrayList<FakeTransport>()
        val bridge = TerminalBridge(
            host = host,
            terminalService = terminalService,
            knownHostRepository = knownHostRepository,
            tabRepository = tabRepository,
            clipboardManager = clipboardManager,
            tabId = "tab-lock-limit",
            transportFactory = { h, b, s, _ ->
                FakeTransport(h, b, s) { t -> t.markConnected() }.also { createdTransports.add(it) }
            },
        ).apply {
            reconnectDelayOverrideMs = 10L
            waitingForNetworkLockLimitOverrideMs = 200L
        }

        bridge.startConnection()
        waitUntil { bridge.sessionState.value is SessionState.Connected }

        bridge.dispatchDisconnect("Connection closed by remote", DisconnectReason.REMOTE_EOF)
        isNetworkAvailableFlow.value = false
        currentNetworkInfo = null
        bridge.onNetworkLost(mock(Network::class.java), setOf("192.168.50.58"))
        drainMain()
        assertTrue(bridge.sessionState.value is SessionState.WaitingForNetwork)
        assertTrue(bridge.needsActiveLocks())

        // Still no network after the limit: keep waiting, but stop keeping the phone awake
        drainMain(300L)
        assertTrue(bridge.sessionState.value is SessionState.WaitingForNetwork)
        assertFalse(bridge.needsActiveLocks())
        verify(terminalService).onBridgeLocksNoLongerNeeded(bridge)

        // The network comes back -> reconnects and needs the locks again
        val restoredWifi = ConnectivityMonitor.NetworkInfo(true, setOf("192.168.50.58"), "867", 1)
        isNetworkAvailableFlow.value = true
        currentNetworkInfo = restoredWifi
        bridge.onNetworkRestored(restoredWifi)

        waitUntil { createdTransports.size == 2 && bridge.sessionState.value is SessionState.Connected }
        assertEquals(SessionState.Connected, bridge.sessionState.value)
        assertTrue(bridge.needsActiveLocks())
        bridge.close()
    }

    @Test
    fun `stalled 4G auto-reconnect aborts immediately when Wi-Fi arrives`() {
        val createdTransports = CopyOnWriteArrayList<FakeTransport>()
        val secondConnectStarted = CountDownLatch(1)
        val secondConnectHold = CountDownLatch(1)
        var attemptCount = 0

        val bridge = TerminalBridge(
            host = host,
            terminalService = terminalService,
            knownHostRepository = knownHostRepository,
            tabRepository = tabRepository,
            clipboardManager = clipboardManager,
            tabId = "tab-4g",
            transportFactory = { h, b, s, _ ->
                val idx = ++attemptCount
                FakeTransport(h, b, s) { t ->
                    when (idx) {
                        1 -> t.markConnected()
                        2 -> {
                            // Simulates 30s hang connecting to LAN IP over 4G
                            secondConnectStarted.countDown()
                            secondConnectHold.await(5, TimeUnit.SECONDS)
                        }
                        else -> t.markConnected()
                    }
                }.also { createdTransports.add(it) }
            },
        ).apply { reconnectDelayOverrideMs = 10L }

        bridge.startConnection()
        waitUntil { bridge.sessionState.value is SessionState.Connected }

        // Wi-Fi turns off -> SOCK_DESTROY + onLost
        bridge.dispatchDisconnect("Connection closed by remote", DisconnectReason.REMOTE_EOF)
        isNetworkAvailableFlow.value = false
        currentNetworkInfo = null
        bridge.onNetworkLost(mock(Network::class.java), setOf("192.168.50.58"))
        drainMain()
        assertTrue(bridge.sessionState.value is SessionState.WaitingForNetwork)

        // Phone falls back to 4G (netId=866) -> transport #2 hangs on LAN IP
        val cellular = ConnectivityMonitor.NetworkInfo(true, setOf("10.17.171.211"), "866", 0)
        isNetworkAvailableFlow.value = true
        currentNetworkInfo = cellular
        bridge.onNetworkRestored(cellular)

        waitUntil { secondConnectStarted.count == 0L }
        assertEquals(0L, secondConnectStarted.count)
        assertEquals(2, createdTransports.size)
        assertTrue(bridge.sessionState.value is SessionState.Reconnecting)

        // Wi-Fi (netId=867) returns while 4G transport #2 is still stalled!
        val wifi = ConnectivityMonitor.NetworkInfo(true, setOf("192.168.50.58"), "867", 1)
        currentNetworkInfo = wifi
        bridge.onNetworkRestored(wifi)

        waitUntil {
            createdTransports.size == 3 &&
                bridge.sessionState.value is SessionState.Connected &&
                createdTransports[1].closed.get()
        }
        assertTrue("Doomed 4G transport must be closed immediately", createdTransports[1].closed.get())
        assertEquals(SessionState.Connected, bridge.sessionState.value)

        secondConnectHold.countDown()
        bridge.close()
    }

    @Test
    fun `exhausting retries on 4G transitions to Disconnected but still auto-reconnects when Wi-Fi arrives`() {
        val createdTransports = CopyOnWriteArrayList<FakeTransport>()
        var attemptCount = 0

        val bridge = TerminalBridge(
            host = host,
            terminalService = terminalService,
            knownHostRepository = knownHostRepository,
            tabRepository = tabRepository,
            clipboardManager = clipboardManager,
            tabId = "tab-exhaust",
            transportFactory = { h, b, s, _ ->
                val idx = ++attemptCount
                FakeTransport(h, b, s) { t ->
                    when (idx) {
                        1 -> t.markConnected()
                        2, 3, 4 -> throw IOException("No route to host")
                        else -> t.markConnected()
                    }
                }.also { createdTransports.add(it) }
            },
        ).apply { reconnectDelayOverrideMs = 10L }

        bridge.startConnection()
        waitUntil { bridge.sessionState.value is SessionState.Connected }

        // Drop Wi-Fi -> fall back to 4G (netId=866)
        bridge.dispatchDisconnect("Connection closed by remote", DisconnectReason.REMOTE_EOF)
        isNetworkAvailableFlow.value = false
        currentNetworkInfo = null
        bridge.onNetworkLost(mock(Network::class.java), setOf("192.168.50.58"))
        drainMain()

        val cellular = ConnectivityMonitor.NetworkInfo(true, setOf("10.17.171.211"), "866", 0)
        isNetworkAvailableFlow.value = true
        currentNetworkInfo = cellular
        bridge.onNetworkRestored(cellular)

        // All 3 retries fail on 4G -> stops spinning in Disconnected state
        waitUntil { createdTransports.size == 4 && bridge.sessionState.value is SessionState.Disconnected }
        assertTrue(bridge.sessionState.value is SessionState.Disconnected)

        // Later Wi-Fi (netId=867) returns -> automatically reconnects!
        val wifi = ConnectivityMonitor.NetworkInfo(true, setOf("192.168.50.58"), "867", 1)
        currentNetworkInfo = wifi
        bridge.onNetworkRestored(wifi)

        waitUntil { createdTransports.size == 5 && bridge.sessionState.value is SessionState.Connected }
        assertEquals(SessionState.Connected, bridge.sessionState.value)
        bridge.close()
    }

    @Test
    fun `normal shell exit without network loss stays Disconnected and does not auto-reconnect`() {
        val createdTransports = CopyOnWriteArrayList<FakeTransport>()
        val bridge = TerminalBridge(
            host = host,
            terminalService = terminalService,
            knownHostRepository = knownHostRepository,
            tabRepository = tabRepository,
            clipboardManager = clipboardManager,
            tabId = "tab-exit",
            transportFactory = { h, b, s, _ ->
                FakeTransport(h, b, s) { t -> t.markConnected() }.also { createdTransports.add(it) }
            },
        ).apply { reconnectDelayOverrideMs = 10L }

        bridge.startConnection()
        waitUntil { bridge.sessionState.value is SessionState.Connected }

        // User typed `exit` while network stayed up
        bridge.dispatchDisconnect("Connection closed by remote", DisconnectReason.REMOTE_EOF)
        drainMain(50L)

        assertTrue(bridge.sessionState.value is SessionState.Disconnected)
        assertEquals(1, createdTransports.size)
        bridge.close()
    }

    @Test
    fun `ConsoleViewModel re-attaches to existing reconnecting bridge across tab swipes without disrupting it`() {
        val hostRepository = mock(HostRepository::class.java)
        runBlocking { `when`(hostRepository.getHostById(host.id)).thenReturn(host) }

        val createdTransports = CopyOnWriteArrayList<FakeTransport>()
        val bridge = TerminalBridge(
            host = host,
            terminalService = terminalService,
            knownHostRepository = knownHostRepository,
            tabRepository = tabRepository,
            clipboardManager = clipboardManager,
            tabId = "tab-swipe",
            transportFactory = { h, b, s, _ ->
                FakeTransport(h, b, s) { t -> t.markConnected() }.also { createdTransports.add(it) }
            },
        ).apply { reconnectDelayOverrideMs = 10L }

        val bridgesFlow = MutableStateFlow(listOf(bridge))
        `when`(terminalService.bridges).thenReturn(bridgesFlow)

        bridge.startConnection()
        waitUntil { bridge.sessionState.value is SessionState.Connected }

        val vm = ConsoleViewModel(app, hostRepository)
        vm.setTerminalService(terminalService)
        vm.connect(host.id, "tab-swipe")
        waitUntil { vm.sessionState.value is SessionState.Connected }

        // Wi-Fi drops while user swipes away from tab
        vm.detachFromBridge()
        bridge.dispatchDisconnect("Connection closed by remote", DisconnectReason.REMOTE_EOF)
        isNetworkAvailableFlow.value = false
        currentNetworkInfo = null
        bridge.onNetworkLost(mock(Network::class.java), setOf("192.168.50.58"))
        drainMain()
        assertTrue(bridge.sessionState.value is SessionState.WaitingForNetwork)

        // User swipes back -> ConsoleViewModel re-attaches and immediately sees WaitingForNetwork
        vm.connect(host.id, "tab-swipe")
        waitUntil { vm.sessionState.value is SessionState.WaitingForNetwork }
        assertTrue(vm.sessionState.value is SessionState.WaitingForNetwork)

        // Wi-Fi returns -> bridge auto-reconnects and ViewModel observes Connected
        val wifi = ConnectivityMonitor.NetworkInfo(true, setOf("192.168.50.58"), "868", 1)
        isNetworkAvailableFlow.value = true
        currentNetworkInfo = wifi
        bridge.onNetworkRestored(wifi)

        waitUntil { vm.sessionState.value is SessionState.Connected }
        assertEquals(2, createdTransports.size)
        assertFalse(vm.isDisconnected.value)
        bridge.close()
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

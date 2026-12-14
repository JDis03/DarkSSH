package com.darkssh.client.service

import android.content.ClipboardManager
import android.net.Network
import android.os.Looper
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.data.repository.TabRepository
import com.darkssh.client.transport.AbsTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class TerminalBridgeNetworkTest {
    private val host = Host(
        id = 1L,
        nickname = "test-host",
        hostname = "192.168.1.100",
        username = "dark",
        port = 22,
    )
    private val terminalService = mock(TerminalService::class.java)
    private val knownHostRepository = mock(KnownHostRepository::class.java)
    private val tabRepository = mock(TabRepository::class.java)
    private val clipboardManager = mock(ClipboardManager::class.java)

    private fun createBridge(): TerminalBridge = TerminalBridge(
        host = host,
        terminalService = terminalService,
        knownHostRepository = knownHostRepository,
        tabRepository = tabRepository,
        clipboardManager = clipboardManager,
        tabId = "tab-net-1",
    )

    @Test
    fun `captureNetworkState captures network ID and IP addresses`() {
        val bridge = createBridge()
        val info = ConnectivityMonitor.NetworkInfo(
            isConnected = true,
            ipAddresses = setOf("192.168.1.50"),
            networkId = "100",
            networkType = 1,
        )

        bridge.captureNetworkState(info)
        assertFalse(bridge.inGracePeriodFlow.value)
    }

    @Test
    fun `onNetworkLost for unrelated network leaves bridge unaffected`() {
        val bridge = createBridge()
        val info = ConnectivityMonitor.NetworkInfo(
            isConnected = true,
            ipAddresses = setOf("192.168.1.50"),
            networkId = "100",
            networkType = 1,
        )
        bridge.captureNetworkState(info)

        val unrelatedNetwork = mock(Network::class.java)
        bridge.onNetworkLost(unrelatedNetwork, setOf("10.0.0.5"))

        assertFalse(bridge.inGracePeriodFlow.value)
        assertNull(bridge.networkStatusMessage.value)
        assertFalse(bridge.isDisconnected.value)
    }

    @Test
    fun `onNetworkLost for affected network enters grace period`() {
        val bridge = createBridge()
        val info = ConnectivityMonitor.NetworkInfo(
            isConnected = true,
            ipAddresses = setOf("192.168.1.50"),
            networkId = "100",
            networkType = 1,
        )
        bridge.captureNetworkState(info)

        val lostNetwork = mock(Network::class.java)
        bridge.onNetworkLost(lostNetwork, setOf("192.168.1.50"))

        assertTrue(bridge.inGracePeriodFlow.value)
        assertNotNull(bridge.networkStatusMessage.value)
        assertFalse(bridge.isDisconnected.value)
    }

    @Test
    fun `onNetworkRestored with same IP cancels grace period and resumes`() {
        val bridge = createBridge()
        val info = ConnectivityMonitor.NetworkInfo(
            isConnected = true,
            ipAddresses = setOf("192.168.1.50"),
            networkId = "100",
            networkType = 1,
        )
        bridge.captureNetworkState(info)

        val lostNetwork = mock(Network::class.java)
        bridge.onNetworkLost(lostNetwork, setOf("192.168.1.50"))
        assertTrue(bridge.inGracePeriodFlow.value)

        val restoredInfo = ConnectivityMonitor.NetworkInfo(
            isConnected = true,
            ipAddresses = setOf("192.168.1.50"),
            networkId = "101",
            networkType = 1,
        )
        bridge.onNetworkRestored(restoredInfo)

        assertFalse(bridge.inGracePeriodFlow.value)
        assertNull(bridge.networkStatusMessage.value)
        assertFalse(bridge.isDisconnected.value)
    }

    @Test
    fun `onNetworkRestored with changed IP immediately disconnects with NETWORK_LOST`() {
        val bridge = createBridge()
        val info = ConnectivityMonitor.NetworkInfo(
            isConnected = true,
            ipAddresses = setOf("192.168.1.50"),
            networkId = "100",
            networkType = 1,
        )
        bridge.captureNetworkState(info)

        val lostNetwork = mock(Network::class.java)
        bridge.onNetworkLost(lostNetwork, setOf("192.168.1.50"))
        assertTrue(bridge.inGracePeriodFlow.value)

        val changedIpInfo = ConnectivityMonitor.NetworkInfo(
            isConnected = true,
            ipAddresses = setOf("172.20.10.2"),
            networkId = "102",
            networkType = 0, // Cellular
        )
        bridge.onNetworkRestored(changedIpInfo)

        assertFalse(bridge.inGracePeriodFlow.value)
        assertTrue(bridge.isDisconnected.value)
        assertEquals(DisconnectReason.NETWORK_LOST, bridge.disconnectReason.value)
        verify(terminalService, times(1)).onBridgeDisconnected(bridge, DisconnectReason.NETWORK_LOST)
    }

    @Test
    fun `onNetworkRestored with empty IPs waits in grace period instead of false IP-changed disconnect`() {
        val bridge = createBridge()
        val info = ConnectivityMonitor.NetworkInfo(
            isConnected = true,
            ipAddresses = setOf("192.168.1.50"),
            networkId = "100",
            networkType = 1,
        )
        bridge.captureNetworkState(info)

        val lostNetwork = mock(Network::class.java)
        bridge.onNetworkLost(lostNetwork, setOf("192.168.1.50"))
        assertTrue(bridge.inGracePeriodFlow.value)

        // Restore with empty IPs must NOT disconnect
        bridge.onNetworkRestored(
            ConnectivityMonitor.NetworkInfo(
                isConnected = true,
                ipAddresses = emptySet(),
                networkId = "101",
                networkType = 1,
            ),
        )
        assertTrue(bridge.inGracePeriodFlow.value)
        assertFalse(bridge.isDisconnected.value)

        // Subsequent restore with matching IP resumes cleanly
        bridge.onNetworkRestored(
            ConnectivityMonitor.NetworkInfo(
                isConnected = true,
                ipAddresses = setOf("192.168.1.50"),
                networkId = "101",
                networkType = 1,
            ),
        )
        assertFalse(bridge.inGracePeriodFlow.value)
        assertNull(bridge.networkStatusMessage.value)
        assertFalse(bridge.isDisconnected.value)
    }

    @Test
    fun `onNetworkLost when active network already shares IP skips grace period`() {
        val monitor = mock(ConnectivityMonitor::class.java)
        `when`(terminalService.connectivityMonitor).thenReturn(monitor)
        `when`(monitor.getCurrentNetworkInfo()).thenReturn(
            ConnectivityMonitor.NetworkInfo(
                isConnected = true,
                ipAddresses = setOf("192.168.1.50"),
                networkId = "101",
                networkType = 1,
            ),
        )

        val bridge = createBridge()
        bridge.captureNetworkState(
            ConnectivityMonitor.NetworkInfo(
                isConnected = true,
                ipAddresses = setOf("192.168.1.50"),
                networkId = "100",
                networkType = 1,
            ),
        )

        val lostNetwork = mock(Network::class.java)
        bridge.onNetworkLost(lostNetwork, setOf("192.168.1.50"))

        assertFalse(bridge.inGracePeriodFlow.value)
        assertNull(bridge.networkStatusMessage.value)
        assertFalse(bridge.isDisconnected.value)
    }

    @Test
    fun `dispatchDisconnect during grace period maps UNKNOWN reason to NETWORK_LOST and clears message`() {
        val bridge = createBridge()
        bridge.captureNetworkState(
            ConnectivityMonitor.NetworkInfo(
                isConnected = true,
                ipAddresses = setOf("192.168.1.50"),
                networkId = "100",
                networkType = 1,
            ),
        )

        val lostNetwork = mock(Network::class.java)
        bridge.onNetworkLost(lostNetwork, setOf("192.168.1.50"))
        assertTrue(bridge.inGracePeriodFlow.value)
        assertNotNull(bridge.networkStatusMessage.value)

        bridge.dispatchDisconnect("Socket closed", DisconnectReason.UNKNOWN)

        assertFalse(bridge.inGracePeriodFlow.value)
        assertNull(bridge.networkStatusMessage.value)
        assertTrue(bridge.isDisconnected.value)
        assertEquals(DisconnectReason.NETWORK_LOST, bridge.disconnectReason.value)
        verify(terminalService, times(1)).onBridgeDisconnected(bridge, DisconnectReason.NETWORK_LOST)
    }

    @Test
    fun `onNetworkRestored with same IP disconnects when post-restore probe reports dead socket`() {
        val bridge = createBridge()
        val deadTransport = object : AbsTransport(host, bridge, terminalService) {
            override fun connect() = Unit
            override fun read(): Int = -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
            override fun write(buffer: ByteArray) = Unit
            override fun flush() = Unit
            override fun close() = Unit
            override fun isConnected(): Boolean = true
            override fun isSessionOpen(): Boolean = true
            override fun setDimensions(cols: Int, rows: Int, width: Int, height: Int) = Unit
            override fun getNamespace(): String = "ssh://192.168.1.100:22"
            override suspend fun probeConnection(timeoutMs: Long): Boolean = false
        }
        bridge.attachTransportForTest(deadTransport, connected = true)
        bridge.captureNetworkState(
            ConnectivityMonitor.NetworkInfo(
                isConnected = true,
                ipAddresses = setOf("192.168.1.50"),
                networkId = "100",
                networkType = 1,
            ),
        )

        val lostNetwork = mock(Network::class.java)
        bridge.onNetworkLost(lostNetwork, setOf("192.168.1.50"))
        assertTrue(bridge.inGracePeriodFlow.value)

        bridge.onNetworkRestored(
            ConnectivityMonitor.NetworkInfo(
                isConnected = true,
                ipAddresses = setOf("192.168.1.50"),
                networkId = "101",
                networkType = 1,
            ),
        )

        val deadline = System.currentTimeMillis() + 3_000L
        while (!bridge.isDisconnected.value && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }

        assertTrue(bridge.isDisconnected.value)
        assertEquals(DisconnectReason.NETWORK_LOST, bridge.disconnectReason.value)
        verify(terminalService, times(1)).onBridgeDisconnected(bridge, DisconnectReason.NETWORK_LOST)
        bridge.close()
    }

    @Test
    fun `onNetworkRestored with same IP stays connected when post-restore probe succeeds`() {
        val bridge = createBridge()
        var probed = false
        val aliveTransport = object : AbsTransport(host, bridge, terminalService) {
            override fun connect() = Unit
            override fun read(): Int = -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
            override fun write(buffer: ByteArray) = Unit
            override fun flush() = Unit
            override fun close() = Unit
            override fun isConnected(): Boolean = true
            override fun isSessionOpen(): Boolean = true
            override fun setDimensions(cols: Int, rows: Int, width: Int, height: Int) = Unit
            override fun getNamespace(): String = "ssh://192.168.1.100:22"
            override suspend fun probeConnection(timeoutMs: Long): Boolean {
                probed = true
                return true
            }
        }
        bridge.attachTransportForTest(aliveTransport, connected = true)
        bridge.captureNetworkState(
            ConnectivityMonitor.NetworkInfo(
                isConnected = true,
                ipAddresses = setOf("192.168.1.50"),
                networkId = "100",
                networkType = 1,
            ),
        )

        val lostNetwork = mock(Network::class.java)
        bridge.onNetworkLost(lostNetwork, setOf("192.168.1.50"))
        bridge.onNetworkRestored(
            ConnectivityMonitor.NetworkInfo(
                isConnected = true,
                ipAddresses = setOf("192.168.1.50"),
                networkId = "101",
                networkType = 1,
            ),
        )

        val deadline = System.currentTimeMillis() + 3_000L
        while (!probed && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        Thread.sleep(50)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(probed)
        assertFalse(bridge.isDisconnected.value)
        assertNull(bridge.networkStatusMessage.value)
        bridge.close()
    }
}

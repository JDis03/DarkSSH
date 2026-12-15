package com.darkssh.client.service

import android.content.ClipboardManager
import android.os.Looper
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.data.repository.TabRepository
import com.darkssh.client.transport.AbsTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * bug-029: the terminal must exist and be observable while the first connection is made, so
 * the view can report its size before the PTY is requested, and a new tab should start from
 * the last measured size rather than 80x24.
 */
@RunWith(RobolectricTestRunner::class)
class TerminalBridgeViewportTest {
    private lateinit var terminalService: TerminalService
    private lateinit var connectivityMonitor: ConnectivityMonitor

    private val host = Host(
        id = 7L,
        nickname = "viewport",
        hostname = "192.168.50.152",
        username = "dark",
        port = 22,
    )

    /** A transport that never finishes connecting, like a slow SSH handshake. */
    private class PendingTransport(
        host: Host,
        bridge: TerminalBridge,
        service: TerminalService,
    ) : AbsTransport(host, bridge, service) {
        private val released = CountDownLatch(1)

        override fun connect() = Unit

        override fun read(): Int {
            released.await(5, TimeUnit.SECONDS)
            return -1
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            released.await(5, TimeUnit.SECONDS)
            return -1
        }

        override fun write(buffer: ByteArray) = Unit
        override fun flush() = Unit
        override fun close() = released.countDown()
        override fun isConnected(): Boolean = false
        override fun isSessionOpen(): Boolean = false
        override fun setDimensions(cols: Int, rows: Int, width: Int, height: Int) = Unit
        override fun getNamespace(): String = "ssh://${host.hostname}:${host.port}"
    }

    @Before
    fun setUp() {
        TerminalBridge.lastViewportSize = null
        terminalService = mock(TerminalService::class.java)
        connectivityMonitor = mock(ConnectivityMonitor::class.java)
        `when`(terminalService.isNetworkAvailable).thenReturn(MutableStateFlow(true))
        `when`(terminalService.connectivityMonitor).thenReturn(connectivityMonitor)
        `when`(connectivityMonitor.getCurrentNetworkInfo())
            .thenReturn(ConnectivityMonitor.NetworkInfo(true, setOf("192.168.50.58"), "854", 1))
    }

    @After
    fun tearDown() {
        TerminalBridge.lastViewportSize = null
    }

    private fun newBridge(fontSize: Float = 14f) = TerminalBridge(
        host = host,
        terminalService = terminalService,
        knownHostRepository = mock(KnownHostRepository::class.java),
        tabRepository = mock(TabRepository::class.java),
        clipboardManager = mock(ClipboardManager::class.java),
        tabId = "tab-viewport",
        initialFontSize = fontSize,
        transportFactory = { h, b, s, _ -> PendingTransport(h, b, s) },
    )

    private fun drainMain() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
    }

    @Test
    fun `terminal session is published as soon as startConnection runs on the main thread`() {
        val bridge = newBridge()
        assertNull(bridge.darkTerminalSessionFlow.value)

        bridge.startConnection()

        // No looper drain: the screen composes right after openConnection returns.
        assertNotNull(bridge.darkTerminalSessionFlow.value)
        assertEquals(SessionState.Connecting, bridge.sessionState.value)
        assertTrue(bridge.darkTerminalSession === bridge.darkTerminalSessionFlow.value)

        bridge.close()
        drainMain()
        assertNull(bridge.darkTerminalSessionFlow.value)
    }

    @Test
    fun `new bridge starts from the last viewport measured at the same font size`() {
        TerminalBridge.lastViewportSize = TerminalBridge.ViewportSize(132, 41, 32f)

        val bridge = newBridge(fontSize = 32f)

        assertEquals(132, bridge.columns)
        assertEquals(41, bridge.rows)
        bridge.close()
    }

    @Test
    fun `last viewport is ignored when the font size differs`() {
        TerminalBridge.lastViewportSize = TerminalBridge.ViewportSize(132, 41, 32f)

        val bridge = newBridge(fontSize = 14f)

        assertEquals(80, bridge.columns)
        assertEquals(24, bridge.rows)
        bridge.close()
    }

    @Test
    fun `a reported size is remembered for the next tab`() {
        val first = newBridge(fontSize = 20f)
        first.onTerminalSizeChanged(100, 30, 10, 20)
        first.close()

        val second = newBridge(fontSize = 20f)
        assertEquals(100, second.columns)
        assertEquals(30, second.rows)
        second.close()
    }

    @Test
    fun `awaitTerminalSize times out when no size is reported`() {
        val bridge = newBridge()
        val started = System.nanoTime()

        val known = runBlocking { bridge.awaitTerminalSize(150L) }

        val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertFalse(known)
        assertTrue("waited $waitedMs ms", waitedMs >= 100L)
        bridge.close()
    }

    @Test
    fun `awaitTerminalSize returns at once after the view reports its size`() {
        val bridge = newBridge()
        bridge.onTerminalSizeChanged(120, 40, 10, 20)
        val started = System.nanoTime()

        val known = runBlocking { bridge.awaitTerminalSize(5_000L) }

        val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(known)
        assertTrue("waited $waitedMs ms", waitedMs < 1_000L)
        assertEquals(120, bridge.columns)
        bridge.close()
    }
}

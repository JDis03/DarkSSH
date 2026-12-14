package com.darkssh.client.service

import android.content.ClipboardManager
import android.os.Looper
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.data.repository.TabRepository
import com.darkssh.client.transport.AbsTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class TerminalBridgeDisconnectTest {
    private val host = Host(
        id = 1L,
        nickname = "test-host",
        hostname = "127.0.0.1",
        username = "root",
        port = 22,
    )
    private val terminalService = mock(TerminalService::class.java)
    private val knownHostRepository = mock(KnownHostRepository::class.java)
    private val tabRepository = mock(TabRepository::class.java)
    private val clipboardManager = mock(ClipboardManager::class.java)

    @Test
    fun `dispatchDisconnect is idempotent and fires onBridgeDisconnected only once`() {
        val bridge = TerminalBridge(
            host = host,
            terminalService = terminalService,
            knownHostRepository = knownHostRepository,
            tabRepository = tabRepository,
            clipboardManager = clipboardManager,
            tabId = "tab-123",
        )

        bridge.dispatchDisconnect("First error", DisconnectReason.UNKNOWN)
        bridge.dispatchDisconnect("Second error", DisconnectReason.UNKNOWN)

        assertTrue(bridge.isDisconnected.value)
        assertEquals("First error", bridge.disconnectMessage.value)
        verify(terminalService, times(1)).onBridgeDisconnected(bridge, DisconnectReason.UNKNOWN)
    }

    @Test
    fun `concurrent dispatchDisconnect calls fire onBridgeDisconnected only once`() {
        val bridge = TerminalBridge(
            host = host,
            terminalService = terminalService,
            knownHostRepository = knownHostRepository,
            tabRepository = tabRepository,
            clipboardManager = clipboardManager,
            tabId = "tab-race",
        )
        val startGate = CountDownLatch(1)
        val done = CountDownLatch(8)
        repeat(8) { idx ->
            Thread {
                startGate.await()
                bridge.dispatchDisconnect("Error $idx", DisconnectReason.IO_ERROR)
                done.countDown()
            }.start()
        }
        startGate.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        // Reports from other threads are handled on the main thread, in order.
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(bridge.isDisconnected.value)
        verify(terminalService, times(1)).onBridgeDisconnected(bridge, DisconnectReason.IO_ERROR)
    }

    @Test
    fun `write IOException in transport processor dispatches IO_ERROR disconnect instead of swallowing`() {
        val bridge = TerminalBridge(
            host = host,
            terminalService = terminalService,
            knownHostRepository = knownHostRepository,
            tabRepository = tabRepository,
            clipboardManager = clipboardManager,
            tabId = "tab-write-fail",
        )
        val failingTransport = object : AbsTransport(host, bridge, terminalService) {
            override fun connect() = Unit
            override fun read(): Int = -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
            override fun write(buffer: ByteArray) {
                throw IOException("Broken pipe")
            }
            override fun flush() = Unit
            override fun close() = Unit
            override fun isConnected(): Boolean = true
            override fun isSessionOpen(): Boolean = true
            override fun setDimensions(cols: Int, rows: Int, width: Int, height: Int) = Unit
            override fun getNamespace(): String = "ssh://127.0.0.1:22"
        }

        bridge.attachTransportForTest(failingTransport, connected = true, startProcessor = true)
        bridge.write("ls\n".toByteArray())

        val deadline = System.currentTimeMillis() + 3_000L
        while (!bridge.isDisconnected.value && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }

        assertTrue(bridge.isDisconnected.value)
        assertEquals(DisconnectReason.IO_ERROR, bridge.disconnectReason.value)
        assertEquals("Broken pipe", bridge.disconnectMessage.value)
        verify(terminalService, times(1)).onBridgeDisconnected(bridge, DisconnectReason.IO_ERROR)
        bridge.close()
    }

    @Test
    fun `dispatchDisconnect is ignored if bridge already closed`() {
        val bridge = TerminalBridge(
            host = host,
            terminalService = terminalService,
            knownHostRepository = knownHostRepository,
            tabRepository = tabRepository,
            clipboardManager = clipboardManager,
            tabId = "tab-123",
        )

        bridge.close()
        bridge.dispatchDisconnect("Should be ignored", DisconnectReason.UNKNOWN)

        // onBridgeDisconnected should NOT be called from dispatchDisconnect after close()
        verify(terminalService, times(0)).onBridgeDisconnected(bridge, DisconnectReason.UNKNOWN)
    }
}

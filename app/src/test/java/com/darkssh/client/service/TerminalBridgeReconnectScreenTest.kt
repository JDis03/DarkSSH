package com.darkssh.client.service

import android.content.ClipboardManager
import android.os.Looper
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.data.repository.TabRepository
import com.darkssh.client.transport.AbsTransport
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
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
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * bug-031: a reconnect keeps the old screen, so the new shell must not inherit the cursor
 * column, alternate screen or modes that the lost shell left behind.
 */
@RunWith(RobolectricTestRunner::class)
class TerminalBridgeReconnectScreenTest {
    private lateinit var terminalService: TerminalService
    private val transports = CopyOnWriteArrayList<FakeTransport>()

    private class FakeTransport(
        host: Host,
        bridge: TerminalBridge,
        service: TerminalService,
    ) : AbsTransport(host, bridge, service) {
        private val released = CountDownLatch(1)

        override fun connect() = bridge.onConnected()

        override fun read(): Int = -1

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            released.await(10, TimeUnit.SECONDS)
            return -1
        }

        override fun write(buffer: ByteArray) = Unit
        override fun flush() = Unit
        override fun close() = released.countDown()
        override fun isConnected(): Boolean = true
        override fun isSessionOpen(): Boolean = true
        override fun setDimensions(cols: Int, rows: Int, width: Int, height: Int) = Unit
        override fun getNamespace(): String = "ssh://test"
    }

    @Before
    fun setUp() {
        TerminalBridge.lastViewportSize = null
        val monitor = mock(ConnectivityMonitor::class.java)
        terminalService = mock(TerminalService::class.java)
        `when`(terminalService.isNetworkAvailable).thenReturn(MutableStateFlow(true))
        `when`(terminalService.connectivityMonitor).thenReturn(monitor)
        `when`(monitor.getCurrentNetworkInfo())
            .thenReturn(ConnectivityMonitor.NetworkInfo(true, setOf("192.168.50.58"), "1", 1))
    }

    @After
    fun tearDown() {
        TerminalBridge.lastViewportSize = null
    }

    private fun waitUntil(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!predicate() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            Thread.sleep(5)
        }
        assertTrue("condition not reached", predicate())
    }

    private fun connectedBridge(): TerminalBridge {
        val bridge =
            TerminalBridge(
                host = Host(id = 1L, nickname = "h", hostname = "h", username = "u", port = 22),
                terminalService = terminalService,
                knownHostRepository = mock(KnownHostRepository::class.java),
                tabRepository = mock(TabRepository::class.java),
                clipboardManager = mock(ClipboardManager::class.java),
                tabId = "tab",
                transportFactory = { h, b, s, _ -> FakeTransport(h, b, s).also { transports.add(it) } },
            )
        bridge.startConnection()
        bridge.darkTerminalSession!!.updateSize(COLUMNS, 32, 22, 45)
        waitUntil { bridge.sessionState.value is SessionState.Connected }
        return bridge
    }

    private fun TerminalBridge.receive(text: String) {
        onRelayData(text.toByteArray())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
    }

    private fun TerminalBridge.dropAndReconnect() {
        val before = transports.size
        dispatchDisconnect("lost", DisconnectReason.REMOTE_EOF)
        waitUntil { sessionState.value is SessionState.Disconnected }
        reconnect()
        waitUntil { transports.size == before + 1 && sessionState.value is SessionState.Connected }
    }

    private fun TerminalBridge.screenText() = terminalEmulator!!.screen.transcriptText.trim()

    @Test
    fun `reconnecting behind an old prompt does not leave the zsh percent mark`() {
        val bridge = connectedBridge()
        bridge.receive(ZSH_START)
        assertEquals("Arch%", bridge.screenText())

        bridge.dropAndReconnect()
        bridge.receive(ZSH_START)

        assertEquals(listOf("Arch%", "Arch%"), bridge.screenText().lines().map { it.trim() })
        bridge.close()
    }

    @Test
    fun `repeated reconnects at an empty line do not add blank lines`() {
        val bridge = connectedBridge()
        bridge.receive("bye\r\n")
        bridge.dropAndReconnect()
        bridge.dropAndReconnect()
        bridge.receive(ZSH_START)

        assertEquals(listOf("bye", "Arch%"), bridge.screenText().lines().map { it.trim() })
        bridge.close()
    }

    @Test
    fun `a TUI cut by the drop does not leave its screen or mouse mode to the new shell`() {
        val bridge = connectedBridge()
        bridge.receive("Arch% tui\u001b[?1049h\u001b[?1002h\u001b[?1006h\u001b[?25l\u001b[5;10HTUI")
        assertTrue(bridge.terminalEmulator!!.isAlternateBufferActive)

        bridge.dropAndReconnect()
        bridge.receive(ZSH_START)

        val emulator = bridge.terminalEmulator!!
        assertFalse(emulator.isAlternateBufferActive)
        assertFalse(emulator.isMouseTrackingActive)
        assertTrue(emulator.isCursorEnabled)
        assertEquals(listOf("Arch% tui", "Arch%"), bridge.screenText().lines().map { it.trim() })
        bridge.close()
    }

    @Test
    fun `an escape sequence cut in half does not swallow the new prompt`() {
        val bridge = connectedBridge()
        bridge.receive("old\u001b]0;half a title")

        bridge.dropAndReconnect()
        bridge.receive(ZSH_START)

        assertEquals(listOf("old", "Arch%"), bridge.screenText().lines().map { it.trim() })
        bridge.close()
    }

    private companion object {
        const val COLUMNS = 58

        /** What zsh 5.9 really writes at startup on a 58-column PTY (PROMPT_SP, then the prompt). */
        val ZSH_START =
            "\u001b[1m\u001b[7m%\u001b[27m\u001b[1m\u001b[0m" + " ".repeat(COLUMNS - 1) +
                "\r \r\r\r\u001b[0m\u001b[27m\u001b[24m\u001b[JArch% \u001b[K\u001b[?2004h"
    }
}

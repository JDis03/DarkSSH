package com.darkssh.client.terminal

import android.os.Looper
import com.darkssh.client.terminal.emulator.TerminalSession
import com.darkssh.client.terminal.emulator.TerminalSessionClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class DarkTerminalSessionTest {
    private class RecordingClient : TerminalSessionClient {
        val textChanges = AtomicInteger(0)
        val calledOffMainThread = AtomicBoolean(false)

        override fun onTextChanged(changedSession: TerminalSession) {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                calledOffMainThread.set(true)
            }
            textChanges.incrementAndGet()
        }

        override fun onTitleChanged(changedSession: TerminalSession) = Unit
        override fun onSessionFinished(finishedSession: TerminalSession) = Unit
        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) = Unit
        override fun onPasteTextFromClipboard(session: TerminalSession?) = Unit
        override fun onBell(session: TerminalSession) = Unit
        override fun onColorsChanged(session: TerminalSession) = Unit
        override fun onTerminalCursorStateChange(state: Boolean) = Unit
        override fun onTerminalSizeChanged(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit
        override fun setTerminalShellPid(session: TerminalSession, pid: Int) = Unit
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) = Unit
        override fun logWarn(tag: String?, message: String?) = Unit
        override fun logInfo(tag: String?, message: String?) = Unit
        override fun logDebug(tag: String?, message: String?) = Unit
        override fun logVerbose(tag: String?, message: String?) = Unit
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Unit
        override fun logStackTrace(tag: String?, e: Exception?) = Unit
    }

    @Test
    fun `bytes appended before emulator initialization are preserved in order once updateSize runs`() {
        val client = RecordingClient()
        val session = DarkTerminalSession(200, client)

        session.append("hello ".toByteArray())
        session.append("world".toByteArray())
        shadowOf(Looper.getMainLooper()).idle()

        // Emulator not created yet, so nothing lost and no callback yet
        assertEquals(0, client.textChanges.get())

        session.updateSize(80, 24, 10, 20)
        val screenText = session.emulator.screen.getTranscriptText().trim()
        assertEquals("hello world", screenText)
        assertTrue(client.textChanges.get() >= 1)
        assertTrue(!client.calledOffMainThread.get())
    }

    @Test
    fun `concurrent background appends during rapid portrait-landscape resizes never throw TerminalBuffer setChar error`() {
        val client = RecordingClient()
        val session = DarkTerminalSession(500, client)
        session.updateSize(64, 59, 20, 40)

        val failure = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)

        // Simulate Relay IO thread streaming ANSI cursor moves and lines while main thread rotates
        val ioThread = Thread {
            try {
                for (i in 0 until 300) {
                    val payload = "\u001b[${(i % 55) + 1};1Hline-$i\r\n".toByteArray()
                    session.append(payload)
                }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                done.countDown()
            }
        }
        ioThread.start()

        val sizes = listOf(138 to 21, 138 to 4, 64 to 59, 64 to 36, 138 to 21)
        for (round in 0 until 40) {
            val (cols, rows) = sizes[round % sizes.size]
            session.updateSize(cols, rows, 20, 40)
            shadowOf(Looper.getMainLooper()).idle()
        }

        assertTrue(done.await(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(null, failure.get())
        assertTrue(!client.calledOffMainThread.get())
        session.finish()
    }
}

package com.darkssh.client.transport

import android.util.Base64
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.service.ConnectFailureException
import com.darkssh.client.service.DisconnectReason
import com.darkssh.client.service.TerminalBridge
import com.darkssh.client.service.TerminalService
import com.darkssh.client.transport.cbssh.DarkSshHostKeyVerifier
import com.darkssh.client.transport.cbssh.TerminalAuthHandler
import com.darkssh.client.transport.cbssh.TerminalOutputStream
import com.darkssh.client.transport.cbssh.withNetworkDeadline
import com.darkssh.client.util.TextSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.PingResult
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshClientConfig
import org.connectbot.sshlib.SshSession
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Experimental cbssh terminal transport, preserving Relay's blocking contract.
 * Opt-in debug builds only; retain SSH/Trilead until Android, MFA and legacy-key
 * compatibility are validated. Errors must never trigger a silent backend fallback.
 */
class CbsshTerminalTransport(
    host: Host,
    bridge: TerminalBridge,
    service: TerminalService,
    private val knownHostRepository: KnownHostRepository,
) : AbsTransport(host, bridge, service) {
    companion object {
        private const val AUTH_TRIES = 20
        private const val SESSION_TIMEOUT_MS = 15_000L
        private const val WRITE_TIMEOUT_MS = 15_000L
        private const val PING_INTERVAL_MS = 25_000L
        private const val PING_TIMEOUT_MS = 10_000L
        private const val MAX_PING_FAILURES = 2

        const val HOST_KEY_CHANGED_MESSAGE =
            "⚠️ The server's host key changed. This can be a man-in-the-middle attack. " +
                "Connection refused and no password was sent. If the server key was rotated " +
                "legitimately, open Edit Host → Forget host key and connect again."

        /**
         * Turns cbssh's [AuthResult.Error] into the failure the bridge acts on. cbssh reports
         * every exception raised during authentication this way, including a dropped socket,
         * so an Error is not a rejection: only a cancelled prompt or an unusable key is final,
         * and anything else is a lost connection that may be retried.
         */
        internal fun authErrorFailure(
            promptCancelled: Boolean,
            message: String,
            cause: Throwable?,
        ): IOException {
            if (promptCancelled) {
                return ConnectFailureException(DisconnectReason.NEEDS_USER, "Authentication cancelled", cause)
            }
            val reason = ConnectFailureException.reasonOf(cause)
            if (reason != null) {
                return ConnectFailureException(reason, cause?.message ?: message, cause)
            }
            return IOException("Connection lost during login: $message", cause)
        }
    }

    // close() cancels pending connect, prompts, reads and writes. Unlike a bare
    // runBlocking {}, each blocking adapter remains a child of this lifecycle.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private val setupComplete = AtomicBoolean(false)
    private val lifecycleLock = Any()
    @Volatile private var connection: SshClient? = null
    @Volatile private var session: SshSession? = null
    @Volatile private var output: TerminalOutputStream? = null
    @Volatile private var connected = false

    /** The current attempt's credential handler; tells a cancelled prompt from other failures. */
    @Volatile private var authHandler: TerminalAuthHandler? = null

    /** Used by OS detection to open a separate exec channel on this connection. */
    fun getConnection(): SshClient? = connection

    override fun connect() {
        try {
            runBlocking(scope.coroutineContext) {
                ensureActive()
                val hostname = TextSanitizer.sanitizeStrict(host.hostname)
                val port = host.port.takeIf { it > 0 } ?: 22
                val prompting = MutableStateFlow(false)
                val verifier = DarkSshHostKeyVerifier(host, knownHostRepository, tag = "TerminalHostKey") { _, fingerprints ->
                    prompting.value = true
                    try {
                        bridge.promptForHostKeyVerification(hostname, port, fingerprints)
                    } finally {
                        prompting.value = false
                    }
                }
                val knownTypes = knownHostRepository.getAllForHost(host.id).mapNotNull { entry ->
                    runCatching {
                        HostKeyPolicy.keyTypeFromBlob(Base64.decode(entry.hostKey, Base64.NO_WRAP))
                    }.getOrNull()
                }
                val client = SshClient(SshClientConfig {
                    this.host = hostname
                    this.port = port
                    hostKeyVerifier = verifier
                    enableCompression = this@CbsshTerminalTransport.host.compression
                    keepAliveIntervalMs = 20_000L
                    // Disable cbssh's internal handshake deadline so reading an interactive
                    // host-key prompt cannot time out at 30s; withNetworkDeadline(prompting)
                    // still bounds network stalls while pausing during user dialogs.
                    handshakeTimeoutMs = 0L
                    // A short-lived OS detection channel must not retire the transport.
                    autoDisconnectOnLastChannelClose = false
                    hostKeyAlgorithms = HostKeyPolicy.preferredAlgorithms(
                        knownTypes, hostKeyAlgorithms.split(',').filter { it.isNotEmpty() },
                    ).joinToString(",")
                })
                synchronized(lifecycleLock) {
                    if (closed.get()) throw CancellationException("Terminal closed")
                    connection = client
                }
                val result = withNetworkDeadline(prompting) { client.connect() }
                ensureActive() // Some library entry points convert cancellation to a Result.
                when (result) {
                    ConnectResult.Success -> logNegotiatedAlgorithms(client)
                    is ConnectResult.HostKeyRejected -> throw ConnectFailureException(
                        DisconnectReason.HOST_KEY_REJECTED,
                        if (verifier.hostKeyChanged) HOST_KEY_CHANGED_MESSAGE else "Host key rejected",
                    )
                    is ConnectResult.TransportError -> throw IOException("SSH connection failed", result.cause)
                    is ConnectResult.AlgorithmMismatch -> throw ConnectFailureException(
                        DisconnectReason.INCOMPATIBLE,
                        "Algorithm mismatch: ${result.message}",
                    )
                    is ConnectResult.ProtocolError -> throw IOException("Protocol error: ${result.message}", result.cause)
                }

                // Monitor cbssh disconnectedFlow for unexpected connection drop after setup completes.
                // Ignored while connect()/authenticate()/openSession() is still running so the real
                // handshake/auth/session failure message is surfaced by connect()'s catch block.
                scope.launch {
                    client.disconnectedFlow.collect { cause ->
                        if (!setupComplete.get()) return@collect
                        synchronized(lifecycleLock) {
                            connected = false
                        }
                        if (!bridge.isClosed && !bridge.isDisconnected.value) {
                            val inGrace = bridge.inGracePeriodFlow.value
                            Timber.w("CbsshTerminalTransport: client disconnectedFlow emitted (inGrace=$inGrace): ${cause?.message}")
                            val reason =
                                when {
                                    inGrace -> DisconnectReason.NETWORK_LOST
                                    cause != null -> DisconnectReason.IO_ERROR
                                    else -> DisconnectReason.REMOTE_EOF
                                }
                            val msg =
                                if (inGrace) {
                                    "Network connection lost"
                                } else {
                                    cause?.message ?: "Session disconnected"
                                }
                            bridge.dispatchDisconnect(msg, reason, this@CbsshTerminalTransport)
                        }
                    }
                }

                authenticate(client)
                withTimeout(SESSION_TIMEOUT_MS) {
                    val shell = client.openSession() ?: throw IOException("Could not open SSH session")
                    synchronized(lifecycleLock) {
                        if (closed.get()) {
                            shell.close()
                            throw CancellationException("Terminal closed")
                        }
                        session = shell
                    }
                    ensureActive()
                    // Ask for the PTY with the real terminal size, not the 80x24 placeholder:
                    // the first prompt is laid out for this width (bug-029).
                    bridge.awaitTerminalSize()
                    Timber.d("CbsshTerminalTransport: Requesting PTY (${bridge.columns}x${bridge.rows})")
                    if (!shell.requestPty("xterm-256color", bridge.columns, bridge.rows)) {
                        throw IOException("Server refused terminal PTY")
                    }
                    if (!shell.requestShell()) throw IOException("Server refused shell")
                    synchronized(lifecycleLock) {
                        if (closed.get()) throw CancellationException("Terminal closed")
                        output = TerminalOutputStream(scope, shell.stdout, shell.stderr)
                    }
                    if (host.postLoginScript.isNotBlank()) {
                        shell.write("${host.postLoginScript}\n".toByteArray())
                    }
                }
                ensureActive()
                synchronized(lifecycleLock) {
                    if (closed.get() || bridge.isClosed) throw CancellationException("Terminal closed")
                    connected = true
                    setupComplete.set(true)
                    // Serialize publication with transport.close(). A concurrent
                    // bridge.close must finish resetting its state after this notification.
                    bridge.onConnected()
                }
                startPingWatchdog(client)
            }
        } catch (e: CancellationException) {
            close()
            if (!bridge.isClosed) bridge.dispatchDisconnect(e.message ?: "Connection cancelled", failureReason(e), this)
            throw e
        } catch (e: Exception) {
            close()
            if (!bridge.isClosed) bridge.dispatchDisconnect(e.message ?: "Connection failed", failureReason(e), this)
            throw e
        }
    }

    private fun failureReason(error: Throwable): DisconnectReason =
        if (authHandler?.cancelled == true) {
            DisconnectReason.NEEDS_USER
        } else {
            ConnectFailureException.reasonOf(error) ?: DisconnectReason.UNKNOWN
        }

    private suspend fun authenticate(client: SshClient) {
        val handler = TerminalAuthHandler(host, bridge, service)
        authHandler = handler
        val username = TextSanitizer.sanitize(host.username)
        repeat(AUTH_TRIES) {
            val passwordRequests = handler.passwordRequests
            var result = withNetworkDeadline(handler.prompting) { client.authenticate(username, handler) }
            currentCoroutineContext().ensureActive()
            settle(handler, result)
            // cbssh's strategy selects *only* KBI when both methods are
            // advertised. Some sshd/PAM setups advertise KBI but reject it without
            // a challenge. Preserve our existing KBI -> password fallback instead
            // of retrying KBI until sshd's MaxAuthTries disconnects the client.
            if (result is AuthResult.Failure &&
                "keyboard-interactive" in handler.lastAvailableMethods &&
                "password" in result.allowedMethods &&
                handler.passwordRequests == passwordRequests &&
                !handler.cancelled
            ) {
                val password = handler.onPasswordNeeded()
                    ?: throw ConnectFailureException(DisconnectReason.NEEDS_USER, "Authentication cancelled")
                result = withNetworkDeadline(handler.prompting) { client.authenticatePassword(username, password) }
                currentCoroutineContext().ensureActive()
                settle(handler, result)
            }
            when (result) {
                AuthResult.Success -> return
                is AuthResult.Error -> throw authErrorFailure(handler.cancelled, result.message, result.cause)
                is AuthResult.Failure -> {
                    if (handler.cancelled) {
                        throw ConnectFailureException(DisconnectReason.NEEDS_USER, "Authentication cancelled")
                    }
                    if (result.allowedMethods.none { it == "password" || it == "keyboard-interactive" }) {
                        throw ConnectFailureException(DisconnectReason.AUTH_FAIL, "Authentication failed")
                    }
                }
            }
        }
        throw ConnectFailureException(DisconnectReason.AUTH_FAIL, "Authentication failed")
    }

    /** Only a Success or the server's own Failure says anything about the password tried. */
    private fun settle(handler: TerminalAuthHandler, result: AuthResult) {
        when (result) {
            AuthResult.Success -> handler.onAttemptFinished(success = true)
            is AuthResult.Failure -> handler.onAttemptFinished(success = false)
            is AuthResult.Error -> handler.onAttemptInterrupted()
        }
    }

    override fun read(): Int {
        val value = output?.read() ?: -1
        if (value == -1) connected = false
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = output?.read(buffer, offset, length) ?: -1
        if (count == -1) connected = false
        return count
    }

    override fun write(buffer: ByteArray) {
        val shell = session ?: throw IOException("SSH session is not open")
        // Never log input: individual writes can reconstruct typed secrets.
        try {
            runBlocking(scope.coroutineContext) {
                withTimeout(WRITE_TIMEOUT_MS) {
                    shell.write(buffer)
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw IOException("SSH write timed out", e)
        }
    }

    /**
     * Active two-way liveness watchdog using OpenSSH's `ping@openssh.com` (`SSH_MSG_PING`).
     * cbssh's built-in `keepAliveIntervalMs` sends one-way `SSH_MSG_IGNORE` only, which cannot
     * detect half-open / blackholed TCP sockets. If the server does not support `ping@openssh.com`
     * (`PingResult.NotSupported`), the watchdog exits quietly without false disconnects.
     */
    private fun startPingWatchdog(client: SshClient) {
        scope.launch {
            var consecutiveFailures = 0
            while (isActive && !closed.get() && connected) {
                delay(PING_INTERVAL_MS)
                if (closed.get() || !connected) break
                if (bridge.inGracePeriodFlow.value) {
                    Timber.d("CbsshTerminalTransport: Ping skipped during network grace period")
                    continue
                }
                val result =
                    try {
                        withTimeoutOrNull(PING_TIMEOUT_MS) { client.ping() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "CbsshTerminalTransport: Ping threw exception")
                        PingResult.Failure(e)
                    }

                when (result) {
                    is PingResult.Success -> {
                        if (consecutiveFailures > 0) {
                            val rttMs = result.elapsedNs / 1_000_000L
                            Timber.d("CbsshTerminalTransport: Ping recovered (rtt=${rttMs}ms)")
                        }
                        consecutiveFailures = 0
                    }

                    PingResult.NotSupported -> {
                        Timber.d("CbsshTerminalTransport: Server does not support ping@openssh.com — disabling active ping watchdog")
                        break
                    }

                    PingResult.NotAuthenticated -> {
                        if (!closed.get() && !bridge.isClosed) {
                            Timber.w("CbsshTerminalTransport: Ping reported NotAuthenticated — disconnecting")
                            connected = false
                            bridge.dispatchDisconnect("Session disconnected", DisconnectReason.IO_ERROR, this@CbsshTerminalTransport)
                            close()
                        }
                        break
                    }

                    is PingResult.Failure, null -> {
                        consecutiveFailures++
                        val detail =
                            if (result is PingResult.Failure) {
                                result.cause.message ?: result.cause.javaClass.simpleName
                            } else {
                                "timeout after ${PING_TIMEOUT_MS}ms"
                            }
                        Timber.w("CbsshTerminalTransport: Keepalive ping failed ($consecutiveFailures/$MAX_PING_FAILURES): $detail")
                        if (consecutiveFailures >= MAX_PING_FAILURES && !closed.get() && !bridge.isClosed) {
                            connected = false
                            val reason =
                                if (bridge.inGracePeriodFlow.value) {
                                    DisconnectReason.NETWORK_LOST
                                } else {
                                    DisconnectReason.IO_ERROR
                                }
                            bridge.dispatchDisconnect("Connection timed out (server not responding)", reason, this@CbsshTerminalTransport)
                            close()
                            break
                        }
                    }
                }
            }
        }
    }

    override suspend fun probeConnection(timeoutMs: Long): Boolean {
        val client = connection ?: return false
        if (closed.get() || !connected) return false
        return try {
            when (withTimeoutOrNull(timeoutMs) { client.ping() }) {
                is PingResult.Success -> true
                PingResult.NotSupported -> connected && !closed.get()
                else -> false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "CbsshTerminalTransport: probeConnection failed")
            false
        }
    }

    // cbssh's write already waits for transport backpressure; there is no buffered stdin.
    override fun flush() = Unit

    override fun setDimensions(cols: Int, rows: Int, width: Int, height: Int) {
        val shell = session ?: return
        runBlocking(scope.coroutineContext) {
            withTimeout(SESSION_TIMEOUT_MS) {
                shell.resizeTerminal(cols, rows, width, height)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        val resources = synchronized(lifecycleLock) {
            connected = false
            val snapshot = Triple(output, session, connection)
            output = null
            session = null
            connection = null
            snapshot
        }
        resources.first?.close()
        try {
            resources.second?.close()
        } catch (e: Exception) {
            Timber.d(e, "SSH: Session cleanup ended")
        }
        val client = resources.third
        // The service may call close on Main. Never block it on network teardown.
        if (client != null) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    withTimeout(5_000L) { client.disconnect() }
                } catch (e: Exception) {
                    Timber.d(e, "SSH: Connection cleanup ended")
                }
            }
        }
    }

    private fun logNegotiatedAlgorithms(client: SshClient) {
        val info = client.connectionInfo ?: return
        val pq = if (info.isPostQuantumSecure) " [post-quantum]" else ""
        Timber.i(
            "SSH: Negotiated kex=%s%s hostkey=%s cipher=%s/%s mac=%s/%s",
            info.kexAlgorithm,
            pq,
            info.serverHostKeyAlgorithm,
            info.encryptionAlgorithmC2S,
            info.encryptionAlgorithmS2C,
            info.macAlgorithmC2S ?: "(aead)",
            info.macAlgorithmS2C ?: "(aead)",
        )
    }

    override fun isConnected(): Boolean = connected
    override fun isSessionOpen(): Boolean = connected && session?.isOpen == true
    override fun getNamespace(): String = "ssh://${host.hostname}:${host.port}"
}

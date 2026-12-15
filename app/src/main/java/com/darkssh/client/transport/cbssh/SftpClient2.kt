/*
 * DarkSSH SFTP Client - cbssh Migration
 * Copyright 2026 DarkSSH
 *
 * Drop-in replacement for SftpClient using cbssh instead of sshj.
 * Maintains the same public API to allow easy switching via feature flag.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.darkssh.client.transport.cbssh

import com.darkssh.client.transport.HostKeyPolicy
import com.darkssh.client.transport.SSH

import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.transport.ISftpClient
import com.darkssh.client.transport.SftpEntry
import com.darkssh.client.transport.TransferProgress
import com.darkssh.client.util.DebugLogger
import com.darkssh.client.util.TextSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpDirectoryEntry
import org.connectbot.sshlib.SftpOpenFlag
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshSession
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.KeyPair

/**
 * Drop-in replacement for SftpClient using cbssh (ConnectBot SSH Kotlin library).
 * Implements the same public API as the sshj-based SftpClient.
 *
 * Usage:
 * ```kotlin
 * val client = SftpClient2(host, knownHostRepository, onUnknownHostKey)
 * client.connectWithPassword(password)
 * client.ls(path)  // Returns Result<List<SftpEntry>>
 * client.downloadFile(remotePath, localFile) { progress -> ... }
 * client.disconnect()
 * ```
 *
 * @param knownHostRepository Per-host known-hosts trust store used for real host key
 *   verification (see [DarkSshHostKeyVerifier]). When `null` (e.g. a caller that has
 *   not been wired up yet), the connection fails closed — every host key is rejected
 *   rather than silently trusted, since blindly trusting is the exact gap this class
 *   used to have.
 * @param onUnknownHostKey Called with (algorithm, formatted fingerprints) the first
 *   time a host's key is seen. Must return `true` to trust and persist it, `false` to
 *   reject the connection. Ignored if [knownHostRepository] is `null`.
 */
class SftpClient2(
    private val host: Host,
    private val knownHostRepository: KnownHostRepository? = null,
    private val onUnknownHostKey: (suspend (algorithm: String, fingerprints: String) -> Boolean)? = null,
) : ISftpClient {
    private var sshClient: SshClient? = null
    private var sftpClient: SftpClient? = null
    private var transfer: CbsshTransfer? = null
    private var transferEngine: TransferEngine? = null
    private var keepAliveJob: kotlinx.coroutines.Job? = null

    companion object {
        /**
         * Max concurrent SFTP requests in flight per recursive-delete directory level (see
         * [deleteDirectoryRecursive]). A naive one-request-at-a-time walk over a directory
         * tree with many files takes one full network round trip *per file*, which on a
         * real device (observed ~300-700ms RTT) made deleting a directory with a few dozen
         * nested files take 20-40+ seconds with zero UI feedback — indistinguishable from a
         * hang to the user. Firing several remove()/recurse calls concurrently, bounded by
         * this limit, is the same pipelining technique [TransferEngine] and
         * [CbsshTransfer]'s parallel upload already use elsewhere in this file for the same
         * reason. The dispatcher underneath (cbssh's SftpDispatcher) already correlates
         * concurrent requests correctly via unique per-request IDs, so this is safe.
         */
        private const val DELETE_PIPELINE_DEPTH = 8

        /**
         * Feature flag: use new TransferEngine instead of CbsshTransfer.
         * TransferEngine has adaptive pipeline, retry, timeouts, resume support.
         * Set to true once testing confirms it's stable.
         */
        var useTransferEngine: Boolean = true

        /**
         * Upper bound for server-side exec-based file operations (`cp`, `rm -rf`, etc. run
         * via SSH exec in [copyFileViaSsh] / [deleteDirectoryViaSsh] / [executeCommand]).
         *
         * These are local disk operations on the remote host, not network transfers, so
         * even huge files/directories should normally finish in seconds. Without a bound,
         * a remote command that never sends CHANNEL_EOF — e.g. a `cp`/`rm` alias silently
         * expecting an interactive confirmation on stdin that we never provide, or a truly
         * wedged remote shell — leaves the app's exec-drain loop (`s.read()`) suspended
         * forever, which surfaces to the user as the paste/delete progress dialog showing
         * "Copiando"/"Eliminando" and never finishing. See feature bug-015.
         */
        private const val EXEC_COMMAND_TIMEOUT_MS = 120_000L

        /** How long to wait for exit-status after the command's stdout has closed. */
        private const val EXIT_STATUS_TIMEOUT_MS = 10_000L

        /**
         * OpenSSH SFTP protocol extension (added in OpenSSH 9.0, April 2022) for server-side
         * data copy — see [copyFileViaSsh]. Checked against [SftpClient.extensions].
         */
        private const val EXT_COPY_DATA = "copy-data"

        /**
         * Quotes [value] as one POSIX shell word. Single quotes stop all expansion, and an
         * embedded `'` is written as `'\''`, so a file named `it's; rm -rf ~` stays one
         * literal argument instead of breaking out of the quoting.
         */
        internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        /** User-facing error for an upload SFTP refused and the SCP fallback could not finish. */
        internal fun uploadRefusal(
            sftpResult: SftpResult<*>,
            scpMessage: String?,
        ): String {
            val sftpWhy =
                when (sftpResult) {
                    is SftpResult.ServerError -> "SFTP error ${sftpResult.statusCode}: ${sftpResult.message}"
                    is SftpResult.ProtocolError -> "Protocol error: ${sftpResult.message}"
                    is SftpResult.IoError -> sftpResult.cause.message ?: "I/O error"
                    is SftpResult.Success -> "unknown error"
                }
            return if (scpMessage.isNullOrBlank()) sftpWhy else "$sftpWhy (SCP fallback: $scpMessage)"
        }

        /**
         * Builds the error for an SCP reply that is not a plain 0x00 ACK. scp answers a refusal
         * with 0x01 (warning) or 0x02 (fatal) followed by its message, e.g.
         * "scp: /root/x: Permission denied", which is far more useful than "No ACK".
         */
        internal fun scpRefusal(
            what: String,
            reply: ByteArray?,
        ): String {
            if (reply == null || reply.isEmpty()) return "$what (connection closed)"
            val code = reply[0].toInt()
            if (code != 1 && code != 2) return what
            val text = String(reply, 1, reply.size - 1, Charsets.UTF_8).trim()
            return if (text.isEmpty()) what else "$what: $text"
        }

        /**
         * SFTP channel receive window (16 MiB, validated on device at 28-32 MB/s; cbssh 0.6.10
         * defaults to 8 MiB).
         */
        internal const val SFTP_WINDOW_SIZE_BYTES = 16 * 1024 * 1024
        private const val KEEP_ALIVE_INTERVAL_MS = 15_000L
    }

    override val isConnected: Boolean
        get() = sftpClient != null && sshClient?.isAuthenticated == true

    /**
     * Build the host key verifier for this connection.
     *
     * Backed by [DarkSshHostKeyVerifier] (real TOFU verification against
     * [knownHostRepository], matching the terminal's trust model) when a repository
     * was supplied. Fails closed — rejects every key — if it wasn't, instead of
     * falling back to the old "always trust" behavior.
     */
    /** Key types (e.g. ssh-ed25519) already pinned for this host, used to order negotiation. */
    private suspend fun knownHostKeyTypes(): List<String> =
        try {
            knownHostRepository?.getAllForHost(host.id).orEmpty().mapNotNull { entry ->
                runCatching {
                    HostKeyPolicy.keyTypeFromBlob(android.util.Base64.decode(entry.hostKey, android.util.Base64.NO_WRAP))
                }.getOrNull()
            }
        } catch (e: Exception) {
            Timber.w(e, "SftpClient2: could not read pinned host key types")
            emptyList()
        }

    private fun buildHostKeyVerifier(prompting: MutableStateFlow<Boolean>): HostKeyVerifier {
        val repo = knownHostRepository
        return if (repo != null) {
            DarkSshHostKeyVerifier(host, repo, tag = "SftpHostKey") { algo, fingerprints ->
                prompting.value = true
                try {
                    onUnknownHostKey?.invoke(algo, fingerprints) ?: false
                } finally {
                    prompting.value = false
                }
            }
        } else {
            object : HostKeyVerifier {
                override suspend fun verify(key: PublicKey): Boolean {
                    Timber.w(
                        "SftpClient2: no KnownHostRepository configured for ${host.hostname} — " +
                            "rejecting host key (fail closed, was: always-trust)",
                    )
                    return false
                }
            }
        }
    }

    internal fun buildSshClientConfig(
        verifier: HostKeyVerifier,
        knownKeyTypes: List<String>,
    ): org.connectbot.sshlib.SshClientConfig =
        org.connectbot.sshlib.SshClientConfig {
            host = TextSanitizer.sanitizeStrict(this@SftpClient2.host.hostname)
            port = if (this@SftpClient2.host.port <= 0) 22 else this@SftpClient2.host.port
            this.hostKeyVerifier = verifier
            // Prefer already-pinned key types (see HostKeyPolicy).
            if (knownKeyTypes.isNotEmpty()) {
                hostKeyAlgorithms =
                    HostKeyPolicy
                        .preferredAlgorithms(knownKeyTypes, hostKeyAlgorithms.split(",").filter { it.isNotEmpty() })
                        .joinToString(",")
            }
            // Keep alive every 15s (SSH_MSG_IGNORE) so VPN/NAT/firewalls don't drop idle links.
            keepAliveIntervalMs = KEEP_ALIVE_INTERVAL_MS
            // Disable cbssh's internal handshake deadline so reading an interactive host-key
            // prompt cannot time out at 30s; withNetworkDeadline(prompting) bounds network stalls.
            handshakeTimeoutMs = 0L
            sftpWindowSize = SFTP_WINDOW_SIZE_BYTES
        }

    /**
     * Logs the algorithms actually negotiated for this connection (KEX, host key, cipher,
     * MAC) via [DebugLogger], so real-device logs show what was used rather than only what
     * cbssh *supports* (see `Algorithms.kt`'s full candidate lists). Also flags whether the
     * negotiated KEX is post-quantum (`mlkem768x25519-sha256`).
     *
     * Best-effort: [org.connectbot.sshlib.SshClient.connectionInfo] is nullable — swallow
     * and skip logging rather than fail an otherwise-successful connection over a
     * diagnostics gap.
     */
    private fun logNegotiatedAlgorithms(client: SshClient) {
        val info = client.connectionInfo ?: return
        val pq = if (info.isPostQuantumSecure) " [post-quantum]" else ""
        DebugLogger.i(
            "SshNegotiation",
            "kex=${info.kexAlgorithm}$pq hostkey=${info.serverHostKeyAlgorithm} " +
                "cipher(c2s/s2c)=${info.encryptionAlgorithmC2S}/${info.encryptionAlgorithmS2C} " +
                "mac(c2s/s2c)=${info.macAlgorithmC2S ?: "(aead)"}/${info.macAlgorithmS2C ?: "(aead)"}",
        )
    }

    /**
     * Mark connection as dead after an unrecoverable IoError.
     * Sets isConnected to false so the ViewModel reconnects.
     * Never marks the shared session dead on coroutine cancellation.
     */
    private fun markDead(cause: Throwable) {
        if (cause is CancellationException) return
        Timber.w("cbssh SFTP connection died: ${cause.message} — marking disconnected")
        DebugLogger.w("SftpClient2", "❌ Conexión muerta: ${cause.message}")
        keepAliveJob?.cancel()
        keepAliveJob = null
        sftpClient = null
        transfer = null
        transferEngine = null
        // Don't null sshClient — let isAuthenticated reflect the real state
    }

    /**
     * Connect to SFTP server using password authentication.
     */
    override suspend fun connectWithPassword(password: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val prompting = MutableStateFlow(false)
                val verifier = buildHostKeyVerifier(prompting)
                val knownKeyTypes = knownHostKeyTypes()
                val username = TextSanitizer.sanitize(host.username)

                val client = SshClient(config = buildSshClientConfig(verifier, knownKeyTypes))

                val connectResult =
                    try {
                        withNetworkDeadline(prompting) { client.connect() }
                    } catch (e: Exception) {
                        withContext(NonCancellable) { runCatching { client.disconnect() } }
                        if (e is CancellationException) throw e
                        return@withContext Result.failure(e)
                    }

                when (connectResult) {
                    is ConnectResult.Success -> { /* continue */ }

                    is ConnectResult.TransportError -> {
                        return@withContext Result.failure(connectResult.cause)
                    }

                    is ConnectResult.HostKeyRejected -> {
                        val changed = (verifier as? DarkSshHostKeyVerifier)?.hostKeyChanged == true
                        return@withContext Result.failure(
                            IOException(if (changed) SSH.HOST_KEY_CHANGED_MESSAGE else "Host key rejected"),
                        )
                    }

                    is ConnectResult.AlgorithmMismatch -> {
                        return@withContext Result.failure(
                            IOException("Algorithm mismatch: ${connectResult.message}"),
                        )
                    }

                    is ConnectResult.ProtocolError -> {
                        return@withContext Result.failure(
                            IOException("Protocol error: ${connectResult.message}"),
                        )
                    }
                }

                when (val authResult = client.authenticatePassword(username, password)) {
                    is AuthResult.Success -> { /* continue */ }

                    is AuthResult.Error -> {
                        client.disconnect()
                        return@withContext Result.failure(
                            IOException("Auth failed: ${authResult.message}"),
                        )
                    }

                    else -> {
                        client.disconnect()
                        return@withContext Result.failure(
                            IOException("Auth failed: $authResult"),
                        )
                    }
                }

                sshClient = client

                when (val sftpResult = client.openSftp()) {
                    is SftpResult.Success -> {
                        sftpClient = sftpResult.value
                        transfer = CbsshTransfer(sftpResult.value)
                        transferEngine = TransferEngine(sftpResult.value)
                    }

                    else -> {
                        client.disconnect()
                        return@withContext Result.failure(sftpResult.toException())
                    }
                }

                val engineInfo = if (useTransferEngine) "TransferEngine" else "CbsshTransfer"
                Timber.d("cbssh SFTP session opened for ${host.hostname} (using $engineInfo)")
                DebugLogger.i("SftpClient2", "✅ Conectado (password) a ${host.hostname}:${host.port} como ${host.username} [$engineInfo]")
                logNegotiatedAlgorithms(client)
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "cbssh SFTP connect+auth failed")
                DebugLogger.e("SftpClient2", "❌ Error conectando a ${host.hostname}: ${e.message}")
                Result.failure(e)
            }
        }

    /**
     * Connect to SFTP server using SSH key pair.
     *
     * Supports RSA, ECDSA (P-256/P-384/P-521), and Ed25519 keys.
     * Encrypted keys (passphrase) are not supported yet.
     */
    override suspend fun connectWithKey(keyPair: KeyPair): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val prompting = MutableStateFlow(false)
                val verifier = buildHostKeyVerifier(prompting)
                val knownKeyTypes = knownHostKeyTypes()
                val username = TextSanitizer.sanitize(host.username)

                val client = SshClient(config = buildSshClientConfig(verifier, knownKeyTypes))

                val connectResult =
                    try {
                        withNetworkDeadline(prompting) { client.connect() }
                    } catch (e: Exception) {
                        withContext(NonCancellable) { runCatching { client.disconnect() } }
                        if (e is CancellationException) throw e
                        return@withContext Result.failure(e)
                    }

                when (connectResult) {
                    is ConnectResult.Success -> { /* continue */ }

                    is ConnectResult.TransportError -> {
                        return@withContext Result.failure(connectResult.cause)
                    }

                    is ConnectResult.HostKeyRejected -> {
                        val changed = (verifier as? DarkSshHostKeyVerifier)?.hostKeyChanged == true
                        return@withContext Result.failure(
                            IOException(if (changed) SSH.HOST_KEY_CHANGED_MESSAGE else "Host key rejected"),
                        )
                    }

                    is ConnectResult.AlgorithmMismatch -> {
                        return@withContext Result.failure(
                            IOException("Algorithm mismatch: ${connectResult.message}"),
                        )
                    }

                    is ConnectResult.ProtocolError -> {
                        return@withContext Result.failure(
                            IOException("Protocol error: ${connectResult.message}"),
                        )
                    }
                }

                // Convert KeyPair to OpenSSH PEM format
                val pemData = KeyPairToPem.toPem(keyPair)

                // Authenticate using PEM-encoded key (no passphrase support yet)
                when (
                    val authResult =
                        client.authenticatePublicKey(
                            username = username,
                            privateKeyData = pemData,
                            passphrase = null,
                        )
                ) {
                    is AuthResult.Success -> { /* continue */ }

                    is AuthResult.Error -> {
                        client.disconnect()
                        return@withContext Result.failure(
                            IOException("Auth failed: ${authResult.message}"),
                        )
                    }

                    else -> {
                        client.disconnect()
                        return@withContext Result.failure(
                            IOException("Auth failed: $authResult"),
                        )
                    }
                }

                sshClient = client

                when (val sftpResult = client.openSftp()) {
                    is SftpResult.Success -> {
                        sftpClient = sftpResult.value
                        transfer = CbsshTransfer(sftpResult.value)
                        transferEngine = TransferEngine(sftpResult.value)
                    }

                    else -> {
                        client.disconnect()
                        return@withContext Result.failure(sftpResult.toException())
                    }
                }

                val engineInfo = if (useTransferEngine) "TransferEngine" else "CbsshTransfer"
                Timber.d("cbssh SFTP session opened (pubkey auth) for ${host.hostname} (using $engineInfo)")
                DebugLogger.i("SftpClient2", "✅ Conectado (pubkey) a ${host.hostname}:${host.port} como ${host.username} [$engineInfo]")
                logNegotiatedAlgorithms(client)
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "cbssh SFTP pubkey auth failed")
                DebugLogger.e("SftpClient2", "❌ Error conectando (pubkey) a ${host.hostname}: ${e.message}")
                Result.failure(e)
            }
        }

    /**
     * Disconnect from SFTP server.
     */
    override suspend fun disconnect() =
        withContext(Dispatchers.IO) {
            try {
                sftpClient?.close()
                sftpClient = null
                sshClient?.disconnect()
                sshClient = null
                transfer = null
                transferEngine = null
                Timber.d("cbssh SFTP session closed for ${host.hostname}")
            } catch (e: Exception) {
                Timber.e(e, "Error closing cbssh SFTP session")
            }
        }

    /**
     * Mark session as disconnected without graceful close.
     */
    override fun setDisconnected() {
        sftpClient = null
        sshClient = null
        transfer = null
        transferEngine = null
        Timber.w("cbssh SFTP marked as disconnected for ${host.hostname}")
    }

    /**
     * Get current working directory.
     */
    override suspend fun pwd(): String =
        withContext(Dispatchers.IO) {
            try {
                val client = sftpClient ?: return@withContext "/"
                when (val result = client.realpath(".")) {
                    is SftpResult.Success -> result.value
                    else -> "/"
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to get working directory")
                "/"
            }
        }

    /**
     * List directory contents.
     */
    override suspend fun ls(path: String): Result<List<SftpEntry>> =
        withContext(Dispatchers.IO) {
            val client = sftpClient ?: return@withContext Result.failure(Exception("SFTP not connected"))
            DebugLogger.d("SftpClient2", "ls: $path")
            when (val result = client.listdir(path)) {
                is SftpResult.Success -> {
                    val entries = listingToEntries(client, result.value, path)
                    DebugLogger.d("SftpClient2", "ls: ${entries.size} entradas en $path")
                    Result.success(entries)
                }

                is SftpResult.ServerError -> {
                    Result.failure(
                        IOException("SFTP server error: ${result.message}"),
                    )
                }

                is SftpResult.ProtocolError -> {
                    Result.failure(
                        IOException("SFTP protocol error: ${result.message}"),
                    )
                }

                is SftpResult.IoError -> {
                    if (result.cause is CancellationException) throw result.cause
                    markDead(result.cause)
                    Result.failure(result.cause)
                }
            }
        }

    /**
     * Download a file to a stream with progress tracking.
     */
    override suspend fun downloadToStream(
        remotePath: String,
        outputStream: OutputStream,
        onProgress: ((TransferProgress) -> Unit)?,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            DebugLogger.d("SftpClient2", "downloadToStream: $remotePath [engine=$useTransferEngine]")

            if (useTransferEngine) {
                val engine =
                    transferEngine ?: return@withContext Result.failure(
                        Exception("SFTP not connected"),
                    )
                mapResult(engine.downloadToStreamCompat(remotePath, outputStream, onProgress))
            } else {
                val transfer =
                    transfer ?: return@withContext Result.failure(
                        Exception("SFTP not connected"),
                    )
                mapResult(transfer.downloadToStream(remotePath, outputStream, onProgress))
            }
        }

    /**
     * Download a file to a local file with progress tracking.
     */
    override suspend fun downloadFile(
        remotePath: String,
        localFile: File,
        onProgress: ((TransferProgress) -> Unit)?,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            DebugLogger.d("SftpClient2", "downloadFile: $remotePath → ${localFile.name} [engine=$useTransferEngine]")

            if (useTransferEngine) {
                val engine =
                    transferEngine ?: return@withContext Result.failure(
                        Exception("SFTP not connected"),
                    )
                mapResult(engine.downloadCompat(remotePath, localFile, onProgress))
            } else {
                val transfer =
                    transfer ?: return@withContext Result.failure(
                        Exception("SFTP not connected"),
                    )
                mapResult(transfer.download(remotePath, localFile, onProgress))
            }
        }

    /**
     * Renders the real reason behind an [SftpResult] failure for the debug log.
     *
     * quality-013: antes el motivo se descartaba y el log solo decía "falló, intentando SCP",
     * lo que hacía imposible distinguir un rechazo del servidor (permisos, disco lleno) de una
     * conexión caída o una violación de protocolo (p.ej. un rekey mal manejado).
     */
    private fun describeSftpFailure(result: SftpResult<*>): String =
        when (result) {
            is SftpResult.Success -> "OK"
            is SftpResult.ServerError -> "ServerError status=${result.statusCode} msg=\"${result.message}\""
            is SftpResult.ProtocolError -> "ProtocolError msg=\"${result.message}\""
            is SftpResult.IoError ->
                // quality-015: la causa real viene anidada dentro del TransportException de cbssh.
                "IoError " +
                    generateSequence(result.cause) { it.cause }
                        .take(5)
                        .joinToString(" ← ") { "${it::class.java.simpleName}: ${it.message}" }
        }

    /**
     * Upload a file with progress tracking.
     * Tries regular SFTP upload first, falls back to SCP if available.
     */
    override suspend fun uploadFile(
        localFile: File,
        remotePath: String,
        onProgress: ((TransferProgress) -> Unit)?,
    ): Result<Unit> {
        DebugLogger.d(
            "SftpClient2",
            "uploadFile: ${localFile.name} (${localFile.length()} bytes) → $remotePath [engine=$useTransferEngine]",
        )

        val sftpResult =
            if (useTransferEngine) {
                val engine = transferEngine ?: return Result.failure(Exception("SFTP not connected"))
                engine.uploadCompat(localFile, remotePath, onProgress)
            } else {
                val transfer = transfer ?: return Result.failure(Exception("SFTP not connected"))
                transfer.upload(localFile, remotePath, onProgress)
            }

        if (sftpResult is SftpResult.Success) {
            DebugLogger.i("SftpClient2", "✅ Upload OK (SFTP): ${localFile.name}")
            return Result.success(Unit)
        }

        // quality-013: el motivo del fallo se descartaba silenciosamente, así que en los logs
        // solo aparecía "SFTP upload falló, intentando SCP fallback" sin saber POR QUÉ.
        // Sin esto no se puede distinguir un rechazo del servidor de una conexión caída.
        DebugLogger.e(
            "SftpClient2",
            "❌ Upload SFTP falló: ${describeSftpFailure(sftpResult)} (archivo=${localFile.name}, ${localFile.length()} bytes)",
        )

        // quality-012: un IoError es un fallo de CONEXIÓN (el socket se cerró a mitad del
        // upload — "Failed to write N bytes" del transporte), no un rechazo del servidor.
        // Seguir con exists() + fallback SCP sobre esa misma conexión muerta no puede
        // funcionar y es caro: el fallback re-sube el archivo COMPLETO (712MB en el caso
        // reportado) contra un socket que ya no existe. Además este path devuelve el
        // SftpResult crudo del engine (no pasa por mapResult), así que markDead() no se
        // había llamado y la UI no se enteraba de que hay que reconectar.
        if (sftpResult is SftpResult.IoError) {
            if (sftpResult.cause is CancellationException) throw sftpResult.cause
            markDead(sftpResult.cause)
            DebugLogger.e(
                "SftpClient2",
                "❌ Upload abortado: conexión perdida (${sftpResult.cause.message}) — sin fallback SCP",
            )
            return Result.failure(sftpResult.cause)
        }

        // The remote file existing is no proof of success: the upload opens it with TRUNCATE,
        // so a refusal halfway through (e.g. disk full) leaves a partial file behind, and a
        // refused open leaves an older file in place. Treating "exists" as success reported
        // those uploads as complete. The SCP fallback below either writes the whole file or
        // fails with the server's reason.

        // Fall back to SCP via SSH session (solo para errores de servidor/protocolo con la
        // conexión todavía viva: p.ej. el servidor rechazó la escritura SFTP).
        Timber.w("SFTP upload failed, falling back to SCP")
        DebugLogger.w("SftpClient2", "⚠️ SFTP upload falló, intentando SCP fallback")
        val scpResult = uploadViaScp(localFile, remotePath, onProgress)
        val scpError = scpResult.exceptionOrNull() ?: return scpResult
        if (scpError is CancellationException) return scpResult
        // Keep the server's own reason in front: when SCP is missing or blocked (SFTP-only
        // and chroot setups), the SCP error alone ("No ACK ... (connection closed)") would
        // hide why the upload was refused in the first place.
        return Result.failure(IOException(uploadRefusal(sftpResult, scpError.message), scpError))
    }

    /**
     * Upload using SCP protocol via SSH exec channel (fallback for large files).
     */
    private suspend fun uploadViaScp(
        localFile: File,
        remotePath: String,
        onProgress: ((TransferProgress) -> Unit)?,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val ssh = sshClient ?: return@withContext Result.failure(Exception("SSH not connected"))
                val session =
                    ssh.openSession()
                        ?: return@withContext Result.failure(Exception("Failed to open session"))

                session.use { s ->
                    if (!s.requestExec("scp -t -- ${shellQuote(remotePath)}")) {
                        return@withContext Result.failure(Exception("Failed to exec scp"))
                    }

                    val totalBytes = localFile.length()
                    val startTime = System.currentTimeMillis()

                    // Send SCP header: C0644 <size> <filename>\n
                    val header = "C0644 $totalBytes ${localFile.name}\n"
                    s.write(header.toByteArray())

                    // Wait for initial ACK (0x00)
                    val ack = s.read()
                    if (ack == null || ack.isEmpty() || ack[0] != 0x00.toByte()) {
                        return@withContext Result.failure(IOException(scpRefusal("No ACK after SCP header", ack)))
                    }

                    // Send file data
                    var bytesWritten = 0L
                    val buffer = ByteArray(32 * 1024)
                    var lastReportedBytes = 0L

                    localFile.inputStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break

                            s.write(buffer.copyOf(read))
                            bytesWritten += read

                            // Throttled progress (every 256KB)
                            if (bytesWritten - lastReportedBytes >= 256L * 1024 || bytesWritten >= totalBytes) {
                                onProgress?.invoke(
                                    TransferProgress(
                                        transferred = bytesWritten,
                                        total = totalBytes,
                                        filePath = localFile.name,
                                        startTime = startTime,
                                        currentTime = System.currentTimeMillis(),
                                    ),
                                )
                                lastReportedBytes = bytesWritten
                            }
                        }
                    }

                    // Send terminator byte (0x00)
                    s.write(byteArrayOf(0x00))

                    // Wait for final ACK
                    val finalAck = s.read()
                    if (finalAck == null || finalAck.isEmpty() || finalAck[0] != 0x00.toByte()) {
                        return@withContext Result.failure(IOException(scpRefusal("No final ACK from SCP", finalAck)))
                    }

                    s.sendEof()
                    Timber.d("SCP upload completed: ${localFile.name}")
                    Result.success(Unit)
                }
            } catch (e: Exception) {
                Timber.e(e, "SCP upload failed: ${localFile.name}")
                Result.failure(e)
            }
        }

    /**
     * Upload a file in parallel chunks.
     * Currently delegates to regular upload (parallel chunks have known issues).
     */
    suspend fun uploadFileParallel(
        localFile: File,
        remotePath: String,
        onProgress: ((TransferProgress) -> Unit)? = null,
        chunkSize: Long = 10L * 1024 * 1024,
        parallelChunks: Int = 4,
    ): Result<Unit> {
        Timber.d("Using cbssh SFTP upload (parallel chunks deferred): ${localFile.name}")
        return uploadFile(localFile, remotePath, onProgress)
    }

    /**
     * Create a directory.
     */
    override suspend fun mkdir(path: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val client = sftpClient ?: return@withContext Result.failure(Exception("SFTP not connected"))
            DebugLogger.d("SftpClient2", "mkdir: $path")
            mapResult(client.mkdir(path))
        }

    /**
     * Delete a file.
     */
    override suspend fun rm(path: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val client = sftpClient ?: return@withContext Result.failure(Exception("SFTP not connected"))
            DebugLogger.d("SftpClient2", "rm: $path")
            mapResult(client.remove(path))
        }

    /**
     * Remove an empty directory.
     */
    override suspend fun rmdir(path: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val client = sftpClient ?: return@withContext Result.failure(Exception("SFTP not connected"))
            DebugLogger.d("SftpClient2", "rmdir: $path")
            mapResult(client.rmdir(path))
        }

    /**
     * Rename or move a file/directory.
     */
    override suspend fun rename(
        oldPath: String,
        newPath: String,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            val client = sftpClient ?: return@withContext Result.failure(Exception("SFTP not connected"))
            DebugLogger.d("SftpClient2", "rename: $oldPath → $newPath")
            mapResult(client.rename(oldPath, newPath))
        }

    /**
     * Check if a path exists.
     */
    override suspend fun exists(path: String): Boolean =
        withContext(Dispatchers.IO) {
            val client = sftpClient ?: return@withContext false
            when (client.stat(path)) {
                is SftpResult.Success -> true
                else -> false
            }
        }

    /**
     * Get file/directory metadata.
     */
    override suspend fun stat(path: String): Result<SftpEntry?> =
        withContext(Dispatchers.IO) {
            val client = sftpClient ?: return@withContext Result.failure(Exception("SFTP not connected"))
            when (val result = client.stat(path)) {
                is SftpResult.Success -> {
                    val attrs = result.value
                    val name = path.substringAfterLast('/')
                    Result.success(
                        SftpEntry(
                            name = name,
                            path = path,
                            isDirectory = isDirectoryFromPermissions(attrs.permissions),
                            // STAT follows links, so this entry always describes the target.
                            isSymlink = false,
                            size = attrs.size ?: 0L,
                            permissions = attrs.permissions?.toString(),
                            modifiedTime = (attrs.mtime?.toLong() ?: 0L) * 1000L,
                        ),
                    )
                }

                is SftpResult.ServerError -> {
                    // File not found is not an error here
                    if (result.statusCode.name == "NO_SUCH_FILE") {
                        Result.success(null)
                    } else {
                        Result.failure(IOException("SFTP server error: ${result.message}"))
                    }
                }

                is SftpResult.ProtocolError -> {
                    Result.failure(
                        IOException("SFTP protocol error: ${result.message}"),
                    )
                }

                is SftpResult.IoError -> {
                    Result.failure(
                        result.cause,
                    )
                }
            }
        }

    /**
     * Execute a command on the remote server via SSH.
     */
    private suspend fun executeCommand(command: String): Result<Pair<String, Int>> =
        withContext(Dispatchers.IO) {
            try {
                val ssh = sshClient ?: return@withContext Result.failure(Exception("SSH not connected"))
                val session =
                    ssh.openSession()
                        ?: return@withContext Result.failure(Exception("Failed to open session"))

                session.use { s ->
                    if (!s.requestExec(command)) {
                        return@withContext Result.failure(Exception("Failed to exec command"))
                    }

                    // Collect output. Bounded by EXEC_COMMAND_TIMEOUT_MS so a remote command
                    // that never sends CHANNEL_EOF can't hang this call forever (see bug-015).
                    val outputBuilder = StringBuilder()
                    try {
                        withTimeout(EXEC_COMMAND_TIMEOUT_MS) {
                            while (true) {
                                val data = s.read() ?: break
                                outputBuilder.append(String(data))
                            }
                        }
                    } catch (e: TimeoutCancellationException) {
                        DebugLogger.e("SftpClient2", "⏱️ executeCommand timed out: $command")
                        return@withContext Result.failure(
                            IOException("Command timed out after ${EXEC_COMMAND_TIMEOUT_MS / 1000}s: $command"),
                        )
                    }

                    s.sendEof()

                    Result.success(Pair(outputBuilder.toString(), 0))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to execute command: $command")
                Result.failure(e)
            }
        }

    /**
     * Server-side file copy.
     *
     * Prefers the OpenSSH `"copy-data"` SFTP protocol extension (added in OpenSSH 9.0) when
     * the server advertises it in [SftpClient.extensions] — a pure-SFTP server-side copy with
     * no shell/exec involved at all, so it works even for accounts restricted to
     * `internal-sftp` with no shell, and can't hang on a shell alias waiting for interactive
     * input the way the exec-based `cp` fallback could (see bug-015). Falls back to the
     * `cp`/`rm`-via-exec path ([copyFileViaExec]) for servers that don't advertise the
     * extension, or if the native path fails unexpectedly for any other reason.
     */
    override suspend fun copyFileViaSsh(
        sourcePath: String,
        destPath: String,
        isDirectory: Boolean,
        overwrite: Boolean,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            val client = sftpClient
            if (client != null && EXT_COPY_DATA in client.extensions) {
                DebugLogger.d(
                    "SftpClient2",
                    "copyFileViaSsh: using native copy-data extension ($sourcePath → $destPath, dir=$isDirectory)",
                )
                val nativeResult =
                    try {
                        if (isDirectory) {
                            copyDataRecursive(client, sourcePath, destPath, overwrite)
                        } else {
                            copyDataSingleFile(client, sourcePath, destPath, overwrite)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "copy-data threw unexpectedly, falling back to exec cp: $sourcePath -> $destPath")
                        DebugLogger.w("SftpClient2", "⚠️ copy-data threw (${e.message}), falling back to exec cp")
                        null
                    }
                if (nativeResult != null) {
                    if (nativeResult.isSuccess) {
                        DebugLogger.i("SftpClient2", "✅ copy OK via copy-data: $sourcePath → $destPath")
                        return@withContext nativeResult
                    }
                    DebugLogger.w(
                        "SftpClient2",
                        "⚠️ copy-data failed (${nativeResult.exceptionOrNull()?.message}), falling back to exec cp",
                    )
                }
            }

            copyFileViaExec(sourcePath, destPath, isDirectory, overwrite)
        }

    /**
     * Copies a single regular file entirely on the server via the `"copy-data"` extension:
     * open source (read) and destination (write), ask the server to copy the bytes between
     * the two open handles, close both. No data crosses the wire.
     */
    private suspend fun copyDataSingleFile(
        client: SftpClient,
        sourcePath: String,
        destPath: String,
        overwrite: Boolean,
    ): Result<Unit> {
        val srcHandle =
            when (val r = client.open(sourcePath, setOf(SftpOpenFlag.READ))) {
                is SftpResult.Success -> r.value
                else -> return mapResult(r)
            }

        val destFlags =
            buildSet {
                add(SftpOpenFlag.WRITE)
                add(SftpOpenFlag.CREATE)
                if (overwrite) add(SftpOpenFlag.TRUNCATE) else add(SftpOpenFlag.EXCLUDE)
            }
        val dstHandle =
            when (val r = client.open(destPath, destFlags)) {
                is SftpResult.Success -> r.value
                else -> {
                    withContext(NonCancellable) {
                        withTimeoutOrNull(5_000L) { runCatching { client.close(srcHandle) } }
                    }
                    return mapResult(r)
                }
            }

        // length=0 means "copy through EOF of the source file" per the extension spec —
        // avoids an extra stat() round trip just to learn the source size.
        val copyResult =
            try {
                client.copyData(srcHandle, 0L, 0L, dstHandle, 0L)
            } finally {
                withContext(NonCancellable) {
                    withTimeoutOrNull(5_000L) {
                        runCatching { client.close(srcHandle) }
                        runCatching { client.close(dstHandle) }
                    }
                }
            }
        return mapResult(copyResult)
    }

    /**
     * Recursively copies a directory tree entirely on the server: `mkdir` the destination,
     * list the source, and recurse (subdirectories) or [copyDataSingleFile] (regular files)
     * for each entry. There is no protocol-level "copy whole directory" operation — `copy-data`
     * only copies bytes between two already-open regular-file handles — so the client has to
     * drive the walk itself.
     */
    private suspend fun copyDataRecursive(
        client: SftpClient,
        sourcePath: String,
        destPath: String,
        overwrite: Boolean,
    ): Result<Unit> {
        // Create the destination directory. If it already exists and overwrite was
        // requested, ignore the failure and merge into it (matches `cp -rf` semantics for
        // an existing directory target); the listdir()/copy calls below will fail loudly
        // if the destination genuinely isn't usable.
        val mkdirResult = client.mkdir(destPath)
        if (mkdirResult is SftpResult.ServerError && !overwrite) {
            return mapResult(mkdirResult)
        }

        val entries =
            when (val r = client.listdir(sourcePath)) {
                is SftpResult.Success -> r.value
                else -> return mapResult(r)
            }

        for (entry in entries) {
            if (entry.filename == "." || entry.filename == "..") continue
            val childSource = "${sourcePath.trimEnd('/')}/${entry.filename}"
            val childDest = "${destPath.trimEnd('/')}/${entry.filename}"
            val result =
                if (isDirectoryFromPermissions(entry.attrs.permissions)) {
                    copyDataRecursive(client, childSource, childDest, overwrite)
                } else {
                    copyDataSingleFile(client, childSource, childDest, overwrite)
                }
            if (result.isFailure) return result
        }
        return Result.success(Unit)
    }

    /**
     * Server-side file copy via SSH exec (`cp`/`cp -r`) — the pre-`copy-data` fallback.
     * Requires actual shell access on the server (fails outright for `internal-sftp`-only
     * accounts) and is bounded by [EXEC_COMMAND_TIMEOUT_MS] so a wedged remote command can't
     * hang this forever (see bug-015).
     */
    private suspend fun copyFileViaExec(
        sourcePath: String,
        destPath: String,
        isDirectory: Boolean,
        overwrite: Boolean,
    ): Result<Unit> =
        try {
            val ssh = sshClient ?: return Result.failure(Exception("SSH not connected"))
            val session =
                ssh.openSession()
                    ?: return Result.failure(Exception("Failed to open session"))

            session.use { s ->
                val flags =
                    buildString {
                        if (isDirectory) append("-r ")
                        if (overwrite) append("-f ")
                    }.trim()
                val command = "cp $flags -- ${shellQuote(sourcePath)} ${shellQuote(destPath)}"
                DebugLogger.d("SftpClient2", "copyFileViaExec: $command")
                if (!s.requestExec(command)) {
                    return Result.failure(Exception("Failed to exec cp command"))
                }
                // Close cp's stdin right away: an interactive `cp -i` alias then reads EOF,
                // answers "no" and exits non-zero (caught below) instead of waiting forever.
                s.sendEof()
                // Drain stdout to EOF to ensure command completes. Bounded by
                // EXEC_COMMAND_TIMEOUT_MS — without this, a remote `cp` that never
                // sends CHANNEL_EOF (e.g. a cp/rm shell alias silently waiting on an
                // interactive overwrite confirmation we never send) hangs this call
                // forever, which surfaced to users as the paste dialog stuck showing
                // "Copiando" indefinitely (bug-015).
                try {
                    withTimeout(EXEC_COMMAND_TIMEOUT_MS) {
                        while (true) {
                            val data = s.read() ?: break
                        }
                    }
                } catch (e: TimeoutCancellationException) {
                    DebugLogger.e("SftpClient2", "⏱️ copyFileViaExec timed out: $command")
                    return Result.failure(
                        IOException(
                            "Copy timed out after ${EXEC_COMMAND_TIMEOUT_MS / 1000}s — " +
                                "the server may be waiting on input or unresponsive",
                        ),
                    )
                }
                // stdout EOF only means cp stopped writing, not that it succeeded. A failed
                // cp (permission denied, disk full, missing source) must not count as a
                // copy, or moveFile would go on to delete the only copy of the source.
                val exit = withTimeoutOrNull(EXIT_STATUS_TIMEOUT_MS) { s.exitInfo.await() }
                val stderrText =
                    buildString {
                        while (true) {
                            val chunk = s.stderr.tryReceive().getOrNull() ?: break
                            append(String(chunk))
                        }
                    }.trim()
                if (exit != SessionExit.Status(0L)) {
                    val why =
                        when (exit) {
                            is SessionExit.Status -> "cp exited with status ${exit.code}"
                            is SessionExit.Signal -> "cp was killed by signal ${exit.signalName}"
                            null -> "the server did not report whether cp succeeded"
                        }
                    val detail = if (stderrText.isNotEmpty()) ": $stderrText" else ""
                    DebugLogger.e("SftpClient2", "❌ copy via exec cp failed ($why)$detail")
                    return Result.failure(IOException("Copy failed: $why$detail"))
                }
                DebugLogger.i("SftpClient2", "✅ copy OK via exec cp: $sourcePath → $destPath")
                Result.success(Unit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Failed to copy via SSH exec: $sourcePath -> $destPath")
            DebugLogger.e("SftpClient2", "❌ copy falló: $sourcePath → $destPath: ${e.message}")
            Result.failure(e)
        }

    /**
     * Move a file (rename + delete source if on same device).
     */
    override suspend fun moveFile(
        sourcePath: String,
        destPath: String,
        isDirectory: Boolean,
    ): Result<Unit> {
        DebugLogger.d("SftpClient2", "moveFile: $sourcePath → $destPath (dir=$isDirectory)")
        // Try simple rename first — fast, atomic, no data movement.
        val renameResult = rename(sourcePath, destPath)
        if (renameResult.isSuccess) {
            return renameResult
        }
        DebugLogger.d(
            "SftpClient2",
            "moveFile: rename failed (${renameResult.exceptionOrNull()?.message}), falling back to copy+delete",
        )

        // Fallback: copy + delete source. Reuses copyFileViaSsh (which prefers the native
        // copy-data server-side extension, falling back to a timeout-bounded exec `cp`) so
        // Move gets the same fast/bounded behavior Copy already has. This used to call the
        // old CbsshTransfer.copy() directly — a slow, serial, single-chunk client-shuttled
        // copy with no progress reporting and no bound on total duration, which on a large
        // file looked exactly like a hang with nothing to show for it (bug-016: "copy worked,
        // move didn't, had to cancel"). rename() commonly fails here specifically because
        // plain SSH_FXP_RENAME forbids overwriting an existing destination — a very common
        // case when cutting a file to replace one that's already there.
        val copyResult = copyFileViaSsh(sourcePath, destPath, isDirectory = isDirectory, overwrite = true)
        if (copyResult.isFailure) {
            return copyResult
        }
        // Last check before the one irreversible step: for a file, the destination must
        // exist with the source's size. If not, keep the source and report the failure.
        // A directory is only checked to exist as a directory: its contents are not compared,
        // so the source tree is deleted on the word of copyFileViaSsh's own result.
        if (isDirectory) {
            val dst = stat(destPath).getOrNull()
            if (dst == null || !dst.isDirectory) {
                DebugLogger.e("SftpClient2", "❌ moveFile: copied directory missing at $destPath; keeping $sourcePath")
                return Result.failure(
                    IOException("Move stopped: no directory at $destPath after the copy, so $sourcePath was kept"),
                )
            }
        } else {
            val src = stat(sourcePath).getOrNull()
            val dst = stat(destPath).getOrNull()
            if (src == null || dst == null || src.size != dst.size) {
                DebugLogger.e(
                    "SftpClient2",
                    "❌ moveFile: copy not verified (src=${src?.size}, dst=${dst?.size}); keeping $sourcePath",
                )
                return Result.failure(
                    IOException("Move stopped: the copy at $destPath could not be verified, so $sourcePath was kept"),
                )
            }
        }
        return if (isDirectory) deleteDirectoryViaSsh(sourcePath) else rm(sourcePath)
    }

    /**
     * Recursively delete a directory using pure SFTP protocol operations.
     *
     * SFTP v3 has no recursive-delete operation — [SftpClient.rmdir] only works on empty
     * directories — so the client drives the walk itself: list the directory, recursively
     * delete subdirectories, delete files with [SftpClient.remove], then finally remove the
     * emptied directory with [SftpClient.rmdir]. This works for any SFTP server, including
     * accounts restricted to `internal-sftp` with no shell access (where an SSH-exec-based
     * `rm -rf` cannot run at all), and surfaces real SFTP server error messages instead of
     * silently succeeding when a remote exec fails.
     *
     * Deletes within each directory level run concurrently (bounded by
     * [DELETE_PIPELINE_DEPTH] via a [kotlinx.coroutines.sync.Semaphore]) rather than one
     * request at a time — a purely sequential walk was measured on a real device taking
     * 20-40+ seconds for a directory with a few dozen nested files (one full network round
     * trip per file), which looked exactly like a hang with zero progress feedback. An
     * earlier attempt fixed a suspected concurrency bug (multiple *separate* top-level
     * deletes appearing to interfere with each other) by serializing all deletes behind a
     * single mutex — but that diagnosis was wrong: cbssh's SftpDispatcher already
     * correlates concurrent requests correctly via unique per-request IDs, and a repeat
     * device test with the mutex in place showed a second delete queued for 28+ seconds
     * behind a large first delete with no error — i.e. the mutex just made the perceived
     * "not working" worse by fully serializing independent slow operations instead of
     * letting them share the connection. Pipelining within a single recursive walk (not
     * across independent top-level deletes) is the actual fix for the slowness.
     */
    override suspend fun deleteDirectoryViaSsh(remotePath: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val client = sftpClient ?: return@withContext Result.failure(Exception("SFTP not connected"))
            DebugLogger.d("SftpClient2", "deleteDirectoryRecursive: $remotePath")
            val semaphore = Semaphore(DELETE_PIPELINE_DEPTH)
            val result =
                try {
                    coroutineScope { deleteDirectoryRecursive(client, remotePath, semaphore) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            if (result.isSuccess) {
                DebugLogger.i("SftpClient2", "✅ delete OK: $remotePath")
            } else {
                DebugLogger.e("SftpClient2", "❌ delete falló: $remotePath: ${result.exceptionOrNull()?.message}")
            }
            result
        }

    /**
     * One directory level of the recursive delete: lists [path], then deletes every entry
     * (file removal or recursive subdirectory delete) concurrently — each acquiring
     * [semaphore] first so the total number of in-flight SFTP requests across the *entire*
     * recursive walk (not just this level) stays bounded, regardless of how wide or deep
     * the tree is. If any entry fails, the first failure encountered is returned (siblings
     * already in flight are still awaited via [kotlinx.coroutines.awaitAll] so the
     * coroutineScope doesn't leak jobs, but their individual results beyond the first
     * failure are not surfaced separately).
     */
    private suspend fun deleteDirectoryRecursive(
        client: SftpClient,
        path: String,
        semaphore: Semaphore,
    ): Result<Unit> {
        val cleanPath = path.trimEnd('/')
        val entries =
            when (val r = client.listdir(cleanPath)) {
                is SftpResult.Success -> r.value
                else -> return mapResult(r)
            }
            .filter { it.filename != "." && it.filename != ".." }

        val results =
            coroutineScope {
                entries
                    .map { entry ->
                        async {
                            val childPath = "$cleanPath/${entry.filename}"
                            val isDir = isDirectoryFromPermissions(entry.attrs.permissions) || entry.longname.startsWith("d")
                            if (isDir) {
                                // Do NOT hold semaphore permit across recursive walk to prevent deadlock
                                deleteDirectoryRecursive(client, childPath, semaphore)
                            } else {
                                // Bounded concurrency for leaf file removal
                                semaphore.withPermit {
                                    mapResult(client.remove(childPath))
                                }
                            }
                        }
                    }.awaitAll()
            }

        results.firstOrNull { it.isFailure }?.let { return it }

        return semaphore.withPermit { mapResult(client.rmdir(cleanPath)) }
    }
}

/**
 * Map SftpResult<T> to Result<Unit> preserving error info.
 *
 * `internal` (rather than `private`) so unit tests in this module can
 * exercise the mapping directly without exercising real SFTP I/O. Not part
 * of the public API.
 */
internal fun <T> mapResult(result: SftpResult<T>): Result<Unit> =
    when (result) {
        is SftpResult.Success -> {
            Result.success(Unit)
        }

        is SftpResult.ServerError -> {
            Result.failure(
                IOException("SFTP server error: ${result.message}"),
            )
        }

        is SftpResult.ProtocolError -> {
            Result.failure(
                IOException("SFTP protocol error: ${result.message}"),
            )
        }

        is SftpResult.IoError -> {
            Result.failure(
                result.cause as? Exception ?: IOException(result.cause.message ?: "SFTP I/O error"),
            )
        }
    }

/**
 * Convert SftpResult to Exception.
 */
private fun SftpResult<*>.toException(): Exception =
    when (this) {
        is SftpResult.Success<*> -> IOException("Operation succeeded but returned value (unexpected)")
        is SftpResult.ServerError -> IOException("SFTP server error: $message")
        is SftpResult.ProtocolError -> IOException("SFTP protocol error: $message")
        is SftpResult.IoError -> cause as? Exception ?: IOException(cause.message ?: "SFTP I/O error")
    }

/**
 * Check if the given permissions indicate a directory.
 * S_IFMT (0xF000) mask with S_IFDIR (0x4000).
 */
/**
 * Turns a raw directory listing into the entries the app shows: drops "." and "..", marks
 * symbolic links and whether each points to a folder, and sorts folders (and links to folders)
 * first, then by name.
 */
internal suspend fun listingToEntries(
    client: SftpClient,
    listing: List<SftpDirectoryEntry>,
    parentPath: String,
): List<SftpEntry> {
    val listed = listing.filter { it.filename != "." && it.filename != ".." }
    val linkTargetsAreDirs = resolveLinkTargets(client, listed, parentPath)
    return listed
        .map { entry -> convertEntry(entry, parentPath, linkTargetsAreDirs[entry.filename] == true) }
        .sortedWith(compareBy({ !it.opensAsDirectory }, { it.name.lowercase() }))
}

/**
 * For each symbolic link in a listing, follows it with STAT to learn whether its target is a
 * directory. READDIR reports the link's own attributes (S_IFLNK), so without this a link to a
 * folder looked like a plain file. Broken or unreadable links count as files.
 */
private suspend fun resolveLinkTargets(
    client: SftpClient,
    entries: List<SftpDirectoryEntry>,
    parentPath: String,
): Map<String, Boolean> {
    val links = entries.filter { isSymlinkEntry(it) }
    if (links.isEmpty()) return emptyMap()
    val semaphore = Semaphore(LINK_STAT_CONCURRENCY)
    return coroutineScope {
        links
            .map { entry ->
                async {
                    semaphore.withPermit {
                        val target = client.stat(childPath(parentPath, entry.filename))
                        if (target is SftpResult.IoError && target.cause is CancellationException) {
                            throw target.cause
                        }
                        entry.filename to
                            (target is SftpResult.Success && isDirectoryFromPermissions(target.value.permissions))
                    }
                }
            }.awaitAll()
            .toMap()
    }
}

/**
 * Convert SftpDirectoryEntry to SftpEntry.
 */
private fun convertEntry(
    entry: SftpDirectoryEntry,
    parentPath: String,
    linkToDirectory: Boolean,
): SftpEntry {
    val attrs = entry.attrs
    return SftpEntry(
        name = entry.filename,
        path = childPath(parentPath, entry.filename),
        isDirectory = isDirectoryFromPermissions(attrs.permissions),
        isSymlink = isSymlinkEntry(entry),
        size = attrs.size ?: 0L,
        permissions = attrs.permissions?.toString(),
        modifiedTime = (attrs.mtime?.toLong() ?: 0L) * 1000L,
        isLinkToDirectory = linkToDirectory,
    )
}

private fun childPath(
    parentPath: String,
    name: String,
): String = if (parentPath.endsWith("/")) "$parentPath$name" else "$parentPath/$name"

private fun isDirectoryFromPermissions(permissions: Int?): Boolean = permissions != null && (permissions and 0xF000) == 0x4000

private fun isSymlinkFromPermissions(permissions: Int?): Boolean = permissions != null && (permissions and 0xF000) == 0xA000

/**
 * A listing entry is a link when its mode says S_IFLNK. Servers that send no permissions are
 * judged by the `ls -l` style long name instead ("lrwxrwxrwx ...").
 */
private fun isSymlinkEntry(entry: SftpDirectoryEntry): Boolean =
    isSymlinkFromPermissions(entry.attrs.permissions) ||
        (entry.attrs.permissions == null && entry.longname.startsWith("l"))

/** How many symbolic links of one listing are followed at the same time. */
private const val LINK_STAT_CONCURRENCY = 8

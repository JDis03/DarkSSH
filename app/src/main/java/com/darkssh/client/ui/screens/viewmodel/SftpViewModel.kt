package com.darkssh.client.ui.screens.viewmodel

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.net.toFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.darkssh.client.R
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.repository.HostRepository
import com.darkssh.client.data.repository.KnownHostRepository
import com.darkssh.client.data.repository.PubkeyRepository
import com.darkssh.client.service.CredentialStore
import com.darkssh.client.transport.ISftpClient
import com.darkssh.client.util.DebugLogger
import com.darkssh.client.transport.SftpAuthState
import com.darkssh.client.transport.cbssh.SftpClient2
import com.darkssh.client.transport.SftpEntry
import com.darkssh.client.transport.TransferProgress
import com.darkssh.client.ui.MainActivity
import com.darkssh.client.util.PubkeyUtils
import com.darkssh.client.util.SftpOpenFileUtils
import com.darkssh.client.worker.UploadWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.OutputStream
import java.security.KeyPair
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

sealed class DownloadTarget {
    abstract val fileName: String
    abstract val displayPath: String

    data class MediaStore(
        override val fileName: String,
    ) : DownloadTarget() {
        override val displayPath: String get() = "Downloads/$fileName"
    }

    data class FileTarget(
        override val fileName: String,
        val file: java.io.File,
    ) : DownloadTarget() {
        override val displayPath: String get() = file.absolutePath
    }
}

enum class SortBy { NAME, SIZE, DATE, TYPE }

data class SftpUiState(
    val currentPath: String = "/",
    val homeDirectory: String = "/", // User's home directory (~)
    val entries: List<SftpEntry> = emptyList(),
    val allEntries: List<SftpEntry> = emptyList(),
    val showHiddenFiles: Boolean = false,
    val sortBy: SortBy = SortBy.NAME,
    val sortAscending: Boolean = true,
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val error: String? = null,
    val message: String? = null,
    val pathStack: List<String> = emptyList(),
    val selectedEntries: Set<String> = emptySet(),
    val transfers: List<TransferInfo> = emptyList(),
    val authState: SftpAuthState = SftpAuthState.Idle,
    val host: Host? = null,
    val renameConflict: RenameConflict? = null,
    val downloadConflict: DownloadConflict? = null,
    val hostKeyPrompt: HostKeyPrompt? = null,
    val keyPassphrasePrompt: KeyPassphrasePrompt? = null,
)

/**
 * An SFTP host key was seen for the first time (or a stored key would need to
 * change) and needs the user's explicit accept/reject before the connection
 * proceeds. Mirrors the terminal's host-key-verification prompt, but SFTP has
 * no [com.darkssh.client.service.TerminalBridge] to trigger it through, so it
 * flows through [SftpUiState] + [SftpViewModel.respondToHostKeyPrompt] instead.
 */
data class HostKeyPrompt(
    val hostname: String,
    val port: Int,
    val algorithm: String,
    val fingerprints: String,
)

/**
 * The SSH key assigned to this host ([Host.pubkeyId]) is passphrase-encrypted
 * and needs unlocking before [ISftpClient.connectWithKey] can be attempted.
 */
data class KeyPassphrasePrompt(
    val keyNickname: String,
)

data class RenameConflict(
    val entry: SftpEntry,
    val newName: String,
    val targetPath: String,
)

data class DownloadConflict(
    val remotePath: String,
    val fileName: String,
)

enum class TransferStatus { ACTIVE, COMPLETED, FAILED, CANCELLED }

data class TransferInfo(
    val id: Long,
    val fileName: String,
    val remotePath: String,
    val localPath: String,
    val isDownload: Boolean,
    val status: TransferStatus = TransferStatus.ACTIVE,
    val error: String? = null,
    val progress: TransferProgress? = null,
) {
    val isComplete: Boolean get() = status != TransferStatus.ACTIVE
}

@HiltViewModel
class SftpViewModel
    @Inject
    constructor(
        application: Application,
        private val hostRepository: HostRepository,
        private val knownHostRepository: KnownHostRepository,
        private val pubkeyRepository: PubkeyRepository,
    ) : AndroidViewModel(application) {
        companion object {
            // Made internal for access from SftpTransferService and UploadWorker
            internal val activeClients = ConcurrentHashMap<Long, ISftpClient>()

            // Global transfer state (survives ViewModel recreation)
            private val activeTransfers = ConcurrentHashMap<String, TransferProgress>()

            // Unlocked key pairs cached by Pubkey.nickname, so a reconnect doesn't
            // re-prompt for an encrypted key's passphrase. Mirrors
            // TerminalService.loadedKeypairs (the terminal's equivalent cache).
            private val loadedKeypairs = ConcurrentHashMap<String, KeyPair>()

            // Active WorkManager upload jobs (for observing progress)
            private val activeWorkIds = ConcurrentHashMap<Long, UUID>()

            fun setActiveTransfer(
                key: String,
                progress: TransferProgress?,
            ) {
                if (progress != null) {
                    activeTransfers[key] = progress
                } else {
                    activeTransfers.remove(key)
                }
            }

            fun getActiveTransfer(key: String): TransferProgress? = activeTransfers[key]

            fun hasActiveTransfers(): Boolean = activeTransfers.isNotEmpty()

            fun setActiveWorkId(
                hostId: Long,
                workId: UUID?,
            ) {
                if (workId != null) {
                    activeWorkIds[hostId] = workId
                } else {
                    activeWorkIds.remove(hostId)
                }
            }

            fun getActiveWorkId(hostId: Long): UUID? = activeWorkIds[hostId]
        }

        private val _uiState = MutableStateFlow(SftpUiState())
        val uiState: StateFlow<SftpUiState> = _uiState.asStateFlow()

        private val _openFileEvents = Channel<File>(Channel.BUFFERED)
        val openFileEvents = _openFileEvents.receiveAsFlow()

        private var sftpClient: ISftpClient?
            get() = _uiState.value.host?.let { activeClients[it.id] }
            set(value) {
                val hostId = _uiState.value.host?.id ?: return
                if (value != null) {
                    activeClients[hostId] = value
                } else {
                    activeClients.remove(hostId)
                }
            }
        private var transferIdCounter = 0L
        private var downloadNotificationId = 1000
        private val transferJobs = java.util.concurrent.ConcurrentHashMap<Long, kotlinx.coroutines.Job>()

        private var pendingRename: PendingRename? = null

        data class PendingRename(
            val entry: SftpEntry,
            val newName: String,
        )

        private var pendingHostKeyResponse: CompletableDeferred<Boolean>? = null
        private var pendingPassphraseResponse: CompletableDeferred<String?>? = null

        /**
         * Called by [SftpClient2][com.darkssh.client.transport.cbssh.SftpClient2] (via
         * [SftpClientFactory]) the first time a host's key is seen. Surfaces
         * [SftpUiState.hostKeyPrompt] for the screen to render a confirmation dialog
         * and suspends until [respondToHostKeyPrompt] resolves it.
         */
        private suspend fun promptForUnknownHostKey(
            algorithm: String,
            fingerprints: String,
        ): Boolean {
            val h = _uiState.value.host ?: return false
            DebugLogger.i(
                "SftpHostKey",
                "📋 Showing host key prompt for ${h.hostname}:${h.port} algo=$algorithm",
            )
            val deferred = CompletableDeferred<Boolean>()
            pendingHostKeyResponse = deferred
            _uiState.value =
                _uiState.value.copy(
                    hostKeyPrompt = HostKeyPrompt(h.hostname, h.port, algorithm, fingerprints),
                )
            return deferred.await()
        }

        /** User responded to [SftpUiState.hostKeyPrompt] (accept or reject the key). */
        fun respondToHostKeyPrompt(accept: Boolean) {
            DebugLogger.i("SftpHostKey", "👆 User responded to host key prompt: accept=$accept")
            _uiState.value = _uiState.value.copy(hostKeyPrompt = null)
            pendingHostKeyResponse?.complete(accept)
            pendingHostKeyResponse = null
        }

        /**
         * Prompts for an encrypted key's passphrase and suspends until
         * [respondToKeyPassphrase] resolves it. Returns null if the user cancels.
         */
        private suspend fun promptForKeyPassphrase(keyNickname: String): String? {
            val deferred = CompletableDeferred<String?>()
            pendingPassphraseResponse = deferred
            _uiState.value = _uiState.value.copy(keyPassphrasePrompt = KeyPassphrasePrompt(keyNickname))
            return deferred.await()
        }

        /** User responded to [SftpUiState.keyPassphrasePrompt] (passphrase or null to cancel). */
        fun respondToKeyPassphrase(passphrase: String?) {
            _uiState.value = _uiState.value.copy(keyPassphrasePrompt = null)
            pendingPassphraseResponse?.complete(passphrase)
            pendingPassphraseResponse = null
        }

        /**
         * Resolves and unlocks the SSH key assigned to [h] (`h.pubkeyId`), prompting
         * for its passphrase if encrypted and not already cached. Returns null (and
         * does NOT fall back to password auth) if the host has no assigned key, the
         * key can't be found, or unlocking fails/cancels — mirrors `SSH.kt`'s
         * `tryHostPubkeyAuth`: a host with an explicitly assigned key only ever
         * authenticates with that key.
         */
        private suspend fun resolveKeyPairForHost(h: Host): KeyPair? {
            val pubkeyId = h.pubkeyId ?: return null
            DebugLogger.i(
                "SftpKeyAuth",
                "🔐 Resolving assigned key (pubkeyId=$pubkeyId) for ${h.hostname}",
            )
            val pubkey =
                pubkeyRepository.getPubkeyById(pubkeyId) ?: run {
                    DebugLogger.w(
                        "SftpKeyAuth",
                        "❌ Host has pubkeyId=$pubkeyId but no matching key was found (deleted?)",
                    )
                    return null
                }

            loadedKeypairs[pubkey.nickname]?.let {
                DebugLogger.i("SftpKeyAuth", "♻️ Using cached unlocked key '${pubkey.nickname}'")
                return it
            }

            var password: String? = null
            if (pubkey.encrypted) {
                DebugLogger.i("SftpKeyAuth", "🔒 Key '${pubkey.nickname}' is encrypted, prompting for passphrase")
                password = promptForKeyPassphrase(pubkey.nickname)
                if (password == null) {
                    DebugLogger.i("SftpKeyAuth", "🚫 Key unlock prompt cancelled for '${pubkey.nickname}'")
                    return null
                }
            }

            val unlocked =
                PubkeyUtils.convertToKeyPair(pubkey, password) ?: run {
                    DebugLogger.e("SftpKeyAuth", "❌ Failed to unlock key '${pubkey.nickname}' (wrong passphrase?)")
                    return null
                }
            loadedKeypairs[pubkey.nickname] = unlocked
            DebugLogger.i("SftpKeyAuth", "✅ Key '${pubkey.nickname}' unlocked successfully")
            return unlocked
        }

        private fun createSftpClient(h: Host): ISftpClient =
            SftpClient2(h, knownHostRepository, ::promptForUnknownHostKey)

        fun initialize(hostId: Long) {
            val existingHost = _uiState.value.host
            if (existingHost != null) {
                // Already initialized, check if we have an active client
                val client = activeClients[hostId]
                if (client != null && client.isConnected) {
                    _uiState.value = _uiState.value.copy(authState = SftpAuthState.Authenticated)

                    // Restore active WorkManager upload if exists
                    val workId = getActiveWorkId(hostId)
                    if (workId != null) {
                        val workManager = WorkManager.getInstance(getApplication())
                        viewModelScope.launch {
                            val workInfo = workManager.getWorkInfoById(workId).get()
                            if (workInfo != null && !workInfo.state.isFinished) {
                                // Work is still running, resume observing it
                                val fileName = "file"
                                val resumedTransferId = ++transferIdCounter
                                addTransfer(
                                    TransferInfo(
                                        id = resumedTransferId,
                                        fileName = fileName,
                                        remotePath = "",
                                        localPath = "",
                                        isDownload = false,
                                    ),
                                )
                                observeUploadWork(workManager, workId, fileName, hostId, resumedTransferId)
                                Timber.d("Resumed observing upload work: $workId")
                            } else {
                                // Work is finished or not found, clear it
                                setActiveWorkId(hostId, null)
                            }
                        }
                    }

                    // Don't reload if we already have entries (user can pull-to-refresh if needed)
                    if (_uiState.value.entries.isNotEmpty()) return

                    listDirectory(_uiState.value.currentPath)
                    return
                }
            }

            viewModelScope.launch {
                val h =
                    hostRepository.getHostById(hostId) ?: run {
                        _uiState.value = _uiState.value.copy(error = "Host not found")
                        return@launch
                    }

                // Load saved preferences
                val savedSortBy =
                    com.darkssh.client.util.AppPreferences
                        .getSftpSortBy(getApplication())
                val savedSortAscending =
                    com.darkssh.client.util.AppPreferences
                        .getSftpSortAscending(getApplication())
                val savedShowHidden =
                    com.darkssh.client.util.AppPreferences
                        .getSftpShowHidden(getApplication())

                _uiState.value =
                    _uiState.value.copy(
                        host = h,
                        sortBy = SortBy.valueOf(savedSortBy),
                        sortAscending = savedSortAscending,
                        showHiddenFiles = savedShowHidden,
                    )

                // Check if there's an existing connection from previous session
                val existing = activeClients[hostId]
                if (existing != null && existing.isConnected) {
                    sftpClient = existing
                    _uiState.value = _uiState.value.copy(authState = SftpAuthState.Authenticated)
                    val pwd = existing.pwd()
                    _uiState.value = _uiState.value.copy(currentPath = pwd, homeDirectory = pwd)
                    listDirectory(pwd)
                    return@launch
                }

                if (h.pubkeyId != null) {
                    // Host has an assigned SSH key — always try that key, never fall
                    // back to password (matches SSH.kt's terminal behavior).
                    connectUsingHostKey(h)
                } else {
                    val storedPassword = CredentialStore.getPassword(hostId)
                    if (storedPassword != null) {
                        connectWithPassword(storedPassword)
                    } else {
                        _uiState.value = _uiState.value.copy(authState = SftpAuthState.NeedsPassword(h.hostname, h.username))
                    }
                }
            }
        }

        fun connectWithPassword(password: String) {
            val h = _uiState.value.host ?: return
            CredentialStore.putPassword(h.id, password, remember = h.stayConnected)

            viewModelScope.launch {
                _uiState.value = _uiState.value.copy(authState = SftpAuthState.Connecting, error = null)

                val client = createSftpClient(h)
                val result = client.connectWithPassword(password)

                if (result.isSuccess) {
                    activeClients[h.id] = client
                    _uiState.value = _uiState.value.copy(authState = SftpAuthState.Authenticated)
                    val pwd = client.pwd()
                    _uiState.value = _uiState.value.copy(currentPath = pwd, homeDirectory = pwd)
                    listDirectory(pwd)
                } else {
                    _uiState.value =
                        _uiState.value.copy(
                            authState = SftpAuthState.Failed(result.exceptionOrNull()?.message ?: "Authentication failed"),
                        )
                }
            }
        }

        /**
         * Connects using the SSH key assigned to [h] ([Host.pubkeyId]), unlocking it
         * first if encrypted. Does not fall back to password auth on failure — a host
         * with an explicitly assigned key only ever authenticates with that key,
         * matching `SSH.kt`'s `tryHostPubkeyAuth` behavior on the terminal side.
         */
        private fun connectUsingHostKey(h: Host) {
            DebugLogger.i("SftpKeyAuth", "🚀 connectUsingHostKey: ${h.hostname} (pubkeyId=${h.pubkeyId})")
            viewModelScope.launch {
                _uiState.value = _uiState.value.copy(authState = SftpAuthState.Connecting, error = null)

                val keyPair = resolveKeyPairForHost(h)
                if (keyPair == null) {
                    DebugLogger.e("SftpKeyAuth", "❌ Could not resolve/unlock key for ${h.hostname}, aborting connect")
                    _uiState.value =
                        _uiState.value.copy(
                            authState = SftpAuthState.Failed("Could not unlock the SSH key assigned to this host"),
                        )
                    return@launch
                }

                val client = createSftpClient(h)
                val result = client.connectWithKey(keyPair)

                if (result.isSuccess) {
                    DebugLogger.i("SftpKeyAuth", "✅ Key auth succeeded for ${h.hostname}")
                    activeClients[h.id] = client
                    _uiState.value = _uiState.value.copy(authState = SftpAuthState.Authenticated)
                    val pwd = client.pwd()
                    _uiState.value = _uiState.value.copy(currentPath = pwd, homeDirectory = pwd)
                    listDirectory(pwd)
                } else {
                    DebugLogger.e(
                        "SftpKeyAuth",
                        "❌ Key auth FAILED for ${h.hostname}: ${result.exceptionOrNull()?.message}",
                        result.exceptionOrNull(),
                    )
                    _uiState.value =
                        _uiState.value.copy(
                            authState = SftpAuthState.Failed(result.exceptionOrNull()?.message ?: "Key authentication failed"),
                        )
                }
            }
        }

        fun dismissAuthError() {
            val h = _uiState.value.host ?: return
            if (h.pubkeyId != null) {
                // Key-based hosts have nothing to prompt for — retry the key directly.
                connectUsingHostKey(h)
            } else {
                _uiState.value = _uiState.value.copy(authState = SftpAuthState.NeedsPassword(h.hostname, h.username))
            }
        }

        private fun filterEntries(
            entries: List<SftpEntry>,
            showHidden: Boolean,
        ): List<SftpEntry> {
            val filtered = if (showHidden) entries else entries.filterNot { it.name.startsWith(".") }
            val s = _uiState.value.sortBy
            val asc = _uiState.value.sortAscending
            val comparator: Comparator<SftpEntry> =
                when (s) {
                    SortBy.NAME -> compareBy<SftpEntry> { it.name.lowercase() }
                    SortBy.SIZE -> compareBy<SftpEntry> { if (it.opensAsDirectory) Long.MIN_VALUE else it.size }
                    SortBy.DATE -> compareBy<SftpEntry> { it.modifiedTime ?: Long.MIN_VALUE }
                    SortBy.TYPE -> compareBy<SftpEntry> { if (it.opensAsDirectory) 0 else 1 }.thenBy { it.name.lowercase() }
                }
            return if (asc) filtered.sortedWith(comparator) else filtered.sortedWith(comparator.reversed())
        }

        fun changeSortStyle(sortBy: SortBy) {
            val current = _uiState.value
            val ascending = if (current.sortBy == sortBy) !current.sortAscending else true
            _uiState.value = current.copy(sortBy = sortBy, sortAscending = ascending)
            _uiState.value =
                _uiState.value.copy(
                    entries = filterEntries(current.allEntries, current.showHiddenFiles),
                )

            // Save preferences
            com.darkssh.client.util.AppPreferences
                .setSftpSortBy(getApplication(), sortBy.name)
            com.darkssh.client.util.AppPreferences
                .setSftpSortAscending(getApplication(), ascending)
        }

        fun toggleShowHiddenFiles() {
            val current = _uiState.value
            val showHidden = !current.showHiddenFiles

            // Save preference
            com.darkssh.client.util.AppPreferences
                .setSftpShowHidden(getApplication(), showHidden)

            _uiState.value =
                current.copy(
                    showHiddenFiles = showHidden,
                    entries = filterEntries(current.allEntries, showHidden),
                )
        }

        fun listDirectory(path: String) {
            viewModelScope.launch {
                _uiState.value = _uiState.value.copy(isLoading = true, isRefreshing = false, error = null)

                if (tryReconnectIfNeeded().not()) return@launch

                val result =
                    sftpClient?.ls(path) ?: run {
                        _uiState.value = _uiState.value.copy(isLoading = false, error = "SFTP not connected")
                        return@launch
                    }

                result
                    .onSuccess { entries ->
                        val showHidden = _uiState.value.showHiddenFiles
                        _uiState.value =
                            _uiState.value.copy(
                                allEntries = entries,
                                entries = filterEntries(entries, showHidden),
                                isLoading = false,
                                isRefreshing = false,
                                currentPath = path,
                                selectedEntries = emptySet(),
                            )
                    }.onFailure { e ->
                        _uiState.value =
                            _uiState.value.copy(
                                isLoading = false,
                                isRefreshing = false,
                                error = e.message,
                            )
                    }
            }
        }

        private suspend fun tryReconnectIfNeeded(): Boolean {
            val hostId = _uiState.value.host?.id ?: return false
            val existing = activeClients[hostId]
            if (existing != null && existing.isConnected) return true

            val h = _uiState.value.host ?: return false

            return try {
                val c = createSftpClient(h)
                val connected =
                    if (h.pubkeyId != null) {
                        val keyPair = resolveKeyPairForHost(h) ?: return false
                        c.connectWithKey(keyPair).isSuccess
                    } else {
                        val password = CredentialStore.getPassword(h.id) ?: return false
                        c.connectWithPassword(password).isSuccess
                    }
                if (connected) {
                    activeClients[hostId] = c
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
        }

        fun refreshCurrentDirectory() {
            val path = _uiState.value.currentPath
            if (path.isNotEmpty()) {
                _uiState.value = _uiState.value.copy(isRefreshing = true)
                listDirectory(path)
            }
        }

        fun navigateTo(path: String) {
            val current = _uiState.value.currentPath
            _uiState.value =
                _uiState.value.copy(
                    pathStack = _uiState.value.pathStack + current,
                )
            listDirectory(path)
        }

        fun navigateUp() {
            val current = _uiState.value.currentPath
            if (current == "/") return

            val parent = current.substringBeforeLast('/', "/").ifEmpty { "/" }
            _uiState.value =
                _uiState.value.copy(
                    pathStack = _uiState.value.pathStack + current,
                )
            listDirectory(parent)
        }

        fun navigateHome() {
            val home = _uiState.value.homeDirectory
            if (home != _uiState.value.currentPath) {
                listDirectory(home)
            }
        }

        fun toggleSelection(path: String) {
            val current = _uiState.value.selectedEntries
            _uiState.value =
                _uiState.value.copy(
                    selectedEntries = if (path in current) current - path else current + path,
                )
        }

        fun clearSelection() {
            _uiState.value = _uiState.value.copy(selectedEntries = emptySet())
        }

        fun requestDownload(
            remotePath: String,
            fileName: String,
        ) {
            val target = resolveDownloadTarget(fileName)

            if (targetExists(target)) {
                _uiState.value =
                    _uiState.value.copy(
                        downloadConflict = DownloadConflict(remotePath, fileName),
                    )
            } else {
                startDownload(remotePath, target)
            }
        }

        fun requestOpenFile(
            remotePath: String,
            fileName: String,
        ) {
            val hostId = _uiState.value.host?.id
            if (hostId == null) {
                _uiState.value = _uiState.value.copy(error = "SFTP not connected")
                return
            }

            val app = getApplication<Application>()
            val cacheDirectory = File(app.cacheDir, "sftp-open/$hostId")
            if (!cacheDirectory.exists() && !cacheDirectory.mkdirs()) {
                _uiState.value = _uiState.value.copy(error = "Could not prepare file cache")
                return
            }
            viewModelScope.launch(Dispatchers.IO) {
                SftpOpenFileUtils.pruneExpiredCacheEntries(cacheDirectory)
            }

            val requestDirectory = File(cacheDirectory, UUID.randomUUID().toString())
            if (!requestDirectory.mkdirs()) {
                _uiState.value = _uiState.value.copy(error = "Could not prepare file cache")
                return
            }

            val safeFileName = SftpOpenFileUtils.safeCacheFileName(fileName)
            val target = DownloadTarget.FileTarget(fileName, File(requestDirectory, safeFileName))
            startDownload(remotePath, target, openAfterDownload = true)
        }

        fun confirmDownloadOverwrite() {
            val conflict = _uiState.value.downloadConflict ?: return
            _uiState.value = _uiState.value.copy(downloadConflict = null)
            val target = resolveDownloadTarget(conflict.fileName)
            startDownload(conflict.remotePath, target)
        }

        fun dismissDownloadConflict() {
            _uiState.value = _uiState.value.copy(downloadConflict = null)
        }

        private fun resolveDownloadTarget(fileName: String): DownloadTarget {
            val app = getApplication<Application>()
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                DownloadTarget.MediaStore(fileName)
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val subdir = File(dir, "DarkSSH")
                if (!subdir.exists()) subdir.mkdirs()
                DownloadTarget.FileTarget(fileName, File(subdir, fileName))
            }
        }

        private fun targetExists(target: DownloadTarget): Boolean {
            val app = getApplication<Application>()
            return if (target is DownloadTarget.MediaStore) {
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val projection = arrayOf(MediaStore.Downloads._ID)
                val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
                val selectionArgs = arrayOf(target.fileName)
                var exists = false
                app.contentResolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
                    exists = cursor.count > 0
                }
                exists
            } else {
                (target as DownloadTarget.FileTarget).file.exists()
            }
        }

        private fun startDownload(
            remotePath: String,
            target: DownloadTarget,
            openAfterDownload: Boolean = false,
        ) {
            val app = getApplication<Application>()
            val notifId = downloadNotificationId++
            createDownloadNotificationChannel(app)
            showDownloadNotification(app, notifId, target.fileName, 0L, 0L)

            Timber.d("[DL] startDownload: ${target.fileName} remotePath=$remotePath target=${target::class.simpleName}")
            val id = ++transferIdCounter
            val job =
                viewModelScope.launch(Dispatchers.IO) {
                    addTransfer(
                        TransferInfo(
                            id = id,
                            fileName = target.fileName,
                            remotePath = remotePath,
                            localPath = target.displayPath,
                            isDownload = true,
                        ),
                    )

                    val result =
                        try {
                            when (target) {
                                is DownloadTarget.MediaStore -> {
                                    downloadViaMediaStore(remotePath, target, app, notifId) { progress ->
                                        updateTransferProgress(id, progress)
                                        showDownloadNotification(app, notifId, target.fileName, progress.transferred, progress.total)
                                    }
                                }

                                is DownloadTarget.FileTarget -> {
                                    sftpClient?.downloadFile(remotePath, target.file) { progress ->
                                        updateTransferProgress(id, progress)
                                        showDownloadNotification(app, notifId, target.fileName, progress.transferred, progress.total)
                                    } ?: Result.failure(Exception("SFTP not connected"))
                                }
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            Timber.d("Download cancelled: ${target.fileName}")
                            // Clear notification on cancel
                            val notificationManager =
                                app.getSystemService(
                                    android.content.Context.NOTIFICATION_SERVICE,
                                ) as android.app.NotificationManager
                            notificationManager.cancel(notifId)
                            Result.failure(e)
                        }

                    withContext(Dispatchers.Main + NonCancellable) {
                        transferJobs.remove(id)
                        val cancelled =
                            result.exceptionOrNull() is kotlinx.coroutines.CancellationException ||
                                _uiState.value.transfers.any { transfer ->
                                    transfer.id == id && transfer.status == TransferStatus.CANCELLED
                                }
                        if (cancelled) {
                            if (openAfterDownload && target is DownloadTarget.FileTarget) cleanupOpenTarget(target.file)
                            updateTransfer(id, TransferStatus.CANCELLED)
                        } else if (result.isSuccess) {
                            updateTransfer(id, TransferStatus.COMPLETED)
                            if (openAfterDownload && target is DownloadTarget.FileTarget) {
                                val eventResult = _openFileEvents.trySend(target.file)
                                if (eventResult.isSuccess) {
                                    _uiState.value = _uiState.value.copy(message = "Ready to open: ${target.fileName}")
                                } else {
                                    cleanupOpenTarget(target.file)
                                    _uiState.value = _uiState.value.copy(error = "Could not open ${target.fileName}")
                                }
                            } else {
                                _uiState.value = _uiState.value.copy(message = "Downloaded: ${target.fileName}")
                            }
                            showDownloadCompleteNotification(app, notifId, target.fileName)
                        } else {
                            if (openAfterDownload && target is DownloadTarget.FileTarget) cleanupOpenTarget(target.file)
                            updateTransfer(id, TransferStatus.FAILED, result.exceptionOrNull()?.message)
                            _uiState.value = _uiState.value.copy(error = result.exceptionOrNull()?.message ?: "Download failed")
                            showDownloadFailedNotification(app, notifId, target.fileName)
                        }
                    }
                }
            transferJobs[id] = job
        }

        private fun cleanupOpenTarget(file: File) {
            file.delete()
            file.parentFile?.delete()
        }

        private suspend fun downloadViaMediaStore(
            remotePath: String,
            target: DownloadTarget.MediaStore,
            app: Application,
            notifId: Int,
            onProgress: ((TransferProgress) -> Unit)?,
        ): Result<Unit> =
            withContext(Dispatchers.IO) {
                try {
                    Timber.d("[DL] downloadViaMediaStore: ${target.fileName}")
                    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI

                    // Find existing entry with same name
                    val projection = arrayOf(MediaStore.Downloads._ID)
                    val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
                    val selectionArgs = arrayOf(target.fileName)
                    var existingUri: android.net.Uri? = null
                    app.contentResolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                            existingUri = android.content.ContentUris.withAppendedId(collection, id)
                        }
                    }

                    val uri =
                        existingUri ?: run {
                            val values =
                                ContentValues().apply {
                                    put(MediaStore.Downloads.DISPLAY_NAME, target.fileName)
                                    put(MediaStore.Downloads.MIME_TYPE, SftpOpenFileUtils.downloadMimeType(target.fileName))
                                    put(MediaStore.Downloads.IS_PENDING, 1)
                                }
                            app.contentResolver.insert(collection, values)
                                ?: return@withContext Result.failure(Exception("Failed to create download entry"))
                        }

                    if (existingUri != null) {
                        val values =
                            ContentValues().apply {
                                put(MediaStore.Downloads.IS_PENDING, 1)
                            }
                        app.contentResolver.update(uri, values, null, null)
                    }

                    val outputStream =
                        app.contentResolver.openOutputStream(uri, "wt")
                            ?: run {
                                Timber.e("[DL] Cannot open MediaStore outputStream for ${target.fileName}")
                                if (existingUri == null) {
                                    app.contentResolver.delete(uri, null, null)
                                }
                                return@withContext Result.failure(Exception("Cannot open output stream"))
                            }

                    Timber.d("[DL] MediaStore URI ready: $uri, calling downloadToStream")
                    try {
                        outputStream.use { stream ->
                            val result = sftpClient?.downloadToStream(remotePath, stream, onProgress)
                            Timber.d(
                                "[DL] downloadToStream returned: success=${result?.isSuccess} failure=${result?.exceptionOrNull()?.message}",
                            )
                            if (result?.isFailure == true) {
                                if (existingUri == null) {
                                    app.contentResolver.delete(uri, null, null)
                                }
                                return@withContext result
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        if (existingUri == null) {
                            runCatching { app.contentResolver.delete(uri, null, null) }
                        }
                        throw e
                    } catch (e: Exception) {
                        if (existingUri == null) {
                            app.contentResolver.delete(uri, null, null)
                        }
                        return@withContext Result.failure(e)
                    }

                    val values =
                        ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }
                    app.contentResolver.update(uri, values, null, null)
                    Result.success(Unit)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Failed to download via MediaStore: $remotePath")
                    Result.failure(e)
                }
            }

        private fun createDownloadNotificationChannel(app: Application) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

            val channel =
                NotificationChannel(
                    "sftp_downloads",
                    "SFTP Downloads",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "SFTP file download progress"
                }
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        private fun createUploadNotificationChannel(app: Application) {
            val channel =
                NotificationChannel(
                    "sftp_uploads",
                    "SFTP Uploads",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "SFTP file upload progress"
                }
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        private fun showDownloadNotification(
            app: Application,
            notifId: Int,
            fileName: String,
            transferred: Long,
            total: Long,
        ) {
            val manager = app.getSystemService(NotificationManager::class.java)
            val intent =
                Intent(app, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            val pendingIntent =
                PendingIntent.getActivity(
                    app,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val builder =
                NotificationCompat
                    .Builder(app, "sftp_downloads")
                    .setContentTitle("Downloading: $fileName")
                    .setSmallIcon(R.drawable.ic_notification)
                    .setOngoing(true)
                    .setContentIntent(pendingIntent)

            if (total > 0) {
                builder.setContentText("${formatBytes(transferred)} / ${formatBytes(total)}")
                val percent = (transferred * 100 / total).toInt()
                builder.setProgress(100, percent, false)
            } else {
                builder.setContentText("Starting...")
                builder.setProgress(100, 0, true)
            }

            manager.notify(notifId, builder.build())
        }

        private fun showDownloadCompleteNotification(
            app: Application,
            notifId: Int,
            fileName: String,
        ) {
            val manager = app.getSystemService(NotificationManager::class.java)
            val builder =
                NotificationCompat
                    .Builder(app, "sftp_downloads")
                    .setContentTitle("Download complete")
                    .setContentText(fileName)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setOngoing(false)
                    .setAutoCancel(true)

            manager.notify(notifId, builder.build())
        }

        private fun showDownloadFailedNotification(
            app: Application,
            notifId: Int,
            fileName: String,
        ) {
            val manager = app.getSystemService(NotificationManager::class.java)
            val builder =
                NotificationCompat
                    .Builder(app, "sftp_downloads")
                    .setContentTitle("Download failed")
                    .setContentText(fileName)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setOngoing(false)
                    .setAutoCancel(true)

            manager.notify(notifId, builder.build())
        }

        private fun showUploadNotification(
            app: Application,
            notifId: Int,
            fileName: String,
            transferred: Long,
            total: Long,
        ) {
            val manager = app.getSystemService(NotificationManager::class.java)
            val intent =
                Intent(app, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            val pendingIntent =
                PendingIntent.getActivity(
                    app,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val builder =
                NotificationCompat
                    .Builder(app, "sftp_uploads")
                    .setContentTitle("Uploading: $fileName")
                    .setSmallIcon(R.drawable.ic_notification)
                    .setOngoing(true)
                    .setContentIntent(pendingIntent)

            if (total > 0) {
                builder.setContentText("${formatBytes(transferred)} / ${formatBytes(total)}")
                val percent = (transferred * 100 / total).toInt()
                builder.setProgress(100, percent, false)
            } else {
                builder.setContentText("Starting...")
                builder.setProgress(100, 0, true)
            }

            manager.notify(notifId, builder.build())
        }

        private fun showUploadCompleteNotification(
            app: Application,
            notifId: Int,
            fileName: String,
        ) {
            val manager = app.getSystemService(NotificationManager::class.java)
            val builder =
                NotificationCompat
                    .Builder(app, "sftp_uploads")
                    .setContentTitle("Upload complete")
                    .setContentText(fileName)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setOngoing(false)
                    .setAutoCancel(true)

            manager.notify(notifId, builder.build())
        }

        private fun showUploadFailedNotification(
            app: Application,
            notifId: Int,
            fileName: String,
        ) {
            val manager = app.getSystemService(NotificationManager::class.java)
            val builder =
                NotificationCompat
                    .Builder(app, "sftp_uploads")
                    .setContentTitle("Upload failed")
                    .setContentText(fileName)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setOngoing(false)
                    .setAutoCancel(true)

            manager.notify(notifId, builder.build())
        }

        private fun formatBytes(bytes: Long): String =
            when {
                bytes >= 1_073_741_824 -> "%.1f GB".format(bytes / 1_073_741_824.0)
                bytes >= 1_048_576 -> "%.1f MB".format(bytes / 1_048_576.0)
                bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
                else -> "$bytes B"
            }

        fun uploadFile(
            localFile: File,
            originalName: String = localFile.name,
        ) {
            try {
                Timber.d("uploadFile called: file=$originalName, exists=${localFile.exists()}, size=${localFile.length()}")

                val basePath = _uiState.value.currentPath.trimEnd('/')
                val remotePath = "$basePath/$originalName"
                val app = getApplication<Application>()
                val hostId =
                    _uiState.value.host?.id ?: run {
                        Timber.e("No host ID available")
                        _uiState.value = _uiState.value.copy(error = "No host selected")
                        return
                    }

                Timber.d("Upload params: hostId=$hostId, remotePath=$remotePath")

                // Check if we have an active SFTP client
                val client = activeClients[hostId]
                val useWorkManager =
                    try {
                        val isConnected = client != null && client.isConnected
                        Timber.d("Client check: exists=${client != null}, connected=$isConnected")
                        isConnected
                    } catch (e: Exception) {
                        Timber.w(e, "Error checking client connection, using direct upload")
                        false
                    }

                if (useWorkManager) {
                    Timber.d("Enqueuing upload to WorkManager: $originalName")

                    val uploadWorkRequest =
                        OneTimeWorkRequestBuilder<UploadWorker>()
                            .setInputData(
                                workDataOf(
                                    UploadWorker.KEY_HOST_ID to hostId,
                                    UploadWorker.KEY_LOCAL_PATH to localFile.absolutePath,
                                    UploadWorker.KEY_REMOTE_PATH to remotePath,
                                    UploadWorker.KEY_FILE_NAME to originalName,
                                ),
                            ).build()

                    val workManager = WorkManager.getInstance(app)
                    workManager.enqueue(uploadWorkRequest)
                    setActiveWorkId(hostId, uploadWorkRequest.id)

                    // Agregar al queue de la UI
                    val transferId = ++transferIdCounter
                    addTransfer(
                        TransferInfo(
                            id = transferId,
                            fileName = originalName,
                            remotePath = remotePath,
                            localPath = localFile.absolutePath,
                            isDownload = false,
                            progress = TransferProgress(0, localFile.length(), originalName),
                        ),
                    )

                    observeUploadWork(workManager, uploadWorkRequest.id, originalName, hostId, transferId)
                    Timber.d("Upload work enqueued with ID: ${uploadWorkRequest.id}")
                } else {
                    // Fallback to direct upload (legacy method)
                    Timber.d("Using direct upload (no active client for WorkManager): $originalName")
                    uploadFileDirect(localFile, originalName, remotePath, hostId)
                }
            } catch (e: Exception) {
                Timber.e(e, "Exception in uploadFile")
                _uiState.value = _uiState.value.copy(error = "Upload error: ${e.message}")
            }
        }

        private fun uploadFileDirect(
            localFile: File,
            originalName: String,
            remotePath: String,
            hostId: Long,
        ) {
            val app = getApplication<Application>()
            createUploadNotificationChannel(app)
            val notifId = 3000 + originalName.hashCode() % 1000

            val id = ++transferIdCounter
            val job =
                viewModelScope.launch(Dispatchers.IO) {
                    addTransfer(
                        TransferInfo(
                            id = id,
                            fileName = originalName,
                            remotePath = remotePath,
                            localPath = localFile.absolutePath,
                            isDownload = false,
                            progress = TransferProgress(0, localFile.length(), originalName),
                        ),
                    )
                    showUploadNotification(app, notifId, originalName, 0, localFile.length())

                    val result =
                        try {
                            sftpClient?.uploadFile(localFile, remotePath) { progress ->
                                updateTransferProgress(id, progress)
                                showUploadNotification(app, notifId, originalName, progress.transferred, progress.total)
                            } ?: Result.failure(Exception("SFTP not connected"))
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            Timber.d("Direct upload cancelled: $originalName")
                            val notificationManager =
                                app.getSystemService(
                                    android.content.Context.NOTIFICATION_SERVICE,
                                ) as android.app.NotificationManager
                            notificationManager.cancel(notifId)
                            Result.failure(e)
                        }

                    withContext(Dispatchers.Main + NonCancellable) {
                        transferJobs.remove(id)
                        val cancelled =
                            result.exceptionOrNull() is kotlinx.coroutines.CancellationException ||
                                _uiState.value.transfers.any { transfer ->
                                    transfer.id == id && transfer.status == TransferStatus.CANCELLED
                                }
                        if (cancelled) {
                            updateTransfer(id, TransferStatus.CANCELLED)
                        } else {
                            result.fold(
                                onSuccess = {
                                    updateTransfer(id, TransferStatus.COMPLETED)
                                    _uiState.value = _uiState.value.copy(message = "Upload complete: $originalName")
                                    showUploadCompleteNotification(app, notifId, originalName)
                                    if (localFile.name.startsWith("upload_") && localFile.extension == "tmp") {
                                        try {
                                            localFile.delete()
                                        } catch (e: Exception) {
                                            Timber.w("Failed to delete temp: ${e.message}")
                                        }
                                    }
                                    listDirectory(_uiState.value.currentPath)
                                },
                                onFailure = { error ->
                                    updateTransfer(id, TransferStatus.FAILED, error.message)
                                    _uiState.value = _uiState.value.copy(error = "Upload failed: ${error.message}")
                                    showUploadFailedNotification(app, notifId, originalName)
                                    Timber.e(error, "Upload failed")
                                },
                            )
                        }
                    }
                }
            transferJobs[id] = job
        }

        private fun observeUploadWork(
            workManager: WorkManager,
            workId: UUID,
            fileName: String,
            hostId: Long,
            transferId: Long,
        ) {
            viewModelScope.launch {
                workManager.getWorkInfoByIdFlow(workId).collect { workInfo ->
                    when (workInfo?.state) {
                        WorkInfo.State.RUNNING -> {
                            val transferred = workInfo.progress.getLong(UploadWorker.PROGRESS_CURRENT, 0L)
                            val total = workInfo.progress.getLong(UploadWorker.PROGRESS_TOTAL, 0L)
                            val startTime = workInfo.progress.getLong(UploadWorker.PROGRESS_START_TIME, System.currentTimeMillis())
                            if (total > 0) {
                                updateTransferProgress(
                                    transferId,
                                    TransferProgress(
                                        transferred = transferred,
                                        total = total,
                                        filePath = fileName,
                                        startTime = startTime,
                                        currentTime = System.currentTimeMillis(),
                                    ),
                                )
                            }
                        }

                        WorkInfo.State.SUCCEEDED -> {
                            setActiveWorkId(hostId, null)
                            updateTransfer(transferId, TransferStatus.COMPLETED)
                            _uiState.value = _uiState.value.copy(message = "Upload complete: $fileName")
                            listDirectory(_uiState.value.currentPath)
                        }

                        WorkInfo.State.FAILED -> {
                            setActiveWorkId(hostId, null)
                            val errorMessage = workInfo.outputData.getString("error") ?: "Unknown error"
                            updateTransfer(transferId, TransferStatus.FAILED, errorMessage)
                            _uiState.value = _uiState.value.copy(error = "Upload failed: $errorMessage")
                        }

                        WorkInfo.State.CANCELLED -> {
                            setActiveWorkId(hostId, null)
                            updateTransfer(transferId, TransferStatus.CANCELLED)
                        }

                        else -> {}
                    }
                }
            }
        }

        fun createDirectory(name: String) {
            val basePath = _uiState.value.currentPath.trimEnd('/')
            val path = "$basePath/$name"
            viewModelScope.launch(Dispatchers.IO) {
                tryReconnectIfNeeded()
                val result = sftpClient?.mkdir(path)
                withContext(Dispatchers.Main) {
                    if (result?.isSuccess == true) {
                        listDirectory(_uiState.value.currentPath)
                    } else {
                        _uiState.value = _uiState.value.copy(error = result?.exceptionOrNull()?.message ?: "Failed to create directory")
                    }
                }
            }
        }

        fun deleteEntry(entry: SftpEntry) {
            viewModelScope.launch(Dispatchers.IO) {
                withContext(Dispatchers.Main) {
                    _uiState.value = _uiState.value.copy(isLoading = true, error = null)
                }
                DebugLogger.i("SftpViewModel", "deleteEntry: ${entry.path} (isDir=${entry.isDirectory})")
                tryReconnectIfNeeded()
                val client = sftpClient ?: run {
                    withContext(Dispatchers.Main) {
                        _uiState.value = _uiState.value.copy(isLoading = false, error = "SFTP not connected")
                    }
                    return@launch
                }
                val result =
                    if (entry.isDirectory) {
                        client.deleteDirectoryViaSsh(entry.path)
                    } else {
                        client.rm(entry.path)
                    }
                withContext(Dispatchers.Main) {
                    if (result.isSuccess) {
                        DebugLogger.i("SftpViewModel", "✅ Deleted: ${entry.name}")
                        _uiState.value = _uiState.value.copy(message = "Deleted: ${entry.name}", isLoading = false)
                        listDirectory(_uiState.value.currentPath)
                    } else {
                        val errMsg = result.exceptionOrNull()?.message ?: "Failed to delete ${entry.name}"
                        DebugLogger.e("SftpViewModel", "❌ Delete failed for ${entry.name}: $errMsg")
                        _uiState.value = _uiState.value.copy(error = errMsg, isLoading = false)
                    }
                }
            }
        }

        fun deleteSelected() {
            val selectedPaths = _uiState.value.selectedEntries.toList()
            if (selectedPaths.isEmpty()) return
            val allEntries = _uiState.value.allEntries
            val entriesToDelete = allEntries.filter { it.path in selectedPaths }
            if (entriesToDelete.isEmpty()) return

            viewModelScope.launch(Dispatchers.IO) {
                withContext(Dispatchers.Main) {
                    _uiState.value = _uiState.value.copy(isLoading = true, error = null)
                }
                DebugLogger.i("SftpViewModel", "deleteSelected: ${entriesToDelete.size} entries")
                tryReconnectIfNeeded()
                val client = sftpClient ?: run {
                    withContext(Dispatchers.Main) {
                        _uiState.value = _uiState.value.copy(isLoading = false, error = "SFTP not connected")
                    }
                    return@launch
                }

                var successCount = 0
                var firstError: String? = null

                for (entry in entriesToDelete) {
                    val result = if (entry.isDirectory) {
                        client.deleteDirectoryViaSsh(entry.path)
                    } else {
                        client.rm(entry.path)
                    }
                    if (result.isSuccess) {
                        successCount++
                    } else if (firstError == null) {
                        firstError = result.exceptionOrNull()?.message
                    }
                }

                withContext(Dispatchers.Main) {
                    val message = if (successCount > 0) "Deleted $successCount item(s)" else null
                    val error = if (firstError != null) "Failed to delete: $firstError" else null
                    _uiState.value = _uiState.value.copy(
                        message = message,
                        error = error,
                        isLoading = false,
                        selectedEntries = emptySet(),
                    )
                    listDirectory(_uiState.value.currentPath)
                }
            }
        }

        fun clearError() {
            _uiState.value = _uiState.value.copy(error = null)
        }

        fun clearMessage() {
            _uiState.value = _uiState.value.copy(message = null)
        }

        fun dismissRenameConflict() {
            _uiState.value = _uiState.value.copy(renameConflict = null)
        }

        fun renameEntry(
            entry: SftpEntry,
            newName: String,
        ) {
            if (newName == entry.name) return
            val basePath = _uiState.value.currentPath.trimEnd('/')
            val newPath = "$basePath/$newName"

            viewModelScope.launch(Dispatchers.IO) {
                tryReconnectIfNeeded()
                val targetExists = sftpClient?.exists(newPath) ?: false

                if (targetExists) {
                    withContext(Dispatchers.Main) {
                        _uiState.value =
                            _uiState.value.copy(
                                renameConflict = RenameConflict(entry, newName, newPath),
                            )
                    }
                } else {
                    doRename(entry, newPath)
                }
            }
        }

        fun confirmRenameOverwrite() {
            val conflict = _uiState.value.renameConflict ?: return
            _uiState.value = _uiState.value.copy(renameConflict = null)

            viewModelScope.launch(Dispatchers.IO) {
                if (conflict.entry.isDirectory) {
                    val rmdirResult = sftpClient?.rmdir(conflict.targetPath)
                    if (rmdirResult?.isSuccess != true) {
                        withContext(Dispatchers.Main) {
                            _uiState.value =
                                _uiState.value.copy(
                                    error = rmdirResult?.exceptionOrNull()?.message ?: "Cannot remove existing directory",
                                )
                        }
                        return@launch
                    }
                } else {
                    val rmResult = sftpClient?.rm(conflict.targetPath)
                    if (rmResult?.isSuccess != true) {
                        withContext(Dispatchers.Main) {
                            _uiState.value =
                                _uiState.value.copy(
                                    error = rmResult?.exceptionOrNull()?.message ?: "Cannot remove existing file",
                                )
                        }
                        return@launch
                    }
                }
                doRename(conflict.entry, conflict.targetPath)
            }
        }

        private suspend fun doRename(
            entry: SftpEntry,
            newPath: String,
        ) {
            val result = sftpClient?.rename(entry.path, newPath)

            withContext(Dispatchers.Main) {
                if (result?.isSuccess == true) {
                    _uiState.value = _uiState.value.copy(message = "Renamed to ${newPath.substringAfterLast('/')}")
                    listDirectory(_uiState.value.currentPath)
                } else {
                    _uiState.value = _uiState.value.copy(error = result?.exceptionOrNull()?.message ?: "Rename failed")
                }
            }
        }

        private fun addTransfer(transfer: TransferInfo) {
            _uiState.value = _uiState.value.copy(transfers = _uiState.value.transfers + transfer)
        }

        private fun updateTransferProgress(
            id: Long,
            progress: TransferProgress,
        ) {
            _uiState.value =
                _uiState.value.copy(
                    transfers =
                        _uiState.value.transfers.map {
                            if (it.id == id) it.copy(progress = progress) else it
                        },
                )
        }

        /**
         * Updates the displayed name/label of an in-progress transfer without attaching
         * byte-based [TransferProgress] data. Used by operations like [pasteFiles] whose
         * server-side `cp`/`mv` exec gives no byte-level progress — forcing a fake
         * [TransferProgress] with a file COUNT (not bytes) into `transferred`/`total` used
         * to render as a nonsensical "0 B / 1 B" stuck at 0% for the whole duration of a
         * single large file, which looked like a freeze. Leaving `progress = null` instead
         * makes [com.darkssh.client.ui.screens.TransferRow] fall back to its existing
         * indeterminate spinner, which correctly communicates "working, no ETA available".
         */
        private fun updateTransferLabel(
            id: Long,
            label: String,
        ) {
            _uiState.value =
                _uiState.value.copy(
                    transfers =
                        _uiState.value.transfers.map {
                            if (it.id == id) it.copy(fileName = label) else it
                        },
                )
        }

        private fun updateTransfer(
            id: Long,
            status: TransferStatus,
            error: String? = null,
        ) {
            transferJobs.remove(id)
            _uiState.value =
                _uiState.value.copy(
                    transfers =
                        _uiState.value.transfers.map {
                            if (it.id == id) it.copy(status = status, error = error) else it
                        },
                )
        }

        // Copy/Cut/Paste operations (like File Manager+)

        fun copyFiles(files: List<SftpEntry>) {
            val hostId = _uiState.value.host?.id ?: return
            val currentPath = _uiState.value.currentPath
            SftpClipboard.copy(files, hostId, currentPath)
            Timber.d("Copied ${files.size} files to clipboard")
        }

        fun cutFiles(files: List<SftpEntry>) {
            val hostId = _uiState.value.host?.id ?: return
            val currentPath = _uiState.value.currentPath
            SftpClipboard.cut(files, hostId, currentPath)
            Timber.d("Cut ${files.size} files to clipboard")
        }

        fun pasteFiles() {
            val clipboardData =
                SftpClipboard.paste() ?: run {
                    Timber.w("pasteFiles: clipboard is empty")
                    _uiState.value = _uiState.value.copy(error = "Clipboard is empty")
                    return
                }
            val hostId =
                _uiState.value.host?.id ?: run {
                    Timber.w("pasteFiles: no host in state")
                    return
                }
            val targetPath = _uiState.value.currentPath.trimEnd('/')

            if (clipboardData.hostId != hostId) {
                _uiState.value = _uiState.value.copy(error = "Cannot paste files from different host")
                return
            }

            val isMove = clipboardData.operation == SftpClipboard.Operation.CUT
            val total = clipboardData.files.size

            Timber.d("pasteFiles: op=${clipboardData.operation} files=$total src=${clipboardData.sourcePath} dst=$targetPath")

            val id = ++transferIdCounter
            val job =
                viewModelScope.launch(Dispatchers.IO) {
                    // Añadir al queue. No TransferProgress here — copyFileViaSsh/moveFile run
                    // a server-side `cp`/`mv` with no byte-level progress available, so
                    // `progress` stays null and the UI renders its existing indeterminate
                    // spinner instead of a fake byte count stuck at 0% (see updateTransferLabel).
                    val verb = if (isMove) "Moviendo" else "Copiando"
                    addTransfer(
                        TransferInfo(
                            id = id,
                            fileName =
                                if (total == 1) {
                                    "$verb: ${clipboardData.files[0].name}"
                                } else {
                                    "$verb 1/$total: ${clipboardData.files[0].name}"
                                },
                            remotePath = targetPath,
                            localPath = clipboardData.sourcePath,
                            isDownload = false,
                            progress = null,
                        ),
                    )

                    val client = activeClients[hostId]
                    if (client == null || !client.isConnected) {
                        withContext(Dispatchers.Main) {
                            updateTransfer(id, TransferStatus.FAILED, "Not connected to SFTP server")
                            _uiState.value = _uiState.value.copy(error = "Not connected to SFTP server")
                        }
                        return@launch
                    }

                    var successCount = 0
                    var failCount = 0
                    var skippedCount = 0
                    var lastError: String? = null

                    for ((index, entry) in clipboardData.files.withIndex()) {
                        if (!isActive) break

                        val sourcePath = "${clipboardData.sourcePath.trimEnd('/')}/${entry.name}"
                        var destPath = "$targetPath/${entry.name}"

                        // Update the visible label — see updateTransferLabel doc for why this
                        // is a plain label instead of a fake byte-based TransferProgress.
                        val label = if (isMove) "Moviendo ${index + 1}/$total" else "Copiando ${index + 1}/$total"
                        updateTransferLabel(id, "$label: ${entry.name}")

                        // bug-019: pasting into the same folder makes destPath == sourcePath.
                        // COPY: duplicate with a "(copia)" suffix, like standard file managers.
                        // CUT: moving a file onto itself is meaningless — skip as a no-op.
                        if (sourcePath == destPath) {
                            if (isMove) {
                                Timber.d("pasteFiles: skipping move of ${entry.name} onto itself")
                                skippedCount++
                                continue
                            }
                            var n = 1
                            var candidate: String
                            do {
                                candidate = "$targetPath/${copyName(entry.name, n)}"
                                n++
                            } while (client.exists(candidate))
                            destPath = candidate
                            updateTransferLabel(id, "$label: ${destPath.substringAfterLast('/')}")
                        }

                        try {
                            val result =
                                when (clipboardData.operation) {
                                    SftpClipboard.Operation.COPY -> {
                                        client.copyFileViaSsh(sourcePath, destPath, entry.isDirectory, overwrite = true)
                                    }

                                    SftpClipboard.Operation.CUT -> {
                                        client.moveFile(sourcePath, destPath, entry.isDirectory)
                                    }
                                }

                            if (result.isSuccess) {
                                successCount++
                            } else {
                                lastError = result.exceptionOrNull()?.message
                                Timber.e("Failed to paste ${entry.name}: $lastError")
                                failCount++
                            }
                        } catch (e: Exception) {
                            lastError = e.message
                            Timber.e(e, "Exception pasting ${entry.name}")
                            failCount++
                        }
                    }

                    withContext(Dispatchers.Main) {
                        if (failCount == 0) {
                            SftpClipboard.clear()
                            updateTransfer(id, TransferStatus.COMPLETED)
                            _uiState.value =
                                _uiState.value.copy(
                                    message =
                                        when {
                                            skippedCount == total ->
                                                "Origen y destino son el mismo — nada que mover"
                                            isMove ->
                                                "Movido: $successCount archivo(s)"
                                            else ->
                                                "Copiado: $successCount archivo(s)"
                                        },
                                )
                        } else if (successCount == 0) {
                            updateTransfer(id, TransferStatus.FAILED, lastError ?: "Operación fallida")
                            _uiState.value = _uiState.value.copy(error = lastError ?: "Failed to paste files")
                        } else {
                            updateTransfer(
                                id,
                                TransferStatus.FAILED,
                                "$successCount ok, $failCount fallaron",
                            )
                            _uiState.value =
                                _uiState.value.copy(
                                    error = "$successCount ok, $failCount fallaron: $lastError",
                                )
                        }
                        listDirectory(_uiState.value.currentPath)
                    }
                }
            transferJobs[id] = job
        }

        /**
         * bug-019: duplicate name for same-folder copy+paste.
         * "file.txt" → "file (copia).txt", n=2 → "file (copia 2).txt".
         * Extension split is skipped for dotfiles (".env" → ".env (copia)").
         */
        private fun copyName(name: String, n: Int): String {
            val suffix = if (n == 1) " (copia)" else " (copia $n)"
            val dot = name.lastIndexOf('.')
            return if (dot > 0) {
                name.substring(0, dot) + suffix + name.substring(dot)
            } else {
                name + suffix
            }
        }

        fun hasClipboardData(): Boolean = SftpClipboard.hasData()

        fun getClipboardOperation(): SftpClipboard.Operation? = SftpClipboard.getOperation()

        fun getClipboardFileCount(): Int = SftpClipboard.getFileCount()

        fun cancelTransfer(id: Long) {
            val activeTransfer = _uiState.value.transfers.firstOrNull { it.id == id && it.status == TransferStatus.ACTIVE }
                ?: return

            // Cancela coroutine job (uploads directos / downloads)
            transferJobs[id]?.cancel()
            // Cancela WorkManager job solo si la transferencia cancelada es un upload
            if (!activeTransfer.isDownload) {
                val hostId = _uiState.value.host?.id
                if (hostId != null) {
                    val workId = getActiveWorkId(hostId)
                    if (workId != null) {
                        WorkManager.getInstance(getApplication()).cancelWorkById(workId)
                        setActiveWorkId(hostId, null)
                    }
                }
            }
            updateTransfer(id, TransferStatus.CANCELLED)
        }

        fun dismissTransfer(id: Long) {
            _uiState.value =
                _uiState.value.copy(
                    transfers = _uiState.value.transfers.filter { it.id != id },
                )
        }

        fun dismissAllCompleted() {
            _uiState.value =
                _uiState.value.copy(
                    transfers = _uiState.value.transfers.filter { it.status == TransferStatus.ACTIVE },
                )
        }

        override fun onCleared() {
            super.onCleared()
            transferJobs.values.forEach { it.cancel() }
            transferJobs.clear()

            // Clean up this ViewModel's resources from static maps
            val hostId = _uiState.value.host?.id
            if (hostId != null) {
                val hasActiveWork = getActiveWorkId(hostId) != null
                val hasActiveTransfer =
                    getActiveTransfer("upload_$hostId") != null ||
                        getActiveTransfer("download_$hostId") != null

                // Only disconnect if no active transfers for this host
                if (!hasActiveWork && !hasActiveTransfer) {
                    activeClients[hostId]?.let { client ->
                        viewModelScope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    client.disconnect()
                                }
                                Timber.d("SftpViewModel: disconnected SFTP client for host $hostId")
                            } catch (e: Exception) {
                                Timber.w(e, "SftpViewModel: failed to disconnect SFTP client on clear")
                            }
                        }
                    }
                    activeClients.remove(hostId)
                    Timber.d("SftpViewModel cleared - cleaned up resources for host $hostId")
                } else {
                    Timber.d("SftpViewModel cleared - keeping connection alive (active transfers exist)")
                }
            }
        }
    }

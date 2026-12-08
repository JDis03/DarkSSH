package com.darkssh.client.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tab
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.activity.compose.BackHandler
import com.darkssh.client.data.entity.Host
import com.darkssh.client.data.entity.TabType
import com.darkssh.client.service.TerminalService
import com.darkssh.client.ui.screens.HostListScreen
import com.darkssh.client.ui.screens.HostEditorScreen
import com.darkssh.client.ui.screens.SettingsScreen
import com.darkssh.client.ui.screens.ServerSettingsScreen
import com.darkssh.client.ui.screens.DebugLogsScreen
import com.darkssh.client.ui.screens.PubkeyListScreen
import com.darkssh.client.ui.screens.GeneratePubkeyScreen
import com.darkssh.client.ui.viewmodel.TabManager
import com.darkssh.client.ui.screens.viewmodel.HostListViewModel

@Composable
fun MainScreen(
    terminalService: TerminalService? = null,
    tabManager: TabManager = hiltViewModel(),
    hostListViewModel: HostListViewModel = hiltViewModel(),
) {
    // rememberSaveable: navigation state must survive Activity recreation (rotation on
    // devices/configs not covered by android:configChanges, uiMode, process death) —
    // otherwise the UI jumps back to Hosts and live sessions look disconnected (bug-026).
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showServerSettings by rememberSaveable { mutableStateOf(false) }
    var showDebugLogs by rememberSaveable { mutableStateOf(false) }
    var showSshKeys by rememberSaveable { mutableStateOf(false) }
    var showGenerateKey by rememberSaveable { mutableStateOf(false) }
    var showExitDialog by remember { mutableStateOf(false) }
    var showHostEditor by rememberSaveable { mutableStateOf(false) }
    var editingHostId by rememberSaveable { mutableStateOf<Long?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var hostToDelete by remember { mutableStateOf<Host?>(null) }
    
    // Get context for finishing activity
    val context = LocalContext.current
    
    // Get tabs state to conditionally hide bottom bar
    val tabs by tabManager.tabs.collectAsState()

    // Collect connected host IDs from TerminalService (null-safe: empty set when service not bound)
    val connectedHostIds by (terminalService?.connectedHostIds
        ?: kotlinx.coroutines.flow.MutableStateFlow(emptySet()))
        .collectAsState()
    
    // Handle back gesture
    BackHandler {
        when {
            showGenerateKey -> {
                // Close Generate Key first, back to the key list
                showGenerateKey = false
            }
            showSshKeys -> {
                showSshKeys = false
            }
            showServerSettings -> {
                showServerSettings = false
            }
            showDebugLogs -> {
                showDebugLogs = false
            }
            showHostEditor -> {
                // Close host editor dialog first
                showHostEditor = false
                editingHostId = null
            }
            selectedTab == 1 -> {
                // In Tabs: go to Hosts
                selectedTab = 0
            }
            selectedTab == 2 -> {
                // In Settings: go to Hosts
                selectedTab = 0
            }
            else -> {
                // In Hosts: ask for confirmation to exit
                showExitDialog = true
            }
        }
    }

    Scaffold(
        bottomBar = {
            // Only show bottom bar when in Hosts or Settings, not when tabs are open
            if (selectedTab != 1 || tabs.isEmpty()) {
                NavigationBar {
                NavigationBarItem(
                    icon = { Icon(Icons.Default.Computer, contentDescription = null) },
                    label = { Text("Hosts") },
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                )
                NavigationBarItem(
                    icon = { Icon(Icons.Default.Tab, contentDescription = null) },
                    label = { Text("Tabs") },
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                )
                NavigationBarItem(
                    icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                    label = { Text("Settings") },
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                )
                }
            }
        },
    ) { paddingValues ->
        when (selectedTab) {
            0 -> {
                // Tab 1: Hosts
                if (showHostEditor) {
                    HostEditorScreen(
                        hostId = editingHostId ?: -1L,
                        onSave = {
                            showHostEditor = false
                            editingHostId = null
                        },
                        onCancel = {
                            showHostEditor = false
                            editingHostId = null
                        },
                        onHostSaved = { savedHostId, newNickname ->
                            // Refresh open tabs (SSH + SFTP) for the renamed host
                            // so titles reflect the new nickname live.
                            tabManager.updateTabsForHost(savedHostId, newNickname)
                        },
                    )
                } else {
                    HostListScreen(
                        modifier = Modifier.padding(paddingValues),
                        connectedHostIds = connectedHostIds,
                        onHostClick = { host ->
                            tabManager.createOrSwitchToTab(TabType.SSH_TERMINAL, host.id, host.nickname)
                            selectedTab = 1 // Switch to Tabs view
                        },
                        onAddHostClick = {
                            editingHostId = null
                            showHostEditor = true
                        },
                        onEditHostClick = { host ->
                            editingHostId = host.id
                            showHostEditor = true
                        },
                        onDeleteHostClick = { host ->
                            hostToDelete = host
                            showDeleteDialog = true
                        },
                        onSftpClick = { host ->
                            // Tab title is just the nickname — the SFTP icon (folder-remote)
                            // already differentiates tab type. No "SFTP:" prefix needed.
                            tabManager.createOrSwitchToTab(TabType.SFTP_BROWSER, host.id, host.nickname)
                            selectedTab = 1 // Switch to Tabs view
                        },
                        onCloneClick = { host ->
                            hostListViewModel.cloneHost(host)
                        },
                    )
                }
            }
            1 -> {
                // Tab 2: Tabs (Vivaldi-style tabbed interface)
                TabbedMainScreen(
                    terminalService = terminalService,
                    tabManager = tabManager,
                    onBack = { selectedTab = 0 }, // Back to Hosts
                )
            }
            2 -> {
                // Tab 3: Settings
                when {
                    showGenerateKey -> {
                        GeneratePubkeyScreen(
                            onNavigateBack = { showGenerateKey = false },
                        )
                    }
                    showSshKeys -> {
                        PubkeyListScreen(
                            onBack = { showSshKeys = false },
                            onGenerateKey = { showGenerateKey = true },
                            terminalService = terminalService,
                        )
                    }
                    showServerSettings -> {
                        ServerSettingsScreen(
                            onNavigateBack = { showServerSettings = false },
                        )
                    }
                    showDebugLogs -> {
                        DebugLogsScreen(
                            onNavigateBack = { showDebugLogs = false },
                        )
                    }
                    else -> {
                        SettingsScreen(
                            onBack = { selectedTab = 0 }, // Go back to Hosts
                            onServerSettings = { showServerSettings = true },
                            onDebugLogs = { showDebugLogs = true },
                            onSshKeys = { showSshKeys = true },
                        )
                    }
                }
            }
        }
    }
    
    // Delete host confirmation dialog
    if (showDeleteDialog && hostToDelete != null) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("Delete Host?") },
            text = { Text("Are you sure you want to delete '${hostToDelete?.nickname?.ifBlank { hostToDelete?.hostname }}'?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        hostToDelete?.let { host ->
                            hostListViewModel.deleteHost(host)
                        }
                        showDeleteDialog = false
                        hostToDelete = null
                    }
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { 
                    showDeleteDialog = false
                    hostToDelete = null
                }) {
                    Text("Cancel")
                }
            }
        )
    }
    
    // Exit confirmation dialog
    if (showExitDialog) {
        AlertDialog(
            onDismissRequest = { showExitDialog = false },
            title = { Text("Exit DarkSSH?") },
            text = { Text("Are you sure you want to exit the application?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        // Exit the app
                        (context as? ComponentActivity)?.finishAffinity()
                    }
                ) {
                    Text("Exit")
                }
            },
            dismissButton = {
                TextButton(onClick = { showExitDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

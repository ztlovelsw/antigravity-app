package com.antigravity.remote

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.antigravity.remote.data.ConversationSummary
import com.antigravity.remote.data.FileEntry
import com.antigravity.remote.data.TransportChannel
import com.antigravity.remote.ui.MainTab
import com.antigravity.remote.ui.MainViewModel
import com.antigravity.remote.ui.SettingsSubPage
import com.antigravity.remote.ui.components.AntigravitySparkle
import com.antigravity.remote.ui.components.ConnectionStatusPill
import com.antigravity.remote.ui.components.DynamicIslandOverlay
import com.antigravity.remote.ui.components.HostDirectoryPickerSheet
import com.antigravity.remote.ui.components.TrustWorkspaceConfirmDialog
import com.antigravity.remote.ui.components.WorkspaceFilePreviewDialog
import com.antigravity.remote.ui.components.collectActiveIslandSessions
import com.antigravity.remote.ui.components.shortWorkspaceName
import com.antigravity.remote.ui.screens.ChatScreen
import com.antigravity.remote.ui.screens.ConnectScreen
import com.antigravity.remote.ui.screens.SessionsScreen
import com.antigravity.remote.ui.screens.SettingsScreen
import com.antigravity.remote.ui.screens.WorkspaceScreen
import com.antigravity.remote.ui.theme.AntigravityTheme
import com.antigravity.remote.ui.theme.AppSurfaces
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val vm: MainViewModel = viewModel()
            val state by vm.uiState.collectAsStateWithLifecycle()
            val lifecycleOwner = LocalLifecycleOwner.current

            DisposableEffect(lifecycleOwner, vm) {
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> vm.onAppForegrounded()
                        Lifecycle.Event.ON_RESUME -> {
                            vm.refreshIslandDiagnostics()
                            vm.refreshInstallPermissionState()
                            vm.refreshTailscaleDiagnostics()
                        }
                        Lifecycle.Event.ON_STOP -> vm.onAppBackgrounded()
                        else -> Unit
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }

            val activeIslandSessions = remember(
                state.activeRunId,
                state.activeRunPhase,
                state.activeRunLastTool,
                state.activeRunStartedAtMs,
                state.currentConversationId,
                state.currentConversationTitle,
                state.selectedWorkspace,
                state.activeRuns,
                state.conversations,
            ) {
                collectActiveIslandSessions(state)
            }

            AntigravityTheme(
                themeMode = state.prefs.themeMode,
                dynamicColor = state.prefs.dynamicColor,
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (state.showConnectScreen) {
                        ConnectScreen(
                            state = state,
                            onPairQr = vm::pairWithQr,
                            onPairCode = vm::pairWithCode,
                            onPairToken = vm::pairWithToken,
                            onConnectSaved = vm::connectToHost,
                            onRemoveSaved = vm::removeSavedHost,
                            onSelectTailscaleProviderMode = vm::setTailscaleProviderMode,
                            onStartEmbeddedTailscale = vm::startEmbeddedTailscale,
                            onStopEmbeddedTailscale = vm::stopEmbeddedTailscale,
                            onLogoutEmbeddedTailscale = vm::logoutEmbeddedTailscale,
                            onStartEmbeddedTailscaleLogin = vm::startEmbeddedTailscaleLogin,
                            onSaveEmbeddedTailscaleConfig = vm::saveEmbeddedTailscaleConfig,
                            onOpenExternalTailscaleApp = vm::openExternalTailscaleApp,
                            onClose = if (state.status != null) vm::closeConnectScreenIfPossible else null,
                        )
                    } else {
                        MainShell(
                            state = state,
                            vm = vm,
                            activeIslandSessions = activeIslandSessions,
                        )
                    }

                    // Software Dynamic Island fallback: ONLY shown when system Dynamic Island is NOT supported/active
                    val useSystemIsland = state.shouldUseSystemIsland
                    val showSoftwareSessions = state.prefs.dynamicIslandEnabled &&
                        !useSystemIsland &&
                        !state.showConnectScreen
                    DynamicIslandOverlay(
                        enabled = showSoftwareSessions,
                        sessions = if (showSoftwareSessions) activeIslandSessions else emptyList(),
                        notice = if (useSystemIsland) null else state.activeIslandNotice,
                        onDismissNotice = vm::dismissIslandNotice,
                        onOpenSession = vm::openActiveSession,
                        onAbortRun = vm::abortRunById,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
            }
        }
    }
}

private data class NavDestination(
    val tab: MainTab,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

@Composable
private fun MainShell(
    state: com.antigravity.remote.ui.MainUiState,
    vm: MainViewModel,
    activeIslandSessions: List<com.antigravity.remote.ui.components.ActiveIslandSession>,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

    // Hoisted scroll & tab states so switching primary tabs or settings subpages never loses position
    val chatListState = rememberLazyListState()
    val chatLastScrolledConvId = remember { mutableStateOf<String?>(null) }
    val chatLastScrolledTailKey = remember { mutableStateOf<String?>(null) }
    val sessionsListState = rememberLazyListState()
    var workspaceSubTab by rememberSaveable { mutableIntStateOf(0) }
    val workspaceFilesListState = rememberLazyListState()
    val workspaceGitScrollState = rememberScrollState()
    val settingsMainScrollState = rememberScrollState()

    val openDrawer: () -> Unit = {
        scope.launch { drawerState.open() }
    }

    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }

    val destinations = remember {
        listOf(
            NavDestination(MainTab.CHAT, "对话", Icons.Rounded.AutoAwesome, Icons.Outlined.AutoAwesome),
            NavDestination(MainTab.SESSIONS, "会话", Icons.Rounded.Forum, Icons.Outlined.Forum),
            NavDestination(MainTab.WORKSPACE, "工作区", Icons.Rounded.FolderOpen, Icons.Outlined.FolderOpen),
            NavDestination(MainTab.SETTINGS, "设置", Icons.Rounded.Settings, Icons.Outlined.Settings),
        )
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        vm.refreshIslandDiagnostics()
    }

    var pendingLegacyDownload by remember { mutableStateOf<Pair<FileEntry, String?>?>(null) }
    var hasRequestedLegacyStoragePerm by remember { mutableStateOf(false) }
    val legacyStoragePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        pendingLegacyDownload?.let { (entry, wsOverride) -> vm.downloadWorkspaceFile(entry, wsOverride) }
        pendingLegacyDownload = null
    }
    val startWorkspaceDownload: (FileEntry, String?) -> Unit = { entry, wsOverride ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !hasRequestedLegacyStoragePerm) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                hasRequestedLegacyStoragePerm = true
                pendingLegacyDownload = entry to wsOverride
                legacyStoragePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                vm.downloadWorkspaceFile(entry, wsOverride)
            }
        } else {
            vm.downloadWorkspaceFile(entry, wsOverride)
        }
    }

    var hasRequestedNotifPerm by remember { mutableStateOf(false) }

    LaunchedEffect(
        activeIslandSessions,
        state.prefs.dynamicIslandEnabled,
        state.prefs.keepConnectedInBackground,
    ) {
        val primary = activeIslandSessions.firstOrNull()
        val needsNotifPermission = (state.prefs.dynamicIslandEnabled && Build.VERSION.SDK_INT >= 36) ||
            (state.prefs.dynamicIslandEnabled && primary != null) ||
            state.prefs.keepConnectedInBackground

        if (needsNotifPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasRequestedNotifPerm) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                hasRequestedNotifPerm = true
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = state.selectedTab != MainTab.SETTINGS || state.settingsSubPage == SettingsSubPage.MAIN,
        drawerContent = {
            MainNavigationDrawerSheet(
                state = state,
                destinations = destinations,
                onSelectTab = { tab ->
                    vm.selectTab(tab)
                    scope.launch { drawerState.close() }
                },
                onNewChat = {
                    vm.startNewConversation()
                    scope.launch { drawerState.close() }
                },
                onOpenConversation = { conv ->
                    vm.openConversation(conv)
                    scope.launch { drawerState.close() }
                },
                onReconnect = { vm.reconnectWebSocket(userInitiated = true) },
                onOpenHostManager = {
                    scope.launch { drawerState.close() }
                    vm.openConnectScreen()
                },
            )
        },
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
            ) {
                Crossfade(targetState = state.selectedTab, label = "mainTab") { tab ->
                    when (tab) {
                        MainTab.CHAT -> ChatScreen(
                            state = state,
                            listState = chatListState,
                            lastScrolledConvIdState = chatLastScrolledConvId,
                            lastScrolledTailKeyState = chatLastScrolledTailKey,
                            onOpenDrawer = openDrawer,
                            onComposerChange = vm::updateComposerText,
                            onAppendComposer = vm::appendToComposer,
                            onOpenFileMentionSheet = vm::openMentionFileSheet,
                            onBrowseMentionFiles = vm::browseMentionFiles,
                            onSearchMentionFiles = vm::updateMentionFileSearch,
                            onAddAttachments = vm::addPendingAttachments,
                            onRemoveAttachment = vm::removePendingAttachment,
                            onSend = vm::sendPrompt,
                            onAbort = vm::abortCurrentRun,
                            onNewChat = vm::startNewConversation,
                            onLoadOlderMessages = vm::loadOlderMessages,
                            onSelectModelAndEffort = vm::selectModelAndEffort,
                            onSelectMode = vm::selectMode,
                            onSelectEffort = vm::selectEffort,
                            onToggleSandbox = vm::setSandboxEnabled,
                            onSelectWorkspace = vm::selectWorkspace,
                            onNewWorkspace = { vm.openCreateWorkspacePicker() },
                            onReconnect = { vm.reconnectWebSocket(userInitiated = true) },
                            onOpenArtifact = vm::openArtifact,
                            onCloseArtifact = vm::closeArtifact,
                            onOpenFilePath = vm::openFilePathReference,
                            onRefreshContext = { userInit -> vm.refreshContextUsage(userInitiated = userInit) },
                            onRefreshQuota = { userInit -> vm.refreshQuota(userInitiated = userInit) },
                        )
                        MainTab.SESSIONS -> SessionsScreen(
                            state = state,
                            listState = sessionsListState,
                            onOpenDrawer = openDrawer,
                            onSearchChange = vm::updateSessionSearch,
                            onRefresh = vm::refreshConversations,
                            onOpenConversation = vm::openConversation,
                            onNewChat = vm::startNewConversation,
                        )
                        MainTab.WORKSPACE -> WorkspaceScreen(
                            state = state,
                            subTab = workspaceSubTab,
                            onSelectSubTab = { workspaceSubTab = it },
                            filesListState = workspaceFilesListState,
                            gitScrollState = workspaceGitScrollState,
                            onOpenDrawer = openDrawer,
                            onSelectWorkspace = vm::selectWorkspace,
                            onNewWorkspace = { vm.openCreateWorkspacePicker() },
                            onNavigateFiles = vm::refreshWorkspaceFiles,
                            onSearchFilesChange = vm::updateFileSearchQuery,
                            onToggleShowIgnoredFiles = vm::toggleShowIgnoredFiles,
                            onOpenFile = { entry -> vm.openWorkspaceFile(entry) },
                            onOpenFileByPath = vm::openWorkspaceFileByPath,
                            onDownloadFile = { entry -> startWorkspaceDownload(entry, null) },
                            onCancelDownload = vm::cancelFileDownload,
                            onDismissDownloadBanner = vm::dismissDownloadBanner,
                            onOpenLocalFile = vm::openLocalFileUri,
                            onShareLocalFile = vm::shareLocalFileUri,
                            onRefreshGit = vm::refreshGitOverview,
                            onRunCommand = vm::runTerminalCommand,
                            onClearTerminal = vm::clearTerminalOutput,
                            onSendTerminalToChat = vm::sendTerminalOutputToChat,
                        )
                        MainTab.SETTINGS -> SettingsScreen(
                            state = state,
                            mainScrollState = settingsMainScrollState,
                            onOpenDrawer = openDrawer,
                            onOpenSubPage = vm::openSettingsSubPage,
                            onCloseSubPage = vm::closeSettingsSubPage,
                            onRefresh = { vm.syncAllData(syncCurrentChat = true, showNotice = true) },
                            onRefreshQuota = { vm.refreshQuota(userInitiated = true) },
                            onOpenHostManager = vm::openConnectScreen,
                            onSelectTransportChannel = vm::selectTransportChannel,
                            onSelectTailscaleProviderMode = vm::setTailscaleProviderMode,
                            onStartEmbeddedTailscale = vm::startEmbeddedTailscale,
                            onStopEmbeddedTailscale = vm::stopEmbeddedTailscale,
                            onLogoutEmbeddedTailscale = vm::logoutEmbeddedTailscale,
                            onStartEmbeddedTailscaleLogin = vm::startEmbeddedTailscaleLogin,
                            onSaveEmbeddedTailscaleConfig = vm::saveEmbeddedTailscaleConfig,
                            onOpenExternalTailscaleApp = vm::openExternalTailscaleApp,
                            onStartCloudflared = vm::startCloudflaredTunnel,
                            onStopCloudflared = vm::stopCloudflaredTunnel,
                            onUpdateCloudflaredConfig = vm::updateCloudflaredConfig,
                            onSelectMode = vm::selectMode,
                            onUpdateToolPermission = vm::updateToolPermission,
                            onToggleMcp = vm::toggleMcp,
                            onAddMcp = vm::addMcp,
                            onRemoveMcp = vm::removeMcp,
                            onTogglePlugin = vm::togglePlugin,
                            onOpenSkill = vm::openSkill,
                            onCloseSkill = vm::closeSkill,
                            onInvokeSkillInChat = { cmd ->
                                vm.closeSettingsSubPage()
                                vm.appendToComposer(cmd)
                                vm.selectTab(MainTab.CHAT)
                            },
                            onSetThemeMode = vm::setThemeMode,
                            onSetDynamicColor = vm::setDynamicColor,
                            onSetCollapseToolCalls = vm::setCollapseToolCallsByDefault,
                            onSetDynamicIslandEnabled = vm::setDynamicIslandEnabled,
                            onSetKeepConnectedInBackground = vm::setKeepConnectedInBackground,
                            onTestSystemIsland = vm::testSystemIsland,
                            onCheckAppUpdate = { vm.checkAppUpdate(userInitiated = true) },
                            onDownloadAndInstallUpdate = vm::downloadAndInstallUpdate,
                            onCancelAppUpdateDownload = vm::cancelAppUpdateDownload,
                            onInstallDownloadedUpdate = vm::installDownloadedUpdate,
                            onOpenInstallPermission = vm::openInstallPermissionSettings,
                        )
                    }
                }
            }
        }
    }

    if (state.showDirectoryPicker) {
        HostDirectoryPickerSheet(
            state = state,
            onDismiss = vm::closeCreateWorkspacePicker,
            onBrowse = vm::browseHostDirectories,
            onCreateFolder = vm::createHostDirectory,
            onSelectDirectory = vm::requestTrustWorkspace,
        )
    }

    state.pendingTrustWorkspacePath?.let { pendingPath ->
        TrustWorkspaceConfirmDialog(
            workspacePath = pendingPath,
            alreadyTrusted = state.pendingTrustAlreadyTrusted,
            isTrusting = state.isTrustingWorkspace,
            onConfirm = vm::confirmTrustWorkspace,
            onDismiss = vm::dismissTrustWorkspaceDialog,
        )
    }

    state.filePreview?.let { preview ->
        val dlKey = "${preview.workspace}|${preview.entry.relativePath}"
        val activeDl = state.fileDownloads[dlKey]
        WorkspaceFilePreviewDialog(
            preview = preview,
            activeDownload = activeDl,
            onDismiss = vm::closeWorkspaceFile,
            onMentionInChat = { ref ->
                vm.appendToComposer(ref)
                vm.selectTab(MainTab.CHAT)
            },
            onDownloadToLocal = { startWorkspaceDownload(preview.entry, preview.workspace) },
            onLoadFullText = vm::loadFullTextPreview,
            onForceLoadLargePreview = vm::forceLoadLargePreview,
            onRetry = vm::retryWorkspaceFilePreview,
            onOpenLocalFile = vm::openLocalFileUri,
            onShareLocalFile = vm::shareLocalFileUri,
            onFilePathClick = vm::openFilePathReference,
        )
    }
}

@Composable
private fun MainNavigationDrawerSheet(
    state: com.antigravity.remote.ui.MainUiState,
    destinations: List<NavDestination>,
    onSelectTab: (MainTab) -> Unit,
    onNewChat: () -> Unit,
    onOpenConversation: (ConversationSummary) -> Unit,
    onReconnect: () -> Unit,
    onOpenHostManager: () -> Unit,
) {
    val recentConversations = remember(state.conversations) { state.conversations.take(12) }

    ModalDrawerSheet(
        modifier = Modifier.width(304.dp),
        drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        drawerShape = RoundedCornerShape(topEnd = 28.dp, bottomEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Drawer Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AntigravitySparkle(size = 24.dp, animated = state.activeRunId != null)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Antigravity",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = state.status?.hostName ?: state.prefs.activeHost?.name ?: "未连接主机",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                ConnectionStatusPill(
                    state = state.wsState,
                    latencyMs = state.latencyMs,
                    onClick = onReconnect,
                )
            }

            // Quick New Chat CTA
            FilledTonalButton(
                onClick = onNewChat,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .height(44.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
            ) {
                Icon(Icons.Rounded.EditNote, contentDescription = null, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                Text("新建对话", fontWeight = FontWeight.SemiBold)
            }

            Spacer(Modifier.height(8.dp))

            // Primary Feature Navigation
            destinations.forEach { dest ->
                val selected = state.selectedTab == dest.tab
                NavigationDrawerItem(
                    label = {
                        Text(
                            text = dest.label,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        )
                    },
                    selected = selected,
                    onClick = { onSelectTab(dest.tab) },
                    icon = {
                        Icon(
                            imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                            contentDescription = dest.label,
                            modifier = Modifier.size(21.dp),
                        )
                    },
                    badge = {
                        when (dest.tab) {
                            MainTab.SESSIONS -> if (state.conversations.isNotEmpty()) {
                                Text(
                                    text = state.conversations.size.toString(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            MainTab.WORKSPACE -> if (state.selectedWorkspace.isNotBlank()) {
                                Text(
                                    text = shortWorkspaceName(state.selectedWorkspace),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 92.dp),
                                )
                            }
                            MainTab.SETTINGS -> if (state.appUpdate.hasUpdate) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primary,
                                ) {
                                    Text(
                                        text = "更新",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            else -> Unit
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = NavigationDrawerItemDefaults.colors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                        selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        selectedTextColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        unselectedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                    ),
                    modifier = Modifier
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                        .height(48.dp),
                )
            }

            Spacer(Modifier.height(16.dp))

            // Recent Conversations Quick Switcher
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 12.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "最近对话",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (state.conversations.isNotEmpty()) {
                    TextButton(
                        onClick = { onSelectTab(MainTab.SESSIONS) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp),
                    ) {
                        Text("全部", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            val drawerBg = MaterialTheme.colorScheme.surfaceContainerLow
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (recentConversations.isEmpty()) {
                        item {
                            Text(
                                text = "暂无历史对话",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                            )
                        }
                    } else {
                        items(recentConversations, key = { it.id }) { conv ->
                            val isCurrent = conv.id == state.currentConversationId && state.selectedTab == MainTab.CHAT
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (isCurrent) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                                        else Color.Transparent,
                                    )
                                    .clickable { onOpenConversation(conv) }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (conv.notFullyIdle) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.tertiary),
                                    )
                                } else {
                                    Icon(
                                        Icons.Rounded.ChatBubbleOutline,
                                        contentDescription = null,
                                        tint = if (isCurrent) MaterialTheme.colorScheme.onSecondaryContainer
                                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = conv.displayTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (isCurrent) MaterialTheme.colorScheme.onSecondaryContainer
                                    else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(22.dp)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, drawerBg),
                            ),
                        ),
                )
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.32f),
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            // Drawer Footer: Floating Tonal Host Manager Card
            Spacer(Modifier.height(6.dp))
            Surface(
                onClick = onOpenHostManager,
                shape = RoundedCornerShape(20.dp),
                color = AppSurfaces.sheetCardContainer(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier.size(34.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.Hub,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.status?.hostName ?: state.prefs.activeHost?.name ?: "管理远程主机",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val channelTag = when (state.activeChannel) {
                            TransportChannel.CLOUDFLARED -> "Cloudflared"
                            TransportChannel.TAILSCALE -> "Tailscale"
                            else -> null
                        }
                        val hostAddr = when (state.activeChannel) {
                            TransportChannel.CLOUDFLARED ->
                                state.status?.cloudflared?.publicUrl ?: state.prefs.activeHost?.normalizedTunnelUrl
                            else ->
                                state.status?.tailscale?.selfIp ?: state.prefs.activeHost?.displayAddress
                        }.orEmpty()
                        val footerSub = listOfNotNull(
                            channelTag,
                            hostAddr.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        if (footerSub.isNotBlank()) {
                            Text(
                                text = footerSub,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                    ) {
                        Text(
                            text = "切换",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }
            }
        }
    }
}

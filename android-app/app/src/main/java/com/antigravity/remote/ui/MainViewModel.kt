package com.antigravity.remote.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.antigravity.remote.data.*
import com.antigravity.remote.service.ActiveSessionIslandService
import com.antigravity.remote.service.SystemIslandDiagnostics
import com.antigravity.remote.ui.components.ActiveIslandSession
import com.antigravity.remote.ui.components.FilePathReference
import com.antigravity.remote.ui.components.IslandNotice
import com.antigravity.remote.ui.components.IslandNoticeTone
import com.antigravity.remote.ui.components.collectActiveIslandSessions
import com.antigravity.remote.ui.components.formatReadableFileSize
import com.antigravity.remote.ui.components.inferFileCategory
import com.antigravity.remote.ui.components.pickBestWorkspaceSearchMatch
import com.antigravity.remote.ui.components.resolveModelVariantForEffort
import com.antigravity.remote.ui.components.resolveWorkspaceFileTarget
import com.antigravity.remote.ui.components.selectPrimaryQuotaBucket
import com.antigravity.remote.ui.components.shortWorkspaceName
import com.antigravity.remote.ui.theme.ThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

enum class MainTab { CHAT, SESSIONS, WORKSPACE, SETTINGS }

enum class SettingsSubPage { MAIN, MCP, PLUGINS, SKILLS, ABOUT }

data class MainUiState(
    val prefs: StoredPrefs = StoredPrefs(),
    val showConnectScreen: Boolean = true,
    val selectedTab: MainTab = MainTab.CHAT,
    val settingsSubPage: SettingsSubPage = SettingsSubPage.MAIN,
    val wsState: WsConnectionState = WsConnectionState.DISCONNECTED,
    val activeChannel: TransportChannel? = null,
    val isUpdatingTunnel: Boolean = false,
    val embeddedTailscale: EmbeddedTailscaleStatus = EmbeddedTailscaleStatus(),
    val externalTailscaleAppInstalled: Boolean = false,
    val latencyMs: Long? = null,
    val isConnecting: Boolean = false,
    val isSyncingForeground: Boolean = false,
    val connectError: String? = null,
    val status: BridgeStatusResponse? = null,

    // Dynamic Island unified feedback & system diagnostics
    val activeIslandNotice: IslandNotice? = null,
    val islandDiagnostics: SystemIslandDiagnostics = SystemIslandDiagnostics(),

    // Chat state
    val currentConversationId: String? = null,
    val currentConversationTitle: String = "新对话",
    val messages: List<ChatMessageItem> = emptyList(),
    val isLoadingMessages: Boolean = false,
    val hasMoreMessages: Boolean = false,
    val nextBeforeStep: Int? = null,
    val isLoadingOlderMessages: Boolean = false,
    val activeRunId: String? = null,
    val activeRunStartedAtMs: Long? = null,
    val activeRunPhase: String = "",
    val activeRunLastTool: String? = null,
    val abortingRunIds: Set<String> = emptySet(),
    val activeRuns: List<ActiveRunInfo> = emptyList(),
    val composerText: String = "",
    val pendingAttachments: List<PendingAttachment> = emptyList(),
    val isUploadingAttachments: Boolean = false,
    val selectedModel: String = "gemini-4-neon-high",
    val selectedMode: String = "accept-edits",
    val selectedEffort: String = "high",
    val sandboxEnabled: Boolean = false,
    val selectedWorkspace: String = "",
    val artifacts: List<ArtifactItem> = emptyList(),
    val viewingArtifact: ArtifactContentResponse? = null,
    val contextUsage: ContextUsageSummary? = null,
    val isRefreshingContext: Boolean = false,
    val quotaSummary: QuotaSummary? = null,
    val isRefreshingQuota: Boolean = false,

    // Sessions state
    val conversations: List<ConversationSummary> = emptyList(),
    val isLoadingConversations: Boolean = false,
    val sessionSearchQuery: String = "",

    // Discovery / Settings state
    val models: List<ModelItem> = emptyList(),
    val slashCommands: List<SlashCommandItem> = emptyList(),
    val skills: List<SkillItem> = emptyList(),
    val viewingSkillItem: SkillItem? = null,
    val viewingSkill: SkillContentResponse? = null,
    val isLoadingSkillContent: Boolean = false,
    val mcpServers: List<McpServerItem> = emptyList(),
    val plugins: List<PluginItem> = emptyList(),

    // App online update state
    val appUpdate: AppUpdateState = AppUpdateState(),

    // Workspace state
    val currentFilePath: String = "",
    val fileSearchQuery: String = "",
    val showIgnoredFiles: Boolean = false,
    val fileEntries: List<FileEntry> = emptyList(),
    val isLoadingFiles: Boolean = false,
    val mentionFilePath: String = "",
    val mentionFileSearchQuery: String = "",
    val mentionFileEntries: List<FileEntry> = emptyList(),
    val isLoadingMentionFiles: Boolean = false,
    val filePreview: WorkspaceFilePreview? = null,
    val fileDownloads: Map<String, FileDownloadItem> = emptyMap(),
    val latestDownloadBanner: FileDownloadItem? = null,
    val gitOverview: GitOverview? = null,
    val isLoadingGit: Boolean = false,
    val terminalOutput: TerminalOutputResponse? = null,
    val isRunningTerminal: Boolean = false,
    val lastTerminalCommand: String = "",
    val terminalHistory: List<String> = emptyList(),

    // New workspace picker & trust confirmation state
    val showDirectoryPicker: Boolean = false,
    val hostDirBrowse: HostDirectoryBrowseResponse? = null,
    val isLoadingHostDirs: Boolean = false,
    val hostDirError: String? = null,
    val isCreatingHostDir: Boolean = false,
    val pendingTrustWorkspacePath: String? = null,
    val pendingTrustAlreadyTrusted: Boolean = false,
    val isTrustingWorkspace: Boolean = false,
) {
    /**
     * When Dynamic Island is enabled AND the OS supports native system Dynamic Island (with permission),
     * exclusively use the system Dynamic Island and hide the in-app software fallback overlay.
     */
    val shouldUseSystemIsland: Boolean
        get() = prefs.dynamicIslandEnabled && islandDiagnostics.isSystemIslandReady

    val visibleChatRunId: String?
        get() = activeRunId
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val hostStore = HostStore(application)
    private val embeddedTailscale = EmbeddedTailscaleManager(application)
    private val client = BridgeClient(embeddedTailscale)

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var hasAutoConnected = false
    private var hasInitializedEmbeddedTailscale = false
    private var previousEmbeddedState: EmbeddedTailscaleBackendState = EmbeddedTailscaleBackendState.STOPPED
    private var isAppInForeground = true
    private var lastBackgroundAtMs = 0L
    private var lastFullSyncAtMs = 0L
    private var noticeDismissJob: Job? = null
    private var syncJob: Job? = null
    private var lightSyncJob: Job? = null
    private var conversationSearchJob: Job? = null
    private var fileSearchJob: Job? = null
    private var workspaceFilesJob: Job? = null
    private var mentionFilesJob: Job? = null
    private var mentionSearchJob: Job? = null
    private var filePreviewJob: Job? = null
    private val composerDrafts = mutableMapOf<String, String>()
    private val fileDownloadJobs = ConcurrentHashMap<String, Job>()
    private val downloadStateCoordinator = FileDownloadStateCoordinator()
    private val pendingAbortAcks = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val pendingAbortJobs = ConcurrentHashMap<String, Job>()
    private var appUpdateCheckJob: Job? = null
    private var appUpdateDownloadJob: Job? = null
    private var idleRecheckJob: Job? = null
    private var deltaFlushJob: Job? = null
    private var ackWatchdogJob: Job? = null
    private var previousWsState: WsConnectionState = WsConnectionState.DISCONNECTED
    private var lastTaskCompletionNoticeAtMs: Long = 0L
    private var trackedHostIdForRunDiff: String? = null
    private var transcriptViewGeneration: Long = 0L
    private var conversationNavigationGeneration: Long = 0L
    private var sendAckGeneration: Long = 0L
    private val runAcknowledgedAtGen = ConcurrentHashMap<String, Long>()
    private val handledTerminalRunIds = LinkedHashMap<String, Long>()
    private val handledAbortNoticeRunIds = LinkedHashMap<String, Long>()
    private val recentlyCompletedConvAtMs = mutableMapOf<String, Long>()

    // Delta batching buffers & per-run sequence tracking for backpressure catch-up
    private val pendingTextDeltas = mutableMapOf<String, StringBuilder>()
    private val pendingThoughtDeltas = mutableMapOf<String, StringBuilder>()
    private val lastSeqByRun = mutableMapOf<String, Int>()
    private val gapSyncInFlightRuns = mutableSetOf<String>()

    private data class PendingSendAck(
        val runId: String,
        val clearComposer: Boolean,
        val conversationId: String?,
        val displayPrompt: String,
        val userMsg: ChatMessageItem,
        val streamingAssistant: ChatMessageItem,
        val startedAtMs: Long,
    )

    private var pendingSendAck: PendingSendAck? = null

    private data class IslandSyncSnapshot(
        val showConnectScreen: Boolean,
        val useSystemIsland: Boolean,
        val dynamicIslandEnabled: Boolean,
        val keepConnectedInBackground: Boolean,
        val wsState: WsConnectionState,
        val hostName: String,
        val latencyMs: Long?,
        val sessions: List<ActiveIslandSession>,
    )

    init {
        refreshIslandDiagnostics()
        observeIslandServiceSync()

        viewModelScope.launch {
            ActiveSessionIslandService.diagnostics.collect { diag ->
                if (diag.romLabel.isNotBlank()) {
                    _uiState.update { it.copy(islandDiagnostics = diag) }
                }
            }
        }

        viewModelScope.launch {
            embeddedTailscale.externalAppInstalled.collect { installed ->
                _uiState.update { it.copy(externalTailscaleAppInstalled = installed) }
            }
        }

        viewModelScope.launch {
            embeddedTailscale.status.collect { tsStatus ->
                val wasRunning = previousEmbeddedState == EmbeddedTailscaleBackendState.RUNNING
                previousEmbeddedState = tsStatus.backendState
                _uiState.update { it.copy(embeddedTailscale = tsStatus) }

                // When embedded Tailscale finishes authenticating / comes online, auto-retry active host if needed
                if (!wasRunning && tsStatus.isRunning &&
                    _uiState.value.prefs.tailscaleProviderMode == TailscaleProviderMode.EMBEDDED
                ) {
                    val active = _uiState.value.prefs.activeHost
                    if (active != null &&
                        active.preferredChannel != TransportChannel.CLOUDFLARED &&
                        (_uiState.value.wsState != WsConnectionState.CONNECTED || _uiState.value.showConnectScreen)
                    ) {
                        connectToHost(active)
                    }
                }
            }
        }

        viewModelScope.launch {
            hostStore.migratePlaintextTokensIfNeeded()
            hostStore.ensureClientId()
            hostStore.prefsFlow.collect { prefs ->
                embeddedTailscale.setProviderMode(prefs.tailscaleProviderMode)
                _uiState.update { it.copy(prefs = prefs) }

                if (!hasInitializedEmbeddedTailscale) {
                    hasInitializedEmbeddedTailscale = true
                    if (prefs.tailscaleProviderMode == TailscaleProviderMode.EMBEDDED) {
                        viewModelScope.launch {
                            embeddedTailscale.start(
                                hostname = prefs.embeddedTailscaleHostname,
                                controlUrl = prefs.embeddedTailscaleControlUrl,
                            )
                        }
                    }
                }

                val active = prefs.activeHost
                if (!hasAutoConnected && active != null) {
                    hasAutoConnected = true
                    if (prefs.tailscaleProviderMode == TailscaleProviderMode.EMBEDDED &&
                        active.preferredChannel != TransportChannel.CLOUDFLARED
                    ) {
                        viewModelScope.launch {
                            // Give embedded tsnet a brief head-start on cold boot before probing PC Bridge
                            withTimeoutOrNull(6_000L) {
                                embeddedTailscale.status.first { st ->
                                    st.isRunning || st.needsLogin || st.backendState == EmbeddedTailscaleBackendState.ERROR
                                }
                            }
                            connectToHost(active)
                        }
                    } else {
                        connectToHost(active)
                    }
                }
            }
        }

        viewModelScope.launch {
            client.wsState.collect { ws ->
                val wasDisconnected = previousWsState != WsConnectionState.CONNECTED
                previousWsState = ws
                _uiState.update { it.copy(wsState = ws) }

                // Whenever WebSocket recovers into CONNECTED after a drop/reconnect,
                // immediately synchronize all data AND the current chat transcript!
                if (ws == WsConnectionState.CONNECTED && wasDisconnected && _uiState.value.status != null) {
                    val now = System.currentTimeMillis()
                    if (now - lastFullSyncAtMs > 1200L) {
                        syncAllData(syncCurrentChat = true, showNotice = false)
                    }
                }
            }
        }

        viewModelScope.launch {
            client.latencyMs.collect { ms ->
                _uiState.update { it.copy(latencyMs = ms) }
            }
        }

        viewModelScope.launch {
            client.activeChannel.collect { ch ->
                _uiState.update { it.copy(activeChannel = ch) }
            }
        }

        viewModelScope.launch {
            client.events.collect { envelope ->
                if (!client.isCurrentConnectionGeneration(envelope.generation)) return@collect
                handleStreamEvent(envelope.event)
            }
        }

        startConnectionSupervisor()
    }

    /**
     * Observes UI state directly inside [viewModelScope] (independent of Activity STARTED lifecycle)
     * so system Dynamic Island & notification bar updates/dismissals execute immediately even while
     * the app is in the background or the screen is off.
     */
    private fun observeIslandServiceSync() {
        viewModelScope.launch {
            _uiState
                .map { st ->
                    val sessions = if (st.showConnectScreen) emptyList() else collectActiveIslandSessions(st)
                    IslandSyncSnapshot(
                        showConnectScreen = st.showConnectScreen,
                        useSystemIsland = st.shouldUseSystemIsland,
                        dynamicIslandEnabled = st.prefs.dynamicIslandEnabled,
                        keepConnectedInBackground = st.prefs.keepConnectedInBackground,
                        wsState = st.wsState,
                        hostName = st.status?.hostName ?: st.prefs.activeHost?.name.orEmpty(),
                        latencyMs = st.latencyMs,
                        sessions = sessions,
                    )
                }
                .distinctUntilChanged()
                .collect { snap ->
                    val primary = snap.sessions.firstOrNull()
                    val keepAliveEnabled = !snap.showConnectScreen && snap.keepConnectedInBackground
                    val hasSession = !snap.showConnectScreen &&
                        primary != null &&
                        (snap.dynamicIslandEnabled || snap.keepConnectedInBackground)
                    val keepAliveStatus = when (snap.wsState) {
                        WsConnectionState.CONNECTED -> {
                            val ms = snap.latencyMs?.let { " · ${it}ms" }.orEmpty()
                            "已实时连接$ms · 后台同步中"
                        }
                        WsConnectionState.CONNECTING -> "正在重连电脑端 Bridge…"
                        WsConnectionState.ERROR, WsConnectionState.DISCONNECTED -> "连接波动，后台自动重连中…"
                    }
                    ActiveSessionIslandService.syncState(
                        context = getApplication(),
                        useSystemIsland = snap.useSystemIsland,
                        hasSession = hasSession,
                        title = primary?.title,
                        status = primary?.let { "${it.statusText}  ${it.workspace}" },
                        chipText = primary?.chipText,
                        count = snap.sessions.size,
                        startedAtMs = primary?.startedAtMs ?: 0L,
                        progress = primary?.progress ?: 30,
                        keepAliveEnabled = keepAliveEnabled,
                        keepAliveHost = snap.hostName,
                        keepAliveStatus = keepAliveStatus,
                    )
                }
        }
    }

    /**
     * Supervises WebSocket health, handles automatic reconnection with backoff,
     * and keeps PC-side active runs & conversation idle states synced in foreground and background.
     */
    private fun startConnectionSupervisor() {
        viewModelScope.launch {
            var reconnectAttempt = 0
            var ticksSincePoll = 0
            while (true) {
                delay(5_000L)
                val st = _uiState.value
                val activeHost = st.prefs.activeHost
                if (activeHost == null || st.showConnectScreen) {
                    reconnectAttempt = 0
                    ticksSincePoll = 0
                    continue
                }

                val hasActiveRuns = st.activeRunId != null || st.activeRuns.isNotEmpty()
                val hasActiveIdleTracker = hasActiveRuns || st.conversations.any { it.notFullyIdle }
                val shouldMaintainConnection = isAppInForeground ||
                    st.prefs.keepConnectedInBackground ||
                    hasActiveRuns

                if (!shouldMaintainConnection) {
                    reconnectAttempt = 0
                    ticksSincePoll = 0
                    // Close lingering socket once background active runs finish and keep-alive is disabled
                    if (st.wsState != WsConnectionState.DISCONNECTED) {
                        client.disconnectWebSocket()
                    }
                    continue
                }

                when (st.wsState) {
                    WsConnectionState.CONNECTED -> {
                        reconnectAttempt = 0
                        // Send periodic ping and enforce pong deadline to detect half-open sockets
                        if (!client.isSocketHealthy(maxStaleMs = 20_000L)) {
                            val pingOk = client.sendPing()
                            if (!pingOk || !client.isSocketHealthy(maxStaleMs = 30_000L)) {
                                client.connectWebSocket(activeHost, force = true)
                            }
                        }
                        val pollIntervalTicks = when {
                            hasActiveIdleTracker -> 2 // every ~10s while tracking any active run or PC task
                            !isAppInForeground && st.prefs.keepConnectedInBackground -> 4 // every ~20s idle keep-alive
                            else -> 0
                        }
                        if (pollIntervalTicks > 0) {
                            ticksSincePoll++
                            if (ticksSincePoll >= pollIntervalTicks) {
                                ticksSincePoll = 0
                                refreshActiveRunsAndLightSync()
                            }
                        } else {
                            ticksSincePoll = 0
                        }
                    }

                    WsConnectionState.DISCONNECTED, WsConnectionState.ERROR -> {
                        reconnectAttempt++
                        val backoffSteps = when {
                            reconnectAttempt <= 2 -> 1
                            reconnectAttempt <= 4 -> 2
                            reconnectAttempt <= 7 -> 3
                            else -> 5
                        }
                        if (reconnectAttempt == 1 || reconnectAttempt % backoffSteps == 0) {
                            delay(Random.nextLong(150L, 900L))
                            val latestHost = _uiState.value.prefs.activeHost ?: continue
                            if (latestHost.id != activeHost.id || _uiState.value.showConnectScreen) continue
                            if (latestHost.preferredChannel == TransportChannel.AUTO && latestHost.hasMultipleChannels) {
                                client.resolveAndFetchStatus(latestHost).onSuccess { conn ->
                                    if (_uiState.value.prefs.activeHost?.id == latestHost.id) {
                                        val synced = mergeProfileWithStatus(latestHost, conn.status)
                                        client.connectWebSocket(synced, force = true, baseUrlOverride = conn.activeBaseUrl)
                                    }
                                }.onFailure {
                                    if (_uiState.value.prefs.activeHost?.id == latestHost.id) {
                                        client.connectWebSocket(latestHost, force = true)
                                    }
                                }
                            } else {
                                client.connectWebSocket(latestHost, force = true)
                            }
                        }
                    }

                    WsConnectionState.CONNECTING -> {
                        if (client.isHandshakeTimedOut()) {
                            client.failStuckHandshake()
                        }
                    }
                }
            }
        }
    }

    private fun refreshActiveRunsAndLightSync() {
        if (lightSyncJob?.isActive == true) return
        val expectedGen = client.currentGeneration()
        val expectedHostId = _uiState.value.prefs.activeHost?.id
        lightSyncJob = viewModelScope.launch {
            val before = _uiState.value
            val prevRuns = before.activeRuns
            val prevConvs = before.conversations
            val hadActiveRuns = prevRuns.isNotEmpty()
            var latestRuns = prevRuns
            client.fetchActiveRuns().onSuccess { res ->
                if (client.currentGeneration() != expectedGen || _uiState.value.prefs.activeHost?.id != expectedHostId) {
                    return@launch
                }
                latestRuns = res.runs
                _uiState.update { it.copy(activeRuns = res.runs) }
                reconcileMissedRunCompletion(res.runs)
            }
            val cur = _uiState.value
            if (client.currentGeneration() != expectedGen || cur.prefs.activeHost?.id != expectedHostId) return@launch
            val shouldSyncConversations = cur.prefs.keepConnectedInBackground ||
                cur.conversations.any { it.notFullyIdle } ||
                hadActiveRuns ||
                latestRuns.isNotEmpty()
            var nextConvs = cur.conversations
            if (shouldSyncConversations) {
                val queryAtStart = cur.sessionSearchQuery
                client.fetchConversations(query = queryAtStart).onSuccess { res ->
                    if (client.currentGeneration() != expectedGen ||
                        _uiState.value.prefs.activeHost?.id != expectedHostId ||
                        _uiState.value.sessionSearchQuery != queryAtStart
                    ) {
                        return@onSuccess
                    }
                    val sanitized = sanitizeConversations(res.conversations, _uiState.value.activeRuns)
                    nextConvs = sanitized
                    _uiState.update { it.copy(conversations = sanitized) }
                }
            }
            detectAndNotifyCompletedRemoteTasks(
                hostId = expectedHostId,
                prevRuns = prevRuns,
                nextRuns = latestRuns,
                prevConvs = prevConvs,
                nextConvs = nextConvs,
            )
        }
    }

    private fun reconcileMissedRunCompletion(remoteRuns: List<ActiveRunInfo>) {
        val st = _uiState.value
        val localRunId = st.activeRunId ?: return
        val startedAt = st.activeRunStartedAtMs ?: 0L
        if (System.currentTimeMillis() - startedAt < 8_000L) return
        if (remoteRuns.any { it.runId == localRunId }) return
        if (syncJob?.isActive == true) return
        if (localRunId in st.abortingRunIds) {
            if (pendingAbortJobs[localRunId]?.isActive == true) return
            viewModelScope.launch {
                val statusRes = client.fetchRunStatus(localRunId).getOrNull()
                when (resolveAbortReconciliation(statusRes)) {
                    AuthoritativeAbortResolution.CONFIRMED_ABORTED -> {
                        completeRunAsAborted(localRunId, statusRes?.conversationId ?: st.currentConversationId, remoteRuns)
                    }
                    AuthoritativeAbortResolution.ALREADY_FINISHED -> {
                        syncAllData(syncCurrentChat = true, showNotice = false)
                    }
                    AuthoritativeAbortResolution.STILL_RUNNING -> Unit
                    AuthoritativeAbortResolution.SYNC_FAILED -> {
                        _uiState.update { cur -> cur.copy(abortingRunIds = cur.abortingRunIds - localRunId) }
                        showIslandNotice(
                            title = "停止状态同步失败",
                            subtitle = "未能确认任务是否已中止",
                            chipText = "同步失败",
                            tone = IslandNoticeTone.WARNING,
                        )
                    }
                }
            }
            return
        }

        val prevTitle = st.currentConversationTitle
        val alreadyHandled = handledTerminalRunIds.containsKey(localRunId)
        markRunHandled(localRunId, st.currentConversationId)
        syncAllData(syncCurrentChat = true, showNotice = false)
        if (!alreadyHandled) {
            notifyTaskCompleted(prevTitle)
        }
    }

    fun onAppForegrounded() {
        val wasInBackground = !isAppInForeground
        isAppInForeground = true
        refreshIslandDiagnostics()
        refreshTailscaleDiagnostics()

        val st = _uiState.value
        if (st.prefs.tailscaleProviderMode == TailscaleProviderMode.EMBEDDED) {
            embeddedTailscale.notifyNetworkChanged()
            embeddedTailscale.refreshStatusFromEngine()
        }
        val activeHost = st.prefs.activeHost ?: return
        if (st.showConnectScreen) return

        val awayDurationMs = if (lastBackgroundAtMs > 0L) System.currentTimeMillis() - lastBackgroundAtMs else 0L
        if (!wasInBackground && awayDurationMs == 0L) return

        viewModelScope.launch {
            val needReconnect = st.wsState != WsConnectionState.CONNECTED ||
                !client.isSocketHealthy(maxStaleMs = 12_000L) ||
                awayDurationMs > 25_000L

            if (needReconnect) {
                if (activeHost.preferredChannel == TransportChannel.AUTO && activeHost.hasMultipleChannels) {
                    val conn = client.resolveAndFetchStatus(activeHost).getOrNull()
                    if (conn != null) {
                        val synced = mergeProfileWithStatus(activeHost, conn.status)
                        client.connectWebSocket(synced, force = true, baseUrlOverride = conn.activeBaseUrl)
                    } else {
                        client.connectWebSocket(activeHost, force = true)
                    }
                } else {
                    client.connectWebSocket(activeHost, force = true)
                }
            } else {
                client.sendPing()
            }

            // Immediately re-sync EVERYTHING including current chat messages, active runs, quota & sessions!
            syncAllData(
                syncCurrentChat = true,
                showNotice = awayDurationMs >= 3_000L || needReconnect,
            )
        }
    }

    fun onAppBackgrounded() {
        isAppInForeground = false
        lastBackgroundAtMs = System.currentTimeMillis()
        // If user did NOT enable background keep-alive and no run is actively streaming,
        // close WebSocket gracefully so returning to foreground always triggers a crisp clean reconnect.
        val st = _uiState.value
        if (!st.prefs.keepConnectedInBackground && st.activeRunId == null && st.activeRuns.isEmpty()) {
            client.disconnectWebSocket()
        }
    }

    fun refreshIslandDiagnostics() {
        val diag = ActiveSessionIslandService.inspectDiagnostics(getApplication())
        _uiState.update { cur ->
            val clearSoftwareNotice = cur.prefs.dynamicIslandEnabled && diag.isSystemIslandReady
            cur.copy(
                islandDiagnostics = diag,
                activeIslandNotice = if (clearSoftwareNotice) null else cur.activeIslandNotice,
            )
        }
    }

    fun testSystemIsland() {
        refreshIslandDiagnostics()
        val st = _uiState.value
        val diag = st.islandDiagnostics
        if (diag.isSystemIslandReady) {
            if (!st.prefs.dynamicIslandEnabled) {
                // Directly test system island even if toggle is off
                ActiveSessionIslandService.showTransientEvent(
                    context = getApplication(),
                    title = "系统灵动岛已就绪",
                    subtitle = diag.romLabel.ifBlank { "实时活动状态正常" },
                    chipText = "系统岛",
                    accentColor = ActiveSessionIslandService.COLOR_INDIGO,
                    durationMs = 4200L,
                )
            } else {
                showIslandNotice(
                    title = "系统灵动岛已就绪",
                    subtitle = diag.romLabel.ifBlank { "实时活动状态正常" },
                    chipText = "系统岛",
                    tone = IslandNoticeTone.MODEL,
                    durationMs = 4200L,
                    pushToSystemIsland = true,
                )
            }
        } else {
            val sub = when {
                diag.supportsNativeLiveUpdates && !diag.notificationsEnabled ->
                    "未开启通知权限，已自动使用软件灵动岛"
                diag.supportsNativeLiveUpdates && (!diag.canPostPromoted || !diag.islandChannelEnabled) ->
                    "未授予系统实时活动/流体云权限，已自动使用软件灵动岛"
                else ->
                    "当前系统不支持原生灵动岛，已自动采用软件实现"
            }
            showIslandNotice(
                title = "软件灵动岛已就绪",
                subtitle = sub,
                chipText = "软件岛",
                tone = IslandNoticeTone.MODEL,
                durationMs = 3600L,
                pushToSystemIsland = false,
            )
        }
    }

    fun dismissIslandNotice() {
        noticeDismissJob?.cancel()
        noticeDismissJob = null
        _uiState.update { it.copy(activeIslandNotice = null) }
    }

    private fun showIslandNotice(
        title: String,
        subtitle: String = "",
        chipText: String = "",
        tone: IslandNoticeTone = IslandNoticeTone.INFO,
        durationMs: Long = 2800L,
        @Suppress("UNUSED_PARAMETER") pushToSystemIsland: Boolean = false,
    ) {
        val notice = IslandNotice(
            title = title,
            subtitle = subtitle,
            chipText = chipText,
            tone = tone,
            durationMs = durationMs,
        )

        // When system Dynamic Island is supported & enabled, route exclusively to system Dynamic Island
        // and never show the in-app software fallback capsule.
        if (_uiState.value.shouldUseSystemIsland) {
            noticeDismissJob?.cancel()
            noticeDismissJob = null
            _uiState.update { it.copy(activeIslandNotice = null) }
            ActiveSessionIslandService.showTransientEvent(
                context = getApplication(),
                title = title,
                subtitle = subtitle.ifBlank { title },
                chipText = chipText.ifBlank { title.take(5) },
                accentColor = notice.toSystemAccentColor(),
                durationMs = durationMs.coerceAtLeast(3200L),
            )
            return
        }

        // Otherwise fall back to the in-app software Dynamic Island overlay (do NOT spam system notifications)
        _uiState.update { it.copy(activeIslandNotice = notice) }

        noticeDismissJob?.cancel()
        noticeDismissJob = viewModelScope.launch {
            delay(durationMs)
            _uiState.update { cur ->
                if (cur.activeIslandNotice?.id == notice.id) cur.copy(activeIslandNotice = null) else cur
            }
        }
    }

    fun selectTab(tab: MainTab) {
        _uiState.update {
            it.copy(
                selectedTab = tab,
                settingsSubPage = if (tab == MainTab.SETTINGS) SettingsSubPage.MAIN else it.settingsSubPage,
            )
        }
        when (tab) {
            MainTab.SESSIONS -> refreshConversations()
            MainTab.WORKSPACE -> {
                refreshWorkspaceFiles(_uiState.value.currentFilePath)
                refreshGitOverview()
            }
            MainTab.SETTINGS -> {
                refreshIslandDiagnostics()
                refreshControlHub()
            }
            MainTab.CHAT -> Unit
        }
    }

    fun openSettingsSubPage(page: SettingsSubPage) {
        _uiState.update { it.copy(settingsSubPage = page) }
        when (page) {
            SettingsSubPage.MCP, SettingsSubPage.PLUGINS, SettingsSubPage.SKILLS -> refreshControlHub()
            SettingsSubPage.ABOUT -> {
                if (_uiState.value.appUpdate.status == AppUpdateStatus.IDLE) {
                    checkAppUpdate(userInitiated = false)
                }
            }
            SettingsSubPage.MAIN -> Unit
        }
    }

    fun closeSettingsSubPage() {
        _uiState.update {
            it.copy(
                settingsSubPage = SettingsSubPage.MAIN,
                viewingSkill = null,
                viewingSkillItem = null,
                isLoadingSkillContent = false,
            )
        }
    }

    fun openConnectScreen() {
        _uiState.update { it.copy(showConnectScreen = true, connectError = null) }
    }

    fun closeConnectScreenIfPossible() {
        if (_uiState.value.status != null || _uiState.value.prefs.activeHost != null) {
            _uiState.update { it.copy(showConnectScreen = false) }
        }
    }

    // ---------- Tailscale & Cloudflared Pairing & Connection ----------

    private data class TrustedReconnectMatch(
        val existingHost: HostProfile?,
        val response: PairExchangeResponse,
        val matchedBaseUrl: String,
    )

    private data class TrustedReconnectOutcome(
        val match: TrustedReconnectMatch? = null,
        val authRequiredError: BridgeHttpException? = null,
        val networkError: Throwable? = null,
    )

    private fun isLikelyDirectTailscaleBaseUrl(baseUrl: String): Boolean {
        val clean = baseUrl.trim().lowercase()
        if (!clean.startsWith("http://")) return false
        val hostPort = clean.removePrefix("http://").substringBefore('/')
        val host = if (hostPort.startsWith("[")) {
            hostPort.substringBefore(']') + "]"
        } else {
            hostPort.substringBefore(':')
        }
        return isTailscaleOrLoopbackHost(host) ||
            (_uiState.value.prefs.tailscaleProviderMode == TailscaleProviderMode.EMBEDDED &&
                !host.contains('.'))
    }

    private fun prioritizeSavedHostsForTarget(
        savedHosts: List<HostProfile>,
        expectedMachineId: String? = null,
        expectedHost: String? = null,
        expectedTunnelUrl: String? = null,
    ): List<HostProfile> {
        val cleanMachine = expectedMachineId?.trim()?.takeIf { it.isNotBlank() }
        val cleanHost = expectedHost?.trim()?.takeIf { it.isNotBlank() }
        val cleanTunnel = normalizeTunnelBaseUrl(expectedTunnelUrl)
        return savedHosts
            .filter { it.token.isNotBlank() }
            .sortedWith(
                compareBy<HostProfile>(
                    { host ->
                        when {
                            cleanMachine != null && host.machineId == cleanMachine -> 0
                            (cleanHost != null && host.host.equals(cleanHost, ignoreCase = true)) ||
                                (cleanTunnel != null && host.normalizedTunnelUrl.equals(cleanTunnel, ignoreCase = true)) -> 1
                            else -> 2
                        }
                    },
                    { -it.lastConnectedAt },
                ),
            )
    }

    /**
     * Tries to authenticate against [candidates] WITHOUT a 6-digit pairing code by:
     * 1. Reusing any already-stored Bearer token accepted by the target PC (supports rotated Quick Tunnel URLs & re-scanned QRs)
     * 2. Falling back to PC-side verified Tailscale peer re-authentication when connecting over Tailscale
     */
    private suspend fun tryReconnectAuthenticatedMachine(
        candidates: List<String>,
        clientId: String,
        expectedMachineId: String? = null,
        expectedHost: String? = null,
        expectedTunnelUrl: String? = null,
    ): TrustedReconnectOutcome {
        val distinctCandidates = candidates.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct()
        if (distinctCandidates.isEmpty()) return TrustedReconnectOutcome()

        val savedHosts = _uiState.value.prefs.hosts
        val prioritizedHosts = prioritizeSavedHostsForTarget(
            savedHosts = savedHosts,
            expectedMachineId = expectedMachineId,
            expectedHost = expectedHost,
            expectedTunnelUrl = expectedTunnelUrl,
        )

        var lastAuthErr: BridgeHttpException? = null
        var lastNetErr: Throwable? = null

        for (baseUrl in distinctCandidates) {
            var baseReachable = true
            val triedTokens = mutableSetOf<String>()

            for (saved in prioritizedHosts) {
                val tok = saved.token.trim()
                if (tok.isBlank() || !triedTokens.add(tok)) continue
                val res = client.reconnectWithToken(baseUrl, tok, clientId)
                if (res.isSuccess) {
                    val payload = res.getOrNull()
                    if (payload != null && payload.ok && payload.token.isNotBlank()) {
                        val expectedM = expectedMachineId?.trim()?.takeIf { it.isNotBlank() }
                        val actualM = payload.machineId?.trim()?.takeIf { it.isNotBlank() }
                        if (expectedM == null || actualM == null || expectedM == actualM) {
                            return TrustedReconnectOutcome(
                                match = TrustedReconnectMatch(saved, payload, baseUrl),
                            )
                        }
                    }
                } else {
                    val err = res.exceptionOrNull()
                    if (err is BridgeHttpException) {
                        lastAuthErr = err
                    } else {
                        lastNetErr = err
                        baseReachable = false
                        break
                    }
                }
            }

            if (baseReachable && isLikelyDirectTailscaleBaseUrl(baseUrl)) {
                val peerRes = client.reconnectTrustedPeer(baseUrl, clientId)
                if (peerRes.isSuccess) {
                    val payload = peerRes.getOrNull()
                    if (payload != null && payload.ok && payload.token.isNotBlank()) {
                        val existing = savedHosts.firstOrNull { host ->
                            (!payload.machineId.isNullOrBlank() && host.machineId == payload.machineId) ||
                                (!payload.tailscaleIp.isNullOrBlank() && host.host.equals(payload.tailscaleIp, ignoreCase = true))
                        }
                        return TrustedReconnectOutcome(
                            match = TrustedReconnectMatch(existing, payload, baseUrl),
                        )
                    }
                } else {
                    val err = peerRes.exceptionOrNull()
                    if (err is BridgeHttpException) {
                        lastAuthErr = err
                    } else {
                        lastNetErr = err
                    }
                }
            }
        }

        return TrustedReconnectOutcome(
            match = null,
            authRequiredError = lastAuthErr,
            networkError = lastNetErr,
        )
    }

    private fun buildMergedProfileFromReconnect(
        existing: HostProfile?,
        res: PairExchangeResponse,
        fallbackHost: String,
        fallbackPort: Int,
        fallbackUseHttps: Boolean,
        fallbackTunnel: String?,
        fallbackName: String,
        preferred: TransportChannel,
    ): HostProfile {
        val tsIp = res.tailscaleIp?.takeIf { it.isNotBlank() }
        val cfUrl = normalizeTunnelBaseUrl(res.cloudflaredUrl)
            ?: normalizeTunnelBaseUrl(fallbackTunnel)
            ?: existing?.normalizedTunnelUrl
        val resolvedHost = tsIp
            ?: fallbackHost.takeIf { it.isNotBlank() }
            ?: existing?.host.orEmpty()
        val resolvedPort = when {
            tsIp != null -> res.port
            fallbackHost.isNotBlank() -> fallbackPort
            else -> existing?.port ?: 18765
        }
        val resolvedUseHttps = when {
            tsIp != null -> false
            fallbackHost.isNotBlank() -> fallbackUseHttps
            else -> existing?.useHttps ?: false
        }
        return HostProfile(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = res.hostName.ifBlank { fallbackName.ifBlank { existing?.name ?: "Antigravity PC" } },
            host = resolvedHost,
            port = resolvedPort,
            token = res.token.trim(),
            machineId = res.machineId?.takeIf { it.isNotBlank() } ?: existing?.machineId,
            deviceId = res.deviceId?.takeIf { it.isNotBlank() } ?: existing?.deviceId,
            useHttps = resolvedUseHttps,
            tunnelUrl = cfUrl,
            preferredChannel = preferred,
            lastConnectedAt = System.currentTimeMillis(),
        )
    }

    fun pairWithQr(rawQr: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isConnecting = true, connectError = null) }
            val trimmed = rawQr.trim()
            val parsed = runCatching { client.json.decodeFromString<QrPairPayload>(trimmed) }.getOrNull()
            if (parsed == null || (parsed.host.isBlank() && parsed.tunnelUrl.isNullOrBlank())) {
                _uiState.update { it.copy(isConnecting = false, connectError = "无效的 Antigravity 配对二维码") }
                return@launch
            }
            val normalizedTunnel = normalizeTunnelBaseUrl(parsed.tunnelUrl)
            val tunnelHost = normalizedTunnel?.substringAfter("://")?.substringBefore("/")?.substringBefore(":")
            val cleanHost = parsed.host.trim()
            val isHostOnlyTunnel = normalizedTunnel != null && parsed.useHttps && cleanHost.equals(tunnelHost, ignoreCase = true)
            val preferred = when (parsed.channel?.lowercase()) {
                "cloudflared" -> TransportChannel.CLOUDFLARED
                "tailscale" -> TransportChannel.TAILSCALE
                else -> if (normalizedTunnel != null && !isHostOnlyTunnel && cleanHost.isNotBlank()) {
                    TransportChannel.AUTO
                } else if (normalizedTunnel != null) {
                    TransportChannel.CLOUDFLARED
                } else {
                    TransportChannel.TAILSCALE
                }
            }

            val clientId = hostStore.ensureClientId()
            val pairingCode = parsed.pairingCode?.trim().orEmpty()
            var resolvedToken = parsed.token.trim()
            var resolvedHost = if (isHostOnlyTunnel) "" else cleanHost
            var resolvedPort = parsed.port
            var resolvedUseHttps = if (isHostOnlyTunnel) false else parsed.useHttps
            var resolvedTunnel = normalizedTunnel
            var resolvedName = parsed.name.ifBlank { cleanHost.ifBlank { tunnelHost ?: "Antigravity PC" } }
            var resolvedMachineId = parsed.machineId?.trim()?.takeIf { it.isNotBlank() }
            var resolvedDeviceId: String? = null
            var existingHost: HostProfile? = null
            var reconnectedWithoutCode = false

            val directBase = if (!isHostOnlyTunnel && cleanHost.isNotBlank()) {
                val scheme = if (parsed.useHttps) "https" else "http"
                "$scheme://$cleanHost:${parsed.port}"
            } else null
            val candidates = when (preferred) {
                TransportChannel.CLOUDFLARED -> listOfNotNull(normalizedTunnel, directBase)
                TransportChannel.TAILSCALE -> listOfNotNull(directBase, normalizedTunnel)
                TransportChannel.AUTO -> listOfNotNull(directBase, normalizedTunnel)
            }

            if (resolvedToken.isBlank()) {
                // First try reusing an existing authenticated credential or trusted Tailscale peer
                // so previously paired machines reconnect without consuming a new 6-digit pairing code.
                val reuseOutcome = tryReconnectAuthenticatedMachine(
                    candidates = candidates,
                    clientId = clientId,
                    expectedMachineId = resolvedMachineId,
                    expectedHost = resolvedHost,
                    expectedTunnelUrl = resolvedTunnel,
                )
                val reusedMatch = reuseOutcome.match
                if (reusedMatch != null) {
                    reconnectedWithoutCode = true
                    existingHost = reusedMatch.existingHost
                    val reusedRes = reusedMatch.response
                    resolvedToken = reusedRes.token.trim()
                    resolvedMachineId = reusedRes.machineId?.takeIf { it.isNotBlank() } ?: resolvedMachineId
                    resolvedDeviceId = reusedRes.deviceId?.takeIf { it.isNotBlank() }
                    if (reusedRes.hostName.isNotBlank()) resolvedName = reusedRes.hostName
                    reusedRes.tailscaleIp?.takeIf { it.isNotBlank() }?.let {
                        resolvedHost = it
                        resolvedPort = reusedRes.port
                        resolvedUseHttps = false
                    }
                    normalizeTunnelBaseUrl(reusedRes.cloudflaredUrl)?.let { resolvedTunnel = it }
                } else if (pairingCode.isNotBlank()) {
                    var exchanged: PairExchangeResponse? = null
                    var lastErr: Throwable? = null
                    for (base in candidates) {
                        val res = client.exchangePairingCode(base, pairingCode, clientId)
                        if (res.isSuccess) {
                            exchanged = res.getOrNull()
                            break
                        } else {
                            lastErr = res.exceptionOrNull()
                        }
                    }
                    if (exchanged == null || exchanged.token.isBlank()) {
                        _uiState.update {
                            it.copy(
                                isConnecting = false,
                                connectError = lastErr?.message ?: "扫码配对失败：一次性配对码无效或已过期，请刷新二维码重试",
                            )
                        }
                        return@launch
                    }
                    resolvedToken = exchanged.token.trim()
                    resolvedMachineId = exchanged.machineId?.takeIf { it.isNotBlank() } ?: resolvedMachineId
                    resolvedDeviceId = exchanged.deviceId?.takeIf { it.isNotBlank() }
                    if (exchanged.hostName.isNotBlank()) resolvedName = exchanged.hostName
                    exchanged.tailscaleIp?.takeIf { it.isNotBlank() }?.let {
                        resolvedHost = it
                        resolvedPort = exchanged.port
                        resolvedUseHttps = false
                    }
                    normalizeTunnelBaseUrl(exchanged.cloudflaredUrl)?.let { resolvedTunnel = it }
                } else {
                    _uiState.update {
                        it.copy(
                            isConnecting = false,
                            connectError = reuseOutcome.authRequiredError?.message
                                ?: reuseOutcome.networkError?.message
                                ?: "无效的 Antigravity 配对二维码",
                        )
                    }
                    return@launch
                }
            }

            val matchedExisting = existingHost ?: _uiState.value.prefs.hosts.firstOrNull { host ->
                (!resolvedMachineId.isNullOrBlank() && host.machineId == resolvedMachineId) ||
                    (resolvedHost.isNotBlank() && host.host.equals(resolvedHost, ignoreCase = true) && host.port == resolvedPort)
            }
            val profile = HostProfile(
                id = matchedExisting?.id ?: UUID.randomUUID().toString(),
                name = resolvedName,
                host = resolvedHost.ifBlank { matchedExisting?.host.orEmpty() },
                port = if (resolvedHost.isNotBlank()) resolvedPort else (matchedExisting?.port ?: 18765),
                token = resolvedToken,
                machineId = resolvedMachineId ?: matchedExisting?.machineId,
                deviceId = resolvedDeviceId ?: matchedExisting?.deviceId,
                useHttps = if (resolvedHost.isNotBlank()) resolvedUseHttps else (matchedExisting?.useHttps ?: false),
                tunnelUrl = resolvedTunnel ?: matchedExisting?.normalizedTunnelUrl,
                preferredChannel = preferred,
            )
            verifyAndActivateHost(profile, reconnectedWithoutCode = reconnectedWithoutCode)
        }
    }

    fun pairWithCode(endpoint: String, portStr: String, code: String, isTunnelMode: Boolean = false) {
        viewModelScope.launch {
            val parsed = parseEndpointInput(endpoint, portStr, forceTunnel = isTunnelMode)
            val cleanCode = code.trim()
            if (parsed == null) {
                _uiState.update {
                    it.copy(
                        connectError = if (isTunnelMode) "请输入有效的 Cloudflared 隧道地址"
                        else "请输入有效的 Tailscale IP / 主机地址",
                    )
                }
                return@launch
            }
            if (cleanCode.isNotEmpty() && cleanCode.length != 6) {
                _uiState.update {
                    it.copy(
                        connectError = "请输入完整的 6 位配对码，或留空以直接连接已认证机器",
                    )
                }
                return@launch
            }

            _uiState.update { it.copy(isConnecting = true, connectError = null) }
            val clientId = hostStore.ensureClientId()

            if (cleanCode.isEmpty()) {
                val outcome = tryReconnectAuthenticatedMachine(
                    candidates = listOf(parsed.baseUrl),
                    clientId = clientId,
                    expectedHost = if (parsed.isTunnel) null else parsed.host,
                    expectedTunnelUrl = parsed.tunnelUrl,
                )
                val match = outcome.match
                if (match != null) {
                    val res = match.response
                    val tsIp = res.tailscaleIp?.takeIf { it.isNotBlank() }
                    val cfUrl = normalizeTunnelBaseUrl(res.cloudflaredUrl) ?: parsed.tunnelUrl ?: match.existingHost?.normalizedTunnelUrl
                    val preferred = when {
                        parsed.isTunnel -> TransportChannel.CLOUDFLARED
                        cfUrl != null && (tsIp != null || !parsed.isTunnel) -> TransportChannel.AUTO
                        cfUrl != null -> TransportChannel.CLOUDFLARED
                        else -> TransportChannel.TAILSCALE
                    }
                    val profile = buildMergedProfileFromReconnect(
                        existing = match.existingHost,
                        res = res,
                        fallbackHost = if (parsed.isTunnel) "" else parsed.host,
                        fallbackPort = if (parsed.isTunnel) 18765 else parsed.port,
                        fallbackUseHttps = if (parsed.isTunnel) false else parsed.useHttps,
                        fallbackTunnel = parsed.tunnelUrl,
                        fallbackName = parsed.host,
                        preferred = preferred,
                    )
                    verifyAndActivateHost(profile, reconnectedWithoutCode = true)
                    return@launch
                }

                val errMsg = when {
                    outcome.authRequiredError != null ->
                        "该机器尚未完成认证或凭据已吊销，请输入电脑端 6 位配对码进行配对"
                    outcome.networkError != null ->
                        "无法连接到 ${parsed.baseUrl} — ${outcome.networkError.message}"
                    else ->
                        "该机器尚未完成认证，请输入电脑端 6 位配对码"
                }
                _uiState.update { it.copy(isConnecting = false, connectError = errMsg) }
                return@launch
            }

            client.exchangePairingCode(parsed.baseUrl, cleanCode, clientId).fold(
                onSuccess = { res ->
                    val tsIp = res.tailscaleIp?.takeIf { it.isNotBlank() }
                    val cfUrl = normalizeTunnelBaseUrl(res.cloudflaredUrl) ?: parsed.tunnelUrl
                    val preferred = when {
                        parsed.isTunnel -> TransportChannel.CLOUDFLARED
                        cfUrl != null && tsIp != null -> TransportChannel.AUTO
                        cfUrl != null -> TransportChannel.CLOUDFLARED
                        else -> TransportChannel.TAILSCALE
                    }
                    val existing = _uiState.value.prefs.hosts.firstOrNull { host ->
                        (!res.machineId.isNullOrBlank() && host.machineId == res.machineId) ||
                            (!tsIp.isNullOrBlank() && host.host.equals(tsIp, ignoreCase = true))
                    }
                    val profile = HostProfile(
                        id = existing?.id ?: UUID.randomUUID().toString(),
                        name = res.hostName.ifBlank { parsed.host },
                        host = tsIp ?: if (parsed.isTunnel) existing?.host.orEmpty() else parsed.host,
                        port = if (tsIp != null) res.port else if (parsed.isTunnel) (existing?.port ?: 18765) else parsed.port,
                        token = res.token,
                        machineId = res.machineId?.takeIf { it.isNotBlank() } ?: existing?.machineId,
                        deviceId = res.deviceId?.takeIf { it.isNotBlank() } ?: existing?.deviceId,
                        useHttps = if (tsIp != null || parsed.isTunnel) false else parsed.useHttps,
                        tunnelUrl = cfUrl ?: existing?.normalizedTunnelUrl,
                        preferredChannel = preferred,
                    )
                    verifyAndActivateHost(profile)
                },
                onFailure = { err ->
                    // If the 6-digit code expired/was consumed, still check if this machine is already authenticated.
                    val fallback = if (err is BridgeHttpException && err.statusCode == 403) {
                        tryReconnectAuthenticatedMachine(
                            candidates = listOf(parsed.baseUrl),
                            clientId = clientId,
                            expectedHost = if (parsed.isTunnel) null else parsed.host,
                            expectedTunnelUrl = parsed.tunnelUrl,
                        ).match
                    } else null
                    if (fallback != null) {
                        val res = fallback.response
                        val tsIp = res.tailscaleIp?.takeIf { it.isNotBlank() }
                        val cfUrl = normalizeTunnelBaseUrl(res.cloudflaredUrl) ?: parsed.tunnelUrl ?: fallback.existingHost?.normalizedTunnelUrl
                        val preferred = when {
                            parsed.isTunnel -> TransportChannel.CLOUDFLARED
                            cfUrl != null && tsIp != null -> TransportChannel.AUTO
                            cfUrl != null -> TransportChannel.CLOUDFLARED
                            else -> TransportChannel.TAILSCALE
                        }
                        val profile = buildMergedProfileFromReconnect(
                            existing = fallback.existingHost,
                            res = res,
                            fallbackHost = if (parsed.isTunnel) "" else parsed.host,
                            fallbackPort = if (parsed.isTunnel) 18765 else parsed.port,
                            fallbackUseHttps = if (parsed.isTunnel) false else parsed.useHttps,
                            fallbackTunnel = parsed.tunnelUrl,
                            fallbackName = parsed.host,
                            preferred = preferred,
                        )
                        verifyAndActivateHost(profile, reconnectedWithoutCode = true)
                    } else {
                        _uiState.update {
                            it.copy(
                                isConnecting = false,
                                connectError = err.message ?: "配对失败，请检查网络连接或配对码是否正确",
                            )
                        }
                    }
                },
            )
        }
    }

    fun pairWithToken(
        endpoint: String,
        portStr: String,
        token: String,
        name: String = "",
        isTunnelMode: Boolean = false,
    ) {
        viewModelScope.launch {
            val parsed = parseEndpointInput(endpoint, portStr, forceTunnel = isTunnelMode)
            val cleanToken = token.trim()
            if (parsed == null || cleanToken.isBlank()) {
                _uiState.update {
                    it.copy(
                        connectError = if (isTunnelMode) "请输入有效的 Cloudflared 隧道地址和 Auth Token"
                        else "请输入 Tailscale IP / 主机地址和 Auth Token"
                    )
                }
                return@launch
            }
            _uiState.update { it.copy(isConnecting = true, connectError = null) }
            val profile = HostProfile(
                id = UUID.randomUUID().toString(),
                name = name.ifBlank { parsed.host },
                host = if (parsed.isTunnel) "" else parsed.host,
                port = if (parsed.isTunnel) 18765 else parsed.port,
                token = cleanToken,
                useHttps = if (parsed.isTunnel) false else parsed.useHttps,
                tunnelUrl = parsed.tunnelUrl,
                preferredChannel = if (parsed.isTunnel) TransportChannel.CLOUDFLARED else TransportChannel.AUTO,
            )
            verifyAndActivateHost(profile)
        }
    }

    private fun mergeProfileWithStatus(profile: HostProfile, st: BridgeStatusResponse): HostProfile {
        val latestTsIp = st.tailscale.selfIp?.takeIf { it.isNotBlank() }
        val latestTunnel = normalizeTunnelBaseUrl(st.cloudflared.publicUrl)
        val updatedName = st.hostName.ifBlank { profile.name }
        val updatedHost = when {
            latestTsIp != null && (profile.host.isBlank() || profile.useHttps) -> latestTsIp
            else -> profile.host
        }
        val updatedPort = if (latestTsIp != null && updatedHost == latestTsIp && (profile.host.isBlank() || profile.useHttps)) 18765 else profile.port
        val updatedUseHttps = if (latestTsIp != null && updatedHost == latestTsIp) false else profile.useHttps
        val updatedTunnel = latestTunnel ?: profile.tunnelUrl
        val updatedMachineId = st.machineId?.takeIf { it.isNotBlank() } ?: profile.machineId
        val updatedDeviceId = st.deviceId?.takeIf { it.isNotBlank() } ?: profile.deviceId

        return profile.copy(
            name = updatedName,
            host = updatedHost,
            port = updatedPort,
            machineId = updatedMachineId,
            deviceId = updatedDeviceId,
            useHttps = updatedUseHttps,
            tunnelUrl = updatedTunnel,
            lastConnectedAt = System.currentTimeMillis(),
        )
    }

    private fun channelLabel(channel: TransportChannel?): String = when (channel) {
        TransportChannel.CLOUDFLARED -> "Cloudflared 隧道"
        TransportChannel.TAILSCALE -> "Tailscale 内网"
        TransportChannel.AUTO, null -> "双通道"
    }

    private suspend fun verifyAndActivateHost(
        profile: HostProfile,
        reconnectedWithoutCode: Boolean = false,
    ) {
        client.resolveAndFetchStatus(profile).fold(
            onSuccess = { conn ->
                val synced = mergeProfileWithStatus(profile, conn.status)
                hostStore.saveHost(synced, setActive = true)
                applyConnectedStatus(synced, conn.status, conn.activeBaseUrl, conn.activeChannel)
                showIslandNotice(
                    title = if (reconnectedWithoutCode) {
                        "已免密重连 · ${channelLabel(conn.activeChannel)}"
                    } else {
                        "${channelLabel(conn.activeChannel)} 已连接"
                    },
                    subtitle = synced.name,
                    chipText = if (reconnectedWithoutCode) {
                        "免密已连"
                    } else if (conn.activeChannel == TransportChannel.CLOUDFLARED) {
                        "隧道已连"
                    } else {
                        "已连接"
                    },
                    tone = IslandNoticeTone.SUCCESS,
                    pushToSystemIsland = true,
                )
            },
            onFailure = { err ->
                _uiState.update {
                    it.copy(
                        isConnecting = false,
                        connectError = "无法连接到 ${profile.displayAddress} — ${err.message}",
                    )
                }
            },
        )
    }

    fun connectToHost(profile: HostProfile) {
        viewModelScope.launch {
            _uiState.update { it.copy(isConnecting = true, connectError = null) }
            hostStore.setActiveHost(profile.id)

            var activeProfile = profile
            // If stored token is empty (e.g. after Keystore reset), attempt trusted Tailscale peer recovery first
            if (activeProfile.token.isBlank()) {
                val directBase = activeProfile.directBaseUrl
                if (directBase != null && isLikelyDirectTailscaleBaseUrl(directBase)) {
                    val recovered = client.reconnectTrustedPeer(directBase, hostStore.ensureClientId()).getOrNull()
                    if (recovered != null && recovered.ok && recovered.token.isNotBlank()) {
                        activeProfile = activeProfile.copy(
                            token = recovered.token.trim(),
                            machineId = recovered.machineId?.takeIf { it.isNotBlank() } ?: activeProfile.machineId,
                            deviceId = recovered.deviceId?.takeIf { it.isNotBlank() } ?: activeProfile.deviceId,
                        )
                    }
                }
            }

            client.resolveAndFetchStatus(activeProfile).fold(
                onSuccess = { conn ->
                    val synced = mergeProfileWithStatus(activeProfile, conn.status)
                    if (synced != profile) {
                        hostStore.saveHost(synced, setActive = true)
                    }
                    applyConnectedStatus(synced, conn.status, conn.activeBaseUrl, conn.activeChannel)
                },
                onFailure = { err ->
                    val isUnauthorized = (err as? BridgeHttpException)?.statusCode == 401 ||
                        err.message?.contains("Unauthorized", ignoreCase = true) == true
                    val directBase = activeProfile.directBaseUrl
                    if (isUnauthorized && directBase != null && isLikelyDirectTailscaleBaseUrl(directBase)) {
                        val recovered = client.reconnectTrustedPeer(directBase, hostStore.ensureClientId()).getOrNull()
                        if (recovered != null && recovered.ok && recovered.token.isNotBlank()) {
                            val refreshedProfile = activeProfile.copy(
                                token = recovered.token.trim(),
                                machineId = recovered.machineId?.takeIf { it.isNotBlank() } ?: activeProfile.machineId,
                                deviceId = recovered.deviceId?.takeIf { it.isNotBlank() } ?: activeProfile.deviceId,
                            )
                            client.resolveAndFetchStatus(refreshedProfile).onSuccess { conn ->
                                val synced = mergeProfileWithStatus(refreshedProfile, conn.status)
                                hostStore.saveHost(synced, setActive = true)
                                applyConnectedStatus(synced, conn.status, conn.activeBaseUrl, conn.activeChannel)
                                return@launch
                            }
                        }
                    }

                    _uiState.update {
                        it.copy(
                            isConnecting = false,
                            showConnectScreen = true,
                            connectError = if (isUnauthorized) {
                                "主机 ${profile.name} 的凭据已失效或被吊销，请重新输入 6 位配对码或扫码配对"
                            } else {
                                "连接 ${profile.name} (${profile.displayAddress}) 失败: ${err.message}"
                            },
                        )
                    }
                },
            )
        }
    }

    fun selectTransportChannel(channel: TransportChannel) {
        val current = _uiState.value.prefs.activeHost ?: return
        if (current.preferredChannel == channel && _uiState.value.activeChannel == channel) return
        viewModelScope.launch {
            val updated = current.copy(preferredChannel = channel)
            _uiState.update { it.copy(isConnecting = true) }
            client.resolveAndFetchStatus(updated).fold(
                onSuccess = { conn ->
                    val synced = mergeProfileWithStatus(updated, conn.status)
                    hostStore.saveHost(synced, setActive = true)
                    applyConnectedStatus(synced, conn.status, conn.activeBaseUrl, conn.activeChannel)
                    showIslandNotice(
                        title = "已切换通讯通道",
                        subtitle = "${channelLabel(conn.activeChannel)} · ${synced.name}",
                        chipText = if (conn.activeChannel == TransportChannel.CLOUDFLARED) "Cloudflared" else "Tailscale",
                        tone = IslandNoticeTone.SUCCESS,
                        pushToSystemIsland = true,
                    )
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isConnecting = false) }
                    showIslandNotice(
                        title = "切换通道失败",
                        subtitle = err.message ?: "目标通道当前不可达",
                        chipText = "切换失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun removeSavedHost(hostId: String) {
        viewModelScope.launch {
            hostStore.removeHost(hostId)
        }
    }

    fun reconnectWebSocket(userInitiated: Boolean = true) {
        val active = _uiState.value.prefs.activeHost ?: return
        viewModelScope.launch {
            if (active.preferredChannel == TransportChannel.AUTO && active.hasMultipleChannels) {
                val conn = client.resolveAndFetchStatus(active).getOrNull()
                if (conn != null) {
                    val synced = mergeProfileWithStatus(active, conn.status)
                    client.connectWebSocket(synced, force = true, baseUrlOverride = conn.activeBaseUrl)
                } else {
                    client.connectWebSocket(active, force = true)
                }
            } else {
                client.connectWebSocket(active, force = true)
            }
            syncAllData(syncCurrentChat = true, showNotice = userInitiated)
        }
    }

    private fun applyConnectedStatus(
        profile: HostProfile,
        st: BridgeStatusResponse,
        activeBaseUrl: String? = null,
        channel: TransportChannel? = null,
    ) {
        trackedHostIdForRunDiff = profile.id
        client.connectWebSocket(profile, force = true, baseUrlOverride = activeBaseUrl)
        val defaultWs = st.workspaces.firstOrNull().orEmpty()
        _uiState.update { cur ->
            cur.copy(
                isConnecting = false,
                connectError = null,
                showConnectScreen = false,
                status = st,
                activeChannel = channel ?: cur.activeChannel,
                quotaSummary = mergeQuotaSummary(cur.quotaSummary, st.quota),
                activeRuns = st.activeRuns,
                selectedWorkspace = cur.selectedWorkspace.ifBlank { defaultWs },
                selectedMode = st.settings.agentMode ?: cur.selectedMode,
            )
        }
        syncAllData(syncCurrentChat = true, showNotice = false)
    }

    fun refreshAllData() {
        syncAllData(syncCurrentChat = true, showNotice = false)
    }

    /**
     * Full parallel synchronization:
     * Fetches host status, models, quota, conversations, control hub, workspace files,
     * AND reconciles the current conversation transcript & active runs so returning from background
     * never leaves stale messages or stuck streaming placeholders.
     */
    fun syncAllData(syncCurrentChat: Boolean = true, showNotice: Boolean = false) {
        syncJob?.cancel()
        syncJob = viewModelScope.launch {
            lastFullSyncAtMs = System.currentTimeMillis()
            val startSnapshot = _uiState.value
            val prevRuns = startSnapshot.activeRuns
            val prevConvs = startSnapshot.conversations
            _uiState.update { it.copy(isSyncingForeground = true) }

            val statusSnapshotAckGen = sendAckGeneration
            val statusSuccess = coroutineScope {
                val statusDef = async { client.fetchStatus() }
                val modelsDef = async { client.fetchModels() }
                val slashDef = async { client.fetchSlashCommands() }
                val quotaDef = async { client.fetchQuota(forceRefresh = false) }
                val convsDef = async { client.fetchConversations(query = _uiState.value.sessionSearchQuery) }
                val mcpDef = async { client.fetchMcpServers() }
                val pluginsDef = async { client.fetchPlugins() }
                val skillsDef = async { client.fetchSkills() }

                val statusRes = statusDef.await()
                statusRes.onSuccess { st ->
                    val currentActive = _uiState.value.prefs.activeHost
                    if (currentActive != null) {
                        val synced = mergeProfileWithStatus(currentActive, st)
                        if (synced.host != currentActive.host ||
                            synced.tunnelUrl != currentActive.tunnelUrl ||
                            synced.name != currentActive.name ||
                            synced.machineId != currentActive.machineId ||
                            synced.deviceId != currentActive.deviceId
                        ) {
                            hostStore.saveHost(synced, setActive = true)
                        }
                    }
                    _uiState.update { cur ->
                        cur.copy(
                            status = st,
                            quotaSummary = mergeQuotaSummary(cur.quotaSummary, st.quota),
                            activeRuns = st.activeRuns,
                            selectedWorkspace = cur.selectedWorkspace.ifBlank { st.workspaces.firstOrNull().orEmpty() },
                        )
                    }
                }

                modelsDef.await().onSuccess { res ->
                    _uiState.update { cur ->
                        val settingsModel = cur.status?.settings?.model
                        val matched = res.models.firstOrNull {
                            it.id.equals(settingsModel, ignoreCase = true) ||
                                it.label.equals(settingsModel, ignoreCase = true)
                        }
                        val resolvedId = matched?.id ?: cur.selectedModel
                        val inferredEffort = inferEffortFromModelId(resolvedId) ?: cur.selectedEffort
                        cur.copy(
                            models = res.models,
                            selectedModel = resolvedId,
                            selectedEffort = inferredEffort,
                        )
                    }
                }

                slashDef.await().onSuccess { res ->
                    _uiState.update { it.copy(slashCommands = res.commands) }
                }

                quotaDef.await().onSuccess { q ->
                    _uiState.update { it.copy(quotaSummary = mergeQuotaSummary(it.quotaSummary, q)) }
                }

                val convsRes = convsDef.await()
                val activeRuns = statusRes.getOrNull()?.activeRuns ?: _uiState.value.activeRuns
                convsRes.onSuccess { res ->
                    val sanitized = sanitizeConversations(res.conversations, activeRuns)
                    _uiState.update { it.copy(conversations = sanitized) }
                }

                mcpDef.await().onSuccess { res -> _uiState.update { it.copy(mcpServers = res.servers) } }
                pluginsDef.await().onSuccess { res -> _uiState.update { it.copy(plugins = res.plugins) } }
                skillsDef.await().onSuccess { res -> _uiState.update { it.copy(skills = res.skills) } }

                val syncSuppression = if (syncCurrentChat) {
                    reconcileCurrentConversationAndActiveRuns(
                        remoteActiveRuns = activeRuns,
                        latestConversations = convsRes.getOrNull()?.conversations,
                        statusSnapshotAckGen = statusSnapshotAckGen,
                    )
                } else {
                    emptySet<String>() to emptySet<String>()
                }
                if (statusRes.isSuccess) {
                    detectAndNotifyCompletedRemoteTasks(
                        hostId = _uiState.value.prefs.activeHost?.id,
                        prevRuns = prevRuns,
                        nextRuns = activeRuns,
                        prevConvs = prevConvs,
                        nextConvs = _uiState.value.conversations,
                        suppressedRunIds = syncSuppression.first,
                        suppressedConvIds = syncSuppression.second,
                    )
                }
                scheduleIdleRecheckIfNeeded(_uiState.value.conversations, activeRuns)

                statusRes.isSuccess
            }

            refreshWorkspaceFiles(_uiState.value.currentFilePath)
            refreshGitOverview()

            _uiState.update { it.copy(isSyncingForeground = false) }

            if (showNotice) {
                if (statusSuccess) {
                    // Do not overwrite a fresh task-completion popup on the Dynamic Island
                    val hasRecentCompletion = System.currentTimeMillis() - lastTaskCompletionNoticeAtMs < 4_500L
                    if (!hasRecentCompletion) {
                        val hostName = _uiState.value.status?.hostName
                            ?: _uiState.value.prefs.activeHost?.name
                            ?: "电脑端"
                        showIslandNotice(
                            title = "已连接并同步最新数据",
                            subtitle = hostName,
                            chipText = "已同步",
                            tone = IslandNoticeTone.SYNC,
                            durationMs = 2400L,
                            pushToSystemIsland = true,
                        )
                    }
                } else {
                    showIslandNotice(
                        title = "同步失败，正在重试",
                        subtitle = "请检查网络连接与 PC Bridge 状态",
                        chipText = "重试中",
                        tone = IslandNoticeTone.WARNING,
                        durationMs = 2800L,
                    )
                }
            }
        }
    }

    /**
     * Authoritative sync for the currently open conversation after foreground resume or reconnect:
     * 1. Reconciles any in-flight runId against PC Bridge's activeRuns (recovers missed deltas if still running,
     *    or finalizes and pulls persisted transcript if finished while backgrounded).
     * 2. Always re-fetches messages, artifacts, and context usage for the active conversation.
     */
    private suspend fun reconcileCurrentConversationAndActiveRuns(
        remoteActiveRuns: List<ActiveRunInfo>,
        latestConversations: List<ConversationSummary>?,
        statusSnapshotAckGen: Long = Long.MAX_VALUE,
    ): Pair<Set<String>, Set<String>> {
        val syncFailedAbortRunIds = mutableSetOf<String>()
        val syncFailedAbortConvIds = mutableSetOf<String>()
        val snapshot = _uiState.value
        val expectedViewGenBeforeLookup = transcriptViewGeneration
        val localRunId = snapshot.visibleChatRunId
        val initialConvId = snapshot.currentConversationId
        var convId = initialConvId

        // 1. Check if the visible chat's run is still alive on PC Bridge AND actually belongs to convId
        val matchedLocalRun = localRunId?.let { id -> remoteActiveRuns.firstOrNull { it.runId == id } }
        val localRunOwnsVisibleConv = matchedLocalRun != null &&
            (convId == null || matchedLocalRun.conversationId == null || convId == matchedLocalRun.conversationId)

        if (matchedLocalRun != null && localRunOwnsVisibleConv) {
            if (convId == null && !matchedLocalRun.conversationId.isNullOrBlank()) {
                convId = matchedLocalRun.conversationId
            }
            _uiState.update { cur ->
                cur.copy(
                    currentConversationId = convId ?: cur.currentConversationId,
                    activeRunPhase = matchedLocalRun.phase.ifBlank { cur.activeRunPhase },
                    activeRunLastTool = matchedLocalRun.lastTool ?: cur.activeRunLastTool,
                    messages = cur.messages.map { m ->
                        if (m.id == "stream-$localRunId") {
                            val syncedContent = matchedLocalRun.accumulatedText
                                ?.takeIf { it.length > m.content.length } ?: m.content
                            val syncedThought = matchedLocalRun.accumulatedThought
                                ?.takeIf { it.length > m.thought.orEmpty().length } ?: m.thought
                            m.copy(content = syncedContent, thought = syncedThought, isStreaming = true)
                        } else m
                    },
                )
            }
            if (!convId.isNullOrBlank()) {
                val expectedNavGen = conversationNavigationGeneration
                client.fetchArtifacts(convId).onSuccess { res ->
                    _uiState.update { cur ->
                        if (shouldApplyConversationArtifacts(cur.currentConversationId, convId) &&
                            conversationNavigationGeneration == expectedNavGen
                        ) {
                            cur.copy(artifacts = res.artifacts)
                        } else cur
                    }
                }
                refreshContextUsage(convId, userInitiated = false)
            }
            return syncFailedAbortRunIds to syncFailedAbortConvIds
        }

        // 2. If localRunId disappeared from remoteActiveRuns (or mismatched conversation), reconcile authoritatively
        if (localRunId != null && matchedLocalRun == null) {
            if (!shouldTreatMissingRunAsFinished(runAcknowledgedAtGen[localRunId], statusSnapshotAckGen)) {
                // This run was acknowledged AFTER the status snapshot was initiated; skip stale reconciliation
                return syncFailedAbortRunIds to syncFailedAbortConvIds
            }
            val isAborting = localRunId in snapshot.abortingRunIds
            val authoritativeStatus = if (isAborting || convId.isNullOrBlank()) {
                client.fetchRunStatus(localRunId).getOrNull()
            } else {
                null
            }
            val currentSnapshot = _uiState.value
            val stillOwnsVisibleChat = shouldApplyReconciledRunOutcome(
                expectedViewGen = expectedViewGenBeforeLookup,
                currentViewGen = transcriptViewGeneration,
                expectedConvId = initialConvId,
                currentConvId = currentSnapshot.currentConversationId,
                expectedRunId = localRunId,
                currentVisibleRunId = currentSnapshot.visibleChatRunId,
            )
            if (!stillOwnsVisibleChat) {
                val resolution = resolveAbortReconciliation(authoritativeStatus)
                if (resolution == AuthoritativeAbortResolution.CONFIRMED_ABORTED) {
                    finalizeRunState(
                        runId = localRunId,
                        conversationId = authoritativeStatus?.conversationId ?: initialConvId,
                        streamStatus = "ABORTED",
                        remoteActiveRuns = remoteActiveRuns,
                        updateCurrentConvId = false,
                    )
                } else if (isAborting && resolution == AuthoritativeAbortResolution.SYNC_FAILED) {
                    syncFailedAbortRunIds.add(localRunId)
                    initialConvId?.takeIf { it.isNotBlank() }?.let { syncFailedAbortConvIds.add(it) }
                    _uiState.update { cur -> cur.copy(abortingRunIds = cur.abortingRunIds - localRunId) }
                }
                return syncFailedAbortRunIds to syncFailedAbortConvIds
            }

            if (convId.isNullOrBlank()) {
                convId = authoritativeStatus?.conversationId ?: latestConversations?.firstOrNull()?.id
            }

            val resolution = resolveAbortReconciliation(authoritativeStatus)
            if (isAborting) {
                when (resolution) {
                    AuthoritativeAbortResolution.CONFIRMED_ABORTED -> {
                        completeRunAsAborted(localRunId, convId, remoteActiveRuns)
                    }
                    AuthoritativeAbortResolution.ALREADY_FINISHED -> {
                        val alreadyHandled = handledTerminalRunIds.containsKey(localRunId)
                        finalizeRunState(
                            runId = localRunId,
                            conversationId = convId,
                            streamStatus = if (authoritativeStatus?.status == "error") "ERROR" else "DONE",
                            remoteActiveRuns = remoteActiveRuns,
                            updateCurrentConvId = false,
                        )
                        if (!alreadyHandled) {
                            val completedTitle = latestConversations?.firstOrNull { it.id == convId }?.displayTitle
                                ?.takeIf { !isPlaceholderConversationTitle(it) && it != "未命名对话" }
                                ?: snapshot.currentConversationTitle
                            notifyTaskCompleted(completedTitle)
                        }
                    }
                    AuthoritativeAbortResolution.STILL_RUNNING -> Unit
                    AuthoritativeAbortResolution.SYNC_FAILED -> {
                        syncFailedAbortRunIds.add(localRunId)
                        convId?.takeIf { it.isNotBlank() }?.let { syncFailedAbortConvIds.add(it) }
                        initialConvId?.takeIf { it.isNotBlank() }?.let { syncFailedAbortConvIds.add(it) }
                        _uiState.update { cur ->
                            if (!shouldApplyReconciledRunOutcome(
                                    expectedViewGen = expectedViewGenBeforeLookup,
                                    currentViewGen = transcriptViewGeneration,
                                    expectedConvId = initialConvId,
                                    currentConvId = cur.currentConversationId,
                                    expectedRunId = localRunId,
                                    currentVisibleRunId = cur.visibleChatRunId,
                                )
                            ) {
                                return@update cur.copy(abortingRunIds = cur.abortingRunIds - localRunId)
                            }
                            cur.copy(
                                abortingRunIds = cur.abortingRunIds - localRunId,
                                activeRunId = if (cur.activeRunId == localRunId) null else cur.activeRunId,
                                activeRunStartedAtMs = if (cur.activeRunId == localRunId) null else cur.activeRunStartedAtMs,
                                activeRunPhase = if (cur.activeRunId == localRunId) "" else cur.activeRunPhase,
                                activeRunLastTool = if (cur.activeRunId == localRunId) null else cur.activeRunLastTool,
                                messages = cur.messages.map { m ->
                                    if (m.id == "stream-$localRunId" && m.isStreaming) {
                                        m.copy(isStreaming = false)
                                    } else m
                                },
                            )
                        }
                        showIslandNotice(
                            title = "停止状态同步失败",
                            subtitle = "未能从电脑端确认任务是否已中止",
                            chipText = "同步失败",
                            tone = IslandNoticeTone.WARNING,
                        )
                    }
                }
            } else if (resolution == AuthoritativeAbortResolution.CONFIRMED_ABORTED) {
                completeRunAsAborted(localRunId, convId, remoteActiveRuns)
            } else {
                val alreadyHandled = handledTerminalRunIds.containsKey(localRunId)
                markRunHandled(localRunId, convId)
                val completedTitle = latestConversations?.firstOrNull { it.id == convId }?.displayTitle
                    ?.takeIf { !isPlaceholderConversationTitle(it) && it != "未命名对话" }
                    ?: snapshot.currentConversationTitle
                _uiState.update { cur ->
                    if (!shouldApplyReconciledRunOutcome(
                            expectedViewGen = expectedViewGenBeforeLookup,
                            currentViewGen = transcriptViewGeneration,
                            expectedConvId = initialConvId,
                            currentConvId = cur.currentConversationId,
                            expectedRunId = localRunId,
                            currentVisibleRunId = cur.visibleChatRunId,
                        )
                    ) {
                        return@update cur
                    }
                    val clearedConvs = if (!convId.isNullOrBlank() && remoteActiveRuns.none { it.conversationId == convId }) {
                        cur.conversations.map { c ->
                            if (c.id == convId && c.notFullyIdle) c.copy(notFullyIdle = false) else c
                        }
                    } else cur.conversations
                    cur.copy(
                        activeRunId = null,
                        activeRunStartedAtMs = null,
                        activeRunPhase = "",
                        activeRunLastTool = null,
                        currentConversationId = convId ?: cur.currentConversationId,
                        conversations = clearedConvs,
                        messages = cur.messages.map { m ->
                            if (m.id == "stream-$localRunId" && m.isStreaming) {
                                m.copy(isStreaming = false, status = "DONE")
                            } else m
                        },
                    )
                }
                if (!alreadyHandled) {
                    notifyTaskCompleted(completedTitle)
                }
            }
        }

        // 3. Always refresh the persisted messages, artifacts, and context for the open conversation
        val targetConvId = convId ?: return syncFailedAbortRunIds to syncFailedAbortConvIds
        val expectedViewGen = transcriptViewGeneration
        val expectedNavGen = conversationNavigationGeneration
        val remoteRunForConv = bindVisibleChatRun(remoteActiveRuns, targetConvId)

        coroutineScope {
            val msgsDef = async { client.fetchMessages(targetConvId, limit = INITIAL_MESSAGE_PAGE_LIMIT) }
            val artsDef = async { client.fetchArtifacts(targetConvId) }
            val ctxDef = async { client.fetchConversationContext(targetConvId) }

            msgsDef.await().onSuccess { res ->
                if (_uiState.value.currentConversationId == targetConvId && transcriptViewGeneration == expectedViewGen) {
                    val matchedSummary = latestConversations?.firstOrNull { it.id == targetConvId }
                    val resolvedTitle = matchedSummary?.displayTitle
                        ?.takeIf { !isPlaceholderConversationTitle(it) && it != "未命名对话" }
                    _uiState.update { cur ->
                        if (cur.currentConversationId != targetConvId || transcriptViewGeneration != expectedViewGen) {
                            return@update cur
                        }
                        transcriptViewGeneration++
                        val merged = mergeRefreshedLatestPage(
                            existingMessages = cur.messages,
                            existingHasMore = cur.hasMoreMessages,
                            existingNextBeforeStep = cur.nextBeforeStep,
                            latestPage = res,
                        )
                        val baseMessages = merged.messages
                        val finalMessages = if (remoteRunForConv != null) {
                            val streamBubble = ChatMessageItem(
                                id = "stream-${remoteRunForConv.runId}",
                                stepIndex = (baseMessages.lastOrNull()?.stepIndex ?: -1) + 1,
                                role = "assistant",
                                type = "AGENT_RESPONSE",
                                content = remoteRunForConv.accumulatedText.orEmpty(),
                                thought = remoteRunForConv.accumulatedThought.orEmpty(),
                                model = remoteRunForConv.model ?: cur.selectedModel,
                                status = "ACTIVE",
                                isStreaming = true,
                            )
                            baseMessages + streamBubble
                        } else {
                            baseMessages
                        }
                        cur.copy(
                            messages = finalMessages,
                            isLoadingMessages = false,
                            hasMoreMessages = merged.hasMore,
                            nextBeforeStep = merged.nextBeforeStep,
                            isLoadingOlderMessages = false,
                            currentConversationTitle = resolvedTitle ?: cur.currentConversationTitle,
                            activeRunId = remoteRunForConv?.runId,
                            activeRunPhase = remoteRunForConv?.phase.orEmpty(),
                            activeRunLastTool = remoteRunForConv?.lastTool,
                            activeRunStartedAtMs = if (remoteRunForConv != null) {
                                runCatching { java.time.Instant.parse(remoteRunForConv.startedAt).toEpochMilli() }
                                    .getOrDefault(System.currentTimeMillis())
                            } else null,
                        )
                    }
                }
            }

            artsDef.await().onSuccess { res ->
                _uiState.update { cur ->
                    if (shouldApplyConversationArtifacts(cur.currentConversationId, targetConvId) &&
                        conversationNavigationGeneration == expectedNavGen
                    ) {
                        cur.copy(artifacts = res.artifacts)
                    } else cur
                }
            }

            ctxDef.await().onSuccess { ctx ->
                _uiState.update { cur ->
                    if (cur.currentConversationId == targetConvId) {
                        cur.copy(contextUsage = ctx)
                    } else cur
                }
            }
        }
        return syncFailedAbortRunIds to syncFailedAbortConvIds
    }

    private fun inferEffortFromModelId(modelId: String): String? {
        val lower = modelId.lowercase()
        return when {
            lower.endsWith("-xhigh") -> "xhigh"
            lower.endsWith("-max") -> "max"
            lower.endsWith("-high") -> "high"
            lower.endsWith("-medium") -> "medium"
            lower.endsWith("-low") -> "low"
            else -> null
        }
    }

    // ---------- Chat & Streaming ----------

    private fun draftKey(convId: String?, workspace: String): String {
        val cid = convId?.trim().orEmpty()
        if (cid.isNotEmpty()) return "conv:$cid"
        return "new:${workspace.trim().trimEnd('\\', '/').lowercase()}"
    }

    private fun saveDraftFor(convId: String?, workspace: String, text: String) {
        val key = draftKey(convId, workspace)
        if (text.isBlank()) {
            composerDrafts.remove(key)
        } else {
            composerDrafts[key] = text
        }
    }

    private fun restoreDraftFor(convId: String?, workspace: String): String =
        composerDrafts[draftKey(convId, workspace)].orEmpty()

    fun updateComposerText(text: String) {
        _uiState.update { cur ->
            saveDraftFor(cur.currentConversationId, cur.selectedWorkspace, text)
            cur.copy(composerText = text)
        }
    }

    fun appendToComposer(snippet: String) {
        _uiState.update { cur ->
            val sep = if (cur.composerText.isNotEmpty() && !cur.composerText.endsWith(" ")) " " else ""
            val updated = cur.composerText + sep + snippet
            saveDraftFor(cur.currentConversationId, cur.selectedWorkspace, updated)
            cur.copy(composerText = updated)
        }
    }

    fun startNewConversation() {
        transcriptViewGeneration++
        conversationNavigationGeneration++
        _uiState.update { cur ->
            saveDraftFor(cur.currentConversationId, cur.selectedWorkspace, cur.composerText)
            val nextDraft = restoreDraftFor(null, cur.selectedWorkspace)
            cur.copy(
                currentConversationId = null,
                currentConversationTitle = "新对话",
                messages = emptyList(),
                isLoadingMessages = false,
                hasMoreMessages = false,
                nextBeforeStep = null,
                isLoadingOlderMessages = false,
                activeRunId = null,
                activeRunStartedAtMs = null,
                activeRunPhase = "",
                activeRunLastTool = null,
                artifacts = emptyList(),
                viewingArtifact = null,
                contextUsage = null,
                composerText = nextDraft,
                pendingAttachments = emptyList(),
                selectedTab = MainTab.CHAT,
            )
        }
    }

    fun openConversation(conv: ConversationSummary) {
        val viewGen = ++transcriptViewGeneration
        val navGen = ++conversationNavigationGeneration
        val prevWorkspace = _uiState.value.selectedWorkspace
        val targetWorkspace = conv.workspaces.firstOrNull() ?: prevWorkspace
        val workspaceChanged = !targetWorkspace.equals(prevWorkspace, ignoreCase = true)
        _uiState.update { cur ->
            saveDraftFor(cur.currentConversationId, cur.selectedWorkspace, cur.composerText)
            val nextDraft = restoreDraftFor(conv.id, targetWorkspace)
            val boundRun = bindVisibleChatRun(cur.activeRuns, conv.id)
            cur.copy(
                currentConversationId = conv.id,
                currentConversationTitle = conv.displayTitle,
                selectedWorkspace = targetWorkspace,
                selectedTab = MainTab.CHAT,
                messages = emptyList(),
                isLoadingMessages = true,
                hasMoreMessages = false,
                nextBeforeStep = null,
                isLoadingOlderMessages = false,
                artifacts = emptyList(),
                viewingArtifact = null,
                contextUsage = null,
                composerText = nextDraft,
                pendingAttachments = emptyList(),
                mentionFilePath = if (workspaceChanged) "" else cur.mentionFilePath,
                mentionFileSearchQuery = if (workspaceChanged) "" else cur.mentionFileSearchQuery,
                mentionFileEntries = if (workspaceChanged) emptyList() else cur.mentionFileEntries,
                activeRunId = boundRun?.runId,
                activeRunStartedAtMs = boundRun?.let { r ->
                    runCatching { java.time.Instant.parse(r.startedAt).toEpochMilli() }
                        .getOrDefault(System.currentTimeMillis())
                },
                activeRunPhase = boundRun?.phase.orEmpty(),
                activeRunLastTool = boundRun?.lastTool,
            )
        }
        if (workspaceChanged) {
            refreshWorkspaceFiles("", queryOverride = "")
        }
        viewModelScope.launch {
            client.fetchMessages(conv.id, limit = INITIAL_MESSAGE_PAGE_LIMIT).fold(
                onSuccess = { res ->
                    _uiState.update { cur ->
                        if (cur.currentConversationId != conv.id || transcriptViewGeneration != viewGen) {
                            return@update cur
                        }
                        val activeForConv = bindVisibleChatRun(cur.activeRuns, conv.id)
                        val baseMessages = res.messages
                        val finalMessages = if (activeForConv != null && baseMessages.none { it.id == "stream-${activeForConv.runId}" }) {
                            val streamBubble = ChatMessageItem(
                                id = "stream-${activeForConv.runId}",
                                stepIndex = (baseMessages.lastOrNull()?.stepIndex ?: -1) + 1,
                                role = "assistant",
                                type = "AGENT_RESPONSE",
                                content = activeForConv.accumulatedText.orEmpty(),
                                thought = activeForConv.accumulatedThought.orEmpty(),
                                model = activeForConv.model ?: cur.selectedModel,
                                status = "ACTIVE",
                                isStreaming = true,
                            )
                            baseMessages + streamBubble
                        } else {
                            baseMessages
                        }
                        cur.copy(
                            messages = finalMessages,
                            hasMoreMessages = res.hasMore,
                            nextBeforeStep = res.nextBeforeStep,
                            isLoadingMessages = false,
                            activeRunId = activeForConv?.runId,
                            activeRunPhase = activeForConv?.phase.orEmpty(),
                            activeRunLastTool = activeForConv?.lastTool,
                            activeRunStartedAtMs = activeForConv?.let { r ->
                                runCatching { java.time.Instant.parse(r.startedAt).toEpochMilli() }
                                    .getOrDefault(System.currentTimeMillis())
                            },
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update { cur ->
                        if (cur.currentConversationId == conv.id && transcriptViewGeneration == viewGen) {
                            cur.copy(isLoadingMessages = false)
                        } else cur
                    }
                    showIslandNotice(
                        title = "读取历史记录失败",
                        subtitle = err.message.orEmpty(),
                        chipText = "读取失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
            client.fetchArtifacts(conv.id).onSuccess { res ->
                _uiState.update { cur ->
                    if (shouldApplyConversationArtifacts(cur.currentConversationId, conv.id) &&
                        conversationNavigationGeneration == navGen
                    ) {
                        cur.copy(artifacts = res.artifacts)
                    } else cur
                }
            }
            refreshContextUsage(conv.id, userInitiated = false)
        }
    }

    fun loadOlderMessages() {
        val st = _uiState.value
        val convId = st.currentConversationId ?: return
        val beforeStep = st.nextBeforeStep ?: return
        if (!st.hasMoreMessages || st.isLoadingOlderMessages) return
        val expectedViewGen = transcriptViewGeneration

        _uiState.update { it.copy(isLoadingOlderMessages = true) }
        viewModelScope.launch {
            client.fetchMessages(convId, limit = INITIAL_MESSAGE_PAGE_LIMIT, beforeStep = beforeStep).fold(
                onSuccess = { res ->
                    _uiState.update { cur ->
                        if (!shouldAcceptOlderPageResponse(
                                currentConvId = cur.currentConversationId,
                                expectedConvId = convId,
                                currentViewGen = transcriptViewGeneration,
                                expectedViewGen = expectedViewGen,
                                currentBeforeStep = cur.nextBeforeStep,
                                expectedBeforeStep = beforeStep,
                            )
                        ) {
                            return@update if (cur.currentConversationId == convId && transcriptViewGeneration == expectedViewGen) {
                                cur.copy(isLoadingOlderMessages = false)
                            } else cur
                        }
                        cur.copy(
                            messages = mergeOlderMessages(res.messages, cur.messages),
                            hasMoreMessages = res.hasMore,
                            nextBeforeStep = res.nextBeforeStep,
                            isLoadingOlderMessages = false,
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update { cur ->
                        if (cur.currentConversationId == convId && transcriptViewGeneration == expectedViewGen) {
                            cur.copy(isLoadingOlderMessages = false)
                        } else cur
                    }
                    showIslandNotice(
                        title = "加载历史消息失败",
                        subtitle = err.message.orEmpty(),
                        chipText = "加载失败",
                        tone = IslandNoticeTone.WARNING,
                    )
                },
            )
        }
    }

    fun openActiveSession(conversationId: String?) {
        if (conversationId.isNullOrBlank()) {
            _uiState.update { it.copy(selectedTab = MainTab.CHAT) }
            return
        }
        if (conversationId == _uiState.value.currentConversationId) {
            _uiState.update { it.copy(selectedTab = MainTab.CHAT) }
            return
        }
        val existing = _uiState.value.conversations.firstOrNull { it.id == conversationId }
        if (existing != null) {
            openConversation(existing)
        } else {
            openConversation(ConversationSummary(id = conversationId, title = "活跃会话"))
        }
    }

    fun addPendingAttachments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        val cr = app.contentResolver
        val added = mutableListOf<PendingAttachment>()
        var skippedLarge = 0
        for (uri in uris) {
            var name = "file_${System.currentTimeMillis()}"
            var size = 0L
            runCatching {
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0) cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                    }
                }
            }
            if (size > 18L * 1024L * 1024L) {
                skippedLarge++
                continue
            }
            val mime = cr.getType(uri) ?: guessMimeFromName(name)
            val isImage = mime.startsWith("image/", ignoreCase = true) ||
                name.substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic")
            added.add(
                PendingAttachment(
                    id = UUID.randomUUID().toString(),
                    uriString = uri.toString(),
                    name = name,
                    mimeType = mime,
                    size = size,
                    isImage = isImage,
                ),
            )
        }
        if (added.isNotEmpty()) {
            _uiState.update { cur ->
                val existingUris = cur.pendingAttachments.map { it.uriString }.toSet()
                val unique = added.filterNot { it.uriString in existingUris }
                cur.copy(pendingAttachments = (cur.pendingAttachments + unique).take(8))
            }
        }
        if (skippedLarge > 0) {
            showIslandNotice(
                title = "附件超出大小限制",
                subtitle = "已跳过 $skippedLarge 个超过 18 MB 的文件",
                chipText = "已跳过",
                tone = IslandNoticeTone.WARNING,
            )
        }
    }

    private fun guessMimeFromName(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "pdf" -> "application/pdf"
            "txt", "md", "log" -> "text/plain"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }
    }

    fun removePendingAttachment(id: String) {
        _uiState.update { cur ->
            cur.copy(pendingAttachments = cur.pendingAttachments.filterNot { it.id == id })
        }
    }

    fun sendPrompt(overridePrompt: String? = null) {
        val snapshot = _uiState.value
        val prompt = (overridePrompt ?: snapshot.composerText).trim()
        val attachmentsToSend = if (overridePrompt == null) snapshot.pendingAttachments else emptyList()
        if ((prompt.isEmpty() && attachmentsToSend.isEmpty()) ||
            snapshot.activeRunId != null ||
            snapshot.isUploadingAttachments ||
            pendingSendAck != null
        ) return

        // Pin destination host, connection generation, conversation, and workspace at send start
        val targetHostId = snapshot.prefs.activeHost?.id
        val targetGen = client.currentGeneration()
        val targetConvId = snapshot.currentConversationId
        val targetWorkspace = snapshot.selectedWorkspace
        val targetModel = snapshot.selectedModel
        val targetMode = snapshot.selectedMode
        val targetEffort = snapshot.selectedEffort
        val targetSandbox = snapshot.sandboxEnabled

        viewModelScope.launch {
            val uploaded = mutableListOf<UploadedAttachment>()
            val msgAttachments = mutableListOf<MessageAttachment>()

            if (attachmentsToSend.isNotEmpty()) {
                _uiState.update { it.copy(isUploadingAttachments = true) }
                val cr = getApplication<Application>().contentResolver
                for (att in attachmentsToSend) {
                    val uploadRes = client.uploadAttachmentStream(
                        contentResolver = cr,
                        uri = Uri.parse(att.uriString),
                        workspace = targetWorkspace,
                        fileName = att.name,
                        mimeType = att.mimeType,
                        knownSize = att.size,
                    )
                    val remote = uploadRes.getOrNull()?.attachment
                    if (remote == null) {
                        _uiState.update { it.copy(isUploadingAttachments = false) }
                        showIslandNotice(
                            title = "上传附件失败",
                            subtitle = uploadRes.exceptionOrNull()?.message ?: att.name,
                            chipText = "失败",
                            tone = IslandNoticeTone.ERROR,
                        )
                        return@launch
                    }
                    uploaded.add(remote)
                    msgAttachments.add(
                        MessageAttachment(
                            name = remote.name,
                            mimeType = remote.mimeType,
                            size = remote.size,
                            isImage = remote.isImage,
                            localUri = att.uriString,
                            remotePath = remote.fullPath,
                        ),
                    )
                }
                _uiState.update { it.copy(isUploadingAttachments = false) }
            }

            // Abort sending cleanly if the user switched host, connection, conversation, or workspace during upload
            val afterUpload = _uiState.value
            val targetChanged = afterUpload.prefs.activeHost?.id != targetHostId ||
                client.currentGeneration() != targetGen ||
                afterUpload.currentConversationId != targetConvId ||
                afterUpload.selectedWorkspace != targetWorkspace
            if (targetChanged) {
                showIslandNotice(
                    title = "发送目标已切换，已取消发送",
                    subtitle = "草稿与附件已保留，请确认目标后重新发送",
                    chipText = "已取消",
                    tone = IslandNoticeTone.WARNING,
                    durationMs = 3400L,
                )
                return@launch
            }

            val runId = UUID.randomUUID().toString()
            val displayPrompt = prompt.ifBlank {
                if (msgAttachments.size == 1) "请查看附件：${msgAttachments.first().name}"
                else "请查看这 ${msgAttachments.size} 个附件"
            }
            val userMsg = ChatMessageItem(
                id = "local-u-$runId",
                stepIndex = afterUpload.messages.size,
                role = "user",
                type = "USER_INPUT",
                content = displayPrompt,
                status = "DONE",
                attachments = msgAttachments,
            )
            val streamingAssistant = ChatMessageItem(
                id = "stream-$runId",
                stepIndex = afterUpload.messages.size + 1,
                role = "assistant",
                type = "AGENT_RESPONSE",
                content = "",
                thought = "",
                model = targetModel,
                status = "ACTIVE",
                isStreaming = true,
            )

            val startedMs = System.currentTimeMillis()
            val pendingAck = PendingSendAck(
                runId = runId,
                clearComposer = overridePrompt == null,
                conversationId = targetConvId,
                displayPrompt = displayPrompt,
                userMsg = userMsg,
                streamingAssistant = streamingAssistant,
                startedAtMs = startedMs,
            )
            pendingSendAck = pendingAck

            val sent = client.sendPromptWs(
                runId = runId,
                prompt = prompt,
                conversationId = targetConvId,
                workspace = targetWorkspace,
                model = targetModel,
                mode = targetMode,
                effort = targetEffort,
                sandbox = targetSandbox,
                attachments = uploaded,
            )

            if (!sent) {
                pendingSendAck = null
                showIslandNotice(
                    title = "连接已断开，正在重连",
                    subtitle = "草稿已保留，重连成功后可重新发送",
                    chipText = "重连中",
                    tone = IslandNoticeTone.WARNING,
                )
                reconnectWebSocket(userInitiated = false)
                return@launch
            }

            // Watchdog: verify run acceptance via GET /api/runs/:runId if server ACK doesn't arrive within 6s
            ackWatchdogJob?.cancel()
            ackWatchdogJob = viewModelScope.launch {
                delay(6_000L)
                val stillPending = pendingSendAck ?: return@launch
                if (stillPending.runId != runId) return@launch
                val statusRes = client.fetchRunStatus(runId).getOrNull()
                if (statusRes != null && (statusRes.status == "running" || statusRes.status == "completed")) {
                    confirmPendingSendAck(stillPending)
                    if (statusRes.status == "completed") {
                        syncAllData(syncCurrentChat = true, showNotice = false)
                    }
                } else {
                    pendingSendAck = null
                    showIslandNotice(
                        title = "未收到 PC 端确认",
                        subtitle = "草稿已保留，请检查连接后重试发送",
                        chipText = "未确认",
                        tone = IslandNoticeTone.WARNING,
                        durationMs = 3600L,
                    )
                }
            }
        }
    }

    private fun confirmPendingSendAck(pending: PendingSendAck) {
        if (pendingSendAck?.runId != pending.runId) return
        pendingSendAck = null
        ackWatchdogJob?.cancel()
        ackWatchdogJob = null
        transcriptViewGeneration++
        runAcknowledgedAtGen[pending.runId] = ++sendAckGeneration
        pending.conversationId?.takeIf { it.isNotBlank() }?.let {
            recentlyCompletedConvAtMs.remove(it)
        }
        _uiState.update { cur ->
            val alreadyInserted = cur.messages.any { it.id == pending.userMsg.id || it.id == pending.streamingAssistant.id }
            if (pending.clearComposer) {
                composerDrafts.remove(draftKey(pending.conversationId, cur.selectedWorkspace))
            }
            cur.copy(
                composerText = if (pending.clearComposer) "" else cur.composerText,
                pendingAttachments = if (pending.clearComposer) emptyList() else cur.pendingAttachments,
                activeRunId = pending.runId,
                activeRunStartedAtMs = pending.startedAtMs,
                activeRunPhase = cur.activeRunPhase.ifBlank { "starting" },
                activeRunLastTool = null,
                currentConversationTitle = if (cur.currentConversationId == null && cur.messages.isEmpty()) {
                    pending.displayPrompt.take(28)
                } else cur.currentConversationTitle,
                messages = if (alreadyInserted) cur.messages else cur.messages + pending.userMsg + pending.streamingAssistant,
            )
        }
        refreshActiveRuns()
    }

    fun abortCurrentRun() {
        val runId = _uiState.value.activeRunId ?: return
        abortRunById(runId)
    }

    fun abortRunById(runId: String) {
        if (runId.isBlank() || pendingAbortJobs[runId]?.isActive == true) return
        val targetConvId = _uiState.value.activeRuns.firstOrNull { it.runId == runId }?.conversationId
            ?: if (_uiState.value.activeRunId == runId) _uiState.value.currentConversationId else null
        val prevPhase = if (_uiState.value.activeRunId == runId) _uiState.value.activeRunPhase else ""

        _uiState.update { cur ->
            cur.copy(
                abortingRunIds = cur.abortingRunIds + runId,
                activeRunPhase = if (cur.activeRunId == runId) "aborting" else cur.activeRunPhase,
            )
        }

        val job = viewModelScope.launch {
            val ackDeferred = CompletableDeferred<Boolean>()
            try {
                val outcome = confirmRunAbort(
                    runId = runId,
                    ackTimeoutMs = 2_500L,
                    prepareAbortAck = { id -> pendingAbortAcks[id] = ackDeferred },
                    sendAbortWs = { id -> client.abortRunWs(id) },
                    awaitAbortAck = { _, timeoutMs ->
                        withTimeoutOrNull(timeoutMs) { ackDeferred.await() }
                    },
                    sendAbortHttp = { id -> client.abortRunHttp(id) },
                    fetchRunStatus = { id -> client.fetchRunStatus(id) },
                )

                when (outcome) {
                    is AbortOutcome.ConfirmedAborted -> {
                        completeRunAsAborted(
                            runId = runId,
                            conversationId = targetConvId,
                        )
                        refreshActiveRuns()
                    }
                    is AbortOutcome.AlreadyFinished -> {
                        if (outcome.status == "aborted") {
                            completeRunAsAborted(runId = runId, conversationId = targetConvId)
                        }
                        refreshActiveRuns()
                    }
                    is AbortOutcome.Failed -> {
                        _uiState.update { cur ->
                            cur.copy(
                                activeRunPhase = if (cur.activeRunId == runId && cur.activeRunPhase == "aborting") prevPhase else cur.activeRunPhase,
                            )
                        }
                        showIslandNotice(
                            title = "停止任务失败",
                            subtitle = outcome.reason,
                            chipText = "停止失败",
                            tone = IslandNoticeTone.ERROR,
                        )
                        refreshActiveRuns()
                    }
                }
            } finally {
                pendingAbortAcks.remove(runId, ackDeferred)
                pendingAbortJobs.remove(runId)
                _uiState.update { cur -> cur.copy(abortingRunIds = cur.abortingRunIds - runId) }
            }
        }
        pendingAbortJobs[runId] = job
    }

    fun refreshActiveRuns() {
        viewModelScope.launch {
            val before = _uiState.value
            val prevRuns = before.activeRuns
            client.fetchActiveRuns().onSuccess { res ->
                _uiState.update { it.copy(activeRuns = res.runs) }
                reconcileMissedRunCompletion(res.runs)
                detectAndNotifyCompletedRemoteTasks(
                    hostId = _uiState.value.prefs.activeHost?.id,
                    prevRuns = prevRuns,
                    nextRuns = res.runs,
                    prevConvs = emptyList(),
                    nextConvs = _uiState.value.conversations,
                )
            }
        }
    }

    private fun mergeQuotaSummary(current: QuotaSummary?, incoming: QuotaSummary?): QuotaSummary? {
        if (incoming == null) return current
        if (current == null) return incoming
        if (!current.available && incoming.available) return incoming
        if (current.available && !incoming.available && current.source != "powertools-fallback") {
            return if (incoming.error.isNotBlank()) current.copy(error = incoming.error, isStale = true) else current
        }
        if (!current.isStale && incoming.isStale && incoming.source == "powertools-fallback") return current
        val curUpdated = current.updatedAtMs ?: 0L
        val incUpdated = incoming.updatedAtMs ?: 0L
        return if (incUpdated >= curUpdated || !incoming.isStale) incoming else current
    }

    fun refreshQuota(userInitiated: Boolean = false, forceRefresh: Boolean = userInitiated) {
        if (_uiState.value.isRefreshingQuota) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshingQuota = true) }
            val startMs = System.currentTimeMillis()
            val result = client.fetchQuota(forceRefresh = forceRefresh)
            if (userInitiated) {
                val elapsed = System.currentTimeMillis() - startMs
                if (elapsed < 600L) delay(600L - elapsed)
            }
            result.fold(
                onSuccess = { q ->
                    val normalized = q.copy(fetchedAtMs = q.fetchedAtMs ?: System.currentTimeMillis())
                    _uiState.update {
                        it.copy(
                            quotaSummary = mergeQuotaSummary(it.quotaSummary, normalized),
                            isRefreshingQuota = false,
                        )
                    }
                    if (userInitiated) {
                        val primary = selectPrimaryQuotaBucket(normalized, _uiState.value.selectedModel)
                        when {
                            normalized.error.isNotBlank() -> showIslandNotice(
                                title = if (normalized.available) "实时额度刷新受阻" else "获取额度失败",
                                subtitle = normalized.error,
                                chipText = "缓存",
                                tone = IslandNoticeTone.WARNING,
                                durationMs = 3000L,
                            )
                            primary != null -> showIslandNotice(
                                title = "额度数据已刷新",
                                subtitle = "${primary.label} 剩余 ${String.format(java.util.Locale.US, "%.1f%%", primary.remainingPercent)}",
                                chipText = "已刷新",
                                tone = IslandNoticeTone.SYNC,
                                durationMs = 2400L,
                            )
                            else -> showIslandNotice(
                                title = "额度数据已刷新",
                                subtitle = "暂未读取到额度数据",
                                chipText = "空",
                                tone = IslandNoticeTone.WARNING,
                                durationMs = 2400L,
                            )
                        }
                    }
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isRefreshingQuota = false) }
                    if (userInitiated) {
                        showIslandNotice(
                            title = "刷新额度失败",
                            subtitle = err.message ?: "请检查电脑 Bridge 连接",
                            chipText = "失败",
                            tone = IslandNoticeTone.ERROR,
                        )
                    }
                },
            )
        }
    }

    fun refreshContextUsage(
        conversationId: String? = _uiState.value.currentConversationId,
        userInitiated: Boolean = false,
    ) {
        if (conversationId.isNullOrBlank()) return
        if (_uiState.value.isRefreshingContext) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshingContext = true) }
            val startMs = System.currentTimeMillis()
            val result = client.fetchConversationContext(conversationId)
            if (userInitiated) {
                val elapsed = System.currentTimeMillis() - startMs
                if (elapsed < 500L) delay(500L - elapsed)
            }
            result.fold(
                onSuccess = { ctx ->
                    _uiState.update { cur ->
                        cur.copy(
                            contextUsage = if (conversationId == cur.currentConversationId) ctx else cur.contextUsage,
                            isRefreshingContext = false,
                        )
                    }
                    if (userInitiated) {
                        showIslandNotice(
                            title = "上下文统计已刷新",
                            subtitle = if (ctx.available) "当前已占用 ${String.format(java.util.Locale.US, "%.1f%%", ctx.usedPercent)}" else "暂无上下文记录",
                            chipText = "已刷新",
                            tone = IslandNoticeTone.SYNC,
                            durationMs = 2200L,
                        )
                    }
                },
                onFailure = {
                    _uiState.update { it.copy(isRefreshingContext = false) }
                },
            )
        }
    }

    private fun markRunHandled(runId: String, conversationId: String?) {
        val now = System.currentTimeMillis()
        if (runId.isNotBlank()) {
            handledTerminalRunIds[runId] = now
            if (handledTerminalRunIds.size > 64) {
                val oldestKey = handledTerminalRunIds.entries.firstOrNull()?.key
                if (oldestKey != null) handledTerminalRunIds.remove(oldestKey)
            }
        }
        conversationId?.takeIf { it.isNotBlank() }?.let {
            recentlyCompletedConvAtMs[it] = now
        }
    }

    private fun markAbortNoticeShown(runId: String): Boolean {
        if (runId.isBlank()) return false
        if (handledAbortNoticeRunIds.containsKey(runId)) return false
        handledAbortNoticeRunIds[runId] = System.currentTimeMillis()
        if (handledAbortNoticeRunIds.size > 64) {
            val oldestKey = handledAbortNoticeRunIds.entries.firstOrNull()?.key
            if (oldestKey != null) handledAbortNoticeRunIds.remove(oldestKey)
        }
        return true
    }

    private fun completeRunAsAborted(
        runId: String,
        conversationId: String?,
        remoteActiveRuns: List<ActiveRunInfo>? = null,
    ) {
        if (runId.isNotBlank()) {
            pendingAbortAcks.remove(runId)?.complete(true)
        }
        finalizeRunState(
            runId = runId,
            conversationId = conversationId,
            streamStatus = "ABORTED",
            remoteActiveRuns = remoteActiveRuns,
        )
        if (markAbortNoticeShown(runId)) {
            showIslandNotice(
                title = "已停止当前任务",
                subtitle = "生成已中止",
                chipText = "已停止",
                tone = IslandNoticeTone.WARNING,
                pushToSystemIsland = true,
            )
        }
    }

    private fun notifyTaskCompleted(taskTitle: String?) {
        if (!_uiState.value.prefs.dynamicIslandEnabled) return
        val cleanTitle = taskTitle?.trim()?.takeIf { it.isNotBlank() } ?: "Antigravity 对话任务"
        lastTaskCompletionNoticeAtMs = System.currentTimeMillis()
        showIslandNotice(
            title = "任务已完成",
            subtitle = cleanTitle,
            chipText = "已完成",
            tone = IslandNoticeTone.SUCCESS,
            durationMs = 4500L,
            pushToSystemIsland = true,
        )
    }

    private fun detectAndNotifyCompletedRemoteTasks(
        hostId: String?,
        prevRuns: List<ActiveRunInfo>,
        nextRuns: List<ActiveRunInfo>,
        prevConvs: List<ConversationSummary>,
        nextConvs: List<ConversationSummary>,
        suppressedRunIds: Set<String> = emptySet(),
        suppressedConvIds: Set<String> = emptySet(),
    ) {
        if (hostId == null || hostId != trackedHostIdForRunDiff) {
            trackedHostIdForRunDiff = hostId
            return
        }
        val nextActiveConvIds = nextRuns.mapNotNullTo(mutableSetOf()) { it.conversationId }
        val now = System.currentTimeMillis()
        recentlyCompletedConvAtMs.entries.removeIf { now - it.value > 15_000L }

        val abortingRunIds = _uiState.value.abortingRunIds
        val diff = classifyDisappearedActiveRuns(
            prevRuns = prevRuns,
            nextRuns = nextRuns,
            handledTerminalRunIds = handledTerminalRunIds.keys,
            abortingRunIds = abortingRunIds,
            suppressedRunIds = suppressedRunIds,
        )

        var notifiedTitle: String? = null
        for (oldRun in diff.completedRunsToNotify) {
            markRunHandled(oldRun.runId, oldRun.conversationId)
            if (notifiedTitle == null) {
                notifiedTitle = oldRun.title.ifBlank {
                    nextConvs.firstOrNull { it.id == oldRun.conversationId }?.displayTitle
                        ?: prevConvs.firstOrNull { it.id == oldRun.conversationId }?.displayTitle
                        ?: "电脑端任务"
                }
            }
        }

        if (diff.abortingRunsToReconcile.isNotEmpty()) {
            for (abortRun in diff.abortingRunsToReconcile) {
                if (pendingAbortJobs[abortRun.runId]?.isActive == true) continue
                viewModelScope.launch {
                    val statusRes = client.fetchRunStatus(abortRun.runId).getOrNull()
                    when (resolveAbortReconciliation(statusRes)) {
                        AuthoritativeAbortResolution.CONFIRMED_ABORTED -> {
                            completeRunAsAborted(
                                runId = abortRun.runId,
                                conversationId = statusRes?.conversationId ?: abortRun.conversationId,
                                remoteActiveRuns = nextRuns,
                            )
                        }
                        AuthoritativeAbortResolution.ALREADY_FINISHED -> {
                            val alreadyHandled = handledTerminalRunIds.containsKey(abortRun.runId)
                            finalizeRunState(
                                runId = abortRun.runId,
                                conversationId = statusRes?.conversationId ?: abortRun.conversationId,
                                streamStatus = if (statusRes?.status == "error") "ERROR" else "DONE",
                                remoteActiveRuns = nextRuns,
                            )
                            if (!alreadyHandled) {
                                val title = abortRun.title.ifBlank {
                                    nextConvs.firstOrNull { it.id == abortRun.conversationId }?.displayTitle
                                        ?: prevConvs.firstOrNull { it.id == abortRun.conversationId }?.displayTitle
                                        ?: "电脑端任务"
                                }
                                notifyTaskCompleted(title)
                            }
                        }
                        AuthoritativeAbortResolution.STILL_RUNNING -> Unit
                        AuthoritativeAbortResolution.SYNC_FAILED -> {
                            _uiState.update { cur -> cur.copy(abortingRunIds = cur.abortingRunIds - abortRun.runId) }
                            showIslandNotice(
                                title = "停止状态同步失败",
                                subtitle = "未能确认任务是否已中止",
                                chipText = "同步失败",
                                tone = IslandNoticeTone.WARNING,
                            )
                        }
                    }
                }
            }
        }

        val abortingConvIds = prevRuns
            .filter { it.runId in abortingRunIds || it.runId in suppressedRunIds }
            .mapNotNullTo(mutableSetOf()) { it.conversationId }
        abortingConvIds.addAll(suppressedConvIds)

        if (notifiedTitle == null && prevConvs.isNotEmpty() && nextConvs.isNotEmpty()) {
            val nextConvById = nextConvs.associateBy { it.id }
            for (oldConv in prevConvs) {
                if (oldConv.id in abortingConvIds) continue
                val wasRunning = oldConv.notFullyIdle &&
                    !oldConv.status.equals("CASCADE_RUN_STATUS_IDLE", ignoreCase = true)
                if (!wasRunning) continue
                val nextConv = nextConvById[oldConv.id] ?: continue
                val stillRunning = nextConv.notFullyIdle &&
                    !nextConv.status.equals("CASCADE_RUN_STATUS_IDLE", ignoreCase = true)
                if (!stillRunning && oldConv.id !in nextActiveConvIds && !recentlyCompletedConvAtMs.containsKey(oldConv.id)) {
                    recentlyCompletedConvAtMs[oldConv.id] = now
                    notifiedTitle = nextConv.displayTitle.ifBlank { oldConv.displayTitle.ifBlank { "电脑端会话" } }
                    break
                }
            }
        }

        if (notifiedTitle != null) {
            notifyTaskCompleted(notifiedTitle)
        }
    }

    private fun sanitizeConversations(
        convs: List<ConversationSummary>,
        activeRuns: List<ActiveRunInfo>,
    ): List<ConversationSummary> {
        val now = System.currentTimeMillis()
        val activeConvIds = activeRuns.mapNotNull { it.conversationId }.toSet()
        recentlyCompletedConvAtMs.entries.removeIf { now - it.value > 15_000L }
        return convs.map { c ->
            val completedAt = recentlyCompletedConvAtMs[c.id]
            val suppressStaleIdle = completedAt != null &&
                (now - completedAt) <= 15_000L &&
                c.id !in activeConvIds
            if (suppressStaleIdle || c.status.equals("CASCADE_RUN_STATUS_IDLE", ignoreCase = true)) {
                if (c.notFullyIdle) c.copy(notFullyIdle = false) else c
            } else {
                c
            }
        }
    }

    private fun scheduleIdleRecheckIfNeeded(convs: List<ConversationSummary>, activeRuns: List<ActiveRunInfo>) {
        val activeConvIds = activeRuns.mapNotNull { it.conversationId }.toSet()
        val hasUnbackedIdle = convs.any { it.notFullyIdle && it.id !in activeConvIds }
        if (!hasUnbackedIdle) {
            idleRecheckJob?.cancel()
            idleRecheckJob = null
            return
        }
        if (idleRecheckJob?.isActive == true) return
        idleRecheckJob = viewModelScope.launch {
            delay(2_500L)
            client.fetchActiveRuns().onSuccess { runsRes ->
                _uiState.update { it.copy(activeRuns = runsRes.runs) }
                client.fetchConversations(query = _uiState.value.sessionSearchQuery).onSuccess { convsRes ->
                    val sanitized = sanitizeConversations(convsRes.conversations, runsRes.runs)
                    _uiState.update { it.copy(conversations = sanitized) }
                }
            }
        }
    }

    private fun finalizeRunState(
        runId: String,
        conversationId: String?,
        streamStatus: String,
        fallbackContent: String? = null,
        tokens: TokenUsage? = null,
        remoteActiveRuns: List<ActiveRunInfo>? = null,
        updateCurrentConvId: Boolean = false,
    ) {
        val convId = if (updateCurrentConvId) {
            conversationId ?: _uiState.value.currentConversationId
        } else {
            conversationId
        }
        markRunHandled(runId, convId)
        _uiState.update { cur ->
            val isLocal = cur.activeRunId == runId
            val nextRuns = remoteActiveRuns ?: cur.activeRuns.filterNot { it.runId == runId }
            val clearConvIdle = !convId.isNullOrBlank() && nextRuns.none { it.conversationId == convId }
            cur.copy(
                activeRunId = if (isLocal) null else cur.activeRunId,
                activeRunStartedAtMs = if (isLocal) null else cur.activeRunStartedAtMs,
                activeRunPhase = if (isLocal) "" else cur.activeRunPhase,
                activeRunLastTool = if (isLocal) null else cur.activeRunLastTool,
                abortingRunIds = cur.abortingRunIds - runId,
                currentConversationId = if (updateCurrentConvId && !convId.isNullOrBlank()) convId else cur.currentConversationId,
                activeRuns = nextRuns,
                conversations = if (clearConvIdle) {
                    cur.conversations.map { c ->
                        if (c.id == convId && c.notFullyIdle) c.copy(notFullyIdle = false) else c
                    }
                } else cur.conversations,
                messages = cur.messages.map { m ->
                    if (m.id == "stream-$runId") {
                        m.copy(
                            content = if (fallbackContent != null) m.content.ifBlank { fallbackContent } else m.content,
                            status = streamStatus,
                            isStreaming = false,
                            tokens = tokens ?: m.tokens,
                        )
                    } else m
                },
            )
        }
    }

    private fun flushBufferedDeltasNow() {
        deltaFlushJob?.cancel()
        deltaFlushJob = null
        if (pendingTextDeltas.isEmpty() && pendingThoughtDeltas.isEmpty()) return

        val textBatch = pendingTextDeltas.mapValues { it.value.toString() }
        val thoughtBatch = pendingThoughtDeltas.mapValues { it.value.toString() }
        pendingTextDeltas.clear()
        pendingThoughtDeltas.clear()

        _uiState.update { cur ->
            var nextPhase = cur.activeRunPhase
            val updatedMessages = cur.messages.map { m ->
                if (!m.id.startsWith("stream-")) return@map m
                val runId = m.id.removePrefix("stream-")
                val tDelta = textBatch[runId]
                val thDelta = thoughtBatch[runId]
                if (tDelta == null && thDelta == null) {
                    m
                } else {
                    if (cur.activeRunId == runId) {
                        if (tDelta != null) nextPhase = "responding"
                        else if (thDelta != null && nextPhase != "responding") nextPhase = "thinking"
                    }
                    m.copy(
                        content = if (tDelta != null) m.content + tDelta else m.content,
                        thought = if (thDelta != null) m.thought.orEmpty() + thDelta else m.thought,
                    )
                }
            }
            cur.copy(activeRunPhase = nextPhase, messages = updatedMessages)
        }
    }

    private fun scheduleDeltaFlush() {
        if (deltaFlushJob?.isActive == true) return
        deltaFlushJob = viewModelScope.launch {
            delay(50L)
            flushBufferedDeltasNow()
        }
    }

    private fun checkRunSequenceGap(ev: StreamEvent) {
        val runId = ev.runId
        val seq = ev.seq ?: return
        if (runId.isBlank()) return
        val prev = lastSeqByRun[runId]
        lastSeqByRun[runId] = seq
        if (prev != null && seq > prev + 1 && gapSyncInFlightRuns.add(runId)) {
            viewModelScope.launch {
                try {
                    client.fetchRunStatus(runId).onSuccess { snap ->
                        _uiState.update { cur ->
                            cur.copy(
                                messages = cur.messages.map { m ->
                                    if (m.id == "stream-$runId") {
                                        val syncedContent = snap.accumulatedText
                                            ?.takeIf { it.length > m.content.length } ?: m.content
                                        val syncedThought = snap.accumulatedThought
                                            ?.takeIf { it.length > m.thought.orEmpty().length } ?: m.thought
                                        m.copy(content = syncedContent, thought = syncedThought)
                                    } else m
                                },
                            )
                        }
                    }
                } finally {
                    gapSyncInFlightRuns.remove(runId)
                }
            }
        }
    }

    private fun handleStreamEvent(ev: StreamEvent) {
        checkRunSequenceGap(ev)

        // If an older bridge without run_ack emits run_started/init directly, treat as implicit ACK
        if ((ev.type == "run_started" || ev.type == "init") && pendingSendAck?.runId == ev.runId) {
            pendingSendAck?.let { confirmPendingSendAck(it) }
        }

        when (ev.type) {
            "run_ack" -> {
                val pending = pendingSendAck
                if (pending != null && (pending.runId == ev.runId || ev.runId.isBlank())) {
                    if (ev.accepted == true) {
                        confirmPendingSendAck(pending)
                    } else {
                        pendingSendAck = null
                        ackWatchdogJob?.cancel()
                        ackWatchdogJob = null
                        showIslandNotice(
                            title = "消息被拒绝",
                            subtitle = ev.error ?: "PC 端未能接受该请求，草稿已保留",
                            chipText = "已拒绝",
                            tone = IslandNoticeTone.ERROR,
                            durationMs = 3600L,
                        )
                    }
                }
            }
            "abort_ack" -> {
                if (ev.runId.isNotBlank()) {
                    pendingAbortAcks.remove(ev.runId)?.complete(ev.accepted == true)
                }
            }
            "connected" -> {
                ev.activeRuns?.let { remoteRuns ->
                    val now = System.currentTimeMillis()
                    val snapshot = _uiState.value
                    val localRunId = snapshot.activeRunId
                    val localStillAlive = localRunId == null ||
                        remoteRuns.any { it.runId == localRunId } ||
                        (now - (snapshot.activeRunStartedAtMs ?: now) < 5_000L)
                    val isAbortingDisappeared = localRunId != null && !localStillAlive && localRunId in snapshot.abortingRunIds
                    var completedTitle: String? = null
                    if (localRunId != null && !localStillAlive && !isAbortingDisappeared && !handledTerminalRunIds.containsKey(localRunId)) {
                        markRunHandled(localRunId, snapshot.currentConversationId)
                        completedTitle = snapshot.currentConversationTitle
                    }
                    val clearedStreamId = localRunId?.let { "stream-$it" }
                    _uiState.update { cur ->
                        cur.copy(
                            activeRuns = remoteRuns,
                            activeRunId = if (localStillAlive) cur.activeRunId else null,
                            activeRunStartedAtMs = if (localStillAlive) cur.activeRunStartedAtMs else null,
                            activeRunPhase = if (localStillAlive) cur.activeRunPhase else "",
                            activeRunLastTool = if (localStillAlive) cur.activeRunLastTool else null,
                            messages = if (localStillAlive || isAbortingDisappeared || clearedStreamId == null) cur.messages else cur.messages.map { m ->
                                if (m.id == clearedStreamId && m.isStreaming) {
                                    m.copy(isStreaming = false, status = "DONE")
                                } else m
                            },
                        )
                    }
                    val abortingRunId = if (isAbortingDisappeared) localRunId else null
                    if (abortingRunId != null) {
                        val expectedConvId = snapshot.currentConversationId
                        viewModelScope.launch {
                            val statusRes = client.fetchRunStatus(abortingRunId).getOrNull()
                            when (resolveAbortReconciliation(statusRes)) {
                                AuthoritativeAbortResolution.CONFIRMED_ABORTED -> {
                                    completeRunAsAborted(
                                        runId = abortingRunId,
                                        conversationId = statusRes?.conversationId ?: expectedConvId,
                                        remoteActiveRuns = remoteRuns,
                                    )
                                }
                                AuthoritativeAbortResolution.ALREADY_FINISHED -> {
                                    finalizeRunState(
                                        runId = abortingRunId,
                                        conversationId = statusRes?.conversationId ?: expectedConvId,
                                        streamStatus = if (statusRes?.status == "error") "ERROR" else "DONE",
                                        remoteActiveRuns = remoteRuns,
                                    )
                                }
                                AuthoritativeAbortResolution.STILL_RUNNING -> Unit
                                AuthoritativeAbortResolution.SYNC_FAILED -> {
                                    _uiState.update { cur ->
                                        cur.copy(
                                            abortingRunIds = cur.abortingRunIds - abortingRunId,
                                            messages = cur.messages.map { m ->
                                                if (m.id == "stream-$abortingRunId" && m.isStreaming) {
                                                    m.copy(isStreaming = false)
                                                } else m
                                            },
                                        )
                                    }
                                    showIslandNotice(
                                        title = "停止状态同步失败",
                                        subtitle = "重连后未能确认任务是否已中止",
                                        chipText = "同步失败",
                                        tone = IslandNoticeTone.WARNING,
                                    )
                                }
                            }
                        }
                    } else if (completedTitle != null) {
                        notifyTaskCompleted(completedTitle)
                    }
                }
            }
            "init" -> {
                ev.conversationId?.takeIf { it.isNotBlank() }?.let {
                    recentlyCompletedConvAtMs.remove(it)
                }
                _uiState.update { cur ->
                    val shouldRetarget = shouldRetargetOpenConversation(
                        activeRunId = cur.activeRunId,
                        currentConvId = cur.currentConversationId,
                        messages = cur.messages,
                        eventRunId = ev.runId,
                        eventConvId = ev.conversationId,
                    )
                    cur.copy(
                        currentConversationId = if (shouldRetarget) ev.conversationId else cur.currentConversationId,
                        activeRunPhase = if (cur.activeRunId == ev.runId) "thinking" else cur.activeRunPhase,
                    )
                }
                refreshActiveRuns()
            }
            "thought_delta" -> {
                val delta = ev.thought ?: return
                if (ev.runId.isBlank()) return
                pendingThoughtDeltas.getOrPut(ev.runId) { StringBuilder() }.append(delta)
                scheduleDeltaFlush()
            }
            "text_delta" -> {
                val delta = ev.text ?: return
                if (ev.runId.isBlank()) return
                pendingTextDeltas.getOrPut(ev.runId) { StringBuilder() }.append(delta)
                scheduleDeltaFlush()
            }
            "tool_step" -> {
                flushBufferedDeltasNow()
                val toolId = "tool-${ev.runId}-${ev.stepIndex ?: 0}"
                val toolMsg = ChatMessageItem(
                    id = toolId,
                    stepIndex = ev.stepIndex ?: 0,
                    role = "tool",
                    type = ev.stepType ?: "TOOL_CALL",
                    content = ev.toolName ?: ev.stepType ?: "tool",
                    toolName = ev.toolName ?: ev.stepType,
                    toolArgs = ev.toolArgs,
                    status = ev.state ?: "ACTIVE",
                )
                _uiState.update { cur ->
                    if (!shouldApplyToolStepToVisibleChat(
                            activeRunId = cur.activeRunId,
                            currentConvId = cur.currentConversationId,
                            messages = cur.messages,
                            eventRunId = ev.runId,
                            eventConvId = ev.conversationId,
                        )
                    ) {
                        return@update cur
                    }
                    val existingIdx = cur.messages.indexOfFirst { it.id == toolId }
                    val updated = if (existingIdx >= 0) {
                        cur.messages.toMutableList().apply { this[existingIdx] = toolMsg }
                    } else {
                        val streamIdx = cur.messages.indexOfFirst { it.id == "stream-${ev.runId}" }
                        cur.messages.toMutableList().apply {
                            if (streamIdx >= 0) add(streamIdx, toolMsg) else add(toolMsg)
                        }
                    }
                    cur.copy(
                        activeRunPhase = if (cur.activeRunId == ev.runId) "tool" else cur.activeRunPhase,
                        activeRunLastTool = if (cur.activeRunId == ev.runId) toolMsg.toolName else cur.activeRunLastTool,
                        messages = updated,
                    )
                }
            }
            "step_done" -> {
                flushBufferedDeltasNow()
                val convId = ev.conversationId ?: _uiState.value.currentConversationId
                if (!convId.isNullOrBlank()) {
                    refreshContextUsage(convId, userInitiated = false)
                }
            }
            "result" -> {
                flushBufferedDeltasNow()
                lastSeqByRun.remove(ev.runId)
                val before = _uiState.value
                val ownsOpenChat = shouldRetargetOpenConversation(
                    activeRunId = before.activeRunId,
                    currentConvId = before.currentConversationId,
                    messages = before.messages,
                    eventRunId = ev.runId,
                    eventConvId = ev.conversationId,
                )
                val isLocal = before.activeRunId == ev.runId
                val convId = ev.conversationId ?: if (isLocal) before.currentConversationId else null
                val matchedRunTitle = before.activeRuns.firstOrNull { it.runId == ev.runId }?.title?.takeIf { it.isNotBlank() }
                val completedTitle = when {
                    isLocal -> before.currentConversationTitle.ifBlank { "当前对话" }
                    matchedRunTitle != null -> matchedRunTitle
                    !convId.isNullOrBlank() -> before.conversations.firstOrNull { it.id == convId }?.displayTitle?.ifBlank { "电脑端任务" } ?: "电脑端任务"
                    else -> "电脑端任务"
                }
                val alreadyHandled = handledTerminalRunIds.containsKey(ev.runId)

                finalizeRunState(
                    runId = ev.runId,
                    conversationId = convId,
                    streamStatus = "DONE",
                    fallbackContent = ev.text.orEmpty(),
                    tokens = ev.usage?.let { TokenUsage(it.inputTokens, it.outputTokens, it.cacheReadTokens) },
                    remoteActiveRuns = ev.activeRuns,
                    updateCurrentConvId = ownsOpenChat,
                )
                if (!alreadyHandled) {
                    notifyTaskCompleted(completedTitle)
                }
                if (ev.activeRuns == null) {
                    refreshActiveRuns()
                }
                refreshQuota(userInitiated = false, forceRefresh = true)
                if (!convId.isNullOrBlank()) {
                    viewModelScope.launch {
                        if (shouldApplyConversationArtifacts(_uiState.value.currentConversationId, convId)) {
                            client.fetchArtifacts(convId).onSuccess { res ->
                                _uiState.update { cur ->
                                    if (shouldApplyConversationArtifacts(cur.currentConversationId, convId)) {
                                        cur.copy(artifacts = res.artifacts)
                                    } else cur
                                }
                            }
                            refreshContextUsage(convId, userInitiated = false)
                        }
                        // Allow PC conversation_summaries.db a brief window to flush IDLE before reading
                        delay(650L)
                        refreshConversations()
                    }
                }
            }
            "error" -> {
                flushBufferedDeltasNow()
                lastSeqByRun.remove(ev.runId)
                val convId = ev.conversationId ?: _uiState.value.currentConversationId
                finalizeRunState(
                    runId = ev.runId,
                    conversationId = convId,
                    streamStatus = "ERROR",
                    fallbackContent = "执行出错：${ev.error ?: "Unknown error"}",
                    remoteActiveRuns = ev.activeRuns,
                )
                if (ev.activeRuns == null) {
                    refreshActiveRuns()
                }
                if (!convId.isNullOrBlank()) {
                    viewModelScope.launch {
                        delay(650L)
                        refreshConversations()
                    }
                }
                showIslandNotice(
                    title = "任务执行失败",
                    subtitle = ev.error ?: "发生未知错误",
                    chipText = "出错",
                    tone = IslandNoticeTone.ERROR,
                    durationMs = 3400L,
                    pushToSystemIsland = true,
                )
            }
            "aborted" -> {
                flushBufferedDeltasNow()
                lastSeqByRun.remove(ev.runId)
                val convId = ev.conversationId ?: if (_uiState.value.activeRunId == ev.runId) _uiState.value.currentConversationId else null
                completeRunAsAborted(
                    runId = ev.runId,
                    conversationId = convId,
                    remoteActiveRuns = ev.activeRuns,
                )
                if (ev.activeRuns == null) {
                    refreshActiveRuns()
                }
                if (!convId.isNullOrBlank()) {
                    viewModelScope.launch {
                        delay(650L)
                        refreshConversations()
                    }
                }
            }
        }
    }

    fun openArtifact(artifact: ArtifactItem) {
        val convId = _uiState.value.currentConversationId ?: return
        val expectedNavGen = conversationNavigationGeneration
        viewModelScope.launch {
            client.fetchArtifactContent(convId, artifact.relativePath).fold(
                onSuccess = { res ->
                    _uiState.update { cur ->
                        if (shouldApplyConversationArtifacts(cur.currentConversationId, convId) &&
                            conversationNavigationGeneration == expectedNavGen
                        ) {
                            cur.copy(viewingArtifact = res)
                        } else cur
                    }
                },
                onFailure = {
                    showIslandNotice(
                        title = "无法读取 Artifact",
                        subtitle = it.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun closeArtifact() {
        _uiState.update { it.copy(viewingArtifact = null) }
    }

    // ---------- Sessions ----------

    fun updateSessionSearch(query: String) {
        _uiState.update { it.copy(sessionSearchQuery = query) }
        refreshConversations(query = query, debounceMs = if (query.isBlank()) 0L else 220L)
    }

    fun refreshConversations(
        query: String = _uiState.value.sessionSearchQuery,
        debounceMs: Long = 0L,
    ) {
        conversationSearchJob?.cancel()
        val expectedHostId = _uiState.value.prefs.activeHost?.id
        conversationSearchJob = viewModelScope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            _uiState.update { it.copy(isLoadingConversations = true) }
            client.fetchConversations(query = query).fold(
                onSuccess = { res ->
                    val cur = _uiState.value
                    if (cur.prefs.activeHost?.id != expectedHostId || cur.sessionSearchQuery != query) {
                        return@launch
                    }
                    val sanitized = sanitizeConversations(res.conversations, cur.activeRuns)
                    _uiState.update { it.copy(conversations = sanitized, isLoadingConversations = false) }
                    scheduleIdleRecheckIfNeeded(sanitized, cur.activeRuns)
                },
                onFailure = { err ->
                    val cur = _uiState.value
                    if (cur.prefs.activeHost?.id == expectedHostId && cur.sessionSearchQuery == query) {
                        _uiState.update { it.copy(isLoadingConversations = false) }
                        if (query.isNotBlank()) {
                            showIslandNotice(
                                title = "搜索会话失败",
                                subtitle = err.message ?: "请检查网络后重试",
                                chipText = "重试",
                                tone = IslandNoticeTone.WARNING,
                            )
                        }
                    }
                },
            )
        }
    }

    // ---------- Workspace & Git & Terminal ----------

    fun selectWorkspace(workspace: String) {
        fileSearchJob?.cancel()
        workspaceFilesJob?.cancel()
        mentionFilesJob?.cancel()
        mentionSearchJob?.cancel()
        filePreviewJob?.cancel()
        filePreviewJob = null
        _uiState.update { cur ->
            val switchingOnNewChat = cur.currentConversationId == null &&
                !cur.selectedWorkspace.equals(workspace, ignoreCase = true)
            val nextDraft = if (switchingOnNewChat) {
                saveDraftFor(null, cur.selectedWorkspace, cur.composerText)
                restoreDraftFor(null, workspace)
            } else {
                cur.composerText
            }
            cur.copy(
                selectedWorkspace = workspace,
                composerText = nextDraft,
                pendingAttachments = if (switchingOnNewChat) emptyList() else cur.pendingAttachments,
                currentFilePath = "",
                fileSearchQuery = "",
                fileEntries = emptyList(),
                mentionFilePath = "",
                mentionFileSearchQuery = "",
                mentionFileEntries = emptyList(),
                filePreview = null,
            )
        }
        refreshWorkspaceFiles("", queryOverride = "")
        refreshGitOverview()
        showIslandNotice(
            title = "已切换工作区",
            subtitle = shortWorkspaceName(workspace),
            chipText = "工作区",
            tone = IslandNoticeTone.INFO,
            durationMs = 2200L,
        )
    }

    fun openCreateWorkspacePicker(initialPath: String = "") {
        _uiState.update {
            it.copy(
                showDirectoryPicker = true,
                hostDirError = null,
                pendingTrustWorkspacePath = null,
                pendingTrustAlreadyTrusted = false,
            )
        }
        browseHostDirectories(initialPath)
    }

    fun closeCreateWorkspacePicker() {
        _uiState.update {
            it.copy(
                showDirectoryPicker = false,
                hostDirError = null,
                pendingTrustWorkspacePath = null,
                pendingTrustAlreadyTrusted = false,
                isTrustingWorkspace = false,
            )
        }
    }

    fun browseHostDirectories(path: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingHostDirs = true, hostDirError = null) }
            client.browseHostDirectories(path).fold(
                onSuccess = { res ->
                    _uiState.update {
                        it.copy(
                            hostDirBrowse = res,
                            isLoadingHostDirs = false,
                            hostDirError = null,
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isLoadingHostDirs = false,
                            hostDirError = err.message ?: "无法读取电脑目录",
                        )
                    }
                },
            )
        }
    }

    fun createHostDirectory(folderName: String) {
        val parentPath = _uiState.value.hostDirBrowse?.currentPath.orEmpty()
        val cleanName = folderName.trim()
        if (parentPath.isBlank() || cleanName.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isCreatingHostDir = true, hostDirError = null) }
            client.createHostDirectory(parentPath, cleanName).fold(
                onSuccess = { res ->
                    _uiState.update { it.copy(isCreatingHostDir = false) }
                    showIslandNotice(
                        title = "已创建文件夹",
                        subtitle = res.name,
                        chipText = "已创建",
                        tone = IslandNoticeTone.SUCCESS,
                    )
                    browseHostDirectories(res.path)
                },
                onFailure = { err ->
                    val msg = err.message ?: "创建文件夹失败"
                    _uiState.update { it.copy(isCreatingHostDir = false, hostDirError = msg) }
                    showIslandNotice(
                        title = "创建文件夹失败",
                        subtitle = msg,
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun requestTrustWorkspace(path: String, alreadyTrusted: Boolean = false) {
        val clean = path.trim()
        if (clean.isBlank()) return
        val existingTrusted = alreadyTrusted || _uiState.value.status?.workspaces.orEmpty().any {
            it.trimEnd('\\', '/').equals(clean.trimEnd('\\', '/'), ignoreCase = true)
        }
        _uiState.update {
            it.copy(
                pendingTrustWorkspacePath = clean,
                pendingTrustAlreadyTrusted = existingTrusted,
            )
        }
    }

    fun dismissTrustWorkspaceDialog() {
        _uiState.update {
            it.copy(
                pendingTrustWorkspacePath = null,
                pendingTrustAlreadyTrusted = false,
                isTrustingWorkspace = false,
            )
        }
    }

    fun confirmTrustWorkspace() {
        val targetPath = _uiState.value.pendingTrustWorkspacePath ?: return
        if (_uiState.value.isTrustingWorkspace) return
        viewModelScope.launch {
            _uiState.update { it.copy(isTrustingWorkspace = true) }
            client.trustWorkspace(targetPath).fold(
                onSuccess = { res ->
                    fileSearchJob?.cancel()
                    workspaceFilesJob?.cancel()
                    filePreviewJob?.cancel()
                    filePreviewJob = null
                    _uiState.update { cur ->
                        val updatedStatus = cur.status?.copy(
                            workspaces = res.workspaces,
                            settings = cur.status.settings.copy(trustedWorkspaces = res.workspaces),
                        )
                        val switchingOnNewChat = cur.currentConversationId == null &&
                            !cur.selectedWorkspace.equals(res.workspace, ignoreCase = true)
                        val nextDraft = if (switchingOnNewChat) {
                            saveDraftFor(null, cur.selectedWorkspace, cur.composerText)
                            restoreDraftFor(null, res.workspace)
                        } else {
                            cur.composerText
                        }
                        cur.copy(
                            status = updatedStatus,
                            selectedWorkspace = res.workspace,
                            composerText = nextDraft,
                            pendingAttachments = if (switchingOnNewChat) emptyList() else cur.pendingAttachments,
                            currentFilePath = "",
                            fileSearchQuery = "",
                            fileEntries = emptyList(),
                            mentionFilePath = "",
                            mentionFileSearchQuery = "",
                            mentionFileEntries = emptyList(),
                            filePreview = null,
                            showDirectoryPicker = false,
                            pendingTrustWorkspacePath = null,
                            pendingTrustAlreadyTrusted = false,
                            isTrustingWorkspace = false,
                            hostDirError = null,
                        )
                    }
                    refreshWorkspaceFiles("", queryOverride = "")
                    refreshGitOverview()
                    val name = shortWorkspaceName(res.workspace)
                    showIslandNotice(
                        title = if (res.alreadyTrusted) "已切换受信任工作区" else "已信任并新建工作区",
                        subtitle = name,
                        chipText = "工作区",
                        tone = IslandNoticeTone.SUCCESS,
                        pushToSystemIsland = true,
                    )
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isTrustingWorkspace = false) }
                    showIslandNotice(
                        title = "信任工作区失败",
                        subtitle = err.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    private fun downloadKey(workspace: String, relativePath: String): String = "$workspace|$relativePath"

    fun refreshWorkspaceFiles(
        relPath: String = _uiState.value.currentFilePath,
        queryOverride: String? = null,
        showAllOverride: Boolean? = null,
    ) {
        val ws = _uiState.value.selectedWorkspace
        if (ws.isBlank()) return
        val effectiveQuery = queryOverride ?: _uiState.value.fileSearchQuery
        val effectiveShowAll = showAllOverride ?: _uiState.value.showIgnoredFiles
        workspaceFilesJob?.cancel()
        workspaceFilesJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingFiles = true,
                    currentFilePath = relPath,
                    fileSearchQuery = effectiveQuery,
                    showIgnoredFiles = effectiveShowAll,
                )
            }
            client.fetchWorkspaceFiles(ws, relPath, effectiveQuery, effectiveShowAll).fold(
                onSuccess = { res ->
                    _uiState.update { it.copy(fileEntries = res.entries, isLoadingFiles = false) }
                },
                onFailure = {
                    _uiState.update { it.copy(isLoadingFiles = false) }
                },
            )
        }
    }

    fun updateFileSearchQuery(query: String) {
        _uiState.update { it.copy(fileSearchQuery = query) }
        fileSearchJob?.cancel()
        fileSearchJob = viewModelScope.launch {
            delay(240L)
            refreshWorkspaceFiles(
                relPath = _uiState.value.currentFilePath,
                queryOverride = query,
            )
        }
    }

    fun toggleShowIgnoredFiles() {
        val next = !_uiState.value.showIgnoredFiles
        refreshWorkspaceFiles(
            relPath = _uiState.value.currentFilePath,
            showAllOverride = next,
        )
    }

    fun openMentionFileSheet() {
        val st = _uiState.value
        browseMentionFiles(
            relPath = st.mentionFilePath,
            queryOverride = st.mentionFileSearchQuery,
        )
    }

    fun browseMentionFiles(
        relPath: String = "",
        queryOverride: String? = null,
    ) {
        val ws = _uiState.value.selectedWorkspace
        if (ws.isBlank()) return
        val effectiveQuery = queryOverride ?: ""
        mentionSearchJob?.cancel()
        mentionFilesJob?.cancel()
        mentionFilesJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingMentionFiles = true,
                    mentionFilePath = relPath,
                    mentionFileSearchQuery = effectiveQuery,
                )
            }
            client.fetchWorkspaceFiles(ws, relPath, effectiveQuery, showAll = false).fold(
                onSuccess = { res ->
                    _uiState.update {
                        it.copy(
                            mentionFileEntries = res.entries,
                            isLoadingMentionFiles = false,
                        )
                    }
                },
                onFailure = {
                    _uiState.update { it.copy(isLoadingMentionFiles = false) }
                },
            )
        }
    }

    fun updateMentionFileSearch(query: String) {
        _uiState.update { it.copy(mentionFileSearchQuery = query) }
        mentionSearchJob?.cancel()
        mentionSearchJob = viewModelScope.launch {
            delay(220L)
            browseMentionFiles(
                relPath = _uiState.value.mentionFilePath,
                queryOverride = query,
            )
        }
    }

    private fun findMatchingConversationArtifact(rawPath: String): ArtifactItem? {
        val norm = rawPath.trim().replace('\\', '/').trimStart('/').removePrefix("./")
        if (norm.isBlank()) return null
        val fileName = norm.substringAfterLast('/')
        val artifacts = _uiState.value.artifacts
        if (artifacts.isEmpty()) return null
        return artifacts.firstOrNull { art ->
            val artRel = art.relativePath.replace('\\', '/').trimStart('/')
            artRel.equals(norm, ignoreCase = true) ||
                norm.endsWith("/$artRel", ignoreCase = true) ||
                artRel.endsWith("/$norm", ignoreCase = true)
        } ?: artifacts.firstOrNull { art ->
            art.name.equals(fileName, ignoreCase = true)
        }
    }

    fun openFilePathReference(reference: FilePathReference) {
        val state = _uiState.value
        val resolved = resolveWorkspaceFileTarget(
            reference = reference,
            selectedWorkspace = state.selectedWorkspace,
            trustedWorkspaces = state.status?.workspaces ?: emptyList(),
        ) ?: return

        if (resolved.isOutsideTrustedWorkspaces) {
            findMatchingConversationArtifact(resolved.originalPath)?.let { art ->
                openArtifact(art)
                return
            }
            filePreviewJob?.cancel()
            _uiState.update {
                it.copy(
                    filePreview = WorkspaceFilePreview(
                        workspace = resolved.workspace,
                        entry = FileEntry(
                            name = resolved.fileName,
                            relativePath = resolved.originalPath,
                            isDirectory = false,
                        ),
                        isLoading = false,
                        error = "该文件路径位于受信任工作区之外，暂不支持直接预览：\n${resolved.originalPath}",
                        targetStartLine = resolved.startLine,
                        targetEndLine = resolved.endLine,
                    ),
                )
            }
            return
        }

        if (resolved.workspace.isBlank()) {
            findMatchingConversationArtifact(resolved.relativePath)?.let { art ->
                openArtifact(art)
                return
            }
            showIslandNotice(
                title = "尚未选择工作区",
                subtitle = "请先选择工作区后再预览文件",
                chipText = "提示",
                tone = IslandNoticeTone.WARNING,
            )
            return
        }

        openWorkspaceFile(
            entry = FileEntry(
                name = resolved.fileName,
                relativePath = resolved.relativePath,
                isDirectory = false,
            ),
            workspaceOverride = resolved.workspace,
            targetStartLine = resolved.startLine,
            targetEndLine = resolved.endLine,
            allowSearchFallback = true,
        )
    }

    fun openWorkspaceFileByPath(relativePath: String) {
        val clean = relativePath.trim().replace('\\', '/')
        if (clean.isBlank()) return
        val name = clean.substringAfterLast('/')
        openWorkspaceFile(
            FileEntry(
                name = name,
                relativePath = clean,
                isDirectory = false,
            ),
        )
    }

    fun openWorkspaceFile(
        entry: FileEntry,
        forceLoadLarge: Boolean = false,
        workspaceOverride: String? = null,
        targetStartLine: Int? = null,
        targetEndLine: Int? = null,
        allowSearchFallback: Boolean = false,
    ) {
        if (entry.isDirectory) {
            fileSearchJob?.cancel()
            _uiState.update { it.copy(fileSearchQuery = "") }
            refreshWorkspaceFiles(entry.relativePath, queryOverride = "")
            return
        }
        val ws = workspaceOverride?.takeIf { it.isNotBlank() } ?: _uiState.value.selectedWorkspace
        if (ws.isBlank()) return

        filePreviewJob?.cancel()
        _uiState.update {
            it.copy(
                filePreview = WorkspaceFilePreview(
                    workspace = ws,
                    entry = entry,
                    isLoading = true,
                    totalBytes = entry.size,
                    targetStartLine = targetStartLine,
                    targetEndLine = targetEndLine,
                ),
            )
        }

        filePreviewJob = viewModelScope.launch {
            var activeEntry = entry
            var infoRes = client.fetchWorkspaceFileInfo(ws, activeEntry.relativePath)

            // When opened from a chat message link (e.g. `ChatScreen.kt` or `src/workspace.ts`),
            // fall back to workspace search if direct path lookup didn't hit.
            if (infoRes.isFailure && allowSearchFallback) {
                val searchQuery = activeEntry.name.ifBlank { activeEntry.relativePath.substringAfterLast('/') }
                val matched = client.fetchWorkspaceFiles(ws, relPath = "", query = searchQuery, showAll = false)
                    .getOrNull()
                    ?.let { res -> pickBestWorkspaceSearchMatch(res.entries, activeEntry.relativePath) }
                if (matched != null && matched.relativePath != activeEntry.relativePath) {
                    activeEntry = matched
                    _uiState.update { cur ->
                        cur.copy(
                            filePreview = cur.filePreview?.copy(
                                entry = matched,
                                totalBytes = matched.size,
                            ),
                        )
                    }
                    infoRes = client.fetchWorkspaceFileInfo(ws, activeEntry.relativePath)
                }
            }

            if (infoRes.isFailure && allowSearchFallback) {
                findMatchingConversationArtifact(activeEntry.relativePath)?.let { art ->
                    _uiState.update { it.copy(filePreview = null) }
                    openArtifact(art)
                    return@launch
                }
            }

            val info = infoRes.getOrElse {
                // Fallback for older PC bridge that only implements /api/workspace/file
                val fallback = client.fetchWorkspaceFileContent(ws, activeEntry.relativePath)
                fallback.fold(
                    onSuccess = { res ->
                        _uiState.update { cur ->
                            cur.copy(
                                filePreview = cur.filePreview?.copy(
                                    textContent = res.content,
                                    truncated = res.truncated,
                                    isLoading = false,
                                    totalBytes = res.size,
                                    error = null,
                                ),
                            )
                        }
                    },
                    onFailure = { err ->
                        _uiState.update { cur ->
                            cur.copy(
                                filePreview = cur.filePreview?.copy(
                                    isLoading = false,
                                    error = err.message ?: "无法读取文件信息",
                                ),
                            )
                        }
                    },
                )
                return@launch
            }

            val category = inferFileCategory(info.name, info.category, info.mimeType)
            _uiState.update { cur ->
                cur.copy(
                    filePreview = cur.filePreview?.copy(
                        info = info,
                        totalBytes = info.size,
                    ),
                )
            }

            val isTextLike = !info.isBinary && category in setOf("code", "text", "markdown", "json", "csv", "html", "svg")
            if (isTextLike) {
                client.fetchWorkspaceFileContent(ws, activeEntry.relativePath).fold(
                    onSuccess = { res ->
                        _uiState.update { cur ->
                            cur.copy(
                                filePreview = cur.filePreview?.copy(
                                    info = info,
                                    textContent = res.content,
                                    truncated = res.truncated,
                                    isLoading = false,
                                    error = null,
                                ),
                            )
                        }
                    },
                    onFailure = { err ->
                        _uiState.update { cur ->
                            cur.copy(
                                filePreview = cur.filePreview?.copy(
                                    isLoading = false,
                                    error = err.message ?: "无法读取文本内容",
                                ),
                            )
                        }
                    },
                )
                return@launch
            }

            val isRichBinary = category in setOf("image", "pdf", "audio", "video", "office", "archive", "database")
            val autoPreviewLimitBytes = 25L * 1024L * 1024L

            if (isRichBinary) {
                val cacheFile = LocalFileStorage.getPreviewCacheFile(
                    context = getApplication(),
                    workspace = ws,
                    relativePath = activeEntry.relativePath,
                    modifiedAt = info.modifiedAt,
                    size = info.size,
                )
                if (cacheFile.exists() && (info.size == 0L || cacheFile.length() == info.size)) {
                    _uiState.update { cur ->
                        cur.copy(
                            filePreview = cur.filePreview?.copy(
                                info = info,
                                localFilePath = cacheFile.absolutePath,
                                isLoading = false,
                                downloadProgress = 1f,
                                downloadedBytes = info.size,
                                needsManualLoad = false,
                                error = null,
                            ),
                        )
                    }
                    return@launch
                }

                if (info.size > autoPreviewLimitBytes && !forceLoadLarge) {
                    _uiState.update { cur ->
                        cur.copy(
                            filePreview = cur.filePreview?.copy(
                                info = info,
                                isLoading = false,
                                needsManualLoad = true,
                                error = null,
                            ),
                        )
                    }
                    return@launch
                }

                val tempFile = File(cacheFile.parentFile, "${cacheFile.name}.part")
                val dlRes = try {
                    withContext(Dispatchers.IO) {
                        FileOutputStream(tempFile).use { fos ->
                            client.downloadWorkspaceFileToStream(
                                workspace = ws,
                                relPath = activeEntry.relativePath,
                                outputStream = fos,
                                asDownload = false,
                                onProgress = { downloaded, total ->
                                    val denom = if (total > 0L) total else info.size
                                    val prog = if (denom > 0L) (downloaded.toFloat() / denom.toFloat()).coerceIn(0f, 1f) else 0f
                                    _uiState.update { cur ->
                                        cur.copy(
                                            filePreview = cur.filePreview?.copy(
                                                downloadProgress = prog,
                                                downloadedBytes = downloaded,
                                                totalBytes = if (denom > 0L) denom else cur.filePreview.totalBytes,
                                            ),
                                        )
                                    }
                                },
                            )
                        }
                    }
                } catch (ce: CancellationException) {
                    runCatching { tempFile.delete() }
                    throw ce
                }

                dlRes.fold(
                    onSuccess = {
                        withContext(Dispatchers.IO) {
                            if (cacheFile.exists()) cacheFile.delete()
                            if (!tempFile.renameTo(cacheFile)) {
                                tempFile.copyTo(cacheFile, overwrite = true)
                                tempFile.delete()
                            }
                        }
                        _uiState.update { cur ->
                            cur.copy(
                                filePreview = cur.filePreview?.copy(
                                    info = info,
                                    localFilePath = cacheFile.absolutePath,
                                    isLoading = false,
                                    downloadProgress = 1f,
                                    needsManualLoad = false,
                                    error = null,
                                ),
                            )
                        }
                    },
                    onFailure = { err ->
                        runCatching { tempFile.delete() }
                        _uiState.update { cur ->
                            cur.copy(
                                filePreview = cur.filePreview?.copy(
                                    isLoading = false,
                                    error = err.message ?: "拉取预览文件失败",
                                ),
                            )
                        }
                    },
                )
            } else {
                // Generic binary file: fetch only first 16 KB for fast Hex & Magic Header preview
                val sampleOut = ByteArrayOutputStream()
                val range = if (info.size > 0L) "bytes=0-${minOf(info.size - 1L, 16_383L)}" else null
                val sampleRes = if (info.size > 0L) {
                    client.downloadWorkspaceFileToStream(
                        workspace = ws,
                        relPath = activeEntry.relativePath,
                        outputStream = sampleOut,
                        asDownload = false,
                        rangeHeader = range,
                    )
                } else {
                    Result.success(BridgeClient.StreamDownloadResult(0L, 0L, info.mimeType))
                }
                sampleRes.fold(
                    onSuccess = {
                        _uiState.update { cur ->
                            cur.copy(
                                filePreview = cur.filePreview?.copy(
                                    info = info,
                                    hexPreviewBytes = sampleOut.toByteArray(),
                                    isLoading = false,
                                    error = null,
                                ),
                            )
                        }
                    },
                    onFailure = { err ->
                        _uiState.update { cur ->
                            cur.copy(
                                filePreview = cur.filePreview?.copy(
                                    isLoading = false,
                                    error = err.message ?: "无法读取二进制预览",
                                ),
                            )
                        }
                    },
                )
            }
        }
    }

    fun loadFullTextPreview() {
        val current = _uiState.value.filePreview ?: return
        filePreviewJob?.cancel()
        _uiState.update { it.copy(filePreview = current.copy(isLoading = true, error = null)) }
        filePreviewJob = viewModelScope.launch {
            client.fetchWorkspaceFileContent(
                workspace = current.workspace,
                relPath = current.entry.relativePath,
                maxBytes = 2 * 1024 * 1024,
            ).fold(
                onSuccess = { res ->
                    _uiState.update { cur ->
                        cur.copy(
                            filePreview = cur.filePreview?.copy(
                                textContent = res.content,
                                truncated = res.truncated,
                                isLoading = false,
                                error = null,
                            ),
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update { cur ->
                        cur.copy(
                            filePreview = cur.filePreview?.copy(
                                isLoading = false,
                                error = err.message ?: "加载完整文本失败",
                            ),
                        )
                    }
                },
            )
        }
    }

    fun forceLoadLargePreview() {
        val current = _uiState.value.filePreview ?: return
        openWorkspaceFile(
            entry = current.entry,
            forceLoadLarge = true,
            workspaceOverride = current.workspace,
            targetStartLine = current.targetStartLine,
            targetEndLine = current.targetEndLine,
        )
    }

    fun retryWorkspaceFilePreview() {
        val current = _uiState.value.filePreview ?: return
        openWorkspaceFile(
            entry = current.entry,
            forceLoadLarge = true,
            workspaceOverride = current.workspace,
            targetStartLine = current.targetStartLine,
            targetEndLine = current.targetEndLine,
            allowSearchFallback = true,
        )
    }

    fun closeWorkspaceFile() {
        filePreviewJob?.cancel()
        filePreviewJob = null
        _uiState.update { it.copy(filePreview = null) }
    }

    fun downloadWorkspaceFile(entry: FileEntry, workspaceOverride: String? = null) {
        if (entry.isDirectory) return
        val ws = workspaceOverride?.takeIf { it.isNotBlank() } ?: _uiState.value.selectedWorkspace
        if (ws.isBlank()) return
        val key = downloadKey(ws, entry.relativePath)
        if (fileDownloadJobs[key]?.isActive == true) {
            showIslandNotice(
                title = "正在下载中",
                subtitle = entry.name,
                chipText = "下载中",
                tone = IslandNoticeTone.INFO,
            )
            return
        }

        val downloadToken = UUID.randomUUID().toString()
        val initialItem = FileDownloadItem(
            id = key,
            workspace = ws,
            relativePath = entry.relativePath,
            fileName = entry.name,
            mimeType = entry.mimeType.ifBlank { "application/octet-stream" },
            totalBytes = entry.size,
            downloadedBytes = 0L,
            status = FileDownloadStatus.DOWNLOADING,
        )
        _uiState.update { cur ->
            val (nextDownloads, banner) = downloadStateCoordinator.beginDownload(
                currentDownloads = cur.fileDownloads,
                item = initialItem,
                token = downloadToken,
            )
            cur.copy(
                fileDownloads = nextDownloads,
                latestDownloadBanner = banner,
            )
        }

        val job = viewModelScope.launch {
            try {
                val result = LocalFileStorage.saveStreamToDeviceDownloads(
                    context = getApplication(),
                    fileName = entry.name,
                    mimeType = entry.mimeType,
                ) { outputStream ->
                    client.downloadWorkspaceFileToStream(
                        workspace = ws,
                        relPath = entry.relativePath,
                        outputStream = outputStream,
                        asDownload = true,
                        onProgress = { downloaded, total ->
                            if (isActive && downloadStateCoordinator.isActiveToken(key, downloadToken)) {
                                val resolvedTotal = if (total > 0L) total else entry.size
                                _uiState.update { cur ->
                                    val transitioned = downloadStateCoordinator.applyProgress(
                                        currentDownloads = cur.fileDownloads,
                                        currentBanner = cur.latestDownloadBanner,
                                        downloadId = key,
                                        token = downloadToken,
                                        fallbackItem = initialItem,
                                        downloadedBytes = downloaded,
                                        totalBytes = resolvedTotal,
                                    ) ?: return@update cur
                                    cur.copy(
                                        fileDownloads = transitioned.first,
                                        latestDownloadBanner = transitioned.second,
                                    )
                                }
                            }
                        },
                    )
                }

                if (!isActive || !downloadStateCoordinator.isActiveToken(key, downloadToken)) return@launch

                result.fold(
                    onSuccess = { saved ->
                        if (downloadStateCoordinator.isActiveToken(key, downloadToken)) {
                            val completed = initialItem.copy(
                                mimeType = saved.mimeType,
                                totalBytes = saved.bytesWritten,
                                downloadedBytes = saved.bytesWritten,
                                status = FileDownloadStatus.COMPLETED,
                                savedUriString = saved.uri.toString(),
                                savedDisplayPath = saved.displayPath,
                                error = null,
                            )
                            _uiState.update { cur ->
                                val transitioned = downloadStateCoordinator.applyCompleted(
                                    currentDownloads = cur.fileDownloads,
                                    downloadId = key,
                                    token = downloadToken,
                                    completedItem = completed,
                                ) ?: return@update cur
                                cur.copy(
                                    fileDownloads = transitioned.first,
                                    latestDownloadBanner = transitioned.second,
                                )
                            }
                            showIslandNotice(
                                title = "已下载到手机本地",
                                subtitle = "${entry.name} (${formatReadableFileSize(saved.bytesWritten)})",
                                chipText = "已下载",
                                tone = IslandNoticeTone.SUCCESS,
                                durationMs = 3400L,
                            )
                        }
                    },
                    onFailure = { err ->
                        if (err is CancellationException) throw err
                        if (isActive && downloadStateCoordinator.isActiveToken(key, downloadToken)) {
                            val failed = initialItem.copy(
                                status = FileDownloadStatus.FAILED,
                                error = err.message ?: "下载失败",
                            )
                            _uiState.update { cur ->
                                val transitioned = downloadStateCoordinator.applyFailed(
                                    currentDownloads = cur.fileDownloads,
                                    downloadId = key,
                                    token = downloadToken,
                                    failedItem = failed,
                                ) ?: return@update cur
                                cur.copy(
                                    fileDownloads = transitioned.first,
                                    latestDownloadBanner = transitioned.second,
                                )
                            }
                            showIslandNotice(
                                title = "文件下载失败",
                                subtitle = err.message ?: entry.name,
                                chipText = "失败",
                                tone = IslandNoticeTone.ERROR,
                            )
                        }
                    },
                )
            } finally {
                if (downloadStateCoordinator.finishDownloadToken(key, downloadToken)) {
                    coroutineContext[Job]?.let { fileDownloadJobs.remove(key, it) }
                }
            }
        }
        fileDownloadJobs[key] = job
    }

    fun cancelFileDownload(downloadId: String) {
        fileDownloadJobs.remove(downloadId)?.cancel()
        _uiState.update { cur ->
            val transitioned = downloadStateCoordinator.cancelDownload(
                currentDownloads = cur.fileDownloads,
                currentBanner = cur.latestDownloadBanner,
                downloadId = downloadId,
            )
            cur.copy(
                fileDownloads = transitioned.first,
                latestDownloadBanner = transitioned.second,
            )
        }
    }

    fun dismissDownloadBanner() {
        _uiState.update { it.copy(latestDownloadBanner = null) }
    }

    fun openLocalFileUri(uri: Uri, mimeType: String, fileName: String) {
        val ok = LocalFileStorage.openUriWithSystemApp(getApplication(), uri, mimeType, fileName)
        if (!ok) {
            showIslandNotice(
                title = "未找到可打开的应用",
                subtitle = "文件已保存，可在系统文件管理器中查看 $fileName",
                chipText = "提示",
                tone = IslandNoticeTone.WARNING,
            )
        }
    }

    fun shareLocalFileUri(uri: Uri, mimeType: String, fileName: String) {
        val ok = LocalFileStorage.shareUri(getApplication(), uri, mimeType, fileName)
        if (!ok) {
            showIslandNotice(
                title = "无法调起分享",
                subtitle = fileName,
                chipText = "提示",
                tone = IslandNoticeTone.WARNING,
            )
        }
    }

    fun refreshGitOverview() {
        val ws = _uiState.value.selectedWorkspace
        if (ws.isBlank()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingGit = true) }
            client.fetchGitOverview(ws).fold(
                onSuccess = { git -> _uiState.update { it.copy(gitOverview = git, isLoadingGit = false) } },
                onFailure = { _uiState.update { it.copy(isLoadingGit = false) } },
            )
        }
    }

    fun runTerminalCommand(command: String) {
        val ws = _uiState.value.selectedWorkspace
        val clean = command.trim()
        if (ws.isBlank() || clean.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { cur ->
                val updatedHistory = (listOf(clean) + cur.terminalHistory.filterNot { it == clean }).take(15)
                cur.copy(
                    isRunningTerminal = true,
                    lastTerminalCommand = clean,
                    terminalHistory = updatedHistory,
                )
            }
            client.runQuickCommand(ws, clean).fold(
                onSuccess = { out ->
                    _uiState.update { it.copy(terminalOutput = out, isRunningTerminal = false) }
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isRunningTerminal = false) }
                    showIslandNotice(
                        title = "命令执行失败",
                        subtitle = err.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun clearTerminalOutput() {
        _uiState.update {
            it.copy(
                terminalOutput = null,
                lastTerminalCommand = "",
            )
        }
    }

    fun sendTerminalOutputToChat() {
        val st = _uiState.value
        val out = st.terminalOutput ?: return
        val cmd = st.lastTerminalCommand.ifBlank { "(command)" }
        val snippet = buildString {
            append("我在工作区 `${shortWorkspaceName(st.selectedWorkspace)}` 执行了命令 `$cmd`（exit ${out.exitCode}），请帮我分析并排查以下输出：\n\n```text\n")
            if (out.stdout.isNotBlank()) {
                append(out.stdout.trimEnd().take(3500))
                if (out.stdout.length > 3500) append("\n... (stdout truncated)")
            }
            if (out.stderr.isNotBlank()) {
                if (out.stdout.isNotBlank()) append("\n--- stderr ---\n")
                append(out.stderr.trimEnd().take(2500))
                if (out.stderr.length > 2500) append("\n... (stderr truncated)")
            }
            if (out.stdout.isBlank() && out.stderr.isBlank()) {
                append("(无输出)")
            }
            append("\n```")
        }
        _uiState.update { cur ->
            val nextText = if (cur.composerText.isBlank()) snippet else "${cur.composerText.trimEnd()}\n\n$snippet"
            saveDraftFor(cur.currentConversationId, cur.selectedWorkspace, nextText)
            cur.copy(
                composerText = nextText,
                selectedTab = MainTab.CHAT,
            )
        }
    }

    // ---------- Control Hub (Models, Policy, MCP, Plugins, Skills, Theme) ----------

    fun refreshControlHub() {
        viewModelScope.launch {
            coroutineScope {
                val statusDef = async { client.fetchStatus() }
                val quotaDef = async { client.fetchQuota(forceRefresh = false) }
                val mcpDef = async { client.fetchMcpServers() }
                val pluginsDef = async { client.fetchPlugins() }
                val skillsDef = async { client.fetchSkills() }

                statusDef.await().onSuccess { st ->
                    val currentActive = _uiState.value.prefs.activeHost
                    if (currentActive != null) {
                        val synced = mergeProfileWithStatus(currentActive, st)
                        if (synced.host != currentActive.host ||
                            synced.tunnelUrl != currentActive.tunnelUrl ||
                            synced.name != currentActive.name ||
                            synced.machineId != currentActive.machineId ||
                            synced.deviceId != currentActive.deviceId
                        ) {
                            hostStore.saveHost(synced, setActive = true)
                        }
                    }
                    _uiState.update {
                        it.copy(
                            status = st,
                            quotaSummary = mergeQuotaSummary(it.quotaSummary, st.quota),
                            activeRuns = st.activeRuns,
                        )
                    }
                }
                quotaDef.await().onSuccess { q -> _uiState.update { it.copy(quotaSummary = mergeQuotaSummary(it.quotaSummary, q)) } }
                mcpDef.await().onSuccess { res -> _uiState.update { it.copy(mcpServers = res.servers) } }
                pluginsDef.await().onSuccess { res -> _uiState.update { it.copy(plugins = res.plugins) } }
                skillsDef.await().onSuccess { res -> _uiState.update { it.copy(skills = res.skills) } }
            }
        }
    }

    fun startCloudflaredTunnel(
        mode: String? = null,
        token: String? = null,
        customUrl: String? = null,
        protocol: String? = null,
    ) {
        if (_uiState.value.isUpdatingTunnel) return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingTunnel = true) }
            client.startCloudflared(mode = mode, tunnelToken = token, customUrl = customUrl, protocol = protocol).fold(
                onSuccess = { res ->
                    val cf = res.cloudflared
                    _uiState.update { cur ->
                        cur.copy(
                            isUpdatingTunnel = false,
                            status = cur.status?.copy(cloudflared = cf),
                        )
                    }
                    val currentActive = _uiState.value.prefs.activeHost
                    val newTunnelUrl = normalizeTunnelBaseUrl(cf.publicUrl)
                    if (currentActive != null && newTunnelUrl != null && newTunnelUrl != currentActive.tunnelUrl) {
                        hostStore.saveHost(currentActive.copy(tunnelUrl = newTunnelUrl), setActive = true)
                    }
                    showIslandNotice(
                        title = if (cf.publicUrl != null) "Cloudflared 隧道已开启" else "正在建立隧道连接",
                        subtitle = cf.publicUrl ?: cf.lastError ?: "请稍候刷新状态",
                        chipText = "Cloudflared",
                        tone = if (cf.lastError != null) IslandNoticeTone.WARNING else IslandNoticeTone.SUCCESS,
                        durationMs = 3400L,
                    )
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isUpdatingTunnel = false) }
                    showIslandNotice(
                        title = "开启 Cloudflared 失败",
                        subtitle = err.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun stopCloudflaredTunnel() {
        if (_uiState.value.isUpdatingTunnel) return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingTunnel = true) }
            client.stopCloudflared().fold(
                onSuccess = { res ->
                    _uiState.update { cur ->
                        cur.copy(
                            isUpdatingTunnel = false,
                            status = cur.status?.copy(cloudflared = res.cloudflared),
                        )
                    }
                    showIslandNotice(
                        title = "已停止 Cloudflared 隧道",
                        subtitle = "公网隧道通道已关闭",
                        chipText = "已停止",
                        tone = IslandNoticeTone.INFO,
                    )
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isUpdatingTunnel = false) }
                    showIslandNotice(
                        title = "停止 Cloudflared 失败",
                        subtitle = err.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun updateCloudflaredConfig(
        mode: String,
        token: String?,
        customUrl: String?,
        protocol: String,
    ) {
        if (_uiState.value.isUpdatingTunnel) return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingTunnel = true) }
            client.updateCloudflaredConfig(
                mode = mode,
                tunnelToken = token?.takeIf { it.isNotBlank() },
                customUrl = customUrl?.trim(),
                protocol = protocol,
            ).fold(
                onSuccess = { res ->
                    val cf = res.cloudflared
                    _uiState.update { cur ->
                        cur.copy(
                            isUpdatingTunnel = false,
                            status = cur.status?.copy(cloudflared = cf),
                        )
                    }
                    val currentActive = _uiState.value.prefs.activeHost
                    val newTunnelUrl = normalizeTunnelBaseUrl(cf.publicUrl)
                    if (currentActive != null && newTunnelUrl != null) {
                        hostStore.saveHost(currentActive.copy(tunnelUrl = newTunnelUrl), setActive = true)
                    }
                    showIslandNotice(
                        title = "隧道配置已更新",
                        subtitle = cf.publicUrl ?: "${cf.mode} · ${cf.protocol}",
                        chipText = "已保存",
                        tone = IslandNoticeTone.SUCCESS,
                    )
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isUpdatingTunnel = false) }
                    showIslandNotice(
                        title = "更新隧道配置失败",
                        subtitle = err.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun selectModel(model: ModelItem, persistToPc: Boolean = true) {
        val inferred = inferEffortFromModelId(model.id) ?: _uiState.value.selectedEffort
        selectModelAndEffort(model, inferred, persistToPc)
    }

    fun selectModelAndEffort(model: ModelItem, effort: String, persistToPc: Boolean = true) {
        _uiState.update {
            it.copy(
                selectedModel = model.id,
                selectedEffort = effort,
            )
        }
        val effortBadge = effort.uppercase()
        showIslandNotice(
            title = "已切换模型",
            subtitle = "${model.label} · $effortBadge",
            chipText = "已切模型",
            tone = IslandNoticeTone.MODEL,
            durationMs = 3200L,
            pushToSystemIsland = true,
        )
        if (persistToPc) {
            viewModelScope.launch {
                client.updateSettings(model = model.label).onFailure { err ->
                    showIslandNotice(
                        title = "同步模型配置到电脑失败",
                        subtitle = err.message.orEmpty(),
                        chipText = "同步失败",
                        tone = IslandNoticeTone.WARNING,
                    )
                }
            }
        }
    }

    fun selectMode(mode: String) {
        _uiState.update { it.copy(selectedMode = mode) }
        val modeLabel = when (mode) {
            "accept-edits" -> "Accept Edits"
            "auto" -> "Auto 自动"
            "plan" -> "Plan 规划"
            else -> mode
        }
        showIslandNotice(
            title = "已切换执行模式",
            subtitle = modeLabel,
            chipText = "模式",
            tone = IslandNoticeTone.INFO,
            durationMs = 2200L,
        )
        viewModelScope.launch {
            client.updateSettings(agentMode = mode)
        }
    }

    fun selectEffort(effort: String) {
        val cur = _uiState.value
        val resolvedModel = resolveModelVariantForEffort(cur.models, cur.selectedModel, effort)
        if (resolvedModel != null && resolvedModel.id != cur.selectedModel) {
            selectModelAndEffort(resolvedModel, effort, persistToPc = true)
            return
        }
        _uiState.update { it.copy(selectedEffort = effort) }
        showIslandNotice(
            title = "推理强度已调整",
            subtitle = "Effort · ${effort.uppercase()}",
            chipText = effort.uppercase(),
            tone = IslandNoticeTone.MODEL,
            durationMs = 2200L,
        )
    }

    fun setSandboxEnabled(enabled: Boolean) {
        _uiState.update { it.copy(sandboxEnabled = enabled) }
        showIslandNotice(
            title = if (enabled) "Sandbox 沙箱已开启" else "Sandbox 沙箱已关闭",
            subtitle = if (enabled) "隔离执行命令与文件修改" else "直接工作区执行模式",
            chipText = if (enabled) "沙箱开" else "沙箱关",
            tone = if (enabled) IslandNoticeTone.SUCCESS else IslandNoticeTone.INFO,
            durationMs = 2200L,
        )
    }

    fun updateToolPermission(policy: String) {
        viewModelScope.launch {
            client.updateSettings(toolPermission = policy).fold(
                onSuccess = {
                    refreshControlHub()
                    val label = when (policy) {
                        "always-proceed" -> "自动放行"
                        "proceed-in-sandbox" -> "沙箱放行"
                        "request-review" -> "逐项确认"
                        "strict" -> "严格模式"
                        else -> policy
                    }
                    showIslandNotice(
                        title = "已更新工具权限策略",
                        subtitle = label,
                        chipText = "已更新",
                        tone = IslandNoticeTone.SUCCESS,
                    )
                },
                onFailure = {
                    showIslandNotice(
                        title = "更新权限策略失败",
                        subtitle = it.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun toggleMcp(name: String, enabled: Boolean) {
        viewModelScope.launch {
            client.toggleMcpServer(name, enabled).fold(
                onSuccess = { res ->
                    _uiState.update { it.copy(mcpServers = res.servers) }
                    showIslandNotice(
                        title = "MCP $name",
                        subtitle = if (enabled) "已启用服务" else "已禁用服务",
                        chipText = if (enabled) "已启用" else "已禁用",
                        tone = if (enabled) IslandNoticeTone.SUCCESS else IslandNoticeTone.INFO,
                    )
                },
                onFailure = {
                    showIslandNotice(
                        title = "MCP 操作失败",
                        subtitle = it.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun addMcp(name: String, target: String, type: String) {
        viewModelScope.launch {
            client.addMcpServer(name, target, type).fold(
                onSuccess = { res ->
                    _uiState.update { it.copy(mcpServers = res.servers) }
                    showIslandNotice(
                        title = "已添加 MCP 服务器",
                        subtitle = name,
                        chipText = "已添加",
                        tone = IslandNoticeTone.SUCCESS,
                    )
                },
                onFailure = {
                    showIslandNotice(
                        title = "添加 MCP 失败",
                        subtitle = it.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun removeMcp(name: String) {
        viewModelScope.launch {
            client.deleteMcpServer(name).fold(
                onSuccess = { res ->
                    _uiState.update { it.copy(mcpServers = res.servers) }
                    showIslandNotice(
                        title = "已移除 MCP 服务器",
                        subtitle = name,
                        chipText = "已移除",
                        tone = IslandNoticeTone.INFO,
                    )
                },
                onFailure = {
                    showIslandNotice(
                        title = "移除 MCP 失败",
                        subtitle = it.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun togglePlugin(name: String, enabled: Boolean) {
        viewModelScope.launch {
            client.togglePlugin(name, enabled).fold(
                onSuccess = { res ->
                    _uiState.update { it.copy(plugins = res.plugins) }
                    showIslandNotice(
                        title = "插件 $name",
                        subtitle = if (enabled) "已启用" else "已禁用",
                        chipText = if (enabled) "已启用" else "已禁用",
                        tone = if (enabled) IslandNoticeTone.SUCCESS else IslandNoticeTone.INFO,
                    )
                },
                onFailure = {
                    showIslandNotice(
                        title = "插件操作失败",
                        subtitle = it.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun openSkill(skill: SkillItem) {
        _uiState.update {
            it.copy(
                viewingSkillItem = skill,
                viewingSkill = null,
                isLoadingSkillContent = true,
            )
        }
        viewModelScope.launch {
            client.fetchSkillContent(skill.name).fold(
                onSuccess = { res ->
                    _uiState.update {
                        if (it.viewingSkillItem?.name == skill.name) {
                            it.copy(viewingSkill = res, isLoadingSkillContent = false)
                        } else {
                            it
                        }
                    }
                },
                onFailure = {
                    _uiState.update {
                        if (it.viewingSkillItem?.name == skill.name) {
                            it.copy(viewingSkillItem = null, viewingSkill = null, isLoadingSkillContent = false)
                        } else {
                            it
                        }
                    }
                    showIslandNotice(
                        title = "无法加载 Skill 说明",
                        subtitle = skill.name,
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun closeSkill() {
        _uiState.update {
            it.copy(
                viewingSkill = null,
                viewingSkillItem = null,
                isLoadingSkillContent = false,
            )
        }
    }

    // ---------- App Online Update (GitHub Releases) ----------

    fun checkAppUpdate(userInitiated: Boolean = true) {
        val currentStatus = _uiState.value.appUpdate.status
        if (currentStatus == AppUpdateStatus.CHECKING || currentStatus == AppUpdateStatus.DOWNLOADING) {
            return
        }
        appUpdateCheckJob?.cancel()
        appUpdateCheckJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    appUpdate = it.appUpdate.copy(
                        status = AppUpdateStatus.CHECKING,
                        errorMessage = null,
                    ),
                )
            }
            AppUpdater.checkLatestRelease().fold(
                onSuccess = { release ->
                    val now = System.currentTimeMillis()
                    if (release == null) {
                        _uiState.update {
                            it.copy(
                                appUpdate = it.appUpdate.copy(
                                    status = AppUpdateStatus.UP_TO_DATE,
                                    latestRelease = null,
                                    errorMessage = null,
                                    lastCheckedAtMs = now,
                                ),
                            )
                        }
                        if (userInitiated) {
                            showIslandNotice(
                                title = "当前已是最新版本",
                                subtitle = "v${_uiState.value.appUpdate.currentVersion}",
                                chipText = "最新",
                                tone = IslandNoticeTone.SUCCESS,
                            )
                        }
                        return@fold
                    }

                    val hasUpdate = AppUpdater.isNewerVersion(
                        remoteVersion = release.versionName,
                        currentVersion = _uiState.value.appUpdate.currentVersion,
                    )
                    val existingPath = _uiState.value.appUpdate.downloadedApkPath
                    val alreadyDownloaded = hasUpdate &&
                        !existingPath.isNullOrBlank() &&
                        File(existingPath).exists() &&
                        _uiState.value.appUpdate.latestRelease?.tagName == release.tagName

                    val nextStatus = when {
                        alreadyDownloaded -> AppUpdateStatus.READY_TO_INSTALL
                        hasUpdate -> AppUpdateStatus.UPDATE_AVAILABLE
                        else -> AppUpdateStatus.UP_TO_DATE
                    }

                    _uiState.update {
                        it.copy(
                            appUpdate = it.appUpdate.copy(
                                status = nextStatus,
                                latestRelease = release,
                                downloadedApkPath = if (alreadyDownloaded) existingPath else null,
                                errorMessage = null,
                                lastCheckedAtMs = now,
                            ),
                        )
                    }

                    if (userInitiated) {
                        if (hasUpdate) {
                            showIslandNotice(
                                title = "发现新版本 ${release.tagName}",
                                subtitle = "可在「关于」页面在线下载更新",
                                chipText = "有更新",
                                tone = IslandNoticeTone.MODEL,
                                durationMs = 3400L,
                            )
                        } else {
                            showIslandNotice(
                                title = "当前已是最新版本",
                                subtitle = "v${_uiState.value.appUpdate.currentVersion}",
                                chipText = "最新",
                                tone = IslandNoticeTone.SUCCESS,
                            )
                        }
                    }
                },
                onFailure = { err ->
                    val msg = err.message ?: "无法连接 GitHub 检查更新"
                    _uiState.update {
                        it.copy(
                            appUpdate = it.appUpdate.copy(
                                status = AppUpdateStatus.ERROR,
                                errorMessage = msg,
                                lastCheckedAtMs = System.currentTimeMillis(),
                            ),
                        )
                    }
                    if (userInitiated) {
                        showIslandNotice(
                            title = "检查更新失败",
                            subtitle = msg,
                            chipText = "失败",
                            tone = IslandNoticeTone.ERROR,
                        )
                    }
                },
            )
        }
    }

    fun downloadAndInstallUpdate() {
        val state = _uiState.value.appUpdate
        val release = state.latestRelease ?: return
        if (state.status == AppUpdateStatus.DOWNLOADING) return

        // If already downloaded for this release, trigger installer directly
        if (!state.downloadedApkPath.isNullOrBlank() && File(state.downloadedApkPath).exists()) {
            installDownloadedUpdate()
            return
        }

        if (release.apkDownloadUrl.isNullOrBlank()) {
            AppUpdater.openExternalUrl(getApplication(), release.htmlUrl)
            return
        }

        appUpdateDownloadJob?.cancel()
        appUpdateDownloadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    appUpdate = it.appUpdate.copy(
                        status = AppUpdateStatus.DOWNLOADING,
                        downloadedBytes = 0L,
                        totalBytes = release.apkSizeBytes,
                        errorMessage = null,
                    ),
                )
            }
            try {
                val res = AppUpdater.downloadReleaseApk(
                    context = getApplication(),
                    release = release,
                    onProgress = { downloaded, total ->
                        _uiState.update {
                            it.copy(
                                appUpdate = it.appUpdate.copy(
                                    downloadedBytes = downloaded,
                                    totalBytes = total,
                                ),
                            )
                        }
                    },
                )
                res.fold(
                    onSuccess = { file ->
                        _uiState.update {
                            it.copy(
                                appUpdate = it.appUpdate.copy(
                                    status = AppUpdateStatus.READY_TO_INSTALL,
                                    downloadedApkPath = file.absolutePath,
                                    errorMessage = null,
                                ),
                            )
                        }
                        installDownloadedUpdate()
                    },
                    onFailure = { err ->
                        val msg = err.message ?: "下载安装包失败"
                        _uiState.update {
                            it.copy(
                                appUpdate = it.appUpdate.copy(
                                    status = AppUpdateStatus.ERROR,
                                    errorMessage = msg,
                                ),
                            )
                        }
                        showIslandNotice(
                            title = "更新下载失败",
                            subtitle = msg,
                            chipText = "失败",
                            tone = IslandNoticeTone.ERROR,
                        )
                    },
                )
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        appUpdate = it.appUpdate.copy(
                            status = AppUpdateStatus.UPDATE_AVAILABLE,
                            downloadedBytes = 0L,
                        ),
                    )
                }
            }
        }
    }

    fun cancelAppUpdateDownload() {
        appUpdateDownloadJob?.cancel()
        appUpdateDownloadJob = null
        _uiState.update {
            it.copy(
                appUpdate = it.appUpdate.copy(
                    status = if (it.appUpdate.latestRelease != null) AppUpdateStatus.UPDATE_AVAILABLE else AppUpdateStatus.IDLE,
                    downloadedBytes = 0L,
                ),
            )
        }
    }

    fun installDownloadedUpdate() {
        val apkPath = _uiState.value.appUpdate.downloadedApkPath ?: return
        when (AppUpdater.launchApkInstaller(getApplication(), apkPath)) {
            ApkInstallLaunchResult.LAUNCHED -> {
                _uiState.update {
                    it.copy(
                        appUpdate = it.appUpdate.copy(
                            status = AppUpdateStatus.READY_TO_INSTALL,
                            errorMessage = null,
                        ),
                    )
                }
            }
            ApkInstallLaunchResult.NEEDS_PERMISSION -> {
                _uiState.update {
                    it.copy(
                        appUpdate = it.appUpdate.copy(
                            status = AppUpdateStatus.NEEDS_INSTALL_PERMISSION,
                            errorMessage = null,
                        ),
                    )
                }
                showIslandNotice(
                    title = "需要安装未知应用权限",
                    subtitle = "授权后返回即可直接完成更新安装",
                    chipText = "需授权",
                    tone = IslandNoticeTone.WARNING,
                    durationMs = 3600L,
                )
            }
            ApkInstallLaunchResult.FILE_MISSING -> {
                _uiState.update {
                    it.copy(
                        appUpdate = it.appUpdate.copy(
                            status = AppUpdateStatus.UPDATE_AVAILABLE,
                            downloadedApkPath = null,
                            errorMessage = "安装包缓存已清理，请重新下载",
                        ),
                    )
                }
            }
            ApkInstallLaunchResult.FAILED -> {
                showIslandNotice(
                    title = "无法调起系统安装器",
                    subtitle = "请尝试在浏览器打开 GitHub Release 下载安装",
                    chipText = "提示",
                    tone = IslandNoticeTone.WARNING,
                )
            }
        }
    }

    fun openInstallPermissionSettings() {
        AppUpdater.openInstallPermissionSettings(getApplication())
    }

    fun refreshInstallPermissionState() {
        val update = _uiState.value.appUpdate
        if (update.status == AppUpdateStatus.NEEDS_INSTALL_PERMISSION &&
            !update.downloadedApkPath.isNullOrBlank() &&
            AppUpdater.canRequestPackageInstalls(getApplication())
        ) {
            _uiState.update {
                it.copy(appUpdate = it.appUpdate.copy(status = AppUpdateStatus.READY_TO_INSTALL))
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { hostStore.setThemeMode(mode) }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch { hostStore.setDynamicColor(enabled) }
    }

    fun setCollapseToolCallsByDefault(enabled: Boolean) {
        viewModelScope.launch { hostStore.setCollapseToolCallsByDefault(enabled) }
    }

    fun setDynamicIslandEnabled(enabled: Boolean) {
        viewModelScope.launch {
            hostStore.setDynamicIslandEnabled(enabled)
            refreshIslandDiagnostics()
        }
    }

    fun setKeepConnectedInBackground(enabled: Boolean) {
        viewModelScope.launch {
            hostStore.setKeepConnectedInBackground(enabled)
            showIslandNotice(
                title = if (enabled) "已开启后台实时连接" else "已切换为省电模式",
                subtitle = if (enabled) "退到后台保持 WebSocket 在线并实时同步" else "回到前台时自动重连并同步最新数据",
                chipText = if (enabled) "后台保活" else "前台重连",
                tone = if (enabled) IslandNoticeTone.SUCCESS else IslandNoticeTone.INFO,
                durationMs = 2800L,
            )
        }
    }

    fun refreshTailscaleDiagnostics() {
        embeddedTailscale.refreshExternalAppInstalled()
        if (_uiState.value.prefs.tailscaleProviderMode == TailscaleProviderMode.EMBEDDED) {
            embeddedTailscale.refreshStatusFromEngine()
        }
    }

    fun setTailscaleProviderMode(mode: TailscaleProviderMode) {
        val prev = _uiState.value.prefs.tailscaleProviderMode
        if (prev == mode) return
        viewModelScope.launch {
            hostStore.setTailscaleProviderMode(mode)
            embeddedTailscale.setProviderMode(mode)
            client.evictIdleConnections()

            if (mode == TailscaleProviderMode.EMBEDDED) {
                val prefs = _uiState.value.prefs
                showIslandNotice(
                    title = "已切换至内嵌 Tailscale",
                    subtitle = "正在启动应用内用户态节点（不占用系统 VPN）",
                    chipText = "内嵌节点",
                    tone = IslandNoticeTone.INFO,
                    durationMs = 3000L,
                )
                embeddedTailscale.start(
                    hostname = prefs.embeddedTailscaleHostname,
                    controlUrl = prefs.embeddedTailscaleControlUrl,
                )
                val active = _uiState.value.prefs.activeHost
                if (active != null && _uiState.value.activeChannel != TransportChannel.CLOUDFLARED) {
                    val ready = withTimeoutOrNull(8_000L) {
                        embeddedTailscale.status.first { st ->
                            st.isRunning || st.needsLogin || st.backendState == EmbeddedTailscaleBackendState.ERROR
                        }
                    }
                    if (ready?.isRunning == true) {
                        connectToHost(active)
                    }
                }
            } else {
                embeddedTailscale.stop()
                embeddedTailscale.refreshExternalAppInstalled()
                showIslandNotice(
                    title = "已切换至独立 Tailscale App",
                    subtitle = "Tailscale 内网流量将走系统路由，内嵌节点已关闭",
                    chipText = "独立 App",
                    tone = IslandNoticeTone.INFO,
                    durationMs = 3000L,
                )
                val active = _uiState.value.prefs.activeHost
                if (active != null && !_uiState.value.showConnectScreen &&
                    _uiState.value.activeChannel != TransportChannel.CLOUDFLARED
                ) {
                    connectToHost(active)
                }
            }
        }
    }

    fun startEmbeddedTailscale(authKey: String? = null) {
        viewModelScope.launch {
            val prefs = _uiState.value.prefs
            if (prefs.tailscaleProviderMode != TailscaleProviderMode.EMBEDDED) {
                hostStore.setTailscaleProviderMode(TailscaleProviderMode.EMBEDDED)
                embeddedTailscale.setProviderMode(TailscaleProviderMode.EMBEDDED)
            }
            embeddedTailscale.start(
                hostname = prefs.embeddedTailscaleHostname,
                controlUrl = prefs.embeddedTailscaleControlUrl,
                authKey = authKey.orEmpty(),
            ).onFailure { err ->
                showIslandNotice(
                    title = "内嵌 Tailscale 启动失败",
                    subtitle = err.message ?: "请检查网络或配置后重试",
                    chipText = "启动失败",
                    tone = IslandNoticeTone.ERROR,
                )
            }
        }
    }

    fun stopEmbeddedTailscale() {
        viewModelScope.launch {
            embeddedTailscale.stop()
            client.evictIdleConnections()
            if (_uiState.value.activeChannel == TransportChannel.TAILSCALE) {
                client.disconnectWebSocket()
            }
            showIslandNotice(
                title = "已断开内嵌 Tailscale",
                subtitle = "应用内用户态节点已停止运行",
                chipText = "已断开",
                tone = IslandNoticeTone.INFO,
                durationMs = 2400L,
            )
        }
    }

    fun logoutEmbeddedTailscale() {
        viewModelScope.launch {
            embeddedTailscale.logout().fold(
                onSuccess = {
                    client.evictIdleConnections()
                    if (_uiState.value.activeChannel == TransportChannel.TAILSCALE) {
                        client.disconnectWebSocket()
                    }
                    showIslandNotice(
                        title = "已退出内嵌 Tailscale 账号",
                        subtitle = "已清理本地节点状态，下次需重新授权",
                        chipText = "已退出",
                        tone = IslandNoticeTone.INFO,
                        durationMs = 2800L,
                    )
                },
                onFailure = { err ->
                    showIslandNotice(
                        title = "退出失败",
                        subtitle = err.message ?: "无法退出当前内嵌节点",
                        chipText = "异常",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun startEmbeddedTailscaleLogin() {
        viewModelScope.launch {
            embeddedTailscale.startLoginInteractive().onFailure { err ->
                showIslandNotice(
                    title = "获取登录链接失败",
                    subtitle = err.message ?: "请先启动内嵌 Tailscale",
                    chipText = "异常",
                    tone = IslandNoticeTone.ERROR,
                )
            }
        }
    }

    fun saveEmbeddedTailscaleConfig(controlUrl: String, hostname: String, authKey: String) {
        viewModelScope.launch {
            hostStore.setEmbeddedTailscaleConfig(controlUrl, hostname)
            if (_uiState.value.prefs.tailscaleProviderMode != TailscaleProviderMode.EMBEDDED) {
                hostStore.setTailscaleProviderMode(TailscaleProviderMode.EMBEDDED)
                embeddedTailscale.setProviderMode(TailscaleProviderMode.EMBEDDED)
            }
            client.evictIdleConnections()
            embeddedTailscale.start(
                hostname = hostname,
                controlUrl = controlUrl,
                authKey = authKey,
            )
            showIslandNotice(
                title = "已应用内嵌 Tailscale 配置",
                subtitle = if (controlUrl.isNotBlank()) controlUrl else "正在连接官方控制服务器…",
                chipText = "已保存",
                tone = IslandNoticeTone.SUCCESS,
                durationMs = 2800L,
            )
        }
    }

    fun openExternalTailscaleApp() {
        val opened = EmbeddedTailscaleManager.openExternalTailscaleApp(getApplication())
        if (!opened) {
            showIslandNotice(
                title = "未安装独立 Tailscale App",
                subtitle = "可安装官方 Tailscale App 或切换至「内嵌 Tailscale」",
                chipText = "未安装",
                tone = IslandNoticeTone.INFO,
            )
        }
    }

    override fun onCleared() {
        client.disconnectWebSocket()
        if (!_uiState.value.prefs.keepConnectedInBackground) {
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                embeddedTailscale.stop()
            }
        }
        super.onCleared()
    }
}

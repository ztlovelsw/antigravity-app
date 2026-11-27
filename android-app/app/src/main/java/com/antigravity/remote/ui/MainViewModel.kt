package com.antigravity.remote.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.antigravity.remote.data.*
import com.antigravity.remote.service.ActiveSessionIslandService
import com.antigravity.remote.service.SystemIslandDiagnostics
import com.antigravity.remote.ui.components.IslandNotice
import com.antigravity.remote.ui.components.IslandNoticeTone
import com.antigravity.remote.ui.components.shortWorkspaceName
import com.antigravity.remote.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

enum class MainTab { CHAT, SESSIONS, WORKSPACE, CONTROL }

data class MainUiState(
    val prefs: StoredPrefs = StoredPrefs(),
    val showConnectScreen: Boolean = true,
    val selectedTab: MainTab = MainTab.CHAT,
    val wsState: WsConnectionState = WsConnectionState.DISCONNECTED,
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
    val activeRunId: String? = null,
    val activeRunStartedAtMs: Long? = null,
    val activeRunPhase: String = "",
    val activeRunLastTool: String? = null,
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

    // Discovery / Control state
    val models: List<ModelItem> = emptyList(),
    val slashCommands: List<SlashCommandItem> = emptyList(),
    val skills: List<SkillItem> = emptyList(),
    val viewingSkill: SkillContentResponse? = null,
    val mcpServers: List<McpServerItem> = emptyList(),
    val plugins: List<PluginItem> = emptyList(),

    // Workspace state
    val currentFilePath: String = "",
    val fileEntries: List<FileEntry> = emptyList(),
    val isLoadingFiles: Boolean = false,
    val viewingFile: FileContentResponse? = null,
    val gitOverview: GitOverview? = null,
    val isLoadingGit: Boolean = false,
    val terminalOutput: TerminalOutputResponse? = null,
    val isRunningTerminal: Boolean = false,
    val lastTerminalCommand: String = "",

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
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val hostStore = HostStore(application)
    private val client = BridgeClient()

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var hasAutoConnected = false
    private var isAppInForeground = true
    private var lastBackgroundAtMs = 0L
    private var lastFullSyncAtMs = 0L
    private var noticeDismissJob: Job? = null
    private var syncJob: Job? = null
    private var previousWsState: WsConnectionState = WsConnectionState.DISCONNECTED

    init {
        refreshIslandDiagnostics()

        viewModelScope.launch {
            ActiveSessionIslandService.diagnostics.collect { diag ->
                if (diag.romLabel.isNotBlank()) {
                    _uiState.update { it.copy(islandDiagnostics = diag) }
                }
            }
        }

        viewModelScope.launch {
            hostStore.prefsFlow.collect { prefs ->
                _uiState.update { it.copy(prefs = prefs) }
                val active = prefs.activeHost
                if (!hasAutoConnected && active != null) {
                    hasAutoConnected = true
                    connectToHost(active)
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
            client.events.collect { ev ->
                handleStreamEvent(ev)
            }
        }

        startConnectionSupervisor()
    }

    /**
     * Supervises WebSocket health, handles automatic reconnection with backoff,
     * and keeps PC-side active runs synced in background when keepConnectedInBackground is enabled.
     */
    private fun startConnectionSupervisor() {
        viewModelScope.launch {
            var reconnectAttempt = 0
            var ticksSinceBgPoll = 0
            while (true) {
                delay(5_000L)
                val st = _uiState.value
                val activeHost = st.prefs.activeHost
                if (activeHost == null || st.showConnectScreen) {
                    reconnectAttempt = 0
                    continue
                }

                val shouldMaintainConnection = isAppInForeground ||
                    st.prefs.keepConnectedInBackground ||
                    st.activeRunId != null ||
                    st.activeRuns.isNotEmpty()

                if (!shouldMaintainConnection) {
                    reconnectAttempt = 0
                    continue
                }

                when (st.wsState) {
                    WsConnectionState.CONNECTED -> {
                        reconnectAttempt = 0
                        // Send periodic ping to detect half-open sockets after network handoffs
                        if (!client.isSocketHealthy(maxStaleMs = 20_000L)) {
                            val pingOk = client.sendPing()
                            if (!pingOk) {
                                client.connectWebSocket(activeHost, force = true)
                            }
                        }
                        // While running in background keep-alive mode, lightly poll PC active runs every ~20s
                        if (!isAppInForeground && st.prefs.keepConnectedInBackground) {
                            ticksSinceBgPoll++
                            if (ticksSinceBgPoll >= 4) {
                                ticksSinceBgPoll = 0
                                refreshActiveRunsAndLightSync()
                            }
                        } else {
                            ticksSinceBgPoll = 0
                        }
                    }

                    WsConnectionState.DISCONNECTED, WsConnectionState.ERROR -> {
                        reconnectAttempt++
                        val backoffSteps = when {
                            reconnectAttempt <= 2 -> 1
                            reconnectAttempt <= 4 -> 2
                            else -> 3
                        }
                        if (reconnectAttempt == 1 || reconnectAttempt % backoffSteps == 0) {
                            client.connectWebSocket(activeHost, force = true)
                        }
                    }

                    WsConnectionState.CONNECTING -> Unit
                }
            }
        }
    }

    private fun refreshActiveRunsAndLightSync() {
        viewModelScope.launch {
            client.fetchActiveRuns().onSuccess { res ->
                _uiState.update { it.copy(activeRuns = res.runs) }
            }
            if (_uiState.value.prefs.keepConnectedInBackground) {
                client.fetchConversations(query = _uiState.value.sessionSearchQuery).onSuccess { res ->
                    _uiState.update { it.copy(conversations = res.conversations) }
                }
            }
        }
    }

    fun onAppForegrounded() {
        val wasInBackground = !isAppInForeground
        isAppInForeground = true
        refreshIslandDiagnostics()

        val st = _uiState.value
        val activeHost = st.prefs.activeHost ?: return
        if (st.showConnectScreen) return

        val awayDurationMs = if (lastBackgroundAtMs > 0L) System.currentTimeMillis() - lastBackgroundAtMs else 0L
        if (!wasInBackground && awayDurationMs == 0L) return

        viewModelScope.launch {
            val needReconnect = st.wsState != WsConnectionState.CONNECTED ||
                !client.isSocketHealthy(maxStaleMs = 12_000L) ||
                awayDurationMs > 25_000L

            if (needReconnect) {
                client.connectWebSocket(activeHost, force = true)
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
        _uiState.update { it.copy(selectedTab = tab) }
        when (tab) {
            MainTab.SESSIONS -> refreshConversations()
            MainTab.WORKSPACE -> {
                refreshWorkspaceFiles(_uiState.value.currentFilePath)
                refreshGitOverview()
            }
            MainTab.CONTROL -> {
                refreshIslandDiagnostics()
                refreshControlHub()
            }
            MainTab.CHAT -> Unit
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

    // ---------- Tailscale Pairing & Connection ----------

    fun pairWithQr(rawQr: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isConnecting = true, connectError = null) }
            val parsed = runCatching { client.json.decodeFromString<QrPairPayload>(rawQr.trim()) }.getOrNull()
            if (parsed == null || parsed.host.isBlank() || parsed.token.isBlank()) {
                _uiState.update { it.copy(isConnecting = false, connectError = "无效的 Antigravity 配对二维码") }
                return@launch
            }
            val profile = HostProfile(
                id = UUID.randomUUID().toString(),
                name = parsed.name.ifBlank { parsed.host },
                host = parsed.host.trim(),
                port = parsed.port,
                token = parsed.token.trim(),
            )
            verifyAndActivateHost(profile)
        }
    }

    fun pairWithCode(host: String, portStr: String, code: String) {
        viewModelScope.launch {
            val cleanHost = host.trim().removePrefix("http://").removePrefix("https://").substringBefore("/")
            val port = portStr.trim().toIntOrNull() ?: 18765
            val cleanCode = code.trim()
            if (cleanHost.isBlank() || cleanCode.length != 6) {
                _uiState.update { it.copy(connectError = "请输入 Tailscale IP 和 6 位配对码") }
                return@launch
            }
            _uiState.update { it.copy(isConnecting = true, connectError = null) }
            client.exchangePairingCode(cleanHost, port, cleanCode).fold(
                onSuccess = { res ->
                    val profile = HostProfile(
                        id = UUID.randomUUID().toString(),
                        name = res.hostName.ifBlank { cleanHost },
                        host = cleanHost,
                        port = port,
                        token = res.token,
                    )
                    verifyAndActivateHost(profile)
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(isConnecting = false, connectError = err.message ?: "配对失败，请检查 Tailscale 是否在线")
                    }
                },
            )
        }
    }

    fun pairWithToken(host: String, portStr: String, token: String, name: String = "") {
        viewModelScope.launch {
            val cleanHost = host.trim().removePrefix("http://").removePrefix("https://").substringBefore("/")
            val port = portStr.trim().toIntOrNull() ?: 18765
            val cleanToken = token.trim()
            if (cleanHost.isBlank() || cleanToken.isBlank()) {
                _uiState.update { it.copy(connectError = "请输入 Tailscale IP 和 Auth Token") }
                return@launch
            }
            _uiState.update { it.copy(isConnecting = true, connectError = null) }
            val profile = HostProfile(
                id = UUID.randomUUID().toString(),
                name = name.ifBlank { cleanHost },
                host = cleanHost,
                port = port,
                token = cleanToken,
            )
            verifyAndActivateHost(profile)
        }
    }

    private suspend fun verifyAndActivateHost(profile: HostProfile) {
        client.fetchStatus(profileOverride = profile).fold(
            onSuccess = { st ->
                val named = profile.copy(
                    name = st.hostName.ifBlank { profile.name },
                    lastConnectedAt = System.currentTimeMillis(),
                )
                hostStore.saveHost(named, setActive = true)
                applyConnectedStatus(named, st)
                showIslandNotice(
                    title = "Tailscale 已连接",
                    subtitle = named.name,
                    chipText = "已连接",
                    tone = IslandNoticeTone.SUCCESS,
                    pushToSystemIsland = true,
                )
            },
            onFailure = { err ->
                _uiState.update {
                    it.copy(
                        isConnecting = false,
                        connectError = "无法连接到 ${profile.host}:${profile.port} — ${err.message}",
                    )
                }
            },
        )
    }

    fun connectToHost(profile: HostProfile) {
        viewModelScope.launch {
            _uiState.update { it.copy(isConnecting = true, connectError = null) }
            hostStore.setActiveHost(profile.id)
            client.fetchStatus(profileOverride = profile).fold(
                onSuccess = { st -> applyConnectedStatus(profile, st) },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isConnecting = false,
                            showConnectScreen = true,
                            connectError = "连接 ${profile.name} (${profile.host}) 失败: ${err.message}",
                        )
                    }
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
        client.connectWebSocket(active, force = true)
        syncAllData(syncCurrentChat = true, showNotice = userInitiated)
    }

    private fun applyConnectedStatus(profile: HostProfile, st: BridgeStatusResponse) {
        client.connectWebSocket(profile, force = true)
        val defaultWs = st.workspaces.firstOrNull().orEmpty()
        _uiState.update { cur ->
            cur.copy(
                isConnecting = false,
                connectError = null,
                showConnectScreen = false,
                status = st,
                quotaSummary = st.quota ?: cur.quotaSummary,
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
            _uiState.update { it.copy(isSyncingForeground = true) }

            val statusSuccess = coroutineScope {
                val statusDef = async { client.fetchStatus() }
                val modelsDef = async { client.fetchModels() }
                val slashDef = async { client.fetchSlashCommands() }
                val quotaDef = async { client.fetchQuota(forceRefresh = true) }
                val convsDef = async { client.fetchConversations(query = _uiState.value.sessionSearchQuery) }
                val mcpDef = async { client.fetchMcpServers() }
                val pluginsDef = async { client.fetchPlugins() }
                val skillsDef = async { client.fetchSkills() }

                val statusRes = statusDef.await()
                statusRes.onSuccess { st ->
                    _uiState.update { cur ->
                        cur.copy(
                            status = st,
                            quotaSummary = st.quota ?: cur.quotaSummary,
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
                    _uiState.update { it.copy(quotaSummary = q) }
                }

                val convsRes = convsDef.await()
                convsRes.onSuccess { res ->
                    _uiState.update { it.copy(conversations = res.conversations) }
                }

                mcpDef.await().onSuccess { res -> _uiState.update { it.copy(mcpServers = res.servers) } }
                pluginsDef.await().onSuccess { res -> _uiState.update { it.copy(plugins = res.plugins) } }
                skillsDef.await().onSuccess { res -> _uiState.update { it.copy(skills = res.skills) } }

                if (syncCurrentChat) {
                    val activeRuns = statusRes.getOrNull()?.activeRuns ?: _uiState.value.activeRuns
                    reconcileCurrentConversationAndActiveRuns(activeRuns, convsRes.getOrNull()?.conversations)
                }

                statusRes.isSuccess
            }

            refreshWorkspaceFiles(_uiState.value.currentFilePath)
            refreshGitOverview()

            _uiState.update { it.copy(isSyncingForeground = false) }

            if (showNotice) {
                if (statusSuccess) {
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
                } else {
                    showIslandNotice(
                        title = "同步失败，正在重试",
                        subtitle = "请检查 Tailscale 与 PC Bridge 状态",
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
    ) {
        val snapshot = _uiState.value
        val localRunId = snapshot.activeRunId
        var convId = snapshot.currentConversationId

        // 1. Check if a local run is still alive on PC Bridge
        val matchedLocalRun = localRunId?.let { id -> remoteActiveRuns.firstOrNull { it.runId == id } }
        if (matchedLocalRun != null) {
            if (!matchedLocalRun.conversationId.isNullOrBlank()) {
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
                client.fetchArtifacts(convId).onSuccess { res ->
                    _uiState.update { it.copy(artifacts = res.artifacts) }
                }
                refreshContextUsage(convId, userInitiated = false)
            }
            return
        }

        // 2. If localRunId is no longer running on PC, the run finished/ended while we were away!
        if (localRunId != null) {
            if (convId.isNullOrBlank()) {
                // Brand-new conversation finished while disconnected: match by latest conversation
                convId = latestConversations?.firstOrNull()?.id
            }
            _uiState.update { cur ->
                cur.copy(
                    activeRunId = null,
                    activeRunStartedAtMs = null,
                    activeRunPhase = "",
                    activeRunLastTool = null,
                    currentConversationId = convId ?: cur.currentConversationId,
                )
            }
        }

        // 3. Always refresh the persisted messages, artifacts, and context for the open conversation
        val targetConvId = convId ?: return
        val remoteRunForConv = remoteActiveRuns.firstOrNull { it.conversationId == targetConvId }

        coroutineScope {
            val msgsDef = async { client.fetchMessages(targetConvId) }
            val artsDef = async { client.fetchArtifacts(targetConvId) }
            val ctxDef = async { client.fetchConversationContext(targetConvId) }

            msgsDef.await().onSuccess { res ->
                if (_uiState.value.currentConversationId == targetConvId) {
                    val baseMessages = res.messages
                    val finalMessages = if (remoteRunForConv != null) {
                        val streamBubble = ChatMessageItem(
                            id = "stream-${remoteRunForConv.runId}",
                            stepIndex = baseMessages.size,
                            role = "assistant",
                            type = "AGENT_RESPONSE",
                            content = remoteRunForConv.accumulatedText.orEmpty(),
                            thought = remoteRunForConv.accumulatedThought.orEmpty(),
                            model = remoteRunForConv.model ?: _uiState.value.selectedModel,
                            status = "ACTIVE",
                            isStreaming = true,
                        )
                        baseMessages + streamBubble
                    } else {
                        baseMessages
                    }

                    val matchedSummary = latestConversations?.firstOrNull { it.id == targetConvId }
                    _uiState.update { cur ->
                        cur.copy(
                            messages = finalMessages,
                            currentConversationTitle = matchedSummary?.title?.takeIf { it.isNotBlank() }
                                ?: cur.currentConversationTitle,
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
                if (_uiState.value.currentConversationId == targetConvId) {
                    _uiState.update { it.copy(artifacts = res.artifacts) }
                }
            }

            ctxDef.await().onSuccess { ctx ->
                if (_uiState.value.currentConversationId == targetConvId) {
                    _uiState.update { it.copy(contextUsage = ctx) }
                }
            }
        }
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

    fun updateComposerText(text: String) {
        _uiState.update { it.copy(composerText = text) }
    }

    fun appendToComposer(snippet: String) {
        _uiState.update { cur ->
            val sep = if (cur.composerText.isNotEmpty() && !cur.composerText.endsWith(" ")) " " else ""
            cur.copy(composerText = cur.composerText + sep + snippet)
        }
    }

    fun startNewConversation() {
        _uiState.update {
            it.copy(
                currentConversationId = null,
                currentConversationTitle = "新对话",
                messages = emptyList(),
                artifacts = emptyList(),
                contextUsage = null,
                pendingAttachments = emptyList(),
                selectedTab = MainTab.CHAT,
            )
        }
    }

    fun openConversation(conv: ConversationSummary) {
        _uiState.update {
            it.copy(
                currentConversationId = conv.id,
                currentConversationTitle = conv.title.ifBlank { "对话" },
                selectedWorkspace = conv.workspaces.firstOrNull() ?: it.selectedWorkspace,
                selectedTab = MainTab.CHAT,
                isLoadingMessages = true,
                contextUsage = null,
            )
        }
        viewModelScope.launch {
            client.fetchMessages(conv.id).fold(
                onSuccess = { res ->
                    _uiState.update { it.copy(messages = res.messages, isLoadingMessages = false) }
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isLoadingMessages = false) }
                    showIslandNotice(
                        title = "读取历史记录失败",
                        subtitle = err.message.orEmpty(),
                        chipText = "读取失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
            client.fetchArtifacts(conv.id).onSuccess { res ->
                _uiState.update { it.copy(artifacts = res.artifacts) }
            }
            refreshContextUsage(conv.id, userInitiated = false)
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
        val state = _uiState.value
        val prompt = (overridePrompt ?: state.composerText).trim()
        val attachmentsToSend = if (overridePrompt == null) state.pendingAttachments else emptyList()
        if ((prompt.isEmpty() && attachmentsToSend.isEmpty()) || state.activeRunId != null || state.isUploadingAttachments) return

        viewModelScope.launch {
            val uploaded = mutableListOf<UploadedAttachment>()
            val msgAttachments = mutableListOf<MessageAttachment>()

            if (attachmentsToSend.isNotEmpty()) {
                _uiState.update { it.copy(isUploadingAttachments = true) }
                val cr = getApplication<Application>().contentResolver
                for (att in attachmentsToSend) {
                    val bytes = withContext(Dispatchers.IO) {
                        runCatching {
                            cr.openInputStream(Uri.parse(att.uriString))?.use { it.readBytes() }
                        }.getOrNull()
                    }
                    if (bytes == null || bytes.isEmpty()) {
                        _uiState.update { it.copy(isUploadingAttachments = false) }
                        showIslandNotice(
                            title = "无法读取附件",
                            subtitle = att.name,
                            chipText = "失败",
                            tone = IslandNoticeTone.ERROR,
                        )
                        return@launch
                    }
                    val b64 = withContext(Dispatchers.Default) {
                        Base64.encodeToString(bytes, Base64.NO_WRAP)
                    }
                    val uploadRes = client.uploadAttachment(
                        workspace = state.selectedWorkspace,
                        fileName = att.name,
                        mimeType = att.mimeType,
                        dataBase64 = b64,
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

            val curState = _uiState.value
            val runId = UUID.randomUUID().toString()
            val displayPrompt = prompt.ifBlank {
                if (msgAttachments.size == 1) "请查看附件：${msgAttachments.first().name}"
                else "请查看这 ${msgAttachments.size} 个附件"
            }
            val userMsg = ChatMessageItem(
                id = "local-u-$runId",
                stepIndex = curState.messages.size,
                role = "user",
                type = "USER_INPUT",
                content = displayPrompt,
                status = "DONE",
                attachments = msgAttachments,
            )
            val streamingAssistant = ChatMessageItem(
                id = "stream-$runId",
                stepIndex = curState.messages.size + 1,
                role = "assistant",
                type = "AGENT_RESPONSE",
                content = "",
                thought = "",
                model = curState.selectedModel,
                status = "ACTIVE",
                isStreaming = true,
            )

            val sent = client.sendPromptWs(
                runId = runId,
                prompt = prompt,
                conversationId = curState.currentConversationId,
                workspace = curState.selectedWorkspace,
                model = curState.selectedModel,
                mode = curState.selectedMode,
                effort = curState.selectedEffort,
                sandbox = curState.sandboxEnabled,
                attachments = uploaded,
            )

            if (!sent) {
                showIslandNotice(
                    title = "连接已断开，正在重连",
                    subtitle = "重连成功后可重新发送消息",
                    chipText = "重连中",
                    tone = IslandNoticeTone.WARNING,
                )
                reconnectWebSocket(userInitiated = false)
                return@launch
            }

            val startedMs = System.currentTimeMillis()
            _uiState.update { cur ->
                cur.copy(
                    composerText = if (overridePrompt == null) "" else cur.composerText,
                    pendingAttachments = if (overridePrompt == null) emptyList() else cur.pendingAttachments,
                    activeRunId = runId,
                    activeRunStartedAtMs = startedMs,
                    activeRunPhase = "starting",
                    activeRunLastTool = null,
                    currentConversationTitle = if (cur.currentConversationId == null && cur.messages.isEmpty()) {
                        displayPrompt.take(28)
                    } else cur.currentConversationTitle,
                    messages = cur.messages + userMsg + streamingAssistant,
                )
            }
            refreshActiveRuns()
        }
    }

    fun abortCurrentRun() {
        val runId = _uiState.value.activeRunId ?: return
        abortRunById(runId)
    }

    fun abortRunById(runId: String) {
        client.abortRunWs(runId)
        _uiState.update { cur ->
            val isLocal = cur.activeRunId == runId
            cur.copy(
                activeRunId = if (isLocal) null else cur.activeRunId,
                activeRunStartedAtMs = if (isLocal) null else cur.activeRunStartedAtMs,
                activeRunPhase = if (isLocal) "" else cur.activeRunPhase,
                activeRunLastTool = if (isLocal) null else cur.activeRunLastTool,
                activeRuns = cur.activeRuns.filterNot { it.runId == runId },
                messages = cur.messages.map {
                    if (it.id == "stream-$runId") it.copy(isStreaming = false, status = "ABORTED") else it
                },
            )
        }
        showIslandNotice(
            title = "已停止当前任务",
            subtitle = "生成已中止",
            chipText = "已停止",
            tone = IslandNoticeTone.WARNING,
            pushToSystemIsland = true,
        )
        refreshActiveRuns()
    }

    fun refreshActiveRuns() {
        viewModelScope.launch {
            client.fetchActiveRuns().onSuccess { res ->
                _uiState.update { it.copy(activeRuns = res.runs) }
            }
        }
    }

    fun refreshQuota(userInitiated: Boolean = false) {
        if (_uiState.value.isRefreshingQuota) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshingQuota = true) }
            val startMs = System.currentTimeMillis()
            val result = client.fetchQuota(forceRefresh = true)
            if (userInitiated) {
                val elapsed = System.currentTimeMillis() - startMs
                if (elapsed < 600L) delay(600L - elapsed)
            }
            result.fold(
                onSuccess = { q ->
                    _uiState.update {
                        it.copy(
                            quotaSummary = q.copy(fetchedAtMs = q.fetchedAtMs ?: System.currentTimeMillis()),
                            isRefreshingQuota = false,
                        )
                    }
                    if (userInitiated) {
                        val primary = q.buckets.firstOrNull { it.status == "active" && it.windowType == "5h" }
                            ?: q.buckets.firstOrNull()
                        val sub = if (primary != null) {
                            "${primary.label} 剩余 ${String.format(java.util.Locale.US, "%.1f%%", primary.remainingPercent)}"
                        } else {
                            "暂未读取到采样数据"
                        }
                        showIslandNotice(
                            title = "额度数据已刷新",
                            subtitle = sub,
                            chipText = "已刷新",
                            tone = IslandNoticeTone.SYNC,
                            durationMs = 2400L,
                        )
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

    private fun handleStreamEvent(ev: StreamEvent) {
        when (ev.type) {
            "connected" -> {
                if (ev.activeRuns.isNotEmpty() || _uiState.value.activeRuns.isNotEmpty()) {
                    _uiState.update { it.copy(activeRuns = ev.activeRuns) }
                }
            }
            "init" -> {
                _uiState.update { cur ->
                    cur.copy(
                        currentConversationId = ev.conversationId ?: cur.currentConversationId,
                        activeRunPhase = if (cur.activeRunId == ev.runId) "thinking" else cur.activeRunPhase,
                    )
                }
                refreshActiveRuns()
            }
            "thought_delta" -> {
                val delta = ev.thought ?: return
                _uiState.update { cur ->
                    cur.copy(
                        activeRunPhase = if (cur.activeRunId == ev.runId) "thinking" else cur.activeRunPhase,
                        messages = cur.messages.map { m ->
                            if (m.id == "stream-${ev.runId}") {
                                m.copy(thought = (m.thought.orEmpty()) + delta)
                            } else m
                        },
                    )
                }
            }
            "text_delta" -> {
                val delta = ev.text ?: return
                _uiState.update { cur ->
                    cur.copy(
                        activeRunPhase = if (cur.activeRunId == ev.runId) "responding" else cur.activeRunPhase,
                        messages = cur.messages.map { m ->
                            if (m.id == "stream-${ev.runId}") {
                                m.copy(content = m.content + delta)
                            } else m
                        },
                    )
                }
            }
            "tool_step" -> {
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
                val convId = ev.conversationId ?: _uiState.value.currentConversationId
                if (!convId.isNullOrBlank()) {
                    refreshContextUsage(convId, userInitiated = false)
                }
            }
            "result" -> {
                val convId = ev.conversationId ?: _uiState.value.currentConversationId
                _uiState.update { cur ->
                    val isLocal = cur.activeRunId == ev.runId
                    cur.copy(
                        activeRunId = if (isLocal) null else cur.activeRunId,
                        activeRunStartedAtMs = if (isLocal) null else cur.activeRunStartedAtMs,
                        activeRunPhase = if (isLocal) "" else cur.activeRunPhase,
                        activeRunLastTool = if (isLocal) null else cur.activeRunLastTool,
                        currentConversationId = convId,
                        messages = cur.messages.map { m ->
                            if (m.id == "stream-${ev.runId}") {
                                m.copy(
                                    content = m.content.ifBlank { ev.text.orEmpty() },
                                    status = "DONE",
                                    isStreaming = false,
                                    tokens = ev.usage?.let {
                                        TokenUsage(it.inputTokens, it.outputTokens, it.cacheReadTokens)
                                    },
                                )
                            } else m
                        },
                    )
                }
                if (!isAppInForeground) {
                    showIslandNotice(
                        title = "回复已生成",
                        subtitle = _uiState.value.currentConversationTitle,
                        chipText = "已完成",
                        tone = IslandNoticeTone.SUCCESS,
                        durationMs = 4000L,
                        pushToSystemIsland = true,
                    )
                }
                refreshActiveRuns()
                refreshQuota(userInitiated = false)
                if (!convId.isNullOrBlank()) {
                    viewModelScope.launch {
                        client.fetchArtifacts(convId).onSuccess { res ->
                            _uiState.update { it.copy(artifacts = res.artifacts) }
                        }
                        refreshContextUsage(convId, userInitiated = false)
                        refreshConversations()
                    }
                }
            }
            "error" -> {
                _uiState.update { cur ->
                    val isLocal = cur.activeRunId == ev.runId
                    cur.copy(
                        activeRunId = if (isLocal) null else cur.activeRunId,
                        activeRunStartedAtMs = if (isLocal) null else cur.activeRunStartedAtMs,
                        activeRunPhase = if (isLocal) "" else cur.activeRunPhase,
                        activeRunLastTool = if (isLocal) null else cur.activeRunLastTool,
                        messages = cur.messages.map { m ->
                            if (m.id == "stream-${ev.runId}") {
                                m.copy(
                                    content = m.content.ifBlank { "执行出错：${ev.error ?: "Unknown error"}" },
                                    status = "ERROR",
                                    isStreaming = false,
                                )
                            } else m
                        },
                    )
                }
                refreshActiveRuns()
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
                _uiState.update { cur ->
                    val isLocal = cur.activeRunId == ev.runId
                    cur.copy(
                        activeRunId = if (isLocal) null else cur.activeRunId,
                        activeRunStartedAtMs = if (isLocal) null else cur.activeRunStartedAtMs,
                        activeRunPhase = if (isLocal) "" else cur.activeRunPhase,
                        activeRunLastTool = if (isLocal) null else cur.activeRunLastTool,
                        messages = cur.messages.map { m ->
                            if (m.id == "stream-${ev.runId}") m.copy(isStreaming = false, status = "ABORTED") else m
                        },
                    )
                }
                refreshActiveRuns()
            }
        }
    }

    fun openArtifact(artifact: ArtifactItem) {
        val convId = _uiState.value.currentConversationId ?: return
        viewModelScope.launch {
            client.fetchArtifactContent(convId, artifact.relativePath).fold(
                onSuccess = { res -> _uiState.update { it.copy(viewingArtifact = res) } },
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
        refreshConversations(query)
    }

    fun refreshConversations(query: String = _uiState.value.sessionSearchQuery) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingConversations = true) }
            client.fetchConversations(query = query).fold(
                onSuccess = { res ->
                    _uiState.update { it.copy(conversations = res.conversations, isLoadingConversations = false) }
                },
                onFailure = {
                    _uiState.update { it.copy(isLoadingConversations = false) }
                },
            )
        }
    }

    // ---------- Workspace & Git & Terminal ----------

    fun selectWorkspace(workspace: String) {
        _uiState.update { it.copy(selectedWorkspace = workspace, currentFilePath = "") }
        refreshWorkspaceFiles("")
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
                    _uiState.update { cur ->
                        val updatedStatus = cur.status?.copy(
                            workspaces = res.workspaces,
                            settings = cur.status.settings.copy(trustedWorkspaces = res.workspaces),
                        )
                        cur.copy(
                            status = updatedStatus,
                            selectedWorkspace = res.workspace,
                            currentFilePath = "",
                            showDirectoryPicker = false,
                            pendingTrustWorkspacePath = null,
                            pendingTrustAlreadyTrusted = false,
                            isTrustingWorkspace = false,
                            hostDirError = null,
                        )
                    }
                    refreshWorkspaceFiles("")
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

    fun refreshWorkspaceFiles(relPath: String = _uiState.value.currentFilePath) {
        val ws = _uiState.value.selectedWorkspace
        if (ws.isBlank()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingFiles = true, currentFilePath = relPath) }
            client.fetchWorkspaceFiles(ws, relPath).fold(
                onSuccess = { res ->
                    _uiState.update { it.copy(fileEntries = res.entries, isLoadingFiles = false) }
                },
                onFailure = {
                    _uiState.update { it.copy(isLoadingFiles = false) }
                },
            )
        }
    }

    fun openWorkspaceFile(entry: FileEntry) {
        if (entry.isDirectory) {
            refreshWorkspaceFiles(entry.relativePath)
            return
        }
        val ws = _uiState.value.selectedWorkspace
        viewModelScope.launch {
            client.fetchWorkspaceFileContent(ws, entry.relativePath).fold(
                onSuccess = { res -> _uiState.update { it.copy(viewingFile = res) } },
                onFailure = {
                    showIslandNotice(
                        title = "无法打开文件",
                        subtitle = it.message.orEmpty(),
                        chipText = "失败",
                        tone = IslandNoticeTone.ERROR,
                    )
                },
            )
        }
    }

    fun closeWorkspaceFile() {
        _uiState.update { it.copy(viewingFile = null) }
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
            _uiState.update { it.copy(isRunningTerminal = true, lastTerminalCommand = clean) }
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

    // ---------- Control Hub (Models, Policy, MCP, Plugins, Skills, Theme) ----------

    fun refreshControlHub() {
        viewModelScope.launch {
            coroutineScope {
                val statusDef = async { client.fetchStatus() }
                val quotaDef = async { client.fetchQuota(forceRefresh = true) }
                val mcpDef = async { client.fetchMcpServers() }
                val pluginsDef = async { client.fetchPlugins() }
                val skillsDef = async { client.fetchSkills() }

                statusDef.await().onSuccess { st ->
                    _uiState.update {
                        it.copy(
                            status = st,
                            quotaSummary = st.quota ?: it.quotaSummary,
                            activeRuns = st.activeRuns,
                        )
                    }
                }
                quotaDef.await().onSuccess { q -> _uiState.update { it.copy(quotaSummary = q) } }
                mcpDef.await().onSuccess { res -> _uiState.update { it.copy(mcpServers = res.servers) } }
                pluginsDef.await().onSuccess { res -> _uiState.update { it.copy(plugins = res.plugins) } }
                skillsDef.await().onSuccess { res -> _uiState.update { it.copy(skills = res.skills) } }
            }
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
        viewModelScope.launch {
            client.fetchSkillContent(skill.name).fold(
                onSuccess = { res -> _uiState.update { it.copy(viewingSkill = res) } },
                onFailure = {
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
        _uiState.update { it.copy(viewingSkill = null) }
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

    override fun onCleared() {
        client.disconnectWebSocket()
        super.onCleared()
    }
}

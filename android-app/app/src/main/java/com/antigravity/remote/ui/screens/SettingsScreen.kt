package com.antigravity.remote.ui.screens

import android.content.ClipData
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.antigravity.remote.BuildConfig
import com.antigravity.remote.data.EmbeddedTailscaleBackendState
import com.antigravity.remote.data.SkillItem
import com.antigravity.remote.data.TailscaleProviderMode
import com.antigravity.remote.data.TransportChannel
import com.antigravity.remote.service.ActiveSessionIslandService
import com.antigravity.remote.ui.MainUiState
import com.antigravity.remote.ui.SettingsSubPage
import com.antigravity.remote.ui.components.AntigravitySparkle
import com.antigravity.remote.ui.components.ConnectionStatusPill
import com.antigravity.remote.ui.components.GoogleSectionCard
import com.antigravity.remote.ui.components.QuotaDetailSheet
import com.antigravity.remote.ui.components.SectionHeader
import com.antigravity.remote.ui.components.SpinningRefreshIcon
import com.antigravity.remote.ui.components.TailscaleProviderControlPanel
import com.antigravity.remote.ui.components.TonalSegmentedControl
import com.antigravity.remote.ui.components.TonalTextField
import com.antigravity.remote.ui.components.expressiveGroupShape
import com.antigravity.remote.ui.components.selectPrimaryQuotaBucket
import com.antigravity.remote.ui.theme.AppSurfaces
import com.antigravity.remote.ui.theme.GeminiAmber
import com.antigravity.remote.ui.theme.ThemeMode
import kotlinx.coroutines.launch
import java.util.Locale

private data class PolicyOption(
    val id: String,
    val label: String,
    val description: String,
)

private val AGENT_MODE_OPTIONS = listOf(
    PolicyOption(
        id = "accept-edits",
        label = "Accept Edits · 自动应用编辑",
        description = "自动执行文件编辑，高危终端命令前请求确认",
    ),
    PolicyOption(
        id = "auto",
        label = "Auto · 全自动执行",
        description = "自主规划并连续执行工具调用与代码修改",
    ),
    PolicyOption(
        id = "plan",
        label = "Plan · 仅规划方案",
        description = "先输出完整方案，经确认后再开始修改",
    ),
)

private val TOOL_PERMISSION_OPTIONS = listOf(
    PolicyOption(
        id = "always-proceed",
        label = "自动放行 (always-proceed)",
        description = "自动批准所有工具调用，无需人工拦截",
    ),
    PolicyOption(
        id = "proceed-in-sandbox",
        label = "沙箱放行 (proceed-in-sandbox)",
        description = "沙箱内操作自动放行，越界操作需确认",
    ),
    PolicyOption(
        id = "request-review",
        label = "逐项确认 (request-review)",
        description = "每次敏感工具或命令执行前请求审批",
    ),
    PolicyOption(
        id = "strict",
        label = "严格模式 (strict)",
        description = "最小权限模式，严格限制写入与终端执行",
    ),
)

@Composable
fun SettingsScreen(
    state: MainUiState,
    onOpenDrawer: () -> Unit,
    onOpenSubPage: (SettingsSubPage) -> Unit,
    onCloseSubPage: () -> Unit,
    onRefresh: () -> Unit,
    onRefreshQuota: () -> Unit,
    onOpenHostManager: () -> Unit,
    onSelectTransportChannel: (TransportChannel) -> Unit,
    onSelectTailscaleProviderMode: (TailscaleProviderMode) -> Unit,
    onStartEmbeddedTailscale: (String?) -> Unit,
    onStopEmbeddedTailscale: () -> Unit,
    onLogoutEmbeddedTailscale: () -> Unit,
    onStartEmbeddedTailscaleLogin: () -> Unit,
    onSaveEmbeddedTailscaleConfig: (String, String, String) -> Unit,
    onOpenExternalTailscaleApp: () -> Unit,
    onStartCloudflared: (String?, String?, String?, String?) -> Unit,
    onStopCloudflared: () -> Unit,
    onUpdateCloudflaredConfig: (String, String?, String?, String) -> Unit,
    onSelectMode: (String) -> Unit,
    onUpdateToolPermission: (String) -> Unit,
    onToggleMcp: (String, Boolean) -> Unit,
    onAddMcp: (String, String, String) -> Unit,
    onRemoveMcp: (String) -> Unit,
    onTogglePlugin: (String, Boolean) -> Unit,
    onOpenSkill: (SkillItem) -> Unit,
    onCloseSkill: () -> Unit,
    onInvokeSkillInChat: (String) -> Unit,
    onSetThemeMode: (ThemeMode) -> Unit,
    onSetDynamicColor: (Boolean) -> Unit,
    onSetCollapseToolCalls: (Boolean) -> Unit,
    onSetDynamicIslandEnabled: (Boolean) -> Unit,
    onSetKeepConnectedInBackground: (Boolean) -> Unit,
    onTestSystemIsland: () -> Unit,
    onCheckAppUpdate: () -> Unit,
    onDownloadAndInstallUpdate: () -> Unit,
    onCancelAppUpdateDownload: () -> Unit,
    onInstallDownloadedUpdate: () -> Unit,
    onOpenInstallPermission: () -> Unit,
    mainScrollState: ScrollState = rememberScrollState(),
) {
    BackHandler(enabled = state.settingsSubPage != SettingsSubPage.MAIN) {
        onCloseSubPage()
    }

    AnimatedContent(
        targetState = state.settingsSubPage,
        transitionSpec = {
            val enteringDetail = targetState != SettingsSubPage.MAIN
            if (enteringDetail) {
                (slideInHorizontally { it / 4 } + fadeIn()) togetherWith
                    (slideOutHorizontally { -it / 6 } + fadeOut())
            } else {
                (slideInHorizontally { -it / 4 } + fadeIn()) togetherWith
                    (slideOutHorizontally { it / 6 } + fadeOut())
            }
        },
        label = "settingsSubPage",
    ) { subPage ->
        when (subPage) {
            SettingsSubPage.MAIN -> SettingsMainContent(
                state = state,
                scrollState = mainScrollState,
                onOpenDrawer = onOpenDrawer,
                onOpenSubPage = onOpenSubPage,
                onRefresh = onRefresh,
                onRefreshQuota = onRefreshQuota,
                onOpenHostManager = onOpenHostManager,
                onSelectTransportChannel = onSelectTransportChannel,
                onSelectTailscaleProviderMode = onSelectTailscaleProviderMode,
                onStartEmbeddedTailscale = onStartEmbeddedTailscale,
                onStopEmbeddedTailscale = onStopEmbeddedTailscale,
                onLogoutEmbeddedTailscale = onLogoutEmbeddedTailscale,
                onStartEmbeddedTailscaleLogin = onStartEmbeddedTailscaleLogin,
                onSaveEmbeddedTailscaleConfig = onSaveEmbeddedTailscaleConfig,
                onOpenExternalTailscaleApp = onOpenExternalTailscaleApp,
                onStartCloudflared = onStartCloudflared,
                onStopCloudflared = onStopCloudflared,
                onUpdateCloudflaredConfig = onUpdateCloudflaredConfig,
                onSelectMode = onSelectMode,
                onUpdateToolPermission = onUpdateToolPermission,
                onSetThemeMode = onSetThemeMode,
                onSetDynamicColor = onSetDynamicColor,
                onSetCollapseToolCalls = onSetCollapseToolCalls,
                onSetDynamicIslandEnabled = onSetDynamicIslandEnabled,
                onSetKeepConnectedInBackground = onSetKeepConnectedInBackground,
                onTestSystemIsland = onTestSystemIsland,
            )

            SettingsSubPage.MCP -> McpServersScreen(
                servers = state.mcpServers,
                onBack = onCloseSubPage,
                onRefresh = onRefresh,
                onToggleMcp = onToggleMcp,
                onAddMcp = onAddMcp,
                onRemoveMcp = onRemoveMcp,
            )

            SettingsSubPage.PLUGINS -> PluginsScreen(
                plugins = state.plugins,
                onBack = onCloseSubPage,
                onRefresh = onRefresh,
                onTogglePlugin = onTogglePlugin,
            )

            SettingsSubPage.SKILLS -> SkillsScreen(
                skills = state.skills,
                viewingSkillItem = state.viewingSkillItem,
                viewingSkillContent = state.viewingSkill,
                isLoadingSkillContent = state.isLoadingSkillContent,
                onBack = onCloseSubPage,
                onRefresh = onRefresh,
                onOpenSkill = onOpenSkill,
                onCloseSkill = onCloseSkill,
                onInvokeSkillInChat = onInvokeSkillInChat,
            )

            SettingsSubPage.ABOUT -> AboutScreen(
                updateState = state.appUpdate,
                agyVersion = state.status?.agyVersion,
                onBack = onCloseSubPage,
                onCheckUpdate = onCheckAppUpdate,
                onDownloadAndInstall = onDownloadAndInstallUpdate,
                onCancelDownload = onCancelAppUpdateDownload,
                onInstallDownloaded = onInstallDownloadedUpdate,
                onOpenInstallPermission = onOpenInstallPermission,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SettingsMainContent(
    state: MainUiState,
    scrollState: ScrollState,
    onOpenDrawer: () -> Unit,
    onOpenSubPage: (SettingsSubPage) -> Unit,
    onRefresh: () -> Unit,
    onRefreshQuota: () -> Unit,
    onOpenHostManager: () -> Unit,
    onSelectTransportChannel: (TransportChannel) -> Unit,
    onSelectTailscaleProviderMode: (TailscaleProviderMode) -> Unit,
    onStartEmbeddedTailscale: (String?) -> Unit,
    onStopEmbeddedTailscale: () -> Unit,
    onLogoutEmbeddedTailscale: () -> Unit,
    onStartEmbeddedTailscaleLogin: () -> Unit,
    onSaveEmbeddedTailscaleConfig: (String, String, String) -> Unit,
    onOpenExternalTailscaleApp: () -> Unit,
    onStartCloudflared: (String?, String?, String?, String?) -> Unit,
    onStopCloudflared: () -> Unit,
    onUpdateCloudflaredConfig: (String, String?, String?, String) -> Unit,
    onSelectMode: (String) -> Unit,
    onUpdateToolPermission: (String) -> Unit,
    onSetThemeMode: (ThemeMode) -> Unit,
    onSetDynamicColor: (Boolean) -> Unit,
    onSetCollapseToolCalls: (Boolean) -> Unit,
    onSetDynamicIslandEnabled: (Boolean) -> Unit,
    onSetKeepConnectedInBackground: (Boolean) -> Unit,
    onTestSystemIsland: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val pageBg = AppSurfaces.pageBackground()

    var showTunnelConfigDialog by remember { mutableStateOf(false) }
    var showConfirmStopTunnelDialog by remember { mutableStateOf(false) }
    var showQuotaSheet by remember { mutableStateOf(false) }
    var copiedTunnelUrl by remember(state.status?.cloudflared?.publicUrl) { mutableStateOf(false) }
    var expandTailscaleProvider by remember { mutableStateOf(false) }
    var expandTunnelDetails by remember { mutableStateOf(false) }
    var expandPeers by remember { mutableStateOf(false) }

    val ts = state.status?.tailscale
    val cf = state.status?.cloudflared
    val activeHost = state.prefs.activeHost
    val activeChannel = state.activeChannel
    val displayPeers = remember(ts?.peers, state.embeddedTailscale.peers) {
        ts?.peers?.takeIf { it.isNotEmpty() } ?: state.embeddedTailscale.peers
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBg),
    ) {
        TopAppBar(
            navigationIcon = {
                IconButton(onClick = onOpenDrawer) {
                    Icon(Icons.Rounded.Menu, contentDescription = "打开侧边栏")
                }
            },
            title = { Text("设置", fontWeight = FontWeight.SemiBold) },
            actions = {
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新配置与状态")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = pageBg),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // ── 1. 连接与主机 ──────────────────────────────────────────────────
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(
                    title = "连接与主机",
                    trailing = {
                        TextButton(
                            onClick = onOpenHostManager,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("切换主机", style = MaterialTheme.typography.labelLarge)
                        }
                    },
                )

                val hasPeers = displayPeers.isNotEmpty()
                val connectionGroupCount = if (hasPeers) 5 else 4

                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    // 1.1 Active Host + Channel Switcher
                    Surface(
                        shape = expressiveGroupShape(0, connectionGroupCount),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(44.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            if (activeChannel == TransportChannel.CLOUDFLARED) {
                                                Icons.Rounded.CloudQueue
                                            } else {
                                                Icons.Rounded.Hub
                                            },
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = state.status?.hostName ?: activeHost?.name ?: "未连接主机",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (activeChannel != null) {
                                            Surface(
                                                shape = CircleShape,
                                                color = if (activeChannel == TransportChannel.CLOUDFLARED) {
                                                    MaterialTheme.colorScheme.tertiaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.secondaryContainer
                                                },
                                            ) {
                                                Text(
                                                    text = if (activeChannel == TransportChannel.CLOUDFLARED) "Cloudflared" else "Tailscale",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = if (activeChannel == TransportChannel.CLOUDFLARED) {
                                                        MaterialTheme.colorScheme.onTertiaryContainer
                                                    } else {
                                                        MaterialTheme.colorScheme.onSecondaryContainer
                                                    },
                                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                    }
                                    val activeAddr = when (activeChannel) {
                                        TransportChannel.CLOUDFLARED -> cf?.publicUrl ?: activeHost?.normalizedTunnelUrl ?: "—"
                                        else -> ts?.selfIp ?: activeHost?.host?.ifBlank { activeHost.normalizedTunnelUrl } ?: "—"
                                    }
                                    Text(
                                        text = "$activeAddr · agy v${state.status?.agyVersion ?: "—"}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                ConnectionStatusPill(
                                    state = state.wsState,
                                    latencyMs = state.latencyMs,
                                    onClick = onRefresh,
                                )
                            }

                            if (activeHost != null) {
                                val hasDirect = activeHost.hasDirectChannel || !ts?.selfIp.isNullOrBlank()
                                val hasTunnel = activeHost.hasTunnelChannel || !cf?.publicUrl.isNullOrBlank()
                                val channels = listOf(
                                    TransportChannel.AUTO,
                                    TransportChannel.TAILSCALE,
                                    TransportChannel.CLOUDFLARED,
                                )
                                TonalSegmentedControl(
                                    options = listOf("自动", "Tailscale", "Cloudflared"),
                                    selectedIndex = channels.indexOf(activeHost.preferredChannel).coerceAtLeast(0),
                                    enabledFlags = listOf(
                                        !state.isConnecting,
                                        !state.isConnecting && hasDirect,
                                        !state.isConnecting && hasTunnel,
                                    ),
                                    onSelect = { idx -> onSelectTransportChannel(channels[idx]) },
                                )
                            }
                        }
                    }

                    // 1.2 Tailscale Provider Mode Row (External App vs Embedded tsnet)
                    val isEmbeddedTs = state.prefs.tailscaleProviderMode == TailscaleProviderMode.EMBEDDED
                    val embTs = state.embeddedTailscale
                    val tsProviderBadgeText = if (isEmbeddedTs) {
                        when (embTs.backendState) {
                            EmbeddedTailscaleBackendState.RUNNING -> "内嵌已连"
                            EmbeddedTailscaleBackendState.NEEDS_LOGIN -> "待登录"
                            EmbeddedTailscaleBackendState.STARTING -> "启动中"
                            EmbeddedTailscaleBackendState.ERROR -> "异常"
                            EmbeddedTailscaleBackendState.STOPPED -> "未启动"
                        }
                    } else {
                        if (state.externalTailscaleAppInstalled) "独立 App" else "系统路由"
                    }
                    Surface(
                        shape = expressiveGroupShape(1, connectionGroupCount),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { expandTailscaleProvider = !expandTailscaleProvider }
                                    .padding(horizontal = 16.dp, vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                SettingsIconTile(
                                    icon = if (isEmbeddedTs) Icons.Rounded.VpnLock else Icons.Rounded.Hub,
                                    containerColor = if (isEmbeddedTs && embTs.isRunning) {
                                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.75f)
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                                    },
                                    contentColor = if (isEmbeddedTs && embTs.isRunning) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    },
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "Tailscale 客户端模式",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = if (isEmbeddedTs) {
                                            embTs.selfIp?.let { "内嵌节点 · $it" }
                                                ?: embTs.lastError
                                                ?: "应用内嵌用户态 Tailscale（免 VPN 冲突）"
                                        } else {
                                            if (state.externalTailscaleAppInstalled) {
                                                "独立 Tailscale App · 系统路由"
                                            } else {
                                                "独立 App 模式 · 可切换为内嵌免装使用"
                                            }
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isEmbeddedTs && !embTs.lastError.isNullOrBlank()) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Surface(
                                    shape = CircleShape,
                                    color = when {
                                        isEmbeddedTs && embTs.isRunning -> MaterialTheme.colorScheme.tertiaryContainer
                                        isEmbeddedTs && embTs.backendState == EmbeddedTailscaleBackendState.ERROR ->
                                            MaterialTheme.colorScheme.errorContainer
                                        isEmbeddedTs && (embTs.needsLogin || embTs.isStarting) ->
                                            MaterialTheme.colorScheme.primaryContainer
                                        else -> AppSurfaces.nestedContainer()
                                    },
                                ) {
                                    Text(
                                        text = tsProviderBadgeText,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = when {
                                            isEmbeddedTs && embTs.isRunning -> MaterialTheme.colorScheme.onTertiaryContainer
                                            isEmbeddedTs && embTs.backendState == EmbeddedTailscaleBackendState.ERROR ->
                                                MaterialTheme.colorScheme.onErrorContainer
                                            isEmbeddedTs && (embTs.needsLogin || embTs.isStarting) ->
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                                Spacer(Modifier.width(4.dp))
                                Icon(
                                    if (expandTailscaleProvider) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            }

                            AnimatedVisibility(visible = expandTailscaleProvider) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                ) {
                                    TailscaleProviderControlPanel(
                                        providerMode = state.prefs.tailscaleProviderMode,
                                        embeddedStatus = state.embeddedTailscale,
                                        externalAppInstalled = state.externalTailscaleAppInstalled,
                                        controlUrl = state.prefs.embeddedTailscaleControlUrl,
                                        hostname = state.prefs.embeddedTailscaleHostname,
                                        onSelectProviderMode = onSelectTailscaleProviderMode,
                                        onStartEmbedded = onStartEmbeddedTailscale,
                                        onStopEmbedded = onStopEmbeddedTailscale,
                                        onLogoutEmbedded = onLogoutEmbeddedTailscale,
                                        onStartInteractiveLogin = onStartEmbeddedTailscaleLogin,
                                        onSaveEmbeddedConfig = onSaveEmbeddedTailscaleConfig,
                                        onOpenExternalTailscaleApp = onOpenExternalTailscaleApp,
                                    )
                                }
                            }
                        }
                    }

                    // 1.3 Cloudflared Tunnel Compact Row (expandable)
                    val cfBadgeText = when (cf?.state) {
                        "connected" -> "已连接 (${cf.connections}路)"
                        "external" -> "外部隧道"
                        "connecting" -> "握手中"
                        "starting" -> "启动中"
                        "error" -> "异常"
                        "unavailable" -> "未安装"
                        else -> "未开启"
                    }
                    Surface(
                        shape = expressiveGroupShape(2, connectionGroupCount),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { expandTunnelDetails = !expandTunnelDetails }
                                    .padding(horizontal = 16.dp, vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                SettingsIconTile(
                                    icon = Icons.Rounded.CloudQueue,
                                    containerColor = if (cf?.state == "connected" || cf?.state == "external") {
                                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.75f)
                                    } else {
                                        AppSurfaces.nestedContainer()
                                    },
                                    contentColor = if (cf?.state == "connected" || cf?.state == "external") {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "Cloudflared 公网隧道",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = cf?.publicUrl?.takeIf { it.isNotBlank() }
                                            ?: cf?.lastError?.takeIf { it.isNotBlank() }
                                            ?: if (cf != null) "模式 ${cf.mode} · 协议 ${cf.protocol}" else "点击展开管理隧道",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (!cf?.lastError.isNullOrBlank()) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Surface(
                                    shape = CircleShape,
                                    color = when (cf?.state) {
                                        "connected", "external" -> MaterialTheme.colorScheme.tertiaryContainer
                                        "error", "unavailable" -> MaterialTheme.colorScheme.errorContainer
                                        "connecting", "starting" -> MaterialTheme.colorScheme.primaryContainer
                                        else -> AppSurfaces.nestedContainer()
                                    },
                                ) {
                                    Text(
                                        text = cfBadgeText,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = when (cf?.state) {
                                            "connected", "external" -> MaterialTheme.colorScheme.onTertiaryContainer
                                            "error", "unavailable" -> MaterialTheme.colorScheme.onErrorContainer
                                            "connecting", "starting" -> MaterialTheme.colorScheme.onPrimaryContainer
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                                Spacer(Modifier.width(4.dp))
                                Icon(
                                    if (expandTunnelDetails) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            }

                            AnimatedVisibility(visible = expandTunnelDetails) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    val tunnelUrl = cf?.publicUrl
                                    if (!tunnelUrl.isNullOrBlank()) {
                                        Surface(
                                            shape = RoundedCornerShape(14.dp),
                                            color = AppSurfaces.nestedContainer(),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = tunnelUrl,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                IconButton(
                                                    onClick = {
                                                        scope.launch {
                                                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, tunnelUrl)))
                                                            copiedTunnelUrl = true
                                                        }
                                                    },
                                                    modifier = Modifier.size(28.dp),
                                                ) {
                                                    Icon(
                                                        if (copiedTunnelUrl) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                                        contentDescription = "复制隧道地址",
                                                        tint = MaterialTheme.colorScheme.primary,
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    if (cf?.installed == false && cf.mode != "external") {
                                        Text(
                                            text = "电脑端未检测到 cloudflared，可在电脑运行 npm run cloudflared:install 或访问 /pair 页面一键安装",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }

                                    AdaptiveActionRow(modifier = Modifier.fillMaxWidth()) {
                                        FilledTonalButton(
                                            onClick = { onStartCloudflared(null, null, null, null) },
                                            enabled = !state.isUpdatingTunnel && (cf?.installed == true || cf?.mode == "external"),
                                            shape = CircleShape,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                            modifier = Modifier.heightIn(min = 36.dp),
                                        ) {
                                            if (state.isUpdatingTunnel) {
                                                CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                                            } else {
                                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(15.dp))
                                            }
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                if (cf?.running == true) "重启隧道" else "开启隧道",
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }

                                        if (cf?.running == true || cf?.enabled == true) {
                                            FilledTonalButton(
                                                onClick = {
                                                    if (activeChannel == TransportChannel.CLOUDFLARED) {
                                                        showConfirmStopTunnelDialog = true
                                                    } else {
                                                        onStopCloudflared()
                                                    }
                                                },
                                                enabled = !state.isUpdatingTunnel,
                                                shape = CircleShape,
                                                colors = ButtonDefaults.filledTonalButtonColors(
                                                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                                ),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                                modifier = Modifier.heightIn(min = 36.dp),
                                            ) {
                                                Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(15.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text("停止", style = MaterialTheme.typography.labelMedium)
                                            }
                                        }

                                        FilledTonalButton(
                                            onClick = { showTunnelConfigDialog = true },
                                            enabled = !state.isUpdatingTunnel,
                                            shape = CircleShape,
                                            colors = ButtonDefaults.filledTonalButtonColors(
                                                containerColor = AppSurfaces.pillContainer(),
                                                contentColor = MaterialTheme.colorScheme.onSurface,
                                            ),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                            modifier = Modifier.heightIn(min = 36.dp),
                                        ) {
                                            Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(15.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("配置", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 1.4 Tailnet Peers (from PC Bridge or Embedded Tailscale when available)
                    if (displayPeers.isNotEmpty()) {
                        Surface(
                            shape = expressiveGroupShape(3, connectionGroupCount),
                            color = AppSurfaces.cardContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { expandPeers = !expandPeers }
                                        .padding(horizontal = 16.dp, vertical = 13.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    SettingsIconTile(
                                        icon = Icons.Rounded.Devices,
                                        containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Tailnet 节点", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            text = "${displayPeers.count { it.online }} / ${displayPeers.size} 台设备在线",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Icon(
                                        if (expandPeers) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                AnimatedVisibility(visible = expandPeers) {
                                    Column(
                                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        val isFromPc = !ts?.peers.isNullOrEmpty()
                                        displayPeers.forEach { peer ->
                                            Surface(
                                                shape = RoundedCornerShape(12.dp),
                                                color = AppSurfaces.nestedContainer(),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(8.dp)
                                                            .clip(CircleShape)
                                                            .background(
                                                                if (peer.online) MaterialTheme.colorScheme.tertiary
                                                                else MaterialTheme.colorScheme.outlineVariant,
                                                            ),
                                                    )
                                                    Spacer(Modifier.width(10.dp))
                                                    val selfSuffix = if (peer.isSelf) {
                                                        if (isFromPc) " (当前 PC)" else " (本机内嵌)"
                                                    } else ""
                                                    Text(
                                                        text = peer.hostName + selfSuffix,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        fontWeight = if (peer.isSelf) FontWeight.SemiBold else FontWeight.Normal,
                                                        modifier = Modifier.weight(1f),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Spacer(Modifier.width(8.dp))
                                                    Text(
                                                        text = "${peer.os} · ${peer.tailscaleIPs.firstOrNull().orEmpty()}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 1.4 Account Quota Summary Row (opens full QuotaDetailSheet)
                    val primaryBucket = remember(state.quotaSummary, state.selectedModel) {
                        selectPrimaryQuotaBucket(state.quotaSummary, state.selectedModel)
                    }
                    val quotaPct = primaryBucket?.remainingPercent?.toFloat()
                    val quotaAccent = when {
                        quotaPct == null -> MaterialTheme.colorScheme.onSurfaceVariant
                        quotaPct <= 15f -> MaterialTheme.colorScheme.error
                        quotaPct <= 40f -> GeminiAmber
                        else -> MaterialTheme.colorScheme.tertiary
                    }
                    Surface(
                        onClick = { showQuotaSheet = true },
                        shape = expressiveGroupShape(connectionGroupCount - 1, connectionGroupCount),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SettingsIconTile(
                                icon = Icons.Rounded.Bolt,
                                containerColor = quotaAccent.copy(alpha = 0.14f),
                                contentColor = quotaAccent,
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "账户额度与重置时间",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = when {
                                        !state.quotaSummary?.accountEmail.isNullOrBlank() ->
                                            state.quotaSummary.accountEmail
                                        primaryBucket != null -> primaryBucket.label
                                        else -> "点击查看各模型池剩余额度与重置倒计时"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (quotaPct != null) {
                                Surface(
                                    shape = CircleShape,
                                    color = quotaAccent.copy(alpha = 0.14f),
                                ) {
                                    Text(
                                        text = "${String.format(Locale.US, "%.0f", quotaPct)}%",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = quotaAccent,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                                    )
                                }
                                Spacer(Modifier.width(4.dp))
                            }
                            IconButton(
                                onClick = onRefreshQuota,
                                enabled = !state.isRefreshingQuota,
                                modifier = Modifier.size(32.dp),
                            ) {
                                SpinningRefreshIcon(
                                    isRefreshing = state.isRefreshingQuota,
                                    contentDescription = "刷新额度",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            Icon(
                                Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }

            // ── 2. Agent 权限与策略 (Dropdown Selectors) ───────────────────────
            GoogleSectionCard(title = "Agent 权限与策略") {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    PolicyDropdownSelector(
                        title = "默认执行模式",
                        icon = Icons.Rounded.SmartToy,
                        options = AGENT_MODE_OPTIONS,
                        selectedId = state.selectedMode,
                        onSelect = onSelectMode,
                    )

                    val curPolicy = state.status?.settings?.toolPermission ?: "always-proceed"
                    PolicyDropdownSelector(
                        title = "工具审批策略 (settings.json)",
                        icon = Icons.Rounded.VerifiedUser,
                        options = TOOL_PERMISSION_OPTIONS,
                        selectedId = curPolicy,
                        onSelect = onUpdateToolPermission,
                    )
                }
            }

            // ── 3. 扩展与能力 (Separate Detail Pages) ──────────────────────────
            val enabledMcp = remember(state.mcpServers) { state.mcpServers.count { it.enabled } }
            val enabledPlugins = remember(state.plugins) { state.plugins.count { it.enabled } }
            val userSkills = remember(state.skills) { state.skills.count { it.source != "builtin" } }
            val builtinSkills = state.skills.size - userSkills

            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(title = "扩展与能力")
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    SettingsNavRow(
                        icon = Icons.Rounded.Dns,
                        title = "MCP 服务器",
                        subtitle = if (state.mcpServers.isEmpty()) {
                            "尚未配置服务，点击添加或管理"
                        } else {
                            "已启用 $enabledMcp / 共 ${state.mcpServers.size} 个服务"
                        },
                        badgeText = "${state.mcpServers.size}",
                        shape = expressiveGroupShape(0, 3),
                        onClick = { onOpenSubPage(SettingsSubPage.MCP) },
                    )
                    SettingsNavRow(
                        icon = Icons.Rounded.Extension,
                        title = "已安装插件",
                        subtitle = if (state.plugins.isEmpty()) {
                            "尚未安装 Antigravity 插件"
                        } else {
                            "已启用 $enabledPlugins / 共 ${state.plugins.size} 个插件"
                        },
                        badgeText = "${state.plugins.size}",
                        shape = expressiveGroupShape(1, 3),
                        onClick = { onOpenSubPage(SettingsSubPage.PLUGINS) },
                    )
                    SettingsNavRow(
                        icon = Icons.Rounded.AutoFixHigh,
                        title = "Skills 技能库",
                        subtitle = if (state.skills.isEmpty()) {
                            "暂无可用技能"
                        } else {
                            "用户 $userSkills · 内置 $builtinSkills"
                        },
                        badgeText = "${state.skills.size}",
                        shape = expressiveGroupShape(2, 3),
                        onClick = { onOpenSubPage(SettingsSubPage.SKILLS) },
                    )
                }
            }

            // ── 4. 交互与后台保活 ──────────────────────────────────────────────
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(title = "交互与后台保活")
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    // 4.1 Background Keep-Alive
                    Surface(
                        shape = expressiveGroupShape(0, 3),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                SettingsIconTile(
                                    icon = Icons.Rounded.Sync,
                                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("后台保持实时连接", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        "退到后台也保持 WebSocket 在线同步；关闭则省电待机，切回前台自动秒连",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Switch(
                                    checked = state.prefs.keepConnectedInBackground,
                                    onCheckedChange = onSetKeepConnectedInBackground,
                                )
                            }

                            if (state.prefs.keepConnectedInBackground && !state.islandDiagnostics.isIgnoringBatteryOpt) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            Icons.Rounded.BatterySaver,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = "建议关闭电池优化，防止系统冻结后台实时连接",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(
                                            onClick = { ActiveSessionIslandService.openBatteryOptimizationSettings(context) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text("去设置", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 4.2 Dynamic Island / Live Activity
                    val diag = state.islandDiagnostics
                    val usingSystemIsland = state.shouldUseSystemIsland
                    Surface(
                        shape = expressiveGroupShape(1, 3),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                SettingsIconTile(
                                    icon = Icons.Rounded.AutoAwesome,
                                    containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("灵动岛 / 实时活动", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        "优先使用系统原生实时活动 / 流体云，不支持时自动降级为软件灵动岛",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Switch(
                                    checked = state.prefs.dynamicIslandEnabled,
                                    onCheckedChange = onSetDynamicIslandEnabled,
                                )
                            }

                            AnimatedVisibility(visible = state.prefs.dynamicIslandEnabled) {
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = AppSurfaces.nestedContainer(),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.Top,
                                        ) {
                                            Icon(
                                                if (diag.isSystemIslandReady) Icons.Rounded.Verified else Icons.Rounded.AutoAwesome,
                                                contentDescription = null,
                                                tint = if (diag.isSystemIslandReady) {
                                                    MaterialTheme.colorScheme.tertiary
                                                } else {
                                                    MaterialTheme.colorScheme.primary
                                                },
                                                modifier = Modifier
                                                    .padding(top = 2.dp)
                                                    .size(17.dp),
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                FlowRow(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                                    itemVerticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Text(
                                                        text = diag.romLabel.ifBlank { "Android ${Build.VERSION.RELEASE}" },
                                                        style = MaterialTheme.typography.labelLarge,
                                                        fontWeight = FontWeight.SemiBold,
                                                    )
                                                    Surface(
                                                        shape = CircleShape,
                                                        color = if (usingSystemIsland) {
                                                            MaterialTheme.colorScheme.tertiaryContainer
                                                        } else {
                                                            MaterialTheme.colorScheme.secondaryContainer
                                                        },
                                                    ) {
                                                        Text(
                                                            text = if (usingSystemIsland) "系统灵动岛" else "软件灵动岛",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            fontWeight = FontWeight.SemiBold,
                                                            color = if (usingSystemIsland) {
                                                                MaterialTheme.colorScheme.onTertiaryContainer
                                                            } else {
                                                                MaterialTheme.colorScheme.onSecondaryContainer
                                                            },
                                                            maxLines = 1,
                                                            softWrap = false,
                                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                                        )
                                                    }
                                                }
                                                val statusDesc = when {
                                                    diag.isSystemIslandReady ->
                                                        "已启用系统原生实时活动 / 流体云，应用内软件灵动岛已自动关闭"
                                                    diag.supportsNativeLiveUpdates && !diag.notificationsEnabled ->
                                                        "系统支持原生灵动岛，但尚未授予通知权限；当前已自动降级为软件灵动岛"
                                                    diag.supportsNativeLiveUpdates && (!diag.canPostPromoted || !diag.islandChannelEnabled) ->
                                                        "系统支持原生灵动岛，需在系统「实时活动 / 流体云」中开启权限"
                                                    diag.isColorOs ->
                                                        "当前为 Android ${Build.VERSION.RELEASE}，系统未开放原生灵动岛 API，已自动采用软件灵动岛"
                                                    else ->
                                                        "当前系统（Android ${Build.VERSION.RELEASE}）不支持原生灵动岛 API，已自动采用软件灵动岛"
                                                }
                                                Text(
                                                    text = statusDesc,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        AdaptiveActionRow(modifier = Modifier.fillMaxWidth()) {
                                            if (diag.supportsNativeLiveUpdates) {
                                                FilledTonalButton(
                                                    onClick = { ActiveSessionIslandService.openSystemIslandSettings(context) },
                                                    shape = CircleShape,
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                                    modifier = Modifier.heightIn(min = 36.dp),
                                                ) {
                                                    Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(14.dp))
                                                    Spacer(Modifier.width(4.dp))
                                                    Text(
                                                        if (diag.isColorOs) "流体云 / 权限设置" else "系统灵动岛权限",
                                                        style = MaterialTheme.typography.labelMedium,
                                                    )
                                                }
                                            }
                                            FilledTonalButton(
                                                onClick = onTestSystemIsland,
                                                shape = CircleShape,
                                                colors = ButtonDefaults.filledTonalButtonColors(
                                                    containerColor = AppSurfaces.pillContainer(),
                                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                                ),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                                modifier = Modifier.heightIn(min = 36.dp),
                                            ) {
                                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(14.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text(
                                                    if (diag.isSystemIslandReady) "测试系统灵动岛" else "测试软件灵动岛",
                                                    style = MaterialTheme.typography.labelMedium,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 4.3 Collapse Tool Calls
                    Surface(
                        shape = expressiveGroupShape(2, 3),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SettingsIconTile(
                                icon = Icons.Rounded.UnfoldLess,
                                containerColor = AppSurfaces.nestedContainer(),
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("默认折叠工具调用", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "连续工具调用自动折叠为摘要，关闭则默认展开全部详情",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Switch(
                                checked = state.prefs.collapseToolCallsByDefault,
                                onCheckedChange = onSetCollapseToolCalls,
                            )
                        }
                    }
                }
            }

            // ── 5. 外观与主题 ──────────────────────────────────────────────────
            GoogleSectionCard(title = "外观与 Material You") {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    val themeModes = listOf(ThemeMode.SYSTEM, ThemeMode.LIGHT, ThemeMode.DARK)
                    TonalSegmentedControl(
                        options = listOf("跟随系统", "浅色", "深色"),
                        selectedIndex = themeModes.indexOf(state.prefs.themeMode).coerceAtLeast(0),
                        onSelect = { idx -> onSetThemeMode(themeModes[idx]) },
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SettingsIconTile(
                                icon = Icons.Rounded.Palette,
                                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Material You 动态取色", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "跟随系统壁纸配色，关闭则使用 Google Gemini 默认蓝",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Switch(
                                checked = state.prefs.dynamicColor,
                                onCheckedChange = onSetDynamicColor,
                            )
                        }
                    }
                }
            }

            // ── 6. 关于 ───────────────────────────────────────────────────────
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(title = "关于")
                Surface(
                    onClick = { onOpenSubPage(SettingsSubPage.ABOUT) },
                    shape = RoundedCornerShape(22.dp),
                    color = AppSurfaces.cardContainer(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                            modifier = Modifier.size(38.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                AntigravitySparkle(size = 21.dp, animated = false)
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "关于 Antigravity",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "GitHub 链接、作者与在线更新",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        if (state.appUpdate.hasUpdate) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primary,
                            ) {
                                Text(
                                    text = "有更新",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                                )
                            }
                        } else {
                            Surface(
                                shape = CircleShape,
                                color = AppSurfaces.nestedContainer(),
                            ) {
                                Text(
                                    text = "v${BuildConfig.VERSION_NAME}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                                )
                            }
                        }
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    if (showQuotaSheet) {
        QuotaDetailSheet(
            quota = state.quotaSummary,
            isRefreshing = state.isRefreshingQuota,
            onRefresh = onRefreshQuota,
            onDismiss = { showQuotaSheet = false },
        )
    }

    if (showConfirmStopTunnelDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmStopTunnelDialog = false },
            title = { Text("确认停止 Cloudflared 隧道？") },
            text = {
                Text("当前手机正通过 Cloudflared 隧道连接电脑。关闭后将立即断开当前远程会话，除非设备同时处于 Tailscale 内网。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmStopTunnelDialog = false
                        onStopCloudflared()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("确认停止") }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmStopTunnelDialog = false }) { Text("取消") }
            },
        )
    }

    if (showTunnelConfigDialog) {
        val currentCf = state.status?.cloudflared
        var mode by remember { mutableStateOf(currentCf?.mode ?: "quick") }
        var protocol by remember { mutableStateOf(currentCf?.protocol ?: "auto") }
        var token by remember { mutableStateOf("") }
        var customUrl by remember { mutableStateOf(currentCf?.customUrl.orEmpty()) }

        AlertDialog(
            onDismissRequest = { showTunnelConfigDialog = false },
            title = { Text("Cloudflared 隧道配置") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("隧道模式", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("quick" to "Quick", "token" to "Token", "external" to "外部").forEach { (id, label) ->
                            FilterChip(
                                selected = mode == id,
                                onClick = { mode = id },
                                label = { Text(label) },
                                shape = CircleShape,
                                border = null,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = AppSurfaces.nestedContainer(),
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                ),
                            )
                        }
                    }
                    Text("传输协议", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("auto" to "auto", "http2" to "http2", "quic" to "quic").forEach { (id, label) ->
                            FilterChip(
                                selected = protocol == id,
                                onClick = { protocol = id },
                                label = { Text(label) },
                                shape = CircleShape,
                                border = null,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = AppSurfaces.nestedContainer(),
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                ),
                            )
                        }
                    }
                    if (mode == "token") {
                        TonalTextField(
                            value = token,
                            onValueChange = { token = it },
                            label = { Text("Tunnel Token（留空保持原 Token）") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (mode == "token" || mode == "external") {
                        TonalTextField(
                            value = customUrl,
                            onValueChange = { customUrl = it },
                            label = { Text("固定公网 URL") },
                            placeholder = { Text("https://agy.yourdomain.com") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onUpdateCloudflaredConfig(mode, token.ifBlank { null }, customUrl.ifBlank { null }, protocol)
                        showTunnelConfigDialog = false
                    },
                ) { Text("保存并应用") }
            },
            dismissButton = {
                TextButton(onClick = { showTunnelConfigDialog = false }) { Text("取消") }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PolicyDropdownSelector(
    title: String,
    icon: ImageVector,
    options: List<PolicyOption>,
    selectedId: String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedOption = remember(options, selectedId) {
        options.firstOrNull { it.id == selectedId }
            ?: PolicyOption(id = selectedId, label = selectedId, description = "当前已生效的自定义配置")
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
        )

        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = !expanded },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = AppSurfaces.nestedContainer(),
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled = true),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                        modifier = Modifier.size(34.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = selectedOption.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = selectedOption.description,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                }
            }

            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                shape = RoundedCornerShape(18.dp),
                containerColor = AppSurfaces.cardContainer(),
            ) {
                options.forEach { option ->
                    val isSelected = option.id == selectedId
                    DropdownMenuItem(
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = option.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                )
                                Text(
                                    text = option.description,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        trailingIcon = if (isSelected) {
                            {
                                Icon(
                                    Icons.Rounded.Check,
                                    contentDescription = "已选中",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        } else null,
                        onClick = {
                            expanded = false
                            if (!isSelected) {
                                onSelect(option.id)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsIconTile(
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        modifier = Modifier.size(38.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

@Composable
private fun SettingsNavRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    badgeText: String,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = shape,
        color = AppSurfaces.cardContainer(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingsIconTile(
                icon = icon,
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Surface(
                shape = CircleShape,
                color = AppSurfaces.nestedContainer(),
            ) {
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                )
            }
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * Places 1 or 2 action buttons side-by-side without wrapping text when their single-line
 * widths fit, and stacks them as full-width rows on narrower screens or larger font scales.
 */
@Composable
private fun AdaptiveActionRow(
    modifier: Modifier = Modifier,
    horizontalSpacing: Dp = 8.dp,
    verticalSpacing: Dp = 2.dp,
    content: @Composable () -> Unit,
) {
    Layout(
        content = content,
        modifier = modifier,
    ) { measurables, constraints ->
        if (measurables.isEmpty()) {
            return@Layout layout(constraints.minWidth, constraints.minHeight) {}
        }

        val hGap = horizontalSpacing.roundToPx()
        val vGap = verticalSpacing.roundToPx()
        val safetyGap = 2.dp.roundToPx()
        val maxWidth = constraints.maxWidth

        val intrinsicWidths = if (maxWidth != Constraints.Infinity && measurables.size > 1) {
            measurables.map { it.maxIntrinsicWidth(Constraints.Infinity) }
        } else {
            emptyList()
        }
        val totalIntrinsicWidth = intrinsicWidths.sum() + hGap * (measurables.size - 1)
        val placeHorizontally = maxWidth == Constraints.Infinity ||
            (measurables.size > 1 && totalIntrinsicWidth + safetyGap <= maxWidth)

        if (placeHorizontally) {
            val placeables = if (maxWidth == Constraints.Infinity) {
                val itemConstraints = constraints.copy(minWidth = 0, minHeight = 0)
                measurables.map { it.measure(itemConstraints) }
            } else {
                val extraWidth = maxWidth - totalIntrinsicWidth
                val perItemExtra = extraWidth / measurables.size
                var remainder = extraWidth % measurables.size
                measurables.mapIndexed { index, measurable ->
                    val bonus = perItemExtra + if (remainder > 0) {
                        remainder--
                        1
                    } else {
                        0
                    }
                    val itemWidth = intrinsicWidths[index] + bonus
                    measurable.measure(
                        constraints.copy(minWidth = itemWidth, maxWidth = itemWidth, minHeight = 0),
                    )
                }
            }
            val rowWidth = if (maxWidth == Constraints.Infinity) {
                maxOf(constraints.minWidth, placeables.sumOf { it.width } + hGap * (placeables.size - 1))
            } else {
                maxWidth
            }
            val rowHeight = maxOf(constraints.minHeight, placeables.maxOf { it.height })
            layout(rowWidth, rowHeight) {
                var x = 0
                placeables.forEach { placeable ->
                    placeable.placeRelative(x, (rowHeight - placeable.height) / 2)
                    x += placeable.width + hGap
                }
            }
        } else {
            val itemConstraints = constraints.copy(
                minWidth = maxWidth,
                maxWidth = maxWidth,
                minHeight = 0,
            )
            val placeables = measurables.map { it.measure(itemConstraints) }
            val totalHeight = maxOf(
                constraints.minHeight,
                placeables.sumOf { it.height } + vGap * (placeables.size - 1),
            )
            layout(maxWidth, totalHeight) {
                var y = 0
                placeables.forEach { placeable ->
                    placeable.placeRelative(0, y)
                    y += placeable.height + vGap
                }
            }
        }
    }
}

package com.antigravity.remote.ui.screens

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.SkillItem
import com.antigravity.remote.data.TransportChannel
import com.antigravity.remote.service.ActiveSessionIslandService
import com.antigravity.remote.ui.MainUiState
import com.antigravity.remote.ui.components.ConnectionStatusPill
import com.antigravity.remote.ui.components.GoogleSectionCard
import com.antigravity.remote.ui.components.MarkdownContent
import com.antigravity.remote.ui.components.QuotaSectionCard
import com.antigravity.remote.ui.components.SectionHeader
import com.antigravity.remote.ui.components.TonalSegmentedControl
import com.antigravity.remote.ui.components.TonalTextField
import com.antigravity.remote.ui.components.expressiveGroupShape
import com.antigravity.remote.ui.theme.AppSurfaces
import com.antigravity.remote.ui.theme.ThemeMode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ControlScreen(
    state: MainUiState,
    onOpenDrawer: () -> Unit,
    onRefresh: () -> Unit,
    onRefreshQuota: () -> Unit,
    onOpenHostManager: () -> Unit,
    onSelectTransportChannel: (TransportChannel) -> Unit,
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
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var showAddMcpDialog by remember { mutableStateOf(false) }
    var showTunnelConfigDialog by remember { mutableStateOf(false) }
    var showConfirmStopTunnelDialog by remember { mutableStateOf(false) }
    var copiedTunnelUrl by remember(state.status?.cloudflared?.publicUrl) { mutableStateOf(false) }
    var expandPeers by remember { mutableStateOf(false) }

    val pageBg = AppSurfaces.pageBackground()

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
            title = { Text("控制台", fontWeight = FontWeight.SemiBold) },
            actions = {
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新状态")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = pageBg),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Remote Host & Communication Channels Hero Card
            val ts = state.status?.tailscale
            val cf = state.status?.cloudflared
            val activeHost = state.prefs.activeHost
            val activeChannel = state.activeChannel
            GoogleSectionCard(
                title = "远程主机与通讯通道",
                trailing = {
                    TextButton(onClick = onOpenHostManager) {
                        Text("管理主机")
                    }
                },
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(46.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    if (activeChannel == TransportChannel.CLOUDFLARED) Icons.Rounded.CloudQueue else Icons.Rounded.Hub,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = state.status?.hostName ?: activeHost?.name ?: "未连接",
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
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
                        ConnectionStatusPill(
                            state = state.wsState,
                            latencyMs = state.latencyMs,
                            onClick = onRefresh,
                        )
                    }

                    // Transport Channel Switcher (borderless pill segmented control)
                    if (activeHost != null) {
                        Spacer(Modifier.height(14.dp))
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

                    // Cloudflared Tunnel Control Sub-card
                    Spacer(Modifier.height(12.dp))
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
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Rounded.CloudQueue,
                                    contentDescription = null,
                                    tint = if (cf?.state == "connected" || cf?.state == "external") {
                                        MaterialTheme.colorScheme.tertiary
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Cloudflared 隧道",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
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
                                    shape = CircleShape,
                                    color = when (cf?.state) {
                                        "connected", "external" -> MaterialTheme.colorScheme.tertiaryContainer
                                        "error", "unavailable" -> MaterialTheme.colorScheme.errorContainer
                                        "connecting", "starting" -> MaterialTheme.colorScheme.primaryContainer
                                        else -> MaterialTheme.colorScheme.surfaceContainerHighest
                                    },
                                ) {
                                    Text(
                                        text = cfBadgeText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = when (cf?.state) {
                                            "connected", "external" -> MaterialTheme.colorScheme.onTertiaryContainer
                                            "error", "unavailable" -> MaterialTheme.colorScheme.onErrorContainer
                                            "connecting", "starting" -> MaterialTheme.colorScheme.onPrimaryContainer
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }

                            val tunnelUrl = cf?.publicUrl
                            if (!tunnelUrl.isNullOrBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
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
                                                clipboard.setText(AnnotatedString(tunnelUrl))
                                                copiedTunnelUrl = true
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

                            val cfSubtitle = when {
                                !cf?.lastError.isNullOrBlank() -> "错误: ${cf.lastError}"
                                cf?.installed == false && cf.mode != "external" ->
                                    "电脑端未检测到 cloudflared，可在电脑运行 npm run cloudflared:install 或访问 /pair 页面一键安装"
                                cf != null ->
                                    "模式: ${cf.mode} · 协议: ${cf.protocol}" +
                                        (cf.version?.let { " · v$it" } ?: "")
                                else -> "正在获取隧道状态..."
                            }
                            Text(
                                text = cfSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (!cf?.lastError.isNullOrBlank()) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )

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
                                    Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("配置", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }

                    if (!ts?.peers.isNullOrEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = AppSurfaces.nestedContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { expandPeers = !expandPeers }
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "Tailnet 节点 (${ts.peers.count { it.online }}/${ts.peers.size} 在线)",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Icon(
                                        if (expandPeers) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (expandPeers) {
                                    Column(
                                        modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        ts.peers.forEach { peer ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(8.dp)
                                                        .clip(CircleShape)
                                                        .background(
                                                            if (peer.online) MaterialTheme.colorScheme.tertiary
                                                            else MaterialTheme.colorScheme.outlineVariant
                                                        ),
                                                )
                                                Spacer(Modifier.width(10.dp))
                                                Text(
                                                    text = peer.hostName + if (peer.isSelf) " (当前 PC)" else "",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = if (peer.isSelf) FontWeight.SemiBold else FontWeight.Normal,
                                                    modifier = Modifier.weight(1f),
                                                )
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
            }

            // 1.5 Quota & Reset Time Card
            QuotaSectionCard(
                quota = state.quotaSummary,
                isRefreshing = state.isRefreshingQuota,
                onRefresh = onRefreshQuota,
            )

            // 2. Agent Policy & Permissions
            GoogleSectionCard(title = "Agent 权限与策略") {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("默认执行模式", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("accept-edits" to "Accept Edits", "auto" to "Auto", "plan" to "Plan").forEach { (id, label) ->
                            FilterChip(
                                selected = state.selectedMode == id,
                                onClick = { onSelectMode(id) },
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

                    Text("工具审批策略 (settings.json)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val curPolicy = state.status?.settings?.toolPermission ?: "always-proceed"
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            "always-proceed" to "自动放行",
                            "proceed-in-sandbox" to "沙箱放行",
                            "request-review" to "逐项确认",
                            "strict" to "严格模式",
                        ).forEach { (id, label) ->
                            FilterChip(
                                selected = curPolicy == id,
                                onClick = { onUpdateToolPermission(id) },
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
                }
            }

            // 3. MCP Servers (Expressive grouped cards — zero dividers)
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(
                    title = "MCP 服务器 (${state.mcpServers.size})",
                    trailing = {
                        TextButton(onClick = { showAddMcpDialog = true }) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("添加")
                        }
                    },
                )
                if (state.mcpServers.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "尚未配置 MCP 服务器",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        state.mcpServers.forEachIndexed { idx, mcp ->
                            Surface(
                                shape = expressiveGroupShape(idx, state.mcpServers.size),
                                color = AppSurfaces.cardContainer(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(mcp.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            text = "${mcp.type} · ${mcp.target}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Switch(
                                        checked = mcp.enabled,
                                        onCheckedChange = { onToggleMcp(mcp.name, it) },
                                    )
                                    IconButton(onClick = { onRemoveMcp(mcp.name) }) {
                                        Icon(
                                            Icons.Rounded.DeleteOutline,
                                            contentDescription = "删除 MCP",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Plugins (Expressive grouped cards — zero dividers)
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(title = "已安装插件 (${state.plugins.size})")
                if (state.plugins.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "尚未安装 Antigravity 插件",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        state.plugins.forEachIndexed { idx, plugin ->
                            Surface(
                                shape = expressiveGroupShape(idx, state.plugins.size),
                                color = AppSurfaces.cardContainer(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(plugin.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                            if (plugin.version.isNotBlank()) {
                                                Spacer(Modifier.width(8.dp))
                                                Text(
                                                    "v${plugin.version}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                            }
                                        }
                                        if (plugin.components.isNotBlank()) {
                                            Text(
                                                plugin.components,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    Switch(
                                        checked = plugin.enabled,
                                        onCheckedChange = { onTogglePlugin(plugin.name, it) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 5. Skills Library (Expressive grouped cards — zero dividers)
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(title = "Skills 技能库 (${state.skills.size})")
                val visibleSkills = state.skills.take(12)
                if (visibleSkills.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "暂无可用技能",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        visibleSkills.forEachIndexed { idx, skill ->
                            Surface(
                                onClick = { onOpenSkill(skill) },
                                shape = expressiveGroupShape(idx, visibleSkills.size),
                                color = AppSurfaces.cardContainer(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 13.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                Icons.Rounded.AutoFixHigh,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(skill.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                                        Text(
                                            skill.description,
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
                                            text = if (skill.source == "builtin") "内置" else "用户",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 5.5 Chat Experience, Dynamic Island (ColorOS 流体云) & Background Connection
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(title = "连接保活与系统灵动岛")
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    // Item 1: Background Keep-Alive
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
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("后台保持实时连接", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        "开启后退到后台也保持 WebSocket 在线并实时同步会话；关闭则省电待机，回到前台秒连并自动刷新",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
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
                                            text = "建议关闭电池优化，防止 ColorOS 冻结后台实时连接",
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

                    // Item 2: Dynamic Island / Live Activity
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
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("灵动岛 / 实时活动", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        "优先使用系统原生灵动岛（Android 16 实时活动 / ColorOS 流体云等），设备不支持或未授权时自动降级为应用内软件灵动岛",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                Switch(
                                    checked = state.prefs.dynamicIslandEnabled,
                                    onCheckedChange = onSetDynamicIslandEnabled,
                                )
                            }

                            // System Dynamic Island vs Software Fallback diagnostic card
                            val diag = state.islandDiagnostics
                            val usingSystemIsland = state.shouldUseSystemIsland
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
                                            tint = if (diag.isSystemIslandReady) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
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
                                                        text = when {
                                                            !state.prefs.dynamicIslandEnabled -> "已关闭"
                                                            usingSystemIsland -> "系统灵动岛"
                                                            else -> "软件灵动岛"
                                                        },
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
                                                    "系统支持原生灵动岛，需在系统「实时活动 / 流体云」中开启权限；授权前已自动采用软件灵动岛"
                                                diag.isColorOs ->
                                                    "当前为 Android ${Build.VERSION.RELEASE}，系统未开放原生灵动岛 API，已自动采用软件灵动岛实现（升级 ColorOS 16 可自动切换系统流体云）"
                                                else ->
                                                    "当前系统（Android ${Build.VERSION.RELEASE}）不支持系统灵动岛 API，已自动采用软件灵动岛实现"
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

                    // Item 3: Collapse Tool Calls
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
                            Column(modifier = Modifier.weight(1f)) {
                                Text("默认折叠工具调用", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "开启后连续工具调用自动折叠为精简摘要，关闭则默认展开全部工具详情",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Switch(
                                checked = state.prefs.collapseToolCallsByDefault,
                                onCheckedChange = onSetCollapseToolCalls,
                            )
                        }
                    }
                }
            }

            // 6. Google Material You Appearance Settings
            GoogleSectionCard(title = "外观与 Material You") {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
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
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Material You 动态取色", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "开启后跟随系统壁纸配色，关闭则使用 Google Gemini 默认蓝",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Switch(
                                checked = state.prefs.dynamicColor,
                                onCheckedChange = onSetDynamicColor,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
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

    if (showAddMcpDialog) {
        var name by remember { mutableStateOf("") }
        var target by remember { mutableStateOf("") }
        var type by remember { mutableStateOf("stdio") }

        AlertDialog(
            onDismissRequest = { showAddMcpDialog = false },
            title = { Text("添加 MCP 服务器") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    TonalTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("名称") },
                        placeholder = { Text("如 github") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("stdio", "http", "sse").forEach { t ->
                            FilterChip(
                                selected = type == t,
                                onClick = { type = t },
                                label = { Text(t) },
                                shape = CircleShape,
                                border = null,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = AppSurfaces.nestedContainer(),
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                ),
                            )
                        }
                    }
                    TonalTextField(
                        value = target,
                        onValueChange = { target = it },
                        label = { Text(if (type == "stdio") "启动命令" else "服务 URL") },
                        placeholder = { Text(if (type == "stdio") "npx -y @modelcontextprotocol/server-..." else "https://...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (name.isNotBlank() && target.isNotBlank()) {
                            onAddMcp(name.trim(), target.trim(), type)
                            showAddMcpDialog = false
                        }
                    },
                ) { Text("添加") }
            },
            dismissButton = {
                TextButton(onClick = { showAddMcpDialog = false }) { Text("取消") }
            },
        )
    }

    state.viewingSkill?.let { skill ->
        ModalBottomSheet(onDismissRequest = onCloseSkill) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 36.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "/${skill.name}",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = {
                            onCloseSkill()
                            onInvokeSkillInChat("/${skill.name} ")
                        },
                        shape = CircleShape,
                    ) { Text("在对话中使用") }
                }
                Spacer(Modifier.height(12.dp))
                MarkdownContent(markdown = skill.content)
            }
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

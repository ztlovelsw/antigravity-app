package com.antigravity.remote.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.McpServerItem
import com.antigravity.remote.ui.components.EmptyStateView
import com.antigravity.remote.ui.components.TonalTextField
import com.antigravity.remote.ui.components.expressiveGroupShape
import com.antigravity.remote.ui.theme.AppSurfaces

private enum class McpFilter(val label: String) {
    ALL("全部"),
    ENABLED("已启用"),
    DISABLED("已禁用"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpServersScreen(
    servers: List<McpServerItem>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onToggleMcp: (String, Boolean) -> Unit,
    onAddMcp: (String, String, String) -> Unit,
    onRemoveMcp: (String) -> Unit,
) {
    val pageBg = AppSurfaces.pageBackground()
    val clipboard = LocalClipboardManager.current

    var searchQuery by remember { mutableStateOf("") }
    var activeFilter by remember { mutableStateOf(McpFilter.ALL) }
    var showAddDialog by remember { mutableStateOf(false) }
    var selectedMcpName by remember { mutableStateOf<String?>(null) }
    var confirmDeleteName by remember { mutableStateOf<String?>(null) }

    val selectedMcp = remember(servers, selectedMcpName) {
        selectedMcpName?.let { name -> servers.firstOrNull { it.name == name } }
    }

    val enabledCount = remember(servers) { servers.count { it.enabled } }
    val disabledCount = servers.size - enabledCount

    val filteredServers = remember(servers, searchQuery, activeFilter) {
        val q = searchQuery.trim().lowercase()
        servers.filter { item ->
            val matchFilter = when (activeFilter) {
                McpFilter.ALL -> true
                McpFilter.ENABLED -> item.enabled
                McpFilter.DISABLED -> !item.enabled
            }
            val matchQuery = q.isEmpty() ||
                item.name.lowercase().contains(q) ||
                item.target.lowercase().contains(q) ||
                item.type.lowercase().contains(q)
            matchFilter && matchQuery
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBg),
    ) {
        TopAppBar(
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回设置")
                }
            },
            title = {
                Column {
                    Text("MCP 服务器", fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (servers.isEmpty()) "尚未配置服务" else "已启用 $enabledCount / 共 ${servers.size} 个服务",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            actions = {
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新 MCP 列表")
                }
                IconButton(onClick = { showAddDialog = true }) {
                    Icon(Icons.Rounded.Add, contentDescription = "添加 MCP 服务器")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = pageBg),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (servers.isNotEmpty()) {
                item(key = "mcp_stats") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        McpStatPill(
                            label = "总计",
                            value = servers.size.toString(),
                            highlighted = false,
                            modifier = Modifier.weight(1f),
                        )
                        McpStatPill(
                            label = "已启用",
                            value = enabledCount.toString(),
                            highlighted = enabledCount > 0,
                            modifier = Modifier.weight(1f),
                        )
                        McpStatPill(
                            label = "已禁用",
                            value = disabledCount.toString(),
                            highlighted = false,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                item(key = "mcp_controls") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        TonalTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("搜索 MCP 名称、协议或启动命令") },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.Search,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(19.dp),
                                )
                            },
                            trailingIcon = if (searchQuery.isNotEmpty()) {
                                {
                                    IconButton(onClick = { searchQuery = "" }) {
                                        Icon(Icons.Rounded.Close, contentDescription = "清除搜索", modifier = Modifier.size(18.dp))
                                    }
                                }
                            } else null,
                            containerColor = AppSurfaces.cardContainer(),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            McpFilter.entries.forEach { filter ->
                                FilterChip(
                                    selected = activeFilter == filter,
                                    onClick = { activeFilter = filter },
                                    label = { Text(filter.label) },
                                    shape = CircleShape,
                                    border = null,
                                    colors = FilterChipDefaults.filterChipColors(
                                        containerColor = AppSurfaces.cardContainer(),
                                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            if (servers.isEmpty()) {
                item(key = "mcp_empty") {
                    EmptyStateView(
                        icon = Icons.Rounded.Dns,
                        title = "尚未配置 MCP 服务器",
                        subtitle = "添加 stdio、HTTP 或 SSE 协议的 Model Context Protocol 服务，为 Agent 扩展外部工具与数据源",
                        action = {
                            FilledTonalButton(
                                onClick = { showAddDialog = true },
                                shape = CircleShape,
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("添加 MCP 服务器")
                            }
                        },
                    )
                }
            } else if (filteredServers.isEmpty()) {
                item(key = "mcp_no_match") {
                    EmptyStateView(
                        icon = Icons.Rounded.SearchOff,
                        title = "没有匹配的 MCP 服务器",
                        subtitle = "尝试清空搜索词或切换筛选条件",
                    )
                }
            } else {
                item(key = "mcp_list_wrapper") {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        filteredServers.forEachIndexed { idx, mcp ->
                            McpServerCardItem(
                                mcp = mcp,
                                shape = expressiveGroupShape(idx, filteredServers.size),
                                onClick = { selectedMcpName = mcp.name },
                                onToggle = { enabled -> onToggleMcp(mcp.name, enabled) },
                            )
                        }
                    }
                }
            }

            item(key = "mcp_bottom_spacer") {
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    // Detail Bottom Sheet
    selectedMcp?.let { mcp ->
        var copied by remember(mcp.target) { mutableStateOf(false) }
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { selectedMcpName = null },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (mcp.enabled) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            AppSurfaces.nestedContainer()
                        },
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (mcp.type.equals("stdio", ignoreCase = true)) {
                                    Icons.Rounded.Terminal
                                } else {
                                    Icons.Rounded.Language
                                },
                                contentDescription = null,
                                tint = if (mcp.enabled) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = mcp.name,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(2.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                            ) {
                                Text(
                                    text = mcp.type.uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                            Surface(
                                shape = CircleShape,
                                color = if (mcp.enabled) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    AppSurfaces.nestedContainer()
                                },
                            ) {
                                Text(
                                    text = if (mcp.enabled) "已启用" else "已禁用",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (mcp.enabled) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }

                // Target / Command block
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = AppSurfaces.sheetCardContainer(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (mcp.type.equals("stdio", ignoreCase = true)) "启动命令" else "服务端点",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(mcp.target))
                                    copied = true
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Icon(
                                    if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (copied) "已复制" else "复制", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        Text(
                            text = mcp.target.ifBlank { "—" },
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                // Toggle row
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = AppSurfaces.sheetCardContainer(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("启用此 MCP 服务器", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "启用后 Agent 在对话中可调用该服务暴露的工具",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = mcp.enabled,
                            onCheckedChange = { onToggleMcp(mcp.name, it) },
                        )
                    }
                }

                // Delete button
                FilledTonalButton(
                    onClick = {
                        confirmDeleteName = mcp.name
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.78f),
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                ) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("移除此 MCP 服务器", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    confirmDeleteName?.let { nameToDelete ->
        AlertDialog(
            onDismissRequest = { confirmDeleteName = null },
            title = { Text("移除 MCP 服务器？") },
            text = { Text("确定要从电脑端 Antigravity 配置中移除「$nameToDelete」吗？此操作无法撤销。") },
            confirmButton = {
                Button(
                    onClick = {
                        onRemoveMcp(nameToDelete)
                        if (selectedMcpName == nameToDelete) selectedMcpName = null
                        confirmDeleteName = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("确认移除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteName = null }) { Text("取消") }
            },
        )
    }

    if (showAddDialog) {
        AddMcpServerDialog(
            onDismiss = { showAddDialog = false },
            onAdd = { name, target, type ->
                onAddMcp(name, target, type)
                showAddDialog = false
            },
        )
    }
}

@Composable
private fun McpStatPill(
    label: String,
    value: String,
    highlighted: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (highlighted) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            AppSurfaces.cardContainer()
        },
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (highlighted) {
                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun McpServerCardItem(
    mcp: McpServerItem,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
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
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (mcp.enabled) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                } else {
                    AppSurfaces.nestedContainer()
                },
                modifier = Modifier.size(38.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (mcp.type.equals("stdio", ignoreCase = true)) {
                            Icons.Rounded.Terminal
                        } else {
                            Icons.Rounded.Language
                        },
                        contentDescription = null,
                        tint = if (mcp.enabled) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = mcp.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Surface(
                        shape = CircleShape,
                        color = AppSurfaces.nestedContainer(),
                    ) {
                        Text(
                            text = mcp.type.uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    text = mcp.target.ifBlank { "无目标配置" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            Switch(
                checked = mcp.enabled,
                onCheckedChange = onToggle,
            )
        }
    }
}

@Composable
private fun AddMcpServerDialog(
    onDismiss: () -> Unit,
    onAdd: (name: String, target: String, type: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var type by remember { mutableStateOf("stdio") }

    AlertDialog(
        onDismissRequest = onDismiss,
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
                            label = { Text(t.uppercase()) },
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
                        onAdd(name.trim(), target.trim(), type)
                    }
                },
                enabled = name.isNotBlank() && target.isNotBlank(),
            ) { Text("添加") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

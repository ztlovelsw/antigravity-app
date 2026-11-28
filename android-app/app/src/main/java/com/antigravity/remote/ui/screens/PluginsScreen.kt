package com.antigravity.remote.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.PluginItem
import com.antigravity.remote.ui.components.EmptyStateView
import com.antigravity.remote.ui.components.TonalTextField
import com.antigravity.remote.ui.components.expressiveGroupShape
import com.antigravity.remote.ui.theme.AppSurfaces

private enum class PluginFilter(val label: String) {
    ALL("全部"),
    ENABLED("已启用"),
    DISABLED("已禁用"),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PluginsScreen(
    plugins: List<PluginItem>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onTogglePlugin: (String, Boolean) -> Unit,
) {
    val pageBg = AppSurfaces.pageBackground()
    val clipboard = LocalClipboardManager.current

    var searchQuery by remember { mutableStateOf("") }
    var activeFilter by remember { mutableStateOf(PluginFilter.ALL) }
    var selectedPluginName by remember { mutableStateOf<String?>(null) }

    val selectedPlugin = remember(plugins, selectedPluginName) {
        selectedPluginName?.let { name -> plugins.firstOrNull { it.name == name } }
    }

    val enabledCount = remember(plugins) { plugins.count { it.enabled } }
    val disabledCount = plugins.size - enabledCount

    val filteredPlugins = remember(plugins, searchQuery, activeFilter) {
        val q = searchQuery.trim().lowercase()
        plugins.filter { item ->
            val matchFilter = when (activeFilter) {
                PluginFilter.ALL -> true
                PluginFilter.ENABLED -> item.enabled
                PluginFilter.DISABLED -> !item.enabled
            }
            val matchQuery = q.isEmpty() ||
                item.name.lowercase().contains(q) ||
                item.components.lowercase().contains(q) ||
                item.version.lowercase().contains(q)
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
                    Text("已安装插件", fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (plugins.isEmpty()) "尚未安装插件" else "已启用 $enabledCount / 共 ${plugins.size} 个插件",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            actions = {
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新插件列表")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = pageBg),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (plugins.isNotEmpty()) {
                item(key = "plugin_stats") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PluginStatPill(
                            label = "总计",
                            value = plugins.size.toString(),
                            highlighted = false,
                            modifier = Modifier.weight(1f),
                        )
                        PluginStatPill(
                            label = "已启用",
                            value = enabledCount.toString(),
                            highlighted = enabledCount > 0,
                            modifier = Modifier.weight(1f),
                        )
                        PluginStatPill(
                            label = "已禁用",
                            value = disabledCount.toString(),
                            highlighted = false,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                item(key = "plugin_controls") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        TonalTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("搜索插件名称、版本或组件") },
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
                            PluginFilter.entries.forEach { filter ->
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

            if (plugins.isEmpty()) {
                item(key = "plugins_empty") {
                    EmptyStateView(
                        icon = Icons.Rounded.Extension,
                        title = "尚未安装 Antigravity 插件",
                        subtitle = "在电脑端通过 agy plugins 安装插件后，可在此随时启停并查看包含的扩展组件",
                    )
                }
            } else if (filteredPlugins.isEmpty()) {
                item(key = "plugins_no_match") {
                    EmptyStateView(
                        icon = Icons.Rounded.SearchOff,
                        title = "没有匹配的插件",
                        subtitle = "尝试清空搜索词或切换筛选条件",
                    )
                }
            } else {
                item(key = "plugins_list_wrapper") {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        filteredPlugins.forEachIndexed { idx, plugin ->
                            PluginCardItem(
                                plugin = plugin,
                                shape = expressiveGroupShape(idx, filteredPlugins.size),
                                onClick = { selectedPluginName = plugin.name },
                                onToggle = { enabled -> onTogglePlugin(plugin.name, enabled) },
                            )
                        }
                    }
                }
            }

            item(key = "plugins_bottom_spacer") {
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    selectedPlugin?.let { plugin ->
        var copiedName by remember(plugin.name) { mutableStateOf(false) }
        val componentTokens = remember(plugin.components) {
            plugin.components
                .split(',', ';', '·', '|')
                .map { it.trim() }
                .filter { it.isNotBlank() }
        }
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { selectedPluginName = null },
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
                        color = if (plugin.enabled) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            AppSurfaces.nestedContainer()
                        },
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.Extension,
                                contentDescription = null,
                                tint = if (plugin.enabled) {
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
                            text = plugin.name,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(3.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (plugin.version.isNotBlank()) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                ) {
                                    Text(
                                        text = if (plugin.version.startsWith("v", ignoreCase = true)) {
                                            plugin.version
                                        } else {
                                            "v${plugin.version}"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            Surface(
                                shape = CircleShape,
                                color = if (plugin.enabled) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    AppSurfaces.nestedContainer()
                                },
                            ) {
                                Text(
                                    text = if (plugin.enabled) "已启用" else "已禁用",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (plugin.enabled) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(plugin.name))
                            copiedName = true
                        },
                    ) {
                        Icon(
                            if (copiedName) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                            contentDescription = "复制插件名称",
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }

                // Components breakdown
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = AppSurfaces.sheetCardContainer(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "包含组件",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (componentTokens.isEmpty()) {
                            Text(
                                text = "该插件未声明子组件信息",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                componentTokens.forEach { token ->
                                    Surface(
                                        shape = CircleShape,
                                        color = AppSurfaces.nestedContainer(),
                                    ) {
                                        Text(
                                            text = token,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Toggle card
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
                            Text("启用此插件", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "变更会立即同步到电脑端 Antigravity 插件配置",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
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

@Composable
private fun PluginStatPill(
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
private fun PluginCardItem(
    plugin: PluginItem,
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
                color = if (plugin.enabled) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                } else {
                    AppSurfaces.nestedContainer()
                },
                modifier = Modifier.size(38.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.Extension,
                        contentDescription = null,
                        tint = if (plugin.enabled) {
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
                        text = plugin.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (plugin.version.isNotBlank()) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        ) {
                            Text(
                                text = if (plugin.version.startsWith("v", ignoreCase = true)) {
                                    plugin.version
                                } else {
                                    "v${plugin.version}"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
                Text(
                    text = plugin.components.ifBlank { "点击查看插件详情" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            Switch(
                checked = plugin.enabled,
                onCheckedChange = onToggle,
            )
        }
    }
}

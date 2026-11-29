package com.antigravity.remote.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.ConversationSummary
import com.antigravity.remote.ui.MainUiState
import com.antigravity.remote.ui.components.EmptyStateView
import com.antigravity.remote.ui.components.TonalTextField
import com.antigravity.remote.ui.components.formatRelativeTime
import com.antigravity.remote.ui.components.shortWorkspaceName
import com.antigravity.remote.ui.theme.AppSurfaces

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionsScreen(
    state: MainUiState,
    onOpenDrawer: () -> Unit,
    onSearchChange: (String) -> Unit,
    onRefresh: () -> Unit,
    onOpenConversation: (ConversationSummary) -> Unit,
    onNewChat: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
) {
    var selectedWorkspaceFilter by remember { mutableStateOf<String?>(null) }
    val pageBg = AppSurfaces.pageBackground()

    // Dynamically collect all workspaces appearing in conversation history (with counts),
    // prioritizing the currently selected workspace first.
    val workspaceChips = remember(state.conversations, state.selectedWorkspace) {
        val countsByNorm = LinkedHashMap<String, Pair<String, Int>>()
        val currentNorm = state.selectedWorkspace.trim().trimEnd('\\', '/').lowercase()
        if (currentNorm.isNotBlank()) {
            countsByNorm[currentNorm] = state.selectedWorkspace to 0
        }
        for (conv in state.conversations) {
            val seenInConv = mutableSetOf<String>()
            for (ws in conv.workspaces) {
                val norm = ws.trim().trimEnd('\\', '/').lowercase()
                if (norm.isBlank() || !seenInConv.add(norm)) continue
                val existing = countsByNorm[norm]
                if (existing != null) {
                    countsByNorm[norm] = existing.first to (existing.second + 1)
                } else {
                    countsByNorm[norm] = ws to 1
                }
            }
        }
        countsByNorm.entries
            .filter { (norm, pair) -> pair.second > 0 || norm == currentNorm }
            .map { (norm, pair) -> Triple(norm, pair.first, pair.second) }
    }

    val effectiveFilter = remember(selectedWorkspaceFilter, workspaceChips) {
        selectedWorkspaceFilter?.takeIf { sel -> workspaceChips.any { it.first == sel } }
    }

    val displayed = remember(state.conversations, effectiveFilter) {
        if (effectiveFilter == null) {
            state.conversations
        } else {
            state.conversations.filter { conv ->
                conv.workspaces.any { it.trim().trimEnd('\\', '/').equals(effectiveFilter, ignoreCase = true) }
            }
        }
    }

    val fabExpanded by remember(listState) {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset < 40
        }
    }

    Scaffold(
        containerColor = pageBg,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(Icons.Rounded.Menu, contentDescription = "打开侧边栏")
                    }
                },
                title = { Text("电脑端会话", fontWeight = FontWeight.SemiBold) },
                actions = {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新会话")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = pageBg),
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onNewChat,
                expanded = fabExpanded,
                icon = { Icon(Icons.Rounded.Add, contentDescription = "新建对话") },
                text = { Text("新建对话") },
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shape = RoundedCornerShape(20.dp),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // Borderless Pill Search Bar
            TonalTextField(
                value = state.sessionSearchQuery,
                onValueChange = onSearchChange,
                placeholder = { Text("搜索所有本地 Antigravity 对话…", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (state.sessionSearchQuery.isNotEmpty()) {
                        IconButton(onClick = { onSearchChange("") }) {
                            Icon(Icons.Rounded.Close, contentDescription = "清除")
                        }
                    }
                },
                singleLine = true,
                shape = CircleShape,
                containerColor = AppSurfaces.cardContainer(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )

            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "filter-all") {
                    FilterChip(
                        selected = effectiveFilter == null,
                        onClick = { selectedWorkspaceFilter = null },
                        label = { Text("全部 (${state.conversations.size})") },
                        shape = CircleShape,
                        border = null,
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = AppSurfaces.cardContainer(),
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        ),
                    )
                }
                items(workspaceChips, key = { it.first }) { (norm, rawPath, count) ->
                    FilterChip(
                        selected = effectiveFilter == norm,
                        onClick = { selectedWorkspaceFilter = if (effectiveFilter == norm) null else norm },
                        label = { Text("${shortWorkspaceName(rawPath)} ($count)") },
                        leadingIcon = { Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        shape = CircleShape,
                        border = null,
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = AppSurfaces.cardContainer(),
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        ),
                    )
                }
            }

            if (state.isLoadingConversations && displayed.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (displayed.isEmpty()) {
                EmptyStateView(
                    icon = Icons.Rounded.Forum,
                    title = "暂无匹配的会话",
                    subtitle = "可以点击右下角新建对话，或切换筛选条件查看电脑上的历史记录",
                )
            } else {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(displayed, key = { it.id }) { conv ->
                        val isCurrent = conv.id == state.currentConversationId
                        Surface(
                            onClick = { onOpenConversation(conv) },
                            shape = RoundedCornerShape(22.dp),
                            color = if (isCurrent) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            else AppSurfaces.cardContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (conv.notFullyIdle) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.tertiary),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    Text(
                                        text = conv.displayTitle,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (isCurrent) {
                                        Spacer(Modifier.width(8.dp))
                                        Surface(
                                            shape = CircleShape,
                                            color = MaterialTheme.colorScheme.primary,
                                        ) {
                                            Text(
                                                text = "当前",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimary,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = formatRelativeTime(conv.lastModifiedTime),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                val previewText = conv.displayPreview
                                if (previewText.isNotBlank()) {
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = previewText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.height(10.dp))
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val pillBg = if (isCurrent) {
                                        MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)
                                    } else {
                                        AppSurfaces.nestedContainer()
                                    }
                                    if (conv.workspaces.isNotEmpty()) {
                                        Surface(
                                            shape = CircleShape,
                                            color = pillBg,
                                        ) {
                                            Text(
                                                text = shortWorkspaceName(conv.workspaces.first()),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                            )
                                        }
                                    }
                                    Surface(
                                        shape = CircleShape,
                                        color = pillBg,
                                    ) {
                                        Text(
                                            text = "${conv.stepCount} 步",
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
        }
    }
}

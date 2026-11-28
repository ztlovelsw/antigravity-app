package com.antigravity.remote.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.FileEntry
import com.antigravity.remote.ui.MainUiState
import com.antigravity.remote.ui.components.EmptyStateView
import com.antigravity.remote.ui.components.GoogleSectionCard
import com.antigravity.remote.ui.components.SectionHeader
import com.antigravity.remote.ui.components.TonalSegmentedControl
import com.antigravity.remote.ui.components.TonalTextField
import com.antigravity.remote.ui.components.expressiveGroupShape
import com.antigravity.remote.ui.components.shortWorkspaceName
import com.antigravity.remote.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceScreen(
    state: MainUiState,
    onOpenDrawer: () -> Unit,
    onSelectWorkspace: (String) -> Unit,
    onNewWorkspace: () -> Unit,
    onNavigateFiles: (String) -> Unit,
    onOpenFile: (FileEntry) -> Unit,
    onCloseFile: () -> Unit,
    onMentionInChat: (String) -> Unit,
    onRefreshGit: () -> Unit,
    onRunCommand: (String) -> Unit,
) {
    var subTab by remember { mutableIntStateOf(0) } // 0=Files, 1=Git, 2=Terminal
    var showWsPicker by remember { mutableStateOf(false) }
    var terminalInput by remember { mutableStateOf("") }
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
            title = {
                Surface(
                    onClick = { showWsPicker = true },
                    shape = CircleShape,
                    color = AppSurfaces.cardContainer(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    ) {
                        Icon(
                            Icons.Rounded.FolderOpen,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = shortWorkspaceName(state.selectedWorkspace),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                }
            },
            actions = {
                IconButton(onClick = onNewWorkspace) {
                    Icon(Icons.Rounded.CreateNewFolder, contentDescription = "新建工作区")
                }
                IconButton(onClick = {
                    if (subTab == 0) onNavigateFiles(state.currentFilePath)
                    else if (subTab == 1) onRefreshGit()
                }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = pageBg),
        )

        val gitCount = state.gitOverview?.changes?.size ?: 0
        TonalSegmentedControl(
            options = listOf(
                "文件",
                if (gitCount > 0) "Git ($gitCount)" else "Git",
                "终端",
            ),
            selectedIndex = subTab,
            onSelect = { idx ->
                subTab = idx
                if (idx == 1) onRefreshGit()
            },
            trackColor = AppSurfaces.cardContainer(),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )

        when (subTab) {
            0 -> FilesBrowserPane(
                state = state,
                onNavigateFiles = onNavigateFiles,
                onOpenFile = onOpenFile,
            )
            1 -> GitChangesPane(state = state)
            2 -> QuickTerminalPane(
                state = state,
                input = terminalInput,
                onInputChange = { terminalInput = it },
                onRun = { cmd ->
                    onRunCommand(cmd)
                    terminalInput = ""
                },
            )
        }
    }

    if (showWsPicker) {
        ModalBottomSheet(onDismissRequest = { showWsPicker = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 32.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "受信任的工作区",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = {
                            showWsPicker = false
                            onNewWorkspace()
                        },
                        shape = CircleShape,
                    ) {
                        Icon(Icons.Rounded.CreateNewFolder, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("新建工作区")
                    }
                }
                Spacer(Modifier.height(12.dp))
                val workspaces = state.status?.workspaces ?: emptyList()
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    workspaces.forEachIndexed { idx, ws ->
                        val selected = ws == state.selectedWorkspace
                        Surface(
                            onClick = {
                                onSelectWorkspace(ws)
                                showWsPicker = false
                            },
                            shape = expressiveGroupShape(idx, workspaces.size, outerRadius = 20.dp, innerRadius = 6.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                            else AppSurfaces.sheetCardContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(shortWorkspaceName(ws), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        ws,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (selected) {
                                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    state.viewingFile?.let { file ->
        ModalBottomSheet(onDismissRequest = onCloseFile) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp)
                    .padding(bottom = 32.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(file.path, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "${file.size} bytes${if (file.truncated) " · 已截断预览" else ""}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    FilledTonalButton(
                        onClick = {
                            onMentionInChat("@[${file.path}]")
                            onCloseFile()
                        },
                        shape = CircleShape,
                    ) {
                        Icon(Icons.Rounded.AlternateEmail, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("引用到对话")
                    }
                }
                Spacer(Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = AppSurfaces.sheetCardContainer(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(14.dp),
                    ) {
                        Text(text = file.content, style = CodeTextStyle, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}

@Composable
private fun FilesBrowserPane(
    state: MainUiState,
    onNavigateFiles: (String) -> Unit,
    onOpenFile: (FileEntry) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        // Breadcrumb bar
        if (state.currentFilePath.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AssistChip(
                    onClick = {
                        val parent = state.currentFilePath.substringBeforeLast('/', "")
                        onNavigateFiles(parent)
                    },
                    label = { Text("返回上级") },
                    leadingIcon = { Icon(Icons.Rounded.ArrowUpward, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    shape = CircleShape,
                    border = null,
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = AppSurfaces.cardContainer(),
                    ),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = state.currentFilePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (state.isLoadingFiles) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (state.fileEntries.isEmpty()) {
            EmptyStateView(
                icon = Icons.Rounded.FolderOff,
                title = "目录为空",
                subtitle = "该目录下没有可显示的文件",
            )
        } else {
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(state.fileEntries, key = { it.relativePath }) { entry ->
                    Surface(
                        onClick = { onOpenFile(entry) },
                        shape = RoundedCornerShape(18.dp),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (entry.isDirectory) Icons.Rounded.Folder else Icons.Rounded.Description,
                                contentDescription = null,
                                tint = if (entry.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = if (entry.isDirectory) FontWeight.Medium else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!entry.isDirectory) {
                                    Text(
                                        text = formatFileSize(entry.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (entry.isDirectory) {
                                Icon(
                                    Icons.Rounded.ChevronRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GitChangesPane(state: MainUiState) {
    val git = state.gitOverview
    val dark = AppSurfaces.isDark()

    if (state.isLoadingGit && git == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    if (git == null || !git.isRepo) {
        EmptyStateView(
            icon = Icons.Rounded.Source,
            title = "非 Git 仓库",
            subtitle = "当前工作区尚未初始化 Git，切换到 Git 项目即可查看变更与 Diff",
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Rounded.Commit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(git.branch, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                }
            }
            Text(
                text = if (git.changes.isEmpty()) "工作树干净" else "${git.changes.size} 个改动文件",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (git.changes.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(title = "变更列表")
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    git.changes.forEachIndexed { idx, ch ->
                        Surface(
                            shape = expressiveGroupShape(idx, git.changes.size),
                            color = AppSurfaces.cardContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val badgeColor = when {
                                    ch.status.contains("A") || ch.status.contains("?") -> MaterialTheme.colorScheme.tertiary
                                    ch.status.contains("D") -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.primary
                                }
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = badgeColor.copy(alpha = 0.14f),
                                ) {
                                    Text(
                                        text = ch.status,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = badgeColor,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = ch.path,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (git.diff.isNotBlank()) {
            GoogleSectionCard(title = "Unified Diff") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(12.dp),
                ) {
                    git.diff.lines().take(350).forEach { line ->
                        val (bg, fg) = when {
                            line.startsWith("+") && !line.startsWith("+++") ->
                                (if (dark) DiffAddedBgDark else DiffAddedBgLight) to (if (dark) DiffAddedTextDark else DiffAddedTextLight)
                            line.startsWith("-") && !line.startsWith("---") ->
                                (if (dark) DiffRemovedBgDark else DiffRemovedBgLight) to (if (dark) DiffRemovedTextDark else DiffRemovedTextLight)
                            line.startsWith("@@") ->
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) to MaterialTheme.colorScheme.primary
                            else -> Color.Transparent to MaterialTheme.colorScheme.onSurface
                        }
                        Text(
                            text = line,
                            style = CodeTextStyle,
                            color = fg,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(bg)
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickTerminalPane(
    state: MainUiState,
    input: String,
    onInputChange: (String) -> Unit,
    onRun: (String) -> Unit,
) {
    val quickCmds = listOf("git status", "git log -n 5 --oneline", "agy --version", "dir")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            quickCmds.forEach { cmd ->
                AssistChip(
                    onClick = { onRun(cmd) },
                    label = { Text(cmd) },
                    leadingIcon = { Icon(Icons.Rounded.Terminal, contentDescription = null, modifier = Modifier.size(15.dp)) },
                    shape = CircleShape,
                    border = null,
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = AppSurfaces.cardContainer(),
                    ),
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TonalTextField(
                value = input,
                onValueChange = onInputChange,
                placeholder = { Text("在工作区执行 Shell 命令…") },
                singleLine = true,
                shape = CircleShape,
                containerColor = AppSurfaces.cardContainer(),
                modifier = Modifier.weight(1f),
            )
            FilledIconButton(
                onClick = { onRun(input) },
                enabled = input.isNotBlank() && !state.isRunningTerminal,
                modifier = Modifier.size(48.dp),
            ) {
                if (state.isRunningTerminal) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = "运行命令")
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(22.dp),
            color = AppSurfaces.cardContainer(),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            val out = state.terminalOutput
            if (out == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "选择上方快捷命令或输入指令，即可远程在电脑工作区执行",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(AppSurfaces.nestedContainer())
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "$ ${state.lastTerminalCommand}",
                            style = CodeTextStyle,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Surface(
                            shape = CircleShape,
                            color = if (out.exitCode == 0) MaterialTheme.colorScheme.tertiaryContainer
                            else MaterialTheme.colorScheme.errorContainer,
                        ) {
                            Text(
                                text = "exit ${out.exitCode} · ${out.durationMs}ms",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (out.exitCode == 0) MaterialTheme.colorScheme.onTertiaryContainer
                                else MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(14.dp),
                    ) {
                        if (out.stdout.isNotBlank()) {
                            Text(out.stdout, style = CodeTextStyle, color = MaterialTheme.colorScheme.onSurface)
                        }
                        if (out.stderr.isNotBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(out.stderr, style = CodeTextStyle, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}

package com.antigravity.remote.ui.screens

import android.net.Uri
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.FileDownloadItem
import com.antigravity.remote.data.FileDownloadStatus
import com.antigravity.remote.data.FileEntry
import com.antigravity.remote.ui.MainUiState
import com.antigravity.remote.ui.components.EmptyStateView
import com.antigravity.remote.ui.components.GoogleSectionCard
import com.antigravity.remote.ui.components.SectionHeader
import com.antigravity.remote.ui.components.TonalSegmentedControl
import com.antigravity.remote.ui.components.TonalTextField
import com.antigravity.remote.ui.components.WorkspaceFilePreviewDialog
import com.antigravity.remote.ui.components.expressiveGroupShape
import com.antigravity.remote.ui.components.formatReadableFileSize
import com.antigravity.remote.ui.components.resolveFileVisualMeta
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
    onSearchFilesChange: (String) -> Unit,
    onToggleShowIgnoredFiles: () -> Unit,
    onOpenFile: (FileEntry) -> Unit,
    onOpenFileByPath: (String) -> Unit,
    onCloseFile: () -> Unit,
    onDownloadFile: (FileEntry) -> Unit,
    onCancelDownload: (String) -> Unit,
    onDismissDownloadBanner: () -> Unit,
    onLoadFullTextPreview: () -> Unit,
    onForceLoadLargePreview: () -> Unit,
    onRetryPreview: () -> Unit,
    onOpenLocalFile: (Uri, String, String) -> Unit,
    onShareLocalFile: (Uri, String, String) -> Unit,
    onMentionInChat: (String) -> Unit,
    onRefreshGit: () -> Unit,
    onRunCommand: (String) -> Unit,
    onClearTerminal: () -> Unit = {},
    onSendTerminalToChat: () -> Unit = {},
    subTab: Int = 0,
    onSelectSubTab: (Int) -> Unit = {},
    filesListState: LazyListState = rememberLazyListState(),
    gitScrollState: ScrollState = rememberScrollState(),
) {
    var showWsPicker by remember { mutableStateOf(false) }
    var terminalInput by rememberSaveable { mutableStateOf("") }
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
                onSelectSubTab(idx)
                if (idx == 1) onRefreshGit()
            },
            trackColor = AppSurfaces.cardContainer(),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )

        when (subTab) {
            0 -> FilesBrowserPane(
                state = state,
                listState = filesListState,
                onNavigateFiles = onNavigateFiles,
                onSearchFilesChange = onSearchFilesChange,
                onToggleShowIgnoredFiles = onToggleShowIgnoredFiles,
                onOpenFile = onOpenFile,
                onDownloadFile = onDownloadFile,
                onCancelDownload = onCancelDownload,
                onDismissDownloadBanner = onDismissDownloadBanner,
                onOpenLocalFile = onOpenLocalFile,
                onShareLocalFile = onShareLocalFile,
            )
            1 -> GitChangesPane(
                state = state,
                scrollState = gitScrollState,
                onOpenChangedFile = onOpenFileByPath,
            )
            2 -> QuickTerminalPane(
                state = state,
                input = terminalInput,
                onInputChange = { terminalInput = it },
                onRun = { cmd ->
                    onRunCommand(cmd)
                    terminalInput = ""
                },
                onClearOutput = onClearTerminal,
                onSendToChat = onSendTerminalToChat,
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

    state.filePreview?.let { preview ->
        val dlKey = "${preview.workspace}|${preview.entry.relativePath}"
        val activeDl = state.fileDownloads[dlKey]
        WorkspaceFilePreviewDialog(
            preview = preview,
            activeDownload = activeDl,
            onDismiss = onCloseFile,
            onMentionInChat = onMentionInChat,
            onDownloadToLocal = { onDownloadFile(preview.entry) },
            onLoadFullText = onLoadFullTextPreview,
            onForceLoadLargePreview = onForceLoadLargePreview,
            onRetry = onRetryPreview,
            onOpenLocalFile = onOpenLocalFile,
            onShareLocalFile = onShareLocalFile,
        )
    }
}

@Composable
private fun FilesBrowserPane(
    state: MainUiState,
    listState: LazyListState,
    onNavigateFiles: (String) -> Unit,
    onSearchFilesChange: (String) -> Unit,
    onToggleShowIgnoredFiles: () -> Unit,
    onOpenFile: (FileEntry) -> Unit,
    onDownloadFile: (FileEntry) -> Unit,
    onCancelDownload: (String) -> Unit,
    onDismissDownloadBanner: () -> Unit,
    onOpenLocalFile: (Uri, String, String) -> Unit,
    onShareLocalFile: (Uri, String, String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        // Project file search bar
        TonalTextField(
            value = state.fileSearchQuery,
            onValueChange = onSearchFilesChange,
            placeholder = {
                Text(
                    "搜索工作区文件…",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
            trailingIcon = {
                if (state.fileSearchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchFilesChange("") }) {
                        Icon(Icons.Rounded.Close, contentDescription = "清除搜索", modifier = Modifier.size(18.dp))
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

        // Breadcrumb & filter bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.currentFilePath.isNotBlank() && state.fileSearchQuery.isBlank()) {
                AssistChip(
                    onClick = {
                        val parent = state.currentFilePath.substringBeforeLast('/', "")
                        onNavigateFiles(parent)
                    },
                    label = { Text("上级") },
                    leadingIcon = { Icon(Icons.Rounded.ArrowUpward, contentDescription = null, modifier = Modifier.size(15.dp)) },
                    shape = CircleShape,
                    border = null,
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = AppSurfaces.cardContainer(),
                    ),
                )
                AssistChip(
                    onClick = { onNavigateFiles("") },
                    label = { Text("根目录") },
                    shape = CircleShape,
                    border = null,
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = AppSurfaces.cardContainer(),
                    ),
                )
            }

            FilterChip(
                selected = state.showIgnoredFiles,
                onClick = onToggleShowIgnoredFiles,
                label = { Text("显示忽略目录 (node_modules / build)") },
                leadingIcon = if (state.showIgnoredFiles) {
                    { Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(15.dp)) }
                } else null,
                shape = CircleShape,
            )

            if (state.currentFilePath.isNotBlank() && state.fileSearchQuery.isBlank()) {
                Text(
                    text = state.currentFilePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Active / Completed Local Download Banner
        state.latestDownloadBanner?.let { banner ->
            DownloadStatusBanner(
                item = banner,
                onCancel = { onCancelDownload(banner.id) },
                onDismiss = onDismissDownloadBanner,
                onOpen = {
                    banner.savedUriString?.let { rawUri ->
                        runCatching { Uri.parse(rawUri) }.getOrNull()?.let { uri ->
                            onOpenLocalFile(uri, banner.mimeType, banner.fileName)
                        }
                    }
                },
                onShare = {
                    banner.savedUriString?.let { rawUri ->
                        runCatching { Uri.parse(rawUri) }.getOrNull()?.let { uri ->
                            onShareLocalFile(uri, banner.mimeType, banner.fileName)
                        }
                    }
                },
            )
        }

        if (state.isLoadingFiles) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (state.fileEntries.isEmpty()) {
            EmptyStateView(
                icon = if (state.fileSearchQuery.isNotBlank()) Icons.Rounded.SearchOff else Icons.Rounded.FolderOff,
                title = if (state.fileSearchQuery.isNotBlank()) "未找到匹配文件" else "目录为空",
                subtitle = if (state.fileSearchQuery.isNotBlank()) {
                    "尝试更换关键词，或开启「显示忽略目录」"
                } else {
                    "该目录下没有可显示的文件"
                },
            )
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(state.fileEntries, key = { it.relativePath }) { entry ->
                    val dlKey = "${state.selectedWorkspace}|${entry.relativePath}"
                    val dlItem = state.fileDownloads[dlKey]
                    FileEntryRow(
                        entry = entry,
                        showRelativePath = state.fileSearchQuery.isNotBlank(),
                        downloadItem = dlItem,
                        onClick = { onOpenFile(entry) },
                        onDownloadClick = {
                            if (dlItem?.status == FileDownloadStatus.COMPLETED && dlItem.savedUriString != null) {
                                runCatching { Uri.parse(dlItem.savedUriString) }.getOrNull()?.let { uri ->
                                    onOpenLocalFile(uri, dlItem.mimeType, dlItem.fileName)
                                }
                            } else if (dlItem?.status == FileDownloadStatus.DOWNLOADING) {
                                onCancelDownload(dlKey)
                            } else {
                                onDownloadFile(entry)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun FileEntryRow(
    entry: FileEntry,
    showRelativePath: Boolean,
    downloadItem: FileDownloadItem?,
    onClick: () -> Unit,
    onDownloadClick: () -> Unit,
) {
    val visual = remember(entry) { if (entry.isDirectory) null else resolveFileVisualMeta(entry) }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = AppSurfaces.cardContainer(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (entry.isDirectory) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                    modifier = Modifier.size(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Rounded.Folder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                }
            } else {
                val meta = visual!!
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = meta.accentColor.copy(alpha = 0.14f),
                    modifier = Modifier.size(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            meta.icon,
                            contentDescription = null,
                            tint = meta.accentColor,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (entry.isDirectory) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showRelativePath && entry.relativePath != entry.name) {
                    Text(
                        text = entry.relativePath,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!entry.isDirectory) {
                    val meta = visual!!
                    val sub = when (downloadItem?.status) {
                        FileDownloadStatus.DOWNLOADING -> {
                            val pct = if (downloadItem.totalBytes > 0L) " ${(downloadItem.progress * 100).toInt()}%" else ""
                            "下载中$pct · ${formatReadableFileSize(downloadItem.downloadedBytes)}"
                        }
                        FileDownloadStatus.COMPLETED -> "${meta.label} · ${formatReadableFileSize(entry.size)} · 已下载"
                        else -> "${meta.label} · ${formatReadableFileSize(entry.size)}"
                    }
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (downloadItem?.status == FileDownloadStatus.COMPLETED) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (entry.isDirectory) {
                Icon(
                    Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 6.dp),
                )
            } else {
                IconButton(onClick = onDownloadClick) {
                    when (downloadItem?.status) {
                        FileDownloadStatus.DOWNLOADING -> {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(26.dp)) {
                                if (downloadItem.totalBytes > 0L) {
                                    CircularProgressIndicator(
                                        progress = { downloadItem.progress },
                                        modifier = Modifier.size(22.dp),
                                        strokeWidth = 2.5.dp,
                                    )
                                } else {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.5.dp,
                                    )
                                }
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = "取消下载",
                                    modifier = Modifier.size(12.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        FileDownloadStatus.COMPLETED -> {
                            Icon(
                                Icons.Rounded.DownloadDone,
                                contentDescription = "已下载，点击打开",
                                tint = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.size(21.dp),
                            )
                        }
                        else -> {
                            Icon(
                                Icons.Rounded.Download,
                                contentDescription = "下载到手机本地",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(21.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadStatusBanner(
    item: FileDownloadItem,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
) {
    val containerColor = when (item.status) {
        FileDownloadStatus.COMPLETED -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.75f)
        FileDownloadStatus.FAILED -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f)
        else -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
    }
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = when (item.status) {
                        FileDownloadStatus.COMPLETED -> Icons.Rounded.DownloadDone
                        FileDownloadStatus.FAILED -> Icons.Rounded.ErrorOutline
                        else -> Icons.Rounded.Downloading
                    },
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.fileName,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when (item.status) {
                            FileDownloadStatus.DOWNLOADING -> {
                                val pct = if (item.totalBytes > 0L) "${(item.progress * 100).toInt()}% · " else ""
                                "正在下载 $pct${formatReadableFileSize(item.downloadedBytes)}"
                            }
                            FileDownloadStatus.COMPLETED -> "已保存至 ${item.savedDisplayPath ?: "Download/Antigravity"}"
                            FileDownloadStatus.FAILED -> item.error ?: "下载失败"
                            FileDownloadStatus.CANCELLED -> "已取消下载"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                when (item.status) {
                    FileDownloadStatus.DOWNLOADING -> {
                        TextButton(onClick = onCancel, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text("取消")
                        }
                    }
                    FileDownloadStatus.COMPLETED -> {
                        TextButton(onClick = onOpen, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text("打开")
                        }
                        IconButton(onClick = onShare, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.Share, contentDescription = "分享", modifier = Modifier.size(17.dp))
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.Close, contentDescription = "关闭", modifier = Modifier.size(17.dp))
                        }
                    }
                    else -> {
                        IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.Close, contentDescription = "关闭", modifier = Modifier.size(17.dp))
                        }
                    }
                }
            }
            if (item.status == FileDownloadStatus.DOWNLOADING) {
                Spacer(Modifier.height(6.dp))
                if (item.totalBytes > 0L) {
                    LinearProgressIndicator(
                        progress = { item.progress },
                        modifier = Modifier.fillMaxWidth().clip(CircleShape),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().clip(CircleShape))
                }
            }
        }
    }
}

@Composable
private fun GitChangesPane(
    state: MainUiState,
    scrollState: ScrollState,
    onOpenChangedFile: (String) -> Unit,
) {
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
            .verticalScroll(scrollState)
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

        if (git.changes.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = AppSurfaces.cardContainer(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier.size(42.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.CheckCircleOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "工作树干净",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "当前分支 ${git.branch} 没有未提交的本地更改",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(title = "变更列表（点击可预览文件）")
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    git.changes.forEachIndexed { idx, ch ->
                        val isDeleted = ch.status.contains("D")
                        Surface(
                            onClick = { if (!isDeleted) onOpenChangedFile(ch.path) },
                            enabled = !isDeleted,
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
                                    isDeleted -> MaterialTheme.colorScheme.error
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
                                    modifier = Modifier.weight(1f),
                                )
                                if (!isDeleted) {
                                    Icon(
                                        Icons.Rounded.Visibility,
                                        contentDescription = "预览",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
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

        if (git.recentCommits.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(title = "最近提交")
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    git.recentCommits.forEachIndexed { idx, commit ->
                        Surface(
                            shape = expressiveGroupShape(idx, git.recentCommits.size),
                            color = AppSurfaces.cardContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                                ) {
                                    Text(
                                        text = commit.hash,
                                        style = CodeTextStyle,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = commit.subject,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val metaLine = listOfNotNull(
                                        commit.author.takeIf { it.isNotBlank() },
                                        commit.relativeTime.takeIf { it.isNotBlank() },
                                    ).joinToString(" · ")
                                    if (metaLine.isNotBlank()) {
                                        Text(
                                            text = metaLine,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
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

@Composable
private fun QuickTerminalPane(
    state: MainUiState,
    input: String,
    onInputChange: (String) -> Unit,
    onRun: (String) -> Unit,
    onClearOutput: () -> Unit,
    onSendToChat: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val quickCmds = listOf("git status", "git log -n 5 --oneline", "agy --version", "dir")
    var wrapLines by rememberSaveable { mutableStateOf(true) }
    var copiedOutput by remember(state.terminalOutput, state.lastTerminalCommand) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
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

        if (state.terminalHistory.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Rounded.History,
                    contentDescription = "历史命令",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
                state.terminalHistory.forEach { pastCmd ->
                    AssistChip(
                        onClick = { onInputChange(pastCmd) },
                        label = {
                            Text(
                                pastCmd,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 180.dp),
                            )
                        },
                        shape = CircleShape,
                        border = null,
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = AppSurfaces.nestedContainer(),
                        ),
                    )
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TonalTextField(
                value = input,
                onValueChange = onInputChange,
                placeholder = { Text("在工作区执行 Shell 命令…", maxLines = 1, overflow = TextOverflow.Ellipsis) },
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
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "选择上方快捷命令或输入指令，即可远程在电脑工作区执行",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Header row: command + exit badge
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
                        Spacer(Modifier.width(8.dp))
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

                    // Action toolbar: wrap toggle, copy, send to Antigravity, clear
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(AppSurfaces.nestedContainer().copy(alpha = 0.55f))
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        FilterChip(
                            selected = wrapLines,
                            onClick = { wrapLines = !wrapLines },
                            label = { Text("自动换行", style = MaterialTheme.typography.labelSmall) },
                            leadingIcon = {
                                Icon(
                                    Icons.AutoMirrored.Rounded.WrapText,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                            shape = CircleShape,
                            border = null,
                            modifier = Modifier.height(30.dp),
                        )
                        AssistChip(
                            onClick = {
                                val combined = buildString {
                                    append("$ ").append(state.lastTerminalCommand).append('\n')
                                    if (out.stdout.isNotBlank()) append(out.stdout.trimEnd()).append('\n')
                                    if (out.stderr.isNotBlank()) append(out.stderr.trimEnd())
                                }.trimEnd()
                                clipboard.setText(AnnotatedString(combined))
                                copiedOutput = true
                            },
                            label = { Text(if (copiedOutput) "已复制" else "复制", style = MaterialTheme.typography.labelSmall) },
                            leadingIcon = {
                                Icon(
                                    if (copiedOutput) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                            shape = CircleShape,
                            border = null,
                            colors = AssistChipDefaults.assistChipColors(containerColor = AppSurfaces.cardContainer()),
                            modifier = Modifier.height(30.dp),
                        )
                        AssistChip(
                            onClick = onSendToChat,
                            label = { Text("AI 排查", style = MaterialTheme.typography.labelSmall) },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                            shape = CircleShape,
                            border = null,
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
                                labelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            ),
                            modifier = Modifier.height(30.dp),
                        )
                        AssistChip(
                            onClick = onClearOutput,
                            label = { Text("清空", style = MaterialTheme.typography.labelSmall) },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.DeleteOutline,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                            shape = CircleShape,
                            border = null,
                            colors = AssistChipDefaults.assistChipColors(containerColor = AppSurfaces.cardContainer()),
                            modifier = Modifier.height(30.dp),
                        )
                    }

                    val outputModifier = if (wrapLines) {
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(14.dp)
                    } else {
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(14.dp)
                    }

                    SelectionContainer {
                        Column(modifier = outputModifier) {
                            if (out.stdout.isNotBlank()) {
                                Text(
                                    text = out.stdout,
                                    style = CodeTextStyle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    softWrap = wrapLines,
                                )
                            }
                            if (out.stderr.isNotBlank()) {
                                if (out.stdout.isNotBlank()) Spacer(Modifier.height(8.dp))
                                Text(
                                    text = out.stderr,
                                    style = CodeTextStyle,
                                    color = MaterialTheme.colorScheme.error,
                                    softWrap = wrapLines,
                                )
                            }
                            if (out.stdout.isBlank() && out.stderr.isBlank()) {
                                Text(
                                    text = "(无输出)",
                                    style = CodeTextStyle,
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

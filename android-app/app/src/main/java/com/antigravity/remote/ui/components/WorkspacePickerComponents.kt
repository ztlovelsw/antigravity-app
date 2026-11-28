package com.antigravity.remote.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.HostDirectoryEntry
import com.antigravity.remote.ui.MainUiState
import com.antigravity.remote.ui.theme.AppSurfaces
import com.antigravity.remote.ui.theme.CodeTextStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostDirectoryPickerSheet(
    state: MainUiState,
    onDismiss: () -> Unit,
    onBrowse: (String) -> Unit,
    onCreateFolder: (String) -> Unit,
    onSelectDirectory: (path: String, alreadyTrusted: Boolean) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val browse = state.hostDirBrowse
    var pathInput by remember { mutableStateOf("") }
    var showNewFolderDialog by remember { mutableStateOf(false) }

    LaunchedEffect(browse?.currentPath) {
        pathInput = browse?.currentPath.orEmpty()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "选择本机目录新建工作区",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "浏览电脑 (${state.status?.hostName ?: "PC"}) 目录并选择工作区位置",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (browse != null && !browse.isRootView && browse.currentPath.isNotBlank()) {
                    FilledTonalIconButton(
                        onClick = { showNewFolderDialog = true },
                        enabled = !state.isCreatingHostDir,
                    ) {
                        Icon(
                            Icons.Rounded.CreateNewFolder,
                            contentDescription = "新建文件夹",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            // Quick Shortcuts Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = browse?.isRootView == true,
                    onClick = { onBrowse("") },
                    label = { Text("磁盘根目录") },
                    leadingIcon = {
                        Icon(Icons.Rounded.Storage, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    shape = CircleShape,
                    border = null,
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = AppSurfaces.sheetCardContainer(),
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    ),
                )
                browse?.shortcuts.orEmpty().forEach { sc ->
                    val isCurrent = browse?.currentPath.equals(sc.path, ignoreCase = true)
                    FilterChip(
                        selected = isCurrent,
                        onClick = { onBrowse(sc.path) },
                        label = { Text(sc.label) },
                        leadingIcon = {
                            Icon(Icons.Rounded.FolderSpecial, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        shape = CircleShape,
                        border = null,
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = AppSurfaces.sheetCardContainer(),
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        ),
                    )
                }
            }

            // Direct Path Input Bar
            TonalTextField(
                value = pathInput,
                onValueChange = { pathInput = it },
                placeholder = { Text("输入电脑目录路径，例如 D:\\Projects") },
                singleLine = true,
                shape = RoundedCornerShape(18.dp),
                containerColor = AppSurfaces.sheetCardContainer(),
                textStyle = MaterialTheme.typography.bodyMedium,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(
                    onGo = {
                        if (pathInput.isNotBlank()) onBrowse(pathInput.trim())
                    },
                ),
                trailingIcon = {
                    IconButton(
                        onClick = { onBrowse(pathInput.trim()) },
                        enabled = pathInput.isNotBlank() && !state.isLoadingHostDirs,
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = "前往路径")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            // Back-to-parent & current directory status row
            if (browse != null && !browse.isRootView) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (browse.parentPath != null) {
                        AssistChip(
                            onClick = { onBrowse(browse.parentPath) },
                            label = { Text(if (browse.parentPath.isEmpty()) "返回磁盘列表" else "返回上级") },
                            leadingIcon = {
                                Icon(Icons.Rounded.ArrowUpward, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            shape = CircleShape,
                            border = null,
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = AppSurfaces.sheetCardContainer(),
                            ),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (browse.currentIsTrusted) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.VerifiedUser,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.size(13.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = "已信任",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            // Error notice
            if (!state.hostDirError.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = state.hostDirError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            // Subdirectories list
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = AppSurfaces.sheetCardContainer(),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 220.dp, max = 340.dp),
            ) {
                when {
                    state.isLoadingHostDirs -> {
                        Box(modifier = Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                    browse == null || browse.entries.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp)
                                .padding(horizontal = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    Icons.Rounded.FolderOpen,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                    modifier = Modifier.size(34.dp),
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "当前目录下暂无子文件夹",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "可直接选择下方当前目录，或点击右上角新建文件夹",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    else -> {
                        LazyColumn(
                            contentPadding = PaddingValues(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(browse.entries, key = { it.fullPath }) { entry ->
                                HostDirectoryRow(
                                    entry = entry,
                                    onOpen = { onBrowse(entry.fullPath) },
                                    onPick = { onSelectDirectory(entry.fullPath, entry.isTrusted) },
                                )
                            }
                        }
                    }
                }
            }

            // Sticky bottom action button for selecting current directory
            if (browse != null && !browse.isRootView && browse.currentPath.isNotBlank()) {
                Button(
                    onClick = { onSelectDirectory(browse.currentPath, browse.currentIsTrusted) },
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                ) {
                    Icon(Icons.Rounded.CheckCircleOutline, contentDescription = null, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "选择当前目录 (${shortWorkspaceName(browse.currentPath)})",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }

    if (showNewFolderDialog) {
        var folderName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            icon = {
                Icon(
                    Icons.Rounded.CreateNewFolder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            },
            title = { Text("新建文件夹", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "将在以下路径中创建新文件夹：\n${browse?.currentPath.orEmpty()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TonalTextField(
                        value = folderName,
                        onValueChange = { folderName = it },
                        label = { Text("文件夹名称") },
                        placeholder = { Text("例如 my-new-workspace") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (folderName.isNotBlank()) {
                            onCreateFolder(folderName.trim())
                            showNewFolderDialog = false
                        }
                    },
                    enabled = folderName.isNotBlank(),
                ) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialog = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun HostDirectoryRow(
    entry: HostDirectoryEntry,
    onOpen: () -> Unit,
    onPick: () -> Unit,
) {
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (entry.isDrive) Icons.Rounded.Storage else Icons.Rounded.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = entry.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (entry.isTrusted) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                        ) {
                            Text(
                                text = "已信任",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                if (entry.isDrive) {
                    Text(
                        text = entry.fullPath,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!entry.isDrive) {
                TextButton(
                    onClick = onPick,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("选择", style = MaterialTheme.typography.labelLarge)
                }
            }
            Icon(
                Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
fun TrustWorkspaceConfirmDialog(
    workspacePath: String,
    alreadyTrusted: Boolean,
    isTrusting: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = {
            if (!isTrusting) onDismiss()
        },
        icon = {
            Icon(
                imageVector = Icons.Rounded.VerifiedUser,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
        },
        title = {
            Text(
                text = "确认信任工作区目录",
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.FolderOpen,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = shortWorkspaceName(workspacePath),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = workspacePath,
                                style = CodeTextStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Text(
                    text = if (alreadyTrusted) {
                        "该目录已在电脑端 Antigravity 受信任工作区列表中。确认后将立即切换到此工作区。"
                    } else {
                        "是否信任该电脑本机目录并将其新建为 Antigravity 工作区？信任后，Antigravity 将被允许在此目录中读取和修改文件、检索 Git 状态及执行终端命令，并自动写入电脑端受信任工作区列表。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                if (!alreadyTrusted) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "请仅信任来源可靠的项目与代码目录。",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !isTrusting,
                shape = CircleShape,
            ) {
                if (isTrusting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("正在确认…")
                } else {
                    Text(if (alreadyTrusted) "确认并切换" else "确认信任并新建")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isTrusting,
            ) {
                Text("取消")
            }
        },
    )
}

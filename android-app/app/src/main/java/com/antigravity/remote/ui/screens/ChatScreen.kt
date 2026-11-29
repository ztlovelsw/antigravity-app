package com.antigravity.remote.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.*
import com.antigravity.remote.ui.MainUiState
import com.antigravity.remote.ui.PrependEntryDescriptor
import com.antigravity.remote.ui.StreamScrollSignal
import com.antigravity.remote.ui.applyPrependScrollWithMeasurement
import com.antigravity.remote.ui.collectAutoScrollSignals
import com.antigravity.remote.ui.computeBottomScrollTargetIndex
import com.antigravity.remote.ui.components.*
import com.antigravity.remote.ui.theme.AppSurfaces
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: MainUiState,
    onOpenDrawer: () -> Unit,
    onComposerChange: (String) -> Unit,
    onAppendComposer: (String) -> Unit,
    onAddAttachments: (List<Uri>) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onSend: (String?) -> Unit,
    onAbort: () -> Unit,
    onNewChat: () -> Unit,
    onLoadOlderMessages: () -> Unit = {},
    onSelectModelAndEffort: (ModelItem, String) -> Unit,
    onSelectMode: (String) -> Unit,
    onSelectEffort: (String) -> Unit,
    onToggleSandbox: (Boolean) -> Unit,
    onSelectWorkspace: (String) -> Unit,
    onNewWorkspace: () -> Unit,
    onReconnect: () -> Unit,
    onOpenArtifact: (ArtifactItem) -> Unit,
    onCloseArtifact: () -> Unit,
    onRefreshContext: (Boolean) -> Unit,
    onRefreshQuota: (Boolean) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val listState = rememberLazyListState()

    var showModelSheet by remember { mutableStateOf(false) }
    var showSlashSheet by remember { mutableStateOf(false) }
    var showFileMentionSheet by remember { mutableStateOf(false) }
    var showArtifactsSheet by remember { mutableStateOf(false) }
    var showWorkspaceSheet by remember { mutableStateOf(false) }
    var showModeEffortSheet by remember { mutableStateOf(false) }
    var showAttachMenu by remember { mutableStateOf(false) }
    var showSandboxMenu by remember { mutableStateOf(false) }
    var showContextSheet by remember { mutableStateOf(false) }
    var showQuotaSheet by remember { mutableStateOf(false) }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 6),
    ) { uris ->
        if (uris.isNotEmpty()) onAddAttachments(uris)
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) onAddAttachments(uris)
    }

    val selectedModelLabel = remember(state.models, state.selectedModel) {
        state.models.firstOrNull { it.id == state.selectedModel }?.label ?: state.selectedModel
    }

    val messageGrouper = remember { IncrementalMessageGrouper() }
    val displayEntries = remember(state.messages) { messageGrouper.group(state.messages) }
    val coroutineScope = rememberCoroutineScope()

    val isNearBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            if (total == 0) {
                true
            } else {
                val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= total - 2
            }
        }
    }

    val currentMessages by rememberUpdatedState(state.messages)
    val currentEntries by rememberUpdatedState(displayEntries)
    val currentHasMore by rememberUpdatedState(state.hasMoreMessages)
    val currentConvId by rememberUpdatedState(state.currentConversationId)
    val currentIsLoadingOlder by rememberUpdatedState(state.isLoadingOlderMessages)

    var prevScrollEntries by remember { mutableStateOf<List<PrependEntryDescriptor>>(emptyList()) }
    var pendingPrependAnchorMsgId by remember { mutableStateOf<String?>(null) }
    var pendingPrependAnchorOffset by remember { mutableIntStateOf(0) }
    var pendingPrependAnchorExpanded by remember { mutableStateOf(false) }
    var pendingPrependAnchorHeightPx by remember { mutableIntStateOf(0) }
    var isApplyingPrependScroll by remember { mutableStateOf(false) }
    var prependRestoreEpoch by remember { mutableLongStateOf(0L) }
    val toolGroupExpansionOverrides = remember(state.currentConversationId) { mutableStateMapOf<String, Boolean>() }
    val toolDetailExpansionOverrides = remember(state.currentConversationId) { mutableStateMapOf<String, Boolean>() }
    val entryMeasuredHeightsPx = remember(state.currentConversationId) { mutableStateMapOf<String, Int>() }

    LaunchedEffect(state.currentConversationId) {
        prevScrollEntries = currentEntries.map { PrependEntryDescriptor(it.key, it.memberMessageIds) }
        pendingPrependAnchorMsgId = null
        pendingPrependAnchorOffset = 0
        pendingPrependAnchorExpanded = false
        pendingPrependAnchorHeightPx = 0

        snapshotFlow {
            Triple(
                currentEntries.map { PrependEntryDescriptor(it.key, it.memberMessageIds) },
                currentHasMore,
                currentIsLoadingOlder,
            )
        }
            .distinctUntilChanged()
            .collect { (nextDescriptors, hasMoreNow, isLoadingOlderNow) ->
                val prevSnapshot = prevScrollEntries
                val capturedAnchorMsgId = pendingPrependAnchorMsgId
                val capturedAnchorOffset = pendingPrependAnchorOffset
                val capturedAnchorExpanded = pendingPrependAnchorExpanded
                val capturedOldHeightPx = pendingPrependAnchorHeightPx
                val currentTopVisibleKey = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key as? String
                val totalItems = (if (hasMoreNow) 1 else 0) + nextDescriptors.size + 1

                prevScrollEntries = nextDescriptors
                isApplyingPrependScroll = true
                val appliedTarget = try {
                    applyPrependScrollWithMeasurement(
                        prevEntries = prevSnapshot,
                        newEntries = nextDescriptors,
                        newHasMore = hasMoreNow,
                        anchorMessageId = capturedAnchorMsgId,
                        anchorOffset = capturedAnchorOffset,
                        currentTopVisibleKey = currentTopVisibleKey,
                        anchorEntryExpanded = capturedAnchorExpanded,
                        oldAnchorHeightPx = capturedOldHeightPx,
                        scrollToIndexAndOffset = { idx, offset ->
                            val safeIdx = idx.coerceIn(0, (totalItems - 1).coerceAtLeast(0))
                            listState.scrollToItem(safeIdx, offset.coerceAtLeast(0))
                        },
                        awaitUpdatedHeightPx = { anchorKey, minHeightExclusive ->
                            val existing = entryMeasuredHeightsPx[anchorKey]
                            if (existing != null && existing > minHeightExclusive) {
                                existing
                            } else {
                                withTimeoutOrNull(400L) {
                                    snapshotFlow { entryMeasuredHeightsPx[anchorKey] }
                                        .first { it != null && it > minHeightExclusive }
                                } ?: entryMeasuredHeightsPx[anchorKey]
                            }
                        },
                    )
                } finally {
                    if (capturedAnchorMsgId != null || isLoadingOlderNow) {
                        prependRestoreEpoch++
                    }
                    isApplyingPrependScroll = false
                }
                if (appliedTarget != null) {
                    prependRestoreEpoch++
                }
                if (appliedTarget != null || (capturedAnchorMsgId != null && !isLoadingOlderNow)) {
                    pendingPrependAnchorMsgId = null
                    pendingPrependAnchorOffset = 0
                    pendingPrependAnchorExpanded = false
                    pendingPrependAnchorHeightPx = 0
                }
            }
    }

    LaunchedEffect(listState) {
        collectAutoScrollSignals(
            signals = snapshotFlow {
                val last = currentMessages.lastOrNull()
                StreamScrollSignal(
                    convId = currentConvId,
                    itemCount = currentEntries.size,
                    tailKey = last?.let { "${it.id}:${it.content.length}:${it.thought?.length ?: 0}:${it.isStreaming}" },
                    nearBottom = isNearBottom,
                    isStreaming = last?.isStreaming == true,
                    suppressForPrepend = isApplyingPrependScroll || pendingPrependAnchorMsgId != null || currentIsLoadingOlder,
                    prependEpoch = prependRestoreEpoch,
                )
            },
            streamThrottleMs = 80L,
            onScrollToBottom = { signal ->
                val targetIndex = computeBottomScrollTargetIndex(
                    totalLayoutItems = listState.layoutInfo.totalItemsCount,
                    displayEntryCount = signal.itemCount,
                    hasMoreMessages = currentHasMore,
                )
                if (signal.isStreaming) {
                    listState.scrollToItem(targetIndex)
                } else {
                    listState.animateScrollToItem(targetIndex)
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Ultra-compact Top Bar to maximize conversation viewport
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .height(48.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onOpenDrawer,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    Icons.Rounded.Menu,
                    contentDescription = "打开侧边栏",
                    modifier = Modifier.size(22.dp),
                )
            }

            Surface(
                onClick = { showModelSheet = true },
                shape = CircleShape,
                color = AppSurfaces.chatCardContainer(),
                modifier = Modifier.weight(1f, fill = false),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    AntigravitySparkle(size = 16.dp, animated = state.activeRunId != null)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = selectedModelLabel,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(2.dp))
                    Icon(
                        Icons.Rounded.KeyboardArrowDown,
                        contentDescription = "选择模型",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.weight(1f))

            if (state.artifacts.isNotEmpty()) {
                BadgedBox(
                    badge = {
                        Badge(containerColor = MaterialTheme.colorScheme.primary) {
                            Text(state.artifacts.size.toString())
                        }
                    },
                ) {
                    IconButton(
                        onClick = { showArtifactsSheet = true },
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            Icons.Rounded.Description,
                            contentDescription = "Artifacts",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            IconButton(
                onClick = onNewChat,
                modifier = Modifier.size(38.dp),
            ) {
                Icon(
                    Icons.Rounded.EditNote,
                    contentDescription = "新建对话",
                    modifier = Modifier.size(21.dp),
                )
            }

            ConnectionStatusPill(
                state = state.wsState,
                latencyMs = state.latencyMs,
                onClick = onReconnect,
                modifier = Modifier.padding(end = 6.dp),
            )
        }

        // Main Chat Canvas (maximized vertical viewport)
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (state.isLoadingMessages) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (displayEntries.isEmpty()) {
                ChatWelcomeCanvas(
                    hostName = state.status?.hostName ?: "PC",
                    workspaceName = shortWorkspaceName(state.selectedWorkspace),
                    onQuickPrompt = { prompt ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSend(prompt)
                    },
                )
            } else {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    if (state.hasMoreMessages) {
                        item(key = "load-older-messages") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                TextButton(
                                    onClick = {
                                        val visible = listState.layoutInfo.visibleItemsInfo
                                        val topEntryItem = visible.firstOrNull { item ->
                                            val k = item.key as? String
                                            k != null && k != "load-older-messages" && k != "bottom-spacer"
                                        }
                                        val topEntryKey = topEntryItem?.key as? String
                                        val topEntry = displayEntries.firstOrNull { it.key == topEntryKey }
                                            ?: displayEntries.firstOrNull()
                                        pendingPrependAnchorMsgId = topEntry?.memberMessageIds?.firstOrNull()
                                        pendingPrependAnchorExpanded = if (topEntry is ChatDisplayEntry.ToolGroup) {
                                            topEntry.tools.firstNotNullOfOrNull { toolGroupExpansionOverrides[it.id] }
                                                ?: !state.prefs.collapseToolCallsByDefault
                                        } else {
                                            false
                                        }
                                        pendingPrependAnchorHeightPx = topEntry?.let { entryMeasuredHeightsPx[it.key] } ?: 0
                                        pendingPrependAnchorOffset =
                                            if (topEntryItem != null && topEntryItem.index == listState.firstVisibleItemIndex) {
                                                listState.firstVisibleItemScrollOffset
                                            } else {
                                                0
                                            }
                                        onLoadOlderMessages()
                                    },
                                    enabled = !state.isLoadingOlderMessages,
                                ) {
                                    if (state.isLoadingOlderMessages) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            strokeWidth = 2.dp,
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text("加载更早消息…")
                                    } else {
                                        Icon(
                                            Icons.Rounded.History,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text("加载更早消息")
                                    }
                                }
                            }
                        }
                    }
                    items(displayEntries, key = { it.key }) { entry ->
                        when (entry) {
                            is ChatDisplayEntry.Single -> {
                                when (entry.msg.role) {
                                    "user" -> UserMessageBubble(entry.msg)
                                    else -> AssistantMessageBlock(entry.msg)
                                }
                            }
                            is ChatDisplayEntry.ToolGroup -> {
                                val groupExpanded = entry.tools.firstNotNullOfOrNull {
                                    toolGroupExpansionOverrides[it.id]
                                } ?: !state.prefs.collapseToolCallsByDefault
                                ToolCallGroupBlock(
                                    tools = entry.tools,
                                    groupExpanded = groupExpanded,
                                    onToggleExpanded = {
                                        val nextExpanded = !groupExpanded
                                        entry.tools.forEach { t ->
                                            toolGroupExpansionOverrides[t.id] = nextExpanded
                                        }
                                    },
                                    isToolDetailExpanded = { toolId ->
                                        toolDetailExpansionOverrides[toolId] ?: !state.prefs.collapseToolCallsByDefault
                                    },
                                    onToggleToolDetailExpanded = { toolId ->
                                        val curExpanded = toolDetailExpansionOverrides[toolId]
                                            ?: !state.prefs.collapseToolCallsByDefault
                                        toolDetailExpansionOverrides[toolId] = !curExpanded
                                    },
                                    modifier = Modifier.onSizeChanged { size ->
                                        entryMeasuredHeightsPx[entry.key] = size.height
                                    },
                                )
                            }
                        }
                    }
                    item(key = "bottom-spacer") { Spacer(Modifier.height(4.dp)) }
                }

                // Floating "Back to bottom" pill when user scrolls up to inspect history
                androidx.compose.animation.AnimatedVisibility(
                    visible = !isNearBottom,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 14.dp, bottom = 10.dp),
                ) {
                    SmallFloatingActionButton(
                        onClick = {
                            coroutineScope.launch {
                                if (displayEntries.isNotEmpty()) {
                                    val targetIndex = computeBottomScrollTargetIndex(
                                        totalLayoutItems = listState.layoutInfo.totalItemsCount,
                                        displayEntryCount = displayEntries.size,
                                        hasMoreMessages = state.hasMoreMessages,
                                    )
                                    listState.animateScrollToItem(targetIndex)
                                }
                            }
                        },
                        shape = CircleShape,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.primary,
                    ) {
                        Icon(
                            Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "回到底部",
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        }

        // Borderless Floating Composer with Tonal Grouping
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = AppSurfaces.chatCardContainer(),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                AnimatedVisibility(visible = state.pendingAttachments.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        state.pendingAttachments.forEach { att ->
                            PendingAttachmentChip(
                                attachment = att,
                                onRemove = { onRemoveAttachment(att.id) },
                            )
                        }
                    }
                }

                // Full-width Input Area
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 34.dp, max = 132.dp)
                        .padding(start = 16.dp, end = 14.dp, top = 10.dp, bottom = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (state.composerText.isEmpty()) {
                        Text(
                            text = if (state.pendingAttachments.isNotEmpty()) "添加关于附件的说明，或直接发送…" else "向 Antigravity 下达指令，或输入 / 调用技能…",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = state.composerText,
                        onValueChange = onComposerChange,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                // Compact Bottom Action Row: Input helpers + Icon-Only Workspace/Context/Quota/Mode/Sandbox + Send
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 6.dp, end = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        // 1. Attachments (Image / File)
                        Box {
                            IconButton(
                                onClick = { showAttachMenu = true },
                                enabled = !state.isUploadingAttachments && state.activeRunId == null,
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.AddPhotoAlternate,
                                    contentDescription = "发送图片或文件",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                            DropdownMenu(
                                expanded = showAttachMenu,
                                onDismissRequest = { showAttachMenu = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("选择图片 / 照片") },
                                    leadingIcon = { Icon(Icons.Rounded.PhotoLibrary, contentDescription = null) },
                                    onClick = {
                                        showAttachMenu = false
                                        imagePickerLauncher.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                        )
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("选择文件 (文档 / 代码 / PDF)") },
                                    leadingIcon = { Icon(Icons.Rounded.AttachFile, contentDescription = null) },
                                    onClick = {
                                        showAttachMenu = false
                                        filePickerLauncher.launch(arrayOf("*/*"))
                                    },
                                )
                            }
                        }

                        // 2. Slash Commands / Skills
                        IconButton(
                            onClick = { showSlashSheet = true },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(
                                Icons.Rounded.AutoAwesome,
                                contentDescription = "Slash 命令与技能",
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(18.dp),
                            )
                        }

                        // 3. @ Mention File
                        IconButton(
                            onClick = { showFileMentionSheet = true },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(
                                Icons.Rounded.AlternateEmail,
                                contentDescription = "引用工作区文件",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }

                        // Clean breathing gap & tonal pill grouping instead of vertical divider line
                        Spacer(Modifier.width(8.dp))

                        Surface(
                            shape = CircleShape,
                            color = AppSurfaces.chatNestedContainer().copy(alpha = 0.72f),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 3.dp, vertical = 1.dp),
                            ) {
                                // 4. Current Workspace (icon-only, click reveals workspace picker)
                                IconButton(
                                    onClick = { showWorkspaceSheet = true },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        Icons.Rounded.FolderOpen,
                                        contentDescription = "当前工作区：${shortWorkspaceName(state.selectedWorkspace)}",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }

                                // 5. Context Window Usage (icon-only ring, click reveals context detail sheet)
                                ContextUsageIconButton(
                                    contextUsage = state.contextUsage,
                                    onClick = {
                                        onRefreshContext(false)
                                        showContextSheet = true
                                    },
                                )

                                // 6. Quota & Reset Time (icon-only bolt, click reveals quota detail sheet)
                                QuotaIconButton(
                                    quota = state.quotaSummary,
                                    selectedModel = state.selectedModel,
                                    onClick = {
                                        onRefreshQuota(false)
                                        showQuotaSheet = true
                                    },
                                )

                                // 7. Execution Mode & Reasoning Effort (icon-only, click reveals mode/effort sheet)
                                IconButton(
                                    onClick = { showModeEffortSheet = true },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        Icons.Rounded.Tune,
                                        contentDescription = "执行模式与推理强度",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }

                                // 8. Sandbox Status (icon-only, click reveals status & toggle popover)
                                Box {
                                    IconButton(
                                        onClick = { showSandboxMenu = true },
                                        modifier = Modifier
                                            .size(32.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (state.sandboxEnabled) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
                                                else Color.Transparent,
                                            ),
                                    ) {
                                        Icon(
                                            if (state.sandboxEnabled) Icons.Rounded.VerifiedUser else Icons.Rounded.Shield,
                                            contentDescription = if (state.sandboxEnabled) "Sandbox 已开启" else "Sandbox 已关闭",
                                            tint = if (state.sandboxEnabled) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(17.dp),
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showSandboxMenu,
                                        onDismissRequest = { showSandboxMenu = false },
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .widthIn(min = 220.dp)
                                                .clickable {
                                                    onToggleSandbox(!state.sandboxEnabled)
                                                    showSandboxMenu = false
                                                }
                                                .padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            Icon(
                                                if (state.sandboxEnabled) Icons.Rounded.VerifiedUser else Icons.Rounded.Shield,
                                                contentDescription = null,
                                                tint = if (state.sandboxEnabled) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(20.dp),
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = "Sandbox 沙箱模式",
                                                    style = MaterialTheme.typography.titleSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                                Text(
                                                    text = if (state.sandboxEnabled) "已开启 · 隔离执行命令与修改" else "已关闭 · 点击开启安全沙箱",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            Switch(
                                                checked = state.sandboxEnabled,
                                                onCheckedChange = { enabled ->
                                                    onToggleSandbox(enabled)
                                                    showSandboxMenu = false
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.width(4.dp))

                    AnimatedContent(
                        targetState = state.activeRunId != null,
                        label = "sendOrStop",
                    ) { isRunning ->
                        if (isRunning) {
                            val isAborting = state.activeRunId != null && state.activeRunId in state.abortingRunIds
                            FilledTonalIconButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onAbort()
                                },
                                enabled = !isAborting,
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                                modifier = Modifier.size(36.dp),
                            ) {
                                if (isAborting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                } else {
                                    Icon(Icons.Rounded.Stop, contentDescription = "停止生成", modifier = Modifier.size(19.dp))
                                }
                            }
                        } else {
                            val canSend = (state.composerText.isNotBlank() || state.pendingAttachments.isNotEmpty()) && !state.isUploadingAttachments
                            FilledIconButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSend(null)
                                },
                                enabled = canSend,
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                ),
                                modifier = Modifier.size(36.dp),
                            ) {
                                if (state.isUploadingAttachments) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(17.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                } else {
                                    Icon(
                                        Icons.AutoMirrored.Rounded.Send,
                                        contentDescription = "发送",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ---------- Modal Bottom Sheets ----------

    if (showModelSheet) {
        ModelAndEffortPickerSheet(
            models = state.models,
            selectedModelId = state.selectedModel,
            selectedEffort = state.selectedEffort,
            onApply = { model, effort -> onSelectModelAndEffort(model, effort) },
            onDismiss = { showModelSheet = false },
        )
    }

    if (showContextSheet) {
        ContextUsageDetailSheet(
            contextUsage = state.contextUsage,
            isRefreshing = state.isRefreshingContext,
            onRefresh = { onRefreshContext(true) },
            onDismiss = { showContextSheet = false },
        )
    }

    if (showQuotaSheet) {
        QuotaDetailSheet(
            quota = state.quotaSummary,
            isRefreshing = state.isRefreshingQuota,
            onRefresh = { onRefreshQuota(true) },
            onDismiss = { showQuotaSheet = false },
        )
    }

    if (showSlashSheet) {
        ModalBottomSheet(onDismissRequest = { showSlashSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 32.dp),
            ) {
                Text("Slash 命令与技能", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    state.slashCommands.forEachIndexed { idx, item ->
                        Surface(
                            onClick = {
                                onAppendComposer("${item.command} ")
                                showSlashSheet = false
                            },
                            shape = expressiveGroupShape(idx, state.slashCommands.size, outerRadius = 20.dp, innerRadius = 6.dp),
                            color = AppSurfaces.sheetCardContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            if (item.category == "builtin") Icons.Rounded.Bolt else Icons.Rounded.Extension,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        item.command,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        item.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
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

    if (showFileMentionSheet) {
        ModalBottomSheet(onDismissRequest = { showFileMentionSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 32.dp),
            ) {
                Text("引用工作区文件 (@)", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = state.selectedWorkspace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    state.fileEntries.forEachIndexed { idx, f ->
                        Surface(
                            onClick = {
                                onAppendComposer("@[${f.relativePath}] ")
                                showFileMentionSheet = false
                            },
                            shape = expressiveGroupShape(idx, state.fileEntries.size, outerRadius = 20.dp, innerRadius = 6.dp),
                            color = AppSurfaces.sheetCardContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    if (f.isDirectory) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
                                    contentDescription = null,
                                    tint = if (f.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(f.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                                    Text(
                                        f.relativePath,
                                        style = MaterialTheme.typography.bodySmall,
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

    if (showWorkspaceSheet) {
        ModalBottomSheet(onDismissRequest = { showWorkspaceSheet = false }) {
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
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "切换工作区",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (state.selectedWorkspace.isNotBlank()) {
                            Text(
                                text = "当前：${state.selectedWorkspace}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    FilledTonalButton(
                        onClick = {
                            showWorkspaceSheet = false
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
                                showWorkspaceSheet = false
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
                                Icon(
                                    Icons.Rounded.FolderOpen,
                                    contentDescription = null,
                                    tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        shortWorkspaceName(ws),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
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

    if (showModeEffortSheet) {
        ModalBottomSheet(onDismissRequest = { showModeEffortSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 32.dp),
            ) {
                Text("执行模式与推理强度", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(14.dp))
                Text("Agent 执行模式", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(8.dp))
                val modes = listOf("accept-edits" to "Accept Edits", "auto" to "Auto", "plan" to "Plan 只规划")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    modes.forEach { (id, label) ->
                        FilterChip(
                            selected = state.selectedMode == id,
                            onClick = { onSelectMode(id) },
                            label = { Text(label) },
                            shape = CircleShape,
                            border = null,
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = AppSurfaces.sheetCardContainer(),
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            ),
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text("推理强度 (Effort)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(8.dp))
                val efforts = listOf("low", "medium", "high", "xhigh", "max")
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    efforts.forEach { ef ->
                        FilterChip(
                            selected = state.selectedEffort == ef,
                            onClick = { onSelectEffort(ef) },
                            label = { Text(ef.uppercase()) },
                            shape = CircleShape,
                            border = null,
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = AppSurfaces.sheetCardContainer(),
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            ),
                        )
                    }
                }
            }
        }
    }

    if (showArtifactsSheet) {
        ModalBottomSheet(onDismissRequest = { showArtifactsSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 32.dp),
            ) {
                Text("本次对话 Artifacts", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    state.artifacts.forEachIndexed { idx, art ->
                        Surface(
                            onClick = {
                                showArtifactsSheet = false
                                onOpenArtifact(art)
                            },
                            shape = expressiveGroupShape(idx, state.artifacts.size, outerRadius = 20.dp, innerRadius = 6.dp),
                            color = AppSurfaces.sheetCardContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.Description, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(art.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                                    Text(art.relativePath, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    state.viewingArtifact?.let { art ->
        ModalBottomSheet(onDismissRequest = onCloseArtifact) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 36.dp),
            ) {
                Text(art.path, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(12.dp))
                MarkdownContent(markdown = art.content)
            }
        }
    }
}

@Composable
private fun ChatWelcomeCanvas(
    hostName: String,
    workspaceName: String,
    onQuickPrompt: (String) -> Unit,
) {
    val suggestions = listOf(
        Triple(Icons.Rounded.AccountTree, "分析当前项目架构", "总结当前工作区的项目结构、技术栈和关键入口文件"),
        Triple(Icons.Rounded.Difference, "审查 Git 变更", "查看当前仓库的 git diff，帮我做一次简洁的代码审查并指出潜在问题"),
        Triple(Icons.Rounded.Checklist, "制定实施计划", "/plan 帮我分析这个项目接下来最值得优化的三个点并给出分步计划"),
        Triple(Icons.Rounded.Terminal, "运行测试并排查", "检查并运行当前工作区的构建或测试命令，如有报错帮我定位原因"),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        AntigravitySparkle(size = 38.dp)
        Spacer(Modifier.height(14.dp))
        Text(
            text = "你好，已连接 $hostName",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "当前工作区：$workspaceName · 随时在手机上远程调度 Antigravity",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))

        suggestions.forEach { (icon, title, prompt) ->
            Surface(
                onClick = { onQuickPrompt(prompt) },
                shape = RoundedCornerShape(22.dp),
                color = AppSurfaces.chatCardContainer(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 5.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier.size(36.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                        Text(
                            prompt,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

internal sealed interface ChatDisplayEntry {
    val key: String
    val memberMessageIds: List<String>
    data class Single(val msg: ChatMessageItem) : ChatDisplayEntry {
        override val key: String get() = msg.id
        override val memberMessageIds: List<String> get() = listOf(msg.id)
    }
    data class ToolGroup(val id: String, val tools: List<ChatMessageItem>) : ChatDisplayEntry {
        override val key: String get() = id
        override val memberMessageIds: List<String> get() = tools.map { it.id }
    }
}

internal class IncrementalMessageGrouper {
    private var prevPrefixMessages: List<ChatMessageItem> = emptyList()
    private var prevPrefixEntries: List<ChatDisplayEntry> = emptyList()

    fun group(messages: List<ChatMessageItem>): List<ChatDisplayEntry> {
        if (messages.isEmpty()) {
            prevPrefixMessages = emptyList()
            prevPrefixEntries = emptyList()
            return emptyList()
        }
        val last = messages.last()
        if (last.isStreaming && last.role != "tool") {
            val prefixCount = messages.size - 1
            val prefixMatches = prevPrefixMessages.size == prefixCount &&
                (0 until prefixCount).all { idx -> prevPrefixMessages[idx] === messages[idx] }
            if (prefixMatches) {
                return prevPrefixEntries + ChatDisplayEntry.Single(last)
            }
            val prefixSlice = messages.subList(0, prefixCount).toList()
            val prefixGrouped = groupMessagesForDisplay(prefixSlice)
            prevPrefixMessages = prefixSlice
            prevPrefixEntries = prefixGrouped
            return prefixGrouped + ChatDisplayEntry.Single(last)
        }
        val fullGrouped = groupMessagesForDisplay(messages)
        prevPrefixMessages = messages.toList()
        prevPrefixEntries = fullGrouped
        return fullGrouped
    }
}

internal fun groupMessagesForDisplay(messages: List<ChatMessageItem>): List<ChatDisplayEntry> {
    val result = mutableListOf<ChatDisplayEntry>()
    val pendingTools = mutableListOf<ChatMessageItem>()

    fun flushTools() {
        if (pendingTools.isNotEmpty()) {
            val batch = pendingTools.toList()
            result.add(ChatDisplayEntry.ToolGroup(id = "tg-${batch.last().id}", tools = batch))
            pendingTools.clear()
        }
    }

    for (msg in messages) {
        if (msg.role == "tool") {
            pendingTools.add(msg)
        } else {
            flushTools()
            result.add(ChatDisplayEntry.Single(msg))
        }
    }
    flushTools()
    return result
}

private object ThumbnailMemoryCache {
    // Bounded 12 MB in-memory LRU cache keyed by "uri#targetPx"
    private val cache = object : LruCache<String, Bitmap>(12 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = cache.get(key)
    fun put(key: String, bmp: Bitmap) {
        cache.put(key, bmp)
    }
}

@Composable
private fun rememberUriThumbnail(uriString: String?, targetPx: Int = 320): Bitmap? {
    val context = LocalContext.current
    val cacheKey = remember(uriString, targetPx) {
        if (uriString.isNullOrBlank()) null else "$uriString#$targetPx"
    }
    var bitmap by remember(cacheKey) {
        mutableStateOf(cacheKey?.let { ThumbnailMemoryCache.get(it) })
    }
    LaunchedEffect(cacheKey) {
        if (cacheKey == null || uriString.isNullOrBlank()) {
            bitmap = null
            return@LaunchedEffect
        }
        ThumbnailMemoryCache.get(cacheKey)?.let { cached ->
            bitmap = cached
            return@LaunchedEffect
        }
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val uri = Uri.parse(uriString)
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                val maxDim = maxOf(opts.outWidth, opts.outHeight).coerceAtLeast(1)
                val sample = (maxDim / targetPx).coerceAtLeast(1)
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
            }.getOrNull()
        }
        if (decoded != null) {
            ThumbnailMemoryCache.put(cacheKey, decoded)
            bitmap = decoded
        }
    }
    return bitmap
}

@Composable
private fun PendingAttachmentChip(
    attachment: PendingAttachment,
    onRemove: () -> Unit,
) {
    if (attachment.isImage) {
        val thumb = rememberUriThumbnail(attachment.uriString)
        Box(modifier = Modifier.size(62.dp)) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxSize(),
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb.asImageBitmap(),
                        contentDescription = attachment.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Image, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            Surface(
                onClick = onRemove,
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.7f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
                    .size(20.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Close, contentDescription = "移除附件", tint = Color.White, modifier = Modifier.size(13.dp))
                }
            }
        }
    } else {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.height(44.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 10.dp, end = 4.dp),
            ) {
                Icon(
                    Icons.AutoMirrored.Rounded.InsertDriveFile,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(17.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = attachment.name,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 128.dp),
                )
                IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Rounded.Close, contentDescription = "移除附件", modifier = Modifier.size(15.dp))
                }
            }
        }
    }
}

@Composable
private fun UserMessageBubble(msg: ChatMessageItem) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 22.dp, bottomEnd = 6.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
            modifier = Modifier.widthIn(max = 315.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (msg.attachments.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        msg.attachments.forEach { att ->
                            if (att.isImage && !att.localUri.isNullOrBlank()) {
                                val thumb = rememberUriThumbnail(att.localUri)
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier.size(84.dp),
                                ) {
                                    if (thumb != null) {
                                        Image(
                                            bitmap = thumb.asImageBitmap(),
                                            contentDescription = att.name,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(Icons.Rounded.Image, contentDescription = null)
                                        }
                                    }
                                }
                            } else {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                    ) {
                                        Icon(
                                            if (att.isImage) Icons.Rounded.Image else Icons.AutoMirrored.Rounded.InsertDriveFile,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(15.dp),
                                        )
                                        Spacer(Modifier.width(5.dp))
                                        Text(
                                            text = att.name,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 140.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (msg.content.isNotBlank()) {
                    Text(
                        text = msg.content,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun AssistantMessageBlock(msg: ChatMessageItem) {
    var expandThought by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(bottom = 8.dp),
        ) {
            AntigravitySparkle(size = 20.dp, animated = msg.isStreaming)
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Antigravity",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!msg.model.isNullOrBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = msg.model,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (!msg.thought.isNullOrBlank()) {
            Surface(
                onClick = { expandThought = !expandThought },
                shape = RoundedCornerShape(18.dp),
                color = AppSurfaces.chatCardContainer(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.Psychology,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (msg.isStreaming && msg.content.isBlank()) "正在深度思考…" else "查看思考过程",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            if (expandThought) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    AnimatedVisibility(visible = expandThought) {
                        Text(
                            text = msg.thought,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }

        if (msg.content.isNotBlank()) {
            MarkdownContent(markdown = msg.content, isStreaming = msg.isStreaming)
        } else if (msg.isStreaming) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(vertical = 4.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "Antigravity 正在思考与执行…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        msg.tokens?.let { tk ->
            if (tk.input > 0 || tk.output > 0) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Tokens  in ${formatCompactTokens(tk.input)}  out ${formatCompactTokens(tk.output)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
            }
        }
    }
}

@Composable
private fun ToolCallGroupBlock(
    tools: List<ChatMessageItem>,
    groupExpanded: Boolean,
    onToggleExpanded: () -> Unit,
    isToolDetailExpanded: (String) -> Boolean,
    onToggleToolDetailExpanded: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val doneCount = tools.count { it.status.equals("DONE", ignoreCase = true) }
    val activeTool = tools.lastOrNull { !it.status.equals("DONE", ignoreCase = true) }
    val allDone = activeTool == null

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = AppSurfaces.chatCardContainer(),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleExpanded() }
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (allDone) {
                    Icon(
                        Icons.Rounded.CheckCircleOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(17.dp),
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.width(8.dp))
                val summaryTitle = when {
                    !allDone -> "正在执行 ${activeTool?.toolName ?: activeTool?.type ?: "工具"} ($doneCount/${tools.size})"
                    tools.size == 1 -> "已调用工具：${tools.first().toolName ?: tools.first().type}"
                    else -> "已完成 ${tools.size} 项工具调用"
                }
                Text(
                    text = summaryTitle,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (tools.size > 1) {
                    Surface(
                        shape = CircleShape,
                        color = AppSurfaces.chatNestedContainer(),
                    ) {
                        Text(
                            text = "${tools.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                }
                Icon(
                    if (groupExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (groupExpanded) "折叠工具调用" else "展开工具调用",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AnimatedVisibility(visible = groupExpanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    tools.forEach { tool ->
                        key(tool.id) {
                            ToolExecutionPill(
                                msg = tool,
                                expanded = isToolDetailExpanded(tool.id),
                                onToggleExpanded = { onToggleToolDetailExpanded(tool.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolExecutionPill(
    msg: ChatMessageItem,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
) {
    val isDone = msg.status.equals("DONE", ignoreCase = true)
    val hasDetails = !msg.toolArgs.isNullOrBlank() || !msg.toolOutput.isNullOrBlank()

    Surface(
        onClick = { if (hasDetails) onToggleExpanded() },
        shape = RoundedCornerShape(14.dp),
        color = AppSurfaces.chatNestedContainer(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (isDone) Icons.Rounded.CheckCircleOutline else Icons.Rounded.BuildCircle,
                    contentDescription = null,
                    tint = if (isDone) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = msg.toolName ?: msg.type,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (hasDetails) {
                    Icon(
                        if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            AnimatedVisibility(visible = expanded && hasDetails) {
                Text(
                    text = msg.toolArgs?.takeIf { it.isNotBlank() } ?: msg.toolOutput.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

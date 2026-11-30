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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import com.antigravity.remote.ui.theme.CodeTextStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    state: MainUiState,
    onOpenDrawer: () -> Unit,
    onComposerChange: (String) -> Unit,
    onAppendComposer: (String) -> Unit,
    onOpenFileMentionSheet: () -> Unit = {},
    onBrowseMentionFiles: (String) -> Unit = {},
    onSearchMentionFiles: (String) -> Unit = {},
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
    onOpenFilePath: (FilePathReference) -> Unit = {},
    onRefreshContext: (Boolean) -> Unit,
    onRefreshQuota: (Boolean) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    lastScrolledConvIdState: MutableState<String?> = remember { mutableStateOf(null) },
    lastScrolledTailKeyState: MutableState<String?> = remember { mutableStateOf(null) },
) {
    val haptic = LocalHapticFeedback.current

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
            initialConvId = lastScrolledConvIdState.value,
            initialTailKey = lastScrolledTailKeyState.value,
            onStateCommitted = { convId, tailKey ->
                lastScrolledConvIdState.value = convId
                lastScrolledTailKeyState.value = tailKey
            },
            onScrollToBottom = { signal, isConversationSwitch ->
                if (isConversationSwitch && listState.layoutInfo.totalItemsCount == 0) {
                    withTimeoutOrNull(300L) {
                        snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
                    }
                }
                val targetIndex = computeBottomScrollTargetIndex(
                    totalLayoutItems = listState.layoutInfo.totalItemsCount,
                    displayEntryCount = signal.itemCount,
                    hasMoreMessages = currentHasMore,
                )
                if (signal.isStreaming || isConversationSwitch) {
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

            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Surface(
                    onClick = { showModelSheet = true },
                    shape = CircleShape,
                    color = AppSurfaces.chatCardContainer(),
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
                            modifier = Modifier.weight(1f, fill = false),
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
            }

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
                    itemsIndexed(displayEntries, key = { _, entry -> entry.key }) { idx, entry ->
                        when (entry) {
                            is ChatDisplayEntry.Single -> {
                                when (entry.msg.role) {
                                    "user" -> UserMessageBubble(entry.msg)
                                    else -> {
                                        val prev = displayEntries.getOrNull(idx - 1)
                                        val next = displayEntries.getOrNull(idx + 1)
                                        val isContinuation = prev is ChatDisplayEntry.ToolGroup ||
                                            (prev is ChatDisplayEntry.Single && prev.msg.role == "assistant")
                                        val isFinalInTurn = next == null ||
                                            (next is ChatDisplayEntry.Single && next.msg.role == "user")
                                        AssistantMessageBlock(
                                            msg = entry.msg,
                                            showHeader = !isContinuation,
                                            showTokens = isFinalInTurn,
                                            onOpenFilePath = onOpenFilePath,
                                        )
                                    }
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
                            onClick = {
                                onOpenFileMentionSheet()
                                showFileMentionSheet = true
                            },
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
        var slashQuery by remember { mutableStateOf("") }
        val filteredSlash = remember(state.slashCommands, slashQuery) {
            val q = slashQuery.trim().lowercase()
            if (q.isEmpty()) {
                state.slashCommands
            } else {
                state.slashCommands.filter { item ->
                    item.command.lowercase().contains(q) ||
                        localizedSlashDescription(item).lowercase().contains(q) ||
                        item.description.lowercase().contains(q)
                }
            }
        }
        val slashSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { showSlashSheet = false }, sheetState = slashSheetState) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
            ) {
                Text("Slash 命令与技能", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp))
                TonalTextField(
                    value = slashQuery,
                    onValueChange = { slashQuery = it },
                    placeholder = { Text("搜索命令或技能…", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = {
                        if (slashQuery.isNotEmpty()) {
                            IconButton(onClick = { slashQuery = "" }) {
                                Icon(Icons.Rounded.Close, contentDescription = "清除", modifier = Modifier.size(18.dp))
                            }
                        }
                    },
                    singleLine = true,
                    shape = CircleShape,
                    containerColor = AppSurfaces.sheetCardContainer(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                if (filteredSlash.isEmpty()) {
                    EmptyStateView(
                        icon = Icons.Rounded.SearchOff,
                        title = "未找到匹配的命令或技能",
                        subtitle = "尝试更换关键词搜索 Slash 命令与技能库",
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        filteredSlash.forEachIndexed { idx, item ->
                            Surface(
                                onClick = {
                                    onAppendComposer("${item.command} ")
                                    showSlashSheet = false
                                },
                                shape = expressiveGroupShape(idx, filteredSlash.size, outerRadius = 20.dp, innerRadius = 6.dp),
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
                                            localizedSlashDescription(item),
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
    }

    if (showFileMentionSheet) {
        val mentionSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val entries = state.mentionFileEntries.ifEmpty {
            if (state.mentionFilePath.isBlank() && state.mentionFileSearchQuery.isBlank() && !state.isLoadingMentionFiles) {
                state.fileEntries
            } else {
                emptyList()
            }
        }
        ModalBottomSheet(onDismissRequest = { showFileMentionSheet = false }, sheetState = mentionSheetState) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 580.dp)
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
            ) {
                Text("引用工作区文件 (@)", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = if (state.mentionFilePath.isBlank()) {
                        shortWorkspaceName(state.selectedWorkspace)
                    } else {
                        "${shortWorkspaceName(state.selectedWorkspace)} / ${state.mentionFilePath}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(10.dp))

                TonalTextField(
                    value = state.mentionFileSearchQuery,
                    onValueChange = onSearchMentionFiles,
                    placeholder = { Text("搜索工作区文件或目录…", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = {
                        if (state.mentionFileSearchQuery.isNotEmpty()) {
                            IconButton(onClick = { onSearchMentionFiles("") }) {
                                Icon(Icons.Rounded.Close, contentDescription = "清除搜索", modifier = Modifier.size(18.dp))
                            }
                        }
                    },
                    singleLine = true,
                    shape = CircleShape,
                    containerColor = AppSurfaces.sheetCardContainer(),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (state.mentionFilePath.isNotBlank() && state.mentionFileSearchQuery.isBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AssistChip(
                            onClick = {
                                val parent = state.mentionFilePath.substringBeforeLast('/', "")
                                onBrowseMentionFiles(parent)
                            },
                            label = { Text("上级目录") },
                            leadingIcon = { Icon(Icons.Rounded.ArrowUpward, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            shape = CircleShape,
                            border = null,
                            colors = AssistChipDefaults.assistChipColors(containerColor = AppSurfaces.sheetCardContainer()),
                        )
                        AssistChip(
                            onClick = { onBrowseMentionFiles("") },
                            label = { Text("根目录") },
                            shape = CircleShape,
                            border = null,
                            colors = AssistChipDefaults.assistChipColors(containerColor = AppSurfaces.sheetCardContainer()),
                        )
                        AssistChip(
                            onClick = {
                                onAppendComposer("@[${state.mentionFilePath}] ")
                                showFileMentionSheet = false
                            },
                            label = { Text("引用当前目录") },
                            leadingIcon = { Icon(Icons.Rounded.AlternateEmail, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            shape = CircleShape,
                            border = null,
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
                                labelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            ),
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                if (state.isLoadingMentionFiles && entries.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (entries.isEmpty()) {
                    EmptyStateView(
                        icon = if (state.mentionFileSearchQuery.isNotBlank()) Icons.Rounded.SearchOff else Icons.Rounded.FolderOff,
                        title = if (state.mentionFileSearchQuery.isNotBlank()) "未找到匹配文件" else "目录为空",
                        subtitle = if (state.mentionFileSearchQuery.isNotBlank()) "换个关键词试试" else "该目录下暂无可引用的文件",
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        itemsIndexed(entries, key = { _, f -> f.relativePath }) { idx, f ->
                            val isSearchResult = state.mentionFileSearchQuery.isNotBlank()
                            val subtitleText = when {
                                isSearchResult && f.relativePath != f.name -> f.relativePath
                                f.isDirectory -> "文件夹 · 点击进入"
                                else -> formatReadableFileSize(f.size)
                            }
                            Surface(
                                onClick = {
                                    if (f.isDirectory) {
                                        onBrowseMentionFiles(f.relativePath)
                                    } else {
                                        onAppendComposer("@[${f.relativePath}] ")
                                        showFileMentionSheet = false
                                    }
                                },
                                shape = expressiveGroupShape(idx, entries.size, outerRadius = 20.dp, innerRadius = 6.dp),
                                color = AppSurfaces.sheetCardContainer(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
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
                                        Text(
                                            f.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            subtitleText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (f.isDirectory) {
                                        IconButton(
                                            onClick = {
                                                onAppendComposer("@[${f.relativePath}] ")
                                                showFileMentionSheet = false
                                            },
                                            modifier = Modifier.size(34.dp),
                                        ) {
                                            Icon(
                                                Icons.Rounded.AlternateEmail,
                                                contentDescription = "引用目录 ${f.name}",
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                        Icon(
                                            Icons.Rounded.ChevronRight,
                                            contentDescription = "进入目录",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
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
        val supportedEfforts = remember(state.models, state.selectedModel) {
            resolveSupportedEffortsForModel(state.models, state.selectedModel)
        }
        val modes = listOf(
            Triple("accept-edits", "Accept Edits · 自动应用编辑", "自动执行文件编辑，高危终端命令前请求确认"),
            Triple("auto", "Auto · 全自动执行", "自主规划并连续执行工具调用与代码修改"),
            Triple("plan", "Plan · 仅规划方案", "先输出完整分步方案，确认后再开始修改"),
        )
        val modeSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { showModeEffortSheet = false }, sheetState = modeSheetState) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 32.dp),
            ) {
                Text("执行模式与推理强度", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(14.dp))
                Text("Agent 执行模式", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    modes.forEachIndexed { idx, (id, title, desc) ->
                        val selected = state.selectedMode == id
                        Surface(
                            onClick = { onSelectMode(id) },
                            shape = expressiveGroupShape(idx, modes.size, outerRadius = 18.dp, innerRadius = 6.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.68f)
                            else AppSurfaces.sheetCardContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                                        else MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = desc,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (selected) {
                                    Spacer(Modifier.width(8.dp))
                                    Icon(
                                        Icons.Rounded.CheckCircle,
                                        contentDescription = "已选中",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "推理强度 (Effort)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${supportedEfforts.first().shortLabel} ~ ${supportedEfforts.last().shortLabel}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    supportedEfforts.forEach { meta ->
                        val selected = state.selectedEffort.equals(meta.id, ignoreCase = true)
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectEffort(meta.id) },
                            label = {
                                Text(
                                    text = "${meta.shortLabel} · ${meta.title.take(2)}",
                                    maxLines = 1,
                                )
                            },
                            shape = CircleShape,
                            border = null,
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = AppSurfaces.sheetCardContainer(),
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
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
                MarkdownContent(markdown = art.content, onFilePathClick = onOpenFilePath)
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
                            maxLines = 2,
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
private fun AssistantMessageBlock(
    msg: ChatMessageItem,
    showHeader: Boolean = true,
    showTokens: Boolean = true,
    onOpenFilePath: (FilePathReference) -> Unit = {},
) {
    var expandThought by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        if (showHeader) {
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
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (!msg.thought.isNullOrBlank()) {
            Surface(
                onClick = { expandThought = !expandThought },
                shape = RoundedCornerShape(16.dp),
                color = AppSurfaces.chatCardContainer(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = if (msg.content.isNotBlank() || msg.isStreaming) 10.dp else 2.dp),
            ) {
                Column(modifier = Modifier.padding(horizontal = 13.dp, vertical = if (showHeader) 10.dp else 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.Psychology,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = when {
                                msg.isStreaming && msg.content.isBlank() -> "正在深度思考…"
                                !showHeader && msg.content.isBlank() -> "中间思考步骤"
                                else -> "查看思考过程"
                            },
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
            MarkdownContent(
                markdown = msg.content,
                isStreaming = msg.isStreaming,
                onFilePathClick = onOpenFilePath,
            )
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

        if (showTokens) {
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

private val toolArgJsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

private val BUILTIN_SLASH_ZH_FALLBACK = mapOf(
    "/plan" to "先制定分步实施方案，确认后再执行修改",
    "/goal" to "长时自主目标模式，持续推进直至完成",
    "/boost" to "深度思考、多视角规划与严格校验",
    "/grill-me" to "交互式需求访谈，快速对齐设计决策",
    "/teamwork" to "多智能体协同分工推进大型任务",
    "/compact" to "压缩总结上下文以释放窗口空间",
    "/schedule" to "创建定时周期任务或一次性提醒",
    "/browser" to "网页浏览、检索与交互操作",
    "/learn" to "沉淀复盘经验或环境配置以供后续复用",
)

private fun localizedSlashDescription(item: SlashCommandItem): String {
    if (item.category == "builtin") {
        val desc = item.description.trim()
        val hasCjk = desc.any { it in '\u4E00'..'\u9FFF' }
        if (!hasCjk) {
            BUILTIN_SLASH_ZH_FALLBACK[item.command.lowercase()]?.let { return it }
        }
    }
    return item.description
}

private fun compactPathSummary(raw: String): String {
    val clean = raw
        .trim()
        .trim('"', '\'')
        .replace("\\\"", "")
        .replace("\"", "")
        .replace('\\', '/')
        .trimEnd('/')
    if (clean.length <= 42) return clean
    val parts = clean.split('/').filter { it.isNotBlank() }
    return when {
        parts.size >= 2 -> "…/${parts[parts.size - 2]}/${parts.last()}"
        else -> clean.takeLast(42)
    }
}

/**
 * Extracts a concise human-readable parameter summary (file path, command line, query, etc.)
 * from JSON or plain-text tool arguments so collapsed tool pills distinguish repeated calls.
 */
internal fun extractToolArgSummary(toolName: String?, toolArgs: String?): String? {
    val raw = toolArgs?.trim().orEmpty()
    if (raw.isEmpty()) return null

    val parsedObj = runCatching {
        toolArgJsonParser.parseToJsonElement(raw) as? JsonObject
    }.getOrNull()

    if (parsedObj != null) {
        fun firstString(vararg keys: String): String? {
            for (k in keys) {
                val entry = parsedObj.entries.firstOrNull { it.key.equals(k, ignoreCase = true) }
                val value = (entry?.value as? JsonPrimitive)?.contentOrNull?.trim()
                if (!value.isNullOrEmpty()) return value
            }
            return null
        }

        // Priority 1: file / path arguments
        firstString(
            "path",
            "file_path",
            "filePath",
            "targetFile",
            "target_file",
            "absolutePath",
            "absolute_path",
            "searchPath",
            "search_path",
            "directory",
            "cwd",
        )?.let { pathVal ->
            val startLine = firstString("startLine", "start_line", "offset")
            val endLine = firstString("endLine", "end_line")
            val shortPath = compactPathSummary(pathVal)
            return if (startLine != null && endLine != null) {
                "$shortPath:$startLine-$endLine"
            } else {
                shortPath
            }
        }

        // Priority 2: command execution
        firstString("commandLine", "command_line", "command", "cmd", "script")?.let { cmd ->
            val firstLine = cmd.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (firstLine.isNotEmpty()) {
                return if (firstLine.length > 56) firstLine.take(55) + "…" else firstLine
            }
        }

        // Priority 3: search / query / pattern / url / tool summary
        firstString("toolSummary", "query", "pattern", "patternName", "url", "uri", "name", "action", "prompt")?.let { q ->
            val firstLine = q.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (firstLine.isNotEmpty()) {
                return if (firstLine.length > 56) firstLine.take(55) + "…" else firstLine
            }
        }

        // Fallback: first short non-empty string field
        for ((_, elem) in parsedObj.entries) {
            val v = (elem as? JsonPrimitive)?.contentOrNull?.trim()
            if (!v.isNullOrEmpty() && v != "true" && v != "false") {
                val firstLine = v.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                if (firstLine.isNotEmpty()) {
                    return if (firstLine.length > 52) firstLine.take(51) + "…" else firstLine
                }
            }
        }
        return null
    }

    // Fallback for truncated JSON objects (e.g. large edit_file/write_file toolArgs sliced at 1500 chars)
    val jsonKeyMatch = Regex(
        """"(?:path|file_path|filePath|targetFile|target_file|absolutePath|absolute_path|commandLine|command|query|pattern)"\s*:\s*"((?:[^"\\]|\\.)*)"""",
        RegexOption.IGNORE_CASE,
    ).find(raw)
    if (jsonKeyMatch != null) {
        val extracted = jsonKeyMatch.groupValues[1]
            .replace("\\\\", "\\")
            .replace("\\\"", "\"")
            .replace("\\n", " ")
            .trim()
        if (extracted.isNotEmpty()) {
            val matchedKey = jsonKeyMatch.value.substringBefore(':').lowercase()
            return if (matchedKey.contains("path") || matchedKey.contains("file")) {
                compactPathSummary(extracted)
            } else if (extracted.length > 56) {
                extracted.take(55) + "…"
            } else {
                extracted
            }
        }
    }

    // Non-JSON plain text fallback
    val firstLine = raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    if (firstLine.isEmpty()) return null
    val nameLower = toolName.orEmpty().lowercase()
    return if (nameLower.contains("file") || nameLower.contains("read") || nameLower.contains("edit")) {
        compactPathSummary(firstLine)
    } else if (firstLine.length > 56) {
        firstLine.take(55) + "…"
    } else {
        firstLine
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
    val argSummary = remember(msg.toolName, msg.type, msg.toolArgs) {
        extractToolArgSummary(msg.toolName ?: msg.type, msg.toolArgs)
    }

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
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = msg.toolName ?: msg.type,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!argSummary.isNullOrBlank()) {
                        Text(
                            text = argSummary,
                            style = CodeTextStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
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
                Column(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    msg.toolArgs?.takeIf { it.isNotBlank() }?.let { args ->
                        Text(
                            text = args,
                            style = CodeTextStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    msg.toolOutput?.takeIf { it.isNotBlank() }?.let { output ->
                        Text(
                            text = output,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

package com.antigravity.remote.ui.components

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.antigravity.remote.data.FileDownloadItem
import com.antigravity.remote.data.FileDownloadStatus
import com.antigravity.remote.data.LocalFileStorage
import com.antigravity.remote.data.WorkspaceFilePreview
import com.antigravity.remote.ui.theme.AppSurfaces
import com.antigravity.remote.ui.theme.CodeTextStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceFilePreviewDialog(
    preview: WorkspaceFilePreview,
    activeDownload: FileDownloadItem?,
    onDismiss: () -> Unit,
    onMentionInChat: (String) -> Unit,
    onDownloadToLocal: () -> Unit,
    onLoadFullText: () -> Unit,
    onForceLoadLargePreview: () -> Unit,
    onRetry: () -> Unit,
    onOpenLocalFile: (Uri, String, String) -> Unit,
    onShareLocalFile: (Uri, String, String) -> Unit,
    onFilePathClick: ((FilePathReference) -> Unit)? = null,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val visual = remember(preview.entry, preview.info) {
        resolveFileVisualMeta(
            preview.entry.copy(
                name = preview.displayName,
                mimeType = preview.resolvedMimeType,
                category = preview.resolvedCategory,
                extension = preview.info?.extension?.ifBlank { preview.entry.extension } ?: preview.entry.extension,
            ),
        )
    }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var copiedNotice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(copiedNotice) {
        if (copiedNotice != null) {
            delay(1800L)
            copiedNotice = null
        }
    }

    val openInExternalApp: () -> Unit = {
        val localFile = preview.localFilePath?.let { File(it) }?.takeIf { it.exists() }
        val savedUri = activeDownload?.takeIf { it.status == FileDownloadStatus.COMPLETED }
            ?.savedUriString?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val uri = savedUri ?: localFile?.let { LocalFileStorage.getShareableUriForFile(context, it) }
        if (uri != null) {
            onOpenLocalFile(uri, preview.resolvedMimeType, preview.displayName)
        } else {
            onDownloadToLocal()
        }
    }

    val shareFileAction: () -> Unit = {
        val localFile = preview.localFilePath?.let { File(it) }?.takeIf { it.exists() }
        val savedUri = activeDownload?.takeIf { it.status == FileDownloadStatus.COMPLETED }
            ?.savedUriString?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val uri = savedUri ?: localFile?.let { LocalFileStorage.getShareableUriForFile(context, it) }
        if (uri != null) {
            onShareLocalFile(uri, preview.resolvedMimeType, preview.displayName)
        } else {
            onDownloadToLocal()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = AppSurfaces.pageBackground(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, contentDescription = "关闭预览")
                        }
                    },
                    title = {
                        Column {
                            Text(
                                text = preview.displayName,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val lineBadge = when {
                                preview.targetStartLine == null -> ""
                                preview.targetEndLine != null && preview.targetEndLine > preview.targetStartLine ->
                                    " · L${preview.targetStartLine}-L${preview.targetEndLine}"
                                else -> " · L${preview.targetStartLine}"
                            }
                            Text(
                                text = "${visual.label} · ${formatReadableFileSize(preview.resolvedSize)}$lineBadge" +
                                    if (preview.truncated) " · 部分预览" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    actions = {
                        // Direct Download to Phone Local button
                        val isDownloading = activeDownload?.status == FileDownloadStatus.DOWNLOADING
                        val isDownloaded = activeDownload?.status == FileDownloadStatus.COMPLETED
                        IconButton(
                            onClick = {
                                if (isDownloaded && activeDownload?.savedUriString != null) {
                                    runCatching { Uri.parse(activeDownload.savedUriString) }.getOrNull()?.let { uri ->
                                        onOpenLocalFile(uri, preview.resolvedMimeType, preview.displayName)
                                    }
                                } else if (!isDownloading) {
                                    onDownloadToLocal()
                                }
                            },
                        ) {
                            when {
                                isDownloading -> {
                                    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(26.dp)) {
                                        if ((activeDownload?.totalBytes ?: 0L) > 0L) {
                                            CircularProgressIndicator(
                                                progress = { activeDownload?.progress ?: 0f },
                                                modifier = Modifier.size(22.dp),
                                                strokeWidth = 2.5.dp,
                                            )
                                        } else {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(20.dp),
                                                strokeWidth = 2.5.dp,
                                            )
                                        }
                                    }
                                }
                                isDownloaded -> {
                                    Icon(
                                        Icons.Rounded.DownloadDone,
                                        contentDescription = "已下载到本地，点击打开",
                                        tint = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                                else -> {
                                    Icon(
                                        Icons.Rounded.Download,
                                        contentDescription = "下载到手机本地",
                                    )
                                }
                            }
                        }

                        // Mention in Chat
                        IconButton(
                            onClick = {
                                onMentionInChat("@[${preview.entry.relativePath}]")
                                onDismiss()
                            },
                        ) {
                            Icon(Icons.Rounded.AlternateEmail, contentDescription = "引用到对话")
                        }

                        Box {
                            IconButton(onClick = { showOverflowMenu = true }) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "更多操作")
                            }
                            DropdownMenu(
                                expanded = showOverflowMenu,
                                onDismissRequest = { showOverflowMenu = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("下载到手机本地") },
                                    leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onDownloadToLocal()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("用其他应用打开") },
                                    leadingIcon = { Icon(Icons.Rounded.OpenInNew, contentDescription = null) },
                                    onClick = {
                                        showOverflowMenu = false
                                        openInExternalApp()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("分享文件") },
                                    leadingIcon = { Icon(Icons.Rounded.Share, contentDescription = null) },
                                    onClick = {
                                        showOverflowMenu = false
                                        shareFileAction()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("复制相对路径") },
                                    leadingIcon = { Icon(Icons.Rounded.Link, contentDescription = null) },
                                    onClick = {
                                        showOverflowMenu = false
                                        clipboard.setText(AnnotatedString(preview.entry.relativePath))
                                        copiedNotice = "已复制路径"
                                    },
                                )
                                if (!preview.textContent.isNullOrEmpty()) {
                                    DropdownMenuItem(
                                        text = { Text("复制文本内容") },
                                        leadingIcon = { Icon(Icons.Rounded.ContentCopy, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            clipboard.setText(AnnotatedString(preview.textContent))
                                            copiedNotice = "已复制文本内容"
                                        },
                                    )
                                }
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = AppSurfaces.pageBackground()),
                )

                // Active download progress banner inside preview
                if (activeDownload != null && activeDownload.status == FileDownloadStatus.DOWNLOADING) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "正在下载到手机 Download/Antigravity…",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (activeDownload.totalBytes > 0L) {
                                        "${(activeDownload.progress * 100).toInt()}%"
                                    } else {
                                        formatReadableFileSize(activeDownload.downloadedBytes)
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            if (activeDownload.totalBytes > 0L) {
                                LinearProgressIndicator(
                                    progress = { activeDownload.progress },
                                    modifier = Modifier.fillMaxWidth().clip(CircleShape),
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().clip(CircleShape))
                            }
                        }
                    }
                } else if (copiedNotice != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = CircleShape,
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .padding(vertical = 4.dp),
                    ) {
                        Text(
                            text = copiedNotice!!,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
                        )
                    }
                }

                // Main preview body
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    when {
                        preview.isLoading -> {
                            PreviewLoadingView(
                                fileName = preview.displayName,
                                progress = preview.downloadProgress,
                                downloadedBytes = preview.downloadedBytes,
                                totalBytes = preview.totalBytes,
                            )
                        }
                        preview.error != null -> {
                            EmptyStateView(
                                icon = Icons.Rounded.ErrorOutline,
                                title = "无法加载预览",
                                subtitle = preview.error,
                                action = {
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        FilledTonalButton(onClick = onRetry, shape = CircleShape) {
                                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("重试")
                                        }
                                        Button(onClick = onDownloadToLocal, shape = CircleShape) {
                                            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("直接下载到本地")
                                        }
                                    }
                                },
                            )
                        }
                        preview.needsManualLoad -> {
                            LargeFilePromptView(
                                visual = visual,
                                preview = preview,
                                onLoadPreview = onForceLoadLargePreview,
                                onDownloadToLocal = onDownloadToLocal,
                            )
                        }
                        else -> {
                            PreviewContentRouter(
                                preview = preview,
                                visual = visual,
                                onLoadFullText = onLoadFullText,
                                onDownloadToLocal = onDownloadToLocal,
                                onOpenExternal = openInExternalApp,
                                onFilePathClick = onFilePathClick,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewLoadingView(
    fileName: String,
    progress: Float,
    downloadedBytes: Long,
    totalBytes: Long,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (totalBytes > 0L && downloadedBytes > 0L) {
            CircularProgressIndicator(progress = { progress }, modifier = Modifier.size(44.dp))
        } else {
            CircularProgressIndicator(modifier = Modifier.size(44.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = "正在加载 $fileName",
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (downloadedBytes > 0L) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (totalBytes > 0L) {
                    "${formatReadableFileSize(downloadedBytes)} / ${formatReadableFileSize(totalBytes)} (${(progress * 100).toInt()}%)"
                } else {
                    formatReadableFileSize(downloadedBytes)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LargeFilePromptView(
    visual: FileVisualMeta,
    preview: WorkspaceFilePreview,
    onLoadPreview: () -> Unit,
    onDownloadToLocal: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = visual.accentColor.copy(alpha = 0.14f),
            modifier = Modifier.size(76.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(visual.icon, contentDescription = null, tint = visual.accentColor, modifier = Modifier.size(38.dp))
            }
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = preview.displayName,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "该 ${visual.label} 体积较大（${formatReadableFileSize(preview.resolvedSize)}），为节省流量未自动拉取完整内容。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(22.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton(onClick = onLoadPreview, shape = CircleShape) {
                Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("下载并预览")
            }
            Button(onClick = onDownloadToLocal, shape = CircleShape) {
                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("保存到手机")
            }
        }
    }
}

@Composable
private fun PreviewContentRouter(
    preview: WorkspaceFilePreview,
    visual: FileVisualMeta,
    onLoadFullText: () -> Unit,
    onDownloadToLocal: () -> Unit,
    onOpenExternal: () -> Unit,
    onFilePathClick: ((FilePathReference) -> Unit)? = null,
) {
    val category = visual.resolvedCategory
    val localFile = preview.localFilePath?.let { File(it) }?.takeIf { it.exists() }
    val text = preview.textContent

    when (category) {
        "image" -> {
            if (localFile != null) {
                ImageFileViewer(file = localFile, ext = visual.extension)
            } else {
                BinaryFallbackCard(preview, visual, onDownloadToLocal, onOpenExternal)
            }
        }
        "pdf" -> {
            if (localFile != null) {
                PdfFileViewer(file = localFile)
            } else {
                BinaryFallbackCard(preview, visual, onDownloadToLocal, onOpenExternal)
            }
        }
        "audio" -> {
            if (localFile != null) {
                AudioFileViewer(file = localFile, title = preview.displayName, size = preview.resolvedSize)
            } else {
                BinaryFallbackCard(preview, visual, onDownloadToLocal, onOpenExternal)
            }
        }
        "video" -> {
            if (localFile != null) {
                VideoFileViewer(file = localFile, onOpenExternal = onOpenExternal)
            } else {
                BinaryFallbackCard(preview, visual, onDownloadToLocal, onOpenExternal)
            }
        }
        "office" -> {
            if (localFile != null) {
                OfficeFileViewer(
                    file = localFile,
                    extension = visual.extension,
                    onDownloadToLocal = onDownloadToLocal,
                    onOpenExternal = onOpenExternal,
                )
            } else {
                BinaryFallbackCard(preview, visual, onDownloadToLocal, onOpenExternal)
            }
        }
        "archive" -> {
            if (localFile != null) {
                ArchiveFileViewer(
                    file = localFile,
                    fileName = preview.displayName,
                    onDownloadToLocal = onDownloadToLocal,
                    onOpenExternal = onOpenExternal,
                )
            } else {
                BinaryFallbackCard(preview, visual, onDownloadToLocal, onOpenExternal)
            }
        }
        "database" -> {
            if (localFile != null) {
                SqliteDatabaseViewer(
                    file = localFile,
                    onDownloadToLocal = onDownloadToLocal,
                    onOpenExternal = onOpenExternal,
                )
            } else {
                BinaryFallbackCard(preview, visual, onDownloadToLocal, onOpenExternal)
            }
        }
        "markdown" -> {
            MarkdownFileViewer(
                text = text.orEmpty(),
                truncated = preview.truncated,
                onLoadFullText = onLoadFullText,
                targetStartLine = preview.targetStartLine,
                targetEndLine = preview.targetEndLine,
                onFilePathClick = onFilePathClick,
            )
        }
        "html" -> {
            HtmlFileViewer(
                text = text.orEmpty(),
                truncated = preview.truncated,
                onLoadFullText = onLoadFullText,
            )
        }
        "svg" -> {
            SvgFileViewer(
                text = text.orEmpty(),
                truncated = preview.truncated,
                onLoadFullText = onLoadFullText,
            )
        }
        "csv" -> {
            CsvFileViewer(
                text = text.orEmpty(),
                delimiter = if (visual.extension == "tsv") '\t' else ',',
                truncated = preview.truncated,
                onLoadFullText = onLoadFullText,
            )
        }
        "json" -> {
            JsonFileViewer(
                text = text.orEmpty(),
                extension = visual.extension,
                truncated = preview.truncated,
                onLoadFullText = onLoadFullText,
                targetStartLine = preview.targetStartLine,
                targetEndLine = preview.targetEndLine,
            )
        }
        "code", "text" -> {
            if (text != null) {
                CodeTextViewer(
                    text = text,
                    extension = visual.extension,
                    truncated = preview.truncated,
                    onLoadFullText = onLoadFullText,
                    targetStartLine = preview.targetStartLine,
                    targetEndLine = preview.targetEndLine,
                )
            } else {
                BinaryFallbackCard(preview, visual, onDownloadToLocal, onOpenExternal)
            }
        }
        else -> {
            BinaryFallbackCard(preview, visual, onDownloadToLocal, onOpenExternal)
        }
    }
}

// ---------- 1. Code & Text Viewer (with syntax highlight, search, line numbers, font size, soft-wrap) ----------

@Composable
private fun CodeTextViewer(
    text: String,
    extension: String,
    truncated: Boolean = false,
    onLoadFullText: (() -> Unit)? = null,
    targetStartLine: Int? = null,
    targetEndLine: Int? = null,
) {
    val dark = AppSurfaces.isDark()
    var showLineNumbers by remember { mutableStateOf(true) }
    var softWrap by remember { mutableStateOf(false) }
    var fontSizeSp by remember { mutableFloatStateOf(12.5f) }
    var showSearch by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var currentMatchIdx by remember { mutableIntStateOf(0) }

    val lines = remember(text) { text.replace("\r\n", "\n").split("\n") }
    val matchingLineIndices = remember(lines, searchQuery) {
        if (searchQuery.isBlank()) emptyList()
        else {
            val q = searchQuery.lowercase()
            lines.mapIndexedNotNull { idx, line -> if (line.lowercase().contains(q)) idx else null }
        }
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val hScroll = rememberScrollState()
    val baseTextColor = MaterialTheme.colorScheme.onSurface
    val targetLineHighlightBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.36f)
    val lineNumWidth = remember(lines.size) {
        (lines.size.toString().length.coerceAtLeast(2) * 9 + 12).dp
    }

    LaunchedEffect(lines.size, targetStartLine) {
        if (targetStartLine != null && lines.isNotEmpty()) {
            val scrollIdx = (targetStartLine - 3).coerceIn(0, lines.lastIndex)
            listState.scrollToItem(scrollIdx)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Compact toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = showSearch,
                onClick = {
                    showSearch = !showSearch
                    if (!showSearch) searchQuery = ""
                },
                label = { Text("查找") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(16.dp)) },
                shape = CircleShape,
            )
            FilterChip(
                selected = softWrap,
                onClick = { softWrap = !softWrap },
                label = { Text("自动换行") },
                leadingIcon = { Icon(Icons.Rounded.WrapText, contentDescription = null, modifier = Modifier.size(16.dp)) },
                shape = CircleShape,
            )
            FilterChip(
                selected = showLineNumbers,
                onClick = { showLineNumbers = !showLineNumbers },
                label = { Text("行号") },
                shape = CircleShape,
            )
            AssistChip(
                onClick = { fontSizeSp = (fontSizeSp - 1.5f).coerceAtLeast(9.5f) },
                label = { Text("A-") },
                shape = CircleShape,
            )
            AssistChip(
                onClick = { fontSizeSp = (fontSizeSp + 1.5f).coerceAtMost(20f) },
                label = { Text("A+") },
                shape = CircleShape,
            )
            Text(
                text = "${lines.size} 行",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
        }

        if (showSearch) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TonalTextField(
                    value = searchQuery,
                    onValueChange = {
                        searchQuery = it
                        currentMatchIdx = 0
                    },
                    placeholder = { Text("在文件中查找…") },
                    singleLine = true,
                    shape = CircleShape,
                    containerColor = AppSurfaces.cardContainer(),
                    modifier = Modifier.weight(1f),
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Rounded.Close, contentDescription = "清除", modifier = Modifier.size(16.dp))
                            }
                        }
                    },
                )
                if (matchingLineIndices.isNotEmpty()) {
                    Text(
                        text = "${currentMatchIdx + 1}/${matchingLineIndices.size}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    IconButton(
                        onClick = {
                            currentMatchIdx = (currentMatchIdx - 1 + matchingLineIndices.size) % matchingLineIndices.size
                            scope.launch { listState.animateScrollToItem(matchingLineIndices[currentMatchIdx]) }
                        },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = "上一处")
                    }
                    IconButton(
                        onClick = {
                            currentMatchIdx = (currentMatchIdx + 1) % matchingLineIndices.size
                            scope.launch { listState.animateScrollToItem(matchingLineIndices[currentMatchIdx]) }
                        },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "下一处")
                    }
                }
            }
        }

        if (truncated && onLoadFullText != null) {
            TruncatedPreviewBanner(onLoadFullText = onLoadFullText)
        }

        Surface(
            shape = RoundedCornerShape(20.dp),
            color = AppSurfaces.cardContainer(),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            SelectionContainer {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(vertical = 10.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (!softWrap) Modifier.horizontalScroll(hScroll) else Modifier),
                ) {
                    itemsIndexed(lines) { index, line ->
                        val lineNum = index + 1
                        val effectiveEnd = targetEndLine?.takeIf { targetStartLine != null && it >= targetStartLine }
                            ?: targetStartLine
                        val isTargetLine = targetStartLine != null && effectiveEnd != null && lineNum in targetStartLine..effectiveEnd
                        val styled = remember(line, extension, dark, searchQuery, baseTextColor) {
                            highlightCodeLine(line, extension, dark, searchQuery, baseTextColor)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (isTargetLine) Modifier.background(targetLineHighlightBg) else Modifier)
                                .padding(horizontal = 10.dp, vertical = 1.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            if (showLineNumbers) {
                                Text(
                                    text = "$lineNum",
                                    style = CodeTextStyle.copy(
                                        fontSize = (fontSizeSp - 1.5f).sp,
                                        lineHeight = (fontSizeSp * 1.52f).sp,
                                        fontWeight = if (isTargetLine) FontWeight.Bold else FontWeight.Normal,
                                    ),
                                    color = if (isTargetLine) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                                    },
                                    textAlign = TextAlign.End,
                                    modifier = Modifier
                                        .width(lineNumWidth)
                                        .padding(end = 10.dp),
                                )
                            }
                            Text(
                                text = styled,
                                style = CodeTextStyle.copy(
                                    fontSize = fontSizeSp.sp,
                                    lineHeight = (fontSizeSp * 1.52f).sp,
                                ),
                                softWrap = softWrap,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TruncatedPreviewBanner(onLoadFullText: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "文件较大，当前仅加载前 256 KB",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onLoadFullText, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                Text("加载更多 (2 MB)")
            }
        }
    }
}

// ---------- 2. Markdown Viewer ----------

@Composable
private fun MarkdownFileViewer(
    text: String,
    truncated: Boolean,
    onLoadFullText: () -> Unit,
    targetStartLine: Int? = null,
    targetEndLine: Int? = null,
    onFilePathClick: ((FilePathReference) -> Unit)? = null,
) {
    var tab by remember(targetStartLine) { mutableIntStateOf(if (targetStartLine != null) 1 else 0) } // 0=Rendered, 1=Source
    Column(modifier = Modifier.fillMaxSize()) {
        TonalSegmentedControl(
            options = listOf("渲染预览", "源码"),
            selectedIndex = tab,
            onSelect = { tab = it },
            trackColor = AppSurfaces.cardContainer(),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        if (tab == 0) {
            if (truncated) {
                TruncatedPreviewBanner(onLoadFullText = onLoadFullText)
            }
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = AppSurfaces.cardContainer(),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                ) {
                    MarkdownContent(markdown = text, onFilePathClick = onFilePathClick)
                }
            }
        } else {
            CodeTextViewer(
                text = text,
                extension = "md",
                truncated = truncated,
                onLoadFullText = onLoadFullText,
                targetStartLine = targetStartLine,
                targetEndLine = targetEndLine,
            )
        }
    }
}

// ---------- 3. JSON Viewer ----------

@Composable
private fun JsonFileViewer(
    text: String,
    extension: String,
    truncated: Boolean,
    onLoadFullText: () -> Unit,
    targetStartLine: Int? = null,
    targetEndLine: Int? = null,
) {
    var tab by remember(targetStartLine) { mutableIntStateOf(if (targetStartLine != null) 1 else 0) }
    val formatted by produceState(initialValue = text, text, extension) {
        value = withContext(Dispatchers.Default) { formatJsonForPreview(text, extension) }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        TonalSegmentedControl(
            options = listOf("格式化视图", "原始文本"),
            selectedIndex = tab,
            onSelect = { tab = it },
            trackColor = AppSurfaces.cardContainer(),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        CodeTextViewer(
            text = if (tab == 0) formatted else text,
            extension = "json",
            truncated = truncated,
            onLoadFullText = onLoadFullText,
            targetStartLine = if (tab == 1) targetStartLine else null,
            targetEndLine = if (tab == 1) targetEndLine else null,
        )
    }
}

// ---------- 4. CSV / TSV Table Viewer ----------

@Composable
private fun CsvFileViewer(
    text: String,
    delimiter: Char,
    truncated: Boolean,
    onLoadFullText: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    val table by produceState<ParsedTableData?>(initialValue = null, text, delimiter) {
        value = withContext(Dispatchers.Default) { parseDelimitedTable(text, delimiter) }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        TonalSegmentedControl(
            options = listOf("表格视图", "原始文本"),
            selectedIndex = tab,
            onSelect = { tab = it },
            trackColor = AppSurfaces.cardContainer(),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        if (tab == 0) {
            if (truncated) {
                TruncatedPreviewBanner(onLoadFullText = onLoadFullText)
            }
            val data = table
            if (data == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (data.headers.isEmpty()) {
                EmptyStateView(icon = Icons.Rounded.TableChart, title = "表格为空", subtitle = "没有解析到数据行")
            } else {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "${data.headers.size} 列 · ${data.totalRowCount} 行" +
                            if (data.truncatedRows) "（显示前 ${data.rows.size} 行）" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DataGridView(
                    headers = data.headers,
                    rows = data.rows,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        } else {
            CodeTextViewer(text = text, extension = "csv", truncated = truncated, onLoadFullText = onLoadFullText)
        }
    }
}

@Composable
private fun DataGridView(
    headers: List<String>,
    rows: List<List<String>>,
    modifier: Modifier = Modifier,
) {
    val hScroll = rememberScrollState()
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = AppSurfaces.cardContainer(),
        modifier = modifier,
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val tableWidth = maxOf(maxWidth, 42.dp + (136.dp * headers.size) + 16.dp)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(hScroll),
            ) {
                // Sticky Header Row
                Row(
                    modifier = Modifier
                        .width(tableWidth)
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f))
                        .padding(vertical = 10.dp, horizontal = 8.dp),
                ) {
                    Text(
                        text = "#",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.width(42.dp).padding(horizontal = 6.dp),
                    )
                    headers.forEach { h ->
                        Text(
                            text = h,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.width(136.dp).padding(horizontal = 8.dp),
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .width(tableWidth)
                        .weight(1f),
                ) {
                    itemsIndexed(rows) { rowIdx, row ->
                        val rowBg = if (rowIdx % 2 == 1) {
                            AppSurfaces.nestedContainer().copy(alpha = 0.55f)
                        } else {
                            Color.Transparent
                        }
                        Row(
                            modifier = Modifier
                                .width(tableWidth)
                                .background(rowBg)
                                .padding(vertical = 8.dp, horizontal = 8.dp),
                        ) {
                            Text(
                                text = "${rowIdx + 1}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(42.dp).padding(horizontal = 6.dp),
                            )
                            headers.indices.forEach { colIdx ->
                                Text(
                                    text = row.getOrNull(colIdx).orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.width(136.dp).padding(horizontal = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------- 5. HTML & SVG Sandboxed WebView Viewer ----------

@SuppressLint("SetJavaScriptEnabled")
private fun WebView.configureSandboxedPreviewWebView(jsEnabled: Boolean) {
    settings.javaScriptEnabled = jsEnabled
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.domStorageEnabled = false
    settings.databaseEnabled = false
    settings.blockNetworkLoads = true
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true
    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            return true // Keep sandboxed inside preview
        }

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val scheme = request?.url?.scheme?.lowercase()
            if (scheme == "data" || scheme == "about") return null
            return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
    }
}

@Composable
private fun HtmlFileViewer(
    text: String,
    truncated: Boolean,
    onLoadFullText: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    var jsEnabled by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TonalSegmentedControl(
                options = listOf("网页预览", "HTML 源码"),
                selectedIndex = tab,
                onSelect = { tab = it },
                trackColor = AppSurfaces.cardContainer(),
                modifier = Modifier.weight(1f),
            )
            if (tab == 0) {
                FilterChip(
                    selected = jsEnabled,
                    onClick = { jsEnabled = !jsEnabled },
                    label = { Text("JS") },
                    shape = CircleShape,
                )
            }
        }

        if (tab == 0) {
            if (truncated) {
                TruncatedPreviewBanner(onLoadFullText = onLoadFullText)
            }
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.White,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                key(jsEnabled) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                configureSandboxedPreviewWebView(jsEnabled = jsEnabled)
                                tag = text
                                loadDataWithBaseURL("https://preview.local/", text, "text/html", "UTF-8", null)
                            }
                        },
                        update = { webView ->
                            if (webView.tag != text) {
                                webView.tag = text
                                webView.loadDataWithBaseURL("https://preview.local/", text, "text/html", "UTF-8", null)
                            }
                        },
                        onRelease = { it.destroy() },
                    )
                }
            }
        } else {
            CodeTextViewer(text = text, extension = "html", truncated = truncated, onLoadFullText = onLoadFullText)
        }
    }
}

@Composable
private fun SvgFileViewer(
    text: String,
    truncated: Boolean,
    onLoadFullText: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    var darkCanvas by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TonalSegmentedControl(
                options = listOf("矢量预览", "SVG 源码"),
                selectedIndex = tab,
                onSelect = { tab = it },
                trackColor = AppSurfaces.cardContainer(),
                modifier = Modifier.weight(1f),
            )
            if (tab == 0) {
                IconButton(onClick = { darkCanvas = !darkCanvas }) {
                    Icon(
                        if (darkCanvas) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                        contentDescription = "切换背景色",
                    )
                }
            }
        }

        if (tab == 0) {
            if (truncated) {
                TruncatedPreviewBanner(onLoadFullText = onLoadFullText)
            }
            val bgCss = if (darkCanvas) "#1A1C1E" else "#F8FAFD"
            val htmlWrapper = remember(text, bgCss) {
                """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=8,user-scalable=yes"><style>
                    html,body{margin:0;padding:0;width:100%;height:100%;background:$bgCss;display:flex;align-items:center;justify-content:center;}
                    svg{max-width:96vw;max-height:92vh;width:auto;height:auto;}
                </style></head><body>$text</body></html>"""
            }
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = if (darkCanvas) Color(0xFF1A1C1E) else Color(0xFFF8FAFD),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                key(darkCanvas) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                setBackgroundColor(if (darkCanvas) AndroidColor.parseColor("#1A1C1E") else AndroidColor.parseColor("#F8FAFD"))
                                configureSandboxedPreviewWebView(jsEnabled = false)
                                tag = htmlWrapper
                                loadDataWithBaseURL("https://svg.local/", htmlWrapper, "text/html", "UTF-8", null)
                            }
                        },
                        update = { webView ->
                            if (webView.tag != htmlWrapper) {
                                webView.tag = htmlWrapper
                                webView.loadDataWithBaseURL("https://svg.local/", htmlWrapper, "text/html", "UTF-8", null)
                            }
                        },
                        onRelease = { it.destroy() },
                    )
                }
            }
        } else {
            CodeTextViewer(text = text, extension = "xml", truncated = truncated, onLoadFullText = onLoadFullText)
        }
    }
}

// ---------- 6. Image Viewer (PNG, JPG, WebP, Animated GIF/WebP, BMP, ICO, HEIC + Pinch Zoom & Pan) ----------

private sealed interface ImageLoadState {
    data object Loading : ImageLoadState
    data class Loaded(val bitmap: Bitmap) : ImageLoadState
    data object Failed : ImageLoadState
}

@Composable
private fun ImageFileViewer(file: File, ext: String) {
    var darkBackdrop by remember { mutableStateOf(true) }
    var scale by remember(file.absolutePath) { mutableFloatStateOf(1f) }
    var offset by remember(file.absolutePath) { mutableStateOf(Offset.Zero) }
    var imageDims by remember(file.absolutePath) { mutableStateOf<Pair<Int, Int>?>(null) }
    var animDecodeFailed by remember(file.absolutePath) { mutableStateOf(false) }

    val isAnimatedCandidate = ext in setOf("gif", "webp") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !animDecodeFailed

    val bitmapState by produceState<ImageLoadState>(
        initialValue = ImageLoadState.Loading,
        file.absolutePath,
        isAnimatedCandidate,
    ) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, opts)
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    imageDims = opts.outWidth to opts.outHeight
                }
                if (isAnimatedCandidate) return@runCatching ImageLoadState.Loading
                val maxDim = 2560
                var sample = 1
                while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) {
                    sample *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
                if (bmp != null) ImageLoadState.Loaded(bmp) else ImageLoadState.Failed
            }.getOrElse { ImageLoadState.Failed }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = imageDims?.let { "${it.first} × ${it.second} px · 双击或双指缩放" } ?: "双指缩放与拖动",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (scale > 1.05f) {
                    AssistChip(
                        onClick = {
                            scale = 1f
                            offset = Offset.Zero
                        },
                        label = { Text("重置 ${(scale * 100).toInt()}%") },
                        shape = CircleShape,
                    )
                }
                IconButton(onClick = { darkBackdrop = !darkBackdrop }) {
                    Icon(
                        if (darkBackdrop) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                        contentDescription = "切换背景",
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(if (darkBackdrop) Color(0xFF121316) else Color(0xFFF3F5F9))
                .clipToBounds()
                .pointerInput(file.absolutePath) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val newScale = (scale * zoom).coerceIn(1f, 8f)
                        scale = newScale
                        offset = if (newScale <= 1.01f) Offset.Zero else offset + pan
                    }
                }
                .pointerInput(file.absolutePath) {
                    detectTapGestures(
                        onDoubleTap = {
                            if (scale > 1.5f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = 2.8f
                            }
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            if (isAnimatedCandidate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                AndroidView(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = scale,
                            scaleY = scale,
                            translationX = offset.x,
                            translationY = offset.y,
                        ),
                    factory = { ctx ->
                        ImageView(ctx).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                        }
                    },
                    update = { view ->
                        if (view.tag != file.absolutePath) {
                            view.tag = file.absolutePath
                            (view.drawable as? AnimatedImageDrawable)?.stop()
                            runCatching {
                                val src = ImageDecoder.createSource(file)
                                val drawable = ImageDecoder.decodeDrawable(src)
                                view.setImageDrawable(drawable)
                                if (drawable is AnimatedImageDrawable) drawable.start()
                            }.onFailure {
                                animDecodeFailed = true
                            }
                        }
                    },
                    onRelease = { view ->
                        (view.drawable as? AnimatedImageDrawable)?.stop()
                        view.setImageDrawable(null)
                    },
                )
            } else {
                when (val imgState = bitmapState) {
                    ImageLoadState.Loading -> CircularProgressIndicator()
                    ImageLoadState.Failed -> EmptyStateView(
                        icon = Icons.Rounded.BrokenImage,
                        title = "无法解码图片",
                        subtitle = "文件可能已损坏或格式不受当前系统解码器支持，请尝试下载到本地查看。",
                    )
                    is ImageLoadState.Loaded -> Image(
                        bitmap = imgState.bitmap.asImageBitmap(),
                        contentDescription = file.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(
                                scaleX = scale,
                                scaleY = scale,
                                translationX = offset.x,
                                translationY = offset.y,
                            ),
                    )
                }
            }
        }
    }
}

// ---------- 7. Native PDF Viewer (Android PdfRenderer, Multi-page, Zoom) ----------

private sealed interface PdfOpenResult {
    data class Ready(
        val pfd: ParcelFileDescriptor,
        val renderer: PdfRenderer,
        val pageCount: Int,
    ) : PdfOpenResult

    data class Failed(val message: String) : PdfOpenResult
}

@Composable
private fun PdfFileViewer(file: File) {
    var zoomLevel by remember(file.absolutePath) { mutableFloatStateOf(1f) }
    val openResult = remember(file.absolutePath) {
        var openedPfd: ParcelFileDescriptor? = null
        try {
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            openedPfd = pfd
            val renderer = PdfRenderer(pfd)
            PdfOpenResult.Ready(pfd, renderer, renderer.pageCount)
        } catch (t: Throwable) {
            runCatching { openedPfd?.close() }
            PdfOpenResult.Failed(t.message ?: "无法解析 PDF 文件（可能已加密）")
        }
    }

    DisposableEffect(openResult) {
        onDispose {
            if (openResult is PdfOpenResult.Ready) {
                runCatching { openResult.renderer.close() }
                runCatching { openResult.pfd.close() }
            }
        }
    }

    if (openResult is PdfOpenResult.Failed) {
        EmptyStateView(
            icon = Icons.Rounded.PictureAsPdf,
            title = "PDF 预览失败",
            subtitle = openResult.message,
        )
        return
    }

    val ready = openResult as PdfOpenResult.Ready
    val renderer = ready.renderer
    val pageCount = ready.pageCount
    val renderLock = remember(renderer) { Any() }
    val hScroll = rememberScrollState()

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "共 $pageCount 页 · 缩放 ${(zoomLevel * 100).toInt()}%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AssistChip(
                    onClick = { zoomLevel = (zoomLevel - 0.25f).coerceAtLeast(1f) },
                    label = { Text("-") },
                    shape = CircleShape,
                )
                AssistChip(
                    onClick = { zoomLevel = (zoomLevel + 0.25f).coerceAtMost(2.5f) },
                    label = { Text("+") },
                    shape = CircleShape,
                )
            }
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            val basePageWidth = (maxWidth - 24.dp).coerceAtLeast(240.dp)
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (zoomLevel > 1.05f) Modifier.horizontalScroll(hScroll) else Modifier),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(pageCount) { pageIdx ->
                    PdfPageCard(
                        renderer = renderer,
                        renderLock = renderLock,
                        pageIndex = pageIdx,
                        pageCount = pageCount,
                        zoomLevel = zoomLevel,
                        basePageWidth = basePageWidth,
                    )
                }
            }
        }
    }
}

@Composable
private fun PdfPageCard(
    renderer: PdfRenderer,
    renderLock: Any,
    pageIndex: Int,
    pageCount: Int,
    zoomLevel: Float,
    basePageWidth: Dp,
) {
    val bmp by produceState<Bitmap?>(initialValue = null, renderer, pageIndex, zoomLevel) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                synchronized(renderLock) {
                    renderer.openPage(pageIndex).use { page ->
                        val targetWidth = (1180 * zoomLevel.coerceAtMost(2f)).toInt().coerceIn(720, 2200)
                        val scale = targetWidth.toFloat() / page.width.coerceAtLeast(1)
                        val targetHeight = (page.height * scale).toInt().coerceAtLeast(1)
                        val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(AndroidColor.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bitmap
                    }
                }
            }.getOrNull()
        }
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = if (zoomLevel > 1.05f) Modifier.width(basePageWidth * zoomLevel) else Modifier.fillMaxWidth(),
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color.White,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (bmp == null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp))
                }
            } else {
                Image(
                    bitmap = bmp!!.asImageBitmap(),
                    contentDescription = "第 ${pageIndex + 1} 页",
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = "第 ${pageIndex + 1} / $pageCount 页",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ---------- 8. Audio Player Viewer ----------

@Composable
private fun AudioFileViewer(file: File, title: String, size: Long) {
    var isPrepared by remember(file.absolutePath) { mutableStateOf(false) }
    var isPlaying by remember(file.absolutePath) { mutableStateOf(false) }
    var durationMs by remember(file.absolutePath) { mutableIntStateOf(0) }
    var positionMs by remember(file.absolutePath) { mutableIntStateOf(0) }
    var speed by remember(file.absolutePath) { mutableFloatStateOf(1f) }
    var audioError by remember(file.absolutePath) { mutableStateOf<String?>(null) }

    val player = remember(file.absolutePath) {
        MediaPlayer().apply {
            runCatching {
                setDataSource(file.absolutePath)
                setOnPreparedListener { mp ->
                    durationMs = mp.duration.coerceAtLeast(0)
                    isPrepared = true
                }
                setOnCompletionListener {
                    isPlaying = false
                    positionMs = durationMs
                }
                setOnErrorListener { _, what, extra ->
                    audioError = "音频解码失败 ($what / $extra)"
                    true
                }
                prepareAsync()
            }.onFailure {
                audioError = it.message ?: "无法加载音频文件"
            }
        }
    }

    DisposableEffect(player) {
        onDispose {
            runCatching { if (player.isPlaying) player.stop() }
            runCatching { player.release() }
        }
    }

    LaunchedEffect(isPlaying, isPrepared) {
        while (isPlaying && isPrepared) {
            positionMs = runCatching { player.currentPosition }.getOrDefault(positionMs)
            delay(250L)
        }
    }

    if (audioError != null) {
        EmptyStateView(icon = Icons.Rounded.AudioFile, title = "无法播放音频", subtitle = audioError!!)
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(30.dp),
            color = AppSurfaces.cardContainer(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Surface(
                    shape = RoundedCornerShape(26.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                    modifier = Modifier.size(92.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Rounded.GraphicEq,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(46.dp),
                        )
                    }
                }
                Spacer(Modifier.height(18.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = formatReadableFileSize(size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(22.dp))

                Slider(
                    value = if (durationMs > 0) positionMs.toFloat() / durationMs.toFloat() else 0f,
                    onValueChange = { frac ->
                        if (isPrepared && durationMs > 0) {
                            val target = (frac * durationMs).toInt()
                            positionMs = target
                            runCatching { player.seekTo(target) }
                        }
                    },
                    enabled = isPrepared && durationMs > 0,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(formatDurationMs(positionMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(formatDurationMs(durationMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                Spacer(Modifier.height(18.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    IconButton(
                        enabled = isPrepared,
                        onClick = {
                            val next = (positionMs - 10_000).coerceAtLeast(0)
                            positionMs = next
                            runCatching { player.seekTo(next) }
                        },
                    ) {
                        Icon(Icons.Rounded.Replay10, contentDescription = "快退 10 秒", modifier = Modifier.size(28.dp))
                    }

                    FilledIconButton(
                        enabled = isPrepared,
                        onClick = {
                            if (isPlaying) {
                                runCatching { player.pause() }
                                isPlaying = false
                            } else {
                                runCatching {
                                    player.playbackParams = PlaybackParams().setSpeed(speed)
                                    player.start()
                                    isPlaying = true
                                }
                            }
                        },
                        modifier = Modifier.size(62.dp),
                    ) {
                        Icon(
                            if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (isPlaying) "暂停" else "播放",
                            modifier = Modifier.size(34.dp),
                        )
                    }

                    IconButton(
                        enabled = isPrepared,
                        onClick = {
                            val next = (positionMs + 10_000).coerceAtMost(durationMs)
                            positionMs = next
                            runCatching { player.seekTo(next) }
                        },
                    ) {
                        Icon(Icons.Rounded.Forward10, contentDescription = "快进 10 秒", modifier = Modifier.size(28.dp))
                    }
                }

                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { s ->
                        FilterChip(
                            selected = speed == s,
                            onClick = {
                                speed = s
                                if (isPlaying) {
                                    runCatching { player.playbackParams = PlaybackParams().setSpeed(s) }
                                }
                            },
                            label = { Text("${s}x") },
                            shape = CircleShape,
                        )
                    }
                }
            }
        }
    }
}

private fun formatDurationMs(ms: Int): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val min = totalSec / 60
    val sec = totalSec % 60
    return String.format(Locale.US, "%02d:%02d", min, sec)
}

// ---------- 9. Video Player Viewer ----------

@Composable
private fun VideoFileViewer(file: File, onOpenExternal: () -> Unit) {
    var videoViewRef by remember { mutableStateOf<VideoView?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var durationMs by remember { mutableIntStateOf(0) }
    var positionMs by remember { mutableIntStateOf(0) }
    var videoError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(isPlaying, videoViewRef) {
        while (isPlaying) {
            positionMs = runCatching { videoViewRef?.currentPosition ?: positionMs }.getOrDefault(positionMs)
            delay(300L)
        }
    }

    if (videoError != null) {
        EmptyStateView(
            icon = Icons.Rounded.VideoFile,
            title = "内置播放器不支持该视频编码",
            subtitle = videoError!!,
            action = {
                Button(onClick = onOpenExternal, shape = CircleShape) {
                    Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("用系统播放器打开")
                }
            },
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(22.dp))
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    VideoView(ctx).apply {
                        setVideoPath(file.absolutePath)
                        setOnPreparedListener { mp ->
                            durationMs = mp.duration.coerceAtLeast(0)
                            start()
                            isPlaying = true
                        }
                        setOnCompletionListener {
                            isPlaying = false
                            positionMs = durationMs
                        }
                        setOnErrorListener { _, what, extra ->
                            videoError = "视频解码失败 (code $what/$extra)，建议使用系统视频播放器打开。"
                            true
                        }
                        videoViewRef = this
                    }
                },
                onRelease = {
                    runCatching { it.stopPlayback() }
                },
            )
        }

        Spacer(Modifier.height(10.dp))
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = AppSurfaces.cardContainer(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Slider(
                    value = if (durationMs > 0) positionMs.toFloat() / durationMs.toFloat() else 0f,
                    onValueChange = { frac ->
                        if (durationMs > 0) {
                            val target = (frac * durationMs).toInt()
                            positionMs = target
                            runCatching { videoViewRef?.seekTo(target) }
                        }
                    },
                    enabled = durationMs > 0,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${formatDurationMs(positionMs)} / ${formatDurationMs(durationMs)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalIconButton(
                            onClick = {
                                val vv = videoViewRef ?: return@FilledTonalIconButton
                                if (isPlaying) {
                                    vv.pause()
                                    isPlaying = false
                                } else {
                                    vv.start()
                                    isPlaying = true
                                }
                            },
                        ) {
                            Icon(if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, contentDescription = "播放/暂停")
                        }
                        AssistChip(
                            onClick = onOpenExternal,
                            label = { Text("外部播放") },
                            leadingIcon = { Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            shape = CircleShape,
                        )
                    }
                }
            }
        }
    }
}

// ---------- 10. Office Document Viewer (DOCX, XLSX, PPTX, ODT, ODS, ODP, EPUB, RTF) ----------

@Composable
private fun OfficeFileViewer(
    file: File,
    extension: String,
    onDownloadToLocal: () -> Unit,
    onOpenExternal: () -> Unit,
) {
    val parsed by produceState<OfficePreviewData?>(initialValue = null, file.absolutePath, extension) {
        value = withContext(Dispatchers.IO) { parseOfficeDocument(file, extension) }
    }

    val data = parsed
    if (data == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Quick action bar to open in native Office / WPS app
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AssistChip(
                onClick = onOpenExternal,
                label = { Text("用本机办公应用打开") },
                leadingIcon = { Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp)) },
                shape = CircleShape,
            )
            AssistChip(
                onClick = onDownloadToLocal,
                label = { Text("下载到本地") },
                leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp)) },
                shape = CircleShape,
            )
        }

        when (data) {
            is OfficePreviewData.Document -> {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = AppSurfaces.cardContainer(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    SelectionContainer {
                        LazyColumn(
                            contentPadding = PaddingValues(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(data.blocks) { block ->
                                when (block) {
                                    is OfficeDocBlock.Heading -> Text(
                                        text = block.text,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(top = 6.dp),
                                    )
                                    is OfficeDocBlock.Paragraph -> Text(
                                        text = block.text,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    is OfficeDocBlock.Table -> {
                                        val headers = block.rows.firstOrNull().orEmpty()
                                        val body = block.rows.drop(1)
                                        DataGridView(
                                            headers = headers.ifEmpty { listOf("列 1") },
                                            rows = body,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 120.dp, max = 360.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            is OfficePreviewData.Spreadsheet -> {
                var selectedSheetIdx by remember(data) { mutableIntStateOf(0) }
                val activeSheet = data.sheets.getOrNull(selectedSheetIdx) ?: data.sheets.first()
                if (data.sheets.size > 1) {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(data.sheets) { idx, sheet ->
                            FilterChip(
                                selected = idx == selectedSheetIdx,
                                onClick = { selectedSheetIdx = idx },
                                label = { Text(sheet.name) },
                                shape = CircleShape,
                            )
                        }
                    }
                }
                val colCount = activeSheet.rows.firstOrNull()?.size ?: 0
                val headers = (0 until colCount).map { idx ->
                    activeSheet.rows.firstOrNull()?.getOrNull(idx)?.ifBlank { "列 ${idx + 1}" } ?: "列 ${idx + 1}"
                }
                if (activeSheet.rows.isEmpty()) {
                    EmptyStateView(icon = Icons.Rounded.GridOn, title = "工作表为空", subtitle = activeSheet.name)
                } else {
                    DataGridView(
                        headers = headers,
                        rows = activeSheet.rows.drop(1),
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            is OfficePreviewData.Presentation -> {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(data.slides, key = { it.index }) { slide ->
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = AppSurfaces.cardContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            SelectionContainer {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Surface(
                                        shape = CircleShape,
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                    ) {
                                        Text(
                                            text = "幻灯片 ${slide.index}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        )
                                    }
                                    Spacer(Modifier.height(10.dp))
                                    Text(
                                        text = slide.title,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    if (slide.bodyLines.isNotEmpty()) {
                                        Spacer(Modifier.height(8.dp))
                                        slide.bodyLines.forEach { line ->
                                            Text(
                                                text = "• $line",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            is OfficePreviewData.Unsupported -> {
                EmptyStateView(
                    icon = Icons.Rounded.Description,
                    title = "暂不支持直接渲染该文档",
                    subtitle = data.reason,
                    action = {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilledTonalButton(onClick = onOpenExternal, shape = CircleShape) {
                                Text("用其他应用打开")
                            }
                            Button(onClick = onDownloadToLocal, shape = CircleShape) {
                                Text("下载到本地")
                            }
                        }
                    },
                )
            }
        }
    }
}

// ---------- 11. Archive Inspector (ZIP, JAR, APK, AAR, TAR, TAR.GZ) ----------

@Composable
private fun ArchiveFileViewer(
    file: File,
    fileName: String,
    onDownloadToLocal: () -> Unit,
    onOpenExternal: () -> Unit,
) {
    val archive by produceState<ArchivePreviewData?>(initialValue = null, file.absolutePath, fileName) {
        value = withContext(Dispatchers.IO) { inspectArchiveFile(file, fileName) }
    }
    var filterQuery by remember { mutableStateOf("") }
    var innerEntryPreview by remember { mutableStateOf<Pair<String, String>?>(null) }
    val scope = rememberCoroutineScope()

    val data = archive
    if (data == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    val filteredEntries = remember(data.entries, filterQuery) {
        val q = filterQuery.trim().lowercase()
        if (q.isEmpty()) data.entries else data.entries.filter { it.name.lowercase().contains(q) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "共 ${data.totalEntries} 项 · 解压后 ${formatReadableFileSize(data.totalSize)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AssistChip(
                onClick = onDownloadToLocal,
                label = { Text("下载归档") },
                leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp)) },
                shape = CircleShape,
            )
        }

        if (data.note != null) {
            Text(
                text = data.note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            )
        }

        if (data.entries.isNotEmpty()) {
            TonalTextField(
                value = filterQuery,
                onValueChange = { filterQuery = it },
                placeholder = { Text("筛选压缩包内文件…") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                singleLine = true,
                shape = CircleShape,
                containerColor = AppSurfaces.cardContainer(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(filteredEntries, key = { it.name }) { item ->
                    val canTapInner = data.supportsInnerPreview && !item.isDirectory
                    Surface(
                        onClick = {
                            if (canTapInner) {
                                scope.launch {
                                    val bytes = withContext(Dispatchers.IO) { readZipInnerEntryBytes(file, item.name) }.getOrNull()
                                    if (bytes != null) {
                                        val isBinary = bytes.take(2048).any { it == 0.toByte() }
                                        val previewText = if (isBinary) {
                                            formatHexDumpLines(bytes.take(4096).toByteArray()).joinToString("\n")
                                        } else {
                                            bytes.toString(Charsets.UTF_8)
                                        }
                                        innerEntryPreview = item.name to previewText
                                    }
                                }
                            }
                        },
                        enabled = canTapInner,
                        shape = RoundedCornerShape(14.dp),
                        color = AppSurfaces.cardContainer(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (item.isDirectory) Icons.Rounded.Folder else Icons.Rounded.InsertDriveFile,
                                contentDescription = null,
                                tint = if (item.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!item.isDirectory) {
                                    Text(
                                        text = formatReadableFileSize(item.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (canTapInner) {
                                Icon(
                                    Icons.Rounded.Visibility,
                                    contentDescription = "查看内部文件",
                                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        } else {
            EmptyStateView(
                icon = Icons.Rounded.FolderZip,
                title = "无法直接展开该压缩包",
                subtitle = data.note ?: "请下载到手机本地使用解压工具打开",
                action = {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilledTonalButton(onClick = onOpenExternal, shape = CircleShape) { Text("用其他应用打开") }
                        Button(onClick = onDownloadToLocal, shape = CircleShape) { Text("下载到本地") }
                    }
                },
            )
        }
    }

    innerEntryPreview?.let { (entryName, content) ->
        AlertDialog(
            onDismissRequest = { innerEntryPreview = null },
            title = {
                Text(
                    text = entryName.substringAfterLast('/'),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState()),
                ) {
                    SelectionContainer {
                        Text(text = content, style = CodeTextStyle)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { innerEntryPreview = null }) { Text("关闭") }
            },
        )
    }
}

// ---------- 12. SQLite Database Viewer ----------

@Composable
private fun SqliteDatabaseViewer(
    file: File,
    onDownloadToLocal: () -> Unit,
    onOpenExternal: () -> Unit,
) {
    val tablesResult by produceState<Result<List<SqliteTableInfo>>?>(initialValue = null, file.absolutePath) {
        value = withContext(Dispatchers.IO) { inspectSqliteTables(file) }
    }
    var selectedTable by remember { mutableStateOf<String?>(null) }

    val result = tablesResult
    if (result == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    val tables = result.getOrNull()
    if (tables == null) {
        EmptyStateView(
            icon = Icons.Rounded.Storage,
            title = "无法打开 SQLite 数据库",
            subtitle = result.exceptionOrNull()?.message ?: "文件可能不是有效的 SQLite 3 数据库或已加密。",
            action = {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(onClick = onOpenExternal, shape = CircleShape) { Text("用其他应用打开") }
                    Button(onClick = onDownloadToLocal, shape = CircleShape) { Text("下载到本地") }
                }
            },
        )
        return
    }

    LaunchedEffect(tables) {
        if (selectedTable == null && tables.isNotEmpty()) {
            selectedTable = tables.first().name
        }
    }

    val tableRowsResult by produceState<Result<SqliteTableRows>?>(initialValue = null, file.absolutePath, selectedTable) {
        val target = selectedTable ?: return@produceState
        value = withContext(Dispatchers.IO) { querySqliteTablePreview(file, target) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(tables, key = { it.name }) { tbl ->
                FilterChip(
                    selected = tbl.name == selectedTable,
                    onClick = { selectedTable = tbl.name },
                    label = {
                        Text(if (tbl.rowCount >= 0) "${tbl.name} (${tbl.rowCount})" else tbl.name)
                    },
                    shape = CircleShape,
                )
            }
        }

        val rowsData = tableRowsResult?.getOrNull()
        if (tables.isEmpty()) {
            EmptyStateView(icon = Icons.Rounded.Storage, title = "数据库没有用户表", subtitle = "sqlite_master 中未找到数据表")
        } else if (rowsData == null) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            DataGridView(
                headers = rowsData.columns,
                rows = rowsData.rows,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

// ---------- 13. Binary & Hex Inspector Fallback ----------

@Composable
private fun BinaryFallbackCard(
    preview: WorkspaceFilePreview,
    visual: FileVisualMeta,
    onDownloadToLocal: () -> Unit,
    onOpenExternal: () -> Unit,
) {
    val sampleBytes = preview.hexPreviewBytes
    val magicHint = remember(sampleBytes) { sampleBytes?.let { detectMagicHeaderHint(it) } }
    val hexLines = remember(sampleBytes) { sampleBytes?.let { formatHexDumpLines(it) }.orEmpty() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = AppSurfaces.cardContainer(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = visual.accentColor.copy(alpha = 0.14f),
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(visual.icon, contentDescription = null, tint = visual.accentColor, modifier = Modifier.size(24.dp))
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(preview.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "${preview.resolvedMimeType.ifBlank { "application/octet-stream" }} · ${formatReadableFileSize(preview.resolvedSize)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (magicHint != null) {
                            Text(
                                text = "文件头识别：$magicHint",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onDownloadToLocal,
                        shape = CircleShape,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("下载到手机本地")
                    }
                    FilledTonalButton(
                        onClick = onOpenExternal,
                        shape = CircleShape,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("其他应用打开")
                    }
                }
            }
        }

        if (hexLines.isNotEmpty()) {
            Text(
                text = "十六进制预览（前 ${sampleBytes?.size ?: 0} 字节）",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = AppSurfaces.cardContainer(),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                SelectionContainer {
                    LazyColumn(
                        contentPadding = PaddingValues(12.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .horizontalScroll(rememberScrollState()),
                    ) {
                        items(hexLines) { line ->
                            Text(
                                text = line,
                                style = CodeTextStyle.copy(fontSize = 11.5.sp, lineHeight = 17.sp),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

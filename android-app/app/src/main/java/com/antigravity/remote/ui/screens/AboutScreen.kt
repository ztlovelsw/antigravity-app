package com.antigravity.remote.ui.screens

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.BuildConfig
import com.antigravity.remote.data.AppMetadata
import com.antigravity.remote.data.AppUpdateState
import com.antigravity.remote.data.AppUpdateStatus
import com.antigravity.remote.data.AppUpdater
import com.antigravity.remote.ui.components.AntigravitySparkle
import com.antigravity.remote.ui.components.GoogleSectionCard
import com.antigravity.remote.ui.components.MarkdownContent
import com.antigravity.remote.ui.components.SectionHeader
import com.antigravity.remote.ui.components.expressiveGroupShape
import com.antigravity.remote.ui.components.formatRelativeTime
import com.antigravity.remote.ui.theme.AppSurfaces
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    updateState: AppUpdateState,
    agyVersion: String?,
    onBack: () -> Unit,
    onCheckUpdate: () -> Unit,
    onDownloadAndInstall: () -> Unit,
    onCancelDownload: () -> Unit,
    onInstallDownloaded: () -> Unit,
    onOpenInstallPermission: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val pageBg = AppSurfaces.pageBackground()
    var copiedRepo by remember { mutableStateOf(false) }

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
            title = { Text("关于", fontWeight = FontWeight.SemiBold) },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = pageBg),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Hero App Identity Card
            Surface(
                shape = RoundedCornerShape(26.dp),
                color = AppSurfaces.cardContainer(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                        modifier = Modifier.size(68.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            AntigravitySparkle(
                                size = 38.dp,
                                animated = updateState.status == AppUpdateStatus.CHECKING ||
                                    updateState.status == AppUpdateStatus.DOWNLOADING,
                            )
                        }
                    }

                    Text(
                        text = AppMetadata.APP_NAME,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )

                    Text(
                        text = "基于 Tailscale 与 Cloudflared 双通道的 Antigravity 手机远程控制台",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                        ) {
                            Text(
                                text = "v${updateState.currentVersion} (${updateState.currentVersionCode})",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp),
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = AppSurfaces.nestedContainer(),
                        ) {
                            Text(
                                text = if (BuildConfig.DEBUG) "Debug" else "Release",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            // 2. Online Update Card
            GoogleSectionCard(
                title = "应用更新",
                trailing = {
                    if (updateState.lastCheckedAtMs != null) {
                        val checkedTime = remember(updateState.lastCheckedAtMs) {
                            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(updateState.lastCheckedAtMs))
                        }
                        Text(
                            text = "上次检查 $checkedTime",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 6.dp),
                        )
                    }
                },
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val release = updateState.latestRelease
                    val (statusIcon, statusTint, statusTitle, statusSubtitle) = when (updateState.status) {
                        AppUpdateStatus.IDLE -> QuadUpdate(
                            Icons.Rounded.SystemUpdate,
                            MaterialTheme.colorScheme.primary,
                            "在线检查更新",
                            "通过 GitHub Releases 检测新版本并支持应用内直接下载安装",
                        )
                        AppUpdateStatus.CHECKING -> QuadUpdate(
                            Icons.Rounded.Sync,
                            MaterialTheme.colorScheme.primary,
                            "正在检查更新...",
                            "正在获取 GitHub 最新发布信息",
                        )
                        AppUpdateStatus.UP_TO_DATE -> QuadUpdate(
                            Icons.Rounded.Verified,
                            MaterialTheme.colorScheme.tertiary,
                            "当前已是最新版本",
                            release?.let { "已同步 GitHub 最新版 ${it.tagName}" }
                                ?: "当前版本 v${updateState.currentVersion} 暂无更新发布",
                        )
                        AppUpdateStatus.UPDATE_AVAILABLE -> QuadUpdate(
                            Icons.Rounded.NewReleases,
                            MaterialTheme.colorScheme.primary,
                            "发现新版本 ${release?.tagName.orEmpty()}",
                            buildString {
                                append("当前 v${updateState.currentVersion} → 最新 ${release?.tagName.orEmpty()}")
                                if ((release?.apkSizeBytes ?: 0L) > 0L) {
                                    append(" · ${formatApkSize(release!!.apkSizeBytes)}")
                                }
                            },
                        )
                        AppUpdateStatus.DOWNLOADING -> QuadUpdate(
                            Icons.Rounded.Download,
                            MaterialTheme.colorScheme.primary,
                            "正在下载 ${release?.tagName.orEmpty()}",
                            if (updateState.totalBytes > 0L) {
                                "${formatApkSize(updateState.downloadedBytes)} / ${formatApkSize(updateState.totalBytes)} (${(updateState.downloadProgress * 100).toInt()}%)"
                            } else {
                                "已下载 ${formatApkSize(updateState.downloadedBytes)}"
                            },
                        )
                        AppUpdateStatus.READY_TO_INSTALL -> QuadUpdate(
                            Icons.Rounded.InstallMobile,
                            MaterialTheme.colorScheme.tertiary,
                            "更新包已下载完成",
                            release?.apkAssetName ?: "点击下方按钮立即调起系统安装器完成更新",
                        )
                        AppUpdateStatus.NEEDS_INSTALL_PERMISSION -> QuadUpdate(
                            Icons.Rounded.AdminPanelSettings,
                            MaterialTheme.colorScheme.error,
                            "需要授予安装未知应用权限",
                            "安装包已就绪，请在系统设置中允许 Antigravity 安装应用后返回继续",
                        )
                        AppUpdateStatus.ERROR -> QuadUpdate(
                            Icons.Rounded.ErrorOutline,
                            MaterialTheme.colorScheme.error,
                            "更新检查或下载失败",
                            updateState.errorMessage ?: "请检查网络连接后重试",
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = statusTint.copy(alpha = 0.14f),
                            modifier = Modifier.size(42.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (updateState.status == AppUpdateStatus.CHECKING) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.4.dp,
                                        color = statusTint,
                                    )
                                } else {
                                    Icon(
                                        imageVector = statusIcon,
                                        contentDescription = null,
                                        tint = statusTint,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = statusTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = statusSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // Download progress bar
                    AnimatedVisibility(visible = updateState.status == AppUpdateStatus.DOWNLOADING) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (updateState.totalBytes > 0L) {
                                LinearProgressIndicator(
                                    progress = { updateState.downloadProgress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(7.dp)
                                        .clip(CircleShape),
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(7.dp)
                                        .clip(CircleShape),
                                )
                            }
                        }
                    }

                    // Release notes card when an update is available or downloaded
                    if (updateState.hasUpdate && release != null) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = AppSurfaces.nestedContainer(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = release.title,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (release.publishedAt.isNotBlank()) {
                                        Text(
                                            text = formatRelativeTime(release.publishedAt),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (release.releaseNotes.isNotBlank()) {
                                    MarkdownContent(markdown = release.releaseNotes)
                                } else {
                                    Text(
                                        text = "该版本未附带详细更新说明。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    // Action buttons row
                    when (updateState.status) {
                        AppUpdateStatus.DOWNLOADING -> {
                            FilledTonalButton(
                                onClick = onCancelDownload,
                                shape = CircleShape,
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("取消下载", fontWeight = FontWeight.SemiBold)
                            }
                        }
                        AppUpdateStatus.UPDATE_AVAILABLE -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = onDownloadAndInstall,
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        if (release?.apkDownloadUrl != null) "在线更新" else "前往下载",
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                FilledTonalButton(
                                    onClick = {
                                        AppUpdater.openExternalUrl(context, release?.htmlUrl ?: AppMetadata.RELEASES_URL)
                                    },
                                    shape = CircleShape,
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Release")
                                }
                            }
                        }
                        AppUpdateStatus.READY_TO_INSTALL -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = onInstallDownloaded,
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.InstallMobile, contentDescription = null, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("立即安装更新", fontWeight = FontWeight.SemiBold)
                                }
                                FilledTonalButton(
                                    onClick = onCheckUpdate,
                                    shape = CircleShape,
                                ) {
                                    Text("重新检查")
                                }
                            }
                        }
                        AppUpdateStatus.NEEDS_INSTALL_PERMISSION -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = onOpenInstallPermission,
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("去授权权限", fontWeight = FontWeight.SemiBold)
                                }
                                FilledTonalButton(
                                    onClick = onInstallDownloaded,
                                    shape = CircleShape,
                                ) {
                                    Text("立即安装")
                                }
                            }
                        }
                        AppUpdateStatus.ERROR -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FilledTonalButton(
                                    onClick = onCheckUpdate,
                                    shape = CircleShape,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("重试检查", fontWeight = FontWeight.SemiBold)
                                }
                                FilledTonalButton(
                                    onClick = { AppUpdater.openExternalUrl(context, AppMetadata.RELEASES_URL) },
                                    shape = CircleShape,
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Releases")
                                }
                            }
                        }
                        else -> {
                            FilledTonalButton(
                                onClick = onCheckUpdate,
                                enabled = updateState.status != AppUpdateStatus.CHECKING,
                                shape = CircleShape,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Rounded.SystemUpdate, contentDescription = null, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (updateState.status == AppUpdateStatus.CHECKING) "检查中..." else "检查更新",
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            // 3. Project & Author Links (Expressive grouped card stack)
            Column(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(title = "项目与作者")
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    AboutLinkRow(
                        icon = Icons.Rounded.Person,
                        title = "作者",
                        subtitle = "${AppMetadata.AUTHOR_NAME} · ${AppMetadata.AUTHOR_URL}",
                        shape = expressiveGroupShape(0, 3),
                        onClick = { AppUpdater.openExternalUrl(context, AppMetadata.AUTHOR_URL) },
                    )
                    AboutLinkRow(
                        icon = Icons.Rounded.Code,
                        title = "GitHub 仓库",
                        subtitle = AppMetadata.REPO_URL,
                        shape = expressiveGroupShape(1, 3),
                        onClick = { AppUpdater.openExternalUrl(context, AppMetadata.REPO_URL) },
                        extraAction = {
                            IconButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(AppMetadata.REPO_URL))
                                    copiedRepo = true
                                },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    if (copiedRepo) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    contentDescription = "复制 GitHub 链接",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        },
                    )
                    AboutLinkRow(
                        icon = Icons.Rounded.NewReleases,
                        title = "版本发布记录 (Releases)",
                        subtitle = "查看所有历史版本与 APK 构建产物",
                        shape = expressiveGroupShape(2, 3),
                        onClick = { AppUpdater.openExternalUrl(context, AppMetadata.RELEASES_URL) },
                    )
                }
            }

            // 4. Environment Details
            GoogleSectionCard(title = "环境信息") {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AboutInfoRow("应用包名", BuildConfig.APPLICATION_ID)
                    AboutInfoRow("应用版本", "v${updateState.currentVersion} (Build ${updateState.currentVersionCode})")
                    AboutInfoRow("系统版本", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                    AboutInfoRow("电脑端 agy CLI", agyVersion?.takeIf { it.isNotBlank() }?.let { "v$it" } ?: "未连接")
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

private data class QuadUpdate(
    val icon: ImageVector,
    val tint: androidx.compose.ui.graphics.Color,
    val title: String,
    val subtitle: String,
)

@Composable
private fun AboutLinkRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    extraAction: (@Composable () -> Unit)? = null,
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
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                modifier = Modifier.size(36.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (extraAction != null) {
                extraAction()
                Spacer(Modifier.width(2.dp))
            }
            Icon(
                Icons.AutoMirrored.Rounded.OpenInNew,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun AboutInfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun formatApkSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    return when {
        mb >= 1.0 -> String.format(Locale.US, "%.2f MB", mb)
        kb >= 1.0 -> String.format(Locale.US, "%.1f KB", kb)
        else -> "$bytes B"
    }
}

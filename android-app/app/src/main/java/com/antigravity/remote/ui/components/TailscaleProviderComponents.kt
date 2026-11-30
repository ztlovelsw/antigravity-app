package com.antigravity.remote.ui.components

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.EmbeddedTailscaleBackendState
import com.antigravity.remote.data.EmbeddedTailscaleStatus
import com.antigravity.remote.data.TailscalePeer
import com.antigravity.remote.data.TailscaleProviderMode
import com.antigravity.remote.ui.theme.AppSurfaces
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TailscaleProviderControlPanel(
    providerMode: TailscaleProviderMode,
    embeddedStatus: EmbeddedTailscaleStatus,
    externalAppInstalled: Boolean,
    controlUrl: String,
    hostname: String,
    onSelectProviderMode: (TailscaleProviderMode) -> Unit,
    onStartEmbedded: (authKey: String?) -> Unit,
    onStopEmbedded: () -> Unit,
    onLogoutEmbedded: () -> Unit,
    onStartInteractiveLogin: () -> Unit,
    onSaveEmbeddedConfig: (controlUrl: String, hostname: String, authKey: String) -> Unit,
    onOpenExternalTailscaleApp: () -> Unit,
    onSelectPeerIp: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var showConfigDialog by remember { mutableStateOf(false) }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    var copiedAuthUrl by remember(embeddedStatus.authUrl) { mutableStateOf(false) }

    val modes = listOf(TailscaleProviderMode.EXTERNAL_APP, TailscaleProviderMode.EMBEDDED)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TonalSegmentedControl(
            options = listOf("独立 Tailscale App", "内嵌 Tailscale"),
            selectedIndex = modes.indexOf(providerMode).coerceAtLeast(0),
            onSelect = { idx -> onSelectProviderMode(modes[idx]) },
        )

        if (providerMode == TailscaleProviderMode.EXTERNAL_APP) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = AppSurfaces.nestedContainer(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            if (externalAppInstalled) Icons.Rounded.CheckCircle else Icons.Rounded.Info,
                            contentDescription = null,
                            tint = if (externalAppInstalled) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = if (externalAppInstalled) {
                                "使用手机上独立安装的 Tailscale App 接入内网"
                            } else {
                                "未检测到独立 Tailscale App，可安装官方 App 或切换到「内嵌 Tailscale」免安装使用"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (externalAppInstalled) {
                        FilledTonalButton(
                            onClick = onOpenExternalTailscaleApp,
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.heightIn(min = 34.dp),
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("打开 Tailscale App", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        } else {
            // Embedded Tailscale (userspace tsnet)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = AppSurfaces.nestedContainer(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Status header row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val dotColor = when (embeddedStatus.backendState) {
                            EmbeddedTailscaleBackendState.RUNNING -> MaterialTheme.colorScheme.tertiary
                            EmbeddedTailscaleBackendState.STARTING,
                            EmbeddedTailscaleBackendState.NEEDS_LOGIN -> MaterialTheme.colorScheme.primary
                            EmbeddedTailscaleBackendState.ERROR -> MaterialTheme.colorScheme.error
                            EmbeddedTailscaleBackendState.STOPPED -> MaterialTheme.colorScheme.outlineVariant
                        }
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = embeddedStatus.displayStateLabel,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val subInfo = buildList {
                                embeddedStatus.loginName.takeIf { it.isNotBlank() }?.let { add(it) }
                                embeddedStatus.tailnetName.takeIf { it.isNotBlank() }?.let { add(it) }
                                if (controlUrl.isNotBlank()) add(controlUrl.removePrefix("https://").removePrefix("http://"))
                            }.joinToString(" · ")
                            Text(
                                text = subInfo.ifBlank {
                                    "用户态内嵌节点（免系统 VPN 权限，可与 Clash 等代理共存）"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // Error banner if any
                    if (!embeddedStatus.lastError.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = embeddedStatus.lastError,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    // Browser OAuth login CTA when NeedsLogin
                    if (embeddedStatus.needsLogin) {
                        val authUrl = embeddedStatus.authUrl
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = if (!authUrl.isNullOrBlank()) {
                                        "请在浏览器中完成 Tailscale 账号授权，授权后将自动上线："
                                    } else {
                                        "正在获取 Tailscale 授权登录链接，也可以点击「配置」使用 Auth Key 登录。"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (!authUrl.isNullOrBlank()) {
                                        Button(
                                            onClick = {
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).apply {
                                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                        },
                                                    )
                                                }
                                            },
                                            shape = CircleShape,
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                            modifier = Modifier.heightIn(min = 36.dp),
                                        ) {
                                            Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("浏览器授权登录", style = MaterialTheme.typography.labelMedium)
                                        }
                                        FilledTonalButton(
                                            onClick = {
                                                scope.launch {
                                                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, authUrl)))
                                                    copiedAuthUrl = true
                                                }
                                            },
                                            shape = CircleShape,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                            modifier = Modifier.heightIn(min = 36.dp),
                                        ) {
                                            Icon(
                                                if (copiedAuthUrl) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                                contentDescription = null,
                                                modifier = Modifier.size(15.dp),
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text(if (copiedAuthUrl) "已复制" else "复制链接", style = MaterialTheme.typography.labelMedium)
                                        }
                                    } else {
                                        FilledTonalButton(
                                            onClick = onStartInteractiveLogin,
                                            shape = CircleShape,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                            modifier = Modifier.heightIn(min = 36.dp),
                                        ) {
                                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                                            Spacer(Modifier.width(5.dp))
                                            Text("获取登录链接", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Primary Controls Row
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        when (embeddedStatus.backendState) {
                            EmbeddedTailscaleBackendState.STOPPED,
                            EmbeddedTailscaleBackendState.ERROR -> {
                                FilledTonalButton(
                                    onClick = { onStartEmbedded(null) },
                                    enabled = embeddedStatus.available,
                                    shape = CircleShape,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.heightIn(min = 34.dp),
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("启动内嵌节点", style = MaterialTheme.typography.labelMedium)
                                }
                            }

                            EmbeddedTailscaleBackendState.STARTING -> {
                                FilledTonalButton(
                                    onClick = onStopEmbedded,
                                    shape = CircleShape,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.heightIn(min = 34.dp),
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(6.dp))
                                    Text("取消启动", style = MaterialTheme.typography.labelMedium)
                                }
                            }

                            EmbeddedTailscaleBackendState.NEEDS_LOGIN,
                            EmbeddedTailscaleBackendState.RUNNING -> {
                                FilledTonalButton(
                                    onClick = onStopEmbedded,
                                    shape = CircleShape,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.heightIn(min = 34.dp),
                                ) {
                                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("断开", style = MaterialTheme.typography.labelMedium)
                                }
                                if (embeddedStatus.isRunning) {
                                    FilledTonalButton(
                                        onClick = { showLogoutConfirm = true },
                                        shape = CircleShape,
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = AppSurfaces.pillContainer(),
                                            contentColor = MaterialTheme.colorScheme.onSurface,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        modifier = Modifier.heightIn(min = 34.dp),
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Rounded.Logout,
                                            contentDescription = null,
                                            modifier = Modifier.size(15.dp),
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text("退出账号", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }

                        FilledTonalButton(
                            onClick = { showConfigDialog = true },
                            shape = CircleShape,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = AppSurfaces.pillContainer(),
                                contentColor = MaterialTheme.colorScheme.onSurface,
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.heightIn(min = 34.dp),
                        ) {
                            Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("高级配置", style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    // Clickable discovered peer chips (especially handy on ConnectScreen!)
                    if (onSelectPeerIp != null && embeddedStatus.isRunning) {
                        val candidatePeers = remember(embeddedStatus.peers) {
                            embeddedStatus.peers
                                .filter { !it.isSelf && it.tailscaleIPs.isNotEmpty() }
                                .sortedByDescending { it.online }
                                .take(8)
                        }
                        if (candidatePeers.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "点击 Tailnet 节点快速填入 IP：",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    candidatePeers.forEach { peer ->
                                        val ip = peer.tailscaleIPs.first()
                                        PeerPickChip(
                                            peer = peer,
                                            ip = ip,
                                            onClick = { onSelectPeerIp(ip) },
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

    if (showConfigDialog) {
        EmbeddedTailscaleConfigDialog(
            initialControlUrl = controlUrl,
            initialHostname = hostname,
            onDismiss = { showConfigDialog = false },
            onSave = { nextControlUrl, nextHostname, authKey ->
                showConfigDialog = false
                onSaveEmbeddedConfig(nextControlUrl, nextHostname, authKey)
            },
        )
    }

    if (showLogoutConfirm) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirm = false },
            icon = { Icon(Icons.AutoMirrored.Rounded.Logout, contentDescription = null) },
            title = { Text("退出内嵌 Tailscale 账号？") },
            text = { Text("将清除当前设备在内嵌 Tailscale 中的登录态与节点密钥，下次使用需重新授权登录。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showLogoutConfirm = false
                        onLogoutEmbedded()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text("确认退出")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirm = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun PeerPickChip(
    peer: TailscalePeer,
    ip: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = if (peer.online) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.78f)
        } else {
            AppSurfaces.pillContainer()
        },
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(
                        if (peer.online) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.outlineVariant,
                    ),
            )
            Text(
                text = "${peer.hostName.ifBlank { "节点" }} · $ip",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (peer.online) FontWeight.SemiBold else FontWeight.Normal,
                color = if (peer.online) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun EmbeddedTailscaleConfigDialog(
    initialControlUrl: String,
    initialHostname: String,
    onDismiss: () -> Unit,
    onSave: (controlUrl: String, hostname: String, authKey: String) -> Unit,
) {
    var hostname by remember { mutableStateOf(initialHostname) }
    var controlUrl by remember { mutableStateOf(initialControlUrl) }
    var authKey by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Hub, contentDescription = null) },
        title = { Text("内嵌 Tailscale 高级配置") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "支持官方 Tailscale 与自建 Headscale。Auth Key 仅用于本次一次性自动登录，不会明文留存。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TonalTextField(
                    value = hostname,
                    onValueChange = { hostname = it },
                    label = { Text("设备节点名（可选）") },
                    placeholder = { Text("默认 antigravity-android") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TonalTextField(
                    value = controlUrl,
                    onValueChange = { controlUrl = it },
                    label = { Text("控制服务器 URL（可选）") },
                    placeholder = { Text("留空使用官方，或填写 Headscale 地址") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TonalTextField(
                    value = authKey,
                    onValueChange = { authKey = it },
                    label = { Text("Auth Key（可选，免浏览器授权）") },
                    placeholder = { Text("tskey-auth-...") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(controlUrl.trim(), hostname.trim(), authKey.trim()) }) {
                Text("保存并启动")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

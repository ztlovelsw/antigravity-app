package com.antigravity.remote.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.antigravity.remote.data.HostProfile
import com.antigravity.remote.data.TailscaleProviderMode
import com.antigravity.remote.data.TransportChannel
import com.antigravity.remote.data.normalizeTunnelBaseUrl
import com.antigravity.remote.data.parseEndpointInput
import com.antigravity.remote.ui.MainUiState
import com.antigravity.remote.ui.components.AntigravitySparkle
import com.antigravity.remote.ui.components.GoogleSectionCard
import com.antigravity.remote.ui.components.QrScannerDialog
import com.antigravity.remote.ui.components.SectionHeader
import com.antigravity.remote.ui.components.TailscaleProviderControlPanel
import com.antigravity.remote.ui.components.TonalSegmentedControl
import com.antigravity.remote.ui.components.TonalTextField
import com.antigravity.remote.ui.components.expressiveGroupShape
import com.antigravity.remote.ui.theme.AppSurfaces
import com.antigravity.remote.ui.theme.GeminiBlue
import com.antigravity.remote.ui.theme.GeminiIndigo
import com.antigravity.remote.ui.theme.GeminiTeal

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectScreen(
    state: MainUiState,
    onPairQr: (String) -> Unit,
    onPairCode: (String, String, String, Boolean) -> Unit,
    onPairToken: (String, String, String, String, Boolean) -> Unit,
    onConnectSaved: (HostProfile) -> Unit,
    onRemoveSaved: (String) -> Unit,
    onSelectTailscaleProviderMode: (TailscaleProviderMode) -> Unit,
    onStartEmbeddedTailscale: (String?) -> Unit,
    onStopEmbeddedTailscale: () -> Unit,
    onLogoutEmbeddedTailscale: () -> Unit,
    onStartEmbeddedTailscaleLogin: () -> Unit,
    onSaveEmbeddedTailscaleConfig: (String, String, String) -> Unit,
    onOpenExternalTailscaleApp: () -> Unit,
    onClose: (() -> Unit)?,
) {
    val active = state.prefs.activeHost
    val pageBg = AppSurfaces.pageBackground()
    var channelTab by remember {
        mutableIntStateOf(
            if (active?.preferredChannel == TransportChannel.CLOUDFLARED ||
                (active != null && !active.hasDirectChannel && active.hasTunnelChannel)
            ) 1 else 0
        )
    } // 0 = Tailscale / Direct, 1 = Cloudflared Tunnel
    var modeTab by remember { mutableIntStateOf(0) } // 0 = 6-digit code, 1 = Token
    var hostInput by remember { mutableStateOf(active?.host?.ifBlank { null } ?: "100.64.0.2") }
    var portInput by remember { mutableStateOf((active?.port ?: 18765).toString()) }
    var tunnelInput by remember { mutableStateOf(active?.normalizedTunnelUrl.orEmpty()) }
    var codeInput by remember { mutableStateOf("") }
    var tokenInput by remember { mutableStateOf("") }
    var showQrScanner by remember { mutableStateOf(false) }

    if (showQrScanner) {
        QrScannerDialog(
            onDismiss = { showQrScanner = false },
            onResult = { qr ->
                showQrScanner = false
                onPairQr(qr)
            },
        )
    }

    Scaffold(
        containerColor = pageBg,
        topBar = {
            if (onClose != null) {
                TopAppBar(
                    title = { Text("连接与主机管理", fontWeight = FontWeight.SemiBold) },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = pageBg,
                    ),
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (onClose == null) {
                Spacer(Modifier.height(20.dp))
            }

            // Hero Antigravity Badge (borderless aurora gradient)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(76.dp)
                    .clip(RoundedCornerShape(26.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(
                                GeminiBlue.copy(alpha = 0.16f),
                                GeminiIndigo.copy(alpha = 0.16f),
                                GeminiTeal.copy(alpha = 0.16f),
                            )
                        )
                    ),
            ) {
                AntigravitySparkle(size = 40.dp, animated = state.isConnecting)
            }

            Spacer(Modifier.height(16.dp))
            Text(
                text = "Antigravity Remote",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "通过 Tailscale 内网或 Cloudflared 隧道远程操控电脑端 Antigravity",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(22.dp))

            // Primary QR Scan CTA
            Button(
                onClick = { showQrScanner = true },
                enabled = !state.isConnecting,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 15.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("扫描电脑配对二维码", style = MaterialTheme.typography.labelLarge)
            }

            Spacer(Modifier.height(18.dp))

            // Error Banner
            AnimatedVisibility(visible = state.connectError != null) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 16.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = state.connectError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            // Tailscale Provider Mode Card (External App vs Embedded tsnet)
            GoogleSectionCard(title = "Tailscale 运行方式") {
                Box(modifier = Modifier.padding(16.dp)) {
                    TailscaleProviderControlPanel(
                        providerMode = state.prefs.tailscaleProviderMode,
                        embeddedStatus = state.embeddedTailscale,
                        externalAppInstalled = state.externalTailscaleAppInstalled,
                        controlUrl = state.prefs.embeddedTailscaleControlUrl,
                        hostname = state.prefs.embeddedTailscaleHostname,
                        onSelectProviderMode = onSelectTailscaleProviderMode,
                        onStartEmbedded = onStartEmbeddedTailscale,
                        onStopEmbedded = onStopEmbeddedTailscale,
                        onLogoutEmbedded = onLogoutEmbeddedTailscale,
                        onStartInteractiveLogin = onStartEmbeddedTailscaleLogin,
                        onSaveEmbeddedConfig = onSaveEmbeddedTailscaleConfig,
                        onOpenExternalTailscaleApp = onOpenExternalTailscaleApp,
                        onSelectPeerIp = { peerIp ->
                            channelTab = 0
                            hostInput = peerIp
                        },
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            // Manual / Pairing Code Card
            val matchedSavedHost = remember(channelTab, hostInput, portInput, tunnelInput, state.prefs.hosts) {
                val isTunnel = channelTab == 1
                val parsed = parseEndpointInput(if (isTunnel) tunnelInput else hostInput, portInput, forceTunnel = isTunnel)
                if (parsed == null) {
                    null
                } else {
                    val normalizedTargetTunnel = normalizeTunnelBaseUrl(parsed.tunnelUrl)
                    state.prefs.hosts.firstOrNull { saved ->
                        saved.token.isNotBlank() && (
                            (!parsed.isTunnel && saved.host.equals(parsed.host, ignoreCase = true) && saved.port == parsed.port) ||
                                (normalizedTargetTunnel != null && saved.normalizedTunnelUrl.equals(normalizedTargetTunnel, ignoreCase = true))
                            )
                    }
                }
            }

            GoogleSectionCard(title = "手动连接 / 配对") {
                Column(modifier = Modifier.padding(16.dp)) {
                    TonalSegmentedControl(
                        options = listOf("Tailscale / 直连", "Cloudflared 隧道"),
                        selectedIndex = channelTab,
                        onSelect = { channelTab = it },
                    )

                    Spacer(Modifier.height(10.dp))

                    TonalSegmentedControl(
                        options = listOf("免密重连 / 配对码", "Token 直连"),
                        selectedIndex = modeTab,
                        onSelect = { modeTab = it },
                    )

                    Spacer(Modifier.height(14.dp))

                    if (channelTab == 0) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            TonalTextField(
                                value = hostInput,
                                onValueChange = { hostInput = it },
                                label = { Text("Tailscale IP / 域名") },
                                placeholder = { Text("100.64.0.2") },
                                singleLine = true,
                                modifier = Modifier.weight(1.7f),
                            )
                            TonalTextField(
                                value = portInput,
                                onValueChange = { portInput = it.filter(Char::isDigit) },
                                label = { Text("端口") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(0.85f),
                            )
                        }
                    } else {
                        TonalTextField(
                            value = tunnelInput,
                            onValueChange = { tunnelInput = it },
                            label = { Text("Cloudflared 隧道地址") },
                            placeholder = { Text("https://xxxx.trycloudflare.com 或自定义域名") },
                            leadingIcon = { Icon(Icons.Rounded.CloudQueue, contentDescription = null) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (modeTab == 0 && matchedSavedHost != null) {
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.VerifiedUser,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = "已认证主机「${matchedSavedHost.name}」· 配对码可留空直接连接",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    if (modeTab == 0) {
                        TonalTextField(
                            value = codeInput,
                            onValueChange = { if (it.length <= 6) codeInput = it.filter(Char::isDigit) },
                            label = {
                                Text(
                                    if (matchedSavedHost != null) "6 位配对码（可留空）"
                                    else "6 位配对码（已认证机器可留空）"
                                )
                            },
                            placeholder = {
                                Text(
                                    if (matchedSavedHost != null) "留空直接免密连接，或输入新配对码"
                                    else "首次连接必填；已认证机器留空直接连接"
                                )
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            leadingIcon = { Icon(Icons.Rounded.Pin, contentDescription = null) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        TonalTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            label = { Text("Bridge Auth Token") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            leadingIcon = { Icon(Icons.Rounded.Key, contentDescription = null) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Spacer(Modifier.height(16.dp))

                    FilledTonalButton(
                        onClick = {
                            val isTunnel = channelTab == 1
                            val endpoint = if (isTunnel) tunnelInput else hostInput
                            if (modeTab == 0) onPairCode(endpoint, portInput, codeInput, isTunnel)
                            else onPairToken(endpoint, portInput, tokenInput, "", isTunnel)
                        },
                        enabled = !state.isConnecting,
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        if (state.isConnecting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("正在建立连接…")
                        } else {
                            val isPasswordlessReconnect = modeTab == 0 && codeInput.isBlank()
                            Icon(
                                if (isPasswordlessReconnect) Icons.Rounded.Link else Icons.Rounded.VpnKey,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                when {
                                    modeTab == 1 -> "使用 Token 连接"
                                    codeInput.isBlank() && matchedSavedHost != null -> "直接连接已认证主机"
                                    codeInput.isBlank() -> "免配对码直接连接"
                                    else -> "验证并连接"
                                }
                            )
                        }
                    }
                }
            }

            // Saved Hosts (Expressive grouped cards — zero dividers)
            if (state.prefs.hosts.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                Column(modifier = Modifier.fillMaxWidth()) {
                    SectionHeader(title = "已保存的电脑主机")
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        state.prefs.hosts.forEachIndexed { idx, host ->
                            Surface(
                                onClick = { onConnectSaved(host) },
                                shape = expressiveGroupShape(idx, state.prefs.hosts.size),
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
                                        shape = CircleShape,
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                        modifier = Modifier.size(40.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                Icons.Rounded.Computer,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.size(20.dp),
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(
                                                text = host.name,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            val channelChip = when {
                                                host.preferredChannel == TransportChannel.CLOUDFLARED -> "Cloudflared"
                                                host.preferredChannel == TransportChannel.TAILSCALE -> "Tailscale"
                                                host.hasMultipleChannels -> "双通道"
                                                host.hasTunnelChannel -> "Cloudflared"
                                                else -> "Tailscale"
                                            }
                                            Surface(
                                                shape = CircleShape,
                                                color = MaterialTheme.colorScheme.secondaryContainer,
                                            ) {
                                                Text(
                                                    text = channelChip,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                        Text(
                                            text = host.displayAddress,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(onClick = { onRemoveSaved(host.id) }) {
                                        Icon(
                                            Icons.Rounded.DeleteOutline,
                                            contentDescription = "删除主机",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(18.dp))

            // Quick setup guide pill card (borderless)
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = AppSurfaces.cardContainer(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "Tailscale + Cloudflared 双通道安全直连",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "首次配对通过扫码或 6 位配对码完成认证；已认证连接过的机器后续更换隧道地址、重装重连或切换通道时无需再次输入新的 6 位配对码（在电脑端 /pair 吊销凭据后需重新配对）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(Modifier.height(28.dp))
        }
    }
}

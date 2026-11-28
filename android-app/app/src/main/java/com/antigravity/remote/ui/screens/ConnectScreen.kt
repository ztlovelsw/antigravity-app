package com.antigravity.remote.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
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
import com.antigravity.remote.data.TransportChannel
import com.antigravity.remote.ui.MainUiState
import com.antigravity.remote.ui.components.AntigravitySparkle
import com.antigravity.remote.ui.components.GoogleSectionCard
import com.antigravity.remote.ui.components.QrScannerDialog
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
    onClose: (() -> Unit)?,
) {
    val active = state.prefs.activeHost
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
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            if (onClose != null) {
                TopAppBar(
                    title = { Text("连接与主机管理") },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(Icons.Rounded.ArrowBack, contentDescription = "返回")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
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

            // Hero Antigravity Badge
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(76.dp)
                    .clip(RoundedCornerShape(26.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(
                                GeminiBlue.copy(alpha = 0.14f),
                                GeminiIndigo.copy(alpha = 0.14f),
                                GeminiTeal.copy(alpha = 0.14f),
                            )
                        )
                    )
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                        shape = RoundedCornerShape(26.dp),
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

            // Manual / Pairing Code Card
            GoogleSectionCard(title = "手动配对") {
                Column(modifier = Modifier.padding(16.dp)) {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = channelTab == 0,
                            onClick = { channelTab = 0 },
                            shape = SegmentedButtonDefaults.itemShape(0, 2),
                            icon = {},
                        ) { Text("Tailscale / 直连") }
                        SegmentedButton(
                            selected = channelTab == 1,
                            onClick = { channelTab = 1 },
                            shape = SegmentedButtonDefaults.itemShape(1, 2),
                            icon = {},
                        ) { Text("Cloudflared 隧道") }
                    }

                    Spacer(Modifier.height(10.dp))

                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = modeTab == 0,
                            onClick = { modeTab = 0 },
                            shape = SegmentedButtonDefaults.itemShape(0, 2),
                            icon = {},
                        ) { Text("6 位配对码") }
                        SegmentedButton(
                            selected = modeTab == 1,
                            onClick = { modeTab = 1 },
                            shape = SegmentedButtonDefaults.itemShape(1, 2),
                            icon = {},
                        ) { Text("Token 直连") }
                    }

                    Spacer(Modifier.height(14.dp))

                    if (channelTab == 0) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = hostInput,
                                onValueChange = { hostInput = it },
                                label = { Text("Tailscale IP / 域名") },
                                placeholder = { Text("100.64.0.2") },
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1.7f),
                            )
                            OutlinedTextField(
                                value = portInput,
                                onValueChange = { portInput = it.filter(Char::isDigit) },
                                label = { Text("端口") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(0.85f),
                            )
                        }
                    } else {
                        OutlinedTextField(
                            value = tunnelInput,
                            onValueChange = { tunnelInput = it },
                            label = { Text("Cloudflared 隧道地址") },
                            placeholder = { Text("https://xxxx.trycloudflare.com 或自定义域名") },
                            leadingIcon = { Icon(Icons.Rounded.CloudQueue, contentDescription = null) },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    if (modeTab == 0) {
                        OutlinedTextField(
                            value = codeInput,
                            onValueChange = { if (it.length <= 6) codeInput = it.filter(Char::isDigit) },
                            label = { Text("6 位配对码") },
                            placeholder = { Text("查看电脑端 Bridge 终端或 /pair 页面") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            leadingIcon = { Icon(Icons.Rounded.Pin, contentDescription = null) },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        OutlinedTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            label = { Text("Bridge Auth Token") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            leadingIcon = { Icon(Icons.Rounded.Key, contentDescription = null) },
                            shape = RoundedCornerShape(16.dp),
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
                            Icon(Icons.Rounded.VpnKey, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (modeTab == 0) "验证并连接" else "使用 Token 连接")
                        }
                    }
                }
            }

            // Saved Hosts
            if (state.prefs.hosts.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                GoogleSectionCard(title = "已保存的电脑主机") {
                    state.prefs.hosts.forEachIndexed { idx, host ->
                        if (idx > 0) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onConnectSaved(host) }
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

            Spacer(Modifier.height(18.dp))

            // Quick setup guide pill card
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(20.dp)),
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
                            text = "在电脑运行 start-bridge.ps1（Tailscale）或 start-cloudflared.bat（Cloudflared 公网隧道），均启用 Bearer Token 鉴权。打开电脑浏览器访问 http://127.0.0.1:18765/pair 即可管理隧道并扫码。",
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

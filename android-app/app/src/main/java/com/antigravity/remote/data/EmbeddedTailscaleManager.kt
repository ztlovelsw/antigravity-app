package com.antigravity.remote.data

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.antigravity.remote.tsnet.tailscalecore.HostBridge
import com.antigravity.remote.tsnet.tailscalecore.Tailscalecore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

@Serializable
private data class AndroidInterfaceSnapshot(
    val name: String,
    val index: Int,
    val mtu: Int,
    val up: Boolean,
    val running: Boolean,
    val loopback: Boolean,
    val pointToPoint: Boolean,
    val multicast: Boolean,
    val addrs: List<String> = emptyList(),
)

@Serializable
private data class GoTailscaleStatusPayload(
    val backendState: String = "Stopped",
    val authUrl: String = "",
    val selfIp: String = "",
    val selfIps: List<String> = emptyList(),
    val selfHostName: String = "",
    val selfDnsName: String = "",
    val tailnetName: String = "",
    val loginName: String = "",
    val proxyPort: Int = 0,
    val running: Boolean = false,
    val peers: List<TailscalePeer> = emptyList(),
    val error: String = "",
)

/**
 * Manages the in-app userspace Tailscale (tsnet) engine lifecycle and Android network monitoring,
 * while also detecting / launching the standalone official Tailscale Android app.
 */
class EmbeddedTailscaleManager(
    context: Context,
) : EmbeddedTailscaleRouteProvider {

    companion object {
        const val EXTERNAL_TAILSCALE_PACKAGE = "com.tailscale.ipn"

        fun isExternalTailscaleAppInstalled(context: Context): Boolean {
            return runCatching {
                context.packageManager.getLaunchIntentForPackage(EXTERNAL_TAILSCALE_PACKAGE) != null
            }.getOrDefault(false)
        }

        fun openExternalTailscaleApp(context: Context): Boolean {
            val intent = runCatching {
                context.packageManager.getLaunchIntentForPackage(EXTERNAL_TAILSCALE_PACKAGE)
            }.getOrNull() ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }

        fun defaultHostname(): String {
            val raw = Build.MODEL.orEmpty().lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(18)
            return if (raw.isNotBlank()) "antigravity-$raw" else "antigravity-android"
        }
    }

    private val appContext = context.applicationContext
    private val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    private var _providerMode: TailscaleProviderMode = TailscaleProviderMode.EXTERNAL_APP

    override val providerMode: TailscaleProviderMode
        get() = _providerMode

    private val _status = MutableStateFlow(EmbeddedTailscaleStatus())
    val status: StateFlow<EmbeddedTailscaleStatus> = _status.asStateFlow()

    private val _externalAppInstalled = MutableStateFlow(isExternalTailscaleAppInstalled(appContext))
    val externalAppInstalled: StateFlow<Boolean> = _externalAppInstalled.asStateFlow()

    override val isReady: Boolean
        get() = _status.value.isRunning && proxyPort() > 0 && proxyToken().isNotBlank()

    override val statusSummary: String
        get() = _status.value.displayStateLabel

    private var networkCallbackRegistered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            notifyNetworkChanged()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            notifyNetworkChanged()
        }

        override fun onLost(network: Network) {
            notifyNetworkChanged()
        }
    }

    private val hostBridge = object : HostBridge {
        override fun getInterfacesJSON(): String = collectAndroidInterfacesJson()
        override fun getDNSServers(): String = collectAndroidDnsServers()
        override fun onStateChanged(statusJSON: String) {
            applyStatusJson(statusJSON)
        }
    }

    fun setProviderMode(mode: TailscaleProviderMode) {
        _providerMode = mode
    }

    fun refreshExternalAppInstalled() {
        _externalAppInstalled.value = isExternalTailscaleAppInstalled(appContext)
    }

    override fun proxyPort(): Int {
        return runCatching { Tailscalecore.getProxyPort().toInt() }
            .getOrDefault(_status.value.proxyPort)
    }

    override fun proxyToken(): String {
        return runCatching { Tailscalecore.getProxyToken().orEmpty() }.getOrDefault("")
    }

    override fun resolveHost(hostname: String): String? {
        val trimmed = hostname.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            Tailscalecore.resolveHost(trimmed)?.trim()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    suspend fun start(
        hostname: String = "",
        controlUrl: String = "",
        authKey: String = "",
    ): Result<Unit> = opMutex.withLock {
        withContext(Dispatchers.IO) {
            val stateDir = File(appContext.filesDir, "tsnet_state").apply { mkdirs() }
            val resolvedHostname = sanitizeHostname(hostname)
            _status.value = _status.value.copy(
                backendState = EmbeddedTailscaleBackendState.STARTING,
                rawBackendState = "Starting",
                lastError = null,
            )
            registerNetworkCallbackIfNeeded()
            runCatching {
                Tailscalecore.start(
                    stateDir.absolutePath,
                    resolvedHostname,
                    controlUrl.trim(),
                    authKey.trim(),
                    hostBridge,
                )
                refreshStatusFromEngine()
            }.onFailure { err ->
                _status.value = _status.value.copy(
                    backendState = EmbeddedTailscaleBackendState.ERROR,
                    rawBackendState = "Error",
                    lastError = err.message ?: "内嵌 Tailscale 启动失败",
                )
            }
        }
    }

    suspend fun stop(): Result<Unit> = opMutex.withLock {
        withContext(Dispatchers.IO) {
            unregisterNetworkCallbackIfNeeded()
            runCatching {
                Tailscalecore.stop()
            }.also {
                _status.value = EmbeddedTailscaleStatus(
                    backendState = EmbeddedTailscaleBackendState.STOPPED,
                    rawBackendState = "Stopped",
                )
            }
        }
    }

    suspend fun logout(): Result<Unit> = opMutex.withLock {
        withContext(Dispatchers.IO) {
            unregisterNetworkCallbackIfNeeded()
            runCatching {
                Tailscalecore.logout()
                val stateDir = File(appContext.filesDir, "tsnet_state")
                if (stateDir.exists()) {
                    stateDir.deleteRecursively()
                }
            }.onSuccess {
                _status.value = EmbeddedTailscaleStatus(
                    backendState = EmbeddedTailscaleBackendState.STOPPED,
                    rawBackendState = "Stopped",
                )
            }.onFailure { err ->
                _status.value = _status.value.copy(
                    lastError = err.message ?: "退出内嵌 Tailscale 账号失败",
                )
            }
        }
    }

    suspend fun startLoginInteractive(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            Tailscalecore.startLoginInteractive()
            refreshStatusFromEngine()
        }
    }

    fun notifyNetworkChanged() {
        scope.launch {
            runCatching {
                Tailscalecore.notifyNetworkChanged()
            }
        }
    }

    fun refreshStatusFromEngine() {
        runCatching {
            val raw = Tailscalecore.getStatusJSON()
            if (!raw.isNullOrBlank()) {
                applyStatusJson(raw)
            }
        }
    }

    private fun applyStatusJson(rawJson: String) {
        val parsed = runCatching { json.decodeFromString<GoTailscaleStatusPayload>(rawJson) }.getOrNull() ?: return
        val mappedState = when {
            parsed.running && parsed.proxyPort > 0 && parsed.backendState.equals("Running", ignoreCase = true) ->
                EmbeddedTailscaleBackendState.RUNNING
            parsed.backendState.equals("NeedsLogin", ignoreCase = true) ||
                parsed.backendState.equals("NeedsMachineAuth", ignoreCase = true) ->
                EmbeddedTailscaleBackendState.NEEDS_LOGIN
            parsed.backendState.equals("Starting", ignoreCase = true) ->
                EmbeddedTailscaleBackendState.STARTING
            parsed.backendState.equals("Stopped", ignoreCase = true) ||
                parsed.backendState.equals("NoState", ignoreCase = true) ->
                if (parsed.error.isNotBlank()) EmbeddedTailscaleBackendState.ERROR else EmbeddedTailscaleBackendState.STOPPED
            parsed.error.isNotBlank() -> EmbeddedTailscaleBackendState.ERROR
            else -> EmbeddedTailscaleBackendState.STARTING
        }
        _status.value = EmbeddedTailscaleStatus(
            available = true,
            backendState = mappedState,
            rawBackendState = parsed.backendState,
            authUrl = parsed.authUrl.takeIf { it.isNotBlank() },
            selfIp = parsed.selfIp.takeIf { it.isNotBlank() } ?: parsed.selfIps.firstOrNull(),
            selfIps = parsed.selfIps,
            selfHostName = parsed.selfHostName,
            selfDnsName = parsed.selfDnsName,
            tailnetName = parsed.tailnetName,
            loginName = parsed.loginName,
            proxyPort = parsed.proxyPort,
            peers = parsed.peers,
            lastError = parsed.error.takeIf { it.isNotBlank() },
        )
    }

    private fun registerNetworkCallbackIfNeeded() {
        if (networkCallbackRegistered) return
        val cm = connectivityManager ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkCallbackIfNeeded() {
        if (!networkCallbackRegistered) return
        val cm = connectivityManager ?: return
        runCatching {
            cm.unregisterNetworkCallback(networkCallback)
        }
        networkCallbackRegistered = false
    }

    private fun sanitizeHostname(raw: String): String {
        val cleaned = raw.trim().lowercase()
            .replace(Regex("[^a-z0-9-]+"), "-")
            .trim('-')
            .take(32)
        return cleaned.ifBlank { defaultHostname() }
    }

    private fun collectAndroidInterfacesJson(): String {
        val result = linkedMapOf<String, AndroidInterfaceSnapshot>()
        var syntheticIndex = 1

        // 1. Primary source: ConnectivityManager (works reliably on Android 11–16 without netlink access)
        val cm = connectivityManager
        if (cm != null) {
            runCatching {
                @Suppress("DEPRECATION")
                val networks = cm.allNetworks.toList().ifEmpty {
                    listOfNotNull(cm.activeNetwork)
                }
                for (network in networks) {
                    val lp = cm.getLinkProperties(network) ?: continue
                    val caps = cm.getNetworkCapabilities(network)
                    val ifName = lp.interfaceName?.takeIf { it.isNotBlank() } ?: continue
                    val addrs = lp.linkAddresses.mapNotNull { la ->
                        val hostAddr = la.address?.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                        "$hostAddr/${la.prefixLength}"
                    }
                    val mtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && lp.mtu > 0) lp.mtu else 1500
                    val isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                    val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
                    result[ifName] = AndroidInterfaceSnapshot(
                        name = ifName,
                        index = syntheticIndex++,
                        mtu = mtu,
                        up = true,
                        running = true,
                        loopback = ifName == "lo",
                        pointToPoint = isVpn || isCellular,
                        multicast = !isVpn,
                        addrs = addrs,
                    )
                }
            }
        }

        // 2. Fallback / supplement: Java NetworkInterface API
        runCatching {
            val nis = NetworkInterface.getNetworkInterfaces()
            while (nis != null && nis.hasMoreElements()) {
                val ni = nis.nextElement() ?: continue
                val name = ni.name?.takeIf { it.isNotBlank() } ?: continue
                if (result.containsKey(name)) continue
                val addrs = ni.interfaceAddresses.mapNotNull { ia ->
                    val addr = ia.address ?: return@mapNotNull null
                    val hostAddr = addr.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                    val prefix = ia.networkPrefixLength.toInt().let { p ->
                        if (p > 0) p else if (addr is Inet6Address) 128 else 32
                    }
                    "$hostAddr/$prefix"
                }
                result[name] = AndroidInterfaceSnapshot(
                    name = name,
                    index = if (ni.index > 0) ni.index else syntheticIndex++,
                    mtu = if (ni.mtu > 0) ni.mtu else 1500,
                    up = runCatching { ni.isUp }.getOrDefault(true),
                    running = runCatching { ni.isUp }.getOrDefault(true),
                    loopback = runCatching { ni.isLoopback }.getOrDefault(name == "lo"),
                    pointToPoint = runCatching { ni.isPointToPoint }.getOrDefault(false),
                    multicast = runCatching { ni.supportsMulticast() }.getOrDefault(true),
                    addrs = addrs,
                )
            }
        }

        // Ensure loopback exists so tsnet/netmon always sees a valid interface table
        if (!result.containsKey("lo")) {
            result["lo"] = AndroidInterfaceSnapshot(
                name = "lo",
                index = syntheticIndex++,
                mtu = 65536,
                up = true,
                running = true,
                loopback = true,
                pointToPoint = false,
                multicast = false,
                addrs = listOf("127.0.0.1/8", "::1/128"),
            )
        }

        return runCatching { json.encodeToString(result.values.toList()) }.getOrDefault("[]")
    }

    private fun collectAndroidDnsServers(): String {
        val servers = linkedSetOf<String>()
        val cm = connectivityManager
        if (cm != null) {
            runCatching {
                val active = cm.activeNetwork
                val lp = active?.let { cm.getLinkProperties(it) }
                lp?.dnsServers?.forEach { addr ->
                    val ip = addr.hostAddress?.substringBefore('%')?.trim().orEmpty()
                    if (ip.isNotBlank() && (addr is Inet4Address || addr is Inet6Address)) {
                        servers.add(ip)
                    }
                }
            }
        }
        // Safe public fallbacks in case ConnectivityManager returns no DNS servers
        if (servers.isEmpty()) {
            servers.addAll(listOf("223.5.5.5", "1.1.1.1", "8.8.8.8"))
        }
        return servers.joinToString(",")
    }
}

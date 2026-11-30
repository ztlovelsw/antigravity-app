package com.antigravity.remote.data

import okhttp3.Dns
import okhttp3.HttpUrl
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import javax.net.SocketFactory

/**
 * Abstraction for the embedded Tailscale (tsnet) local authenticated HTTP-CONNECT bridge.
 * Keeps BridgeClient decoupled from Android Context / gomobile JNI for crisp unit testing.
 */
interface EmbeddedTailscaleRouteProvider {
    val providerMode: TailscaleProviderMode
    val isReady: Boolean
    val statusSummary: String
    fun proxyPort(): Int
    fun proxyToken(): String
    fun resolveHost(hostname: String): String?
}

internal fun isIpAddressLiteral(host: String): Boolean {
    val clean = host.trim().removeSurrounding("[", "]")
    if (clean.isEmpty()) return false
    if (clean.contains(':')) {
        // Basic IPv6 literal check (hex digits, colons, optional embedded IPv4 dots)
        return clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    }
    val parts = clean.split('.')
    if (parts.size != 4) return false
    return parts.all { p ->
        val n = p.toIntOrNull()
        n != null && n in 0..255 && p == n.toString()
    }
}

internal class EmbeddedTailscaleDns(
    private val routeProvider: EmbeddedTailscaleRouteProvider,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val clean = hostname.trim().removeSurrounding("[", "]")
        if (isIpAddressLiteral(clean)) {
            return listOf(InetAddress.getByName(clean))
        }
        if (!routeProvider.isReady) {
            throw UnknownHostException("内嵌 Tailscale 尚未就绪（${routeProvider.statusSummary}），无法解析 $hostname")
        }
        val resolved = routeProvider.resolveHost(clean)
        if (!resolved.isNullOrBlank()) {
            return listOf(InetAddress.getByName(resolved))
        }
        throw UnknownHostException("内嵌 Tailscale 无法解析主机名: $hostname")
    }
}

internal class EmbeddedTailscaleSocketFactory(
    private val routeProvider: EmbeddedTailscaleRouteProvider,
) : SocketFactory() {

    override fun createSocket(): Socket = TunnelSocket(routeProvider)

    override fun createSocket(host: String, port: Int): Socket =
        TunnelSocket(routeProvider).apply {
            connect(InetSocketAddress.createUnresolved(host, port))
        }

    override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        createSocket(host, port)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        TunnelSocket(routeProvider).apply {
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = createSocket(address, port)
}

private class TunnelSocket(
    private val routeProvider: EmbeddedTailscaleRouteProvider,
) : Socket() {

    companion object {
        private const val MAX_HEADER_BYTES = 4096
        private const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 10_000
    }

    override fun connect(endpoint: SocketAddress) {
        connect(endpoint, 0)
    }

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val target = endpoint as? InetSocketAddress
            ?: throw IOException("不支持的目标地址: $endpoint")

        if (!routeProvider.isReady) {
            throw IOException(
                "内嵌 Tailscale 尚未就绪（${routeProvider.statusSummary}），请先登录并启动内嵌 Tailscale，或切换至独立 Tailscale App",
            )
        }
        val port = routeProvider.proxyPort()
        val token = routeProvider.proxyToken()
        if (port <= 0 || token.isBlank()) {
            throw IOException("内嵌 Tailscale 本地隧道端口未就绪，请重试")
        }

        val effectiveTimeout = if (timeout > 0) timeout else DEFAULT_HANDSHAKE_TIMEOUT_MS
        super.connect(InetSocketAddress("127.0.0.1", port), effectiveTimeout)

        val previousSoTimeout = runCatching { soTimeout }.getOrDefault(0)
        try {
            soTimeout = effectiveTimeout
            val hostStr = target.address?.hostAddress ?: target.hostString
            val authority = if (hostStr.contains(':') && !hostStr.startsWith('[')) {
                "[$hostStr]:${target.port}"
            } else {
                "$hostStr:${target.port}"
            }
            val requestBytes = buildString {
                append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
                append("Host: ").append(authority).append("\r\n")
                append("Proxy-Authorization: Bearer ").append(token).append("\r\n")
                append("\r\n")
            }.toByteArray(Charsets.US_ASCII)

            val out = getOutputStream()
            out.write(requestBytes)
            out.flush()

            val header = readHttpResponseHeader(getInputStream())
            val statusLine = header.lineSequence().firstOrNull().orEmpty()
            if (!statusLine.startsWith("HTTP/1.1 200") && !statusLine.startsWith("HTTP/1.0 200")) {
                val errDetail = header.lineSequence()
                    .firstOrNull { it.startsWith("X-Tsnet-Error:", ignoreCase = true) }
                    ?.substringAfter(':')
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: statusLine.ifBlank { "CONNECT 握手失败" }
                throw IOException("内嵌 Tailscale 连接 $authority 失败: $errDetail")
            }
        } catch (t: Throwable) {
            runCatching { close() }
            if (t is IOException) throw t
            throw IOException("内嵌 Tailscale 隧道握手失败: ${t.message}", t)
        } finally {
            runCatching { soTimeout = previousSoTimeout }
        }
    }

    private fun readHttpResponseHeader(input: InputStream): String {
        val buf = ByteArrayOutputStream(256)
        var state = 0 // tracks \r\n\r\n
        while (buf.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) break
            buf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return buf.toString(Charsets.US_ASCII.name())
                b == '\r'.code -> 1
                else -> 0
            }
        }
        val partial = buf.toString(Charsets.US_ASCII.name())
        if (buf.size() >= MAX_HEADER_BYTES) {
            throw IOException("内嵌 Tailscale 隧道响应头过大")
        }
        if (partial.isBlank()) {
            throw IOException("内嵌 Tailscale 隧道意外断开")
        }
        return partial
    }
}

internal fun shouldRouteViaEmbeddedTailscale(
    url: HttpUrl,
    routeProvider: EmbeddedTailscaleRouteProvider?,
    tunnelUrl: String? = null,
): Boolean {
    if (routeProvider == null || routeProvider.providerMode != TailscaleProviderMode.EMBEDDED) {
        return false
    }
    val host = url.host.trim().lowercase().removeSurrounding("[", "]")
    if (host.isEmpty() || isLoopbackHost(host)) return false
    if (host.endsWith(".trycloudflare.com")) return false

    val tunnelHost = normalizeTunnelBaseUrl(tunnelUrl)
        ?.substringAfter("://")
        ?.substringBefore("/")
        ?.substringBefore(":")
        ?.lowercase()
    if (tunnelHost != null && host == tunnelHost) return false

    if (isTailscaleIp(host) || isTailscaleMagicDnsHost(host)) return true

    // Support short Tailscale MagicDNS hostnames (no dot) when embedded node can resolve them
    if (!host.contains('.') && routeProvider.isReady && !routeProvider.resolveHost(host).isNullOrBlank()) {
        return true
    }
    return false
}

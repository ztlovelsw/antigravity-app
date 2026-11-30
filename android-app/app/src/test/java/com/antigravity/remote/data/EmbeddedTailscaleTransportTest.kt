package com.antigravity.remote.data

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class EmbeddedTailscaleTransportTest {

    private class FakeRouteProvider(
        @Volatile override var providerMode: TailscaleProviderMode = TailscaleProviderMode.EMBEDDED,
        @Volatile override var isReady: Boolean = true,
        @Volatile override var statusSummary: String = "已连接 · 100.64.0.9",
        private val port: Int = 0,
        private val token: String = "secret-proxy-token",
        private val dnsMap: Map<String, String> = mapOf(
            "desktop-pc.tail1234.ts.net" to "100.64.0.2",
            "desktop-pc" to "100.64.0.2",
        ),
    ) : EmbeddedTailscaleRouteProvider {
        override fun proxyPort(): Int = port
        override fun proxyToken(): String = token
        override fun resolveHost(hostname: String): String? = dnsMap[hostname.lowercase().trimEnd('.')]
    }

    @Test
    fun `routing policy separates embedded Tailscale from external app, loopback, and Cloudflared`() {
        val externalProvider = FakeRouteProvider(providerMode = TailscaleProviderMode.EXTERNAL_APP)
        assertFalse(shouldRouteViaEmbeddedTailscale("http://100.64.0.2:18765/api/status".toHttpUrl(), externalProvider))
        assertFalse(shouldRouteViaEmbeddedTailscale("http://desktop-pc.tail1234.ts.net:18765/api/status".toHttpUrl(), externalProvider))

        val embeddedProvider = FakeRouteProvider(providerMode = TailscaleProviderMode.EMBEDDED)
        assertTrue(shouldRouteViaEmbeddedTailscale("http://100.64.0.2:18765/api/status".toHttpUrl(), embeddedProvider))
        assertTrue(shouldRouteViaEmbeddedTailscale("http://[fd7a:115c:a1e0::1]:18765/api/status".toHttpUrl(), embeddedProvider))
        assertTrue(shouldRouteViaEmbeddedTailscale("http://desktop-pc.tail1234.ts.net:18765/api/status".toHttpUrl(), embeddedProvider))
        assertTrue(shouldRouteViaEmbeddedTailscale("http://desktop-pc:18765/api/status".toHttpUrl(), embeddedProvider))

        // Loopback and Cloudflared must stay direct even in EMBEDDED mode
        assertFalse(shouldRouteViaEmbeddedTailscale("http://127.0.0.1:18765/api/status".toHttpUrl(), embeddedProvider))
        assertFalse(shouldRouteViaEmbeddedTailscale("http://localhost:18765/api/status".toHttpUrl(), embeddedProvider))
        assertFalse(shouldRouteViaEmbeddedTailscale("https://demo.trycloudflare.com/api/status".toHttpUrl(), embeddedProvider))
        assertFalse(
            shouldRouteViaEmbeddedTailscale(
                "https://agy.example.com/api/status".toHttpUrl(),
                embeddedProvider,
                tunnelUrl = "https://agy.example.com",
            ),
        )
    }

    @Test
    fun `BridgeClient routes Tailscale IP and MagicDNS through authenticated HTTP CONNECT tunnel`() = runBlocking {
        val observedConnectTargets = CopyOnWriteArrayList<String>()
        val observedAuthHeaders = CopyOnWriteArrayList<String>()
        val expectedToken = "unit-test-tsnet-token-123"

        val proxyServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            while (!proxyServer.isClosed) {
                val sock = try {
                    proxyServer.accept()
                } catch (_: Throwable) {
                    break
                }
                thread(isDaemon = true) {
                    sock.use { conn ->
                        val reader = BufferedReader(InputStreamReader(conn.getInputStream(), Charsets.US_ASCII))
                        val connectLine = reader.readLine() ?: return@use
                        val target = connectLine.split(' ').getOrNull(1).orEmpty()
                        observedConnectTargets.add(target)

                        var authHeader = ""
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Proxy-Authorization:", ignoreCase = true)) {
                                authHeader = line.substringAfter(':').trim()
                            }
                        }
                        observedAuthHeaders.add(authHeader)

                        val out = conn.getOutputStream()
                        if (authHeader != "Bearer $expectedToken") {
                            out.write("HTTP/1.1 403 Forbidden\r\nX-Tsnet-Error: invalid token\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return@use
                        }
                        out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        out.flush()

                        // Now act as the tunneled PC Bridge HTTP server!
                        val httpReqLine = reader.readLine() ?: return@use
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                        }
                        val jsonBody = if (httpReqLine.contains("/api/status")) {
                            """{"hostName":"My-Windows-PC","agyVersion":"1.2.3","platform":"win32"}"""
                        } else {
                            """{"ok":true}"""
                        }
                        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
                        val resp = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: application/json\r\n")
                            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(resp.toByteArray(Charsets.US_ASCII))
                        out.write(bodyBytes)
                        out.flush()
                    }
                }
            }
        }

        try {
            val provider = FakeRouteProvider(
                providerMode = TailscaleProviderMode.EMBEDDED,
                isReady = true,
                port = proxyServer.localPort,
                token = expectedToken,
            )
            val client = BridgeClient(provider)

            // 1. Direct Tailscale IP
            val ipProfile = HostProfile(
                id = "ts-ip",
                name = "PC",
                host = "100.64.0.2",
                port = 18765,
                token = "bridge-tok",
                preferredChannel = TransportChannel.TAILSCALE,
            )
            val ipRes = client.fetchStatus(ipProfile)
            assertTrue("Expected success via embedded Tailscale IP, got: ${ipRes.exceptionOrNull()}", ipRes.isSuccess)
            assertEquals("My-Windows-PC", ipRes.getOrNull()?.hostName)

            // 2. Tailscale MagicDNS hostname (resolved by EmbeddedTailscaleDns -> 100.64.0.2)
            val dnsProfile = HostProfile(
                id = "ts-dns",
                name = "PC-DNS",
                host = "desktop-pc.tail1234.ts.net",
                port = 18765,
                token = "bridge-tok",
                preferredChannel = TransportChannel.TAILSCALE,
            )
            val dnsRes = client.fetchStatus(dnsProfile)
            assertTrue("Expected success via embedded MagicDNS, got: ${dnsRes.exceptionOrNull()}", dnsRes.isSuccess)
            assertEquals("My-Windows-PC", dnsRes.getOrNull()?.hostName)

            assertEquals(listOf("100.64.0.2:18765", "100.64.0.2:18765"), observedConnectTargets.toList())
            assertTrue(observedAuthHeaders.all { it == "Bearer $expectedToken" })

            // 3. When embedded Tailscale is NOT ready, fail fast with actionable Chinese guidance
            provider.isReady = false
            provider.statusSummary = "待授权登录"
            client.evictIdleConnections()
            val notReadyRes = client.fetchStatus(ipProfile)
            assertTrue(notReadyRes.isFailure)
            val msg = notReadyRes.exceptionOrNull()?.message.orEmpty()
            assertTrue("Expected actionable message, got: $msg", msg.contains("内嵌 Tailscale 尚未就绪"))
        } finally {
            proxyServer.close()
            serverThread.join(1000)
        }
    }
}

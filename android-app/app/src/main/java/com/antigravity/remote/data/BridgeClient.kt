package com.antigravity.remote.data

import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import java.io.IOException
import java.net.Proxy
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class WsConnectionState { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

class BridgeHttpException(
    val statusCode: Int,
    message: String,
    val requiresPairingCode: Boolean = false,
) : IOException(message)

data class ResolvedConnection(
    val status: BridgeStatusResponse,
    val activeBaseUrl: String,
    val activeChannel: TransportChannel,
)

class BridgeClient(
    private val embeddedTailscaleProvider: EmbeddedTailscaleRouteProvider? = null,
) {
    private enum class ClientKind { DEFAULT, PROBE, UPLOAD, DOWNLOAD }

    companion object {
        private const val MAX_UPLOAD_BYTES = 20L * 1024L * 1024L
        private const val PONG_DEADLINE_MS = 10_000L
        private const val CONNECT_HANDSHAKE_TIMEOUT_MS = 12_000L
        private val CRITICAL_EVENT_TYPES = setOf("run_ack", "abort_ack", "result", "error", "aborted", "connected")
    }

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val transportSecurityInterceptor = Interceptor { chain ->
        val url = chain.request().url
        if (!url.isHttps && !isTailscaleOrLoopbackHost(url.host) && !shouldUseEmbedded(url)) {
            throw IOException("仅允许 HTTPS/WSS 或 Tailscale(100.64.0.0/10)/本机直连，已阻止明文连接: ${url.host}")
        }
        chain.proceed(chain.request())
    }

    private val httpClient = OkHttpClient.Builder()
        .addInterceptor(transportSecurityInterceptor)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val probeHttpClient = httpClient.newBuilder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(3500, TimeUnit.MILLISECONDS)
        .callTimeout(4500, TimeUnit.MILLISECONDS)
        .build()

    private val uploadHttpClient = httpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    private val downloadHttpClient = httpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    private val embeddedHttpClient: OkHttpClient by lazy {
        val provider = embeddedTailscaleProvider ?: return@lazy httpClient
        OkHttpClient.Builder()
            .addInterceptor(transportSecurityInterceptor)
            .proxy(Proxy.NO_PROXY)
            .socketFactory(EmbeddedTailscaleSocketFactory(provider))
            .dns(EmbeddedTailscaleDns(provider))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private val embeddedProbeHttpClient: OkHttpClient by lazy {
        embeddedHttpClient.newBuilder()
            .connectTimeout(3500, TimeUnit.MILLISECONDS)
            .readTimeout(4500, TimeUnit.MILLISECONDS)
            .callTimeout(5500, TimeUnit.MILLISECONDS)
            .build()
    }

    private val embeddedUploadHttpClient: OkHttpClient by lazy {
        embeddedHttpClient.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    private val embeddedDownloadHttpClient: OkHttpClient by lazy {
        embeddedHttpClient.newBuilder()
            .connectTimeout(14, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    private fun shouldUseEmbedded(url: HttpUrl, profileOverride: HostProfile? = null): Boolean {
        val tunnelUrl = (profileOverride ?: currentProfile)?.normalizedTunnelUrl
        return shouldRouteViaEmbeddedTailscale(url, embeddedTailscaleProvider, tunnelUrl)
    }

    private fun clientFor(
        url: HttpUrl,
        kind: ClientKind = ClientKind.DEFAULT,
        profileOverride: HostProfile? = null,
    ): OkHttpClient {
        val useEmbedded = shouldUseEmbedded(url, profileOverride)
        return when (kind) {
            ClientKind.DEFAULT -> if (useEmbedded) embeddedHttpClient else httpClient
            ClientKind.PROBE -> if (useEmbedded) embeddedProbeHttpClient else probeHttpClient
            ClientKind.UPLOAD -> if (useEmbedded) embeddedUploadHttpClient else uploadHttpClient
            ClientKind.DOWNLOAD -> if (useEmbedded) embeddedDownloadHttpClient else downloadHttpClient
        }
    }

    fun evictIdleConnections() {
        runCatching { httpClient.connectionPool.evictAll() }
        if (embeddedTailscaleProvider != null) {
            runCatching { embeddedHttpClient.connectionPool.evictAll() }
        }
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var currentProfile: HostProfile? = null
    @Volatile
    private var resolvedBaseUrl: String? = null

    private val _activeChannel = MutableStateFlow<TransportChannel?>(null)
    val activeChannel: StateFlow<TransportChannel?> = _activeChannel.asStateFlow()

    private val _latencyMs = MutableStateFlow<Long?>(null)
    val latencyMs: StateFlow<Long?> = _latencyMs.asStateFlow()

    private val _events = MutableSharedFlow<WsEventEnvelope>(extraBufferCapacity = 512)
    val events: SharedFlow<WsEventEnvelope> = _events.asSharedFlow()

    private val wsMachine = WsConnectionStateMachine(
        scope = eventScope,
        json = json,
        handshakeTimeoutMs = CONNECT_HANDSHAKE_TIMEOUT_MS,
        pongDeadlineMs = PONG_DEADLINE_MS,
        onEvent = ::emitEventReliably,
        onLatency = { _latencyMs.value = it },
        connector = { url, token, callbacks ->
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .build()
            val routingUrl = url
                .replaceFirst("wss://", "https://", ignoreCase = true)
                .replaceFirst("ws://", "http://", ignoreCase = true)
                .toHttpUrlOrNull()
            val wsClient = if (routingUrl != null) clientFor(routingUrl, ClientKind.DEFAULT) else httpClient
            val socket = wsClient.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    callbacks.onOpen()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    callbacks.onMessage(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    callbacks.onClosing(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    callbacks.onClosed(code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    callbacks.onFailure(t)
                }
            })
            object : WebSocketHandle {
                override fun send(text: String): Boolean = socket.send(text)
                override fun close(code: Int, reason: String?): Boolean = socket.close(code, reason)
                override fun cancel() = socket.cancel()
            }
        },
    )

    val wsState: StateFlow<WsConnectionState> = wsMachine.wsState

    fun currentGeneration(): Long = wsMachine.currentGeneration()

    fun isCurrentConnectionGeneration(generation: Long): Boolean =
        wsMachine.isCurrentGeneration(generation)

    fun setProfile(profile: HostProfile?) {
        currentProfile = profile
        if (profile == null) {
            resolvedBaseUrl = null
            _activeChannel.value = null
            disconnectWebSocket()
        } else {
            val preferredUrl = profile.baseUrl
            resolvedBaseUrl = preferredUrl.takeIf { it.isNotBlank() }
            _activeChannel.value = inferChannelForUrl(profile, preferredUrl)
        }
    }

    private fun inferChannelForUrl(profile: HostProfile, baseUrl: String): TransportChannel {
        val tunnel = profile.normalizedTunnelUrl
        return if (tunnel != null && baseUrl.equals(tunnel, ignoreCase = true)) {
            TransportChannel.CLOUDFLARED
        } else {
            TransportChannel.TAILSCALE
        }
    }

    private fun effectiveBaseUrl(profileOverride: HostProfile? = null): String {
        if (profileOverride != null) {
            if (profileOverride.id == currentProfile?.id && !resolvedBaseUrl.isNullOrBlank() &&
                profileOverride.preferredChannel == TransportChannel.AUTO
            ) {
                return resolvedBaseUrl!!
            }
            return profileOverride.baseUrl
        }
        return resolvedBaseUrl?.takeIf { it.isNotBlank() }
            ?: currentProfile?.baseUrl
            ?: throw IOException("Not connected to any PC host")
    }

    private fun validateTransportUrl(baseUrl: String) {
        val httpUrl = baseUrl.toHttpUrlOrNull() ?: throw IOException("无效地址: $baseUrl")
        if (!httpUrl.isHttps && !isTailscaleOrLoopbackHost(httpUrl.host) && !shouldUseEmbedded(httpUrl)) {
            throw IOException("仅允许 HTTPS/WSS 或 Tailscale/本机直连，已阻止明文连接: ${httpUrl.host}")
        }
    }

    /**
     * Checks both stale traffic timeout and explicit application-level pong deadline.
     */
    fun isSocketHealthy(maxStaleMs: Long = 35_000L): Boolean =
        wsMachine.isSocketHealthy(maxStaleMs)

    fun isHandshakeTimedOut(timeoutMs: Long = CONNECT_HANDSHAKE_TIMEOUT_MS): Boolean =
        wsMachine.isHandshakeTimedOut(timeoutMs)

    fun failStuckHandshake(): Boolean =
        wsMachine.failStuckHandshake()

    private fun emitEventReliably(envelope: WsEventEnvelope) {
        if (!wsMachine.isCurrentGeneration(envelope.generation)) return
        if (_events.tryEmit(envelope)) return
        if (envelope.event.type in CRITICAL_EVENT_TYPES) {
            eventScope.launch {
                if (wsMachine.isCurrentGeneration(envelope.generation)) {
                    _events.emit(envelope)
                }
            }
        }
    }

    fun connectWebSocket(profile: HostProfile, force: Boolean = true, baseUrlOverride: String? = null) {
        val targetBaseUrl = baseUrlOverride?.takeIf { it.isNotBlank() }
            ?: if (currentProfile?.id == profile.id && !resolvedBaseUrl.isNullOrBlank() &&
                profile.preferredChannel == TransportChannel.AUTO
            ) {
                resolvedBaseUrl!!
            } else {
                profile.baseUrl
            }
        val targetWsUrl = toWsUrl(targetBaseUrl)
        if (targetWsUrl.isBlank()) {
            wsMachine.markError()
            return
        }
        if (runCatching { validateTransportUrl(targetBaseUrl) }.isFailure) {
            wsMachine.markError()
            return
        }

        if (!force && currentProfile?.id == profile.id && resolvedBaseUrl == targetBaseUrl &&
            (wsState.value == WsConnectionState.CONNECTED || wsState.value == WsConnectionState.CONNECTING)
        ) {
            return
        }
        currentProfile = profile
        resolvedBaseUrl = targetBaseUrl
        _activeChannel.value = inferChannelForUrl(profile, targetBaseUrl)
        wsMachine.connect(targetWsUrl, profile.token)
    }

    fun disconnectWebSocket() {
        wsMachine.disconnect()
    }

    fun sendPing(): Boolean = wsMachine.sendPing()

    fun sendPromptWs(
        runId: String,
        prompt: String,
        conversationId: String?,
        workspace: String?,
        model: String?,
        mode: String?,
        effort: String?,
        sandbox: Boolean,
        attachments: List<UploadedAttachment> = emptyList(),
    ): Boolean {
        val payload = buildJsonObject {
            put("type", "send_prompt")
            put("runId", runId)
            put("prompt", prompt)
            if (!conversationId.isNullOrBlank()) put("conversationId", conversationId)
            if (!workspace.isNullOrBlank()) put("workspace", workspace)
            if (!model.isNullOrBlank()) put("model", model)
            if (!mode.isNullOrBlank()) put("mode", mode)
            if (!effort.isNullOrBlank()) put("effort", effort)
            put("sandbox", sandbox)
            if (attachments.isNotEmpty()) {
                putJsonArray("attachments") {
                    attachments.forEach { att ->
                        addJsonObject {
                            put("id", att.id)
                            put("name", att.name)
                            put("mimeType", att.mimeType)
                            put("isImage", att.isImage)
                        }
                    }
                }
            }
        }.toString()
        return wsMachine.send(payload)
    }

    fun abortRunWs(runId: String): Boolean {
        val payload = buildJsonObject {
            put("type", "abort")
            put("runId", runId)
        }.toString()
        return wsMachine.send(payload)
    }

    suspend fun abortRunHttp(runId: String): Result<Boolean> =
        sendJsonApi<AbortRunResponse>(
            "POST",
            "/api/chat/abort",
            buildJsonObject { put("runId", runId) },
        ).map { it.ok }

    // ---------- Cancellable OkHttp Execution ----------

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            runCatching { cancel() }
        }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) {
                    cont.resume(response)
                } else {
                    response.close()
                }
            }
        })
    }

    private suspend inline fun <T> executeCancellable(
        client: OkHttpClient,
        request: Request,
        crossinline parser: (Response) -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        try {
            val result = client.newCall(request).awaitResponse().use { res ->
                parser(res)
            }
            Result.success(result)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    // ---------- Public Pairing & Trusted Reconnect ----------

    private fun localDeviceDisplayName(): String {
        return "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android Device" }
    }

    suspend fun exchangePairingCode(
        baseUrl: String,
        code: String,
        clientId: String? = null,
    ): Result<PairExchangeResponse> {
        val url = "${baseUrl.trimEnd('/')}/api/pair/exchange".toHttpUrlOrNull()
            ?: return Result.failure(IOException("无效的服务器地址: $baseUrl"))
        val body = json.encodeToString(
            PairExchangeRequest.serializer(),
            PairExchangeRequest(
                code = code,
                deviceName = localDeviceDisplayName(),
                clientId = clientId?.takeIf { it.isNotBlank() },
            ),
        ).toRequestBody(jsonMediaType)
        val req = Request.Builder()
            .url(url)
            .post(body)
            .build()
        return executeCancellable(clientFor(url, ClientKind.DEFAULT), req) { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                val parsed = runCatching { json.decodeFromString<PairExchangeResponse>(raw) }.getOrNull()
                val msg = parsed?.error?.takeIf { it.isNotBlank() } ?: "Pairing failed (HTTP ${res.code})"
                throw BridgeHttpException(res.code, msg, requiresPairingCode = parsed?.requiresPairingCode ?: false)
            }
            json.decodeFromString<PairExchangeResponse>(raw)
        }
    }

    /**
     * Verifies an existing saved Bearer token against [baseUrl] (for example when a Cloudflared
     * Quick Tunnel URL rotated or a QR code was scanned again) without requiring a new 6-digit code.
     * Falls back to GET /api/ping for older PC Bridge versions that do not expose /api/pair/reconnect.
     */
    suspend fun reconnectWithToken(
        baseUrl: String,
        token: String,
        clientId: String? = null,
    ): Result<PairExchangeResponse> {
        val cleanToken = token.trim()
        if (cleanToken.isBlank()) {
            return Result.failure(BridgeHttpException(401, "Missing token", requiresPairingCode = true))
        }
        val url = "${baseUrl.trimEnd('/')}/api/pair/reconnect".toHttpUrlOrNull()
            ?: return Result.failure(IOException("无效的服务器地址: $baseUrl"))
        val body = json.encodeToString(
            PairReconnectRequest.serializer(),
            PairReconnectRequest(
                deviceName = localDeviceDisplayName(),
                clientId = clientId?.takeIf { it.isNotBlank() },
            ),
        ).toRequestBody(jsonMediaType)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $cleanToken")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .post(body)
            .build()
        val res = executeCancellable(clientFor(url, ClientKind.PROBE), req) { httpRes ->
            val raw = httpRes.body?.string().orEmpty()
            if (!httpRes.isSuccessful) {
                val parsed = runCatching { json.decodeFromString<PairExchangeResponse>(raw) }.getOrNull()
                val msg = parsed?.error?.takeIf { it.isNotBlank() } ?: extractErrorMessage(httpRes.code, raw)
                throw BridgeHttpException(
                    statusCode = httpRes.code,
                    message = msg,
                    requiresPairingCode = parsed?.requiresPairingCode ?: (httpRes.code == 401),
                )
            }
            val decoded = json.decodeFromString<PairExchangeResponse>(raw)
            if (decoded.token.isBlank()) decoded.copy(token = cleanToken, reused = true) else decoded
        }
        val httpErr = res.exceptionOrNull() as? BridgeHttpException
        if (httpErr?.statusCode == 404) {
            return probePingAsReconnect(baseUrl, cleanToken)
        }
        return res
    }

    /**
     * Attempts passwordless reconnection for a previously authenticated & non-revoked Tailscale peer
     * when this device has no locally cached token (e.g. after reinstall or clearing app data).
     */
    suspend fun reconnectTrustedPeer(
        baseUrl: String,
        clientId: String? = null,
    ): Result<PairExchangeResponse> {
        val url = "${baseUrl.trimEnd('/')}/api/pair/reconnect".toHttpUrlOrNull()
            ?: return Result.failure(IOException("无效的服务器地址: $baseUrl"))
        val body = json.encodeToString(
            PairReconnectRequest.serializer(),
            PairReconnectRequest(
                deviceName = localDeviceDisplayName(),
                clientId = clientId?.takeIf { it.isNotBlank() },
            ),
        ).toRequestBody(jsonMediaType)
        val req = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .post(body)
            .build()
        return executeCancellable(clientFor(url, ClientKind.DEFAULT), req) { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                val parsed = runCatching { json.decodeFromString<PairExchangeResponse>(raw) }.getOrNull()
                val msg = parsed?.error?.takeIf { it.isNotBlank() } ?: extractErrorMessage(res.code, raw)
                throw BridgeHttpException(
                    statusCode = res.code,
                    message = msg,
                    requiresPairingCode = parsed?.requiresPairingCode ?: (res.code == 401 || res.code == 404),
                )
            }
            val decoded = json.decodeFromString<PairExchangeResponse>(raw)
            if (!decoded.ok || decoded.token.isBlank()) {
                throw BridgeHttpException(401, decoded.error ?: "需要输入 6 位配对码完成认证", requiresPairingCode = true)
            }
            decoded
        }
    }

    private suspend fun probePingAsReconnect(baseUrl: String, token: String): Result<PairExchangeResponse> {
        val url = "${baseUrl.trimEnd('/')}/api/ping".toHttpUrlOrNull()
            ?: return Result.failure(IOException("无效的服务器地址: $baseUrl"))
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .get()
            .build()
        return executeCancellable(clientFor(url, ClientKind.PROBE), req) { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw BridgeHttpException(res.code, extractErrorMessage(res.code, raw), requiresPairingCode = res.code == 401)
            }
            val ping = json.decodeFromString<PingResponse>(raw)
            PairExchangeResponse(
                ok = true,
                token = token,
                deviceId = ping.deviceId,
                machineId = ping.machineId,
                reused = true,
                reissued = false,
                hostName = ping.hostName,
                tailscaleIp = ping.tailscaleIp,
                port = url.port,
                cloudflaredUrl = ping.cloudflaredUrl,
                cloudflaredAvailable = !ping.cloudflaredUrl.isNullOrBlank(),
            )
        }
    }

    private suspend fun probeChannelPing(baseUrl: String, token: String, useFastProbe: Boolean): Result<Boolean> {
        val url = "${baseUrl.trimEnd('/')}/api/ping".toHttpUrlOrNull()
            ?: return Result.failure(IOException("Invalid URL: $baseUrl"))
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .get()
            .build()
        val client = clientFor(url, if (useFastProbe) ClientKind.PROBE else ClientKind.DEFAULT)
        return executeCancellable(client, req) { res ->
            val raw = res.body?.string().orEmpty()
            if (res.code == 404) {
                // Older bridge without /api/ping: allow fallback to /api/status
                return@executeCancellable true
            }
            if (!res.isSuccessful) throw BridgeHttpException(res.code, extractErrorMessage(res.code, raw))
            true
        }
    }

    private suspend fun fetchStatusForBaseUrl(
        baseUrl: String,
        token: String,
        useFastProbe: Boolean = false,
    ): Result<BridgeStatusResponse> {
        val url = "${baseUrl.trimEnd('/')}/api/status".toHttpUrlOrNull()
            ?: return Result.failure(IOException("Invalid URL: $baseUrl"))
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .get()
            .build()
        val client = clientFor(url, if (useFastProbe) ClientKind.PROBE else ClientKind.DEFAULT)
        return executeCancellable(client, req) { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw BridgeHttpException(res.code, extractErrorMessage(res.code, raw))
            json.decodeFromString<BridgeStatusResponse>(raw)
        }
    }

    suspend fun resolveAndFetchStatus(profile: HostProfile): Result<ResolvedConnection> {
        val directUrl = profile.directBaseUrl
        val tunnelUrl = profile.normalizedTunnelUrl

        val candidates: List<Pair<TransportChannel, String>> = when (profile.preferredChannel) {
            TransportChannel.TAILSCALE -> listOfNotNull(
                directUrl?.let { TransportChannel.TAILSCALE to it },
                if (directUrl == null) tunnelUrl?.let { TransportChannel.CLOUDFLARED to it } else null,
            )
            TransportChannel.CLOUDFLARED -> listOfNotNull(
                tunnelUrl?.let { TransportChannel.CLOUDFLARED to it },
                if (tunnelUrl == null) directUrl?.let { TransportChannel.TAILSCALE to it } else null,
            )
            TransportChannel.AUTO -> listOfNotNull(
                directUrl?.let { TransportChannel.TAILSCALE to it },
                tunnelUrl?.let { TransportChannel.CLOUDFLARED to it },
            )
        }

        if (candidates.isEmpty()) {
            return Result.failure(IOException("未配置有效的主机地址或隧道地址"))
        }

        val resolved: Result<ResolvedConnection> = if (candidates.size == 1) {
            val (channel, url) = candidates.first()
            fetchStatusForBaseUrl(url, profile.token).map { st ->
                ResolvedConnection(st, url, channel)
            }
        } else {
            // Fast lightweight /api/ping race with true OkHttp Call cancellation, then full /api/status on winner
            val winner: Result<Pair<TransportChannel, String>> = coroutineScope {
                val (directCh, directBase) = candidates[0]
                val (tunnelCh, tunnelBase) = candidates[1]
                val directDef = async { probeChannelPing(directBase, profile.token, useFastProbe = true) }
                val tunnelDef = async { probeChannelPing(tunnelBase, profile.token, useFastProbe = false) }

                val quickDirect = withTimeoutOrNull(1400L) { directDef.await() }
                if (quickDirect != null && quickDirect.isSuccess) {
                    tunnelDef.cancel()
                    Result.success(directCh to directBase)
                } else {
                    val tunnelRes = tunnelDef.await()
                    if (tunnelRes.isSuccess) {
                        directDef.cancel()
                        Result.success(tunnelCh to tunnelBase)
                    } else {
                        val finalDirect = quickDirect ?: directDef.await()
                        if (finalDirect.isSuccess) {
                            Result.success(directCh to directBase)
                        } else {
                            val dErr = finalDirect.exceptionOrNull()?.message ?: "Tailscale unreachable"
                            val tErr = tunnelRes.exceptionOrNull()?.message ?: "Cloudflared unreachable"
                            Result.failure(IOException("Tailscale: $dErr；Cloudflared: $tErr"))
                        }
                    }
                }
            }
            winner.fold(
                onSuccess = { (winChannel, winUrl) ->
                    fetchStatusForBaseUrl(winUrl, profile.token).map { st ->
                        ResolvedConnection(st, winUrl, winChannel)
                    }
                },
                onFailure = { Result.failure(it) },
            )
        }

        resolved.onSuccess { conn ->
            if (currentProfile == null || currentProfile?.id == profile.id) {
                currentProfile = profile
                resolvedBaseUrl = conn.activeBaseUrl
                _activeChannel.value = conn.activeChannel
            }
        }
        return resolved
    }

    // ---------- Authenticated REST Helpers ----------

    private fun extractErrorMessage(code: Int, raw: String): String {
        val parsed = runCatching {
            json.decodeFromString<JsonObject>(raw)["error"]?.jsonPrimitive?.content
        }.getOrNull()
        return parsed?.takeIf { it.isNotBlank() } ?: "HTTP $code: $raw"
    }

    private suspend inline fun <reified T> getApi(
        path: String,
        query: Map<String, String> = emptyMap(),
        profileOverride: HostProfile? = null,
    ): Result<T> {
        val profile = profileOverride ?: currentProfile
            ?: return Result.failure(IOException("Not connected to any PC host"))
        val base = runCatching { effectiveBaseUrl(profileOverride).trimEnd('/') }
            .getOrElse { return Result.failure(it) }
        val urlBuilder = "$base$path".toHttpUrlOrNull()?.newBuilder()
            ?: return Result.failure(IOException("Invalid URL: $base$path"))
        query.forEach { (k, v) -> if (v.isNotEmpty()) urlBuilder.addQueryParameter(k, v) }
        val builtUrl = urlBuilder.build()
        val req = Request.Builder()
            .url(builtUrl)
            .header("Authorization", "Bearer ${profile.token}")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .get()
            .build()
        return executeCancellable(clientFor(builtUrl, ClientKind.DEFAULT, profileOverride), req) { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw IOException(extractErrorMessage(res.code, raw))
            json.decodeFromString<T>(raw)
        }
    }

    private suspend inline fun <reified T> sendJsonApi(
        method: String,
        path: String,
        bodyObj: JsonObject,
        profileOverride: HostProfile? = null,
    ): Result<T> {
        val profile = profileOverride ?: currentProfile
            ?: return Result.failure(IOException("Not connected to any PC host"))
        val base = runCatching { effectiveBaseUrl(profileOverride).trimEnd('/') }
            .getOrElse { return Result.failure(it) }
        val url = "$base$path".toHttpUrlOrNull()
            ?: return Result.failure(IOException("Invalid URL: $base$path"))
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${profile.token}")
            .method(method, bodyObj.toString().toRequestBody(jsonMediaType))
            .build()
        return executeCancellable(clientFor(url, ClientKind.DEFAULT, profileOverride), req) { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw IOException(extractErrorMessage(res.code, raw))
            json.decodeFromString<T>(raw)
        }
    }

    suspend fun fetchStatus(profileOverride: HostProfile? = null): Result<BridgeStatusResponse> =
        getApi("/api/status", profileOverride = profileOverride)

    suspend fun fetchRunStatus(runId: String): Result<RunStatusResponse> =
        getApi("/api/runs/$runId")

    suspend fun fetchCloudflaredInfo(): Result<CloudflaredInfo> =
        getApi("/api/channels/cloudflared")

    suspend fun startCloudflared(
        mode: String? = null,
        tunnelToken: String? = null,
        customUrl: String? = null,
        protocol: String? = null,
    ): Result<CloudflaredActionResponse> = sendJsonApi(
        "POST",
        "/api/channels/cloudflared/start",
        buildJsonObject {
            if (!mode.isNullOrBlank()) put("mode", mode)
            if (!tunnelToken.isNullOrBlank()) put("tunnelToken", tunnelToken)
            if (!customUrl.isNullOrBlank()) put("customUrl", customUrl)
            if (!protocol.isNullOrBlank()) put("protocol", protocol)
        },
    )

    suspend fun stopCloudflared(): Result<CloudflaredActionResponse> =
        sendJsonApi("POST", "/api/channels/cloudflared/stop", buildJsonObject {})

    suspend fun updateCloudflaredConfig(
        mode: String? = null,
        tunnelToken: String? = null,
        customUrl: String? = null,
        protocol: String? = null,
    ): Result<CloudflaredActionResponse> = sendJsonApi(
        "PATCH",
        "/api/channels/cloudflared/config",
        buildJsonObject {
            if (!mode.isNullOrBlank()) put("mode", mode)
            if (!tunnelToken.isNullOrBlank()) put("tunnelToken", tunnelToken)
            if (!customUrl.isNullOrBlank()) put("customUrl", customUrl)
            if (!protocol.isNullOrBlank()) put("protocol", protocol)
        },
    )

    suspend fun fetchConversations(query: String = "", workspace: String = ""): Result<ConversationsResponse> =
        getApi("/api/conversations", query = mapOf("q" to query, "workspace" to workspace, "limit" to "80"))

    suspend fun fetchMessages(conversationId: String, limit: Int? = null, beforeStep: Int? = null): Result<MessagesResponse> {
        val params = buildMap {
            if (limit != null && limit > 0) put("limit", limit.toString())
            if (beforeStep != null) put("beforeStep", beforeStep.toString())
        }
        return getApi("/api/conversations/$conversationId/messages", query = params)
    }

    suspend fun fetchArtifacts(conversationId: String): Result<ArtifactsResponse> =
        getApi("/api/conversations/$conversationId/artifacts")

    suspend fun fetchArtifactContent(conversationId: String, relPath: String): Result<ArtifactContentResponse> =
        getApi("/api/conversations/$conversationId/artifact", query = mapOf("path" to relPath))

    suspend fun fetchModels(refresh: Boolean = false): Result<ModelsResponse> =
        getApi("/api/models", query = if (refresh) mapOf("refresh" to "true") else emptyMap())

    suspend fun fetchSlashCommands(): Result<SlashCommandsResponse> =
        getApi("/api/slash-commands")

    suspend fun fetchSkills(): Result<SkillsResponse> =
        getApi("/api/skills")

    suspend fun fetchSkillContent(name: String): Result<SkillContentResponse> =
        getApi("/api/skills/$name")

    suspend fun fetchMcpServers(): Result<McpResponse> =
        getApi("/api/mcp")

    suspend fun toggleMcpServer(name: String, enabled: Boolean): Result<McpResponse> =
        sendJsonApi("POST", "/api/mcp/$name/toggle", buildJsonObject { put("enabled", enabled) })

    suspend fun addMcpServer(name: String, target: String, type: String): Result<McpResponse> =
        sendJsonApi("POST", "/api/mcp", buildJsonObject {
            put("name", name)
            put("target", target)
            put("type", type)
        })

    suspend fun deleteMcpServer(name: String): Result<McpResponse> {
        val profile = currentProfile ?: return Result.failure(IOException("Not connected"))
        val base = runCatching { effectiveBaseUrl().trimEnd('/') }.getOrElse { return Result.failure(it) }
        val url = "$base/api/mcp/$name".toHttpUrlOrNull() ?: return Result.failure(IOException("Invalid URL"))
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${profile.token}")
            .delete()
            .build()
        return executeCancellable(clientFor(url, ClientKind.DEFAULT), req) { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw IOException(extractErrorMessage(res.code, raw))
            json.decodeFromString<McpResponse>(raw)
        }
    }

    suspend fun fetchPlugins(): Result<PluginsResponse> =
        getApi("/api/plugins")

    suspend fun togglePlugin(name: String, enabled: Boolean): Result<PluginsResponse> =
        sendJsonApi("POST", "/api/plugins/$name/toggle", buildJsonObject { put("enabled", enabled) })

    suspend fun updateSettings(
        model: String? = null,
        agentMode: String? = null,
        toolPermission: String? = null,
    ): Result<JsonObject> = sendJsonApi("PATCH", "/api/settings", buildJsonObject {
        if (model != null) put("model", model)
        if (agentMode != null) put("agentMode", agentMode)
        if (toolPermission != null) put("toolPermission", toolPermission)
    })

    suspend fun fetchWorkspaceFiles(
        workspace: String,
        relPath: String = "",
        query: String = "",
        showAll: Boolean = false,
    ): Result<WorkspaceFilesResponse> =
        getApi(
            "/api/workspace/files",
            query = buildMap {
                put("workspace", workspace)
                put("path", relPath)
                put("q", query)
                if (showAll) put("showAll", "1")
            },
        )

    suspend fun fetchWorkspaceFileContent(
        workspace: String,
        relPath: String,
        maxBytes: Int? = null,
    ): Result<FileContentResponse> =
        getApi(
            "/api/workspace/file",
            query = buildMap {
                put("workspace", workspace)
                put("path", relPath)
                if (maxBytes != null && maxBytes > 0) put("maxBytes", maxBytes.toString())
            },
        )

    suspend fun fetchWorkspaceFileInfo(workspace: String, relPath: String): Result<FileInfoResponse> =
        getApi("/api/workspace/file/info", query = mapOf("workspace" to workspace, "path" to relPath))

    data class StreamDownloadResult(
        val bytesWritten: Long,
        val totalBytes: Long,
        val mimeType: String,
    )

    fun buildRawFileRequestInfo(
        workspace: String,
        relPath: String,
        download: Boolean = false,
    ): Pair<String, Map<String, String>>? {
        val profile = currentProfile ?: return null
        val base = runCatching { effectiveBaseUrl().trimEnd('/') }.getOrNull() ?: return null
        val urlBuilder = "$base/api/workspace/file/raw".toHttpUrlOrNull()?.newBuilder() ?: return null
        urlBuilder.addQueryParameter("workspace", workspace)
        urlBuilder.addQueryParameter("path", relPath)
        if (download) urlBuilder.addQueryParameter("download", "1")
        return urlBuilder.build().toString() to mapOf("Authorization" to "Bearer ${profile.token}")
    }

    suspend fun downloadWorkspaceFileToStream(
        workspace: String,
        relPath: String,
        outputStream: java.io.OutputStream,
        asDownload: Boolean = false,
        rangeHeader: String? = null,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): Result<StreamDownloadResult> = withContext(Dispatchers.IO) {
        val profile = currentProfile
            ?: return@withContext Result.failure(IOException("Not connected to any PC host"))
        val base = runCatching { effectiveBaseUrl().trimEnd('/') }
            .getOrElse { return@withContext Result.failure(it) }
        val urlBuilder = "$base/api/workspace/file/raw".toHttpUrlOrNull()?.newBuilder()
            ?: return@withContext Result.failure(IOException("Invalid URL: $base/api/workspace/file/raw"))
        urlBuilder.addQueryParameter("workspace", workspace)
        urlBuilder.addQueryParameter("path", relPath)
        if (asDownload) urlBuilder.addQueryParameter("download", "1")

        val downloadUrl = urlBuilder.build()
        val reqBuilder = Request.Builder()
            .url(downloadUrl)
            .header("Authorization", "Bearer ${profile.token}")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .get()
        if (!rangeHeader.isNullOrBlank()) {
            reqBuilder.header("Range", rangeHeader)
        }

        val call = clientFor(downloadUrl, ClientKind.DOWNLOAD).newCall(reqBuilder.build())
        var transferCompleted = false
        coroutineScope {
            val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!transferCompleted) {
                        runCatching { call.cancel() }
                    }
                }
            }
            try {
                val result = call.awaitResponse().use { res ->
                    if (!res.isSuccessful) {
                        val raw = res.body?.string().orEmpty()
                        throw IOException(extractErrorMessage(res.code, raw))
                    }
                    val body = res.body ?: throw IOException("Empty response body")
                    val totalBytes = body.contentLength().coerceAtLeast(0L)
                    val contentType = res.header("Content-Type")
                        ?.substringBefore(';')
                        ?.trim()
                        ?.ifBlank { "application/octet-stream" }
                        ?: "application/octet-stream"

                    val buffer = ByteArray(16 * 1024)
                    var downloaded = 0L
                    var lastProgressAt = 0L
                    val jobContext = currentCoroutineContext()
                    body.byteStream().use { input ->
                        while (true) {
                            jobContext.ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            jobContext.ensureActive()
                            outputStream.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (onProgress != null && (now - lastProgressAt >= 80L || downloaded == totalBytes)) {
                                lastProgressAt = now
                                onProgress(downloaded, totalBytes)
                            }
                        }
                    }
                    jobContext.ensureActive()
                    outputStream.flush()
                    onProgress?.invoke(downloaded, if (totalBytes > 0L) totalBytes else downloaded)
                    StreamDownloadResult(
                        bytesWritten = downloaded,
                        totalBytes = if (totalBytes > 0L) totalBytes else downloaded,
                        mimeType = contentType,
                    )
                }
                transferCompleted = true
                Result.success(result)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("Download cancelled", t)
                }
                Result.failure(t)
            } finally {
                cancelWatcher.cancel()
            }
        }
    }

    suspend fun fetchGitOverview(workspace: String): Result<GitOverview> =
        getApi("/api/workspace/git", query = mapOf("workspace" to workspace))

    suspend fun runQuickCommand(workspace: String, command: String): Result<TerminalOutputResponse> =
        sendJsonApi("POST", "/api/workspace/terminal", buildJsonObject {
            put("workspace", workspace)
            put("command", command)
        })

    suspend fun browseHostDirectories(path: String = ""): Result<HostDirectoryBrowseResponse> =
        getApi("/api/host/directories", query = if (path.isNotBlank()) mapOf("path" to path) else emptyMap())

    suspend fun createHostDirectory(parentPath: String, name: String): Result<CreateHostDirResponse> =
        sendJsonApi("POST", "/api/host/mkdir", buildJsonObject {
            put("parentPath", parentPath)
            put("name", name)
        })

    suspend fun trustWorkspace(path: String): Result<TrustWorkspaceResponse> =
        sendJsonApi("POST", "/api/workspaces/trust", buildJsonObject {
            put("path", path)
        })

    /**
     * Streams attachment bytes directly from ContentResolver to POST /api/uploads/stream
     * with a strict 20 MB cap (no whole-file byte array or Base64 RAM inflation).
     */
    suspend fun uploadAttachmentStream(
        contentResolver: ContentResolver,
        uri: Uri,
        workspace: String?,
        fileName: String,
        mimeType: String,
        knownSize: Long = -1L,
    ): Result<UploadAttachmentResponse> {
        if (knownSize > MAX_UPLOAD_BYTES) {
            return Result.failure(IOException("单个附件不能超过 20 MB"))
        }
        val profile = currentProfile ?: return Result.failure(IOException("Not connected to any PC host"))
        val base = runCatching { effectiveBaseUrl().trimEnd('/') }.getOrElse { return Result.failure(it) }
        val urlBuilder = "$base/api/uploads/stream".toHttpUrlOrNull()?.newBuilder()
            ?: return Result.failure(IOException("Invalid URL: $base/api/uploads/stream"))
        if (!workspace.isNullOrBlank()) {
            urlBuilder.addQueryParameter("workspace", workspace)
        }

        val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val body = object : RequestBody() {
            override fun contentType(): MediaType = mediaType
            override fun contentLength(): Long = if (knownSize > 0L) knownSize else -1L
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                val input = contentResolver.openInputStream(uri)
                    ?: throw IOException("无法打开附件流: $fileName")
                input.use { stream ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_UPLOAD_BYTES) {
                            throw IOException("单个附件不能超过 20 MB")
                        }
                        sink.write(buffer, 0, read)
                    }
                    if (total == 0L) {
                        throw IOException("附件内容为空")
                    }
                }
            }
        }

        val encodedName = runCatching { URLEncoder.encode(fileName, "UTF-8") }.getOrDefault("attachment")
        val uploadUrl = urlBuilder.build()
        val req = Request.Builder()
            .url(uploadUrl)
            .header("Authorization", "Bearer ${profile.token}")
            .header("X-File-Name", encodedName)
            .header("X-Mime-Type", mimeType.ifBlank { "application/octet-stream" })
            .post(body)
            .build()

        return executeCancellable(clientFor(uploadUrl, ClientKind.UPLOAD), req) { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw IOException(extractErrorMessage(res.code, raw))
            json.decodeFromString<UploadAttachmentResponse>(raw)
        }
    }

    suspend fun fetchQuota(forceRefresh: Boolean = true): Result<QuotaSummary> =
        getApi(
            "/api/quota",
            query = if (forceRefresh) mapOf("refresh" to "true", "t" to System.currentTimeMillis().toString()) else emptyMap(),
        )

    suspend fun fetchConversationContext(conversationId: String): Result<ContextUsageSummary> =
        getApi("/api/conversations/$conversationId/context")

    suspend fun fetchActiveRuns(): Result<ActiveRunsResponse> =
        getApi("/api/runs/active")
}

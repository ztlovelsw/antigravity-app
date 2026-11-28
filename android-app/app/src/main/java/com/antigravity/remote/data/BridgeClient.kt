package com.antigravity.remote.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit

enum class WsConnectionState { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

data class ResolvedConnection(
    val status: BridgeStatusResponse,
    val activeBaseUrl: String,
    val activeChannel: TransportChannel,
)

class BridgeClient {
    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val probeHttpClient = httpClient.newBuilder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(5000, TimeUnit.MILLISECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var activeWebSocket: WebSocket? = null
    @Volatile
    private var currentProfile: HostProfile? = null
    @Volatile
    private var resolvedBaseUrl: String? = null
    @Volatile
    private var lastPongAtMs: Long = 0L

    private val _wsState = MutableStateFlow(WsConnectionState.DISCONNECTED)
    val wsState: StateFlow<WsConnectionState> = _wsState.asStateFlow()

    private val _activeChannel = MutableStateFlow<TransportChannel?>(null)
    val activeChannel: StateFlow<TransportChannel?> = _activeChannel.asStateFlow()

    private val _latencyMs = MutableStateFlow<Long?>(null)
    val latencyMs: StateFlow<Long?> = _latencyMs.asStateFlow()

    private val _events = MutableSharedFlow<StreamEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<StreamEvent> = _events.asSharedFlow()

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

    fun isSocketHealthy(maxStaleMs: Long = 35_000L): Boolean {
        if (_wsState.value != WsConnectionState.CONNECTED || activeWebSocket == null) return false
        val last = lastPongAtMs
        return last > 0L && (System.currentTimeMillis() - last) <= maxStaleMs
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
            _wsState.value = WsConnectionState.ERROR
            return
        }

        if (!force && currentProfile?.id == profile.id && resolvedBaseUrl == targetBaseUrl &&
            (_wsState.value == WsConnectionState.CONNECTED || _wsState.value == WsConnectionState.CONNECTING)
        ) {
            return
        }
        currentProfile = profile
        resolvedBaseUrl = targetBaseUrl
        _activeChannel.value = inferChannelForUrl(profile, targetBaseUrl)

        val prev = activeWebSocket
        activeWebSocket = null
        runCatching { prev?.close(1000, "Reconnecting") }

        _wsState.value = WsConnectionState.CONNECTING

        val request = Request.Builder()
            .url(targetWsUrl)
            .header("Authorization", "Bearer ${profile.token}")
            .build()

        var createdSocket: WebSocket? = null
        createdSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== activeWebSocket) return
                lastPongAtMs = System.currentTimeMillis()
                _wsState.value = WsConnectionState.CONNECTED
                sendPing()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== activeWebSocket) return
                runCatching {
                    val ev = json.decodeFromString<StreamEvent>(text)
                    if (ev.type == "pong" && ev.ts != null) {
                        lastPongAtMs = System.currentTimeMillis()
                        _latencyMs.value = (lastPongAtMs - ev.ts).coerceAtLeast(1L)
                    } else {
                        lastPongAtMs = System.currentTimeMillis()
                        _events.tryEmit(ev)
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (webSocket !== activeWebSocket) return
                activeWebSocket = null
                _wsState.value = WsConnectionState.DISCONNECTED
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== activeWebSocket) return
                activeWebSocket = null
                _wsState.value = WsConnectionState.DISCONNECTED
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== activeWebSocket) return
                activeWebSocket = null
                _wsState.value = WsConnectionState.ERROR
            }
        })
        activeWebSocket = createdSocket
    }

    fun disconnectWebSocket() {
        val prev = activeWebSocket
        activeWebSocket = null
        runCatching { prev?.close(1000, "Client closed") }
        _wsState.value = WsConnectionState.DISCONNECTED
    }

    fun sendPing(): Boolean {
        val ws = activeWebSocket ?: return false
        val payload = buildJsonObject {
            put("type", "ping")
            put("ts", System.currentTimeMillis())
        }.toString()
        return ws.send(payload)
    }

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
        val ws = activeWebSocket ?: return false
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
                            put("name", att.name)
                            put("fullPath", att.fullPath)
                            put("mimeType", att.mimeType)
                            put("isImage", att.isImage)
                        }
                    }
                }
            }
        }.toString()
        return ws.send(payload)
    }

    fun abortRunWs(runId: String): Boolean {
        val ws = activeWebSocket ?: return false
        val payload = buildJsonObject {
            put("type", "abort")
            put("runId", runId)
        }.toString()
        return ws.send(payload)
    }

    // ---------- Public Pairing ----------

    suspend fun exchangePairingCode(baseUrl: String, code: String): Result<PairExchangeResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "${baseUrl.trimEnd('/')}/api/pair/exchange".toHttpUrlOrNull()
                    ?: throw IOException("无效的服务器地址: $baseUrl")
                val body = json.encodeToString(PairExchangeRequest.serializer(), PairExchangeRequest(code))
                    .toRequestBody(jsonMediaType)
                val req = Request.Builder()
                    .url(url)
                    .post(body)
                    .build()
                httpClient.newCall(req).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        val msg = runCatching {
                            json.decodeFromString<PairExchangeResponse>(raw).error
                        }.getOrNull() ?: "Pairing failed (HTTP ${res.code})"
                        throw IOException(msg)
                    }
                    json.decodeFromString<PairExchangeResponse>(raw)
                }
            }
        }

    private suspend fun fetchStatusForBaseUrl(
        baseUrl: String,
        token: String,
        useFastProbe: Boolean = false,
    ): Result<BridgeStatusResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl.trimEnd('/')}/api/status".toHttpUrlOrNull()
                ?: throw IOException("Invalid URL: $baseUrl")
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .cacheControl(CacheControl.FORCE_NETWORK)
                .get()
                .build()
            val client = if (useFastProbe) probeHttpClient else httpClient
            client.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw IOException(extractErrorMessage(res.code, raw))
                json.decodeFromString<BridgeStatusResponse>(raw)
            }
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
            coroutineScope {
                val (directCh, directBase) = candidates[0]
                val (tunnelCh, tunnelBase) = candidates[1]
                val directDef = async { fetchStatusForBaseUrl(directBase, profile.token, useFastProbe = true) }
                val tunnelDef = async { fetchStatusForBaseUrl(tunnelBase, profile.token, useFastProbe = false) }

                val quickDirect = withTimeoutOrNull(1400L) { directDef.await() }
                if (quickDirect != null && quickDirect.isSuccess) {
                    tunnelDef.cancel()
                    Result.success(ResolvedConnection(quickDirect.getOrThrow(), directBase, directCh))
                } else {
                    val tunnelRes = tunnelDef.await()
                    if (tunnelRes.isSuccess) {
                        directDef.cancel()
                        Result.success(ResolvedConnection(tunnelRes.getOrThrow(), tunnelBase, tunnelCh))
                    } else {
                        val finalDirect = quickDirect ?: directDef.await()
                        if (finalDirect.isSuccess) {
                            Result.success(ResolvedConnection(finalDirect.getOrThrow(), directBase, directCh))
                        } else {
                            val dErr = finalDirect.exceptionOrNull()?.message ?: "Tailscale unreachable"
                            val tErr = tunnelRes.exceptionOrNull()?.message ?: "Cloudflared unreachable"
                            Result.failure(IOException("Tailscale: $dErr；Cloudflared: $tErr"))
                        }
                    }
                }
            }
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
    ): Result<T> = withContext(Dispatchers.IO) {
        runCatching {
            val profile = profileOverride ?: currentProfile ?: throw IOException("Not connected to any PC host")
            val base = effectiveBaseUrl(profileOverride).trimEnd('/')
            val urlBuilder = "$base$path".toHttpUrlOrNull()?.newBuilder()
                ?: throw IOException("Invalid URL: $base$path")
            query.forEach { (k, v) -> if (v.isNotEmpty()) urlBuilder.addQueryParameter(k, v) }
            val req = Request.Builder()
                .url(urlBuilder.build())
                .header("Authorization", "Bearer ${profile.token}")
                .cacheControl(CacheControl.FORCE_NETWORK)
                .get()
                .build()
            httpClient.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw IOException(extractErrorMessage(res.code, raw))
                json.decodeFromString<T>(raw)
            }
        }
    }

    private suspend inline fun <reified T> sendJsonApi(
        method: String,
        path: String,
        bodyObj: JsonObject,
        profileOverride: HostProfile? = null,
    ): Result<T> = withContext(Dispatchers.IO) {
        runCatching {
            val profile = profileOverride ?: currentProfile ?: throw IOException("Not connected to any PC host")
            val base = effectiveBaseUrl(profileOverride).trimEnd('/')
            val url = "$base$path".toHttpUrlOrNull() ?: throw IOException("Invalid URL: $base$path")
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${profile.token}")
                .method(method, bodyObj.toString().toRequestBody(jsonMediaType))
                .build()
            httpClient.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw IOException(extractErrorMessage(res.code, raw))
                json.decodeFromString<T>(raw)
            }
        }
    }

    suspend fun fetchStatus(profileOverride: HostProfile? = null): Result<BridgeStatusResponse> =
        getApi("/api/status", profileOverride = profileOverride)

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

    suspend fun fetchMessages(conversationId: String): Result<MessagesResponse> =
        getApi("/api/conversations/$conversationId/messages")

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

    suspend fun deleteMcpServer(name: String): Result<McpResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val profile = currentProfile ?: throw IOException("Not connected")
            val base = effectiveBaseUrl().trimEnd('/')
            val url = "$base/api/mcp/$name".toHttpUrlOrNull() ?: throw IOException("Invalid URL")
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${profile.token}")
                .delete()
                .build()
            httpClient.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw IOException("HTTP ${res.code}: $raw")
                json.decodeFromString<McpResponse>(raw)
            }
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

    suspend fun fetchWorkspaceFiles(workspace: String, relPath: String = "", query: String = ""): Result<WorkspaceFilesResponse> =
        getApi("/api/workspace/files", query = mapOf("workspace" to workspace, "path" to relPath, "q" to query))

    suspend fun fetchWorkspaceFileContent(workspace: String, relPath: String): Result<FileContentResponse> =
        getApi("/api/workspace/file", query = mapOf("workspace" to workspace, "path" to relPath))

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

    suspend fun uploadAttachment(
        workspace: String?,
        fileName: String,
        mimeType: String,
        dataBase64: String,
    ): Result<UploadAttachmentResponse> = sendJsonApi("POST", "/api/uploads", buildJsonObject {
        if (!workspace.isNullOrBlank()) put("workspace", workspace)
        put("fileName", fileName)
        put("mimeType", mimeType)
        put("dataBase64", dataBase64)
    })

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

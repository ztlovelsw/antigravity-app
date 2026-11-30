package com.antigravity.remote.data

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
enum class TransportChannel {
    AUTO,
    TAILSCALE,
    CLOUDFLARED,
}

@Serializable
enum class TailscaleProviderMode {
    EXTERNAL_APP,
    EMBEDDED,
}

enum class EmbeddedTailscaleBackendState {
    STOPPED,
    STARTING,
    NEEDS_LOGIN,
    RUNNING,
    ERROR,
}

data class EmbeddedTailscaleStatus(
    val available: Boolean = true,
    val backendState: EmbeddedTailscaleBackendState = EmbeddedTailscaleBackendState.STOPPED,
    val rawBackendState: String = "Stopped",
    val authUrl: String? = null,
    val selfIp: String? = null,
    val selfIps: List<String> = emptyList(),
    val selfHostName: String = "",
    val selfDnsName: String = "",
    val tailnetName: String = "",
    val loginName: String = "",
    val proxyPort: Int = 0,
    val peers: List<TailscalePeer> = emptyList(),
    val lastError: String? = null,
) {
    val isRunning: Boolean
        get() = backendState == EmbeddedTailscaleBackendState.RUNNING && proxyPort > 0
    val needsLogin: Boolean
        get() = backendState == EmbeddedTailscaleBackendState.NEEDS_LOGIN
    val isStarting: Boolean
        get() = backendState == EmbeddedTailscaleBackendState.STARTING

    val displayStateLabel: String
        get() = when (backendState) {
            EmbeddedTailscaleBackendState.RUNNING -> if (!selfIp.isNullOrBlank()) "已连接 · $selfIp" else "已连接"
            EmbeddedTailscaleBackendState.NEEDS_LOGIN -> "待授权登录"
            EmbeddedTailscaleBackendState.STARTING -> "启动中…"
            EmbeddedTailscaleBackendState.ERROR -> "异常"
            EmbeddedTailscaleBackendState.STOPPED -> "未启动"
        }
}

fun normalizeTunnelBaseUrl(raw: String?): String? {
    val trimmed = raw?.trim()?.trim('"', '\'')?.trimEnd('/').orEmpty()
    if (trimmed.isBlank()) return null
    val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        trimmed
    } else {
        "https://$trimmed"
    }
    val httpUrl = withScheme.toHttpUrlOrNull() ?: return null
    val isDefaultPort = (httpUrl.isHttps && httpUrl.port == 443) || (!httpUrl.isHttps && httpUrl.port == 80)
    return if (isDefaultPort) {
        "${httpUrl.scheme}://${httpUrl.host}"
    } else {
        "${httpUrl.scheme}://${httpUrl.host}:${httpUrl.port}"
    }
}

fun isLoopbackHost(rawHost: String): Boolean {
    val host = rawHost.trim().lowercase().removeSurrounding("[", "]")
    return host == "localhost" || host == "127.0.0.1" || host == "::1"
}

fun isTailscaleIp(rawHost: String): Boolean {
    val host = rawHost.trim().lowercase().removeSurrounding("[", "]")
    if (host.startsWith("fd7a:115c:a1e0:")) return true
    val parts = host.split('.')
    if (parts.size == 4) {
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        // Tailscale CGNAT 100.64.0.0/10
        if (nums[0] == 100 && nums[1] in 64..127) return true
    }
    return false
}

fun isTailscaleMagicDnsHost(rawHost: String): Boolean {
    val host = rawHost.trim().lowercase().removeSurrounding("[", "]").trimEnd('.')
    return host.endsWith(".ts.net") && host.length > ".ts.net".length
}

fun isTailscaleOrLoopbackHost(rawHost: String): Boolean {
    return isLoopbackHost(rawHost) || isTailscaleIp(rawHost) || isTailscaleMagicDnsHost(rawHost)
}

fun toWsUrl(baseUrl: String): String {
    val clean = baseUrl.trim().trimEnd('/')
    if (clean.isBlank()) return ""
    val wsBase = when {
        clean.startsWith("https://", ignoreCase = true) -> "wss://" + clean.substring(8)
        clean.startsWith("http://", ignoreCase = true) -> "ws://" + clean.substring(7)
        else -> "ws://$clean"
    }
    return "$wsBase/ws"
}

data class ParsedEndpoint(
    val host: String,
    val port: Int,
    val useHttps: Boolean,
    val tunnelUrl: String?,
    val isTunnel: Boolean,
) {
    val baseUrl: String
        get() {
            val scheme = if (useHttps) "https" else "http"
            val isDefault = (useHttps && port == 443) || (!useHttps && port == 80)
            return if (isDefault) "$scheme://$host" else "$scheme://$host:$port"
        }
}

fun parseEndpointInput(
    rawInput: String,
    portInput: String = "",
    forceTunnel: Boolean = false,
): ParsedEndpoint? {
    val cleaned = rawInput.trim().trim('"', '\'').trimEnd('/')
    if (cleaned.isBlank()) return null

    val hasExplicitHttp = cleaned.startsWith("http://", ignoreCase = true)
    val hasExplicitHttps = cleaned.startsWith("https://", ignoreCase = true)
    val candidateUrl = when {
        hasExplicitHttp || hasExplicitHttps -> cleaned
        else -> {
            val withoutPath = cleaned.substringBefore('/')
            val looksLikeTryCloudflare = withoutPath.substringBefore(':').endsWith(".trycloudflare.com", ignoreCase = true)
            if (forceTunnel || looksLikeTryCloudflare) "https://$withoutPath" else "http://$withoutPath"
        }
    }

    val httpUrl = candidateUrl.toHttpUrlOrNull() ?: return null
    val host = httpUrl.host
    val hasExplicitPortInInput = cleaned.substringAfter("://", cleaned).substringBefore('/').contains(':')
    val port = when {
        hasExplicitPortInInput -> httpUrl.port
        forceTunnel || httpUrl.isHttps -> if (httpUrl.isHttps) 443 else 80
        else -> portInput.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 18765
    }
    val useHttps = httpUrl.isHttps
    val isTunnel = forceTunnel || useHttps || host.endsWith(".trycloudflare.com", ignoreCase = true)
    val isDefault = (useHttps && port == 443) || (!useHttps && port == 80)
    val scheme = if (useHttps) "https" else "http"
    val normalizedUrl = if (isDefault) "$scheme://$host" else "$scheme://$host:$port"

    return ParsedEndpoint(
        host = host,
        port = port,
        useHttps = useHttps,
        tunnelUrl = if (isTunnel) normalizedUrl else null,
        isTunnel = isTunnel,
    )
}

@Serializable
data class HostProfile(
    val id: String,
    val name: String,
    val host: String = "",
    val port: Int = 18765,
    val token: String,
    val machineId: String? = null,
    val deviceId: String? = null,
    val useHttps: Boolean = false,
    val tunnelUrl: String? = null,
    val preferredChannel: TransportChannel = TransportChannel.AUTO,
    val lastConnectedAt: Long = System.currentTimeMillis(),
) {
    val normalizedTunnelUrl: String?
        get() = normalizeTunnelBaseUrl(tunnelUrl)

    val directBaseUrl: String?
        get() {
            val clean = host.trim().removePrefix("http://").removePrefix("https://").substringBefore("/").trimEnd('/')
            if (clean.isBlank()) return null
            val tunnelHost = normalizedTunnelUrl?.substringAfter("://")?.substringBefore("/")?.substringBefore(":")
            if (tunnelHost != null && clean.equals(tunnelHost, ignoreCase = true) && useHttps) {
                return null
            }
            val scheme = if (useHttps) "https" else "http"
            val defaultPort = if (useHttps) 443 else 80
            return if (port > 0 && port != defaultPort) "$scheme://$clean:$port" else "$scheme://$clean"
        }

    val hasDirectChannel: Boolean get() = directBaseUrl != null
    val hasTunnelChannel: Boolean get() = normalizedTunnelUrl != null
    val hasMultipleChannels: Boolean get() = hasDirectChannel && hasTunnelChannel

    val baseUrl: String
        get() = when (preferredChannel) {
            TransportChannel.CLOUDFLARED -> normalizedTunnelUrl ?: directBaseUrl ?: ""
            TransportChannel.TAILSCALE -> directBaseUrl ?: normalizedTunnelUrl ?: ""
            TransportChannel.AUTO -> directBaseUrl ?: normalizedTunnelUrl ?: ""
        }

    val wsUrl: String get() = toWsUrl(baseUrl)

    val displayAddress: String
        get() = when (preferredChannel) {
            TransportChannel.CLOUDFLARED -> normalizedTunnelUrl ?: directBaseUrl ?: host
            TransportChannel.TAILSCALE -> directBaseUrl?.removePrefix("http://")?.removePrefix("https://")
                ?: normalizedTunnelUrl ?: host
            TransportChannel.AUTO -> buildList {
                directBaseUrl?.removePrefix("http://")?.removePrefix("https://")?.let { add(it) }
                normalizedTunnelUrl?.let { add(it) }
            }.joinToString(" · ").ifBlank { host }
        }
}

@Serializable
data class QrPairPayload(
    val v: Int = 1,
    val host: String = "",
    val port: Int = 18765,
    val token: String = "",
    val pairingCode: String? = null,
    val name: String = "Antigravity PC",
    val machineId: String? = null,
    val useHttps: Boolean = false,
    val tunnelUrl: String? = null,
    val channel: String? = null,
)

@Serializable
data class PairExchangeRequest(
    val code: String,
    val deviceName: String = "Android Device",
    val clientId: String? = null,
)

@Serializable
data class PairReconnectRequest(
    val deviceName: String = "Android Device",
    val clientId: String? = null,
)

@Serializable
data class PairExchangeResponse(
    val ok: Boolean = false,
    val token: String = "",
    val deviceId: String? = null,
    val machineId: String? = null,
    val reused: Boolean = false,
    val reissued: Boolean = false,
    val requiresPairingCode: Boolean = false,
    val hostName: String = "",
    val tailscaleIp: String? = null,
    val port: Int = 18765,
    val cloudflaredUrl: String? = null,
    val cloudflaredAvailable: Boolean = false,
    val error: String? = null,
)

@Serializable
data class PingResponse(
    val ok: Boolean = false,
    val machineId: String? = null,
    val deviceId: String? = null,
    val hostName: String = "",
    val tailscaleIp: String? = null,
    val cloudflaredUrl: String? = null,
    val activeRunsCount: Int = 0,
)

@Serializable
data class RunStatusResponse(
    val runId: String = "",
    val status: String = "",
    val conversationId: String? = null,
    val workspace: String? = null,
    val startedAt: String = "",
    val finishedAt: String? = null,
    val phase: String? = null,
    val lastTool: String? = null,
    val accumulatedText: String? = null,
    val accumulatedThought: String? = null,
    val error: String? = null,
    val lastSeq: Int = 0,
)

@Serializable
data class WorkspaceDescriptor(
    val id: String = "",
    val name: String = "",
    val path: String = "",
)

@Serializable
data class CloudflaredInfo(
    val installed: Boolean = false,
    val binaryPath: String? = null,
    val version: String? = null,
    val enabled: Boolean = false,
    val running: Boolean = false,
    val mode: String = "quick",
    val protocol: String = "auto",
    val state: String = "disabled",
    val publicUrl: String? = null,
    val customUrl: String? = null,
    val hasToken: Boolean = false,
    val edgeConnected: Boolean = false,
    val connections: Int = 0,
    val startedAt: String? = null,
    val lastError: String? = null,
    val recentLogs: List<String> = emptyList(),
)

@Serializable
data class CloudflaredActionResponse(
    val ok: Boolean = false,
    val cloudflared: CloudflaredInfo = CloudflaredInfo(),
    val error: String? = null,
)

@Serializable
data class TailscalePeer(
    val id: String = "",
    val hostName: String = "",
    val dnsName: String = "",
    val os: String = "",
    val tailscaleIPs: List<String> = emptyList(),
    val online: Boolean = false,
    val active: Boolean = false,
    val isSelf: Boolean = false,
)

@Serializable
data class TailscaleInfo(
    val available: Boolean = false,
    val selfIp: String? = null,
    val selfHostName: String = "",
    val selfDnsName: String = "",
    val backendState: String = "",
    val peers: List<TailscalePeer> = emptyList(),
)

@Serializable
data class AgySettings(
    val model: String? = null,
    val agentMode: String? = null,
    val toolPermission: String? = null,
    val artifactReviewPolicy: String? = null,
    val trustedWorkspaces: List<String> = emptyList(),
)

@Serializable
data class ActiveRunInfo(
    val runId: String = "",
    val conversationId: String? = null,
    val workspace: String = "",
    val startedAt: String = "",
    val title: String = "",
    val model: String? = null,
    val phase: String = "starting",
    val lastTool: String? = null,
    val accumulatedText: String? = null,
    val accumulatedThought: String? = null,
)

@Serializable
data class ActiveRunsResponse(
    val runs: List<ActiveRunInfo> = emptyList(),
)

@Serializable
data class QuotaBucketItem(
    val id: String = "",
    val label: String = "",
    val pool: String = "other",
    val windowType: String = "other",
    val remainingFraction: Double = 1.0,
    val remainingPercent: Double = 100.0,
    val resetTimeMs: Long? = null,
    val resetAtIso: String? = null,
    val lastUpdatedMs: Long? = null,
    val status: String = "unknown",
    val groupName: String = "",
    val modelsDescription: String = "",
    val description: String = "",
)

@Serializable
data class QuotaSummary(
    val available: Boolean = false,
    val accountEmail: String = "",
    val updatedAtMs: Long? = null,
    val fetchedAtMs: Long? = null,
    val source: String = "",
    val isStale: Boolean = false,
    val error: String = "",
    val buckets: List<QuotaBucketItem> = emptyList(),
)

@Serializable
data class ContextCategoryItem(
    val key: String = "",
    val label: String = "",
    val tokens: Int = 0,
    val percent: Double? = null,
)

@Serializable
data class ContextUsageSummary(
    val conversationId: String = "",
    val available: Boolean = false,
    val modelName: String = "",
    val usedTokens: Int = 0,
    val maxTokens: Int = 512_000,
    val usedPercent: Double = 0.0,
    val freeTokens: Int = 512_000,
    val inputTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val outputTokens: Int = 0,
    val thinkingTokens: Int = 0,
    val compactions: Int = 0,
    val source: String = "none",
    val categories: List<ContextCategoryItem> = emptyList(),
)

@Serializable
data class UploadedAttachment(
    val id: String = "",
    val name: String = "",
    val mimeType: String = "application/octet-stream",
    val size: Long = 0,
    val fullPath: String = "",
    val relativePath: String = "",
    val isImage: Boolean = false,
    val workspaceId: String? = null,
)

@Serializable
data class UploadAttachmentResponse(
    val ok: Boolean = false,
    val attachment: UploadedAttachment? = null,
)

data class PendingAttachment(
    val id: String,
    val uriString: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val isImage: Boolean,
)

@Serializable
data class MessageAttachment(
    val name: String = "",
    val mimeType: String = "",
    val size: Long = 0,
    val isImage: Boolean = false,
    val localUri: String? = null,
    val remotePath: String? = null,
)

@Serializable
data class BridgeStatusResponse(
    val machineId: String? = null,
    val deviceId: String? = null,
    val hostName: String = "",
    val agyVersion: String = "",
    val platform: String = "",
    val tailscale: TailscaleInfo = TailscaleInfo(),
    val cloudflared: CloudflaredInfo = CloudflaredInfo(),
    val settings: AgySettings = AgySettings(),
    val workspaces: List<String> = emptyList(),
    val workspaceEntries: List<WorkspaceDescriptor> = emptyList(),
    val activeRuns: List<ActiveRunInfo> = emptyList(),
    val modelCount: Int = 0,
    val quota: QuotaSummary? = null,
)

fun isPlaceholderConversationTitle(raw: String?): Boolean {
    val trimmed = raw?.trim().orEmpty()
    return trimmed.isEmpty() ||
        trimmed.equals("Untitled", ignoreCase = true) ||
        trimmed.equals("Untitled Conversation", ignoreCase = true)
}

@Serializable
data class ConversationSummary(
    val id: String = "",
    val title: String = "",
    val preview: String = "",
    val stepCount: Int = 0,
    val lastModifiedTime: String = "",
    val workspaces: List<String> = emptyList(),
    val status: String = "",
    val notFullyIdle: Boolean = false,
    val projectId: String = "",
) {
    val displayTitle: String
        get() {
            val cleanTitle = title.trim()
            if (!isPlaceholderConversationTitle(cleanTitle)) {
                return cleanTitle
            }
            val cleanPreview = preview
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotBlank() }
                ?.replace(Regex("\\s+"), " ")
                .orEmpty()
            if (!isPlaceholderConversationTitle(cleanPreview)) {
                return if (cleanPreview.length > 48) cleanPreview.take(47) + "…" else cleanPreview
            }
            return "未命名对话"
        }

    val displayPreview: String
        get() {
            val cleanPreview = preview.trim()
            if (cleanPreview.isBlank()) return ""
            return if (cleanPreview.equals(displayTitle, ignoreCase = true)) "" else cleanPreview
        }
}

@Serializable
data class ConversationsResponse(val conversations: List<ConversationSummary> = emptyList())

@Serializable
data class TokenUsage(
    val input: Int = 0,
    val output: Int = 0,
    val cacheRead: Int = 0,
)

@Serializable
data class ChatMessageItem(
    val id: String = "",
    val stepIndex: Int = 0,
    val role: String = "assistant", // user, assistant, tool, system
    val type: String = "",
    val content: String = "",
    val thought: String? = null,
    val toolName: String? = null,
    val toolArgs: String? = null,
    val toolOutput: String? = null,
    val model: String? = null,
    val status: String = "DONE",
    val createdAt: String = "",
    val tokens: TokenUsage? = null,
    val isStreaming: Boolean = false,
    val attachments: List<MessageAttachment> = emptyList(),
)

@Serializable
data class MessagesResponse(
    val conversationId: String = "",
    val messages: List<ChatMessageItem> = emptyList(),
    val hasMore: Boolean = false,
    val nextBeforeStep: Int? = null,
    val totalCount: Int = 0,
)

@Serializable
data class AbortRunResponse(
    val ok: Boolean = false,
)

@Serializable
data class ArtifactItem(
    val name: String = "",
    val relativePath: String = "",
    val size: Long = 0,
    val modifiedAt: String = "",
    val isText: Boolean = true,
)

@Serializable
data class ArtifactsResponse(
    val conversationId: String = "",
    val artifacts: List<ArtifactItem> = emptyList(),
)

@Serializable
data class ArtifactContentResponse(
    val path: String = "",
    val content: String = "",
)

@Serializable
data class ModelItem(
    val id: String = "",
    val label: String = "",
    val family: String = "Other",
)

@Serializable
data class ModelsResponse(val models: List<ModelItem> = emptyList())

@Serializable
data class SlashCommandItem(
    val command: String = "",
    val description: String = "",
    val category: String = "builtin",
)

@Serializable
data class SlashCommandsResponse(val commands: List<SlashCommandItem> = emptyList())

@Serializable
data class SkillItem(
    val name: String = "",
    val description: String = "",
    val source: String = "user",
    val path: String = "",
)

@Serializable
data class SkillsResponse(val skills: List<SkillItem> = emptyList())

@Serializable
data class SkillContentResponse(val name: String = "", val content: String = "")

@Serializable
data class McpServerItem(
    val name: String = "",
    val type: String = "stdio",
    val status: String = "enabled",
    val enabled: Boolean = true,
    val target: String = "",
)

@Serializable
data class McpResponse(val servers: List<McpServerItem> = emptyList())

@Serializable
data class PluginItem(
    val name: String = "",
    val enabled: Boolean = true,
    val version: String = "",
    val components: String = "",
)

@Serializable
data class PluginsResponse(val plugins: List<PluginItem> = emptyList())

@Serializable
data class FileEntry(
    val name: String = "",
    val relativePath: String = "",
    val isDirectory: Boolean = false,
    val size: Long = 0,
    val modifiedAt: String = "",
    val mimeType: String = "",
    val extension: String = "",
    val category: String = "",
)

@Serializable
data class WorkspaceFilesResponse(
    val workspace: String = "",
    val path: String = "",
    val entries: List<FileEntry> = emptyList(),
)

@Serializable
data class FileInfoResponse(
    val name: String = "",
    val path: String = "",
    val size: Long = 0,
    val modifiedAt: String = "",
    val mimeType: String = "",
    val extension: String = "",
    val category: String = "",
    val isBinary: Boolean = false,
)

@Serializable
data class FileContentResponse(
    val name: String = "",
    val path: String = "",
    val content: String = "",
    val truncated: Boolean = false,
    val size: Long = 0,
    val modifiedAt: String = "",
    val mimeType: String = "",
    val extension: String = "",
    val category: String = "",
    val isBinary: Boolean = false,
)

enum class FileDownloadStatus { DOWNLOADING, COMPLETED, FAILED, CANCELLED }

data class FileDownloadItem(
    val id: String,
    val workspace: String,
    val relativePath: String,
    val fileName: String,
    val mimeType: String,
    val totalBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val status: FileDownloadStatus = FileDownloadStatus.DOWNLOADING,
    val savedUriString: String? = null,
    val savedDisplayPath: String? = null,
    val error: String? = null,
) {
    val progress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

data class WorkspaceFilePreview(
    val workspace: String,
    val entry: FileEntry,
    val info: FileInfoResponse? = null,
    val textContent: String? = null,
    val truncated: Boolean = false,
    val localFilePath: String? = null,
    val hexPreviewBytes: ByteArray? = null,
    val isLoading: Boolean = true,
    val downloadProgress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = entry.size,
    val needsManualLoad: Boolean = false,
    val error: String? = null,
    val targetStartLine: Int? = null,
    val targetEndLine: Int? = null,
) {
    val displayName: String get() = info?.name?.ifBlank { entry.name } ?: entry.name
    val resolvedMimeType: String get() = info?.mimeType?.ifBlank { entry.mimeType } ?: entry.mimeType
    val resolvedCategory: String get() = info?.category?.ifBlank { entry.category } ?: entry.category
    val resolvedSize: Long get() = info?.size ?: entry.size
    val resolvedModifiedAt: String get() = info?.modifiedAt?.ifBlank { entry.modifiedAt } ?: entry.modifiedAt

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WorkspaceFilePreview) return false
        return workspace == other.workspace &&
            entry == other.entry &&
            info == other.info &&
            textContent == other.textContent &&
            truncated == other.truncated &&
            localFilePath == other.localFilePath &&
            hexPreviewBytes.contentEquals(other.hexPreviewBytes) &&
            isLoading == other.isLoading &&
            downloadProgress == other.downloadProgress &&
            downloadedBytes == other.downloadedBytes &&
            totalBytes == other.totalBytes &&
            needsManualLoad == other.needsManualLoad &&
            error == other.error &&
            targetStartLine == other.targetStartLine &&
            targetEndLine == other.targetEndLine
    }

    override fun hashCode(): Int {
        var result = workspace.hashCode()
        result = 31 * result + entry.hashCode()
        result = 31 * result + (info?.hashCode() ?: 0)
        result = 31 * result + (textContent?.hashCode() ?: 0)
        result = 31 * result + truncated.hashCode()
        result = 31 * result + (localFilePath?.hashCode() ?: 0)
        result = 31 * result + (hexPreviewBytes?.contentHashCode() ?: 0)
        result = 31 * result + isLoading.hashCode()
        result = 31 * result + downloadProgress.hashCode()
        result = 31 * result + downloadedBytes.hashCode()
        result = 31 * result + totalBytes.hashCode()
        result = 31 * result + needsManualLoad.hashCode()
        result = 31 * result + (error?.hashCode() ?: 0)
        result = 31 * result + (targetStartLine ?: 0)
        result = 31 * result + (targetEndLine ?: 0)
        return result
    }
}

@Serializable
data class HostDirectoryEntry(
    val name: String = "",
    val fullPath: String = "",
    val isDrive: Boolean = false,
    val isTrusted: Boolean = false,
)

@Serializable
data class HostShortcut(
    val label: String = "",
    val path: String = "",
)

@Serializable
data class HostDirectoryBrowseResponse(
    val currentPath: String = "",
    val parentPath: String? = null,
    val isRootView: Boolean = true,
    val currentIsTrusted: Boolean = false,
    val shortcuts: List<HostShortcut> = emptyList(),
    val entries: List<HostDirectoryEntry> = emptyList(),
)

@Serializable
data class CreateHostDirResponse(
    val ok: Boolean = false,
    val path: String = "",
    val name: String = "",
)

@Serializable
data class TrustWorkspaceResponse(
    val ok: Boolean = false,
    val workspace: String = "",
    val alreadyTrusted: Boolean = false,
    val workspaces: List<String> = emptyList(),
)

@Serializable
data class GitChange(
    val status: String = "",
    val path: String = "",
)

@Serializable
data class GitCommitSummary(
    val hash: String = "",
    val subject: String = "",
    val relativeTime: String = "",
    val author: String = "",
)

@Serializable
data class GitOverview(
    val isRepo: Boolean = false,
    val branch: String = "",
    val changes: List<GitChange> = emptyList(),
    val diff: String = "",
    val diffTruncated: Boolean = false,
    val diffError: String? = null,
    val recentCommits: List<GitCommitSummary> = emptyList(),
)

@Serializable
data class TerminalOutputResponse(
    val stdout: String = "",
    val stderr: String = "",
    val exitCode: Int = 0,
    val durationMs: Long = 0,
)

@Serializable
data class StreamUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val thinkingTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val totalTokens: Int = 0,
)

@Serializable
data class StreamEvent(
    val type: String = "",
    val runId: String = "",
    val seq: Int? = null,
    val accepted: Boolean? = null,
    val deduplicated: Boolean? = null,
    val conversationId: String? = null,
    val stepIndex: Int? = null,
    val stepType: String? = null,
    val state: String? = null,
    val text: String? = null,
    val thought: String? = null,
    val toolName: String? = null,
    val toolArgs: String? = null,
    val model: String? = null,
    val cwd: String? = null,
    val durationSeconds: Double? = null,
    val usage: StreamUsage? = null,
    val error: String? = null,
    val ts: Long? = null,
    val timestamp: String? = null,
    val activeRuns: List<ActiveRunInfo>? = null,
)

package com.antigravity.remote.data

import kotlinx.serialization.Serializable

@Serializable
data class HostProfile(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 18765,
    val token: String,
    val lastConnectedAt: Long = System.currentTimeMillis(),
) {
    val baseUrl: String get() = "http://$host:$port"
    val wsUrl: String get() = "ws://$host:$port/ws"
}

@Serializable
data class QrPairPayload(
    val v: Int = 1,
    val host: String,
    val port: Int = 18765,
    val token: String,
    val name: String = "Antigravity PC",
)

@Serializable
data class PairExchangeRequest(val code: String)

@Serializable
data class PairExchangeResponse(
    val ok: Boolean = false,
    val token: String = "",
    val hostName: String = "",
    val tailscaleIp: String? = null,
    val port: Int = 18765,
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
)

@Serializable
data class QuotaSummary(
    val available: Boolean = false,
    val accountEmail: String = "",
    val updatedAtMs: Long? = null,
    val fetchedAtMs: Long? = null,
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
    val hostName: String = "",
    val agyVersion: String = "",
    val platform: String = "",
    val tailscale: TailscaleInfo = TailscaleInfo(),
    val settings: AgySettings = AgySettings(),
    val workspaces: List<String> = emptyList(),
    val activeRuns: List<ActiveRunInfo> = emptyList(),
    val modelCount: Int = 0,
    val quota: QuotaSummary? = null,
)

@Serializable
data class ConversationSummary(
    val id: String = "",
    val title: String = "Untitled",
    val preview: String = "",
    val stepCount: Int = 0,
    val lastModifiedTime: String = "",
    val workspaces: List<String> = emptyList(),
    val status: String = "",
    val notFullyIdle: Boolean = false,
    val projectId: String = "",
)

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
)

@Serializable
data class WorkspaceFilesResponse(
    val workspace: String = "",
    val path: String = "",
    val entries: List<FileEntry> = emptyList(),
)

@Serializable
data class FileContentResponse(
    val path: String = "",
    val content: String = "",
    val truncated: Boolean = false,
    val size: Long = 0,
)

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
data class GitOverview(
    val isRepo: Boolean = false,
    val branch: String = "",
    val changes: List<GitChange> = emptyList(),
    val diff: String = "",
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
    val activeRuns: List<ActiveRunInfo> = emptyList(),
)

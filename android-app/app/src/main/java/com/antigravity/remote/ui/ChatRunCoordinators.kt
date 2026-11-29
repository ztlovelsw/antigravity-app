package com.antigravity.remote.ui

import com.antigravity.remote.data.ActiveRunInfo
import com.antigravity.remote.data.ChatMessageItem
import com.antigravity.remote.data.FileDownloadItem
import com.antigravity.remote.data.FileDownloadStatus
import com.antigravity.remote.data.MessagesResponse
import com.antigravity.remote.data.RunStatusResponse
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

internal const val INITIAL_MESSAGE_PAGE_LIMIT = 80

/**
 * Determines whether a run event ("init" or "result") owns the currently open chat screen
 * and is therefore allowed to assign/retarget [currentConvId].
 */
internal fun shouldRetargetOpenConversation(
    activeRunId: String?,
    currentConvId: String?,
    messages: List<ChatMessageItem>,
    eventRunId: String,
    eventConvId: String?,
): Boolean {
    if (eventRunId.isBlank() || eventConvId.isNullOrBlank()) return false
    val ownsRun = activeRunId == eventRunId || messages.any { it.id == "stream-$eventRunId" }
    if (!ownsRun) return false
    return currentConvId == null || currentConvId == eventConvId
}

/**
 * Determines whether an incoming tool_step event belongs to the currently visible chat screen.
 * Background runs for other conversations must never append tool cards into the open chat.
 */
internal fun shouldApplyToolStepToVisibleChat(
    activeRunId: String?,
    currentConvId: String?,
    messages: List<ChatMessageItem>,
    eventRunId: String,
    eventConvId: String?,
): Boolean {
    if (eventRunId.isBlank()) return false
    val ownsRun = activeRunId == eventRunId || messages.any { it.id == "stream-$eventRunId" }
    if (!ownsRun) return false
    if (currentConvId != null && !eventConvId.isNullOrBlank() && currentConvId != eventConvId) {
        return false
    }
    return true
}

/**
 * Resolves the run bound to a specific conversation from the global active runs list.
 */
internal fun bindVisibleChatRun(
    activeRuns: List<ActiveRunInfo>,
    conversationId: String?,
): ActiveRunInfo? =
    conversationId?.takeIf { it.isNotBlank() }?.let { cid ->
        activeRuns.firstOrNull { it.conversationId == cid }
    }

/**
 * Guards asynchronous artifact/context updates so background or superseded completions
 * never overwrite artifacts of a different active conversation.
 */
internal fun shouldApplyConversationArtifacts(
    currentConvId: String?,
    targetConvId: String?,
): Boolean = !targetConvId.isNullOrBlank() && currentConvId == targetConvId

/**
 * Determines whether a locally active run missing from a remote active-run snapshot may be
 * treated as finished, or if it was acknowledged AFTER that snapshot was initiated.
 */
internal fun shouldTreatMissingRunAsFinished(
    runAckGen: Long?,
    statusSnapshotAckGen: Long,
): Boolean = (runAckGen ?: 0L) <= statusSnapshotAckGen

/**
 * Guards run status reconciliation after a suspending fetchRunStatus call so navigating
 * to another conversation or changing visible chat bindings never overwrites the new screen.
 */
internal fun shouldApplyReconciledRunOutcome(
    expectedViewGen: Long,
    currentViewGen: Long,
    expectedConvId: String?,
    currentConvId: String?,
    expectedRunId: String,
    currentVisibleRunId: String?,
): Boolean =
    currentViewGen == expectedViewGen &&
        currentConvId == expectedConvId &&
        currentVisibleRunId == expectedRunId

internal enum class AuthoritativeAbortResolution {
    CONFIRMED_ABORTED,
    ALREADY_FINISHED,
    STILL_RUNNING,
    SYNC_FAILED,
}

/**
 * Maps an authoritative `/api/runs/:runId` response (or `null` on network/HTTP error) into a
 * reconciliation outcome. Network/HTTP errors (`null`) must never be treated as abort success.
 */
internal fun resolveAbortReconciliation(
    runStatus: RunStatusResponse?,
): AuthoritativeAbortResolution {
    val normalized = runStatus?.status?.trim()?.lowercase()
        ?: return AuthoritativeAbortResolution.SYNC_FAILED
    return when (normalized) {
        "aborted", "cancelled" -> AuthoritativeAbortResolution.CONFIRMED_ABORTED
        "running", "active" -> AuthoritativeAbortResolution.STILL_RUNNING
        else -> AuthoritativeAbortResolution.ALREADY_FINISHED
    }
}

internal data class PollingRunDiffResult(
    val completedRunsToNotify: List<ActiveRunInfo>,
    val abortingRunsToReconcile: List<ActiveRunInfo>,
)

/**
 * Splits disappeared runs from lightweight polling into normally completed runs vs runs currently
 * in [abortingRunIds], which must never prematurely fire a "completed" notification.
 */
internal fun classifyDisappearedActiveRuns(
    prevRuns: List<ActiveRunInfo>,
    nextRuns: List<ActiveRunInfo>,
    handledTerminalRunIds: Set<String>,
    abortingRunIds: Set<String>,
    suppressedRunIds: Set<String> = emptySet(),
): PollingRunDiffResult {
    val nextRunIds = nextRuns.mapTo(mutableSetOf()) { it.runId }
    val completed = mutableListOf<ActiveRunInfo>()
    val aborting = mutableListOf<ActiveRunInfo>()
    for (oldRun in prevRuns) {
        if (oldRun.runId !in nextRunIds &&
            oldRun.runId !in handledTerminalRunIds &&
            oldRun.runId !in suppressedRunIds
        ) {
            if (oldRun.runId in abortingRunIds) {
                aborting.add(oldRun)
            } else {
                completed.add(oldRun)
            }
        }
    }
    return PollingRunDiffResult(
        completedRunsToNotify = completed,
        abortingRunsToReconcile = aborting,
    )
}

/**
 * Prepends an older page of messages while preserving order and avoiding duplicates.
 */
internal fun mergeOlderMessages(
    older: List<ChatMessageItem>,
    current: List<ChatMessageItem>,
): List<ChatMessageItem> {
    if (older.isEmpty()) return current
    val existingIds = current.mapTo(HashSet(current.size)) { it.id }
    val uniqueOlder = older.filterNot { it.id in existingIds }
    return if (uniqueOlder.isEmpty()) current else uniqueOlder + current
}

internal data class MergedTranscriptPage(
    val messages: List<ChatMessageItem>,
    val hasMore: Boolean,
    val nextBeforeStep: Int?,
)

/**
 * Merges a refreshed newest page with already-loaded older transcript history so foreground
 * refresh never truncates loaded history back to 80 rows or drifts the older pagination cursor.
 */
internal fun mergeRefreshedLatestPage(
    existingMessages: List<ChatMessageItem>,
    existingHasMore: Boolean,
    existingNextBeforeStep: Int?,
    latestPage: MessagesResponse,
): MergedTranscriptPage {
    val latestMessages = latestPage.messages
    if (latestMessages.isEmpty() || !latestPage.hasMore) {
        return MergedTranscriptPage(
            messages = latestMessages,
            hasMore = latestPage.hasMore,
            nextBeforeStep = latestPage.nextBeforeStep,
        )
    }

    val persistedExisting = existingMessages.filter { msg ->
        !msg.id.startsWith("stream-") &&
            !msg.id.startsWith("local-u-") &&
            !msg.id.startsWith("tool-")
    }
    if (persistedExisting.isEmpty()) {
        return MergedTranscriptPage(
            messages = latestMessages,
            hasMore = latestPage.hasMore,
            nextBeforeStep = latestPage.nextBeforeStep,
        )
    }

    val latestMinStep = latestMessages.minOf { it.stepIndex }
    val latestIds = latestMessages.mapTo(HashSet(latestMessages.size)) { it.id }
    val latestSteps = latestMessages.mapTo(HashSet(latestMessages.size)) { it.stepIndex }
    val existingMaxStep = persistedExisting.maxOf { it.stepIndex }
    val overlapsOrContiguous = persistedExisting.any { it.id in latestIds || it.stepIndex in latestSteps } ||
        latestMinStep <= existingMaxStep + 1
    if (!overlapsOrContiguous) {
        // More than one full page arrived while away: reset to the refreshed latest page + cursor
        // so backward pagination recovers all intermediate messages without a permanent gap.
        return MergedTranscriptPage(
            messages = latestMessages,
            hasMore = latestPage.hasMore,
            nextBeforeStep = latestPage.nextBeforeStep,
        )
    }

    val keptOlder = persistedExisting.filter { msg ->
        msg.stepIndex < latestMinStep && msg.id !in latestIds
    }
    if (keptOlder.isEmpty()) {
        return MergedTranscriptPage(
            messages = latestMessages,
            hasMore = latestPage.hasMore,
            nextBeforeStep = latestPage.nextBeforeStep,
        )
    }

    val preservedNextBefore = existingNextBeforeStep?.let { existingCursor ->
        val latestCursor = latestPage.nextBeforeStep
        if (latestCursor != null) minOf(existingCursor, latestCursor) else existingCursor
    }
    return MergedTranscriptPage(
        messages = keptOlder + latestMessages,
        hasMore = existingHasMore,
        nextBeforeStep = if (existingHasMore) preservedNextBefore else null,
    )
}

/**
 * Validates that an older-page transcript response still matches the current conversation,
 * view generation, and expected cursor before merging.
 */
internal fun shouldAcceptOlderPageResponse(
    currentConvId: String?,
    expectedConvId: String,
    currentViewGen: Long,
    expectedViewGen: Long,
    currentBeforeStep: Int?,
    expectedBeforeStep: Int,
): Boolean =
    currentConvId == expectedConvId &&
        currentViewGen == expectedViewGen &&
        currentBeforeStep == expectedBeforeStep

/**
 * Computes the LazyColumn bottom scroll target index accounting for the optional leading
 * "load older messages" item, message display entries, and trailing bottom spacer.
 */
internal fun computeBottomScrollTargetIndex(
    totalLayoutItems: Int,
    displayEntryCount: Int,
    hasMoreMessages: Boolean,
): Int {
    if (displayEntryCount <= 0) return 0
    if (totalLayoutItems > 0) return totalLayoutItems - 1
    return (if (hasMoreMessages) 1 else 0) + displayEntryCount
}

internal data class PrependEntryDescriptor(
    val key: String,
    val messageIds: List<String>,
)

/**
 * Computes the adjusted (index, offset) when older items are prepended using the captured
 * top visible [anchorMessageId] (fallback [anchorKey]). Handles both added entries and
 * prepends that extend a leading ToolGroup (changing its key while keeping entry count flat).
 * Returns null if Compose LazyColumn already kept the anchor entry as the top visible item.
 */
internal fun computePrependScrollTarget(
    prevEntries: List<PrependEntryDescriptor>,
    newEntries: List<PrependEntryDescriptor>,
    newHasMore: Boolean,
    anchorMessageId: String?,
    anchorOffset: Int,
    currentTopVisibleKey: String?,
    anchorEntryExpanded: Boolean = false,
    measuredHeightDeltaPx: Int = 0,
): Pair<Int, Int>? {
    if (prevEntries.isEmpty() || newEntries.isEmpty()) return null
    val prevFirstMessageId = prevEntries.first().messageIds.firstOrNull() ?: return null
    val prevFirstEntryInNew = newEntries.indexOfFirst { prevFirstMessageId in it.messageIds }
    if (prevFirstEntryInNew < 0) return null

    val addedBeforePrevFirstInsideEntry = if (prevFirstEntryInNew == 0) {
        newEntries[0].messageIds.indexOf(prevFirstMessageId)
    } else {
        0
    }
    val prependedBeforeFirst = prevFirstEntryInNew > 0 || addedBeforePrevFirstInsideEntry > 0
    if (!prependedBeforeFirst) return null

    val resolvedAnchorMsgId = anchorMessageId
        ?.takeIf { id -> newEntries.any { id in it.messageIds } }
        ?: prevFirstMessageId
    val anchorEntryIndex = newEntries.indexOfFirst { resolvedAnchorMsgId in it.messageIds }
    if (anchorEntryIndex < 0) return null

    val anchorEntry = newEntries[anchorEntryIndex]
    val prevAnchorEntry = prevEntries.firstOrNull { resolvedAnchorMsgId in it.messageIds }
    val addedBeforeAnchorInsideEntry = if (prevAnchorEntry != null) {
        val oldPos = prevAnchorEntry.messageIds.indexOf(resolvedAnchorMsgId).coerceAtLeast(0)
        val newPos = anchorEntry.messageIds.indexOf(resolvedAnchorMsgId).coerceAtLeast(0)
        (newPos - oldPos).coerceAtLeast(0)
    } else {
        0
    }

    val needsInternalOffsetShift = addedBeforeAnchorInsideEntry > 0 && anchorEntryExpanded
    if (!needsInternalOffsetShift && currentTopVisibleKey == anchorEntry.key) return null

    val adjustedOffset = if (needsInternalOffsetShift) {
        anchorOffset.coerceAtLeast(0) + measuredHeightDeltaPx.coerceAtLeast(0)
    } else {
        anchorOffset.coerceAtLeast(0)
    }
    val newHeaderCount = if (newHasMore) 1 else 0
    return (newHeaderCount + anchorEntryIndex) to adjustedOffset
}

internal data class StreamScrollSignal(
    val convId: String?,
    val itemCount: Int,
    val tailKey: String?,
    val nearBottom: Boolean,
    val isStreaming: Boolean,
    val suppressForPrepend: Boolean,
    val prependEpoch: Long = 0L,
)

/**
 * Decides whether the chat LazyColumn should auto-scroll to bottom on a stream/message update.
 * Prepending older messages changes itemCount, hasMoreMessages, and advances [nextPrependEpoch]
 * (surviving Flow.conflate() drops during streaming delay), so auto-scroll never overrides
 * prepend anchor restoration.
 */
internal fun shouldAutoScrollToBottom(
    prevConvId: String?,
    nextConvId: String?,
    prevTailKey: String?,
    nextTailKey: String?,
    itemCount: Int,
    nearBottom: Boolean,
    suppressForPrepend: Boolean,
    prevPrependEpoch: Long = 0L,
    nextPrependEpoch: Long = 0L,
): Boolean {
    if (itemCount <= 0 || nextTailKey == null || suppressForPrepend) return false
    // Switching to (or opening) a conversation must always jump to the latest message,
    // even if a long transcript starts laid out at index 0 (nearBottom == false).
    if (prevConvId != nextConvId) return true
    if (!nearBottom) return false
    if (nextPrependEpoch != prevPrependEpoch) return false
    return nextTailKey != prevTailKey
}

/**
 * Production auto-scroll collector shared by ChatScreen and unit tests.
 * Uses [StreamScrollSignal.prependEpoch] so even when [conflate] drops intermediate suppressed
 * emissions during the streaming [streamThrottleMs] delay, the first post-prepend unsuppressed
 * emission absorbs the tail key without scrolling to the bottom.
 */
internal suspend fun collectAutoScrollSignals(
    signals: Flow<StreamScrollSignal>,
    streamThrottleMs: Long = 80L,
    initialConvId: String? = null,
    initialTailKey: String? = null,
    onStateCommitted: (convId: String?, tailKey: String?) -> Unit = { _, _ -> },
    onScrollToBottom: suspend (signal: StreamScrollSignal, isConversationSwitch: Boolean) -> Unit,
) {
    var lastConvId: String? = initialConvId
    var lastTailKey: String? = initialTailKey
    var lastPrependEpoch = 0L
    signals
        .distinctUntilChanged()
        .conflate()
        .collect { signal ->
            if (signal.itemCount <= 0 || signal.tailKey == null) {
                // Messages were cleared (e.g. loading a newly opened conversation or starting new chat).
                // Reset tracked conversation so the first loaded batch triggers scroll-to-bottom.
                if (signal.convId != lastConvId || lastTailKey != null) {
                    lastConvId = null
                    lastTailKey = null
                    onStateCommitted(null, null)
                }
                lastPrependEpoch = signal.prependEpoch
                return@collect
            }
            val isConversationSwitch = lastConvId != signal.convId
            val shouldScroll = shouldAutoScrollToBottom(
                prevConvId = lastConvId,
                nextConvId = signal.convId,
                prevTailKey = lastTailKey,
                nextTailKey = signal.tailKey,
                itemCount = signal.itemCount,
                nearBottom = signal.nearBottom,
                suppressForPrepend = signal.suppressForPrepend,
                prevPrependEpoch = lastPrependEpoch,
                nextPrependEpoch = signal.prependEpoch,
            )
            lastConvId = signal.convId
            lastTailKey = signal.tailKey
            lastPrependEpoch = signal.prependEpoch
            onStateCommitted(lastConvId, lastTailKey)
            if (shouldScroll) {
                onScrollToBottom(signal, isConversationSwitch)
                if (signal.isStreaming && streamThrottleMs > 0L) {
                    delay(streamThrottleMs)
                }
            }
        }
}

/**
 * Two-phase prepend anchor helper:
 * 1. Scrolls the anchor entry into the LazyColumn's composed/measured range first so an older
 *    page that pushed an expanded ToolGroup off-screen cannot starve height measurement.
 * 2. When an expanded anchor entry grew internally, awaits its post-scroll measured height and
 *    applies the exact height delta offset.
 */
internal suspend fun applyPrependScrollWithMeasurement(
    prevEntries: List<PrependEntryDescriptor>,
    newEntries: List<PrependEntryDescriptor>,
    newHasMore: Boolean,
    anchorMessageId: String?,
    anchorOffset: Int,
    currentTopVisibleKey: String?,
    anchorEntryExpanded: Boolean,
    oldAnchorHeightPx: Int,
    scrollToIndexAndOffset: suspend (index: Int, offset: Int) -> Unit,
    awaitUpdatedHeightPx: suspend (anchorKey: String, minHeightExclusive: Int) -> Int?,
): Pair<Int, Int>? {
    val initialTarget = computePrependScrollTarget(
        prevEntries = prevEntries,
        newEntries = newEntries,
        newHasMore = newHasMore,
        anchorMessageId = anchorMessageId,
        anchorOffset = anchorOffset,
        currentTopVisibleKey = currentTopVisibleKey,
        anchorEntryExpanded = anchorEntryExpanded,
        measuredHeightDeltaPx = 0,
    ) ?: return null

    // Phase 1: bring the anchor entry into the LazyColumn viewport so Compose composes & measures it.
    scrollToIndexAndOffset(initialTarget.first, initialTarget.second)

    val anchorEntry = anchorMessageId?.let { id -> newEntries.firstOrNull { id in it.messageIds } }
    val prevAnchorEntry = anchorMessageId?.let { id -> prevEntries.firstOrNull { id in it.messageIds } }
    val grewInternally = anchorEntry != null &&
        prevAnchorEntry != null &&
        anchorEntryExpanded &&
        oldAnchorHeightPx > 0 &&
        anchorEntry.messageIds.indexOf(anchorMessageId) >
            prevAnchorEntry.messageIds.indexOf(anchorMessageId).coerceAtLeast(0)

    if (!grewInternally) return initialTarget

    // Phase 2: now that the expanded merged ToolGroup is on-screen, observe its real measured height.
    val updatedHeightPx = awaitUpdatedHeightPx(anchorEntry.key, oldAnchorHeightPx) ?: oldAnchorHeightPx
    val deltaPx = (updatedHeightPx - oldAnchorHeightPx).coerceAtLeast(0)
    if (deltaPx <= 0) return initialTarget

    val adjustedTarget = computePrependScrollTarget(
        prevEntries = prevEntries,
        newEntries = newEntries,
        newHasMore = newHasMore,
        anchorMessageId = anchorMessageId,
        anchorOffset = anchorOffset,
        currentTopVisibleKey = currentTopVisibleKey,
        anchorEntryExpanded = true,
        measuredHeightDeltaPx = deltaPx,
    ) ?: (initialTarget.first to (anchorOffset.coerceAtLeast(0) + deltaPx))

    scrollToIndexAndOffset(adjustedTarget.first, adjustedTarget.second)
    return adjustedTarget
}

internal sealed interface AbortOutcome {
    data class ConfirmedAborted(val runStatus: String = "ABORTED") : AbortOutcome
    data class AlreadyFinished(val status: String) : AbortOutcome
    data class Failed(val reason: String) : AbortOutcome
}

/**
 * Coordinates run abort confirmation over WebSocket + HTTP fallback + status reconciliation,
 * preventing premature client-side completion before the bridge confirms the abort.
 */
internal suspend fun confirmRunAbort(
    runId: String,
    ackTimeoutMs: Long = 2_500L,
    prepareAbortAck: ((String) -> Unit)? = null,
    sendAbortWs: (String) -> Boolean,
    awaitAbortAck: suspend (String, Long) -> Boolean?,
    sendAbortHttp: suspend (String) -> Result<Boolean>,
    fetchRunStatus: suspend (String) -> Result<RunStatusResponse>,
): AbortOutcome {
    prepareAbortAck?.invoke(runId)
    val wsSent = sendAbortWs(runId)
    if (wsSent) {
        val ackAccepted = awaitAbortAck(runId, ackTimeoutMs)
        if (ackAccepted == true) {
            return AbortOutcome.ConfirmedAborted()
        }
        if (ackAccepted == false) {
            val status = fetchRunStatus(runId).getOrNull()?.status
            if (status != null && status != "running") {
                return if (status == "aborted") {
                    AbortOutcome.ConfirmedAborted()
                } else {
                    AbortOutcome.AlreadyFinished(status)
                }
            }
        }
    }

    // WS failed to send, timed out waiting for abort_ack, or returned non-accepted while still running:
    // fall back to HTTP abort endpoint and reconcile actual run status.
    val httpRes = sendAbortHttp(runId)
    val httpAccepted = httpRes.getOrNull() == true
    val statusRes = fetchRunStatus(runId).getOrNull()
    val status = statusRes?.status

    return when {
        httpAccepted -> AbortOutcome.ConfirmedAborted()
        status == "aborted" -> AbortOutcome.ConfirmedAborted()
        status == "completed" || status == "error" -> AbortOutcome.AlreadyFinished(status)
        status == "running" -> AbortOutcome.Failed("PC 端未能停止该任务，仍在运行中")
        httpRes.isFailure -> AbortOutcome.Failed(httpRes.exceptionOrNull()?.message ?: "停止任务请求失败")
        else -> AbortOutcome.Failed("任务已不在运行或无法确认停止状态")
    }
}

/**
 * Coordinates active file-download tokens and state transitions so cancelled downloads never
 * regress back to DOWNLOADING/COMPLETED/FAILED from late progress or completion callbacks.
 */
internal class FileDownloadStateCoordinator {
    private val activeTokens = ConcurrentHashMap<String, String>()

    fun beginDownload(
        currentDownloads: Map<String, FileDownloadItem>,
        item: FileDownloadItem,
        token: String,
    ): Pair<Map<String, FileDownloadItem>, FileDownloadItem> {
        activeTokens[item.id] = token
        return (currentDownloads + (item.id to item)) to item
    }

    fun isActiveToken(downloadId: String, token: String): Boolean =
        activeTokens[downloadId] == token

    fun applyProgress(
        currentDownloads: Map<String, FileDownloadItem>,
        currentBanner: FileDownloadItem?,
        downloadId: String,
        token: String,
        fallbackItem: FileDownloadItem,
        downloadedBytes: Long,
        totalBytes: Long,
    ): Pair<Map<String, FileDownloadItem>, FileDownloadItem?>? {
        if (!isActiveToken(downloadId, token)) return null
        val existing = currentDownloads[downloadId] ?: fallbackItem
        if (existing.status == FileDownloadStatus.CANCELLED) return null
        val updated = existing.copy(
            downloadedBytes = downloadedBytes,
            totalBytes = totalBytes,
            status = FileDownloadStatus.DOWNLOADING,
        )
        return (currentDownloads + (downloadId to updated)) to
            (if (currentBanner?.id == downloadId) updated else currentBanner)
    }

    fun applyCompleted(
        currentDownloads: Map<String, FileDownloadItem>,
        downloadId: String,
        token: String,
        completedItem: FileDownloadItem,
    ): Pair<Map<String, FileDownloadItem>, FileDownloadItem>? {
        if (!isActiveToken(downloadId, token)) return null
        if (currentDownloads[downloadId]?.status == FileDownloadStatus.CANCELLED) return null
        return (currentDownloads + (downloadId to completedItem)) to completedItem
    }

    fun applyFailed(
        currentDownloads: Map<String, FileDownloadItem>,
        downloadId: String,
        token: String,
        failedItem: FileDownloadItem,
    ): Pair<Map<String, FileDownloadItem>, FileDownloadItem>? {
        if (!isActiveToken(downloadId, token)) return null
        if (currentDownloads[downloadId]?.status == FileDownloadStatus.CANCELLED) return null
        return (currentDownloads + (downloadId to failedItem)) to failedItem
    }

    fun cancelDownload(
        currentDownloads: Map<String, FileDownloadItem>,
        currentBanner: FileDownloadItem?,
        downloadId: String,
    ): Pair<Map<String, FileDownloadItem>, FileDownloadItem?> {
        activeTokens.remove(downloadId)
        val existing = currentDownloads[downloadId]
        val updated = existing?.copy(status = FileDownloadStatus.CANCELLED)
        return (if (updated != null) currentDownloads + (downloadId to updated) else currentDownloads) to
            (if (currentBanner?.id == downloadId) null else currentBanner)
    }

    fun finishDownloadToken(downloadId: String, token: String): Boolean =
        activeTokens.remove(downloadId, token)
}

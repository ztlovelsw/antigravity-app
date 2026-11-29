package com.antigravity.remote.ui

import com.antigravity.remote.data.ActiveRunInfo
import com.antigravity.remote.data.ChatMessageItem
import com.antigravity.remote.data.MessagesResponse
import com.antigravity.remote.data.ModelItem
import com.antigravity.remote.data.RunStatusResponse
import com.antigravity.remote.ui.components.MarkdownBlockLruCache
import com.antigravity.remote.ui.components.getCachedMarkdownBlocks
import com.antigravity.remote.ui.components.resolveModelVariantForEffort
import com.antigravity.remote.ui.components.resolveSupportedEffortsForModel
import com.antigravity.remote.ui.screens.ChatDisplayEntry
import com.antigravity.remote.ui.screens.IncrementalMessageGrouper
import com.antigravity.remote.ui.screens.extractToolArgSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCoordinatorsAndPerformanceTest {

    @Test
    fun `P1-06 background run result does not retarget active conversation`() {
        val streamMsg = ChatMessageItem(id = "stream-run-open", role = "assistant", isStreaming = true)

        // Background run finishing for conv-bg while user has conv-open open
        assertFalse(
            shouldRetargetOpenConversation(
                activeRunId = "run-open",
                currentConvId = "conv-open",
                messages = listOf(streamMsg),
                eventRunId = "run-bg",
                eventConvId = "conv-bg",
            ),
        )

        // Background run finishing while user is on an idle new chat (no activeRunId)
        assertFalse(
            shouldRetargetOpenConversation(
                activeRunId = null,
                currentConvId = null,
                messages = emptyList(),
                eventRunId = "run-bg",
                eventConvId = "conv-bg",
            ),
        )

        // New chat started from open screen receives its initial conversationId
        assertTrue(
            shouldRetargetOpenConversation(
                activeRunId = "run-open",
                currentConvId = null,
                messages = listOf(streamMsg),
                eventRunId = "run-open",
                eventConvId = "conv-new",
            ),
        )

        // Artifact guard prevents stale background artifacts overwriting open conversation
        assertFalse(shouldApplyConversationArtifacts(currentConvId = "conv-open", targetConvId = "conv-bg"))
        assertTrue(shouldApplyConversationArtifacts(currentConvId = "conv-open", targetConvId = "conv-open"))

        // Tool step guard prevents background run A from appending tool_step into visible conversation B
        assertFalse(
            shouldApplyToolStepToVisibleChat(
                activeRunId = "run-B",
                currentConvId = "conv-B",
                messages = listOf(ChatMessageItem(id = "stream-run-B", role = "assistant", isStreaming = true)),
                eventRunId = "run-A",
                eventConvId = "conv-A",
            ),
        )
        assertTrue(
            shouldApplyToolStepToVisibleChat(
                activeRunId = "run-B",
                currentConvId = "conv-B",
                messages = listOf(ChatMessageItem(id = "stream-run-B", role = "assistant", isStreaming = true)),
                eventRunId = "run-B",
                eventConvId = "conv-B",
            ),
        )

        // Visible chat run binding selects only the target conversation's run (or null if none)
        val runs = listOf(
            ActiveRunInfo(runId = "run-A", conversationId = "conv-A"),
            ActiveRunInfo(runId = "run-C", conversationId = "conv-C"),
        )
        assertEquals("run-A", bindVisibleChatRun(runs, "conv-A")?.runId)
        assertNull(bindVisibleChatRun(runs, "conv-B"))

        // Switching conversations while fetchRunStatus is awaiting blocks overwriting currentConversationId or visibleChatRunId
        assertTrue(
            shouldApplyReconciledRunOutcome(
                expectedViewGen = 10L,
                currentViewGen = 10L,
                expectedConvId = "conv-A",
                currentConvId = "conv-A",
                expectedRunId = "run-A",
                currentVisibleRunId = "run-A",
            ),
        )
        assertFalse(
            shouldApplyReconciledRunOutcome(
                expectedViewGen = 10L,
                currentViewGen = 11L,
                expectedConvId = "conv-A",
                currentConvId = "conv-B",
                expectedRunId = "run-A",
                currentVisibleRunId = "run-B",
            ),
        )
        assertFalse(
            shouldApplyReconciledRunOutcome(
                expectedViewGen = 10L,
                currentViewGen = 10L,
                expectedConvId = "conv-A",
                currentConvId = "conv-A",
                expectedRunId = "run-A",
                currentVisibleRunId = "run-B",
            ),
        )
    }

    @Test
    fun `P1-07 abort registers waiter before send so aborted arriving before abort_ack completes cleanly`() = runTest {
        val pendingAcks = mutableMapOf<String, CompletableDeferred<Boolean>>()
        val ackDeferred = CompletableDeferred<Boolean>()
        var waiterRegisteredBeforeSend = false

        val earlyAbortedOutcome = confirmRunAbort(
            runId = "run-early",
            prepareAbortAck = { id ->
                pendingAcks[id] = ackDeferred
            },
            sendAbortWs = { id ->
                waiterRegisteredBeforeSend = pendingAcks.containsKey(id)
                // Simulate bridge emitting "aborted" event before abort_ack arrives
                pendingAcks.remove(id)?.complete(true)
                true
            },
            awaitAbortAck = { _, _ -> ackDeferred.await() },
            sendAbortHttp = { error("HTTP fallback should not run when WS abort succeeded") },
            fetchRunStatus = { Result.success(RunStatusResponse(runId = "run-early", status = "aborted")) },
        )
        assertTrue(waiterRegisteredBeforeSend)
        assertTrue(earlyAbortedOutcome is AbortOutcome.ConfirmedAborted)
    }

    @Test
    fun `P1-07 abort confirms via WS ack and falls back to HTTP when WS fails or times out`() = runTest {
        // 1. WS succeeds and abort_ack returns accepted=true -> no HTTP call
        var httpCalled = false
        val wsOk = confirmRunAbort(
            runId = "run-1",
            sendAbortWs = { true },
            awaitAbortAck = { _, _ -> true },
            sendAbortHttp = {
                httpCalled = true
                Result.success(true)
            },
            fetchRunStatus = { Result.success(RunStatusResponse(runId = "run-1", status = "aborted")) },
        )
        assertTrue(wsOk is AbortOutcome.ConfirmedAborted)
        assertFalse(httpCalled)

        // 2. WS send returns false -> falls back to HTTP
        var httpFallbackRunId: String? = null
        val wsFailFallback = confirmRunAbort(
            runId = "run-2",
            sendAbortWs = { false },
            awaitAbortAck = { _, _ -> error("should not await when send failed") },
            sendAbortHttp = { id ->
                httpFallbackRunId = id
                Result.success(true)
            },
            fetchRunStatus = { Result.success(RunStatusResponse(runId = "run-2", status = "aborted")) },
        )
        assertEquals("run-2", httpFallbackRunId)
        assertTrue(wsFailFallback is AbortOutcome.ConfirmedAborted)

        // 3. WS ack times out (null) -> falls back to HTTP; if still running, reports Failed
        val timeoutRunning = confirmRunAbort(
            runId = "run-3",
            sendAbortWs = { true },
            awaitAbortAck = { _, _ -> null },
            sendAbortHttp = { Result.success(false) },
            fetchRunStatus = { Result.success(RunStatusResponse(runId = "run-3", status = "running")) },
        )
        assertTrue(timeoutRunning is AbortOutcome.Failed)

        // 4. Authoritative status == null (network/HTTP error) NEVER reports abort success
        assertEquals(AuthoritativeAbortResolution.SYNC_FAILED, resolveAbortReconciliation(null))
        assertEquals(
            AuthoritativeAbortResolution.CONFIRMED_ABORTED,
            resolveAbortReconciliation(RunStatusResponse(runId = "run-a", status = "aborted")),
        )
        assertEquals(
            AuthoritativeAbortResolution.CONFIRMED_ABORTED,
            resolveAbortReconciliation(RunStatusResponse(runId = "run-c", status = "cancelled")),
        )
        assertEquals(
            AuthoritativeAbortResolution.ALREADY_FINISHED,
            resolveAbortReconciliation(RunStatusResponse(runId = "run-d", status = "completed")),
        )
        assertEquals(
            AuthoritativeAbortResolution.STILL_RUNNING,
            resolveAbortReconciliation(RunStatusResponse(runId = "run-r", status = "running")),
        )

        // 5. Polling diff excludes disappeared runs in abortingRunIds from premature "completed" notifications
        val diff = classifyDisappearedActiveRuns(
            prevRuns = listOf(
                ActiveRunInfo(runId = "run-aborting", conversationId = "conv-1", title = "Aborting"),
                ActiveRunInfo(runId = "run-done", conversationId = "conv-2", title = "Done"),
            ),
            nextRuns = emptyList(),
            handledTerminalRunIds = emptySet(),
            abortingRunIds = setOf("run-aborting"),
        )
        assertEquals(listOf("run-done"), diff.completedRunsToNotify.map { it.runId })
        assertEquals(listOf("run-aborting"), diff.abortingRunsToReconcile.map { it.runId })
    }

    @Test
    fun `P2-03 pagination merges older messages without duplicates and parses pagination metadata`() {
        val json = Json { ignoreUnknownKeys = true }
        val payload = """
            {
              "conversationId": "c1",
              "messages": [
                {"id":"c1-1","stepIndex":1,"role":"user","content":"hi"}
              ],
              "hasMore": true,
              "nextBeforeStep": 1,
              "totalCount": 120
            }
        """.trimIndent()
        val parsed = json.decodeFromString<MessagesResponse>(payload)
        assertTrue(parsed.hasMore)
        assertEquals(1, parsed.nextBeforeStep)
        assertEquals(120, parsed.totalCount)

        val current = listOf(
            ChatMessageItem(id = "c1-1", stepIndex = 1, role = "user", content = "hi"),
            ChatMessageItem(id = "c1-2", stepIndex = 2, role = "assistant", content = "hello"),
        )
        val older = listOf(
            ChatMessageItem(id = "c1-0", stepIndex = 0, role = "user", content = "first"),
            ChatMessageItem(id = "c1-1", stepIndex = 1, role = "user", content = "hi"),
        )
        val merged = mergeOlderMessages(older, current)
        assertEquals(listOf("c1-0", "c1-1", "c1-2"), merged.map { it.id })

        // Foreground refresh preserves already-loaded older history & cursor
        val existingWithOlder = listOf(
            ChatMessageItem(id = "c1-0", stepIndex = 0, role = "user", content = "older-0"),
            ChatMessageItem(id = "c1-1", stepIndex = 1, role = "assistant", content = "older-1"),
            ChatMessageItem(id = "c1-2", stepIndex = 2, role = "user", content = "latest-2"),
        )
        val refreshedLatest = MessagesResponse(
            conversationId = "c1",
            messages = listOf(
                ChatMessageItem(id = "c1-2", stepIndex = 2, role = "user", content = "latest-2"),
                ChatMessageItem(id = "c1-3", stepIndex = 3, role = "assistant", content = "latest-3"),
            ),
            hasMore = true,
            nextBeforeStep = 2,
            totalCount = 4,
        )
        val mergedRefresh = mergeRefreshedLatestPage(
            existingMessages = existingWithOlder,
            existingHasMore = false,
            existingNextBeforeStep = null,
            latestPage = refreshedLatest,
        )
        assertEquals(listOf("c1-0", "c1-1", "c1-2", "c1-3"), mergedRefresh.messages.map { it.id })
        assertFalse(mergedRefresh.hasMore)
        assertNull(mergedRefresh.nextBeforeStep)

        // Disjoint >1-page foreground refresh resets to latest page + fresh cursor so no gap is created
        val disjointLatest = MessagesResponse(
            conversationId = "c1",
            messages = listOf(
                ChatMessageItem(id = "c1-50", stepIndex = 50, role = "user", content = "page-50"),
                ChatMessageItem(id = "c1-51", stepIndex = 51, role = "assistant", content = "page-51"),
            ),
            hasMore = true,
            nextBeforeStep = 50,
            totalCount = 52,
        )
        val mergedDisjoint = mergeRefreshedLatestPage(
            existingMessages = existingWithOlder,
            existingHasMore = false,
            existingNextBeforeStep = null,
            latestPage = disjointLatest,
        )
        assertEquals(listOf("c1-50", "c1-51"), mergedDisjoint.messages.map { it.id })
        assertTrue(mergedDisjoint.hasMore)
        assertEquals(50, mergedDisjoint.nextBeforeStep)

        // Live tool-* rows must not falsely bridge a disjoint persisted-page gap
        val existingWithLiveTool = existingWithOlder + ChatMessageItem(
            id = "tool-r1-50",
            stepIndex = 50,
            role = "tool",
            content = "live tool",
        )
        val mergedWithLiveTool = mergeRefreshedLatestPage(
            existingMessages = existingWithLiveTool,
            existingHasMore = false,
            existingNextBeforeStep = null,
            latestPage = disjointLatest,
        )
        assertEquals(listOf("c1-50", "c1-51"), mergedWithLiveTool.messages.map { it.id })
        assertTrue(mergedWithLiveTool.hasMore)
        assertEquals(50, mergedWithLiveTool.nextBeforeStep)

        // Stale older-page rejection when conversation, generation, or cursor changed
        assertTrue(shouldAcceptOlderPageResponse("c1", "c1", 3L, 3L, 80, 80))
        assertFalse(shouldAcceptOlderPageResponse("c2", "c1", 3L, 3L, 80, 80))
        assertFalse(shouldAcceptOlderPageResponse("c1", "c1", 4L, 3L, 80, 80))
        assertFalse(shouldAcceptOlderPageResponse("c1", "c1", 3L, 3L, 40, 80))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `P2-07 scroll bottom target and prepend viewport preservation calculate exact indices`() {
        // Bottom target accounts for optional load-older item + entries + trailing spacer
        assertEquals(11, computeBottomScrollTargetIndex(totalLayoutItems = 0, displayEntryCount = 10, hasMoreMessages = true))
        assertEquals(10, computeBottomScrollTargetIndex(totalLayoutItems = 0, displayEntryCount = 10, hasMoreMessages = false))
        assertEquals(14, computeBottomScrollTargetIndex(totalLayoutItems = 15, displayEntryCount = 13, hasMoreMessages = true))

        fun single(id: String) = PrependEntryDescriptor(key = id, messageIds = listOf(id))

        // Prepend when Compose shifted top visible item away from anchor -> scrolls to anchor's new index
        val targetWhenShifted = computePrependScrollTarget(
            prevEntries = listOf(single("m2"), single("m3")),
            newEntries = listOf(single("m0"), single("m1"), single("m2"), single("m3")),
            newHasMore = false,
            anchorMessageId = "m2",
            anchorOffset = 0,
            currentTopVisibleKey = "m0",
        )
        assertEquals(2 to 0, targetWhenShifted)

        // Prepend when Compose already kept anchor entry as top visible item via stable keys -> returns null (no double-shift)
        val targetAlreadyAnchored = computePrependScrollTarget(
            prevEntries = listOf(single("m2"), single("m3"), single("m4")),
            newEntries = listOf(single("m0"), single("m1"), single("m2"), single("m3"), single("m4")),
            newHasMore = true,
            anchorMessageId = "m3",
            anchorOffset = 36,
            currentTopVisibleKey = "m3",
        )
        assertNull(targetAlreadyAnchored)

        // Prepend when reading deeper anchor ("m3") and viewport jumped to "m0" -> restores "m3" at exact offset
        val targetRestoreOffset = computePrependScrollTarget(
            prevEntries = listOf(single("m2"), single("m3"), single("m4")),
            newEntries = listOf(single("m0"), single("m1"), single("m2"), single("m3"), single("m4")),
            newHasMore = true,
            anchorMessageId = "m3",
            anchorOffset = 36,
            currentTopVisibleKey = "m0",
        )
        assertEquals(4 to 36, targetRestoreOffset)

        // Prepend extending a leading ToolGroup (collapsed vs expanded):
        // When expanded, uses the actual measured height delta (supporting variable-height tool details)
        val targetMergedCollapsed = computePrependScrollTarget(
            prevEntries = listOf(
                PrependEntryDescriptor("tg-t3", listOf("t2", "t3")),
                single("m4"),
            ),
            newEntries = listOf(
                PrependEntryDescriptor("tg-t3", listOf("t0", "t1", "t2", "t3")),
                single("m4"),
            ),
            newHasMore = true,
            anchorMessageId = "t2",
            anchorOffset = 18,
            currentTopVisibleKey = "load-older-messages",
            anchorEntryExpanded = false,
            measuredHeightDeltaPx = 317,
        )
        assertEquals(1 to 18, targetMergedCollapsed)

        val targetMergedExpanded = computePrependScrollTarget(
            prevEntries = listOf(
                PrependEntryDescriptor("tg-t3", listOf("t2", "t3")),
                single("m4"),
            ),
            newEntries = listOf(
                PrependEntryDescriptor("tg-t3", listOf("t0", "t1", "t2", "t3")),
                single("m4"),
            ),
            newHasMore = true,
            anchorMessageId = "t2",
            anchorOffset = 18,
            currentTopVisibleKey = "tg-t3",
            anchorEntryExpanded = true,
            measuredHeightDeltaPx = 317,
        )
        assertEquals(1 to 335, targetMergedExpanded)

        // Two-phase prepend scroll brings an off-screen merged expanded ToolGroup into view FIRST,
        // allowing LazyColumn to measure its real new height, and then applies the exact height delta
        runTest {
            val scrollCalls = mutableListOf<Pair<Int, Int>>()
            var measuredAfterScrollIntoView: Int? = null
            val finalTarget = applyPrependScrollWithMeasurement(
                prevEntries = listOf(
                    PrependEntryDescriptor("tg-t3", listOf("t2", "t3")),
                    single("m4"),
                ),
                newEntries = listOf(
                    single("m-older-1"),
                    single("m-older-2"),
                    PrependEntryDescriptor("tg-t3", listOf("t0", "t1", "t2", "t3")),
                    single("m4"),
                ),
                newHasMore = true,
                anchorMessageId = "t2",
                anchorOffset = 18,
                currentTopVisibleKey = "m-older-1",
                anchorEntryExpanded = true,
                oldAnchorHeightPx = 200,
                scrollToIndexAndOffset = { idx, offset ->
                    scrollCalls.add(idx to offset)
                    // Simulate LazyColumn composing and measuring tg-t3 ONLY after it is scrolled into view
                    if (idx == 3) {
                        measuredAfterScrollIntoView = 517
                    }
                },
                awaitUpdatedHeightPx = { _, _ -> measuredAfterScrollIntoView },
            )
            assertEquals(listOf(3 to 18, 3 to 335), scrollCalls)
            assertEquals(3 to 335, finalTarget)
        }

        // Auto-scroll must NEVER override prepend anchor restoration (even when Phase 1 scrolls the
        // last ToolGroup into view making nearBottom=true and itemCount/hasMoreMessages change)
        assertFalse(
            shouldAutoScrollToBottom(
                prevConvId = "c1",
                nextConvId = "c1",
                prevTailKey = "t3:10:0:false",
                nextTailKey = "t3:10:0:false",
                itemCount = 4,
                nearBottom = true,
                suppressForPrepend = true,
            ),
        )
        assertFalse(
            shouldAutoScrollToBottom(
                prevConvId = "c1",
                nextConvId = "c1",
                prevTailKey = "t3:10:0:false",
                nextTailKey = "t3:10:0:false",
                itemCount = 4,
                nearBottom = true,
                suppressForPrepend = false,
            ),
        )
        // Genuine tail message append/stream update when nearBottom=true and not prepending DOES auto-scroll
        assertTrue(
            shouldAutoScrollToBottom(
                prevConvId = "c1",
                nextConvId = "c1",
                prevTailKey = "t3:10:0:false",
                nextTailKey = "m5:12:0:true",
                itemCount = 5,
                nearBottom = true,
                suppressForPrepend = false,
            ),
        )
        // Switching to a new conversation with messages scrolls to bottom EVEN when nearBottom=false
        // (e.g. opening a long 218-step history that initially lays out at index 0)
        assertTrue(
            shouldAutoScrollToBottom(
                prevConvId = "c1",
                nextConvId = "c2",
                prevTailKey = "t3:10:0:false",
                nextTailKey = "c2-m80:5:0:false",
                itemCount = 80,
                nearBottom = false,
                suppressForPrepend = false,
            ),
        )
        assertTrue(
            shouldAutoScrollToBottom(
                prevConvId = null,
                nextConvId = "c2",
                prevTailKey = null,
                nextTailKey = "c2-m80:5:0:false",
                itemCount = 80,
                nearBottom = false,
                suppressForPrepend = false,
            ),
        )

        // Streaming tail update arriving DURING Phase 2 height measurement must keep auto-scroll
        // suppressed and allow the un-cancelled prepend restoration to finish exact offset correction
        runTest {
            var isApplyingPrepend = true
            val scrollCalls = mutableListOf<Pair<Int, Int>>()
            val autoScrollDuringMeasure = mutableListOf<Boolean>()
            val finalTarget = applyPrependScrollWithMeasurement(
                prevEntries = listOf(
                    PrependEntryDescriptor("tg-t3", listOf("t2", "t3")),
                    single("stream-r1"),
                ),
                newEntries = listOf(
                    single("m-older-1"),
                    PrependEntryDescriptor("tg-t3", listOf("t0", "t1", "t2", "t3")),
                    single("stream-r1"),
                ),
                newHasMore = true,
                anchorMessageId = "t2",
                anchorOffset = 12,
                currentTopVisibleKey = "m-older-1",
                anchorEntryExpanded = true,
                oldAnchorHeightPx = 180,
                scrollToIndexAndOffset = { idx, offset -> scrollCalls.add(idx to offset) },
                awaitUpdatedHeightPx = { _, _ ->
                    // Streaming delta changes tailKey while awaiting expanded ToolGroup measurement
                    autoScrollDuringMeasure.add(
                        shouldAutoScrollToBottom(
                            prevConvId = "c1",
                            nextConvId = "c1",
                            prevTailKey = "stream-r1:10:0:true",
                            nextTailKey = "stream-r1:42:0:true",
                            itemCount = 3,
                            nearBottom = true,
                            suppressForPrepend = isApplyingPrepend,
                        ),
                    )
                    410
                },
            )
            isApplyingPrepend = false
            assertEquals(listOf(false), autoScrollDuringMeasure)
            assertEquals(listOf(2 to 12, 2 to 242), scrollCalls)
            assertEquals(2 to 242, finalTarget)
        }

        // Real collector test with conflate() + 80ms streaming delay:
        // Even if conflate() drops the intermediate suppressForPrepend=true emission while the
        // collector is in its 80ms delay, the incremented prependEpoch on the first unsuppressed
        // post-Phase-2 emission prevents auto-scroll from overriding the restored anchor.
        runTest {
            val flow = MutableSharedFlow<StreamScrollSignal>(extraBufferCapacity = 16)
            val scrolledTailKeys = mutableListOf<String?>()
            val collectorJob = launch {
                collectAutoScrollSignals(
                    signals = flow,
                    streamThrottleMs = 80L,
                    onScrollToBottom = { sig, _ -> scrolledTailKeys.add(sig.tailKey) },
                )
            }
            runCurrent()

            // Initial streaming update scrolls to bottom and enters the 80ms throttle delay
            flow.tryEmit(
                StreamScrollSignal(
                    convId = "c1",
                    itemCount = 2,
                    tailKey = "stream-r1:10:0:true",
                    nearBottom = true,
                    isStreaming = true,
                    suppressForPrepend = false,
                    prependEpoch = 0L,
                ),
            )
            runCurrent()
            assertEquals(listOf("stream-r1:10:0:true"), scrolledTailKeys)

            // During the 80ms delay: suppressed tail update arrives, then Phase 2 completes
            // (advancing prependEpoch -> 1L and flipping suppressForPrepend -> false).
            // conflate() drops the suppressed emission and delivers only the unsuppressed epoch=1L signal.
            flow.tryEmit(
                StreamScrollSignal(
                    convId = "c1",
                    itemCount = 3,
                    tailKey = "stream-r1:42:0:true",
                    nearBottom = true,
                    isStreaming = true,
                    suppressForPrepend = true,
                    prependEpoch = 0L,
                ),
            )
            flow.tryEmit(
                StreamScrollSignal(
                    convId = "c1",
                    itemCount = 3,
                    tailKey = "stream-r1:42:0:true",
                    nearBottom = true,
                    isStreaming = true,
                    suppressForPrepend = false,
                    prependEpoch = 1L,
                ),
            )
            advanceTimeBy(100L)
            runCurrent()
            // Must NOT have scrolled to bottom on the post-prepend signal
            assertEquals(listOf("stream-r1:10:0:true"), scrolledTailKeys)

            // A subsequent genuine streaming delta at epoch=1L when still nearBottom DOES scroll
            flow.tryEmit(
                StreamScrollSignal(
                    convId = "c1",
                    itemCount = 3,
                    tailKey = "stream-r1:99:0:true",
                    nearBottom = true,
                    isStreaming = true,
                    suppressForPrepend = false,
                    prependEpoch = 1L,
                ),
            )
            runCurrent()
            assertEquals(listOf("stream-r1:10:0:true", "stream-r1:99:0:true"), scrolledTailKeys)

            collectorJob.cancel()
        }

        // P1-06: run acknowledged AFTER status snapshot started must not be treated as finished
        assertFalse(shouldTreatMissingRunAsFinished(runAckGen = 5L, statusSnapshotAckGen = 4L))
        assertTrue(shouldTreatMissingRunAsFinished(runAckGen = 4L, statusSnapshotAckGen = 4L))
        assertTrue(shouldTreatMissingRunAsFinished(runAckGen = null, statusSnapshotAckGen = 4L))

        // P1-07: suppressedRunIds suppresses same-pass diff completion without polluting handledTerminalRunIds
        val diffSuppressed = classifyDisappearedActiveRuns(
            prevRuns = listOf(ActiveRunInfo(runId = "r-sync-fail", conversationId = "c1", title = "T")),
            nextRuns = emptyList(),
            handledTerminalRunIds = emptySet(),
            abortingRunIds = emptySet(),
            suppressedRunIds = setOf("r-sync-fail"),
        )
        assertTrue(diffSuppressed.completedRunsToNotify.isEmpty())
    }

    @Test
    fun `P2-07 streaming markdown never enters or evicts LRU cache`() {
        val cache = MarkdownBlockLruCache(128)
        // Fill cache with 128 completed messages
        for (i in 0 until 128) {
            getCachedMarkdownBlocks("Completed message #$i", isStreaming = false, cache = cache)
        }
        assertEquals(128, cache.size())

        // Stream 200 partial prefixes -> none may enter or evict existing 128 entries
        val sb = StringBuilder()
        for (i in 0 until 200) {
            sb.append("token ").append(i).append(' ')
            getCachedMarkdownBlocks(sb.toString(), isStreaming = true, cache = cache)
        }
        assertEquals(128, cache.size())
        assertNotNull(cache.get("Completed message #0"))
        assertNull(cache.get(sb.toString()))

        // Finalizing the message (isStreaming = false) caches the completed text
        getCachedMarkdownBlocks(sb.toString(), isStreaming = false, cache = cache)
        assertNotNull(cache.get(sb.toString()))
    }

    @Test
    fun `P2-07 incremental message grouper preserves grouped history instances during streaming`() {
        val grouper = IncrementalMessageGrouper()
        val u0 = ChatMessageItem(id = "u0", stepIndex = 0, role = "user", content = "run tools")
        val t1 = ChatMessageItem(id = "t1", stepIndex = 1, role = "tool", toolName = "read_file", content = "read_file")
        val t2 = ChatMessageItem(id = "t2", stepIndex = 1, role = "tool", toolName = "grep", content = "grep")
        val s1 = ChatMessageItem(id = "stream-r1", stepIndex = 2, role = "assistant", content = "Hel", isStreaming = true)

        val entries1 = grouper.group(listOf(u0, t1, t2, s1))
        assertEquals(3, entries1.size)
        assertTrue(entries1[1] is ChatDisplayEntry.ToolGroup)

        val s2 = s1.copy(content = "Hello world")
        val entries2 = grouper.group(listOf(u0, t1, t2, s2))
        assertEquals(3, entries2.size)
        // History entries must be exact same object references (===)
        assertSame(entries1[0], entries2[0])
        assertSame(entries1[1], entries2[1])
        assertEquals("Hello world", (entries2[2] as ChatDisplayEntry.Single).msg.content)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `opening long conversation auto-scrolls after loading phase and returning to same tab preserves scroll`() = runTest {
        val flow = MutableSharedFlow<StreamScrollSignal>(extraBufferCapacity = 16)
        val scrollEvents = mutableListOf<Pair<String?, Boolean>>()
        var committedConvId: String? = null
        var committedTailKey: String? = null

        val job1 = launch {
            collectAutoScrollSignals(
                signals = flow,
                streamThrottleMs = 0L,
                onStateCommitted = { c, t ->
                    committedConvId = c
                    committedTailKey = t
                },
                onScrollToBottom = { sig, isSwitch -> scrollEvents.add(sig.convId to isSwitch) },
            )
        }
        runCurrent()

        // Step 1: openConversation sets convId="c-long" while messages are still loading (itemCount=0)
        flow.tryEmit(
            StreamScrollSignal(
                convId = "c-long",
                itemCount = 0,
                tailKey = null,
                nearBottom = true,
                isStreaming = false,
                suppressForPrepend = false,
            ),
        )
        runCurrent()
        assertTrue(scrollEvents.isEmpty())

        // Step 2: 80 messages arrive, LazyColumn starts at index 0 -> nearBottom=false
        flow.tryEmit(
            StreamScrollSignal(
                convId = "c-long",
                itemCount = 80,
                tailKey = "m80:20:0:false",
                nearBottom = false,
                isStreaming = false,
                suppressForPrepend = false,
            ),
        )
        runCurrent()
        assertEquals(listOf("c-long" to true), scrollEvents)
        assertEquals("c-long", committedConvId)
        assertEquals("m80:20:0:false", committedTailKey)
        job1.cancel()

        // Step 3: User scrolled up and switched tabs, then returned to ChatScreen with hoisted state
        val flow2 = MutableSharedFlow<StreamScrollSignal>(extraBufferCapacity = 16)
        val tabReturnScrolls = mutableListOf<String?>()
        val job2 = launch {
            collectAutoScrollSignals(
                signals = flow2,
                streamThrottleMs = 0L,
                initialConvId = committedConvId,
                initialTailKey = committedTailKey,
                onScrollToBottom = { sig, _ -> tabReturnScrolls.add(sig.convId) },
            )
        }
        runCurrent()
        flow2.tryEmit(
            StreamScrollSignal(
                convId = "c-long",
                itemCount = 80,
                tailKey = "m80:20:0:false",
                nearBottom = false,
                isStreaming = false,
                suppressForPrepend = false,
            ),
        )
        runCurrent()
        // Returning to the same conversation must NOT force scroll back to bottom
        assertTrue(tabReturnScrolls.isEmpty())
        job2.cancel()
    }

    @Test
    fun `extractToolArgSummary extracts file paths, commands, and queries cleanly`() {
        assertEquals(
            "…/screens/ChatScreen.kt:10-40",
            extractToolArgSummary(
                "read_file",
                """{"Path":"D:\\Desktop\\antigravity-app\\android-app\\app\\src\\main\\java\\com\\antigravity\\remote\\ui\\screens\\ChatScreen.kt","StartLine":10,"EndLine":40}""",
            ),
        )
        assertEquals(
            "…/ui/MainViewModel.kt:330-520",
            extractToolArgSummary(
                "read_file",
                """{"Path":"\"D:\\Desktop\\antigravity-app\\android-app\\app\\src\\main\\java\\com\\antigravity\\remote\\ui\\MainViewModel.kt\"","StartLine":330,"EndLine":520}""",
            ),
        )
        assertEquals(
            "…/screens/WorkspaceScreen.kt",
            extractToolArgSummary(
                "edit_file",
                """{"Path":"D:\\Desktop\\antigravity-app\\android-app\\app\\src\\main\\java\\com\\antigravity\\remote\\ui\\screens\\WorkspaceScreen.kt","Replacement":"very long truncated""",
            ),
        )
        assertEquals(
            "git status --short",
            extractToolArgSummary("run_command", """{"CommandLine":"git status --short\nexit 0"}"""),
        )
        assertEquals(
            "parseSkillFrontmatter",
            extractToolArgSummary("grep_search", """{"Query":"parseSkillFrontmatter"}"""),
        )
        assertNull(extractToolArgSummary("read_file", "   "))
    }

    @Test
    fun `resolveSupportedEffortsForModel and resolveModelVariantForEffort sync with model capabilities`() {
        val models = listOf(
            ModelItem(id = "gemini-4-hydrogen-low", label = "Gemini 4 Hydrogen (Low)", family = "Gemini 4"),
            ModelItem(id = "gemini-4-hydrogen-medium", label = "Gemini 4 Hydrogen (Medium)", family = "Gemini 4"),
            ModelItem(id = "gemini-4-hydrogen-high", label = "Gemini 4 Hydrogen (High)", family = "Gemini 4"),
            ModelItem(id = "gemini-4-hydrogen-xhigh", label = "Gemini 4 Hydrogen (XHigh)", family = "Gemini 4"),
            ModelItem(id = "gemini-4-neon-max", label = "Gemini 4 Neon (Max)", family = "Gemini 4"),
        )
        val hydrogenEfforts = resolveSupportedEffortsForModel(models, "gemini-4-hydrogen-xhigh")
        assertEquals(listOf("low", "medium", "high", "xhigh"), hydrogenEfforts.map { it.id })
        assertEquals(
            "gemini-4-hydrogen-high",
            resolveModelVariantForEffort(models, "gemini-4-hydrogen-xhigh", "high")?.id,
        )
    }
}

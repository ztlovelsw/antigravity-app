package com.antigravity.remote.data

import com.antigravity.remote.ui.FileDownloadStateCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis

class BridgeClientAndWsStateMachineTest {

    private class FakeWsHandle : WebSocketHandle {
        val sent = mutableListOf<String>()
        var closedCount = 0
        var cancelledCount = 0

        override fun send(text: String): Boolean {
            sent.add(text)
            return true
        }

        override fun close(code: Int, reason: String?): Boolean {
            closedCount++
            return true
        }

        override fun cancel() {
            cancelledCount++
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `P2-05 synchronous onOpen before connect returns never publishes CONNECTED before activeHandle is registered`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val json = Json { ignoreUnknownKeys = true }
        val handle = FakeWsHandle()
        lateinit var stateDuringOnOpen: WsConnectionState
        lateinit var sm: WsConnectionStateMachine

        sm = WsConnectionStateMachine(
            scope = scope,
            json = json,
            handshakeTimeoutMs = 5_000L,
            onEvent = {},
            onLatency = {},
            connector = { _, _, callbacks ->
                // Fire onOpen synchronously BEFORE returning handle!
                callbacks.onOpen()
                stateDuringOnOpen = sm.wsState.value
                handle
            },
        )

        sm.connect("ws://127.0.0.1:18765/ws", "tok")
        assertEquals(WsConnectionState.CONNECTING, stateDuringOnOpen)
        assertEquals(WsConnectionState.CONNECTED, sm.wsState.value)
        assertTrue(sm.hasActiveHandle())
        assertTrue(handle.sent.any { it.contains("\"ping\"") })
        sm.disconnect()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `P2-05 synchronous onFailure before connect returns transitions to ERROR and cancels handle`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val json = Json { ignoreUnknownKeys = true }
        val handle = FakeWsHandle()

        val sm = WsConnectionStateMachine(
            scope = scope,
            json = json,
            handshakeTimeoutMs = 5_000L,
            onEvent = {},
            onLatency = {},
            connector = { _, _, callbacks ->
                callbacks.onFailure(RuntimeException("connection refused"))
                handle
            },
        )

        sm.connect("ws://127.0.0.1:18765/ws", "tok")
        assertEquals(WsConnectionState.ERROR, sm.wsState.value)
        assertEquals(1, handle.cancelledCount)
        assertEquals(0, handle.closedCount)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `P2-05 stuck CONNECTING attempt hits handshake deadline and calls cancel`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val json = Json { ignoreUnknownKeys = true }
        val handle = FakeWsHandle()

        val sm = WsConnectionStateMachine(
            scope = scope,
            json = json,
            handshakeTimeoutMs = 5_000L,
            onEvent = {},
            onLatency = {},
            connector = { _, _, _ -> handle },
        )

        sm.connect("ws://127.0.0.1:18765/ws", "tok")
        assertEquals(WsConnectionState.CONNECTING, sm.wsState.value)

        scope.advanceTimeBy(5_001L)
        scope.runCurrent()

        assertEquals(WsConnectionState.ERROR, sm.wsState.value)
        assertEquals(1, handle.cancelledCount)
        assertEquals(0, handle.closedCount)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `P2-05 stale socket onMessage after reconnect cannot update liveness or emit events and superseding CONNECTING calls cancel`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val json = Json { ignoreUnknownKeys = true }
        val h1 = FakeWsHandle()
        val h2 = FakeWsHandle()
        val capturedCallbacks = mutableListOf<WsListenerCallbacks>()
        val emittedEvents = mutableListOf<StreamEvent>()
        val latencies = mutableListOf<Long>()
        var fakeClockMs = 1_000L

        val sm = WsConnectionStateMachine(
            scope = scope,
            json = json,
            handshakeTimeoutMs = 5_000L,
            nowMs = { fakeClockMs },
            onEvent = { emittedEvents.add(it.event) },
            onLatency = { latencies.add(it) },
            connector = { _, _, callbacks ->
                capturedCallbacks.add(callbacks)
                if (capturedCallbacks.size == 1) h1 else h2
            },
        )

        sm.connect("ws://127.0.0.1:18765/ws", "tok")
        assertEquals(WsConnectionState.CONNECTING, sm.wsState.value)

        // Supersede the CONNECTING handshake with a fresh connect()
        fakeClockMs = 2_000L
        sm.connect("ws://127.0.0.1:18765/ws", "tok")
        assertEquals(1, h1.cancelledCount)
        assertEquals(0, h1.closedCount)

        capturedCallbacks[1].onOpen()
        assertEquals(WsConnectionState.CONNECTED, sm.wsState.value)

        // Advance time beyond stale threshold, then send stale pong + event on old socket h1
        fakeClockMs = 50_000L
        assertFalse(sm.isSocketHealthy(maxStaleMs = 35_000L))
        capturedCallbacks[0].onMessage("""{"type":"pong","ts":49900}""")
        capturedCallbacks[0].onMessage("""{"type":"text_delta","runId":"r-stale","text":"old"}""")

        assertTrue(emittedEvents.isEmpty())
        assertTrue(latencies.isEmpty())
        assertFalse(sm.isSocketHealthy(maxStaleMs = 35_000L))
        sm.disconnect()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `P2-05 buffered SharedFlow envelope from older generation is ignored after reconnect`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val json = Json { ignoreUnknownKeys = true }
        val handles = listOf(FakeWsHandle(), FakeWsHandle())
        val callbacksList = mutableListOf<WsListenerCallbacks>()
        val sharedFlow = MutableSharedFlow<WsEventEnvelope>(extraBufferCapacity = 16)

        val sm = WsConnectionStateMachine(
            scope = scope,
            json = json,
            handshakeTimeoutMs = 5_000L,
            onEvent = { sharedFlow.tryEmit(it) },
            onLatency = {},
            connector = { _, _, callbacks ->
                callbacksList.add(callbacks)
                handles[callbacksList.size - 1]
            },
        )

        val acceptedEvents = mutableListOf<StreamEvent>()
        val collectorJob = launch(dispatcher) {
            sharedFlow.collect { env ->
                if (sm.isCurrentGeneration(env.generation)) {
                    acceptedEvents.add(env.event)
                }
            }
        }
        // Ensure collector is subscribed before buffering events
        scope.runCurrent()

        // Connect generation 1 and buffer an event into SharedFlow before collector drains it
        sm.connect("ws://127.0.0.1:18765/ws", "tok")
        callbacksList[0].onOpen()
        val gen1 = sm.currentGeneration()
        callbacksList[0].onMessage("""{"type":"text_delta","runId":"r-gen1","text":"stale-buffered"}""")

        // Reconnect before collector drains the buffered event -> advances generation to gen2
        sm.connect("ws://127.0.0.1:18765/ws", "tok")
        callbacksList[1].onOpen()
        val gen2 = sm.currentGeneration()
        assertTrue(gen2 > gen1)
        callbacksList[1].onMessage("""{"type":"text_delta","runId":"r-gen2","text":"fresh"}""")

        // Drain both buffered envelopes after reconnect
        scope.runCurrent()

        assertEquals(listOf("r-gen2"), acceptedEvents.map { it.runId })
        assertFalse(sm.isCurrentGeneration(gen1))
        assertTrue(sm.isCurrentGeneration(gen2))

        collectorJob.cancel()
        sm.disconnect()
    }

    @Test
    fun `P2-06 downloadWorkspaceFileToStream cancels OkHttp call immediately on coroutine cancel, disconnects server, and cleans partial file`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val firstChunkSent = CountDownLatch(1)
        val serverClosed = CountDownLatch(1)
        val tempDir = Files.createTempDirectory("agy-dl-cancel-").toFile()
        val partialFile = File(tempDir, "partial.bin")

        val serverThread = thread(isDaemon = true) {
            try {
                server.accept().use { sock ->
                    val out = sock.getOutputStream()
                    val header = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: application/octet-stream\r\n")
                        append("Content-Length: 1048576\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    out.write(ByteArray(4096) { 0x41 })
                    out.flush()
                    firstChunkSent.countDown()

                    // Stall sending remaining body until client cancels/closes socket
                    try {
                        val buf = ByteArray(64)
                        while (sock.getInputStream().read(buf) != -1) {
                            Thread.sleep(20)
                        }
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            } finally {
                serverClosed.countDown()
            }
        }

        try {
            val client = BridgeClient()
            client.setProfile(
                HostProfile(
                    id = "h1",
                    name = "Local",
                    host = "127.0.0.1",
                    port = server.localPort,
                    token = "tok-123",
                    useHttps = false,
                ),
            )
            val progressSeen = CompletableDeferred<Long>()
            val coordinator = FileDownloadStateCoordinator()
            val downloadKey = "ws|big.bin"
            val downloadToken = "dl-token-1"
            val initialItem = FileDownloadItem(
                id = downloadKey,
                workspace = "ws",
                relativePath = "big.bin",
                fileName = "big.bin",
                mimeType = "application/octet-stream",
                totalBytes = 1_048_576L,
                downloadedBytes = 0L,
                status = FileDownloadStatus.DOWNLOADING,
            )
            var (downloads, banner) = coordinator.beginDownload(emptyMap(), initialItem, downloadToken)
            var currentBanner: FileDownloadItem? = banner
            val stateLock = Any()

            val job = launch(Dispatchers.IO) {
                try {
                    FileOutputStream(partialFile).use { out ->
                        client.downloadWorkspaceFileToStream(
                            workspace = "ws",
                            relPath = "big.bin",
                            outputStream = out,
                            onProgress = { downloaded, total ->
                                synchronized(stateLock) {
                                    coordinator.applyProgress(
                                        currentDownloads = downloads,
                                        currentBanner = currentBanner,
                                        downloadId = downloadKey,
                                        token = downloadToken,
                                        fallbackItem = initialItem,
                                        downloadedBytes = downloaded,
                                        totalBytes = total,
                                    )?.let { (nextDownloads, nextBanner) ->
                                        downloads = nextDownloads
                                        currentBanner = nextBanner
                                    }
                                }
                                if (downloaded > 0L && !progressSeen.isCompleted) {
                                    progressSeen.complete(downloaded)
                                }
                            },
                        )
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    partialFile.delete()
                    throw ce
                }
            }

            assertTrue(firstChunkSent.await(5, TimeUnit.SECONDS))
            withTimeout(5_000L) { progressSeen.await() }
            synchronized(stateLock) {
                val (nextDownloads, nextBanner) = coordinator.cancelDownload(downloads, currentBanner, downloadKey)
                downloads = nextDownloads
                currentBanner = nextBanner
            }
            val cancelDurationMs = measureTimeMillis {
                job.cancelAndJoin()
            }
            assertTrue("Expected immediate cancel (< 3000ms), took ${cancelDurationMs}ms", cancelDurationMs < 3_000L)
            assertTrue(job.isCancelled)
            assertTrue("Server socket must observe disconnect promptly", serverClosed.await(3, TimeUnit.SECONDS))
            assertFalse("Partial file must be deleted on cancel", partialFile.exists())

            // Late progress / completion callbacks carrying the cancelled token must be rejected by production guard
            val lateProgress = coordinator.applyProgress(
                currentDownloads = downloads,
                currentBanner = currentBanner,
                downloadId = downloadKey,
                token = downloadToken,
                fallbackItem = initialItem,
                downloadedBytes = 8192L,
                totalBytes = 1_048_576L,
            )
            assertNull(lateProgress)
            val lateCompleted = coordinator.applyCompleted(
                currentDownloads = downloads,
                downloadId = downloadKey,
                token = downloadToken,
                completedItem = initialItem.copy(status = FileDownloadStatus.COMPLETED),
            )
            assertNull(lateCompleted)
            assertEquals(FileDownloadStatus.CANCELLED, downloads[downloadKey]?.status)
            assertNull(currentBanner)
        } finally {
            server.close()
            serverThread.join(2000)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `reconnectWithToken reuses authenticated session and falls back to ping on older bridges`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            try {
                // Request 1: /api/pair/reconnect returns 200 with machineId
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    val firstLine = reader.readLine().orEmpty()
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLen > 0) reader.read(CharArray(contentLen))
                    val body = """{"ok":true,"reused":true,"token":"tok-saved","deviceId":"dev-1","machineId":"brg-1234567890abcdef","hostName":"My-PC","tailscaleIp":"100.64.0.2","port":18765}"""
                    val status = if (firstLine.startsWith("POST /api/pair/reconnect")) "200 OK" else "404 Not Found"
                    val resp = "HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }

                // Request 2: /api/pair/reconnect returns 404 (older bridge)
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLen > 0) reader.read(CharArray(contentLen))
                    val body = """{"error":"Not Found"}"""
                    val resp = "HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }

                // Request 3: fallback GET /api/ping returns 200
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val body = """{"ok":true,"hostName":"Legacy-PC","tailscaleIp":"100.64.0.8"}"""
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }

                // Request 4: reconnectTrustedPeer returns 401 requiresPairingCode
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLen > 0) reader.read(CharArray(contentLen))
                    val body = """{"ok":false,"requiresPairingCode":true,"error":"需要配对码"}"""
                    val resp = "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }
            } catch (_: Throwable) {
            }
        }

        try {
            val client = BridgeClient()
            val baseUrl = "http://127.0.0.1:${server.localPort}"

            val res1 = client.reconnectWithToken(baseUrl, "tok-saved", "and-test-client")
            assertTrue(res1.isSuccess)
            assertEquals("brg-1234567890abcdef", res1.getOrNull()?.machineId)
            assertEquals("dev-1", res1.getOrNull()?.deviceId)
            assertEquals(true, res1.getOrNull()?.reused)

            val res2 = client.reconnectWithToken(baseUrl, "tok-legacy", "and-test-client")
            assertTrue(res2.isSuccess)
            assertEquals("Legacy-PC", res2.getOrNull()?.hostName)
            assertEquals("tok-legacy", res2.getOrNull()?.token)

            val res3 = client.reconnectTrustedPeer(baseUrl, "and-test-client")
            assertTrue(res3.isFailure)
            val err = res3.exceptionOrNull() as? BridgeHttpException
            assertEquals(401, err?.statusCode)
            assertEquals(true, err?.requiresPairingCode)
        } finally {
            server.close()
            serverThread.join(2000)
        }
    }
}

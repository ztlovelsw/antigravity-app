package com.antigravity.remote.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

interface WebSocketHandle {
    fun send(text: String): Boolean
    fun close(code: Int, reason: String?): Boolean
    fun cancel()
}

interface WsListenerCallbacks {
    fun onOpen()
    fun onMessage(text: String)
    fun onClosing(code: Int, reason: String)
    fun onClosed(code: Int, reason: String)
    fun onFailure(t: Throwable)
}

fun interface WebSocketConnector {
    fun connect(url: String, token: String, callbacks: WsListenerCallbacks): WebSocketHandle
}

data class WsEventEnvelope(
    val generation: Long,
    val event: StreamEvent,
)

/**
 * Thread-safe WebSocket attempt & lifecycle state machine.
 * Registers an attempt token before calling [WebSocketConnector.connect], eliminating the race
 * where synchronous/fast onOpen/onFailure callbacks arrive before newWebSocket returns, and
 * enforces a bounded handshake deadline on CONNECTING attempts.
 */
internal class WsConnectionStateMachine(
    private val scope: CoroutineScope,
    private val json: Json,
    private val handshakeTimeoutMs: Long = 12_000L,
    private val pongDeadlineMs: Long = 10_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onEvent: (WsEventEnvelope) -> Unit,
    private val onLatency: (Long) -> Unit,
    private val connector: WebSocketConnector,
) {
    private val lock = Any()
    private var activeHandle: WebSocketHandle? = null
    private var openCallbackReceived: Boolean = false
    private var attemptGen: Long = 0L
    private var handshakeTimeoutJob: Job? = null

    @Volatile
    private var lastPongAtMs: Long = 0L

    @Volatile
    private var pendingPingSentAtMs: Long = 0L

    @Volatile
    private var connectingStartedAtMs: Long = 0L

    private val _wsState = MutableStateFlow(WsConnectionState.DISCONNECTED)
    val wsState: StateFlow<WsConnectionState> = _wsState.asStateFlow()

    fun currentGeneration(): Long = synchronized(lock) { attemptGen }

    fun isCurrentGeneration(generation: Long): Boolean = synchronized(lock) { attemptGen == generation }

    fun hasActiveHandle(): Boolean = synchronized(lock) { activeHandle != null }

    fun isHandshakeTimedOut(timeoutMs: Long = handshakeTimeoutMs): Boolean = synchronized(lock) {
        _wsState.value == WsConnectionState.CONNECTING &&
            connectingStartedAtMs > 0L &&
            (nowMs() - connectingStartedAtMs) >= timeoutMs
    }

    fun failStuckHandshake(reason: String = "Handshake timeout"): Boolean {
        val toCancel: WebSocketHandle? = synchronized(lock) {
            if (_wsState.value == WsConnectionState.CONNECTING) {
                attemptGen++
                handshakeTimeoutJob?.cancel()
                handshakeTimeoutJob = null
                openCallbackReceived = false
                val h = activeHandle
                activeHandle = null
                pendingPingSentAtMs = 0L
                _wsState.value = WsConnectionState.ERROR
                h
            } else {
                null
            }
        }
        if (toCancel != null) {
            runCatching { toCancel.cancel() }
        }
        return _wsState.value == WsConnectionState.ERROR
    }

    fun isSocketHealthy(maxStaleMs: Long = 35_000L): Boolean {
        if (_wsState.value != WsConnectionState.CONNECTED || !hasActiveHandle()) return false
        val now = nowMs()
        val pendingPing = pendingPingSentAtMs
        if (pendingPing > 0L && (now - pendingPing) > pongDeadlineMs) {
            return false
        }
        val last = lastPongAtMs
        return last > 0L && (now - last) <= maxStaleMs
    }

    fun connect(wsUrl: String, token: String) {
        val gen: Long
        val prev: WebSocketHandle?
        val prevWasConnecting: Boolean
        synchronized(lock) {
            gen = ++attemptGen
            prevWasConnecting = _wsState.value == WsConnectionState.CONNECTING
            prev = activeHandle
            activeHandle = null
            openCallbackReceived = false
            handshakeTimeoutJob?.cancel()
            pendingPingSentAtMs = 0L
            connectingStartedAtMs = nowMs()
            _wsState.value = WsConnectionState.CONNECTING
            handshakeTimeoutJob = scope.launch {
                delay(handshakeTimeoutMs)
                val staleHandle: WebSocketHandle? = synchronized(lock) {
                    if (attemptGen == gen && _wsState.value == WsConnectionState.CONNECTING) {
                        attemptGen++
                        openCallbackReceived = false
                        val h = activeHandle
                        activeHandle = null
                        pendingPingSentAtMs = 0L
                        _wsState.value = WsConnectionState.ERROR
                        h
                    } else {
                        null
                    }
                }
                if (staleHandle != null) {
                    runCatching { staleHandle.cancel() }
                }
            }
        }

        if (prev != null) {
            if (prevWasConnecting) {
                runCatching { prev.cancel() }
            } else {
                runCatching { prev.close(1000, "Reconnecting") }
            }
        }

        val callbacks = object : WsListenerCallbacks {
            override fun onOpen() {
                val shouldPing: Boolean
                synchronized(lock) {
                    if (attemptGen != gen) return
                    openCallbackReceived = true
                    if (activeHandle != null) {
                        handshakeTimeoutJob?.cancel()
                        handshakeTimeoutJob = null
                        lastPongAtMs = nowMs()
                        pendingPingSentAtMs = 0L
                        _wsState.value = WsConnectionState.CONNECTED
                        shouldPing = true
                    } else {
                        shouldPing = false
                    }
                }
                if (shouldPing) {
                    sendPing()
                }
            }

            override fun onMessage(text: String) {
                val ev = runCatching { json.decodeFromString<StreamEvent>(text) }.getOrNull() ?: return
                synchronized(lock) {
                    if (attemptGen != gen) return
                    val now = nowMs()
                    lastPongAtMs = now
                    pendingPingSentAtMs = 0L
                    if (ev.type == "pong" && ev.ts != null) {
                        runCatching { onLatency((now - ev.ts).coerceAtLeast(1L)) }
                    } else {
                        runCatching { onEvent(WsEventEnvelope(generation = gen, event = ev)) }
                    }
                }
            }

            override fun onClosing(code: Int, reason: String) {
                val toClose = synchronized(lock) {
                    if (attemptGen != gen) return
                    attemptGen++
                    handshakeTimeoutJob?.cancel()
                    handshakeTimeoutJob = null
                    openCallbackReceived = false
                    val h = activeHandle
                    activeHandle = null
                    pendingPingSentAtMs = 0L
                    _wsState.value = WsConnectionState.DISCONNECTED
                    h
                }
                runCatching { toClose?.close(1000, null) }
            }

            override fun onClosed(code: Int, reason: String) {
                synchronized(lock) {
                    if (attemptGen != gen) return
                    attemptGen++
                    handshakeTimeoutJob?.cancel()
                    handshakeTimeoutJob = null
                    openCallbackReceived = false
                    activeHandle = null
                    pendingPingSentAtMs = 0L
                    _wsState.value = WsConnectionState.DISCONNECTED
                }
            }

            override fun onFailure(t: Throwable) {
                synchronized(lock) {
                    if (attemptGen != gen) return
                    attemptGen++
                    handshakeTimeoutJob?.cancel()
                    handshakeTimeoutJob = null
                    openCallbackReceived = false
                    activeHandle = null
                    pendingPingSentAtMs = 0L
                    _wsState.value = WsConnectionState.ERROR
                }
            }
        }

        val created = try {
            connector.connect(wsUrl, token, callbacks)
        } catch (t: Throwable) {
            synchronized(lock) {
                if (attemptGen == gen) {
                    attemptGen++
                    handshakeTimeoutJob?.cancel()
                    handshakeTimeoutJob = null
                    openCallbackReceived = false
                    activeHandle = null
                    pendingPingSentAtMs = 0L
                    _wsState.value = WsConnectionState.ERROR
                }
            }
            return
        }

        val accepted: Boolean
        val shouldPublishAndPing: Boolean
        synchronized(lock) {
            accepted = attemptGen == gen
            if (accepted) {
                activeHandle = created
                shouldPublishAndPing = openCallbackReceived
                if (shouldPublishAndPing) {
                    handshakeTimeoutJob?.cancel()
                    handshakeTimeoutJob = null
                    lastPongAtMs = nowMs()
                    pendingPingSentAtMs = 0L
                    _wsState.value = WsConnectionState.CONNECTED
                }
            } else {
                shouldPublishAndPing = false
            }
        }
        if (!accepted) {
            runCatching { created.cancel() }
        } else if (shouldPublishAndPing) {
            sendPing()
        }
    }

    fun disconnect() {
        val prev: WebSocketHandle?
        synchronized(lock) {
            attemptGen++
            handshakeTimeoutJob?.cancel()
            handshakeTimeoutJob = null
            openCallbackReceived = false
            pendingPingSentAtMs = 0L
            prev = activeHandle
            activeHandle = null
            _wsState.value = WsConnectionState.DISCONNECTED
        }
        if (prev != null) {
            runCatching { prev.close(1000, "Client closed") }
        }
    }

    fun markError() {
        val prev: WebSocketHandle?
        synchronized(lock) {
            attemptGen++
            handshakeTimeoutJob?.cancel()
            handshakeTimeoutJob = null
            openCallbackReceived = false
            pendingPingSentAtMs = 0L
            prev = activeHandle
            activeHandle = null
            _wsState.value = WsConnectionState.ERROR
        }
        if (prev != null) {
            runCatching { prev.cancel() }
        }
    }

    fun send(payload: String): Boolean {
        val handle = synchronized(lock) { activeHandle } ?: return false
        return handle.send(payload)
    }

    fun sendPing(): Boolean {
        val handle = synchronized(lock) { activeHandle } ?: return false
        val now = nowMs()
        val payload = buildJsonObject {
            put("type", "ping")
            put("ts", now)
        }.toString()
        val ok = handle.send(payload)
        if (ok && pendingPingSentAtMs == 0L) {
            pendingPingSentAtMs = now
        }
        return ok
    }
}

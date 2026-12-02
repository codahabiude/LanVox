package com.example.wifip2pchat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared reactive connection state bus for peers + pure reliability helpers
 * (exponential reconnect backoff schedule & handshake failure cooldown limiter).
 */
object ConnectionStateBus {

    enum class PeerLinkState {
        DISCOVERING,
        CONNECTING,
        SECURING,
        CONNECTED,
        RECONNECTING,
        FAILED
    }

    data class PeerConnectionStatus(
        val peerId: String,
        val state: PeerLinkState,
        val transport: String = "lan",
        val reconnectCount: Int = 0,
        val reason: String? = null,
        val updatedAtMs: Long = System.currentTimeMillis()
    ) {
        fun displayChipLabel(): String = when (state) {
            PeerLinkState.DISCOVERING -> "Discovering"
            PeerLinkState.CONNECTING -> "Connecting"
            PeerLinkState.SECURING -> "Securing"
            PeerLinkState.CONNECTED -> {
                val tr = if (transport.equals("p2p", ignoreCase = true)) "P2P" else "LAN"
                "Connected ($tr)"
            }
            PeerLinkState.RECONNECTING -> {
                if (reconnectCount > 0) "Reconnecting (#$reconnectCount)" else "Reconnecting"
            }
            PeerLinkState.FAILED -> {
                val cleanReason = reason?.takeIf { it.isNotBlank() }
                if (cleanReason != null) "Failed: $cleanReason" else "Failed"
            }
        }
    }

    private val _peerStates = MutableStateFlow<Map<String, PeerConnectionStatus>>(emptyMap())
    val peerStates: StateFlow<Map<String, PeerConnectionStatus>> = _peerStates.asStateFlow()

    /**
     * Exponential backoff schedule for outbound reconnects:
     * attempt 0 -> 2s, attempt 1 -> 4s, attempt 2 -> 8s, attempt 3 -> 16s, attempt 4+ -> 30s.
     */
    fun computeReconnectBackoffMs(attemptIndex: Int): Long {
        val safeAttempt = attemptIndex.coerceIn(0, 10)
        val raw = 2_000L shl safeAttempt
        return raw.coerceAtMost(30_000L)
    }

    fun statusFor(peerId: String?): PeerConnectionStatus? {
        if (peerId.isNullOrBlank()) return null
        return _peerStates.value[peerId]
    }

    fun updateState(
        peerId: String,
        state: PeerLinkState,
        transport: String = "lan",
        reconnectCount: Int? = null,
        reason: String? = null
    ) {
        if (peerId.isBlank()) return
        synchronized(this) {
            val next = _peerStates.value.toMutableMap()
            val prev = next[peerId]
            val resolvedCount = reconnectCount ?: prev?.reconnectCount ?: 0
            next[peerId] = PeerConnectionStatus(
                peerId = peerId,
                state = state,
                transport = transport.ifBlank { prev?.transport ?: "lan" },
                reconnectCount = resolvedCount,
                reason = reason
            )
            _peerStates.value = next
        }
    }

    fun markConnected(peerId: String, transport: String) {
        if (peerId.isBlank()) return
        synchronized(this) {
            val next = _peerStates.value.toMutableMap()
            val prevCount = next[peerId]?.reconnectCount ?: 0
            next[peerId] = PeerConnectionStatus(
                peerId = peerId,
                state = PeerLinkState.CONNECTED,
                transport = transport,
                reconnectCount = prevCount,
                reason = null
            )
            _peerStates.value = next
        }
    }

    fun markReconnecting(peerId: String, transport: String, reason: String? = null) {
        if (peerId.isBlank()) return
        synchronized(this) {
            val next = _peerStates.value.toMutableMap()
            val prevCount = next[peerId]?.reconnectCount ?: 0
            next[peerId] = PeerConnectionStatus(
                peerId = peerId,
                state = PeerLinkState.RECONNECTING,
                transport = transport,
                reconnectCount = prevCount + 1,
                reason = reason
            )
            _peerStates.value = next
        }
    }

    fun markFailed(peerId: String, transport: String, reason: String) {
        if (peerId.isBlank()) return
        synchronized(this) {
            val next = _peerStates.value.toMutableMap()
            val prevCount = next[peerId]?.reconnectCount ?: 0
            next[peerId] = PeerConnectionStatus(
                peerId = peerId,
                state = PeerLinkState.FAILED,
                transport = transport,
                reconnectCount = prevCount,
                reason = reason
            )
            _peerStates.value = next
        }
    }

    fun clearPeer(peerId: String) {
        if (peerId.isBlank()) return
        synchronized(this) {
            if (!_peerStates.value.containsKey(peerId)) return
            val next = _peerStates.value.toMutableMap()
            next.remove(peerId)
            _peerStates.value = next
        }
    }

    fun clearAll() {
        synchronized(this) {
            _peerStates.value = emptyMap()
        }
    }
}

/**
 * Sliding-window limiter capping signed HELLO/KEYX handshake retries to [maxFailures]
 * attempts per peer/target within [windowMs] (default 3 failures per 60 seconds).
 */
class HandshakeFailureLimiter(
    private val maxFailures: Int = 3,
    private val windowMs: Long = 60_000L,
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val failuresByTarget = ConcurrentHashMap<String, ArrayDeque<Long>>()

    fun recordFailureAndCheckBlocked(targetKey: String): Boolean {
        if (targetKey.isBlank()) return false
        val now = nowProvider()
        val queue = failuresByTarget.getOrPut(targetKey) { ArrayDeque() }
        synchronized(queue) {
            pruneExpired(queue, now)
            queue.addLast(now)
            return queue.size >= maxFailures
        }
    }

    fun isBlocked(targetKey: String): Boolean {
        if (targetKey.isBlank()) return false
        val now = nowProvider()
        val queue = failuresByTarget[targetKey] ?: return false
        synchronized(queue) {
            pruneExpired(queue, now)
            return queue.size >= maxFailures
        }
    }

    fun reset(targetKey: String) {
        if (targetKey.isBlank()) return
        failuresByTarget.remove(targetKey)
    }

    fun clear() {
        failuresByTarget.clear()
    }

    private fun pruneExpired(queue: ArrayDeque<Long>, now: Long) {
        val cutoff = now - windowMs
        while (queue.isNotEmpty() && queue.first() <= cutoff) {
            queue.removeFirst()
        }
    }
}

enum class HeartbeatAction {
    OK,
    SEND_PING,
    DEAD_TIMEOUT
}

/**
 * Pure heartbeat state evaluator so both [ChatServerService] and unit tests share
 * exact timing thresholds (10s ping cadence, 25s dead-peer cutoff).
 */
object HeartbeatEvaluator {
    const val PING_INTERVAL_MS = 10_000L
    const val DEAD_TIMEOUT_MS = 25_000L

    fun evaluate(
        lastRxMs: Long,
        lastPingSentMs: Long,
        nowMs: Long,
        pingIntervalMs: Long = PING_INTERVAL_MS,
        deadTimeoutMs: Long = DEAD_TIMEOUT_MS
    ): HeartbeatAction {
        val idleMs = (nowMs - lastRxMs).coerceAtLeast(0L)
        if (idleMs >= deadTimeoutMs) {
            return HeartbeatAction.DEAD_TIMEOUT
        }
        val sincePingMs = (nowMs - lastPingSentMs).coerceAtLeast(0L)
        if (lastPingSentMs <= 0L || sincePingMs >= pingIntervalMs) {
            return HeartbeatAction.SEND_PING
        }
        return HeartbeatAction.OK
    }
}


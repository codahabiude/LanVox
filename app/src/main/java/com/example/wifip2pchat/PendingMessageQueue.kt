package com.example.wifip2pchat

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Thread-safe outbound message queue holding user messages generated while a peer
 * handshake/key exchange or link reconnect is still in progress.
 */
object PendingMessageQueue {

    data class QueuedMessage(
        val msgId: String,
        val threadPeerId: String,
        val recipientId: String,
        val payload: String,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private val queue = CopyOnWriteArrayList<QueuedMessage>()

    fun enqueue(
        msgId: String,
        threadPeerId: String,
        recipientId: String,
        payload: String
    ) {
        if (msgId.isBlank() || recipientId.isBlank()) return
        synchronized(queue) {
            if (queue.any { it.msgId == msgId && it.recipientId == recipientId }) return
            queue.add(
                QueuedMessage(
                    msgId = msgId,
                    threadPeerId = threadPeerId,
                    recipientId = recipientId,
                    payload = payload
                )
            )
        }
    }

    /**
     * Drains all direct messages queued for [peerId] AND any pending group broadcast (`*`)
     * messages now that a verified peer key/link is ready.
     */
    fun drainForPeer(peerId: String): List<QueuedMessage> {
        if (peerId.isBlank()) return emptyList()
        synchronized(queue) {
            val matching = queue.filter {
                it.recipientId == peerId || it.recipientId == Constants.RECIPIENT_BROADCAST
            }
            if (matching.isNotEmpty()) {
                queue.removeAll(matching.toSet())
            }
            return matching
        }
    }

    /** Removes and returns all direct messages queued for [peerId] (used when handshake permanently fails). */
    fun failAllForPeer(peerId: String): List<QueuedMessage> {
        if (peerId.isBlank()) return emptyList()
        synchronized(queue) {
            val matching = queue.filter { it.recipientId == peerId }
            if (matching.isNotEmpty()) {
                queue.removeAll(matching.toSet())
            }
            return matching
        }
    }

    fun hasPendingFor(peerId: String?): Boolean {
        if (peerId.isNullOrBlank()) return false
        return if (peerId == Constants.GROUP_PEER_ID) {
            queue.any { it.recipientId == Constants.RECIPIENT_BROADCAST }
        } else {
            queue.any { it.recipientId == peerId }
        }
    }

    fun size(): Int = queue.size

    fun clear() {
        queue.clear()
    }
}

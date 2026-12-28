package com.weekd.miracastreceiver.miracast

import java.util.concurrent.ArrayBlockingQueue

/** Queue policy for real-time media: retain the newest packets instead of stale backlog. */
internal object RealtimeRtpQueuePolicy {
    const val MAX_PACKET_AGE_MS = 200L

    fun isStale(arrivedAtMs: Long, nowMs: Long): Boolean =
        nowMs >= arrivedAtMs && nowMs - arrivedAtMs > MAX_PACKET_AGE_MS

    /** Returns true when an old queued packet had to be evicted to retain [item]. */
    fun <T> offerLatest(queue: ArrayBlockingQueue<T>, item: T): Boolean {
        if (queue.offer(item)) return false
        val evicted = queue.poll() != null
        // The RTP receive loop is the single producer; after poll() a slot is available.
        queue.offer(item)
        return evicted
    }
}

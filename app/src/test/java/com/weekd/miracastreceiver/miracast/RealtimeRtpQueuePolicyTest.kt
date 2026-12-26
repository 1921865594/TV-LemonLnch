package com.weekd.miracastreceiver.miracast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ArrayBlockingQueue

class RealtimeRtpQueuePolicyTest {
    @Test
    fun fullQueueEvictsOldestPacketAndKeepsNewest() {
        val queue = ArrayBlockingQueue<Int>(2)
        queue.add(10)
        queue.add(11)

        assertTrue(RealtimeRtpQueuePolicy.offerLatest(queue, 12))
        assertEquals(11, queue.poll())
        assertEquals(12, queue.poll())
    }

    @Test
    fun queueWithRoomDoesNotEvict() {
        val queue = ArrayBlockingQueue<Int>(2)
        queue.add(10)

        assertFalse(RealtimeRtpQueuePolicy.offerLatest(queue, 11))
        assertEquals(10, queue.poll())
        assertEquals(11, queue.poll())
    }

    @Test
    fun packetAgeUsesStrictTwoHundredMillisecondLimit() {
        assertFalse(RealtimeRtpQueuePolicy.isStale(1_000L, 1_200L))
        assertTrue(RealtimeRtpQueuePolicy.isStale(1_000L, 1_201L))
        assertFalse(RealtimeRtpQueuePolicy.isStale(1_351L, 1_200L))
    }
}

package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class LatestOnlyQueueTest {

    private val sent = mutableListOf<Int>()
    private val done = mutableListOf<() -> Unit>()
    private val queue = LatestOnlyQueue<Int> { value, finished -> sent += value; done += finished }

    @Test
    fun aFastWorkerGetsEverything() {
        for (i in 1..5) {
            queue.offer(i, i * 10L)
            // Like CameraX: the previous one ends when the next is handled.
            if (i > 1) done[i - 2]()
        }
        assertEquals(listOf(1, 2, 3, 4, 5), sent)
    }

    @Test
    fun aSlowWorkerSkipsToTheNewest() {
        for (i in 1..9) queue.offer(i, i * 10L)
        assertEquals(listOf(1, 2), sent)
        done[0]()
        assertEquals(listOf(1, 2, 9), sent)
        // Reporting twice changes nothing, and nothing old is left over.
        done[0]()
        done[1]()
        assertEquals(listOf(1, 2, 9), sent)
        queue.offer(10, 100)
        assertEquals(listOf(1, 2, 9, 10), sent)
    }

    @Test
    fun theLastValueAlwaysArrives() {
        for (i in 1..4) queue.offer(i, 0)
        done[0]()
        assertEquals(4, sent.last())
    }

    @Test
    fun aWorkerThatNeverAnswersDoesNotBlockForever() {
        for (i in 1..3) queue.offer(i, 0)
        assertEquals(listOf(1, 2), sent)
        queue.offer(4, LatestOnlyQueue.STUCK_MS)
        assertEquals(listOf(1, 2, 4), sent)
    }
}

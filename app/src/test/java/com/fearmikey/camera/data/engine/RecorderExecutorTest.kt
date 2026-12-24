package com.fearmikey.camera.data.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RecorderExecutorTest {

    private val pool = mutableListOf<ExecutorService>()

    private fun executor(threads: Int): RecorderExecutor {
        repeat(threads) { pool += Executors.newSingleThreadExecutor() }
        return RecorderExecutor(pool.map { thread -> { task: Runnable -> thread.execute(task) } })
    }

    @After
    fun stop() = pool.forEach { it.shutdownNow() }

    @Test
    fun runsEveryTaskOnceAndStartsThemInOrder() {
        val posted = mutableListOf<Runnable>()
        val post: (Runnable) -> Unit = { posted += it }
        val executor = RecorderExecutor(listOf(post, post))
        val ran = mutableListOf<Int>()
        repeat(5) { i -> executor.execute { ran += i } }
        posted.forEach { it.run() }
        assertEquals(listOf(0, 1, 2, 3, 4), ran)
    }

    @Test
    fun aBusyThreadDoesNotHoldUpTheOthersTasks() {
        val executor = executor(2)
        val release = CountDownLatch(1)
        val busy = CountDownLatch(1)
        executor.execute { busy.countDown(); release.await() }
        assertTrue(busy.await(5, TimeUnit.SECONDS))
        // Like audio buffers while a video frame is being written.
        val rest = CountDownLatch(20)
        repeat(20) { executor.execute { rest.countDown() } }
        assertTrue(rest.await(5, TimeUnit.SECONDS))
        release.countDown()
    }

    @Test
    fun manyTasksFromManyThreadsAllRunOnce() {
        val executor = executor(2)
        val counts = ConcurrentHashMap<Int, Int>()
        val done = CountDownLatch(4000)
        val senders = (0 until 4).map { s ->
            Thread {
                repeat(1000) { i -> executor.execute { counts.merge(s * 1000 + i, 1, Int::plus); done.countDown() } }
            }.apply { start() }
        }
        senders.forEach { it.join() }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.forEach { it.shutdown(); it.awaitTermination(5, TimeUnit.SECONDS) }
        assertEquals(4000, counts.size)
        assertTrue(counts.values.all { it == 1 })
    }
}

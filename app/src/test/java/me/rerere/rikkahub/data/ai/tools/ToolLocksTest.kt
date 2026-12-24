package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ToolLocksTest {

    @Test
    fun `waiting writer does not deadlock shared and exclusive callers`() = runBlocking {
        val key = "test-writer-race"
        val done = AtomicInteger(0)
        val all = (1..40).map { i ->
            async(Dispatchers.Default) {
                if (i % 3 == 0) {
                    ToolLocks.exclusive(key) {
                        delay(1)
                        done.incrementAndGet()
                    }
                } else {
                    ToolLocks.shared(key) {
                        delay(1)
                        done.incrementAndGet()
                    }
                }
            }
        }
        withTimeout(10_000) { all.awaitAll() }
        assertEquals(40, done.get())
    }

    @Test
    fun `cancelled waiter releases lane for others`() = runBlocking {
        val key = "test-cancel"
        val entered = AtomicInteger(0)
        withTimeout(10_000) {
            coroutineScope {
                // 先占住独占许可
                val holder = launch(Dispatchers.Default) {
                    ToolLocks.exclusive(key) { delay(500) }
                }
                delay(50)
                // 一个等待者被取消
                val victim = launch(Dispatchers.Default) {
                    ToolLocks.exclusive(key) { entered.incrementAndGet() }
                }
                delay(50)
                victim.cancelAndJoin()
                // 后面的等待者必须还能进入
                ToolLocks.exclusive(key) { entered.incrementAndGet() }
                holder.join()
            }
        }
        assertEquals(1, entered.get())
    }

    @Test
    fun `exclusive waits for shared readers`() = runBlocking {
        val key = "test-rw"
        val readers = AtomicInteger(0)
        val writerSees = AtomicInteger(-1)
        withTimeout(10_000) {
            coroutineScope {
                val rs = (1..5).map {
                    launch(Dispatchers.Default) {
                        ToolLocks.shared(key) {
                            readers.incrementAndGet()
                            delay(100)
                            readers.decrementAndGet()
                        }
                    }
                }
                delay(20)
                val w = launch(Dispatchers.Default) {
                    ToolLocks.exclusive(key) { writerSees.set(readers.get()) }
                }
                rs.forEach { it.join() }
                w.join()
            }
        }
        assertTrue(writerSees.get() == 0)
    }
}

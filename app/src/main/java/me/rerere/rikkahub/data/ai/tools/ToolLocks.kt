package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 工具调用的并发闸门。
 *
 * 同一 assistant turn 里多个 tool_call 是并行执行的，彼此不知道依赖。这个类给 env 工具加两层锁：
 *
 * - **target 车道**：读类操作拿共享许可（可以并发），`env_exec` / `env_bg` 拿独占许可。
 *   → 同一个容器上，命令执行不会和读文件交错；但读与读、读不同路径互不阻塞。
 * - **path 车道**：同一 (target, path) 的读/写互斥；不同路径完全并发。
 *
 * 注意：锁只防「交错」，不防「顺序」。同一轮并行发「写 + 读」，读仍可能先拿到锁看到旧内容；
 * 要保证「写完再读」的语义，用 codemode 脚本。
 *
 * 队列是严格 FIFO：每个等待者入队后由释放方在锁内「判许可 + 改状态 + 完成它的 signal」，
 * 被唤醒者不再重新竞争条件，避免多个等待者互相看着对方计数导致的丢失唤醒。
 */
object ToolLocks {

    private class Waiter(val exclusive: Boolean) {
        val signal = CompletableDeferred<Unit>()
        // 只有持 lane.mutex 时读写；被唤醒方拿到它即已获得对应许可
        var granted = false
    }

    private class Lane {
        val mutex = Mutex()
        var readers = 0
        var writer = false
        val waiters = ArrayDeque<Waiter>()
    }

    private val lanes = ConcurrentHashMap<String, Lane>()

    private fun lane(key: String): Lane = lanes.getOrPut(key) { Lane() }

    /** 持有 lane.mutex 时调用：尝试把队首的等待者转为持有者。 */
    private fun wakeLocked(l: Lane) {
        while (true) {
            val head = l.waiters.firstOrNull() ?: return
            if (head.exclusive) {
                if (l.writer || l.readers > 0) return
                l.waiters.removeFirst()
                l.writer = true
                head.granted = true
                head.signal.complete(Unit)
                return
            } else {
                if (l.writer) return
                // 唤醒队首所有连续的共享等待者
                while (true) {
                    val w = l.waiters.firstOrNull() ?: return
                    if (w.exclusive) break
                    l.waiters.removeFirst()
                    l.readers++
                    w.granted = true
                    w.signal.complete(Unit)
                }
                return
            }
        }
    }

    private fun releaseLocked(l: Lane, exclusive: Boolean) {
        if (exclusive) l.writer = false else l.readers--
        wakeLocked(l)
    }

    private suspend fun <T> withPermit(
        key: String,
        exclusive: Boolean,
        block: suspend () -> T,
    ): T {
        val l = lane(key)
        val waiter = Waiter(exclusive)
        var entered = false
        l.mutex.withLock {
            val canEnter = !l.writer && l.waiters.isEmpty() && (!exclusive || l.readers == 0)
            if (canEnter) {
                if (exclusive) l.writer = true else l.readers++
                entered = true
            } else {
                l.waiters.addLast(waiter)
            }
        }
        if (!entered) {
            try {
                waiter.signal.await()
            } catch (e: CancellationException) {
                // 被取消：可能还在队列里，也可能刚被授予许可。都要把许可还回去。
                withContext(NonCancellable) {
                    l.mutex.withLock {
                        if (waiter.granted) {
                            releaseLocked(l, exclusive)
                        } else {
                            l.waiters.remove(waiter)
                            wakeLocked(l)
                        }
                    }
                }
                throw e
            }
        }
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                l.mutex.withLock { releaseLocked(l, exclusive) }
            }
        }
    }

    /** 共享许可：多个持有者可以同时进入。 */
    suspend fun <T> shared(key: String, block: suspend () -> T): T =
        withPermit(key, exclusive = false, block)

    /** 独占许可：等所有共享持有者退出；期间新的任何请求排队。 */
    suspend fun <T> exclusive(key: String, block: suspend () -> T): T =
        withPermit(key, exclusive = true, block)

    suspend fun <T> withTargetShared(target: String, block: suspend () -> T): T =
        shared("target:$target", block)

    suspend fun <T> withTargetExclusive(target: String, block: suspend () -> T): T =
        exclusive("target:$target", block)

    suspend fun <T> withPath(target: String, path: String, block: suspend () -> T): T =
        exclusive("path:$target|$path", block)
}

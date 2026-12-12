package me.rerere.rikkahub.utils

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.InputStream

/**
 * 起子进程并按硬超时收尸。
 *
 * 旧写法的顺序是「先把输出读干净，再 waitFor(timeout)」：只要读不回来（su 等 magiskd 应答、
 * 孙进程吊着管道不关），waitFor 那行永远执行不到，进程和协程一起泄漏，最后整个 su 通道被占满。
 *
 * 这里改成：读流放在独立协程里持续消费，主流程按截止时间轮询（轮询用 delay，可被取消）；
 * 到点先杀整棵进程树、再关管道，读协程随之结束 —— 调用方永远能拿到结果。
 */
object ProcessExec {

    private const val TAG = "ProcessExec"
    private const val MAX_CAPTURE = 256 * 1024
    /** 进程退出后给读协程收尾的时间；孙进程吊着 fd 时不能再无限等。 */
    private const val READER_JOIN_MS = 2_000L
    private const val POLL_MS = 100L

    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
    )

    /**
     * 杀整棵进程树：先子孙后自己。
     *
     * 只能尽力而为 —— app 是普通 uid，杀不掉 root 子孙；但杀掉 su 本身会关掉它与 magiskd
     * 的 socket，magiskd 会顺带回收它拉起的 shell。
     */
    fun killTree(process: Process) {
        val pid = pidOf(process) ?: fallbackSuPid()
        if (pid != null && pid > 0) {
            for (child in descendantsOf(pid)) {
                runCatching { android.os.Process.killProcess(child.toInt()) }
            }
            // 子孙都发了信号，自己也一并复用同一个 pid 杀掉（destroyForcibly 会重传 SIGKILL）
        }
        runCatching { process.destroyForcibly() }
            .onFailure { Log.w(TAG, "killTree(self) failed: ${it.message}") }
    }

    /**
     * 取子进程 pid。
     *
     * Process.pid() 是 Java 9 / Android 33 才有的 API，minSdk 26 编译期拿不到，只能反射；
     * 拿不到返回 null，由 [fallbackSuPid] 善后。
     */
    private fun pidOf(process: Process): Long? {
        runCatching {
            val m = process.javaClass.getMethod("pid")
            return (m.invoke(process) as Number).toLong()
        }
        runCatching {
            val f = process.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            return (f.get(process) as Number).toLong()
        }
        return null
    }

    /**
     * 反射拿不到 pid 时的退路：找自己名下命令行以 su 开头的直接子进程。
     *
     * 看起来宽，但 su 子进程本来就是 app 自己拉起的；实在认错了也只是提前杀一个马上要退的 shell。
     */
    private fun fallbackSuPid(): Long? {
        val me = android.os.Process.myPid().toLong()
        return runCatching {
            File("/proc").listFiles()?.firstNotNullOfOrNull { dir ->
                val cur = dir.name.toLongOrNull() ?: return@firstNotNullOfOrNull null
                if (cur == me) return@firstNotNullOfOrNull null
                val stat = runCatching { File(dir, "stat").readText() }.getOrNull()
                    ?: return@firstNotNullOfOrNull null
                val close = stat.lastIndexOf(')')
                if (close < 0) return@firstNotNullOfOrNull null
                val ppid = stat.substring(close + 1).trim().split(' ').getOrNull(1)?.toLongOrNull()
                    ?: return@firstNotNullOfOrNull null
                if (ppid != me) return@firstNotNullOfOrNull null
                val cmd = runCatching { File(dir, "cmdline").readText() }.getOrNull() ?: return@firstNotNullOfOrNull null
                if (cmd.startsWith("su\u0000") || cmd == "su") cur else null
            }
        }.getOrNull()
    }

    /** stdout/stderr 合并读（su 的常见用法：错误和输出一起回来）。 */
    suspend fun runMerged(argv: Array<String>, stdin: String?, timeoutSec: Long): Result =
        execute(argv, stdin, timeoutSec, mergeStderr = true)

    /** stdout/stderr 分开读（execute_command 要分别回传）。 */
    suspend fun runSplit(argv: Array<String>, stdin: String?, timeoutSec: Long): Result =
        execute(argv, stdin, timeoutSec, mergeStderr = false)

    private suspend fun execute(
        argv: Array<String>,
        stdin: String?,
        timeoutSec: Long,
        mergeStderr: Boolean,
    ): Result = withContext(Dispatchers.IO) {
        val builder = ProcessBuilder(*argv)
        if (mergeStderr) builder.redirectErrorStream(true)
        val process = try {
            builder.start()
        } catch (e: Exception) {
            Log.w(TAG, "start ${argv.firstOrNull()} failed: ${e.message}")
            return@withContext Result(-1, "", "failed to start ${argv.firstOrNull()}: ${e.message}", false)
        }

        val out = StringBuilder()
        val err = StringBuilder()
        // 读协程挂在自己的 scope 上：主流程退出（含取消）时统一 cancel，不会留下孤儿协程
        val readerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val outJob = readerScope.launch { pump(process.inputStream, out) }
        val errJob = if (mergeStderr) null else readerScope.launch { pump(process.errorStream, err) }
        if (stdin != null) {
            readerScope.launch {
                runCatching { process.outputStream.use { it.write(stdin.toByteArray(Charsets.UTF_8)) } }
            }
        }

        var finished = false
        try {
            val deadline = System.currentTimeMillis() + timeoutSec * 1000
            while (true) {
                if (!process.isAlive) {
                    finished = true
                    break
                }
                if (System.currentTimeMillis() >= deadline) break
                delay(POLL_MS)
            }
        } finally {
            val timedOut = !finished
            if (timedOut) {
                killTree(process)
                Log.w(TAG, "killed after ${timeoutSec}s: ${argv.joinToString(" ").take(200)}")
            }
            // 关管道：孙进程可能继承并一直吊着 fd，不关读取协程就永远拿不到 EOF
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
            withTimeoutOrNull(READER_JOIN_MS) { outJob.join() }
            errJob?.let { withTimeoutOrNull(READER_JOIN_MS) { it.join() } }
            readerScope.cancel()
        }

        val timedOut = !finished
        val code = if (timedOut) -1 else runCatching { process.exitValue() }.getOrDefault(-1)
        val stdout = synchronized(out) { out.toString() }
        val stderr = synchronized(err) { err.toString() }
        Result(code, stdout, stderr, timedOut)
    }

    /** 持续消费流；超过 [MAX_CAPTURE] 后的内容只读不存，避免大输出撑爆内存。 */
    private fun pump(input: InputStream, sink: StringBuilder) {
        runCatching {
            input.bufferedReader().use { reader ->
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    synchronized(sink) {
                        val room = MAX_CAPTURE - sink.length
                        if (room > 0) sink.append(buf, 0, minOf(n, room))
                    }
                }
            }
        }
    }

    /** 从 /proc 里递归找子孙 pid（不依赖 ProcessHandle，Android 老版本也有）。 */
    private fun descendantsOf(pid: Long): List<Long> {
        val children = HashMap<Long, MutableList<Long>>()
        runCatching {
            File("/proc").listFiles()?.forEach { dir ->
                val cur = dir.name.toLongOrNull() ?: return@forEach
                val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return@forEach
                // comm 里可能带空格和括号，从最后一个 ')' 之后切；字段 3=state、4=ppid
                val close = stat.lastIndexOf(')')
                if (close < 0) return@forEach
                val ppid = stat.substring(close + 1).trim().split(' ').getOrNull(1)?.toLongOrNull()
                    ?: return@forEach
                children.getOrPut(ppid) { mutableListOf() }.add(cur)
            }
        }
        val result = mutableListOf<Long>()
        val stack = ArrayDeque<Long>(children[pid] ?: emptyList())
        while (stack.isNotEmpty()) {
            val cur = stack.removeFirst()
            result.add(cur)
            children[cur]?.let { stack.addAll(it) }
        }
        return result
    }
}

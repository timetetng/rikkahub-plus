package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.ProcessExec
import java.io.File
import java.io.RandomAccessFile
import kotlin.uuid.Uuid

/**
 * 后台任务看门狗 —— 跑完的活儿把结果送回它所属的会话。
 *
 * 支持三种 job：
 *   1. **脚本型**（env_bg 起的）：脚本收尾把 exit code 原子写进 `<name>.rc`，本类轮询那个文件。
 *   2. **进程型**（env_exec 前台等超时后交出来的）：进程句柄还在，本类起个协程等它退出、
 *      写 rc、再走同一套回传。日志就是那个进程的输出文件（logPathHost）。
 *   3. **ssh 型**：rc 在远端 `$HOME/.rh-bg/<name>.rc`，本类经容器的 ssh 去轮询（同一台
 *      ControlMaster 连接，轮询很便宜）。
 *
 * 回传策略（2026-12-06）：
 *   - 多个任务在 [BATCH_MS] 内先后结束 → 合并成一条消息（多张卡片），最多触发一次回复；
 *   - 只有 notifyMode=reply 的最终结果才触发模型回复；auto-detach 的 exec 任务默认 quiet；
 *   - 中间报告（notify_after）只插卡片、不触发回复，而且**不再停止观察**——任务最终结束时还会报一次。
 *
 * 在看的 job 落盘成 rh-watch-jobs.json —— 那就是「钩子」：进程被杀期间完成的任务不会丢，
 * 下次起来 init() 时补报（补报同样走合并）。
 */
class EnvJobWatcher(
    private val context: Context,
    private val appScope: AppScope,
    private val notifier: (Uuid, List<JobReport>) -> Unit,
) {
    companion object {
        private const val TAG = "EnvJobWatcher"

        /** 宿主侧 job 目录（root 目标直接写这里，容器经 bind 写同一份） */
        const val HOST_BG_DIR = "/data/local/tmp/rh-bg"

        /** termux 侧 job 目录的宿主视角（su 可读） */
        const val TERMUX_BG_DIR_HOST = "/data/user/0/com.termux/files/home/.rh-bg"

        /** 容器里看宿主 /data/local/tmp 的路径 */
        const val CONTAINER_HOST_TMP = "/mnt/hostlocal/tmp"

        /** ssh job 的 rc 用 `ssh:<alias>:<remotePath>` 表示（remotePath 可以是 $HOME/...） */
        const val SSH_RC_PREFIX = "ssh:"

        private const val POLL_MS = 5000L
        private const val BATCH_MS = 1200L
        /** 超过这个时间还没写 rc 的 job 视为失效（容器重启/进程被杀），静默丢掉，别永远占着 watching。 */
        private const val STALE_WATCH_MS = 6L * 3600 * 1000
        /** 被收养的进程型 job 最长活这么久，到点连进程树一起杀（同 STALE_WATCH_MS）。 */
        private const val MAX_DETACHED_MS = STALE_WATCH_MS
        private const val LOG_TAIL_LINES = 40
        private const val LOG_TAIL_CHARS = 4000
        private const val MARK_PREFIX = "__rc__ "
        private const val NAME_MARK_PREFIX = "__rcj__ "

        fun jobKey(target: String, container: String, name: String) = "$target:$container:$name"
    }

    /**
     * 回传内容。ChatService 会把它渲染成一条带工具卡片的助手消息
     * （复用 ChatMessageToolStep 的 UI：可折叠，日志默认收着，不刷屏）。
     */
    data class JobReport(
        val jobName: String,
        val target: String,
        val exitCode: String = "",
        val elapsedSec: Long = 0L,
        val logTail: String = "",
        val autoReply: Boolean = true,
        /** 中间报告：任务还在跑（notify_after 触发），只插卡片、不触发回复 */
        val interim: Boolean = false,
    )

    /** 一条待观察的 job。persist 到 files/rh-watch-jobs.json，就是跨进程的钩子。 */
    @Serializable
    data class WatchedJob(
        val name: String,
        val target: String,
        val container: String = "",
        val rcPathHost: String,
        val conversationId: String,
        val startedAt: Long,
        val deadlineSec: Long = 0L,
        val notifyMode: String = "reply",
        /** notify_after 的中间报告已经发过了，别重复发 */
        val interimReported: Boolean = false,
        /** 进程型 job：输出文件（app 可直读）。脚本型为空，日志按 target 去查。 */
        val logPathHost: String = "",
        /** 这个 job 用完就要删的临时文件（stdout/stderr/stdin 里没被当日志的那个）。 */
        val extraFiles: List<String> = emptyList(),
    )

    private val jobs = mutableListOf<WatchedJob>()
    private var loopRunning = false
    private val storeFile: File by lazy { File(context.filesDir, "rh-watch-jobs.json") }

    /** 待回传队列；同一会话 1.2s 内完成的任务合并成一条消息。 */
    private data class PendingReport(val conversationId: Uuid, val report: JobReport)
    private val pendingReports = mutableListOf<PendingReport>()
    private var flushScheduled = false

    /** 进程启动时调一次：把上一次的钩子捡回来，顺手补报已经跑完的。 */
    fun init() {
        val loaded = runCatching {
            if (!storeFile.exists()) emptyList()
            else JsonInstant.decodeFromString(ListSerializer(WatchedJob.serializer()), storeFile.readText())
        }.getOrElse {
            Log.w(TAG, "init: cannot read ${storeFile.name}: ${it.message}")
            emptyList()
        }
        // 先捡回钩子再清临时文件：还在看的 job 的输出/附件不能被当成垃圾删掉
        cleanupStaleTempFiles(keep = loaded.flatMap { listOf(it.logPathHost) + it.extraFiles })
        synchronized(jobs) {
            jobs.clear()
            jobs.addAll(loaded)
        }
        if (loaded.isNotEmpty()) {
            Log.i(TAG, "init: ${loaded.size} pending job(s) recovered")
            ensureLoop()
        }
    }

    /**
     * 清理 cache 里过期的 rh-exec-* 临时文件。
     *
     * 这些文件以前只有正常跑完才会删：超时转后台时 .out 被留作日志，.err/.in 就永久留在
     * cache 里（曾累计 292 个）。跨进程也没人扫。启动时清一遍一小时前的就算兜底。
     */
    private fun cleanupStaleTempFiles(keep: List<String> = emptyList()) {
        runCatching {
            val cache = context.cacheDir ?: return@runCatching
            val cutoff = System.currentTimeMillis() - 3600_000L
            val keepSet = keep.filter { it.isNotEmpty() }.map { File(it).name }.toSet()
            val files = cache.listFiles { f -> f.isFile && f.name.startsWith("rh-exec-") } ?: return@runCatching
            var n = 0
            files.forEach {
                if (it.name !in keepSet && it.lastModified() < cutoff && it.delete()) n++
            }
            if (n > 0) Log.i(TAG, "cleaned $n stale rh-exec temp file(s)")
        }.onFailure { Log.w(TAG, "cleanupStaleTempFiles failed: ${it.message}") }
    }

    /** 登记一条脚本型 job（env_bg 启动成功后调）。 */
    fun register(job: WatchedJob) {
        synchronized(jobs) {
            jobs.removeAll { jobKey(it.target, it.container, it.name) == jobKey(job.target, job.container, job.name) }
            jobs.add(job)
        }
        persist()
        ensureLoop()
        Log.i(TAG, "register: ${job.target}/${job.container}/${job.name} -> conversation ${job.conversationId}")
    }

    /**
     * 收养一个还在跑的前台进程（env_exec 等超时了但命令没结束）。
     *
     * 进程继续跑、输出继续写它自己的文件；这里只等它退出，然后写 rc 走常规回传。
     * 调用方不要再 kill 这个进程。
     */
    fun adoptProcess(
        process: Process,
        name: String,
        target: String,
        container: String,
        conversationId: Uuid,
        logPathHost: String,
        startedAt: Long,
        deadlineSec: Long = 0L,
        notifyMode: String = "reply",
        extraFiles: List<String> = emptyList(),
    ) {
        val rcFile = File(context.filesDir, "rh-rc/$name.rc")
        runCatching {
            rcFile.parentFile?.mkdirs()
            rcFile.delete()
        }
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val adoptStartedAt = System.currentTimeMillis()
                while (process.isAlive) {
                    delay(500)
                    // 去看门狗的进程同样不能无限活：卡死的 su 会一直 isAlive，把它当作
                    // 超长寿任务直接杀跳，否则它就是下一次 su 通道卡死的种子。
                    if (System.currentTimeMillis() - adoptStartedAt > MAX_DETACHED_MS) {
                        Log.w(TAG, "adoptProcess($name): still alive after ${MAX_DETACHED_MS / 3600_000}h, killing tree")
                        ProcessExec.killTree(process)
                        break
                    }
                }
                val code = runCatching { process.exitValue() }.getOrDefault(-1)
                rcFile.parentFile?.mkdirs()
                rcFile.writeText(code.toString())
            }.onFailure { Log.w(TAG, "adoptProcess($name) wait failed: ${it.message}") }
        }
        register(
            WatchedJob(
                name = name,
                target = target,
                container = container,
                rcPathHost = rcFile.absolutePath,
                conversationId = conversationId.toString(),
                startedAt = startedAt,
                deadlineSec = deadlineSec,
                notifyMode = notifyMode,
                logPathHost = logPathHost,
                extraFiles = extraFiles,
            )
        )
    }

    /** env_log 对同一个 running job 的限频：60s 内只允许看一次，防止轮询。 */
    private val pollTimes = mutableMapOf<String, Long>()

    fun isWatching(name: String): Boolean = synchronized(jobs) { jobs.any { it.name == name } }

    fun allowPoll(name: String, minGapMs: Long = 60_000L): Boolean = synchronized(pollTimes) {
        val now = System.currentTimeMillis()
        val last = pollTimes[name]
        if (last != null && now - last < minGapMs) {
            false
        } else {
            pollTimes[name] = now
            true
        }
    }

    /** 当前还在看的 job。 */
    fun snapshot(): List<WatchedJob> = synchronized(jobs) { jobs.toList() }

    /**
     * 模型已经通过 env_log 读到这个任务结束了 —— 结果已经在上下文里，
     * 别再插一张卡片、更别再触发一次回复。
     */
    fun markDelivered(name: String, target: String) {
        val hit = synchronized(jobs) {
            val m = jobs.filter { it.name == name && it.target == target }
            jobs.removeAll(m)
            m
        }
        if (hit.isEmpty()) return
        synchronized(pollTimes) { hit.forEach { pollTimes.remove(it.name) } }
        persist()
        appScope.launch {
            hit.forEach { removeMark(it) }
        }
        Log.i(TAG, "delivered by env_log: $target/$name")
    }

    private fun remove(job: WatchedJob, deleteMark: Boolean) {
        synchronized(jobs) { jobs.remove(job) }
        persist()
        appScope.launch {
            if (deleteMark) removeMark(job)
            if (job.logPathHost.isNotEmpty()) runCatching { File(job.logPathHost).delete() }
            job.extraFiles.forEach { p -> runCatching { File(p).delete() } }
        }
    }

    private suspend fun removeMark(job: WatchedJob) {
        if (job.rcPathHost.startsWith(SSH_RC_PREFIX)) {
            val (alias, path) = parseSshPath(job.rcPathHost) ?: return
            runSsh(alias, "rm -f \"$path\" 2>/dev/null", 15L)
        } else {
            runSu("rm -f ${shq(job.rcPathHost)}", 10L)
        }
    }

    private fun persist() {
        runCatching {
            val snapshot = synchronized(jobs) { jobs.toList() }
            storeFile.writeText(
                JsonInstant.encodeToString(ListSerializer(WatchedJob.serializer()), snapshot)
            )
        }.onFailure { Log.w(TAG, "persist failed: ${it.message}") }
    }

    private fun ensureLoop() {
        if (loopRunning) return
        loopRunning = true
        appScope.launch {
            try {
                while (true) {
                    val snapshot = snapshot()
                    if (snapshot.isEmpty()) break
                    runCatching { tick(snapshot) }
                        .onFailure { Log.w(TAG, "tick failed: ${it.message}") }
                    delay(POLL_MS)
                }
            } finally {
                loopRunning = false
                // register 恰好发生在退出判定之后时，补一次
                if (snapshot().isNotEmpty()) ensureLoop()
            }
        }
    }

    private suspend fun tick(snapshot: List<WatchedJob>) {
        val marks = readMarks(snapshot)
        val now = System.currentTimeMillis()
        for (job in snapshot) {
            val rc = marks[job.rcPathHost]
            val overdue = job.deadlineSec > 0 && now - job.startedAt >= job.deadlineSec * 1000
            if (rc == null && now - job.startedAt > STALE_WATCH_MS) {
                remove(job, deleteMark = true)
                Log.i(TAG, "dropped stale job: ${job.target}/${job.container}/${job.name}")
                continue
            }
            if (rc == null && !overdue) continue

            val elapsed = (now - job.startedAt) / 1000
            val tail = readLogTail(job)

            if (rc == null) {
                // 中间报告：只报一次，任务还在跑；不要 remove，最终结束还要报
                if (job.interimReported) continue
                markInterim(job)
                queueReport(
                    Uuid.parse(job.conversationId),
                    JobReport(
                        jobName = job.name,
                        target = targetLabel(job),
                        exitCode = "",
                        elapsedSec = elapsed,
                        logTail = tail.ifBlank { "(空)" } + "\n\n（任务还在跑，需要时用 env_log 继续看）",
                        autoReply = false,
                        interim = true,
                    )
                )
                Log.i(TAG, "interim reported: ${job.target}/${job.name}")
                continue
            }

            remove(job, deleteMark = true)
            queueReport(
                Uuid.parse(job.conversationId),
                JobReport(
                    jobName = job.name,
                    target = targetLabel(job),
                    exitCode = rc.trim(),
                    elapsedSec = elapsed,
                    logTail = tail.ifBlank { "(空)" },
                    autoReply = job.notifyMode == "reply",
                )
            )
            Log.i(TAG, "reported: ${job.target}/${job.name} (rc=$rc)")
        }
    }

    private fun markInterim(job: WatchedJob) {
        synchronized(jobs) {
            val i = jobs.indexOfFirst {
                it.name == job.name && it.target == job.target && it.container == job.container
            }
            if (i >= 0) jobs[i] = jobs[i].copy(interimReported = true)
        }
        persist()
    }

    /**
     * 合并窗口：任务结束先入队，[BATCH_MS] 后一次性交给 ChatService。
     * 同一个会话的多张卡片合成一条消息，最多触发一次回复。
     */
    private fun queueReport(conversationId: Uuid, report: JobReport) {
        synchronized(pendingReports) { pendingReports.add(PendingReport(conversationId, report)) }
        if (flushScheduled) return
        flushScheduled = true
        appScope.launch {
            delay(BATCH_MS)
            flushReports()
        }
    }

    private fun flushReports() {
        val batch = synchronized(pendingReports) {
            val b = pendingReports.toList()
            pendingReports.clear()
            b
        }
        flushScheduled = false
        batch.groupBy { it.conversationId }.forEach { (cid, items) ->
            runCatching { notifier(cid, items.map { it.report }) }
                .onFailure { Log.w(TAG, "notify failed: ${it.message}") }
        }
        val more = synchronized(pendingReports) { pendingReports.isNotEmpty() }
        if (more) {
            flushScheduled = true
            appScope.launch {
                delay(BATCH_MS)
                flushReports()
            }
        }
    }

    private fun targetLabel(job: WatchedJob): String =
        if (job.target == "arch") "arch:${job.container}"
        else if (job.target == "ssh") "ssh:${job.container}"
        else job.target

    private fun parseSshPath(s: String): Pair<String, String>? {
        if (!s.startsWith(SSH_RC_PREFIX)) return null
        val rest = s.removePrefix(SSH_RC_PREFIX)
        val i = rest.indexOf(':')
        if (i <= 0) return null
        return rest.substring(0, i) to rest.substring(i + 1)
    }

    /**
     * 读 rc 标记。app 自己写得进去的（进程型 job 的 rc 在 app 私有目录）直接读，
     * 剩下的（/data/local/tmp、termux home）走一条 su 批量读；ssh 走一条 ssh 批量读。
     */
    private suspend fun readMarks(list: List<WatchedJob>): Map<String, String> {
        if (list.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, String>()
        val needSu = mutableListOf<WatchedJob>()
        val needSsh = mutableListOf<WatchedJob>()
        for (job in list) {
            if (job.rcPathHost.startsWith(SSH_RC_PREFIX)) {
                needSsh.add(job)
                continue
            }
            val direct = runCatching {
                val f = File(job.rcPathHost)
                if (f.exists() && f.canRead()) f.readText() else null
            }.getOrNull()
            if (direct != null) result[job.rcPathHost] = direct else needSu.add(job)
        }

        if (needSu.isNotEmpty()) {
            val paths = needSu.joinToString(" ") { shq(it.rcPathHost) }
            val script = "for p in $paths; do [ -f \"\$p\" ] && printf '%s%s=%s\\n' '$MARK_PREFIX' \"\$p\" \"\$(cat \"\$p\")\"; done\n"
            val out = runSu(script, 20L)
            out.lineSequence().mapNotNull { line ->
                val i = line.indexOf(MARK_PREFIX)
                if (i < 0) return@mapNotNull null
                val rest = line.substring(i + MARK_PREFIX.length)
                val eq = rest.indexOf('=')
                if (eq <= 0) return@mapNotNull null
                rest.substring(0, eq) to rest.substring(eq + 1)
            }.forEach { (path, rc) -> result[path] = rc }
        }

        // ssh：按 alias 分组，一条 ssh 连接把该主机所有 job 的 rc 读回来
        needSsh.groupBy { parseSshPath(it.rcPathHost)?.first ?: "" }.forEach { (alias, group) ->
            if (alias.isEmpty()) return@forEach
            val script = buildString {
                append("for n in ").append(group.joinToString(" ") { shq(it.name) }).append("; do\n")
                append("  p=\"\$HOME/.rh-bg/\$n.rc\"\n")
                append("  [ -f \"\$p\" ] && printf '%s%s=%s\\n' '").append(NAME_MARK_PREFIX).append("' \"\$n\" \"\$(cat \"\$p\")\"\n")
                append("done\n")
            }
            val out = runSsh(alias, script, 25L)
            out.lineSequence().mapNotNull { line ->
                val i = line.indexOf(NAME_MARK_PREFIX)
                if (i < 0) return@mapNotNull null
                val rest = line.substring(i + NAME_MARK_PREFIX.length)
                val eq = rest.indexOf('=')
                if (eq <= 0) return@mapNotNull null
                rest.substring(0, eq) to rest.substring(eq + 1)
            }.forEach { (name, rc) ->
                val job = group.firstOrNull { it.name == name } ?: return@forEach
                result[job.rcPathHost] = rc
            }
        }
        return result
    }

    private suspend fun readLogTail(job: WatchedJob): String {
        if (job.logPathHost.isNotEmpty()) {
            return tailOfFile(File(job.logPathHost))
        }
        if (job.target == "ssh") {
            val alias = parseSshPath(job.rcPathHost)?.first ?: job.container
            val out = runSsh(
                alias,
                "tail -n $LOG_TAIL_LINES \"\$HOME/.rh-bg/${job.name}.log\" 2>&1",
                30L,
            )
            return if (out.length <= LOG_TAIL_CHARS) out.trim()
            else out.takeLast(LOG_TAIL_CHARS).trim() + "\n...[已截断]"
        }
        val cmd = when (job.target) {
            "arch" -> "WS_NAME=${shq(job.container)} /data/local/ws log ${shq(job.name)} $LOG_TAIL_LINES 2>&1"
            "termux" -> "tail -n $LOG_TAIL_LINES ${shq("$TERMUX_BG_DIR_HOST/${job.name}.log")} 2>&1"
            else -> "tail -n $LOG_TAIL_LINES ${shq("$HOST_BG_DIR/${job.name}.log")} 2>&1"
        }
        val out = runSu(cmd, 30L)
        return if (out.length <= LOG_TAIL_CHARS) out.trim()
        else out.takeLast(LOG_TAIL_CHARS).trim() + "\n...[已截断]"
    }

    /** 读文件尾部（大文件只读尾巴，别把内存吃满） */
    private fun tailOfFile(f: File, maxBytes: Int = LOG_TAIL_CHARS * 4): String {
        if (!f.exists() || !f.isFile) return ""
        return runCatching {
            val text = if (f.length() <= maxBytes) f.readText()
            else RandomAccessFile(f, "r").use { raf ->
                raf.seek(f.length() - maxBytes)
                val buf = ByteArray(maxBytes)
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
            if (text.length <= LOG_TAIL_CHARS) text.trim()
            else "...[已截断]\n" + text.takeLast(LOG_TAIL_CHARS).trim()
        }.getOrDefault("")
    }

    private suspend fun runSu(script: String, timeoutSec: Long): String = withContext(Dispatchers.IO) {
        val res = ProcessExec.runMerged(arrayOf("su", "-c", script), null, timeoutSec)
        if (res.timedOut) Log.w(TAG, "runSu timed out after ${timeoutSec}s: ${script.take(120)}")
        res.stdout
    }

    /** 在容器里执行脚本（ssh 客户端和 ~/.ssh 配置都在 arch 容器里）。 */
    private suspend fun runContainer(script: String, timeoutSec: Long): String = withContext(Dispatchers.IO) {
        val res = ProcessExec.runMerged(
            arrayOf("su", "-c", "/data/local/exec-tool.sh arch"),
            script,
            timeoutSec,
        )
        if (res.timedOut) Log.w(TAG, "runContainer timed out after ${timeoutSec}s: ${script.take(120)}")
        res.stdout
    }

    /** 经容器 ssh 到远端跑脚本；alias 来自 env_bg 的 target=ssh:<alias>。 */
    private suspend fun runSsh(alias: String, script: String, timeoutSec: Long): String {
        if (alias.isEmpty() || alias.startsWith("-")) return ""
        var delim = "__RH_JOB_SSH_EOF__"
        while (script.contains(delim)) delim += "_X"
        val body = buildString {
            append("mkdir -p /root/.ssh/cm && chmod 700 /root/.ssh/cm\n")
            append("ssh -T -o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=30 ")
            append("-o ControlMaster=auto -o ControlPath=/root/.ssh/cm/%C -o ControlPersist=60 ")
            append(shq(alias)).append(" -- bash -s <<'").append(delim).append("'\n")
            append(script)
            if (!script.endsWith("\n")) append("\n")
            append(delim).append("\n")
        }
        return runContainer(body, timeoutSec)
    }

    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}

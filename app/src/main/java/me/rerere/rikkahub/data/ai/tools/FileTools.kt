package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * 同一文件的「读 -> 改 -> 写」串行化。
 *
 * 模型会在一条消息里并发发出多个 file 调用：同一文件的两个 patch 同批到达时，
 * 两边都读到改动前的快照，后写的把先写的冲掉（此前记成「FUSE 缓存 / patch 拿到陈旧快照」，
 * 其实是并发，不是缓存）。这里按 canonical path 加锁，把 read-modify-write 整段圈住，
 * 思路同 opencode 的 per-file Semaphore、pi-mono 的 withFileMutationQueue。
 * 只增不删：条目数 = 进程内碰过的文件数，可忽略。
 */
private val fileMutationLocks = ConcurrentHashMap<String, ReentrantLock>()

private fun <T> withFileLock(file: File, block: () -> T): T {
    val key = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
    val lock = fileMutationLocks.computeIfAbsent(key) { ReentrantLock() }
    lock.lock()
    try {
        return block()
    } finally {
        lock.unlock()
    }
}

/**
 * 文件操作工具 — 统一 file 工具，通过 action 参数选择操作。
 */
fun createFileTools(
    context: Context? = null,
    workspaceDir: String = "/storage/emulated/0/Download",
): List<Tool> {
    val defaultDir = workspaceDir
    val ownedAliases = appOwnedAliases(context)

    fun resolveFile(path: String): File {
        resolveOwnedPath(path, ownedAliases)?.let { return it }
        val f = File(path)
        if (f.exists() || path.startsWith("/")) return f
        val fallback = File(defaultDir, path).normalize()
        val canonicalDownload = File(defaultDir).canonicalPath
        val canonicalFallback = fallback.canonicalPath
        return if (canonicalFallback.startsWith(canonicalDownload)) fallback
        else File(defaultDir, fallback.name).normalize()
    }

    fun resolveDestPath(path: String): File {
        resolveOwnedPath(path, ownedAliases)?.let { return it }
        val f = File(path)
        if (path.startsWith("/")) return f
        val fallback = File(defaultDir, path).normalize()
        val canonicalDownload = File(defaultDir).canonicalPath
        val canonicalFallback = fallback.canonicalPath
        return if (canonicalFallback.startsWith(canonicalDownload)) fallback
        else File(defaultDir, fallback.name).normalize()
    }

    return listOf(
        Tool(
            name = "file",
            description = buildString {
                appendLine("File operations: read, write, patch, list, search, copy, move, mkdir, delete.")
                appendLine()
                appendLine("Use this tool for all file system operations — reading code, writing files, searching content, and managing directories.")
                appendLine()
                appendLine("When to use:")
                appendLine("- Read file contents with optional offset/limit pagination")
                appendLine("- Reading an image file (png/jpg/jpeg/gif/webp/bmp/heic/heif/avif) returns the image itself, not bytes")
                appendLine("- Write or overwrite files with text content")
                appendLine("- Patch files using surgical find-and-replace (old_string → new_string)")
                appendLine("- List directory contents with file sizes")
                appendLine("- Search files by name glob or text/regex content search")
                appendLine("- Copy, move, create directories, or delete files/directories")
                appendLine()
                appendLine("When NOT to use:")
                appendLine("- Shell commands (use execute_command)")
                appendLine()
                appendLine("Args:")
                appendLine("- action: read|write|patch|list|search|copy|move|mkdir|delete")
                appendLine("- path: File path (read, write, patch, mkdir, delete)")
                appendLine("- source/destination: Source and dest paths (copy, move)")
                appendLine("- content: Text content to write (write)")
                appendLine("- old_string/new_string/replace_all: Find-and-replace (patch)")
                appendLine("- edits: array of {old_string,new_string} — several non-overlapping changes in ONE call; use this instead of two parallel patches")
                appendLine("- offset/limit: Line range for paginated read (read)")
                appendLine("- dir: Directory to list (alias: path). Required for list — no implicit Download default")
                appendLine("- mode/pattern/root: Search parameters (search)")
                appendLine("- file_pattern/use_regex/context: Advanced search options")
                appendLine()
                appendLine("Same-turn ordering: tool calls issued in one assistant turn run concurrently with no ordering. A read issued alongside a write may see the old file or miss it — read in a later turn, or use the codemode tool to order them in one script.")
                appendLine()
                appendLine("Absolute paths work as-is. Relative paths resolve to ${defaultDir}.")
                appendLine("This app's own dirs are auto-mapped: /storage/emulated/0/Android/data/<pkg>/..., /data/media/0/Android/data/<pkg>/... and /data/user/0/<pkg>/... all work.")
                appendLine()
                appendLine("Sandbox note: this tool runs inside the app process and can only reliably read/write the app's own data dirs (its internal files, and Android/data/<pkg>). Shared storage (/storage/emulated/0), container paths, and other apps' data need env_read_file / env_write_file / env_exec.")
            },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("action", buildJsonObject {
                            put("type", "string")
                            put("enum", buildJsonArray {
                                add("read"); add("write"); add("list"); add("search")
                                add("copy"); add("move"); add("mkdir"); add("delete"); add("patch")
                            })
                            put("description", "Operation to perform")
                        })
                        put("path", buildJsonObject {
                            put("type", "string")
                            put("description", "File or directory path. Used by: read, write, list, mkdir, delete")
                        })
                        put("source", buildJsonObject {
                            put("type", "string")
                            put("description", "Source path. Used by: copy, move")
                        })
                        put("destination", buildJsonObject {
                            put("type", "string")
                            put("description", "Destination path. Used by: copy, move")
                        })
                        put("content", buildJsonObject {
                            put("type", "string")
                            put("description", "Text content to write. Used by: write")
                        })
                        put("offset", buildJsonObject {
                            put("type", "integer")
                            put("description", "Starting line (1-indexed). Used by: read (default: 1)")
                        })
                        put("limit", buildJsonObject {
                            put("type", "integer")
                            put("description", "Max lines to read. Used by: read (default: 2000)")
                        })
                        put("dir", buildJsonObject {
                            put("type", "string")
                            put("description", "Directory to list. Used by: list (default: ${defaultDir})")
                        })
                        // search params
                        put("mode", buildJsonObject {
                            put("type", "string")
                            put("enum", buildJsonArray { add("name"); add("content") })
                            put("description", "Search mode. Used by: search (default: name)")
                        })
                        put("pattern", buildJsonObject {
                            put("type", "string")
                            put("description", "Search pattern (glob for name mode, text/regex for content mode). Used by: search")
                        })
                        put("root", buildJsonObject {
                            put("type", "string")
                            put("description", "Directory to search under. Used by: search")
                        })
                        put("max_results", buildJsonObject {
                            put("type", "integer")
                            put("description", "Max results. Used by: search (default: 20, max: 100)")
                        })
                        put("old_string", buildJsonObject {
                            put("type", "string")
                            put("description", "Exact text to find and replace. Used by: patch. Must be unique in file (set replace_all=true for all occurrences).")
                        })
                        put("new_string", buildJsonObject {
                            put("type", "string")
                            put("description", "Replacement text. Used by: patch (default: empty string = delete matched text)")
                        })
                        put("replace_all", buildJsonObject {
                            put("type", "boolean")
                            put("description", "Replace all occurrences instead of requiring unique match. Used by: patch (default: false)")
                        })

                        put("edits", buildJsonObject {
                            put("type", "array")
                            put("description", "Several non-overlapping replacements applied to the ORIGINAL file in ONE call — prefer this over firing two patches in parallel (both read the same snapshot and one clobbers the other). Each item: {old_string, new_string}. Each old_string must match uniquely and must not overlap the others; merge nearby changes into a single item. When present, old_string/new_string are ignored.")
                            put("items", buildJsonObject {
                                put("type", "object")
                                put("properties", buildJsonObject {
                                    put("old_string", buildJsonObject { put("type", "string") })
                                    put("new_string", buildJsonObject { put("type", "string") })
                                })
                            })
                        })
                        put("type_filter", buildJsonObject {
                            put("type", "string")
                            put("enum", buildJsonArray { add("all"); add("file"); add("dir") })
                            put("description", "Filter by type. Used by: search mode=name")
                        })
                        put("file_pattern", buildJsonObject {
                            put("type", "string")
                            put("description", "Only search files matching this glob. Used by: search mode=content")
                        })
                        put("use_regex", buildJsonObject {
                            put("type", "boolean")
                            put("description", "Use regex for pattern. Used by: search mode=content")
                        })
                        put("context", buildJsonObject {
                            put("type", "integer")
                            put("description", "Context lines before/after match. Used by: search mode=content (default: 2)")
                        })
                    },
                    required = listOf("action"),
                )
            },
            execute = { args ->
                try {
                val obj = args.jsonObject
                val action = obj["action"]?.jsonPrimitive?.contentOrNull ?: error("action required")
                val ignored = obj.keys - ACTION_PARAMS[action].orEmpty() - "action"
                val warn = if (ignored.isEmpty()) "" else
                    "note: ignored parameter(s) ${ignored.joinToString(", ")} — not valid for action=$action\n"

                val parts = when (action) {
                    "read" -> {
                        val path = obj["path"]?.jsonPrimitive?.content ?: error("path required")
                        val file = resolveFile(path)
                        if (!file.exists()) error(fileMissingHint(path, context))
                        if (!file.canRead()) error(filePermissionHint(path))
                        if (file.isDirectory) {
                            val listing = file.listFiles()?.map { f ->
                                val icon = if (f.isDirectory) "📁" else "📄"
                                val size = if (f.isFile) " (${formatSize(f.length())})" else ""
                                "$icon ${f.name}$size"
                            }?.joinToString("\n") ?: "(empty)"
                            listOf(UIMessagePart.Text("[${file.absolutePath}] 目录内容:\n$listing"))
                        } else {
                            val imageMime = sniffImageMime(file)
                            if (imageMime != null) {
                                if (file.length() > MAX_IMAGE_READ_BYTES) {
                                    error(
                                        "Image is ${formatSize(file.length())} (> ${formatSize(MAX_IMAGE_READ_BYTES)}), too large to read. " +
                                            "Downscale it first (e.g. image-desk imgdo.py resize 1568)."
                                    )
                                }
                                val image = saveImageAsChatPart(file.readBytes(), imageMime, file.name)
                                listOf(
                                    image,
                                    imageReadMeta(file.absolutePath, file.length(), imageMime),
                                )
                            } else {
                                val offset = obj["offset"]?.jsonPrimitive?.intOrNull ?: 1
                                val limit = obj["limit"]?.jsonPrimitive?.intOrNull ?: READ_MAX_LINES
                                listOf(UIMessagePart.Text(readFileWindow(file, offset, limit)))
                            }
                        }
                    }
                    "write" -> {
                        val rawPath = obj["path"]?.jsonPrimitive?.content ?: error("path required")
                        val content = obj["content"]?.jsonPrimitive?.content ?: error("content required")
                        val path = resolveDestPath(rawPath)
                        path.parentFile?.mkdirs()
                        withFileLock(path) { path.writeText(content) }
                        listOf(UIMessagePart.Text("OK: wrote ${content.length} bytes to ${path.absolutePath}"))
                    }
                    "list" -> {
                        val dirPath = obj["dir"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                            ?: obj["path"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                            ?: error("action=list requires dir (alias: path); the implicit Download default was removed. e.g. {\"action\":\"list\",\"dir\":\"/data/user/0/me.rerere.rikkahub/files\"}")
                        val dir = resolveFile(dirPath)
                        if (!dir.exists()) error(fileMissingHint(dirPath, context))
                        if (!dir.isDirectory) error("Not a directory: $dirPath (use action=read for a file)")
                        val rawEntries = dir.listFiles()
                            ?: error(filePermissionHint(dirPath) + " (listing was refused by the filesystem)")
                        val entries = rawEntries.sortedBy { it.name }
                        val listing = buildString {
                            appendLine("Contents of ${dir.absolutePath} (${entries.size} items):")
                            appendLine()
                            for (f in entries) {
                                val prefix = if (f.isDirectory) "📁" else "📄"
                                val size = if (f.isFile) " (${formatSize(f.length())})" else ""
                                appendLine("$prefix ${f.name}$size")
                            }
                        }
                        listOf(UIMessagePart.Text(listing))
                    }
                    "copy" -> {
                        val source = obj["source"]?.jsonPrimitive?.content ?: error("source required")
                        val dest = obj["destination"]?.jsonPrimitive?.content ?: error("destination required")
                        val srcFile = resolveFile(source)
                        if (!srcFile.exists()) error(fileMissingHint(source, context))
                        val dstFile = resolveDestPath(dest)
                        dstFile.parentFile?.mkdirs()
                        if (srcFile.isDirectory) {
                            srcFile.copyRecursively(dstFile, overwrite = true)
                        } else {
                            srcFile.copyTo(dstFile, overwrite = true)
                        }
                        listOf(UIMessagePart.Text("OK: copied $source → $dest"))
                    }
                    "move" -> {
                        val source = obj["source"]?.jsonPrimitive?.content ?: error("source required")
                        val dest = obj["destination"]?.jsonPrimitive?.content ?: error("destination required")
                        val srcFile = resolveFile(source)
                        if (!srcFile.exists()) error(fileMissingHint(source, context))
                        val dstFile = resolveDestPath(dest)
                        dstFile.parentFile?.mkdirs()
                        if (!srcFile.renameTo(dstFile)) {
                            if (srcFile.isDirectory) {
                                srcFile.copyRecursively(dstFile, overwrite = true)
                                srcFile.deleteRecursively()
                            } else {
                                srcFile.copyTo(dstFile, overwrite = true)
                                srcFile.delete()
                            }
                        }
                        listOf(UIMessagePart.Text("OK: moved $source → $dest"))
                    }
                    "mkdir" -> {
                        val path = obj["path"]?.jsonPrimitive?.content ?: error("path required")
                        val dir = resolveDestPath(path)
                        if (dir.exists() && dir.isDirectory) {
                            listOf(UIMessagePart.Text("Directory already exists: $path"))
                        } else {
                            val created = dir.mkdirs()
                            if (created) listOf(UIMessagePart.Text("OK: created directory $path"))
                            else error("Failed to create directory: $path")
                        }
                    }
                    "delete" -> {
                        val path = obj["path"]?.jsonPrimitive?.content ?: error("path required")
                        val file = resolveFile(path)
                        if (!file.exists()) error(fileMissingHint(path, context))
                        if (!file.canWrite()) error(filePermissionHint(path))
                        val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
                        if (deleted) {
                            listOf(UIMessagePart.Text("OK: deleted ${if (file.isDirectory) "directory" else "file"} $path"))
                        } else error("Failed to delete: $path")
                    }
                    "patch" -> {
                        val path = obj["path"]?.jsonPrimitive?.content ?: error("path required")
                        val replaceAll = obj["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                        val edits = parseTextEdits(obj)
                        if (replaceAll && edits.size > 1) {
                            error("replace_all applies only to the single old_string/new_string form; use edits[] for several changes")
                        }
                        val file = resolveFile(path)
                        if (!file.exists()) error(fileMissingHint(path, context))
                        val result = withFileLock(file) {
                            val r = applyTextEdits(file.readText(), edits, replaceAll)
                            file.writeText(r.text)
                            r
                        }
                        val where = if (result.lines.isEmpty()) "" else " (line ${result.lines.joinToString(", ")})"
                        listOf(UIMessagePart.Text("Patched $path: ${result.count} replacement(s)$where"))
                    }
                    "search" -> {
                        val mode = obj["mode"]?.jsonPrimitive?.contentOrNull ?: "name"
                        val pattern = obj["pattern"]?.jsonPrimitive?.contentOrNull ?: error("pattern required")
                        val root = obj["root"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                            ?: obj["path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                            ?: error("action=search requires root (alias: path); the implicit Download default was removed. e.g. {\"action\":\"search\",\"pattern\":\"*.md\",\"root\":\"/data/user/0/me.rerere.rikkahub/files\"}")
                        val maxResults = (obj["max_results"]?.jsonPrimitive?.intOrNull ?: 20).coerceIn(1, 100)
                        val rootDir = resolveFile(root)
                        if (!rootDir.exists()) error(fileMissingHint(root, context))
                        if (!rootDir.isDirectory) error("Not a directory: $root")

                        if (mode == "name") {
                            val typeFilter = obj["type_filter"]?.jsonPrimitive?.contentOrNull ?: "all"
                            val regex = pattern.toGlobRegex()
                            val results = mutableListOf<String>()
                            rootDir.walkTopDown().forEach { f ->
                                if (results.size >= maxResults) return@forEach
                                if (typeFilter == "file" && f.isDirectory) return@forEach
                                if (typeFilter == "dir" && f.isFile) return@forEach
                                if (regex.matches(f.name)) {
                                    val icon = if (f.isDirectory) "📁" else "📄"
                                    val size = if (f.isFile) " (${formatSize(f.length())})" else ""
                                    results.add("$icon ${f.absolutePath}$size")
                                }
                            }
                            if (results.isEmpty()) {
                                listOf(UIMessagePart.Text("No files matching '$pattern' found under $root"))
                            } else {
                                listOf(UIMessagePart.Text("Found ${results.size} result(s) for '$pattern':\n${results.joinToString("\n")}"))
                            }
                        } else {
                            val fileGlob = obj["file_pattern"]?.jsonPrimitive?.contentOrNull ?: ""
                            val useRegex = obj["use_regex"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                            val contextLines = (obj["context"]?.jsonPrimitive?.intOrNull ?: 2).coerceIn(0, 10)
                            val cMaxResults = maxResults.coerceAtMost(200)
                            val searchRegex = if (useRegex) {
                                try { Regex(pattern, setOf(RegexOption.IGNORE_CASE)) }
                                catch (e: Exception) { error("Invalid regex: ${e.message}") }
                            } else {
                                Regex(Regex.escape(pattern), RegexOption.IGNORE_CASE)
                            }
                            val fileFilter = if (fileGlob.isNotBlank()) fileGlob.toGlobRegexForFile() else null
                            val results = mutableListOf<String>()
                            val sb = StringBuilder()
                            try {
                                rootDir.walkTopDown()
                                    .filter { it.isFile && it.length() > 0 && it.length() <= 512_000 }
                                    .filter { f -> fileFilter?.matches(f.name) ?: true }
                                    .forEach { file ->
                                        if (results.size >= cMaxResults) return@forEach
                                        try {
                                            val lines = file.readLines()
                                            var matchCount = 0
                                            lines.forEachIndexed { lineNum, line ->
                                                if (matchCount >= 5 || results.size >= cMaxResults) return@forEachIndexed
                                                if (searchRegex.containsMatchIn(line)) {
                                                    matchCount++
                                                    results.add("${file.absolutePath}:${lineNum + 1}")
                                                    for (c in (lineNum - contextLines).coerceAtLeast(0) until lineNum) {
                                                        sb.appendLine("  ${c + 1}: ${lines[c].take(120)}")
                                                    }
                                                    sb.appendLine("→ ${lineNum + 1}: ${line.take(120)}")
                                                    for (c in (lineNum + 1)..(lineNum + contextLines).coerceAtMost(lines.size - 1)) {
                                                        sb.appendLine("  ${c + 1}: ${lines[c].take(120)}")
                                                    }
                                                    sb.appendLine()
                                                }
                                            }
                                        } catch (_: Exception) { }
                                    }
                            } catch (_: Exception) { }
                            if (results.isEmpty()) {
                                listOf(UIMessagePart.Text("No matches found for '$pattern' under $root${if (fileGlob.isNotBlank()) " in files matching '$fileGlob'" else ""}"))
                            } else {
                                listOf(UIMessagePart.Text("Found ${results.size} match(es) for '$pattern'${if (fileGlob.isNotBlank()) " in $fileGlob files" else ""}:\n${sb.toString().take(15000)}"))
                            }
                        }
                    }
                    else -> error("Unknown action: $action")
                }
                if (warn.isEmpty()) parts
                else parts.map { part -> if (part is UIMessagePart.Text) part.copy(text = warn + part.text) else part }
                } catch (e: java.io.IOException) {
                    error(fileErrorHint(args, e))
                } catch (e: SecurityException) {
                    error(fileErrorHint(args, e))
                }
            },
        ),
    )
}

private fun fileMissingHint(path: String, context: Context? = null): String {
    val pkg = context?.packageName
    return when {
        path.startsWith("/data/user/0/") || path.startsWith("/data/data/") ->
            if (pkg != null && (path.startsWith("/data/user/0/" + pkg) || path.startsWith("/data/data/" + pkg)))
                "File not found: $path — inside this app's own dir but not created yet; use action=write / action=mkdir."
            else
                "File not found: $path — another app's private data, invisible to this sandbox. Use env_read_file / env_exec (target=root)."
        path.startsWith("/storage/") || path.startsWith("/sdcard") || path.startsWith("/data/media") ||
            path.startsWith("/mnt/") ->
            "File not found: $path — outside the app sandbox. Use env_read_file / env_write_file / env_exec; only this app's own Android/data/<pkg> and /data/user/0/<pkg> are mapped automatically."
        path.startsWith("/proc") || path.startsWith("/sys") || path.startsWith("/data/adb") || path.startsWith("/root") ->
            "File not found: $path — system/container path, invisible to the app sandbox. Use env_exec."
        else -> "File not found: $path. Prefer absolute paths; relative paths resolve under Download."
    }
}

/**
 * 本 app 自己目录的路径别名：scoped storage 下 /storage/.../Android/data/<pkg> 和
 * /data/media/0/... 指同一处，/data/user/0/<pkg> 指内部 files；统一折算成 Context 给的真实路径。
 */
private fun appOwnedAliases(context: Context?): List<Pair<String, File>> {
    if (context == null) return emptyList()
    val pkg = context.packageName
    val aliases = mutableListOf<Pair<String, File>>()
    context.getExternalFilesDir(null)?.let { ext ->
        ext.parentFile?.parentFile?.let { root ->
            aliases += "/storage/emulated/0/Android/data/$pkg" to root
            aliases += "/data/media/0/Android/data/$pkg" to root
        }
    }
    context.externalCacheDir?.let { cache ->
        aliases += "/storage/emulated/0/Android/data/$pkg/cache" to cache
        aliases += "/data/media/0/Android/data/$pkg/cache" to cache
    }
    context.getExternalMediaDirs().firstOrNull()?.let { media ->
        aliases += "/storage/emulated/0/Android/media/$pkg" to media
        aliases += "/data/media/0/Android/media/$pkg" to media
    }
    context.dataDir?.let { data ->
        aliases += "/data/user/0/$pkg" to File(data)
        aliases += "/data/data/$pkg" to File(data)
    }
    return aliases.sortedByDescending { it.first.length }
}

private fun resolveOwnedPath(path: String, aliases: List<Pair<String, File>>): File? {
    if (!path.startsWith("/")) return null
    for ((prefix, target) in aliases) {
        if (path == prefix) return target
        if (path.startsWith("$prefix/")) return File(target, path.removePrefix(prefix).trimStart('/'))
    }
    return null
}

private val ACTION_PARAMS: Map<String, Set<String>> = mapOf(
    "read" to setOf("path", "offset", "limit"),
    "write" to setOf("path", "content"),
    "list" to setOf("dir", "path"),
    "search" to setOf("mode", "pattern", "root", "path", "max_results", "type_filter", "file_pattern", "use_regex", "context"),
    "copy" to setOf("source", "destination"),
    "move" to setOf("source", "destination"),
    "mkdir" to setOf("path"),
    "delete" to setOf("path"),
    "patch" to setOf("path", "old_string", "new_string", "replace_all", "edits"),
)

private fun filePermissionHint(path: String): String =
    "Permission denied: $path. The app sandbox has no shared-storage access; use env_read_file / env_write_file / env_exec (target=arch) for external paths."

/**
 * file 工具的 IO 错误收口：模型看到的是一句话 + 下一步怎么做，
 * 而不是 Java 异常类名和堆栈。
 */
private fun fileErrorHint(args: JsonElement, e: Throwable): String {
    val o = args.jsonObject
    val act = o["action"]?.jsonPrimitive?.contentOrNull ?: "?"
    val path = o["path"]?.jsonPrimitive?.contentOrNull
        ?: o["dir"]?.jsonPrimitive?.contentOrNull
        ?: o["source"]?.jsonPrimitive?.contentOrNull
    val m = e.message.orEmpty()
    val base = "file $act failed" + (path?.let { ": $it" } ?: "")
    return when {
        m.contains("Permission denied", true) || m.contains("EACCES") ->
            "$base — permission denied. The app sandbox cannot access shared storage or other apps' data; use env_read_file / env_write_file / env_exec (target=arch) for /storage/emulated/0, container paths, or another app's files."
        m.contains("No such file", true) || m.contains("not found", true) ->
            "$base — no such file or directory (ENOENT). Prefer absolute paths; relative paths resolve under Download. External paths need env_* tools."
        m.contains("Is a directory", true) ->
            "$base — this is a directory; use action=list to see its contents."
        m.contains("Not a directory", true) ->
            "$base — a parent path component is not a directory."
        m.contains("No space left", true) ->
            "$base — no space left on device."
        m.contains("Read-only", true) ->
            "$base — read-only filesystem."
        e is java.nio.charset.CharacterCodingException || m.contains("Input length", true) ->
            "$base — not decodable as UTF-8 (binary file?). Inspect with env_exec: file <path> / xxd <path> | head."
        else -> "$base — ${e.javaClass.simpleName}: ${m.ifBlank { "(no message)" }}"
    }
}

// 和 env_read_file 对齐：单次最多 24KB / 800 行（约 6K tokens）
private const val READ_MAX_LINES = ToolOutputBudget.SINGLE_MAX_LINES
private const val READ_MAX_BYTES = ToolOutputBudget.SINGLE_MAX_BYTES
private const val READ_MAX_FILE_BYTES = 16L * 1024 * 1024

/**
 * 读一段文件：行号前缀 + **行/字节双限**，截断时把「下一步怎么读」直接写进输出。
 * 抄自 pi-mono 的 read 工具 —— 模型不该为了拿下一段再猜一次；单行本身超限时给的是能直接跑的命令。
 */
private fun readFileWindow(file: File, offsetArg: Int, limitArg: Int): String {
    if (file.length() > READ_MAX_FILE_BYTES) {
        error(
            "File is ${formatSize(file.length())} (> ${formatSize(READ_MAX_FILE_BYTES)}), too big to page through here — " +
                "slice it with env_exec: sed -n 'a,bp' <path>  /  head -c $READ_MAX_BYTES <path>"
        )
    }
    val lines = file.readLines()
    val total = lines.size
    if (total == 0) return "(empty file)"
    val offset = offsetArg.coerceAtLeast(1)
    if (offset > total) error("offset $offset is beyond end of file ($total lines)")
    val start = offset - 1
    val limit = limitArg.coerceIn(1, READ_MAX_LINES)
    val endIdx = (start + limit).coerceAtMost(total)

    val sb = StringBuilder()
    var bytes = 0L
    var shownTo = start
    for (i in start until endIdx) {
        // 单行超长先折成「头 + 标记 + 尾」，否则一行 20KB 就能顶满整个输出预算
        val shownLine = if (lines[i].length > ToolOutputBudget.MAX_LINE_CHARS) {
            ToolOutputBudget.capLongLines(lines[i])
        } else lines[i]
        val lineBytes = shownLine.toByteArray(Charsets.UTF_8).size + 2
        if (bytes + lineBytes > READ_MAX_BYTES) {
            if (i == start) {
                val one = lines[i].toByteArray(Charsets.UTF_8).size.toLong()
                return "[Line ${i + 1} is ${formatSize(one)}, exceeds the ${formatSize(READ_MAX_BYTES.toLong())} limit. " +
                    "Narrow it with: env_exec `sed -n '${i + 1}p' <path> | head -c $READ_MAX_BYTES`]"
            }
            break
        }
        sb.append(i + 1).append('|').append(shownLine).append('\n')
        bytes += lineBytes
        shownTo = i + 1
    }
    val byLineLimit = shownTo - start >= limit
    if (shownTo < total) {
        val why = if (byLineLimit) "" else " (${formatSize(READ_MAX_BYTES.toLong())} limit)"
        sb.append("\n[Showing lines $offset-$shownTo of $total$why. Use offset=${shownTo + 1} to continue.]")
    }
    return sb.toString().trimEnd('\n')
}

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "${bytes / (1024 * 1024)} MB"
}

private fun String.toGlobRegex(): Regex {
    val pattern = Regex.escape(this)
        .replace("\\*", ".*")
        .replace("\\?", ".")
    return Regex("^${pattern}$", RegexOption.IGNORE_CASE)
}

private fun String.toGlobRegexForFile(): Regex {
    val pattern = Regex.escape(this)
        .replace("\\*", ".*")
        .replace("\\?", ".")
    return Regex("^${pattern}$", RegexOption.IGNORE_CASE)
}

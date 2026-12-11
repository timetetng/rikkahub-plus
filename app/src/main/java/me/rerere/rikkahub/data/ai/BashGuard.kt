package me.rerere.rikkahub.data.ai

/**
 * 全盘 find 护栏。
 *
 * 手机上 `find /` 这类全盘遍历会把文件系统拖死（几秒到几十秒，且每次必卡）。
 * 只拦「搜大根目录 + 没有 -maxdepth / -xdev 限制」的形态；正常范围搜索一律放过。
 * 需要更快的遍历时用 fd，内容搜索用 rg。
 */
object BashGuard {

    /** 会拦的搜索根：全盘或系统级大目录。更深的子目录（/data/user/0/...）不拦。 */
    private val HUGE_ROOTS = setOf(
        "/", "/data", "/system", "/storage", "/proc", "/sys", "/apex", "/vendor", "/odm", "/product", "/mnt",
    )

    /** 放 shell 命令的工具 → 参数名。codemode 的 code 里也可能出现 shell 命令。 */
    val ARG_NAME = mapOf(
        "env_exec" to "command",
        "env_bg" to "command",
        "execute_command" to "command",
        "workspace_shell" to "command",
        "codemode" to "code",
    )

    private val FIND_ARGS = Regex("""(?<![\w./-])find\s+([^;|&\n]*)""")

    /** 拦下时回给模型的话（不执行命令本身）。 */
    const val GUARD_MESSAGE = "[系统护栏] 这条命令对大目录做全盘 find，手机上会卡很久、拖慢设备。改用 fd：" +
        "范围明确的搜索写 `fd 名字 /root/ws`；内容搜索用 `rg 关键词 目录`。" +
        "确实要扫大目录就加 `-maxdepth 3` 或 `-xdev`，或先 `fd 名字 / --hidden 2>/dev/null | head`。" +
        "另外先判断有没有对口的技能（available_skills），有就先 use_skill 读它——入口和路径通常已经写在里面。"

    /** 命令里是否存在「扫大根目录且没限深度」的 find。 */
    fun isExpensiveRootFind(command: String): Boolean =
        FIND_ARGS.findAll(command).any { match ->
            val args = match.groupValues[1]
                .split(Regex("""\s+"""))
                .filter { it.isNotBlank() }
            if (args.any { it == "-maxdepth" || it.startsWith("-maxdepth=") || it == "-xdev" }) return@any false
            val root = args.firstOrNull {
                !it.startsWith("-") && it != "(" && it != "!" && it != "\\)"
            }?.trim('"', '\'')?.trimEnd('/')
            val normalized = if (root.isNullOrEmpty()) "/" else root
            normalized in HUGE_ROOTS
        }
}

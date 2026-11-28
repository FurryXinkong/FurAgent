package net.xinkong.furagent.shared.util

/**
 * Shell 危险命令检测（纯逻辑，可单测；手机端 execute_shell / termux 两条执行通道共用）。
 * 只拦不可恢复、绕过回收站的删除（rm / shred / unlink / find -delete 等）；
 * AI 删文件必须走 file_op(op=delete) 进回收站。输出重定向不属于删除，不在此拦截。
 */
object ShellGuard {

    private val DESTRUCTIVE_PATTERNS = listOf(
        Regex("""(^|[\s&|;(])(rm|rmdir|rd)(\s|$)"""),
        Regex("""(^|[\s&|;(])(del|erase)(\s|$)"""),
        Regex("""(^|[\s&|;(])remove-item(\s|$)"""),
        Regex("""(^|[\s&|;(])ri(\s|$)"""),
        // 截断/粉碎文件（不可恢复）
        Regex("""(^|[\s&|;(])truncate(\s|$)"""),
        Regex("""(^|[\s&|;(])shred(\s|$)"""),
        // 绝对路径 / toybox / busybox 前缀下的删除
        Regex("""(^|[\s&|;(])/[\w/.-]+/(rm|rmdir|shred|unlink)(\s|$)"""),
        Regex("""(^|[\s&|;(])(toybox|busybox)\s+(rm|rmdir|shred|unlink)\b"""),
        Regex("""(^|[\s&|;(])unlink(\s|$)"""),
        // find 里的删除
        Regex("""(^|[\s&|;(])find\b.*\s-delete"""),
        Regex("""(^|[\s&|;(])find\b.*\s-exec\s+(rm|rmdir|shred)\b"""),
        Regex("""find\b.*\s-exec\b.*\bsh\s+-c"""),
        // 丢弃文件内容
        Regex("""(^|[\s&|;(])mv\b.*\s/dev/null(\s|$)"""),
        Regex("""(^|[\s&|;(])cp\b\s+/dev/null\b"""),
        // git 不可恢复操作：clean -fd 删除未跟踪文件，reset --hard 丢弃工作区改动。
        Regex("""(^|[\s&|;(])git\s+clean\b"""),
        Regex("""(^|[\s&|;(])git\s+reset\s+--hard\b""")
    )

    /** 返回命中的危险正则 pattern；安全返回 null。 */
    fun destructivePattern(command: String): String? {
        val c = command.lowercase()
        return DESTRUCTIVE_PATTERNS.firstOrNull { it.containsMatchIn(c) }?.pattern
    }
}

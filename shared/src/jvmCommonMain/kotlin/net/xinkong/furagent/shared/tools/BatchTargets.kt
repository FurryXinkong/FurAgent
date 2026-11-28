package net.xinkong.furagent.shared.tools

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 批量文件操作的【目标解析 + 安全校验】共享逻辑（Android + Desktop 共用）。
 *
 * 解决"AI 只能一个个调用删除工具"的低效问题：一次调用可给
 *  - paths：明确的路径数组
 *  - path + glob/dir：目录下按 glob 匹配（递归）
 * 统一展开成去重后的目标列表，再做危险根路径校验。
 *
 * 注意：这里只负责"算清楚要操作哪些路径 + 拦住明显危险的根"，
 * 真正的删除仍由各端走 moveToTrash（回收站可恢复），且逐条独立处理。
 */
object BatchTargets {

    data class ResolveResult(
        val targets: List<String> = emptyList(),
        val error: String? = null
    ) {
        val ok: Boolean get() = error == null
    }

    /**
     * 从工具参数解析目标路径。
     *
     * @param args      工具参数 JSONObject
     * @param resolve   把用户路径（可能是 ~ 别名）转成绝对路径的函数；返回 null 表示无效
     */
    fun resolve(args: JSONObject, resolve: (String) -> String?): ResolveResult {
        val out = LinkedHashSet<String>()
        // 统一上限：与工具 schema 声明的 1-2000 一致，paths/path/dir+glob 三种来源共用。
        // 原先这里硬编码 500，导致 max_targets>500 永远失效（schema 承诺 2000 却做不到）。
        val maxTargets = args.optInt("max_targets", 500).coerceIn(1, 2000)

        // 1) paths 数组：明确的多个路径
        if (args.has("paths") && args.opt("paths") is JSONArray) {
            val arr = args.optJSONArray("paths")!!
            for (i in 0 until arr.length()) {
                val raw = arr.optString(i, "").trim()
                if (raw.isEmpty()) continue
                val p = resolve(raw) ?: return ResolveResult(error = "路径无效：$raw")
                out.add(p)
            }
        }

        // 2) 单个 path（兼容老调用）
        val single = args.optString("path", "").trim()
        if (single.isNotEmpty()) {
            val p = resolve(single) ?: return ResolveResult(error = "路径无效：$single")
            out.add(p)
        }

        // 3) dir + glob：目录下递归匹配文件名
        val dirRaw = args.optString("dir", "").trim()
        if (dirRaw.isNotEmpty()) {
            val dirPath = resolve(dirRaw) ?: return ResolveResult(error = "目录无效：$dirRaw")
            val dir = File(dirPath)
            if (!dir.exists() || !dir.isDirectory) {
                return ResolveResult(error = "不是有效目录：$dirRaw")
            }
            val glob = args.optString("glob", "*").trim().ifEmpty { "*" }
            val globRegex = globToRegex(glob)
            val maxDepth = args.optInt("max_depth", 15).coerceIn(1, 50)
            val includeDirs = args.optBoolean("include_dirs", false)
            val matched = ArrayList<String>()
            try {
                dir.walkTopDown().maxDepth(maxDepth).forEach { f ->
                    if (matched.size >= maxTargets) return@forEach
                    if (f == dir) return@forEach
                    if (!includeDirs && !f.isFile) return@forEach
                    if (globRegex != null && !globRegex.matches(f.name)) return@forEach
                    matched.add(f.absolutePath)
                }
            } catch (e: Exception) {
                return ResolveResult(error = "扫描目录失败：$dirRaw（${e.message}）")
            }
            if (matched.isEmpty()) {
                return ResolveResult(error = "目录 $dirRaw 下没有匹配 glob=$glob 的目标")
            }
            out.addAll(matched)
        }

        if (out.isEmpty()) {
            return ResolveResult(error = "未提供目标：请传 paths 数组、path，或 dir + glob")
        }
        if (out.size > maxTargets) {
            return ResolveResult(error = "一次最多操作 $maxTargets 个目标，实际 ${out.size} 个；请缩小 glob 或分批，或调大 max_targets（上限 2000）")
        }

        // 危险根路径校验（在去重之后统一做）
        for (p in out) {
            val danger = dangerousPathReason(p)
            if (danger != null) return ResolveResult(error = danger)
        }

        return ResolveResult(targets = out.toList())
    }

    /**
     * 拒绝明显危险的根目录 / 系统卷根。
     *
     * 注意：项目已按需求移除了文件读取的黑名单，所以这里【不拦 /data /system 之类子目录】
     * （用户明确要能读）。但批量删除整个文件系统根 / 用户主目录本身是不可逆灾难，
     * 即使进回收站也会瞬间撑爆磁盘，必须拦住。
     */
    fun dangerousPathReason(path: String): String? {
        val f = try { File(path).canonicalFile } catch (_: Exception) { File(path).absoluteFile }
        val abs = f.absolutePath.replace('\\', '/')

        // 文件系统根：/ 或 C:/ D:/ 等
        val driveRootRe = Regex("^[A-Za-z]:/?$")
        if (f.parentFile == null || abs == "/" || driveRootRe.matches(abs)) {
            return "拒绝操作文件系统根目录：$path"
        }
        // 直接位于根下的条目也很危险（C:/foo.txt、/foo.txt）：
        // 在这里创建/删除文件等于往系统卷根写，必须拦。
        val parentAbs = try { f.parentFile?.absolutePath?.replace('\\', '/') ?: "" } catch (_: Exception) { "" }
        if (parentAbs == "/" || driveRootRe.matches(parentAbs)) {
            return "拒绝操作文件系统根目录下的条目：$path"
        }

        // 用户主目录本身（不是其下的子目录）
        val home = System.getProperty("user.home")
        if (!home.isNullOrBlank()) {
            val homeCanon = try { File(home).canonicalFile.absolutePath.replace('\\', '/').trimEnd('/') }
                catch (_: Exception) { home.replace('\\', '/').trimEnd('/') }
            if (abs.trimEnd('/') == homeCanon) {
                return "拒绝操作用户主目录本身：$path"
            }
        }
        return null
    }

    /** glob → 正则，语义与 ToolCodeNav.buildNameMatcher / doBatchReplace 一致。 */
    fun globToRegex(glob: String): Regex? {
        if (glob.isBlank() || glob == "*") return null
        val sb = StringBuilder()
        for (c in glob) {
            when (c) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.' -> sb.append("\\.")
                else -> if (c.isLetterOrDigit() || c == '_' || c == '-') sb.append(c)
                else sb.append(Regex.escape(c.toString()))
            }
        }
        return try { Regex("^$sb$", RegexOption.IGNORE_CASE) } catch (_: Exception) { null }
    }
}

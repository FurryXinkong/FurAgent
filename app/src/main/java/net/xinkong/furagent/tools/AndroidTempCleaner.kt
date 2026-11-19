package net.xinkong.furagent.tools

import android.content.Context
import net.xinkong.furagent.data.SessionStore
import net.xinkong.furagent.shared.util.ImagePathExtractor
import java.io.File
import java.util.*
import java.util.concurrent.TimeUnit

/**
 * 手机端临时文件清理器（与桌面 TempCleaner 对称）。
 *
 * 清理范围：
 *  - /sdcard/FurAgent/temp（或回退目录）下的临时文件，按最后修改时间超过 N 天清理；
 *  - filesDir/temp/trash（删除文件先落这里的回收站）。
 *
 * 截图豁免（与桌面一致）：temp/screenshots 下的截图若仍被聊天记录引用则保留，
 * 会话删了、没人引用了才随 temp 清理。用 ImagePathExtractor 扫描全部会话消息正文判定。
 *
 * 保护：运行时依赖的固定脚本（furagent_*）与 _skill_parser.py 不清理。
 * days<=0 表示不清理。任何异常都吞掉，绝不阻塞启动。
 */
object AndroidTempCleaner {

    private const val TAG = "TempCleaner"
    private const val DEFAULT_DAYS = 7

    private val PROTECTED_NAMES = setOf(
        "furagent_uia.ps1", "furagent_smtc.ps1", "furagent_sys.ps1",
        "furagent_speak.ps1", "furagent_cond.ps1", "furagent_tts_probe.ps1",
        "_skill_parser.py"
    )
    private val PROTECTED_PREFIXES = listOf(
        "furagent_uia", "furagent_smtc", "furagent_sys",
        "furagent_speak", "furagent_cond", "furagent_tts_probe"
    )

    data class Result(val deleted: Int, val freedBytes: Long, val skipped: Int, val errors: Int)

    /** 启动时调用：按设置里的天数清理（默认 7 天）。 */
    fun cleanupOnStartup(context: Context, days: Int = DEFAULT_DAYS) {
        if (days <= 0) return
        try {
            cleanup(context, days)
        } catch (e: Exception) {
            net.xinkong.furagent.core.AgentLogger.log("WARN", "$TAG 启动清理异常：${e.message}")
        }
    }

    fun cleanup(context: Context, days: Int): Result {
        if (days <= 0) return Result(0, 0L, 0, 0)
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days.toLong())
        val referenced = collectReferencedImagePaths(context)
        val shotsDir = AndroidPaths.screenshotsDir(context).absolutePath.replace('\\', '/')

        val r1 = cleanupDir(AndroidPaths.tempDir(context), cutoff, referenced, shotsDir)
        val r2 = cleanupDir(AndroidPaths.trashDir(context), cutoff, referenced, shotsDir)
        return Result(
            r1.deleted + r2.deleted, r1.freedBytes + r2.freedBytes,
            r1.skipped + r2.skipped, r1.errors + r2.errors
        )
    }

    /**
     * 扫描所有会话消息正文，提取仍被引用的图片绝对路径（规范化）。
     * 复用双端共用的 ImagePathExtractor，覆盖 Markdown 图片与行内绝对路径。
     * 异常时返回空集——保守起见按默认时间规则清理，避免 temp 无限膨胀。
     */
    private fun collectReferencedImagePaths(context: Context): Set<String> {
        val out = HashSet<String>()
        try {
            for (meta in SessionStore.list(context)) {
                val s = SessionStore.load(context, meta.id) ?: continue
                for (m in s.messages) {
                    if (m.content.isBlank()) continue
                    ImagePathExtractor.extract(m.content).forEach { out.add(normalize(it)) }
                }
            }
        } catch (e: Exception) {
            net.xinkong.furagent.core.AgentLogger.log("WARN", "$TAG 扫描截图引用失败，按默认规则清理：${e.message}")
            return emptySet()
        }
        return out
    }

    private fun normalize(p: String): String = try {
        File(p).absoluteFile.canonicalPath.replace('\\', '/').lowercase(Locale.ROOT)
    } catch (_: Throwable) {
        File(p).absolutePath.replace('\\', '/').lowercase(Locale.ROOT)
    }

    private fun isProtected(name: String): Boolean =
        name in PROTECTED_NAMES || PROTECTED_PREFIXES.any { name.startsWith(it) }

    /** 截图是否仍被引用（只在 screenshots 子目录内判断）。 */
    private fun isExemptScreenshot(file: File, shotsDir: String, referenced: Set<String>): Boolean {
        if (referenced.isEmpty()) return false
        val p = file.absolutePath.replace('\\', '/')
        if (!p.startsWith("$shotsDir/")) return false
        return normalize(file.absolutePath) in referenced
    }

    private fun cleanupDir(
        dir: File, cutoff: Long, referenced: Set<String>, shotsDir: String
    ): Result {
        if (!dir.exists() || !dir.isDirectory) return Result(0, 0L, 0, 0)
        var deleted = 0; var freed = 0L; var skipped = 0; var errors = 0
        val files = dir.listFiles() ?: return Result(0, 0L, 0, 0)
        for (f in files) {
            try {
                if (f.isDirectory) {
                    val sub = cleanupDir(f, cutoff, referenced, shotsDir)
                    deleted += sub.deleted; freed += sub.freedBytes
                    skipped += sub.skipped; errors += sub.errors
                    if (f.listFiles()?.isEmpty() == true) f.delete()
                    continue
                }
                if (!f.isFile) continue
                if (isProtected(f.name) || isExemptScreenshot(f, shotsDir, referenced)) { skipped++; continue }
                if (f.lastModified() >= cutoff) { skipped++; continue }
                val size = f.length()
                if (f.delete()) { deleted++; freed += size } else errors++
            } catch (e: Exception) {
                errors++
                net.xinkong.furagent.core.AgentLogger.log("WARN", "$TAG 删除失败 ${f.name}：${e.message}")
            }
        }
        return Result(deleted, freed, skipped, errors)
    }
}

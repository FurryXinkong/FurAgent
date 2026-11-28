package net.xinkong.furagent.shared.util

/**
 * 分享/导入文件的分流判定（平台无关，可单测）。
 *
 * 约定：
 *  - 图片：走 vision 通道，AI 直接看。
 *  - 文本类且不太大：读正文注入消息，AI 直接读到内容。
 *  - 其它（二进制 / 超大文本）：只给路径，AI 用 read_file 工具自己分解。
 */
object SharedFileIngest {

    /** 与 ToolRegistry.MAX_FILE_READ 对齐：超过则不给正文，只给路径。 */
    const val MAX_INLINE_TEXT_BYTES = 1_000_000L

    private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "svg")

    private val TEXT_EXTS = setOf(
        "txt", "md", "markdown", "json", "jsonl", "xml", "yaml", "yml", "toml", "ini", "csv", "tsv",
        "log", "py", "js", "ts", "jsx", "tsx", "java", "kt", "kts", "c", "h", "cpp", "hpp", "cs",
        "go", "rs", "rb", "php", "sh", "bat", "ps1", "sql", "html", "htm", "css", "scss", "vue",
        "gradle", "properties", "conf", "cfg", "env", "gitignore", "dockerfile", "makefile"
    )

    enum class Kind { IMAGE, INLINE_TEXT, PATH_ONLY }

    fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun classify(name: String, sizeBytes: Long): Kind {
        val ext = extOf(name)
        return when {
            ext in IMAGE_EXTS -> Kind.IMAGE
            // 无后缀但常见为文本（如 Dockerfile / Makefile）
            ext.isEmpty() && name.lowercase() in setOf("dockerfile", "makefile", "readme", "license") -> Kind.INLINE_TEXT
            ext in TEXT_EXTS && sizeBytes <= MAX_INLINE_TEXT_BYTES -> Kind.INLINE_TEXT
            else -> Kind.PATH_ONLY
        }
    }

    /**
     * 构造给 AI 的正文：文本类把内容直接内联，路径类拼成【附件】清单（对齐桌面约定）。
     * [inlineContent] 只对 INLINE_TEXT 生效；读不出来时退化为 PATH_ONLY。
     */
    fun buildUserText(
        userText: String,
        items: List<IngestItem>
    ): String {
        val inline = mutableListOf<Pair<String, String>>()
        val paths = mutableListOf<String>()
        for ((path, displayName, kind, content) in items) {
            when (kind) {
                Kind.INLINE_TEXT -> {
                    if (content.isNullOrBlank()) {
                        paths += path
                    } else {
                        inline += displayName to content
                    }
                }
                Kind.PATH_ONLY -> paths += path
                Kind.IMAGE -> Unit // 图片走 imagePaths，不进正文
            }
        }
        return buildString {
            append(userText)
            for ((name, content) in inline) {
                if (isNotEmpty()) append("\n\n")
                append("【文件内容：").append(name).append("】\n")
                append(content)
            }
            if (paths.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("【附件】\n")
                paths.forEach { append("- ").append(it).append("\n") }
            }
        }.trim()
    }

    data class IngestItem(
        val path: String,
        val displayName: String,
        val kind: Kind,
        val inlineContent: String? = null
    )
}

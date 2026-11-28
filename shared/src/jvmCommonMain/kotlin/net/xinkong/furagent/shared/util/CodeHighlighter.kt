package net.xinkong.furagent.shared.util

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight

/**
 * 轻量级代码语法高亮：不引入高额渲染依赖，用一套通用词法规则覆盖常见语言。
 *
 * 设计取舍：
 *  - 不追求 IDE 级精确（那需要每种语言完整 grammar），只做「一眼能分清结构」的高亮：
 *    关键字、字符串、注释、数字、函数调用、类型名。
 *  - 纯函数 + 确定输出，便于单测；不依赖 Compose 运行时（除 AnnotatedString 构造）。
 *  - 颜色由调用方注入（跟随主题），本文件不硬编码主题色。
 */
object CodeHighlighter {

    data class Palette(
        val plain: Color,
        val keyword: Color,
        val string: Color,
        val comment: Color,
        val number: Color,
        val function: Color,
        val type: Color
    )

    /** 语言归一化：别名映射到 known set。 */
    fun normalize(lang: String): String = when (lang.trim().lowercase()) {
        "kt", "kotlin" -> "kotlin"
        "java" -> "java"
        "py", "python" -> "python"
        "js", "javascript", "ts", "typescript" -> "javascript"
        "json" -> "json"
        "sh", "bash", "shell", "cmd", "powershell" -> "shell"
        "sql" -> "sql"
        "xml", "html", "css" -> "markup"
        "c", "cpp", "c++", "h", "cs", "go", "rust", "rs", "swift", "php" -> "cstyle"
        else -> lang.trim().lowercase()
    }

    private val C_STYLE_KEYWORDS = setOf(
        "if", "else", "for", "while", "do", "switch", "case", "break", "continue", "return",
        "fun", "val", "var", "class", "object", "interface", "enum", "data", "sealed", "override",
        "public", "private", "protected", "internal", "static", "final", "abstract", "open",
        "int", "long", "float", "double", "boolean", "bool", "char", "string", "void", "null",
        "true", "false", "new", "this", "super", "try", "catch", "finally", "throw", "throws",
        "import", "package", "const", "when", "is", "in", "as", "suspend", "lateinit", "companion",
        "def", "elif", "pass", "lambda", "None", "True", "False", "and", "or", "not", "yield",
        "function", "let", "const", "export", "default", "await", "async", "typeof", "instanceof",
        "SELECT", "FROM", "WHERE", "INSERT", "UPDATE", "DELETE", "CREATE", "TABLE", "JOIN", "ON", "GROUP", "BY", "ORDER"
    )

    private data class Token(val text: String, val kind: Kind) {
        enum class Kind { PLAIN, KEYWORD, STRING, COMMENT, NUMBER, FUNCTION, TYPE }
    }

    /** 词法扫描：一次遍历，处理单行注释、块注释、各类引号字符串、数字、标识符。 */
    private fun tokenize(code: String, lang: String): List<Token> {
        val out = ArrayList<Token>()
        val n = code.length
        var i = 0
        var inBlockComment = false
        fun isIdent(c: Char) = c.isLetterOrDigit() || c == '_' || c == '$'
        while (i < n) {
            val c = code[i]
            // 块注释（跨行）
            if (inBlockComment) {
                val end = code.indexOf("*/", i)
                if (end < 0) { out.add(Token(code.substring(i), Token.Kind.COMMENT)); break }
                out.add(Token(code.substring(i, end + 2), Token.Kind.COMMENT))
                i = end + 2; inBlockComment = false; continue
            }
            if (c == '/' && i + 1 < n && code[i + 1] == '*') {
                inBlockComment = true; continue
            }
            // 行注释
            if ((c == '/' && i + 1 < n && code[i + 1] == '/') || c == '#') {
                val end = code.indexOf('\n', i)
                val stop = if (end < 0) n else end
                out.add(Token(code.substring(i, stop), Token.Kind.COMMENT))
                i = stop; continue
            }
            // 字符串（支持 \" 转义，覆盖 " ' ` 三种）
            if (c == '"' || c == '\'' || c == '`') {
                var j = i + 1
                while (j < n) {
                    if (code[j] == '\\') { j += 2; continue }
                    if (code[j] == c) { j++; break }
                    j++
                }
                out.add(Token(code.substring(i, j.coerceAtMost(n)), Token.Kind.STRING))
                i = j; continue
            }
            // 数字
            if (c.isDigit()) {
                var j = i + 1
                while (j < n && (code[j].isDigit() || code[j] == '.' || code[j] == '_' ||
                            code[j] == 'x' || code[j] == 'X' || code[j] in 'a'..'f' || code[j] in 'A'..'F')) j++
                out.add(Token(code.substring(i, j), Token.Kind.NUMBER))
                i = j; continue
            }
            // 标识符：关键字 / 函数调用 / 类型名
            if (c.isLetter() || c == '_') {
                var j = i + 1
                while (j < n && isIdent(code[j])) j++
                val word = code.substring(i, j)
                val after = code.substring(j).trimStart().firstOrNull()
                val lower = word.lowercase()
                val kind = when {
                    C_STYLE_KEYWORDS.contains(word) || C_STYLE_KEYWORDS.contains(lower) -> Token.Kind.KEYWORD
                    lang == "json" && after == ':' -> Token.Kind.TYPE
                    after == '(' -> Token.Kind.FUNCTION
                    word.firstOrNull()?.isUpperCase() == true -> Token.Kind.TYPE
                    else -> Token.Kind.PLAIN
                }
                out.add(Token(word, kind))
                i = j; continue
            }
            // 其它单字符：合并连续标点减少 span 数
            var j = i + 1
            while (j < n && !isIdent(code[j]) && code[j] != '"' && code[j] != '\'' &&
                   code[j] != '`' && code[j] != '/' && code[j] != '#' && !code[j].isDigit() &&
                   code[j] != '\n') j++
            out.add(Token(code.substring(i, j), Token.Kind.PLAIN))
            i = j
        }
        return out
    }

    /** 生成带色 AnnotatedString。纯样式，不改文本（复制出来的仍是原代码）。 */
    fun highlight(code: String, lang: String, palette: Palette): AnnotatedString {
        val normalized = normalize(lang)
        val tokens = tokenize(code, normalized)
        return AnnotatedString.Builder(code.length).apply {
            tokens.forEach { token ->
                val color = when (token.kind) {
                    Token.Kind.KEYWORD -> palette.keyword
                    Token.Kind.STRING -> palette.string
                    Token.Kind.COMMENT -> palette.comment
                    Token.Kind.NUMBER -> palette.number
                    Token.Kind.FUNCTION -> palette.function
                    Token.Kind.TYPE -> palette.type
                    Token.Kind.PLAIN -> palette.plain
                }
                pushStyle(
                    SpanStyle(
                        color = color,
                        fontWeight = if (token.kind == Token.Kind.KEYWORD) FontWeight.SemiBold else FontWeight.Normal
                    )
                )
                append(token.text)
                pop()
            }
        }.toAnnotatedString()
    }
}

package net.xinkong.furagent.shared.util

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 轻量 LaTeX 渲染：把常见公式转成可读的富文本，不引入 WebView / KaTeX 引擎。
 *
 * 覆盖面：希腊字母、上下标、分数、根号、求和/积分、常见运算符与定界符。
 * 局限：不做完整排版（复杂分式的分子分母不会上下堆叠），也不做宏包；
 * 但 AI 输出的绝大多数公式都能读，且离线、双端一致、零新依赖。
 */
object LatexRenderer {

    private val SYMBOLS = mapOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε",
        "theta" to "θ", "lambda" to "λ", "mu" to "μ", "pi" to "π", "sigma" to "σ",
        "phi" to "φ", "omega" to "ω", "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ",
        "Lambda" to "Λ", "Pi" to "Π", "Sigma" to "Σ", "Phi" to "Φ", "Omega" to "Ω",
        "times" to "×", "cdot" to "·", "div" to "÷", "pm" to "±", "mp" to "∓",
        "leq" to "≤", "geq" to "≥", "neq" to "≠", "approx" to "≈", "equiv" to "≡",
        "infty" to "∞", "sum" to "∑", "prod" to "∏", "int" to "∫", "oint" to "∮",
        "partial" to "∂", "nabla" to "∇", "sqrt" to "√", "angle" to "∠", "perp" to "⊥",
        "rightarrow" to "→", "leftarrow" to "←", "leftrightarrow" to "↔",
        "Rightarrow" to "⇒", "Leftarrow" to "⇐", "Leftrightarrow" to "⇔",
        "in" to "∈", "notin" to "∉", "subset" to "⊂", "supset" to "⊃",
        "cup" to "∪", "cap" to "∩", "emptyset" to "∅", "forall" to "∀", "exists" to "∃",
        "ldots" to "…", "cdots" to "⋯", "vdots" to "⋮", "ddots" to "⋱",
        "quad" to " ", "qquad" to "  ", "text" to "", "mathrm" to "", "mathbf" to ""
    )

    /** 段落级清理：去 $ 定界、标记命令。 */
    fun render(latex: String, display: Boolean): AnnotatedString {
        val src = latex.trim().trim('$').trim()
        val out = StringBuilder()
        var i = 0
        fun ident(c: Char) = c.isLetter()
        while (i < src.length) {
            val c = src[i]
            if (c == '\\') {
                var j = i + 1
                while (j < src.length && ident(src[j])) j++
                val cmd = src.substring(i + 1, j)
                // \frac{a}{b} -> a/b（特殊命令，不在符号表里，先处理）
                if (cmd == "frac" && j < src.length && src[j] == '{') {
                    val c1 = findClose(src, j)
                    if (c1 + 1 < src.length && src[c1 + 1] == '{') {
                        val c2 = findClose(src, c1 + 1)
                        out.append(clean(src.substring(j + 1, c1)))
                            .append('/')
                            .append(clean(src.substring(c1 + 2, c2)))
                        i = c2 + 1
                        continue
                    }
                }
                // \sqrt{x} -> √(x)
                if (cmd == "sqrt" && j < src.length && src[j] == '{') {
                    val close = findClose(src, j)
                    out.append('√').append('(').append(clean(src.substring(j + 1, close))).append(')')
                    i = close + 1
                    continue
                }
                val symbol = SYMBOLS[cmd]
                if (symbol != null) {
                    out.append(symbol)
                    i = j
                    continue
                }
                // 未知命令：去掉反斜杠保留命令名，避免显示 \foo
                out.append(cmd.ifBlank { "\\" })
                i = j
                continue
            }
            // 上标 ^ / 下标 _：{...} 或单字符
            if ((c == '^' || c == '_') && i + 1 < src.length) {
                var j = i + 1
                var content: String
                if (src[j] == '{') {
                    val close = findClose(src, j)
                    content = clean(src.substring(j + 1, close))
                    j = close + 1
                } else {
                    content = clean(src.substring(j, j + 1))
                    j += 1
                }
                // 用 Unicode 上下标字符（覆盖常见数字/字母），否则用 ^/_ 前缀可读表示
                out.append(when (c) {
                    '^' -> superscript(content)
                    else -> subscript(content)
                })
                i = j
                continue
            }
            out.append(c)
            i++
        }
        val text = out.toString().replace(Regex("\\s+"), " ").trim()
        return AnnotatedString.Builder(text.length).apply {
            pushStyle(
                SpanStyle(
                    fontFamily = FontFamily.Serif,
                    fontStyle = FontStyle.Italic,
                    fontSize = if (display) 17.sp else 14.sp,
                    fontWeight = FontWeight.Normal
                )
            )
            append(text)
            pop()
        }.toAnnotatedString()
    }

    private fun findClose(s: String, open: Int): Int {
        var depth = 0
        for (k in open until s.length) {
            if (s[k] == '{') depth++
            else if (s[k] == '}') {
                depth--
                if (depth == 0) return k
            }
        }
        return s.length - 1
    }

    private fun clean(s: String): String = s.replace("\\,", "").replace("\\;", "").replace("\\!", "")

    private val SUP = mapOf(
        '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴', '5' to '⁵',
        '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹', '+' to '⁺', '-' to '⁻',
        '=' to '⁼', '(' to '⁽', ')' to '⁾', 'n' to 'ⁿ', 'i' to 'ⁱ'
    )
    private val SUB = mapOf(
        '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄', '5' to '₅',
        '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉', '+' to '₊', '-' to '₋',
        '=' to '₌', '(' to '₍', ')' to '₎', 'i' to 'ᵢ', 'j' to 'ⱼ', 'n' to 'ₙ'
    )

    private fun superscript(s: String): String =
        if (s.length == 1) SUP[s[0]]?.toString() ?: "^{$s}" else "^{$s}"

    private fun subscript(s: String): String =
        if (s.length == 1) SUB[s[0]]?.toString() ?: "_{$s}" else "_{$s}"
}

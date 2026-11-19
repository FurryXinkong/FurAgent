package net.xinkong.furagent.shared.util

import org.json.JSONArray
import org.json.JSONObject

/**
 * 结构化问答工具 ask_user 的共享契约（双端唯一真相源）。
 *
 * 用途：AI 需要用户决策时，不再在正文里写「请确认用哪个方案」然后停下来等——
 * 那会让任务清单卡在「待确认」而用户没有可点的确认入口。改为调用 ask_user，
 * UI 弹出选项卡片（编号选项 + 「其他补充」自由输入），用户点选后答案直接作为
 * tool_result 回灌，AI 随即继续，任务清单自动往前推进。
 */
object AskUserContract {

    const val TOOL_NAME = "ask_user"
    const val MAX_OPTIONS = 4
    const val MIN_OPTIONS = 2

    /** 一次问答请求。header 短标签，question 问题正文，options 候选项。 */
    data class Request(
        val header: String,
        val question: String,
        val options: List<String>
    )

    val DESCRIPTION: String =
        "Ask the user a decision question with a structured option card they can tap directly. " +
        "Use this when the user must choose between options or confirm an action — " +
        "do not just write 'please confirm' in your reply text, that stalls the task with no actionable prompt.\n" +
        "Give 2-4 options (one short sentence each); the user can also choose 'Other' to type free text. " +
        "The user's choice is returned as this tool's result; continue accordingly, do not ask again."

    fun parametersSchema(): JSONObject = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject().apply {
            put("header", JSONObject().apply {
                put("type", "string")
                put("description", "Short label for the question (e.g. 'Choose an approach', 'Confirm action'), shown at the top of the card.")
            })
            put("question", JSONObject().apply {
                put("type", "string")
                put("description", "The question body — state clearly what you need the user to decide.")
            })
            put("options", JSONObject().apply {
                put("type", "array")
                put("description", "2-4 candidate answers, one short sentence each; the UI renders them as numbered options to tap.")
                put("items", JSONObject().apply { put("type", "string") })
                put("minItems", MIN_OPTIONS)
                put("maxItems", MAX_OPTIONS)
            })
        })
        put("required", JSONArray().apply {
            put("question")
            put("options")
        })
    }

    /** 从工具参数解析请求，非法时返回 null（附原因）。 */
    fun parse(args: JSONObject): ParseResult {
        val question = args.optString("question", "").trim()
        val header = args.optString("header", "").trim().ifBlank { "Please choose" }
        if (question.isBlank()) return ParseResult(null, "ask_user requires a question parameter")
        val arr = args.optJSONArray("options")
        if (arr == null || arr.length() < MIN_OPTIONS) {
            return ParseResult(null, "ask_user options need at least $MIN_OPTIONS choices")
        }
        val options = (0 until minOf(arr.length(), MAX_OPTIONS))
            .mapNotNull { runCatching { arr.getString(it).trim() }.getOrNull() }
            .filter { it.isNotBlank() }
        if (options.size < MIN_OPTIONS) return ParseResult(null, "ask_user needs at least $MIN_OPTIONS valid options")
        return ParseResult(Request(header, question, options), null)
    }

    data class ParseResult(val request: Request?, val error: String?)

    /** 把用户选择包装成回灌给 AI 的文本。 */
    fun answerText(question: String, choice: String): String =
        "User answered \"$question\":\n$choice\nContinue accordingly, do not ask again."
}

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
        "Use this when the user must choose between options or confirm an action; the card gives them an immediate way to answer.\n" +
        "Give exactly 2-4 options (MAX 4): the card renders up to 4 tappable choices, and extra options make the call fail so you can retry with 4 or fewer. One short sentence per option; the user can also choose 'Other' to type free text. " +
        "The user's choice is returned as this tool's result; keep working from that answer."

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
                put("description", "2-4 candidate answers (MAX 4; more than 4 is rejected). One short sentence each; the UI renders them as numbered options to tap. Merge or drop options if you have more than 4.")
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
        // 超过上限必须明确拒绝：以前静默截断到 4 个，AI 以为用户能看到全部选项，
        // 实际后几个被丢弃——用户永远看不到，AI 还基于"用户应该看到了"继续，造成决策偏差。
        if (arr.length() > MAX_OPTIONS) {
            return ParseResult(
                null,
                "ask_user accepts at most $MAX_OPTIONS options (got ${arr.length()}); " +
                "merge or drop options and retry with $MAX_OPTIONS or fewer"
            )
        }
        val options = (0 until arr.length())
            .mapNotNull { runCatching { arr.getString(it).trim() }.getOrNull() }
            .filter { it.isNotBlank() }
        if (options.size < MIN_OPTIONS) return ParseResult(null, "ask_user needs at least $MIN_OPTIONS valid options")
        return ParseResult(Request(header, question, options), null)
    }

    data class ParseResult(val request: Request?, val error: String?)

    /** 把用户选择包装成回灌给 AI 的文本。 */
    fun answerText(question: String, choice: String): String =
        "User answered \"$question\":\n$choice\nContinue accordingly, do not ask again."

    /**
     * 子代理 ask_user 升级给主代理决策时，记录到完成事件的协议文本（英文）。
     * 主代理读到后自行决定，不再打扰用户。
     */
    fun escalationText(request: Request): String =
        "Sub-agent needs a decision (relayed from a background agent, user was not interrupted):\n" +
        "Question: ${request.header} - ${request.question}\n" +
        "Options: ${request.options.joinToString("; ")}\n" +
        "Main agent: make this decision yourself from the full context and reply to the user."

    /** 子代理调用 ask_user 后立即收到的回执：问题已升级，继续其他工作。 */
    fun escalationAck(request: Request): String =
        "This decision question has been escalated to the main agent for resolution; " +
        "the user was not interrupted. Continue with other independent work, " +
        "or conclude your task with this question included in your final answer: ${request.question}"
}

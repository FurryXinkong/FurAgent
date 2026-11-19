package net.xinkong.furagent.shared.util

/**
 * API 错误码解释器（双端共用）。
 *
 * 为什么需要
 * 之前两端都是直接把 HTTP 状态码和原始响应体丢给用户：
 *   "API 错误 HTTP 429：{"error":{"message":"..."}}"
 * 用户看不懂，也不知道该干什么。尤其是 429 限流和 503 繁忙，
 * 用户第一反应是"是不是坏了"，其实等一会儿就好。
 *
 * 这里把常见错误码翻译成「原因 + 怎么办」，双端共用同一套文案，
 * 避免两端说法不一致。
 *
 * 设计取舍
 *   - 只做纯函数映射，不依赖任何平台 API，放 shared 模块。
 *   - 保留原始响应体（截断），方便排查非标准错误。
 *   - 不认识的错误码给出通用建议，不硬编。
 */
object ApiErrorInfo {

    /**
     * 错误详情。
     *
     * @param code        HTTP 状态码
     * @param title       一句话标题，如「请求速率达到上限」
     * @param reason      原因说明
     * @param solution    解决办法
     * @param retryable   是否值得重试（UI 可据此显示「重试」按钮）
     * @param retryAfterMs 建议等待时长（毫秒），0 表示无建议
     */
    data class Info(
        val code: Int,
        val title: String,
        val reason: String,
        val solution: String,
        val retryable: Boolean,
        val retryAfterMs: Long = 0L
    )

    /**
     * 根据 HTTP 状态码给出解释。
     *
     * @param code     HTTP 状态码
     * @param rawBody  原始响应体（用于提取服务端的具体错误信息）
     */
    fun explain(code: Int, rawBody: String = ""): Info = when (code) {
        400 -> Info(
            code = 400,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_malformed_request"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_request_body_is_malformed_and_cannot_be_parsed"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_usually_the_model_name_is_wrong_a_parameter_type_i") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.api_check_the_model_name_and_endpoint_in_settings_mode"),
            retryable = false
        )
        401 -> Info(
            code = 401,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_authentication_failed"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_api_key_is_wrong_or_has_expired"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_check_in_settings_models_that_the_api_key_is_corre") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.api_if_copied_from_elsewhere_make_sure_there_are_no_ex"),
            retryable = false
        )
        402 -> Info(
            code = 402,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_insufficient_balance"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_account_balance_is_too_low_to_continue"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_check_your_balance_and_top_up_in_the_provider_cons"),
            retryable = false
        )
        403 -> Info(
            code = 403,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_access_denied"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_api_key_is_valid_but_lacks_access_to_this_mode"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_confirm_the_key_has_access_to_the_model_or_contact"),
            retryable = false
        )
        404 -> Info(
            code = 404,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_endpoint_not_found"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_requested_endpoint_or_model_does_not_exist"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_check_that_the_base_url_in_settings_models_is_comp") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.api_usually_ending_in_v1_chat_completions_and_that_the"),
            retryable = false
        )
        408 -> Info(
            code = 408,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_request_timeout"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_server_timed_out_waiting_for_the_request"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_network_may_be_unstable_retry_later_if_it_pers"),
            retryable = true,
            retryAfterMs = 2000L
        )
        413 -> Info(
            code = 413,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_request_too_large"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_content_exceeds_the_server_limit"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_context_is_too_long_or_images_too_large_start_a_ne"),
            retryable = false
        )
        422 -> Info(
            code = 422,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_invalid_parameters"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_request_parameters_are_invalid"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_usually_a_parameter_is_out_of_range_e_g_temperatur") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.api_check_the_sampling_parameters_in_settings_models"),
            retryable = false
        )
        429 -> {
            // 关键区分 429 有两种完全不同的情况，处理方式相反：
            //   1) 限速（rate limit）：等几秒就好，重试有意义
            //   2) 配额用尽（quota exceeded）：等几秒没用，得等重置或充值
            // 之前混在一起说“稍等片刻再试”，配额用尽时用户白等。
            val quota = detectQuotaExhausted(rawBody)
            if (quota != null) {
                quota
            } else {
                Info(
                    code = 429,
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_rate_limit_reached"),
                    reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_request_rate_or_concurrency_exceeded_provider_limi"),
                    solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_wait_a_moment_and_retry_if_frequent_lower_the_call") +
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.api_or_check_rate_limit_rules_and_upgrade_your_plan_in"),
                    retryable = true,
                    retryAfterMs = 5000L
                )
            }
        }
        500 -> Info(
            code = 500,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_internal_server_error"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_provider_server_had_an_internal_error"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_not_your_fault_wait_and_retry_if_it_persists_conta"),
            retryable = true,
            retryAfterMs = 3000L
        )
        502 -> Info(
            code = 502,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_gateway_error"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_provider_gateway_could_not_forward_the_request"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_usually_a_transient_server_issue_retry_later_if_us"),
            retryable = true,
            retryAfterMs = 3000L
        )
        503 -> Info(
            code = 503,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_server_busy"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_server_is_overloaded_and_cannot_handle_the_req"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_retry_later_more_common_during_peak_hours_e_g_week"),
            retryable = true,
            retryAfterMs = 5000L
        )
        504 -> Info(
            code = 504,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_gateway_timeout"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_server_timed_out_processing_the_request"),
            solution = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_request_may_be_too_complex_or_the_server_busy"),
            retryable = true,
            retryAfterMs = 3000L
        )
        else -> Info(
            code = code,
            title = if (code in 500..599) net.xinkong.furagent.shared.i18n.Localization.t("ui.api_server_error") else net.xinkong.furagent.shared.i18n.Localization.t("ui.api_request_failed"),
            reason = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_the_server_returned_an_unexpected_status_code"),
            solution = if (code in 500..599) net.xinkong.furagent.shared.i18n.Localization.t("ui.api_retry_later_if_it_persists_contact_the_provider")
            else net.xinkong.furagent.shared.i18n.Localization.t("ui.api_check_model_config_or_send_the_raw_error_below_to"),
            retryable = code in 500..599
        )
    }

    /**
     * 生成给用户看的简短文案（单行）。
     *
     * 为什么这么短
     * 错误信息现在渲染成状态小气泡（与「重试中」同款），不是 AI 聊天气泡。
     * 小气泡里塞一大段「原因/怎么办」很拥挤，而且用户真正需要知道的
     * 就是「什么错」+「是不是配额用尽」。详细排查信息看日志即可。
     *
     * 格式：`HTTP 429 · 用量配额已用尽`
     */
    fun format(code: Int, rawBody: String = "", attempt: Int = 0): String {
        val info = explain(code, rawBody)
        return "HTTP $code · ${info.title}"
    }

    /**
     * 生成详细文案（Markdown，含原因/怎么办/原始信息）。
     * 供日志、详情弹窗等需要完整信息的场景使用。
     */
    fun formatDetailed(code: Int, rawBody: String = "", attempt: Int = 0): String {
        val info = explain(code, rawBody)
        val sb = StringBuilder()
        sb.append("**HTTP $code · ${info.title}**\n\n")
        sb.append("**原因**：${info.reason}\n\n")
        sb.append("**怎么办**：${info.solution}")

        // 只有真的重试过才提重试次数（配额用尽不重试，提了反而误导）
        if (attempt > 0 && info.retryable) {
            sb.append("\n\n已自动重试 $attempt 次，仍然失败。")
        }

        val detail = extractServerMessage(rawBody)
        if (detail.isNotBlank()) {
            sb.append("\n\n---\n服务端原始信息：\n```\n")
            sb.append(detail.take(500))
            sb.append("\n```")
        }
        return sb.toString()
    }

    /**
     * 识别 429 到底是「配额用尽」还是「限速」。
     *
     * 返回 null 表示是普通限速；返回非 null 表示配额用尽，附带原因和解决办法。
     *
     * 识别依据
     *   - 服务端 code 字段：AccountQuotaExceeded / InsufficientQuota / QuotaExceeded 等
     *   - 文案关键词：quota / 配额 / 余额 / 额度 / 用量 / 充值 / 升级套餐
     *   - 重置时间：reset at / 重置 / 恢复
     */
    private fun detectQuotaExhausted(rawBody: String): Info? {
        if (rawBody.isBlank()) return null
        val lower = rawBody.lowercase()

        // 1) 服务端错误码（最可靠）
        val codeHit = listOf(
            "accountquotaexceeded", "insufficientquota", "quotaexceeded",
            "insufficient_quota", "quota_exceeded", "billing_hard_limit_reached",
            "insufficient_balance", "arrearage"
        ).any { lower.contains(it) }

        // 2) 文案关键词
        val textHit = listOf(
            "quota", "配额", "额度", "余额", "用量", "充值", "升级套餐",
            "exceeded your current quota", "billing"
        ).any { lower.contains(it) }

        if (!codeHit && !textHit) return null

        // 尝试提取重置时间，告诉用户什么时候能恢复
        val resetHint = extractResetTime(rawBody)

        val reason = if (codeHit) {
            "账号的用量配额已用尽（不是限速，重试无用）。"
        } else {
            net.xinkong.furagent.shared.i18n.Localization.t("ui.api_account_quota_or_balance_exhausted_not_rate_limiti")
        }

        val solution = buildString {
            append(net.xinkong.furagent.shared.i18n.Localization.t("ui.api_wait_for_quota_reset_or_top_up_upgrade_your_plan_t"))
            if (resetHint != null) {
                append("\n\n服务端提示重置时间：")
                append(resetHint)
            }
        }

        return Info(
            code = 429,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.api_quota_exhausted"),
            reason = reason,
            solution = solution,
            retryable = false
        )
    }

    /**
     * 从响应体里提取重置时间（如 "reset at 2026-10-18 21:13:56 +0800 CST"）。
     * 提取不到返回 null。
     */
    private fun extractResetTime(rawBody: String): String? {
        val patterns = listOf(
            Regex("reset\\s+at\\s+([0-9]{4}-[0-9]{2}-[0-9]{2}[^.,;\"]*)", RegexOption.IGNORE_CASE),
            Regex("(?:重置|恢复)(?:时间|于)?[:：]?\\s*([0-9]{4}-[0-9]{2}-[0-9]{2}[^.,;\"]*)"),
            Regex("([0-9]{4}-[0-9]{2}-[0-9]{2}\\s+[0-9]{2}:[0-9]{2}:[0-9]{2}[^.,;\"]*)")
        )
        for (p in patterns) {
            val m = p.find(rawBody) ?: continue
            val t = m.groupValues.getOrNull(1)?.trim()
            if (!t.isNullOrBlank()) return t
        }
        return null
    }

    /**
     * 从响应体里提取服务端的具体错误信息。
     *
     * 兼容几种常见格式：
     *   {"error":{"message":"..."}}
     *   {"message":"..."}
     *   {"error":"..."}
     * 提取不到就返回原始文本（截断）。
     */
    fun extractServerMessage(rawBody: String): String {
        val body = rawBody.trim()
        if (body.isEmpty()) return ""
        return try {
            val o = org.json.JSONObject(body)
            // {"error":{"message":"...","code":"..."}}
            o.optJSONObject("error")?.let { e ->
                val msg = e.optString("message", "")
                val code = e.optString("code", "")
                if (msg.isNotBlank()) {
                    return if (code.isNotBlank()) "[$code] $msg" else msg
                }
            }
            // {"message":"..."}
            val msg = o.optString("message", "")
            if (msg.isNotBlank()) return msg
            // {"error":"..."}
            val err = o.optString("error", "")
            if (err.isNotBlank()) return err
            body.take(500)
        } catch (_: Exception) {
            // 不是 JSON（可能是 HTML 错误页），原样返回截断
            body.take(500)
        }
    }

    /**
     * 重试中的提示文案（用于 onThinking 实时显示）。
     *
     * @param code     HTTP 状态码
     * @param attempt  第几次重试（1 起）
     * @param maxAttempts 总尝试次数
     * @param waitMs   本次等待毫秒
     */
    fun retryHint(code: Int, attempt: Int, maxAttempts: Int, waitMs: Long): String {
        val info = explain(code)
        val secs = (waitMs / 1000.0)
        val secsText = if (secs >= 1) "${secs.toInt()}s" else "${waitMs}ms"
        return "${info.title}（HTTP $code），${secsText} 后重试（$attempt/$maxAttempts）…"
    }
}

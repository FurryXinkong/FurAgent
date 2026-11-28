package net.xinkong.furagent.shared.util

/** HTTP 通道凭证头。URL query 里的 token 会进入日志与历史，客户端一律改用此头。 */
object HttpTokenAuth {
    const val HEADER = "X-FurAgent-Token"
}

package net.xinkong.furagent.shared.util

import java.util.concurrent.ConcurrentHashMap

/**
 * /pair 配对防护：只限速，不做一次性窗口。
 *
 * 用户在电脑上看到三组数字，输入一致即换取 token；token 会保存在手机本地，
 * 后续重连静默通过，只有用户手动刷新 token 才需要重新配对。
 * 这里限制每个来源 IP 每分钟最多 [MAX_ATTEMPTS] 次失败尝试，阻挡在线枚举。
 */
object PairGuard {
    const val MAX_ATTEMPTS = 5
    private const val WINDOW_MS = 60_000L

    private val failures = ConcurrentHashMap<String, MutableList<Long>>()

    fun allowed(source: String): Boolean {
        val now = System.currentTimeMillis()
        val list = failures.computeIfAbsent(source) { mutableListOf() }
        synchronized(list) {
            list.removeAll { now - it >= WINDOW_MS }
            return list.size < MAX_ATTEMPTS
        }
    }

    fun noteFailure(source: String) {
        val now = System.currentTimeMillis()
        val list = failures.computeIfAbsent(source) { mutableListOf() }
        synchronized(list) {
            list.removeAll { now - it >= WINDOW_MS }
            list.add(now)
        }
    }
}

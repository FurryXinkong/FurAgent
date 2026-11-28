package net.xinkong.furagent.shared.workbench

import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * FurAgent 事件工作台：superagent 的「找活 → 干活 → 收工 → 等新活」中枢。
 *
 * 它不是定时器，也不是聊天。任何来源（文件变化、进程状态、第三方脚本、外部 webhook、
 * 用户手动）产生的事件都进同一张持久化工单表；工作循环每次取一条，跑完标记完成，
 * 队列空了就安静等待。事件不会因为在忙时被丢弃。
 *
 * 设计约束：
 *  - 纯本地、零 LLM：这里只做排队与状态，判断由工作循环里的 agent 做；
 *  - fingerprint 去重：同一个事件在冷却窗口内重复上报只排一次；
 *  - 原子落盘 + 宽松解析：坏数据退回空表，不让整个 agent 停摆；
 *  - 所有公开方法 synchronized，桌面端多协程 + HTTP 线程同时写也安全。
 */
object AgentWorkBoard {

    const val SOURCE_FILE = "file"
    const val SOURCE_PROCESS = "process"
    const val SOURCE_SCRIPT = "script"
    const val SOURCE_WEBHOOK = "webhook"
    const val SOURCE_MANUAL = "manual"
    const val SOURCE_TIMER = "timer"

    /** 工单动作：schedule/wake/脚本事件最终都归一成其中一种。 */
    const val ACTION_AGENT = "agent"
    const val ACTION_WAKE = "wake"
    const val ACTION_NOTIFY = "notify"
    const val ACTION_TOOL = "tool"

    const val STATUS_PENDING = "pending"
    const val STATUS_RUNNING = "running"
    const val STATUS_DONE = "done"
    const val STATUS_FAILED = "failed"

    private const val DIR = "workbench"
    private const val FILE = "queue.json"
    private const val MAX_ITEMS = 300
    private const val DEDUP_WINDOW_MS = 60_000L

    data class WorkEvent(
        val id: String = "",
        val source: String = SOURCE_MANUAL,
        val kind: String = "",
        val title: String = "",
        val detail: String = "",
        /** 交给 agent 的指令：醒来具体做什么。 */
        val prompt: String = "",
        val fingerprint: String = "",
        val status: String = STATUS_PENDING,
        val createdAt: Long = 0L,
        val startedAt: Long = 0L,
        val finishedAt: Long = 0L,
        val attempts: Int = 0,
        val lastError: String = "",
        /** agent 的最终回复（脚本通过 /api/ask 同步取回）。 */
        val result: String = "",
        /** 延迟到这个时间点才可被消费；0 = 立即可用。schedule/wake 的「下次触发」落在这里。 */
        val dueAt: Long = 0L,
        /** 优先级大的先跑；同优先级按创建时间先来后到。 */
        val priority: Int = 0,
        /** 统一动作：sleep/wake/schedule/script 事件共用同一执行入口。 */
        val action: String = ACTION_AGENT,
        /** >0 表示完成后按这个秒数续排自己（周期事件）。 */
        val repeatSec: Long = 0L,
        /** 指定写回的会话；空表示由工作循环自己选主会话。 */
        val sessionId: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("source", source)
            put("kind", kind)
            put("title", title)
            put("detail", detail)
            put("prompt", prompt)
            put("fingerprint", fingerprint)
            put("status", status)
            put("created_at", createdAt)
            put("started_at", startedAt)
            put("finished_at", finishedAt)
            put("attempts", attempts)
            if (lastError.isNotBlank()) put("last_error", lastError)
            if (result.isNotBlank()) put("result", result)
            put("due_at", dueAt)
            put("priority", priority)
            put("action", action)
            put("repeat_sec", repeatSec)
            put("session_id", sessionId)
        }

        companion object {
            fun fromJson(o: JSONObject): WorkEvent? {
                val id = o.optString("id", "")
                if (id.isBlank()) return null
                return WorkEvent(
                    id = id,
                    source = o.optString("source", SOURCE_MANUAL),
                    kind = o.optString("kind", ""),
                    title = o.optString("title", ""),
                    detail = o.optString("detail", ""),
                    prompt = o.optString("prompt", ""),
                    fingerprint = o.optString("fingerprint", ""),
                    status = normalizeStatus(o.optString("status", STATUS_PENDING)),
                    createdAt = o.optLong("created_at", 0L),
                    startedAt = o.optLong("started_at", 0L),
                    finishedAt = o.optLong("finished_at", 0L),
                    attempts = o.optInt("attempts", 0),
                    lastError = o.optString("last_error", ""),
                    result = o.optString("result", ""),
                    dueAt = o.optLong("due_at", 0L),
                    priority = o.optInt("priority", 0),
                    action = o.optString("action", ACTION_AGENT),
                    repeatSec = o.optLong("repeat_sec", 0L),
                    sessionId = o.optString("session_id", "")
                )
            }

            private fun normalizeStatus(raw: String) = when (raw.lowercase()) {
                STATUS_RUNNING, STATUS_DONE, STATUS_FAILED -> raw.lowercase()
                else -> STATUS_PENDING
            }
        }
    }

    data class Stats(
        val pending: Int,
        val running: Int,
        val done: Int,
        val failed: Int
    ) {
        val state: String get() = if (running > 0) "working" else if (pending > 0) "queued" else "idle"
    }

    fun fileOf(baseDir: File): File = File(File(baseDir, DIR), FILE)

    @Synchronized
    fun load(baseDir: File): MutableList<WorkEvent> {
        val f = fileOf(baseDir)
        if (!f.isFile) return mutableListOf()
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> WorkEvent.fromJson(o) } }
                .toMutableList()
        }.getOrElse { mutableListOf() }
    }

    @Synchronized
    private fun save(baseDir: File, events: List<WorkEvent>) {
        val trimmed = if (events.size > MAX_ITEMS) {
            val finished = events.filter { it.status == STATUS_DONE || it.status == STATUS_FAILED }
            val overflow = events.size - MAX_ITEMS
            events - finished.take(overflow).toSet()
        } else events
        JsonFile.atomicWrite(fileOf(baseDir), JSONArray().apply {
            trimmed.forEach { put(it.toJson()) }
        }.toString(2))
    }

    /** 生成指纹：同一来源 + 种类 + 业务的稳定 key 在窗口内只排一次。 */
    fun fingerprint(source: String, kind: String, key: String): String =
        listOf(source, kind, key).joinToString("|") { it.trim().lowercase() }

    /**
     * 排入一条工作事件。返回 null 表示被去重（窗口内已有相同指纹的活动工单）。
     */
    @Synchronized
    fun enqueue(
        baseDir: File,
        source: String,
        kind: String,
        title: String,
        detail: String,
        prompt: String,
        fingerprint: String = "",
        now: Long = System.currentTimeMillis(),
        dueAt: Long = 0L,
        priority: Int = 0,
        action: String = ACTION_AGENT,
        repeatSec: Long = 0L,
        sessionId: String = ""
    ): WorkEvent? {
        val fp = fingerprint.ifBlank { fingerprint(source, kind, "$title|$detail") }
        val events = load(baseDir)
        val duplicate = events.any { e ->
            e.fingerprint == fp && e.status != STATUS_DONE &&
                (now - e.createdAt) <= DEDUP_WINDOW_MS
        }
        if (duplicate) return null
        val event = WorkEvent(
            id = "w_" + UUID.randomUUID().toString().replace("-", "").take(16),
            source = source,
            kind = kind,
            title = title.take(300),
            detail = detail.take(4000),
            prompt = prompt.take(4000),
            fingerprint = fp,
            status = STATUS_PENDING,
            createdAt = now,
            dueAt = dueAt,
            priority = priority,
            action = action,
            repeatSec = repeatSec,
            sessionId = sessionId
        )
        events.add(event)
        save(baseDir, events)
        return event
    }

    /**
     * 取一条到点的待办并原子置为 running。
     * 优先级高的先跑；没到 dueAt 的事件继续留在队列里，不会被「队列空了」误判。
     */
    @Synchronized
    fun takeNext(baseDir: File, now: Long = System.currentTimeMillis()): WorkEvent? {
        val events = load(baseDir)
        val due = events.withIndex().filter {
            it.value.status == STATUS_PENDING && it.value.dueAt <= now
        }
        if (due.isEmpty()) return null
        val best = due.sortedWith(
            compareByDescending<IndexedValue<WorkEvent>> { it.value.priority }
                .thenBy { it.value.createdAt }
        ).first()
        val taken = best.value.copy(status = STATUS_RUNNING, startedAt = now)
        events[best.index] = taken
        save(baseDir, events)
        return taken
    }

    @Synchronized
    fun complete(baseDir: File, id: String, result: String = "",
                 now: Long = System.currentTimeMillis()) {
        val events = load(baseDir)
        val idx = events.indexOfFirst { it.id == id }
        if (idx < 0) return
        val done = events[idx]
        events[idx] = done.copy(status = STATUS_DONE, finishedAt = now,
            result = result.take(8000))
        // 先落盘再续排：否则 enqueue 读到的还是 pending 原单，会被指纹去重吃掉。
        save(baseDir, events)
        // 周期事件自己续排下一次；wake 的节奏由 AI 的 NEXT_WAKE 决定，不走这里。
        if (done.repeatSec > 0 && done.action != ACTION_WAKE) {
            enqueue(
                baseDir = baseDir,
                source = done.source,
                kind = done.kind,
                title = done.title,
                detail = done.detail,
                prompt = done.prompt,
                fingerprint = done.fingerprint,
                now = now,
                dueAt = now + done.repeatSec * 1000L,
                priority = done.priority,
                action = done.action,
                repeatSec = done.repeatSec,
                sessionId = done.sessionId
            )
        }
    }

    @Synchronized
    fun findById(baseDir: File, id: String): WorkEvent? = load(baseDir).firstOrNull { it.id == id }

    @Synchronized
    fun fail(baseDir: File, id: String, error: String, retry: Boolean = false,
             now: Long = System.currentTimeMillis()) {
        val events = load(baseDir)
        val idx = events.indexOfFirst { it.id == id }
        if (idx >= 0) {
            val e = events[idx]
            val nextAttempts = e.attempts + 1
            events[idx] = if (retry && nextAttempts < 2) {
                e.copy(status = STATUS_PENDING, attempts = nextAttempts,
                    startedAt = 0L, lastError = error.take(300))
            } else {
                e.copy(status = STATUS_FAILED, finishedAt = now,
                    attempts = nextAttempts, lastError = error.take(300))
            }
            save(baseDir, events)
        }
    }

    /** 当前已到点、可立即消费的待办数；UI 上和「总待办」区分展示。 */
    @Synchronized
    fun dueCount(baseDir: File, now: Long = System.currentTimeMillis()): Int =
        load(baseDir).count { it.status == STATUS_PENDING && it.dueAt <= now }

    @Synchronized
    fun stats(baseDir: File): Stats {
        val events = load(baseDir)
        return Stats(
            pending = events.count { it.status == STATUS_PENDING },
            running = events.count { it.status == STATUS_RUNNING },
            done = events.count { it.status == STATUS_DONE },
            failed = events.count { it.status == STATUS_FAILED }
        )
    }

    @Synchronized
    fun recent(baseDir: File, limit: Int = 30): List<WorkEvent> =
        load(baseDir).sortedByDescending { it.createdAt }.take(limit.coerceIn(1, 200))

    /** 进程重启后把残留的 running 复位为 pending——上次的活还没干完。 */
    @Synchronized
    fun recoverInterrupted(baseDir: File) {
        val events = load(baseDir)
        var changed = false
        for (i in events.indices) {
            if (events[i].status == STATUS_RUNNING) {
                events[i] = events[i].copy(status = STATUS_PENDING, startedAt = 0L)
                changed = true
            }
        }
        if (changed) save(baseDir, events)
    }

    @Synchronized
    fun clearFinished(baseDir: File) {
        val events = load(baseDir).filter { it.status == STATUS_PENDING || it.status == STATUS_RUNNING }
        save(baseDir, events)
    }
}

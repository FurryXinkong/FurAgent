package net.xinkong.furagent.shared.data

import org.json.JSONObject
import java.io.File

/**
 * 会话「三态字段」的磁盘兜底，双端唯一实现。
 *
 * systemPrompt / titleLocked / pinned / groupId / sampling 都是三态：
 *  - null  = 本次写入未携带（persist / 重命名会重造 Session 对象），必须保留磁盘原值；
 *  - ""/false = 用户显式清空，正常写入；
 *  - 非默认值 = 明确值。
 *
 * 历史 bug：两端各自写一份兜底，Android 端用 `runCatching { ... }.getOrDefault(默认)`，
 * 磁盘瞬时不可读（杀软锁文件、IO 抖动）时会静默把用户提示词/标题锁/分组清空。
 * 桌面端修过但没反向移植，形成分叉。这里统一为：
 *  - 一次读盘取全部字段，减少 IO；
 *  - 读失败且文件存在时抛 [DiskUnreadable]，调用方必须跳过整个保存，不允许部分写入。
 */
object SessionDiskFallback {

    class DiskUnreadable(val file: File, private val readError: Exception) : Exception(readError)

    data class Fallback(
        val systemPrompt: String,
        val titleLocked: Boolean,
        val pinned: Boolean,
        val groupId: String,
        val sampling: SessionSampling?,
        val toolsDisabled: Boolean,
        val memoryDisabled: Boolean
    )

    /** 有任一三态字段为 null 且磁盘文件存在时才需要读盘；全都非 null 返回 null。 */
    fun needsRead(session: Session): Boolean =
        session.systemPrompt == null || session.titleLocked == null || session.pinned == null ||
                session.groupId == null || session.sampling == null ||
                session.toolsDisabled == null || session.memoryDisabled == null

    /**
     * 从磁盘读三态字段。file 不存在时返回全默认值；
     * file 存在但读失败时抛 [DiskUnreadable]，调用方须跳过保存。
     */
    fun read(file: File): Fallback {
        if (!file.exists()) return Fallback("", false, false, "", null, false, false)
        return try {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            Fallback(
                systemPrompt = o.optString("systemPrompt", ""),
                titleLocked = o.optBoolean("titleLocked", false),
                pinned = o.optBoolean("pinned", false),
                groupId = o.optString("groupId", ""),
                sampling = SessionSamplingCodec.parse(o),
                toolsDisabled = o.optBoolean("toolsDisabled", false),
                memoryDisabled = o.optBoolean("memoryDisabled", false)
            )
        } catch (e: Exception) {
            throw DiskUnreadable(file, e)
        }
    }

    /** 把三态字段合并成最终写入值；未携带（null）时取磁盘兜底。 */
    fun resolve(session: Session, disk: Fallback?): Resolved = Resolved(
        systemPrompt = session.systemPrompt ?: disk?.systemPrompt ?: "",
        titleLocked = session.titleLocked ?: disk?.titleLocked ?: false,
        pinned = session.pinned ?: disk?.pinned ?: false,
        groupId = session.groupId ?: disk?.groupId ?: "",
        sampling = session.sampling ?: disk?.sampling,
        toolsDisabled = session.toolsDisabled ?: disk?.toolsDisabled ?: false,
        memoryDisabled = session.memoryDisabled ?: disk?.memoryDisabled ?: false
    )

    data class Resolved(
        val systemPrompt: String,
        val titleLocked: Boolean,
        val pinned: Boolean,
        val groupId: String,
        val sampling: SessionSampling?,
        val toolsDisabled: Boolean,
        val memoryDisabled: Boolean
    )
}

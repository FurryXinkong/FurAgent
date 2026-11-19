package net.xinkong.furagent.shared.sync

import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.data.Session
import net.xinkong.furagent.shared.data.SessionCodec
import org.json.JSONObject
import java.io.File

/**
 * 同步包里的会话 JSON ↔ [Session] 互转。
 *
 * 只负责解析/序列化，不落盘——落盘交给各端 `SessionStore.save()`，
 * 因为只有它知道怎么同时更新 index.json（桌面按 mtime 缓存索引，
 * 直接写会话文件不更新索引会导致列表里看不到新会话）。
 */
object SyncSessionIO {

    /** 解析同步包中的单会话 JSON。图片 base64 落 importedImagesDir（可空则跳过）。 */
    fun parse(
        text: String,
        importedImagesDir: File? = null,
        decodeBase64: (String) -> ByteArray
    ): Session? = try {
        val o = JSONObject(text)
        val id = o.optString("id", "")
        if (id.isBlank() || id == "index") return null
        val msgs = mutableListOf<ChatMessage>()
        o.optJSONArray("messages")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                SessionCodec.parseMessageFromJson(m, importedImagesDir, decodeBase64)?.let { msgs.add(it) }
            }
        }
        Session(
            id = id,
            title = o.optString("title", "新会话"),
            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
            updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
            messages = msgs,
            parentId = o.optString("parentId", "").takeIf { it.isNotBlank() },
            systemPrompt = o.optString("systemPrompt", "").takeIf { it.isNotBlank() },
            titleLocked = if (o.has("titleLocked")) o.optBoolean("titleLocked", false) else null
        )
    } catch (_: Exception) {
        null
    }

    fun serialize(session: Session): String = JSONObject().apply {
        put("id", session.id)
        put("title", session.title)
        put("createdAt", session.createdAt)
        put("updatedAt", session.updatedAt)
        session.parentId?.takeIf { it.isNotBlank() }?.let { put("parentId", it) }
        session.systemPrompt?.let { put("systemPrompt", it) }
        session.titleLocked?.let { put("titleLocked", it) }
        put("messages", org.json.JSONArray().apply {
            session.messages.forEach { put(SessionCodec.messageToJson(it)) }
        })
    }.toString()
}
